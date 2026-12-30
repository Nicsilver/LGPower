package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private const val VEIL = 0.58f
private const val WIGGLE_DEGREES = 2.0f
private const val WIGGLE_IDLE_MS = 30_000L
private const val SLID_STILL_MS = 250L
private const val FAR_DP = 250f
private const val SHRINK_WAIT_MS = 400L
private const val PLUS_GAP_DP = 10f
private const val FLIGHT_MS = 450L

/** What a screen reader can do with a button on the board. */
enum class CellAction(val label: String) {
    LEFT("Move left"), RIGHT("Move right"), UP("Move to the row above"), DOWN("Move to the row below"),
    REMOVE("Remove"), SWAP("Swap")
}

/** What the board needs from whoever is changing the remote. */
interface BoardHost {
    fun action(id: String): RemoteAction
    fun face(cell: BoardCell, action: RemoteAction): RemoteButtons.Face
    /** What goes under [action], null for nothing. */
    fun cellActions(key: Int): List<CellAction>
    fun cellDescription(key: Int): String
    fun perform(key: Int, what: CellAction)
    fun touch(event: MotionEvent): Boolean
}

/** How a new arrangement comes about. */
class BoardChange(
    val animate: Boolean = true,
    /** New buttons grow from this, each after its own delay. */
    val popFrom: Float = 0f,
    val popDelay: (key: Int) -> Long = { 60L },
    /** Buttons that stay start moving after this. */
    val moveDelay: Long = 0,
    val moveSpring: BoardMotion.Spring = BoardMotion.SETTLE
) {
    companion object {
        val NOW = BoardChange(animate = false)
    }
}

/**
 * One flat layer over the full remote, inside its scroll, that draws every button and all their
 * movement: in the editor, and for a change made once it has closed. The real remote stays
 * underneath and is rebuilt while this covers it.
 */
