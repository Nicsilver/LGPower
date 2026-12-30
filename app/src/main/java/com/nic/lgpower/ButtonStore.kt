package com.nic.lgpower

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** The full remote's buttons as saved on the phone, one [ButtonLayout] per TV. */
object ButtonStore {

    const val VERSION = 1
    private const val LAYOUT = "button_layout"
    private const val EDITING = "edit_buttons"
    private const val LOCKED = "lock_buttons"

    /** Saved as `<key>_<tv id>`, the way shortcuts are; [TvStore.remove] drops them with the TV. */
    val PER_TV_KEYS = listOf(LAYOUT, "apps_cache", "inputs_cache")

    fun editingOn(prefs: SharedPreferences) = prefs.getBoolean(EDITING, false)

    fun setEditingOn(prefs: SharedPreferences, on: Boolean) = prefs.edit().putBoolean(EDITING, on).apply()

    fun locked(prefs: SharedPreferences) = prefs.getBoolean(LOCKED, false)

    fun setLocked(prefs: SharedPreferences, on: Boolean) = prefs.edit().putBoolean(LOCKED, on).apply()

    /** Whether the remote itself leads to the editor; the row in Settings does even while locked. */
    fun remoteEdits(prefs: SharedPreferences) = editingOn(prefs) && !locked(prefs)

    /** With the switch off this is the default, and what was saved waits for it to be on again. */
    fun load(prefs: SharedPreferences, tvId: String?): ButtonLayout =
        if (!editingOn(prefs)) ButtonLayout.DEFAULT else decode(tvId?.let { prefs.getString("${LAYOUT}_$it", null) })

    /** The default is not written, so a TV on it follows the default if that ever changes. */
    fun save(prefs: SharedPreferences, tvId: String, layout: ButtonLayout) {
        val key = "${LAYOUT}_$tvId"
        if (layout.copy(names = emptyMap()) == ButtonLayout.DEFAULT) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, encode(layout)).apply()
    }

    fun reset(prefs: SharedPreferences, tvId: String) = prefs.edit().remove("${LAYOUT}_$tvId").apply()

    fun encode(layout: ButtonLayout): String {
        fun rows(rows: List<List<String>>) = JSONArray().also { all -> rows.forEach { all.put(JSONArray(it)) } }
        val names = JSONObject()
        layout.names.filterKeys { it in layout.ids }.forEach { (id, name) -> names.put(id, name) }
        return JSONObject().put("v", VERSION).put("top", rows(layout.top)).put("dial", JSONArray(layout.dial))
            .put("bottom", rows(layout.bottom)).put("names", names).toString()
    }

    /**
     * Reads whatever is there, also from a newer version: a part that cannot be read is the
     * default's, unknown ids are kept as they are, and Power is put back if it is missing.
     */
    fun decode(saved: String?): ButtonLayout {
        val default = ButtonLayout.DEFAULT
        val json = saved?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return default

        fun strings(array: JSONArray) = (0 until array.length()).map { array.opt(it) as? String ?: "" }

        // A longer row than this version can draw wraps onto more rows, so nothing is lost
        fun rows(key: String, otherwise: List<List<String>>): List<List<String>> {
            val array = json.optJSONArray(key) ?: return otherwise
            val rows = (0 until array.length()).mapNotNull { array.optJSONArray(it) }
                .flatMap { row -> strings(row).filter { it.isNotEmpty() }.chunked(ButtonLayout.MAX_PER_ROW).ifEmpty { listOf(emptyList()) } }
            return rows.ifEmpty { listOf(emptyList()) }
        }

        val dial = json.optJSONArray("dial")?.let { places ->
            val read = strings(places)
            List(ButtonLayout.DIAL_PLACES) { read.getOrElse(it) { "" } }
        } ?: default.dial
        val names = json.optJSONObject("names")?.let { o ->
            o.keys().asSequence().mapNotNull { key -> (o.opt(key) as? String)?.let { key to it } }.toMap()
        } ?: emptyMap()

        val layout = ButtonLayout(rows("top", default.top), dial, rows("bottom", default.bottom), names)
        if (ButtonActions.POWER in layout.ids) return layout
        val first = layout.top.first()
        val top = if (first.size < ButtonLayout.MAX_PER_ROW) listOf(listOf(ButtonActions.POWER) + first) + layout.top.drop(1)
                  else listOf(listOf(ButtonActions.POWER)) + layout.top
        return layout.copy(top = top)
    }
}
