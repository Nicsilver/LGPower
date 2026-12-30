package com.nic.lgpower

import android.content.SharedPreferences

/**
 * The remotes a TV can be shown with, in the order the Layout page lists them. [FULL] is
 * activity_main; every other one is built by [createBody].
 */
enum class RemoteLayout(val id: String, val label: String, val hasThumbSide: Boolean = false) {
    FULL("full", "Full remote"),
    BIG_DIAL("big", "Big dial"),
    SLABS("slabs", "Slabs"),
    STREAMING("stream", "Streaming"),
    ONE_HAND("hand", "One hand", hasThumbSide = true),
    LIVE_TV("live", "Live TV"),
    TOUCH("touch", "Touch");

    companion object {
        fun of(id: String?): RemoteLayout = values().firstOrNull { it.id == id } ?: FULL
    }
}

/** Which layout each saved TV uses. */
object LayoutStore {

    private const val OLD_SWITCH = "remote_layouts"
    private const val LAYOUT = "remote_layout"
    private const val LEFT = "remote_layout_left"

    /** Saved as `<key>_<tv id>`, the way shortcuts are; [TvStore.remove] drops them with the TV. */
    val PER_TV_KEYS = listOf(LAYOUT, LEFT)

    /** The TV showing the full remote for now. Held in memory only, so the next app start forgets it. */
    var fullForNow: String? = null

    /**
     * Layouts were behind a switch up to 1.44, and a choice stayed saved while it was off. Whoever had
     * it off has been on the full remote, so their old choices go instead of coming back unasked.
     */
    private fun dropOldSwitch(prefs: SharedPreferences) {
        if (!prefs.contains(OLD_SWITCH)) return
        val edit = prefs.edit().remove(OLD_SWITCH)
        if (!prefs.getBoolean(OLD_SWITCH, false)) TvStore.list(prefs).forEach { edit.remove("${LAYOUT}_${it.id}") }
        edit.apply()
    }

    fun chosen(prefs: SharedPreferences, tvId: String?): RemoteLayout {
        dropOldSwitch(prefs)
        return if (tvId == null) RemoteLayout.FULL else RemoteLayout.of(prefs.getString("${LAYOUT}_$tvId", null))
    }

    fun choose(prefs: SharedPreferences, tvId: String, layout: RemoteLayout) {
        dropOldSwitch(prefs)
        fullForNow = null
        prefs.edit().putString("${LAYOUT}_$tvId", layout.id).apply()
    }

    fun leftHanded(prefs: SharedPreferences, tvId: String?) =
        tvId != null && prefs.getBoolean("${LEFT}_$tvId", false)

    fun setLeftHanded(prefs: SharedPreferences, tvId: String, left: Boolean) =
        prefs.edit().putBoolean("${LEFT}_$tvId", left).apply()

    /** What the active TV's choice amounts to right now, ignoring [fullForNow]. */
    fun active(prefs: SharedPreferences): RemoteLayout = chosen(prefs, TvStore.activeId(prefs))

    /** Whether any saved TV shows something other than the full remote. */
    fun anyInUse(prefs: SharedPreferences) = TvStore.list(prefs).any { chosen(prefs, it.id) != RemoteLayout.FULL }

    /** What the remote screen draws. */
    fun shown(prefs: SharedPreferences): RemoteLayout {
        // Belongs to one visit to one TV: switching away ends it
        if (fullForNow != TvStore.activeId(prefs)) fullForNow = null
        return if (fullForNow != null) RemoteLayout.FULL else active(prefs)
    }

    /** The TV sheet's row for changing between the full remote and the TV's layout, null when it has none. */
    fun viewSwitchLabel(prefs: SharedPreferences): String? {
        val layout = active(prefs)
        return when {
            layout == RemoteLayout.FULL -> null
            fullForNow == TvStore.activeId(prefs) -> "Back to ${layout.label}"
            else -> "Show full remote"
        }
    }
}
