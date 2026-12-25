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

/** Which layout each saved TV uses, behind the experimental switch. */
object LayoutStore {

    private const val FEATURE = "remote_layouts"
    private const val LAYOUT = "remote_layout"
    private const val LEFT = "remote_layout_left"

    /** Saved as `<key>_<tv id>`, the way shortcuts are; [TvStore.remove] drops them with the TV. */
    val PER_TV_KEYS = listOf(LAYOUT, LEFT)

    /** The TV showing the full remote for now. Held in memory only, so the next app start forgets it. */
    var fullForNow: String? = null

    fun featureOn(prefs: SharedPreferences) = prefs.getBoolean(FEATURE, false)

    fun setFeatureOn(prefs: SharedPreferences, on: Boolean) {
        fullForNow = null
        prefs.edit().putBoolean(FEATURE, on).apply()
    }

    /** The saved choice, which is kept while the feature is off. */
    fun chosen(prefs: SharedPreferences, tvId: String?): RemoteLayout =
        if (tvId == null) RemoteLayout.FULL else RemoteLayout.of(prefs.getString("${LAYOUT}_$tvId", null))

    fun choose(prefs: SharedPreferences, tvId: String, layout: RemoteLayout) {
        fullForNow = null
        prefs.edit().putString("${LAYOUT}_$tvId", layout.id).apply()
    }

    fun leftHanded(prefs: SharedPreferences, tvId: String?) =
        tvId != null && prefs.getBoolean("${LEFT}_$tvId", false)

    fun setLeftHanded(prefs: SharedPreferences, tvId: String, left: Boolean) =
        prefs.edit().putBoolean("${LEFT}_$tvId", left).apply()

    /** What the active TV's choice amounts to right now, ignoring [fullForNow]. */
    fun active(prefs: SharedPreferences): RemoteLayout =
        if (featureOn(prefs)) chosen(prefs, TvStore.activeId(prefs)) else RemoteLayout.FULL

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

    /** What the Experimental page says once the switch is off and a TV had picked a layout. */
    fun switchedOffNote(prefs: SharedPreferences): String? {
        if (featureOn(prefs)) return null
        val had = TvStore.list(prefs).map { it.name to chosen(prefs, it.id) }.filter { it.second != RemoteLayout.FULL }
        return when (had.size) {
            0 -> null
            1 -> "${had[0].first} is back on the full remote. Turn this on again to get ${had[0].second.label} back."
            else -> "All TVs are back on the full remote. Turn this on again to get your layouts back."
        }
    }
}
