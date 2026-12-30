package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.crypto.HkdfSha512
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.pairing.SessionKeys
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asDouble
import com.henry.kite.airplay.rtsp.EncryptedStream
import com.henry.kite.airplay.rtsp.FrameReassemblingStream
import com.henry.kite.airplay.rtsp.readExactly
import java.io.Closeable
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlin.concurrent.thread

/** doubletake compatibilityForReceiver: require streamConnections, feature 60 and source 450.1.0. */
internal fun AirPlayReceiver.audioFeedbackSeed(): Long? =
    if (features.supportsAudioStreamConnections && features.supportsAudioMediaDataControl &&
        sourceVersionAtLeast(sourceVersion, 450, 1, 0)
    ) {
        SecureRandom().nextLong()
    } else {
        null
    }

/** doubletake serveMediaDataControl, on a dedicated encrypted DataStream. */
internal class AudioLatencyFeedback(
    private val destination: InetSocketAddress,
    private val sharedSecret: ByteArray,
    private val seed: Long,
    private val playout: MirrorPlayout,
    private val changeLatency: (Int) -> Unit,
) : Closeable {
    private val socket = Socket()
    private val latency = MirrorAudioLatency(playout)
    private val updateLock = Any()

    fun start() {
        thread(isDaemon = true, name = "kite-audio-feedback") {
            try {
                socket.connect(destination, 3_000)
                serve()
            } catch (_: EOFException) {
                // The receiver closed its feedback stream.
            } catch (e: Exception) {
                if (!socket.isClosed) Log.d(TAG, "Audio feedback ended", e)
            } finally {
                close()
                synchronized(updateLock) { changeLatency(playout.audioSamples) }
            }
        }
    }

    private fun serve() {
        val salt = "DataStream-Salt${seed.toULong()}"
        val keys = SessionKeys(
            sharedSecret,
            writeKey = HkdfSha512.derive(sharedSecret, salt, "DataStream-Output-Encryption-Key"),
            readKey = HkdfSha512.derive(sharedSecret, salt, "DataStream-Input-Encryption-Key"),
        )
        val channel = EncryptedStream(socket.getInputStream(), socket.getOutputStream(), keys, maxFrame = 0xffff)
        val input = FrameReassemblingStream(channel)
        while (!socket.isClosed) {
            val header = input.readExactly(HEADER_SIZE)
            val size = ByteBuffer.wrap(header).getInt(0)
            require(size in HEADER_SIZE..MAX_MESSAGE_SIZE) { "Invalid MediaDataControl message length" }
            val body = input.readExactly(size - HEADER_SIZE)
            val status = if (header.matchesTag(16, "raup")) readReport(body) else 0
            if (header.matchesTag(4, "sync")) channel.write(reply(header, status))
        }
    }

    private fun readReport(body: ByteArray): Int = runCatching {
        val dict = checkNotNull(BinaryPlistReader.read(body).asDict())
        parseAudioPerformanceReport(dict)?.let { report ->
            synchronized(updateLock) { latency.apply(report)?.let(changeLatency) }
        }
        0
    }.getOrElse {
        Log.d(TAG, "Ignoring invalid audio performance report", it)
        1
    }

    override fun close() = socket.close()

    fun onSenderDeadlineMiss() = synchronized(updateLock) {
        latency.reset()?.let(changeLatency)
    }

    private fun ByteArray.matchesTag(offset: Int, tag: String): Boolean =
        tag.indices.all { this[offset + it] == tag[it].code.toByte() }

    private fun reply(header: ByteArray, status: Int): ByteArray = ByteBuffer.wrap(header)
        .putInt(0, HEADER_SIZE)
        .putInt(4, REPLY_TAG)
        .putInt(28, status)
        .array()

    private companion object {
        const val TAG = "AudioLatencyFeedback"
        const val HEADER_SIZE = 32
        const val MAX_MESSAGE_SIZE = 1_048_576
        const val REPLY_TAG = 0x72706c79 // "rply"
    }
}

internal data class AudioPerformanceReport(
    val durationSeconds: Long,
    val deadlineMs: Long,
    val weightedGlitches: Double,
)

