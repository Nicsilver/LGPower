package com.nic.lgpower

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MemPrefs : SharedPreferences {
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
}
