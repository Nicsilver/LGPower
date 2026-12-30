package app.castmirror.core.cast.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the sender-side latency diagnostics added for Chromecast mirroring: receiver-reported
 * playout delay, in-flight/queued frame counts, the first-enqueue/first-RTP timestamps used by the
 * startup timeline, and the per-frame capture→enqueue and enqueue→first-RTP pipeline latencies.
 */
class SenderLatencyStatsTest {

    private val key = ByteArray(16) { 0x11 }
    private val iv = ByteArray(16) { 0x22 }

    private fun sender(
        clock: () -> Long,
        targetDelayMs: Int = 100,
        rtpTimebase: Int = 90_000,
        isAudio: Boolean = false,
    ): Sender = Sender(
        senderSsrc = 11L,
        receiverSsrc = 12L,
        rtpPayloadType = 96,
        rtpTimebase = rtpTimebase,
        aesKey = key,
        aesIvMask = iv,
        targetPlayoutDelayMs = targetDelayMs,
        isAudio = isAudio,
        clock = clock,
    )

    private fun frame(
        id: Int,
        rtpTimestamp: Long,
        captureTimeMs: Long = 0L,
        size: Int = 100,
    ): EncodedFrame = EncodedFrame(
        frameId = id,
        isKeyFrame = true,
        referencedFrameId = id,
        rtpTimestamp = rtpTimestamp,
        data = ByteArray(size) { (it and 0xFF).toByte() },
        captureTimeMs = captureTimeMs,
    )

