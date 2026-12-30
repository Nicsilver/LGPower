package com.nic.lgpower.cast

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.connectsdk.device.ConnectableDevice
import com.connectsdk.discovery.DiscoveryManager
import com.connectsdk.service.WebOSTVService
import com.connectsdk.service.capability.ScreenMirroringControl
import com.connectsdk.service.webos.lgcast.screenmirroring.service.MirroringService
import com.connectsdk.service.webos.lgcast.screenmirroring.service.MirroringServiceError
import com.connectsdk.service.webos.lgcast.screenmirroring.service.MirroringServiceIF
import com.nic.lgpower.LowLatencyWifi
import com.henry.kite.airplay.discovery.WifiNetworkResolver
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Runs one LG Cast / Screen Share session.
 *
 * LG Cast mirrors to the TV's stock webOS receiver (`com.webos.service.appcasting`) through
 * ConnectSDK/LG's stack. LG's [MirroringService] handles projection and the "Screen Share"
 * notification; this service registers the TV, forwards the MediaProjection consent, drives
 * [LgExternalVideo] (with stock 30 fps fallback), and maps LG's broadcasts to
 * [LgCastController.Status]. Manual IP registration seeds the TV entry, so no SSDP/mDNS is
 * needed, routed VLANs work, and no root or SSH is required.
 */
class LgCastService : Service() {

    private enum class Phase { IDLE, PREPARING, STARTING, PAIRING, CASTING, STOPPING }

    /** Outcome of the worker-thread preparation: error, or the chosen video encoder plan. */
    private data class Prepared(
        val error: String?,
        val external: Boolean,
        val layout: LgExternalVideo.Layout?,
        val bitrateBps: Int,
        val lowBurst: Boolean,
    )

    private val main = Handler(Looper.getMainLooper())

    private var phase = Phase.IDLE
    private var sessionTvIp: String? = null
    private var sessionTvName: String = "LG TV"
    private var pairingSeen = false

    /** True once we have asked LG's service to start and no start result has arrived yet. */
    private var startRequested = false
    private var stopRequested = false
    private var receiverRegistered = false
    private var startTimeout: Runnable? = null
    private var stopTimeout: Runnable? = null

    // Video plan and external encoder state (main thread).
    private var sessionLayout: LgExternalVideo.Layout? = null
    private var sessionBitrate: Int = CastQuality.lgcastBitrateBps()
    private var sessionLowBurst: Boolean = false
    private var sessionProfile: String = ""
    private var sessionExternalPlanned = false
    private var localNetBound = false
    private var externalVideo: LgExternalVideo? = null
    private var externalStarted = false
    private var externalFallbackDone = false
    private var externalWatchdog: Runnable? = null

    /**
     * Phone mute bridge for LG Cast: LG's `MirroringVolume` mute is a no-op on Vivo/OriginOS in
     * the background, so this adds Shizuku/ADJUST_LOWER fallbacks (link off; TV owns TV volume).
     */
    private var muteBridge: CastVolumeBridge? = null
    private var sessionMirrorAudio = false

