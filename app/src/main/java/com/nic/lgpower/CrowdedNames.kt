package com.nic.lgpower

/** What a crowded row writes under its buttons, and in what size. */
data class RowNames(val sp: Float, val names: List<String>)

private val NAME_SIZES = floatArrayOf(11f, 10f, 9f)

/**
 * No name is ever cut off: a row's names shrink together, then the ones that still do not fit use
 * their short form, and if even that is too long the whole row goes without (null).
 * [names] are full and short pairs, [width] measures a text at a size, [cell] is one button's room.
 */
fun crowdedNames(names: List<Pair<String, String>>, cell: Float, width: (String, Float) -> Float): RowNames? {
    for (sp in NAME_SIZES)
        if (names.all { width(it.first, sp) <= cell }) return RowNames(sp, names.map { it.first })
    val smallest = NAME_SIZES.last()
    val mixed = names.map { if (width(it.first, smallest) <= cell) it.first else it.second }
    return if (mixed.all { width(it, smallest) <= cell }) RowNames(smallest, mixed) else null
}
