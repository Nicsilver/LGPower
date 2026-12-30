package com.henry.kite.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Captures the screen into an H.264 or HEVC surface encoder and emits access units.
 *
 * MediaProjection renders straight into the encoder's input Surface, so frames
 * never touch the CPU or Java heap on the way in. The async MediaCodec callback
 * keeps the encoder off the caller's thread.
 *
 * Rotation is handled by rebuilding the encoder at the swapped dimensions and
 * resizing the virtual display: a MediaCodec cannot be reconfigured in place,
 * and the new parameter sets re-prime the receiver's decoder.
 *
 * The projection must already be authorised, and on API 34+ a foreground service
 * of type `mediaProjection` has to be running before the capture starts.
 */
class ScreenEncoder(
    context: Context,
    private val projection: MediaProjection,
    private val format: VideoFormat,
    /** Display long-edge cap the initial [format] was derived from, for rotation. */
    private val maxLongEdge: Int,
    /** The session's bitrate override, re-applied when the size changes. */
    private val bitRateOverride: Int?,
    val hevc: Boolean = false,
    /** Encode full-range BT.709 and ask the encoder to tag it (AirPlay); Chromecast uses limited. */
    val fullRange: Boolean = false,
    /** Prefer H.264 Main (CABAC) over Baseline for better quality at the same bitrate. */
    private val avcMainProfile: Boolean = false,
) : Closeable {

    /** False once configure fell back to limited range, so the SPS is not mislabelled. */
    @Volatile
    var fullRangeActive: Boolean = fullRange
        private set

    private val displayManager =
        context.applicationContext.getSystemService(DisplayManager::class.java)
    private val display: Display? = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
    private val densityDpi = context.applicationContext.resources.displayMetrics.densityDpi

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var callbackThread: HandlerThread? = null
    private var handler: Handler? = null

    /** Dimensions currently being encoded; swaps on rotation. */
    private var currentFormat: VideoFormat = format
    private val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

    private var currentRotation: Int = Surface.ROTATION_0
    private var projectionCallback: MediaProjection.Callback? = null
    private var codecCallback: MediaCodec.Callback? = null

    /**
     * HEVC parameter sets collected from MediaFormat's csd-0/1/2. Some vendor
     * encoders emit only one set in the BUFFER_FLAG_CODEC_CONFIG buffer, so the
     * sender combines this with the buffer to build a complete hvcC record.
     */
    @Volatile
    private var hevcCachedCsd: ByteArray? = null

    /**
     * Invoked on the encoder thread whenever rotation changed the encoded
     * dimensions, so the sender can put the new geometry in the stream header.
     */
    @Volatile
    var onFormatChanged: ((VideoFormat) -> Unit)? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            val current = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
            if (displayId != current.displayId) return
            if (current.rotation == currentRotation) return
            currentRotation = current.rotation
            // Serialise with the codec callbacks by rebuilding on the same thread.
            handler?.post { rebuildForRotation() }
        }

        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    /**
     * Starts capture and emits every access unit. Cancelling the collector tears
     * the whole pipeline down.
     *
     * Buffered rather than conflated: dropping a frame that a later P-frame
     * references would corrupt the stream until the next IDR.
     */
    fun frames(): Flow<EncodedFrame> = callbackFlow {
        val thread = HandlerThread("kite-encoder").apply { start() }
        callbackThread = thread
        val encoderHandler = Handler(thread.looper)
        handler = encoderHandler

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                // The user revoked the capture permission from the system UI.
                Log.i(TAG, "MediaProjection stopped by the system")
                close()
            }
        }
        projectionCallback = callback

        val encoder = MediaCodec.createEncoderByType(mime)
        codec = encoder
        val frames = VideoFrameQueue({ trySend(it).isSuccess }, ::requestKeyFrame)

        val callbackHandler = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Unused: input arrives through the Surface.
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    if (codec !== this@ScreenEncoder.codec) return
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        emit(buffer, info)?.let(frames::submit)
                    }
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Output buffer $index went away", e)
                } finally {
                    runCatching { codec.releaseOutputBuffer(index, false) }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "Encoder error (recoverable=${e.isRecoverable})", e)
                close(e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "Encoder output format: $format")
                if (hevc) {
                    cacheHevcCsd(format)?.let { csd ->
                        hevcCachedCsd = csd
                        Log.i(TAG, "Cached ${csd.size}B HEVC codec-specific data from output format")
                    }
                }
            }
        }
        codecCallback = callbackHandler

        encoder.setCallback(
            callbackHandler,
            encoderHandler,
        )

        try {
            configureEncoder(encoder, currentFormat)
            val surface = encoder.createInputSurface()
            inputSurface = surface

            projection.registerCallback(callback, encoderHandler)
            displayManager?.registerDisplayListener(displayListener, encoderHandler)
            currentRotation = display?.rotation ?: Surface.ROTATION_0

            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                currentFormat.width,
                currentFormat.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                encoderHandler,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")

            encoder.start()
            Log.i(
                TAG,
                "Capturing ${currentFormat.width}x${currentFormat.height}" +
                    "@${currentFormat.frameRate} at ${currentFormat.bitRate / 1000} kbps",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start capture", e)
            close(e)
        }

        awaitClose {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            runCatching { projection.unregisterCallback(callback) }
            releaseResources()
        }
    }

    private fun mediaFormatFor(
        target: VideoFormat,
        useFullRange: Boolean = fullRange,
        useMainProfile: Boolean = avcMainProfile,
    ): MediaFormat =
        MediaFormat.createVideoFormat(mime, target.width, target.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, target.bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, target.frameRate)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, target.frameRate.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, target.keyFrameIntervalSeconds)
            // VBR: a static screen costs almost nothing and motion bursts up to
            // the full budget. CBR's flat per-frame allocation is exactly what
            // smeared fast-moving content — the quantizer spiked the moment
            // frames got complex because the budget never grows.
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            // Not a compile-SDK constant ("max-bitrate" is read by the framework's
            // C2 mapping and clamped by the codec's own level limit).
            setInteger("max-bitrate", target.bitRate)

            // AirPlay receivers treat mirroring video as full-range (like an
            // iPhone): limited-range output arrives with lifted blacks and muted
            // colour on LG TVs. Ask the encoder for full-range BT.709 SDR; the
            // SPS is also patched in MirrorPump for encoders that mislabel it.
            if (useFullRange) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }

            // Main (CABAC) compresses better than Baseline at the same bitrate;
            // Chromecast's OFFER advertises main. Baseline stays the fallback.
            if (hevc) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            } else if (useMainProfile) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel52)
            } else {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel52)
            }

            // Repeat the last frame when the screen is static, otherwise the
            // receiver's decoder stalls and playback looks frozen.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, STATIC_FRAME_REPEAT_US)
        }

    /**
     * Configures the codec, retrying at AVC Level 4.1 when the device rejects
     * Level 5.2. Every consumer of this stream (VideoToolbox on macOS, the
     * d3d12 decoders on Windows, Android's own decoder) handles 5.2; only
     * some encoders refuse to *produce* it.
     */
    private fun configureEncoder(encoder: MediaCodec, target: VideoFormat) {
        fun attempt(format: MediaFormat): Boolean = try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Encoder configure rejected: ${format.getString(MediaFormat.KEY_MIME)} " +
                "${format.getInteger(MediaFormat.KEY_WIDTH)}x${format.getInteger(MediaFormat.KEY_HEIGHT)}", e)
            false
        }

        fullRangeActive = fullRange
        val requested = mediaFormatFor(target)
        if (attempt(requested)) {
            Log.i(
                TAG,
                "Encoder configured: hevc=$hevc fullRange=$fullRange mainProfile=$avcMainProfile",
            )
            return
        }

        // Try a lower AVC level first, then drop the optional profile/color keys.
        if (!hevc) {
            requested.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            if (attempt(requested)) return
            val safe = mediaFormatFor(target, useFullRange = false, useMainProfile = false)
            if (attempt(safe)) {
                fullRangeActive = false
                Log.w(TAG, "Fell back to Baseline limited-range encoder")
                return
            }
            safe.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            if (attempt(safe)) return
        } else {
            val safe = mediaFormatFor(target, useFullRange = false)
            if (attempt(safe)) {
                fullRangeActive = false
                Log.w(TAG, "HEVC encoder rejected full-range color keys; using limited range")
                return
            }
        }
        throw IllegalStateException("could not configure a $mime encoder at ${target.width}x${target.height}")
    }

    /**
     * Rebuilds the encoder for the post-rotation dimensions.
     *
     * The new encoder is started before the old one is torn down, so a failure
     * anywhere leaves the old pipeline intact except for the moment its surface
     * is detached — and that is restored in the failure path.
     */
    private fun rebuildForRotation() {
        val screen = display
        if (screen == null) return

        val (realWidth, realHeight) = screen.realSize()
        val landscape = realWidth >= realHeight
        val long = maxOf(format.width, format.height)
        val short = minOf(format.width, format.height)
        val maxWidth = if (landscape) long else short
        val maxHeight = if (landscape) short else long
        val scale = minOf(1.0, maxWidth.toDouble() / realWidth, maxHeight.toDouble() / realHeight)
        val rotated = VideoFormat.forDisplay(
            displayWidth = (realWidth * scale).toInt(),
            displayHeight = (realHeight * scale).toInt(),
            maxLongEdge = maxLongEdge,
            frameRate = currentFormat.frameRate,
            bitRate = bitRateOverride,
        )
        replaceEncoder(rotated)
    }

    private fun replaceEncoder(target: VideoFormat) {
        if (target == currentFormat) return
        val virtualDisplay = virtualDisplay ?: return
        val oldCodec = codec ?: return
        val oldSurface = inputSurface ?: return
        Log.i(
            TAG,
            "Rebuilding encoder at ${target.width}x${target.height}@${target.frameRate}",
        )
        var replacement: MediaCodec? = null
        var replacementSurface: Surface? = null
        runCatching {
            val newCodec = MediaCodec.createEncoderByType(mime).also { replacement = it }
            configureEncoder(newCodec, target)
            val newSurface = newCodec.createInputSurface().also { replacementSurface = it }
            newCodec.setCallback(
                codecCallback ?: error("encoder callback unavailable"),
                handler,
            )
            newCodec.start()

            virtualDisplay.setSurface(null)
            virtualDisplay.resize(target.width, target.height, densityDpi)
            virtualDisplay.setSurface(newSurface)
            runCatching { oldCodec.stop() }
            runCatching { oldCodec.release() }
            runCatching { oldSurface.release() }
            codec = newCodec
            inputSurface = newSurface
            currentFormat = target
            onFormatChanged?.invoke(target)
        }.onFailure { error ->
            Log.e(TAG, "Encoder rebuild failed; restoring the old capture", error)
            runCatching { replacement?.release() }
            runCatching { replacementSurface?.release() }
            runCatching {
                virtualDisplay.resize(currentFormat.width, currentFormat.height, densityDpi)
                virtualDisplay.setSurface(oldSurface)
            }
        }
    }

    fun adapt(bitsPerSecond: Int, framesPerSecond: Int) {
        handler?.post {
            if (framesPerSecond != currentFormat.frameRate) {
                replaceEncoder(currentFormat.copy(bitRate = bitsPerSecond, frameRate = framesPerSecond))
            } else {
                applyBitRate(bitsPerSecond)
            }
        }
    }

    /** Forces an IDR frame, which is how the receiver recovers after a stall. */
    fun requestKeyFrame() {
        runCatching {
            codec?.setParameters(
                android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                },
            )
        }.onFailure { Log.w(TAG, "Key frame request failed", it) }
    }

    /** Adjusts bitrate mid-session; used when the send queue starts backing up. */
    private fun applyBitRate(bitsPerSecond: Int) {
        runCatching {
            codec?.setParameters(
                android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond) },
            )
            currentFormat = currentFormat.copy(bitRate = bitsPerSecond)
        }.onFailure { Log.w(TAG, "Bitrate change failed", it) }
    }

    private fun emit(buffer: ByteBuffer, info: MediaCodec.BufferInfo): EncodedFrame? {
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0

        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        var bytes = ByteArray(info.size).also(buffer::get)
        if (isConfig && hevc) {
            val cached = hevcCachedCsd
            if (cached != null && cached.isNotEmpty()) {
                // Prepend cached CSD so VPS/SPS/PPS are all present even when
                // this vendor's config buffer carries only one parameter set.
                bytes = cached + bytes
            }
        }

        return EncodedFrame(
            data = bytes,
            presentationTimeUs = info.presentationTimeUs,
            isKeyFrame = isKeyFrame,
            isCodecConfig = isConfig,
            width = currentFormat.width,
            height = currentFormat.height,
        )
    }

    /** Concatenates Annex-B csd-0/1/2 from the output format, prefixing start codes. */
    private fun cacheHevcCsd(format: MediaFormat): ByteArray? {
        val out = ByteArrayOutputStream()
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val buffer = runCatching { format.getByteBuffer(key) }.getOrNull() ?: continue
            val bytes = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
            if (bytes.isEmpty()) continue
            val hasStartCode = bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                (bytes[2] == 1.toByte() || (bytes.size >= 4 && bytes[2] == 0.toByte() && bytes[3] == 1.toByte()))
            if (!hasStartCode) out.write(byteArrayOf(0, 0, 0, 1))
            out.write(bytes)
        }
        val result = out.toByteArray()
        return result.takeIf { it.isNotEmpty() }
    }

    private fun releaseResources() {
        runCatching { virtualDisplay?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { callbackThread?.quitSafely() }
        virtualDisplay = null
        codec = null
        inputSurface = null
        callbackThread = null
        handler = null
        hevcCachedCsd = null
    }

    override fun close() = releaseResources()

    private companion object {
        const val TAG = "ScreenEncoder"
        const val VIRTUAL_DISPLAY_NAME = "Kite"
        const val BITRATE_MODE_CBR = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR

        /** Resend the previous frame after this long with no screen change. */
        const val STATIC_FRAME_REPEAT_US = 100_000L
    }
}

/** Check for a hardware surface encoder before advertising the high-resolution path. */
fun supportsHevcScreen(format: VideoFormat): Boolean = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        if (!info.isEncoder || !info.isHardwareAccelerated) return@any false
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        if (mime !in info.supportedTypes) return@any false
        val caps = info.getCapabilitiesForType(mime)
        val video = caps.videoCapabilities ?: return@any false
        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in caps.colorFormats &&
            video.areSizeAndRateSupported(format.width, format.height, format.frameRate.toDouble())
    }
}.getOrDefault(false)

private fun Display.realSize(): Pair<Int, Int> {
    val point = android.graphics.Point()
    getRealSize(point)
    return point.x to point.y
}

/** Coroutine channel hint: buffer generously, never conflate encoded video. */
internal val FRAME_BUFFER_OVERFLOW = BufferOverflow.SUSPEND
