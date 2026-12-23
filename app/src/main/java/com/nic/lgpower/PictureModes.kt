package com.nic.lgpower

/**
 * The picture modes a TV's own menu offers. The TV refuses to list them and accepts an id it does
 * not have without complaint, so the list is picked from the model year: a wrong entry is a button
 * that silently does nothing.
 */
object PictureModes {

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

    /** 2021 and newer, and any TV that cannot be placed. */
    private val DEFAULT = listOf(
        VIVID, STANDARD, ECO, CINEMA,
        "expert1" to "Expert (Bright Room)",
        "expert2" to "Expert (Dark Room)",
        "game" to "Game Optimizer",
        FILMMAKER, SPORTS,
    )
    private val Y2018_19 = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, ISF_BRIGHT, ISF_DARK)
    private val Y2018_19_TECHNICOLOR = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, TECHNICOLOR, ISF_BRIGHT, ISF_DARK)
    private val Y2020 = listOf(VIVID, STANDARD, ECO, CINEMA, SPORTS, GAME, FILMMAKER, ISF_BRIGHT, ISF_DARK)

    // OLED55B9SLA, OLED65CXPUA: series letter then year digit, X for 2020
    private val OLED = Regex("""^OLED\d{2}[BCEGRWZ]([89X])""")
    // 43UK6300PLB, 55SM8600PUA: two letters after the size, the second (or both) giving the year
    private val LCD = Regex("""^\d{2}(UK|LK|SK|UM|LM|SM|UN)(\d)""")
    // 55NANO906NA, 65NANO81ANA: the 2020 letter N sits next to last
    private val NANO_2020 = Regex("""^\d{2}NANO\d{2,3}[A-Z]?N[A-Z]$""")

    /**
     * [model] is `modelName` from getSystemInfo, [software] the string [TypingSupport] stored for the
     * TV, used only when the model says nothing. A [current] mode missing from the list is appended.
     */
    fun list(model: String?, software: String?, current: String? = null): List<Pair<String, String>> {
        val modes = forTv(model, software)
        if (current.isNullOrEmpty() || modes.any { it.first == current } || isHdr(current)) return modes
        return modes + (current to labelFor(current))
    }

    private fun forTv(model: String?, software: String?): List<Pair<String, String>> {
        val webOs = webOsVersion(software)
        // No 2018-2020 set ever got webOS 6, so this also catches newer sets that reuse an older LCD code
        if (webOs != null && webOs >= 60) return DEFAULT
        val name = model.orEmpty().trim().uppercase()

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

    /** "webOSTV 4.5 ..." or "<firmware> <sdkVersion>" as major*10+minor. */
    private fun webOsVersion(software: String?): Int? {
        val s = software ?: return null
        val m = Regex("""^webOSTV (\d+)(?:\.(\d))?""").find(s)
            ?: Regex("""^\d+\.\d+\.\d+ (\d+)\.(\d)\.\d+$""").find(s)
            ?: return null
        return m.groupValues[1].toInt() * 10 + (m.groupValues[2].toIntOrNull() ?: 0)
    }

    private fun isHdr(id: String) =
        id.startsWith("hdr") || id.startsWith("dolby") || id.startsWith("technicolorHdr")

    private fun labelFor(id: String): String =
        (DEFAULT + Y2018_19_TECHNICOLOR).firstOrNull { it.first == id }?.second
            ?: when (id) {
                "personalized" -> "Personalized Picture"
                else -> id.replace(Regex("([a-z])([A-Z0-9])"), "$1 $2").replaceFirstChar { it.uppercase() }
            }
}
