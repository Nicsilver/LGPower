package com.nic.lgpower

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nic.lgpower.cast.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Logs & diagnostics": live view of this app's own logcat, plus Copy logs and Share ZIP.
 *
 * Own-process logs need no root, ADB or storage permission. Logs are captured from Application
 * start by [Diagnostics]; the live view refreshes once a second from the in-memory ring while
 * the screen is resumed. Copy logs puts a redacted text summary on the clipboard; Share ZIP
 * builds `filesDir/diag/LGPower-logs-<timestamp>.zip` with device/settings/network/TV context
 * and all app/audio/video/cast logs, then opens the Android share sheet through a FileProvider.
 *
 * Optional "System logs (Shizuku)" toggle (default off): when enabled and permitted, Share ZIP
 * also includes full system logcat (all processes) and bounded ADB-only diagnostics through a
 * Shizuku UserService ([ShizukuLogs]). The own-process capture above is never replaced. If
 * Shizuku isn't running or permission is missing at export time, export falls back to
 * own-process logs with warnings.
 *
 * "TV logs (root / Dev mode)" toggle (default on): while the screen is open [TvDiagnostics]
 * probes the saved TV for root SSH (22) and Developer Mode SSH (9922) and shows the detected
 * access in the row's status line, including the per-install root key source. Share ZIP then
 * reads the TV's `/var/log/legacy-log` + `/var/log/messages` (plus a detection report) when
 * possible and merges matching TV lines into the audio/video/cast views; failures degrade to
 * warnings. On a rooted TV, when "Clear TV logs after fetching" is on (default), the fetched
 * TV logs are truncated/removed after a successful non-empty fetch (root SSH only; nothing
 * else on the TV is written). The row's "How to set up TV logs" link (and the status line
 * when no Dev Mode password is expected) opens an in-app guide covering what works without
 * TV setup, the Developer Mode path, the rooted-TV per-install key command, automatic
 * clearing, and the no-SSH case. If Developer Mode SSH is reachable but root SSH is not, the
 * row offers a compact password dialog (`prisoner@9922`).
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var scroll: ScrollView
    private lateinit var logView: TextView
    private lateinit var summaryView: TextView
    private lateinit var statusView: TextView
    private lateinit var footerView: TextView
    private lateinit var copyButton: TextView
    private lateinit var shareButton: TextView
    private lateinit var refreshButton: TextView
    private lateinit var shizukuSwitch: Switch
    private lateinit var tvSwitch: Switch
    private lateinit var tvClearSwitch: Switch
    private lateinit var tvStatusView: TextView
    private lateinit var tvSetupView: TextView

    private var lastLiveKey = ""
    private var busy = false
    private var shizukuState: ShizukuLogs.State = ShizukuLogs.State.OFF
    private var suppressShizukuSwitch = false
    private var tvDetection: TvLogText.Detection? = null
    private var tvDetectJob: Job? = null
    private var tvHelpJob: Job? = null
    private var tvHelpDialog: Dialog? = null
    private var tvPasswordPrompted = false
    private var suppressTvSwitch = false
    private var suppressTvClearSwitch = false
    private var tvKeyInfo: TvDiagnostics.AccessKeyInfo? = null

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuLogs.REQUEST_CODE) return@OnRequestPermissionResultListener
        if (isFinishing || isDestroyed) return@OnRequestPermissionResultListener
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            ShizukuLogs.setEnabled(this, true)
            setShizukuSwitchChecked(true)
            refreshShizukuUi(updateStatus = false)
            setStatus("System logs via Shizuku enabled — the next Share ZIP includes full system logcat + ADB diagnostics.")
            Toast.makeText(this, "System logs via Shizuku enabled", Toast.LENGTH_SHORT).show()
            runCatching { DiagLog.event("export", "shizuku_enabled") }
        } else {
            ShizukuLogs.setEnabled(this, false)
            setShizukuSwitchChecked(false)
            refreshShizukuUi(updateStatus = false)
            val message = "Shizuku permission was denied, so system logs stay off. You can allow LGPower in " +
                "Shizuku → Authorized apps, then toggle again."
            setStatus(message)
            Toast.makeText(this, "Shizuku permission denied", Toast.LENGTH_LONG).show()
            offerOpenShizuku("Shizuku permission denied", message)
            runCatching { DiagLog.event("export", "shizuku_permission_denied") }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (isFinishing || isDestroyed) return@OnBinderReceivedListener
        refreshShizukuUi(updateStatus = false)
        if (ShizukuLogs.isEnabled(this) && !busy) {
            setStatus(ShizukuLogs.statusLine(ShizukuLogs.state(this)))
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        if (isFinishing || isDestroyed) return@OnBinderDeadListener
        refreshShizukuUi(updateStatus = false)
        if (ShizukuLogs.isEnabled(this) && !busy) {
            setStatus("Shizuku binder lost — exports fall back to own-process logs until Shizuku is restarted.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)

        val theme = ThemeManager.getActiveTheme(this)
        val root = findViewById<View>(R.id.logs_root)
        SystemBars.applyTo(this, root, theme.windowBg)
        ThemeManager.applyToRoot(root, theme)
        applySystemBarColors(theme)

        scroll = findViewById(R.id.logs_scroll)
        logView = findViewById(R.id.logs_text)
        summaryView = findViewById(R.id.logs_summary)
        statusView = findViewById(R.id.logs_status)
        footerView = findViewById(R.id.logs_footer)
        copyButton = findViewById(R.id.logs_copy)
        shareButton = findViewById(R.id.logs_share)
        refreshButton = findViewById(R.id.logs_refresh)
        shizukuSwitch = findViewById(R.id.switch_shizuku_logs)
        tvSwitch = findViewById(R.id.switch_tv_logs)
        tvClearSwitch = findViewById(R.id.switch_tv_clear_logs)
        tvStatusView = findViewById(R.id.tv_logs_status)
        tvSetupView = findViewById(R.id.tv_logs_setup)

        copyButton.setTextColor(theme.primaryText)
        shareButton.backgroundTintList = ColorStateList.valueOf(theme.btnAccentBg)
        shareButton.setTextColor(theme.btnAccentText)
        shizukuSwitch.tintFor(theme)
        makeRowToggle(shizukuSwitch)
        shizukuSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressShizukuSwitch) return@setOnCheckedChangeListener
            if (isChecked) onShizukuToggledOn() else onShizukuToggledOff()
        }
        tvSwitch.tintFor(theme)
        makeRowToggle(tvSwitch)
        tvSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressTvSwitch) return@setOnCheckedChangeListener
            if (isChecked) onTvLogsToggledOn() else onTvLogsToggledOff()
        }
        tvClearSwitch.tintFor(theme)
        makeRowToggle(tvClearSwitch)
        tvClearSwitch.isChecked = TvDiagnostics.isClearAfterFetch(this)
        tvClearSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressTvClearSwitch) return@setOnCheckedChangeListener
            onTvClearAfterFetchToggled(isChecked)
        }
        tvStatusView.setOnClickListener { onTvStatusClicked() }
        tvSetupView.setOnClickListener { showTvAccessHelp() }

        findViewById<ImageButton>(R.id.logs_back).setOnClickListener { finish() }
        refreshButton.setOnClickListener {
            refreshLive(forceScroll = true)
            refreshTvDetection()
        }
        copyButton.setOnClickListener { copyLogs() }
        shareButton.setOnClickListener { shareZip() }

        // Application.onCreate already started both; defensive in case the process was reused.
        runCatching { DiagLog.init(applicationContext) }
        runCatching { Diagnostics.ensureCapture(applicationContext) }
        runCatching { DiagLog.event("ui", "logs_open") }

        runCatching {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        }

        refreshShizukuUi(updateStatus = true)
        tvStatusView.text = "Checking TV access…"
        refreshLive(forceScroll = true)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    refreshLive(forceScroll = false)
                    delay(1_000L)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val previous = shizukuState
        refreshShizukuUi(updateStatus = false)
        refreshTvUi()
        refreshTvDetection()
        // Keep an action/export message visible; only refresh the status line when it was
        // blank or the Shizuku state actually changed while we were in the background.
        if (!busy && (statusView.text.isBlank() || shizukuState != previous)) {
            setStatus(ShizukuLogs.statusLine(shizukuState))
        }
    }

    override fun onDestroy() {
        tvDetectJob?.cancel()
        tvHelpJob?.cancel()
        tvHelpDialog?.dismiss()
        tvHelpDialog = null
        runCatching {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        }
        super.onDestroy()
    }

    private fun setShizukuSwitchChecked(checked: Boolean) {
        if (shizukuSwitch.isChecked == checked) return
        suppressShizukuSwitch = true
        shizukuSwitch.isChecked = checked
        suppressShizukuSwitch = false
    }

    private fun refreshShizukuUi(updateStatus: Boolean) {
        shizukuState = ShizukuLogs.state(this)
        setShizukuSwitchChecked(ShizukuLogs.isEnabled(this))
        lastLiveKey = ""
        refreshLive(forceScroll = false)
        if (updateStatus && !busy) {
            setStatus(ShizukuLogs.statusLine(shizukuState))
        }
    }

    // ── TV logs (root / Dev mode) ─────────────────────────────────────────────

    private fun setTvSwitchChecked(checked: Boolean) {
        if (tvSwitch.isChecked == checked) return
        suppressTvSwitch = true
        tvSwitch.isChecked = checked
        suppressTvSwitch = false
    }

    private fun setTvClearSwitchChecked(checked: Boolean) {
        if (tvClearSwitch.isChecked == checked) return
        suppressTvClearSwitch = true
        tvClearSwitch.isChecked = checked
        suppressTvClearSwitch = false
    }

    private fun refreshTvUi() {
        setTvSwitchChecked(TvDiagnostics.isEnabled(this))
        setTvClearSwitchChecked(TvDiagnostics.isClearAfterFetch(this))
        lastLiveKey = ""
        refreshLive(forceScroll = false)
        updateTvStatusText(tvDetection)
    }

    /** Refreshes the detected TV access off the main thread; called on every resume. */
    private fun refreshTvDetection() {
        val app = applicationContext
        val ip = TvDiagnostics.savedTvIp(app)
        if (tvDetection == null) {
            tvStatusView.text = if (ip.isBlank()) {
                "Checking TV access…"
            } else {
                "Checking TV access on $ip (root SSH 22 / Developer Mode SSH 9922)…"
            }
        }
        tvDetectJob?.cancel()
        tvDetectJob = lifecycleScope.launch {
            val (detection, keyInfo) = withContext(Dispatchers.IO) {
                val detected = runCatching { TvDiagnostics.detect(app, ip) }.getOrNull()
                // Also warm the per-install key info so opening the help sheet is instant.
                val info = runCatching { TvDiagnostics.ensureAccessKey(app) }.getOrNull()
                detected to info
            }
            if (isFinishing || isDestroyed) return@launch
            if (keyInfo != null) tvKeyInfo = keyInfo
            tvDetection = detection
            if (detection == null) {
                tvStatusView.text = "TV access detection failed — tap for setup help or Refresh to retry."
                tvStatusView.isClickable = true
            } else {
                updateTvStatusText(detection)
            }
            lastLiveKey = ""
            refreshLive(forceScroll = false)
        }
    }

    private fun updateTvStatusText(detection: TvLogText.Detection?) {
        if (detection == null) {
            tvStatusView.isClickable = true
            return
        }
        val hasPassword = TvDiagnostics.hasPassword(this)
        tvStatusView.text = TvLogText.uiStatus(detection, hasPassword)
        // Always clickable: the click opens the help sheet, except when a Developer Mode
        // password is still missing (that keeps the existing password-dialog flow).
        tvStatusView.isClickable = true
        if (detection.needsDevModePassword && !hasPassword && !tvPasswordPrompted) {
            tvPasswordPrompted = true
            tvStatusView.post { if (!isFinishing && !isDestroyed) showTvPasswordDialog() }
        }
    }

    private fun onTvStatusClicked() {
        val current = tvDetection
        if (current != null && current.needsDevModePassword && !TvDiagnostics.hasPassword(this)) {
            showTvPasswordDialog()
        } else {
            showTvAccessHelp()
        }
    }

    private fun onTvLogsToggledOn() {
        TvDiagnostics.setEnabled(this, true)
        setTvSwitchChecked(true)
        runCatching { DiagLog.event("tv_logs", "enabled") }
        lastLiveKey = ""
        refreshLive(forceScroll = false)
        val detection = tvDetection
        when {
            detection != null && detection.needsDevModePassword && !TvDiagnostics.hasPassword(this) -> {
                setStatus("TV logs enabled — Developer Mode SSH (9922) is open; enter the passphrase shown in the TV's Developer Mode app so Share ZIP can read TV logs.")
                showTvPasswordDialog()
            }
            detection?.rootAuth == true -> {
                val source = detection.keySource?.shortLabel ?: "authorized LGPower key"
                val clearing = if (TvDiagnostics.isClearAfterFetch(this)) {
                    " and clear the fetched TV logs after a successful fetch"
                } else {
                    ""
                }
                setStatus("TV logs enabled — Share ZIP will read /var/log/legacy-log + messages over root SSH (22) using the $source$clearing.")
            }
            detection != null && detection.needsDevModePassword -> {
                setStatus("TV logs enabled — Share ZIP will try Developer Mode SSH (prisoner@TV:9922) with the saved passphrase.")
            }
            detection != null && detection.port22Open -> {
                setStatus("TV logs enabled — root SSH (22) is open, but LGPower's key isn't authorized on the TV yet. Open 'How to set up TV logs' to add it, or use Developer Mode.")
            }
            else -> {
                setStatus("TV logs enabled — Share ZIP will try root SSH (22) with this phone's per-install key, then Developer Mode SSH (9922) when a passphrase is saved. On root SSH, fetched TV logs are cleared after capture when 'Clear TV logs after fetching' is on. Tap 'How to set up TV logs' if the TV has no SSH access yet.")
            }
        }
    }

    private fun onTvLogsToggledOff() {
        TvDiagnostics.setEnabled(this, false)
        setTvSwitchChecked(false)
        runCatching { DiagLog.event("tv_logs", "disabled") }
        lastLiveKey = ""
        refreshLive(forceScroll = false)
        setStatus("TV logs turned off — Share ZIP includes app-side logs only (no TV /var/log files or TV log diagnostics report).")
    }

    private fun onTvClearAfterFetchToggled(enabled: Boolean) {
        TvDiagnostics.setClearAfterFetch(this, enabled)
        setTvClearSwitchChecked(enabled)
        runCatching { DiagLog.event("tv_logs", if (enabled) "clear_after_fetch_enabled" else "clear_after_fetch_disabled") }
        lastLiveKey = ""
        refreshLive(forceScroll = false)
        setStatus(
            if (enabled) {
                "TV logs will be cleared on the TV after a successful fetch (root SSH only); nothing else on the TV is written."
            } else {
                "TV logs will stay on the TV after fetching (no cleanup on the TV)."
            },
        )
    }

    /**
     * Loads the per-install public key off the main thread, then shows the in-app setup guide.
     * Reachable from the "How to set up TV logs" link and from the status line even when
     * detection failed or the TV is unreachable.
     */
    private fun showTvAccessHelp() {
        if (isFinishing || isDestroyed) return
        runCatching { DiagLog.event("tv_logs", "help_open") }
        val detection = tvDetection
        val cached = tvKeyInfo
        if (cached != null) {
            showTvAccessHelpDialog(detection, cached)
            return
        }
        tvHelpJob?.cancel()
        tvHelpJob = lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { TvDiagnostics.ensureAccessKey(applicationContext) }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            if (info != null) tvKeyInfo = info
            showTvAccessHelpDialog(detection, info)
        }
    }

    /**
     * Theme-styled bottom-sheet guide for TV logs: works with no TV setup, Path A Developer
     * Mode (prisoner@9922), Path B rooted TV (per-install public key + authorized_keys command),
     * Path C no SSH. Copy actions only ever touch the public key line and command; the private
     * key stays in app-private storage and is never shown, logged or put in the ZIP.
     */
    private fun showTvAccessHelpDialog(detection: TvLogText.Detection?, keyInfo: TvDiagnostics.AccessKeyInfo?) {
        if (isFinishing || isDestroyed) return
        val theme = ThemeManager.getActiveTheme(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val info = keyInfo ?: TvDiagnostics.AccessKeyInfo(
            publicKeyLine = null,
            source = null,
            perInstallAvailable = false,
            error = "key setup did not complete; tap 'How to set up TV logs' again",
        )
        val keyLine = info.publicKeyLine?.takeIf { TvLogText.isValidPublicKeyLine(it) }
        val command = keyLine?.let { TvLogText.authorizedKeysAppendCommand(it) }
        val guide = TvLogText.buildSetupGuide(
            TvLogText.SetupGuideInput(
                tvIp = TvDiagnostics.savedTvIp(this),
                detection = detection,
                publicKeyLine = keyLine,
                keySource = info.source,
                keyError = info.error,
                hasSavedPassword = TvDiagnostics.hasPassword(this),
            ),
        )
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(theme.surfaceBg)
                val r = 20 * density
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply { cornerRadius = 2 * density; setColor(theme.divider) }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })
        root.addView(TextView(this).apply {
            text = "Set up TV access for logs"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.primaryText)
        })
        root.addView(TextView(this).apply {
            text = "TV logs are optional; casting, the remote and app-side diagnostics need no TV SSH."
            textSize = 12f
            setTextColor(theme.secondaryText)
            setPadding(0, dp(3), 0, dp(8))
        })
        val body = TextView(this).apply {
            text = guide
            textSize = 13f
            setTextColor(theme.secondaryText)
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
            setPadding(dp(2), dp(4), dp(2), dp(6))
        }
        val maxScrollHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt().coerceAtLeast(dp(180))
        val measureWidth = (resources.displayMetrics.widthPixels - dp(52)).coerceAtLeast(dp(200))
        body.measure(
            View.MeasureSpec.makeMeasureSpec(measureWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val desiredHeight = (body.measuredHeight + dp(8)).coerceAtLeast(dp(80))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                minOf(desiredHeight, maxScrollHeight),
            )
            isFillViewport = false
            isVerticalScrollBarEnabled = true
        }
        scroll.addView(body)
        root.addView(scroll)

        fun actionButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setTextColor(if (primary) theme.btnAccentText else theme.primaryText)
                background = GradientDrawable().apply {
                    cornerRadius = 11 * density
                    if (primary) {
                        setColor(theme.btnAccentBg)
                    } else {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(1).coerceAtLeast(1), theme.btnGhostBorder)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).also {
                    if (primary) it.marginStart = dp(10)
                }
                setOnClickListener { onClick() }
            }

        if (keyLine != null && info.source != null) {
            val copyRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
            }
            copyRow.addView(actionButton("Copy public key", primary = false) {
                copyTvValue("LGPower TV public key", keyLine, "Public key copied")
            })
            if (command != null) {
                copyRow.addView(actionButton("Copy command", primary = false) {
                    copyTvValue("LGPower authorized_keys command", command, "Command copied")
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10)
                })
            }
            root.addView(copyRow)
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        actionRow.addView(actionButton(
            if (TvDiagnostics.hasPassword(this)) "Change password" else "Dev Mode password",
            primary = false,
        ) {
            dialog.dismiss()
            showTvPasswordDialog()
        })
        actionRow.addView(actionButton("Done", primary = true) { dialog.dismiss() })
        root.addView(actionRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.55f)
            attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
        }
        dialog.setOnDismissListener { if (tvHelpDialog === dialog) tvHelpDialog = null }
        tvHelpDialog?.dismiss()
        tvHelpDialog = dialog
        dialog.show()
    }

    /** Copies a TV-access value (public key or command only; never private material) and toasts. */
    private fun copyTvValue(label: String, value: String, toast: String) {
        val copied = runCatching {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: error("ClipboardManager unavailable")
            clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        }.isSuccess
        Toast.makeText(this, if (copied) toast else "Couldn't copy to clipboard", Toast.LENGTH_SHORT).show()
        if (copied) {
            runCatching { DiagLog.event("tv_logs", "copied", "what" to label) }
        }
    }

    /**
     * Compact password dialog for Developer Mode TVs: root SSH is unavailable or LGPower's key
     * is not authorized, port 9922 is open, so capture needs the passphrase shown by the TV's
     * Developer Mode app for user `prisoner`. Stored in private SharedPreferences only; never
     * written to logs or the ZIP.
     */
    private fun showTvPasswordDialog() {
        if (isFinishing || isDestroyed) return
        tvPasswordPrompted = true
        val density = resources.displayMetrics.density
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Developer Mode password"
            isSingleLine = true
            setText(TvDiagnostics.savedPassword(this@LogsActivity))
            setSelection(text.length)
        }
        val wrap = FrameLayout(this).apply {
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(field)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Developer Mode SSH password")
            .setMessage(
                "LGPower couldn't use root SSH on this TV (port 22 is closed, or the TV hasn't authorized " +
                    "LGPower's key), but Developer Mode SSH (port 9922) is open. Enter the passphrase shown in " +
                    "the Developer Mode app on the TV. LGPower connects as user \"prisoner\" and only reads logs " +
                    "(Developer Mode is not root, so it never clears them). " +
                    "The passphrase is stored only in app-private settings — it is never written to logs or the ZIP. " +
                    "See 'How to set up TV logs' for the Developer Mode and rooted-TV setup steps.",
            )
            .setView(wrap)
            .setPositiveButton("Save") { _, _ -> saveTvPassword(field.text.toString()) }
            .setNegativeButton("Not now", null)
        if (TvDiagnostics.hasPassword(this)) {
            builder.setNeutralButton("Clear") { _, _ -> saveTvPassword("") }
        }
        builder.show()
    }

    private fun saveTvPassword(raw: String) {
        val password = raw.trim()
        TvDiagnostics.setPassword(this, password)
        runCatching { DiagLog.event("tv_logs", if (password.isEmpty()) "password_cleared" else "password_saved") }
        if (password.isEmpty()) {
            setStatus("Developer Mode password cleared — Share ZIP can only use root SSH (22) with an authorized LGPower key on this TV.")
        } else {
            setStatus("Developer Mode password saved — Share ZIP will try prisoner@TV:9922 when root SSH is unavailable.")
        }
        updateTvStatusText(tvDetection)
        lastLiveKey = ""
        refreshLive(forceScroll = false)
    }

    private fun onShizukuToggledOn() {
        when {
            !ShizukuLogs.isShizukuRunning() -> {
                // Keep the toggle off: system logs need a running Shizuku binder.
                setShizukuSwitchChecked(false)
                ShizukuLogs.setEnabled(this, false)
                refreshShizukuUi(updateStatus = false)
                val message = "Start Shizuku first (wireless debugging / ADB), then enable this."
                setStatus(message)
                Toast.makeText(this, "Start Shizuku first, then enable system logs", Toast.LENGTH_LONG).show()
                offerOpenShizuku(
                    "Start Shizuku first",
                    "$message\n\nOn Android 11+ you can start Shizuku from Wireless debugging inside the Shizuku app. " +
                        "Shizuku runs as the ADB shell user and is needed only to read system-wide logs.",
                )
                runCatching { DiagLog.event("export", "shizuku_enable_blocked", "reason" to "not_running") }
            }
            ShizukuLogs.isUnsupported() -> {
                setShizukuSwitchChecked(false)
                ShizukuLogs.setEnabled(this, false)
                refreshShizukuUi(updateStatus = false)
                val message = "Shizuku 11 or newer is required for system logs. Update the Shizuku app, then enable this."
                setStatus(message)
                Toast.makeText(this, "Update Shizuku to enable system logs", Toast.LENGTH_LONG).show()
                offerOpenShizuku("Update Shizuku", message)
                runCatching { DiagLog.event("export", "shizuku_enable_blocked", "reason" to "unsupported") }
            }
            ShizukuLogs.hasPermission() -> {
                ShizukuLogs.setEnabled(this, true)
                setShizukuSwitchChecked(true)
                refreshShizukuUi(updateStatus = false)
                setStatus("System logs via Shizuku enabled — the next Share ZIP includes full system logcat + ADB diagnostics.")
                Toast.makeText(this, "System logs via Shizuku enabled", Toast.LENGTH_SHORT).show()
                runCatching { DiagLog.event("export", "shizuku_enabled") }
            }
            else -> {
                // Permission not granted yet: request it and keep the toggle off until the
                // result arrives (the listener persists + enables on grant).
                setShizukuSwitchChecked(false)
                ShizukuLogs.setEnabled(this, false)
                refreshShizukuUi(updateStatus = false)
                setStatus("Requesting Shizuku permission…")
                val request = ShizukuLogs.requestPermission(ShizukuLogs.REQUEST_CODE)
                request.onFailure { error ->
                    val message = "Couldn't request Shizuku permission " +
                        "(${error.javaClass.simpleName}: ${error.message ?: "unknown error"})."
                    setStatus(message)
                    Toast.makeText(this, "Couldn't request Shizuku permission", Toast.LENGTH_LONG).show()
                }
                runCatching { DiagLog.event("export", "shizuku_permission_requested") }
            }
        }
    }

    private fun onShizukuToggledOff() {
        ShizukuLogs.setEnabled(this, false)
        refreshShizukuUi(updateStatus = false)
        setStatus("System logs via Shizuku turned off — own-process logs only.")
        runCatching { DiagLog.event("export", "shizuku_disabled") }
    }

    /** Offers to open the Shizuku manager app; silently does nothing when it isn't installed. */
    private fun offerOpenShizuku(title: String, message: String) {
        val intent = ShizukuLogs.shizukuManagerIntent(this) ?: return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Open Shizuku") { _, _ ->
                runCatching { startActivity(intent) }.onFailure {
                    Toast.makeText(this, "Couldn't open Shizuku", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun refreshLive(forceScroll: Boolean) {
        val live = Diagnostics.liveTail(MAX_LIVE_LINES)
        val tvKey = "${TvDiagnostics.isEnabled(this)}|${TvDiagnostics.isClearAfterFetch(this)}|${tvDetection?.status}|${TvDiagnostics.hasPassword(this)}"
        val key = "${live.version}|${live.ringLines}|${live.capturedTotal}|${live.running}|${live.error}|${live.note}|${live.startedAt}|${shizukuState}|$tvKey"
        if (!forceScroll && key == lastLiveKey) return
        lastLiveKey = key

        // Follow new lines only while the reader is already at the bottom, so scrolling back
        // through earlier lines is not yanked away every second.
        val follow = forceScroll || !scroll.canScrollVertically(1)

        val text = live.text.ifEmpty {
            "No log lines captured yet.\n\nStart a cast, then come back — or tap Refresh. " +
                "Logs are captured automatically while the app runs (no root or ADB needed)."
        }
        if (logView.text.toString() != text) logView.text = text

        val linesLabel = when {
            live.ringLines > live.shownLines -> "showing last ${live.shownLines} of ${live.ringLines} captured lines"
            else -> "${live.shownLines} line(s) captured"
        }
        val captureLabel = when {
            live.running && live.startedAt > 0 -> "live capture running since ${clock(live.startedAt)}"
            live.running -> "live capture starting…"
            else -> "live capture stopped"
        }
        summaryView.text = buildString {
            append("App ${BuildConfig.VERSION_NAME} · $captureLabel · $linesLabel")
            append(" · ${ShizukuLogs.summaryLine(shizukuState)}")
            if (!live.error.isNullOrBlank()) append(" · capture: ${live.error}")
            if (!live.note.isNullOrBlank()) append(" · ${live.note}")
        }
        footerView.text = buildString {
            if (live.capturedTotal > live.ringLines) {
                append("Older lines rotate out of the live ring; the ZIP keeps the rotating capture files plus a fresh logcat snapshot. ")
            } else if (live.ringLines > live.shownLines) {
                append("The live view shows the latest ${live.shownLines} lines; the ZIP contains the complete logs. ")
            }
            append(
                "Copy logs copies the key sections; Share ZIP adds device info, settings, network/TV status " +
                    "and complete audio/video/cast logs. Secrets are redacted. Own-process logs need no root or ADB; " +
                    "TV logs are optional and need TV-side SSH (Developer Mode or root). ",
            )
            append(
                when (shizukuState) {
                    ShizukuLogs.State.OFF -> "System logs via Shizuku are off. "
                    ShizukuLogs.State.ACTIVE ->
                        "System logs via Shizuku are included (full system logcat + ADB-only diagnostics). "
                    else ->
                        "System logs via Shizuku are on but unavailable right now; Share ZIP falls back to own-process logs. "
                },
            )
            val currentDetection = tvDetection
            append(
                when {
                    !TvDiagnostics.isEnabled(this@LogsActivity) -> "TV logs are off."
                    currentDetection?.rootAuth == true -> {
                        val source = currentDetection.keySource?.shortLabel ?: "authorized LGPower key"
                        val clearing = if (TvDiagnostics.isClearAfterFetch(this@LogsActivity)) {
                            " Fetched TV logs are cleared on the TV after a successful fetch."
                        } else {
                            " TV logs are left on the TV after fetching."
                        }
                        "TV logs will be read over root SSH (22) using the $source and merged into the ZIP views.$clearing"
                    }
                    currentDetection?.needsDevModePassword == true && TvDiagnostics.hasPassword(this@LogsActivity) ->
                        "TV logs will use Developer Mode SSH (9922) with the saved password."
                    currentDetection?.needsDevModePassword == true ->
                        "TV logs need the Developer Mode password (SSH 9922) — tap the TV access line to set it."
                    currentDetection?.reachable == false ->
                        "TV logs are on, but the TV is unreachable right now. Tap 'How to set up TV logs' if it has no SSH access yet."
                    currentDetection?.keyUnavailable == true ->
                        "TV logs are on, but no TV access key is available on this phone — tap 'How to set up TV logs'."
                    currentDetection?.port22Open == true ->
                        "TV logs are on, but LGPower's key isn't authorized on root SSH (22) yet — tap 'How to set up TV logs'."
                    else ->
                        "TV logs are optional and need TV-side SSH (Developer Mode or root); tap 'How to set up TV logs' for setup."
                },
            )
        }

        if (follow) {
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun copyLogs() {
        if (busy) return
        setBusy(true)
        setStatus("Collecting logs for the clipboard…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    Diagnostics.buildCopyText(applicationContext) { message ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && busy) setStatus("Collecting logs: $message…")
                        }
                    }
                }
            }
            if (isFinishing || isDestroyed) {
                setBusy(false)
                return@launch
            }
            result.onSuccess { copy ->
                val copied = runCatching {
                    val clipboard = getSystemService(ClipboardManager::class.java)
                        ?: error("ClipboardManager unavailable")
                    clipboard.setPrimaryClip(ClipData.newPlainText("LGPower logs", copy.text))
                }.isSuccess
                if (copied) {
                    val trimmed = if (copy.truncated) " (trimmed; Share ZIP for the full logs)" else ""
                    setStatus("Copied ${copy.chars} characters of logs to the clipboard$trimmed.")
                    Toast.makeText(this@LogsActivity, "Logs copied to clipboard", Toast.LENGTH_SHORT).show()
                    runCatching {
                        DiagLog.event(
                            "export",
                            "copy",
                            "chars" to copy.chars,
                            "truncated" to copy.truncated,
                            "warnings" to copy.warnings.size,
                        )
                    }
                } else {
                    setStatus("Couldn't copy logs to the clipboard.")
                    Toast.makeText(this@LogsActivity, "Couldn't copy logs", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { error ->
                setStatus("Couldn't collect logs: ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}")
                Toast.makeText(this@LogsActivity, "Couldn't collect logs", Toast.LENGTH_LONG).show()
                runCatching {
                    DiagLog.event("export", "copy_failed", "error" to (error.message ?: error.javaClass.simpleName))
                }
            }
            setBusy(false)
        }
    }

    private fun shareZip() {
        if (busy) return
        setBusy(true)
        setStatus("Building ZIP…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    Diagnostics.exportZip(applicationContext) { message ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && busy) setStatus("Building ZIP: $message…")
                        }
                    }
                }
            }
            if (isFinishing || isDestroyed) {
                setBusy(false)
                return@launch
            }
            result.onSuccess { exported ->
                val size = DiagText.bytesText(exported.bytes)
                val warningsText = if (exported.warnings.isNotEmpty()) " · ${exported.warnings.size} warning(s)" else ""
                setStatus("ZIP ready: ${exported.file.name} · $size · ${exported.entryCount} files$warningsText. Opening share sheet…")
                runCatching {
                    DiagLog.event(
                        "export",
                        "zip_share",
                        "file" to exported.file.name,
                        "bytes" to exported.bytes,
                        "warnings" to exported.warnings.size,
                    )
                }
                setBusy(false)
                val chooser = runCatching { Diagnostics.buildShareChooser(this@LogsActivity, exported.file) }.getOrNull()
                if (chooser == null) {
                    setStatus("ZIP saved as ${exported.file.name} ($size), but the share intent could not be built.")
                    Toast.makeText(this@LogsActivity, "ZIP ready, but sharing failed", Toast.LENGTH_LONG).show()
                    return@launch
                }
                try {
                    startActivity(chooser)
                } catch (_: ActivityNotFoundException) {
                    setStatus("ZIP saved as ${exported.file.name} ($size), but no app on this phone can share it.")
                    Toast.makeText(this@LogsActivity, "No app available to share the ZIP", Toast.LENGTH_LONG).show()
                } catch (error: Exception) {
                    setStatus("ZIP saved as ${exported.file.name} ($size), but the share sheet failed: ${error.message ?: error.javaClass.simpleName}")
                    Toast.makeText(this@LogsActivity, "Couldn't open the share sheet", Toast.LENGTH_LONG).show()
                }
            }.onFailure { error ->
                setStatus("Couldn't build the ZIP: ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}")
                Toast.makeText(this@LogsActivity, "Couldn't build logs ZIP", Toast.LENGTH_LONG).show()
                runCatching {
                    DiagLog.event("export", "zip_failed", "error" to (error.message ?: error.javaClass.simpleName))
                }
                setBusy(false)
            }
        }
    }

    private fun setStatus(text: String) {
        statusView.text = text
    }

    private fun setBusy(working: Boolean) {
        busy = working
        val alpha = if (working) 0.5f else 1f
        listOf(copyButton, shareButton, refreshButton).forEach { view ->
            view.isEnabled = !working
            view.alpha = alpha
        }
    }

    private fun clock(timeMs: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timeMs))

    private companion object {
        const val MAX_LIVE_LINES = 400
    }
}
