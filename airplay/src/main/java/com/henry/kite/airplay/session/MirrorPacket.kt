package com.henry.kite.airplay.session

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The 128-byte header in front of every buffer on the mirroring data connection (UxPlay
 * `raop_rtp_mirror.c`). All fields little-endian:
 *
 * ```
 * 0:4   payload length after encryption (int)    4:6   payload type (0 video, 1 config, 2 heartbeat)
 * 6:8   payload option / sub-flag                8:16  NTP-style timestamp (long)
 * 16:20 width_0 (float, encoded width)           20:24 height_0 (float)
 * 40:44 source width (float)                     44:48 source height (float)
 * 48:52 unknown width (float)                    52:56 unknown height (float)
 * 56:60 display width (float)                    60:64 display height (float)
 * ```
 *
 * Offsets 16/20/40/44/56/60 are read by the receiver's codec-config branch; 48/52 are logged only.
 */
object MirrorPacket {
    const val HEADER_SIZE = 128

    /** Video access unit, AVCC length-prefixed. */
    const val TYPE_VIDEO = 0

    /** Codec config: an `avcC` record, sent unencrypted. */
    const val TYPE_CODEC_CONFIG = 1

    /** Heartbeat the receiver tolerates with an empty payload. */
    const val TYPE_HEARTBEAT = 2

    /**
     * Header for a video access unit. [payloadSize] is the encrypted length the receiver reads off
     * the socket; [timestampNtp] is `(seconds << 32) | fraction`.
     */
    fun videoHeader(payloadSize: Int, timestampNtp: Long): ByteArray = header(payloadSize, TYPE_VIDEO) { buffer ->
        buffer.putLong(8, timestampNtp)
    }

    /**
     * Header for the codec config packet. Its timestamp must equal the following IDR's timestamp
     * or the receiver discards the SPS/PPS ([MirrorStream] enforces that pairing).
     */
    fun codecConfigHeader(
        payloadSize: Int,
        timestampNtp: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int = sourceWidth,
        displayHeight: Int = sourceHeight,
    ): ByteArray = header(payloadSize, TYPE_CODEC_CONFIG) { buffer ->
        buffer.putLong(8, timestampNtp)
        buffer.putFloat(16, sourceWidth.toFloat())
        buffer.putFloat(20, sourceHeight.toFloat())
        buffer.putFloat(40, sourceWidth.toFloat())
        buffer.putFloat(44, sourceHeight.toFloat())
        buffer.putFloat(48, displayWidth.toFloat())
        buffer.putFloat(52, displayHeight.toFloat())
        buffer.putFloat(56, displayWidth.toFloat())
        buffer.putFloat(60, displayHeight.toFloat())
    }

    /**
     * Modern (CoreUtils) codec-config frame (doubletake `sendCodecFrame`): unencrypted avcC,
     * payload option 0x16 selects H.264 format description; width/height floats describe the raster.
     */
    fun modernCodecConfigHeader(
        payloadSize: Int,
        timestampNtp: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        hevc: Boolean = false,
    ): ByteArray = header(payloadSize, TYPE_CODEC_CONFIG) { buffer ->
        buffer.put(6, if (hevc) 0x1e else 0x16)
        buffer.put(7, 0x01)
        buffer.putLong(8, timestampNtp)
        buffer.putFloat(16, sourceWidth.toFloat())
        buffer.putFloat(20, sourceHeight.toFloat())
        buffer.putFloat(40, sourceWidth.toFloat())
        buffer.putFloat(44, sourceHeight.toFloat())
        buffer.putFloat(56, sourceWidth.toFloat())
        buffer.putFloat(60, sourceHeight.toFloat())
    }

    /** Modern heartbeat: doubletake's data-channel keepalive shape. */
    fun modernHeartbeatHeader(): ByteArray = header(0, TYPE_HEARTBEAT) { buffer ->
        buffer.put(6, 0x1e)
    }

    /**
     * Header for one encrypted video access unit on the modern data channel (doubletake
     * `sendFrame`): `[5]` flags the IDR; `[40:48]` carries the receiver's PTP timeline.
     */
    fun modernVideoHeader(payloadSize: Int, timestampNtp: Long, keyframe: Boolean, timelineId: Long): ByteArray =
        header(payloadSize, TYPE_VIDEO) { buffer ->
            buffer.put(5, if (keyframe) 0x10 else 0x00)
            buffer.putLong(8, timestampNtp)
            buffer.putLong(40, timelineId)
        }

    private inline fun header(payloadSize: Int, type: Int, fill: (ByteBuffer) -> Unit): ByteArray {
        require(payloadSize >= 0) { "Negative payload size: $payloadSize" }
        val buffer = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0, payloadSize)
        buffer.putShort(4, type.toShort())
        buffer.putShort(6, 0) // payload option; zero in every capture seen so far
        fill(buffer)
        return buffer.array()
    }
}

