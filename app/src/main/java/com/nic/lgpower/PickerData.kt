package com.nic.lgpower

import kotlin.math.pow

/** The sections of the "Add a button" page, in page order; each has a tab. */
enum class PickerGroup(val title: String) {
    NUMBERS("Numbers"), APPS("Apps"), CHANNELS("Channels"), PLAYBACK("Playback"), SOUND("Sound"),
    PICTURE("Picture"), INPUTS("Inputs"), COLORS("Colors"), PANELS("Panels"), TV("TV")
}

/**
 * One thing on the page. [name] is what a screen reader, a search result and the message call it,
 * [tile] what its tile says, [also] other words people look for it by.
 */
data class PickerEntry(
    val id: String,
    val group: PickerGroup,
    val name: String,
    val tile: String = name,
    val sub: String? = null,
    val also: List<String> = emptyList(),
    /** Its name on the remote, where the list has another. */
    val called: String = name
)

/** Everything a button can be, per section. */
object PickerCatalog {

    val NUMBER_PAD = (1..9).map { "digit_$it" } + listOf("dash", "digit_0", "channel_list")
    val CHANNEL_ROCKER = listOf("channel_up", "channel_down")
    val CHANNEL_SIDE = listOf("guide", "info", "live_tv", "channel_list", "subtitles")
    val PLAYBACK_STRIP = listOf("rewind", "play", "pause", "forward", "play_pause")
    val VOLUME_ROCKER = listOf("volume_up", "volume_down")
    val SOUND_SIDE = listOf("mute", "sound")
    val BRIGHTNESS_ROCKER = listOf("brightness_up", "brightness_down")
    val PICTURE_SIDE = listOf("picture", "screen_off")
    val COLOR_BARS = listOf("red", "green", "yellow", "blue")
    val PANELS = listOf("touchpad", "keyboard", "numpad", "colors", "media")
    /** Up, left, OK, right, down: read row by row in the little dial. */
    val DIAL = listOf("up", "left", "ok", "right", "down")
    val TV_SIDE = listOf("power", "power_ir", "home", "back", "exit", "menu", "service_menu")

    private val TILES = mapOf(
        "channel_up" to "Channel +", "channel_down" to "Channel −", "channel_list" to "Channels",
        "forward" to "Forward", "volume_up" to "Volume +", "volume_down" to "Volume −",
        "brightness_up" to "Brighter", "brightness_down" to "Darker", "dash" to "–")

    private val NAMES = mapOf("dash" to "Dash", "channel_list" to "Channels", "forward" to "Forward")

    private val ALSO = mapOf(
        "power" to listOf("on off", "standby", "turn off", "turn on"),
        "power_ir" to listOf("infrared", "blaster"),
        "screen_off" to listOf("black screen", "blank screen", "display off"),
        "input" to listOf("source", "hdmi", "input list"),
        "home" to listOf("dashboard", "start"),
        "menu" to listOf("settings"),
        "back" to listOf("return", "previous"),
        "exit" to listOf("close app", "quit", "leave"),
        "service_menu" to listOf("factory", "svc", "repair"),
        "up" to listOf("arrow up"), "down" to listOf("arrow down"), "left" to listOf("arrow left"),
        "right" to listOf("arrow right"), "ok" to listOf("enter", "select", "confirm"),
        "guide" to listOf("tv guide", "epg", "programme", "schedule", "what's on"),
        "info" to listOf("information", "about the programme", "details"),
        "live_tv" to listOf("television", "antenna", "tuner", "broadcast"),
        "channel_list" to listOf("channel list", "list"),
        "channel_up" to listOf("next channel", "ch +", "programme up"),
        "channel_down" to listOf("previous channel", "ch -", "programme down"),
        "subtitles" to listOf("captions", "cc", "text"),
        "dash" to listOf("minus", "hyphen", "-"),
        "play_pause" to listOf("playback"),
        "rewind" to listOf("skip back", "backwards"),
        "forward" to listOf("fast forward", "skip ahead"),
        "mute" to listOf("silence", "quiet", "sound off"),
        "volume_up" to listOf("louder", "vol +", "sound up"),
        "volume_down" to listOf("quieter", "softer", "vol -", "sound down"),
        "sound" to listOf("sound mode", "audio"),
        "picture" to listOf("picture mode", "image"),
        "brightness_up" to listOf("brightness up", "backlight", "lighter"),
        "brightness_down" to listOf("brightness down", "backlight", "dim"),
        "touchpad" to listOf("mouse", "pointer", "trackpad", "cursor"),
        "keyboard" to listOf("type", "typing", "write"),
        "numpad" to listOf("number pad", "keypad", "digits"),
        "colors" to listOf("colour keys", "color buttons", "teletext"),
        "media" to listOf("media keys", "playback keys"),
        "red" to listOf("colour key", "color key"), "green" to listOf("colour key", "color key"),
        "yellow" to listOf("colour key", "color key"), "blue" to listOf("colour key", "color key"))

    private fun fixed(group: PickerGroup, id: String): PickerEntry {
        val action = ButtonActions.find(id)!!
        val digit = id.removePrefix("digit_").toIntOrNull()
        if (digit != null) return PickerEntry(id, group, "$digit", "$digit",
            also = listOf(action.name.lowercase(), "number $digit"), called = action.name)
        val name = NAMES[id] ?: action.name
        return PickerEntry(id, group, name, TILES[id] ?: name, also = ALSO[id].orEmpty())
    }

