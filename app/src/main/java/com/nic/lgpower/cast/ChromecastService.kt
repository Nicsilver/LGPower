package com.nic.lgpower.cast

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.castmirror.capture.AudioPlaybackCapture
import app.castmirror.capture.LetterboxCompositor
import app.castmirror.capture.ScreenCapture
import app.castmirror.core.LaunchRung
import app.castmirror.core.NegotiatedStream
import app.castmirror.core.SessionConfig
import app.castmirror.core.SessionController
import app.castmirror.core.SessionListener
import app.castmirror.core.SessionState
import app.castmirror.core.cast.channel.ConnectParams
import app.castmirror.core.cast.channel.ReceiverStatus
import app.castmirror.core.cast.streaming.FrameSource
import app.castmirror.core.cast.streaming.Sender
import app.castmirror.core.cast.streaming.SenderPacketRouter
import app.castmirror.core.cast.streaming.messages.Answer
import app.castmirror.core.cast.streaming.messages.OfferProfile
import app.castmirror.core.cast.streaming.messages.Resolution
import app.castmirror.encode.AudioEncoderFrameSource
import app.castmirror.encode.KeyFrameReason
import app.castmirror.encode.VideoEncoderFrameSource
import com.henry.kite.airplay.discovery.WifiNetworkResolver
import com.nic.lgpower.BuildConfig
import com.nic.lgpower.CastActivity
import com.nic.lgpower.LowLatencyWifi
import com.nic.lgpower.R
import com.nic.lgpower.WebOsClient
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Runs one Chromecast mirroring session in the foreground.
 *
 * Chromecast is the TV's built-in Google Cast receiver: LGPower captures the screen and app
 * audio, encodes H.264 + AAC-LC, and streams them with the Cast Streaming protocol to the TV's
 * receiver on TCP 8009 and the UDP ports it answers in the OFFER/ANSWER exchange. No PIN or
 * pairing is involved. The protocol implementation lives in the `:chromecast` module (ported from
 * CastMirror, MIT-0); this service supplies the Android capture, encoder and lifecycle pieces.
 */
class ChromecastService : Service() {

    private val stopping = AtomicBoolean(false)
    private var captureThread: HandlerThread? = null
    private var sessionThread: Thread? = null
    private var statsThread: Thread? = null

    private var projection: MediaProjection? = null
    private var capture: ScreenCapture? = null
    private var compositor: LetterboxCompositor? = null
    private var controller: SessionController? = null
    private var encoder: VideoEncoderFrameSource? = null
    private var audioSource: AudioEncoderFrameSource? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var boundToWifi = false
    private var localVpnActive = false
    private var volumeBridge: CastVolumeBridge? = null

    @Volatile private var serviceTvName: String = "TV"
    @Volatile private var sourceWidth = 0
    @Volatile private var sourceHeight = 0
    @Volatile private var lastAudioLogAtMs = 0L
    /** elapsedRealtime() at which the start request was dispatched, for startup timings. */
    @Volatile private var sessionStartRealtimeMs = 0L
    /** elapsedRealtime() at which audio capture started, for the PCM read-lag diagnostic. */
    @Volatile private var audioStartedAtMs = 0L
    /** TV volume captured before launch; null until the receiver reports it. */
    @Volatile private var preCastPercent: Int? = null
    /** Ignore transient receiver-volume updates (e.g. launch's 1.0) for a moment. */
    @Volatile private var volumeGuardUntilMs = 0L
    private var offeredResolution = Resolution(1920, 1080)
    private var frameRate = 60
    private var bitrateBps = 24_000_000
    private var mirrorAudio = true
    private var audioBitRate = 128_000

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopSession()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (controller != null) {
            Log.w(TAG, "A Chromecast session is already running; ignoring the start request")
            return
        }
        val tvIp = intent.getStringExtra(EXTRA_TV_IP).orEmpty()
        val tvName = intent.getStringExtra(EXTRA_TV_NAME).orEmpty().ifBlank { "TV" }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        stopping.set(false)
        serviceTvName = tvName
        sessionStartRealtimeMs = SystemClock.elapsedRealtime()
        audioStartedAtMs = 0L
        // Keep the phone's Wi-Fi radio out of power-save while mirroring. The old Cast screen
        // released MainActivity's lock when it paused, so small audio packets and video bursts
        // could be batched for up to a beacon interval on the uplink.
        runCatching { LowLatencyWifi.acquire(applicationContext, LOW_LATENCY_WIFI_HOLDER) }

        val longEdge = intent.getIntExtra(EXTRA_LONG_EDGE, 1920).let { if (it >= 1920) 1920 else 1280 }
        offeredResolution = Resolution(longEdge, longEdge * 9 / 16)
        // EXTRA_BITRATE_KBPS is in kilobits per second; the encoder and OFFER
        // take bits per second. Passing the raw value here once made the stream
        // run at 6-8 kbps (the "9-12 kbps" status) instead of 6-8 Mbps.
        val requestedKbps = intent.getIntExtra(EXTRA_BITRATE_KBPS, 0)
        bitrateBps = CastQuality.chromecastBitrateBps(
            longEdge = longEdge,
            bitrateKbps = requestedKbps.takeIf { it > 0 },
        )
        mirrorAudio = intent.getBooleanExtra(EXTRA_AUDIO, true) && hasAudioPermission()
        // 60 fps at 1080p is the smoothest mode the TV's built-in Cast receiver
        // decodes cleanly; 1440p/4K H.264 render black and HEVC/VP9 are rejected.
        frameRate = 60

