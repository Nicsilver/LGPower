package com.henry.kite.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import android.media.AudioFormat as AndroidAudioFormat

/**
 * Captures playback audio and emits AAC-ELD frames.
 *
 * Audio comes from [AudioPlaybackCaptureConfiguration], reusing the screen's [MediaProjection]
 * grant: only `USAGE_MEDIA`/`USAGE_GAME` playback is capturable, and apps with
 * `ALLOW_CAPTURE_BY_NONE` stay silent; system sounds and calls never arrive, so silence is normal.
 *
 * AirPlay requires 44.1 kHz stereo, 480 samples/frame (AudioSpecificConfig f8e85000). Android's
 * stock ELD encoder can default to 512 samples, so callers verify the CSD first
 * ([AudioCodecSupport] does) and [frames] re-checks online so a bad runtime config fails before
 * audio starts, letting [AirPlayEldAudioSource] fall back to the bundled FDK encoder.
 */
class AudioEncoder(
    private val projection: MediaProjection,
    private val format: AudioFormat = AudioFormat(),
    private val encoderName: String? = null,
) : AudioFrameSource {

    private var codec: MediaCodec? = null
    private var record: AudioRecord? = null
    private var callbackThread: HandlerThread? = null

    @Volatile
    private var isCapturing = false

    /** Starts capture and emits every encoded frame; cancelling the collector tears it down. */
    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    override fun frames(activity: PlaybackActivity?): Flow<EncodedAudioFrame> = callbackFlow {
        val thread = HandlerThread("kite-audio-encoder").apply { start() }
        callbackThread = thread
        val handler = Handler(thread.looper)

        val mediaFormat = eldEncoderFormat(format)

        val encoder = encoderName?.let(MediaCodec::createByCodecName) ?: MediaCodec.createEncoderByType(MIME_AAC)
        codec = encoder

        encoder.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    // Input is pulled from AudioRecord on the reader thread below.
                    pendingInputs.add(index)
                }

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            aacFramesEmitted++
                            if (aacFramesEmitted % 100 == 1L) {
                                Log.d(TAG, "aac frame #$aacFramesEmitted bytes=${info.size} flags=${info.flags}")
                            }
                            trySend(toFrame(buffer, info))
                        }
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "Audio output buffer $index went away", e)
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    Log.e(TAG, "Audio encoder error (recoverable=${e.isRecoverable})", e)
                    close(e)
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    val csd = format.getByteBuffer("csd-0")
                    val config = if (csd != null) {
                        ByteArray(csd.remaining()).also(csd.duplicate()::get)
                    } else {
                        ByteArray(0)
                    }
                    Log.i(
                        TAG,
                        "Audio encoder output format: $format csd=" +
                            config.joinToString("") { "%02x".format(it) }.ifEmpty { "<none>" },
                    )
                    if (aacFramesEmitted == 0L && !isAirPlayEldConfig(config)) {
                        val error = IllegalStateException(
                            "MediaCodec AAC-ELD encoder emitted non-AirPlay AudioSpecificConfig " +
                                "${config.joinToString("") { "%02x".format(it) }.ifEmpty { "<none>" }} (want f8e85000)",
                        )
                        Log.e(TAG, error.message ?: "MediaCodec AAC-ELD config error", error)
                        close(error)
                    }
                }
            },
            handler,
        )

        var readerThread: Thread? = null
        try {
            encoder.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val audioRecord = createAudioRecord()
            record = audioRecord
            audioRecord.startRecording()

            isCapturing = true
            readerThread = thread(name = "kite-audio-reader") { pumpAudio(encoder, audioRecord, activity) }

            Log.i(
                TAG,
                "Capturing audio ${format.sampleRate}Hz x${format.channelCount} " +
                    "AAC-ELD at ${format.bitRate / 1000} kbps",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start audio capture", e)
            close(e)
        }

        awaitClose {
            isCapturing = false
            runCatching { readerThread?.join(READER_JOIN_TIMEOUT_MS) }
            releaseResources()
        }
    }

    /** Indices the codec handed us, waiting for PCM. */
    private val pendingInputs = java.util.concurrent.ConcurrentLinkedQueue<Int>()

    /** Moves PCM from [AudioRecord] into the encoder (`read` blocks, so not on the codec thread). */
    private fun pumpAudio(encoder: MediaCodec, audioRecord: AudioRecord, activity: PlaybackActivity?) {
        val frameBytes = format.channelCount * BYTES_PER_SAMPLE * AudioFormat.SAMPLES_PER_FRAME
        val pcm = ByteArray(frameBytes)
        val frameDurationUs =
            frameBytes * 1_000_000L / (format.channelCount * BYTES_PER_SAMPLE * format.sampleRate)

        while (isCapturing) {
            // AudioRecord.read may return short reads; fill a whole 480-sample frame before queueing.
            var filledBytes = 0
            while (filledBytes < frameBytes && isCapturing) {
                val read = runCatching {
                    audioRecord.read(pcm, filledBytes, frameBytes - filledBytes)
                }.getOrElse { error ->
                    Log.w(TAG, "AudioRecord read failed", error)
                    -1
                }
                if (read < 0) break
                if (read == 0) continue
                filledBytes += read
            }
            if (filledBytes < frameBytes) break
            activity?.onPcm(pcm, frameBytes)
            val firstSampleUs = System.nanoTime() / 1_000 - frameDurationUs

            // PCM level probe: separates "capture works, receiver rejects" from "capture is silent".
            pcmPeak = maxOf(pcmPeak, peakAmplitude(pcm, frameBytes))
            pcmFramesRead++
            if (pcmFramesRead % 100 == 1L) {
                Log.d(TAG, "pcm frame #$pcmFramesRead peak=$pcmPeak")
                pcmPeak = 0
            }

            // Wait for an input buffer rather than drop a frame (dropping shifts the ELD RTP cadence).
            var index = -1
            while (isCapturing && index < 0) {
                index = pendingInputs.poll() ?: -1
                if (index < 0) Thread.sleep(1)
            }
            if (index < 0) break
            val queued = runCatching {
                val input = encoder.getInputBuffer(index) ?: return@runCatching false
                input.clear()
                input.put(pcm, 0, frameBytes)
                encoder.queueInputBuffer(index, 0, frameBytes, firstSampleUs, 0)
                true
            }.getOrElse { error ->
                Log.w(TAG, "Queueing audio input failed", error)
                false
            }
            if (!queued) break
        }

        // Signal end of stream so the encoder drains cleanly.
        runCatching {
            pendingInputs.poll()?.let { index ->
                encoder.queueInputBuffer(index, 0, 0, System.nanoTime() / 1_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }
    }

    /** Peak PCM amplitude since the last report; exposes silent capture. */
    private var pcmPeak = 0
    private var pcmFramesRead = 0L
    private var aacFramesEmitted = 0L

    /** Largest absolute 16-bit sample in the buffer. */
    private fun peakAmplitude(pcm: ByteArray, length: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            val magnitude = if (sample < 0) -sample else sample
            if (magnitude > peak) peak = magnitude
            i += BYTES_PER_SAMPLE
        }
        return peak
    }

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    private fun createAudioRecord(): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val channelMask = if (format.channelCount == 1) {
            AndroidAudioFormat.CHANNEL_IN_MONO
        } else {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        }

        val audioFormat = AndroidAudioFormat.Builder()
            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(format.sampleRate)
            .setChannelMask(channelMask)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            format.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_FLOOR_BYTES)

        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            // Several ELD frames of slack, so a scheduling hiccup does not drop audio.
            .setBufferSizeInBytes(minBuffer * BUFFER_SLACK)
            .build()
    }

    private fun toFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo): EncodedAudioFrame {
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val bytes = ByteArray(info.size).also(buffer::get)
        return EncodedAudioFrame(
            data = bytes,
            presentationTimeUs = info.presentationTimeUs,
            isCodecConfig = isConfig,
            capturedAtNanos = info.presentationTimeUs * 1_000,
        )
    }

    private fun releaseResources() {
        runCatching { record?.stop() }
        runCatching { record?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { callbackThread?.quitSafely() }
        pendingInputs.clear()
        record = null
        codec = null
        callbackThread = null
    }

    override fun close() {
        isCapturing = false
        releaseResources()
    }

    private companion object {
        const val TAG = "AudioEncoder"
        const val MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC
        const val BYTES_PER_SAMPLE = 2
        const val MIN_BUFFER_FLOOR_BYTES = 4 * 1024
        const val BUFFER_SLACK = 4
        const val READER_JOIN_TIMEOUT_MS = 500L
    }
}

internal fun eldEncoderFormat(format: AudioFormat): MediaFormat =
    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channelCount).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
        setInteger(MediaFormat.KEY_BIT_RATE, format.bitRate)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024)
    }
