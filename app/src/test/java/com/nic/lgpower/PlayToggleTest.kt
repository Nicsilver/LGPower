package com.nic.lgpower

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayToggleTest {

    private fun report(vararg apps: Pair<String, String>) = JSONObject().put("foregroundAppInfo",
        org.json.JSONArray(apps.map { (id, state) -> JSONObject().put("appId", id).put("playState", state) }))

    @Test fun reportedStateDecidesWhateverWasSentLast() {
        for (last in listOf(null, "PLAY", "PAUSE")) {
            assertEquals("PAUSE", playPauseKey(PlayState.PLAYING, last))
            assertEquals("PLAY", playPauseKey(PlayState.PAUSED, last))
        }
    }

    @Test fun withoutAStateTheKeysTakeTurnsStartingWithPause() {
        val toggle = PlayToggle()
        assertEquals(listOf("PAUSE", "PLAY", "PAUSE"), List(3) { toggle.press() })
    }

    @Test fun aRejectedCallTakesTurns() {
        val toggle = PlayToggle()
        toggle.report(null)
        assertEquals("PAUSE", toggle.press())
        toggle.report(null)
        assertEquals("PLAY", toggle.press())
    }

    @Test fun aQuickSecondPressDoesTheOpposite() {
        val toggle = PlayToggle()
        toggle.report(report("youtube" to "paused"))
        assertEquals("PLAY", toggle.press())
        assertEquals("PAUSE", toggle.press())
    }

    @Test fun theNextReportWinsOverTheAssumedState() {
        val toggle = PlayToggle()
        toggle.report(report("youtube" to "playing"))
        assertEquals("PAUSE", toggle.press())
        toggle.report(report("youtube" to "playing"))
        assertEquals("PAUSE", toggle.press())
    }

    @Test fun loadingStepsAreNotAState() {
        val toggle = PlayToggle()
        toggle.report(report("drtv" to "paused"))
        assertEquals("PLAY", toggle.press())
        for (step in listOf("unloaded", "starting", "loaded")) toggle.report(report("drtv" to step))
        assertEquals("PAUSE", toggle.press())
    }

    @Test fun loadingStepsKeepTheSameAppsState() {
        val toggle = PlayToggle()
        toggle.report(report("drtv" to "paused"))
        toggle.report(report("drtv" to "loaded"))
        assertEquals("PLAY", toggle.press())
    }

    @Test fun aStateFromAnAppNoLongerInFrontIsDropped() {
        for (next in listOf(report(), report("netflix" to "loaded"))) {
            val toggle = PlayToggle()
            toggle.report(report("youtube" to "paused"))
            toggle.report(next)
            assertEquals("PAUSE", toggle.press())
        }
    }

    @Test fun aNewAppStartsWithPauseAgain() {
        val toggle = PlayToggle()
        toggle.report(report("youtube" to "playing"))
        assertEquals("PAUSE", toggle.press())
        toggle.report(report())
        assertEquals("PAUSE", toggle.press())
    }

    @Test fun repeatedEmptyReportsKeepTakingTurns() {
        val toggle = PlayToggle()
        toggle.report(report())
        assertEquals("PAUSE", toggle.press())
        toggle.report(report())
        assertEquals("PLAY", toggle.press())
    }
}
