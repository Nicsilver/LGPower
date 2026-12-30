package com.nic.lgpower

import kotlin.math.max
import kotlin.math.min

// Where the full remote's buttons rest, worked out without any views. It repeats what Android's
// LinearLayouts do with activity_main, down to their whole-pixel rounding, so the editor can draw
// over the remote and move buttons to places that are exactly where the real remote will put them.
// BoardSlotsTest holds the two together on a device.

/** A top or bottom button and a dial button, in dp, as the default remote has them. */
const val TOP_BUTTON = 68f
const val BOTTOM_BUTTON = 56f
const val DIAL_BUTTON = 52f
const val ROW_GAP = 10f
const val NAME_SP = 11f

/** How big the name under a button comes out, in px. */
fun interface NameMeasure {
    fun size(text: String, sp: Float, maxWidth: Int): Pair<Int, Int>
}

/** What a button is called under itself: [text] in full, [short] where that does not fit. */
data class ButtonName(val text: String, val short: String = text)

/** A name as it is drawn. An empty [text] keeps its line, so the row stays level. */
data class NameText(val text: String, val sp: Float)

/** [crowdedNames] for one row, where a button may carry no name at all. */
fun fitNames(names: List<ButtonName?>, width: Int, measure: NameMeasure): List<NameText> {
    val pairs = names.map { (it?.text ?: "") to (it?.short ?: "") }
    val fitted = crowdedNames(pairs, width.toFloat()) { text, sp -> measure.size(text, sp, UNBOUNDED).first.toFloat() }
        ?: return names.map { NameText("", NAME_SP) }
    return fitted.names.map { NameText(it, fitted.sp) }
}

private const val UNBOUNDED = Int.MAX_VALUE shr 2

/** How a row is sized. With no [fit] the cells size themselves, as the XML once did. */
data class RowPlan(val button: Float, val fit: RowFit?, val asAlways: Boolean)

/** A top row other than the usual one gets cells of one width, so a long name cannot push buttons about. */
fun topPlan(ids: List<String>, screenDp: Float, marginDp: Float, gapDp: Float): RowPlan {
    if (ids == ButtonLayout.DEFAULT.top[0]) return RowPlan(TOP_BUTTON, null, true)
    val usual = ButtonLayout.DEFAULT.top[0].size
    val fit = rowFit(ids.size, usual, screenDp, marginDp, TOP_BUTTON) ?: RowFit(TOP_BUTTON, gapDp, marginDp)
    return RowPlan(fit.button, fit, false)
}

/** A bottom row's cells share its width; [fit] is set where there are more than usual. */
fun bottomPlan(ids: List<String>, screenDp: Float, marginDp: Float): RowPlan {
    val fit = rowFit(ids.size, ButtonLayout.DEFAULT.bottom[0].size, screenDp, marginDp, BOTTOM_BUTTON)
    return RowPlan(fit?.button ?: BOTTOM_BUTTON, fit, ids == ButtonLayout.DEFAULT.bottom[0])
}

/** What the remote is made of apart from the button layout, in px unless it says dp. */
data class BoardSpec(
    /** The room the remote scrolls in. */
    val width: Int,
    val height: Int,
    val density: Float,
    val screenDp: Float,
    /** The side margin and the top row's gap, also in dp as the row sizes are worked out from those. */
    val margin: Int,
    val marginDp: Float,
    val powerGap: Int,
    val powerGapDp: Float,
    val dpad: Int,
    val pillWidth: Int,
    val pillGap: Int,
    val pillMirror: Int,
    val dialTopGap: Int,
    val dialBottomGap: Int,
    val titleHeight: Int,
    val shortcutsHeight: Int,
    val pillLabelHeight: Int,
    /** Room under the usual bottom padding, for the editor's warning about more rows. */
    val extraBottom: Int = 0
) {
    fun px(dp: Float) = (dp * density + 0.5f).toInt()
}

/**
 * One button's resting place, in the scrolling content's px. [cx], [cy] are the middle of the disc.
 * [key] is 0 for an empty dial place.
 */
data class Spot(
    val pos: ButtonPos,
    val key: Int,
    val cx: Float,
    val cy: Float,
    val disc: Float,
    val name: NameText,
    val nameLeft: Float,
    val nameTop: Float,
    val nameWidth: Int,
    val nameHeight: Float
)