        val audioFgs = mirrorAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (audioFgs) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        // A startForegroundService() caller expects startForeground within five
        // seconds, so claim the foreground before any validation or consent work.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Connecting to the TV…"),
            serviceTypes,
        )
        if (tvIp.isBlank() || resultData == null) {
            finishWithError("Missing screen-capture permission. Please try again.")
            return
        }

        val worker = HandlerThread("lgpower-chromecast-capture").apply { start() }
        captureThread = worker
        preCastPercent = null
        volumeGuardUntilMs = 0L
        CastAudioMonitor.reset()
        ChromecastController.publish(
            ChromecastController.Status(active = true, message = "Connecting to $tvName…"),
        )

        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "Could not obtain MediaProjection", e)
            null
        }
        if (mediaProjection == null) {
            finishWithError("Screen capture permission is no longer valid. Please try again.")
            return
        }
        projection = mediaProjection
        acquireWakeLock()

        val screen = ScreenCapture(mediaProjection, Handler(worker.looper))
        capture = screen

        sessionThread = Thread({ runSession(tvIp, tvName, mediaProjection) }, "lgpower-chromecast-session")
            .apply { isDaemon = true; start() }
    }

    private fun runSession(tvIp: String, tvName: String, mediaProjection: MediaProjection) {
        try {
            // Bind before any receiver socket exists (CONNECT to TCP 8009 below): Android
            // only routes sockets created after bindProcessToNetwork(). Done here rather
            // than in handleStart so the binder calls stay off the main thread.
            bindToLocalNetwork()
            Log.i(
                TAG,
                "Chromecast config: ${offeredResolution.width}x${offeredResolution.height}@$frameRate " +
                    "maxBitRate=$bitrateBps bps mirrorAudio=$mirrorAudio " +
                    "targetDelay=${TARGET_PLAYOUT_DELAY_MS}ms " +
                    "inFlightBudget=${Sender.inFlightBudgetMs(TARGET_PLAYOUT_DELAY_MS, 0)}ms " +
                    "localNetworkBound=$boundToWifi vpnActive=$localVpnActive " +
                    "wifiLowLatency=${LowLatencyWifi.isHeld}",
            )
            val audioAvailable = mirrorAudio &&
                AudioEncoderFrameSource.hasEncoder(MediaFormat.MIMETYPE_AUDIO_AAC)
            val config = SessionConfig(
                launchLadder = listOf(
                    LaunchRung(
                        app.castmirror.core.CastAppIds.ANDROID_MIRRORING_AUDIO_VIDEO,
                        OfferProfile.GMS_SYSTEM_MIRRORING,
                    ),
                ),
                // The single-rung GMS ladder cannot be narrowed by GET_APP_AVAILABILITY and GMS
                // itself never probes, so skip that round trip before LAUNCH.
                probeAppAvailability = false,
                targetDelayMs = TARGET_PLAYOUT_DELAY_MS,
                videoCodecs = listOf("h264"),
                audioCodecs = if (audioAvailable) listOf("aac") else null,
                audioBitRate = audioBitRate,
                resolutions = listOf(offeredResolution),
                maxFrameRate = frameRate.toString(),
                maxBitRate = bitrateBps,
                connectParams = ConnectParams.gms(
                    appPackage = packageName,
                    senderVersion = BuildConfig.VERSION_CODE.toString(),
                    deviceModel = Build.MODEL ?: "Android",
                    deviceProduct = Build.PRODUCT ?: "Android",
                    androidRelease = Build.VERSION.RELEASE ?: "Android",
                ),
                mediaTimeoutMs = 15_000,
            )
            val session = SessionController(
                host = tvIp,
                port = CAST_PORT,
                config = config,
                frameSourceProvider = ::createFrameSource,
            )
            controller = session
            session.addListener(object : SessionListener {
                override fun onStateChanged(from: SessionState, to: SessionState) {
                    if (to == SessionState.STOPPING) logSenderSummary(session, "stopping")
                    if (stopping.get()) return
                    Log.i(TAG, "state $from -> $to at ${sinceStartMs()}ms")
                    val message = when (to) {
                        SessionState.IDLE -> "Ready"
                        SessionState.CONNECTING -> "Connecting to $tvName…"
                        SessionState.CONNECTED -> "Connected. Starting the TV's cast receiver…"
                        SessionState.LAUNCHING -> "Starting Chromecast mirroring on the TV…"
                        SessionState.NEGOTIATING -> "Negotiating the video stream…"
                        SessionState.STREAMING -> "Casting ${offeredResolution.width}×${offeredResolution.height} at $frameRate fps"
                        SessionState.STOPPING -> "Stopping…"
                        SessionState.TERMINATED -> "Stopped"
                        SessionState.FAILED -> "Chromecast mirroring failed"
                    }
                    publish(active = to != SessionState.TERMINATED && to != SessionState.FAILED, message = message)
                }

                override fun onApplicationLaunched(appId: String, status: ReceiverStatus) {
                    val elapsed = sinceStartMs()
                    Log.i(TAG, "Launched receiver app $appId (${elapsed}ms since start)")
                    DiagLog.event("cast", "chromecast_launched", "app" to appId, "elapsed_ms" to elapsed)
                }

                override fun onReceiverVolume(volume: app.castmirror.core.cast.channel.ReceiverVolume) {
                    volume.level?.let { level ->
                        val percent = (level * 100.0).roundToInt().coerceIn(0, 100)
                        val expected = preCastPercent
                        if (expected != null && expected != percent &&
                            SystemClock.elapsedRealtime() < volumeGuardUntilMs
                        ) {
                            Log.i(
                                TAG,
                                "Ignoring transient receiver volume $percent% during launch (TV was $expected%)",
                            )
                            return
                        }
                        volumeBridge?.onTvVolumeChanged(percent)
                    }
                }

                override fun onNegotiated(answer: Answer, streams: List<NegotiatedStream>) {
                    val video = streams.firstOrNull { !it.isAudio }
                    video?.effectiveResolution?.let { res ->
                        offeredResolution = orientLandscape(res)
                    }
                    val elapsed = sinceStartMs()
                    val targetDelay = streams.firstOrNull()?.offerStream?.common?.targetDelayMs
                    val maxAudioDelay = answer.constraints?.audio?.maxDelayMs
                    val maxVideoDelay = answer.constraints?.video?.maxDelayMs
                    val extensions = answer.rtpExtensions.joinToString(";") { it.joinToString(",") }
                    val display = answer.display?.dimensions?.let { "${it.width}x${it.height}" } ?: "-"
                    Log.i(
                        TAG,
                        "Negotiated udp=${answer.udpPort} streams=" +
                            streams.joinToString { "${it.codecName}/${it.index}/${it.effectiveResolution}" } +
                            " targetDelay=${targetDelay}ms maxDelay=[audio=$maxAudioDelay video=$maxVideoDelay] " +
                            "rtpExtensions=[$extensions] display=$display (${elapsed}ms since start)",
                    )
                    DiagLog.event(
                        "cast", "chromecast_negotiated",
                        "elapsed_ms" to elapsed,
                        "udp" to answer.udpPort,
                        "target_delay_ms" to targetDelay,
                        "max_delay_audio_ms" to maxAudioDelay,
                        "max_delay_video_ms" to maxVideoDelay,
                        "rtp_ext" to extensions.ifEmpty { "-" },
                    )
                }

                override fun onFirstRtcp(delayMs: Long) {
                    Log.i(TAG, "First RTCP feedback ${delayMs}ms after streaming started")
                    DiagLog.event(
                        "cast", "chromecast_first_rtcp",
                        "delay_ms" to delayMs,
                        "elapsed_ms" to sinceStartMs(),
                    )
                }

                override fun onEnded(cause: Throwable?) {
                    if (stopping.get()) return
                    if (cause != null) {
                        finishWithError(friendlyError(tvIp, cause))
                    } else {
                        stopSession()
                    }
                }
            })

            // The Cast receiver reports its own volume (often 1.0) rather than the TV's master
            // volume, and the bridge must not mistake that for "TV is at 100%". Read the real
            // pre-cast level over SSAP in parallel with session bring-up: doing it sequentially
            // delayed LAUNCH by ~80 ms (up to the 6 s SSAP timeout on a slow TV), and the Cast
            // receiver does not touch TV master volume, so a read completing during or just after
            // launch still reflects the pre-cast level.
            val preCastVolume = AtomicReference<WebOsClient.VolumeState?>(null)
            val volumeReadDone = CountDownLatch(1)
            Thread({
                try {
                    preCastVolume.set(readTvVolume(tvIp))
                } finally {
                    volumeReadDone.countDown()
                }
            }, "lgpower-chromecast-tv-volume").apply { isDaemon = true; start() }

            session.start()
            logStartupTiming(session, sinceStartMs())
            startStatsLoop(session)

            volumeReadDone.await(SSAP_VOLUME_JOIN_MS, TimeUnit.MILLISECONDS)
            var preCastTv = preCastVolume.get()
            val receiverBefore = session.receiverVolume
            val fallbackLevel = receiverBefore?.level?.takeIf { it < 0.999 }
            var restoredPercent: Int? = preCastTv?.volume?.coerceIn(0, 100)
                ?: fallbackLevel?.let { (it * 100.0).roundToInt().coerceIn(0, 100) }
            preCastPercent = restoredPercent
            // If the pre-cast SSAP read failed, retry now: the Cast receiver
            // does not touch TV master volume, so this still reflects the
            // volume the user had before starting.
            if (preCastTv == null) {
                preCastTv = readTvVolume(tvIp)
                if (preCastTv != null) {
                    restoredPercent = preCastTv.volume.coerceIn(0, 100)
                    preCastPercent = restoredPercent
                }
            }
            val finalLevel = preCastTv?.let { it.volume / 100.0 } ?: fallbackLevel
            val finalMuted = preCastTv?.muted ?: receiverBefore?.muted
            if (finalLevel != null) {
                val ok = runCatching { session.setVolume(finalLevel, finalMuted) }.getOrDefault(false)
                volumeGuardUntilMs = SystemClock.elapsedRealtime() + 2_500L
                Log.i(
                    TAG,
                    "Pre-cast TV volume ${restoredPercent}% (muted=$finalMuted source=" +
                        "${if (preCastTv != null) "ssap" else "receiver"}); " +
                        "receiver now ${session.receiverVolume?.level}; restored=$ok",
                )
            } else {
                Log.w(
                    TAG,
                    "Could not determine pre-cast TV volume (SSAP=${preCastTv != null}, " +
                    "receiver=${receiverBefore?.level}); leaving TV volume alone",
                )
            }
            val volume = CastVolumeBridge(
                context = applicationContext,
                readTvPercent = {
                    restoredPercent
                        ?: session.receiverVolume?.level?.let { (it * 100.0).roundToInt().coerceIn(0, 100) }
                },
                setTvPercent = set@{ percent ->
                    val ok = session.setVolume(
                        CastVolumeMath.castLevelForTvPercent(percent),
                        muted = percent == 0,
                    )
                    if (ok) restoredPercent = percent
                    ok
                },
            )
            volumeBridge = volume
            volume.start(audioPathActive = audioSource != null)
            val audioNote = if (audioAvailable) " · AAC audio" else " · video only"
            publish(
                active = true,
                message = "Casting ${offeredResolution.width}×${offeredResolution.height} at $frameRate fps$audioNote",
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Chromecast session failed", e)
            finishWithError(friendlyError(tvIp, e))
        }
    }

    private fun createFrameSource(stream: NegotiatedStream): FrameSource {
        if (stream.isAudio) return createAudioFrameSource(stream)

        val encode = orientLandscape(stream.effectiveResolution ?: offeredResolution)
        val width = encode.width and EVEN_MASK
        val height = encode.height and EVEN_MASK
        val source = VideoEncoderFrameSource(
            codecName = stream.codecName,
            width = width,
            height = height,
            initialBitRate = bitrateBps,
            frameRate = frameRate,
            keyFrameIntervalSeconds = 1,
            rtpTimebase = stream.rtpTimebase,
            errorRecoveryMode = stream.profile.errorRecoveryMode,
        )
        encoder = source

        val (srcW, srcH) = currentDisplaySize().let { (w, h) ->
            if (w > 0 && h > 0) w to h else width to height
        }
        sourceWidth = srcW
        sourceHeight = srcH
        val comp = try {
            LetterboxCompositor(
                outputSurface = source.inputSurface,
                encodeWidth = width,
                encodeHeight = height,
                initialSourceWidth = srcW,
                initialSourceHeight = srcH,
            )
        } catch (e: Throwable) {
            runCatching { source.close() }
            encoder = null
            throw e
        }
        compositor = comp

        val screen = capture ?: throw IllegalStateException("Screen capture was released before negotiation finished")
        screen.start(comp.inputSurface, srcW, srcH) { reason ->
            Log.i(TAG, "Screen capture ended: $reason")
            Handler(Looper.getMainLooper()).post {
                finishWithError("Screen capture ended. Start casting again to continue.")
            }
        }
        registerDisplayListener()
        return source
    }

    private fun createAudioFrameSource(stream: NegotiatedStream): FrameSource {
        val mp = projection ?: return SilentFrameSource
        return try {
            val audioCapture = AudioPlaybackCapture(mp, sampleRate = stream.rtpTimebase.coerceAtLeast(8_000))
            audioCapture.start()
            audioStartedAtMs = SystemClock.elapsedRealtime()
            val source = AudioEncoderFrameSource(
                capture = audioCapture,
                codecName = stream.codecName,
                bitRate = audioBitRate,
                rtpTimebase = stream.rtpTimebase,
                adtsEnabled = true,
            )
            audioSource = source
            source
        } catch (e: Throwable) {
            Log.w(TAG, "Audio capture/encoder setup failed; continuing video-only", e)
            SilentFrameSource
        }
    }

    private fun startStatsLoop(session: SessionController) {
        val t = Thread({
            var lastFrames = 0L
            var lastBytes = 0L
            var lastMs = System.nanoTime() / 1_000_000L
            var windowStartMs = lastMs
            var windowFrames = 0L
            var windowBytes = 0L
            var windowAudioFrames = 0L
            var lastAudioFrames = audioSource?.snapshot()?.framesEmitted ?: 0L
            var lastStatsLogAtMs = lastMs
            while (!stopping.get() && session.state == SessionState.STREAMING) {
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (stopping.get()) return@Thread
                publishAudioStatus()
                val now = System.nanoTime() / 1_000_000L
                val snap = encoder?.snapshot()
                if (snap != null) {
                    val elapsed = (now - lastMs).coerceAtLeast(1)
                    val kbps = (snap.bytesEmitted - lastBytes) * 8 / elapsed
                    windowFrames += (snap.framesEmitted - lastFrames).coerceAtLeast(0)
                    windowBytes += (snap.bytesEmitted - lastBytes).coerceAtLeast(0)
                    lastFrames = snap.framesEmitted
                    lastBytes = snap.bytesEmitted
                    if (!stopping.get()) {
                        publish(
                            active = true,
                            message = "Casting ${offeredResolution.width}×${offeredResolution.height} at $frameRate fps" +
                                " · ${rateText(kbps)}" +
                                (if (audioSource != null) " · AAC audio" else " · video only"),
                        )
                    }
                }
                val audioSnap = audioSource?.snapshot()
                if (audioSnap != null) {
                    windowAudioFrames += (audioSnap.framesEmitted - lastAudioFrames).coerceAtLeast(0)
                    lastAudioFrames = audioSnap.framesEmitted
                }
                lastMs = now
                if (now - lastStatsLogAtMs >= SENDER_STATS_LOG_INTERVAL_MS) {
                    val windowMs = (now - windowStartMs).coerceAtLeast(1)
                    logSenderStats(session, now, windowMs, windowFrames, windowBytes, windowAudioFrames)
                    windowStartMs = now
                    windowFrames = 0L
                    windowBytes = 0L
                    windowAudioFrames = 0L
                    lastStatsLogAtMs = now
                }
            }
        }, "lgpower-chromecast-stats").apply { isDaemon = true; start() }
        statsThread = t
    }

    /** Publishes what the audio capture is actually receiving, for the Cast screen. */
    private fun publishAudioStatus() {
        val source = audioSource
        val now = SystemClock.elapsedRealtime()
        if (source == null) {
            CastAudioMonitor.publish(CastAudioMonitor.Status(active = false, updatedAtMs = now))
            return
        }
        val a = source.snapshot()
        CastAudioMonitor.publish(
            CastAudioMonitor.Status(
                active = true,
                source = "AAC-LC",
                pcmBytes = a.pcmBytesRead,
                peak = a.pcmPeak,
                framesSent = a.framesEmitted,
                audibleAtMs = a.lastAudibleAtMs,
                updatedAtMs = now,
            ),
        )
        // How far behind real time the capture/read/encode path is: elapsed wall time minus the
        // PCM duration actually read. Blocking 160 ms reads used to hold this near 160 ms; one
        // AAC-LC access unit (~21 ms) per read keeps it near the chunk duration.
        val pcmLagMs = if (audioStartedAtMs > 0L) {
            (now - audioStartedAtMs) - a.pcmBytesRead / AUDIO_CAPTURE_BYTES_PER_MS
        } else {
            -1L
        }
        if (now - lastAudioLogAtMs >= AUDIO_LOG_INTERVAL_MS) {
            lastAudioLogAtMs = now
            Log.i(
                TAG,
                "audio capture: pcmBytes=${a.pcmBytesRead} peak=${a.pcmPeak} " +
                    "framesSent=${a.framesEmitted} audibleAt=${a.lastAudibleAtMs} pcmLagMs=$pcmLagMs",
            )
        }
    }

    /** elapsedRealtime() - start dispatch, for startup/state log timestamps. */
    private fun sinceStartMs(): Long = SystemClock.elapsedRealtime() - sessionStartRealtimeMs

    /** Logs where the startup time went: connect, probe, launch, negotiate, capture, first RTCP. */
    private fun logStartupTiming(session: SessionController, streamingElapsedMs: Long) {
        val t = session.startupTiming()
        val polls = session.launchStatusPolls
        Log.i(
            TAG,
            "startup timing: total=${streamingElapsedMs}ms connect=${t.connectMs}ms " +
                "probe=${t.availabilityProbeMs}ms launchReq=${t.launchRequestMs}ms launch=${t.launchMs}ms " +
                "polls=$polls offerReq=${t.negotiateRequestMs}ms negotiate=${t.negotiateMs}ms " +
                "streaming=${t.streamingMs}ms firstRtcp=${t.firstFeedbackMs}ms",
        )
        DiagLog.event(
            "cast", "chromecast_startup",
            "total_ms" to streamingElapsedMs,
            "connect_ms" to t.connectMs,
            "probe_ms" to t.availabilityProbeMs,
            "launch_req_ms" to t.launchRequestMs,
            "launch_ms" to t.launchMs,
            "launch_polls" to polls,
            "offer_req_ms" to t.negotiateRequestMs,
            "negotiate_ms" to t.negotiateMs,
            "streaming_ms" to t.streamingMs,
            "first_rtcp_ms" to t.firstFeedbackMs,
        )
    }

    /**
     * Periodic sender diagnostics: one concise line to logcat every 5 s plus a matching app diag
     * event. No per-frame logging.
     */
    private fun logSenderStats(
        session: SessionController,
        nowMonoMs: Long,
        windowMs: Long,
        windowFrames: Long,
        windowBytes: Long,
        windowAudioFrames: Long,
    ) {
        val video = session.streams.firstOrNull { !it.isAudio }
        val audio = session.streams.firstOrNull { it.isAudio }
        val vs = video?.sender?.stats()
        val as_ = audio?.sender?.stats()
        val startedAt = session.startedAtMs
        fun at(t: Long): Long = if (startedAt == 0L || t == Sender.NEVER) -1L else t - startedAt
        val rtcpArrival = session.router?.lastRtcpArrivalMs ?: SenderPacketRouter.NEVER
        val rtcpAgeMs = if (rtcpArrival == SenderPacketRouter.NEVER) -1L else nowMonoMs - rtcpArrival
        val fps = windowFrames * 1000L / windowMs
        val kbps = windowBytes * 8L / windowMs
        val audioFps = windowAudioFrames * 1000L / windowMs
        val audioLagMs = audioPcmLagMs()
        val targetDelayMs = video?.sender?.targetPlayoutDelayMs ?: -1
        val videoLine = if (vs == null || video == null) {
            "video=-"
        } else {
            "video{targetDelay=${video.sender.targetPlayoutDelayMs}ms receiverPlayout=${vs.receiverPlayoutDelayMs}ms " +
                "rtt=${vs.roundTripTimeMs}ms fps=$fps kbps=$kbps checkpoint=${vs.checkpointFrameId} " +
                "lag=${vs.lastEnqueuedFrameId - vs.checkpointFrameId} inFlight=${vs.framesInFlight} " +
                "enq=${vs.framesEnqueued} dropped=${vs.framesDropped} retx=${vs.packetsRetransmitted} " +
                "kickstarts=${vs.kickstartsSent} loss=${vs.fractionLostNumerator}/256 " +
                "firstEnq=${at(vs.firstEnqueueTimeMs)}ms firstRtp=${at(vs.firstRtpSendTimeMs)}ms " +
                "capEnq=${vs.lastCaptureToEnqueueMs}ms enqRtp=${vs.lastEnqueueToRtpMs}ms}"
        }
        val audioLine = if (as_ == null || audio == null) {
            "audio=-"
        } else {
            "audio{targetDelay=${audio.sender.targetPlayoutDelayMs}ms receiverPlayout=${as_.receiverPlayoutDelayMs}ms " +
                "rtt=${as_.roundTripTimeMs}ms queue=${as_.framesInFlight} " +
                "lag=${as_.lastEnqueuedFrameId - as_.checkpointFrameId} enq=${as_.framesEnqueued} " +
                "fps=$audioFps pcmLag=${audioLagMs}ms dropped=${as_.framesDropped} " +
                "retx=${as_.packetsRetransmitted} kickstarts=${as_.kickstartsSent} " +
                "capEnq=${as_.lastCaptureToEnqueueMs}ms enqRtp=${as_.lastEnqueueToRtpMs}ms}"
        }
        Log.i(
            TAG,
            "sender stats: rtcpAge=${rtcpAgeMs}ms $videoLine $audioLine " +
                "pumpStalls=${session.backpressureStalls} pumpWaitMs=${session.backpressureWaitMs}",
        )
        DiagLog.event(
            "cast", "chromecast_stats",
            "target_delay_ms" to targetDelayMs,
            "receiver_playout_ms" to (vs?.receiverPlayoutDelayMs ?: -1),
            "video_rtt_ms" to (vs?.roundTripTimeMs ?: -1),
            "checkpoint_lag" to (vs?.let { it.lastEnqueuedFrameId - it.checkpointFrameId } ?: -1),
            "frames_enqueued" to (vs?.framesEnqueued ?: -1),
            "frames_dropped" to (vs?.framesDropped ?: -1),
            "retransmitted" to (vs?.packetsRetransmitted ?: -1),
            "kickstarts" to (vs?.kickstartsSent ?: -1),
            "fps" to fps,
            "kbps" to kbps,
            "video_capture_to_enqueue_ms" to (vs?.lastCaptureToEnqueueMs ?: -1),
            "video_enqueue_to_rtp_ms" to (vs?.lastEnqueueToRtpMs ?: -1),
            "audio_queue" to (as_?.framesInFlight ?: -1),
            "audio_pcm_lag_ms" to audioLagMs,
            "audio_rtt_ms" to (as_?.roundTripTimeMs ?: -1),
            "audio_capture_to_enqueue_ms" to (as_?.lastCaptureToEnqueueMs ?: -1),
            "audio_enqueue_to_rtp_ms" to (as_?.lastEnqueueToRtpMs ?: -1),
            "pump_stalls" to session.backpressureStalls,
            "pump_wait_ms" to session.backpressureWaitMs,
            "rtcp_age_ms" to rtcpAgeMs,
        )
    }

    /** One-line session summary logged as the session enters STOPPING (before streams are torn down). */
    private fun logSenderSummary(session: SessionController, reason: String) {
        val video = session.streams.firstOrNull { !it.isAudio } ?: return
        val audio = session.streams.firstOrNull { it.isAudio }
        val vs = video.sender.stats()
        val as_ = audio?.sender?.stats()
        val durationMs = if (session.startedAtMs > 0L) {
            System.nanoTime() / 1_000_000L - session.startedAtMs
        } else {
            -1L
        }
        Log.i(
            TAG,
            "sender summary ($reason): duration=${durationMs}ms targetDelay=${video.sender.targetPlayoutDelayMs}ms " +
                "video{enq=${vs.framesEnqueued} dropped=${vs.framesDropped} retx=${vs.packetsRetransmitted} " +
                "kickstarts=${vs.kickstartsSent} rtt=${vs.roundTripTimeMs}ms receiverPlayout=${vs.receiverPlayoutDelayMs}ms " +
                "loss=${vs.fractionLostNumerator}/256} " +
                "audio{enq=${as_?.framesEnqueued ?: -1} dropped=${as_?.framesDropped ?: -1} " +
                "queue=${as_?.framesInFlight ?: -1} pcmLag=${audioPcmLagMs()}ms} " +
                "pumpStalls=${session.backpressureStalls} pumpWaitMs=${session.backpressureWaitMs} " +
                "feedback=${session.feedbackCount}",
        )
        DiagLog.event(
            "cast", "chromecast_summary",
            "reason" to reason,
            "duration_ms" to durationMs,
            "target_delay_ms" to video.sender.targetPlayoutDelayMs,
            "frames_enqueued" to vs.framesEnqueued,
            "frames_dropped" to vs.framesDropped,
            "retransmitted" to vs.packetsRetransmitted,
            "kickstarts" to vs.kickstartsSent,
            "video_rtt_ms" to vs.roundTripTimeMs,
            "receiver_playout_ms" to vs.receiverPlayoutDelayMs,
            "audio_queue" to (as_?.framesInFlight ?: -1),
            "audio_pcm_lag_ms" to audioPcmLagMs(),
            "pump_stalls" to session.backpressureStalls,
            "pump_wait_ms" to session.backpressureWaitMs,
            "feedback" to session.feedbackCount,
        )
    }

    /** PCM read lag in milliseconds: elapsed capture time minus the PCM duration read so far. */
    private fun audioPcmLagMs(): Long {
        val source = audioSource ?: return -1L
        val started = audioStartedAtMs
        if (started <= 0L) return -1L
        val a = source.snapshot()
        return (SystemClock.elapsedRealtime() - started) - a.pcmBytesRead / AUDIO_CAPTURE_BYTES_PER_MS
    }

    private fun onConfigurationChanged() {
        val comp = compositor ?: return
        val (w, h) = currentDisplaySize()
        if (w <= 0 || h <= 0 || (w == sourceWidth && h == sourceHeight)) return
        sourceWidth = w
        sourceHeight = h
        comp.setSourceSize(w, h)
        capture?.resize(w, h)
        encoder?.requestKeyFrame(KeyFrameReason.ROTATION)
    }

    private fun registerDisplayListener() {
        val dm = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    Handler(Looper.getMainLooper()).post { onConfigurationChanged() }
                }
            }
        }
        runCatching { dm.registerDisplayListener(listener, Handler(Looper.getMainLooper())) }
            .onSuccess { displayListener = listener }
            .onFailure { Log.w(TAG, "Could not watch for rotation", it) }
    }

    private fun unregisterDisplayListener() {
        val dm = getSystemService(DisplayManager::class.java) ?: return
        displayListener?.let { runCatching { dm.unregisterDisplayListener(it) } }
        displayListener = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onConfigurationChanged()
    }

    private fun stopSession() {
        if (!stopping.compareAndSet(false, true)) return
        volumeBridge?.stop()
        volumeBridge = null
        statsThread?.interrupt()
        statsThread = null
        val screen = capture
        val comp = compositor
        val audio = audioSource
        val session = controller
        val worker = captureThread
        capture = null
        compositor = null
        audioSource = null
        controller = null
        encoder = null
        projection = null
        sessionThread = null
        unregisterDisplayListener()
        releaseWakeLock()
        unbindFromLocalNetwork()
        runCatching { LowLatencyWifi.release(LOW_LATENCY_WIFI_HOLDER) }

        CastAudioMonitor.reset()
        if (!ChromecastController.status.value.failed) {
            ChromecastController.publish(ChromecastController.Status())
        }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()

        Thread({
            runCatching { screen?.release() }
            runCatching { comp?.release() }
            runCatching { audio?.close() }
            runCatching { session?.stop() }
            runCatching { worker?.quitSafely() }
        }, "lgpower-chromecast-teardown").apply { isDaemon = true; start() }
    }

    private fun finishWithError(message: String) {
        ChromecastController.publish(
            ChromecastController.Status(active = false, message = message, failed = true),
        )
        if (stopping.get()) {
            // Already tearing down; still make sure the error reaches the UI.
            return
        }
        stopping.set(true)
        volumeBridge?.stop()
        volumeBridge = null
        statsThread?.interrupt()
        statsThread = null
        val screen = capture
        val comp = compositor
        val audio = audioSource
        val session = controller
        val worker = captureThread
        capture = null
        compositor = null
        audioSource = null
        controller = null
        encoder = null
        projection = null
        sessionThread = null
        CastAudioMonitor.reset()
        unregisterDisplayListener()
        releaseWakeLock()
        unbindFromLocalNetwork()
        runCatching { LowLatencyWifi.release(LOW_LATENCY_WIFI_HOLDER) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        Thread({
            runCatching { screen?.release() }
            runCatching { comp?.release() }
            runCatching { audio?.close() }
            runCatching { session?.stop() }
            runCatching { worker?.quitSafely() }
        }, "lgpower-chromecast-teardown").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    private fun publish(active: Boolean, message: String) {
        if (stopping.get()) return
        ChromecastController.publish(ChromecastController.Status(active = active, message = message))
        updateNotification(message)
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            NotificationManagerCompat.from(this).notify(
                NOTIFICATION_ID,
                buildNotification(text),
            )
        }
    }

    private fun buildNotification(detail: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, CastActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ChromecastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Casting to $serviceTvName")
            .setContentText(detail)
            .setContentIntent(contentIntent)
            .addAction(0, "Stop casting", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Screen casting",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shown while your phone is mirroring to the TV"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun bindToLocalNetwork() {
        val outcome = WifiNetworkResolver.bindProcessToLocalNetwork(applicationContext, TAG)
        boundToWifi = outcome.bound
        localVpnActive = outcome.vpnActive
    }

    /**
     * Reads the TV's real master volume through the webOS remote's SSAP
     * connection. The Cast receiver's own reported volume is not reliable
     * (it commonly reports 1.0 regardless of the TV's master level).
     */
    private fun readTvVolume(tvIp: String): WebOsClient.VolumeState? = runCatching {
        val client = WebOsClient(applicationContext)
        if (client.tvIp == tvIp) client.getVolume() else null
    }.onFailure { Log.w(TAG, "Could not read the TV's volume over SSAP", it) }.getOrNull()

    private fun unbindFromLocalNetwork() {
        if (!boundToWifi) return
        WifiNetworkResolver.unbindProcessFromLocalNetwork(applicationContext, TAG)
        boundToWifi = false
        localVpnActive = false
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun currentDisplaySize(): Pair<Int, Int> = try {
        val wm = getSystemService(WindowManager::class.java)
        val point = android.graphics.Point()
        wm.defaultDisplay.getRealSize(point)
        point.x to point.y
    } catch (e: Throwable) {
        Log.w(TAG, "Could not read display size", e)
        0 to 0
    }

    private fun orientLandscape(resolution: Resolution): Resolution =
        if (resolution.height > resolution.width) Resolution(resolution.height, resolution.width)
        else resolution

    private fun rateText(kbps: Long): String = if (kbps < 1_000) {
        "$kbps kbps"
    } else {
        "%.1f Mbps".format(kbps / 1000.0)
    }

    private fun friendlyError(tvIp: String, error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.toList()
        if (chain.any {
                it is UnknownHostException || it is ConnectException ||
                    it is NoRouteToHostException || it is SocketTimeoutException
            }
        ) {
            return "Couldn't reach the TV's Chromecast service at $tvIp. " +
                "Make sure the TV is on and reachable from this phone (same network or a routed VLAN)."
        }
        val message = chain.mapNotNull { it.message }.joinToString(" ")
        return when {
            message.contains("no RTCP", ignoreCase = true) ->
                "The TV accepted the stream but no video arrived. Check that the phone and TV are on the same network without client isolation."

            message.contains("rejected the OFFER", ignoreCase = true) ->
                "The TV refused the screen-mirroring offer. Make sure Chromecast is enabled on the TV, then try again."

            message.contains("could not launch", ignoreCase = true) ||
                message.contains("LAUNCH_ERROR", ignoreCase = true) ||
                message.contains("NOT_FOUND", ignoreCase = true) ->
                "The TV didn't start its Chromecast mirroring receiver. Make sure Chromecast is enabled on the TV."

            message.contains("SSL", ignoreCase = true) ||
                message.contains("handshake", ignoreCase = true) ->
                "Couldn't open a secure control connection to the TV's Cast receiver at $tvIp."

            else -> error.message?.ifBlank { null } ?: "Chromecast mirroring failed."
        }
    }

    private object SilentFrameSource : FrameSource {
        override fun nextFrame(timeoutMs: Long, nextFrameId: Int): app.castmirror.core.cast.streaming.EncodedFrame? {
            runCatching { Thread.sleep(timeoutMs.coerceAtMost(100L)) }
            return null
        }
    }

    companion object {
        private const val TAG = "ChromecastService"
        private const val CAST_PORT = 8009
        private const val CHANNEL_ID = "cast_session"
        private const val NOTIFICATION_ID = 4202
        private const val WAKE_LOCK_TAG = "lgpower:chromecast"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val EVEN_MASK = 1.inv()
        private const val AUDIO_LOG_INTERVAL_MS = 5_000L
        private const val SENDER_STATS_LOG_INTERVAL_MS = 5_000L

        /** Holder name for the shared [LowLatencyWifi] lock. */
        private const val LOW_LATENCY_WIFI_HOLDER = "chromecast"

        /** How long to wait for the overlapped pre-cast SSAP volume read after streaming starts. */
        private const val SSAP_VOLUME_JOIN_MS = 1_500L

        /**
         * End-to-end playout delay offered to the Cast receiver, in milliseconds.
         *
         * GMS's own system-mirroring preset offers 100 ms; this 40 ms offer removes 60 ms of
         * receiver buffering from the mirroring path. Verified against the G4's built-in receiver
         * (app `674A0243`) with 1080p60 H.264 + AAC-LC: an OFFER of 100, 60 or 40 ms makes the
         * receiver report `receiverPlayout` 100, 60 or 40 ms respectively in its RTCP Cast
         * feedback for **both** audio and video, and the 60/40 ms runs decoded with 0 errMbs (only
         * a start-up video underrun while the decoder opens). A separate 17 Mbps/host-fixture
         * probe at 40/60/30 ms also came back receiver-exact with 1 start-up underrun and 0 errMbs
         * (the 24 Mbps full-motion fixture is too heavy to judge any offer by; it underran at
         * every delay).
         *
         * 40 ms is the lowest value with a positive sender margin at 60 fps: two frames are
         * 33 ms, which is now the in-flight floor in `Sender.inFlightBudgetMs()` (the old 66 ms
         * floor exceeded the whole playout window and let the pacer queue frames past their
         * deadline). 30 ms would leave less than two frames for capture (14–19 ms), enqueue→RTP
         * (3–9 ms), LAN RTT (4–7 ms) and retransmits, so 40 ms is the safe floor. Adaptive playout
         * (`adaptive_playout_delay`) stays offered so the receiver can still add delay if the
         * link jitters. Both offers use this one constant via [SessionConfig.targetDelayMs],
         * so audio and video stay lip-synced.
         */
        const val TARGET_PLAYOUT_DELAY_MS = 40

        /**
         * Bytes/second of the Chromecast audio capture (48 kHz stereo PCM16) per millisecond:
         * 48 000 * 2 channels * 2 bytes / 1000. Used only for the PCM read-lag diagnostic.
         */
        private const val AUDIO_CAPTURE_BYTES_PER_MS = 192L

        const val ACTION_START = "com.nic.lgpower.cast.CHROMECAST_START"
        const val ACTION_STOP = "com.nic.lgpower.cast.CHROMECAST_STOP"
        const val EXTRA_TV_IP = "chromecast_tv_ip"
        const val EXTRA_TV_NAME = "chromecast_tv_name"
        const val EXTRA_RESULT_CODE = "chromecast_result_code"
        const val EXTRA_RESULT_DATA = "chromecast_result_data"
        const val EXTRA_LONG_EDGE = "chromecast_long_edge"
        const val EXTRA_BITRATE_KBPS = "chromecast_bitrate_kbps"
        const val EXTRA_AUDIO = "chromecast_audio"

        fun start(
            context: Context,
            tvIp: String,
            tvName: String,
            resultCode: Int,
            resultData: Intent,
            longEdge: Int = 1920,
            bitrateKbps: Int = 0,
            audio: Boolean = true,
        ) {
            val intent = Intent(context, ChromecastService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TV_IP, tvIp)
                .putExtra(EXTRA_TV_NAME, tvName)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
                .putExtra(EXTRA_LONG_EDGE, longEdge)
                .putExtra(EXTRA_BITRATE_KBPS, bitrateKbps)
                .putExtra(EXTRA_AUDIO, audio)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, ChromecastService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
