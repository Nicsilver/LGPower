package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.crypto.OriginalChaCha20Poly1305
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * RTP sender for AAC-ELD (doubletake audio.go). Mirror streams use RFC 2198 when feature 61 is
 * present, otherwise they replay recent PT 0x60 datagrams byte for byte. The retransmit cache
 * holds PT 0x60 datagrams.
 *
 * Each packet appends an 8-byte nonce (little-endian packet counter) after the tag; AAD is the RTP
 * timestamp + SSRC (`header[4:12]`). The first packet advances the RECORD origin by one AAC-ELD
 * frame, later ones follow the capture clock. TimeAnnounce (PT 0xd7) maps RTP position onto the
 * receiver's PTP timeline; a history ring answers 0xd5 requests with 0xd6 responses.
 */
class ModernAudioStream internal constructor(
    private val remoteAddress: InetAddress,
    private val remoteDataPort: Int,
    private val remoteControlPort: Int,
    private val dataSocket: DatagramSocket,
    private val controlSocket: DatagramSocket,
    private val streamKey: ByteArray,
    private val clock: MirrorClock,
    /** PTP uses the 28-byte TimeAnnounce; NTP uses the legacy 20-byte form. */
    private val timingProtocol: String = "PTP",
    private val codec: MirrorAudioCodec = MirrorAudioCodec.AAC_ELD,
    private val useRed: Boolean = false,
    private val playout: MirrorPlayout = MirrorPlayout.NORMAL,
) {

    // Mirroring audio RTP uses SSRC=0 (doubletake); receivers do not correlate audio by SSRC.
    private val ssrc = 0
    private val rtpClock = MirrorAudioRtpClock(codec.samplesPerFrame, codec.samplesPerFrame)
    private val seq = AtomicLong(1L)
    private val nonceCounter = AtomicLong(0)

    @Volatile
    private var latencySamples = playout.audioSamples
    private var feedback: AudioLatencyFeedback? = null
    internal var trace: (String) -> Unit = { Log.i(TAG, it) }

    /** seq → history entry; feeds redundancy blocks and retransmits. */
    private val history = LinkedHashMap<Int, ByteArray>()
    private val historyLock = Any()

    /** The last [REDUNDANCY_DEPTH] sealed datagrams, replayed on every frame. */
    private val redundancyWindow = ArrayDeque<ByteArray>()
    private val redFrames = ArrayDeque<AudioRedFrame>()
    private val redundancyLock = Any()

    /** Guards the one-time initial TimeAnnounce at the first real frame. */
    private val syncClock = AudioSyncClock(codec.samplesPerFrame)

    private val framesSent = AtomicLong(0)
    private val bytesSent = AtomicLong(0)

    /** Bytes/frames actually sent, for the session statistics tick. */
    val statistics: Statistics
        get() = Statistics(bytesSent.get(), framesSent.get())

    data class Statistics(val bytes: Long, val frames: Long)
    private var lastReportAt = 0L
    private var lastReportFrames = 0L
    private var lastReportBytes = 0L

    // Send-cadence diagnostics: heavy video load can starve the audio sender.
    private var lastFrameSentAtNanos = 0L
    private var minSendGapNanos = Long.MAX_VALUE
    private var maxSendGapNanos = 0L
    private var sendGapSamples = 0
    private var minSourceAgeNanos = Long.MAX_VALUE
    private var maxSourceAgeNanos = 0L
    private var lateFrames = 0L
    private var lastLateLogAt = 0L

    fun start() {
        // No TimeAnnounce at SETUP time: that puts the playhead hundreds of ms ahead of the first
        // real frame and the receiver reads everything as stale. The first announce goes with the
        // first frame in [sendDataFrame]. Answer 0xd5 retransmit requests with 0xd6 from history.
        Thread {
            val buf = ByteArray(1024)
            while (!controlSocket.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                runCatching { controlSocket.receive(packet) }.onFailure { return@Thread }
                if (packet.address == remoteAddress) {
                    answerRetransmit(packet.data.copyOf(packet.length), packet.address, packet.port)
                }
            }
        }.apply {
            isDaemon = true
            name = "kite-audio-ctrl"
        }.start()

        // Refresh the RTP↔timeline mapping once per second (doubletake TimeAnnounce ticker);
        // the single first-frame announce only seeds it, and the receiver's playout would drift.
        Thread {
            while (!controlSocket.isClosed) {
                try {
                    Thread.sleep(SYNC_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                runCatching { refreshSync() }
            }
        }.apply {
            isDaemon = true
            name = "kite-audio-sync"
        }.start()
    }

    private fun refreshSync() {
        syncClock.at(System.nanoTime())?.let { sendSyncPacket(it, isFirst = false) }
    }

    /**
     * PTP TimeAnnounce (doubletake `sendSyncPacketAt`): maps the audio playhead RTP position onto
     * the receiver's PTP timeline. Bytes 8–16 carry PTP nanoseconds, not the usual 32.32 compact form.
     */
    private fun sendSyncPacket(anchor: AudioSyncClock.Anchor, isFirst: Boolean) {
        if (timingProtocol == "NTP") sendNtpSyncPacket(isFirst, anchor) else sendPtpSyncPacket(anchor, isFirst)
    }

    private fun sendPtpSyncPacket(anchor: AudioSyncClock.Anchor, isFirst: Boolean) {
        val (networkTime, timelineId) = clock.ptpAt(anchor.capturedAtNanos)
        if (timelineId == 0L) return
        val packet = ByteArray(28)
        packet[0] = if (isFirst) 0x90.toByte() else 0x80.toByte() // V=2, X=1 on the first
        packet[1] = 0xd7.toByte() // TimeAnnounce, PTP flavour
        packet[2] = 0x00
        packet[3] = 0x04 // seq field is constant 4 in working captures
        val playheadRtp = anchor.rtp - latencySamples
        for (i in 0 until 4) packet[4 + i] = (playheadRtp shr (24 - 8 * i)).toByte()
        val seconds = networkTime ushr 32
        val fraction = networkTime and 0xFFFFFFFFL
        val ptpNanos = seconds * 1_000_000_000L + (fraction * 1_000_000_000L shr 32)
        for (i in 0 until 8) packet[8 + i] = (ptpNanos ushr (56 - 8 * i)).toByte()
        for (i in 0 until 4) packet[16 + i] = (playheadRtp shr (24 - 8 * i)).toByte()
        for (i in 0 until 8) packet[20 + i] = (timelineId ushr (56 - 8 * i)).toByte()
        controlSocket.send(DatagramPacket(packet, packet.size, remoteAddress, remoteControlPort))
    }

    internal fun startFeedback(setup: MirrorAudioSetup, sharedSecret: ByteArray) {
        val seed = setup.feedbackSeed ?: return
        val port = setup.response.mediaDataControlPort() ?: return
        feedback = AudioLatencyFeedback(
            InetSocketAddress(remoteAddress, port),
            sharedSecret,
            seed,
            playout,
            ::changeMirrorLatency,
        )
            .also { it.start() }
    }

    private fun changeMirrorLatency(samples: Int) {
        if (samples == latencySamples) return
        latencySamples = samples
        runCatching { refreshSync() }.onFailure { Log.d(TAG, "Audio clock update failed", it) }
    }

    /**
     * NTP TimeAnnounce (doubletake `sendSyncPacketAt` with NTP): the 20-byte 0xd4 packet carries
     * playhead RTP position, current NTP timestamp and next RTP position; used by media-first TV
     * receivers (Samsung/LG) instead of PTP nanoseconds.
     */
    private fun sendNtpSyncPacket(isFirst: Boolean, anchor: AudioSyncClock.Anchor) {
        val packet = ByteArray(20)
        packet[0] = if (isFirst) 0x90.toByte() else 0x80.toByte()
        packet[1] = 0xd4.toByte()
        packet[2] = 0x00
        packet[3] = 0x04
        val playheadRtp = anchor.rtp - latencySamples
        putInt(packet, 4, playheadRtp)
        val ntp = clock.ntpAt(anchor.capturedAtNanos)
        for (i in 0 until 8) packet[8 + i] = (ntp ushr (56 - 8 * i)).toByte()
        putInt(packet, 16, anchor.rtp)
        controlSocket.send(DatagramPacket(packet, packet.size, remoteAddress, remoteControlPort))
    }

    private fun putInt(target: ByteArray, offset: Int, value: Int) {
        for (i in 0 until 4) target[offset + i] = (value ushr (24 - 8 * i)).toByte()
    }

    fun sendDataFrame(frame: ByteArray, capturedAtNanos: Long, sourcePosition: Long?) {
        val rtp = rtpClock.next(sourcePosition)
        val seqNum = seq.getAndIncrement().toInt()
        val first = syncClock.latest == null
        val nowNanos = System.nanoTime()
        // Map RTP to monotonic time when the frame goes out. Do NOT anchor to
        // AudioRecord.getTimestamp(): it can lag/jitter by tens to hundreds of ms and the receiver
        // turns each announced jump into a skip/underrun. Capture time is only for late-frame logs.
        val anchorTime = nowNanos
        val primary = sealAudio(rtpHeader(rtp, seqNum, 0x60), frame)
        synchronized(historyLock) {
            history[seqNum and 0xFFFF] = primary
            if (history.size > RETRANSMIT_HISTORY) history.remove(history.keys.first())
        }

        // First real frame: anchor RTP↔timeline now, ~one latency window ahead of arrival.
        if (syncClock.update(rtp, anchorTime)) {
            if (syncClock.resetCount > 0 && framesSent.get() > 0) {
                trace(
                    "audio clock re-anchored seq=$seqNum rtp=$rtp " +
                        "resets=${syncClock.resetCount} phaseMs=${syncClock.lastPhaseNanos / 1_000_000}",
                )
            }
            syncClock.latest?.let { sendSyncPacket(it, isFirst = first) }
        }

        restoreLatencyIfLate(capturedAtNanos)
        val sentBytes = if (useRed) sendRed(AudioRedFrame(frame, rtp), seqNum, primary) else sendPrimary(primary)
        noteSendTiming(capturedAtNanos)
        reportSentFrame(seqNum, rtp, frame.size, sentBytes)
    }

    private fun noteSendTiming(capturedAtNanos: Long) {
        val now = System.nanoTime()
        val previous = lastFrameSentAtNanos
        if (previous != 0L) {
            val gap = (now - previous).coerceAtLeast(0L)
            if (gap < minSendGapNanos) minSendGapNanos = gap
            if (gap > maxSendGapNanos) maxSendGapNanos = gap
            sendGapSamples++
        }
        lastFrameSentAtNanos = now
        if (capturedAtNanos > 0L) {
            val sourceAge = (now - capturedAtNanos).coerceAtLeast(0L)
            if (sourceAge < minSourceAgeNanos) minSourceAgeNanos = sourceAge
            if (sourceAge > maxSourceAgeNanos) maxSourceAgeNanos = sourceAge
        }
        val playoutNanos = latencySamples.toLong() * NANOS_PER_SECOND / SAMPLE_RATE
        if (capturedAtNanos > 0L && now - capturedAtNanos > playoutNanos + LATE_MARGIN_NS) {
            lateFrames++
            if (now - lastLateLogAt > 1_000_000_000L) {
                lastLateLogAt = now
                trace(
                    "audio sender late: frames=$lateFrames sourceAgeMs=" +
                        "${(now - capturedAtNanos) / 1_000_000} playoutMs=${playoutNanos / 1_000_000}",
                )
            }
        }
    }

    private fun sealAudio(header: ByteArray, payload: ByteArray, clearPrefix: ByteArray = ByteArray(0)): ByteArray {
        val nonce = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(nonceCounter.getAndIncrement()).array()
        val sealed = OriginalChaCha20Poly1305(streamKey, nonce).seal(header.copyOfRange(4, 12), payload)
        return header + clearPrefix + sealed + nonce
    }

    private fun sendRed(frame: AudioRedFrame, sequence: Int, primary: ByteArray): Int {
        val red = composeAudioRed(frame, redFrames.toList())
        val packet = red?.let { sealAudio(rtpHeader(frame.rtp, sequence, 0x61), it.frames, it.headers) } ?: primary
        redFrames.addLast(frame)
        if (redFrames.size > 2) redFrames.removeFirst()
        send(packet, remoteDataPort)
        return packet.size
    }

    private fun restoreLatencyIfLate(capturedAtNanos: Long) {
        if (latencySamples >= playout.audioSamples) return
        val playoutDelayNanos = latencySamples * 1_000_000_000L / 44_100
        if (System.nanoTime() - capturedAtNanos >= playoutDelayNanos) feedback?.onSenderDeadlineMiss()
    }

    private fun reportSentFrame(seqNum: Int, rtp: Int, frameSize: Int, sentBytes: Int) {
        if (seqNum % 100 == 1) {
            trace("audio frame seq=$seqNum bytes=$frameSize rtp=$rtp")
        }
        // Periodic sender report: proves frames keep moving and shows send rate vs playout lead.
        val now = System.nanoTime() / 1_000_000L
        val totalFrames = framesSent.incrementAndGet()
        val totalBytes = bytesSent.addAndGet(sentBytes.toLong())
        if (now - lastReportAt >= REPORT_INTERVAL_MS) {
            val elapsed = (now - lastReportAt) / 1000.0
            if (lastReportAt != 0L) {
                val deltaFrames = (totalFrames - lastReportFrames).coerceAtLeast(1L)
                val deltaBytes = (totalBytes - lastReportBytes).coerceAtLeast(1L)
                val minGapMs = if (sendGapSamples > 0) minSendGapNanos / 1_000_000.0 else 0.0
                val maxGapMs = maxSendGapNanos / 1_000_000.0
                val minAgeMs = if (minSourceAgeNanos == Long.MAX_VALUE) 0.0 else minSourceAgeNanos / 1_000_000.0
                val maxAgeMs = maxSourceAgeNanos / 1_000_000.0
                trace(
                    (
                        "[AUDIO-TX] frames=$totalFrames seq=$seqNum rtp=$rtp " +
                            "rate=%.1f frames/s, %.0f kB/s payload=%dB gap=%.1f..%.1fms srcAge=%.0f..%.0fms " +
                            "late=$lateFrames syncResets=${syncClock.resetCount} phase=%.1fms"
                        ).format(
                            deltaFrames / elapsed,
                            deltaBytes / elapsed / 1024.0,
                            frameSize,
                            minGapMs,
                            maxGapMs,
                            minAgeMs,
                            maxAgeMs,
                            syncClock.lastPhaseNanos / 1_000_000.0,
                        ),
                )
            }
            lastReportAt = now
            lastReportFrames = totalFrames
            lastReportBytes = totalBytes
            minSendGapNanos = Long.MAX_VALUE
            maxSendGapNanos = 0L
            sendGapSamples = 0
            minSourceAgeNanos = Long.MAX_VALUE
            maxSourceAgeNanos = 0L
        }
    }

    private fun sendPrimary(primary: ByteArray): Int {
        synchronized(redundancyLock) {
            redundancyWindow.addLast(primary)
            if (redundancyWindow.size > REDUNDANCY_DEPTH) redundancyWindow.removeFirst()
            redundancyWindow.forEach { send(it, remoteDataPort) }
            return redundancyWindow.sumOf { it.size }
        }
    }

    /** Answers a 0xd5 retransmit request with 0xd6-wrapped original datagrams. */
    fun answerRetransmit(request: ByteArray, from: InetAddress, port: Int) {
        if (request.size < 8 || (request[1].toInt() and 0xFF) != 0xD5) return
        val requestSeq = ((request[2].toInt() and 0xFF) shl 8) or (request[3].toInt() and 0xFF)
        val first = ((request[4].toInt() and 0xFF) shl 8) or (request[5].toInt() and 0xFF)
        val count = ((request[6].toInt() and 0xFF) shl 8) or (request[7].toInt() and 0xFF)
        for (offset in 0 until count) {
            val seqNum = (first + offset) and 0xFFFF
            val original = synchronized(historyLock) { history[seqNum] }
            val response = if (original != null) {
                // 0xd6 wrapper + the exact original datagram.
                byteArrayOf(0x80.toByte(), 0xD6.toByte()) +
                    ((requestSeq shr 8) and 0xFF).toByte() + (requestSeq and 0xFF).toByte() + original
            } else {
                // History expired: the 8-byte "futile" reply tells the receiver retrying is
                // pointless; abandon the batch since later sequences cannot be served either.
                val futile = ByteArray(8)
                futile[0] = 0x80.toByte()
                futile[1] = 0xD6.toByte()
                futile[2] = ((requestSeq shr 8) and 0xFF).toByte()
                futile[3] = (requestSeq and 0xFF).toByte()
                futile[4] = ((seqNum shr 8) and 0xFF).toByte()
                futile[5] = (seqNum and 0xFF).toByte()
                // Listener exits when socket closes; a request racing the close must not throw.
                runCatching {
                    controlSocket.send(DatagramPacket(futile, futile.size, from, port))
                }
                return
            }
            runCatching {
                controlSocket.send(DatagramPacket(response, response.size, from, port))
            }
        }
    }

    private fun rtpHeader(rtp: Int, seqNum: Int, payloadType: Byte): ByteArray {
        val header = ByteArray(12)
        header[0] = 0x80.toByte()
        header[1] = payloadType
        header[2] = ((seqNum shr 8) and 0xFF).toByte()
        header[3] = (seqNum and 0xFF).toByte()
        header[4] = (rtp shr 24).toByte()
        header[5] = (rtp shr 16).toByte()
        header[6] = (rtp shr 8).toByte()
        header[7] = rtp.toByte()
        header[8] = (ssrc shr 24).toByte()
        header[9] = (ssrc shr 16).toByte()
        header[10] = (ssrc shr 8).toByte()
        header[11] = ssrc.toByte()
        return header
    }

    private fun send(packet: ByteArray, remotePort: Int) {
        dataSocket.send(DatagramPacket(packet, packet.size, remoteAddress, remotePort))
    }

    /** Closes both UDP sockets; the control listener thread exits on receive error. */
    fun close() {
        runCatching { feedback?.close() }
        runCatching { dataSocket.close() }
        runCatching { controlSocket.close() }
    }

    companion object {
        private const val TAG = "ModernAudioStream"
        private const val RETRANSMIT_HISTORY = 512
        private const val REPORT_INTERVAL_MS = 5_000L

        /** TimeAnnounce refresh cadence (doubletake refreshes once a second). */
        private const val SYNC_INTERVAL_MS = 1_000L

        /** Frames per redundancy group (doubletake audioRedundancyCount + 1). */
        private const val REDUNDANCY_DEPTH = 3

        /** AAC-ELD frame length; the RTP timestamp step. */
        const val SAMPLES_PER_FRAME = 480L

        private const val SAMPLE_RATE = 44_100L
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** A frame this far beyond the announced playout lead is reported as late. */
        private const val LATE_MARGIN_NS = 20_000_000L
    }
}

/** doubletake StreamAudio and audioRTPClock, starting one frame past RECORD's zero RTP time. */
internal class MirrorAudioRtpClock(
    initialRtp: Int = ModernAudioStream.SAMPLES_PER_FRAME.toInt(),
    private val samplesPerFrame: Int = ModernAudioStream.SAMPLES_PER_FRAME.toInt(),
) {
    private var nextRtp = initialRtp
    private var lastSourcePosition: Long? = null

    fun next(sourcePosition: Long?): Int {
        val previous = lastSourcePosition
        val frameSize = samplesPerFrame.toLong()
        val gap = if (sourcePosition != null && previous != null) {
            (sourcePosition - previous - frameSize).coerceAtLeast(0L).toInt()
        } else {
            0
        }
        val rtp = nextRtp + gap
        nextRtp = rtp + frameSize.toInt()
        lastSourcePosition = sourcePosition
        return rtp
    }
}
