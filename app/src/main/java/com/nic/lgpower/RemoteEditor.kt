package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.HandlerCompat
import androidx.core.widget.TextViewCompat
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** What the editor needs from the remote screen. */
interface EditorScreen {
    val activity: AppCompatActivity
    val client: WebOsClient
    val prefs: SharedPreferences
    val buttons: RemoteButtons
    /** The touchpad stands in for the arrows, so the Touchpad button shows as D-pad. */
    val padMode: Boolean
    /** A finger is on the screen. */
    val touching: Boolean
    /** Closes whatever lies over the plain full remote: numpad, colour and media rows, the locked pad. */
    fun prepare()
    /** Builds the real remote again from what is stored. */
    fun rebuild()
    fun openShortcutSettings()
    /** The board has gone and the remote is the real one again. */
    fun editorClosed()
}

private const val EDGE_DP = 72f
private const val EDGE_WAIT_MS = 200L
private const val EDGE_DP_PER_S = 480f
private const val RISE_DP = 12f
private const val FLING_CAP_DP = 3000f
private const val HOLD_TO_DRAG_MS = 150L
private const val TICK_GAP_MS = 80L
private const val SLOW_TAP_MS = 500L
/** Longer than most taps, and well short of a hold. */
private const val MAYBE_HOLD_MS = 100L
/** After a touch, or after the editor has closed, before the board may be made. */
private const val QUIET_MS = 600L
/** The same after the remote has come up, when there is more going on. */
private const val SETTLED_MS = 1_500L
/** How long the board is made at a time, so that a touch or a frame never waits longer than about this. */
private const val SLICE_NS = 2_000_000L

/**
 * A finger that held a button of the real remote: its pointer id, where it was on the screen, and
 * whether it was the only one down.
 */
class HeldFinger(val pointer: Int, val x: Float, val y: Float, val alone: Boolean)

/**
 * Changes the full remote where it stands. A [BoardView] is laid over it inside its scroll and draws
 * the buttons; the real remote is rebuilt underneath when the board leaves. Every change is saved at
 * once, and the animation only follows.
 */
class RemoteEditor(private val screen: EditorScreen) : BoardHost {

    companion object {
        /** Set by a way in from another screen; the remote opens the editor once it is in front. */
        var requested = false
    }

    private val activity = screen.activity
    private val root: FrameLayout = activity.findViewById(R.id.main_root)
    private val scroll: RemoteScroll = activity.findViewById(R.id.main_scroll)
    private val page: RemotePage = activity.findViewById(R.id.remote_page)
    private val content: View = page.getChildAt(0)
    private val picker = ButtonPicker(activity, screen.client, screen.prefs)

    private var board: BoardView? = null
    private lateinit var layout: ButtonLayout
    private lateinit var original: ButtonLayout
    private lateinit var theme: ThemeConfig
    private lateinit var spec: BoardSpec
    private lateinit var measure: TextNameMeasure
    private var finder: Pair<ButtonLayout, (String) -> RemoteAction>? = null
    private var tvId: String? = null

    private var header: View? = null
    private var footer: LinearLayout? = null
    private var warning: TextView? = null
    /** Stands in for the app shortcuts, which are picked in Settings. */
    private var shortcutsPanel: View? = null
    private var marker: DashRing? = null
    private var dragLayer: FreeLayer? = null
    private var moreRows = false

    /** The message lives on the screen, not the board, so it outlasts the editor. */
    private var message: UndoBar? = null

    private enum class Mode { CLOSED, EDITING, CHANGING, LEAVING }

    private var mode = Mode.CLOSED
    val isOpen get() = mode != Mode.CLOSED
    val isEditing get() = mode == Mode.EDITING
    val dragging get() = drag != null

    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    // ── Opening and leaving ────────────────────────────────────────────────────

    /** Shows the board over the remote, looking exactly like what is there. */
    private fun cover(ready: () -> Unit) {
        screen.prepare()
        message?.dismiss()
        stopMaking()
        make()
        val view = board!!
        original = layout
        // Names may have come in since
        finder = null
        relight(view)
        holdContent(view.board!!)
        view.wakeUp()
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        corner().importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        hideReal(true)
        // It would run right through the pluses at the ends of the rows
        scroll.isVerticalScrollBarEnabled = false
        activity.onBackPressedDispatcher.addCallback(activity, back)
        ready()
    }

    // Held at its own size, so a board that is higher does not stretch the remote under it
    private fun holdContent(places: Board) {
        if (contentHeld || places.contentHeight <= content.height) return
        contentHeld = true
        content.layoutParams = content.layoutParams.also { it.height = content.height }
    }

    private var contentHeld = false

    // Mute and Screen off may have been lit or put out since the board was made
    private fun relight(view: BoardView) = view.cells.values.forEach { cell ->
        if (cell.paint != screen.buttons.paint(cell.key)) cell.wear(cell.actionId, face(cell, action(cell.actionId)))
    }

    // ── Made ahead ─────────────────────────────────────────────────────────────

    // A hold has to lift the button at once, and making the board takes many frames' worth of time.
    // So it is made bit by bit while nobody touches the screen, or at the latest while a finger rests
    // on a button that may turn out to be held, and kept until it is out of date.

    /** What the board is made from; it is of no use once any of this is different. */
    private class MadeFor(val tv: String?, val theme: ThemeConfig, val layout: ButtonLayout, val spec: BoardSpec, val pad: Boolean) {
        // Two equal layouts may still number their buttons differently
        fun same(other: MadeFor) = tv == other.tv && theme == other.theme && layout === other.layout && spec == other.spec && pad == other.pad
    }

    private var madeFor: MadeFor? = null
    private var steps: Iterator<Unit>? = null
    private var pressed = false

    private fun current() = MadeFor(TvStore.activeId(screen.prefs), ThemeManager.getActiveTheme(activity),
        screen.buttons.layout, boardSpec(root), screen.padMode)

    private fun laidOut() = content.height > 0 && title().height > 0

    /** A finger is down on a button that opens the editor when held. */
    fun pressed() {
        pressed = true
        makeIn(MAYBE_HOLD_MS)
    }

    fun released() {
        pressed = false
        makeIn(QUIET_MS)
    }

    /** The remote is in front. */
    fun shown() = makeIn(SETTLED_MS)

    /** The remote's buttons have changed. */
    fun renew() {
        forget()
        makeIn(SETTLED_MS)
    }

    /** Somebody is on the way to the editor by another road, which may be Settings with the buttons locked. */
    fun expected() = makeIn(0, ButtonStore.editingOn(screen.prefs))

    private fun makeIn(ms: Long, wanted: Boolean = ButtonStore.remoteEdits(screen.prefs)) {
        stopMaking()
        if (mode == Mode.CLOSED && wanted) worker.postDelayed(slice, ms)
    }

    private fun stopMaking() = worker.removeCallbacks(slice)

    // Asynchronous, as every slice asks for a frame and an ordinary message would wait for that
    // frame: one slice a frame is not enough to be done before the hold time
    private val worker = HandlerCompat.createAsync(Looper.getMainLooper())
    private val slice = object : Runnable {
        override fun run() {
            if (mode != Mode.CLOSED || activity.isDestroyed || TvStore.activeId(screen.prefs) == null || !laidOut()) return
            if (screen.touching && !pressed) makeIn(QUIET_MS)
            else if (!make(SLICE_NS)) worker.post(this)
        }
    }

