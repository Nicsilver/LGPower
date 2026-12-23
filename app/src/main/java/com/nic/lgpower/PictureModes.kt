package com.nic.lgpower

import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The picture modes a TV's own menu offers. The TV refuses to list them and accepts an id it does
 * not have without complaint, so the list is picked from the model year: a wrong entry is a button
 * that silently does nothing. A mode the TV is seen in that the list lacks is kept for that TV.
 */
object PictureModes {

    private const val MODEL = "tv_model"
    private const val OS_RELEASE = "tv_os"
    private const val LEARNED = "tv_modes"
    val PER_TV_KEYS = listOf(MODEL, OS_RELEASE, LEARNED)

    // A TV that gave no version would otherwise cost the wait on every opening
    private val askedOsRelease: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // SDR ids only; HDR and Dolby Vision signals have their own id groups (hdr*, dolbyHdr*, technicolorHdr*)
    private val VIVID = "vivid" to "Vivid"
    private val STANDARD = "normal" to "Standard"
    private val ECO = "eco" to "Eco"
    private val CINEMA = "cinema" to "Cinema"
    private val SPORTS = "sports" to "Sports"
    private val GAME = "game" to "Game"
    private val FILMMAKER = "filmMaker" to "Filmmaker Mode"
    private val TECHNICOLOR = "technicolor" to "Technicolor Expert"
    private val ISF_BRIGHT = "expert1" to "ISF Expert (Bright Room)"
    private val ISF_DARK = "expert2" to "ISF Expert (Dark Room)"
    private val PERSONALIZED = "personalized" to "Personalized Picture"

