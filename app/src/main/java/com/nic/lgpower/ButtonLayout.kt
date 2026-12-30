package com.nic.lgpower

import java.util.concurrent.atomic.AtomicInteger

/** The three places buttons live: rows above the dial, the six places round it, rows below. */
enum class Zone { TOP, DIAL, BOTTOM }

/** One button's place. In [Zone.DIAL] the row is 0 and the index is one of the six places. */
data class ButtonPos(val zone: Zone, val row: Int, val index: Int)

/**
 * A number for each button for as long as the app runs, shaped like the layout, so a view can
 * follow its button through changes, also between two that look the same. An empty place has 0.
 */
data class ButtonKeys(val top: List<List<Int>>, val dial: List<Int>, val bottom: List<List<Int>>) {
    companion object {
        private val last = AtomicInteger()
        fun next() = last.incrementAndGet()

        fun fresh(top: List<List<String>>, dial: List<String>, bottom: List<List<String>>) = ButtonKeys(
            top.map { row -> row.map { next() } },
            dial.map { if (it.isEmpty()) 0 else next() },
            bottom.map { row -> row.map { next() } })
    }
}

/** Where [ButtonLayout.move] put the button; [to] is where it was when nothing moved. */
data class Moved(val layout: ButtonLayout, val to: ButtonPos)

/**
 * What is on the full remote, as action ids (see [ButtonActions]). Every operation returns a new
 * layout, or this one unchanged when it is not allowed or changes nothing: a row holds
 * [MAX_PER_ROW], a zone has [MAX_ROWS] rows at most and one at least, and Power can move and be
 * there twice but never be gone.
 *
 * [dial] is read left to right, above the dial and then below it; "" is an empty place.
 * [names] holds the titles of apps and inputs, so they can be drawn without asking the TV.
 * Two layouts are equal when they show the same remote, whatever their [keys].
 */
