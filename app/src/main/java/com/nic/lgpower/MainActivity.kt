package com.nic.lgpower

import android.annotation.SuppressLint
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
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.WindowManager
import androidx.appcompat.content.res.AppCompatResources
import android.graphics.drawable.GradientDrawable
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import kotlin.math.abs

class MainActivity : AppCompatActivity(), EditorScreen {

    override val client by lazy { WebOsClient(this) }

    companion object {
        const val PREF_TOUR_PENDING = Tour.PREF_MAIN
        const val PREF_PAD_INSTEAD_OF_DPAD = "touchpad_instead_of_dpad"
        const val PREF_VOLUME_SWIPE = "volume_swipe"
        const val PREF_BRIGHTNESS_SWIPE = "brightness_swipe"
        private const val MAX_KEY_BACKLOG = 2
        private const val HOLD_RISE_MS = 150L
    }
    // Key presses go through one thread so they reach the TV in the order they were tapped.
    private val keyExecutor = sendThread("key-send")

    // The idle thread times out because recreate() (theme, TV switch) builds a new executor
    // and never shuts the old one down; shutting it down instead could reject a late repeat tick.
    private fun sendThread(name: String) = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 10L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()
    ) { r -> Thread(r, name).apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }
    private val keyBacklog = java.util.concurrent.atomic.AtomicInteger(0)
    private val keyGate = KeyFailGate()
    private val holds = HoldTracker()
    private fun runKey(queuedAt: Long, block: () -> WebOsClient.Result): WebOsClient.Result? =
        keyGate.run(queuedAt, { it !is WebOsClient.Result.Success }, block)
    private var layoutScreen: LayoutScreen? = null
    // The tour points at the full remote's controls, so it gets that one whatever the TV uses
    private var tourShowsFullRemote = false
    private var dragCarryX = 0f
    private var dragCarryY = 0f
    private var discovering = false
    private var lastAppliedThemeId = ""
    private val statusHandler = Handler(Looper.getMainLooper())
    private var stopWatching: (() -> Unit)? = null
    private var stopMediaWatch: (() -> Unit)? = null
    private var mediaWatchGen = 0
    private var levelWatch: (() -> Unit)? = null
    private var levelWatchGen = 0
    private val volumeSync = LevelSync()
    private val brightnessSync = LevelSync()
    // What the TV last reported, for a layout that says what is on
    private var tvStatus = TvStatus.CHECKING
    private var mediaReport: JSONObject? = null
    private var appReport: JSONObject? = null
    private var stopAppWatch: (() -> Unit)? = null
    private var appWatchGen = 0
    private val appTitles = HashMap<String, String>()
    private val appTitlesAsked = HashSet<String>()
    private var playToggle = PlayToggle()
    private var playToggleIp: String? = null
    // A recreated activity never dismisses the old keyboard sheet, so its watcher is stopped here too
    private var stopKeyboardFocus: (() -> Unit)? = null

    private enum class TvStatus { CHECKING, CONNECTED, SEARCHING, PAIRING, DISCONNECTED }
    @Volatile private var tvConnected = false
    @Volatile private var wakeHomeGen = 0
    @Volatile private var currentBrightness: Int? = null
    @Volatile private var currentVolume: Int? = null
    @Volatile private var currentMuted: Boolean = false
    private val screenOffButton = ScreenOffLatch(::paintScreenOffButton)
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
    private var touchpadButtonTouch: View.OnTouchListener? = null
    private var remoteButtons: RemoteButtons? = null
    // Null until the remote is set up; only used with Edit buttons on
    private var editor: RemoteEditor? = null
    // How many fingers are on the screen
    private var fingers = 0
    private var builtRemoteEdits = false
    // Whose buttons those are; another TV means building them again
    private var builtForTv: String? = null
    private var fingerDown = false
    private var refreshPending = false
    private var moveAccumulator = 0f
    private val hapticMovePx = 32f
    private var brightnessDragLevel = 0
    private var brightnessSentLevel = -1
    private val brightnessSending = AtomicBoolean(false)
    private var brightnessSendRunnable: Runnable? = null
    private var brightnessDragTurn = 0
    private val brightnessWrites = LevelWrites(sendThread("brightness-send")) { TvStore.activeId(appPrefs) }
    // One write in flight at a time, latest level wins: a backlight write is two round
    // trips (createAlert + closeAlert) and a drag produces dozens of levels per second
    private val brightnessSendLoop: Runnable = object : Runnable {
        override fun run() {
            if (brightnessDragLevel != brightnessSentLevel && brightnessSending.compareAndSet(false, true)) {
                val level = brightnessDragLevel
                brightnessSentLevel = level
                brightnessSync.writeStarted()
                brightnessDragTurn = brightnessWrites.write(done = {
                    brightnessSending.set(false)
                    runOnUiThread {
                        brightnessSync.writeDone()
                        // The drag was taken away while this level was on its way
                        if (brightnessSendRunnable == null) scheduleBrightnessRefresh()
                    }
                }) { sendBrightness(level) }
            }
            statusHandler.postDelayed(this, 50)
        }
    }
    private var brightnessToast: Toast? = null
    private val brightnessNotice = SettingsNotice { message ->
        // Quick taps would otherwise queue one toast each
        brightnessToast?.cancel()
        brightnessToast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun sendBrightness(level: Int) {
        val result = client.setBrightness(level)
        runOnUiThread { brightnessNotice.result(result) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fresh start, not a theme or TV switch: "Show full remote" was only for last time
        if (savedInstanceState == null) LayoutStore.fullForNow = null
        // First launch: no TV configured — go through setup before showing the remote
        if (client.tvIp.isBlank()) {
            // Fresh install: nothing is "new" to this user, so no what's-new on first open
            appPrefs.edit().putInt("last_seen_version", BuildConfig.VERSION_CODE).apply()
            startActivity(android.content.Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback(this, closeModes)
        SystemBars.applyTo(this, findViewById(R.id.main_root), ThemeManager.getActiveTheme(this).windowBg)
        lastAppliedThemeId = ThemeManager.getActiveThemeId(this)
        buildRemoteButtons()
        applyTheme()
        editor = RemoteEditor(this)
        findViewById<View>(R.id.pad_arrows).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            setDpadSwapped(true)
        }
        findViewById<View>(R.id.pad_arrows).setOnLongClickListener { setDpadSwapped(true); true }
        applyPressAnimations(findViewById(android.R.id.content))
        if (!appPrefs.getBoolean("tour_pending", false)) maybeShowWhatsNew()
        setupTitlePicker(findViewById(R.id.tv_main_title))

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

        // D-pad
        val dpadHl = setupDpadHighlight()
        setDpadRepeatListener(findViewById(R.id.btn_up),    0, dpadHl) { client.pressUp() }
        setDpadRepeatListener(findViewById(R.id.btn_right), 1, dpadHl) { client.pressRight() }
        setDpadRepeatListener(findViewById(R.id.btn_down),  2, dpadHl) { client.pressDown() }
        setDpadRepeatListener(findViewById(R.id.btn_left),  3, dpadHl) { client.pressLeft() }
        findViewById<View>(R.id.btn_ok).setOnClickListener { sendKeyCommand { client.pressEnter() } }

        // Volume + Mute
        setupPillDrag(
            pillId = R.id.volume_pill,
            barId  = R.id.volume_bar,
            onTapUp   = { volumeActions.step(true) },
            onTapDown = { volumeActions.step(false) },
            onDragEnd = volumeActions::dragEnd,
            onDragCancel = volumeActions::dragCancel,
            onDragMove = volumeActions::dragTo,
            swipeEnabled = volumeActions::swipeEnabled
        )
        // Right pill (brightness or channel) — configured in onResume via configureRightPill()

        // Color and media keys, in the rows that Colors and Media slide in
        listOf(R.id.btn_color_red to "red", R.id.btn_color_green to "green",
               R.id.btn_color_yellow to "yellow", R.id.btn_color_blue to "blue",
               R.id.btn_media_rew to "rewind", R.id.btn_media_play to "play",
               R.id.btn_media_pause to "pause", R.id.btn_media_ff to "forward")
            .forEach { (view, id) ->
                val action = ButtonActions.find(id)!!
                findViewById<View>(view).setOnClickListener { action.tap(remoteActions) }
            }

        // Numpad mode — full-screen swap with the normal remote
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
        findViewById<View>(R.id.btn_np_tv).setOnClickListener { sendCommand { client.launchApp(LIVE_TV_APP) } }

        // App settings
        findViewById<View>(R.id.btn_app_settings).setOnClickListener {
            startActivity(android.content.Intent(this, SettingsActivity::class.java))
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
            updateBack()
        }
        exitTouchpadFn = ::exitTouchpad

        // Overlay touch listener: active only in locked mode for ongoing movement
        val overlayGesture = TouchpadGesture(client, resources.displayMetrics.density, hapticMovePx)
        touchpadOverlay.setOnTouchListener { v, event ->
            isLocked && overlayGesture.onTouch(v, event)
        }

        // Pad that stands in for the d-pad when the setting is on
        wireTouchpad(findViewById(R.id.pad_surface))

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
        touchpadButtonTouch = View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // A drag from here moves the pointer, also where the remote scrolls
                    v.parent.requestDisallowInterceptTouchEvent(true)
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
                            updateBack()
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
        wireRemoteButtons()
    }

    private fun buildRemoteButtons() {
        val tv = TvStore.activeId(appPrefs)
        val layout = ButtonStore.load(appPrefs, tv)
        val find = actionFinder(appPrefs, client, tv, layout)
        builtForTv = tv
        builtRemoteEdits = ButtonStore.remoteEdits(appPrefs)
        remoteButtons = RemoteButtons(findViewById(R.id.main_root), layout, find, client::loadCachedIcon, client::loadCachedColor)
    }

    /** After a change of layout; [buildRemoteButtons] alone leaves the new buttons bare. */
    private fun rebuildRemoteButtons() {
        if (colorRowOpen) closeSlideRow()
        buildRemoteButtons()
        applyTheme()
        wireRemoteButtons()
        applyPadMode()
        paintStates()
        editor?.renew()
    }

    // Only repaints: saving here would file one TV's mute under the next
    private fun paintStates() {
        paintScreenOffButton(screenOffButton.lit)
        lightButtons("mute", currentMuted)
    }

    /** Nothing the last TV reported is true of the one just picked. */
    private fun forgetTvState() {
        tvConnected = false
        currentVolume = null
        currentMuted = false
        currentBrightness = null
        screenOffButton.set(false)
        appPrefs.edit().remove("last_volume").remove("last_muted").remove("last_brightness").apply()
    }

    /**
     * Redraws the buttons whose app or input has been renamed, has gone or has arrived. Never while
     * a finger is down: the button under it would be swapped for another mid-press.
     */
    private fun refreshButtons() {
        val buttons = remoteButtons ?: return
        if (fingerDown || editor?.isOpen == true) { refreshPending = true; return }
        refreshPending = false
        val changed = buttons.refresh(actionFinder(appPrefs, client, builtForTv, buttons.layout))
        if (changed.isEmpty()) return
        editor?.renew()
        val theme = ThemeManager.getActiveTheme(this)
        changed.forEach { ThemeManager.applyToRoot(it.cell, theme) }
        buttons.tint(theme, changed)
        buttons.ripple(rippleColor(theme), changed)
        changed.forEach { wireButton(it) }
        paintStates()
    }

    private fun wireRemoteButtons() {
        val buttons = remoteButtons ?: return
        buttons.slots.forEach { slot -> slot.action?.let { wireButton(slot) } }
        // Like Colors/Media: the ring stays until a tap lands outside it (dispatchTouchEvent)
        buttons.dpads.forEach { slot ->
            val button = slot.button!!
            pressAnimation(button)
            button.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!dpadJustDismissed) setDpadSwapped(true)
            }
        }
    }

    private fun wireButton(slot: RemoteButtons.Slot) {
        val action = slot.action!!
        val button = slot.button!!
        val hold = action.hold
        if (hold === ActionHold.Touchpad) {
            remoteActions.touchpadButton(button)
            return
        }
        pressAnimation(button)
        button.setOnClickListener { action.tap(remoteActions) }
        // The view may have been another action's, with the editor behind its hold
        ViewCompat.removeAccessibilityAction(button, AccessibilityActionCompat.ACTION_LONG_CLICK.id)
        when (hold) {
            is ActionHold.LongPress -> button.setOnLongClickListener { hold.run(remoteActions); true }
            is ActionHold.Repeat -> repeatWhileHeld(button, hold.key(remoteActions))
            else -> if (builtRemoteEdits) editWhenHeld(slot, button) else {
                button.setOnLongClickListener(null)
                button.isLongClickable = false
            }
        }
    }

    /**
     * A button with no hold of its own opens the editor, and comes along under the finger; while it
     * is held it rises to say so.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun editWhenHeld(slot: RemoteButtons.Slot, button: View) {
        var finger: HeldFinger? = null
        var taken = false
        val rise = Runnable {
            button.animate().scaleX(0.94f).scaleY(0.94f).setInterpolator(LinearInterpolator())
                .setDuration((ViewConfiguration.getLongPressTimeout() - HOLD_RISE_MS).coerceAtLeast(0)).start()
        }
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    taken = false
                    finger = HeldFinger(event.getPointerId(0), event.rawX, event.rawY, alone = true)
                    animPress(v)
                    v.postDelayed(rise, HOLD_RISE_MS)
                    editor?.pressed()
                }
                MotionEvent.ACTION_MOVE -> {
                    finger = HeldFinger(event.getPointerId(0), event.rawX, event.rawY, alone = true)
                    if (!taken && (event.x < 0 || event.y < 0 || event.x > v.width || event.y > v.height)) {
                        v.removeCallbacks(rise)
                        animRelease(v)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finger = null
                    v.removeCallbacks(rise)
                    if (!taken) animRelease(v)
                    editor?.released()
                }
            }
            false
        }
        button.setOnLongClickListener {
            val editor = editor ?: return@setOnLongClickListener false
            if (TvStore.activeId(appPrefs) == null) return@setOnLongClickListener false
            val on = finger?.let { HeldFinger(it.pointer, it.x, it.y, alone = fingers < 2) }
            taken = true
            button.removeCallbacks(rise)
            button.animate().cancel()
            // Felt at the hold time, not after the editor has been built; the one the system
            // plays for a handled long press is then switched off
            button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            button.isHapticFeedbackEnabled = false
            button.post { button.isHapticFeedbackEnabled = true }
            editor.openOn(slot.key, on, button.scaleX)
            if (on != null) cancelTouches()
            // Under the board, and ready for when the real remote is seen again
            button.animate().cancel()
            button.scaleX = 1f
            button.scaleY = 1f
            true
        }
        ViewCompat.replaceAccessibilityAction(button, AccessibilityActionCompat.ACTION_LONG_CLICK, "Edit remote", null)
    }

    // The rest of the gesture is the editor's, so whatever is under the finger is told it has ended
    private fun cancelTouches() {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun repeatWhileHeld(button: View, key: HoldKey) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // The remote sits in a ScrollView that would otherwise take the finger away mid-hold
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    animPress(v)
                    v.isPressed = true; key.down(); true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animRelease(v)
                    v.isPressed = false; key.up(); true
                }
                else -> false
            }
        }
    }

    // ── What the editor uses ───────────────────────────────────────────────────

    override val activity: AppCompatActivity get() = this
    override val prefs: android.content.SharedPreferences get() = appPrefs
    override val buttons: RemoteButtons get() = remoteButtons!!
    override val padMode get() = appPrefs.getBoolean(PREF_PAD_INSTEAD_OF_DPAD, false)

    override val touching get() = fingerDown

    override fun prepare() = closeFullRemoteModes()

    override fun rebuild() = rebuildRemoteButtons()

    override fun openShortcutSettings() = remoteActions.openShortcutSettings()

    override fun editorClosed() {
        if (refreshPending) window.decorView.post { refreshButtons() }
    }

    /** From a way in on another screen, or the TV's sheet: the editor works on the full remote. */
    private fun openEditor() {
        val editor = editor ?: return
        if (!ButtonStore.editingOn(appPrefs) || TvStore.activeId(appPrefs) == null) return
        if (LayoutStore.shown(appPrefs) != RemoteLayout.FULL) {
            LayoutStore.fullForNow = TvStore.activeId(appPrefs)
            applyRemoteLayout()
        }
        editor.open()
    }

    private val openRequested = Runnable {
        if (RemoteEditor.requested && !isFinishing) {
            RemoteEditor.requested = false
            openEditor()
        }
    }

    // The screen transition shows the plain remote first; only then does anything arrive on it
    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        if (RemoteEditor.requested) window.decorView.post(openRequested)
    }

    // An app button can only tell that its app has gone from the TV's own list
    private fun fetchInstalledApps() {
        val tv = TvStore.activeId(appPrefs) ?: return
        if (remoteButtons?.layout?.ids?.none { it.startsWith(ButtonActions.APP_PREFIX) } != false) return
        Thread {
            // Saves what it finds, which is where the buttons look
            val (_, error) = client.listApps()
            runOnUiThread { if (error == null && !isDestroyed && TvStore.activeId(appPrefs) == tv) refreshButtons() }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        TestLog.resumed(this)
        LowLatencyWifi.acquire(this)
        TvStore.syncFromLive(appPrefs)
        refreshTitle()
        if (appPrefs.getBoolean(PREF_TOUR_PENDING, false)) {
            appPrefs.edit().putBoolean(PREF_TOUR_PENDING, false).apply()
            tourShowsFullRemote = true
            // Let the enter transition settle so the highlight lands on laid-out views
            findViewById<View>(R.id.main_root).postDelayed({
                if (isFinishing) return@postDelayed
                val restoreLayout = {
                    tourShowsFullRemote = false
                    applyRemoteLayout()
                }
                showSpotlightTour(Tour.mainSteps(appPrefs.getBoolean(PREF_PAD_INSTEAD_OF_DPAD, false)), lastLabel = "Open Settings",
                    closingNote = "Next opens Settings.", onSkip = restoreLayout) {
                    // Settings covers this screen, so the layout comes back in onResume
                    tourShowsFullRemote = false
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
        // Settings can have switched TVs, and each has its own buttons
        val tv = TvStore.activeId(appPrefs)
        val switched = tv != builtForTv
        if (switched) {
            editor?.tvChanged()
            forgetTvState()
        }
        val open = editor?.isOpen == true
        if (switched || !open && (ButtonStore.remoteEdits(appPrefs) != builtRemoteEdits ||
                ButtonStore.load(appPrefs, tv) != remoteButtons?.layout)) rebuildRemoteButtons()
        // In place behind the screen that is closing, so the layout is never seen to swap
        if (RemoteEditor.requested) LayoutStore.fullForNow = tv
        applyRemoteLayout()
        configureRightPill()
        applyPadMode()
        // A phone parked as a dedicated remote shouldn't dim to black between presses
        if (appPrefs.getBoolean("keep_screen_on", false))
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refreshShortcuts()
        editor?.resume()
        editor?.shown()
        // In case no transition was run to say when it ended
        if (RemoteEditor.requested) {
            editor?.expected()
            window.decorView.postScaled(700, openRequested)
        }
        // Restore cached values immediately so bars aren't empty while network fetches
        val cachedVolume = appPrefs.getInt("last_volume", -1)
        val cachedMuted  = appPrefs.getBoolean("last_muted", false)
        if (cachedVolume >= 0) setVolumeState(cachedVolume, cachedMuted)
        val cachedBrightness = appPrefs.getInt("last_brightness", -1)
        if (cachedBrightness >= 0) setBrightnessBar(cachedBrightness)
        startWatching()
    }

    override fun onStop() {
        super.onStop()
        editor?.forget()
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
        editor?.pause()
        TvIpHeal.end()
        stopWatching?.invoke()
        stopWatching = null
        stopPlayStateWatch()
        stopLevelWatch()
        stopForegroundAppWatch()
        levelsPoll.stop()
        statusHandler.removeCallbacks(modeChangeRead)
        brightnessSync.forgetSteps()
        statusHandler.removeCallbacks(volumeEchoRead)
        statusHandler.removeCallbacks(brightnessEchoRead)
    }


    private fun animPress(v: View) = v.animatePress(true)

    private fun animRelease(v: View) = v.animatePress(false)

    private fun setupDpadHighlight(): DpadHighlightView {
        val container = findViewById<View>(R.id.btn_up).parent as android.widget.FrameLayout
        val hl = DpadHighlightView(this, highlightColor(ThemeManager.getActiveTheme(this)))
        container.addView(hl, 1, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ))
        return hl
    }

    /** A touchpad that stays on screen: the full remote's and the Touch layout's. */
    @SuppressLint("ClickableViewAccessibility")
    private fun wireTouchpad(pad: View) {
        val gesture = TouchpadGesture(client, resources.displayMetrics.density, hapticMovePx)
        pad.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                // The remote sits in a ScrollView that would otherwise take over a vertical drag
                v.parent.requestDisallowInterceptTouchEvent(true)
                client.warmPointerSession()
            }
            gesture.onTouch(v, event)
        }
    }

    /** The held-arrow behaviour: send on touch down, repeat after a pause, drop what is overtaken. */
    private fun holdKey(block: () -> WebOsClient.Result): HoldKey {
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
        return object : HoldKey {
            override fun down() {
                hold = holds.begin()
                sendKeyCommand(block)
                repeatHandler.postDelayed(repeatRunnable, 400L)
            }

            override fun up() {
                holds.end(hold)
                repeatHandler.removeCallbacks(repeatRunnable)
            }
        }
    }

    private fun setDpadRepeatListener(view: View, sector: Int, hl: DpadHighlightView, block: () -> WebOsClient.Result) {
        val key = holdKey(block = block)
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    hl.sector = sector; hl.invalidate()
                    v.isPressed = true; key.down(); true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hl.sector = -1; hl.invalidate()
                    v.isPressed = false; key.up(); true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun pressAnimation(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> animPress(v)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animRelease(v)
            }
            false
        }
    }

    private fun applyPressAnimations(root: View) {
        if (root is android.widget.ImageButton || root is android.widget.Button) pressAnimation(root)
        if (root is android.view.ViewGroup) repeat(root.childCount) { applyPressAnimations(root.getChildAt(it)) }
    }

    // The d-pad arrows are left out: the sector highlight is their press visual, a ripple on top doubled it
    private fun applyRipples(theme: ThemeConfig) {
        val color = rippleColor(theme)
        remoteButtons?.ripple(color)
        listOf(R.id.btn_media_rew, R.id.btn_media_play, R.id.btn_media_pause, R.id.btn_media_ff,
               R.id.btn_color_red, R.id.btn_color_green, R.id.btn_color_yellow, R.id.btn_color_blue,
               R.id.btn_numpad_close, R.id.btn_app_settings, R.id.btn_ok)
            .forEach { findViewById<View>(it)?.setForegroundRipple(color) }
        listOf(R.id.btn_num_0, R.id.btn_num_1, R.id.btn_num_2, R.id.btn_num_3, R.id.btn_num_4,
               R.id.btn_num_5, R.id.btn_num_6, R.id.btn_num_7, R.id.btn_num_8, R.id.btn_num_9,
               R.id.btn_num_dash, R.id.btn_num_list, R.id.btn_np_ch_up, R.id.btn_np_ch_down, R.id.btn_np_enter,
               R.id.btn_np_guide, R.id.btn_np_info, R.id.btn_np_cc, R.id.btn_np_exit, R.id.btn_np_tv)
            .forEach { findViewById<View>(it)?.setForegroundRipple(color, 18f) }
    }

    private fun styleMediaButton() {
        val buttons = remoteButtons ?: return
        styleMediaButton(buttons, ThemeManager.getActiveTheme(this),
            open = colorRowOpen && slideRowId == R.id.media_buttons_row)
    }

    private fun applyTheme() {
        val theme = ThemeManager.getActiveTheme(this)
        applyRipples(theme)
        styleRemoteViews(findViewById(R.id.main_root), theme, remoteButtons!!)
        styleMediaButton()
        applySystemBarColors(theme)
    }

    private fun setStatus(status: TvStatus) {
        tvConnected = (status == TvStatus.CONNECTED)
        tvStatus = status
        renderLayout()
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
        startLevelWatch()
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
            runOnUiThread {
                if (watch != mediaWatchGen) return@runOnUiThread
                playToggle.report(payload)
                mediaReport = payload
                renderLayout()
            }
        }
    }

    private fun stopPlayStateWatch() {
        stopMediaWatch?.invoke()
        stopMediaWatch = null
        ++mediaWatchGen
        // Whatever it last said can be out of date by the time the screen is back
        playToggle.report(null)
        mediaReport = null
    }

    // What the TV's own remote does, or a picture mode it picks by itself, reaches the sliders this way
    private fun startLevelWatch() {
        stopLevelWatch()
        val watch = ++levelWatchGen
        val volume = client.watchVolume { state ->
            runOnUiThread {
                if (watch == levelWatchGen) takePush(volumeSync, volumeEchoRead) { setVolumeState(state.volume, state.muted) }
            }
        }
        val brightness = if (RightPill.get(appPrefs) == RightPill.CHANNEL) null else client.watchBrightness { level ->
            runOnUiThread {
                if (watch == levelWatchGen) takePush(brightnessSync, brightnessEchoRead) { setBrightnessBar(level) }
            }
        }
        levelWatch = { volume(); brightness?.invoke() }
    }

    private fun stopLevelWatch() {
        levelWatch?.invoke()
        levelWatch = null
        ++levelWatchGen
    }

    private fun takePush(sync: LevelSync, readLater: Runnable, show: () -> Unit) {
        val wait = sync.pushWait() ?: return
        statusHandler.removeCallbacks(readLater)
        if (wait == 0L) show() else statusHandler.postDelayed(readLater, wait)
    }

    // Only for a layout that names the app in front; the others never ask the TV
    private fun startForegroundAppWatch() {
        if (stopAppWatch != null) return
        val watch = ++appWatchGen
        stopAppWatch = client.watchForegroundApp { payload ->
            runOnUiThread {
                if (watch != appWatchGen) return@runOnUiThread
                appReport = payload
                renderLayout()
            }
        }
    }

    private fun stopForegroundAppWatch() {
        stopAppWatch?.invoke()
        stopAppWatch = null
        ++appWatchGen
        appReport = null
    }

    private fun currentNowLine(): NowLine {
        val on = when (tvStatus) {
            TvStatus.CONNECTED -> true
            TvStatus.DISCONNECTED, TvStatus.SEARCHING -> false
            TvStatus.CHECKING, TvStatus.PAIRING -> null
        }
        val app = frontApp(appReport, mediaReport)
        var name: String? = null
        if (app != null) {
            name = appName(app, knownNames(appTitles, client.loadShortcuts()), client.cachedInputs())
            if (name == null && on == true) fetchAppTitles(app)
        }
        return nowLine(on, app, name, mediaReport)
    }

    // The TV's own app list, asked for once per app that nothing else can name
    private fun fetchAppTitles(missing: String) {
        if (!appTitlesAsked.add(missing)) return
        Thread {
            val (apps, error) = client.listApps()
            runOnUiThread {
                if (error != null) appTitlesAsked.remove(missing)
                else {
                    apps.forEach { appTitles[it.id] = it.title }
                    renderLayout()
                }
            }
        }.start()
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
                screenOffButton.set(p.isOn && p.screenOff)
            }
        }
        levelsPoll.report(tvConnected)
        // Refreshes the cached input list so the after-wake picker has it with the TV off
        if (tvConnected && !wasOn) {
            Thread {
                client.getExternalInputList()
                runOnUiThread { if (!isDestroyed) refreshButtons() }
            }.start()
            fetchInstalledApps()
        }
    }

    // Not every TV pushes changes, so the levels are also polled while it is on
    private val levelsPoll = LevelsPoll(5_000, { tick, ms -> statusHandler.postDelayed(tick, ms) },
        statusHandler::removeCallbacks, ::readLevels)

    private fun readLevels() {
        val askedBrightness = brightnessSync.asking()
        val askedVolume = volumeSync.asking()
        Thread {
            val s = client.getTvState() ?: return@Thread
            runOnUiThread {
                s.brightness?.let { if (brightnessSync.acceptsPoll(askedBrightness)) setBrightnessBar(it) }
                s.volume?.let { if (volumeSync.acceptsPoll(askedVolume)) setVolumeState(it, s.muted) }
            }
        }.start()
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

    /** The title is the active TV's name and opens the saved-TV picker, on every layout. */
    private fun setupTitlePicker(title: TextView) {
        styleRemoteTitle(title, ThemeManager.getActiveTheme(this))
        title.text = TvStore.activeName(appPrefs)
        title.setOnClickListener {
            val tvs = TvStore.list(appPrefs)
            val activeId = TvStore.activeId(appPrefs)
            val items = tvs.map { Triple(it.id, it.name, it.id == activeId) } + Triple("__add", "Add another TV…", false)
            val view = LayoutStore.viewSwitchLabel(appPrefs)?.let { "__view" to it }
            val edit = ("__edit" to "Edit remote").takeIf { ButtonStore.remoteEdits(appPrefs) }
            if (edit != null) editor?.expected()
            showPickerSheet("TVs", items, onLongPress = { id -> if (id != "__add") showTvActions(id) },
                footer = listOfNotNull(view, edit)) { id ->
                when {
                    // The sheet is on its way out by now
                    id == "__edit" -> window.decorView.postDelayed({ openEditor() }, 80)
                    id == "__add" -> startActivity(android.content.Intent(this, SetupActivity::class.java)
                        .putExtra(SetupActivity.EXTRA_ADD_TV, true))
                    id == "__view" -> {
                        LayoutStore.fullForNow = if (LayoutStore.fullForNow == activeId) null else activeId
                        applyRemoteLayout()
                    }
                    id != activeId -> { TvStore.switchTo(appPrefs, id); forgetTvState(); recreate() }
                }
            }
        }
    }

    private fun refreshTitle() {
        val name = TvStore.activeName(appPrefs)
        findViewById<TextView>(R.id.tv_main_title).text = name
        layoutScreen?.title?.text = name
    }

    /** Puts the full remote or the active TV's layout on screen; rebuilt each time so settings apply. */
    private fun applyRemoteLayout() {
        val layout = if (tourShowsFullRemote) RemoteLayout.FULL else LayoutStore.shown(appPrefs)
        val host = findViewById<android.widget.FrameLayout>(R.id.layout_host)
        val full = findViewById<View>(R.id.main_scroll)
        host.removeAllViews()
        layoutScreen = null
        if (layout == RemoteLayout.ONE_HAND) startForegroundAppWatch() else stopForegroundAppWatch()
        if (layout == RemoteLayout.FULL) {
            host.visibility = View.GONE
            full.visibility = if (numpadOpen) View.GONE else View.VISIBLE
            return
        }
        closeFullRemoteModes()
        val ui = LayoutUi(this, ThemeManager.getActiveTheme(this), remoteActions)
        val screen = LayoutScreen(ui, layout, LayoutStore.leftHanded(appPrefs, TvStore.activeId(appPrefs)),
            client.layoutShortcuts())
        setupTitlePicker(screen.title)
        layoutScreen = screen
        host.addView(screen)
        host.visibility = View.VISIBLE
        full.visibility = View.GONE
        renderLayout()
    }

    // Numpad, colour row, swapped pad and locked touchpad all belong to the full remote
    private fun closeFullRemoteModes() {
        exitTouchpadFn?.invoke()
        if (numpadOpen) setNumpadMode(false)
        if (dpadSwapped) setDpadSwapped(false)
        if (colorRowOpen) closeSlideRow()
    }

    /** The colour or media keys, sliding in over the bottom row until a tap lands outside them. */
    private fun openSlideRow(rowId: Int) {
        if (colorRowJustDismissed) return
        slideRowId = rowId
        colorRowOpen = true
        slideRow().visibility = View.VISIBLE
        hideBottomRowUnderSlide(true)
        if (rowId == R.id.media_buttons_row) styleMediaButton()
        updateBack()
    }

    private fun turnScreenOff() {
        if (!screenOffButton.tap()) return
        runCommand({ client.turnOffScreen() }, screenOffButton::settled) { Thread(it).start() }
    }

    private fun closeSlideRow() {
        colorRowOpen = false
        slideRow().visibility = View.GONE
        hideBottomRowUnderSlide(false)
        styleMediaButton()
        updateBack()
    }

    // With more rows than one, only the last makes way and the others stay usable
    private fun hideBottomRowUnderSlide(hidden: Boolean) {
        val rows = findViewById<android.view.ViewGroup>(R.id.normal_bottom_row)
        if (rows.childCount > 1) rows.getChildAt(rows.childCount - 1).visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        else rows.visibility = if (hidden) View.GONE else View.VISIBLE
    }

    private fun renderLayout() {
        val screen = layoutScreen ?: return
        val now = if (stopAppWatch != null) currentNowLine() else NowLine()
        screen.render(RemoteState(currentVolume, currentMuted, now))
    }

    private val remoteActions: RemoteActions = object : RemoteActions {
        override val volume: LevelActions get() = volumeActions
        override fun arrow(arrow: Arrow) = holdKey {
            when (arrow) {
                Arrow.UP -> client.pressUp()
                Arrow.RIGHT -> client.pressRight()
                Arrow.DOWN -> client.pressDown()
                Arrow.LEFT -> client.pressLeft()
            }
        }
        override fun ok() = sendKeyCommand { client.pressEnter() }
        override fun touchpad(pad: View) = wireTouchpad(pad)
        override fun press(key: String) = sendKeyCommand { client.pressKey(key) }
        override fun playPause() = sendPlayKey(playToggle.press())
        override fun power() = togglePower(window.decorView)
        override fun powerIr() = sendIrPower(window.decorView)
        override fun toggleMute() = this@MainActivity.toggleMute()
        override fun channel(up: Boolean) = sendKeyCommand { if (up) client.channelUp() else client.channelDown() }
        override fun launchApp(appId: String) { tick(); launchShortcut(appId) }
        override fun notOnTv(name: String) {
            tick()
            Toast.makeText(this@MainActivity, "$name is not on this TV", Toast.LENGTH_SHORT).show()
        }
        override fun openInputs() { tick(); this@MainActivity.openInputs() }
        override fun openKeyboard() { tick(); showTextInputDialog() }
        override fun openShortcutSettings() = startActivity(android.content.Intent(this@MainActivity, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_SHOW_SHORTCUTS, true))
        override fun playKey(key: String) {
            playToggle.sent(key)
            sendPlayKey(key)
        }
        override fun stepVolume(up: Boolean) { tick(); volumeActions.step(up) }
        override fun stepBrightness(up: Boolean) { tick(); this@MainActivity.stepBrightness(if (up) 5 else -5) }
        override fun liveTv() = sendCommand { client.launchApp(LIVE_TV_APP) }
        // The antenna is listed with the inputs but is an app to webOS
        override fun switchInput(inputId: String) =
            sendCommand { if (inputId == LIVE_TV_APP) client.launchApp(inputId) else client.switchInput(inputId) }
        override fun screenOff() = turnScreenOff()
        override fun openPictureModes() { tick(); showPicturePicker() }
        override fun openSoundModes() { tick(); showSoundPicker() }
        override fun setPictureMode(mode: String) = this@MainActivity.setPictureMode(mode)
        override fun setSoundMode(mode: String) = sendCommand { client.setSoundMode(mode) }
        override fun openColorKeys() { tick(); openSlideRow(R.id.color_buttons_row) }
        override fun openMediaKeys() { tick(); openSlideRow(R.id.media_buttons_row) }
        override fun openNumpad() { tick(); setNumpadMode(true) }
        override fun openServiceMenu() {
            tick()
            startActivity(android.content.Intent(this@MainActivity, ServiceMenuWifiActivity::class.java))
        }
        override fun touchpadButton(button: View) = button.setOnTouchListener(touchpadButtonTouch)
        private fun tick() { window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
    }

    private fun togglePower(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val gen = ++wakeHomeGen
        Thread {
            if (tvIsOn()) client.turnOff() else wakeTv(gen) { client.afterWake() }
        }.start()
    }

    private fun sendIrPower(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val irManager = getSystemService(CONSUMER_IR_SERVICE) as? ConsumerIrManager
        if (irManager?.hasIrEmitter() == true)
            runCatching { irManager.transmit(38000, LGPowerWidget.LG_POWER_PATTERN) }
    }

    private fun toggleMute() {
        currentVolume?.let { v -> runOnUiThread { setVolumeState(v, !currentMuted) } }
        volumeSync.writeStarted()
        sendKeyCommand({
            volumeSync.writeDone()
            volumeSync.echoing(LevelSync.MUTE_ECHO_MS)
            statusHandler.removeCallbacks(volumeRefreshRunnable)
            statusHandler.postDelayed(volumeRefreshRunnable, LevelSync.MUTE_ECHO_MS)
        }) { client.muteToggle() }
    }

    private fun openInputs() {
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

    private fun launchShortcut(appId: String) {
        val gen = ++wakeHomeGen
        Thread {
            if (tvIsOn()) client.launchApp(appId) else wakeTv(gen) { client.launchApp(appId) }
        }.start()
    }

    private val volumeKeys = java.util.concurrent.atomic.AtomicInteger()

    /** Volume from a slider or its ends, whichever remote it is on. */
    private val volumeActions = object : LevelActions {
        private var dragLevel = 0
        private var sentLevel = -1
        private val sending = AtomicBoolean(false)
        private var sendRunnable: Runnable? = null
        // With a receiver on ARC the drag is replayed as volume key presses, one step per
        // level, and the loop keeps going after release until it has caught up.
        private var stepping = false
        private var dragging = false
        private var dragTurn = 0
        private val writes = LevelWrites(sendThread("volume-send")) { TvStore.activeId(appPrefs) }
        private val sendLoop: Runnable = object : Runnable {
            override fun run() {
                if (dragLevel != sentLevel && sending.compareAndSet(false, true)) {
                    if (stepping) {
                        val up = dragLevel > sentLevel
                        sentLevel += if (up) 1 else -1
                        volumeKey(up) { sending.set(false) }
                    } else {
                        val level = dragLevel
                        sentLevel = level
                        dragTurn = writes.write(done = { sending.set(false) }) { client.setVolume(level) }
                    }
                }
                if (stepping && !dragging && dragLevel == sentLevel) {
                    sendRunnable = null
                    volumeSync.writeDone()
                    scheduleVolumeRefresh()
                    return
                }
                statusHandler.postDelayed(this, if (stepping) 80 else 50)
            }
        }

        // Stepping counts as one write until it has caught up, since each step's report is behind the slider
        private fun startSending() {
            if (stepping) volumeSync.writeStarted()
            sendRunnable = sendLoop
            statusHandler.post(sendLoop)
        }

        override fun step(up: Boolean) {
            currentVolume?.let { setVolumeState((it + if (up) 1 else -1).coerceIn(0, 100), currentMuted) }
            volumeKey(up)
        }

        private fun volumeKey(up: Boolean, sent: () -> Unit = {}) {
            volumeKeys.incrementAndGet()
            volumeSync.writeStarted()
            val queuedAt = keyGate.now()
            keyExecutor.execute {
                try { runKey(queuedAt) { if (up) client.volumeUp() else client.volumeDown() } }
                finally {
                    sent()
                    runOnUiThread {
                        volumeSync.writeDone()
                        scheduleVolumeRefresh()
                    }
                }
            }
        }

        override fun dragTo(level: Int) {
            volumeSync.dragging()
            if (!dragging) {
                dragging = true
                if (sendRunnable == null) {
                    stepping = client.volumeNeedsKeys
                    if (stepping) sentLevel = currentVolume ?: level
                }
            }
            dragLevel = level
            if (sendRunnable == null) startSending()
        }

        override fun dragEnd(level: Int) {
            dragging = false
            volumeSync.released()
            setVolumeState(level, currentMuted)
            if (stepping) {
                dragLevel = level
                if (sendRunnable == null) startSending()
                return
            }
            statusHandler.removeCallbacks(sendLoop)
            sendRunnable = null
            volumeSync.writeStarted()
            val keys = volumeKeys.get()
            writes.write(done = {
                runOnUiThread {
                    volumeSync.writeDone()
                    scheduleVolumeRefresh()
                }
            }) { wanted ->
                client.setVolume(level)
                // A step taken since would be undone
                client.settleVolume(level) { wanted() && keys == volumeKeys.get() }
            }
        }

        override fun dragCancel(level: Int) {
            writes.drop(dragTurn)
            dragging = false
            volumeSync.released()
            if (stepping && sendRunnable != null) volumeSync.writeDone()
            statusHandler.removeCallbacks(sendLoop)
            sendRunnable = null
            setVolumeState(level, currentMuted)
            scheduleVolumeRefresh()
        }

        override fun swipeEnabled() = appPrefs.getBoolean(PREF_VOLUME_SWIPE, true)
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
                refreshTitle()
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
        val buttons = remoteButtons ?: return
        showPadMode(findViewById(R.id.main_root), buttons, pad, dpadSwapped)
    }

    private fun configureRightPill() {
        if (RightPill.get(appPrefs) == RightPill.CHANNEL) setupChannelPill()
        else setupBrightnessPill()
    }

    private fun setupBrightnessPill() {
        showRightPillMode(findViewById(R.id.main_root), channel = false)
        setupPillDrag(
            pillId = R.id.brightness_pill,
            barId  = R.id.brightness_bar,
            onTapUp   = { stepBrightness(5) },
            onTapDown = { stepBrightness(-5) },
            onDragEnd = { level ->
                if (brightnessSendRunnable == null) brightnessNotice.begin()
                statusHandler.removeCallbacks(brightnessSendLoop)
                brightnessSendRunnable = null
                setBrightnessBar(level)
                brightnessSync.released()
                writeBrightness(level)
            },
            onDragCancel = { level ->
                brightnessWrites.drop(brightnessDragTurn)
                statusHandler.removeCallbacks(brightnessSendLoop)
                brightnessSendRunnable = null
                setBrightnessBar(level)
                brightnessSync.released()
                scheduleBrightnessRefresh()
            },
            onDragMove = { level ->
                brightnessSync.dragging()
                brightnessDragLevel = level
                if (brightnessSendRunnable == null) {
                    brightnessNotice.begin()
                    brightnessSendRunnable = brightnessSendLoop
                    statusHandler.post(brightnessSendLoop)
                }
            },
            swipeEnabled = { appPrefs.getBoolean(PREF_BRIGHTNESS_SWIPE, true) },
            onActionUp = { scheduleBrightnessRefresh() }
        )
    }

    private fun setupChannelPill() {
        showRightPillMode(findViewById(R.id.main_root), channel = true)
        val label = findViewById<TextView>(R.id.brightness_label)
        val pill  = findViewById<View>(R.id.brightness_pill)
        label.text = ""
        val pillFrame = pill as? android.widget.FrameLayout
        val hlColor = highlightColor(ThemeManager.getActiveTheme(this))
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
        onTapUp: () -> Unit,
        onTapDown: () -> Unit,
        onDragEnd: (Int) -> Unit,
        onDragCancel: (Int) -> Unit,
        onDragMove: ((Int) -> Unit)? = null,
        swipeEnabled: () -> Boolean = { true },
        onActionUp: (() -> Unit)? = null
    ) {
        val pill = findViewById<View>(pillId)
        val bar  = findViewById<View>(barId)
        val pillHeightPx = resources.getDimensionPixelSize(R.dimen.dpad_size)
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
        // Half-height highlight overlays — clipped to pill shape via clipToOutline on the FrameLayout
        val hlColor = highlightColor(ThemeManager.getActiveTheme(this))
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

        fun highlight(y: Float?) {
            topHl.visibility = if (y != null && y < pillHeightPx / 2f) View.VISIBLE else View.INVISIBLE
            botHl.visibility = if (y != null && y >= pillHeightPx / 2f) View.VISIBLE else View.INVISIBLE
        }

        pill.setOnTouchListener(SliderTouch(vertical = true, swipeEnabled, object : SliderTouch.Listener {
            override fun onPressed(pos: Float?, length: Float) = highlight(pos)

            override fun onTap(pos: Float, length: Float) {
                if (pos < pillHeightPx / 2f) onTapUp() else onTapDown()
            }

            override fun onDrag(level: Int) {
                val targetHeight = (pillHeightPx * level / 100f).toInt()
                bar.layoutParams = bar.layoutParams.also { it.height = targetHeight }
                bar.requestLayout()
                onDragMove?.invoke(level)
                val parent = pill.parent as? android.view.ViewGroup
                (parent?.getChildAt(0) as? TextView)?.text = level.toString()
            }

            override fun onDragEnd(level: Int) = onDragEnd.invoke(level)

            override fun onCancel(draggedTo: Int?) {
                draggedTo?.let(onDragCancel)
            }

            override fun onLifted() {
                onActionUp?.invoke()
            }
        }))
    }

    private val volumeRefreshRunnable = Runnable { readVolume() }
    private val volumeEchoRead = Runnable { readVolume() }

    private fun readVolume() {
        // Left meanwhile: a read would reconnect in the background
        if (stopWatching == null) return
        val asked = volumeSync.asking()
        Thread {
            val state = client.getVolume() ?: return@Thread
            runOnUiThread { if (volumeSync.accepts(asked)) setVolumeState(state.volume, state.muted) }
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
        renderLayout()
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
        lightButtons("mute", muted)
    }

    /** Mute and Screen Off are shown in the accent colour while they hold. */
    private fun lightButtons(actionId: String, lit: Boolean) {
        val theme = ThemeManager.getActiveTheme(this)
        remoteButtons?.views(actionId)?.filterIsInstance<android.widget.ImageButton>()?.forEach { button ->
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(if (lit) theme.btnAccentBg else theme.circleBtnBg)
            }
            button.imageTintList = ColorStateList.valueOf(if (lit) theme.btnAccentText else theme.circleBtnIconTint)
        }
    }

    private fun stepBrightness(by: Int) {
        brightnessNotice.begin()
        if (brightnessSync.holdStep(by)) return
        val level = ((currentBrightness ?: 50) + by).coerceIn(0, 100)
        setBrightnessBar(level)
        writeBrightness(level)
    }

    private fun writeBrightness(level: Int) {
        brightnessSync.writeStarted()
        brightnessWrites.write(done = {
            runOnUiThread {
                brightnessSync.writeDone()
                scheduleBrightnessRefresh()
            }
        }) { sendBrightness(level) }
    }

    private val brightnessRefreshRunnable = Runnable { readBrightness() }
    private val brightnessEchoRead = Runnable { readBrightness() }
    private var modePick = 0
    private val modeChangeRead = Runnable {
        val pick = modePick
        readBrightness { takeHeldSteps(pick) }
    }

    private fun takeHeldSteps(pick: Int) {
        val by = brightnessSync.modeSettled(pick)
        if (by != 0) stepBrightness(by)
    }

    private fun readBrightness(then: () -> Unit = {}) {
        if (stopWatching == null) return
        val asked = brightnessSync.asking()
        Thread {
            val level = client.getBrightness()
            runOnUiThread {
                if (level != null && brightnessSync.accepts(asked)) setBrightnessBar(level)
                then()
            }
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

    private fun paintScreenOffButton(isOff: Boolean) = lightButtons("screen_off", isOff)

    private fun autoDiscover() {
        if (discovering) return
        discovering = true
        Thread {
            val found = TvDiscovery.discover(this)
            runOnUiThread {
                discovering = false
                // Left meanwhile, or given an address some other way: onResume starts whatever is needed
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || client.tvIp.isNotBlank())
                    return@runOnUiThread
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
        fillShortcutRows(findViewById(R.id.shortcuts_row), client.loadShortcuts(), ThemeManager.getActiveTheme(this),
            client::loadCachedColor) { app ->
            window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            launchShortcut(app.id)
        }
    }


    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                currentVolume?.let { setVolumeState((it + 1).coerceIn(0, 100), currentMuted) }
                volumeKeys.incrementAndGet()
                volumeSync.writeStarted()
                sendKeyCommand({ volumeSync.writeDone(); scheduleVolumeRefresh() }) { client.volumeUp() }
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                currentVolume?.let { setVolumeState((it - 1).coerceIn(0, 100), currentMuted) }
                volumeKeys.incrementAndGet()
                volumeSync.writeStarted()
                sendKeyCommand({ volumeSync.writeDone(); scheduleVolumeRefresh() }) { client.volumeDown() }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        TestLog.touch(ev)
        fingers = when (ev.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 0
            MotionEvent.ACTION_POINTER_UP -> ev.pointerCount - 1
            else -> ev.pointerCount
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> fingerDown = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fingerDown = false
                // Posted, so the press that just ended is delivered first
                if (refreshPending) window.decorView.post { refreshButtons() }
            }
        }
        // A button held into the editor takes the rest of its gesture with it
        if (editor?.heldTouch(ev) == true) return true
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
            dismissOnUp = false
            if (colorRowOpen) {
                val colorRow = slideRow()
                val rect = android.graphics.Rect()
                colorRow.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    // A Back swipe starts as a touch here too, and Back must still find the row open
                    if (inBackSwipeStrip(ev.x)) dismissOnUp = true else dismissSlideRow()
                }
            }
        }
        if (ev.action == MotionEvent.ACTION_UP && dismissOnUp && colorRowOpen) dismissSlideRow()
        return super.dispatchTouchEvent(ev)
    }

    private var dismissOnUp = false

    private fun dismissSlideRow() {
        colorRowJustDismissed = true
        closeSlideRow()
    }

    private fun inBackSwipeStrip(x: Float): Boolean {
        val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return false
        val strips = insets.getInsets(WindowInsetsCompat.Type.systemGestures())
        return x < strips.left || x > window.decorView.width - strips.right
    }

    // Enabled only while something is open, so Back on the plain remote stays the system's, preview and all
    private val closeModes = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when {
                isLocked     -> exitTouchpadFn?.invoke()
                numpadOpen   -> setNumpadMode(false)
                colorRowOpen -> closeSlideRow()
            }
        }
    }

    private fun updateBack() {
        closeModes.isEnabled = isLocked || numpadOpen || colorRowOpen
    }

    private fun setDpadSwapped(on: Boolean) {
        dpadSwapped = on
        applyPadMode()
    }

    private fun setNumpadMode(open: Boolean) {
        numpadOpen = open
        findViewById<View>(R.id.numpad_scroll).visibility = if (open) View.VISIBLE else View.GONE
        findViewById<View>(R.id.main_scroll).visibility   = if (open) View.GONE else View.VISIBLE
        updateBack()
    }

    // Ghost readout: echo typed digits like the TV's own channel display, then fade out
    private val readoutHandler = Handler(Looper.getMainLooper())

    private fun echoReadout(s: String) {
        val tv = findViewById<TextView>(R.id.tv_np_readout) ?: return
        readoutHandler.removeCallbacksAndMessages(null)
        tv.animate().cancel()
        tv.alpha = 1f
        tv.text = typedAfter(tv.text.toString(), s)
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
            setPictureMode(id)
        }
    }

    // Each picture mode has a brightness of its own, so the level is read again after a switch
    private fun setPictureMode(mode: String) {
        val pick = brightnessSync.modeChanged()
        modePick = pick
        statusHandler.removeCallbacks(modeChangeRead)
        runCommand({ client.setPictureMode(mode) }, { result ->
            when {
                pick != modePick || stopWatching == null -> {}
                result is WebOsClient.Result.Success ->
                    LevelSync.MODE_CHANGE_READS_MS.forEach { statusHandler.postDelayed(modeChangeRead, it) }
                else -> takeHeldSteps(pick)
            }
        }) { Thread(it).start() }
    }

    private fun showSoundPicker() {
        val modes = ButtonActions.soundModes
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
        showPickerSheet("Input Source", inputChoices(inputs).map { Triple(it.id, it.label, false) }) { id ->
            sendCommand { if (id == LIVE_TV_APP) client.launchApp(id) else client.switchInput(id) }
        }
    }

    private fun showTextInputDialog() {
        stopKeyboardFocus = KeyboardSheet(this, client, appPrefs) { stopKeyboardFocus = null }.show()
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
