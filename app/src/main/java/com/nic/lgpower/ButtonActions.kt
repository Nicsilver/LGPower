package com.nic.lgpower

/** What has to be there for an action to do anything. */
enum class Need {
    IR_BLASTER,
    /** Some TVs lack the service behind it: webOS 1.x answers 404. */
    TV_SUPPORT,
    /** An app on the TV, named by the action's id. */
    APP,
    /** An input on the TV, named by the action's id. */
    INPUT
}

enum class ActionGroup(val label: String) {
    TV("TV"), NAVIGATION("Navigation"), WATCH("Watch"), NUMBERS("Numbers"), PLAYBACK("Playback"),
    SOUND_PICTURE("Sound and picture"), OPENS("Opens more"), COLOR_KEYS("Color keys"), INPUTS("Inputs"), APPS("Apps")
}

sealed class ActionIcon {
    /** [tinted] is false for a drawing with colours of its own. */
    data class Image(val res: Int, val tinted: Boolean = true) : ActionIcon()
    data class Word(val text: String) : ActionIcon()
    /** Nothing but the button's own fill, as on the colour keys. */
    object Blank : ActionIcon()
    data class App(val appId: String) : ActionIcon()
}

sealed class ActionHold {
    /** Something else once the button has been held. */
    class LongPress(val name: String, val run: RemoteActions.() -> Unit) : ActionHold()
    /** Sends on touch and goes on while held. */
    class Repeat(val key: RemoteActions.() -> HoldKey) : ActionHold()
    /** The button is touched, not clicked: see [RemoteActions.touchpadButton]. */
    object Touchpad : ActionHold()
}

/** One thing a button can do. [id] is stored on the phone, so it is never renamed or reused. */
class RemoteAction(
    val id: String,
    val name: String,
    val group: ActionGroup,
    val icon: ActionIcon,
    /** The word under the button, and what a screen reader says for it. */
    val label: String = name,
    /** Said instead of [label] where that does not fit under the button. */
    val short: String = shortFor(id, label),
    val description: String = name,
    /** A fill of its own in place of the theme's button colour. */
    val fill: Int? = null,
    val needs: Set<Need> = emptySet(),
    val hold: ActionHold? = null,
    /** False for something this TV does not have; the button is drawn dimmed and says so. */
    val available: Boolean = true,
    val tap: RemoteActions.() -> Unit
)

private val SHORT_NAMES = mapOf(
    "power_ir" to "IR", "screen_off" to "Screen", "keyboard" to "Keys", "touchpad" to "Pad", "play_pause" to "Play",
    "numpad" to "Num", "colors" to "Color", "channel_list" to "List", "subtitles" to "Subs", "forward" to "Fwd",
    "rewind" to "Rew", "brightness_up" to "Bri +", "brightness_down" to "Bri −", "live_tv" to "Live", "service_menu" to "SVC"
)

// A mode's short name is the mode alone, anything else its first word
private fun shortFor(id: String, label: String) = SHORT_NAMES[id]
    ?: if (": " in label) label.substringAfter(": ") else label.substringBefore(' ')

/** What goes under [this] button, or nothing: a digit is already on it, and big. */
fun RemoteAction.underName(): ButtonName? = if (id.startsWith(ButtonActions.DIGIT_PREFIX)) null else ButtonName(label, short)

/** Every action a button can have. */
object ButtonActions {

    const val POWER = "power"
    const val APP_PREFIX = "app:"
    const val DIGIT_PREFIX = "digit_"
    const val INPUT_PREFIX = "input:"
    const val SOUND_PREFIX = "sound_mode:"
    const val PICTURE_PREFIX = "picture_mode:"