    /** 2021 to 2025, and any TV that cannot be placed. */
    private val DEFAULT = listOf(
        VIVID, STANDARD, ECO, CINEMA,
        "expert1" to "Expert (Bright Room)",
        "expert2" to "Expert (Dark Room)",
        "game" to "Game Optimizer",
        FILMMAKER, SPORTS,
    )
    // 2026 menus have Personalized Picture where Sports used to be
    private val Y2026 = DEFAULT - SPORTS + PERSONALIZED
    private val Y2018_19 = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, ISF_BRIGHT, ISF_DARK)
    private val Y2018_19_TECHNICOLOR = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, TECHNICOLOR, ISF_BRIGHT, ISF_DARK)
    private val Y2020 = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, FILMMAKER, ISF_BRIGHT, ISF_DARK)

    // OLED55B9SLA, OLED65CXPUA: series letter then year digit, X for 2020
    private val OLED = Regex("""^OLED\d{2}[BCEGRWZ]([89X])""")
    // 43UK6300PLB, 55SM8600PUA: two letters after the size, the second (or both) giving the year
    private val LCD = Regex("""^\d{2}(UK|LK|SK|UM|LM|SM|UN)(\d)""")
    // 55NANO906NA, 65NANO81ANA: the 2020 letter N sits next to last
    private val NANO_2020 = Regex("""^\d{2}NANO\d{2,3}[A-Z]?N[A-Z]$""")
    // No W6 existed in 2016, while B6, C6 and G6 name both a 2016 and a 2026 set
    private val OLED_W6 = Regex("""^OLED\d{2}W6""")
    private val OLED_6 = Regex("""^OLED\d{2}[BCG]6""")
    // 65QNED86B6B, 43NU700BPUC, 86MRGB96B6B, 65LX7BPUA: B is the 2026 letter
    private val LCD_2026 = Regex("""^\d{2,3}(QNED\d{2}|NU\d{3}|MRGB\d{2}|LX7)B""")

    /**
     * [model] is `modelName` from getSystemInfo, [software] the string [TypingSupport] stored for the
     * TV and [osRelease] the webOS version from its greeting. [learned] ids missing from the list
     * are appended.
     */
    fun list(
        model: String?,
        software: String?,
        osRelease: String? = null,
        learned: List<String> = emptyList(),
    ): List<Pair<String, String>> {
        val modes = forTv(model, software, osRelease)
        val extra = learned.filter { id -> isSdr(id) && modes.none { it.first == id } }
        return modes + extra.map { it to labelFor(it) }
    }

    /** Whether only the webOS version can say which year [model] is, and none is stored yet. */
    fun needsOsRelease(model: String?, software: String?, osRelease: String?): Boolean =
        OLED_6.containsMatchIn(normalized(model)) && releaseVersion(osRelease) == null && webOsVersion(software) == null

    fun model(prefs: SharedPreferences, tv: String?): String? = prefs.getString(key(MODEL, tv), null)

    fun needsOsRelease(prefs: SharedPreferences, tv: String?): Boolean =
        needsOsRelease(model(prefs, tv), TypingSupport.softwareVersion(prefs), prefs.getString(key(OS_RELEASE, tv), null))

    fun noteModel(prefs: SharedPreferences, tv: String?, model: String) {
        val old = model(prefs, tv)
        if (old == model) return
        val edit = prefs.edit().putString(key(MODEL, tv), model)
        // The saved entry now points at another set
        if (old != null) {
            (listOf(key(OS_RELEASE, tv), key(LEARNED, tv)) + TypingSupport.keys(tv)).forEach { edit.remove(it) }
            askedOsRelease.remove(tv.orEmpty())
        }
        edit.apply()
    }

    fun noteOsRelease(prefs: SharedPreferences, tv: String?, release: String) {
        prefs.edit().putString(key(OS_RELEASE, tv), release).apply()
    }

    /** Runs [read] where only the webOS version can place [tv]'s model, at most once per app run. */
    fun askOsRelease(prefs: SharedPreferences, tv: String?, read: () -> String?) {
        if (!needsOsRelease(prefs, tv) || !askedOsRelease.add(tv.orEmpty())) return
        read()?.let { noteOsRelease(prefs, tv, it) }
    }

    /** The webOS version in the TV's `hello` greeting, null when it names none. */
    fun osReleaseOf(greeting: String): String? = runCatching { JSONObject(greeting) }.getOrNull()
        ?.optJSONObject("payload")?.optString("deviceOSReleaseVersion")?.takeIf { it.isNotEmpty() }

    /** The list for the active TV [tv], after remembering a [current] mode it lacks. */
    fun forSavedTv(prefs: SharedPreferences, tv: String?, current: String?): List<Pair<String, String>> {
        val model = model(prefs, tv)
        val software = TypingSupport.softwareVersion(prefs)
        val release = prefs.getString(key(OS_RELEASE, tv), null)
        val learned = prefs.getString(key(LEARNED, tv), null)?.split(',').orEmpty()
        val modes = list(model, software, release, learned)
        if (current.isNullOrEmpty() || !isSdr(current) || modes.any { it.first == current }) return modes
        prefs.edit().putString(key(LEARNED, tv), (learned + current).joinToString(",")).apply()
        return modes + (current to labelFor(current))
    }

    private fun key(name: String, tv: String?) = tv?.let { "${name}_$it" } ?: name

    private fun normalized(model: String?) = model.orEmpty().trim().uppercase()

    private fun forTv(model: String?, software: String?, osRelease: String?): List<Pair<String, String>> {
        val webOs = releaseVersion(osRelease) ?: webOsVersion(software)
        val name = normalized(model)
        // No 2016 set got past webOS 3
        val newer = webOs != null && webOs >= 60
        if (OLED_W6.containsMatchIn(name) || LCD_2026.containsMatchIn(name) || (newer && OLED_6.containsMatchIn(name))) {
            return Y2026
        }
        // No 2018-2020 set ever got webOS 6, so this also catches newer sets that reuse an older LCD code
        if (newer) return DEFAULT

        OLED.find(name)?.let { return if (it.groupValues[1] == "X") Y2020 else Y2018_19_TECHNICOLOR }
        LCD.find(name)?.let {
            val (code, series) = it.destructured
            return when {
                code == "UN" -> Y2020
                // Of the LCDs only the premium lines carry Technicolor
                (code == "SK" || code == "SM") && series >= "8" -> Y2018_19_TECHNICOLOR
                else -> Y2018_19
            }
        }
        if (NANO_2020.containsMatchIn(name)) return Y2020

        if (webOs == null || webOs < 40) return DEFAULT
        return if (webOs < 50) Y2018_19 else Y2020
    }

    /** "11.2.0" as major*10+minor. */
    private fun releaseVersion(release: String?): Int? {
        val m = Regex("""^(\d+)\.(\d)""").find(release ?: return null) ?: return null
        return m.groupValues[1].toInt() * 10 + m.groupValues[2].toInt()
    }

    /** "webOSTV 4.5 ..." or "<firmware> <sdkVersion>" as major*10+minor. */
    private fun webOsVersion(software: String?): Int? {
        val s = software ?: return null
        val m = Regex("""^webOSTV (\d+)(?:\.(\d))?""").find(s)
            ?: Regex("""^\d+\.\d+\.\d+ (\d+)\.(\d)\.\d+$""").find(s)
            ?: return null
        return m.groupValues[1].toInt() * 10 + (m.groupValues[2].toIntOrNull() ?: 0)
    }

    // hdrEffect is named like the HDR group but is a mode for SDR signals on 2018-2020 sets
    private fun isSdr(id: String) = id == "hdrEffect" ||
        !(id.startsWith("hdr") || id.startsWith("dolby") || id.startsWith("technicolorHdr"))

    private fun labelFor(id: String): String =
        (Y2026 + DEFAULT + Y2018_19_TECHNICOLOR).firstOrNull { it.first == id }?.second
            ?: when (id) {
                "hdrEffect" -> "HDR Effect"
                else -> id.replace(Regex("([a-z])([A-Z0-9])"), "$1 $2").replaceFirstChar { it.uppercase() }
            }
}
