package com.nic.lgpower

import app.castmirror.capture.RepeatTickerSchedule
import com.nic.lgpower.cast.KeyFrameTracker
import com.nic.lgpower.cast.PtsGapTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the GL repeat ticker's schedule math and the LG Cast delivery-PTS diagnostics.
 *
 * Regression context: the LG external encoder was configured for 60 fps but received only the
 * VirtualDisplay's variable-rate frames (~36-46 fps) because MTK ignores
 * `KEY_REPEAT_PREVIOUS_FRAME_AFTER`. The TV appcasting sink underran and lost references. The
 * repeat ticker redraws the latest texture at 60 Hz; these tests fix the cadence arithmetic so it
 * cannot drift or burst after a stalled swap.
 */
class LgCastPacingTest {

    @Test
    fun `repeat ticker holds sixty fps average without drifting`() {
        val period = RepeatTickerSchedule.periodMs(60)
        assertEquals(16.666666666666668, period, 1e-9)

        var targetMs = period // same initial target as LetterboxCompositor
        var nowMs = 0L
        var minDelay = Long.MAX_VALUE
        var maxDelay = 0L
        val draws = 36_000 // ten minutes of 60 fps
        repeat(draws) {
            val delay = RepeatTickerSchedule.delayMs(targetMs, nowMs)
            minDelay = minOf(minDelay, delay)
            maxDelay = maxOf(maxDelay, delay)
            nowMs += delay
            targetMs = RepeatTickerSchedule.advanceAfterTick(targetMs, nowMs, period)
        }
        val averageFps = draws * 1000.0 / nowMs
        assertEquals("average fps", 60.0, averageFps, 0.05)
        assertTrue("no ms delay below 16 ($minDelay)", minDelay >= 16L)
        assertTrue("no ms delay above 17 ($maxDelay)", maxDelay <= 17L)
    }

    @Test
    fun `a normal tick advances one period and rounds the delay up`() {
        val period = RepeatTickerSchedule.periodMs(60)
        assertEquals(17L, RepeatTickerSchedule.delayMs(period, 0L))
        assertEquals(17L, RepeatTickerSchedule.delayMs(33.333333333333336, 17L))
        assertEquals(16L, RepeatTickerSchedule.delayMs(50.0, 34L))
        assertEquals(1L, RepeatTickerSchedule.delayMs(100.0, 100L))

        val next = RepeatTickerSchedule.advanceAfterTick(period, 17L, period)
        assertEquals(33.333333333333336, next, 1e-9)
    }

    @Test
    fun `a stalled tick skips missed slots instead of bursting catch-up frames`() {
        val period = RepeatTickerSchedule.periodMs(60)

        // 50 ms late: several 16.7 ms slots were missed, so the target resyncs into the future.
        val afterShortStall = RepeatTickerSchedule.advanceAfterTick(1000.0, 1050L, period)
        assertTrue("next target must be in the future", afterShortStall > 1050.0)
        assertTrue("resync within one period", afterShortStall <= 1050.0 + period + 1e-6)
        val shortDelay = RepeatTickerSchedule.delayMs(afterShortStall, 1050L)
        assertTrue("short stall delay $shortDelay", shortDelay in 1L..17L)

        // A blocked eglSwapBuffers (200 ms) must not schedule a burst of eight immediate draws.
        val afterLongStall = RepeatTickerSchedule.advanceAfterTick(1000.0, 1200L, period)
        assertTrue("next target must be in the future", afterLongStall > 1200.0)
        assertTrue("only one frame after the stall", afterLongStall <= 1200.0 + period + 1e-6)

        // Exactly on the boundary: the next target rounds to one full period later.
        val afterExact = RepeatTickerSchedule.advanceAfterTick(1000.0, 1016L, period)
        assertTrue(afterExact > 1016.0)
        assertTrue(afterExact <= 1016.0 + period + 1e-6)
    }

    @Test
    fun `an early wake is re-posted instead of drawing`() {
        val target = 61 * RepeatTickerSchedule.periodMs(60) // 1016.666… ms, an integer-ms boundary
        assertTrue(RepeatTickerSchedule.firedEarly(target, 1016L))
        assertFalse(RepeatTickerSchedule.firedEarly(target, 1017L))
        assertFalse(RepeatTickerSchedule.firedEarly(target, 1050L))
        assertEquals(1L, RepeatTickerSchedule.delayMs(target, 1016L))
    }

