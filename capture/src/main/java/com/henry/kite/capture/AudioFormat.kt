package com.henry.kite.capture

import kotlinx.coroutines.flow.Flow
import java.io.Closeable

/**
 * Encoder settings for mirrored audio. AirPlay audio is 44.1 kHz stereo and AAC-ELD is always 480
 * samples, fixed by SETUP's `spf` field rather than negotiated.
 */
data class AudioFormat(
    val sampleRate: Int = SAMPLE_RATE,
    val channelCount: Int = CHANNEL_COUNT,
    val bitRate: Int = DEFAULT_BIT_RATE,
) {
    init {
        require(sampleRate > 0) { "Invalid sample rate: $sampleRate" }
        require(channelCount in 1..2) { "Unsupported channel count: $channelCount" }
    }

    companion object {
        /** AirPlay audio is 44.1 kHz throughout. */
        const val SAMPLE_RATE = 44_100
        const val CHANNEL_COUNT = 2

        /** Samples per AAC-ELD frame; goes out as the SETUP `spf` value. */
        const val SAMPLES_PER_FRAME = 480

        /** Comfortable for stereo music without crowding the video stream. */
        const val DEFAULT_BIT_RATE = 192_000

        /** FDK AAC-ELD screen-audio bitrate (matches doubletake's 44.1k/480 ELD config). */
        const val ELD_BIT_RATE = 256_000
    }
}

/** One encoded AAC frame handed to the packetiser. */
class EncodedAudioFrame(
    val data: ByteArray,
    /** Presentation time in microseconds, from the encoder's own clock. */
    val presentationTimeUs: Long,
    /** True for the AudioSpecificConfig the encoder emits before any audio. */
    val isCodecConfig: Boolean,
    /** Capture time of the first PCM sample, in the System.nanoTime domain. */
    val capturedAtNanos: Long? = null,
    /** Source position of the first sample, including frames dropped before transmission. */
    val samplePosition: Long? = null,
)

/**
 * Turns playback capture into [EncodedAudioFrame]s (MediaCodec AAC-ELD or bundled FDK), so the
 * service can hold either behind one field.
 */
interface AudioFrameSource : Closeable {
    /** Emits encoded frames; [activity] receives raw PCM for level/silence diagnostics. */
    fun frames(activity: PlaybackActivity? = null): Flow<EncodedAudioFrame>
}
