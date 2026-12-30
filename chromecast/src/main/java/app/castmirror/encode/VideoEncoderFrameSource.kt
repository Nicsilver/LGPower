package app.castmirror.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import app.castmirror.core.cast.streaming.EncodedFrame
import app.castmirror.core.cast.streaming.FrameIds
import app.castmirror.core.cast.streaming.FrameSource
import app.castmirror.core.cast.streaming.RtpTime
import app.castmirror.util.AppLog
import java.nio.ByteBuffer

/** Why a key frame was asked for. */
enum class KeyFrameReason {
    /** No key frame emitted yet; this is the first one. */
    INITIAL,

    /** The receiver asked for one — a PLI arrived, or the core's checkpoint has not advanced. */
    RECEIVER,

    /** Screen rotated; a fresh IDR is cheaper than deltas. */
    ROTATION,
}

/** Point-in-time reading of the encoder's cumulative counters, for diagnostics. */
data class EncodeSnapshot(
    val framesEmitted: Long,
    val keyFramesEmitted: Long,
    val bytesEmitted: Long,
    val keyFrameRequestsIssued: Long,
)

/**
 * A [FrameSource] backed by a surface-input [MediaCodec] video encoder.
 *
 * Its input surface is handed to a `VirtualDisplay` by `ScreenCapture`, so the display server
 * composites straight into the encoder. [nextFrame] runs on the core's `cast-pump-video` thread
 * and drains the encoder output inline: one thread for the whole video path, no queue or extra
 * copy, no frame overtaking, and the frame-id contract is simply the id passed in.
 *
 * The `MediaFormat` reproduces GMS's `VideoSource` (CBR, no B-frames, 60 s I-frame interval since
 * Cast re-syncs on PLI, `repeat-previous-frame-after` to keep a static screen alive, in-band
 * SPS/PPS on IDRs), plus `priority` (realtime) and API 30+ `latency` for low-latency mirroring.
 *
 * @param codecName the codec as named in the OFFER: `h264`, `vp8` or `vp9`.
 * @param errorRecoveryMode the OFFER's `errorRecoveryMode`, forwarded to the encoder as GMS does.
 */
