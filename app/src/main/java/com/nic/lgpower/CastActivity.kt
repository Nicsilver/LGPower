package com.nic.lgpower

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
 * Starts and controls native screen mirroring to the active TV. Connection order is
 * AirPlay (fastest, 4-digit TV code), LG Cast (fast, no code), Chromecast (decent,
 * no code); sessions run in their services so they survive leaving this screen.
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
    private var pinDialog: Dialog? = null
    private var passwordDialog: Dialog? = null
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
            DiagLog.event("cast", "audio_permission_denied", "method" to pendingMethod)
        }
        requestProjectionConsent()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val granted = result.resultCode == Activity.RESULT_OK && result.data != null
        DiagLog.event("cast", "projection_result", "method" to pendingMethod, "granted" to granted)
        if (granted) {
            val data = result.data!!
            if (pendingMethod == METHOD_CHROMECAST) {
                val quality = chromecastResolution()
                val longEdge = CastQuality.chromecastLongEdge(quality)
                val bitrateBps = CastQuality.chromecastBitrateBps(longEdge)
                DiagLog.event(
                    "cast",
                    "start_dispatched",
                    "method" to METHOD_CHROMECAST,
                    "resolution" to quality,
                    "long_edge" to longEdge,
                    "bitrate_bps" to bitrateBps,
                )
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
            } else if (pendingMethod == METHOD_LGCAST) {
                val lgMbps = lgCastBitrateMbps()
                DiagLog.event(
                    "cast",
                    "start_dispatched",
                    "method" to METHOD_LGCAST,
                    "bitrate_bps" to CastQuality.lgcastBitrateBpsForMbps(lgMbps),
                    "tier" to CastQuality.lgcastTierName(lgMbps),
                    "low_burst" to CastQuality.lgcastLowBurst(lgMbps),
                )
                LgCastController.start(
                    context = this,
                    tvIp = tvIp,
                    tvName = tvName,
                    resultCode = result.resultCode,
                    resultData = data,
                )
            } else {
                val quality = airplayQuality()
                DiagLog.event(
                    "cast",
                    "start_dispatched",
                    "method" to METHOD_AIRPLAY,
                    "quality" to quality,
                    "bitrate_bps" to CastQuality.airplayBitrateBps(quality),
                    "audio" to "aac-eld",
                )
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
            DiagLog.event("cast", "projection_denied", "method" to pendingMethod)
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

        DiagLog.init(applicationContext)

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

        DiagLog.event("cast", "screen_open", "method" to selectedMethod, "tv" to tvName, "ip" to tvIp)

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
        CastController.onPasswordRequired = { runOnUiThread { showPasswordDialog() } }
        if (selectedMethod == METHOD_AIRPLAY) {
            when (val state = CastController.state.value) {
                is SessionState.AwaitingPin -> showPinDialog(state.receiver)
                is SessionState.AwaitingPassword -> showPasswordDialog()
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
        if (selectedMethod == METHOD_CHROMECAST) {
            if (chromeStatus.active) stopCurrent(METHOD_CHROMECAST) else startCasting()
            return
        }
        if (selectedMethod == METHOD_LGCAST) {
            if (lgcastStatus.active) stopCurrent(METHOD_LGCAST) else startCasting()
            return
        }
        if (isAirplayActive(airplayState)) stopCurrent(METHOD_AIRPLAY) else startCasting()
    }

    private fun stopCurrent(method: String) {
        DiagLog.event("cast", "stop_requested", "method" to method, "tv" to tvName)
        when (method) {
            METHOD_CHROMECAST -> ChromecastService.stop(this)
            METHOD_LGCAST -> LgCastController.stop(this)
            else -> CastService.stop(this)
        }
    }

    private fun isAirplayActive(state: SessionState): Boolean =
        state !is SessionState.Idle && state !is SessionState.Failed

    private fun isCurrentActive(): Boolean =
        when (selectedMethod) {
            METHOD_CHROMECAST -> chromeStatus.active
            METHOD_LGCAST -> lgcastStatus.active
            else -> isAirplayActive(airplayState)
        }

    private fun startCasting() {
        val quality = when (selectedMethod) {
            METHOD_CHROMECAST -> chromecastResolution()
            METHOD_LGCAST -> "lgcast-${lgCastBitrateMbps()}mbps"
            else -> airplayQuality()
        }
        val audio = when (selectedMethod) {
            METHOD_CHROMECAST -> "aac-lc"
            METHOD_LGCAST -> "native"
            else -> "aac-eld"
        }
        DiagLog.event(
            "cast",
            "start_requested",
            "method" to selectedMethod,
            "tv" to tvName,
            "ip" to tvIp,
            "quality" to quality,
            "audio" to audio,
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            DiagLog.event("cast", "start_blocked", "reason" to "android<10")
            render()
            return
        }
        if (tvIp.isBlank()) {
            DiagLog.event("cast", "start_blocked", "reason" to "no_tv_ip")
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
        val isChrome = selectedMethod == METHOD_CHROMECAST
        val isLgCast = selectedMethod == METHOD_LGCAST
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

        methodView.text = connectionLabel(selectedMethod)
        qualityView.text = when {
            isChrome -> chromecastQualityLabel(chromecastResolution())
            isLgCast -> lgCastQualityLabel()
            else -> airplayQualityLabel(airplayQuality())
        }
        volumeView.text = if (isLgCast) {
            val s = volumeStatus
            if (s.active && s.audioPathActive) "TV-controlled" + s.phoneAudioSuffix()
            else "Controlled by the TV's Screen Share receiver"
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

        fun setAction(label: String, enabled: Boolean) {
            actionButton.text = label
            actionButton.isEnabled = enabled
        }

        if (isChrome) {
            when {
                chromeStatus.active -> setAction("Stop casting", true)
                chromeStatus.failed -> setAction("Try again", canStart)
                else -> setAction("Start casting", canStart)
            }
            statusView.text = when {
                !configured -> "No TV is configured. Go back and add your LG TV first."
                !sdkOk -> "Screen casting requires Android 10 or newer."
                chromeStatus.active -> chromeStatus.message + audioSuffix()
                chromeStatus.failed -> "Couldn't cast: ${chromeStatus.message}"
                else -> "Ready to mirror this phone to $tvName with Chromecast."
            }
        } else if (isLgCast) {
            when {
                lgcastStatus.active -> setAction("Stop casting", true)
                lgcastStatus.failed -> setAction("Try again", canStart)
                else -> setAction("Start casting", canStart)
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
                is SessionState.Idle -> setAction("Start casting", canStart)
                is SessionState.Failed -> setAction("Try again", canStart)
                is SessionState.Mirroring -> setAction("Stop casting", true)
                else -> setAction("Cancel", true)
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
                    append(audioSuffix())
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
                isChrome -> append("Chromecast uses the TV's built-in Cast receiver, so no code is needed. It adds about half a second of delay on the TV; use AirPlay or LG Cast for the lowest latency.")
                isLgCast -> append("LG Cast uses the TV's built-in Screen Share receiver. Accept the prompt on the TV if it appears, and use the TV remote for volume.")
                else -> append("AirPlay is the fastest connection. Enter the 4-digit code shown on the TV once; the pairing is remembered.")
            }
            append("\n\nGood to know\n")
            append("• If a VPN is active, exempt LG Power from it; a secure VPN can block local casting.\n")
            append("• Phone audio is muted while casting. If it still plays, disconnect Bluetooth headsets and turn on System logs (Shizuku) once in Logs & diagnostics to allow the fallback.\n")
            append("• Some apps block audio capture; if the status says audio: silent, use the app's own Cast button or System screen mirroring.")
            if (active) {
                append("\n\nCasting continues in the background. Stop it here or from the notification.")
            }
        }
    }

    // Quality labels. Every bitrate and resolution cap comes from CastQuality, so preset
    // changes there update the rows, pickers and notes without touching this file.

    private fun connectionLabel(method: String): String = when (method) {
        METHOD_CHROMECAST -> "Chromecast · Decent · 1080p60, no code"
        METHOD_LGCAST -> "LG Cast · Fast · webOS Screen Share, no code"
        else -> "AirPlay · Fastest · 4-digit TV code, up to 4K60"
    }

    private fun connectionPickerLabel(method: String): String = when (method) {
        METHOD_CHROMECAST -> "Chromecast · Decent · 1080p60, no code"
        METHOD_LGCAST -> "LG Cast · Fast · webOS Screen Share, no code"
        else -> "AirPlay · Fastest · 4-digit TV code (default)"
    }

    private fun chromecastQualityLabel(resolution: String): String =
        if (CastQuality.chromecastLongEdge(resolution) >= 1920) "1080p60 (recommended)"
        else "720p60 (lower bandwidth)"

    private fun lgCastQualityLabel(): String {
        val mbps = lgCastBitrateMbps()
        val suffix = if (mbps == CastQuality.LGCAST_DEFAULT_BITRATE_MBPS) " (recommended)" else ""
        return "1080p60 · $mbps Mbps$suffix"
    }

    private fun airplayQualityLabel(quality: String, compact: Boolean = false): String =
        when (quality) {
            CastQuality.AIRPLAY_QUALITY_1080 -> "1080p60 (compatible H.264)"
            CastQuality.AIRPLAY_QUALITY_720 -> "720p60 (lower bandwidth)"
            else -> if (compact) {
                "Best · up to 4K60"
            } else {
                val longEdge = CastQuality.airplayMaxLongEdge(quality)
                val cap = when {
                    longEdge >= 3840 -> "up to 4K"
                    longEdge >= 1920 -> "up to 1080p"
                    else -> "up to ${longEdge}px"
                }
                "Best · native resolution, $cap, 60 fps"
            }
        }

    private fun openLogs() {
        DiagLog.event("ui", "logs_button", "method" to selectedMethod)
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
            DiagLog.event("cast", "default_method_migrated", "from" to previous, "to" to METHOD_AIRPLAY)
        }
        return castPrefs.getString(PREF_METHOD, METHOD_AIRPLAY)
            ?.takeIf { it == METHOD_AIRPLAY || it == METHOD_CHROMECAST || it == METHOD_LGCAST }
            ?: METHOD_AIRPLAY
    }

    private fun chooseMethod() {
        if (isCurrentActive()) return
        val items = METHODS.map { method ->
            Triple(method, connectionPickerLabel(method), selectedMethod == method)
        }
        showPickerSheet("Connection", items) { method -> selectMethod(method) }
    }

    /** Applies a connection picked from the Connection sheet and remembers it for next launch. */
    private fun selectMethod(method: String) {
        if (isCurrentActive() || method == selectedMethod || method !in METHODS) return
        selectedMethod = method
        castPrefs.edit().putString(PREF_METHOD, method).apply()
        DiagLog.event("cast", "method_selected", "method" to method)
        if (!chromeStatus.active) ChromecastController.reset()
        if (!lgcastStatus.active) LgCastController.reset()
        render()
    }

    private fun chooseQuality() {
        if (isCurrentActive()) return
        when (selectedMethod) {
            METHOD_LGCAST -> chooseLgCastQuality()
            METHOD_CHROMECAST -> chooseChromecastQuality()
            else -> chooseAirPlayQuality()
        }
    }

    private fun chooseLgCastQuality() {
        val current = lgCastBitrateMbps()
        val notes = mapOf(
            6 to "recommended for most links",
            8 to "balanced",
            12 to "high",
            16 to "maximum",
            24 to "very strong links only",
        )
        val items = CastQuality.LGCAST_BITRATE_CHOICES_MBPS.map { mbps ->
            Triple(mbps.toString(), "$mbps Mbps (${notes[mbps] ?: "custom tier"})", current == mbps)
        }
        showPickerSheet("LG Cast video quality", items) { value ->
            val mbps = value.toIntOrNull() ?: CastQuality.LGCAST_DEFAULT_BITRATE_MBPS
            castPrefs.edit().putInt("lgcast_bitrate_mbps", mbps).apply()
            DiagLog.event(
                "cast",
                "quality_selected",
                "method" to METHOD_LGCAST,
                "quality" to "${mbps}mbps",
                "bitrate_bps" to CastQuality.lgcastBitrateBpsForMbps(mbps),
                "tier" to CastQuality.lgcastTierName(mbps),
                "low_burst" to CastQuality.lgcastLowBurst(mbps),
            )
            render()
        }
    }

    private fun chooseChromecastQuality() {
        val current = chromecastResolution()
        val items = listOf(CastQuality.RESOLUTION_1080, CastQuality.RESOLUTION_720).map { resolution ->
            Triple(resolution, chromecastQualityLabel(resolution), current == resolution)
        }
        showPickerSheet("Chromecast video quality", items) { value ->
            castPrefs.edit().putString("chromecast_resolution", value).apply()
            DiagLog.event(
                "cast",
                "quality_selected",
                "method" to METHOD_CHROMECAST,
                "quality" to value,
                "bitrate_bps" to CastQuality.chromecastBitrateBps(CastQuality.chromecastLongEdge(value)),
            )
            render()
        }
    }

    private fun chooseAirPlayQuality() {
        val current = airplayQuality()
        val items = listOf(
            Triple(
                CastQuality.AIRPLAY_QUALITY_BEST,
                airplayQualityLabel(CastQuality.AIRPLAY_QUALITY_BEST, compact = true) + " (recommended)",
                current == CastQuality.AIRPLAY_QUALITY_BEST,
            ),
            Triple(
                CastQuality.AIRPLAY_QUALITY_1080,
                airplayQualityLabel(CastQuality.AIRPLAY_QUALITY_1080),
                current == CastQuality.AIRPLAY_QUALITY_1080,
            ),
            Triple(
                CastQuality.AIRPLAY_QUALITY_720,
                airplayQualityLabel(CastQuality.AIRPLAY_QUALITY_720),
                current == CastQuality.AIRPLAY_QUALITY_720,
            ),
        )
        showPickerSheet("AirPlay video quality", items) { value ->
            castPrefs.edit().putString("airplay_quality", value).apply()
            DiagLog.event(
                "cast",
                "quality_selected",
                "method" to METHOD_AIRPLAY,
                "quality" to value,
                "bitrate_bps" to CastQuality.airplayBitrateBps(value),
            )
            render()
        }
    }

    private fun volumeRowText(): String {
        val s = volumeStatus
        if (s.active) {
            return buildString {
                append(if (s.linkEnabled) "Phone keys → TV" else "Phone volume not linked")
                s.tvVolume?.let { append(" · TV $it%") }
                if (s.audioPathActive) append(s.phoneAudioSuffix())
                else append(" · phone sound on (no audio capture)")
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

    private fun CastVolumeMonitor.Status.phoneAudioSuffix(): String = when {
        phoneMuted -> " · phone muted"
        mutePhoneRequested -> " · phone sound on (mute blocked)"
        else -> " · phone sound on"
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
            DiagLog.event(
                "cast",
                "volume_prefs",
                "link_phone_keys" to link,
                "mute_phone" to mute,
            )
            render()
        }
    }

    /** Audio pipeline status, appended to the live casting line. */
    private fun audioSuffix(): String {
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
            DiagLog.event("cast", "system_mirroring", "blocked" to true)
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
                DiagLog.event("cast", "system_mirroring", "opened" to true)
                return
            }
        }
        DiagLog.event("cast", "system_mirroring", "opened" to false)
        showCastMessageDialog(
            title = "System screen mirroring",
            message = "LGPower could not open a system cast screen on this phone.\n\n" +
                "Open Quick Settings / Control Center and tap Cast, Smart View or Screen mirroring, " +
                "or go to Settings → Connected devices → Cast. Choose your LG TV.\n\n" +
                "The phone's own mirroring controls audio and resolution; it often works with " +
                "apps that block third-party audio capture.",
        )
    }

    private fun rateText(kilobitsPerSecond: Long): String = if (kilobitsPerSecond < 1_000) {
        "$kilobitsPerSecond kbps"
    } else {
        "%.1f Mbps".format(kilobitsPerSecond / 1000.0)
    }

    private fun showPinDialog(receiver: AirPlayReceiver) {
        if (isFinishing || isDestroyed || pinDialog?.isShowing == true) return
        val dialog = showCastInputDialog(
            title = "Enter pairing code",
            message = "A 4-digit AirPlay code is shown on ${receiver.name}.",
            hint = "4-digit code",
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            maxLength = 4,
            inputTextSize = 24f,
            centerText = true,
            confirmLabel = "Pair",
            confirmEnabled = { it.length == 4 && it.all(Char::isDigit) },
            onConfirm = { CastController.providePin(it) },
            onCancel = { CastController.providePin(null) },
        )
        dialog.setOnDismissListener { if (pinDialog === dialog) pinDialog = null }
        pinDialog = dialog
    }

    private fun showPasswordDialog() {
        if (isFinishing || isDestroyed || passwordDialog?.isShowing == true) return
        val dialog = showCastInputDialog(
            title = "Enter AirPlay password",
            message = "This TV requires an AirPlay password to connect.",
            hint = "AirPlay password",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            confirmLabel = "Connect",
            onConfirm = { CastController.providePassword(it) },
            onCancel = { CastController.providePassword(null) },
        )
        dialog.setOnDismissListener { if (passwordDialog === dialog) passwordDialog = null }
        passwordDialog = dialog
    }

    private companion object {
        const val PREF_METHOD = "method"
        const val PREF_AIRPLAY_DEFAULT_MIGRATED = "cast_default_airplay_v2"
        const val PREF_LGCAST_RESILIENT_MIGRATED = "cast_lgcast_resilient_v1"
        const val METHOD_AIRPLAY = "airplay"
        const val METHOD_CHROMECAST = "chromecast"
        const val METHOD_LGCAST = "lgcast"
        val METHODS = listOf(METHOD_AIRPLAY, METHOD_LGCAST, METHOD_CHROMECAST)
    }
}