data class ButtonLayout(
    val top: List<List<String>>,
    val dial: List<String>,
    val bottom: List<List<String>>,
    val names: Map<String, String> = emptyMap(),
    val keys: ButtonKeys = ButtonKeys.fresh(top, dial, bottom)
) {
    val ids: List<String> get() = top.flatten() + dial.filter { it.isNotEmpty() } + bottom.flatten()

    fun rows(zone: Zone): List<List<String>> = when (zone) {
        Zone.TOP -> top
        Zone.BOTTOM -> bottom
        Zone.DIAL -> listOf(dial)
    }

    fun at(pos: ButtonPos): String? = rows(pos.zone).getOrNull(pos.row)?.getOrNull(pos.index)?.takeIf { it.isNotEmpty() }

    fun keyAt(pos: ButtonPos): Int? = if (at(pos) == null) null else cells(pos.zone)[pos.row][pos.index].key

    /** Every button's place, in reading order. */
    fun positions(): List<ButtonPos> = Zone.values().flatMap { zone ->
        rows(zone).flatMapIndexed { r, row ->
            row.indices.filter { row[it].isNotEmpty() }.map { ButtonPos(zone, r, it) }
        }
    }

    fun posOf(key: Int): ButtonPos? = positions().firstOrNull { keyAt(it) == key }

    /** Puts [id] where the button at [pos] is, or into the empty dial place there. */
    fun replace(pos: ButtonPos, id: String, name: String? = null): ButtonLayout {
        val emptyPlace = pos.zone == Zone.DIAL && pos.row == 0 && dial.getOrNull(pos.index) == ""
        if (id.isEmpty() || (at(pos) == null && !emptyPlace)) return this
        // The button stays the same one, so its view stays where it is and only what it shows changes
        val key = keyAt(pos) ?: ButtonKeys.next()
        return set(pos, Cell(id, key)).named(id, name).keepingPower(this).unlessSame(this)
    }

    /**
     * A new button before [index] in a row, where [row] one past the last starts a new row. In the
     * dial it only goes into an empty place.
     */
    fun add(zone: Zone, row: Int, index: Int, id: String, name: String? = null): ButtonLayout {
        if (id.isEmpty()) return this
        val cell = Cell(id, ButtonKeys.next())
        val added = if (zone == Zone.DIAL) {
            if (row != 0 || dial.getOrNull(index) != "") return this
            set(ButtonPos(zone, 0, index), cell)
        } else insert(zone, row, index, cell) ?: return this
        return added.named(id, name)
    }

    fun remove(pos: ButtonPos): ButtonLayout {
        if (at(pos) == null) return this
        val removed = if (pos.zone == Zone.DIAL) set(pos, EMPTY) else delete(pos).dropIfEmpty(pos.zone, pos.row)
        return removed.keepingPower(this)
    }

    /**
     * Takes the button at [from] to [to]. In a row the others make room and [to] is where it ends
     * up. A dial place and a full row cannot make room, so the button there changes places with it.
     */
    fun move(from: ButtonPos, to: ButtonPos, keepRows: Boolean = false): Moved {
        val stay = Moved(this, from)
        if (at(from) == null) return stay
        val cell = cells(from.zone)[from.row][from.index]

        // While a button is in the air its row stays, empty or not, so nothing closes up under the finger
        fun ButtonLayout.tidied() = if (keepRows || from.zone == Zone.DIAL) this else dropIfEmpty(from.zone, from.row)
        fun gone() = if (from.zone == Zone.DIAL) set(from, EMPTY) else delete(from).tidied()
        fun traded(with: ButtonPos) = swap(from, with).let { if (it === this) stay else Moved(it, with) }
        fun landed(layout: ButtonLayout) =
            layout.unlessSame(this).let { if (it === this) stay else Moved(it, it.posOf(cell.key)!!) }

        if (to.zone == Zone.DIAL) {
            if (to.row != 0 || to.index !in 0 until DIAL_PLACES) return stay
            return if (at(to) != null) traded(to) else landed(gone().set(to, cell))
        }
        val sameRow = from.zone == to.zone && from.row == to.row
        val target = rows(to.zone).getOrNull(to.row)
        if (sameRow) return landed(delete(from).insert(to.zone, to.row, to.index, cell) ?: this)
        if (target != null && target.size >= MAX_PER_ROW)
            return traded(to.copy(index = to.index.coerceIn(0, target.size - 1)))
        // The source row is dropped only afterwards, or [to] would point somewhere else
        val without = if (from.zone == Zone.DIAL) set(from, EMPTY) else delete(from)
        val moved = without.insert(to.zone, to.row, to.index, cell) ?: return stay
        return landed(moved.tidied())
    }

    fun swap(a: ButtonPos, b: ButtonPos): ButtonLayout {
        if (a == b || at(a) == null || at(b) == null) return this
        val first = cells(a.zone)[a.row][a.index]
        val second = cells(b.zone)[b.row][b.index]
        return set(a, second).set(b, first)
    }

    /** The default layout, where each button that is already there keeps its key. */
    fun reset(): ButtonLayout {
        if (top == DEFAULT.top && dial == DEFAULT.dial && bottom == DEFAULT.bottom) return this
        val spare = positions().toMutableList()
        fun key(pos: ButtonPos, id: String): Int {
            // The one already in that place first, so two of a kind do not cross over
            val from = pos.takeIf { it in spare && at(it) == id } ?: spare.firstOrNull { at(it) == id }
            if (from == null) return ButtonKeys.next()
            spare.remove(from)
            return keyAt(from)!!
        }
        fun rows(zone: Zone) = DEFAULT.rows(zone).mapIndexed { r, row ->
            row.mapIndexed { i, id -> key(ButtonPos(zone, r, i), id) }
        }
        return DEFAULT.copy(keys = ButtonKeys(rows(Zone.TOP), rows(Zone.DIAL)[0], rows(Zone.BOTTOM)))
    }

    /** An id with its key; the operations move these, so the two cannot drift apart. */
    private data class Cell(val id: String, val key: Int)

    private fun cells(zone: Zone): List<List<Cell>> {
        val numbers = when (zone) {
            Zone.TOP -> keys.top
            Zone.BOTTOM -> keys.bottom
            Zone.DIAL -> listOf(keys.dial)
        }
        return rows(zone).mapIndexed { r, row -> row.mapIndexed { i, id -> Cell(id, numbers[r][i]) } }
    }

    private fun withCells(zone: Zone, cells: List<List<Cell>>): ButtonLayout {
        val ids = cells.map { row -> row.map { it.id } }
        val numbers = cells.map { row -> row.map { it.key } }
        return when (zone) {
            Zone.TOP -> copy(top = ids, keys = keys.copy(top = numbers))
            Zone.BOTTOM -> copy(bottom = ids, keys = keys.copy(bottom = numbers))
            Zone.DIAL -> copy(dial = ids[0], keys = keys.copy(dial = numbers[0]))
        }
    }

    private fun set(pos: ButtonPos, cell: Cell) = withCells(pos.zone, cells(pos.zone).mapIndexed { r, row ->
        if (r != pos.row) row else row.mapIndexed { i, old -> if (i == pos.index) cell else old }
    })

    private fun delete(pos: ButtonPos) = withCells(pos.zone, cells(pos.zone).mapIndexed { r, row ->
        if (r != pos.row) row else row.filterIndexed { i, _ -> i != pos.index }
    })

    private fun insert(zone: Zone, row: Int, index: Int, cell: Cell): ButtonLayout? {
        val rows = cells(zone)
        // An emptied zone keeps one bare row, which is the one to fill
        val bare = rows.size == 1 && rows[0].isEmpty()
        val into = if (bare && row == 1) 0 else row
        if (into !in 0..rows.size || (into == rows.size && rows.size >= MAX_ROWS)) return null
        val target = rows.getOrElse(into) { emptyList() }
        if (target.size >= MAX_PER_ROW) return null
        val grown = target.toMutableList().also { it.add(index.coerceIn(0, target.size), cell) }
        return withCells(zone, if (into == rows.size) rows + listOf(grown) else rows.mapIndexed { r, old -> if (r == into) grown else old })
    }

    private fun dropIfEmpty(zone: Zone, row: Int): ButtonLayout {
        val rows = cells(zone)
        return if (rows.size > 1 && rows[row].isEmpty()) withCells(zone, rows.filterIndexed { r, _ -> r != row }) else this
    }

    private fun named(id: String, name: String?) =
        if (name == null || names[id] == name) this else copy(names = names + (id to name))

    private fun keepingPower(before: ButtonLayout) = if (ButtonActions.POWER in ids) this else before

    private fun unlessSame(before: ButtonLayout) = if (this == before && keys == before.keys) before else this

    override fun equals(other: Any?) = other is ButtonLayout &&
        top == other.top && dial == other.dial && bottom == other.bottom && names == other.names

    override fun hashCode() = listOf(top, dial, bottom, names).hashCode()

    companion object {
        const val MAX_PER_ROW = 6
        const val MAX_ROWS = 2
        const val DIAL_PLACES = 6
        private val EMPTY = Cell("", 0)

        /** The full remote as it has always been. */
        val DEFAULT = ButtonLayout(
            top = listOf(listOf("power", "touchpad", "keyboard", "play_pause")),
            dial = listOf("home", "mute", "input", "back", "media", "menu"),
            bottom = listOf(listOf("screen_off", "picture", "numpad", "colors", "sound"))
        )
    }
}