    private fun upToDate() = madeFor?.same(current()) == true

    /** Goes on making the board, for as long as [most]; true once it is all there. */
    private fun make(most: Long? = null): Boolean {
        val end = most?.let { System.nanoTime() + it }
        if ((steps == null || most == null) && !upToDate()) {
            forget()
            madeFor = current().also { steps = making(it).iterator() }
        }
        val left = steps ?: return true
        if (::measure.isInitialized) measure.until = end
        while (left.hasNext()) {
            left.next()
            measure.until = end
            if (end != null && System.nanoTime() >= end) return false
        }
        measure.until = null
        steps = null
        return true
    }

    private fun making(from: MadeFor) = sequence {
        tvId = from.tv
        theme = from.theme
        layout = from.layout
        spec = from.spec
        finder = null
        // Empty second rows are only offered on request, or nothing could open without moving
        moreRows = layout.top.size > 1 && layout.bottom.size > 1
        measure = TextNameMeasure(activity)
        loadSwitch()
        yield(Unit)
        var places: Board? = null
        while (places == null) {
            places = try { slotsFor(layout) } catch (_: OutOfTime) { null }
            yield(Unit)
        }
        val view = BoardView(activity, theme, this@RemoteEditor, nameLabel())
        board = view
        view.addAt = { openAdd(it) }
        view.sleep(content.height)
        page.slipIn(view)
        yield(Unit)
        for (spot in places.spots) {
            view.make(spot, layout.at(spot.pos) ?: continue)
            view.cells[spot.key]?.let { it.paint = screen.buttons.paint(spot.key) }
            yield(Unit)
        }
        val more = moreSwitch()
        yield(Unit)
        addFooter(more)
        yield(Unit)
        // Once more, as the page is longer with a footer that is higher than its margin
        places = slotsFor(layout)
        yield(Unit)
        view.show(places, layout, BoardChange.NOW)
        placeFooter(view.board!!, false)
        yield(Unit)
        addPanel()
        yield(Unit)
        addHeader()
        dragLayer = FreeLayer(activity).also { root.addView(it) }
        newMarker(view)
        // Nothing in these lies over anything else, so they can fade without a picture of their own,
        // which would have to be set up in the first frames of the editor
        for (chrome in arrayOf(title(), corner(), header!!, footer!!)) chrome.forceHasOverlappingRendering(false)
        view.drawUnseen()
        yield(Unit)
    }

    /** The switch of the last footer and its theme; the next footer takes it over. */
    private var lastSwitch: Pair<ThemeConfig, Switch>? = null
    @Volatile private var switchParts: List<Drawable?>? = null

    // The system's switch is drawn from a stack of pictures, which take longer to load than a slice
    // may last. The first switch finds them loaded while they are held here
    private fun loadSwitch() {
        if (lastSwitch != null || switchParts != null) return
        thread {
            val parts = activity.obtainStyledAttributes(null, intArrayOf(android.R.attr.thumb, android.R.attr.track), android.R.attr.switchStyle, 0)
            switchParts = List(2) { parts.getDrawable(it) }
            parts.recycle()
        }
    }

    /** The remote is not in front any more, or what was made is out of date. */
    fun forget() {
        stopMaking()
        if (mode != Mode.CLOSED) return
        madeFor = null
        steps = null
        val view = board ?: return
        board = null
        page.slipOut(view)
        clear()
    }

    private fun clear() {
        header?.let { root.removeView(it) }
        header = null
        footer?.let { shifts.remove(it) }
        shortcutsPanel?.let { shifts.remove(it) }
        footer = null
        warning = null
        shortcutsPanel = null
        marker = null
        dragLayer?.let { root.removeView(it) }
        dragLayer = null
    }

    // The very TextView the remote writes its names with
    private fun nameLabel(): TextView = android.view.LayoutInflater.from(activity).inflate(R.layout.remote_cell, page, false)
        .findViewById(R.id.remote_label)

    /** The editor: no button moves, things arrive on the remote around them. */
    fun open() {
        if (mode == Mode.EDITING) return
        if (mode != Mode.CLOSED) finishNow()
        if (!laidOut()) {
            root.post { open() }
            return
        }
        cover {
            mode = Mode.EDITING
            back.isEnabled = true
            val view = board!!
            title().fadeTo(0f)
            corner().fadeTo(0f)
            showPanel()
            header!!.visibility = View.VISIBLE
            header!!.fadeTo(1f, delay = 60)
            footer!!.fadeTo(1f, delay = 140)
            view.enterEditing(true)
            view.postScaled(200) { if (mode == Mode.EDITING && drag == null && !picker.isOpen) view.wiggle(true) }
            // Both are calls to the system, and must not hold up the first frames
            view.postDelayed({
                if (board !== view || mode != Mode.EDITING) return@postDelayed
                runFast(true)
                view.excludeGestures()
            }, 50)
            view.postScaled(600) { buildListPage(view) }
            view.announceForAccessibility("Editing the remote")
        }
    }

    // The list page is built once everything has arrived, so its first opening is like any other.
    // Not under a finger that is still dragging: building it would stall the drag
    private fun buildListPage(view: BoardView) {
        if (board !== view || mode != Mode.EDITING) return
        if (drag != null) view.postDelayed({ buildListPage(view) }, 300) else picker.prewarm()
    }

    // ── Held on the real remote ────────────────────────────────────────────────

    /** The finger that opened the editor is still down, and all it does comes here. */
    private var holding = false

