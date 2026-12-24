package com.nic.lgpower

import org.json.JSONObject

enum class PlayState { PLAYING, PAUSED }

// webOS ignores every toggle key name, so each press has to choose PLAY or PAUSE
fun playPauseKey(reported: PlayState?, lastSent: String?): String = when (reported) {
    PlayState.PLAYING -> "PAUSE"
    PlayState.PAUSED -> "PLAY"
    null -> if (lastSent == "PAUSE") "PLAY" else "PAUSE"
}

class PlayToggle {
    private var apps: String? = null
    private var reported: PlayState? = null
    private var lastSent: String? = null
    // What holds if every key still on its way fails
    private var settledReport: PlayState? = null
    private var settledSent: String? = null

    fun press(): String = playPauseKey(reported, lastSent).also(::sent)

    // What the TV said before this key no longer holds; its next report takes over again
    fun sent(key: String) {
        lastSent = key
        reported = null
    }

    /** How the key passed to [sent] ended. One that never reached the TV must not leave the state flipped. */
    fun settled(key: String, delivered: Boolean) {
        if (delivered) {
            settledReport = null
            settledSent = key
        } else {
            reported = settledReport
            lastSent = settledSent
        }
    }

    /** [payload] is a getForegroundAppInfo answer, null when there is none to go by. */
    fun report(payload: JSONObject?) {
        read(payload)
        settledReport = reported
    }

    private fun read(payload: JSONObject?) {
        val list = payload?.optJSONArray("foregroundAppInfo")
        if (list == null) {
            reported = null
            return
        }
        val entries = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        val now = entries.map { it.optString("appId") }.distinct().sorted().joinToString()
        // Both belong to whatever was in front at the time
        if (apps != null && apps != now) {
            reported = null
            lastSent = null
            settledSent = null
        }
        apps = now
        // unloaded/starting/loaded are steps on the way to one of these two, not states to act on
        val states = entries.map { it.optString("playState") }
        if ("playing" in states) reported = PlayState.PLAYING
        else if ("paused" in states) reported = PlayState.PAUSED
    }
}
