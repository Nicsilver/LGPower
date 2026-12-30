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
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.discovery.WifiNetworkResolver
import com.henry.kite.airplay.pairing.PairingException
import com.henry.kite.airplay.pairing.TlvError
import com.henry.kite.airplay.session.MirrorSession
import com.henry.kite.airplay.session.SessionState
import com.henry.kite.airplay.session.VideoCanvas
import com.henry.kite.capture.AirPlayEldEncoder
import com.henry.kite.capture.AudioCodecSupport
import com.henry.kite.capture.AudioFrameSource
import com.henry.kite.capture.PlaybackActivity
import com.henry.kite.capture.ScreenEncoder
import com.henry.kite.capture.VideoFormat
import com.nic.lgpower.CastActivity
import com.nic.lgpower.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors

/**
 * Runs one native AirPlay mirroring session in the foreground.
 *
 * The TV is the AirPlay receiver: LGPower captures the screen and internal app
 * audio, encodes them, and speaks the AirPlay mirroring protocol directly to
 * the TV's receiver on port 7000. No browser, cast receiver app or root access
 * is involved on the TV.
 */
class CastService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * AirPlay audio is captured and sent on its own urgent-audio thread. With a
     * 30 Mbps HEVC video encode running, Dispatchers.Default can schedule the
     * audio collector late; each late 10.9 ms ELD frame is a gap at the TV.
     */
    private val audioSendExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kite-airplay-audio-send").apply {
            isDaemon = true
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
    }
    private val audioSendDispatcher = audioSendExecutor.asCoroutineDispatcher()
    @Volatile private var serviceTvName: String = "TV"

    /**
     * Everything one runSession owns. A new start never overwrites the previous
     * session's fields: the old runtime is cancelled, torn down (sending its
     * TEARDOWN) and joined before the new session connects. That makes rapid
     * stop -> start reliable instead of letting the old cleanup close the new
     * session's sockets/projection.
     */
    private class SessionRuntime(val generation: Long) {
        var sessionJob: Job? = null
        var audioJob: Job? = null
        var metricJob: Job? = null
        var volumePollJob: Job? = null
        var stateJob: Job? = null
        var wakeLock: PowerManager.WakeLock? = null
        var projection: MediaProjection? = null
        var encoder: ScreenEncoder? = null
        var audioEncoder: AudioFrameSource? = null
        /** Verified AAC-ELD encoders for this cast, in hardware-first order. */
        var eldEncoders: List<AirPlayEldEncoder> = emptyList()
        var session: MirrorSession? = null
        var volumeBridge: CastVolumeBridge? = null
        var boundToWifi = false
        var audioActivity = PlaybackActivity()
        @Volatile var audioFramesSent = 0L
        @Volatile var lastAudioLogAtMs = 0L
        @Volatile var stopping = false
        @Volatile var audioStatusActive = false
    }

    private var runtime: SessionRuntime? = null
    private var generation = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopMirroring()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        val tvIp = intent.getStringExtra(EXTRA_TV_IP).orEmpty()
        val tvName = intent.getStringExtra(EXTRA_TV_NAME).orEmpty().ifBlank { "TV" }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (tvIp.isBlank() || resultData == null) {
            publish(SessionState.Failed(null, "Missing screen-capture permission. Please try again."))
            stopSelf()
            return
        }
        serviceTvName = tvName
        CastAudioMonitor.reset()

        val audio = hasAudioPermission()
        val serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (audio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(tvName, "Connecting to the TV…"),
            serviceTypes,
        )

        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "Could not obtain MediaProjection", e)
            null
        }
        if (mediaProjection == null) {
            publish(SessionState.Failed(null, "Screen capture permission is no longer valid. Please try again."))
            stopSelf()
            return
        }
        val newRuntime = SessionRuntime(++generation)
        newRuntime.projection = mediaProjection
        acquireWakeLock(newRuntime)
        val previous = synchronized(this) {
            runtime.also { runtime = newRuntime }
        }

        val quality = intent.getStringExtra(EXTRA_QUALITY) ?: CastQuality.AIRPLAY_QUALITY_BEST
        newRuntime.sessionJob = scope.launch {
            if (previous != null && previous !== newRuntime) {
                Log.i(TAG, "New cast requested; shutting down previous session first")
                previous.stopping = true
                previous.sessionJob?.cancel()
                // Close its sockets first so a blocked RTSP read unblocks promptly,
                // then wait for its coroutine to finish its TEARDOWN/cleanup.
                runCatching { cleanupRuntime(previous) }
                withTimeoutOrNull(PREVIOUS_SESSION_JOIN_MS) { previous.sessionJob?.join() }
                if (runtime !== newRuntime) return@launch
            }
            runSession(newRuntime, tvIp, tvName, mediaProjection, audio, quality)
        }
    }

    private suspend fun runSession(
        rt: SessionRuntime,
        tvIp: String,
        tvName: String,
        mediaProjection: MediaProjection,
        audioAllowed: Boolean,
        quality: String,
    ) {
        var receiver: AirPlayReceiver? = null
        try {
            if (runtime !== rt) return
            publish(rt, SessionState.Connecting(placeholderReceiver(tvIp, tvName)))

            // A phone with a VPN can otherwise send the AirPlay sockets through
            // the tunnel, where the TV never sees them. Bind this process to the
            // local Wi-Fi/Ethernet network for the session and undo it afterwards.
            // This must happen BEFORE the receiver probe below: Android only
            // binds sockets created after bindProcessToNetwork(). If a secure
            // (non-bypassable) VPN blocks the binding, the helper logs the exact
            // reason and the session continues over the VPN's route as before.
            rt.boundToWifi = WifiNetworkResolver
                .bindProcessToLocalNetwork(applicationContext, TAG).bound

            val probed = CastReceiverProbe.probe(tvIp, tvName)
            receiver = probed
            publish(rt, SessionState.Connecting(probed))

            val metrics = currentDisplayMetrics()
            val maxLongEdge = CastQuality.airplayMaxLongEdge(quality)
            val bitRateOverride = CastQuality.airplayBitrateBps(quality)
            val requested = VideoFormat.forDisplay(
                displayWidth = metrics.widthPixels,
                displayHeight = metrics.heightPixels,
                maxLongEdge = maxLongEdge,
                frameRate = CastQuality.AIRPLAY_FRAME_RATE,
                bitRate = bitRateOverride,
            )
            Log.i(
                TAG,
                "AirPlay quality=$quality source=${metrics.widthPixels}x${metrics.heightPixels} " +
                    "requested=${requested.width}x${requested.height} " +
                    "fps=${requested.frameRate} bitrate=${requested.bitRate / 1000}kbps maxLongEdge=$maxLongEdge",
            )
            var capture = MirrorVideoCapture(requested, hevc = false)

            prepareAirPlayAudio(audioAllowed, rt)
            val mirrorSession = MirrorSession(
                receiver = probed,
                credentialStore = SharedPrefsCredentialStore(applicationContext),
                clientName = deviceName(),
                // Enables the receiver's volume control (GET/SET_PARAMETER on
                // the audio stream), which the phone-volume bridge uses. LG
                // preserves its current level when the session opens.
                allowAudioFeedback = true,
                // Deliberately NOT rt.boundToWifi: that flag only says this phone's
                // process was bound to Wi-Fi so sockets bypass a VPN. `wirelessNetwork`
                // selects the WIFI playout profile (170 ms audio / 100 ms video),
                // which is a receiver-link hint (a TV reached over Wi-Fi), not a
                // statement about the phone's routing. Passing the bind result here
                // would make AirPlay 85 ms slower as soon as the bind starts working.
                // The LG G4 uses the legacy HAP path where MirrorPlayout is not
                // applied at all; keep NORMAL for modern receivers until a real
                // receiver-side link hint is available.
                wirelessNetwork = false,
            )
            rt.session = mirrorSession
            mirrorSession.onConnectionLost = { error ->
                if (!rt.stopping && runtime === rt) {
                    publish(rt, SessionState.Failed(probed, friendlyError(tvIp, error), error))
                    rt.sessionJob?.cancel()
                }
            }
            rt.stateJob = scope.launch {
                mirrorSession.state.collect { state ->
                    if (rt.stopping || runtime !== rt) return@collect
                    val shown = if (state is SessionState.Failed) {
                        state.copy(reason = friendlyError(tvIp, state.cause ?: Exception(state.reason)))
                    } else {
                        state
                    }
                    publish(rt, shown)
                }
            }

            val stream = mirrorSession.connect(
                width = requested.width,
                height = requested.height,
                frameRate = requested.frameRate,
                pinProvider = { CastController.requestPin(probed) },
                passwordProvider = { CastController.requestPassword(probed) },
                videoEnabled = true,
                selectCanvas = { capabilities ->
                    capture = selectMirrorVideo(requested, capabilities, bitRateOverride = bitRateOverride)
                    Log.i(
                        TAG,
                        "AirPlay canvas: receiver avc=${capabilities.avc} hevc=${capabilities.hevc} " +
                            "-> ${capture.format.width}x${capture.format.height} hevc=${capture.hevc}",
                    )
                    VideoCanvas(capture.format.width, capture.format.height)
                },
            )
            val format = capture.format
            Log.i(
                TAG,
                "Mirroring ${format.width}x${format.height}@${format.frameRate} " +
                    "to ${probed.name} (hevc=${capture.hevc}, stream=${stream != null})",
            )

            val screenEncoder = ScreenEncoder(
                context = this,
                projection = mediaProjection,
                format = format,
                maxLongEdge = maxLongEdge,
                bitRateOverride = bitRateOverride,
                hevc = capture.hevc,
                // AirPlay receivers expect full-range video like an iPhone;
                // Main/CABAC compresses better than Baseline at 16 Mbps.
                fullRange = true,
                avcMainProfile = true,
            ).also { codec ->
                codec.onFormatChanged = { updated ->
                    mirrorSession.updateVideoFormat(updated.width, updated.height, updated.frameRate)
                }
            }
            rt.encoder = screenEncoder

            // Internal playback capture is policy-limited by Android: apps
            // that opt out (and DRM audio) simply stay silent while video
            // continues. AirPlay mirroring audio is AAC-ELD only: ALAC was
            // removed because LG's receiver accepts it but plays it silently,
            // and no ALAC encoder is shipped. Encoders were resolved before
            // SETUP in hardware-first order; a runtime create/start failure
            // falls back to the next candidate (bundled FDK), and if none works
            // the cast continues video-only.
            val audio = if (
                audioAllowed &&
                (mirrorSession.modernAudio != null || mirrorSession.audioStream != null)
            ) {
                if (rt.eldEncoders.isEmpty()) {
                    Log.w(TAG, "No AAC-ELD encoder available; casting video only (ALAC is not used)")
                    null
                } else {
                    AudioCodecSupport.airPlayAudioSource(
                        encoders = rt.eldEncoders,
                        projection = mediaProjection,
                        onSelected = { encoder ->
                            Log.i(TAG, "AirPlay audio encoder active: ${encoder.label}")
                            runCatching { DiagLog.event("audio", "encoder_selected", "path" to encoder.label) }
                        },
                        onFallback = { failed, next, error ->
                            Log.w(
                                TAG,
                                "Audio encoder ${failed.label} failed to start; falling back to ${next.label}",
                                error,
                            )
                            runCatching {
                                DiagLog.event("audio", "encoder_fallback", "from" to failed.label, "to" to next.label)
                            }
                        },
                    )
                }
            } else {
                null
            }
            rt.audioEncoder = audio
            if (audio != null) {
                Log.i(
                    TAG,
                    "Audio source: ${mirrorSession.audioCodec} (encoder order=" +
                        rt.eldEncoders.joinToString(" -> ") { it.label } + ")",
                )
            }
            rt.audioJob = audio?.let { source ->
                scope.launch(audioSendDispatcher) { pumpAudio(rt, source, mirrorSession) }
            }

            // Phone volume keys -> TV, and mute the phone's media stream while
            // the session is live. Only mute when audio is actually being sent,
            // so a video-only cast does not silence the phone with nothing on TV.
            val volume = CastVolumeBridge(
                context = applicationContext,
                readTvPercent = {
                    mirrorSession.receiverVolume?.levelDb?.let(CastVolumeMath::airPlayDbToTvPercent)
                },
                setTvPercent = set@{ percent ->
                    val control = mirrorSession.receiverVolume ?: return@set false
                    control.setLevel(CastVolumeMath.airPlayDbForTvPercent(percent))
                },
            )
            rt.volumeBridge = volume
            volume.start(audioPathActive = audio != null)
            // TV-originated volume changes: LG pushes them on the event channel
            // (wired through MirrorSession), with a slow GET_PARAMETER poll as a
            // fallback when the receiver has no event channel or an event is lost.
            mirrorSession.onReceiverVolumeChanged = { percent ->
                rt.volumeBridge?.onTvVolumeChanged(percent)
            }
            rt.volumePollJob = scope.launch {
                while (isActive) {
                    delay(VOLUME_POLL_INTERVAL_MS)
                    if (runtime !== rt || rt.stopping) break
                    val db = runCatching { mirrorSession.refreshReceiverVolume() }.getOrNull() ?: continue
                    val percent = CastVolumeMath.airPlayDbToTvPercent(db)
                    rt.volumeBridge?.onTvVolumeChanged(percent)
                }
            }

            rt.metricJob = scope.launch {
                while (isActive) {
                    delay(STATS_INTERVAL_MS)
                    mirrorSession.refreshStatistics()
                    publishAudioStatus(rt, rt.audioEncoder != null)
                }
            }

            if (stream != null) {
                pumpMirrorVideo(screenEncoder, stream, format, automaticRate = true)
            } else {
                delay(Long.MAX_VALUE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Cast session failed", e)
            if (e is PairingException && (e.repairRequired || e.message?.contains("re-pairing", ignoreCase = true) == true)) {
                // Drop rejected credentials so the next attempt can pair with a fresh TV code.
                runCatching {
                    SharedPrefsCredentialStore(applicationContext).forgetReceiver(receiver?.deviceId.orEmpty())
                }
            }
            if (!rt.stopping && runtime === rt && CastController.state.value !is SessionState.Failed) {
                publish(rt, SessionState.Failed(receiver, friendlyError(tvIp, e), e))
            }
        } finally {
            rt.audioJob?.cancel()
            rt.audioJob = null
            rt.metricJob?.cancel()
            rt.metricJob = null
            rt.volumePollJob?.cancel()
            rt.volumePollJob = null
            rt.stateJob?.cancel()
            rt.stateJob = null
            finishRuntime(rt)
        }
    }

    private suspend fun pumpAudio(
        rt: SessionRuntime,
        encoder: AudioFrameSource,
        session: MirrorSession,
    ) {
        val activity = rt.audioActivity
        try {
            val modern = session.modernAudio
            val legacy = session.audioStream
            if (modern != null) {
                encoder.frames(activity).collect { frame ->
                    if (!frame.isCodecConfig) {
                        modern.sendDataFrame(
                            frame.data,
                            frame.capturedAtNanos ?: System.nanoTime(),
                            frame.samplePosition,
                        )
                        rt.audioFramesSent++
                    }
                }
                return
            }
            if (legacy != null) {
                legacy.sendPrimingPackets()
                encoder.frames(activity).collect { frame ->
                    if (!frame.isCodecConfig) {
                        legacy.sendAudioFrame(frame.data)
                        rt.audioFramesSent++
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Audio pump stopped with an error", e)
            publishAudioStatus(rt, active = false)
        }
    }

    /** Publishes PCM level/byte counters so the Cast screen can distinguish silence from sound. */
    private fun publishAudioStatus(rt: SessionRuntime, active: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!active || rt.audioEncoder == null || runtime !== rt) {
            CastAudioMonitor.publish(CastAudioMonitor.Status(active = false, updatedAtMs = now))
            return
        }
        val activity = rt.audioActivity
        CastAudioMonitor.publish(
            CastAudioMonitor.Status(
                active = true,
                source = rt.session?.audioCodec?.name ?: "AUDIO",
                pcmBytes = activity.pcmBytes,
                peak = activity.peak,
                framesSent = rt.audioFramesSent,
                audibleAtMs = activity.lastAudibleAtMs,
                updatedAtMs = now,
            ),
        )
        if (now - rt.lastAudioLogAtMs >= AUDIO_LOG_INTERVAL_MS) {
            rt.lastAudioLogAtMs = now
            Log.i(
                TAG,
                "audio capture: pcmBytes=${activity.pcmBytes} peak=${activity.peak} " +
                    "framesSent=${rt.audioFramesSent} audibleAt=${activity.lastAudibleAtMs}",
            )
        }
    }

    /**
     * Resolves the AirPlay AAC-ELD encoder order before SETUP:
     *  1. verified hardware MediaCodec AAC-ELD;
     *  2. bundled software FDK AAC-ELD;
     *  3. verified software MediaCodec AAC-ELD only when FDK is unavailable.
     *
     * The obsolete `airplay_audio_codec` picker pref is deleted on the next
     * cast: every old value (auto/alac/aac_eld) now means AAC-ELD only, and
     * ALAC is never negotiated. An empty list means the cast runs video-only.
     */
    private fun prepareAirPlayAudio(audioAllowed: Boolean, rt: SessionRuntime) {
        val prefs = getSharedPreferences("cast", MODE_PRIVATE)
        val stale = prefs.getString(AirPlayAudioPrefs.KEY, null)
        if (AirPlayAudioPrefs.shouldRemove(stale)) {
            prefs.edit().remove(AirPlayAudioPrefs.KEY).apply()
            val detail = if (AirPlayAudioPrefs.isLegacyChoice(stale)) "legacy choice ignored" else "value ignored"
            Log.i(TAG, "Removed obsolete ${AirPlayAudioPrefs.KEY}=$stale ($detail); ${AirPlayAudioPrefs.POLICY}")
        }
        if (!audioAllowed) {
            Log.i(TAG, "Audio permission not granted; casting video only (no ALAC fallback)")
            return
        }
        val encoders = runCatching { AudioCodecSupport.findAirPlayEldEncoders() }
            .onFailure { Log.w(TAG, "AAC-ELD encoder probe failed", it) }
            .getOrDefault(emptyList())
        rt.eldEncoders = encoders
        if (encoders.isEmpty()) {
            Log.w(
                TAG,
                "No AAC-ELD encoder (verified hardware or bundled FDK) available; " +
                    "casting video only (ALAC is not used)",
            )
        } else {
            Log.i(TAG, "AirPlay audio encoder order: " + encoders.joinToString(" -> ") { it.label })
        }
    }

    private fun stopMirroring() {
        val rt = synchronized(this) { runtime }
        CastAudioMonitor.reset()
        CastController.publish(SessionState.Idle)
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
        if (rt == null) {
            stopSelf()
            return
        }
        rt.stopping = true
        rt.sessionJob?.cancel()
        // Tear down (and send TEARDOWN) off the main thread. The runSession
        // finally also calls finishRuntime(); both paths are idempotent.
        scope.launch(Dispatchers.IO) { finishRuntime(rt) }
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { audioSendExecutor.shutdownNow() }
        val rt = synchronized(this) {
            runtime.also { runtime = null }
        }
        if (rt != null) {
            rt.stopping = true
            rt.sessionJob?.cancel()
            cleanupRuntime(rt)
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    /** Releases every resource owned by [rt]. Safe to call more than once. */
    @Synchronized
    private fun cleanupRuntime(rt: SessionRuntime) {
        rt.audioJob?.cancel()
        rt.audioJob = null
        rt.metricJob?.cancel()
        rt.metricJob = null
        rt.volumePollJob?.cancel()
        rt.volumePollJob = null
        rt.stateJob?.cancel()
        rt.stateJob = null
        runCatching { rt.volumeBridge?.stop() }
        rt.volumeBridge = null
        runCatching { rt.encoder?.close() }
        rt.encoder = null
        runCatching { rt.audioEncoder?.close() }
        rt.audioEncoder = null
        // Closing the session writes TEARDOWN and closes the control socket,
        // which also unblocks any in-flight RTSP read.
        runCatching { rt.session?.close() }
        rt.session = null
        runCatching { rt.projection?.stop() }
        rt.projection = null
        if (runtime === rt || runtime == null) CastAudioMonitor.reset()
        releaseWakeLock(rt)
        if (rt.boundToWifi) {
            WifiNetworkResolver.unbindProcessFromLocalNetwork(applicationContext, TAG)
            rt.boundToWifi = false
        }
    }

    /** Cleans up [rt]; if it is still the active session, stops the service. */
    private fun finishRuntime(rt: SessionRuntime) {
        cleanupRuntime(rt)
        val wasCurrent = synchronized(this) {
            if (runtime === rt) {
                runtime = null
                true
            } else {
                false
            }
        }
        if (wasCurrent) {
            CastAudioMonitor.reset()
            stopSelf()
        }
    }

    private fun publish(rt: SessionRuntime, state: SessionState) {
        if (runtime !== rt) return
        CastController.publish(state)
        if (!rt.stopping) updateNotification(state)
    }

    private fun publish(state: SessionState) {
        CastController.publish(state)
        updateNotification(state)
    }

    private fun updateNotification(state: SessionState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            NotificationManagerCompat.from(this).notify(
                NOTIFICATION_ID,
                buildNotification(serviceTvName, notificationText(state)),
            )
        }
    }

    private fun notificationText(state: SessionState): String = when (state) {
        is SessionState.Connecting -> "Connecting to the TV…"
        is SessionState.SettingUp -> "Setting up the stream…"
        is SessionState.Pairing -> "Pairing with the TV…"
        is SessionState.AwaitingPin -> "Enter the code shown on the TV"
        is SessionState.AwaitingPassword -> "Enter the TV's AirPlay password"
        is SessionState.Mirroring ->
            "${state.width}×${state.height} @ ${state.frameRate} fps · ${rateText(state.kilobitsPerSecond)}"
        is SessionState.StreamingAudio -> rateText(state.kilobitsPerSecond)
        is SessionState.Failed -> "Cast failed — tap for details"
        SessionState.Idle -> "Ready"
    }

    private fun rateText(kilobitsPerSecond: Long): String = if (kilobitsPerSecond < 1_000) {
        "$kilobitsPerSecond kbps"
    } else {
        "%.1f Mbps".format(kilobitsPerSecond / 1000.0)
    }

    private fun buildNotification(tvName: String, detail: String): Notification {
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
            Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Casting to $tvName")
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
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Screen casting",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shown while your phone is mirroring to the TV"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock(rt: SessionRuntime) {
        val power = getSystemService(PowerManager::class.java)
        rt.wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock(rt: SessionRuntime) {
        runCatching { rt.wakeLock?.takeIf { it.isHeld }?.release() }
        rt.wakeLock = null
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, "device_name") ?: Build.MODEL ?: "Android"

    @Suppress("DEPRECATION")
    private fun currentDisplayMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val window = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = window.currentWindowMetrics.bounds
            metrics.apply {
                widthPixels = bounds.width()
                heightPixels = bounds.height()
                densityDpi = resources.configuration.densityDpi
            }
        } else {
            window.defaultDisplay.getRealMetrics(metrics)
            metrics
        }
    }

    private fun placeholderReceiver(tvIp: String, tvName: String): AirPlayReceiver {
        val address = runCatching { InetAddress.getByName(tvIp) }.getOrNull()
            ?: InetAddress.getLoopbackAddress()
        return AirPlayReceiver(
            name = tvName,
            address = address,
            port = CastReceiverProbe.AIRPLAY_PORT,
            deviceId = null,
            model = null,
            sourceVersion = null,
            publicIdentifier = null,
            publicKeyHex = null,
            features = FeatureFlags(0L),
        )
    }

    private fun friendlyError(tvIp: String, error: Throwable): String = when (error) {
        is SocketTimeoutException ->
            "Couldn't reach the TV's AirPlay receiver at $tvIp. Make sure the TV is on and on the same " +
                "network, then try again. If the TV's AirPlay setting was turned off (for example by an older " +
                "version of this app), turn AirPlay back on in the TV's AirPlay settings."

        is UnknownHostException, is ConnectException, is NoRouteToHostException ->
            "Couldn't reach the TV's AirPlay receiver at $tvIp. Make sure the TV is on and reachable from this " +
                "phone (same network or a routed VLAN)."

        is PairingException -> when {
            error.message?.contains("cancelled", ignoreCase = true) == true -> "AirPlay pairing was cancelled."
            error.tlvError == TlvError.BACKOFF ->
                "The TV is throttling pairing attempts. Toggle AirPlay off and on in the TV's settings (or wait about 30 minutes), then try again."
            error.repairRequired || error.message?.contains("re-pairing", ignoreCase = true) == true ->
                "The saved AirPlay pairing was rejected. Try again and enter the new code shown on the TV."
            else -> error.message ?: "AirPlay pairing failed."
        }

        is IOException -> if (error.message?.contains("403") == true) {
            "The TV's AirPlay receiver refused the connection. Make sure AirPlay is enabled on the TV, then try again."
        } else {
            "Couldn't open the AirPlay connection to $tvIp. Make sure the TV is on and AirPlay is available."
        }
        else -> error.message ?: "Casting failed."
    }

    companion object {
        private const val TAG = "CastService"
        private const val CHANNEL_ID = "cast_session"
        private const val NOTIFICATION_ID = 4201
        private const val WAKE_LOCK_TAG = "lgpower:cast"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        /** How long a new start waits for the previous session's teardown to finish. */
        private const val PREVIOUS_SESSION_JOIN_MS = 3_000L
        private const val STATS_INTERVAL_MS = 1_000L
        private const val AUDIO_LOG_INTERVAL_MS = 5_000L
        private const val VOLUME_POLL_INTERVAL_MS = 2_000L

        const val ACTION_START = "com.nic.lgpower.cast.START"
        const val ACTION_STOP = "com.nic.lgpower.cast.STOP"
        const val EXTRA_TV_IP = "cast_tv_ip"
        const val EXTRA_TV_NAME = "cast_tv_name"
        const val EXTRA_RESULT_CODE = "cast_result_code"
        const val EXTRA_RESULT_DATA = "cast_result_data"
        const val EXTRA_QUALITY = "airplay_quality"

        fun start(
            context: Context,
            tvIp: String,
            tvName: String,
            resultCode: Int,
            resultData: Intent,
            quality: String = CastQuality.AIRPLAY_QUALITY_BEST,
        ) {
            val intent = Intent(context, CastService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TV_IP, tvIp)
                .putExtra(EXTRA_TV_NAME, tvName)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
                .putExtra(EXTRA_QUALITY, quality)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, CastService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