@SuppressLint("ViewConstructor")
class BoardView(context: Context, val theme: ThemeConfig, private val host: BoardHost, private val label: TextView) :
    FreeLayer(context) {

    private val sizes = CellSizes(this)
    private val veil = object : View(context) {
        override fun hasOverlappingRendering() = false
    }
    val cells = LinkedHashMap<Int, BoardCell>()
    private val leaving = ArrayList<BoardCell>()
    private val pluses = LinkedHashMap<Pair<Zone, Int>, DashRing>()
    private val holes = LinkedHashMap<Int, DashRing>()
    private val moves = HashMap<View, Pair<Sprung<View>, Sprung<View>>>()
    private val moved = HashMap<Int, Long>()
    private var numbers = 0

    var board: Board? = null
        private set
    private var layout = ButtonLayout.DEFAULT
    /** Badges, pluses, empty places and the dimming: what makes it an editor. */
    var editing = false
        private set
    /** A button the finger has; the board leaves it where it is. */
    var held = 0
    private var pageHeight = 0

    private val plusColor = ColorUtil.withAlpha(theme.primaryText, 0xAA)

    init {
        veil.setBackgroundColor(theme.windowBg)
        veil.alpha = 0f
        put(veil, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        isFocusable = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) measuredHeight else pageHeight
        setMeasuredDimension(measuredWidth, height)
        veil.measure(MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        veil.layout(0, 0, r - l, b - t)
    }

    // ── Arranging ──────────────────────────────────────────────────────────────

    fun show(board: Board, layout: ButtonLayout, how: BoardChange) {
        val before = this.board
        this.board = board
        this.layout = layout
        val animate = how.animate
        // Shorter only once everything has come up, or the scroll would jump to its new end at once
        if (held == 0) if (animate && board.contentHeight < pageHeight) postScaled(SHRINK_WAIT_MS) { fitHeight() } else fitHeight()
        val wanted = board.spots.filter { it.key != 0 }.associateBy { it.key }

        cells.keys.filter { it !in wanted && it != held }.toList().forEach { key -> leave(cells.remove(key)!!, animate) }

        wanted.forEach { (key, spot) ->
            val id = layout.at(spot.pos) ?: return@forEach
            val born = key !in cells
            val cell = cells[key] ?: create(key, id)
            if (cell.actionId != id) {
                val face = host.face(cell, host.action(id))
                if (animate) cell.swapTo(id, face) else cell.wear(id, face)
            }
            if (key == held) return@forEach
            arrange(cell, spot, born, how)
            cell.contentDescription = host.cellDescription(key)
            val badged = editing && !(id == ButtonActions.POWER && layout.ids.count { it == ButtonActions.POWER } == 1)
            if (born) {
                cell.outlineTo(if (editing) 1f else 0f)
                cell.badged.set(0f)
                if (animate) {
                    cell.popped.set(how.popFrom)
                    cell.alpha = 0f
                    val delay = how.popDelay(key)
                    val born_ = cell
                    postScaled(delay) {
                        // Taken away again before it was seen
                        if (cells[key] !== born_) return@postScaled
                        born_.popped.to(1f, BoardMotion.POP)
                        born_.fadeTo(1f)
                        if (badged && editing) born_.badged.to(1f, BoardMotion.POP)
                    }
                } else {
                    cell.badged.set(if (badged) 1f else 0f)
                }
            } else if (editing) {
                if (animate) cell.badged.to(if (badged) 1f else 0f, BoardMotion.POP) else cell.badged.set(if (badged) 1f else 0f)
            }
        }
        if (before != null && !animate) moved.clear()
        // A screen reader goes by the order views were added in; this is the order they are read in
        var previous: BoardCell? = null
        board.spots.mapNotNull { cells[it.key] }.forEach { cell ->
            previous?.let { cell.accessibilityTraversalAfter = it.id }
            previous = cell
        }
        showPluses(animate)
        showHoles(animate)
    }

    // Dressed before it is added: a view added to it afterwards asks the whole window for a layout
    private fun create(key: Int, id: String) = BoardCell(context, key, sizes, theme, label).also {
        it.number = ++numbers
        it.id = View.generateViewId()
        it.wear(id, host.face(it, host.action(id)))
        cells[key] = it
        put(it, sizes.width, sizes.height)
        it.accessibilityDelegate = reader(key)
    }

    // ── Made ahead ─────────────────────────────────────────────────────────────

    /** Made and in its place, but not in use: not seen, not touched, not in the way of the focus. */
    var asleep = false
        private set

    /** To be called before it is added; until it wakes it is as high as the remote under it. */
    fun sleep(height: Int) {
        asleep = true
        pageHeight = height
        // Not hidden: a view that is only see-through has its drawing ready for when it is wanted
        alpha = 0f
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /**
     * One frame with the least there is of every button, so that their pictures are with the graphics
     * chip before they are wanted.
     */
    fun drawUnseen() {
        forceHasOverlappingRendering(false)
        alpha = 1 / 255f
        postOnAnimation { postOnAnimation { if (asleep) alpha = 0f } }
    }

    fun wakeUp() {
        asleep = false
        alpha = 1f
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        fitHeight()
    }

    /** One button ahead of the first [show], which finds it there. */
    fun make(spot: Spot, id: String) = arrange(create(spot.key, id), spot, true, BoardChange.NOW)

    override fun dispatchTouchEvent(event: MotionEvent) = !asleep && super.dispatchTouchEvent(event)

    // The footer and the shortcuts row are there, unseen, also while this is not an editor
    override fun onInterceptTouchEvent(event: MotionEvent) = !editing

    private fun fitHeight() {
        val height = board?.contentHeight ?: return
        if (held != 0 || asleep || pageHeight == height) return
        pageHeight = height
        requestLayout()
    }

    private fun arrange(cell: BoardCell, spot: Spot, born: Boolean, how: BoardChange) {
        val x = spot.cx - sizes.width / 2f
        val y = spot.cy - sizes.anchor
        cell.nameAt(spot.name, spot.nameWidth, spot.nameLeft - spot.cx, spot.nameTop - spot.cy - spot.disc / 2)
        if (born || !how.animate) {
            // Without travel a button that has moved fades in at its new place instead
            cell.x.set(x)
            cell.y.set(y)
            cell.size.set(spot.disc)
            return
        }
        val dx = x - cell.x.goal
        val dy = y - cell.y.goal
        if (abs(dx) < 0.5f && abs(dy) < 0.5f) {
            cell.size.to(spot.disc, BoardMotion.SETTLE)
            return
        }
        // Too far off for a finger aimed at what was here before
        if (hypot(dx, dy) > dpPx(8f)) moved[cell.key] = SystemClock.uptimeMillis()
        if (!BoardMotion.moves()) {
            cell.x.set(x)
            cell.y.set(y)
            cell.size.set(spot.disc)
            cell.alpha = 0f
            cell.fadeTo(1f)
            return
        }
        val spring = if (hypot(dx, dy) > dpPx(FAR_DP)) BoardMotion.PAGE else how.moveSpring
        val places = board
        val go = Runnable {
            // Picked up, removed or sent elsewhere while it waited
            if (cell.key == held || cells[cell.key] !== cell || this.board !== places) return@Runnable
            cell.x.to(x, spring)
            cell.y.to(y, spring)
            cell.size.to(spot.disc, BoardMotion.SETTLE)
        }
        if (how.moveDelay > 0) postScaled(how.moveDelay, go) else go.run()
    }

    private fun leave(cell: BoardCell, animate: Boolean) {
        cell.accessibilityDelegate = null
        if (!animate) {
            take(cell)
            return
        }
        leaving += cell
        cell.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        cell.popped.to(0.3f, BoardMotion.SETTLE)
        cell.badged.to(0f, BoardMotion.SETTLE)
        cell.fadeTo(0f, then = {
            leaving -= cell
            post { take(cell) }
        })
    }

    private fun showPluses(animate: Boolean) {
        val board = board ?: return
        val wanted = if (!editing) emptyList() else board.rows.filter { it.count < ButtonLayout.MAX_PER_ROW }
        val keys = wanted.map { it.zone to it.row }.toSet()
        pluses.keys.filter { it !in keys }.toList().forEach { drop(pluses.remove(it)!!, animate) }
        wanted.forEach { row ->
            val key = row.zone to row.row
            val width = board.width()
            // Beside the row, in whatever margin it leaves; the row never moves for it
            val free = width - row.right
            val diameter = if (row.count == 0) dpPx(40f).toFloat()
                           else (free - dpPx(3f)).coerceIn(dpPx(16f).toFloat(), dpPx(40f).toFloat())
            val x = if (row.count == 0) width / 2f
                    else row.right + min((free - diameter) / 2, dpPx(PLUS_GAP_DP).toFloat()) + diameter / 2
            val height = max(dpPx(48f).toFloat(), row.bottom - row.top)
            ring(pluses, key, true, x, row.cy, dpPx(40f), height.toInt(), diameter, animate) {
                val where = if (row.zone == Zone.TOP) "top" else "bottom"
                val which = if (board.rows.count { it.zone == row.zone } > 1) " ${row.row + 1}" else ""
                it.contentDescription = "Add a button to $where row$which"
                it.setOnClickListener { _ -> addAt?.invoke(ButtonPos(row.zone, row.row, row.count)) }
            }
        }
    }

    private fun showHoles(animate: Boolean) {
        val board = board ?: return
        val wanted = if (!editing) emptyList() else board.spots.filter { it.key == 0 }
        val keys = wanted.map { it.pos.index }.toSet()
        holes.keys.filter { it !in keys }.toList().forEach { drop(holes.remove(it)!!, animate) }
        wanted.forEach { spot ->
            ring(holes, spot.pos.index, true, spot.cx, spot.cy, dpPx(DIAL_BUTTON), dpPx(DIAL_BUTTON), spot.disc, animate) {
                it.contentDescription = "Add a button beside the dial"
                it.setOnClickListener { _ -> addAt?.invoke(spot.pos) }
            }
        }
    }

    /** A screen reader's tap on a plus; fingers go through [BoardHost.touch]. */
    var addAt: ((ButtonPos) -> Unit)? = null

    private fun Board.width() = this@BoardView.width.takeIf { it > 0 } ?: (parent as? View)?.width ?: 0

    private fun <K> ring(
        all: MutableMap<K, DashRing>, key: K, plus: Boolean, x: Float, y: Float, width: Int, height: Int,
        diameter: Float, animate: Boolean, describe: (DashRing) -> Unit
    ) {
        var ring = all[key]
        val born = ring == null
        if (ring == null) {
            ring = DashRing(context, plusColor, plus)
            all[key] = ring
            put(ring, width, height, 1)
        } else if (ring.width != width || ring.height != height) {
            put(ring, width, height, 1)
        }
        describe(ring)
        ring.diameter = diameter
        val springs = moves.getOrPut(ring) {
            Sprung<View>(ring, floatProperty("x", { it.translationX }, { v, s -> v.translationX = s }), 0.5f) to
                Sprung<View>(ring, floatProperty("y", { it.translationY }, { v, s -> v.translationY = s }), 0.5f)
        }
        val left = x - width / 2f
        val top = y - height / 2f
        if (born || !animate || !BoardMotion.moves()) {
            springs.first.set(left)
            springs.second.set(top)
        } else {
            springs.first.to(left, BoardMotion.SETTLE)
            springs.second.to(top, BoardMotion.SETTLE)
        }
        if (born && animate) popIn(ring, 100) else if (born) ring.alpha = 1f
    }

    private fun popIn(view: View, delay: Long) {
        view.alpha = 0f
        if (BoardMotion.moves()) {
            view.scaleX = 0.5f
            view.scaleY = 0.5f
            val grow = Sprung(view, floatProperty<View>("grow", { it.scaleX }, { v, s -> v.scaleX = s; v.scaleY = s }), BoardMotion.SCALE_STEP)
            view.postScaled(delay) { grow.to(1f, BoardMotion.POP) }
        }
        view.fadeTo(1f, delay)
    }

    private fun drop(ring: View, animate: Boolean) {
        moves.remove(ring)
        ring.setOnClickListener(null)
        ring.isClickable = false
        ring.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (!animate) {
            take(ring)
            return
        }
        if (BoardMotion.moves()) ring.animate().scaleX(0f).scaleY(0f)
        ring.fadeTo(0f, then = { post { take(ring) } })
    }

    // ── Becoming an editor and back ────────────────────────────────────────────

    /** Badges in reading order, then the pluses, over a remote that does not move. */
    fun enterEditing(animate: Boolean) {
        editing = true
        if (!animate) veil.alpha = VEIL else veil.fadeTo(VEIL)
        val board = board ?: return
        val together = !BoardMotion.moves()
        val slower = animScale(context)
        board.spots.filter { it.key != 0 }.mapNotNull { cells[it.key] }.forEachIndexed { i, cell ->
            cell.outlineTo(1f)
            val id = cell.actionId
            if (id == ButtonActions.POWER && layout.ids.count { it == ButtonActions.POWER } == 1) return@forEachIndexed
            if (!animate || together) cell.badged.set(1f)
            else postDelayed({
                // A button in the air has put its minus away
                if (editing && cell.key != held) cell.badged.to(1f, BoardMotion.POP)
            }, (min(60L + 10L * i, 180L) * slower).toLong())
            if (animate && together) {
                cell.badge.alpha = 0f
                cell.badge.fadeTo(1f)
            }
        }
        if (!animate) {
            showPluses(false)
            showHoles(false)
        } else postScaled(if (together) 0 else 140) {
            if (editing) {
                showPluses(true)
                showHoles(true)
            }
        }
    }

    /** Everything that made it an editor goes, all at once; the buttons stay where they are. */
    fun leaveEditing() {
        editing = false
        veil.fadeTo(0f)
        cells.values.forEach {
            it.outlineTo(0f)
            if (BoardMotion.moves()) it.badged.to(0f, BoardMotion.SETTLE) else it.badge.fadeTo(0f)
        }
        showPluses(true)
        showHoles(true)
    }

    /** How much of the editor is left while Back is being swiped: 1 is all of it. */
    fun preview(left: Float) {
        veil.alpha = VEIL * left
        cells.values.forEach {
            it.badge.alpha = left
        }
        pluses.values.forEach { it.alpha = left }
        holes.values.forEach { it.alpha = left }
        previewing = 1f - left
        wake()
    }

    fun endPreview() {
        veil.fadeTo(VEIL)
        cells.values.forEach { it.badge.fadeTo(1f) }
        pluses.values.forEach { it.fadeTo(1f) }
        holes.values.forEach { it.fadeTo(1f) }
        previewing = 0f
        wake()
    }

    /** Under the list page the veil goes further. */
    fun dim(covered: Boolean) = veil.fadeTo(if (covered) 0.75f else VEIL)

    /** True while anything on the board is still on its way. */
    val moving get() = leaving.isNotEmpty() || cells.values.any {
        it.x.moving || it.y.moving || it.size.moving || it.popped.moving
    }

    // ── Wiggle ─────────────────────────────────────────────────────────────────

    private var amplitude = 0f
    private var wanted = false
    private var previewing = 0f
    private var clock = 0.0
    private var lastFrame = 0L
    private var skip = false
    private var touched = 0L
    private var running = false

    /** Buttons wiggle while nothing has them; [on] false brings them upright. */
    fun wiggle(on: Boolean) {
        wanted = on
        if (on) touched = SystemClock.uptimeMillis()
        wake()
    }

    /** Somebody touched the screen: the wiggle goes on for another while. */
    fun stirred() {
        touched = SystemClock.uptimeMillis()
        if (wanted) wake()
    }

    private fun wake() {
        if (running || !isAttachedToWindow || !BoardMotion.moves()) return
        running = true
        lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            val scale = animScale(context).takeIf { it > 0f } ?: 1f
            val passed = if (lastFrame == 0L) 0f else (now - lastFrame) / 1_000_000f / scale
            lastFrame = now
            val on = wanted && BoardMotion.moves() && SystemClock.uptimeMillis() - touched < WIGGLE_IDLE_MS
            val target = if (on) 1f - previewing else 0f
            val settled = amplitude == target
            // The wiggle alone needs no more than 60 a second
            skip = settled && !skip && display != null && display.refreshRate >= 90f
            clock += passed
            if (amplitude < target) amplitude = min(target, amplitude + passed / 300f)
            else if (amplitude > target) amplitude = max(target, amplitude - passed / 150f)
            if (!skip) turn()
            if (amplitude == 0f && target == 0f) {
                running = false
                return
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun turn() {
        val lift = dpPx(0.6f)
        for (cell in cells.values) {
            val phase = cell.number * 0.618 % 1.0
            val period = 520 + 120 * (cell.number * 0.755 % 1.0)
            cell.spin.rotation = (amplitude * WIGGLE_DEGREES * sin(2 * PI * (clock / period + phase))).toFloat()
            cell.spin.translationY = (amplitude * lift * sin(2 * PI * (clock / (period * 1.3) + phase))).toFloat()
        }
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wake()
    }

    // ── What is under the finger ───────────────────────────────────────────────

    /** The button whose minus is at ([x], [y]). */
    fun badgeAt(x: Float, y: Float): Int? {
        if (!editing) return null
        val half = dpPx(17f)
        return cells.values.firstOrNull { cell ->
            if (cell.badge.visibility != VISIBLE) return@firstOrNull false
            val corner = cell.discWidth / 2 * 0.72f
            abs(x - (cell.centreX - corner)) <= half && abs(y - (cell.centreY - corner)) <= half
        }?.key
    }

    /** False just after a button has slid: a finger aimed at what was there before must not hit it. */
    fun settledUnder(key: Int) = SystemClock.uptimeMillis() - (moved[key] ?: 0L) > SLID_STILL_MS * max(animScale(context), 1f)

    /** The button at ([x], [y]): its disc and name, and half the gap round them. */
    fun cellAt(x: Float, y: Float): BoardCell? {
        val board = board ?: return null
        val pad = dpPx(6f)
        return board.spots.filter { it.key != 0 }.firstOrNull { spot ->
            abs(x - spot.cx) <= spot.disc / 2 + pad && y >= spot.cy - spot.disc / 2 - pad &&
                y <= max(spot.cy + spot.disc / 2, spot.nameTop + spot.nameHeight) + pad / 2
        }?.let { cells[it.key] }
    }

    fun plusAt(x: Float, y: Float): ButtonPos? {
        val board = board ?: return null
        if (!editing) return null
        pluses.forEach { (key, ring) ->
            if (x >= ring.translationX && x <= ring.translationX + ring.width &&
                y >= ring.translationY && y <= ring.translationY + ring.height
            ) return ButtonPos(key.first, key.second, board.row(key.first, key.second)?.count ?: 0)
        }
        return board.spots.firstOrNull { it.key == 0 && hypot(x - it.cx, y - it.cy) <= it.disc / 2 }?.pos
    }

    fun pressPlus(pos: ButtonPos, down: Boolean) {
        val ring = (if (pos.zone == Zone.DIAL) holes[pos.index] else pluses[pos.zone to pos.row]) ?: return
        if (BoardMotion.moves()) ring.animatePress(down)
    }

    /** Draws the two buttons of a trade above all they pass on their way, [first] on top. */
    fun raise(first: BoardCell, second: BoardCell) {
        first.translationZ = 2f
        second.translationZ = 1f
        // A name would only be dragged across the others
        second.name.alpha = 0f
        second.name.fadeTo(1f, delay = 160)
        postScaled(FLIGHT_MS) {
            first.translationZ = 0f
            second.translationZ = 0f
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = host.touch(event)

    // ── Screen readers ─────────────────────────────────────────────────────────

    private fun reader(key: Int) = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(view: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(view, info)
            info.className = "android.widget.Button"
            if (!editing) return
            host.cellActions(key).forEach {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_IDS[it.ordinal], it.label))
            }
            info.isClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }

        override fun performAccessibilityAction(view: View, action: Int, args: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                host.perform(key, CellAction.SWAP)
                return true
            }
            val index = ACTION_IDS.indexOf(action)
            if (index < 0) return super.performAccessibilityAction(view, action, args)
            host.perform(key, CellAction.values()[index])
            return true
        }
    }

    /** A drag from the side of a row of six would otherwise be taken for Back. */
    fun excludeGestures() {
        if (Build.VERSION.SDK_INT < 29) return
        val board = board ?: return
        val strip = dpPx(40f)
        val rects = board.rows.filter { it.count == ButtonLayout.MAX_PER_ROW }.flatMap {
            listOf(android.graphics.Rect(0, it.top.toInt(), strip, it.bottom.toInt()),
                android.graphics.Rect(width - strip, it.top.toInt(), width, it.bottom.toInt()))
        }
        systemGestureExclusionRects = if (editing) rects else emptyList()
    }

    private companion object {
        val ACTION_IDS = listOf(R.id.cell_left, R.id.cell_right, R.id.cell_up, R.id.cell_down, R.id.cell_remove, R.id.cell_swap)
    }
}