    /**
     * The editor, opened by holding the button [key] of the real remote, which is drawn at [scale]
     * just then. With a [finger] the button is picked up under it at once and follows it; without
     * one, as from a screen reader, the button only gets the focus.
     */
    fun openOn(key: Int, finger: HeldFinger?, scale: Float) {
        val wasReady = steps == null && upToDate()
        open()
        val view = board ?: return
        if (mode != Mode.EDITING) return
        val cell = view.cells[key] ?: return
        if (finger == null) {
            view.postDelayed({ cell.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 100)
            return
        }
        holding = true
        cell.lifted.set(scale)
        // With another finger already down the button only settles back
        if (!finger.alone) {
            cell.lifted.to(1f, BoardMotion.SETTLE)
            return
        }
        pointer = finger.pointer
        downX = finger.x
        downY = finger.y
        fingerX = finger.x
        fingerY = finger.y
        view.stirred()
        cell.lightUp()
        pickUp(key, held = true, slowStart = !wasReady)
    }

    /**
     * The rest of the gesture that opened the editor; true while that is what [event] belongs to,
     * and then nothing else may have it.
     */
    fun heldTouch(event: MotionEvent): Boolean {
        if (!holding) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // The last one ended without us hearing of it
            holding = false
            drop(cancel = true)
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                val now = drag
                if (index >= 0 && now != null) {
                    fingerX = event.getX(index) - event.getX(0) + event.rawX
                    fingerY = event.getY(index) - event.getY(0) + event.rawY
                    board?.requestUnbufferedDispatch(event)
                    now.moved()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> drop(cancel = true)
            MotionEvent.ACTION_UP -> {
                holding = false
                // Set down where it was: a finger that has not moved has asked for nothing
                drag?.let { drop(cancel = it.still) }
            }
            MotionEvent.ACTION_CANCEL -> {
                holding = false
                drop(cancel = true)
            }
        }
        return true
    }

    /** [keep] false goes back to how the remote was when the editor opened. */
    private fun done(keep: Boolean) {
        if (mode != Mode.EDITING || drag != null) return
        showWaiting()
        if (!keep && (layout != original)) {
            commit(original, BoardChange(moveSpring = BoardMotion.PAGE))
        }
        leave()
    }

    private fun leave() {
        val view = board ?: return
        mode = Mode.LEAVING
        back.isEnabled = false
        message?.dismiss()
        view.wiggle(false)
        view.leaveEditing()
        view.excludeGestures()
        header?.fadeTo(0f)
        footer?.fadeTo(0f)
        shortcutsPanel?.fadeTo(0f)
        shortcuts().fadeTo(1f)
        // One after the other, as on the way in: they share a line
        title().fadeTo(1f, delay = 60)
        corner().fadeTo(1f, delay = 60)
        // The remote it goes back to has no empty rows, and only its own margin at the bottom
        if (moreRows || view.board!!.contentHeight != slotsFor(layout).contentHeight) {
            moreRows = false
            show(slotsFor(layout), layout, BoardChange())
        }
        swapWhenStill(view, SystemClock.uptimeMillis(), 220, 520)
    }

    // The real remote takes over when everything has come to rest, or after [most] at the latest
    private fun swapWhenStill(view: BoardView, since: Long, least: Long, most: Long) {
        // Without animations the fades still take their time
        val scale = if (BoardMotion.moves()) max(animScale(activity), 0.01f) else 1f
        view.postOnAnimation(object : Runnable {
            override fun run() {
                if (board !== view) return
                val passed = (SystemClock.uptimeMillis() - since) / scale
                if (passed >= most || (passed >= least && !view.moving && !glide.moving && shifts.values.none { it.moving })) finishNow()
                else view.postOnAnimation(this)
            }
        })
    }

    /** Swaps the board for the real remote at once. */
    fun finishNow() {
        if (mode == Mode.CLOSED) return
        val view = board ?: return
        holding = false
        cancelDrag()
        board = null
        madeFor = null
        waiting = null
        if (mode != Mode.CHANGING) runFast(false)
        mode = Mode.CLOSED
        back.remove()
        clear()
        glide.stop()
        scroll.isVerticalScrollBarEnabled = true
        shifted(dialGroup()).set(0f)
        shifted(shortcuts()).set(0f)
        for (chrome in arrayOf(title(), corner(), shortcuts())) {
            chrome.fadeTo(1f, duration = 0)
            chrome.alpha = 1f
        }
        contentHeld = false
        content.layoutParams = content.layoutParams.also { it.height = FrameLayout.LayoutParams.MATCH_PARENT }
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        corner().importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        screen.rebuild()
        // Gone in the first frame that shows the rebuilt remote laid out
        content.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                content.viewTreeObserver.removeOnPreDrawListener(this)
                page.removeView(view)
                return true
            }
        })
        screen.editorClosed()
        makeIn(QUIET_MS)
    }

    private var usualMode: Int? = null

    // Up to Android 15 a phone may keep an app it does not know at 60 frames a second, and only a
    // whole window can ask for more. From 16 the board asks for it by itself while something moves
    private fun runFast(on: Boolean) {
        if (Build.VERSION.SDK_INT > 35) return
        val window = activity.window
        fun ask(id: Int) { window.attributes = window.attributes.also { it.preferredDisplayModeId = id } }
        if (!on) {
            usualMode?.let(::ask)
            usualMode = null
            return
        }
        fun android.view.Display.Mode.plain() = BoardMotion.ScreenMode(modeId, physicalWidth, physicalHeight, refreshRate)
        val display = root.display ?: return
        val fast = BoardMotion.faster(display.supportedModes.map { it.plain() }, display.mode.plain()) ?: return
        usualMode = window.attributes.preferredDisplayModeId
        ask(fast.id)
    }

    /** Another TV has been picked; what was said about the last one goes too. */
    fun tvChanged() {
        finishNow()
        message?.dismiss()
    }

    private fun hideReal(hidden: Boolean) {
        (screen.buttons.slots + screen.buttons.dpads).forEach { it.cell.alpha = if (hidden) 0f else 1f }
    }

    private fun title(): View = content.findViewById(R.id.tv_main_title)
    private fun corner(): View = activity.findViewById<View>(R.id.btn_app_settings).parent as View
    private fun shortcuts(): View = content.findViewById(R.id.shortcuts_row)
    private fun dialGroup(): View = content.findViewById<View>(R.id.place_0).parent.parent as View

    private val glide = Sprung<View>(scroll, floatProperty("scroll", { it.scrollY.toFloat() }, { v, y -> v.scrollTo(0, y.toInt()) }), 0.5f)

    /** Scrolls on the spring the footer moves on, so the two cannot drift apart. */
    private fun glideTo(y: Int, animate: Boolean) {
        if (animate && BoardMotion.moves()) glide.to(y.toFloat(), BoardMotion.SETTLE) else scroll.scrollTo(0, y)
    }

    private val shifts = HashMap<View, Sprung<View>>()
    private fun shifted(view: View) = shifts.getOrPut(view) {
        Sprung(view, floatProperty("shift", { it.translationY }, { v, y -> v.translationY = y }), 0.5f)
    }

    // ── The arrangement ────────────────────────────────────────────────────────

    override fun action(id: String): RemoteAction {
        val current = finder?.takeIf { it.first.names == layout.names }
            ?: (layout to actionFinder(screen.prefs, screen.client, tvId, layout)).also { finder = it }
        return current.second(id)
    }

    private fun nameUnder(id: String): ButtonName? =
        if (id == "touchpad" && screen.padMode) ButtonName("D-pad") else action(id).underName()

    private fun slotsFor(layout: ButtonLayout, hold: Pair<Zone, Int>? = null): Board {
        val editing = mode == Mode.EDITING || mode == Mode.CLOSED
        val extra = footer?.takeIf { editing }?.let { max(0, footerHeight(it) - spec.px(48f)) } ?: 0
        return slots(layout, spec.copy(extraBottom = extra), ::nameUnder, measure, moreRows && editing, hold)
    }

    override fun face(cell: BoardCell, action: RemoteAction) =
        screen.buttons.face(action, theme, screen.padMode, page, cell.key)

    /** What was picked on the list page, waiting for the page to uncover it. */
    private var waiting: Runnable? = null

    private fun showWaiting() {
        val now = waiting ?: return
        waiting = null
        if (mode == Mode.EDITING) now.run()
    }

    /** The one way the arrangement changes: stored first, then shown. */
    private fun commit(next: ButtonLayout, how: BoardChange = BoardChange()) {
        showWaiting()
        layout = next
        tvId?.let { ButtonStore.save(screen.prefs, it, next) }
        show(slotsFor(next), next, how)
    }

    private fun show(places: Board, of: ButtonLayout, how: BoardChange) {
        val view = board ?: return
        holdContent(places)
        view.show(places, of, how)
        // The dial and the shortcuts are the real ones; they go where the rows leave them room
        val dial = dialGroup()
        for ((real, y) in listOf(dial to places.dialTop, shortcuts() to places.shortcutsTop)) {
            val by = y - real.top
            if (how.animate && BoardMotion.moves()) shifted(real).to(by, BoardMotion.SETTLE) else shifted(real).set(by)
        }
        footer?.let { placeFooter(places, how.animate) }
        shortcutsPanel?.let { placePanel(it, places, how.animate) }
        val end = max(0, places.contentHeight - scroll.height)
        if (drag == null && (scroll.scrollY > end || glide.moving && glide.goal > end)) glideTo(end, how.animate)
        if (view.editing) view.excludeGestures()
    }

    private fun remember(undo: ButtonLayout, text: String, delay: Long = 120) {
        val tv = tvId
        // Another TV may have been picked while the message was still up
        bar().show(text, { if (TvStore.activeId(screen.prefs) == tv) restore(undo) }, delay)
    }

    private fun restore(layout: ButtonLayout) {
        when (mode) {
            Mode.EDITING -> commit(layout, BoardChange(popDelay = { 60 }))
            else -> change(BoardChange(popDelay = { 60 })) { layout }
        }
    }

    private fun bar(): UndoBar = message ?: UndoBar(activity, ThemeManager.getActiveTheme(activity)).also {
        it.addTo(root, activity.resources.getDimensionPixelSize(R.dimen.main_pad_h))
        it.onShowing = { shown -> footer?.takeIf { mode == Mode.EDITING }?.let { view -> if (shown) view.fadeTo(0f) else view.fadeTo(1f, delay = 60) } }
        message = it
    }

    /**
     * A change made while the editor is closed, such as Undo after Back: the board opens without
     * showing, plays it, and gives way to the rebuilt remote.
     */
    fun change(how: BoardChange = BoardChange(moveDelay = 40), edit: (ButtonLayout) -> ButtonLayout) {
        if (mode == Mode.LEAVING || mode == Mode.CHANGING) finishNow()
        if (mode != Mode.CLOSED) return
        cover {
            mode = Mode.CHANGING
            val view = board!!
            // Two frames, so the board has drawn the old picture before anything in it changes
            view.postOnAnimation {
                view.postOnAnimation {
                    if (board !== view) return@postOnAnimation
                    commit(edit(layout), how)
                    swapWhenStill(view, SystemClock.uptimeMillis(), 320, 600)
                }
            }
        }
    }

    /** False where the button has to stay. */
    fun removed(key: Int): Boolean {
        val pos = layout.posOf(key) ?: return false
        val next = layout.remove(pos)
        if (next === layout) return false
        val before = layout
        val name = action(layout.at(pos)!!).name
        commit(next, BoardChange(moveDelay = 40))
        remember(before, "$name removed")
        return true
    }

    // ── The list page ──────────────────────────────────────────────────────────

    private fun openAdd(at: ButtonPos) {
        if (mode != Mode.EDITING || drag != null || picker.isOpen) return
        openList(PickMode.Add, ArrayList()) { id, name -> add(at, id, name) }
    }

    private fun add(at: ButtonPos, id: String, name: String?): ButtonLayout {
        if (at.zone == Zone.DIAL) {
            val place = (listOf(at.index) + layout.dial.indices).firstOrNull { layout.dial[it].isEmpty() } ?: return layout
            return layout.add(Zone.DIAL, 0, place, id, name)
        }
        val row = at.row.coerceAtMost(layout.rows(at.zone).size)
        return layout.add(at.zone, row, layout.rows(at.zone).getOrNull(row)?.size ?: 0, id, name)
    }

    fun openSwap(key: Int) {
        if (mode != Mode.EDITING || drag != null || picker.isOpen) return
        val pos = layout.posOf(key) ?: return
        val id = layout.at(pos) ?: return
        board?.cells?.get(key)?.haloTo(true)
        openList(PickMode.Swap(id), ArrayList(), ringed = key) { picked, name ->
            val now = layout.posOf(key) ?: return@openList layout
            layout.replace(now, picked, name)
        }
    }

    /** How long the list page still covers what lies [y] down the window once it starts to leave. */
    private fun uncovered(y: Int) = BoardMotion.pagePast(y.toFloat() / max(1, activity.window.decorView.height))

    /**
     * The list page over the editor. The board keeps the old picture until the page is most of the way
     * gone, so the change is seen where it happens.
     */
    private fun openList(
        pickMode: PickMode, history: MutableList<ButtonLayout>, ringed: Int = 0,
        onPick: (id: String, name: String?) -> ButtonLayout
    ) {
        val view = board ?: return
        showWaiting()
        message?.dismiss()
        view.wiggle(false)
        view.dim(true)
        val shown = layout
        picker.open(PickRequest(
            mode = pickMode,
            onRemote = { layout.ids },
            onPick = { id ->
                val next = onPick(id, picker.nameOf(id))
                if (next === layout) {
                    if (pickMode is PickMode.Swap) PickResult.Landed else PickResult.RowFull
                } else {
                    history += layout
                    layout = next
                    tvId?.let { ButtonStore.save(screen.prefs, it, next) }
                    PickResult.Landed
                }
            },
            onClosing = {
                view.dim(false)
                view.cells[ringed]?.haloTo(false)
                if (layout === shown) return@PickRequest
                val places = slotsFor(layout)
                val known = shown.positions().associate { shown.keyAt(it) to shown.at(it) }
                val changed = layout.positions().filter { known[layout.keyAt(it)] != layout.at(it) }
                val born = changed.mapNotNull { layout.keyAt(it) }.filter { it !in known }
                bringIntoView(places, changed)
                val y = changed.firstOrNull()?.let { places.spot(it)?.cy?.toInt() } ?: 0
                val at = IntArray(2).also { scroll.getLocationInWindow(it) }[1]
                val play = Runnable {
                    show(places, layout, BoardChange(popFrom = 0.4f, popDelay = { 110L + 60L * min(born.indexOf(it).coerceAtLeast(0), 2) }))
                }
                waiting = play
                view.postScaled(uncovered(at + y - scroll.scrollY)) { if (waiting === play) showWaiting() }
            },
            onClosed = { view.postScaled(300) { if (mode == Mode.EDITING && !picker.isOpen) view.wiggle(true) } },
            onUndo = {
                history.removeLastOrNull()?.let {
                    layout = it
                    tvId?.let { tv -> ButtonStore.save(screen.prefs, tv, it) }
                }
            }))
    }

    // While the page still covers it, so the scroll is not seen
    private fun bringIntoView(places: Board, new: List<ButtonPos>) {
        val spot = new.firstOrNull()?.let { places.spot(it) } ?: return
        val top = (spot.cy - spot.disc / 2 - dp(72f)).toInt()
        val bottom = (spot.cy + spot.disc / 2 + dp(56f)).toInt()
        if (top < scroll.scrollY) scroll.scrollTo(0, max(0, top))
        else if (bottom > scroll.scrollY + scroll.height) scroll.scrollTo(0, bottom - scroll.height)
    }

    // ── Header, footer, the shortcuts pill ─────────────────────────────────────

    private fun text(value: String, sp: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
    }

    private fun TextView.pressable(click: () -> Unit) = apply {
        setForegroundRipple(rippleColor(theme), 22f)
        setOnClickListener {
            // A second finger must not press anything while a button is in the air
            if (drag != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            click()
        }
    }

    private fun addHeader() {
        val title = title()
        val strip = title.top * 2 + title.height
        val bar = FrameLayout(activity).apply {
            setBackgroundColor(theme.windowBg)
            isClickable = true
        }
        val side = activity.resources.getDimensionPixelSize(R.dimen.main_pad_h)
        val cancel = text("Cancel", 15f, theme.secondaryText).apply {
            minWidth = dpPx(64f)
            setPadding(dpPx(8f), 0, dpPx(8f), 0)
        }.pressable { done(keep = false) }
        bar.addView(cancel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(48f).toInt(),
            Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = side - dp(8f).toInt() })
        val heading = text("Edit remote", 18f, theme.primaryText, bold = true).apply { ellipsize = android.text.TextUtils.TruncateAt.END }
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(heading, 12, 18, 1, TypedValue.COMPLEX_UNIT_SP)
        // A 36 dp pill inside a 48 dp tap area
        val pill = text("Done", 15f, theme.btnAccentText, bold = true).apply {
            background = GradientDrawable().apply { setColor(theme.btnAccentBg); cornerRadius = dp(18f) }
            setPadding(dpPx(16f), 0, dpPx(16f), 0)
            minimumHeight = dpPx(36f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val doneArea = FrameLayout(activity).apply {
            minimumHeight = dpPx(48f)
            contentDescription = "Done"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (drag != null) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                done(keep = true)
            }
            addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        bar.addView(doneArea, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(48f).toInt(),
            Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = side })
        // Centred on the screen, and no wider than what the wider of the two buttons leaves on both sides
        val unbounded = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        cancel.measure(unbounded, unbounded)
        doneArea.measure(unbounded, unbounded)
        val beside = max(cancel.measuredWidth, doneArea.measuredWidth) + side
        bar.addView(heading, FrameLayout.LayoutParams(max(0, scroll.width - 2 * beside), dp(32f).toInt(), Gravity.CENTER))
        bar.alpha = 0f
        bar.visibility = View.INVISIBLE
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, strip))
        header = bar
    }

    private fun moreSwitch(): Switch {
        val switch = lastSwitch?.takeIf { it.first == theme }?.second ?: newSwitch().also { lastSwitch = theme to it }
        switchParts = null
        (switch.parent as? ViewGroup)?.removeView(switch)
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = moreRows
        switch.setOnCheckedChangeListener { button, on ->
            if (drag != null) return@setOnCheckedChangeListener
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            setMoreRows(on)
        }
        return switch
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun newSwitch() = Switch(activity).apply {
        text = "More rows"
        textSize = 14f
        setTextColor(theme.secondaryText)
        switchPadding = dpPx(8f)
        minimumHeight = dpPx(48f)
        tintFor(theme)
    }

    private fun addFooter(more: Switch) {
        val view = board ?: return
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val line = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val side = activity.resources.getDimensionPixelSize(R.dimen.main_pad_h)
        line.setPadding(side - dp(8f).toInt(), 0, side, 0)
        val reset = text("Reset to default", 14f, theme.primaryText, bold = true).apply {
            minimumHeight = dpPx(48f)
            setPadding(dpPx(8f), 0, dpPx(8f), 0)
        }.pressable {
            val before = layout
            val next = layout.reset()
            if (next !== layout) {
                commit(next, BoardChange(popDelay = { 120 }, moveSpring = BoardMotion.PAGE))
                remember(before, "Back to default")
            }
        }
        // Side by side where they fit, else one under the other
        val unbounded = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        reset.measure(unbounded, unbounded)
        more.measure(unbounded, unbounded)
        if (line.paddingLeft + reset.measuredWidth + dp(8f) + more.measuredWidth + line.paddingRight <= scroll.width) {
            line.addView(reset)
            line.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            line.addView(more)
        } else {
            line.orientation = LinearLayout.VERTICAL
            line.gravity = Gravity.START
            line.addView(reset, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            line.addView(more, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(8f).toInt() })
        }
        box.addView(line)
        warning = text("This can get messy. Reset puts everything back.", 12f, theme.secondaryText).apply {
            maxLines = 2
            setPadding(side, 0, side, 0)
            alpha = if (moreRows) 1f else 0f
        }
        box.addView(warning)
        footer = box
        box.alpha = 0f
        view.put(box, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // The warning under it takes room only while it is on
    private fun footerHeight(box: View): Int {
        warning?.visibility = if (moreRows) View.VISIBLE else View.GONE
        box.measure(View.MeasureSpec.makeMeasureSpec(scroll.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        return box.measuredHeight
    }

    private fun placeFooter(places: Board, animate: Boolean) {
        val box = footer ?: return
        if (animate && BoardMotion.moves()) shifted(box).to(places.footerTop, BoardMotion.SETTLE)
        else shifted(box).set(places.footerTop)
    }

    private fun setMoreRows(on: Boolean) {
        moreRows = on
        val places = slotsFor(layout)
        warning?.alpha = 0f
        if (on) warning?.fadeTo(1f)
        show(places, layout, BoardChange(popDelay = { 80 }))
        // The switch stays under the finger: the page goes with its end as that moves down
        val end = places.contentHeight - scroll.height
        if (on && end > scroll.scrollY) {
            if (BoardMotion.moves()) glideTo(end, true) else scroll.post { glideTo(end, false) }
        }
    }

    /** One plain row where the shortcuts were. The space they had stays, so that no button moves. */
    private fun addPanel() {
        val view = board ?: return
        val shortcuts = shortcuts()
        if (shortcuts.height == 0) return
        val panel = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(ColorUtil.mix(theme.windowBg, theme.primaryText, 0.07f))
                cornerRadius = dp(16f)
            }
            setForegroundRipple(rippleColor(theme), 16f)
            setPadding(dpPx(16f), 0, dpPx(10f), 0)
            contentDescription = "Edit app shortcuts"
            isFocusable = true
            setOnClickListener {
                if (drag != null) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                screen.openShortcutSettings()
            }
        }
        panel.addView(text("App shortcuts", 14f, theme.secondaryText).apply {
            gravity = Gravity.START
            typeface = MEDIUM
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(text("Edit", 14f, theme.secondaryText).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_right, 0)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(theme.secondaryText)
        })
        shortcutsPanel = panel
        if (mode == Mode.CLOSED) panel.alpha = 0f
        view.put(panel, scroll.width - 2 * spec.margin, min(shortcuts.height, dp(52f).toInt()))
        panel.translationX = spec.margin.toFloat()
        placePanel(panel, view.board!!, false)
    }

    private fun placePanel(panel: View, places: Board, animate: Boolean) {
        // Asked of its parameters, as it is placed before it has been laid out
        val y = places.shortcutsTop + (shortcuts().height - panel.layoutParams.height) / 2f
        if (animate && BoardMotion.moves()) shifted(panel).to(y, BoardMotion.SETTLE) else shifted(panel).set(y)
    }

    private fun showPanel() {
        val panel = shortcutsPanel ?: return
        shortcuts().fadeTo(0f)
        panel.fadeTo(1f)
    }

    // ── Back ───────────────────────────────────────────────────────────────────

    private val easing = PathInterpolator(0f, 0f, 0f, 1f)

    /** The same as Done, keeping the changes; a change can then be undone from the message. */
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            if (drag == null) board?.wiggle(false)
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            if (drag != null) return
            val left = 1f - 0.5f * easing.getInterpolation(backEvent.progress)
            board?.preview(left)
            shortcutsPanel?.alpha = left
        }

        override fun handleOnBackCancelled() {
            board?.endPreview()
            shortcutsPanel?.fadeTo(1f)
            board?.wiggle(true)
        }

        override fun handleOnBackPressed() {
            if (drag != null) {
                drop(cancel = true)
                return
            }
            val before = original
            val changed = layout != before
            done(keep = true)
            if (changed) remember(before, "Remote changed", delay = 0)
        }
    }

    // ── Touch ──────────────────────────────────────────────────────────────────

    private sealed interface Press {
        class Button(val key: Int) : Press
        class Minus(val key: Int) : Press
        class Plus(val at: ButtonPos) : Press
    }

    private var press: Press? = null
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var fingerX = 0f
    private var fingerY = 0f
    private var lastEvent: MotionEvent? = null
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private val holdToDrag = Runnable { (press as? Press.Button)?.let { pickUp(it.key) } }

    private val scrolls get() = (board?.height ?: 0) > scroll.height

    override fun touch(event: MotionEvent): Boolean {
        val view = board ?: return false
        // The board takes every touch while it is not the editor, so nothing under it is pressed
        if (mode != Mode.EDITING) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.stirred()
                showWaiting()
                glide.stop()
                release()
                pointer = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                fingerX = downX
                fingerY = downY
                val x = event.x
                val y = event.y
                press = view.badgeAt(x, y)?.let { Press.Minus(it) }
                    ?: view.plusAt(x, y)?.let { Press.Plus(it) }
                    ?: view.cellAt(x, y)?.let { Press.Button(it.key) }
                (press as? Press.Plus)?.let { view.pressPlus(it.at, true) }
                (press as? Press.Button)?.let {
                    view.cells[it.key]?.lifted?.to(0.94f, BoardMotion.SETTLE)
                    if (scrolls) view.postDelayed(holdToDrag, HOLD_TO_DRAG_MS)
                    else view.parent.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) return true
                val rawX = event.getX(index) - event.getX(0) + event.rawX
                val rawY = event.getY(index) - event.getY(0) + event.rawY
                fingerX = rawX
                fingerY = rawY
                drag?.let {
                    it.moved()
                    return true
                }
                val dx = rawX - downX
                val dy = rawY - downY
                if (hypot(dx, dy) <= slop) return true
                val pressed = press
                // Where the editor scrolls, only a sideways start takes hold at once
                if (pressed is Press.Button && (!scrolls || abs(dx) > abs(dy))) {
                    view.requestUnbufferedDispatch(event)
                    pickUp(pressed.key)
                    drag?.moved()
                } else release()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) != pointer) return true
                pointer = MotionEvent.INVALID_POINTER_ID
                val now = drag
                // Where a still finger takes hold of the button, a slow tap has done so too
                if (now != null && now.still && event.eventTime - event.downTime < SLOW_TAP_MS) {
                    drop(cancel = true)
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    openSwap(now.cell.key)
                } else if (now != null) drop() else tapped()
            }
            MotionEvent.ACTION_CANCEL -> {
                pointer = MotionEvent.INVALID_POINTER_ID
                if (drag != null) drop(cancel = true) else release()
            }
        }
        return true
    }

    private fun release() {
        val view = board ?: return
        view.removeCallbacks(holdToDrag)
        (press as? Press.Button)?.let { view.cells[it.key]?.lifted?.to(1f, BoardMotion.SETTLE) }
        (press as? Press.Plus)?.let { view.pressPlus(it.at, false) }
        press = null
    }

    private fun tapped() {
        val view = board ?: return
        val pressed = press
        release()
        if (pressed is Press.Button && !view.settledUnder(pressed.key)) return
        if (pressed is Press.Minus && !view.settledUnder(pressed.key)) return
        when (pressed) {
            is Press.Button -> {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                openSwap(pressed.key)
            }
            is Press.Minus -> if (removed(pressed.key)) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            is Press.Plus -> {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                openAdd(pressed.at)
            }
            null -> {}
        }
    }

    // ── Dragging ───────────────────────────────────────────────────────────────

    private inner class Drag(val cell: BoardCell, val from: ButtonPos, val targets: DragTargets) : Choreographer.FrameCallback {
        /** From the finger to the middle of the button, on its way to where the button rides. */
        var offsetX = 0f
        var offsetY = 0f
        private val springX = Sprung(this, floatProperty<Drag>("x", { it.offsetX }, { d, v -> d.offsetX = v; d.follow() }), 0.5f)
        private val springY = Sprung(this, floatProperty<Drag>("y", { it.offsetY }, { d, v -> d.offsetY = v; d.follow() }), 0.5f)
        private val layer = dragLayer!!
        private val origin = IntArray(2)
        private val base = IntArray(2)
        private val half = cell.centreX - cell.translationX
        private val down = cell.centreY - cell.translationY

        private val times = LongArray(8)
        private val xs = FloatArray(8)
        private val ys = FloatArray(8)
        private var samples = 0
        private var ticked = 0L
        private var edgeSince = 0L
        private var startY = 0f
        private var clear = false
        private var edgeLeft = 0f
        private var lastFrame = 0L
        var done = false
        /** The finger has not gone anywhere since it came down. */
        var still = true
            private set

        /** From the finger's first place on the button to its middle. */
        private var grabX = 0f
        private var grabY = 0f

        fun start() {
            // Picked up in mid-flight: it stops where it is and follows from there
            cell.x.set(cell.translationX)
            cell.y.set(cell.translationY)
            board!!.getLocationOnScreen(origin)
            val centreX = origin[0] + cell.centreX
            val centreY = origin[1] + cell.centreY
            grabX = centreX - downX
            grabY = centreY - downY
            offsetX = centreX - fingerX
            offsetY = centreY - fingerY
            startY = centreY
            (cell.parent as FreeLayer).take(cell)
            layer.getLocationOnScreen(base)
            layer.put(cell, cell.measuredWidth.takeIf { it > 0 } ?: layer.width, cell.measuredHeight)
            follow()
            Choreographer.getInstance().postFrameCallback(this)
        }

        /** Up past the finger, so it shows, and closing what the finger moved before it took hold. */
        fun rise(frame: Float?) {
            springX.set(offsetX)
            springY.set(offsetY)
            val rise = dp(RISE_DP)
            if (!BoardMotion.moves()) {
                springX.set(grabX)
                springY.set(grabY - rise)
            } else if (frame != null) {
                springX.toAtOnce(grabX, BoardMotion.SETTLE, frame)
                springY.toAtOnce(grabY - rise, BoardMotion.SETTLE, frame)
            } else {
                springX.to(grabX, BoardMotion.SETTLE)
                springY.to(grabY - rise, BoardMotion.SETTLE)
            }
        }

        fun follow() {
            if (done) return
            layer.getLocationOnScreen(base)
            cell.translationX = fingerX + offsetX - base[0] - half
            cell.translationY = fingerY + offsetY - base[1] - down
        }

        fun moved() {
            val i = samples++ % times.size
            times[i] = SystemClock.uptimeMillis()
            xs[i] = fingerX
            ys[i] = fingerY
            if (hypot(fingerX - downX, fingerY - downY) > slop) still = false
            follow()
            retarget()
        }

        // Over the last 80 ms or so; a finger that sends nothing is still
        private fun velocity(): Pair<Float, Float> {
            if (samples < 2) return 0f to 0f
            val now = SystemClock.uptimeMillis()
            val last = (samples - 1) % times.size
            if (now - times[last] > 60) return 0f to 0f
            var first = last
            for (back in 1 until min(samples, times.size)) {
                val i = (samples - 1 - back) % times.size
                if (now - times[i] > 80) break
                first = i
            }
            val passed = (times[last] - times[first]) / 1000f
            if (passed <= 0f) return 0f to 0f
            return (xs[last] - xs[first]) / passed to (ys[last] - ys[first]) / passed
        }

        /** The middle of the dragged button in the remote's own coordinates. */
        fun centreX(): Float {
            board!!.getLocationOnScreen(origin)
            return fingerX + offsetX - origin[0]
        }

        fun centreY(): Float {
            board!!.getLocationOnScreen(origin)
            return fingerY + offsetY - origin[1]
        }

        fun retarget() {
            if (done) return
            val (vx, vy) = velocity()
            val scale = max(animScale(activity), 1f)
            val now = (SystemClock.uptimeMillis() / scale).toLong()
            if (!targets.update(centreX(), centreY(), hypot(vx, vy) / density, now)) return
            preview(this)
            if (SystemClock.uptimeMillis() - ticked >= TICK_GAP_MS && targets.hover != Hover.Home) {
                ticked = SystemClock.uptimeMillis()
                board?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }

        override fun doFrame(now: Long) {
            if (done) return
            val passed = if (lastFrame == 0L) 0f else (now - lastFrame) / 1_000_000_000f
            lastFrame = now
            edge(passed)
            follow()
            retarget()
            Choreographer.getInstance().postFrameCallback(this)
        }

        // The outer strip of what is seen scrolls, faster the deeper in, from a standstill
        private fun edge(passed: Float) {
            // A finger that has not moved since it took hold must not set the page off
            if (!scrolls || still) return
            val at = IntArray(2).also { scroll.getLocationOnScreen(it) }
            val top = at[1] + (header?.height ?: 0)
            val bottom = at[1] + scroll.height
            val y = fingerY + offsetY
            val reach = dp(EDGE_DP)
            val depth = when {
                y < top + reach -> -((top + reach - y) / reach).coerceAtMost(1f)
                y > bottom - reach -> ((y - (bottom - reach)) / reach).coerceAtMost(1f)
                else -> 0f
            }
            // A button picked up already beside an edge does not set the page off by itself
            if (depth == 0f) clear = true
            if (!clear && (y - startY) * depth < dp(24f)) return
            if (depth == 0f) {
                edgeSince = 0L
                edgeLeft = 0f
                return
            }
            val now = SystemClock.uptimeMillis()
            if (edgeSince == 0L) edgeSince = now
            if (now - edgeSince < EDGE_WAIT_MS * animScale(activity)) return
            edgeLeft += depth * abs(depth) * dp(EDGE_DP_PER_S) * passed
            val whole = edgeLeft.toInt()
            edgeLeft -= whole
            if (whole != 0) scroll.scrollBy(0, whole)
        }

        /** Ends the following and gives the button back to the board; returns how fast it was going. */
        fun finish(): Pair<Float, Float> {
            val speed = velocity()
            done = true
            Choreographer.getInstance().removeFrameCallback(this)
            springX.set(offsetX)
            springY.set(offsetY)
            val view = board!!
            val at = IntArray(2).also { view.getLocationOnScreen(it) }
            layer.getLocationOnScreen(base)
            val x = cell.translationX + base[0] - at[0]
            val y = cell.translationY + base[1] - at[1]
            layer.take(cell)
            view.put(cell, cell.measuredWidth, cell.measuredHeight)
            cell.x.set(x)
            cell.y.set(y)
            return speed
        }
    }

    private var drag: Drag? = null

    /**
     * [held] on the real remote: its long press has already been felt. With a [slowStart] the board
     * was only made just now.
     */
    private fun pickUp(key: Int, held: Boolean = false, slowStart: Boolean = false) {
        val view = board ?: return
        val cell = view.cells[key] ?: return
        val from = layout.posOf(key) ?: return
        view.removeCallbacks(holdToDrag)
        press = null
        view.parent.requestDisallowInterceptTouchEvent(true)
        message?.dismiss()
        if (dragLayer!!.width == 0) {
            val exact = { size: Int -> View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY) }
            dragLayer!!.measure(exact(root.width), exact(root.height))
            dragLayer!!.layout(root.paddingLeft, root.paddingTop, root.width - root.paddingRight, root.height - root.paddingBottom)
        }
        val home = from.zone to from.row
        val targets = DragTargets(layout, from, density, view.board.takeIf { held }) { slotsFor(it, home) }
        val next = Drag(cell, from, targets)
        drag = next
        if (Build.VERSION.SDK_INT >= 35) view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        view.held = key
        view.wiggle(false)
        next.start()
        val lift = Runnable {
            if (drag !== next) return@Runnable
            val frame = frameTime(view).takeIf { held && !slowStart }
            next.rise(frame)
            if (frame != null && BoardMotion.moves()) cell.lifted.toAtOnce(1.12f, BoardMotion.POP, frame)
            else cell.lifted.to(1.12f, BoardMotion.POP)
        }
        // The frame that first draws the board can be slow, and a spring begun before it would
        // arrive in one jump
        if (slowStart) view.postOnAnimation { view.postOnAnimation(lift) } else lift.run()
        cell.badged.to(0f, BoardMotion.POP)
        cell.name.fadeTo(0f)
        cell.haloTo(true)
        // A shadow shows on a light theme only; on black the ring and the lighter disc carry the lift
        if (theme.statusBarLightIcons) cell.liftShadow(true)
        if (!held) cell.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.DRAG_START else HapticFeedbackConstants.LONG_PRESS)
        landing(next)
    }

    /** The others make way for where the dragged button would go now. */
    private fun preview(now: Drag) {
        val view = board ?: return
        val hover = now.targets.hover
        show(now.targets.boardFor(hover), now.targets.layoutFor(hover), BoardChange())
        // A button about to trade places shrinks back a little and stays where it is until the drop
        val partner = (hover as? Hover.Trade)?.let { layout.keyAt(it.pos) }
        view.cells.values.forEach { cell ->
            if (cell === now.cell) return@forEach
            val trading = cell.key == partner
            val spot = view.board?.spot(cell.key) ?: return@forEach
            if (trading) cell.size.to(spot.disc * 0.88f, BoardMotion.SETTLE)
            cell.haloTo(trading)
        }
        landing(now)
    }

    /** A dashed circle where the button would land, or where it came from while it would trade. */
    private fun landing(now: Drag) {
        val view = board ?: return
        val spot = now.targets.boardFor(now.targets.hover).spot(now.cell.key) ?: return
        val ring = marker ?: newMarker(view)
        ring.diameter = spot.disc
        ring.translationX = spot.cx - view.dpPx(TOP_BUTTON) / 2f
        ring.translationY = spot.cy - view.dpPx(TOP_BUTTON) / 2f
        ring.alpha = 0f
        ring.fadeTo(1f)
    }

    private fun newMarker(view: BoardView) = DashRing(activity, ColorUtil.withAlpha(theme.primaryText, 0x99), false).also {
        it.alpha = 0f
        marker = it
        view.put(it, view.dpPx(TOP_BUTTON), view.dpPx(TOP_BUTTON), 1)
    }

    private fun frameTime(view: View) = 1f / (view.display?.refreshRate ?: 60f)

    private fun drop(cancel: Boolean = false, animate: Boolean = true) {
        val now = drag ?: return
        val view = board ?: return
        val hover = if (cancel) Hover.Home else now.targets.release(now.centreX(), now.centreY())
        val cell = now.cell
        val (vx, vy) = now.finish()
        drag = null
        view.held = 0
        if (Build.VERSION.SDK_INT >= 35) view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE

        val before = layout
        val next = when (hover) {
            Hover.Home -> before
            is Hover.Insert -> before.move(now.from, ButtonPos(hover.zone, hover.row, hover.index)).layout
            is Hover.Place -> before.move(now.from, ButtonPos(Zone.DIAL, 0, hover.place)).layout
            is Hover.Trade -> before.move(now.from, hover.pos).layout
        }
        val places = slotsFor(next)
        val spot = places.spot(cell.key)!!
        val x = spot.cx - cell.centreX + cell.translationX
        val y = spot.cy - cell.centreY + cell.translationY
        if (animate && BoardMotion.moves()) {
            val spring = if (hypot(x - cell.translationX, y - cell.translationY) > dp(250f)) BoardMotion.PAGE else BoardMotion.LAND
            val cap = dp(FLING_CAP_DP)
            val fast = floatArrayOf(vx.coerceIn(-cap, cap), vy.coerceIn(-cap, cap))
            // A spring spends its first frame standing still, which would show as a hitch
            val frame = frameTime(view)
            cell.x.set(cell.translationX + fast[0] * frame)
            cell.y.set(cell.translationY + fast[1] * frame)
            cell.x.to(x, spring, fast[0])
            cell.y.to(y, spring, fast[1])
        } else {
            cell.x.set(x)
            cell.y.set(y)
            if (animate) {
                cell.alpha = 0f
                cell.fadeTo(1f)
            }
        }
        cell.lifted.to(1f, BoardMotion.SETTLE)
        cell.haloTo(false)
        cell.liftShadow(false)
        cell.name.fadeTo(1f)
        marker?.let { ring ->
            marker = null
            ring.fadeTo(0f, then = { view.post { view.take(ring) } })
        }
        view.cells.values.forEach { if (it !== cell) it.haloTo(false) }
        layout = next
        if (next !== before) {
            tvId?.let { ButtonStore.save(screen.prefs, it, next) }
            if (hover is Hover.Trade && animate && BoardMotion.moves())
                before.keyAt(hover.pos)?.let { view.cells[it] }?.let { view.raise(cell, it) }
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        show(places, next, if (animate) BoardChange(moveSpring = BoardMotion.LAND) else BoardChange.NOW)
        if (animate) view.postScaled(150) { if (mode == Mode.EDITING && drag == null) view.wiggle(true) }
    }

    private fun cancelDrag() {
        if (drag != null) drop(cancel = true, animate = false)
    }

    // ── The screen coming and going ────────────────────────────────────────────

    /** A call, the shade or another app: a button in the air is at home again when we are back. */
    fun pause() {
        holding = false
        pressed = false
        stopMaking()
        release()
        cancelDrag()
        board?.wiggle(false)
        if (mode == Mode.CHANGING || mode == Mode.LEAVING) finishNow()
    }

    /** Back in front, perhaps with other shortcuts or another TV. */
    fun resume() {
        if (mode != Mode.EDITING) return
        if (TvStore.activeId(screen.prefs) != tvId) {
            tvChanged()
            return
        }
        content.layoutParams = content.layoutParams.also { it.height = FrameLayout.LayoutParams.MATCH_PARENT }
        content.post {
            val view = board ?: return@post
            contentHeld = true
            content.layoutParams = content.layoutParams.also { it.height = content.height }
            spec = boardSpec(root)
            shortcutsPanel?.let { shifts.remove(it); view.take(it); shortcutsPanel = null }
            addPanel()
            shortcuts().alpha = if (shortcutsPanel == null) 1f else 0f
            show(slotsFor(layout), layout, BoardChange.NOW)
            if (!picker.isOpen) view.wiggle(true)
        }
    }

    // ── Screen readers ─────────────────────────────────────────────────────────

    private fun rowName(zone: Zone, row: Int): String = when {
        zone == Zone.TOP -> "top row" + if (layout.top.size > 1) " ${row + 1}" else ""
        else -> "bottom row" + if (layout.bottom.size > 1) " ${row + 1}" else ""
    }

    private fun placeName(pos: ButtonPos) = if (pos.zone == Zone.DIAL)
        (if (pos.index < 3) "above the dial, " else "below the dial, ") + listOf("left", "middle", "right")[pos.index % 3]
    else "${rowName(pos.zone, pos.row)}, ${pos.index + 1} of ${layout.rows(pos.zone)[pos.row].size}"

    override fun cellDescription(key: Int): String {
        val pos = layout.posOf(key) ?: return ""
        return "${action(layout.at(pos)!!).spoken}, ${placeName(pos)}"
    }

    /** The places a button can step between, top to bottom: each row, and the dial's two arcs. */
    private fun bands(): List<Pair<Zone, Int>> = layout.top.indices.map { Zone.TOP to it } +
        listOf(Zone.DIAL to 0, Zone.DIAL to 1) + layout.bottom.indices.map { Zone.BOTTOM to it }

    private fun neighbour(pos: ButtonPos, down: Int): ButtonPos? {
        val bands = bands()
        val at = bands.indexOf(pos.zone to if (pos.zone == Zone.DIAL) pos.index / 3 else pos.row)
        val (zone, row) = bands.getOrNull(at + down) ?: return null
        val column = if (pos.zone == Zone.DIAL) pos.index % 3 else pos.index
        return if (zone == Zone.DIAL) {
            val arc = listOf(row * 3, row * 3 + 1, row * 3 + 2)
            // An empty place first, so nothing else has to move
            ButtonPos(Zone.DIAL, 0, arc.firstOrNull { layout.dial[it].isEmpty() } ?: arc[column.coerceAtMost(2)])
        } else ButtonPos(zone, row, column.coerceAtMost(layout.rows(zone)[row].size))
    }

    private fun target(pos: ButtonPos, what: CellAction): ButtonPos? = when (what) {
        CellAction.LEFT, CellAction.RIGHT -> {
            val index = pos.index + if (what == CellAction.LEFT) -1 else 1
            val within = if (pos.zone == Zone.DIAL) index in 0 until ButtonLayout.DIAL_PLACES && index / 3 == pos.index / 3
                         else index in layout.rows(pos.zone)[pos.row].indices
            pos.copy(index = index).takeIf { within }
        }
        CellAction.UP -> neighbour(pos, -1)
        CellAction.DOWN -> neighbour(pos, 1)
        else -> null
    }

    override fun cellActions(key: Int): List<CellAction> {
        val pos = layout.posOf(key) ?: return emptyList()
        return CellAction.values().filter {
            when (it) {
                CellAction.SWAP -> true
                CellAction.REMOVE -> layout.remove(pos) !== layout
                else -> target(pos, it) != null
            }
        }
    }

    override fun perform(key: Int, what: CellAction) {
        if (mode != Mode.EDITING || drag != null) return
        val view = board ?: return
        when (what) {
            CellAction.SWAP -> openSwap(key)
            CellAction.REMOVE -> removed(key)
            else -> {
                val pos = layout.posOf(key) ?: return
                val to = target(pos, what) ?: return
                val next = layout.move(pos, to).layout
                if (next === layout) return
                // Its Undo goes back to before this move too, which it does not say
                message?.dismiss()
                commit(next)
                view.cells[key]?.contentDescription = cellDescription(key)
                view.announceForAccessibility("Moved, ${placeName(layout.posOf(key)!!)}")
            }
        }
    }
}