    @Test
    fun `pts gap tracker pins sixty fps cadence and flags a stall`() {
        val tracker = PtsGapTracker()
        val firstEncoderPtsUs = 30_000_000_000L
        val startOffsetMs = 100L
        repeat(61) { index ->
            // 60 fps in the encoder's microsecond clock; delivered PTS is the same relative time
            // truncated to integer milliseconds exactly like LgExternalVideo.nextPtsMs().
            val relativePtsUs = index * 16_667L
            tracker.record(firstEncoderPtsUs + relativePtsUs, startOffsetMs + relativePtsUs / 1000L)
        }
        // A 16,667 µs frame is 16 ms in the encoder clock; the delivered ms sequence alternates
        // 16/17 ms (16.667 ms average) so its worst gap is 17 ms.
        assertEquals(16L, tracker.intervalMaxEncoderGapMs)
        assertEquals(16L, tracker.sessionMaxEncoderGapMs)
        assertEquals(17L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(17L, tracker.sessionMaxDeliveredGapMs)

        // Simulate a 100 ms stall: both output PTS and delivered PTS jump by ~100 ms.
        val previousEncoderPtsUs = firstEncoderPtsUs + 60 * 16_667L
        val previousDeliveredPtsMs = startOffsetMs + (60 * 16_667L) / 1000L
        tracker.record(previousEncoderPtsUs + 100_000L, previousDeliveredPtsMs + 100L)
        assertEquals(100L, tracker.intervalMaxEncoderGapMs)
        assertEquals(100L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(100L, tracker.sessionMaxEncoderGapMs)
        assertEquals(100L, tracker.sessionMaxDeliveredGapMs)

        // The stats interval resets while the session worst-case survives.
        tracker.resetInterval()
        assertEquals(0L, tracker.intervalMaxEncoderGapMs)
        assertEquals(0L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(100L, tracker.sessionMaxDeliveredGapMs)
    }

    @Test
    fun `encoder and delivered gaps are tracked independently`() {
        val tracker = PtsGapTracker()
        // Encoder output advances 33 ms per frame while the delivered PTS is re-spaced to ~17 ms
        // (what the PTS normaliser does if the encoder clock jumps).
        tracker.record(1_000_000L, 200L)
        tracker.record(1_033_000L, 217L)
        tracker.record(1_066_000L, 234L)
        assertEquals(33L, tracker.intervalMaxEncoderGapMs)
        assertEquals(17L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(33L, tracker.sessionMaxEncoderGapMs)
        assertEquals(17L, tracker.sessionMaxDeliveredGapMs)
    }

    @Test
    fun `a rebuilt encoder clock does not report a backwards gap`() {
        val tracker = PtsGapTracker()
        tracker.record(30_000_000_000L, 100L)
        tracker.record(30_000_016_667L, 117L)
        tracker.resetInterval()
        tracker.resetEncoderClock()
        // New encoder has a much smaller PTS base (e.g. starts near zero); delivered PTS stays
        // monotonic. Only a forward gap from the next frame is measured for the encoder.
        tracker.record(5_000_000L, 134L)
        tracker.record(5_016_667L, 151L)
        assertEquals(16L, tracker.intervalMaxEncoderGapMs)
        assertEquals(17L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(16L, tracker.sessionMaxEncoderGapMs)
        assertEquals(17L, tracker.sessionMaxDeliveredGapMs)
    }

    @Test
    fun `resetAll clears session diagnostics on teardown`() {
        val tracker = PtsGapTracker()
        tracker.record(0L, 0L)
        tracker.record(100_000L, 100L)
        tracker.resetAll()
        assertEquals(0L, tracker.intervalMaxEncoderGapMs)
        assertEquals(0L, tracker.intervalMaxDeliveredGapMs)
        assertEquals(0L, tracker.sessionMaxEncoderGapMs)
        assertEquals(0L, tracker.sessionMaxDeliveredGapMs)
        // First frame after a reset never produces a gap.
        tracker.record(500L, 5L)
        assertEquals(0L, tracker.sessionMaxDeliveredGapMs)
    }

    @Test
    fun `keyframe tracker records idr interval and sizes per window and session`() {
        val tracker = KeyFrameTracker()
        // First IDR at 286 ms (startup), then one per second at 1286/2286 ms.
        tracker.record(286L, 54_000)
        tracker.record(1_286L, 130_000)
        tracker.record(2_286L, 120_000)
        var snap = tracker.snapshot()
        assertEquals(3, snap.frames)
        assertEquals(101_333, snap.avgBytes)
        assertEquals(130_000, snap.maxBytes)
        assertEquals(1_000L, snap.maxIntervalMs)

        // Next stats window: two IDRs 1 s apart; interval stats reset but session stats survive.
        tracker.resetInterval()
        tracker.record(3_286L, 60_000)
        tracker.record(4_286L, 64_000)
        snap = tracker.snapshot()
        assertEquals(2, snap.frames)
        assertEquals(62_000, snap.avgBytes)
        assertEquals(64_000, snap.maxBytes)
        assertEquals(1_000L, snap.maxIntervalMs)

        val session = tracker.sessionSnapshot()
        assertEquals(5, session.frames)
        assertEquals(85_600, session.avgBytes)
        assertEquals(130_000, session.maxBytes)
        assertEquals(1_000L, session.maxIntervalMs)

        tracker.resetAll()
        assertEquals(0, tracker.sessionSnapshot().frames)
        assertEquals(0, tracker.sessionSnapshot().maxBytes)
        assertEquals(0L, tracker.sessionSnapshot().maxIntervalMs)
    }

    @Test
    fun `keyframe tracker flags a missed idr and first keyframe has no gap`() {
        val tracker = KeyFrameTracker()
        tracker.record(100L, 50_000)
        assertEquals(0L, tracker.snapshot().maxIntervalMs)
        // Encoder missed a sync point: 2 s between IDRs.
        tracker.record(2_100L, 70_000)
        assertEquals(2_000L, tracker.snapshot().maxIntervalMs)
        assertEquals(2_000L, tracker.sessionSnapshot().maxIntervalMs)
    }
}