/** One row above or below the dial, also an empty one. [left] and [right] are the outer discs' edges. */
data class RowBox(
    val zone: Zone,
    val row: Int,
    val top: Float,
    val bottom: Float,
    val cy: Float,
    val disc: Float,
    val left: Float,
    val right: Float,
    /** From one disc's middle to the next one's. */
    val pitch: Float,
    val count: Int
)

class Board(
    val spots: List<Spot>,
    val rows: List<RowBox>,
    /** The middle of the dial, and how wide the ring of places around it is allowed to be. */
    val dialCx: Float,
    val dialCy: Float,
    val dialTop: Float,
    val dialBottom: Float,
    val contentHeight: Int,
    /** Where the app shortcuts start; the editor moves them with the dial as rows come and go. */
    val shortcutsTop: Float,
    /** Where the content's own bottom padding starts, which is where the editor's footer lies. */
    val footerTop: Float,
    /** Rows that had to give up their names to fit. */
    val bareZones: Set<Zone>
) {
    fun spot(key: Int) = spots.firstOrNull { it.key == key }
    fun spot(pos: ButtonPos) = spots.firstOrNull { it.pos == pos }
    fun row(zone: Zone, row: Int) = rows.firstOrNull { it.zone == zone && it.row == row }
}

private class Cell(
    val pos: ButtonPos, val width: Int, val button: Int, val name: NameText,
    val nameWidth: Int, val nameHeight: Int, val gapUnder: Int
) {
    val height get() = button + gapUnder + nameHeight
}

/** A row's cells and where the first one starts, from the content's left edge; [space] follows each but the last. */
private class Line(val cells: List<Cell>, val space: Int, val left: Int, val button: Int, val emptyHeight: Int = 0) {
    val height = cells.maxOfOrNull { it.height } ?: emptyHeight
}

/**
 * Every button's resting place for [layout]. [name] gives what goes under a button, or null for one
 * that carries none. With [moreRows] the editor's empty second rows are added.
 */
fun slots(
    layout: ButtonLayout,
    spec: BoardSpec,
    name: (String) -> ButtonName?,
    measure: NameMeasure,
    moreRows: Boolean = false,
    /** A row that keeps its height while empty: where the button in the air came from. */
    holdRow: Pair<Zone, Int>? = null
): Board {
    val named = build(layout, spec, name, measure, moreRows, emptySet(), holdRow)
    // Names give way only where a second row does not fit otherwise, and the editor's empty rows do
    // not count: the remote it goes back to has none
    val tall = Zone.values().filter { it != Zone.DIAL && layout.rows(it).size > 1 }.toSet()
    if (tall.isEmpty()) return named
    val real = if (moreRows || spec.extraBottom > 0)
        build(layout, spec.copy(extraBottom = 0), name, measure, false, emptySet(), holdRow) else named
    return if (real.contentHeight > spec.height) build(layout, spec, name, measure, moreRows, tall, holdRow) else named
}

