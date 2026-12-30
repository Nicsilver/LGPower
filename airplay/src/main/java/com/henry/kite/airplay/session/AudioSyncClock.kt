package com.henry.kite.airplay.session

import kotlin.math.abs

/** doubletake audioRTPClock: smooth capture callback jitter against the RTP sample clock. */
internal class AudioSyncClock(
    private val samplesPerFrame: Int = ModernAudioStream.SAMPLES_PER_FRAME.toInt(),
) {
    data class Anchor(val rtp: Int, val capturedAtNanos: Long)

    @Volatile
    var latest: Anchor? = null
        private set

    /** How many large capture discontinuities forced a re-anchor. */
    @Volatile
    var resetCount: Long = 0
        private set

    /** Last capture-timestamp phase error against the RTP clock, for diagnostics. */
    @Volatile
    var lastPhaseNanos: Long = 0
        private set

    /** Returns true when the first or a discontinuous capture anchor needs an announcement. */
    fun update(rtp: Int, capturedAtNanos: Long): Boolean {
        val previous = latest
        if (previous == null) {
            latest = Anchor(rtp, capturedAtNanos)
            return true
        }
        val samples = rtp - previous.rtp
        val expected = previous.capturedAtNanos + samples.toLong() * NANOS_PER_SECOND / SAMPLE_RATE
        val phase = capturedAtNanos - expected
        lastPhaseNanos = phase
        // AudioRecord.getTimestamp() on some phones (seen on Vivo/MediaTek) jitters by tens
        // to hundreds of milliseconds frame to frame. Announcing every such phase as the new
        // playhead makes the receiver jump forward/back once per one-second TimeAnnounce,
        // which is audible as broken/stuttering sound. Only a genuinely large discontinuity
        // (a capture restart or a long stall) re-anchors the mapping; ordinary jitter is
        // rejected, and real clock drift is followed slowly.
        val discontinuity = samples != samplesPerFrame || abs(phase) >= RESET_THRESHOLD_NS
        if (discontinuity) {
            resetCount++
            latest = Anchor(rtp, capturedAtNanos)
            return true
        }
        latest = Anchor(rtp, expected + phase / PHASE_DIVISOR)
        return discontinuity
    }

    /** doubletake audioRTPClock.rtpAt: announce the clock at the current monotonic time. */
    fun at(monotonicNanos: Long): Anchor? {
        val anchor = latest ?: return null
        val delta = monotonicNanos - anchor.capturedAtNanos
        val elapsedSamples = delta / NANOS_PER_SECOND * SAMPLE_RATE +
            delta % NANOS_PER_SECOND * SAMPLE_RATE / NANOS_PER_SECOND
        return Anchor(anchor.rtp + elapsedSamples.toInt(), monotonicNanos)
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val NANOS_PER_SECOND = 1_000_000_000L
        /**
         * A jump larger than this is a real clock/capture reset, not timestamp jitter.
         * The old 100 ms threshold was inside the jitter range of phone AudioRecord
         * timestamps, so ordinary capture jitter re-anchored the receiver's playhead.
         */
        const val RESET_THRESHOLD_NS = 500_000_000L

        /**
         * Phase is folded into the anchor slowly (~256 frames, 2.8 s) so constant clock
         * drift is tracked without letting sample-to-sample jitter move the playhead.
         */
        const val PHASE_DIVISOR = 256
    }
}
