package app.castmirror.capture

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import app.castmirror.util.AppLog

/**
 * Captures other apps' playback audio off the same [MediaProjection] used for the screen.
 *
 * This is the unprivileged, GrapheneOS-friendly path: `AudioPlaybackCaptureConfiguration` reuses
 * the video projection (no second consent dialog) and needs only the runtime `RECORD_AUDIO`
 * permission — never `CAPTURE_AUDIO_OUTPUT` or `MODIFY_AUDIO_ROUTING`. It captures audio whose
 * usage is [AudioAttributes.USAGE_MEDIA], [AudioAttributes.USAGE_GAME] or
 * [AudioAttributes.USAGE_UNKNOWN]; calls, DRM-protected content and apps that set
 * `allowAudioPlaybackCapture=false` are silent by platform policy, not by anything here.
 *
 * The capture format is fixed at 48 kHz stereo 16-bit PCM, matching the Cast audio timebase and
 * what the AAC/Opus encoder wants. [read] blocks for PCM; the caller (the audio encoder) pumps it
 * into `MediaCodec`.
 *
 * Requires Android 10 (API 29) or newer, where `AudioPlaybackCaptureConfiguration` exists. On
 * older releases [start] throws `UnsupportedOperationException`; callers should catch it and
 * fall back to video-only mirroring.
 *
 * @param projection the live projection from the video path.
 * @param sampleRate capture sample rate; Cast audio is 48 kHz.
 * @param channelCount 2 for stereo.
 */
class AudioPlaybackCapture(
    private val projection: MediaProjection,
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
) {

    private val channelMask =
        if (channelCount == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO

    private val minBufferBytes: Int = AudioRecord.getMinBufferSize(
        sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT,
    ).let { if (it <= 0) sampleRate * channelCount * 2 / 5 else it }

    /**
     * Bytes requested per blocking [read].
     *
     * [AudioRecord.read] with a byte array blocks until it has filled the whole array, so this value —
     * **not** the ring size — decides how long captured PCM sits before the encoder sees it. One
     * AAC-LC access unit is 1024 samples (~21 ms at 48 kHz), so a single read feeds exactly one
     * input buffer with minimal delay.
     */
    val readChunkBytes: Int = AudioCaptureTuning.readChunkBytes(channelCount)

    /**
     * The [AudioRecord] ring buffer.
     *
     * This only absorbs scheduling jitter — the reader drains it continuously — so a 2x floor
     * (about 80 ms at 48 kHz stereo) is plenty of headroom without bloating memory or the codec's
     * advertised PCM input size. The old 4x (160 ms) buffer, paired with 160 ms blocking reads,
     * sat directly on the audio latency path.
     */
    val bufferSizeBytes: Int = AudioCaptureTuning.ringBufferBytes(minBufferBytes, readChunkBytes)

    private var record: AudioRecord? = null

    @Volatile
    private var started = false

    /**
     * Builds and starts the [AudioRecord].
     *
     * Must be called after the [MediaProjection] is active. Throws if the record cannot be built
     * (for example when `RECORD_AUDIO` is not granted); the caller falls back to video-only.
     */
    fun start() {
        check(!started) { "AudioPlaybackCapture already started" }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw UnsupportedOperationException(
                "audio playback capture requires Android 10 (API 29)"
            )
        }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val built = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeBytes)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (built.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { built.release() }
            throw IllegalStateException("AudioRecord failed to initialise (RECORD_AUDIO denied?)")
        }
        built.startRecording()
        record = built
        started = true
        val bufferMs = AudioCaptureTuning.durationMs(bufferSizeBytes.toLong(), sampleRate, channelCount)
        val readMs = AudioCaptureTuning.durationMs(readChunkBytes.toLong(), sampleRate, channelCount)
        AppLog.i(
            "audio-capture: started ${sampleRate}Hz ${channelCount}ch PCM16, " +
                "buffer ${bufferSizeBytes}B (${bufferMs}ms ring), " +
                "readChunk ${readChunkBytes}B (${readMs}ms)"
        )
    }

    /**
     * Reads up to [buffer].size bytes of PCM.
     *
     * @return the number of bytes read, `0` when none was available, or a negative
     *   `AudioRecord.ERROR_*` code.
     */
    fun read(buffer: ByteArray): Int {
        val r = record ?: return 0
        return r.read(buffer, 0, buffer.size)
    }

    /** Stops and releases the record. Idempotent. */
    fun release() {
        started = false
        record?.let { r ->
            runCatching { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() }
            runCatching { r.release() }
        }
        record = null
    }

    companion object {
        /** Multiplier over the minimum ring buffer size, for headroom against scheduling jitter. */
        const val BUFFER_FACTOR = AudioCaptureTuning.BUFFER_FACTOR

        /** Samples per read call: one AAC-LC access unit at 48 kHz. */
        const val READ_CHUNK_SAMPLES = AudioCaptureTuning.READ_CHUNK_SAMPLES

        /**
         * Ring size for a given [AudioRecord.getMinBufferSize] floor and read chunk.
         *
         * Kept at least two read chunks so a read can always be serviced without the producer
         * overrunning the ring while the reader thread is briefly descheduled.
         */
        fun bufferSizeBytesFor(minBufferBytes: Int, readChunkBytes: Int): Int =
            AudioCaptureTuning.ringBufferBytes(minBufferBytes, readChunkBytes)

        /** Bytes per blocking read: [READ_CHUNK_SAMPLES] stereo/mono 16-bit samples. */
        fun readChunkBytesFor(channelCount: Int): Int = AudioCaptureTuning.readChunkBytes(channelCount)
    }
}
