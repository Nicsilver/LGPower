package com.nic.lgpower

import kotlin.math.abs
import kotlin.math.hypot

/** Where a dragged button would go if it were let go of now. */
sealed interface Hover {
    /** Nowhere new: it goes back where it came from. */
    object Home : Hover
    /** Into a row, which makes room: it ends up at [index] there. */
    data class Insert(val zone: Zone, val row: Int, val index: Int) : Hover
    /** An empty place round the dial. */
    data class Place(val place: Int) : Hover
    /** Changing places with the button at [pos], which is in a full row or round the dial. */
    data class Trade(val pos: ButtonPos) : Hover
}

private const val ROW_WAIT_MS = 80L
private const val OUT_WAIT_MS = 150L
private const val TOO_FAST_DP = 1000f
private const val TRADE_FAST_DP = 250f

/**
 * Decides where the dragged button belongs. It looks at the middle of the button, not the finger,
 * and compares it with resting places from [slots] only, never with where a button is drawn while
 * it slides. Every line has a second one a way off, so a finger on a border cannot flicker.
 */
class DragTargets(
    private val layout: ButtonLayout,
    private val from: ButtonPos,
    private val density: Float,
    /** The resting places as they are now, where those are known. */
    home: Board? = null,
    /** The resting places for an arrangement; asked for when a target changes, not on every move. */
    private val places: (ButtonLayout) -> Board
) {
    var hover: Hover = Hover.Home
        private set

    private var candidate: Hover = Hover.Home
    private var since = 0L
    private val boards = HashMap<Hover, Board>().also { if (home != null) it[Hover.Home] = home }

    private fun dp(value: Float) = value * density

    /** The layout as it would be with the button let go of here, its old row not yet closed. */
    fun layoutFor(hover: Hover): ButtonLayout = when (hover) {
        Hover.Home, is Hover.Trade -> layout
        is Hover.Insert -> layout.move(from, ButtonPos(hover.zone, hover.row, hover.index), keepRows = true).layout
        is Hover.Place -> layout.move(from, ButtonPos(Zone.DIAL, 0, hover.place), keepRows = true).layout
    }

    fun boardFor(hover: Hover): Board = boards.getOrPut(hover) { places(layoutFor(hover)) }

    /** True once [hover] has changed. [speed] is in dp a second, [now] in ms. */
    fun update(x: Float, y: Float, speed: Float, now: Long): Boolean {
        // A button passing through opens nothing on the way
        if (speed > TOO_FAST_DP) {
            since = now
            return false
        }
        var found = find(x, y)
        // The way to a row goes over the dial's buttons, which must not light up one after the other
        if (found is Hover.Trade && speed > TRADE_FAST_DP) {
            if (hover !is Hover.Trade) {
                candidate = hover
                since = now
                return false
            }
            found = Hover.Home
        }
        if (found != candidate) {
            if (!sameRow(found, candidate)) since = now
            candidate = found
        }
        if (found == hover) return false
        val wait = when {
            sameRow(found, hover) -> 0L
            found == Hover.Home -> OUT_WAIT_MS
            else -> ROW_WAIT_MS
        }
        if (now - since < wait) return false
        hover = found
        return true
    }

    /** The last word, with no waiting and no matter how fast. */
    fun release(x: Float, y: Float): Hover {
        hover = find(x, y)
        return hover
    }

    // Sliding along the row the gap is already in takes no waiting
    private fun sameRow(a: Hover, b: Hover): Boolean {
        fun row(h: Hover) = when (h) {
            is Hover.Insert -> h.zone to h.row
            Hover.Home -> if (from.zone == Zone.DIAL) null else from.zone to from.row
            else -> null
        }
        return row(a) != null && row(a) == row(b)
    }

    private fun find(x: Float, y: Float): Hover {
        val now = boardFor(hover)
        return dial(x, y, now) ?: row(x, y, now) ?: Hover.Home
    }

    private fun dial(x: Float, y: Float, board: Board): Hover? {
        for (place in 0 until ButtonLayout.DIAL_PLACES) {
            val spot = board.spot(ButtonPos(Zone.DIAL, 0, place)) ?: continue
            val distance = hypot(x - spot.cx, y - spot.cy)
            val pos = ButtonPos(Zone.DIAL, 0, place)
            val taken = pos != from && layout.at(pos) != null
            if (taken) {
                val reach = spot.disc / 2 + dp(if (hover == Hover.Trade(pos)) 16f else 6f)
                if (distance < reach) return Hover.Trade(pos)
            } else {
                val here = hover == Hover.Place(place)
                if (distance < dp(if (here) 44f else 34f)) return if (pos == from) Hover.Home else Hover.Place(place)
            }
        }
        return null
    }

    private fun row(x: Float, y: Float, board: Board): Hover? {
        val row = rowAt(y, board) ?: return null
        // The row the button came from is not full while it is in the air
        val own = from.zone == row.zone && from.row == row.row
        val others = (layout.rows(row.zone).getOrNull(row.row)?.size ?: 0) - if (own) 1 else 0
        if (others >= ButtonLayout.MAX_PER_ROW) return trade(x, y, row, board)

        val open = Hover.Insert(row.zone, row.row, 0)
        val spots = boardFor(if (own && from.index == 0) Hover.Home else open).spots
            .filter { it.pos.zone == row.zone && it.pos.row == row.row }.sortedBy { it.cx }
        if (spots.isEmpty()) return if (own) Hover.Home else open
        val current = hover
        var gap = when {
            current is Hover.Insert && current.zone == row.zone && current.row == row.row -> current.index
            own -> from.index
            // Coming in from outside, the place nearest to the button
            else -> spots.indices.minByOrNull { abs(spots[it].cx - x) }!!
        }.coerceIn(0, spots.lastIndex)
        while (gap < spots.lastIndex && x > spots[gap].cx + 0.6f * (spots[gap + 1].cx - spots[gap].cx)) gap++
        while (gap > 0 && x < spots[gap].cx - 0.6f * (spots[gap].cx - spots[gap - 1].cx)) gap--
        return if (own && gap == from.index) Hover.Home else Hover.Insert(row.zone, row.row, gap)
    }

    private fun trade(x: Float, y: Float, row: RowBox, board: Board): Hover {
        val spot = board.spots.filter { it.pos.zone == row.zone && it.pos.row == row.row }
            .minByOrNull { hypot(x - it.cx, y - it.cy) } ?: return Hover.Home
        val pos = spot.pos
        val reach = spot.disc / 2 + dp(if (hover == Hover.Trade(pos)) 16f else 6f)
        return if (hypot(x - spot.cx, y - spot.cy) < reach) Hover.Trade(pos) else Hover.Home
    }

    /** The row whose height takes in [y]. Leaving the row the gap is in takes going well past the middle. */
    private fun rowAt(y: Float, board: Board): RowBox? {
        fun above(row: RowBox) = row.cy - row.disc / 2 - dp(20f)
        fun below(row: RowBox) = row.cy + row.disc / 2 + dp(32f)
        val current = hover.let { h ->
            when {
                h is Hover.Insert -> board.row(h.zone, h.row)
                h == Hover.Home && from.zone != Zone.DIAL -> board.row(from.zone, from.row)
                else -> null
            }
        }
        val inside = board.rows.filter { y >= above(it) && y <= below(it) }.minByOrNull { abs(y - it.cy) }
        if (current == null || inside == null || inside === current || inside.zone != current.zone) {
            return inside ?: current?.takeIf { y >= above(it) - dp(8f) && y <= below(it) + dp(8f) }
        }
        val middle = (current.cy + inside.cy) / 2
        val past = if (inside.cy > current.cy) y > middle + dp(12f) else y < middle - dp(12f)
        return if (past) inside else current
    }
}