/**
 * Produces the mirroring-header timestamp. The receiver treats the high 32 bits as seconds and
 * the low 32 as a binary fraction, then applies a constant offset from the first packet, so only
 * monotonicity matters — the epoch does not. The monotonic clock keeps the value small and avoids
 * underflow from a 1900-based epoch.
 */
class MirrorClock {

    // PTP anchor (doubletake mediaClock): maps the receiver's advertised
    // timeline onto our monotonic clock. Set from the control SETUP response.
    private val ptpLock = Any()
    private var ptpAnchorTimestamp: Long = 0
    private var ptpAnchorMonoNanos: Long = 0
    private var ptpTimelineId: Long = 0
    private var ptpActive = false
    private val ptpReady = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * Anchors the receiver's PTP timeline: [anchorTimestamp] (compact NTP at the moment the
     * request finished) observed locally at [anchorMonoNanos] (`System.nanoTime` scale).
     */
    fun configurePtpAnchor(anchorTimestamp: Long, timelineId: Long, anchorMonoNanos: Long) {
        synchronized(ptpLock) {
            ptpAnchorTimestamp = anchorTimestamp
            ptpTimelineId = timelineId
            ptpAnchorMonoNanos = anchorMonoNanos
            ptpActive = true
            ptpReady.complete(Unit)
        }
    }

    /** The receiver's advertised PTP timeline (ClockID), or 0 for the local clock. */
    fun ptpTimelineId(): Long = synchronized(ptpLock) { if (ptpActive) ptpTimelineId else 0 }

    /**
     * Re-anchors to a new ClockID (doubletake `updateTimingPeerInfo`), carrying over accumulated
     * receiver time so the clock never jumps.
     */
    internal fun reanchorTimeline(timelineId: Long, allowInitialAnchor: Boolean = false) {
        synchronized(ptpLock) {
            if (timelineId == 0L || timelineId == ptpTimelineId) return
            if (ptpActive) {
                ptpTimelineId = timelineId
            } else if (allowInitialAnchor) {
                // doubletake mediaClock.updateTimingPeerInfo: async updates
                // carry an ID and use local monotonic time for the initial anchor.
                val nowNanos = System.nanoTime()
                configurePtpAnchor(compact(nowNanos), timelineId, nowNanos)
            }
        }
    }

    internal suspend fun awaitPtpAnchor(timeoutMs: Long): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { ptpReady.await() } != null

    fun now(): Long = fromMonotonicNanos(System.nanoTime())

    /** doubletake ntpBootTimestamp, on the same monotonic axis as video PTS. */
    internal fun ntpNow(): Long = ntpAt(System.nanoTime())

    internal fun ntpAt(monotonicNanos: Long): Long = airPlayNtpTimestamp(monotonicNanos)

    internal fun ptpAt(monotonicNanos: Long): Pair<Long, Long> = synchronized(ptpLock) {
        fromMonotonicNanos(monotonicNanos) to ptpTimelineId
    }

    /** MediaCodec PTS is on the same monotonic clock as `System.nanoTime`, in microseconds. */
    fun fromPresentationTimeUs(presentationTimeUs: Long): Long = fromMonotonicNanos(presentationTimeUs * 1_000L)

    private fun compact(monoNanos: Long): Long {
        val seconds = java.lang.Math.floorDiv(monoNanos, NANOS_PER_SECOND)
        val nanos = monoNanos - seconds * NANOS_PER_SECOND
        val fraction = nanos * FRACTION_SCALE / NANOS_PER_SECOND
        return (seconds shl 32) or (fraction and 0xFFFFFFFFL)
    }

    private fun fromMonotonicNanos(monoNanos: Long): Long {
        // The anchor is already compact 32.32; only elapsed nanos get compacted. Re-compacting the
        // whole sum would multiply it by 2^32/1e9 (frames hours in the receiver's future).
        val (active, base, baseNanos) = synchronized(ptpLock) {
            Triple(ptpActive, ptpAnchorTimestamp, ptpAnchorMonoNanos)
        }
        return if (active) base + compactDelta(monoNanos - baseNanos) else compact(monoNanos)
    }

    /** Compact 32.32 representation of a (possibly negative) nanosecond span. */
    private fun compactDelta(nanos: Long): Long {
        val seconds = java.lang.Math.floorDiv(nanos, NANOS_PER_SECOND)
        val fracNanos = nanos - seconds * NANOS_PER_SECOND
        val fraction = fracNanos * FRACTION_SCALE / NANOS_PER_SECOND
        return (seconds shl 32) or (fraction and 0xFFFFFFFFL)
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val FRACTION_SCALE = 4_294_967_296L // 2^32
    }
}