/** doubletake parseAudioPerformanceReport accepts only live-adaptive feedback. */
internal fun parseAudioPerformanceReport(report: PlistValue.Dict): AudioPerformanceReport? {
    require(report["ProtocolVersion"].asDouble() == 1.0)
    val duration = report.requiredInt("SessionDurationSec", 0L..0xffffffffL)
    val histogram = report["LiveAdaptiveGlitchHistogram"].asDict()
    if (duration < 5 || (histogram == null && report["NonStartupGlitchHistogram"] != null)) return null
    val deadline = report.requiredInt("RenderDeadlineMinMs", Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
    return AudioPerformanceReport(duration, deadline, weightedGlitches(checkNotNull(histogram)))
}

private fun weightedGlitches(histogram: PlistValue.Dict): Double {
    val count = histogram.requiredInt("BucketCount", 1L..100L).toInt()
    val samples = checkNotNull(histogram["Samples"].asArray())
    require(samples.size == count)
    val ranges = histogram["BucketRanges"]?.let {
        checkNotNull(it.asArray()).also { list -> require(list.size == count) }
    }
    val minimum = histogram.requiredNumber("MinValue")
    val maximum = maxOf(histogram.requiredNumber("MaxValue"), histogram.requiredNumber("RealMaxValue"))
    val width = histogram.requiredNumber("BucketWidth")
    var lower = minOf(minimum, histogram.requiredNumber("RealMinValue"))
    var weighted = 0.0
    for ((index, sample) in samples.withIndex()) {
        val n = sample.integralIn(0L..0xffffffffL)
        val upper = when {
            index + 1 == count -> maximum
            ranges != null -> ranges[index + 1].finiteNumber()
            else -> minimum + (index + 1) * width
        }
        weighted += n * bucketWeight(lower, upper)
        lower = upper
    }
    return weighted
}

private fun bucketWeight(lower: Double, upper: Double): Double = when {
    lower >= Int.MIN_VALUE.toDouble() && upper <= 10 -> 0.05
    lower >= 10 && upper <= 25 -> 0.2
    lower >= 25 && upper <= Int.MAX_VALUE.toDouble() -> 1.0
    else -> 0.0
}

private fun PlistValue.Dict.requiredNumber(name: String): Double = get(name).finiteNumber()
private fun PlistValue.Dict.requiredInt(name: String, range: LongRange): Long = get(name).integralIn(range)
private fun PlistValue?.finiteNumber(): Double = checkNotNull(asDouble()?.takeIf(Double::isFinite))
private fun PlistValue?.integralIn(range: LongRange): Long {
    val number = finiteNumber()
    val value = number.toLong()
    require(value in range && value.toDouble() == number)
    return value
}

/** doubletake applyPerformanceReport with the normal 85 ms mirror profile. */
internal class MirrorAudioLatency(private val playout: MirrorPlayout = MirrorPlayout.NORMAL) {
    private val reports = ArrayDeque<AudioPerformanceReport>()
    private var tier = 0

    fun apply(report: AudioPerformanceReport): Int? {
        reports.addFirst(report)
        val duration = retainRecentReports()
        val glitches = reports.sumOf { it.weightedGlitches } * minOf(1.0, 60.0 / duration)
        val goodDeadlines = reports.filter { it.deadlineMs >= 0L }.map { it.deadlineMs }
        val deadline = if (goodDeadlines.isEmpty()) 0L else goodDeadlines.sum() / goodDeadlines.size
        val next = when {
            tier > 0 && glitches > 1.0 -> 0

            tier > 0 && glitches > 0.2 -> tier - 1

            glitches == 0.0 && duration >= 60 && tier < REDUCTION_MS.lastIndex &&
                REDUCTION_MS[tier + 1] - REDUCTION_MS[tier] < deadline -> tier + 1

            else -> tier
        }
        if (next == tier) return null
        tier = next
        reports.clear()
        return (playout.audioMs - REDUCTION_MS[tier]) * 44_100 / 1_000
    }

    fun reset(): Int? {
        if (tier == 0) return null
        tier = 0
        reports.clear()
        return playout.audioSamples
    }

    private fun retainRecentReports(): Long {
        var duration = 0L
        var retain = 0
        for (entry in reports) {
            duration += entry.durationSeconds
            retain++
            if (duration >= 60) break
        }
        while (reports.size > retain) reports.removeLast()
        return duration
    }

    private companion object {
        val REDUCTION_MS = intArrayOf(0, 4, 10, 14, 20)
    }
}