    @Test
    fun recordsFirstEnqueueAndFirstRtpTimestampsAndFramesInFlight() {
        var now = 1_000L
        val s = sender(clock = { now })
        assertEquals(0, s.stats().framesInFlight)
        assertEquals(Sender.NEVER, s.stats().firstEnqueueTimeMs)
        assertEquals(Sender.NEVER, s.stats().firstRtpSendTimeMs)

        now = 2_000L
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 0, rtpTimestamp = 0L, captureTimeMs = 2_000L)))
        now = 2_033L
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 1, rtpTimestamp = 3_000L, captureTimeMs = 2_033L)))

        val beforeSend = s.stats()
        assertEquals(2_000L, beforeSend.firstEnqueueTimeMs)
        assertEquals(Sender.NEVER, beforeSend.firstRtpSendTimeMs)
        assertEquals(2, beforeSend.framesInFlight)
        assertEquals(2, beforeSend.lastEnqueuedFrameId - beforeSend.checkpointFrameId)

        now = 2_010L
        assertNotNull(s.nextRtpPacket(nowMs = now))
        val afterSend = s.stats()
        assertEquals(2_010L, afterSend.firstRtpSendTimeMs)
        assertEquals(2, afterSend.framesInFlight)
    }

    @Test
    fun tracksReceiverPlayoutDelayFromCastFeedback() {
        var now = 2_000L
        val s = sender(clock = { now })
        assertEquals(0, s.stats().receiverPlayoutDelayMs)
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 0, rtpTimestamp = 0L, captureTimeMs = 2_000L)))
        assertEquals(1, s.stats().framesInFlight)

        // Cast feedback: receiver SSRC 12 -> sender SSRC 11, checkpoint frame 0, playout delay 80 ms.
        val feedback = castFeedback(
            receiverSsrc = 12L,
            senderSsrc = 11L,
            checkpointFrameId = 0,
            playoutDelayMs = 80,
        )
        now = 2_010L
        assertNotNull(s.handleRtcpPacket(feedback, nowMs = now))

        val stats = s.stats()
        assertEquals(80, stats.receiverPlayoutDelayMs)
        assertEquals(0, stats.checkpointFrameId)
        assertEquals(0, stats.framesInFlight)
        assertTrue(stats.lastEnqueuedFrameId - stats.checkpointFrameId == 0)
    }

    @Test
    fun targetPlayoutDelayIsRetainedForDiagnostics() {
        val s = sender({ 1_000L }, targetDelayMs = 80)
        assertEquals(80, s.targetPlayoutDelayMs)
    }

    @Test
    fun tracksCaptureToEnqueueAndEnqueueToFirstRtpLatency() {
        var now = 1_000L
        val s = sender(clock = { now })

        // Frame 0 was captured 60 ms before it reached the sender and spans two RTP packets.
        now = 2_000L
        assertEquals(
            EnqueueResult.OK,
            s.enqueue(frame(id = 0, rtpTimestamp = 0L, captureTimeMs = 1_940L, size = 2_000)),
        )
        assertEquals(60L, s.stats().lastCaptureToEnqueueMs)
        assertEquals(-1L, s.stats().lastEnqueueToRtpMs)

        // The first packet goes out 5 ms after enqueue; the second packet must not move the metric.
        now = 2_005L
        assertNotNull(s.nextRtpPacket(nowMs = now))
        assertEquals(5L, s.stats().lastEnqueueToRtpMs)
        now = 2_012L
        assertNotNull(s.nextRtpPacket(nowMs = now))
        assertEquals(5L, s.stats().lastEnqueueToRtpMs)

        // Frame 1 has its own capture→enqueue and enqueue→RTP values.
        now = 2_020L
        assertEquals(
            EnqueueResult.OK,
            s.enqueue(frame(id = 1, rtpTimestamp = 3_000L, captureTimeMs = 1_980L)),
        )
        assertEquals(40L, s.stats().lastCaptureToEnqueueMs)
        assertEquals(5L, s.stats().lastEnqueueToRtpMs)
        now = 2_023L
        assertNotNull(s.nextRtpPacket(nowMs = now))
        assertEquals(3L, s.stats().lastEnqueueToRtpMs)
    }

    @Test
    fun ignoresCaptureTimestampsFromAnotherClockEpoch() {
        var now = 2_000L
        val s = sender(clock = { now })
        // 0 is the "unset" value; a sample-relative PTS must not look like a huge latency.
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 0, rtpTimestamp = 0L, captureTimeMs = 0L)))
        assertEquals(-1L, s.stats().lastCaptureToEnqueueMs)
        // A capture time in the future is equally implausible.
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 1, rtpTimestamp = 3_000L, captureTimeMs = 2_100L)))
        assertEquals(-1L, s.stats().lastCaptureToEnqueueMs)
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 2, rtpTimestamp = 6_000L, captureTimeMs = 1_999L)))
        assertEquals(1L, s.stats().lastCaptureToEnqueueMs)
    }

    @Test
    fun inFlightBudgetIsTargetAwareAndKeepsGmsDefaultCeiling() {
        // Low-latency offers: 2 frames @60fps floor, target-10 cap, 66 ms ceiling.
        assertEquals(33L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 40, roundTripTimeMs = 5))
        assertEquals(33L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 40, roundTripTimeMs = 0))
        // Below two 60 fps frames the floor still applies; 30 ms is not a supported offer.
        assertEquals(33L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 30, roundTripTimeMs = 5))
        assertEquals(50L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 60, roundTripTimeMs = 5))
        assertEquals(66L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 100, roundTripTimeMs = 5))
        // GMS's 100 ms default keeps the historical 66 ms budget even on a slower link.
        assertEquals(66L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 100, roundTripTimeMs = 50))
        // Long targets keep the old two-RTT rule, capped at a third of the playout window.
        assertEquals(66L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 300, roundTripTimeMs = 5))
        assertEquals(100L, Sender.inFlightBudgetMs(targetPlayoutDelayMs = 300, roundTripTimeMs = 50))
    }

    @Test
    fun fortyMsTargetHoldsAtMostThreeSixtyFpsFramesInFlight() {
        var now = 1_000L
        val s = sender(clock = { now }, targetDelayMs = 40)

        now = 2_000L
        assertTrue(s.canEnqueue(0L))
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 0, rtpTimestamp = 0L)))
        now = 2_016L
        assertTrue(s.canEnqueue(1_500L))
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 1, rtpTimestamp = 1_500L)))
        now = 2_033L
        assertTrue(s.canEnqueue(3_000L))
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 2, rtpTimestamp = 3_000L)))

        // 4 frames = 50 ms of media, beyond the 33 ms budget and the 40 ms playout window.
        assertFalse(s.canEnqueue(4_500L))
        assertEquals(EnqueueResult.MAX_DURATION_IN_FLIGHT, s.enqueue(frame(id = 3, rtpTimestamp = 4_500L)))
        assertEquals(1L, s.stats().framesDropped)
        assertEquals(2, s.stats().lastEnqueuedFrameId)
    }

    @Test
    fun sixtyMsTargetAllowsFiftyMsOfMediaInFlight() {
        var now = 1_000L
        val s = sender(clock = { now }, targetDelayMs = 60)

        for (id in 0..3) {
            now = 2_000L + id * 16L
            assertEquals(
                EnqueueResult.OK,
                s.enqueue(frame(id = id, rtpTimestamp = id * 1_500L)),
            )
        }
        // Frame 3 ends at 50 ms, inside the 50 ms budget; frame 4 would be 66 ms.
        assertTrue(s.canEnqueue(4_500L))
        assertFalse(s.canEnqueue(6_000L))
    }

    @Test
    fun fortyMsTargetKeepsTwoAudioFramesInFlight() {
        var now = 1_000L
        val s = sender(clock = { now }, targetDelayMs = 40, rtpTimebase = 48_000, isAudio = true)

        now = 2_000L
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 0, rtpTimestamp = 0L, size = 348)))
        assertTrue(s.canEnqueue(1_024L)) // one 21.3 ms AAC-LC frame
        assertEquals(EnqueueResult.OK, s.enqueue(frame(id = 1, rtpTimestamp = 1_024L, size = 348)))
        // Two frames span 42.7 ms, beyond the 33 ms budget.
        assertFalse(s.canEnqueue(2_048L))
    }

    /**
     * Builds a compound-free RTCP Cast feedback packet with an empty loss field list:
     * `RTCP header (PT=206, subtype=15)` + `receiver SSRC`, `sender SSRC`, `'CAST'`, frame id,
     * loss-field count, playout delay.
     */
    private fun castFeedback(
        receiverSsrc: Long,
        senderSsrc: Long,
        checkpointFrameId: Int,
        playoutDelayMs: Int,
    ): ByteArray {
        val payload = ByteArray(16)
        putU32(payload, 0, receiverSsrc)
        putU32(payload, 4, senderSsrc)
        payload[8] = 'C'.code.toByte()
        payload[9] = 'A'.code.toByte()
        payload[10] = 'S'.code.toByte()
        payload[11] = 'T'.code.toByte()
        payload[12] = (checkpointFrameId and 0xFF).toByte()
        payload[13] = 0 // no loss fields
        payload[14] = ((playoutDelayMs ushr 8) and 0xFF).toByte()
        payload[15] = (playoutDelayMs and 0xFF).toByte()

        val out = ByteArray(4 + payload.size)
        out[0] = 0x8F.toByte() // V=2, P=0, subtype=15
        out[1] = 206.toByte() // PT=payload-specific
        out[2] = ((payload.size / 4) ushr 8).toByte()
        out[3] = ((payload.size / 4) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    private fun putU32(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }
}
