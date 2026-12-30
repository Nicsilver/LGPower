package app.castmirror.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the latency-critical audio capture/read-chunk arithmetic: the old 30720-byte buffer made
 * every blocking `AudioRecord.read` wait 160 ms before PCM reached the encoder.
 */
class AudioCaptureTuningTest {

    @Test
    fun stereoReadChunkIsOneAacAccessUnit() {
        assertEquals(4096, AudioCaptureTuning.readChunkBytes(channelCount = 2))
        assertEquals(21L, AudioCaptureTuning.durationMs(4096L, sampleRate = 48_000, channelCount = 2))
    }

    @Test
    fun monoReadChunkIsHalfAStereoChunk() {
        assertEquals(2048, AudioCaptureTuning.readChunkBytes(channelCount = 1))
        assertEquals(21L, AudioCaptureTuning.durationMs(2048L, sampleRate = 48_000, channelCount = 1))
    }

    @Test
    fun ringBufferIsTwoMinimumBuffersForTheCommonCase() {
        // AudioRecord.getMinBufferSize(48000, stereo, PCM16) reported 7680 B (40 ms) on the target
        // device; 2x is a 15360 B / 80 ms ring, down from 30720 B / 160 ms.
        val ring = AudioCaptureTuning.ringBufferBytes(minBufferBytes = 7_680, readChunkBytes = 4_096)
        assertEquals(15_360, ring)
        assertEquals(80L, AudioCaptureTuning.durationMs(ring.toLong(), 48_000, 2))
    }

    @Test
    fun ringNeverDropsBelowTwoReadChunks() {
        assertEquals(8_192, AudioCaptureTuning.ringBufferBytes(minBufferBytes = 1_000, readChunkBytes = 4_096))
    }

    @Test
    fun originIsAnchoredOneChunkDurationBeforeBlockingReadReturned() {
        // A 1024-sample chunk at 48 kHz takes 21.33 ms; integer ms truncation gives 21.
        assertEquals(10_000L, AudioCaptureTuning.originMonotonicMs(10_021L, chunkSamples = 1_024, sampleRate = 48_000))
    }

    @Test
    fun sampleRelativePresentationTimeMapsOntoMonotonicClock() {
        val origin = 30_700_000L
        assertEquals(origin, AudioCaptureTuning.monotonicCaptureTimeMs(origin, presentationUs = 0L))
        assertEquals(origin + 1_024L, AudioCaptureTuning.monotonicCaptureTimeMs(origin, presentationUs = 1_024_000L))
        assertEquals(origin + 2_048L, AudioCaptureTuning.monotonicCaptureTimeMs(origin, presentationUs = 2_048_000L))
    }
}