    /**
     * The whole list, in the order a search shows equal matches. [apps] are id and title,
     * [inputs] id and the TV's label, [pictureModes] the modes this TV has.
     */
    fun build(
        apps: List<Pair<String, String>>,
        inputs: List<Pair<String, String>>,
        pictureModes: List<Pair<String, String>>
    ): List<PickerEntry> {
        fun all(group: PickerGroup, ids: List<String>) = ids.map { fixed(group, it) }
        val appEntries = apps.map { (id, title) ->
            PickerEntry(ButtonActions.APP_PREFIX + id, PickerGroup.APPS, title,
                also = if (id == "com.webos.app.browser") listOf("internet", "web browser") else emptyList())
        }
        val inputList = fixed(PickerGroup.INPUTS, "input").copy(name = "Input", tile = "Input list")
        val inputEntries = inputs.map { (id, label) ->
            val port = id.replace('_', ' ')
            val own = label.takeIf { !it.replace(" ", "").equals(port.replace(" ", ""), ignoreCase = true) }
            PickerEntry(ButtonActions.INPUT_PREFIX + id, PickerGroup.INPUTS, label, port, own,
                listOf(port, "input", "source"))
        }
        val sound = ButtonActions.soundModes.map { (mode, label) ->
            PickerEntry(ButtonActions.SOUND_PREFIX + mode, PickerGroup.SOUND, "Sound: $label", label)
        }
        val picture = pictureModes.map { (mode, label) ->
            PickerEntry(ButtonActions.PICTURE_PREFIX + mode, PickerGroup.PICTURE, "Picture: $label", label)
        }
        return (all(PickerGroup.NUMBERS, NUMBER_PAD - "channel_list") + appEntries +
            all(PickerGroup.CHANNELS, CHANNEL_ROCKER + CHANNEL_SIDE) +
            all(PickerGroup.PLAYBACK, PLAYBACK_STRIP) +
            all(PickerGroup.SOUND, VOLUME_ROCKER + SOUND_SIDE) + sound +
            all(PickerGroup.PICTURE, BRIGHTNESS_ROCKER + PICTURE_SIDE) + picture +
            inputList + inputEntries +
            all(PickerGroup.COLORS, COLOR_BARS) +
            all(PickerGroup.PANELS, PANELS) +
            all(PickerGroup.TV, TV_SIDE + DIAL))
    }
}

/** One search result; [alias] is the other word it was found by, when that is why. */
data class PickerHit(val entry: PickerEntry, val rank: Int, val alias: String? = null)

/**
 * Best first: the name starts with it, a word of the name does, the name holds it, the line under
 * the tile does, another word for it does, or every typed word starts some word about the entry.
 */
fun searchButtons(entries: List<PickerEntry>, query: String): List<PickerHit> {
    val q = query.trim().lowercase().replace(Regex("\\s+"), " ")
    if (q.isEmpty()) return emptyList()
    fun words(text: String) = text.lowercase().split(' ', ':', '/').filter { it.isNotEmpty() }
    fun startsWord(text: String) = words(text).any { it.startsWith(q) } || text.lowercase().startsWith(q)
    return entries.mapNotNull { entry ->
        val names = listOf(entry.name, entry.tile)
        val alias = entry.also.firstOrNull { startsWord(it) || (q.length > 2 && it.lowercase().contains(q)) }
        val rank = when {
            names.any { it.lowercase().startsWith(q) } -> 0
            names.any { startsWord(it) } -> 1
            names.any { it.lowercase().contains(q) } -> 2
            entry.sub != null && startsWord(entry.sub) -> 3
            alias != null -> 4
            else -> {
                val about = (names + listOfNotNull(entry.sub, entry.group.title) + entry.also).flatMap(::words)
                if (q.split(' ').all { token -> about.any { it.startsWith(token) } }) 5 else return@mapNotNull null
            }
        }
        PickerHit(entry, rank, alias.takeIf { rank == 4 })
    }.sortedBy { it.rank }
}

private fun channel(value: Int): Double {
    val c = value / 255.0
    return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
}

/** How much white text stands out on [color], by the WCAG ratio. */
fun contrastWithWhite(color: Int): Double {
    val luminance = 0.2126 * channel(color shr 16 and 0xFF) + 0.7152 * channel(color shr 8 and 0xFF) +
        0.0722 * channel(color and 0xFF)
    return 1.05 / (luminance + 0.05)
}

/** [color], darkened only as far as white text on it needs to stay readable. */
fun readableUnderWhite(color: Int): Int {
    var out = color or (0xFF shl 24)
    while (contrastWithWhite(out) < 4.5) {
        val r = ((out shr 16 and 0xFF) * 0.92f).toInt()
        val g = ((out shr 8 and 0xFF) * 0.92f).toInt()
        val b = ((out and 0xFF) * 0.92f).toInt()
        out = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    return out
}

/**
 * Column widths for [available] room, or null when they do not fit in this many columns. [want] is
 * each column's widest one-line content, [least] what it needs when its text wraps. Even columns
 * unless [bySize], which lets a column with longer words be the wider one to keep them on one line.
 * Without [wrap] only widths that keep every text on one line count.
 */
fun fitColumns(available: Int, gap: Int, want: IntArray, least: IntArray, bySize: Boolean,
               wrap: Boolean = true): IntArray? {
    val n = want.size
    val inner = available - gap * (n - 1)
    val even = inner / n
    fun evened() = IntArray(n) { even + if (it < inner - even * n) 1 else 0 }
    fun grown(base: IntArray): IntArray {
        val spare = inner - base.sum()
        return IntArray(n) { base[it] + spare / n + if (it < spare % n) 1 else 0 }
    }
    if (want.all { it <= even }) return evened()
    if (bySize && want.sum() <= inner) return grown(want)
    if (!wrap) return null
    if (least.all { it <= even }) return evened()
    if (bySize && least.sum() <= inner) return grown(least)
    return null
}
