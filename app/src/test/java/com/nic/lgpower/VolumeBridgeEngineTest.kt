package com.nic.lgpower

import com.nic.lgpower.cast.CastMuteMethod
import com.nic.lgpower.cast.VolumeBridgeEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the phone <-> TV volume bridge on a Vivo/MediaTek phone.
 *
 * Two real failures are pinned here:
 *  - The Vivo ignores ADJUST_MUTE, so the phone stayed audible alongside the TV.
 *    The bridge must fall back to saving the media index and verifying
 *    STREAM_MUSIC == 0 (what LG's MirroringVolume does), not give up.
 *  - The old zero fallback then treated every non-zero index (including a +1 key
 *    press from 0) as a fresh phone volume and drove the TV to 100%. While muted
 *    by zero, key presses must be re-zeroed and never forwarded to the TV.
 */
class VolumeBridgeEngineTest {

    private class FakePhone(var index: Int, val max: Int = 15) {
        var muted = false
        var muteWorks = true
        var zeroWorks = true
        var zeroIndexOnMute = false
        var lagWrites = false
        var rejectWrites = false
        var pendingIndex: Int? = null
        val setCalls = mutableListOf<Int>()
        var muteCalls = 0
        var unmuteCalls = 0
        var zeroCalls = 0

        fun apply(index: Int): Int? {
            setCalls += index
            if (rejectWrites) return this.index
            if (lagWrites) {
                pendingIndex = index
                return this.index
            }
            this.index = index
            return this.index
        }

        fun settle() {
            pendingIndex?.let { index = it }
            pendingIndex = null
        }

        fun readIndex(): Int = index

        fun readMuted(): Boolean = muted

        fun mute(): Boolean {
            muteCalls++
            if (!muteWorks) return false
            muted = true
            if (zeroIndexOnMute) index = 0
            return true
        }

        fun unmute() {
            unmuteCalls++
            muted = false
        }

        /** The volume-0 mute fallback: sets STREAM_MUSIC to 0, verified by read-back. */
        fun zero(): Boolean {
            zeroCalls++
            if (!zeroWorks) return false
            index = 0
            return true
        }
    }

    private class FakeTv(var percent: Int?) {
        val setCalls = mutableListOf<Int>()
        var setResult = true

        suspend fun set(value: Int): Boolean {
            setCalls += value
            if (setResult) percent = value
            return setResult
        }
    }

    private var clock = 0L
    private val logs = mutableListOf<String>()

    private fun engine(
        phone: FakePhone,
        tv: FakeTv,
        initialMuted: Boolean = phone.muted,
    ): VolumeBridgeEngine = VolumeBridgeEngine(
        phoneMax = phone.max,
        initialPhoneIndex = phone.index,
        initialMuted = initialMuted,
        readTvPercent = { tv.percent },
        setTvPercent = { tv.set(it) },
        applyPhoneIndex = { phone.apply(it) },
        readPhoneIndex = { phone.readIndex() },
        readPhoneMuted = { phone.readMuted() },
        mutePhone = { phone.mute() },
        unmutePhone = { phone.unmute() },
        zeroPhoneVolume = { phone.zero() },
        now = { clock },
        log = { logs += it },
    )

    // ── Mute strategy ────────────────────────────────────────────────────────

    @Test
    fun `ADJUST_MUTE success mutes the phone without touching its index or TV volume`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertTrue(phone.muted)
        assertEquals(5, phone.index)
        assertEquals(1, phone.muteCalls)
        assertEquals(0, phone.zeroCalls)
        assertEquals(0, phone.unmuteCalls)
        assertTrue(e.phoneMuted)
        assertTrue(e.mutedByBridge)
        assertFalse(e.mutedByZero)
        assertEquals(CastMuteMethod.ADJUST_MUTE, e.muteMethod)
        assertTrue(e.restorePhoneOnStop)
        assertTrue("starting a mute must not change TV volume", tv.setCalls.isEmpty())
        assertTrue(logs.any { it.contains("muted via ADJUST_MUTE") })
    }

    @Test
    fun `ADJUST_MUTE ignored falls back to verified STREAM_MUSIC volume 0`() = runBlocking {
        // The Vivo ignores ADJUST_MUTE; linking is already aligned (80% = 12/15).
        val phone = FakePhone(index = 12).apply { muteWorks = false }
        val tv = FakeTv(80)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertEquals(1, phone.muteCalls)
        assertEquals(1, phone.zeroCalls)
        assertEquals(0, phone.index)
        assertFalse("ADJUST_MUTE was ignored, so the stream flag is not set", phone.muted)
        assertTrue("verified index 0 counts as muted", e.phoneMuted)
        assertTrue(e.mutedByZero)
        assertTrue(e.mutedByBridge)
        assertFalse(e.muteSupported)
        assertEquals(CastMuteMethod.ZERO_VOLUME, e.muteMethod)
        assertTrue(e.restorePhoneOnStop)
        assertTrue(tv.setCalls.isEmpty())
        assertTrue(logs.any { it.contains("ADJUST_MUTE ignored") })
        assertTrue(logs.any { it.contains("muted via STREAM_MUSIC volume 0") })
    }

    @Test
    fun `align write failing still mutes the phone by zeroing STREAM_MUSIC`() = runBlocking {
        // Models the round-5 log: TV 20% wanted index 3, the phone stayed at 12.
        val phone = FakePhone(index = 12).apply {
            muteWorks = false
            rejectWrites = true
        }
        val tv = FakeTv(20)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertTrue("align still attempted the TV target", phone.setCalls.contains(3))
        assertEquals(0, phone.index) // mute fallback zeroed despite the failed align
        assertTrue(e.phoneMuted)
        assertTrue(e.mutedByZero)
        assertEquals(CastMuteMethod.ZERO_VOLUME, e.muteMethod)
        assertTrue(tv.setCalls.isEmpty())
        assertTrue(logs.any { it.contains("Phone volume write wanted 3, phone reports 12") })
        assertTrue(logs.any { it.contains("muted via STREAM_MUSIC volume 0") })
    }

    @Test
    fun `both mute methods failing reports the phone audible and retries on later ticks`() = runBlocking {
        val phone = FakePhone(index = 5).apply {
            muteWorks = false
            zeroWorks = false
        }
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertFalse(phone.muted)
        assertEquals(5, phone.index)
        assertFalse("both methods failed, so the status must not claim muted", e.phoneMuted)
        assertEquals(CastMuteMethod.FAILED, e.muteMethod)
        assertEquals(1, phone.muteCalls)
        assertEquals(1, phone.zeroCalls)
        assertFalse(e.mutedByBridge)
        assertFalse(e.mutedByZero)
        assertFalse(e.restorePhoneOnStop)
        assertTrue(tv.setCalls.isEmpty())
        assertTrue(logs.any { it.contains("mute FAILED") })

        // A stale muteSupported=false must not end the attempt: retry the fallback.
        // Round 6: failed attempts are throttled to one per 1.5 s so a rejecting platform
        // is not hammered with a setStreamVolume call every 120 ms.
        clock += 1_500
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(1, phone.muteCalls)
        assertEquals(2, phone.zeroCalls)

        // Once the vendor accepts the zero write, the phone becomes silent.
        clock += 1_500
        phone.zeroWorks = true
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        assertTrue(e.phoneMuted)
        assertEquals(CastMuteMethod.ZERO_VOLUME, e.muteMethod)
        assertTrue(e.mutedByZero)
        assertTrue(e.restorePhoneOnStop)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `failed mute attempts are throttled instead of hammering STREAM_MUSIC`() = runBlocking {
        val phone = FakePhone(index = 5).apply {
            muteWorks = false
            zeroWorks = false
        }
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(1, phone.muteCalls)
        assertEquals(1, phone.zeroCalls)

        // 120 ms polls at the app's rate: the old bridge retried every poll (256 writes/35 s).
        clock += 120
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        clock += 500
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        clock += 500
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(1, phone.muteCalls)
        assertEquals(1, phone.zeroCalls)

        clock += 400 // total 1.52 s since the failed attempt
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(1, phone.muteCalls) // ADJUST_MUTE already known ignored; only zero is retried
        assertEquals(2, phone.zeroCalls)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `a late zero write is adopted as silence and never forwarded to the TV`() = runBlocking {
        // Chromecast round 6: ADJUST_MUTE was ignored and the synchronous read-back said 6;
        // an A2DP/absolute-volume write can land after that read. The next tick sees 0 and
        // must not treat it as a fresh phone volume of 0% and zero the TV.
        val phone = FakePhone(index = 6).apply {
            muteWorks = false
            zeroWorks = false
        }
        val tv = FakeTv(40)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertFalse(e.phoneMuted)
        assertEquals(CastMuteMethod.FAILED, e.muteMethod)

        phone.index = 0 // the pending setStreamVolume(0) finally lands
        clock += 120
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertTrue(e.phoneMuted)
        assertTrue(e.mutedByZero)
        assertEquals(CastMuteMethod.ZERO_VOLUME, e.muteMethod)
        assertTrue("0% must not be forwarded to the TV", tv.setCalls.isEmpty())
        assertTrue(e.restorePhoneOnStop)
        assertEquals(6, e.initialIndex)
    }

    // ── Muted by zero: key presses and TV changes ────────────────────────────

    @Test
    fun `key presses while muted by volume zero are re-zeroed and never forwarded to the TV`() = runBlocking {
        val phone = FakePhone(index = 12).apply { muteWorks = false }
        val tv = FakeTv(80)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        val zeroCallsAfterStart = phone.zeroCalls

        // A volume-up press from the zeroed index looks like +1 to the old bridge;
        // it must not become TV 7%, let alone march the TV to 100%.
        phone.index = 1
        clock += 1_000
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertEquals(0, phone.index) // key press is immediately re-zeroed
        assertEquals(zeroCallsAfterStart + 1, phone.zeroCalls)
        assertTrue("key press while muted by zero must not move TV volume", tv.setCalls.isEmpty())
        assertTrue(e.phoneMuted)
        assertEquals(CastMuteMethod.ZERO_VOLUME, e.muteMethod)

        // Repeating the key press still leaves the TV exactly where it was.
        phone.index = 6
        clock += 1_000
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertEquals(0, phone.index)
        assertEquals(zeroCallsAfterStart + 2, phone.zeroCalls)
        assertTrue(tv.setCalls.isEmpty())
        assertTrue(logs.any { it.contains("re-zeroing (TV volume unchanged)") })

        // Ordinary polls stay quiet.
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `TV-originated change while muted by volume zero keeps the phone at 0 and updates the unmute target`() = runBlocking {
        val phone = FakePhone(index = 12).apply { muteWorks = false }
        val tv = FakeTv(80)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)

        // The user changes the TV volume: do not raise STREAM_MUSIC out of zero.
        e.onTvVolumeChanged(50)
        assertEquals(0, phone.index)
        assertEquals(50, e.tvPercent)
        assertTrue(tv.setCalls.isEmpty())

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        assertTrue(tv.setCalls.isEmpty())

        // Turning mute off restores the linked level (50% of 15 = 8), not 0 or 12.
        e.tick(linkEnabled = true, muteEnabled = false, audioPathActive = true)
        assertEquals(8, phone.index)
        assertFalse(phone.muted)
        assertFalse(e.phoneMuted)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `phone already at volume 0 stays silent, re-zeroes key presses, and is not unmuted on stop`() = runBlocking {
        val phone = FakePhone(index = 0)
        val tv = FakeTv(0)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertTrue("index 0 is silent even though no mute write was needed", e.phoneMuted)
        assertEquals(CastMuteMethod.ALREADY_SILENT, e.muteMethod)
        assertTrue(e.mutedByZero)
        assertFalse("a phone that started at 0 must not be claimed as bridge-restored", e.mutedByBridge)
        assertFalse(e.restorePhoneOnStop)
        assertEquals(0, phone.muteCalls)
        assertEquals(0, phone.zeroCalls)

        phone.index = 1
        clock += 1_000
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        assertTrue(tv.setCalls.isEmpty())

        assertFalse(e.restoreOnStop())
        assertEquals(0, phone.index)
        assertFalse("stop must not unmute a phone that was already silent", phone.muted)
        assertEquals(0, phone.unmuteCalls)
    }

    // ── Restore: toggle off and stop ─────────────────────────────────────────

    @Test
    fun `mute toggle off restores and unmutes after ADJUST_MUTE`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(phone.muted)

        e.tick(linkEnabled = true, muteEnabled = false, audioPathActive = true)

        assertFalse(phone.muted)
        assertEquals(1, phone.unmuteCalls)
        assertEquals(5, phone.index)
        assertFalse(e.phoneMuted)
        assertFalse(e.mutedByBridge)
        assertFalse(e.mutedByZero)
        assertFalse(e.restorePhoneOnStop)
        assertEquals(CastMuteMethod.NONE, e.muteMethod)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `mute toggle off restores the pre-mute TV-aligned index after a volume zero mute`() = runBlocking {
        // TV 33% aligns the phone from 12 down to 5 before the zero mute; turning
        // mute off must return the phone to that pre-mute linked level (5), not 0
        // or the pre-cast 12.
        val phone = FakePhone(index = 12).apply { muteWorks = false }
        val tv = FakeTv(33)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals("align wrote 33% -> 5 before the zero mute", listOf(5), phone.setCalls)
        assertEquals(0, phone.index)

        e.tick(linkEnabled = true, muteEnabled = false, audioPathActive = true)

        assertEquals(5, phone.index)
        assertEquals(listOf(5, 5), phone.setCalls)
        assertFalse(phone.muted)
        assertEquals(0, phone.unmuteCalls)
        assertFalse(e.phoneMuted)
        assertFalse(e.mutedByZero)
        assertEquals(CastMuteMethod.NONE, e.muteMethod)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `turning the audio path off while running restores and unmutes`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(phone.muted)

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = false)

        assertFalse(phone.muted)
        assertEquals(1, phone.unmuteCalls)
        assertEquals(5, phone.index)
        assertFalse(e.phoneMuted)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `stop restores the initial index and unmutes after ADJUST_MUTE`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(e.restorePhoneOnStop)

        assertTrue(e.restoreOnStop())

        assertFalse(phone.muted)
        assertEquals(1, phone.unmuteCalls)
        assertEquals(5, phone.index)
        assertFalse(e.phoneMuted)
        assertFalse(e.mutedByBridge)
        assertFalse(e.mutedByZero)
        assertEquals(CastMuteMethod.NONE, e.muteMethod)
    }

    @Test
    fun `stop restores the initial pre-cast index and clears the zero mute`() = runBlocking {
        // Align moved 12 -> 5 for TV 33%; the zero fallback muted from 5. Stop
        // must put the phone back where it started (12), with no mute flag left.
        val phone = FakePhone(index = 12).apply { muteWorks = false }
        val tv = FakeTv(33)
        val e = engine(phone, tv)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        assertTrue(e.restorePhoneOnStop)

        assertTrue(e.restoreOnStop())

        assertEquals(12, phone.index)
        assertFalse(phone.muted)
        assertEquals(0, phone.unmuteCalls)
        assertFalse(e.phoneMuted)
        assertFalse(e.mutedByZero)
        assertFalse(e.restorePhoneOnStop)
        assertEquals(CastMuteMethod.NONE, e.muteMethod)
    }

    @Test
    fun `stop leaves a phone that was muted before the cast muted`() = runBlocking {
        val phone = FakePhone(index = 5).apply { muted = true }
        val tv = FakeTv(33)
        val e = engine(phone, tv, initialMuted = true)
        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertFalse("phone muted before the cast must stay muted", e.restorePhoneOnStop)
        assertTrue(e.phoneMuted)
        assertEquals(CastMuteMethod.ALREADY_SILENT, e.muteMethod)
        assertFalse(e.mutedByBridge)

        assertFalse(e.restoreOnStop())
        assertTrue(phone.muted)
        assertEquals(5, phone.index)
        assertEquals(0, phone.unmuteCalls)
    }

    // ── Switches and existing bridge rules ───────────────────────────────────

    @Test
    fun `audioPathActive false does not mute and does not request unmute`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = false)

        assertFalse(phone.muted)
        assertEquals(5, phone.index)
        assertEquals(0, phone.muteCalls)
        assertEquals(0, phone.zeroCalls)
        assertEquals(0, phone.unmuteCalls)
        assertFalse(e.phoneMuted)
        assertEquals(CastMuteMethod.NONE, e.muteMethod)
        assertFalse(e.restorePhoneOnStop)
        assertTrue(tv.setCalls.isEmpty())

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = false)
        assertFalse(phone.muted)
        assertEquals(0, phone.muteCalls)
    }

    @Test
    fun `muteEnabled false at start does not mute, enabling it later mutes and disabling restores`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = false, audioPathActive = true)
        assertFalse(phone.muted)
        assertEquals(0, phone.muteCalls)
        assertFalse(e.phoneMuted)

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(phone.muted)
        assertEquals(1, phone.muteCalls)
        assertTrue(e.phoneMuted)

        e.tick(linkEnabled = true, muteEnabled = false, audioPathActive = true)
        assertFalse(phone.muted)
        assertEquals(1, phone.unmuteCalls)
        assertEquals(5, phone.index)
        assertFalse(e.phoneMuted)
        assertTrue(tv.setCalls.isEmpty())
    }

    @Test
    fun `volume keys while muted move the TV once and the phone is re-muted`() = runBlocking {
        // ADJUST_MUTE path: Android unmutes and moves the index on the first key
        // press; that is a real phone volume step and is forwarded once.
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(phone.muted)
        assertEquals(5, phone.index)

        phone.index = 4
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(27), tv.setCalls)
        assertTrue(phone.muted)

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(27), tv.setCalls)

        phone.index = 5
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(27, 33), tv.setCalls)
        assertTrue(phone.muted)
    }

    @Test
    fun `an unmute without an index change does not invent a volume step`() = runBlocking {
        val phone = FakePhone(index = 15)
        val tv = FakeTv(100)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(phone.muted)

        // Some vendor builds only clear the mute flag on the first key press.
        // The old bridge guessed "+1" here (clamped to 100) and re-sent 0 dB.
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertTrue("ambiguous unmute must not send TV volume", tv.setCalls.isEmpty())
        assertTrue("phone stays muted by the bridge", phone.muted)
    }

    @Test
    fun `TV-originated change moves the phone without echoing back`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        e.onTvVolumeChanged(50)
        assertEquals(8, phone.index) // 50% of 15 steps = 8
        assertEquals(50, e.tvPercent)
        assertTrue(tv.setCalls.isEmpty())

        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue("TV-originated align must not echo", tv.setCalls.isEmpty())

        // A real phone key press afterwards is forwarded normally.
        phone.index = 7
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(47), tv.setCalls)
    }

    @Test
    fun `repeated unchanged TV reports from the poll fallback are ignored`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        // Simulate a phone-initiated change, then the TV echoing it and the
        // period poll re-reading the same level.
        phone.index = 6
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(40), tv.setCalls)
        val setCallsAfterPhone = phone.setCalls.size
        clock += 3_000
        e.onTvVolumeChanged(40)
        e.onTvVolumeChanged(40)
        assertTrue("unchanged TV level must not rewrite the phone", setCallsAfterPhone == phone.setCalls.size)
        assertEquals(40, e.tvPercent)
    }

    @Test
    fun `a late-landing align write is adopted instead of forwarded`() = runBlocking {
        val phone = FakePhone(index = 10).apply { lagWrites = true }
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        // The platform read still reports the old index; that is our own write.
        assertEquals(10, phone.index)
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(tv.setCalls.isEmpty())

        phone.settle()
        assertEquals(5, phone.index)
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue("own align landing late must not be forwarded", tv.setCalls.isEmpty())
    }

    @Test
    fun `a mute that zeroes the index is not forwarded as TV volume 0`() = runBlocking {
        val phone = FakePhone(index = 5).apply { zeroIndexOnMute = true }
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(0, phone.index)
        assertTrue(phone.muted)
        assertEquals(CastMuteMethod.ADJUST_MUTE, e.muteMethod)
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertTrue(tv.setCalls.isEmpty())

        // Key up from the zeroed index still maps to one phone step, not 100%.
        phone.index = 1
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        assertEquals(listOf(7), tv.setCalls)
        assertTrue(phone.muted)
    }

    @Test
    fun `disabled link neither forwards phone changes nor applies TV changes`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33)
        val e = engine(phone, tv)

        e.start(linkEnabled = false, muteEnabled = true, audioPathActive = true)
        phone.index = 7
        phone.muted = false
        e.tick(linkEnabled = false, muteEnabled = true, audioPathActive = true)
        assertTrue(tv.setCalls.isEmpty())

        e.onTvVolumeChanged(80)
        assertEquals(7, phone.index)
        assertTrue(phone.muted)
    }

    @Test
    fun `failed TV write reverts the reported TV volume`() = runBlocking {
        val phone = FakePhone(index = 5)
        val tv = FakeTv(33).apply { setResult = false }
        val e = engine(phone, tv)

        e.start(linkEnabled = true, muteEnabled = true, audioPathActive = true)
        phone.index = 6
        phone.muted = false
        e.tick(linkEnabled = true, muteEnabled = true, audioPathActive = true)

        assertEquals(listOf(40), tv.setCalls)
        assertEquals(33, e.tvPercent)
        assertTrue(phone.muted)
    }
}
