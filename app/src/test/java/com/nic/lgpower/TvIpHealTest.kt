package com.nic.lgpower

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class MemPrefs : SharedPreferences {
    val map = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String, defValue: String?) = map[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
    override fun getInt(key: String, defValue: Int) = map[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long) = map[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float) = map[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = map[key] as? Boolean ?: defValue
    override fun contains(key: String) = map.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val pending = HashMap<String, Any?>()
        val removed = HashSet<String>()
        override fun putString(key: String, value: String?) = apply { pending[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
        override fun putInt(key: String, value: Int) = apply { pending[key] = value }
        override fun putLong(key: String, value: Long) = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
        override fun remove(key: String) = apply { removed.add(key) }
        override fun clear() = apply { map.clear() }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            removed.forEach { map.remove(it) }
            pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }
    }
}

/** The phone replaced by values: no network, and the "background thread" runs in the test's own. */
private class FakeEnv(override val prefs: MemPrefs, var lan: Boolean = true) : HealEnv {
    var clock = 0L
    var sweeps = 0
    val asked = ArrayList<String>()
    var found: List<TvDiscovery.Found> = emptyList()
    var onFingerprint: () -> Unit = {}
    var fingerprints = HashMap<String, String?>()
    override fun fingerprint(ip: String): String? { asked.add(ip); onFingerprint(); return fingerprints[ip] }
    override fun discover(): List<TvDiscovery.Found> { sweeps++; return found }
    override fun hasLan() = lan
    override fun now() = clock
    override fun async(name: String, block: () -> Unit) = block()
    override fun log(msg: String) {}
}

class TvIpHealTest {
    private fun found(ip: String, udn: String?) = TvDiscovery.Found(ip, udn)

    @Test fun theSavedTvIsFoundAtItsNewAddress() {
        val r = healTarget("udn-a", "192.168.1.20", listOf(found("192.168.1.31", "udn-a")))
        assertEquals("192.168.1.31", r)
    }

    @Test fun noTvWithTheSavedUdnLeavesTheAddressAlone() {
        assertNull(healTarget("udn-a", "192.168.1.20", listOf(found("192.168.1.31", "udn-b"))))
        assertNull(healTarget("udn-a", "192.168.1.20", emptyList()))
    }

    @Test fun aTvWithoutAnyFingerprintIsNeverTaken() {
        assertNull(healTarget("udn-a", "192.168.1.20", listOf(found("192.168.1.31", null))))
    }

    @Test fun severalTvsFoundPicksOnlyTheMatchingOne() {
        val r = healTarget("udn-b", "192.168.1.20", listOf(
            found("192.168.1.30", "udn-a"), found("192.168.1.31", "udn-b"), found("192.168.1.32", null), found("192.168.1.33", "udn-c")))
        assertEquals("192.168.1.31", r)
    }

    @Test fun aTvThatIsStillAtItsSavedAddressStaysPut() {
        assertNull(healTarget("udn-a", "192.168.1.20", listOf(found("192.168.1.20", "udn-a"), found("192.168.1.31", "udn-a"))))
    }

    @Test fun noStoredUdnMeansNoHealing() {
        assertNull(healTarget("", "192.168.1.20", listOf(found("192.168.1.31", ""), found("192.168.1.32", null))))
    }

    @Test fun udnsCompareWithoutPrefixAndCase() {
        assertTrue(sameUdn("uuid:ABC-1", "abc-1"))
        assertFalse(sameUdn("", ""))
        assertFalse(sameUdn(null, "abc"))
    }

    private fun twoTvs(): Triple<MemPrefs, TvStore.Tv, TvStore.Tv> {
        val p = MemPrefs()
        p.edit().putString("tv_ip", "10.0.0.5").putString("tv_mac", "AA").putString("client_key", "key-a").apply()
        val a = TvStore.addFromLive(p, "A", "udn-a")
        p.edit().putString("tv_ip", "10.0.0.6").putString("tv_mac", "BB").putString("client_key", "key-b").apply()
        val b = TvStore.addFromLive(p, "B", "udn-b")
        return Triple(p, a, b)
    }

    @Test fun healMovesTheLivePrefAndTheEntryOfTheActiveTv() {
        val (p, _, b) = twoTvs()
        assertTrue(TvStore.healIp(p, b.id, "10.0.0.6", "10.0.0.60"))
        assertEquals("10.0.0.60", p.getString("tv_ip", ""))
        assertEquals("10.0.0.60", TvStore.list(p).first { it.id == b.id }.ip)
        assertEquals("key-b", p.getString("client_key", ""))
    }

    @Test fun aSearchForTheOldTvDoesNotTouchTheTvSwitchedTo() {
        val (p, a, b) = twoTvs()
        // The search started while A was active; the user switched to B before it finished
        TvStore.switchTo(p, b.id)
        assertTrue(TvStore.healIp(p, a.id, "10.0.0.5", "10.0.0.50"))
        assertEquals("10.0.0.6", p.getString("tv_ip", ""))
        assertEquals("key-b", p.getString("client_key", ""))
        assertEquals("10.0.0.50", TvStore.list(p).first { it.id == a.id }.ip)
        // Switching back brings A up at the new address with its own key
        TvStore.switchTo(p, a.id)
        assertEquals("10.0.0.50", p.getString("tv_ip", ""))
        assertEquals("key-a", p.getString("client_key", ""))
    }

    @Test fun anAddressEditedMeanwhileWins() {
        val (p, _, b) = twoTvs()
        p.edit().putString("tv_ip", "10.0.0.77").apply()
        assertFalse(TvStore.healIp(p, b.id, "10.0.0.6", "10.0.0.60"))
        assertEquals("10.0.0.77", p.getString("tv_ip", ""))
    }

    @Test fun nothingIsWrittenWhileTheLivePrefsAreClearedForAnAdd() {
        val (p, _, b) = twoTvs()
        TvStore.beginAdd(p)
        assertFalse(TvStore.healIp(p, b.id, "10.0.0.6", "10.0.0.60"))
        assertEquals("", p.getString("tv_ip", ""))
        TvStore.cancelAdd(p)
        assertEquals("10.0.0.6", p.getString("tv_ip", ""))
    }

    @Test fun aRemovedTvIsIgnored() {
        val (p, a, b) = twoTvs()
        TvStore.remove(p, a.id)
        assertFalse(TvStore.healIp(p, a.id, "10.0.0.5", "10.0.0.50"))
        assertEquals("10.0.0.6", TvStore.list(p).first { it.id == b.id }.ip)
    }

    @Test fun aMissingUdnIsFilledOnceForTheMatchingAddress() {
        val p = MemPrefs()
        p.edit().putString("tv_ip", "10.0.0.5").putString("client_key", "k").apply()
        val tv = TvStore.list(p).single()
        assertFalse(TvStore.fillUdn(p, tv.id, "10.0.0.99", "udn-x"))
        assertTrue(TvStore.fillUdn(p, tv.id, "10.0.0.5", "udn-x"))
        assertFalse(TvStore.fillUdn(p, tv.id, "10.0.0.5", "udn-y"))
        assertEquals("udn-x", TvStore.list(p).single().udn)
    }

    @Test fun aUdnAnotherSavedTvHasIsNotCopied() {
        val (p, a, _) = twoTvs()
        p.edit().putString("tv_ip", "10.0.0.8").apply()
        val c = TvStore.addFromLive(p, "C")
        assertFalse(TvStore.fillUdn(p, c.id, "10.0.0.8", "udn-a"))
        assertEquals("", TvStore.list(p).first { it.id == c.id }.udn)
        assertEquals("udn-a", TvStore.list(p).first { it.id == a.id }.udn)
    }

    @Test fun sweepsAreSpacedAndStopAfterTheLast() {
        val b = HealBudget(listOf(10L, 20L))
        b.reset(0)
        assertTrue(b.tryStart(0))
        assertFalse(b.tryStart(9))
        assertTrue(b.tryStart(10))
        assertFalse(b.tryStart(29))
        assertTrue(b.tryStart(30))
        assertFalse(b.tryStart(10_000))
        b.reset(10_000, firstDelayMs = 8)
        assertFalse(b.tryStart(10_007))
        assertTrue(b.tryStart(10_008))
    }

    private val dead = "10.0.0.99"
    private fun oneTv(udn: String = "udn-a", ip: String = dead, key: String = "k"): Pair<FakeEnv, TvIpHealer> {
        val p = MemPrefs()
        p.edit().putString("tv_ip", ip).putString("client_key", key).apply()
        if (udn.isNotEmpty()) TvStore.fillUdn(p, TvStore.list(p).single().id, ip, udn)
        val env = FakeEnv(p).apply { found = listOf(found("10.0.0.2", "udn-a")) }
        return env to TvIpHealer().also { it.begin(0) }
    }

    private fun report(h: TvIpHealer, env: FakeEnv, p: WebOsClient.Presence, neverOpened: Boolean = true): Boolean {
        var moved = false
        h.onPresence(env, p, neverOpened) { moved = true }
        return moved
    }

    @Test fun anUnreachableTvFoundElsewhereIsMoved() {
        val (env, h) = oneTv()
        assertTrue(report(h, env, WebOsClient.Presence.Unreachable))
        assertEquals("10.0.0.2", env.prefs.getString("tv_ip", ""))
        assertEquals("10.0.0.2", TvStore.active(env.prefs)!!.ip)
        assertEquals("k", env.prefs.getString("client_key", ""))
    }

    @Test fun aSocketThatOpenedIsATvInStandbyNotAMovedOne() {
        val (env, h) = oneTv()
        assertFalse(report(h, env, WebOsClient.Presence.Unreachable, neverOpened = false))
        assertTrue(env.asked.isEmpty())
        assertEquals(dead, env.prefs.getString("tv_ip", ""))
    }

    @Test fun aPairingPromptSearchesOnlyWithAStoredKey() {
        val (env, h) = oneTv()
        assertTrue(report(h, env, WebOsClient.Presence.NeedsPairing))
        val (env2, h2) = oneTv(key = "")
        assertFalse(report(h2, env2, WebOsClient.Presence.NeedsPairing))
        assertEquals(0, env2.sweeps)
    }

    @Test fun aTvSavedWithoutAUdnIsNotSearchedFor() {
        val (env, h) = oneTv(udn = "")
        assertFalse(report(h, env, WebOsClient.Presence.Unreachable))
        assertTrue(env.asked.isEmpty())
        assertEquals(0, env.sweeps)
    }

    @Test fun aTvThatStillAnswersAtItsAddressStartsNoSweep() {
        val (env, h) = oneTv()
        env.fingerprints[dead] = "udn-a"
        assertFalse(report(h, env, WebOsClient.Presence.Unreachable))
        assertEquals(0, env.sweeps)
    }

    @Test fun noSweepStartsWhenTheAppLeavesDuringTheFingerprint() {
        val (env, h) = oneTv()
        env.onFingerprint = { h.end() }
        assertFalse(report(h, env, WebOsClient.Presence.Unreachable))
        assertEquals(0, env.sweeps)
        assertEquals(dead, env.prefs.getString("tv_ip", ""))
    }

    @Test fun aResultThatArrivesAfterTheAppLeftIsDropped() {
        val (env, h) = oneTv()
        env.found = listOf(found("10.0.0.2", "udn-a"))
        val discoverEnd = object : HealEnv by env {
            override fun discover(): List<TvDiscovery.Found> { h.end(); return env.discover() }
        }
        var moved = false
        h.onPresence(discoverEnd, WebOsClient.Presence.Unreachable, true) { moved = true }
        assertFalse(moved)
        assertEquals(dead, env.prefs.getString("tv_ip", ""))
    }

    @Test fun reportsAreIgnoredWhileTheHealIsEnded() {
        val (env, h) = oneTv()
        h.end()
        assertFalse(report(h, env, WebOsClient.Presence.Unreachable))
        assertTrue(env.asked.isEmpty())
        h.begin(0)
        assertTrue(report(h, env, WebOsClient.Presence.Unreachable))
    }

    @Test fun noSearchOnMobileDataAndTheBudgetIsKept() {
        val (env, h) = oneTv()
        env.lan = false
        repeat(6) { assertFalse(report(h, env, WebOsClient.Presence.Unreachable)) }
        assertEquals(0, env.sweeps)
        assertTrue(env.asked.isEmpty())
        env.lan = true
        assertTrue(report(h, env, WebOsClient.Presence.Unreachable))
    }

    @Test fun aRegisteredConnectionFillsAMissingUdnOncePerForegroundSession() {
        val (env, h) = oneTv(udn = "", ip = "10.0.0.5")
        val reported = WebOsClient.Presence.Reported("Active", null)
        report(h, env, reported)
        assertEquals("", TvStore.active(env.prefs)!!.udn)
        report(h, env, reported)
        assertEquals(1, env.asked.size)
        env.fingerprints["10.0.0.5"] = "udn-x"
        h.begin(0)
        report(h, env, reported)
        assertEquals("udn-x", TvStore.active(env.prefs)!!.udn)
    }

    @Test fun aUdnFetchedAfterTheAppLeftIsNotStored() {
        val (env, h) = oneTv(udn = "", ip = "10.0.0.5")
        env.fingerprints["10.0.0.5"] = "udn-x"
        env.onFingerprint = { h.end() }
        report(h, env, WebOsClient.Presence.Reported("Active", null))
        assertEquals("", TvStore.active(env.prefs)!!.udn)
    }

    @Test fun aGoodConnectionGivesASpentBudgetANewStartAtMostOncePerGap() {
        val (env, h) = oneTv()
        env.found = emptyList()
        for (at in listOf(0L, 15_000L, 45_000L, 105_000L, 200_000L)) {
            env.clock = at
            report(h, env, WebOsClient.Presence.Unreachable)
        }
        assertEquals(4, env.sweeps)
        env.clock = 300_000L
        report(h, env, WebOsClient.Presence.Reported("Active", null))
        report(h, env, WebOsClient.Presence.Unreachable)
        assertEquals(4, env.sweeps)
        env.clock = 700_000L
        report(h, env, WebOsClient.Presence.Reported("Active", null))
        report(h, env, WebOsClient.Presence.Unreachable)
        assertEquals(5, env.sweeps)
    }

    @Test fun refillsOfTheBudgetAreRateLimited() {
        val b = HealBudget(listOf(10L), refillGapMs = 1_000L)
        b.reset(0)
        assertTrue(b.tryStart(0))
        assertTrue(b.tryStart(10))
        assertFalse(b.tryStart(20))
        b.refill()
        assertFalse(b.tryStart(500))
        assertTrue(b.tryStart(1_000))
        var started = 0
        var t = 1_030L
        while (t < 10_000) { b.refill(); if (b.tryStart(t)) started++; t += 30 }
        assertTrue("started $started", started <= 18)
    }

    @Test fun aRefillAskedForTooEarlyIsGivenOnceTheGapIsOver() {
        val b = HealBudget(listOf(10L), refillGapMs = 1_000L)
        b.reset(0)
        assertTrue(b.tryStart(0))
        assertTrue(b.tryStart(10))
        b.refill()
        assertFalse(b.tryStart(999))
        assertTrue(b.tryStart(5_000))
        assertTrue(b.tryStart(5_010))
        assertFalse(b.tryStart(5_020))
        assertFalse(b.tryStart(50_000))
    }

    @Test fun leavingWhileAReportIsBeingHandledStartsNoSweep() {
        val (env, h) = oneTv()
        val leaving = object : HealEnv by env {
            override fun hasLan(): Boolean { h.end(); return true }
        }
        h.onPresence(leaving, WebOsClient.Presence.Unreachable, true) {}
        assertEquals(0, env.sweeps)
        assertEquals(dead, env.prefs.getString("tv_ip", ""))
    }

    @Test fun leavingWhileAReportIsBeingHandledStoresNoUdn() {
        val (env, h) = oneTv(udn = "", ip = "10.0.0.5")
        env.fingerprints["10.0.0.5"] = "udn-x"
        val leaving = object : HealEnv by env {
            override val prefs: SharedPreferences get() { h.end(); return env.prefs }
        }
        h.onPresence(leaving, WebOsClient.Presence.Reported("Active", null), true) {}
        assertEquals("", TvStore.active(env.prefs)!!.udn)
    }

    @Test fun aTypedAddressDropsTheFingerprintButOtherEditsKeepIt() {
        val (p, a, b) = twoTvs()
        TvStore.update(p, a.id, "Den", "10.0.0.5", "CC")
        assertEquals("udn-a", TvStore.list(p).first { it.id == a.id }.udn)
        TvStore.update(p, a.id, "Den", "", "CC")
        assertEquals("udn-a", TvStore.list(p).first { it.id == a.id }.udn)
        TvStore.update(p, a.id, "Den", "10.0.0.77", "CC")
        val after = TvStore.list(p).first { it.id == a.id }
        assertEquals("10.0.0.77", after.ip)
        assertEquals("", after.udn)
        assertEquals("udn-b", TvStore.list(p).first { it.id == b.id }.udn)
    }
}
