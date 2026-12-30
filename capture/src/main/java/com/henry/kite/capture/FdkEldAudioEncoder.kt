package com.henry.kite.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.concurrent.thread
import android.media.AudioFormat as AndroidAudioFormat

/**
 * Captures playback audio and emits AAC-ELD frames with the bundled software
 * FDK-AAC encoder (no MediaCodec AAC-ELD support required).
 *
 * AirPlay mirroring audio on LG's receiver is only audible as AAC-ELD
 * (ct=8, 480 samples/frame, 44.1 kHz stereo). Phones without a vendor
 * MediaCodec ELD encoder previously fell back to ALAC, which the TV accepts
 * from the protocol but never renders. This encoder produces exactly the
 * configuration LG plays: AOT 39, 256 kbps, TT_MP4_RAW, SBR off, ASC f8e85000.
 *
 * Audio comes from [AudioPlaybackCaptureConfiguration] — the same projection
 * grant as the screen capture. Each 480-sample stereo S16LE frame (1920 bytes)
 * is passed to [FdkEldNative] on the reader thread; encoding takes a small
 * fraction of the 10.9 ms frame budget on current ARM cores.
 */
class FdkEldAudioEncoder(private val projection: MediaProjection) : AudioFrameSource {

    private var record: AudioRecord? = null