    /**
     * Listens to LG's local broadcasts directly instead of `ScreenMirroringApi` (deprecated
     * ActivityManager service list).
     */
    private val lgEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val event = intent ?: return
            when (event.action) {
                MirroringServiceIF.ACTION_NOTIFY_PAIRING -> onPairing()
                MirroringServiceIF.ACTION_START_RESPONSE -> onStartResponse(
                    event.getBooleanExtra(MirroringServiceIF.EXTRA_RESULT, false),
                )
                MirroringServiceIF.ACTION_NOTIFY_ERROR -> onMirroringError(
                    event.extras?.get(MirroringServiceIF.EXTRA_ERROR) as? MirroringServiceError,
                )
                MirroringServiceIF.ACTION_STOP_RESPONSE -> onStopResponse(
                    event.getBooleanExtra(MirroringServiceIF.EXTRA_RESULT, false),
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            Log.w(TAG, "Service restarted without an intent; stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop()
            else -> {
                Log.w(TAG, "Unknown action ${intent.action}; stopping")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (phase != Phase.IDLE) {
            Log.w(TAG, "Start ignored: session is already in phase $phase")
            return
        }
        val tvIp = intent.getStringExtra(EXTRA_TV_IP)?.trim().orEmpty()
        val tvName = intent.getStringExtra(EXTRA_TV_NAME).orEmpty().trim().ifBlank { "LG TV" }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> {
                failImmediately("LG Cast needs Android 10 or newer.")
                return
            }
            tvIp.isBlank() -> {
                failImmediately("No TV is configured. Add your LG TV first.")
                return
            }
            resultCode != Activity.RESULT_OK || resultData == null -> {
                failImmediately("Screen-capture permission is no longer valid. Please try again.")
                return
            }
        }

        sessionTvIp = tvIp
        sessionTvName = tvName
        pairingSeen = false
        startRequested = false
        stopRequested = false
        sessionLayout = null
        sessionExternalPlanned = false
        externalStarted = false
        externalFallbackDone = false
        cancelExternalWatchdog()
        phase = Phase.PREPARING
        ensureReceiverRegistered()
        // Appcasting is unretransmitted SRTP/UDP: a lost packet corrupts the frame on the TV.
        // Keep Wi-Fi out of power save for the session and log link quality.
        val wifiHeld = runCatching { LowLatencyWifi.acquire(applicationContext, WIFI_HOLDER) }
            .getOrDefault(false)
        logWifiLink(wifiHeld)
        LgCastController.publish(
            LgCastController.Status(active = true, message = "Connecting to $tvName…"),
        )
        armStartTimeout(START_TIMEOUT_MS)

        val mirrorAudio = hasAudioPermission()
        sessionMirrorAudio = mirrorAudio
        val requestedMbps = requestedBitrateMbps()
        val requestedBitrate = CastQuality.lgcastBitrateBpsForMbps(requestedMbps)
        val lowBurst = CastQuality.lgcastLowBurst(requestedMbps)
        Log.i(
            TAG,
            "Starting LG Cast to $tvName ($tvIp), audio=$mirrorAudio, " +
                "target bitrate=${requestedBitrate / 1_000_000} Mbps " +
                "tier=${CastQuality.lgcastTierName(requestedMbps)} lowBurst=$lowBurst",
        )

        Thread({
            val prepared = prepare(tvIp, tvName, requestedBitrate, lowBurst)
            main.post {
                val prepError = prepared.error
                when {
                    stopRequested -> {
                        // Stop was pressed while we were preparing: never start MirroringService.
                        Log.i(TAG, "Prepared after stop/cancel; not starting MirroringService")
                        if (phase == Phase.STOPPING) finishClean(null)
                    }
                    phase != Phase.PREPARING -> {
                        // A timeout already ended the session; nothing to start.
                        Log.i(TAG, "Session state changed to $phase while preparing; not starting MirroringService")
                    }
                    prepError != null -> finishWithError(prepError, stopMirroring = false)
                    else -> startMirroring(tvIp, resultData, mirrorAudio, prepared)
                }
            }
        }, "lgcast-prepare").apply { isDaemon = true }.start()
    }

    /** Worker thread: reachability, ConnectSDK manual-IP registration, leftover cleanup, encoder choice. */
    private fun prepare(
        tvIp: String,
        tvName: String,
        requestedBitrate: Int,
        lowBurst: Boolean,
    ): Prepared {
        val stock = Prepared(
            null,
            external = false,
            layout = null,
            bitrateBps = requestedBitrate,
            lowBurst = lowBurst,
        )
        fun stockError(message: String) = stock.copy(error = message)
        if (stopRequested) return stock

        // VPN routing adds loss to unretransmitted appcasting; bind only if a probe reaches the TV locally.
        bindLocalNetworkForSession(tvIp)
        if (stopRequested) {
            unbindLocalNetwork()
            return stock
        }

        // Fail fast when the TV is off or blocked; the probe targets the SSAP port casting uses.
        if (!probeTv(tvIp)) {
            Log.w(TAG, "TV $tvIp:$TV_SSAP_PORT did not accept a TCP connection")
            unbindLocalNetwork()
            return stockError(
                "Couldn't reach the TV at $tvIp. Make sure the TV is on and reachable from " +
                    "this phone, then try again.",
            )
        }
        if (stopRequested) return stock

        val dm = try {
            discoveryManager()
        } catch (e: Throwable) {
            Log.e(TAG, "Could not initialise ConnectSDK discovery", e)
            return stockError("Couldn't start LG Cast: ${e.message ?: "ConnectSDK initialisation failed"}.")
        }
        dm.setServiceIntegration(true)
        // PROTECTED requests protected webOS permissions and raises onPairingRequired (the on-TV prompt).
        dm.setPairingLevel(DiscoveryManager.PairingLevel.PROTECTED)

        val clientKey = seedClientKey(tvIp)
        val device = try {
            dm.registerManualWebOSTVDevice(tvIp, tvName, clientKey, LOCATION_XML)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not register $tvIp for LG Cast", e)
            null
        }
        if (device == null) {
            return stockError(
                "Couldn't prepare LG Screen Share for $tvIp. Check the TV address and try again.",
            )
        }
        Log.i(
            TAG,
            "Registered $tvName ($tvIp) in ConnectSDK discovery " +
                "(clientKey=${if (clientKey.isNullOrEmpty()) "none (TV will prompt)" else "seeded"})",
        )

        // A leftover MirroringService would be started twice by requestStart(); stop it first.
        if (ScreenMirroringControl.isRunning(applicationContext)) {
            Log.w(TAG, "A previous MirroringService is still running; requesting stop first")
            runCatching { MirroringServiceIF.requestStop(applicationContext) }
            val deadline = SystemClock.elapsedRealtime() + STALE_SERVICE_WAIT_MS
            while (!stopRequested &&
                ScreenMirroringControl.isRunning(applicationContext) &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (stopRequested) return stock
            if (ScreenMirroringControl.isRunning(applicationContext)) {
                return stockError(
                    "A previous LG Screen Share session is still stopping. Wait a moment and try again.",
                )
            }
        }

        val layout = LgExternalVideo.computeLayout(applicationContext)
        if (layout == null) {
            Log.w(TAG, "external video: display layout unavailable; using LG stock capture")
            return stock
        }
        if (stopRequested) return stock
        val external = LgExternalVideo.probeEncoder(layout, requestedBitrate, lowBurst)
        if (external) {
            Log.i(
                TAG,
                "external video: planned ${layout.width}x${layout.height} (${layout.orientation}, " +
                    "display ${layout.displayWidth}x${layout.displayHeight}) at " +
                    "${requestedBitrate / 1_000_000} Mbps lowBurst=$lowBurst",
            )
        } else {
            Log.w(
                TAG,
                "external video: preflight failed for ${layout.width}x${layout.height}; " +
                    "LG stock 30 fps MediaRecorder capture will be used",
            )
        }
        return stock.copy(external = external, layout = layout)
    }

    private fun probeTv(tvIp: String): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(tvIp, TV_SSAP_PORT), PROBE_TIMEOUT_MS)
            true
        }
    } catch (e: Throwable) {
        Log.w(TAG, "TV probe failed: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /** Binds to the non-VPN local network only when a probe reaches the TV over it. */
    private fun bindLocalNetworkForSession(tvIp: String) {
        fun logNet(vararg fields: Pair<String, Any?>) {
            runCatching { DiagLog.event("cast", "lgcast_net", *fields) }
        }
        val wifi = runCatching { WifiNetworkResolver.find(applicationContext) }.getOrNull()
        val network = wifi?.network
        val localAddress = wifi?.localAddress?.hostAddress
        if (network == null) {
            Log.i(TAG, "Local network bind: no Wi-Fi/Ethernet network; keeping default route")
            logNet("bound" to false, "via_local" to false, "reason" to "no_local_network")
            return
        }
        val viaLocal = probeTvViaNetwork(network, tvIp)
        if (!viaLocal) {
            Log.i(
                TAG,
                "Local network bind: TV $tvIp not reachable via $localAddress; " +
                    "keeping default route",
            )
            logNet("bound" to false, "via_local" to false, "local" to localAddress)
            return
        }
        val bound = runCatching {
            getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(network) ?: false
        }.getOrDefault(false)
        localNetBound = bound
        Log.i(
            TAG,
            "Local network bind: bound=$bound local=$localAddress tvViaLocal=$viaLocal",
        )
        logNet("bound" to bound, "via_local" to true, "local" to localAddress)
    }

    /** Probes the TV through one network without disturbing the current process binding. */
    private fun probeTvViaNetwork(network: Network, tvIp: String): Boolean = try {
        network.socketFactory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(tvIp, TV_SSAP_PORT), PROBE_TIMEOUT_MS)
            true
        }
    } catch (e: Throwable) {
        Log.i(TAG, "Local network TV probe failed: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    private fun unbindLocalNetwork() {
        if (!localNetBound) return
        localNetBound = false
        val unbound = runCatching {
            getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null) ?: false
        }.getOrDefault(false)
        Log.i(TAG, "Local network unbind: $unbound")
    }

