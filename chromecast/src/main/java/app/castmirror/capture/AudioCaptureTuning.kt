package app.castmirror.capture

/**
 * Pure sizing and timing rules for playback-audio capture and its encoder feed.
 *
 * Kept Android-free so the latency-critical arithmetic is unit-testable on the host:
 *  * [AudioPlaybackCapture] uses a small ring buffer (scheduling headroom only) and reads one
 *    AAC-LC access unit at a time, so blocking `AudioRecord.read` calls do not add a long delay
 *    before PCM reaches the encoder.
 *  * [app.castmirror.encode.AudioEncoderFrameSource] maps sample-relative MediaCodec PTS onto the
 *    monotonic millisecond clock the sender uses for its RTCP NTP/RTP anchor.
 */
object AudioCaptureTuning {

    /**
     * Multiplier over `AudioRecord.getMinBufferSize` for the capture ring.
     *
     * The ring only absorbs scheduling jitter because the reader drains it continuously; 2x is
     * about 80 ms at 48 kHz stereo. The previous 4x (160 ms) buffer sat on the latency path
     * together with 160 ms blocking reads.
     */
    const val BUFFER_FACTOR = 2

    /** Samples per read call: one AAC-LC access unit at 48 kHz. */
    const val READ_CHUNK_SAMPLES = 1_024

    /** Bytes per blocking read for `channelCount` 16-bit channels. */
    fun readChunkBytes(channelCount: Int): Int = READ_CHUNK_SAMPLES * channelCount * 2

    /**
     * Ring size for a given `AudioRecord.getMinBufferSize` floor and read chunk.
     *
     * Kept at least two read chunks so a read can always be serviced without the producer
     * overrunning the ring while the reader thread is briefly descheduled.
     */
    fun ringBufferBytes(minBufferBytes: Int, readChunkBytes: Int): Int =
        maxOf(minBufferBytes * BUFFER_FACTOR, readChunkBytes * 2)

    /** Duration of [bytes] of 16-bit PCM at [sampleRate] and [channelCount]. */
    fun durationMs(bytes: Long, sampleRate: Int, channelCount: Int): Long {
        val bytesPerSecond = sampleRate.toLong() * channelCount * 2
        return if (bytesPerSecond <= 0L) 0L else bytes * 1000L / bytesPerSecond
    }

    /**
     * Monotonic time of sample 0, given the monotonic time a blocking read returned and the number
     * of samples it carried. The chunk was captured over the interval ending at [readEndMs].
     */
    fun originMonotonicMs(readEndMs: Long, chunkSamples: Int, sampleRate: Int): Long {
        val chunkMs = if (sampleRate <= 0) 0L else chunkSamples * 1000L / sampleRate
        return readEndMs - chunkMs
    }

    /** Maps a sample-relative MediaCodec PTS onto the monotonic millisecond clock. */
    fun monotonicCaptureTimeMs(originMonotonicMs: Long, presentationUs: Long): Long =
        originMonotonicMs + presentationUs / 1000L
}