class VideoEncoderFrameSource(
    private val codecName: String,
    val width: Int,
    val height: Int,
    initialBitRate: Int,
    private val frameRate: Int,
    private val keyFrameIntervalSeconds: Int,
    private val rtpTimebase: Int,
    private val errorRecoveryMode: String? = null,
) : FrameSource {

    private val mime = mimeFor(codecName)
    private val isH264 = mime == MediaFormat.MIMETYPE_VIDEO_AVC
    private val bufferInfo = MediaCodec.BufferInfo()

    /** Guards the codec against concurrent `setParameters` / `close` from the service threads. */
    private val codecLock = Any()

    private val codec: MediaCodec
    private val configuration: Configuration

    /** The surface the virtual display must render into. */
    val inputSurface: Surface

    /** Cached `csd-0` + `csd-1`, prepended manually when the encoder ignored the prepend flag. */
    private var codecSpecificData: ByteArray? = null

    /** Set once an IDR is observed to be missing its SPS, from which point CSD is prepended by hand. */
    private var prependCsdManually = false

    private var currentBitRate = initialBitRate
    private var basePresentationUs = Long.MIN_VALUE
    private var lastRtpTimestamp = -1L
    /** Most recent key frame id, or [FrameIds.LEADER] (not 0, which is a valid first frame id). */
    private var lastKeyFrameId = FrameIds.LEADER
    private var lastKeyFrameRequestMs = 0L

    @Volatile
    private var framesEmitted = 0L

    @Volatile
    private var keyFramesEmitted = 0L

    @Volatile
    private var bytesEmitted = 0L

    @Volatile
    private var keyFrameRequestsIssued = 0L

    private var verifiedFirstKeyFrame = false

    @Volatile
    private var closed = false

    init {
        require(width > 0 && height > 0) { "invalid encode size ${width}x$height" }
        val (created, config) = configureWithFallbacks()
        codec = created
        configuration = config
        inputSurface = codec.createInputSurface()
        codec.start()
        AppLog.i(
            "encoder: $mime ${width}x$height @ ${frameRate}fps ${initialBitRate / 1000}kbps " +
                "(tier=${config.tier}, prepend-sps-pps=${config.prependHeaderRequested})"
        )
    }

    // ---- FrameSource ------------------------------------------------------------------------

    /**
     * Drains the encoder until a sendable frame appears or [timeoutMs] elapses.
     *
     * Drops buffers that must never reach the wire: `BUFFER_FLAG_CODEC_CONFIG` (cached as CSD;
     * Cast has no config channel), deltas before the first key frame, and non-increasing RTP
     * timestamps (MediaCodec emits those on a static screen).
     */
    override fun nextFrame(timeoutMs: Long, nextFrameId: Int): EncodedFrame? {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (!closed) {
            val remainingUs = ((deadlineNs - System.nanoTime()) / 1_000L).coerceAtLeast(0L)
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, remainingUs)
            } catch (e: MediaCodec.CodecException) {
                // Catch before IllegalStateException to reach diagnosticInfo, the useful part.
                if (closed) return null
                throw IllegalStateException("video encoder failed: ${e.diagnosticInfo}", e)
            } catch (e: IllegalStateException) {
                // Expected when close() released the codec under a blocked dequeue.
                if (closed) return null
                throw IllegalStateException("video encoder failed while dequeuing output", e)
            }

            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (System.nanoTime() >= deadlineNs) return null
                }

                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> cacheCsd(codec.outputFormat)

                index < 0 -> Unit

                else -> {
                    val frame = consumeOutputBuffer(index, nextFrameId)
                    if (frame != null) return frame
                    if (System.nanoTime() >= deadlineNs) return null
                }
            }
        }
        return null
    }

    /**
     * The core's key-frame request, from the pump thread.
     *
     * Called every pump iteration while a key frame is needed (first frame, PLI or checkpoint
     * stall); reported as [KeyFrameReason.RECEIVER] unless no key frame has been emitted yet.
     */
    override fun requestKeyFrame() = requestKeyFrame(KeyFrameReason.RECEIVER)

    /**
     * Asks the encoder for an IDR, at most once per second, recording why.
     *
     * The pump calls the receiver path ~10 times a second while a key frame is outstanding, so
     * without the limit the encoder would emit only key frames (GMS uses the same 1/s limit).
     * Issued requests are logged and counted; rate-limited ones are dropped silently.
     *
     * @param reason the trigger, for diagnostics; [KeyFrameReason.RECEIVER] is reported as
     *   [KeyFrameReason.INITIAL] until the first key frame has been emitted.
     */
    fun requestKeyFrame(reason: KeyFrameReason) {
        val now = System.nanoTime() / 1_000_000L
        synchronized(codecLock) {
            if (closed) return
            if (now - lastKeyFrameRequestMs < KEY_FRAME_REQUEST_INTERVAL_MS) return
            lastKeyFrameRequestMs = now
            keyFrameRequestsIssued++
            val effective = if (reason == KeyFrameReason.RECEIVER && lastKeyFrameId == FrameIds.LEADER) {
                KeyFrameReason.INITIAL
            } else {
                reason
            }
            AppLog.i("encoder: key-frame request issued (${effective.name.lowercase()})")
            runCatching {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }.onFailure { AppLog.w("encoder: request-sync failed", it) }
        }
    }

    /** A snapshot of the cumulative counters, for the diagnostics STATS line. */
    fun snapshot(): EncodeSnapshot =
        EncodeSnapshot(framesEmitted, keyFramesEmitted, bytesEmitted, keyFrameRequestsIssued)

    /**
     * Retargets the encoder's bitrate. The session service drives this from a GMS-style bitrate
     * controller; the core only exposes congestion through `SenderStats`.
     */
    override fun requestBitrate(bitsPerSecond: Int) {
        val clamped = bitsPerSecond.coerceAtLeast(MIN_BITRATE_BPS)
        if (clamped == currentBitRate) return
        currentBitRate = clamped
        setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped) })
    }

    /**
     * Stops and releases the encoder. Idempotent.
     *
     * Teardown may run while the pump is blocked in [nextFrame], so [closed] is set first: the
     * pump either sees it or catches the `IllegalStateException` the release provokes.
     */
    override fun close() {
        if (closed) return
        closed = true
        synchronized(codecLock) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        runCatching { inputSurface.release() }
        AppLog.i("encoder: released after $framesEmitted frame(s)")
    }

    // ---- output handling --------------------------------------------------------------------

    /** Turns one dequeued output buffer into a frame, or consumes it and returns `null`. */
    private fun consumeOutputBuffer(index: Int, nextFrameId: Int): EncodedFrame? {
        val flags = bufferInfo.flags
        val size = bufferInfo.size

        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            if (size > 0) codecSpecificData = readBuffer(index)
            releaseOutputBuffer(index)
            return null
        }
        if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            releaseOutputBuffer(index)
            AppLog.i("encoder: end of stream")
            closed = true
            return null
        }
        if (size <= 0) {
            releaseOutputBuffer(index)
            return null
        }

        val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        if (!isKeyFrame && lastKeyFrameId == FrameIds.LEADER) {
            // Receiver has nothing to decode against yet (GMS drops these too).
            releaseOutputBuffer(index)
            return null
        }

        val presentationUs = bufferInfo.presentationTimeUs
        var payload = readBuffer(index)
        releaseOutputBuffer(index)

        if (isH264) payload = prepareH264(payload, isKeyFrame)

        if (basePresentationUs == Long.MIN_VALUE) basePresentationUs = presentationUs
        var rtpTimestamp = RtpTime.ticksFromMicros(presentationUs - basePresentationUs, rtpTimebase)
        if (rtpTimestamp <= lastRtpTimestamp) {
            // libcast CHECKs strict monotonicity, but dropping an already-encoded frame breaks the
            // H.264 reference chain. Nudge one tick (~11 µs at 90 kHz) instead.
            rtpTimestamp = lastRtpTimestamp + 1
        }
        lastRtpTimestamp = rtpTimestamp
        if (isKeyFrame) {
            lastKeyFrameId = nextFrameId
            keyFramesEmitted++
        }
        framesEmitted++
        bytesEmitted += payload.size

        return EncodedFrame(
            frameId = nextFrameId,
            isKeyFrame = isKeyFrame,
            // Delta references its immediate predecessor (frameId - 1), key references itself:
            // openscreen's default for this linear no-B-frame chain. Unlike GMS's "last key frame"
            // reference, this makes a missing frame visible to dependency tracking.
            referencedFrameId = if (isKeyFrame) nextFrameId else nextFrameId - 1,
            rtpTimestamp = rtpTimestamp,
            data = payload,
            captureTimeMs = presentationUs / 1000L,
        )
    }

    /**
     * Ensures an H.264 access unit is Annex-B and that an IDR carries its SPS/PPS in band.
     *
     * Inspects the first key frame: if `prepend-sps-pps-to-idr-frames` was accepted but the vendor
     * encoder ignored it (no SPS NAL), manual prepending is enabled for the rest of the session.
     */
    private fun prepareH264(payload: ByteArray, isKeyFrame: Boolean): ByteArray {
        val annexB = AnnexB.toAnnexB(payload)
        if (!isKeyFrame) return annexB

        if (!verifiedFirstKeyFrame) {
            verifiedFirstKeyFrame = true
            if (!AnnexB.containsNalType(annexB, AnnexB.NAL_TYPE_SPS)) {
                prependCsdManually = true
                AppLog.w(
                    "encoder: the first IDR carried no SPS; prepending cached codec-specific data " +
                        "by hand for the rest of the session"
                )
            }
        }
        if (!prependCsdManually) return annexB

        val csd = codecSpecificData
        if (csd == null) {
            AppLog.w("encoder: no codec-specific data cached; the receiver may not be able to decode")
            return annexB
        }
        return AnnexB.prepend(AnnexB.toAnnexB(csd), annexB)
    }

    /** Caches `csd-0`/`csd-1` from the output format as one Annex-B blob. */
    private fun cacheCsd(format: MediaFormat) {
        val parts = ArrayList<ByteArray>(2)
        for (key in CSD_KEYS) {
            val buffer: ByteBuffer = runCatching { format.getByteBuffer(key) }.getOrNull() ?: continue
            val bytes = ByteArray(buffer.remaining())
            buffer.duplicate().get(bytes)
            if (bytes.isNotEmpty()) parts.add(bytes)
        }
        if (parts.isEmpty()) return
        var total = 0
        for (p in parts) total += p.size
        val blob = ByteArray(total)
        var w = 0
        for (p in parts) {
            System.arraycopy(p, 0, blob, w, p.size)
            w += p.size
        }
        codecSpecificData = blob
        AppLog.i("encoder: cached ${blob.size} bytes of codec-specific data")
    }

    private fun readBuffer(index: Int): ByteArray {
        val buffer = codec.getOutputBuffer(index)
            ?: throw IllegalStateException("encoder returned a null output buffer")
        buffer.position(bufferInfo.offset)
        buffer.limit(bufferInfo.offset + bufferInfo.size)
        val bytes = ByteArray(bufferInfo.size)
        buffer.get(bytes)
        return bytes
    }

    private fun releaseOutputBuffer(index: Int) {
        runCatching { codec.releaseOutputBuffer(index, false) }
    }

    private fun setParameters(params: Bundle) {
        if (closed) return
        synchronized(codecLock) {
            if (closed) return
            runCatching { codec.setParameters(params) }
                .onFailure { AppLog.w("encoder: setParameters failed", it) }
        }
    }

    // ---- configuration ----------------------------------------------------------------------

    /** What survived the configure fallbacks, for logging and for the CSD-prepend decision. */
    private class Configuration(val tier: String, val prependHeaderRequested: Boolean)

    /**
     * Configures the encoder, degrading the format until one is accepted.
     *
     * Tiers drop the keys most likely to be rejected: 1. everything (vendor keys, profile/level,
     * low-latency hints, prepend flag); 2. GMS's own format without vendor keys or profile/level;
     * 3. without `prepend-sps-pps-to-idr-frames` too (CSD is then prepended manually in
     * [prepareH264]). A failed `configure` leaves a `MediaCodec` unusable, so each tier gets a
     * fresh instance.
     */
    private fun configureWithFallbacks(): Pair<MediaCodec, Configuration> {
        val tiers = listOf(
            Configuration("full", true),
            Configuration("gms", true),
            Configuration("minimal", false),
        )
        var lastError: Throwable? = null
        for (tier in tiers) {
            val created = try {
                MediaCodec.createEncoderByType(mime)
            } catch (e: Throwable) {
                throw IllegalStateException("no encoder available for $mime", e)
            }
            try {
                created.configure(buildFormat(tier), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return created to tier
            } catch (e: Throwable) {
                lastError = e
                runCatching { created.release() }
                AppLog.w("encoder: configure tier '${tier.tier}' rejected", e)
            }
        }
        throw IllegalStateException("could not configure a $mime encoder at ${width}x$height", lastError)
    }

    private fun buildFormat(tier: Configuration): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, currentBitRate)
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyFrameIntervalSeconds)
        // Cast's frame model is a linear chain; B-frames are unsendable.
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        // Static screens produce no frames; repeating the last keeps RTP flowing and avoids the
        // receiver's 15 s media timeout.
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_PREVIOUS_FRAME_AFTER_US)
        format.setInteger(KEY_MAX_PTS_GAP_TO_ENCODER, MAX_PTS_GAP_US)
        format.setFloat(KEY_MAX_FPS_TO_ENCODER, frameRate.toFloat())
        format.setInteger(MediaFormat.KEY_PRIORITY, PRIORITY_REALTIME)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        if (tier.prependHeaderRequested && isH264) {
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
        if (tier.tier == "full") {
            errorRecoveryMode?.takeIf { it.isNotEmpty() }
                ?.let { format.setString(KEY_ERROR_RECOVERY_MODE, it) }
            format.setInteger(KEY_USE_INTRA_MACROBLOCK_CYCLIC_MODE, 0)
            // Cast receivers expect limited-range BT.709 SDR; explicit tags keep conversion and
            // SPS VUI consistent. Fallback tiers omit these optional keys.
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (isH264) {
                // Advertised in the OFFER as profile "main" / level "4" like GMS; Main/CABAC,
                // level 4.2 covers 1080p60.
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            }
        }
        return format
    }

    companion object {
        /** Maps an OFFER codec name to an Android MIME type (GMS's `goxg.a`); throws if unsupported. */
        fun mimeFor(codecName: String): String = when (codecName.lowercase()) {
            "h264" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> throw IllegalArgumentException("unsupported video codec '$codecName'")
        }

        /** GMS's rate limit on `request-sync`, in milliseconds. */
        const val KEY_FRAME_REQUEST_INTERVAL_MS = 1_000L

        /** GMS's `repeat-previous-frame-after`, in microseconds. */
        const val REPEAT_PREVIOUS_FRAME_AFTER_US = 70_000L

        /** GMS's `max-pts-gap-to-encoder`, in microseconds. */
        const val MAX_PTS_GAP_US = 33_333

        /** `MediaFormat` key GMS sets alongside the frame rate; no public constant exists. */
        const val KEY_MAX_FPS_TO_ENCODER = "max-fps-to-encoder"

        /** `MediaFormat` key bounding input timestamp gaps before the encoder sees a discontinuity. */
        const val KEY_MAX_PTS_GAP_TO_ENCODER = "max-pts-gap-to-encoder"

        /** Vendor key GMS forwards from the OFFER's `errorRecoveryMode`. */
        const val KEY_ERROR_RECOVERY_MODE = "error_recovery_mode"

        /** Vendor key GMS sets to 0 when cyclic intra refresh is disabled. */
        const val KEY_USE_INTRA_MACROBLOCK_CYCLIC_MODE = "use_intra_macroblock_cyclic_mode"

        /** `MediaFormat.KEY_PRIORITY` value meaning "realtime". */
        const val PRIORITY_REALTIME = 0

        /** Never ask an encoder for less than this; below it the picture is not worth sending. */
        const val MIN_BITRATE_BPS = 300_000

        private val CSD_KEYS = listOf("csd-0", "csd-1")
    }
}
