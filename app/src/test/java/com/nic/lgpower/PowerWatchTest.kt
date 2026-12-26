package com.nic.lgpower

import com.nic.lgpower.WebOsClient.Presence
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private fun error(text: String) = JSONObject().put("type", "error").put("error", text).put("payload", JSONObject())
private fun noService() = error("404 no such service or method")
private fun state(value: String) =
    JSONObject().put("type", "response").put("payload", JSONObject().put("returnValue", true).put("state", value))

/**
 * A session that answers each ask with the next of [answers] (null is silence) and dies on the
 * [diesAtWait]th time the follower waits on it. A follower that would wait for good ends the test.
 */
private class FakeLink(vararg answers: JSONObject?, private val diesAtWait: Int = Int.MAX_VALUE) : PowerLink {
    private val script = ArrayDeque(answers.toList())
    private var waits = 0
    var asks = 0
    var drops = 0
    val ended = mutableListOf<Boolean>()
    var power = AssumedPower()
    var onAsk: (Int) -> Unit = {}
    /** Sent on the same subscription after the real state it opened with. */
    var later: JSONObject? = null
    override var reportsPower = false

    override fun powerReported() { reportsPower = true; power.reported() }
    override fun assumePower() = power.assume()

    override var alive = true
        private set

    override fun askPowerState(reply: (JSONObject) -> Unit): String {
        asks++
        onAsk(asks)
        script.removeFirstOrNull()?.let(reply)
        later?.let(reply)
        return "k$asks"
    }

    override fun endPowerState(id: String, tellTv: Boolean) { ended += tellTv }

    override fun awaitDeath() { alive = false }

    override fun awaitDeath(maxMs: Long): Boolean {
        if (++waits >= diesAtWait) alive = false
        return !alive
    }

    override fun drop() {
        drops++
        alive = false
    }
}

class PowerWatchTest {
    private val published = mutableListOf<Presence>()

    private fun follow(link: FakeLink) =
        followPowerState(link, { published += it }, confirmMs = 1, askAgainMs = 1, replyMs = 20)

    @Test fun aTvWithoutThePowerServiceCountsAsOn() {
        val link = FakeLink(noService(), noService(), noService(), noService(), diesAtWait = 4)
        follow(link)
        assertEquals(1, published.size)
        assertSame(ASSUMED_ON, published.single())
        assertTrue(ASSUMED_ON.isOn)
        assertEquals(4, link.asks)
        // A refused subscription is not one the TV holds
        assertEquals(List(4) { false }, link.ended)
    }

    @Test fun oneRefusalIsNotEnough() {
        val link = FakeLink(noService(), diesAtWait = 1)
        follow(link)
        assertTrue(published.isEmpty())
    }

    @Test fun aRealStateAfterATransientRefusalWins() {
        val link = FakeLink(noService(), state("Active Standby"))
        follow(link)
        assertEquals(listOf<Presence>(Presence.Reported("Active Standby", null)), published)
        assertEquals(2, link.asks)
        assertEquals(listOf(false, true), link.ended)
    }

    @Test fun aRealStateTakesOverFromTheAssumedOne() {
        val link = FakeLink(noService(), noService(), state("Active Standby"))
        follow(link)
        assertEquals(listOf(ASSUMED_ON, Presence.Reported("Active Standby", null)), published)
        assertEquals(3, link.asks)
    }

    @Test fun aTvKnownToReportItsStateIsNeverAssumedOn() {
        val link = FakeLink(noService(), noService(), noService(), noService(), state("Active Standby"))
        link.reportsPower = true
        follow(link)
        assertEquals(listOf(Presence.Unknown, Presence.Reported("Active Standby", null)), published)
        assertEquals(5, link.asks)
    }

    @Test fun aTvKnownToReportItsStateIsNotDroppedForALateAnswer() {
        val link = FakeLink(noService(), noService(), null)
        link.reportsPower = true
        // The third ask is never answered; the socket goes on its own well past the reply limit
        val death = Thread { Thread.sleep(200); link.awaitDeath() }
        link.onAsk = { if (it == 3) death.start() }
        follow(link)
        assertEquals(0, link.drops)
    }

    @Test fun aServiceThatGoesAwayAfterAStateIsUnknownAgain() {
        val link = FakeLink(state("Active"))
        link.later = noService()
        follow(link)
        assertEquals(listOf(Presence.Reported("Active", null), Presence.Unknown), published)
        assertEquals(1, link.asks)
    }

    @Test fun ourTurnOffCountsAsOffForTheRestOfTheSession() {
        val link = FakeLink(*Array(6) { noService() }, diesAtWait = 6)
        link.onAsk = { if (it == 4) assertTrue(link.power.tookTurnOff()) }
        follow(link)
        assertEquals(listOf<Presence>(ASSUMED_ON, ASSUMED_OFF), published)
        assertEquals(false, ASSUMED_OFF.isOn)
    }

    @Test fun aLaterSessionIsOffOnlyWhileTheTvGoesDown() {
        var now = 0L
        val link = FakeLink(*Array(6) { noService() }, diesAtWait = 6)
        link.power = AssumedPower(offUntil = 10) { now }
        link.onAsk = { now = it * 3L }
        follow(link)
        assertEquals(listOf<Presence>(ASSUMED_OFF, ASSUMED_ON), published)
    }

