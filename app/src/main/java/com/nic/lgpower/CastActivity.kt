package com.nic.lgpower

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.session.SessionState
import com.nic.lgpower.cast.CastAudioMonitor
import com.nic.lgpower.cast.CastController
import com.nic.lgpower.cast.CastQuality
import com.nic.lgpower.cast.CastService
import com.nic.lgpower.cast.CastVolumeMonitor
import com.nic.lgpower.cast.CastVolumePrefs
import com.nic.lgpower.cast.ChromecastController
import com.nic.lgpower.cast.ChromecastService
import com.nic.lgpower.cast.DiagLog
import com.nic.lgpower.cast.LgCastController
import kotlinx.coroutines.launch

/**
 * Starts and controls native screen mirroring to the active TV.
 *
 * Connection order is by speed: AirPlay is the default and fastest (the TV
 * shows a 4-digit code the first time, asked for once and remembered), LG Cast
 * is second and fast (webOS's native Screen Share receiver, no code, no root),
 * and Chromecast is third and decent (built-in Cast receiver, no code, but a
 * fixed ~0.475 s TV-side pipeline). The session itself runs in
 * [ChromecastService], [CastService] or [LgCastService] so it survives leaving
 * this screen.
 */
class CastActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("webos", MODE_PRIVATE) }
    private val castPrefs by lazy { getSharedPreferences("cast", MODE_PRIVATE) }
    private lateinit var tvIp: String
    private lateinit var tvName: String
    private lateinit var tvView: TextView
    private lateinit var statusView: TextView
    private lateinit var actionButton: Button
    private lateinit var noteView: TextView
    private lateinit var methodRow: LinearLayout
    private lateinit var qualityRow: LinearLayout
    private lateinit var volumeRow: LinearLayout
    private lateinit var systemRow: LinearLayout
    private lateinit var logsRow: LinearLayout
    private lateinit var methodView: TextView
    private lateinit var qualityView: TextView
    private lateinit var volumeView: TextView
    private lateinit var methodChange: TextView
    private lateinit var qualityChange: TextView
    private lateinit var volumeChange: TextView
    private var pinDialog: AlertDialog? = null
    private var passwordDialog: AlertDialog? = null
    private var lastAudioDenied = false
    private var selectedMethod = METHOD_AIRPLAY
    private var pendingMethod = METHOD_AIRPLAY
    private var airplayState: SessionState = SessionState.Idle
    private var chromeStatus = ChromecastController.Status()
    private var lgcastStatus = LgCastController.Status()
    private var audioMonitor = CastAudioMonitor.Status()
    private var volumeStatus = CastVolumeMonitor.Status()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == false) {
            lastAudioDenied = true
            runCatching {
                DiagLog.event("cast", "audio_permission_denied", "method" to pendingMethod)
            }
        }
        requestProjectionConsent()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val granted = result.resultCode == Activity.RESULT_OK && result.data != null
        runCatching {
            DiagLog.event("cast", "projection_result", "method" to pendingMethod, "granted" to granted)
        }
        if (granted) {
            val data = result.data!!
            if (pendingMethod == "chromecast") {
                val quality = chromecastResolution()
                val longEdge = CastQuality.chromecastLongEdge(quality)
                val bitrateBps = CastQuality.chromecastBitrateBps(longEdge)
                runCatching {
                    DiagLog.event(
                        "cast",
                        "start_dispatched",
                        "method" to "chromecast",
                        "resolution" to quality,
                        "long_edge" to longEdge,
                        "bitrate_bps" to bitrateBps,
                    )
                }
                ChromecastService.start(
                    context = this,
                    tvIp = tvIp,
                    tvName = tvName,
                    resultCode = result.resultCode,
                    resultData = data,
                    longEdge = longEdge,
                    // 0 = let the service pick its quality bitrate (12 Mbps
                    // for 720p, 24 Mbps for 1080p); the extra is in kbps.
                    bitrateKbps = 0,
                    audio = !lastAudioDenied,
                )
            } else if (pendingMethod == "lgcast") {
                val lgMbps = lgCastBitrateMbps()
                runCatching {
                    DiagLog.event(
                        "cast",
                        "start_dispatched",
                        "method" to "lgcast",
                        "bitrate_bps" to CastQuality.lgcastBitrateBpsForMbps(lgMbps),
                        "tier" to CastQuality.lgcastTierName(lgMbps),
                        "low_burst" to CastQuality.lgcastLowBurst(lgMbps),
                    )
                }
                LgCastController.start(
                    context = this,
                    tvIp = tvIp,
                    tvName = tvName,
                    resultCode = result.resultCode,
                    resultData = data,
                )
            } else {
                val quality = airplayQuality()
                runCatching {
                    DiagLog.event(
                        "cast",
                        "start_dispatched",
                        "method" to "airplay",
                        "quality" to quality,
                        "bitrate_bps" to CastQuality.airplayBitrateBps(quality),
                        "audio" to "aac-eld",
                    )
                }
                CastService.start(
                    this,
                    tvIp,
                    tvName,
                    result.resultCode,
                    data,
                    quality = quality,
                )
            }
        } else {
            runCatching {
                DiagLog.event("cast", "projection_denied", "method" to pendingMethod)
            }
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cast)

        val theme = ThemeManager.getActiveTheme(this)
        val root = findViewById<View>(R.id.cast_root)
        SystemBars.applyTo(this, root, theme.windowBg)
        ThemeManager.applyToRoot(root, theme)
        applySystemBarColors(theme)

        tvIp = prefs.getString("tv_ip", "").orEmpty()
        tvName = TvStore.active(prefs)?.name ?: "LG TV"
        tvView = findViewById(R.id.cast_tv)
        statusView = findViewById(R.id.cast_status)
        actionButton = findViewById(R.id.cast_action)
        noteView = findViewById(R.id.cast_note)
        methodRow = findViewById(R.id.cast_method_row)
        qualityRow = findViewById(R.id.cast_quality_row)
        volumeRow = findViewById(R.id.cast_volume_row)
        systemRow = findViewById(R.id.cast_system_row)
        logsRow = findViewById(R.id.cast_logs_row)
        methodView = findViewById(R.id.cast_method)
        qualityView = findViewById(R.id.cast_quality)
        volumeView = findViewById(R.id.cast_volume)
        methodChange = findViewById(R.id.cast_method_change)
        qualityChange = findViewById(R.id.cast_quality_change)
        volumeChange = findViewById(R.id.cast_volume_change)

        runCatching { DiagLog.init(applicationContext) }

        // LG Cast needs no TV root; drop the obsolete gate pref left by older builds.
        if (castPrefs.contains("tv_rooted")) castPrefs.edit().remove("tv_rooted").apply()
        // The previous build defaulted LG Cast to 12-24 Mbps; the resilient 6 Mbps tier is now
        // the default. Drop a persisted old tier once so the next LG Cast run actually uses the
        // new default; a tier picked after this migration is kept.
        if (!castPrefs.getBoolean(PREF_LGCAST_RESILIENT_MIGRATED, false)) {
            castPrefs.edit()
                .putBoolean(PREF_LGCAST_RESILIENT_MIGRATED, true)
                .remove("lgcast_bitrate_mbps")
                .apply()
        }
        selectedMethod = loadSelectedMethod()

        actionButton.backgroundTintList = ColorStateList.valueOf(theme.btnAccentBg)
        actionButton.setTextColor(theme.btnAccentText)
        findViewById<ImageButton>(R.id.cast_back).setOnClickListener { finish() }
        actionButton.setOnClickListener { onAction() }
        methodRow.setOnClickListener { chooseMethod() }
        qualityRow.setOnClickListener { chooseQuality() }
        volumeRow.setOnClickListener { chooseVolume() }
        systemRow.setOnClickListener { openSystemCast() }
        logsRow.setOnClickListener { openLogs() }

        runCatching {
            DiagLog.event("cast", "screen_open", "method" to selectedMethod, "tv" to tvName, "ip" to tvIp)
        }

        tvView.text = if (tvIp.isNotBlank()) "$tvName · $tvIp" else "No TV configured"
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CastController.state.collect { state ->
                        airplayState = state
                        render()
                    }
                }
                launch {
                    ChromecastController.status.collect { status ->
                        chromeStatus = status
                        render()
                    }
                }
                launch {
                    CastAudioMonitor.status.collect { status ->
                        audioMonitor = status
                        render()
                    }
                }
                launch {
                    CastVolumeMonitor.status.collect { status ->
                        volumeStatus = status
                        render()
                    }
                }
                launch {
                    LgCastController.status.collect { status ->
                        lgcastStatus = status
                        render()
                    }
                }
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        CastController.onPinRequired = { receiver -> runOnUiThread { showPinDialog(receiver) } }
        CastController.onPasswordRequired = { receiver -> runOnUiThread { showPasswordDialog(receiver) } }
        if (selectedMethod == "airplay") {
            when (val state = CastController.state.value) {
                is SessionState.AwaitingPin -> showPinDialog(state.receiver)
                is SessionState.AwaitingPassword -> showPasswordDialog(state.receiver)
                else -> Unit
            }
        }
        render()
    }

    override fun onPause() {
        CastController.onPinRequired = null
        CastController.onPasswordRequired = null
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun onAction() {
        if (selectedMethod == "chromecast") {
            if (chromeStatus.active) stopCurrent("chromecast") else startCasting()
            return
        }
        if (selectedMethod == "lgcast") {
            if (lgcastStatus.active) stopCurrent("lgcast") else startCasting()
            return
        }
        if (isAirplayActive(airplayState)) stopCurrent("airplay") else startCasting()
    }

    private fun stopCurrent(method: String) {
        runCatching { DiagLog.event("cast", "stop_requested", "method" to method, "tv" to tvName) }
        when (method) {
            "chromecast" -> ChromecastService.stop(this)
            "lgcast" -> LgCastController.stop(this)
            else -> CastService.stop(this)
        }
    }

    private fun isAirplayActive(state: SessionState): Boolean =
        state !is SessionState.Idle && state !is SessionState.Failed

    private fun isCurrentActive(): Boolean =
        when (selectedMethod) {
            "chromecast" -> chromeStatus.active
            "lgcast" -> lgcastStatus.active
            else -> isAirplayActive(airplayState)
        }

    private fun startCasting() {
        val quality = when (selectedMethod) {
            "chromecast" -> chromecastResolution()
            "lgcast" -> "lgcast-${lgCastBitrateMbps()}mbps"
            else -> airplayQuality()
        }
        val audio = when (selectedMethod) {
            "chromecast" -> "aac-lc"
            "lgcast" -> "native"
            else -> "aac-eld"
        }
        runCatching {
            DiagLog.event(
                "cast",
                "start_requested",
                "method" to selectedMethod,
                "tv" to tvName,
                "ip" to tvIp,
                "quality" to quality,
                "audio" to audio,
            )
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching { DiagLog.event("cast", "start_blocked", "reason" to "android<10") }
            render()
            return
        }
        if (tvIp.isBlank()) {
            runCatching { DiagLog.event("cast", "start_blocked", "reason" to "no_tv_ip") }
            render()
            return
        }
        pendingMethod = selectedMethod
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        lastAudioDenied = false
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            requestProjectionConsent()
        }
    }

    private fun requestProjectionConsent() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || tvIp.isBlank()) return
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            statusView.text = "Couldn't open the screen-capture prompt: ${e.message ?: "unknown error"}"
        }
    }

    private fun render() {
        val isChrome = selectedMethod == "chromecast"
        val isLgCast = selectedMethod == "lgcast"
        val airplay = airplayState
        if (isChrome || isLgCast || airplay !is SessionState.AwaitingPin) {
            pinDialog?.takeIf { it.isShowing }?.dismiss()
        }
        if (isChrome || isLgCast || airplay !is SessionState.AwaitingPassword) {
            passwordDialog?.takeIf { it.isShowing }?.dismiss()
        }

        val sdkOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val configured = tvIp.isNotBlank()
        val canStart = sdkOk && configured
        val active = isCurrentActive()

        methodView.text = when (selectedMethod) {
            "chromecast" -> "Chromecast — Decent · 1080p60, no code"
            "lgcast" -> "LG Cast — Fast · webOS Screen Share, no code"
            else -> "AirPlay — Fastest · 4-digit TV code, up to 4K60"
        }
        qualityView.text = when {
            isChrome -> chromecastQualityLabel(chromecastResolution())
            isLgCast -> lgCastQualityLabel()
            else -> airplayQualityLabel(airplayQuality())
        }
        volumeView.text = if (isLgCast) {
            val s = volumeStatus
            if (s.active && s.audioPathActive) {
                "TV-controlled" + when {
                    s.phoneMuted -> " · phone muted"
                    s.mutePhoneRequested -> " · phone sound on — mute blocked"
                    else -> " · phone sound on"
                }
            } else {
                "Controlled by the TV's Screen Share receiver"
            }
        } else {
            volumeRowText()
        }

        val lockedAlpha = 0.45f
        methodRow.isEnabled = !active
        methodRow.alpha = if (active) lockedAlpha else 1f
        methodChange.visibility = if (active) View.INVISIBLE else View.VISIBLE
        qualityRow.isEnabled = !active
        qualityRow.alpha = if (active) lockedAlpha else 1f
        qualityChange.visibility = if (active) View.INVISIBLE else View.VISIBLE
        // Volume/phone-audio options stay editable while casting so the phone
        // can be un-muted if the source app blocks audio capture.
        volumeRow.isEnabled = !isLgCast
        volumeRow.alpha = if (isLgCast) lockedAlpha else 1f
        volumeChange.visibility = if (isLgCast) View.INVISIBLE else View.VISIBLE

        if (isChrome) {
            when {
                chromeStatus.active -> {
                    actionButton.text = "Stop casting"
                    actionButton.isEnabled = true
                }
                chromeStatus.failed -> {
                    actionButton.text = "Try again"
                    actionButton.isEnabled = canStart
                }
                else -> {
                    actionButton.text = "Start casting"
                    actionButton.isEnabled = canStart
                }
            }
            statusView.text = when {
                !configured -> "No TV is configured. Go back and add your LG TV first."
                !sdkOk -> "Screen casting requires Android 10 or newer."
                chromeStatus.active -> chromeStatus.message + audioSuffix(active = true)
                chromeStatus.failed -> "Couldn't cast: ${chromeStatus.message}"
                else -> "Ready to mirror this phone to $tvName with Chromecast."
            }
        } else if (isLgCast) {
            when {
                lgcastStatus.active -> {
                    actionButton.text = "Stop casting"
                    actionButton.isEnabled = true
                }
                lgcastStatus.failed -> {
                    actionButton.text = "Try again"
                    actionButton.isEnabled = canStart
                }
                else -> {
                    actionButton.text = "Start casting"
                    actionButton.isEnabled = canStart
                }
            }
            statusView.text = when {
                !configured -> "No TV is configured. Go back and add your LG TV first."
                !sdkOk -> "Screen casting requires Android 10 or newer."
                lgcastStatus.active -> lgcastStatus.message
                lgcastStatus.failed -> lgcastStatus.message
                else -> "Ready to mirror this phone to $tvName with LG Cast (webOS Screen Share). " +
                    "Accept the connection prompt on the TV if one appears."
            }
        } else {
            when (airplay) {
                is SessionState.Idle -> {
                    actionButton.text = "Start casting"
                    actionButton.isEnabled = canStart
                }
                is SessionState.Failed -> {
                    actionButton.text = "Try again"
                    actionButton.isEnabled = canStart
                }
                else -> {
                    actionButton.text = if (airplay is SessionState.Mirroring) "Stop casting" else "Cancel"
                    actionButton.isEnabled = true
                }
            }
            statusView.text = when (airplay) {
                is SessionState.Idle -> when {
                    !configured -> "No TV is configured. Go back and add your LG TV first."
                    !sdkOk -> "Screen casting requires Android 10 or newer."
                    else -> "Ready to mirror this phone to $tvName with AirPlay."
                }
                is SessionState.Connecting -> "Connecting to $tvName…"
                is SessionState.SettingUp -> "Setting up the AirPlay stream…"
                is SessionState.Pairing -> "Pairing with $tvName…"
                is SessionState.AwaitingPin -> "Enter the 4-digit AirPlay code shown on the TV."
                is SessionState.AwaitingPassword -> "Enter the TV's AirPlay password."
                is SessionState.Mirroring -> buildString {
                    append("Casting ${airplay.width}×${airplay.height} at ${airplay.frameRate} fps")
                    if (airplay.kilobitsPerSecond > 0) append(" · ${rateText(airplay.kilobitsPerSecond)}")
                    append(audioSuffix(active = true))
                }
                is SessionState.StreamingAudio -> "Casting audio…"
                is SessionState.Failed -> "Couldn't cast: ${airplay.reason}"
            }
        }

        noteView.text = buildString {
            if (lastAudioDenied) {
                append("Microphone permission was denied, so this cast has no app audio. Allow microphone access in Android settings to capture sound.\n\n")
            }
            when {
                isChrome -> append("Chromecast uses the TV's built-in Cast receiver — no code. It adds about half a second of delay on the TV; use AirPlay or LG Cast for the lowest latency.")
                isLgCast -> append("LG Cast uses the TV's built-in Screen Share receiver. Accept the prompt on the TV if it appears, and use the TV remote for volume.")
                else -> append("AirPlay is the fastest connection. Enter the 4-digit code shown on the TV once; the pairing is remembered.")
            }
            append("\n\nGood to know\n")
            append("• Keep the phone and TV on the same Wi-Fi/LAN. If a VPN is active, exempt LG Power from it — a secure VPN can block local casting.\n")
            append("• Phone audio is muted while casting. If it still plays, disconnect Bluetooth headsets and turn on System logs (Shizuku) once in Logs & diagnostics to allow the fallback.\n")
            append("• Some apps block audio capture; if the status says audio: silent, use the app's own Cast button or System screen mirroring.")
            if (active) {
                append("\n\nCasting continues in the background. Stop it here or from the notification.")
            }
        }
    }

    // Quality labels. Every bitrate and resolution cap comes from CastQuality, so preset
    // changes there update the rows, pickers and notes without touching this file.

    private fun chromecastQualityLabel(resolution: String): String {
        val longEdge = CastQuality.chromecastLongEdge(resolution)
        return if (longEdge >= 1920) "1080p60 — recommended" else "720p60 — lower bandwidth"
    }

    /** Short label for the quality picker sheet, whose rows are a fixed height. */
    private fun chromecastQualityPickerLabel(resolution: String): String {
        val longEdge = CastQuality.chromecastLongEdge(resolution)
        return if (longEdge >= 1920) "1080p60 — recommended" else "720p60 — lower bandwidth"
    }

    private fun lgCastQualityLabel(): String {
        val mbps = lgCastBitrateMbps()
        return "1080p60 — $mbps Mbps" + if (mbps == CastQuality.LGCAST_DEFAULT_BITRATE_MBPS) " (recommended)" else ""
    }

    private fun airplayQualityLabel(quality: String): String {
        return when (quality) {
            CastQuality.AIRPLAY_QUALITY_1080 -> "1080p60 — compatible H.264"
            CastQuality.AIRPLAY_QUALITY_720 -> "720p60 — lower bandwidth"
            else -> {
                val longEdge = CastQuality.airplayMaxLongEdge(quality)
                val cap = when {
                    longEdge >= 3840 -> "up to 4K"
                    longEdge >= 1920 -> "up to 1080p"
                    else -> "up to ${longEdge}px"
                }
                "Best — native resolution, $cap, 60 fps"
            }
        }
    }

    /** Shorter label for the quality picker sheet, whose rows are a fixed height. */
    private fun airplayQualityPickerLabel(quality: String): String {
        return when (quality) {
            CastQuality.AIRPLAY_QUALITY_1080 -> "1080p60 — compatible H.264"
            CastQuality.AIRPLAY_QUALITY_720 -> "720p60 — lower bandwidth"
            else -> "Best — up to 4K60"
        }
    }

    private fun openLogs() {
        runCatching { DiagLog.event("ui", "logs_button", "method" to selectedMethod) }
        startActivity(Intent(this, LogsActivity::class.java))
    }

    private fun chromecastResolution(): String =
        castPrefs.getString("chromecast_resolution", CastQuality.RESOLUTION_1080)
            ?.takeIf { it == CastQuality.RESOLUTION_720 || it == CastQuality.RESOLUTION_1080 }
            ?: CastQuality.RESOLUTION_1080

    private fun airplayQuality(): String =
        castPrefs.getString("airplay_quality", CastQuality.AIRPLAY_QUALITY_BEST)
            ?.takeIf {
                it == CastQuality.AIRPLAY_QUALITY_BEST ||
                    it == CastQuality.AIRPLAY_QUALITY_1080 ||
                    it == CastQuality.AIRPLAY_QUALITY_720
            }
            ?: CastQuality.AIRPLAY_QUALITY_BEST

    /** LG Cast bitrate tier in Mbps, persisted by the quality picker; 6 Mbps resilient default. */
    private fun lgCastBitrateMbps(): Int =
        castPrefs.getInt("lgcast_bitrate_mbps", CastQuality.LGCAST_DEFAULT_BITRATE_MBPS)
            .takeIf {
                it in CastQuality.LGCAST_MIN_BITRATE_MBPS..CastQuality.LGCAST_MAX_BITRATE_MBPS
            }
            ?: CastQuality.LGCAST_DEFAULT_BITRATE_MBPS

    /**
     * AirPlay is the default connection from this build on. Existing installs may have
     * "method" saved as chromecast or lgcast, so migrate once; the marker keeps an
     * explicit selection made after the migration.
     */
    private fun loadSelectedMethod(): String {
        val previous = castPrefs.getString(PREF_METHOD, null)
        if (!castPrefs.getBoolean(PREF_AIRPLAY_DEFAULT_MIGRATED, false)) {
            castPrefs.edit()
                .putBoolean(PREF_AIRPLAY_DEFAULT_MIGRATED, true)
                .putString(PREF_METHOD, METHOD_AIRPLAY)
                .apply()
            runCatching {
                DiagLog.event("cast", "default_method_migrated", "from" to previous, "to" to METHOD_AIRPLAY)
            }
        }
        return castPrefs.getString(PREF_METHOD, METHOD_AIRPLAY)
            ?.takeIf { it == METHOD_AIRPLAY || it == METHOD_CHROMECAST || it == METHOD_LGCAST }
            ?: METHOD_AIRPLAY
    }

    private fun chooseMethod() {
        if (isCurrentActive()) return
        val items = listOf(
            Triple(
                METHOD_AIRPLAY,
                "AirPlay — Fastest · 4-digit TV code (default)",
                selectedMethod == METHOD_AIRPLAY,
            ),
            Triple(
                METHOD_LGCAST,
                "LG Cast — Fast · webOS Screen Share, no code",
                selectedMethod == METHOD_LGCAST,
            ),
            Triple(
                METHOD_CHROMECAST,
                "Chromecast — Decent · 1080p60, no code",
                selectedMethod == METHOD_CHROMECAST,
            ),
        )
        showPickerSheet("Connection", items) { method -> selectMethod(method) }
    }

    /** Applies a connection picked from the Connection sheet and remembers it for next launch. */
    private fun selectMethod(method: String) {
        if (isCurrentActive()) return
        if (method != METHOD_AIRPLAY && method != METHOD_CHROMECAST && method != METHOD_LGCAST) return
        if (method == selectedMethod) return
        selectedMethod = method
        castPrefs.edit().putString(PREF_METHOD, method).apply()
        runCatching { DiagLog.event("cast", "method_selected", "method" to method) }
        if (!chromeStatus.active) ChromecastController.reset()
        if (!lgcastStatus.active) LgCastController.reset()
        render()
    }

    private fun chooseQuality() {
        if (isCurrentActive()) return
        if (selectedMethod == METHOD_LGCAST) {
            val current = lgCastBitrateMbps()
            val items = listOf(
                Triple("6", "6 Mbps — recommended for most links", current == 6),
                Triple("8", "8 Mbps — balanced", current == 8),
                Triple("12", "12 Mbps — high", current == 12),
                Triple("16", "16 Mbps — maximum", current == 16),
                Triple("24", "24 Mbps — very strong links only", current == 24),
            )
            showPickerSheet("LG Cast video quality", items) { value ->
                val mbps = value.toIntOrNull() ?: CastQuality.LGCAST_DEFAULT_BITRATE_MBPS
                castPrefs.edit().putInt("lgcast_bitrate_mbps", mbps).apply()
                runCatching {
                    DiagLog.event(
                        "cast",
                        "quality_selected",
                        "method" to "lgcast",
                        "quality" to "${mbps}mbps",
                        "bitrate_bps" to CastQuality.lgcastBitrateBpsForMbps(mbps),
                        "tier" to CastQuality.lgcastTierName(mbps),
                        "low_burst" to CastQuality.lgcastLowBurst(mbps),
                    )
                }
                render()
            }
            return
        }
        if (selectedMethod == METHOD_CHROMECAST) {
        val items = listOf(
            Triple(
                CastQuality.RESOLUTION_1080,
                chromecastQualityPickerLabel(CastQuality.RESOLUTION_1080),
                chromecastResolution() == CastQuality.RESOLUTION_1080,
            ),
            Triple(
                CastQuality.RESOLUTION_720,
                chromecastQualityPickerLabel(CastQuality.RESOLUTION_720),
                chromecastResolution() == CastQuality.RESOLUTION_720,
            ),
        )
            showPickerSheet("Chromecast video quality", items) { value ->
                castPrefs.edit().putString("chromecast_resolution", value).apply()
                runCatching {
                    DiagLog.event(
                        "cast",
                        "quality_selected",
                        "method" to "chromecast",
                        "quality" to value,
                        "bitrate_bps" to CastQuality.chromecastBitrateBps(CastQuality.chromecastLongEdge(value)),
                    )
                }
                render()
            }
            return
        }
        val items = listOf(
            Triple(
                CastQuality.AIRPLAY_QUALITY_BEST,
                airplayQualityPickerLabel(CastQuality.AIRPLAY_QUALITY_BEST) + " (recommended)",
                airplayQuality() == CastQuality.AIRPLAY_QUALITY_BEST,
            ),
            Triple(
                CastQuality.AIRPLAY_QUALITY_1080,
                airplayQualityPickerLabel(CastQuality.AIRPLAY_QUALITY_1080),
                airplayQuality() == CastQuality.AIRPLAY_QUALITY_1080,
            ),
            Triple(
                CastQuality.AIRPLAY_QUALITY_720,
                airplayQualityPickerLabel(CastQuality.AIRPLAY_QUALITY_720),
                airplayQuality() == CastQuality.AIRPLAY_QUALITY_720,
            ),
        )
        showPickerSheet("AirPlay video quality", items) { value ->
            castPrefs.edit().putString("airplay_quality", value).apply()
            runCatching {
                DiagLog.event(
                    "cast",
                    "quality_selected",
                    "method" to "airplay",
                    "quality" to value,
                    "bitrate_bps" to CastQuality.airplayBitrateBps(value),
                )
            }
            render()
        }
    }

    private fun volumeRowText(): String {
        val s = volumeStatus
        if (s.active) {
            return buildString {
                append(if (s.linkEnabled) "Phone keys → TV" else "Phone volume not linked")
                s.tvVolume?.let { append(" · TV $it%") }
                if (s.audioPathActive) {
                    append(
                        when {
                            s.phoneMuted -> " · phone muted"
                            s.mutePhoneRequested -> " · phone sound on — mute blocked"
                            else -> " · phone sound on"
                        },
                    )
                } else {
                    append(" · phone sound on (no audio capture)")
                }
            }
        }
        return buildString {
            append(
                if (CastVolumePrefs.linkEnabled(this@CastActivity)) "Phone keys → TV"
                else "Phone volume not linked",
            )
            append(
                if (CastVolumePrefs.mutePhone(this@CastActivity)) " · phone muted"
                else " · phone sound on",
            )
        }
    }

    private fun chooseVolume() {
        showChecklistSheet(
            title = "Volume & phone audio",
            items = listOf(
                ChecklistItem(
                    id = "link",
                    label = "Link phone volume keys to the TV",
                    checked = CastVolumePrefs.linkEnabled(this),
                ),
                ChecklistItem(
                    id = "mute",
                    label = "Mute phone media while casting",
                    checked = CastVolumePrefs.mutePhone(this),
                ),
            ),
        ) { selected ->
            val link = "link" in selected
            val mute = "mute" in selected
            CastVolumePrefs.setLinkEnabled(this, link)
            CastVolumePrefs.setMutePhone(this, mute)
            runCatching {
                DiagLog.event(
                    "cast",
                    "volume_prefs",
                    "link_phone_keys" to link,
                    "mute_phone" to mute,
                )
            }
            render()
        }
    }

    /** Audio pipeline status, appended to the live casting line. */
    private fun audioSuffix(active: Boolean): String {
        if (!active) return ""
        if (lastAudioDenied) return " · audio: off (permission denied)"
        val a = audioMonitor
        if (a.updatedAtMs == 0L) return ""
        if (!a.active) return " · audio: unavailable"
        val now = SystemClock.elapsedRealtime()
        return when {
            a.audible(now) -> " · audio: live"
            a.pcmBytes == 0L -> " · audio: capturing…"
            a.audibleAtMs > 0L -> " · audio: quiet"
            else -> " · audio: silent (source blocks capture)"
        }
    }

    /**
     * Escape hatch to the phone's own mirroring stack (system Cast / Miracast).
     * LGPower cannot drive that session, but the system stack can capture audio
     * that blocks third-party playback capture.
     */
    private fun openSystemCast() {
        if (chromeStatus.active || lgcastStatus.active || isAirplayActive(airplayState)) {
            runCatching { DiagLog.event("cast", "system_mirroring", "blocked" to true) }
            Toast.makeText(
                this,
                "Stop the current LGPower cast first, then open system mirroring.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val candidates = ArrayList<Intent>(2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            candidates.add(Intent(Settings.ACTION_CAST_SETTINGS))
        }
        candidates.add(Intent("android.settings.WIFI_DISPLAY_SETTINGS"))
        for (intent in candidates) {
            if (intent.resolveActivity(packageManager) == null) continue
            val launched = runCatching { startActivity(intent) }.isSuccess
            if (launched) {
                runCatching { DiagLog.event("cast", "system_mirroring", "opened" to true) }
                return
            }
        }
        runCatching { DiagLog.event("cast", "system_mirroring", "opened" to false) }
        AlertDialog.Builder(this)
            .setTitle("System screen mirroring")
            .setMessage(
                "LGPower could not open a system cast screen on this phone.\n\n" +
                    "Open Quick Settings / Control Center and tap Cast, Smart View or Screen mirroring, " +
                    "or go to Settings → Connected devices → Cast. Choose your LG TV.\n\n" +
                    "The phone's own mirroring controls audio and resolution; it often works with " +
                    "apps that block third-party audio capture.",
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun rateText(kilobitsPerSecond: Long): String = if (kilobitsPerSecond < 1_000) {
        "$kilobitsPerSecond kbps"
    } else {
        "%.1f Mbps".format(kilobitsPerSecond / 1000.0)
    }

    private fun showPinDialog(receiver: AirPlayReceiver) {
        if (isFinishing || isDestroyed || pinDialog?.isShowing == true) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
            hint = "4-digit code"
            textSize = 24f
            gravity = Gravity.CENTER
            isSingleLine = true
        }
        val container = dialogContainer(
            "A 4-digit AirPlay code is shown on ${receiver.name}.",
            input,
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter pairing code")
            .setView(container)
            .setPositiveButton("Pair", null)
            .setNegativeButton("Cancel") { _, _ -> CastController.providePin(null) }
            .setOnCancelListener { CastController.providePin(null) }
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.isEnabled = false
            input.doAfterTextChanged { positive.isEnabled = input.text.length == 4 }
            positive.setOnClickListener {
                val pin = input.text.toString()
                dialog.dismiss()
                CastController.providePin(pin)
            }
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.setOnDismissListener { if (pinDialog === dialog) pinDialog = null }
        pinDialog = dialog
        dialog.show()
    }

    private fun showPasswordDialog(receiver: AirPlayReceiver) {
        if (isFinishing || isDestroyed || passwordDialog?.isShowing == true) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "AirPlay password"
            textSize = 20f
            isSingleLine = true
        }
        val container = dialogContainer(
            "This TV requires an AirPlay password to connect.",
            input,
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter AirPlay password")
            .setView(container)
            .setPositiveButton("Connect", null)
            .setNegativeButton("Cancel") { _, _ -> CastController.providePassword(null) }
            .setOnCancelListener { CastController.providePassword(null) }
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.isEnabled = false
            input.doAfterTextChanged { positive.isEnabled = input.text.isNotEmpty() }
            positive.setOnClickListener {
                val password = input.text.toString()
                dialog.dismiss()
                CastController.providePassword(password)
            }
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.setOnDismissListener { if (passwordDialog === dialog) passwordDialog = null }
        passwordDialog = dialog
        dialog.show()
    }

    private fun dialogContainer(message: String, input: EditText): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(
                TextView(this@CastActivity).apply {
                    text = message
                    textSize = 15f
                    setPadding(0, 0, 0, dp(16))
                },
            )
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val PREF_METHOD = "method"
        const val PREF_AIRPLAY_DEFAULT_MIGRATED = "cast_default_airplay_v2"
        const val PREF_LGCAST_RESILIENT_MIGRATED = "cast_lgcast_resilient_v1"
        const val METHOD_AIRPLAY = "airplay"
        const val METHOD_CHROMECAST = "chromecast"
        const val METHOD_LGCAST = "lgcast"

    }
}
