package com.nic.lgpower

import org.json.JSONObject

/** One hand's top line: [title] in large, [detail] under it. */
data class NowLine(val title: String = "", val detail: String = "")

const val HOME_APP = "com.webos.app.home"

/**
 * A name for [appId] that is fit to show: what the TV calls it in [known], else what it calls the
 * input, else nothing. An id is never shown.
 */
fun appName(appId: String, known: Map<String, String>, inputs: List<WebOsClient.InputSource>): String? {
    if (appId == HOME_APP) return "Home screen"
    known[appId]?.let { return it }
    if (appId == "com.webos.app.livetv") return "Live TV"
    val port = Regex("com\\.webos\\.app\\.hdmi(\\d)").matchEntire(appId)?.groupValues?.get(1) ?: return null
    return inputs.firstOrNull { it.id == "HDMI_$port" }?.label ?: "HDMI $port"
}

/**
 * What the TV calls its apps, with the user's own shortcut names winning, so a name already on
 * screen does not change once the TV's app list arrives.
 */
fun knownNames(tvTitles: Map<String, String>, shortcuts: List<WebOsClient.TvApp>): Map<String, String> =
    tvTitles + shortcuts.associate { it.id to it.title }

private fun mediaEntries(media: JSONObject?): List<JSONObject> {
    val list = media?.optJSONArray("foregroundAppInfo") ?: return emptyList()
    return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
}

/** The app in front: what the TV names as such, else the one it says is playing something. */
fun frontApp(foreground: JSONObject?, media: JSONObject?): String? =
    foreground?.optString("appId")?.takeIf { it.isNotEmpty() }
        ?: mediaEntries(media).firstOrNull { playStateOf(listOf(it)) != null }?.optString("appId")?.takeIf { it.isNotEmpty() }

private fun playStateOf(entries: List<JSONObject>): PlayState? {
    val states = entries.map { it.optString("playState") }
    return when {
        "playing" in states -> PlayState.PLAYING
        "paused" in states -> PlayState.PAUSED
        else -> null
    }
}

/**
 * [on] is null until the TV has said whether it is. [name] is null when nothing fit to show is
 * known about the app in front.
 */
fun nowLine(on: Boolean?, appId: String?, name: String?, media: JSONObject?): NowLine {
    if (on == null) return NowLine()
    if (!on) return NowLine("TV is off")
    if (appId == null) return NowLine()
    if (appId == HOME_APP) return NowLine("Home screen")
    val state = when (playStateOf(mediaEntries(media).filter { it.optString("appId") == appId })) {
        PlayState.PLAYING -> "Playing"
        PlayState.PAUSED -> "Paused"
        null -> ""
    }
    return if (name != null) NowLine(name, state) else NowLine(state)
}
