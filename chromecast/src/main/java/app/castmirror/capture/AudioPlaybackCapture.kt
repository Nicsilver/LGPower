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
 * Unprivileged path: `AudioPlaybackCaptureConfiguration` reuses the video projection and needs
 * only runtime `RECORD_AUDIO`, never `CAPTURE_AUDIO_OUTPUT`/`MODIFY_AUDIO_ROUTING`. It captures
 * `USAGE_MEDIA`, `USAGE_GAME` and `USAGE_UNKNOWN` audio; calls, DRM content and apps with
 * `allowAudioPlaybackCapture=false` stay silent by platform policy.
 *
 * Fixed format: 48 kHz stereo 16-bit PCM (the Cast audio timebase). Android 10+ only; older
 * releases throw `UnsupportedOperationException` from [start], so callers fall back to video-only.
 *
 * @param projection the live projection from the video path.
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
     * Bytes requested per blocking [read]. `AudioRecord.read` fills the whole array, so this —
     * not the ring size — decides how long PCM waits before reaching the encoder. One AAC-LC AU
     * (1024 samples, ~21 ms at 48 kHz) feeds exactly one encoder input buffer.
     */
    val readChunkBytes: Int = AudioCaptureTuning.readChunkBytes(channelCount)

    /**
     * The [AudioRecord] ring buffer. Only absorbs scheduling jitter (the reader drains it
     * continuously), so 2x (~80 ms at 48 kHz stereo) suffices; the old 4x/160 ms buffer sat on
     * the audio latency path.
     */
    val bufferSizeBytes: Int = AudioCaptureTuning.ringBufferBytes(minBufferBytes, readChunkBytes)

    private var record: AudioRecord? = null

    @Volatile
    private var started = false

    /**
     * Builds and starts the [AudioRecord] (after the projection is active). Throws if it cannot
     * be built, e.g. without `RECORD_AUDIO`.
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
     * Reads up to [buffer].size bytes of PCM; returns bytes read, `0` if none, or a negative
     * `AudioRecord.ERROR_*` code.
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
}
