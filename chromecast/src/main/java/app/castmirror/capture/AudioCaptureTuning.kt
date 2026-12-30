package app.castmirror.capture

/**
 * Pure sizing and timing rules for playback-audio capture and its encoder feed, kept Android-free
 * so the latency-critical arithmetic is unit-testable:
 *  * [AudioPlaybackCapture] uses a small ring (scheduling headroom only) and reads one AAC-LC AU
 *    at a time so blocking `AudioRecord.read` adds little delay before the encoder.
 *  * [app.castmirror.encode.AudioEncoderFrameSource] maps sample-relative PTS onto the monotonic
 *    millisecond clock used for the RTCP NTP/RTP anchor.
 */
object AudioCaptureTuning {

    /**
     * Multiplier over `getMinBufferSize` for the ring: 2x (~80 ms at 48 kHz stereo) just absorbs
     * scheduling jitter; the old 4x/160 ms buffer sat on the latency path.
     */
    const val BUFFER_FACTOR = 2

    /** Samples per read call: one AAC-LC access unit at 48 kHz. */
    const val READ_CHUNK_SAMPLES = 1_024

    /** Bytes per blocking read for `channelCount` 16-bit channels. */
    fun readChunkBytes(channelCount: Int): Int = READ_CHUNK_SAMPLES * channelCount * 2

    /**
     * Ring size for a `getMinBufferSize` floor: at least two read chunks so a read can always be
     * serviced while the reader is briefly descheduled.
     */
    fun ringBufferBytes(minBufferBytes: Int, readChunkBytes: Int): Int =
        maxOf(minBufferBytes * BUFFER_FACTOR, readChunkBytes * 2)

    /** Duration of [bytes] of 16-bit PCM at [sampleRate] and [channelCount]. */
    fun durationMs(bytes: Long, sampleRate: Int, channelCount: Int): Long {
        val bytesPerSecond = sampleRate.toLong() * channelCount * 2
        return if (bytesPerSecond <= 0L) 0L else bytes * 1000L / bytesPerSecond
    }

    /**
     * Monotonic time of sample 0, given the time a blocking read returned and the samples it
     * carried; the chunk was captured over the interval ending at [readEndMs].
     */
    fun originMonotonicMs(readEndMs: Long, chunkSamples: Int, sampleRate: Int): Long {
        val chunkMs = if (sampleRate <= 0) 0L else chunkSamples * 1000L / sampleRate
        return readEndMs - chunkMs
    }

    /** Maps a sample-relative MediaCodec PTS onto the monotonic millisecond clock. */
    fun monotonicCaptureTimeMs(originMonotonicMs: Long, presentationUs: Long): Long =
        originMonotonicMs + presentationUs / 1000L
}
