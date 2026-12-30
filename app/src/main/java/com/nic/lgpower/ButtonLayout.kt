package com.nic.lgpower

/** The three places buttons live: rows above the dial, the six places round it, rows below. */
enum class Zone { TOP, DIAL, BOTTOM }

/** One button's place. In [Zone.DIAL] the row is 0 and the index is one of the six places. */
data class ButtonPos(val zone: Zone, val row: Int, val index: Int)

/**
 * What is on the full remote, as action ids (see [ButtonActions]). Every operation returns a new
 * layout, or this one unchanged when it is not allowed: a row holds [MAX_PER_ROW], Power can move
 * and be there twice but never be gone, and a zone always has at least one row.
 *
 * [dial] is read left to right, above the dial and then below it; "" is an empty place.
 * [names] holds the titles of apps and inputs, so they can be drawn without asking the TV.
 */
data class ButtonLayout(
    val top: List<List<String>>,
    val dial: List<String>,
    val bottom: List<List<String>>,
    val names: Map<String, String> = emptyMap()
) {
    val ids: List<String> get() = top.flatten() + dial.filter { it.isNotEmpty() } + bottom.flatten()

    fun at(pos: ButtonPos): String? = when (pos.zone) {
        Zone.DIAL -> dial.getOrNull(pos.index)?.takeIf { pos.row == 0 && it.isNotEmpty() }
        else -> rows(pos.zone).getOrNull(pos.row)?.getOrNull(pos.index)
    }

    /** Puts [id] where the button at [pos] is, or into the empty dial place there. */
    fun replace(pos: ButtonPos, id: String, name: String? = null): ButtonLayout {
        val emptyPlace = pos.zone == Zone.DIAL && pos.row == 0 && dial.getOrNull(pos.index) == ""
        if (id.isEmpty() || (at(pos) == null && !emptyPlace)) return this
        return set(pos, id).named(id, name).keepingPower(this)
    }

    /**
     * A new button before [index] in a row, where [row] one past the last starts a new row. In the
     * dial it only goes into an empty place.
     */
    fun add(zone: Zone, row: Int, index: Int, id: String, name: String? = null): ButtonLayout {
        if (id.isEmpty()) return this
        val added = if (zone == Zone.DIAL) {
            if (row != 0 || dial.getOrNull(index) != "") return this
            set(ButtonPos(zone, 0, index), id)
        } else insert(zone, row, index, id) ?: return this
        return added.named(id, name)
    }

    fun remove(pos: ButtonPos): ButtonLayout {
        if (at(pos) == null) return this
        val removed = if (pos.zone == Zone.DIAL) set(pos, "") else delete(pos).dropIfEmpty(pos.zone, pos.row)
        return removed.keepingPower(this)
    }

    /**
     * Takes the button at [from] to [to]. In a row the others make room and [to] is where it ends
     * up. A dial place and a full row cannot make room, so the button there changes places with it.
     */
    fun move(from: ButtonPos, to: ButtonPos): ButtonLayout {
        val id = at(from) ?: return this
        if (to.zone == Zone.DIAL) {
            if (to.row != 0 || to.index !in 0 until DIAL_PLACES) return this
            if (at(to) != null) return swap(from, to)
            val gone = if (from.zone == Zone.DIAL) set(from, "") else delete(from).dropIfEmpty(from.zone, from.row)
            return gone.set(to, id)
        }
        val sameRow = from.zone == to.zone && from.row == to.row
        val target = rows(to.zone).getOrNull(to.row)
        if (!sameRow && target != null && target.size >= MAX_PER_ROW)
            return swap(from, to.copy(index = to.index.coerceIn(0, target.size - 1)))
        if (from.zone == Zone.DIAL) return set(from, "").insert(to.zone, to.row, to.index, id) ?: this
        val moved = delete(from).insert(to.zone, to.row, to.index, id) ?: return this
        return if (sameRow) moved else moved.dropIfEmpty(from.zone, from.row)
    }

    fun swap(a: ButtonPos, b: ButtonPos): ButtonLayout {
        val first = at(a) ?: return this
        val second = at(b) ?: return this
        return set(a, second).set(b, first)
    }

    fun reset() = DEFAULT

    private fun rows(zone: Zone) = if (zone == Zone.TOP) top else bottom

    private fun withRows(zone: Zone, rows: List<List<String>>) =
        if (zone == Zone.TOP) copy(top = rows) else copy(bottom = rows)

    private fun set(pos: ButtonPos, id: String): ButtonLayout =
        if (pos.zone == Zone.DIAL) copy(dial = dial.toMutableList().also { it[pos.index] = id })
        else withRows(pos.zone, rows(pos.zone).mapIndexed { r, row ->
            if (r != pos.row) row else row.mapIndexed { i, old -> if (i == pos.index) id else old }
        })

    private fun delete(pos: ButtonPos) = withRows(pos.zone, rows(pos.zone).mapIndexed { r, row ->
        if (r != pos.row) row else row.filterIndexed { i, _ -> i != pos.index }
    })

    private fun insert(zone: Zone, row: Int, index: Int, id: String): ButtonLayout? {
        val rows = rows(zone)
        if (row !in 0..rows.size) return null
        val target = rows.getOrElse(row) { emptyList() }
        if (target.size >= MAX_PER_ROW) return null
        val grown = target.toMutableList().also { it.add(index.coerceIn(0, target.size), id) }
        return withRows(zone, if (row == rows.size) rows + listOf(grown) else rows.mapIndexed { r, old -> if (r == row) grown else old })
    }

    private fun dropIfEmpty(zone: Zone, row: Int): ButtonLayout {
        val rows = rows(zone)
        return if (rows.size > 1 && rows[row].isEmpty()) withRows(zone, rows.filterIndexed { r, _ -> r != row }) else this
    }

    private fun named(id: String, name: String?) = if (name == null) this else copy(names = names + (id to name))

    private fun keepingPower(before: ButtonLayout) = if (ButtonActions.POWER in ids) this else before

    companion object {
        const val MAX_PER_ROW = 6
        const val DIAL_PLACES = 6

        /** The full remote as it has always been. */
        val DEFAULT = ButtonLayout(
            top = listOf(listOf("power", "touchpad", "keyboard", "play_pause")),
            dial = listOf("home", "mute", "input", "back", "media", "menu"),
            bottom = listOf(listOf("screen_off", "picture", "numpad", "colors", "sound"))
        )
    }
}
