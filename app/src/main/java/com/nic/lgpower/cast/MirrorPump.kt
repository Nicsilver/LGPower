package com.nic.lgpower.cast

import android.util.Log
import com.henry.kite.airplay.session.MirrorStream
import com.henry.kite.airplay.session.NaluRepacker
import com.henry.kite.airplay.session.ReceiverVideoCapabilities
import com.henry.kite.airplay.session.VideoCanvas
import com.henry.kite.airplay.session.h264SpsFullRange
import com.henry.kite.airplay.session.patchH264AccessUnitFullRange
import com.henry.kite.airplay.session.patchHevcConfigFullRange
import com.henry.kite.capture.ScreenEncoder
import com.henry.kite.capture.VideoFormat
import com.henry.kite.capture.supportsHevcScreen
import kotlinx.coroutines.flow.buffer
import java.io.ByteArrayOutputStream

/**
 * Feeds encoded screen frames into the AirPlay video channel (Kite's flow: codec config primes
 * the decoder, access units carry PTS, adaptive send rate backs off when Wi-Fi lags).
 */
internal suspend fun pumpMirrorVideo(
    encoder: ScreenEncoder,
    stream: MirrorStream,
    format: VideoFormat,
) {
    val rate = VideoSendRate(format.bitRate, format.frameRate)
    var configured = false
    // MediaCodec may deliver HEVC VPS/SPS/PPS as one blob or separate codec-config buffers;
    // hvc1/hvcC needs all three together, so accumulate until complete.
    val hevcConfig = ByteArrayOutputStream()
    var pendingHevcConfig: ByteArray? = null
    encoder.frames().buffer(VIDEO_FRAME_BUFFER).collect { frame ->
        if (frame.isCodecConfig) {
            if (encoder.hevc) {
                hevcConfig.write(frame.data)
                val built = buildHevcConfig(hevcConfig.toByteArray())
                val config = built?.let { if (encoder.fullRangeActive) patchHevcConfigFullRange(it) else it }
                if (config != null) {
                    // Hold hvcC until the first picture so it carries that IDR's PTS (like doubletake).
                    pendingHevcConfig = config
                    hevcConfig.reset()
                    configured = false
                    Log.i(TAG, "HEVC config ready (${config.size}B); waiting for first picture")
                } else {
                    // No delta frames before the decoder has a valid hvcC description.
                    configured = false
                    Log.i(TAG, "Waiting for complete HEVC VPS/SPS/PPS (have ${hevcConfig.size()}B)")
                }
            } else {
                var sets = checkNotNull(NaluRepacker.parseParameterSets(frame.data)) { "Missing AVC SPS/PPS" }
                if (encoder.fullRangeActive) sets = sets.copy(sps = h264SpsFullRange(sets.sps))
                stream.sendCodecConfig(sets, frame.width, frame.height, frame.presentationTimeUs)
                configured = true
            }
        } else {
            if (encoder.hevc) {
                pendingHevcConfig?.let { config ->
                    stream.sendHevcConfig(config, frame.width, frame.height, frame.presentationTimeUs)
                    Log.i(
                        TAG,
                        "Sent HEVC config ${config.size}B for ${frame.width}x${frame.height} " +
                            "at first picture PTS=${frame.presentationTimeUs}",
                    )
                    pendingHevcConfig = null
                    configured = true
                }
            }
            if (!configured) return@collect
            val start = System.nanoTime()
            val payload = if (encoder.hevc) {
                stripHevcAccessUnit(frame.data) ?: return@collect
            } else if (encoder.fullRangeActive) {
                patchH264AccessUnitFullRange(frame.data)
            } else {
                frame.data
            }
            stream.sendVideoFrame(payload, frame.presentationTimeUs, frame.isKeyFrame)
            val frameAge = start - frame.presentationTimeUs * 1_000L
            val captureDelay = if (frameAge in 125_000_000L..2_000_000_000L) frameAge - 125_000_000L else 0L
            val delay = maxOf(System.nanoTime() - start, captureDelay)
            rate.afterWrite(delay)?.let { encoder.adapt(it, rate.framesPerSecond) }
        }
    }
}

internal class MirrorVideoCapture(val format: VideoFormat, val hevc: Boolean)

internal fun selectMirrorVideo(
    requested: VideoFormat,
    receiver: ReceiverVideoCapabilities,
    bitRateOverride: Int?,
): MirrorVideoCapture {
    fun fit(canvas: VideoCanvas?): VideoFormat {
        val size = canvas?.fit(requested.width, requested.height) ?: return requested
        return VideoFormat.forDisplay(
            size.width,
            size.height,
            frameRate = requested.frameRate,
            bitRate = bitRateOverride,
            maxLongEdge = VideoFormat.LONG_EDGE_UNLIMITED,
        )
    }
    val avc = fit(receiver.avc)
    val hevc = receiver.hevc?.let(::fit)
    val higherResolution = hevc?.let { it.width > avc.width || it.height > avc.height } ?: false
    return if (hevc != null && higherResolution && supportsHevcScreen(hevc)) {
        MirrorVideoCapture(hevc, hevc = true)
    } else {
        MirrorVideoCapture(avc, hevc = false)
    }
}