    /** Logs the Wi-Fi link (RSSI/rate/band) at start: first thing to check for decode errors. */
    @Suppress("DEPRECATION")
    private fun logWifiLink(lowLatencyHeld: Boolean) {
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val info = wm?.connectionInfo
            if (info == null) {
                Log.i(TAG, "Wi-Fi link: unavailable · lowLatencyLock=$lowLatencyHeld (${LowLatencyWifi.modeName})")
                return@runCatching
            }
            val band = when {
                info.frequency in 2400..2500 -> "2.4GHz"
                info.frequency in 4900..5900 -> "5GHz"
                info.frequency in 5925..7125 -> "6GHz"
                else -> "${info.frequency}MHz"
            }
            Log.i(
                TAG,
                "Wi-Fi link: rssi=${info.rssi}dBm linkSpeed=${info.linkSpeed}Mbps band=$band " +
                    "ssid=${info.ssid?.takeIf { it != "<unknown ssid>" } ?: "<redacted>"} · " +
                    "lowLatencyLock=$lowLatencyHeld (${LowLatencyWifi.modeName})",
            )
        }.onFailure {
            Log.i(TAG, "Wi-Fi link: unavailable (${it.javaClass.simpleName}) · lowLatencyLock=$lowLatencyHeld")
        }
    }

    private fun discoveryManager(): DiscoveryManager {
        val existing = try {
            DiscoveryManager.getInstance()
        } catch (_: Throwable) {
            null
        }
        if (existing != null) return existing
        DiscoveryManager.init(applicationContext)
        return DiscoveryManager.getInstance()
    }

    /**
     * Picks the webOS client key: saved LG Cast key, else the active TV's remote-pairing key.
     */
    private fun seedClientKey(tvIp: String): String? {
        val saved = getSharedPreferences(CAST_PREFS, MODE_PRIVATE)
            .getString(keyFor(tvIp), null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (saved != null) return saved

        val webos = getSharedPreferences(WEBOS_PREFS, MODE_PRIVATE)
        if (webos.getString("tv_ip", null)?.trim() == tvIp) {
            return webos.getString("client_key", null)?.trim()?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** Called on the main thread once the worker has proved the TV reachable and registered it. */
    private fun startMirroring(
        tvIp: String,
        resultData: Intent,
        mirrorAudio: Boolean,
        prepared: Prepared,
    ) {
        if (stopRequested || phase != Phase.PREPARING) return
        phase = Phase.STARTING
        startRequested = true
        sessionLayout = prepared.layout
        sessionBitrate = prepared.bitrateBps
        sessionLowBurst = prepared.lowBurst
        sessionProfile = ""
        sessionExternalPlanned = prepared.external
        externalStarted = false
        externalFallbackDone = false
        try {
            MirroringService.setExternalVideo(prepared.external)
            MirroringService.setAudioOnly(false)
            MirroringService.setAudioEnabled(mirrorAudio)
            // Stock fallback stays at LG's 6 Mbps ceiling; the external path uses the selected tier.
            val stockBitrate = STOCK_FALLBACK_BITRATE_BPS
            MirroringService.setVideoBitrate(
                if (prepared.external) prepared.bitrateBps else stockBitrate,
            )
            val layout = prepared.layout
            if (prepared.external && layout != null) {
                MirroringService.setExternalSource(
                    layout.width,
                    layout.height,
                    prepared.bitrateBps,
                    layout.width,
                    layout.height,
                    layout.orientation,
                )
            } else {
                MirroringService.setExternalSource(0, 0, 0, 0, 0, null)
            }
            MirroringServiceIF.requestStart(applicationContext, resultData, tvIp, false)
            Log.i(
                TAG,
                "MirroringService start requested (external=${prepared.external}, " +
                    "layout=${layout?.shortLabel ?: "-"}/${layout?.orientation ?: "-"}, " +
                    "audio=$mirrorAudio, lowBurst=${prepared.lowBurst}, " +
                    "bitrate=${if (prepared.external) prepared.bitrateBps else stockBitrate})",
            )
        } catch (e: Throwable) {
            Log.e(TAG, "MirroringService start request failed", e)
            finishWithError(
                "Couldn't start LG Screen Share: ${e.message ?: "unknown error"}.",
                stopMirroring = false,
            )
        }
    }

    private fun onPairing() {
        if (stopRequested || (phase != Phase.STARTING && phase != Phase.PAIRING)) return
        pairingSeen = true
        phase = Phase.PAIRING
        // The TV is waiting for the user; allow ample time to accept the prompt.
        armStartTimeout(PAIRING_TIMEOUT_MS)
        Log.i(TAG, "TV is showing its pairing prompt")
        LgCastController.publish(
            LgCastController.Status(
                active = true,
                message = "Accept the connection prompt on the TV to start screen sharing.",
            ),
        )
    }

    private fun onStartResponse(result: Boolean) {
        if (phase == Phase.IDLE) {
            Log.i(TAG, "Ignoring late start result ($result) after the session ended")
            return
        }
        startRequested = false
        if (stopRequested) {
            Log.i(TAG, "Start result ($result) arrived while stopping")
            if (result) {
                // The stream started just as stop was pressed; make sure it is torn down.
                runCatching { MirroringServiceIF.requestStop(applicationContext) }
            } else {
                // MirroringService stops itself on a failed start; nothing left to wait for.
                finishClean(null)
            }
            return
        }
        if (result) {
            cancelStartTimeout()
            phase = Phase.CASTING
            saveClientKey()
            startPhoneMute()
            val layout = sessionLayout
            if (sessionExternalPlanned && layout != null) {
                Log.i(
                    TAG,
                    "LG Cast negotiated; starting LGPower external encoder " +
                        "${layout.shortLabel} (${layout.orientation}) at ${sessionBitrate / 1_000_000} Mbps",
                )
                LgCastController.publish(
                    LgCastController.Status(
                        active = true,
                        message = "Casting to $sessionTvName · starting 1080p60 encoder…",
                    ),
                )
                startExternalVideo(layout, sessionBitrate, sessionLowBurst)
            } else {
                val message = stockCastingMessage()
                Log.i(TAG, "LG Screen Share started (stock capture): $message")
                LgCastController.publish(LgCastController.Status(active = true, message = message))
            }
        } else {
            cancelStartTimeout()
            val message = if (pairingSeen) {
                "The TV accepted the connection but couldn't start screen sharing. Try again."
            } else {
                "The TV refused to start LG Screen Share. Make sure Screen Share is allowed on the TV and try again."
            }
            finishWithError(message, stopMirroring = false)
        }
    }

    private val externalListener = object : LgExternalVideo.Listener {
        override fun onStarted(layout: LgExternalVideo.Layout, bitrateBps: Int, profile: String) {
            main.post {
                if (phase != Phase.CASTING || stopRequested || externalFallbackDone) return@post
                cancelExternalWatchdog()
                externalStarted = true
                sessionLayout = layout
                sessionBitrate = bitrateBps
                sessionProfile = profile
                val message = externalCastingMessage(layout, bitrateBps)
                Log.i(TAG, "LG Screen Share external encoder active: $message (profile=$profile)")
                runCatching {
                    DiagLog.event(
                        "cast",
                        "lgcast_encoder",
                        "layout" to "${layout.width}x${layout.height}",
                        "fps" to LGCAST_FPS,
                        "bitrate_bps" to bitrateBps,
                        "low_burst" to sessionLowBurst,
                        "profile" to profile,
                    )
                }
                LgCastController.publish(LgCastController.Status(active = true, message = message))
            }
        }

        override fun onLayoutChanged(layout: LgExternalVideo.Layout, bitrateBps: Int) {
            main.post {
                if (phase != Phase.CASTING || stopRequested || externalFallbackDone) return@post
                sessionLayout = layout
                sessionBitrate = bitrateBps
                if (externalStarted) {
                    val message = externalCastingMessage(layout, bitrateBps)
                    Log.i(TAG, "LG Screen Share layout changed: $message")
                    LgCastController.publish(LgCastController.Status(active = true, message = message))
                }
            }
        }

        override fun onFailed(reason: String) {
            main.post {
                Log.w(TAG, "external video failed: $reason")
                cancelExternalWatchdog()
                externalVideo = null
                onExternalFailedInternal(reason)
            }
        }
    }

    /** Starts phone mute once streaming: verifies LG's own mute attempt and adds fallbacks. */
    private fun startPhoneMute() {
        if (muteBridge != null) return
        val bridge = CastVolumeBridge(
            context = applicationContext,
            readTvPercent = { null },
            setTvPercent = { false },
            linkVolume = false,
        )
        muteBridge = bridge
        bridge.start(audioPathActive = sessionMirrorAudio)
    }

    private fun startExternalVideo(
        layout: LgExternalVideo.Layout,
        bitrateBps: Int,
        lowBurst: Boolean,
    ) {
        val projection = MirroringService.getActiveMediaProjection()
        if (projection == null) {
            Log.w(
                TAG,
                "external video: MirroringService exposed no MediaProjection; " +
                    "falling back to LG stock capture",
            )
            onExternalFailedInternal("no MediaProjection")
            return
        }
        Log.i(
            TAG,
            "external video: starting encoder for ${layout.shortLabel} (${layout.orientation}, " +
                "display ${layout.displayWidth}x${layout.displayHeight}) at " +
                "${bitrateBps / 1_000_000} Mbps lowBurst=$lowBurst",
        )
        val video = LgExternalVideo(applicationContext, externalListener)
        externalVideo = video
        armExternalWatchdog()
        if (!video.start(projection, layout, bitrateBps, lowBurst)) {
            cancelExternalWatchdog()
            externalVideo = null
            onExternalFailedInternal("encoder rejected the start request")
        }
    }

    /** Main thread: the external encoder cannot continue, so switch to LG's stock capture. */
    private fun onExternalFailedInternal(reason: String) {
        if (phase != Phase.CASTING || stopRequested || externalFallbackDone) return
        externalFallbackDone = true
        externalStarted = false
        cancelExternalWatchdog()
        stopExternalVideo()
        Log.w(
            TAG,
            "external video unavailable ($reason); falling back to LG stock VideoCaptureIF",
        )
        runCatching {
            DiagLog.event(
                "cast",
                "lgcast_encoder_fallback",
                "reason" to reason,
                "bitrate_bps" to sessionBitrate,
            )
        }
        runCatching { MirroringService.fallbackToStockVideoCapture() }
        val message = stockCastingMessage()
        Log.i(TAG, "LG Screen Share continuing with stock capture: $message")
        LgCastController.publish(LgCastController.Status(active = true, message = message))
    }

    private fun stopExternalVideo() {
        val video = externalVideo
        externalVideo = null
        externalStarted = false
        if (video != null) {
            Log.i(TAG, "external video: stopping encoder")
            runCatching { video.stop() }
        }
    }

    private fun armExternalWatchdog() {
        cancelExternalWatchdog()
        val runnable = Runnable {
            if (phase == Phase.CASTING && !externalStarted && !stopRequested && !externalFallbackDone) {
                Log.w(
                    TAG,
                    "external video produced no IDR within ${EXTERNAL_START_TIMEOUT_MS}ms; " +
                        "falling back to stock capture",
                )
                onExternalFailedInternal("startup timeout")
            }
        }
        externalWatchdog = runnable
        main.postDelayed(runnable, EXTERNAL_START_TIMEOUT_MS)
    }

    private fun cancelExternalWatchdog() {
        externalWatchdog?.let { main.removeCallbacks(it) }
        externalWatchdog = null
    }

    private fun onMirroringError(error: MirroringServiceError?) {
        Log.i(TAG, "MirroringService error: $error (phase=$phase, stopRequested=$stopRequested)")
        if (phase == Phase.IDLE) {
            Log.i(TAG, "Ignoring late MirroringService error after the session ended")
            return
        }
        if (stopRequested || phase == Phase.STOPPING) {
            // Our own stop is in flight; its response owns the final state.
            return
        }
        if (error == null) {
            startRequested = false
            finishWithError("LG Screen Share stopped unexpectedly. Try again.", stopMirroring = false)
            return
        }
        startRequested = false
        when (error) {
            MirroringServiceError.ERROR_STOPPED_BY_NOTIFICATION -> {
                finishClean("Stopped from the TV notification.")
            }
            MirroringServiceError.ERROR_PAIRING_REJECTED -> {
                val message = if (pairingSeen) {
                    "The TV declined or dismissed the pairing prompt. Accept the prompt on the TV and try again."
                } else {
                    "The TV closed the connection before screen sharing started. Make sure the TV is awake and Screen Share is allowed, then try again."
                }
                finishWithError(message, stopMirroring = false)
            }
            MirroringServiceError.ERROR_CONNECTION_CLOSED -> {
                finishWithError(
                    "The connection to the TV was lost. Check that the TV is still on and reachable from this phone, " +
                        "then try again.",
                    stopMirroring = false,
                )
            }
            MirroringServiceError.ERROR_DEVICE_SHUTDOWN -> {
                finishWithError("The TV shut down or ended screen sharing.", stopMirroring = false)
            }
            MirroringServiceError.ERROR_RENDERER_TERMINATED -> {
                finishWithError(
                    "The TV ended LG Screen Share. Start casting again to reconnect.",
                    stopMirroring = false,
                )
            }
            else -> {
                finishWithError("LG Screen Share stopped unexpectedly. Try again.", stopMirroring = false)
            }
        }
    }

    private fun onStopResponse(result: Boolean) {
        Log.i(TAG, "MirroringService stop response: $result")
        if (phase == Phase.IDLE) {
            Log.i(TAG, "Ignoring late stop response after the session ended")
            return
        }
        startRequested = false
        cancelStopTimeout()
        finishClean(null)
    }

    private fun handleStop() {
        Log.i(TAG, "Stop requested (phase=$phase)")
        cancelStartTimeout()
        when (phase) {
            Phase.IDLE -> {
                // Service may have been recreated while LG's foreground service still runs; stop
                // it if detectable, else clear a stale "active".
                if (ScreenMirroringControl.isRunning(applicationContext)) {
                    ensureReceiverRegistered()
                    requestMirroringStopAndWait()
                } else {
                    if (LgCastController.status.value.active) {
                        LgCastController.publish(LgCastController.Status())
                    }
                    stopSelf()
                }
            }
            Phase.PREPARING -> {
                // The worker will notice stopRequested and will not start MirroringService.
                stopRequested = true
                phase = Phase.STOPPING
                LgCastController.publish(
                    LgCastController.Status(active = true, message = "Stopping LG Cast…"),
                )
                armStopTimeout(PREPARE_STOP_TIMEOUT_MS)
            }
            Phase.STOPPING -> Unit
            Phase.STARTING, Phase.PAIRING, Phase.CASTING -> {
                ensureReceiverRegistered()
                requestMirroringStopAndWait()
            }
        }
    }

    private fun requestMirroringStopAndWait() {
        cancelExternalWatchdog()
        stopExternalVideo()
        phase = Phase.STOPPING
        stopRequested = true
        LgCastController.publish(
            LgCastController.Status(active = true, message = "Stopping LG Cast…"),
        )
        armStopTimeout(STOP_TIMEOUT_MS)
        try {
            MirroringServiceIF.requestStop(applicationContext)
        } catch (e: Throwable) {
            Log.w(TAG, "MirroringService stop request failed; stopping it directly", e)
            forceStopMirroring()
        }
    }

    private fun forceStopMirroring() {
        runCatching { applicationContext.stopService(Intent(applicationContext, MirroringService::class.java)) }
        finishClean(null)
    }

    private fun failImmediately(message: String) {
        Log.w(TAG, "Cannot start: $message")
        LgCastController.publish(
            LgCastController.Status(active = false, failed = true, message = message),
        )
        cleanup()
        stopSelf()
    }

    private fun finishClean(message: String?) {
        cancelStartTimeout()
        cancelStopTimeout()
        if (message == null) {
            LgCastController.publish(LgCastController.Status())
        } else {
            LgCastController.publish(
                LgCastController.Status(active = false, failed = false, message = message),
            )
        }
        cleanup()
        stopSelf()
    }

    private fun finishWithError(message: String, stopMirroring: Boolean) {
        Log.w(TAG, "LG Cast failed: $message")
        cancelStartTimeout()
        cancelStopTimeout()
        if (stopMirroring) {
            // A local failure (e.g. timeout) while LG's service may still be connecting.
            try {
                MirroringServiceIF.requestStop(applicationContext)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not request MirroringService stop; stopping it directly", e)
                runCatching {
                    applicationContext.stopService(Intent(applicationContext, MirroringService::class.java))
                }
            }
        }
        LgCastController.publish(
            LgCastController.Status(active = false, failed = true, message = message),
        )
        cleanup()
        stopSelf()
    }

    /** Releases the session resources; safe to call more than once. */
    private fun cleanup() {
        cancelStartTimeout()
        cancelStopTimeout()
        cancelExternalWatchdog()
        stopExternalVideo()
        runCatching { muteBridge?.stop() }
        muteBridge = null
        runCatching { LowLatencyWifi.release(WIFI_HOLDER) }
        unbindLocalNetwork()
        externalFallbackDone = false
        sessionExternalPlanned = false
        sessionLayout = null
        sessionLowBurst = false
        sessionProfile = ""
        unregisterReceiver()
        saveClientKey()
        val ip = sessionTvIp
        sessionTvIp = null
        pairingSeen = false
        startRequested = false
        stopRequested = false
        if (ip != null) {
            runCatching {
                val dm = try {
                    DiscoveryManager.getInstance()
                } catch (_: Throwable) {
                    null
                }
                dm?.unregisterManualWebOSTVDevice(ip)
            }
        }
        runCatching {
            MirroringService.setExternalVideo(false)
            MirroringService.setExternalSource(0, 0, 0, 0, 0, null)
            MirroringService.setAudioOnly(false)
            MirroringService.setAudioEnabled(true)
            MirroringService.setVideoBitrate(0)
        }
        phase = Phase.IDLE
    }

    /** Persists the client key the TV handed out so later casts skip the prompt (cast slot only). */
    private fun saveClientKey() {
        val ip = sessionTvIp ?: return
        val key = try {
            val dm = DiscoveryManager.getInstance()
            val device: ConnectableDevice? = dm.getDeviceByIpAddress(ip)
            val service = device?.getServiceByName(WebOSTVService.ID) as? WebOSTVService
            service?.getClientKey()
        } catch (e: Throwable) {
            Log.w(TAG, "Could not read webOS client key for $ip", e)
            null
        }
        if (key.isNullOrBlank()) return
        val prefs = getSharedPreferences(CAST_PREFS, MODE_PRIVATE)
        if (prefs.getString(keyFor(ip), null) != key) {
            prefs.edit().putString(keyFor(ip), key).apply()
            Log.i(TAG, "Saved LG Cast client key for $ip")
        }
    }

    private fun keyFor(tvIp: String): String = "$KEY_CLIENT_KEY_PREFIX$tvIp"

    private fun externalCastingMessage(layout: LgExternalVideo.Layout, bitrateBps: Int): String {
        val audio = if (MirroringService.isAudioEnabled()) "AAC audio" else "video only"
        val burst = if (sessionProfile.contains("cbr")) " · CBR low-burst" else ""
        return "Casting to $sessionTvName · ${layout.width}×${layout.height} at $LGCAST_FPS fps · " +
            "${bitrateBps / 1_000_000} Mbps$burst · $audio"
    }

    private fun stockCastingMessage(): String {
        val audio = if (MirroringService.isAudioEnabled()) "AAC audio" else "video only"
        return "Casting to $sessionTvName · LG Screen Share (stock 30 fps encoder) · $audio"
    }

    /**
     * LG Cast tier in Mbps: 6 Mbps resilient default unless `lgcast_bitrate_mbps` holds a valid
     * 6-32 tier; appcasting loss scales with packet rate and the encoder may step down.
     */
    private fun requestedBitrateMbps(): Int {
        val defaultMbps = CastQuality.LGCAST_DEFAULT_BITRATE_MBPS
        val prefMbps = getSharedPreferences(CAST_PREFS, MODE_PRIVATE)
            .getInt(KEY_BITRATE_PREF, 0)
        if (prefMbps in CastQuality.LGCAST_MIN_BITRATE_MBPS..CastQuality.LGCAST_MAX_BITRATE_MBPS) {
            Log.i(
                TAG,
                "LG Cast bitrate override from preferences: $prefMbps Mbps " +
                    "(default $defaultMbps Mbps)",
            )
            return prefMbps
        }
        return defaultMbps
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureReceiverRegistered() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(MirroringServiceIF.ACTION_NOTIFY_PAIRING)
            addAction(MirroringServiceIF.ACTION_START_RESPONSE)
            addAction(MirroringServiceIF.ACTION_NOTIFY_ERROR)
            addAction(MirroringServiceIF.ACTION_STOP_RESPONSE)
        }
        try {
            LocalBroadcastManager.getInstance(applicationContext).registerReceiver(lgEvents, filter)
            receiverRegistered = true
        } catch (e: Throwable) {
            Log.e(TAG, "Could not register LG Cast event receiver", e)
        }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { LocalBroadcastManager.getInstance(applicationContext).unregisterReceiver(lgEvents) }
    }

    private fun armStartTimeout(delayMs: Long) {
        cancelStartTimeout()
        val runnable = Runnable {
            if (phase != Phase.PREPARING && phase != Phase.STARTING && phase != Phase.PAIRING) return@Runnable
            val message = if (pairingSeen) {
                "Timed out waiting for the TV to finish pairing. Accept the connection prompt on the TV and try again."
            } else {
                "Timed out waiting for $sessionTvName to answer. Make sure the TV is on and reachable from " +
                    "this phone, then try again."
            }
            finishWithError(message, stopMirroring = startRequested)
        }
        startTimeout = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun cancelStartTimeout() {
        startTimeout?.let { main.removeCallbacks(it) }
        startTimeout = null
    }

    private fun armStopTimeout(delayMs: Long) {
        cancelStopTimeout()
        val runnable = Runnable {
            if (phase != Phase.STOPPING) return@Runnable
            Log.w(TAG, "Timed out waiting for LG Screen Share to stop; stopping it directly")
            runCatching {
                applicationContext.stopService(Intent(applicationContext, MirroringService::class.java))
            }
            finishClean(null)
        }
        stopTimeout = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun cancelStopTimeout() {
        stopTimeout?.let { main.removeCallbacks(it) }
        stopTimeout = null
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        val wasRunning = phase == Phase.STARTING || phase == Phase.PAIRING || phase == Phase.CASTING
        if (stopRequested) {
            // A stop request is already being handled; let LG's service finish its teardown.
        } else if (wasRunning) {
            Log.w(TAG, "Service destroyed while casting; asking LG's service to stop")
            runCatching { MirroringServiceIF.requestStop(applicationContext) }
        }
        cleanup()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LgCast"

        /** webOS SSAP port; also the port ConnectSDK's WebOSTVService socket uses. */
        private const val TV_SSAP_PORT = 3001
        private const val PROBE_TIMEOUT_MS = 3_000
        private const val START_TIMEOUT_MS = 20_000L
        private const val PAIRING_TIMEOUT_MS = 90_000L
        private const val STALE_SERVICE_WAIT_MS = 2_500L
        private const val STOP_TIMEOUT_MS = 6_000L
        private const val PREPARE_STOP_TIMEOUT_MS = 4_500L
        /** Wait for the external encoder's first IDR before falling back to LG's stock capture. */
        private const val EXTERNAL_START_TIMEOUT_MS = 6_000L

        /**
         * Stock 30 fps fallback keeps LG's 6 Mbps ceiling; the external path uses the selected tier.
         */
        private const val STOCK_FALLBACK_BITRATE_BPS = 6_000_000
        private const val LGCAST_FPS = 60
        private const val WIFI_HOLDER = "lgcast"

        private const val CAST_PREFS = "cast"
        private const val WEBOS_PREFS = "webos"
        private const val KEY_CLIENT_KEY_PREFIX = "lgcast_key_"
        private const val KEY_BITRATE_PREF = "lgcast_bitrate_mbps"

        /**
         * Minimal UPnP description: `<appCasting>support</appCasting>` adds ScreenMirroring.
         */
        private const val LOCATION_XML =
            "<root><device><appCasting>support</appCasting></device></root>"

        const val ACTION_START = "com.nic.lgpower.cast.LGCAST_START"
        const val ACTION_STOP = "com.nic.lgpower.cast.LGCAST_STOP"
        const val EXTRA_TV_IP = "lgcast_tv_ip"
        const val EXTRA_TV_NAME = "lgcast_tv_name"
        const val EXTRA_RESULT_CODE = "lgcast_result_code"
        const val EXTRA_RESULT_DATA = "lgcast_result_data"

        /** Starts (or queues) a session; called by [LgCastController.start]. */
        fun start(context: Context, tvIp: String, tvName: String, resultCode: Int, resultData: Intent) {
            val app = context.applicationContext
            val intent = Intent(app, LgCastService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TV_IP, tvIp)
                .putExtra(EXTRA_TV_NAME, tvName)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            try {
                app.startService(intent)
            } catch (e: Throwable) {
                Log.e(TAG, "Could not start LgCastService", e)
                LgCastController.publish(
                    LgCastController.Status(
                        active = false,
                        failed = true,
                        message = "Couldn't start LG Cast: ${e.message ?: "unknown error"}.",
                    ),
                )
            }
        }

        /** Requests a clean stop; called by [LgCastController.stop]. */
        fun stop(context: Context) {
            val app = context.applicationContext
            try {
                app.startService(Intent(app, LgCastService::class.java).setAction(ACTION_STOP))
            } catch (e: Throwable) {
                Log.e(TAG, "Could not send stop to LgCastService", e)
                runCatching { MirroringServiceIF.requestStop(app) }
                LgCastController.publish(LgCastController.Status())
            }
        }
    }
}
