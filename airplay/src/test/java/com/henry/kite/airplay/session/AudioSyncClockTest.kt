package com.henry.kite.airplay.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the playout mapping against the capture-timestamp jitter seen on phones. */
class AudioSyncClockTest {

    private val nsPerFrame = 1_000_000_000L * 480 / 44_100

    @Test
    fun `first frame anchors and needs an announcement`() {
        val clock = AudioSyncClock(480)
        assertTrue(clock.update(480, 1_000_000_000L))
        assertEquals(0L, clock.resetCount)
        assertEquals(480, clock.at(1_000_000_000L)?.rtp)
    }

    @Test
    fun `plus minus eighty millisecond timestamp jitter does not move the playhead`() {
        val clock = AudioSyncClock(480)
        val start = 2_000_000_000L
        clock.update(480, start)
        var rtp = 480
        var expectedTime = start
        for (frame in 1..400) {
            rtp += 480
            expectedTime += nsPerFrame
            // Worst-case sawtooth like AudioRecord.getTimestamp on Vivo: +-80 ms.
            val jitter = (((frame * 37) % 7) - 3) * 80_000_000L / 3
            assertFalse(clock.update(rtp, expectedTime + jitter))
            val announced = clock.at(expectedTime)
            val movedSamples = Math.abs((announced!!.rtp - rtp).toLong())
            val movedMs = movedSamples * 1000.0 / 44_100.0
            assertTrue(
                "frame $frame playhead moved by $movedSamples samples (${"%.2f".format(movedMs)} ms)",
                movedMs < 8.0,
            )
        }
        assertEquals("jitter must not re-anchor the clock", 0L, clock.resetCount)
    }

    @Test
    fun `a genuine half second capture reset re-anchors`() {
        val clock = AudioSyncClock(480)
        val start = 3_000_000_000L
        clock.update(480, start)
        // 600 ms ahead of the RTP-derived expectation: a real capture restart.
        assertTrue(clock.update(960, start + nsPerFrame + 600_000_000L))
        assertEquals(1L, clock.resetCount)
        assertEquals(960, clock.latest?.rtp)
    }
}