    @Test fun turnOffIsNoSignOnATvThatReportsItsState() {
        val power = AssumedPower()
        assertEquals(false, power.tookTurnOff())
        power.assume()
        assertTrue(power.tookTurnOff())
        power.reported()
        assertEquals(false, power.isOff)
        assertEquals(false, power.tookTurnOff())
    }

    @Test fun thePowerServiceIsRememberedPerTvAndPairing() {
        val prefs = MemPrefs()
        PowerServiceMemory.note(prefs, "a")
        assertEquals(false, PowerServiceMemory.has(prefs, "a"))
        prefs.map["client_key"] = "k1"
        PowerServiceMemory.note(prefs, "a")
        assertTrue(PowerServiceMemory.has(prefs, "a"))
        assertEquals(false, PowerServiceMemory.has(prefs, "b"))
        prefs.map["client_key"] = "k2"
        assertEquals(false, PowerServiceMemory.has(prefs, "a"))
    }

    @Test fun otherErrorsStayUnknownAndAreNotAskedAgain() {
        for (text in listOf("401 insufficient permissions", "404 application not found", "500 Application error")) {
            published.clear()
            val link = FakeLink(error(text))
            follow(link)
            assertEquals(listOf<Presence>(Presence.Unknown), published)
            assertEquals(1, link.asks)
        }
    }

    @Test fun aTvThatStopsAnsweringIsDropped() {
        val link = FakeLink(noService(), noService(), null)
        follow(link)
        assertEquals(1, link.drops)
        assertEquals(3, link.asks)
        assertEquals(listOf<Presence>(ASSUMED_ON), published)
    }

    @Test fun aSocketThatDropsEndsTheFollowing() {
        val link = FakeLink(noService(), noService(), noService(), diesAtWait = 3)
        follow(link)
        assertEquals(0, link.drops)
        assertEquals(3, link.asks)
    }

    @Test fun aHangUpRightAfterRegisteringTakesTheAssumedOnBack() {
        val end = afterPowerSession(ASSUMED_ON, livedMs = 600, replaced = false, retryMs = 5_000)
        assertEquals(Presence.Unreachable, end.retract)
        assertEquals(5_000L, end.pauseMs)
    }

    @Test fun aDroppedSessionThatLastedIsReconnectedAtOnce() {
        val end = afterPowerSession(ASSUMED_ON, livedMs = 60_000, replaced = false, retryMs = 5_000)
        assertNull(end.retract)
        assertEquals(0L, end.pauseMs)
    }

    // A reported "Active" equals the assumed one field for field and must not be treated as it
    @Test fun aReportedStateIsNeverTakenBack() {
        val end = afterPowerSession(Presence.Reported("Active", null), livedMs = 600, replaced = false, retryMs = 5_000)
        assertNull(end.retract)
        assertEquals(5_000L, end.pauseMs)
    }

    @Test fun aFailedScreenOffPutsTheButtonOutAndItTakesAnotherTap() {
        val shown = mutableListOf<Boolean>()
        val button = ScreenOffLatch { shown += it }
        for (failure in listOf(WebOsClient.Result.Error("Timeout"), WebOsClient.Result.NeedsPairing, null)) {
            assertTrue(button.tap())
            button.settled(failure)
            assertEquals(false, button.lit)
        }
        assertEquals(listOf(true, false, true, false, true, false), shown)
        assertTrue(button.tap())
        button.settled(WebOsClient.Result.Success)
        assertTrue(button.lit)
        assertEquals(false, button.tap())
    }

    @Test fun aScreenOffTheTvReportedOutlivesTheCallsTimeout() {
        val button = ScreenOffLatch {}
        button.tap()
        button.set(true)
        button.settled(WebOsClient.Result.Error("Timeout"))
        assertTrue(button.lit)
    }

    @Test fun aDragSaysOnceThatTheTvTakesNoSettings() {
        val shown = mutableListOf<String>()
        val notice = SettingsNotice { shown += it }
        val refused = settingsResult(WebOsClient.Result.Error("404 no such service or method"))
        val other = WebOsClient.Result.Error("401 insufficient permissions")
        assertSame(other, settingsResult(other))
        notice.begin()
        notice.result(settingsResult(other))
        notice.result(WebOsClient.Result.Success)
        repeat(3) { notice.result(refused) }
        assertEquals(listOf(NO_SETTINGS_MESSAGE), shown)
        notice.begin()
        notice.result(refused)
        assertEquals(2, shown.size)
    }

    @Test fun onlyAMissingServiceGetsThePlainScreenOffMessage() {
        assertEquals(WebOsClient.Result.Error(NO_SCREEN_OFF_MESSAGE),
            screenOffResult(WebOsClient.Result.Error("404 no such service or method")))
        val other = WebOsClient.Result.Error("401 insufficient permissions")
        assertSame(other, screenOffResult(other))
        assertSame(WebOsClient.Result.Success, screenOffResult(WebOsClient.Result.Success))
    }
}
