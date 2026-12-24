package com.nic.lgpower

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.hardware.ConsumerIrManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.appcompat.content.res.AppCompatResources
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private val client by lazy { WebOsClient(this) }

    companion object {
        const val PREF_TOUR_PENDING = Tour.PREF_MAIN
        const val PREF_PAD_INSTEAD_OF_DPAD = "touchpad_instead_of_dpad"
        const val PREF_VOLUME_SWIPE = "volume_swipe"
        const val PREF_BRIGHTNESS_SWIPE = "brightness_swipe"
        private const val MAX_KEY_BACKLOG = 2
    }
    // Key presses go through one thread so they reach the TV in the order they were tapped.
    // The idle thread times out because recreate() (theme, TV switch) builds a new executor
    // and never shuts the old one down; shutting it down instead could reject a late repeat tick.
    private val keyExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 10L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()
    ) { r -> Thread(r, "key-send").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }
    private val keyBacklog = java.util.concurrent.atomic.AtomicInteger(0)
    private val keyGate = KeyFailGate()
    private val holds = HoldTracker()
    private fun runKey(queuedAt: Long, block: () -> WebOsClient.Result): WebOsClient.Result? =
        keyGate.run(queuedAt, { it !is WebOsClient.Result.Success }, block)
    private var dragCarryX = 0f
    private var dragCarryY = 0f
    private var discovering = false
    private var lastAppliedThemeId = ""
    private val statusHandler = Handler(Looper.getMainLooper())
    private var stopWatching: (() -> Unit)? = null
    private var stopMediaWatch: (() -> Unit)? = null
    private var mediaWatchGen = 0
    private var playToggle = PlayToggle()
    private var playToggleIp: String? = null
    // A recreated activity never dismisses the old keyboard sheet, so its watcher is stopped here too
    private var stopKeyboardFocus: (() -> Unit)? = null
    private val levelsInterval = 5_000L

    private enum class TvStatus { CHECKING, CONNECTED, SEARCHING, PAIRING, DISCONNECTED }
    @Volatile private var tvConnected = false
    @Volatile private var wakeHomeGen = 0
    @Volatile private var currentBrightness: Int? = null
    @Volatile private var currentVolume: Int? = null
    @Volatile private var currentMuted: Boolean = false
    @Volatile private var currentScreenOff: Boolean = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var hasMoved = false
    private var isLocked = false
    private var colorRowOpen = false
    private var colorRowJustDismissed = false
    // Which row is sliding in over the bottom row right now: colours or media keys
    private var slideRowId = R.id.color_buttons_row
    private fun slideRow(): View = findViewById(slideRowId)
    private var numpadOpen = false
    private var dpadSwapped = false
    private var dpadJustDismissed = false
    private val lockHandler = Handler(Looper.getMainLooper())
    private val moveThresholdPx = 12f
    private var lockAnimator: ValueAnimator? = null
    private var exitTouchpadFn: (() -> Unit)? = null
    private var moveAccumulator = 0f
    private val hapticMovePx = 32f
    private var brightnessDragLevel = 0
    private var brightnessSentLevel = -1
    private val brightnessSending = AtomicBoolean(false)
    private var brightnessSendRunnable: Runnable? = null
    // One write in flight at a time, latest level wins: a backlight write is two round
    // trips (createAlert + closeAlert) and a drag produces dozens of levels per second
    private val brightnessSendLoop: Runnable = object : Runnable {
        override fun run() {
            if (brightnessDragLevel != brightnessSentLevel && brightnessSending.compareAndSet(false, true)) {
                val level = brightnessDragLevel
                brightnessSentLevel = level
                Thread { try { client.setBrightness(level) } finally { brightnessSending.set(false) } }.start()
            }
            statusHandler.postDelayed(this, 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // First launch: no TV configured — go through setup before showing the remote
        if (client.tvIp.isBlank()) {
            // Fresh install: nothing is "new" to this user, so no what's-new on first open
            appPrefs.edit().putInt("last_seen_version", BuildConfig.VERSION_CODE).apply()
            startActivity(android.content.Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        SystemBars.applyTo(this, findViewById(R.id.main_root), ThemeManager.getActiveTheme(this).windowBg)
        lastAppliedThemeId = ThemeManager.getActiveThemeId(this)
        applyTheme()
        applyPressAnimations(findViewById(android.R.id.content))
        if (!appPrefs.getBoolean("tour_pending", false)) maybeShowWhatsNew()
        setupTitlePicker()

        setStatus(TvStatus.CHECKING)

        // Override recents/task switcher icon with transparent-background bitmap
        val iconDrawable = AppCompatResources.getDrawable(this, R.drawable.ic_launcher_foreground)
        val iconBmp = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        iconDrawable?.setBounds(0, 0, 192, 192)
        val iconCanvas = Canvas(iconBmp)
        iconCanvas.scale(1.5f, 1.5f, 96f, 96f)
        iconDrawable?.draw(iconCanvas)
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(getString(R.string.app_name), iconBmp, Color.TRANSPARENT))

        // Power — tap = WiFi (turn off, or WoL + retry until webOS answers); long-press = IR blaster
        findViewById<View>(R.id.btn_power).setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val irManager = getSystemService(CONSUMER_IR_SERVICE) as? ConsumerIrManager
            if (irManager?.hasIrEmitter() == true)
                runCatching { irManager.transmit(38000, LGPowerWidget.LG_POWER_PATTERN) }
            true
        }
        findViewById<View>(R.id.btn_power).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val gen = ++wakeHomeGen
            Thread {
                if (tvIsOn()) client.turnOff() else wakeTv(gen) { client.afterWake() }
            }.start()
        }

        findViewById<View>(R.id.btn_play_pause).setOnClickListener {
            sendPlayKey(playToggle.press())
        }

        // Screen Off — WiFi
        findViewById<View>(R.id.btn_screen_off).setOnClickListener {
            if (currentScreenOff) return@setOnClickListener
            setScreenOffButton(true)
            sendCommand { client.turnOffScreen() }
        }

        // D-pad
        val dpadHl = setupDpadHighlight()
        setDpadRepeatListener(findViewById(R.id.btn_up),    0, dpadHl) { client.pressUp() }
        setDpadRepeatListener(findViewById(R.id.btn_right), 1, dpadHl) { client.pressRight() }
        setDpadRepeatListener(findViewById(R.id.btn_down),  2, dpadHl) { client.pressDown() }
        setDpadRepeatListener(findViewById(R.id.btn_left),  3, dpadHl) { client.pressLeft() }
        findViewById<View>(R.id.btn_ok).setOnClickListener { sendKeyCommand { client.pressEnter() } }

        // Like Colors/Media: the ring stays until a tap lands outside it (dispatchTouchEvent)
        findViewById<View>(R.id.btn_dpad).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!dpadJustDismissed) setDpadSwapped(true)
        }

        // Home / Back / Settings
        findViewById<View>(R.id.btn_home).setOnClickListener     { sendKeyCommand { client.pressKey("HOME") } }
        findViewById<View>(R.id.btn_back).setOnClickListener     { sendKeyCommand { client.pressKey("BACK") } }
        findViewById<View>(R.id.btn_back).setOnLongClickListener { sendKeyCommand { client.pressKey("EXIT") }; true }
        findViewById<View>(R.id.btn_settings).setOnClickListener     { sendKeyCommand { client.pressKey("MENU") } }
        findViewById<View>(R.id.btn_settings).setOnLongClickListener { sendKeyCommand { client.pressKey("HOME") }; true }

        // Volume + Mute
        var volumeDragLevel = 0
        var volumeSentLevel = -1
        val volumeSending = AtomicBoolean(false)
        var volumeSendRunnable: Runnable? = null
        // With a receiver on ARC the drag is replayed as volume key presses, one step per
        // level, and the loop keeps going after release until it has caught up.
        var volumeStepping = false
        var volumeDragging = false
        val volumeSendLoop: Runnable = object : Runnable {
            override fun run() {
                if (volumeDragLevel != volumeSentLevel && volumeSending.compareAndSet(false, true)) {
                    if (volumeStepping) {
                        val up = volumeDragLevel > volumeSentLevel
                        volumeSentLevel += if (up) 1 else -1
                        val queuedAt = keyGate.now()
                        keyExecutor.execute {
                            try { runKey(queuedAt) { if (up) client.volumeUp() else client.volumeDown() } }
                            finally { volumeSending.set(false) }
                        }
                    } else {
                        val level = volumeDragLevel
                        volumeSentLevel = level
                        Thread { try { client.setVolume(level) } finally { volumeSending.set(false) } }.start()
                    }
                }
                if (volumeStepping && !volumeDragging && volumeDragLevel == volumeSentLevel) {
                    volumeSendRunnable = null
                    scheduleVolumeRefresh()
                    return
                }
                statusHandler.postDelayed(this, if (volumeStepping) 80 else 50)
            }
        }
        setupPillDrag(
            pillId = R.id.volume_pill,
            barId  = R.id.volume_bar,
            getLevel = { currentVolume },
            onTapUp   = { currentVolume?.let { setVolumeState((it + 1).coerceIn(0, 100), currentMuted) }
                          val queuedAt = keyGate.now()
                          keyExecutor.execute { runKey(queuedAt) { client.volumeUp() };   scheduleVolumeRefresh() } },
            onTapDown = { currentVolume?.let { setVolumeState((it - 1).coerceIn(0, 100), currentMuted) }
                          val queuedAt = keyGate.now()
                          keyExecutor.execute { runKey(queuedAt) { client.volumeDown() }; scheduleVolumeRefresh() } },
            onDragEnd = { level ->
                volumeDragging = false
                setVolumeState(level, currentMuted)
                if (volumeStepping) {
                    volumeDragLevel = level
                    if (volumeSendRunnable == null) {
                        volumeSendRunnable = volumeSendLoop
                        statusHandler.post(volumeSendLoop)
                    }
                    return@setupPillDrag
                }
                statusHandler.removeCallbacks(volumeSendLoop)
                volumeSendRunnable = null
                Thread {
                    // A send from the drag loop may still be in flight; if it lands after
                    // this one the TV ends up at the older level, so wait it out first.
                    val until = System.currentTimeMillis() + 1_500
                    while (volumeSending.get() && System.currentTimeMillis() < until) Thread.sleep(20)
                    client.setVolume(level)
                    client.settleVolume(level)
                    scheduleVolumeRefresh()
                }.start()
            },
            onDragMove = { level ->
                if (!volumeDragging) {
                    volumeDragging = true
                    if (volumeSendRunnable == null) {
                        volumeStepping = client.volumeNeedsKeys
                        if (volumeStepping) volumeSentLevel = currentVolume ?: level
                    }
                }
                volumeDragLevel = level
                if (volumeSendRunnable == null) {
                    volumeSendRunnable = volumeSendLoop
                    statusHandler.post(volumeSendLoop)
                }
            },
            sliderEnabled = { true },
            swipeEnabled = { appPrefs.getBoolean(PREF_VOLUME_SWIPE, true) }
        )
        findViewById<View>(R.id.btn_mute).setOnClickListener {
            currentVolume?.let { v -> runOnUiThread { setVolumeState(v, !currentMuted) } }
            sendKeyCommand {
                val r = client.muteToggle()
                statusHandler.removeCallbacks(volumeRefreshRunnable)
                statusHandler.postDelayed(volumeRefreshRunnable, 1500)
                r
            }
        }

        // Right pill (brightness or channel) — configured in onResume via configureRightPill()

        // Input source
        findViewById<View>(R.id.btn_input).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            Thread {
                val (inputs, error) = client.getExternalInputList()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (error != null || inputs.isEmpty()) {
                        Toast.makeText(this, error ?: "No inputs found", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    showInputPicker(inputs)
                }
            }.start()
        }

        // Picture mode
        findViewById<View>(R.id.btn_picture).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            showPicturePicker()
        }

        // Sound mode
        findViewById<View>(R.id.btn_sound).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            showSoundPicker()
        }

        // Color buttons — tap Colors to show; row stays up so colors can be spammed,
        // only a tap outside it (dispatchTouchEvent) restores the normal row
        findViewById<View>(R.id.btn_colors).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!colorRowJustDismissed) {
                slideRowId = R.id.color_buttons_row
                colorRowOpen = true
                slideRow().visibility = View.VISIBLE
                findViewById<View>(R.id.normal_bottom_row).visibility = View.GONE
            }
        }
        findViewById<View>(R.id.btn_media).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!colorRowJustDismissed) {
                slideRowId = R.id.media_buttons_row
                colorRowOpen = true
                slideRow().visibility = View.VISIBLE
                findViewById<View>(R.id.normal_bottom_row).visibility = View.GONE
                styleMediaButton()
            }
        }
        listOf(R.id.btn_color_red to "RED", R.id.btn_color_green to "GREEN",
               R.id.btn_color_yellow to "YELLOW", R.id.btn_color_blue to "BLUE",
               R.id.btn_media_rew to "REWIND", R.id.btn_media_play to "PLAY",
               R.id.btn_media_pause to "PAUSE", R.id.btn_media_ff to "FASTFORWARD")
            .forEach { (id, key) -> findViewById<View>(id).setOnClickListener {
                if (key == "PLAY" || key == "PAUSE") {
                    playToggle.sent(key)
                    sendPlayKey(key)
                } else sendKeyCommand { client.pressKey(key) }
            } }

        // Numpad mode — full-screen swap with the normal remote
        findViewById<View>(R.id.btn_numpad).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            setNumpadMode(true)
        }
        findViewById<View>(R.id.btn_numpad_close).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            setNumpadMode(false)
        }
        listOf(R.id.btn_num_0, R.id.btn_num_1, R.id.btn_num_2, R.id.btn_num_3,
               R.id.btn_num_4, R.id.btn_num_5, R.id.btn_num_6, R.id.btn_num_7,
               R.id.btn_num_8, R.id.btn_num_9)
            .forEachIndexed { digit, id ->
                findViewById<View>(id).setOnClickListener {
                    echoReadout("$digit")
                    sendKeyCommand { client.pressKey("$digit") }
                }
            }
        findViewById<View>(R.id.btn_num_list).setOnClickListener { sendKeyCommand { client.pressKey("LIST") } }
        findViewById<View>(R.id.btn_num_dash).setOnClickListener {
            echoReadout("–")
            sendKeyCommand { client.pressKey("DASH") }
        }
        findViewById<View>(R.id.btn_np_ch_up).setOnClickListener   { sendKeyCommand { client.channelUp() } }
        findViewById<View>(R.id.btn_np_ch_down).setOnClickListener { sendKeyCommand { client.channelDown() } }
        findViewById<View>(R.id.btn_np_guide).setOnClickListener { sendKeyCommand { client.pressKey("GUIDE") } }
        findViewById<View>(R.id.btn_np_info).setOnClickListener  { sendKeyCommand { client.pressKey("INFO") } }
        findViewById<View>(R.id.btn_np_cc).setOnClickListener    { sendKeyCommand { client.pressKey("CC") } }
        findViewById<View>(R.id.btn_np_exit).setOnClickListener  { sendKeyCommand { client.pressKey("EXIT") } }
        findViewById<View>(R.id.btn_np_enter).setOnClickListener { sendKeyCommand { client.pressEnter() } }
        findViewById<View>(R.id.btn_np_tv).setOnClickListener { sendCommand { client.launchApp("com.webos.app.livetv") } }

        // App settings
        findViewById<View>(R.id.btn_app_settings).setOnClickListener {
            startActivity(android.content.Intent(this, SettingsActivity::class.java))
        }

        // Keyboard
        findViewById<View>(R.id.btn_keyboard).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            showTextInputDialog()
        }

        // Touchpad
        val touchpadOverlay  = findViewById<View>(R.id.touchpad_overlay)
        val touchpadHint     = findViewById<View>(R.id.touchpad_hint)
        val btnExit          = findViewById<View>(R.id.btn_touchpad_exit)
        val lockReveal       = findViewById<LockRevealView>(R.id.lock_reveal)
        val btnClick         = findViewById<android.widget.Button>(R.id.btn_touchpad_click)
        val btnTpBack        = findViewById<android.widget.ImageButton>(R.id.btn_touchpad_back)

        fun resetBorder() {
            lockAnimator?.cancel()
            lockAnimator = null
            lockReveal.setProgress(0f)
        }

        // The overlay follows the theme: a light scrim and dark text on light themes
        fun styleTouchpadOverlay() {
            val th = ThemeManager.getActiveTheme(this)
            lockReveal.scrimColor = ColorUtil.withAlpha(th.windowBg, 0xF2)
            (touchpadHint as TextView).setTextColor(ColorUtil.withAlpha(th.primaryText, 0x99))
            btnClick.setTextColor(th.primaryText)
            btnClick.backgroundTintList = android.content.res.ColorStateList.valueOf(th.surfaceBg)
            btnTpBack.backgroundTintList = android.content.res.ColorStateList.valueOf(th.surfaceBg)
            btnTpBack.imageTintList = android.content.res.ColorStateList.valueOf(th.primaryText)
        }

        fun exitTouchpad() {
            lockHandler.removeCallbacksAndMessages(null)
            resetBorder()
            isLocked = false
            hasMoved = false
            touchpadOverlay.visibility = View.GONE
            btnExit.visibility = View.GONE
            touchpadHint.visibility = View.GONE
        }
        exitTouchpadFn = ::exitTouchpad

        // Overlay touch listener: active only in locked mode for ongoing movement
        val overlayGesture = TouchpadGesture(client, resources.displayMetrics.density, hapticMovePx)
        touchpadOverlay.setOnTouchListener { v, event ->
            isLocked && overlayGesture.onTouch(v, event)
        }

        // Pad that stands in for the d-pad when the setting is on
        val padGesture = TouchpadGesture(client, resources.displayMetrics.density, hapticMovePx)
        findViewById<View>(R.id.pad_surface).setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                // The remote sits in a ScrollView that would otherwise take over a vertical drag
                v.parent.requestDisallowInterceptTouchEvent(true)
                client.warmPointerSession()
            }
            padGesture.onTouch(v, event)
        }

        findViewById<View>(R.id.btn_touchpad_back).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            client.pointerKey("BACK")
        }

        findViewById<View>(R.id.btn_touchpad_click).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            client.pointerClick()
        }

        btnExit.setOnClickListener { exitTouchpad() }

        // Touchpad button — hold still to lock, drag to use normally
        findViewById<View>(R.id.btn_touchpad).setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    hasMoved = false
                    isLocked = false
                    moveAccumulator = 0f
                    styleTouchpadOverlay()
                    val loc = IntArray(2); v.getLocationInWindow(loc)
                    val ov = IntArray(2); touchpadOverlay.getLocationInWindow(ov)
                    lockReveal.setCenter(loc[0] - ov[0] + v.width / 2f, loc[1] - ov[1] + v.height / 2f)
                    touchpadOverlay.visibility = View.VISIBLE
                    client.warmPointerSession()
                    dragCarryX = 0f
                    dragCarryY = 0f
                    // The scrim grows out of the button over the 1 s hold; full screen = locked
                    resetBorder()
                    lockAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = LOCK_HOLD_MS
                        interpolator = LinearInterpolator()
                        addUpdateListener { lockReveal.setProgress(it.animatedValue as Float) }
                        start()
                    }
                    // Lock if finger stays still for 1.5s
                    lockHandler.postDelayed({
                        if (!hasMoved) {
                            isLocked = true
                            runOnUiThread {
                                window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                touchpadHint.visibility = View.GONE
                                btnExit.visibility = View.VISIBLE
                            }
                        }
                    }, LOCK_HOLD_MS)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastTouchX
                    val dy = event.rawY - lastTouchY
                    // Cancel lock and reset indicator if moved beyond threshold
                    if (!hasMoved && (abs(dx) > moveThresholdPx || abs(dy) > moveThresholdPx)) {
                        hasMoved = true
                        lockHandler.removeCallbacksAndMessages(null)
                        // Dragging without locking: snap the reveal to full almost instantly
                        lockAnimator?.cancel()
                        lockAnimator = ValueAnimator.ofFloat(lockReveal.getProgress(), 1f).apply {
                            duration = 100
                            addUpdateListener { lockReveal.setProgress(it.animatedValue as Float) }
                            start()
                        }
                    }
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    moveAccumulator += Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    if (moveAccumulator >= hapticMovePx) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        moveAccumulator = 0f
                    }
                    val totalDx = dx + dragCarryX
                    val totalDy = dy + dragCarryY
                    val sendDx = totalDx.toInt()
                    val sendDy = totalDy.toInt()
                    dragCarryX = totalDx - sendDx
                    dragCarryY = totalDy - sendDy
                    client.pointerMove(sendDx, sendDy)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lockHandler.removeCallbacksAndMessages(null)
                    if (!isLocked) exitTouchpad()
                    // If locked, keep everything alive — overlay touch listener takes over
                    true
                }
                else -> false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        TestLog.resumed(this)
        LowLatencyWifi.acquire(this)
        TvStore.syncFromLive(appPrefs)
        findViewById<TextView>(R.id.tv_main_title).text = TvStore.activeName(appPrefs)
        if (appPrefs.getBoolean(PREF_TOUR_PENDING, false)) {
            appPrefs.edit().putBoolean(PREF_TOUR_PENDING, false).apply()
            // Let the enter transition settle so the highlight lands on laid-out views
            findViewById<View>(R.id.main_root).postDelayed({
                if (isFinishing) return@postDelayed
                showSpotlightTour(Tour.mainSteps(appPrefs.getBoolean(PREF_PAD_INSTEAD_OF_DPAD, false)), lastLabel = "Open Settings") {
                    appPrefs.edit().putBoolean(Tour.PREF_SETTINGS, true).apply()
                    startActivity(android.content.Intent(this, SettingsActivity::class.java))
                }
            }, 450)
        }
        if (BuildConfig.DEBUG && demoReceiver == null) {
            demoReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                    val id = if (i?.getStringExtra("pill") == "brightness") R.id.brightness_pill else R.id.volume_pill
                    demoDrags[id]?.invoke(i?.getIntExtra("from", 0) ?: 0, i?.getIntExtra("to", 0) ?: 0, (i?.getIntExtra("ms", 600) ?: 600).toLong())
                }
            }
            val filter = android.content.IntentFilter("com.nic.lgpower.DEMO_DRAG")
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(demoReceiver, filter, android.content.Context.RECEIVER_EXPORTED)
            else registerReceiver(demoReceiver, filter)
        }
        val currentThemeId = ThemeManager.getActiveThemeId(this)
        if (lastAppliedThemeId.isNotEmpty() && lastAppliedThemeId != currentThemeId) {
            // The old instance stays on screen until the new one draws, which flashed the
            // previous theme for a moment. Hide it and show the new background meanwhile.
            findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(ThemeManager.getActiveTheme(this).windowBg))
            recreate()
            return
        }
        client.resumeConnection()
        TvIpHeal.begin()
        configureRightPill()
        applyPadMode()
        // A phone parked as a dedicated remote shouldn't dim to black between presses
        if (appPrefs.getBoolean("keep_screen_on", false))
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refreshShortcuts()
        // Restore cached values immediately so bars aren't empty while network fetches
        val cachedVolume = appPrefs.getInt("last_volume", -1)
        val cachedMuted  = appPrefs.getBoolean("last_muted", false)
        if (cachedVolume >= 0) setVolumeState(cachedVolume, cachedMuted)
        val cachedBrightness = appPrefs.getInt("last_brightness", -1)
        if (cachedBrightness >= 0) setBrightnessBar(cachedBrightness)
        startWatching()
    }

    override fun onDestroy() {
        stopKeyboardFocus?.invoke()
        stopKeyboardFocus = null
        LowLatencyWifi.release()
        super.onDestroy()
    }

    override fun onPause() {
        TestLog.paused(this)
        LowLatencyWifi.release()
        demoReceiver?.let { runCatching { unregisterReceiver(it) }; demoReceiver = null }
        super.onPause()
        TvIpHeal.end()
        stopWatching?.invoke()
        stopWatching = null
        stopPlayStateWatch()
        statusHandler.removeCallbacks(levelsRefresh)
    }


    @Suppress("DEPRECATION")
    private fun animPress(v: View) =
        v.animate().scaleX(0.82f).scaleY(0.82f).setDuration(70).start()

    private fun animRelease(v: View) =
        v.animate().scaleX(1f).scaleY(1f).setDuration(150).start()

    private fun highlightColor() =
        if (ThemeManager.getActiveThemeId(this) != "light") 0x33FFFFFF.toInt() else 0x20000000.toInt()

    private inner class DpadHighlightView(ctx: Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val oval = android.graphics.RectF()
        private val sectorPath = android.graphics.Path()
        private val clipPath = android.graphics.Path()
        private val startAngles = floatArrayOf(225f, 315f, 45f, 135f) // up, right, down, left
        var sector = -1

        init {
            isClickable = false; isFocusable = false
            paint.color = highlightColor()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            if (sector < 0) return
            val cx = width / 2f; val cy = height / 2f; val r = minOf(cx, cy)
            oval.set(cx - r, cy - r, cx + r, cy + r)
            clipPath.reset(); clipPath.addOval(oval, android.graphics.Path.Direction.CW)
            canvas.clipPath(clipPath)
            sectorPath.reset(); sectorPath.moveTo(cx, cy)
            sectorPath.arcTo(oval, startAngles[sector], 90f); sectorPath.close()
            canvas.drawPath(sectorPath, paint)
        }
    }

    private fun setupDpadHighlight(): DpadHighlightView {
        val container = findViewById<View>(R.id.btn_up).parent as android.widget.FrameLayout
        val hl = DpadHighlightView(this)
        container.addView(hl, 1, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ))
        return hl
    }

    private fun setDpadRepeatListener(view: View, sector: Int, hl: DpadHighlightView, block: () -> WebOsClient.Result) {
        val repeatHandler = Handler(Looper.getMainLooper())
        val vibrator = getSystemService(Vibrator::class.java)
        var hold = 0L
        val repeatRunnable = object : Runnable {
            override fun run() {
                vibrator?.vibrate(VibrationEffect.createOneShot(24, 48))
                // While the TV is slow to answer, ticks would otherwise stack up and replay
                // for seconds after the finger lifts; a tick that has been overtaken or whose
                // hold has ended is dropped when its turn comes
                val id = hold
                val tick = if (keyBacklog.get() < MAX_KEY_BACKLOG) holds.tick(id) else null
                if (tick != null) {
                    keyBacklog.incrementAndGet()
                    val queuedAt = keyGate.now()
                    keyExecutor.execute {
                        try { if (holds.shouldRun(id, tick)) runKey(queuedAt, block) }
                        finally { keyBacklog.decrementAndGet() }
                    }
                }
                repeatHandler.postDelayed(this, 120L)
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hl.sector = sector; hl.invalidate()
                    hold = holds.begin()
                    v.isPressed = true; sendKeyCommand(block)
                    repeatHandler.postDelayed(repeatRunnable, 400L); true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hl.sector = -1; hl.invalidate()
                    v.isPressed = false
                    holds.end(hold)
                    repeatHandler.removeCallbacks(repeatRunnable); true
                }
                else -> false
            }
        }
    }

    private fun applyPressAnimations(root: View) {
        // btn_dpad is a FrameLayout (icon over a circle view), so the type check alone skips it
        if (root is android.widget.ImageButton || root is android.widget.Button || root.id == R.id.btn_dpad) {
            root.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> animPress(v)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animRelease(v)
                }
                false
            }
        }
        if (root is android.view.ViewGroup) repeat(root.childCount) { applyPressAnimations(root.getChildAt(it)) }
    }

    private fun rippleColor(theme: ThemeConfig): Int =
        if (androidx.core.graphics.ColorUtils.calculateLuminance(theme.windowBg) < 0.5) 0x33FFFFFF else 0x1F000000

    // A foreground ripple rather than a background one: backgrounds on these views are replaced
    // by theme tags and per-state tinting, so a ripple wrapped around them would be lost
    private fun setRipple(view: View?, color: Int, radiusDp: Float? = null) {
        view ?: return
        val mask = GradientDrawable().apply {
            if (radiusDp == null) shape = GradientDrawable.OVAL
            else cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(Color.BLACK)
        }
        view.foreground = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(color), null, mask)
    }

    // The d-pad arrows are left out: the sector highlight is their press visual, a ripple on top doubled it
    private fun applyRipples(theme: ThemeConfig) {
        val color = rippleColor(theme)
        listOf(R.id.btn_power, R.id.btn_dpad, R.id.btn_keyboard, R.id.btn_play_pause, R.id.btn_home, R.id.btn_mute, R.id.btn_input,
               R.id.btn_back, R.id.btn_media, R.id.btn_settings, R.id.btn_screen_off, R.id.btn_picture,
               R.id.btn_numpad, R.id.btn_colors, R.id.btn_sound,
               R.id.btn_media_rew, R.id.btn_media_play, R.id.btn_media_pause, R.id.btn_media_ff,
               R.id.btn_color_red, R.id.btn_color_green, R.id.btn_color_yellow, R.id.btn_color_blue,
               R.id.btn_numpad_close, R.id.btn_app_settings, R.id.btn_ok)
            .forEach { setRipple(findViewById(it), color) }
        listOf(R.id.btn_num_0, R.id.btn_num_1, R.id.btn_num_2, R.id.btn_num_3, R.id.btn_num_4,
               R.id.btn_num_5, R.id.btn_num_6, R.id.btn_num_7, R.id.btn_num_8, R.id.btn_num_9,
               R.id.btn_num_dash, R.id.btn_num_list, R.id.btn_np_ch_up, R.id.btn_np_ch_down, R.id.btn_np_enter,
               R.id.btn_np_guide, R.id.btn_np_info, R.id.btn_np_cc, R.id.btn_np_exit, R.id.btn_np_tv)
            .forEach { setRipple(findViewById(it), color, 18f) }
    }

    // Lit while its row is open. Inverted from the theme: on light themes the resting button is
    // already white, so a fixed white would not show
    private fun styleMediaButton() {
        val theme = ThemeManager.getActiveTheme(this)
        val open = colorRowOpen && slideRowId == R.id.media_buttons_row
        findViewById<android.widget.ImageButton>(R.id.btn_media).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (open) theme.primaryText else theme.circleBtnBg)
            }
            imageTintList = ColorStateList.valueOf(if (open) theme.windowBg else theme.circleBtnIconTint)
        }
    }

    private fun applyTheme() {
        val theme = ThemeManager.getActiveTheme(this)
        applyRipples(theme)
        ThemeManager.applyToRoot(findViewById(R.id.main_root), theme)
        val iconTint = ColorStateList.valueOf(theme.circleBtnIconTint)
        listOf(R.id.btn_keyboard, R.id.btn_play_pause, R.id.btn_home, R.id.btn_input,
               R.id.btn_back, R.id.btn_settings, R.id.btn_picture,
               R.id.btn_sound,
               R.id.btn_up, R.id.btn_down, R.id.btn_left, R.id.btn_right,
               R.id.btn_mute, R.id.btn_screen_off,
               R.id.btn_volume_up, R.id.btn_volume_down,
               R.id.btn_brightness_up, R.id.btn_brightness_down,
               R.id.btn_media_rew, R.id.btn_media_play, R.id.btn_media_pause, R.id.btn_media_ff)
            .forEach { id -> findViewById<android.widget.ImageButton>(id)?.imageTintList = iconTint }
        styleMediaButton()
        // Touchpad icon is an ImageView (no button wrapper has the icon directly)
        findViewById<android.widget.ImageView>(R.id.iv_touchpad_icon)?.imageTintList = iconTint
        findViewById<android.widget.ImageView>(R.id.iv_dpad_icon)?.imageTintList = iconTint
        // App settings gear: tint with primaryText so it's visible in both modes
        findViewById<android.widget.ImageButton>(R.id.btn_app_settings)?.imageTintList =
            ColorStateList.valueOf(theme.primaryText)
        // OK button: slightly lighter than the d-pad ring, same text color as theme
        val okBtn = findViewById<Button>(R.id.btn_ok)
        okBtn?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(theme.dpadOkBg)
        }
        okBtn?.setTextColor(theme.primaryText)
        findViewById<View>(R.id.pad_surface)?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28f * resources.displayMetrics.density
            setColor(theme.dpadRingBg)
        }
        findViewById<android.widget.ImageView>(R.id.iv_pad_icon)?.imageTintList =
            ColorStateList.valueOf(theme.secondaryText)
        // Numpad dialer: type colors and ghost-key fills derived from the theme so the
        // chrome-less look holds on light themes too
        val density = resources.displayMetrics.density
        fun ghostKey() = GradientDrawable().apply {
            cornerRadius = 18f * density
            setColor((theme.primaryText and 0x00FFFFFF) or (0x0C shl 24))
        }
        findViewById<Button>(R.id.btn_numpad)?.setTextColor(theme.primaryText)
        listOf(R.id.btn_num_0, R.id.btn_num_1, R.id.btn_num_2, R.id.btn_num_3,
               R.id.btn_num_4, R.id.btn_num_5, R.id.btn_num_6, R.id.btn_num_7,
               R.id.btn_num_8, R.id.btn_num_9, R.id.btn_num_dash,
               R.id.btn_np_ch_up, R.id.btn_np_ch_down, R.id.btn_np_enter)
            .forEach { id -> findViewById<Button>(id)?.apply {
                setTextColor(theme.primaryText)
                background = ghostKey()
            } }
        findViewById<Button>(R.id.btn_num_list)?.apply {
            setTextColor(theme.secondaryText)
            background = ghostKey()
        }

        listOf(R.id.btn_np_guide, R.id.btn_np_info, R.id.btn_np_cc, R.id.btn_np_exit, R.id.btn_np_tv)
            .forEach { id -> findViewById<Button>(id)?.setTextColor(theme.secondaryText) }
        findViewById<TextView>(R.id.tv_np_readout)?.setTextColor(
            (theme.primaryText and 0x00FFFFFF) or (0x40 shl 24))
        findViewById<android.widget.ImageButton>(R.id.btn_numpad_close)?.imageTintList = iconTint
        window.statusBarColor = theme.windowBg
        window.navigationBarColor = theme.windowBg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val flags = window.decorView.systemUiVisibility
            window.decorView.systemUiVisibility = if (theme.statusBarLightIcons)
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            else
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        }
    }

    private fun setStatus(status: TvStatus) {
        tvConnected = (status == TvStatus.CONNECTED)
        val dot = findViewById<View>(R.id.status_dot)
        val color = when (status) {
            TvStatus.CHECKING     -> 0xFF888888.toInt()
            TvStatus.CONNECTED    -> 0xFF4CAF50.toInt()
            TvStatus.SEARCHING,
            TvStatus.PAIRING      -> 0xFFFF9800.toInt()
            TvStatus.DISCONNECTED -> 0xFFF44336.toInt()
        }
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun startWatching() {
        stopWatching?.invoke()
        stopWatching = null
        if (client.tvIp.isBlank()) {
            setStatus(TvStatus.SEARCHING)
            autoDiscover()
            return
        }
        // Starts the pointer's TLS handshake alongside the command session's instead of after the
        // "TV is on" report; it registers once the command session has
        client.warmPointerSession()
        startPlayStateWatch()
        stopWatching = client.watchPower { p ->
            runOnUiThread { applyPresence(p) }
            TvIpHeal.onPresence(this, p, client.unreachableNeverOpened) {
                // The watcher is asleep on its retry pause with the old address; a new one connects at once
                runOnUiThread { if (stopWatching != null) startWatching() }
            }
        }
    }

    private fun startPlayStateWatch() {
        stopPlayStateWatch()
        // Another TV's state and last key say nothing about this one
        if (playToggleIp != client.tvIp) {
            playToggle = PlayToggle()
            playToggleIp = client.tvIp
        }
        val watch = ++mediaWatchGen
        stopMediaWatch = client.watchForegroundMedia { payload ->
            // An answer still queued from the watch before a restart may be another TV's
            runOnUiThread { if (watch == mediaWatchGen) playToggle.report(payload) }
        }
    }

    private fun stopPlayStateWatch() {
        stopMediaWatch?.invoke()
        stopMediaWatch = null
        ++mediaWatchGen
        // Whatever it last said can be out of date by the time the screen is back
        playToggle.report(null)
    }

    private fun applyPresence(p: WebOsClient.Presence) {
        if (stopWatching == null) return
        val wasOn = tvConnected
        when (p) {
            WebOsClient.Presence.Unknown      -> setStatus(TvStatus.CHECKING)
            WebOsClient.Presence.Unreachable  -> setStatus(TvStatus.DISCONNECTED)
            WebOsClient.Presence.NeedsPairing -> setStatus(TvStatus.PAIRING)
            is WebOsClient.Presence.Reported -> {
                setStatus(if (p.isOn) TvStatus.CONNECTED else TvStatus.DISCONNECTED)
                if (p.isOn) client.warmPointerSession()
                setScreenOffButton(p.isOn && p.screenOff)
            }
        }
        if (tvConnected && !wasOn) {
            statusHandler.removeCallbacks(levelsRefresh)
            statusHandler.post(levelsRefresh)
            // Refreshes the cached input list so the after-wake picker has it with the TV off
            Thread { client.getExternalInputList() }.start()
        } else if (!tvConnected) {
            statusHandler.removeCallbacks(levelsRefresh)
        }
    }

    // Backlight has no push channel, so the levels are polled while the TV is on
    private val levelsRefresh = object : Runnable {
        override fun run() {
            if (!tvConnected || stopWatching == null) return
            Thread {
                val s = client.getTvState() ?: return@Thread
                runOnUiThread {
                    s.brightness?.let { setBrightnessBar(it) }
                    s.volume?.let { setVolumeState(it, s.muted) }
                }
            }.start()
            statusHandler.postDelayed(this, levelsInterval)
        }
    }

    private fun tvIsOn() =
        (client.awaitPresence(3_000) as? WebOsClient.Presence.Reported)?.isOn == true

    // WoL, then retry the action until webOS answers: ~3 s from Quick Start standby,
    // 15-20 s from a cold boot. A TV woken over the network can come up with its panel
    // dark, so the screen is forced on afterwards.
    private fun wakeTv(gen: Int, action: () -> WebOsClient.Result) {
        client.sendWakeOnLan()
        TvIpHeal.onWake()
        val hintAfter = appPrefs.getInt("wake_hint_after_s", WAKE_HINT_FIRST_S)
        val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        repeat(maxOf(WAKE_RETRIES, hintAfter + 1)) { i ->
            if (wakeHomeGen != gen) return
            if (i == hintAfter) runOnUiThread { showWakeHint() }
            // Attempts that overlap all wait on the same connecting command session and are
            // released together when it registers, so each would send the action
            if (inFlight.compareAndSet(false, true)) Thread {
                try {
                    if (wakeHomeGen == gen && action() is WebOsClient.Result.Success) {
                        ++wakeHomeGen
                        client.turnOnScreen()
                        runOnUiThread { wakeHint?.dismiss() }
                    }
                } finally {
                    inFlight.set(false)
                }
            }.start()
            Thread.sleep(1_000)
        }
    }

    private val WAKE_RETRIES = 25
    private val WAKE_HINT_FIRST_S = 10
    private val WAKE_HINT_STEP_S = 5
    private val WAKE_HINT_MAX_S = 60
    private var wakeHint: android.app.Dialog? = null

    // Every "the power button doesn't turn the TV on" report so far was one of two TV
    // settings. The hint waits a little longer each time it has been shown, so a TV that
    // is merely slow to boot doesn't keep triggering it.
    private fun showWakeHint() {
        if (isFinishing || wakeHint?.isShowing == true) return
        val shownAfter = appPrefs.getInt("wake_hint_after_s", WAKE_HINT_FIRST_S)
        appPrefs.edit().putInt("wake_hint_after_s", minOf(shownAfter + WAKE_HINT_STEP_S, WAKE_HINT_MAX_S)).apply()
        val hasIr = (getSystemService(CONSUMER_IR_SERVICE) as? ConsumerIrManager)?.hasIrEmitter() == true
        val body = "The TV hasn't answered yet. If it is still dark, check these two settings on the TV:" +
            "\n\n• Turn on via Wi-Fi (TV On With Mobile): Settings › General › Devices › External Devices. " +
            "On 2025 and newer sets it is Support › IP control settings › Wake on LAN." +
            "\n\n• Quick Start+ (Always Ready on 2022 and newer sets): Settings › General. " +
            "Without it the TV's network goes to sleep a few minutes after switching off, so waking only works right after." +
            (if (hasIr) "\n\nThis phone has an infrared blaster: hold Power to turn the TV on with that instead." else "")
        wakeHint = showWarningSheet(
            chipText = "NO ANSWER FROM TV",
            title = "Is the TV not turning on?",
            body = body,
            buttonText = "Got it",
            cancelClosesScreen = false,
            onAccept = { wakeHint = null },
            onCancel = { wakeHint = null }
        )
    }

    private val appPrefs by lazy { getSharedPreferences("webos", MODE_PRIVATE) }

    // Debug-only: lets the store-video script animate a slider from adb
    // (am broadcast -a com.nic.lgpower.DEMO_DRAG --es pill volume --ei from 18 --ei to 90 --ei ms 700)
    private val demoDrags = mutableMapOf<Int, (Int, Int, Long) -> Unit>()
    private val LOCK_HOLD_MS = 600L   // hold on the Touchpad button before it locks
    private var demoReceiver: android.content.BroadcastReceiver? = null

    // Once per update, covering every release since the app was last opened. No marker
    // means the user updated from before release notes existed, so only the current
    // release is shown. The marker is written on dismiss so a killed app shows it again.
    private fun maybeShowWhatsNew() {
        val lastSeen = appPrefs.getInt("last_seen_version", -1)
        if (lastSeen >= BuildConfig.VERSION_CODE) return
        val releases = if (lastSeen < 0) ReleaseNotes.all.take(1) else ReleaseNotes.since(lastSeen)
        if (releases.isEmpty()) return
        showReleaseNotesDialog("What's new", releases, "Got it") {
            appPrefs.edit().putInt("last_seen_version", BuildConfig.VERSION_CODE).apply()
        }
    }

    /** The title is the active TV's name and opens the saved-TV picker. */
    private fun setupTitlePicker() {
        val title = findViewById<TextView>(R.id.tv_main_title)
        val theme = ThemeManager.getActiveTheme(this)
        val d = resources.displayMetrics.density
        title.text = TvStore.activeName(appPrefs)
        title.compoundDrawableTintList = ColorStateList.valueOf(theme.secondaryText)
        // Pressed state hugs the text as a rounded pill; the borderless ripple is a circle
        title.background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x22)),
            null,
            GradientDrawable().apply { cornerRadius = 12 * d; setColor(android.graphics.Color.WHITE) })
        title.setOnClickListener {
            val tvs = TvStore.list(appPrefs)
            val activeId = TvStore.activeId(appPrefs)
            val items = tvs.map { Triple(it.id, it.name, it.id == activeId) } + Triple("__add", "Add another TV…", false)
            showPickerSheet("TVs", items, onLongPress = { id -> if (id != "__add") showTvActions(id) }) { id ->
                when {
                    id == "__add" -> startActivity(android.content.Intent(this, SetupActivity::class.java)
                        .putExtra(SetupActivity.EXTRA_ADD_TV, true))
                    id != activeId -> { TvStore.switchTo(appPrefs, id); recreate() }
                }
            }
        }
    }

    private fun showTvActions(id: String) {
        val tv = TvStore.list(appPrefs).firstOrNull { it.id == id } ?: return
        showPickerSheet(tv.name, listOf(Triple("rename", "Rename", false), Triple("remove", "Remove", false))) { action ->
            when (action) {
                "rename" -> showRenameDialog(tv)
                "remove" -> showWarningSheet(
                    chipText = "REMOVE TV",
                    title = "Remove ${tv.name}?",
                    body = "The pairing with this TV is forgotten. You can add it again from the TV picker, which asks the TV to pair once more.",
                    buttonText = "Remove",
                    cancelClosesScreen = false,
                    onAccept = {
                        TvStore.remove(appPrefs, id)
                        if (client.tvIp.isBlank()) {
                            startActivity(android.content.Intent(this, SetupActivity::class.java)); finish()
                        } else recreate()
                    }
                )
            }
        }
    }

    private fun showRenameDialog(tv: TvStore.Tv) {
        val theme = ThemeManager.getActiveTheme(this)
        val d = resources.displayMetrics.density
        val field = EditText(this).apply {
            setText(tv.name); selectAll()
            setSingleLine()
            setTextColor(theme.primaryText)
            background = GradientDrawable().apply {
                setColor(theme.windowBg); cornerRadius = 10 * d
                setStroke((1f * d).toInt(), theme.btnGhostBorder)
            }
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
        }
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
            addView(field)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Rename TV")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                TvStore.rename(appPrefs, tv.id, field.text.toString())
                findViewById<TextView>(R.id.tv_main_title).text = TvStore.activeName(appPrefs)
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(theme.surfaceBg); cornerRadius = 16 * d })
        dialog.show()
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.setTextColor(theme.primaryText)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(theme.btnAccentBg)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(theme.secondaryText)
        field.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun applyPadMode() {
        val pad = appPrefs.getBoolean(PREF_PAD_INSTEAD_OF_DPAD, false)
        if (!pad) dpadSwapped = false
        findViewById<View>(R.id.dpad_group).visibility = if (pad && !dpadSwapped) View.GONE else View.VISIBLE
        findViewById<View>(R.id.pad_surface).visibility = if (pad && !dpadSwapped) View.VISIBLE else View.GONE
        findViewById<View>(R.id.touchpad_col).visibility = if (pad) View.GONE else View.VISIBLE
        findViewById<View>(R.id.dpad_btn_col).visibility = if (pad) View.VISIBLE else View.GONE
    }

    private fun configureRightPill() {
        if (RightPill.get(appPrefs) == RightPill.CHANNEL) setupChannelPill()
        else setupBrightnessPill()
    }

    private fun setupBrightnessPill() {
        findViewById<View>(R.id.brightness_bar).visibility = View.VISIBLE
        findViewById<android.widget.ImageButton>(R.id.btn_brightness_up).setImageResource(R.drawable.ic_brightness_up)
        findViewById<android.widget.ImageButton>(R.id.btn_brightness_down).setImageResource(R.drawable.ic_brightness_down)
        setupPillDrag(
            pillId = R.id.brightness_pill,
            barId  = R.id.brightness_bar,
            getLevel = { currentBrightness },
            onTapUp   = { val lvl = ((currentBrightness ?: 50) + 5).coerceIn(0, 100)
                          setBrightnessBar(lvl)
                          Thread { client.setBrightness(lvl) }.start() },
            onTapDown = { val lvl = ((currentBrightness ?: 50) - 5).coerceIn(0, 100)
                          setBrightnessBar(lvl)
                          Thread { client.setBrightness(lvl) }.start() },
            onDragEnd = { level ->
                statusHandler.removeCallbacks(brightnessSendLoop)
                brightnessSendRunnable = null
                setBrightnessBar(level)
                Thread { client.setBrightness(level); scheduleBrightnessRefresh() }.start()
            },
            onDragMove = { level ->
                brightnessDragLevel = level
                if (brightnessSendRunnable == null) {
                    brightnessSendRunnable = brightnessSendLoop
                    statusHandler.post(brightnessSendLoop)
                }
            },
            sliderEnabled = { true },
            swipeEnabled = { appPrefs.getBoolean(PREF_BRIGHTNESS_SWIPE, true) },
            onActionUp = { scheduleBrightnessRefresh() }
        )
    }

    private fun setupChannelPill() {
        val bar   = findViewById<View>(R.id.brightness_bar)
        val label = findViewById<TextView>(R.id.brightness_label)
        val pill  = findViewById<View>(R.id.brightness_pill)
        bar.visibility = View.INVISIBLE
        label.text = ""
        findViewById<android.widget.ImageButton>(R.id.btn_brightness_up).setImageResource(R.drawable.ic_channel_up)
        findViewById<android.widget.ImageButton>(R.id.btn_brightness_down).setImageResource(R.drawable.ic_channel_down)
        val pillFrame = pill as? android.widget.FrameLayout
        val hlColor = highlightColor()
        val halfH = pill.layoutParams?.height?.div(2) ?: (115 * resources.displayMetrics.density).toInt()
        pill.findViewWithTag<View?>("pill_hl_top")?.let { pillFrame?.removeView(it) }
        pill.findViewWithTag<View?>("pill_hl_bot")?.let { pillFrame?.removeView(it) }
        val topHl = View(this).apply {
            tag = "pill_hl_top"; isClickable = false; isFocusable = false
            visibility = View.INVISIBLE; setBackgroundColor(hlColor)
        }
        val botHl = View(this).apply {
            tag = "pill_hl_bot"; isClickable = false; isFocusable = false
            visibility = View.INVISIBLE; setBackgroundColor(hlColor)
        }
        pillFrame?.addView(topHl, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, halfH
        ).apply { gravity = android.view.Gravity.TOP })
        pillFrame?.addView(botHl, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, halfH
        ).apply { gravity = android.view.Gravity.BOTTOM })
        pill.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.y < v.height / 2f) { topHl.visibility = View.VISIBLE; botHl.visibility = View.INVISIBLE }
                    else { topHl.visibility = View.INVISIBLE; botHl.visibility = View.VISIBLE }
                }
                MotionEvent.ACTION_UP -> {
                    topHl.visibility = View.INVISIBLE; botHl.visibility = View.INVISIBLE
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (event.y < v.height / 2f) sendKeyCommand { client.channelUp() }
                    else sendKeyCommand { client.channelDown() }
                }
                MotionEvent.ACTION_CANCEL -> { topHl.visibility = View.INVISIBLE; botHl.visibility = View.INVISIBLE }
            }
            true
        }
    }

    private fun setupPillDrag(
        pillId: Int,
        barId: Int,
        getLevel: () -> Int?,
        onTapUp: () -> Unit,
        onTapDown: () -> Unit,
        onDragEnd: (Int) -> Unit,
        onDragMove: ((Int) -> Unit)? = null,
        sliderEnabled: () -> Boolean = { true },
        swipeEnabled: () -> Boolean = { true },
        onActionUp: (() -> Unit)? = null
    ) {
        val pill = findViewById<View>(pillId)
        val bar  = findViewById<View>(barId)
        val pillHeightPx = resources.getDimensionPixelSize(R.dimen.dpad_size)
        val dragThreshold = 10 * resources.displayMetrics.density
        if (BuildConfig.DEBUG) demoDrags[pillId] = { from, to, ms ->
            val label = (pill.parent as? android.view.ViewGroup)?.getChildAt(0) as? TextView
            ValueAnimator.ofInt(from, to).apply {
                duration = ms
                interpolator = android.view.animation.DecelerateInterpolator(1.8f)
                addUpdateListener { a ->
                    val level = a.animatedValue as Int
                    bar.layoutParams = bar.layoutParams.also { it.height = (pillHeightPx * level / 100f).toInt() }
                    bar.requestLayout()
                    label?.text = level.toString()
                    onDragMove?.invoke(level)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) { onDragEnd(to); onActionUp?.invoke() }
                })
                start()
            }
        }
        var startY = 0f
        var isDragging = false
        // A swipe with swiping off is neither a drag nor a tap, so lifting the finger must not
        // fall through to the half-pill tap.
        var swipeIgnored = false
        var lastHapticLevel = -1

        val repeatHandler = Handler(Looper.getMainLooper())
        var repeatIsUp = true
        val repeatRunnable = object : Runnable {
            override fun run() {
                if (repeatIsUp) onTapUp() else onTapDown()
                pill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                repeatHandler.postDelayed(this, 120L)
            }
        }

        // Half-height highlight overlays — clipped to pill shape via clipToOutline on the FrameLayout
        val hlColor = highlightColor()
        val halfH = pillHeightPx / 2
        val pillFrame = pill as? android.widget.FrameLayout
        pill.findViewWithTag<View?>("pill_hl_top")?.let { pillFrame?.removeView(it) }
        pill.findViewWithTag<View?>("pill_hl_bot")?.let { pillFrame?.removeView(it) }
        val topHl = View(this).apply {
            tag = "pill_hl_top"; isClickable = false; isFocusable = false
            visibility = View.INVISIBLE; setBackgroundColor(hlColor)
        }
        val botHl = View(this).apply {
            tag = "pill_hl_bot"; isClickable = false; isFocusable = false
            visibility = View.INVISIBLE; setBackgroundColor(hlColor)
        }
        pillFrame?.addView(topHl, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, halfH
        ).apply { gravity = android.view.Gravity.TOP })
        pillFrame?.addView(botHl, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, halfH
        ).apply { gravity = android.view.Gravity.BOTTOM })

        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.y
                    isDragging = false
                    swipeIgnored = false
                    lastHapticLevel = -1
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (event.y < pillHeightPx / 2f) { topHl.visibility = View.VISIBLE; botHl.visibility = View.INVISIBLE }
                    else { topHl.visibility = View.INVISIBLE; botHl.visibility = View.VISIBLE }
                    if (!sliderEnabled()) {
                        repeatIsUp = event.y < pillHeightPx / 2f
                        if (repeatIsUp) onTapUp() else onTapDown()
                        repeatHandler.postDelayed(repeatRunnable, 400L)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (sliderEnabled()) {
                        if (!isDragging && !swipeIgnored && abs(event.y - startY) > dragThreshold) {
                            topHl.visibility = View.INVISIBLE; botHl.visibility = View.INVISIBLE
                            if (swipeEnabled()) isDragging = true else swipeIgnored = true
                        }
                        if (isDragging) {
                            val level = ((1f - event.y / pillHeightPx) * 100).toInt().coerceIn(0, 100)
                            val targetHeight = (pillHeightPx * level / 100f).toInt()
                            bar.layoutParams = bar.layoutParams.also { it.height = targetHeight }
                            bar.requestLayout()
                            onDragMove?.invoke(level)
                            val parent = pill.parent as? android.view.ViewGroup
                            (parent?.getChildAt(0) as? TextView)?.text = level.toString()
                            if (lastHapticLevel == -1 || abs(level - lastHapticLevel) >= 3) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                lastHapticLevel = level
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    topHl.visibility = View.INVISIBLE; botHl.visibility = View.INVISIBLE
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    repeatHandler.removeCallbacks(repeatRunnable)
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (sliderEnabled()) {
                        if (isDragging) {
                            val level = ((1f - event.y / pillHeightPx) * 100).toInt().coerceIn(0, 100)
                            onDragEnd(level)
                        } else if (!swipeIgnored) {
                            if (event.y < pillHeightPx / 2f) onTapUp() else onTapDown()
                        }
                    }
                    onActionUp?.invoke()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    topHl.visibility = View.INVISIBLE; botHl.visibility = View.INVISIBLE
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    repeatHandler.removeCallbacks(repeatRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private val volumeRefreshRunnable = Runnable {
        Thread {
            val state = client.getVolume()
            if (state != null) runOnUiThread { setVolumeState(state.volume, state.muted) }
        }.start()
    }

    private fun scheduleVolumeRefresh() {
        statusHandler.removeCallbacks(volumeRefreshRunnable)
        statusHandler.postDelayed(volumeRefreshRunnable, 200)
    }

    private fun setVolumeState(level: Int, muted: Boolean) {
        currentVolume = level
        currentMuted = muted
        appPrefs.edit().putInt("last_volume", level).putBoolean("last_muted", muted).apply()
        findViewById<TextView>(R.id.volume_label)?.text = level.toString()
        val bar = findViewById<View>(R.id.volume_bar) ?: return
        val pillHeightPx = resources.getDimensionPixelSize(R.dimen.dpad_size)
        val targetHeight = (pillHeightPx * level / 100f).toInt()
        bar.layoutParams = bar.layoutParams.also { it.height = targetHeight }
        bar.requestLayout()
        // Gray out bar when muted
        bar.backgroundTintList = ColorStateList.valueOf(
            if (muted) 0x66888888.toInt() else 0x664FC3F7.toInt()
        )
        val muteBtn = findViewById<android.widget.ImageButton>(R.id.btn_mute)
        val theme = ThemeManager.getActiveTheme(this)
        if (muted) {
            muteBtn?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(theme.btnAccentBg)
            }
            muteBtn?.imageTintList = ColorStateList.valueOf(theme.btnAccentText)
        } else {
            muteBtn?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(theme.circleBtnBg)
            }
            muteBtn?.imageTintList = ColorStateList.valueOf(theme.circleBtnIconTint)
        }
    }

    private val brightnessRefreshRunnable = Runnable {
        Thread {
            val level = client.getBrightness()
            if (level != null) runOnUiThread { setBrightnessBar(level) }
        }.start()
    }

    private fun scheduleBrightnessRefresh() {
        statusHandler.removeCallbacks(brightnessRefreshRunnable)
        statusHandler.postDelayed(brightnessRefreshRunnable, 200)
    }

    private fun setBrightnessBar(level: Int) {
        currentBrightness = level
        appPrefs.edit().putInt("last_brightness", level).apply()
        if (RightPill.get(appPrefs) == RightPill.CHANNEL) return
        findViewById<TextView>(R.id.brightness_label)?.text = level.toString()
        val bar = findViewById<View>(R.id.brightness_bar) ?: return
        val pillHeightPx = resources.getDimensionPixelSize(R.dimen.dpad_size)
        val targetHeight = (pillHeightPx * level / 100f).toInt()
        bar.layoutParams = bar.layoutParams.also { it.height = targetHeight }
        bar.requestLayout()
    }

    private fun setScreenOffButton(isOff: Boolean) {
        currentScreenOff = isOff
        val btn = findViewById<android.widget.ImageButton>(R.id.btn_screen_off) ?: return
        val theme = ThemeManager.getActiveTheme(this)
        if (isOff) {
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(theme.btnAccentBg)
            }
            btn.imageTintList = ColorStateList.valueOf(theme.btnAccentText)
        } else {
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(theme.circleBtnBg)
            }
            btn.imageTintList = ColorStateList.valueOf(theme.circleBtnIconTint)
        }
    }

    private fun autoDiscover() {
        if (discovering) return
        discovering = true
        Thread {
            val found = TvDiscovery.discover(this)
            runOnUiThread {
                discovering = false
                if (found.isNotEmpty()) {
                    client.saveTvIp(found[0])
                    startWatching()
                } else {
                    setStatus(TvStatus.DISCONNECTED)
                }
            }
        }.start()
    }

    private fun refreshShortcuts() {
        val container = findViewById<LinearLayout>(R.id.shortcuts_row)
        container.removeAllViews()
        val shortcuts = client.loadShortcuts()
        val density = resources.displayMetrics.density
        val gap = (8 * density).toInt()
        val rowHeight = (52 * density).toInt()
        val theme = ThemeManager.getActiveTheme(this)

        // One row up to 2 shortcuts, otherwise two rows split as evenly as possible
        val perRow = if (shortcuts.size <= 2) shortcuts.size else (shortcuts.size + 1) / 2
        val chunks = shortcuts.chunked(perRow.coerceAtLeast(1))

        chunks.forEachIndexed { rowIndex, chunk ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, rowHeight
                ).also { if (rowIndex > 0) it.topMargin = gap }
            }

            chunk.forEachIndexed { colIndex, app ->
                val pillColor = client.loadCachedColor(app.id) ?: theme.circleBtnBg
                val pillBg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 16 * density
                    setColor(pillColor)
                }

                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    background = pillBg
                    isClickable = true
                    isFocusable = true
                    setRipple(this, rippleColor(theme), 16f)
                    setOnTouchListener { v, event ->
                        when (event.action) {
                            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(70).start()
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                        }
                        false
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        val gen = ++wakeHomeGen
                        Thread {
                            if (tvIsOn()) client.launchApp(app.id) else wakeTv(gen) { client.launchApp(app.id) }
                        }.start()
                    }
                }

                val label = TextView(this).apply {
                    text = app.title
                    textSize = if (perRow >= 3) 12f else 14f
                    setTextColor(0xFFFFFFFF.toInt())
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                item.addView(label)

                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                if (colIndex > 0) params.marginStart = gap
                row.addView(item, params)
            }

            container.addView(row)
        }
    }


    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                currentVolume?.let { setVolumeState((it + 1).coerceIn(0, 100), currentMuted) }
                sendKeyCommand { client.volumeUp() }
                scheduleVolumeRefresh()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                currentVolume?.let { setVolumeState((it - 1).coerceIn(0, 100), currentMuted) }
                sendKeyCommand { client.volumeDown() }
                scheduleVolumeRefresh()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        TestLog.touch(ev)
        if (ev.action == MotionEvent.ACTION_DOWN) {
            colorRowJustDismissed = false
            dpadJustDismissed = false
            if (dpadSwapped) {
                val rect = android.graphics.Rect()
                findViewById<View>(R.id.dpad_group).getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    dpadJustDismissed = true
                    setDpadSwapped(false)
                }
            }
            if (colorRowOpen) {
                val colorRow = slideRow()
                val rect = android.graphics.Rect()
                colorRow.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    colorRowJustDismissed = true
                    colorRowOpen = false
                    colorRow.visibility = View.GONE
                    findViewById<View>(R.id.normal_bottom_row).visibility = View.VISIBLE
                    styleMediaButton()
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            isLocked   -> exitTouchpadFn?.invoke()
            numpadOpen -> setNumpadMode(false)
            else       -> super.onBackPressed()
        }
    }

    private fun setDpadSwapped(on: Boolean) {
        dpadSwapped = on
        applyPadMode()
    }

    private fun setNumpadMode(open: Boolean) {
        numpadOpen = open
        findViewById<View>(R.id.numpad_scroll).visibility = if (open) View.VISIBLE else View.GONE
        findViewById<View>(R.id.main_scroll).visibility   = if (open) View.GONE else View.VISIBLE
    }

    // Ghost readout: echo typed digits like the TV's own channel display, then fade out
    private val readoutHandler = Handler(Looper.getMainLooper())

    private fun echoReadout(s: String) {
        val tv = findViewById<TextView>(R.id.tv_np_readout) ?: return
        readoutHandler.removeCallbacksAndMessages(null)
        tv.animate().cancel()
        tv.alpha = 1f
        val current = if (tv.text.length >= 4) "" else tv.text.toString()
        tv.text = current + s
        readoutHandler.postDelayed({
            tv.animate().alpha(0f).setDuration(600).withEndAction {
                tv.text = ""
                tv.alpha = 1f
            }.start()
        }, 2000)
    }

    private var picturePickerPending = false

    private fun showPicturePicker() {
        // The first opening can wait on the TV, and a second tap meanwhile must not stack another sheet
        if (picturePickerPending) return
        picturePickerPending = true
        val tv = TvStore.activeId(appPrefs)
        Thread {
            val (current, modes) = client.getPicturePickerState()
            runOnUiThread {
                picturePickerPending = false
                if (isFinishing || isDestroyed || TvStore.activeId(appPrefs) != tv) return@runOnUiThread
                displayPicturePicker(modes, current)
            }
        }.start()
    }


    private fun displayPicturePicker(modes: List<Pair<String, String>>, current: String?) {
        showPickerSheet("Picture Mode", modes.map { (id, label) -> Triple(id, label, id == current) }) { id ->
            sendCommand { client.setPictureMode(id) }
        }
    }

    private fun showSoundPicker() {
        val modes = listOf(
            "standard"    to "Standard",
            "movie"       to "Movie",
            "music"       to "Music",
            "sports"      to "Sports",
            "game"        to "Game",
            "news"        to "News",
            "aiSoundPlus" to "AI Sound+",
        )
        Thread {
            val current = client.getSoundMode()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                displaySoundPicker(modes, current)
            }
        }.start()
    }

    private fun displaySoundPicker(modes: List<Pair<String, String>>, current: String?) {
        showPickerSheet("Sound Mode", modes.map { (id, label) -> Triple(id, label, id == current) }) { id ->
            sendCommand { client.setSoundMode(id) }
        }
    }

    private fun showInputPicker(inputs: List<WebOsClient.InputSource>) {
        showPickerSheet("Input Source", inputs.map { Triple(it.id, it.label, false) }) { id ->
            sendCommand { client.switchInput(id) }
        }
    }

    private fun showTextInputDialog() {
        val dialog = android.app.Dialog(this)
        dialog.setContentView(R.layout.dialog_keyboard_input)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(android.view.Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.88f)
            attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
        }

        val theme = ThemeManager.getActiveTheme(this)
        val d = resources.displayMetrics.density

        dialog.findViewById<LinearLayout>(R.id.keyboard_card).background = GradientDrawable().apply {
            setColor(theme.circleBtnBg)
            cornerRadius = 23 * d
        }

        val editText = dialog.findViewById<EditText>(R.id.keyboard_input)
        editText.setTextColor(theme.primaryText)
        editText.setHintTextColor(theme.secondaryText)

        val sendBtn = dialog.findViewById<ImageButton>(R.id.keyboard_send)
        sendBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#555555"))
        }
        sendBtn.imageTintList = ColorStateList.valueOf(Color.WHITE)

        val status = dialog.findViewById<TextView>(R.id.keyboard_status)
        status.background = GradientDrawable().apply {
            setColor(theme.circleBtnBg)
            cornerRadius = 16 * d
        }
        // The error stays up until the next send; the focus hint comes and goes with the TV.
        // Once the TV has refused typing, Send opens the text as a web search on the TV instead
        var error: String? = null
        var focus = KeyboardFocus.UNKNOWN
        var searchOnly = TypingSupport.isRefused(appPrefs)
        fun showStatus() {
            val e = error
            when {
                e != null -> { status.text = e; status.setTextColor(0xFFE05555.toInt()) }
                searchOnly -> {
                    status.text = "Newer LG TVs (webOS 25 and 26) block typing from apps. Send searches the web on the TV instead."
                    status.setTextColor(theme.secondaryText)
                }
                focus == KeyboardFocus.NO_FIELD -> {
                    status.text = "Select a text field on the TV first"
                    status.setTextColor(theme.secondaryText)
                }
                else -> { status.text = ""; status.visibility = View.GONE; return }
            }
            status.visibility = View.VISIBLE
        }
        if (searchOnly) showStatus()
        // A firmware update lifts the refusal; the version is read now, so the sheet leaves search
        // mode on its own when the TV reports a new one
        Thread {
            client.refreshSoftwareVersion()
            if (searchOnly && !TypingSupport.isRefused(appPrefs)) runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                searchOnly = false
                showStatus()
            }
        }.start()

        fun send() {
            // The IME's Send action still fires while the button is disabled for a send in flight
            if (!sendBtn.isEnabled) return
            val text = editText.text.toString()
            if (text.isEmpty()) { dialog.dismiss(); return }
            sendBtn.isEnabled = false
            window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val search = searchOnly
            Thread {
                val result: WebOsClient.TypeResult = if (search) {
                    when (val r = client.openInBrowser(text)) {
                        is WebOsClient.Result.Success -> WebOsClient.TypeResult.Typed
                        is WebOsClient.Result.NeedsPairing -> WebOsClient.TypeResult.NeedsPairing
                        is WebOsClient.Result.Error -> WebOsClient.TypeResult.Failed(
                            if (isPermissionError(r.message)) "This TV won't open links from this app" else r.message)
                    }
                } else client.typeText(text)
                if (result is WebOsClient.TypeResult.Refused) TypingSupport.markRefused(appPrefs)
                runOnUiThread {
                    sendBtn.isEnabled = true
                    if (result is WebOsClient.TypeResult.Typed) { dialog.dismiss(); return@runOnUiThread }
                    if (result is WebOsClient.TypeResult.Refused) searchOnly = true
                    if (!dialog.isShowing) {
                        if (result is WebOsClient.TypeResult.Failed && !isFinishing)
                            Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    error = when (result) {
                        is WebOsClient.TypeResult.NeedsPairing -> "Accept pairing on your TV, then try again"
                        is WebOsClient.TypeResult.Failed -> result.message.ifEmpty { "The TV rejected the text" }
                        else -> null
                    }
                    showStatus()
                }
            }.start()
        }

        sendBtn.setOnClickListener { send() }
        editText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
        editText.doAfterTextChanged { if (error != null) { error = null; showStatus() } }

        val stopFocusWatch = client.watchKeyboardFocus { f ->
            runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                focus = f
                showStatus()
            }
        }

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        stopKeyboardFocus = stopFocusWatch
        dialog.setOnDismissListener {
            stopFocusWatch()
            stopKeyboardFocus = null
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED)
        }

        dialog.show()
        editText.requestFocus()
    }

    private fun setRepeatListener(view: View, block: () -> WebOsClient.Result) {
        val repeatHandler = Handler(Looper.getMainLooper())
        val vibrator = getSystemService(Vibrator::class.java)
        val repeatRunnable = object : Runnable {
            override fun run() {
                vibrator?.vibrate(VibrationEffect.createOneShot(24, 48))
                Thread { block() }.start()
                repeatHandler.postDelayed(this, 120L)
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animPress(v)
                    v.isPressed = true
                    sendCommand(block)
                    repeatHandler.postDelayed(repeatRunnable, 400L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animRelease(v)
                    v.isPressed = false
                    repeatHandler.removeCallbacks(repeatRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun sendCommand(block: () -> WebOsClient.Result) = runCommand(block) { Thread(it).start() }

    private fun sendPlayKey(key: String) {
        val toggle = playToggle
        sendKeyCommand({ toggle.settled(key, it is WebOsClient.Result.Success) }) { client.pressKey(key) }
    }

    private fun sendKeyCommand(block: () -> WebOsClient.Result) = sendKeyCommand({}, block)

    private fun sendKeyCommand(onDone: (WebOsClient.Result?) -> Unit, block: () -> WebOsClient.Result) {
        keyBacklog.incrementAndGet()
        val queuedAt = keyGate.now()
        runCommand({ try { runKey(queuedAt, block) } finally { keyBacklog.decrementAndGet() } }, onDone) { keyExecutor.execute(it) }
    }

    // A null result is a press skipped behind a failed one, which already toasted
    private fun runCommand(block: () -> WebOsClient.Result?, onDone: (WebOsClient.Result?) -> Unit = {}, launch: (Runnable) -> Unit) {
        window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        launch(Runnable {
            val result = block()
            runOnUiThread {
                onDone(result)
                when (result) {
                    is WebOsClient.Result.NeedsPairing ->
                        Toast.makeText(this, "Accept pairing on your TV, then try again", Toast.LENGTH_LONG).show()
                    is WebOsClient.Result.Error ->
                        Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                    else -> {}
                }
            }
        })
    }
}
