package com.nic.lgpower

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NowPlayingTest {

    private fun media(vararg apps: Pair<String, String>) = JSONObject(
        """{"foregroundAppInfo":[${apps.joinToString { """{"appId":"${it.first}","playState":"${it.second}"}""" }}]}""")

    private fun front(id: String) = JSONObject().put("appId", id)

    @Test fun saysTheAppAndWhetherItPlays() {
        assertEquals(NowLine("Disney+", "Playing"), nowLine(true, "disney", "Disney+", media("disney" to "playing")))
        assertEquals(NowLine("Disney+", "Paused"), nowLine(true, "disney", "Disney+", media("disney" to "paused")))
    }

    @Test fun onlyTheAppWhenTheTvDoesNotSay() {
        assertEquals(NowLine("Netflix"), nowLine(true, "netflix", "Netflix", null))
        assertEquals(NowLine("Netflix"), nowLine(true, "netflix", "Netflix", media("netflix" to "loaded")))
        // Another app's sound in the background is not this one's state
        assertEquals(NowLine("Netflix"), nowLine(true, "netflix", "Netflix", media("spotify" to "playing")))
    }

    @Test fun homeScreenOffAndNotYetKnown() {
        assertEquals(NowLine("Home screen"), nowLine(true, HOME_APP, null, null))
        assertEquals(NowLine("TV is off"), nowLine(false, "netflix", "Netflix", media("netflix" to "playing")))
        assertEquals(NowLine(), nowLine(null, "netflix", "Netflix", null))
        assertEquals(NowLine(), nowLine(true, null, null, null))
    }

    @Test fun anAppWithoutANameIsNeverShownByItsId() {
        assertNull(appName("com.webos.app.browser", emptyMap(), emptyList()))
        assertEquals(NowLine(), nowLine(true, "com.webos.app.browser", null, null))
        assertEquals(NowLine("Playing"), nowLine(true, "x.y", null, media("x.y" to "playing")))
    }

    @Test fun namesComeFromTheTvThenItsInputs() {
        val inputs = listOf(WebOsClient.InputSource("HDMI_2", "PlayStation 5"))
        assertEquals("Stremio", appName("io.strem.tv", mapOf("io.strem.tv" to "Stremio"), inputs))
        assertEquals("PlayStation 5", appName("com.webos.app.hdmi2", emptyMap(), inputs))
        assertEquals("HDMI 1", appName("com.webos.app.hdmi1", emptyMap(), inputs))
        assertEquals("Live TV", appName("com.webos.app.livetv", emptyMap(), inputs))
        assertEquals("Home screen", appName(HOME_APP, mapOf(HOME_APP to "Home Dashboard"), inputs))
    }

    @Test fun theFrontAppFallsBackToTheOnePlaying() {
        val playing = media("a" to "unloaded", "netflix" to "playing")
        assertEquals("youtube", frontApp(front("youtube"), playing))
        assertEquals("netflix", frontApp(null, playing))
        assertEquals("netflix", frontApp(front(""), playing))
        assertNull(frontApp(null, media("a" to "unloaded")))
        assertNull(frontApp(null, null))
    }

    @Test fun aShortcutKeepsItsNameOnceTheTvsAppListArrives() {
        val youtube = "youtube.leanback.v4"
        val shortcuts = listOf(WebOsClient.TvApp(youtube, "YouTube", null))
        val before = knownNames(emptyMap(), shortcuts)
        val after = knownNames(mapOf(youtube to "YouTube AdFree", "netflix" to "Netflix"), shortcuts)
        assertEquals("YouTube", appName(youtube, before, emptyList()))
        assertEquals("YouTube", appName(youtube, after, emptyList()))
        assertEquals("Netflix", appName("netflix", after, emptyList()))
    }
}