private fun build(
    layout: ButtonLayout,
    spec: BoardSpec,
    name: (String) -> ButtonName?,
    measure: NameMeasure,
    moreRows: Boolean,
    bare: Set<Zone>,
    holdRow: Pair<Zone, Int>?
): Board {
    val px = spec::px
    val marginDp = spec.marginDp
    val gapDp = spec.powerGapDp
    val inner = spec.width - 2 * spec.margin

    fun lineHeight(text: String, sp: Float, width: Int) = measure.size(text.ifEmpty { " " }, sp, width).second

    fun cell(pos: ButtonPos, width: Int, button: Int, name: NameText, gap: Float, zone: Zone, wrap: Int = width): Cell {
        if (zone in bare) return Cell(pos, width, button, NameText("", name.sp), 0, 0, 0)
        val size = measure.size(name.text.ifEmpty { " " }, name.sp, wrap)
        return Cell(pos, width, button, name, size.first, size.second, px(gap))
    }

    fun topLine(r: Int, ids: List<String>): Line {
        val plan = topPlan(ids, spec.screenDp, marginDp, gapDp)
        val button = px(plan.button)
        val fit = plan.fit
        if (fit == null) {
            // Cells are measured one after another, each with what the ones before it left
            var used = 0
            val cells = ids.mapIndexed { i, id ->
                if (i > 0) used += spec.powerGap
                val text = name(id)?.text ?: ""
                val room = max(0, inner - used)
                val width = min(max(button, measure.size(text, NAME_SP, room).first), room)
                used += width
                cell(ButtonPos(Zone.TOP, r, i), width, button, NameText(text, NAME_SP), 5f, Zone.TOP, wrap = room)
            }
            return Line(cells, spec.powerGap, 0, button)
        }
        val width = px(fit.button + fit.gap)
        val names = fitNames(ids.map(name), width, measure)
        return Line(ids.indices.map { cell(ButtonPos(Zone.TOP, r, it), width, button, names[it], 5f, Zone.TOP) }, 0, 0, button)
    }

    // top_rows wraps its widest row, and a row with negative margins counts for less than its width
    val topLines = layout.top.mapIndexed { r, ids -> topLine(r, ids) }
    fun overhang(ids: List<String>): Int {
        val fit = topPlan(ids, spec.screenDp, marginDp, gapDp).fit ?: return 0
        val by = marginDp - fit.side + fit.gap / 2
        return if (by > 0f) px(by) else 0
    }
    fun width(line: Line) = line.cells.sumOf { it.width } + line.space * max(0, line.cells.size - 1)
    val topWidth = min(inner, max(0, topLines.indices.maxOf { width(topLines[it]) - 2 * overhang(layout.top[it]) }))
    val topLeft = spec.margin + (inner - topWidth) / 2
    val top = topLines.map { Line(it.cells, it.space, topLeft + (topWidth - width(it)) / 2, it.button) }

    val bottom = layout.bottom.mapIndexed { r, ids ->
        val plan = bottomPlan(ids, spec.screenDp, marginDp)
        val button = px(plan.button)
        val by = plan.fit?.let { marginDp - it.side } ?: 0f
        val over = if (by > 0f) px(by) else 0
        val rowWidth = inner + 2 * over
        var weight = max(ids.size, ButtonLayout.DEFAULT.bottom[0].size).toFloat()
        var room = rowWidth
        val widths = ids.map { val share = (room / weight).toInt(); room -= share; weight -= 1f; share }
        val names = if (plan.asAlways) ids.map { NameText(name(it)?.text ?: "", NAME_SP) }
                    else fitNames(ids.map(name), widths.minOrNull() ?: 0, measure)
        val cells = ids.indices.map { cell(ButtonPos(Zone.BOTTOM, r, it), widths[it], button, names[it], 5f, Zone.BOTTOM) }
        Line(cells, 0, spec.margin - over + (rowWidth - widths.sum()) / 2, button)
    }

    val dialButton = px(DIAL_BUTTON)
    // As in the top row, a place in these two rows gets what the ones before it left
    var used = 0
    val places = List(ButtonLayout.DIAL_PLACES) { i ->
        if (i % 3 == 0) used = spec.pillMirror
        val id = layout.dial[i]
        val label = if (id.isEmpty()) null else name(id)
        // A button somebody put here keeps inside its own width, or it would move its neighbours
        val text = if (id == ButtonLayout.DEFAULT.dial[i]) NameText(label?.text ?: "", NAME_SP)
                   else fitNames(listOf(label), dialButton, measure)[0]
        if (i == 1 || i == 2) used += if (i < 3) spec.dialTopGap else 0
        val room = max(0, inner - used)
        val labelWidth = measure.size(text.text.ifEmpty { " " }, text.sp, room).first
        val width = if (i == 4) spec.dialBottomGap else min(max(dialButton, labelWidth), room)
        used += width
        cell(ButtonPos(Zone.DIAL, 0, i), width, dialButton, text, 4f, Zone.DIAL, wrap = if (i == 4) width else room)
    }

    val above = places.subList(0, 3)
    val below = places.subList(3, 6)
    // A row wider than the screen is cut at its end, not centred
    val aboveWidth = min(inner, 2 * spec.pillMirror + above.sumOf { it.width } + 2 * spec.dialTopGap)
    val belowWidth = min(inner, 2 * spec.pillMirror + below.sumOf { it.width })
    val ringWidth = 2 * spec.pillWidth + 2 * spec.pillGap + spec.dpad
    val dialWidth = min(inner, max(ringWidth, max(aboveWidth, belowWidth)))
    val dialLeft = spec.margin + (inner - dialWidth) / 2
    val aboveHeight = above.maxOf { it.height }
    val belowHeight = below.maxOf { it.height }
    val ringHeight = spec.pillLabelHeight + px(6f) + spec.dpad
    val overlap = px(8f)
    val dialHeight = aboveHeight - overlap + ringHeight - overlap + belowHeight

    // ── Down the page: four equal spacers share whatever the screen has left over ──
    fun emptyRowHeight(base: Float) = px(base) + px(5f) + lineHeight(" ", NAME_SP, inner)
    fun withExtra(lines: List<Line>, base: Float) =
        if (moreRows && lines.size == 1) lines + Line(emptyList(), 0, spec.margin, px(base), emptyRowHeight(base))
        else lines
    fun held(lines: List<Line>, zone: Zone, base: Float) = lines.mapIndexed { r, line ->
        if (holdRow == zone to r && line.cells.isEmpty())
            Line(line.cells, line.space, line.left, line.button, emptyRowHeight(base))
        else line
    }
    val topShown = withExtra(held(top, Zone.TOP, TOP_BUTTON), TOP_BUTTON)
    val bottomShown = withExtra(held(bottom, Zone.BOTTOM, BOTTOM_BUTTON), BOTTOM_BUTTON)
    fun heightOf(lines: List<Line>) = lines.sumOf { it.height } + px(ROW_GAP) * (lines.size - 1)

    val padTop = px(16f)
    val padBottom = px(48f) + spec.extraBottom
    val fixed = padTop + spec.titleHeight + spec.shortcutsHeight + heightOf(topShown) + dialHeight +
        heightOf(bottomShown) + padBottom
    var spare = max(0, spec.height - fixed)
    val spacers = IntArray(4) { val share = spare / (4 - it); spare -= share; share }

    val spots = ArrayList<Spot>()
    val rows = ArrayList<RowBox>()

    fun place(cell: Cell, left: Int, y: Int) {
        val id = layout.at(cell.pos)
        spots += Spot(cell.pos, if (id == null) 0 else layout.keyAt(cell.pos)!!,
            left + (cell.width - cell.button) / 2 + cell.button / 2f, y + cell.button / 2f, cell.button.toFloat(),
            cell.name, (left + (cell.width - cell.nameWidth) / 2).toFloat(), (y + cell.button + cell.gapUnder).toFloat(),
            cell.nameWidth, cell.nameHeight.toFloat())
    }

    fun rows(zone: Zone, lines: List<Line>, from: Int): Int {
        var y = from
        lines.forEachIndexed { r, line ->
            if (r > 0) y += px(ROW_GAP)
            var x = line.left
            line.cells.forEach { cell ->
                place(cell, x, y)
                x += cell.width + line.space
            }
            val mine = spots.takeLast(line.cells.size)
            val pitch = when {
                mine.size > 1 -> (mine.last().cx - mine.first().cx) / (mine.size - 1)
                line.cells.isEmpty() -> (line.button + spec.powerGap).toFloat()
                else -> line.cells[0].width.toFloat() + line.space
            }
            rows += RowBox(zone, r, y.toFloat(), (y + line.height).toFloat(), y + line.button / 2f, line.button.toFloat(),
                mine.firstOrNull()?.let { it.cx - it.disc / 2 } ?: (spec.width / 2f),
                mine.lastOrNull()?.let { it.cx + it.disc / 2 } ?: (spec.width / 2f), pitch, mine.size)
            y += line.height
        }
        return y
    }

    var y = padTop + spec.titleHeight + spacers[0] + spec.shortcutsHeight + spacers[1]
    y = rows(Zone.TOP, topShown, y) + spacers[2]

    val dialTop = y
    val aboveLeft = dialLeft + (dialWidth - aboveWidth) / 2 + spec.pillMirror
    var x = aboveLeft
    above.forEach { place(it, x, y); x += it.width + spec.dialTopGap }
    val ringTop = y + aboveHeight - overlap
    val ringLeft = dialLeft + (dialWidth - ringWidth) / 2
    val ringY = ringTop + (ringHeight - spec.dpad) / 2
    val belowTop = ringTop + ringHeight - overlap
    x = dialLeft + (dialWidth - belowWidth) / 2 + spec.pillMirror
    below.forEach { place(it, x, belowTop); x += it.width }
    y = dialTop + dialHeight + spacers[3]

    y = rows(Zone.BOTTOM, bottomShown, y)

    return Board(spots, rows, ringLeft + ringWidth / 2f, ringY + spec.dpad / 2f, dialTop.toFloat(),
        (dialTop + dialHeight).toFloat(), fixed + spacers.sum(),
        (padTop + spec.titleHeight + spacers[0]).toFloat(), y.toFloat(), bare)
}