    @Volatile
    private var isCapturing = false

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    override fun frames(activity: PlaybackActivity?): Flow<EncodedAudioFrame> = callbackFlow {
        if (!FdkEldNative.isAvailable()) {
            val cause = FdkEldNative.loadError()
                ?: IllegalStateException("FDK AAC-ELD library could not be opened")
            Log.e(TAG, "FDK AAC-ELD encoder unavailable", cause)
            close(cause)
            return@callbackFlow
        }

        val audioRecord = try {
            createAudioRecord()
        } catch (e: Throwable) {
            Log.e(TAG, "Could not build playback AudioRecord (${SAMPLE_RATE}Hz stereo)", e)
            close(e)
            return@callbackFlow
        }
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            val error = IllegalStateException(
                "AudioRecord not initialised for playback capture (state=${audioRecord.state}; " +
                    "is RECORD_AUDIO granted and playback capture allowed?)",
            )
            Log.e(TAG, error.message, error)
            runCatching { audioRecord.release() }
            close(error)
            return@callbackFlow
        }
        try {
            audioRecord.startRecording()
        } catch (e: Throwable) {
            Log.e(TAG, "AudioRecord.startRecording() failed", e)
            runCatching { audioRecord.release() }
            close(e)
            return@callbackFlow
        }
        if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            val error = IllegalStateException(
                "AudioRecord did not enter RECORDING state (state=${audioRecord.recordingState})",
            )
            Log.e(TAG, error.message, error)
            runCatching { audioRecord.release() }
            close(error)
            return@callbackFlow
        }

        val handle = FdkEldNative.create()
        if (handle == 0L) {
            val error = IllegalStateException("FDK AAC-ELD encoder could not be created")
            Log.e(TAG, error.message ?: "FDK AAC-ELD error", error)
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            close(error)
            return@callbackFlow
        }
        val config = FdkEldNative.config(handle)
        if (config == null || !isAirPlayEldConfig(config)) {
            val error = IllegalStateException(
                "FDK AAC-ELD returned unexpected AudioSpecificConfig " +
                    "${config?.joinToString("") { "%02x".format(it) } ?: "<null>"} (want f8e85000)",
            )
            Log.e(TAG, error.message ?: "FDK AAC-ELD error", error)
            FdkEldNative.destroy(handle)
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            close(error)
            return@callbackFlow
        }

        record = audioRecord
        isCapturing = true
        Log.i(
            TAG,
            "FDK AAC-ELD playback capture started: ${SAMPLE_RATE}Hz stereo PCM16, " +
                "$FRAME_SAMPLES samples/frame, $BIT_RATE bps, config=" +
                config.joinToString("") { "%02x".format(it) },
        )

        val reader = thread(name = "kite-fdk-eld-reader") {
            // The reader must wake for every 10.9 ms ELD frame. Under a 30 Mbps video
            // encode its default-priority thread can be scheduled late often enough to
            // overrun the AudioRecord ring, which is heard as broken audio.
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            readFrames(audioRecord, activity, handle)
        }

        awaitClose {
            isCapturing = false
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            record = null
            runCatching { reader.join(1_000) }
            FdkEldNative.destroy(handle)
        }
    }.buffer(ELD_QUEUE_DEPTH)

    private fun ProducerScope<EncodedAudioFrame>.readFrames(
        audioRecord: AudioRecord,
        activity: PlaybackActivity?,
        handle: Long,
    ) {
        val pcm = ByteArray(PCM_BYTES_PER_FRAME)
        val out = ByteArray(FdkEldNative.MAX_FRAME_BYTES)
        val timestamp = AudioTimestamp()
        var samplesSubmitted = 0L
        var bytesInFrame = 0
        var framesEmitted = 0L
        var framesDropped = 0L
        try {
            while (isCapturing) {
                val read = audioRecord.read(pcm, bytesInFrame, pcm.size - bytesInFrame)
                check(read >= 0 || !isCapturing) { "AudioRecord read returned $read" }
                bytesInFrame += read.coerceAtLeast(0)
                if (bytesInFrame == pcm.size) {
                    val capturedAt = captureTime(audioRecord, timestamp, samplesSubmitted)
                    activity?.onPcm(pcm, pcm.size)
                    val encoded = FdkEldNative.encode(handle, pcm, pcm.size, out)
                    if (encoded < 0) {
                        val error = IllegalStateException("FDK AAC-ELD encode failed (code=$encoded)")
                        Log.e(TAG, error.message ?: "FDK AAC-ELD error", error)
                        channel.close(error)
                        return
                    }
                    val timestampUs = samplesSubmitted * 1_000_000L / SAMPLE_RATE
                    if (encoded > 0) {
                        val packet = EncodedAudioFrame(
                            out.copyOf(encoded),
                            timestampUs,
                            false,
                            capturedAt,
                            samplesSubmitted,
                        )
                        val delivered = trySend(packet)
                        if (delivered.isClosed) break
                        if (delivered.isFailure) {
                            // The collector (sender thread) fell more than the queue depth
                            // behind. Never hide this: a dropped frame is an audio hole.
                            framesDropped++
                            if (framesDropped == 1L || framesDropped % 50L == 0L) {
                                Log.w(
                                    TAG,
                                    "audio queue full: dropped=$framesDropped frame(s) " +
                                        "(collector is not keeping up)",
                                )
                            }
                        } else {
                            framesEmitted++
                        }
                    }
                    samplesSubmitted += FRAME_SAMPLES
                    bytesInFrame = 0
                    if (samplesSubmitted % (FRAME_SAMPLES * 100L) == 0L) {
                        Log.i(
                            TAG,
                            "captured ${samplesSubmitted} samples (${framesEmitted} ELD frames): " +
                                "pcmBytes=${activity?.pcmBytes ?: 0} peak=${activity?.peak ?: 0} " +
                                "dropped=$framesDropped",
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "FDK AAC-ELD capture ended with an error", e)
            channel.close(e)
        } finally {
            channel.close()
        }
    }

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    private fun createAudioRecord(): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormat = AndroidAudioFormat.Builder()
            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AndroidAudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AndroidAudioFormat.CHANNEL_IN_STEREO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_FLOOR_BYTES)

        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            // Several ELD frames of slack, so a scheduling hiccup does not drop audio.
            .setBufferSizeInBytes(minBuffer * BUFFER_SLACK)
            .build()
    }

    private fun captureTime(audioRecord: AudioRecord, timestamp: AudioTimestamp, firstSample: Long): Long {
        val readFinishedAt = System.nanoTime()
        val status = audioRecord.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
        if (firstSample == 0L) {
            Log.i(
                TAG,
                "first AudioRecord timestamp: status=$status frame=${timestamp.framePosition} " +
                    "time=${timestamp.nanoTime}",
            )
        }
        return audioCaptureTime(
            firstSample = firstSample,
            samplesRead = FRAME_SAMPLES,
            sampleRate = SAMPLE_RATE,
            readFinishedAt = readFinishedAt,
            deviceFrame = timestamp.framePosition.takeIf { status == AudioRecord.SUCCESS },
            deviceTime = timestamp.nanoTime,
        )
    }

    override fun close() {
        isCapturing = false
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
    }

    private companion object {
        const val TAG = "FdkEldAudioEncoder"
        const val SAMPLE_RATE = 44_100
        const val FRAME_SAMPLES = AudioFormat.SAMPLES_PER_FRAME
        const val PCM_BYTES_PER_FRAME = FRAME_SAMPLES * AudioFormat.CHANNEL_COUNT * 2
        const val BIT_RATE = AudioFormat.ELD_BIT_RATE
        const val MIN_BUFFER_FLOOR_BYTES = 4 * 1024
        /**
         * Eight minimum buffers (~300 ms) of AudioRecord slack: the frame cadence stays
         * real-time, but a scheduling stall around a screen rotation no longer loses PCM.
         */
        const val BUFFER_SLACK = 8

        /** Frames the callbackFlow may buffer before the reader is told about backpressure. */
        const val ELD_QUEUE_DEPTH = 256
    }
}