    private val tv = listOf(
        RemoteAction(POWER, "Power", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_power, tinted = false),
            fill = R.drawable.bg_circle_red,
            hold = ActionHold.LongPress("Power by IR") { powerIr() }) { power() },
        RemoteAction("power_ir", "Power by IR", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_power, tinted = false),
            label = "IR Power", fill = R.drawable.bg_circle_red, needs = setOf(Need.IR_BLASTER)) { powerIr() },
        RemoteAction("screen_off", "Screen Off", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_screen_off),
            needs = setOf(Need.TV_SUPPORT)) { screenOff() },
        RemoteAction("input", "Input", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_input),
            description = "Input Source") { openInputs() },
        key("home", "Home", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_home), "HOME"),
        RemoteAction("menu", "Menu", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_settings), description = "Settings",
            hold = ActionHold.LongPress("Home") { press("HOME") }) { press("MENU") },
        RemoteAction("back", "Back", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_back),
            hold = ActionHold.LongPress("Exit") { press("EXIT") }) { press("BACK") },
        key("exit", "Exit", ActionGroup.TV, ActionIcon.Image(R.drawable.ic_exit), "EXIT"),
        RemoteAction("service_menu", "Service menu", ActionGroup.TV, ActionIcon.Word("SVC"), label = "Service",
            needs = setOf(Need.TV_SUPPORT)) { openServiceMenu() }
    )

    private val navigation = listOf(
        arrow("up", "Up", R.drawable.ic_arrow_up, Arrow.UP),
        arrow("down", "Down", R.drawable.ic_arrow_down, Arrow.DOWN),
        arrow("left", "Left", R.drawable.ic_arrow_left, Arrow.LEFT),
        arrow("right", "Right", R.drawable.ic_arrow_right, Arrow.RIGHT),
        RemoteAction("ok", "OK", ActionGroup.NAVIGATION, ActionIcon.Word("OK")) { ok() }
    )

    private val watch = listOf(
        key("guide", "Guide", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_guide), "GUIDE"),
        key("info", "Info", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_info), "INFO"),
        RemoteAction("live_tv", "Live TV", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_live_tv)) { liveTv() },
        key("channel_list", "Channel list", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_channel_list), "LIST", label = "Channels"),
        RemoteAction("channel_up", "Channel up", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_channel_up),
            label = "CH +") { channel(true) },
        RemoteAction("channel_down", "Channel down", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_channel_down),
            label = "CH −") { channel(false) },
        key("subtitles", "Subtitles", ActionGroup.WATCH, ActionIcon.Image(R.drawable.ic_subtitles), "CC")
    )

    private val numbers = (0..9).map { key("$DIGIT_PREFIX$it", "$it", ActionGroup.NUMBERS, ActionIcon.Word("$it"), "$it") } +
        key("dash", "Dash", ActionGroup.NUMBERS, ActionIcon.Word("–"), "DASH")

    private val playback = listOf(
        RemoteAction("play_pause", "Play/Pause", ActionGroup.PLAYBACK, ActionIcon.Image(R.drawable.ic_play_pause)) { playPause() },
        RemoteAction("play", "Play", ActionGroup.PLAYBACK, ActionIcon.Image(R.drawable.ic_play)) { playKey("PLAY") },
        RemoteAction("pause", "Pause", ActionGroup.PLAYBACK, ActionIcon.Image(R.drawable.ic_pause)) { playKey("PAUSE") },
        key("rewind", "Rewind", ActionGroup.PLAYBACK, ActionIcon.Image(R.drawable.ic_rewind), "REWIND"),
        key("forward", "Forward", ActionGroup.PLAYBACK, ActionIcon.Image(R.drawable.ic_fast_forward), "FASTFORWARD",
            description = "Fast forward")
    )

    private val soundAndPicture = listOf(
        RemoteAction("mute", "Mute", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_mute)) { toggleMute() },
        RemoteAction("volume_up", "Volume up", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_volume_up),
            label = "Vol +") { stepVolume(true) },
        RemoteAction("volume_down", "Volume down", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_volume_down),
            label = "Vol −") { stepVolume(false) },
        RemoteAction("sound", "Sound", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_sound),
            description = "Sound Mode", needs = setOf(Need.TV_SUPPORT)) { openSoundModes() },
        RemoteAction("picture", "Picture", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_picture),
            description = "Picture Mode", needs = setOf(Need.TV_SUPPORT)) { openPictureModes() },
        RemoteAction("brightness_up", "Brightness up", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_brightness_up),
            label = "Bright +", needs = setOf(Need.TV_SUPPORT)) { stepBrightness(true) },
        RemoteAction("brightness_down", "Brightness down", ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_brightness_down),
            label = "Bright −", needs = setOf(Need.TV_SUPPORT)) { stepBrightness(false) }
    )

    private val opens = listOf(
        // A plain tap does nothing: the button answers to the finger itself
        RemoteAction("touchpad", "Touchpad", ActionGroup.OPENS, ActionIcon.Image(R.drawable.ic_touchpad),
            hold = ActionHold.Touchpad) {},
        RemoteAction("keyboard", "Keyboard", ActionGroup.OPENS, ActionIcon.Image(R.drawable.ic_keyboard)) { openKeyboard() },
        RemoteAction("numpad", "Numpad", ActionGroup.OPENS, ActionIcon.Word("123")) { openNumpad() },
        RemoteAction("colors", "Colors", ActionGroup.OPENS, ActionIcon.Image(R.drawable.ic_colors, tinted = false),
            description = "Color Buttons") { openColorKeys() },
        RemoteAction("media", "Media", ActionGroup.OPENS, ActionIcon.Image(R.drawable.ic_film),
            description = "Media keys") { openMediaKeys() }
    )

    private val colorKeys = listOf(
        colorKey("red", "Red", R.drawable.bg_circle_red),
        colorKey("green", "Green", R.drawable.bg_circle_green),
        colorKey("yellow", "Yellow", R.drawable.bg_circle_yellow),
        colorKey("blue", "Blue", R.drawable.bg_circle_blue)
    )

    /** The sound modes there is a button for, by their webOS id. */
    val soundModes = listOf(
        "standard" to "Standard", "movie" to "Movie", "music" to "Music", "sports" to "Sports", "game" to "Game",
        "news" to "News", "aiSoundPlus" to "AI Sound+")

    /** The actions every TV has; apps, inputs and modes come on top, by id. */
    val fixed: List<RemoteAction> = tv + navigation + watch + numbers + playback + soundAndPicture + opens + colorKeys

    private val byId = fixed.associateBy { it.id }

    fun app(appId: String, title: String, available: Boolean = true) = RemoteAction(APP_PREFIX + appId, title,
        ActionGroup.APPS, ActionIcon.App(appId), needs = setOf(Need.APP), available = available) {
        if (available) launchApp(appId) else notOnTv(title)
    }

    fun input(inputId: String, label: String, available: Boolean = true) = RemoteAction(INPUT_PREFIX + inputId, label,
        ActionGroup.INPUTS, ActionIcon.Image(R.drawable.ic_input), needs = setOf(Need.INPUT), available = available) {
        if (available) switchInput(inputId) else notOnTv(label)
    }

    /** Stands in for an id nothing here can name, so a stored button never turns invisible. */
    private fun missing(id: String, name: String?) = (name ?: "Unknown").let { shown ->
        RemoteAction(id, shown, ActionGroup.TV, ActionIcon.Word("?"), available = false) { notOnTv(shown) }
    }

    /**
     * The button for a stored [id]. The TV's own lists, where there are any, say what it still has
     * and what it is called now; [saved] is the name it was added with.
     */
    fun resolve(
        id: String,
        saved: String?,
        installed: () -> Map<String, String>? = { null },
        shortcut: (String) -> String? = { null },
        inputs: () -> Map<String, String> = { emptyMap() },
        picture: (String) -> String? = { null }
    ): RemoteAction {
        if (id.startsWith(APP_PREFIX)) {
            val appId = id.removePrefix(APP_PREFIX)
            val apps = installed()
            val title = apps?.get(appId) ?: saved ?: shortcut(appId) ?: "App"
            return app(appId, title, available = apps == null || appId in apps)
        }
        if (id.startsWith(INPUT_PREFIX)) {
            val inputId = id.removePrefix(INPUT_PREFIX)
            val list = inputs()
            // The antenna is an app to webOS and never in its input list
            val tv = inputId == LIVE_TV_APP
            val label = list[inputId] ?: saved ?: if (tv) "TV" else "Input"
            return input(inputId, label, available = tv || list.isEmpty() || inputId in list)
        }
        return find(id, pictureLabel = { picture(it) ?: saved }) ?: missing(id, saved)
    }

    // Named with their group, since "Standard" alone says nothing on a button
    fun soundMode(mode: String, label: String) = RemoteAction(SOUND_PREFIX + mode, "Sound: $label",
        ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_sound), needs = setOf(Need.TV_SUPPORT)) { setSoundMode(mode) }

    fun pictureMode(mode: String, label: String) = RemoteAction(PICTURE_PREFIX + mode, "Picture: $label",
        ActionGroup.SOUND_PICTURE, ActionIcon.Image(R.drawable.ic_picture), needs = setOf(Need.TV_SUPPORT)) { setPictureMode(mode) }

    /**
     * The action stored as [id], or null for an empty slot: an id from a newer version, or an app,
     * input or mode that the lookup cannot name, which is one the TV does not have.
     */
    fun find(
        id: String,
        appTitle: (String) -> String? = { null },
        inputLabel: (String) -> String? = { null },
        pictureLabel: (String) -> String? = { null }
    ): RemoteAction? {
        fun named(prefix: String, label: (String) -> String?, make: (String, String) -> RemoteAction): RemoteAction? {
            val rest = id.removePrefix(prefix)
            return label(rest)?.let { make(rest, it) }
        }
        return when {
            id.startsWith(APP_PREFIX) -> named(APP_PREFIX, appTitle, ::app)
            id.startsWith(INPUT_PREFIX) -> named(INPUT_PREFIX, inputLabel, ::input)
            id.startsWith(PICTURE_PREFIX) -> named(PICTURE_PREFIX, pictureLabel, ::pictureMode)
            id.startsWith(SOUND_PREFIX) -> named(SOUND_PREFIX, { mode -> soundModes.firstOrNull { it.first == mode }?.second }, ::soundMode)
            else -> byId[id]
        }
    }

    private fun key(id: String, name: String, group: ActionGroup, icon: ActionIcon, key: String,
                    label: String = name, description: String = name) =
        RemoteAction(id, name, group, icon, label = label, description = description) { press(key) }

    private fun arrow(id: String, name: String, res: Int, arrow: Arrow) =
        RemoteAction(id, name, ActionGroup.NAVIGATION, ActionIcon.Image(res),
            hold = ActionHold.Repeat { arrow(arrow) }) { arrow(arrow).run { down(); up() } }

    private fun colorKey(id: String, name: String, fill: Int) =
        RemoteAction(id, name, ActionGroup.COLOR_KEYS, ActionIcon.Blank, fill = fill) { press(name.uppercase()) }
}