/** Android adaptation of doubletake's queue-delay based video rate recovery. */
internal class VideoSendRate(private val nominalRate: Int, frameRate: Int) {
    private val nominalFrameRate = frameRate
    private val minimumRate = (nominalRate / 2).coerceAtLeast(VideoFormat.BIT_RATE_MIN_BPS)
    private var rate = nominalRate
    private var slowFrames = 0
    private var healthyFrames = 0
    private val minimumFrameRate = minOf(nominalFrameRate, maxOf(15, nominalFrameRate / 2))
    var framesPerSecond: Int = nominalFrameRate
        private set

    fun afterWrite(elapsedNs: Long): Int? {
        val framePeriodNs = 1_000_000_000L / framesPerSecond
        val nextRate = if (elapsedNs > framePeriodNs) {
            healthyFrames = 0
            slowFrames++
            if (slowFrames >= SLOW_FRAMES) (rate * 4 / 5).coerceAtLeast(minimumRate) else rate
        } else {
            slowFrames = 0
            healthyFrames++
            if (healthyFrames >= HEALTHY_FRAMES) (rate + nominalRate / 10).coerceAtMost(nominalRate) else rate
        }
        val nextFrameRate = when {
            rate == minimumRate && slowFrames >= SLOW_FRAMES * 3 ->
                (framesPerSecond * 3 / 4).coerceAtLeast(minimumFrameRate)

            rate == nominalRate && healthyFrames >= HEALTHY_FRAMES ->
                // Recover in 10 fps steps so a brief Wi-Fi hiccup does not hold 30 fps for a minute.
                (framesPerSecond + maxOf(5, nominalFrameRate / 6)).coerceAtMost(nominalFrameRate)

            else -> framesPerSecond
        }
        if (nextRate == rate && nextFrameRate == framesPerSecond) return null
        slowFrames = 0
        healthyFrames = 0
        rate = nextRate
        framesPerSecond = nextFrameRate
        return nextRate
    }

    private companion object {
        const val SLOW_FRAMES = 4
        const val HEALTHY_FRAMES = 120
    }
}

private const val VIDEO_FRAME_BUFFER = 8
private const val TAG = "MirrorPump"

/**
 * Returns a VPS+SPS+PPS Annex-B blob once [data] has all three HEVC parameter-set types, or null
 * while a fragmented config arrives. Handles Annex-B and length-prefixed codec-config buffers.
 */
internal fun buildHevcConfig(data: ByteArray): ByteArray? {
    var units = NaluRepacker.splitAnnexB(data)
    if (units.isEmpty()) units = splitLengthPrefixed(data)
    fun find(type: Int): ByteArray? = units.firstOrNull {
        it.size >= 2 && ((it[0].toInt() ushr 1) and 0x3F) == type
    }
    val vps = find(32) ?: return null
    val sps = find(33) ?: return null
    val pps = find(34) ?: return null
    val out = ByteArrayOutputStream(vps.size + sps.size + pps.size + 12)
    for (unit in listOf(vps, sps, pps)) {
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(unit)
    }
    return out.toByteArray()
}

/**
 * Strips HEVC VPS/SPS/PPS and AUDs from an access unit (hvc1 carries them out-of-band); null if
 * no VCL unit remains.
 */
internal fun stripHevcAccessUnit(annexB: ByteArray): ByteArray? {
    val units = NaluRepacker.splitAnnexB(annexB)
    val out = ByteArrayOutputStream(annexB.size)
    var hasVcl = false
    for (unit in units) {
        if (unit.size < 2) continue
        val type = (unit[0].toInt() ushr 1) and 0x3F
        if (type == 32 || type == 33 || type == 34 || type == 35) continue
        if (type <= 31) hasVcl = true
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(unit)
    }
    return if (hasVcl) out.toByteArray() else null
}

private fun splitLengthPrefixed(data: ByteArray): List<ByteArray> {
    val units = ArrayList<ByteArray>()
    var i = 0
    while (i + 4 <= data.size) {
        val length = ((data[i].toInt() and 0xFF) shl 24) or
            ((data[i + 1].toInt() and 0xFF) shl 16) or
            ((data[i + 2].toInt() and 0xFF) shl 8) or
            (data[i + 3].toInt() and 0xFF)
        if (length <= 0 || i + 4 + length > data.size) return emptyList()
        units.add(data.copyOfRange(i + 4, i + 4 + length))
        i += 4 + length
    }
    return if (i == data.size) units else emptyList()
}
