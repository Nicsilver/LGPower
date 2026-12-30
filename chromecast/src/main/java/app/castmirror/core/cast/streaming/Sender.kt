package app.castmirror.core.cast.streaming

import app.castmirror.core.StreamingConstants
import app.castmirror.core.cast.streaming.crypto.FrameCrypto
import app.castmirror.core.cast.streaming.rtcp.CompoundRtcpParser
import app.castmirror.core.cast.streaming.rtcp.NtpTime
import app.castmirror.core.cast.streaming.rtcp.RtcpFeedback
import app.castmirror.core.cast.streaming.rtcp.RtcpParseResult
import app.castmirror.core.cast.streaming.rtcp.SenderReportBuilder
import app.castmirror.core.cast.streaming.rtp.RtpDefines
import app.castmirror.core.cast.streaming.rtp.RtpPacketizer

/** Why [Sender.enqueue] refused a frame. */
enum class EnqueueResult {
    /** Accepted; packets are queued for transmission. */
    OK,

    /** `frameId - checkpointFrameId` would exceed [StreamingConstants.MAX_UNACKED_FRAMES]. */
    REACHED_ID_SPAN_LIMIT,

    /** More media in flight than the current RTT/playout-delay budget allows. */
    MAX_DURATION_IN_FLIGHT,

    /** The encrypted frame needs more than 65535 packets. */
    PAYLOAD_TOO_LARGE,
}

/** Cumulative counters for one stream. */
data class SenderStats(
    /** RTP packets handed to the transport, including retransmissions. */
    val packetsSent: Long,
    /** Approximate payload octets sent, excluding RTP headers. */
    val octetsSent: Long,
    /** Frames accepted by [Sender.enqueue]. */
    val framesEnqueued: Long,
    /** Frames refused because of the id-span or in-flight-duration limits. */
    val framesDropped: Long,
    /** Packets re-flagged for send because of a NACK. */
    val packetsRetransmitted: Long,
    /** Kickstart packets sent. */
    val kickstartsSent: Long,
    /** Current smoothed round-trip time estimate in milliseconds; 0 means "not yet measured". */
    val roundTripTimeMs: Long,
    /** Highest frame id the receiver has confirmed receiving in full. */
    val checkpointFrameId: Int,
    /** Highest frame id handed to [Sender.enqueue]. */
    val lastEnqueuedFrameId: Int,
    /**
     * Receiver's latest RTCP "fraction lost" numerator (over 256), 0 if no Receiver Report has
     * arrived. This is the real congestion signal; [framesDropped] is only sender-side pacing.
     */
    val fractionLostNumerator: Int,
    /**
     * Receiver's current playout delay from the latest Cast feedback, in ms (0 before any).
     * This is what the receiver actually buffers; it can differ from [targetPlayoutDelayMs].
     */
    val receiverPlayoutDelayMs: Int = 0,
    /** Frames retained awaiting acknowledgement. */
    val framesInFlight: Int = 0,
    /** Monotonic ms of the first accepted enqueue, or [Sender.NEVER] before any frame was enqueued. */
    val firstEnqueueTimeMs: Long = Sender.NEVER,
    /** Monotonic ms of the first RTP packet on the wire, or [Sender.NEVER] before any packet was sent. */
    val firstRtpSendTimeMs: Long = Sender.NEVER,
    /**
     * Capture→enqueue time of the last accepted frame in ms, or `-1`. For video this is the
     * capture→encoder→enqueue pipeline latency; for audio the PCM read chunk plus AAC encoding.
     */
    val lastCaptureToEnqueueMs: Long = -1L,
    /**
     * Enqueue→first RTP packet on the wire for the last transmitted frame, in ms, or `-1`.
     * Sender queueing/pacer delay (the router bursts every 10 ms), not network time.
     */
    val lastEnqueueToRtpMs: Long = -1L,
)

/** Optional observer for interesting sender-side events. */
interface SenderObserver {
    /** The receiver asked for a key frame (PLI), and the request was accepted. */
    fun onPictureLost() {}

    /** [count] packets were flagged for retransmission. */
    fun onPacketsRetransmitted(count: Int) {}

    /** [frameId] is fully received (or given up on) and its buffer has been released. */
    fun onFrameCanceled(frameId: Int) {}
}

/**
 * The per-stream Cast Streaming sender: encryption, packetization, retransmission and RTCP.
 *
 * Ported from `openscreen:cast/streaming/impl/sender_impl.cc`. One instance per SSRC; audio and
 * video are independent, with their own frame-id, sequence-number and key spaces.
 *
 * This class holds **no threads**. [SenderPacketRouter] drives it: it asks for the next RTP or
 * RTCP packet to send and feeds it inbound RTCP. Public methods are synchronized on the instance.
 *
 * Reliability: the receiver reports a non-decreasing **checkpoint** frame id, optional
 * out-of-order frame ACKs and per-packet **NACKs**. Retransmits are filtered by an RTT staleness
 * test, otherwise a NACK for an in-flight packet would cause redundant retransmits, congestion and
 * more NACKs. When the newest frames are lost entirely the receiver cannot NACK what it does not
 * know exists, so the sender **kickstarts** by resending the last packet of the last-enqueued frame
 * (every packet advertises the frame's total packet count).
 *
 * @param rtpTimebase 90000 for video, the sample rate for audio.
 * @param targetPlayoutDelayMs the offered `targetDelay`.
 * @param isAudio audio stream; audio is paced ahead of video.
 * @param wallClock wall-clock source, read **once** to fix the NTP origin; all later NTP
 *   timestamps advance from it via [clock], like `NtpTimeConverter`.
 */
class Sender(
    val senderSsrc: Long,
    val receiverSsrc: Long,
    val rtpPayloadType: Int,
    val rtpTimebase: Int,
    aesKey: ByteArray,
    aesIvMask: ByteArray,
    val targetPlayoutDelayMs: Int = StreamingConstants.DEFAULT_TARGET_DELAY_MS,
    maxPacketSize: Int = StreamingConstants.MAX_RTP_PACKET_SIZE_IPV4,
    val isAudio: Boolean = false,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = System::currentTimeMillis,
    initialSequenceNumber: Int = RtpPacketizer.randomSequenceNumberStart(),
) {
    init {
        require(senderSsrc != receiverSsrc) { "sender and receiver SSRCs must differ" }
    }

    private val crypto = FrameCrypto(aesKey, aesIvMask)
    private val packetizer = RtpPacketizer(rtpPayloadType, senderSsrc, maxPacketSize, initialSequenceNumber)
    private val reportBuilder = SenderReportBuilder(senderSsrc)
    private val rtcpParser = CompoundRtcpParser(senderSsrc, receiverSsrc)

    /** In-flight frames, keyed by full 32-bit frame id. */
    private val slots = LinkedHashMap<Int, FrameSlot>()

    // All frame-id trackers start at "leader" (-1), as sender_impl.h does, so nextFrameId()
    // returns 0 for the first frame — the id openscreen's receiver waits for before playing.
    private var checkpointFrameId = FrameIds.LEADER
    private var lastEnqueuedFrameId = FrameIds.LEADER
    private var lastEnqueuedKeyFrameId = FrameIds.LEADER
    private var lastEnqueuedKeyFrameTimeMs = NEVER
    private var pictureLostAtFrameId = FrameIds.LEADER
    private var latestExpectedFrameId = FrameIds.LEADER

    private var roundTripTimeMs = 0L
    private var rtcpArrivalTimeMs = NEVER
    private var latestFractionLostNumerator = 0
    private var receiverPlayoutDelayMs = 0

    /** Anchor for the sender report's `(NTP, RTP)` lip-sync pair. */
    private var anchorRtpTimestamp = 0L
    private var anchorTimeMs = NEVER

    private var packetsSent = 0L
    private var octetsSent = 0L
    private var framesEnqueued = 0L
    private var framesDropped = 0L
    private var packetsRetransmitted = 0L
    private var kickstartsSent = 0L
    private var firstEnqueueTimeMs = NEVER
    private var firstRtpSendTimeMs = NEVER
    private var lastCaptureToEnqueueMs = -1L
    private var lastEnqueueToRtpMs = -1L

    private var nextRtcpSendTimeMs = 0L
    private var rtcpSendRequested = false

    /**
     * Fixed `(monotonic, wall)` origin for all NTP timestamps, as openscreen's `NtpTimeConverter`
     * does. Reading the wall clock afresh per report would let an Android NTP resync step the
     * reported timeline sideways; this also derives NTP and RTP from the same instant.
     */
    private val ntpOriginWallMs: Long = wallClock()
    private val ntpOriginMonotonicMs: Long = clock()

    /** The NTP timestamp for a monotonic instant, on this session's fixed origin. */
    private fun ntpAt(nowMs: Long): Long =
        NtpTime.fromUnixMillis(ntpOriginWallMs + (nowMs - ntpOriginMonotonicMs))

    /** Sent-report ids mapped to the NTP timestamps they were sent with, for RTT measurement. */
    private val recentReports = LinkedHashMap<Long, Long>()

    /** Optional event observer. */
    var observer: SenderObserver? = null

    /** True while the receiver is asking for a key frame that has not been enqueued yet. */
    @Synchronized
    fun needsKeyFrame(): Boolean = lastEnqueuedKeyFrameId <= pictureLostAtFrameId

    /** Frame id the next [enqueue] call must use (0 for the first frame, like `GetNextFrameId()`). */
    @Synchronized
    fun nextFrameId(): Int = lastEnqueuedFrameId + 1

    /** The current smoothed RTT estimate in milliseconds; 0 means "not yet measured". */
    @Synchronized
    fun roundTripTimeMs(): Long = roundTripTimeMs

    /** A snapshot of the counters. */
    @Synchronized
    fun stats(): SenderStats = SenderStats(
        packetsSent = packetsSent,
        octetsSent = octetsSent,
        framesEnqueued = framesEnqueued,
        framesDropped = framesDropped,
        packetsRetransmitted = packetsRetransmitted,
        kickstartsSent = kickstartsSent,
        roundTripTimeMs = roundTripTimeMs,
        checkpointFrameId = checkpointFrameId,
        lastEnqueuedFrameId = lastEnqueuedFrameId,
        fractionLostNumerator = latestFractionLostNumerator,
        receiverPlayoutDelayMs = receiverPlayoutDelayMs,
        framesInFlight = slots.size,
        firstEnqueueTimeMs = firstEnqueueTimeMs,
        firstRtpSendTimeMs = firstRtpSendTimeMs,
        lastCaptureToEnqueueMs = lastCaptureToEnqueueMs,
        lastEnqueueToRtpMs = lastEnqueueToRtpMs,
    )

    /**
     * Whether [enqueue] would accept a frame whose RTP timestamp is [rtpTimestamp], **without**
     * mutating anything or counting a drop.
     *
     * Backpressure predicate for video: an encoded frame must never be shed (dropping frame N
     * leaves frame N+1 referencing unseen content, datamoshing until the next key frame), so the
     * pump stops draining the encoder instead, dropping capture frames pre-encode. Mirrors the two
     * limits [enqueue] enforces (8-bit id-span window, in-flight duration budget).
     */
    @Synchronized
    fun canEnqueue(rtpTimestamp: Long): Boolean {
        val nextId = lastEnqueuedFrameId + 1
        if (nextId - checkpointFrameId > StreamingConstants.MAX_UNACKED_FRAMES) return false
        if (inFlightMediaDurationMs(rtpTimestamp) > maxInFlightMediaDurationMs()) return false
        return true
    }

    /** Encrypts [frame] and queues its packets for transmission; returns why it was dropped. */
    @Synchronized
    fun enqueue(frame: EncodedFrame): EnqueueResult {
        require(frame.frameId == lastEnqueuedFrameId + 1) {
            "frame ids must be contiguous: expected ${lastEnqueuedFrameId + 1}, got ${frame.frameId}"
        }

        if (frame.frameId - checkpointFrameId > StreamingConstants.MAX_UNACKED_FRAMES) {
            framesDropped++
            return EnqueueResult.REACHED_ID_SPAN_LIMIT
        }

        val inFlight = inFlightMediaDurationMs(frame.rtpTimestamp)
        if (inFlight > maxInFlightMediaDurationMs()) {
            framesDropped++
            return EnqueueResult.MAX_DURATION_IN_FLIGHT
        }

        val ciphertext = crypto.encrypt(frame.frameId, frame.data)
        val encrypted = EncryptedFrame(frame, ciphertext)
        val packetCount = packetizer.computeNumberOfPackets(encrypted)
        if (packetCount <= 0) {
            framesDropped++
            return EnqueueResult.PAYLOAD_TOO_LARGE
        }

        val enqueuedAtMs = clock()
        slots[frame.frameId] = FrameSlot(
            frame = encrypted,
            sendFlags = BooleanArray(packetCount) { true },
            sentTimes = LongArray(packetCount) { NEVER },
            enqueuedAtMs = enqueuedAtMs,
        )
        framesEnqueued++
        if (firstEnqueueTimeMs == NEVER) firstEnqueueTimeMs = enqueuedAtMs
        lastEnqueuedFrameId = frame.frameId
        if (frame.isKeyFrame) {
            lastEnqueuedKeyFrameId = frame.frameId
            lastEnqueuedKeyFrameTimeMs = enqueuedAtMs
        }
        // A PTS from another clock epoch (or a synthetic 0 in a test) must not become a
        // multi-decade pipeline latency.
        if (frame.captureTimeMs > 0L && enqueuedAtMs >= frame.captureTimeMs) {
            val latencyMs = enqueuedAtMs - frame.captureTimeMs
            if (latencyMs <= MAX_PIPELINE_LATENCY_MS) lastCaptureToEnqueueMs = latencyMs
        }

        // Update the lip-sync anchor, keeping the reference time monotonic.
        anchorTimeMs = if (anchorTimeMs == NEVER) frame.captureTimeMs else maxOf(frame.captureTimeMs, anchorTimeMs)
        anchorRtpTimestamp = frame.rtpTimestamp

        // Unknown RTT means no Receiver Report yet (it needs a Sender Report first). Send one
        // now, before any RTP, so the receiver gets its lip-sync anchor.
        if (roundTripTimeMs == 0L) rtcpSendRequested = true

        return EnqueueResult.OK
    }

    /**
     * Returns the next RTP packet to put on the wire, or `null` when nothing is due.
     *
     * Strictly oldest-first: lowest flagged packet of the first frame from `checkpoint + 1` to
     * `lastEnqueued`; if none is flagged, a kickstart packet may be produced instead.
     */
    @Synchronized
    fun nextRtpPacket(nowMs: Long = clock()): ByteArray? {
        var chosen = chooseNextPacketNeedingSend()
        var kickstart = false
        if (chosen == null) {
            val k = chooseKickstartPacket() ?: return null
            if (k.whenMs > nowMs) return null
            chosen = ChosenPacket(k.frameId, k.packetId)
            kickstart = true
        }

        val slot = slots[chosen.frameId] ?: return null
        val packet = packetizer.generatePacket(slot.frame, chosen.packetId)
        slot.sendFlags[chosen.packetId] = false
        slot.sentTimes[chosen.packetId] = nowMs
        if (slot.firstRtpAtMs == NEVER) {
            slot.firstRtpAtMs = nowMs
            lastEnqueueToRtpMs = (nowMs - slot.enqueuedAtMs).coerceAtLeast(0L)
        }

        packetsSent++
        if (firstRtpSendTimeMs == NEVER) firstRtpSendTimeMs = nowMs
        // RFC 3550 excludes the RTP header from the octet count; this is 4 bytes off on the rare
        // packet with the adaptive-latency extension, which no known receiver uses.
        octetsSent += (packet.size - RtpDefines.BASE_RTP_HEADER_SIZE).coerceAtLeast(0)
        if (kickstart) kickstartsSent++
        return packet
    }

    /**
     * Returns a Sender Report if one is due, or `null`.
     *
     * Due when [enqueue] requested one (before the first RTP, or while RTT is unknown) or the
     * 500 ms cadence elapsed. At most one per burst, since RTCP should carry current state.
     */
    @Synchronized
    fun nextRtcpPacket(nowMs: Long = clock()): ByteArray? {
        // Cannot report anything before a frame has ever been enqueued.
        if (anchorTimeMs == NEVER) return null
        if (!rtcpSendRequested && nowMs < nextRtcpSendTimeMs) return null

        val rtpAtSendTime = SenderReportBuilder.advanceRtpTimestamp(
            anchorRtpTimestamp = anchorRtpTimestamp,
            anchorTimeMs = anchorTimeMs,
            sendTimeMs = nowMs,
            rtpTimebase = rtpTimebase,
        )
        val ntp = ntpAt(nowMs)
        val built = reportBuilder.build(ntp, rtpAtSendTime, packetsSent, octetsSent)

        recentReports[built.statusReportId] = nowMs
        while (recentReports.size > MAX_TRACKED_REPORTS) {
            val oldest = recentReports.keys.iterator()
            oldest.next(); oldest.remove()
        }

        rtcpSendRequested = false
        nextRtcpSendTimeMs = nowMs + StreamingConstants.RTCP_REPORT_INTERVAL_MS
        return built.packet
    }

    /**
     * Feeds an inbound RTCP datagram in.
     *
     * Returns parsed feedback, or `null` if malformed, stale or addressed to another SSRC.
     */
    @Synchronized
    fun handleRtcpPacket(data: ByteArray, length: Int = data.size, nowMs: Long = clock()): RtcpFeedback? {
        rtcpArrivalTimeMs = nowMs
        return when (val result = rtcpParser.parse(data, length, lastEnqueuedFrameId)) {
            is RtcpParseResult.Parsed -> { apply(result.feedback, nowMs); result.feedback }
            RtcpParseResult.Stale -> null
            is RtcpParseResult.Malformed -> null
        }
    }

    private fun apply(fb: RtcpFeedback, nowMs: Long) {
        fb.receiverReport?.let { onReceiverReport(it, nowMs) }
        fb.checkpointFrameId?.let { onCheckpoint(it) }
        fb.playoutDelayMs?.let { receiverPlayoutDelayMs = it }
        if (fb.receivedFrames.isNotEmpty()) onReceiverHasFrames(fb.receivedFrames)
        if (fb.nacks.isNotEmpty()) onNacks(fb.nacks, nowMs)
        if (fb.pictureLossIndicator) onPictureLoss(nowMs)
    }

    // ---- RTCP handlers ---------------------------------------------------------------------

    private fun onReceiverReport(report: app.castmirror.core.cast.streaming.rtcp.ReceiverReportBlock, nowMs: Long) {
        val sentAt = recentReports[report.lastStatusReportId] ?: return
        val totalDelayMs = nowMs - sentAt
        val nonNetworkDelayMs = report.delaySinceLastReportMs()
        // Clamp imprecise/negative measurements to 1 ms (milliseconds cannot represent
        // openscreen's 75 µs wired-LAN floor).
        var measurement = maxOf(totalDelayMs - nonNetworkDelayMs, MIN_RTT_MS)
        // Cap at playout delay; capping rather than ignoring keeps the sender backing off.
        if (measurement > targetPlayoutDelayMs) measurement = targetPlayoutDelayMs.toLong()
        roundTripTimeMs = smoothRoundTripTime(roundTripTimeMs, measurement)
        // Real loss signal for the bitrate controller; held between reports (0 = no loss).
        latestFractionLostNumerator = report.fractionLostNumerator
    }

    private fun onCheckpoint(frameId: Int) {
        // A checkpoint above what we could possibly have sent is nonsense; ignore it.
        if (frameId > lastEnqueuedFrameId) return
        while (checkpointFrameId < frameId) {
            checkpointFrameId++
            cancelFrame(checkpointFrameId)
        }
        latestExpectedFrameId = maxOf(latestExpectedFrameId, frameId)
    }

    private fun onReceiverHasFrames(acks: List<Int>) {
        val highest = acks.maxOrNull() ?: return
        if (highest > lastEnqueuedFrameId) return
        for (id in acks) cancelFrame(id)
        latestExpectedFrameId = maxOf(latestExpectedFrameId, highest)
    }

    private fun onNacks(nacks: List<app.castmirror.core.cast.streaming.rtcp.PacketNack>, nowMs: Long) {
        // A NACK may have been issued while the packet was still in flight; anything sent within
        // the last RTT is presumed travelling and the NACK is stale.
        val tooRecentASendTime = nowMs - roundTripTimeMs
        var retransmitted = 0

        var i = 0
        while (i < nacks.size) {
            val frameId = nacks[i].frameId
            val slot = if (frameId <= lastEnqueuedFrameId) slots[frameId] else null
            if (slot == null) {
                // NACK for a frame we never sent (reordered RTCP): skip all NACKs for it.
                while (i < nacks.size && nacks[i].frameId == frameId) i++
                continue
            }
            latestExpectedFrameId = maxOf(latestExpectedFrameId, frameId)

            fun handle(packetId: Int) {
                if (slot.sentTimes[packetId] <= tooRecentASendTime) {
                    slot.sendFlags[packetId] = true
                    retransmitted++
                }
            }

            if (nacks[i].packetId == RtpDefines.ALL_PACKETS_LOST) {
                for (p in slot.sendFlags.indices) handle(p)
                i++
            } else {
                while (i < nacks.size && nacks[i].frameId == frameId) {
                    val p = nacks[i].packetId
                    // A NACK for a packet that does not exist in the frame is logged and ignored.
                    if (p < slot.sendFlags.size) handle(p)
                    i++
                }
            }
        }

        if (retransmitted > 0) {
            packetsRetransmitted += retransmitted
            observer?.onPacketsRetransmitted(retransmitted)
        }
    }

    /**
     * Handles a Picture Loss Indicator.
     *
     * The receiver keeps sending PLIs until a key frame arrives, so a key frame already in flight
     * must not trigger another expensive one — unless [keyFrameCooldownMs] has elapsed since it
     * was enqueued (it may never land). In-flight frames are not cancelled: the receiver remains
     * the authority on what is ACKed, and corrupted-but-watchable video beats a stall.
     */
    private fun onPictureLoss(nowMs: Long) {
        var keyFrameTimedOut = false
        if (keyFrameCooldownMs > 0 && lastEnqueuedKeyFrameTimeMs != NEVER) {
            keyFrameTimedOut = (nowMs - lastEnqueuedKeyFrameTimeMs) > keyFrameCooldownMs
        }
        if (checkpointFrameId < lastEnqueuedKeyFrameId && !keyFrameTimedOut) return
        pictureLostAtFrameId = maxOf(checkpointFrameId, lastEnqueuedKeyFrameId)
        observer?.onPictureLost()
    }

    /** Cooldown (ms) after enqueuing a key frame during which PLIs are ignored; 0 disables. */
    var keyFrameCooldownMs: Long = 0

    // ---- internals -------------------------------------------------------------------------

    private fun cancelFrame(frameId: Int) {
        if (slots.remove(frameId) != null) observer?.onFrameCanceled(frameId)
    }

    private class FrameSlot(
        val frame: EncryptedFrame,
        val sendFlags: BooleanArray,
        val sentTimes: LongArray,
        val enqueuedAtMs: Long,
    ) {
        /** Monotonic ms the frame's first packet was ever sent, or [NEVER] until it is. */
        var firstRtpAtMs: Long = NEVER
    }

    private class ChosenPacket(val frameId: Int, val packetId: Int)

    private class KickstartPacket(val frameId: Int, val packetId: Int, val whenMs: Long)

    private fun chooseNextPacketNeedingSend(): ChosenPacket? {
        var frameId = checkpointFrameId + 1
        while (frameId <= lastEnqueuedFrameId) {
            val slot = slots[frameId]
            if (slot != null) {
                val p = slot.sendFlags.indexOfFirst { it }
                if (p >= 0) return ChosenPacket(frameId, p)
            }
            frameId++
        }
        return null
    }

    private fun chooseKickstartPacket(): KickstartPacket? {
        // If the receiver knows about every queued frame, nothing needs kickstarting.
        if (latestExpectedFrameId >= lastEnqueuedFrameId) return null
        val slot = slots[lastEnqueuedFrameId] ?: return null
        val packetId = slot.sendFlags.size - 1
        val lastSent = slot.sentTimes[packetId]
        if (lastSent == NEVER) return null

        // Less aggressive for larger playout windows, never more often than two RTTs.
        // MIN_KICKSTART_INTERVAL_MS stops targetDelay/20 (5 ms at GMS's 100 ms) from firing
        // redundant kickstarts on a static screen, where a repeat frame arrives every ~70 ms.
        val desiredIntervalMs = maxOf(targetPlayoutDelayMs / 20L, StreamingConstants.MIN_KICKSTART_INTERVAL_MS)
        val intervalMs = maxOf(desiredIntervalMs, 2 * roundTripTimeMs)
        return KickstartPacket(lastEnqueuedFrameId, packetId, lastSent + intervalMs)
    }

    /** Media duration currently in flight, if a frame at [nextRtpTimestamp] were added. */
    private fun inFlightMediaDurationMs(nextRtpTimestamp: Long): Long {
        val oldest = slots[checkpointFrameId + 1] ?: return 0
        val ticks = nextRtpTimestamp - oldest.frame.frame.rtpTimestamp
        return RtpTime.millisFromTicks(ticks, rtpTimebase)
    }

    /**
     * How much media the sender is willing to keep in flight.
     *
     * The budget must fit inside the offered playout delay: more media in flight than the
     * receiver's playout window lets pacer/NACK backlogs push frames past the receiver's deadline
     * (late frames, underruns). [inFlightBudgetMs] makes the floor target-aware and keeps the
     * historical two-RTT / one-third-window rule for long targets.
     */
    private fun maxInFlightMediaDurationMs(): Long {
        return inFlightBudgetMs(targetPlayoutDelayMs, roundTripTimeMs)
    }

    companion object {
        /** Sentinel for "this never happened". */
        const val NEVER = Long.MIN_VALUE

        /** Two frames at 60 FPS (33.3 ms); the floor on in-flight media duration. */
        const val MIN_SENDER_IN_FLIGHT_MS = 33L

        /** The old flat floor, kept as the ceiling so GMS's 100 ms target behaves as before. */
        const val MAX_SENDER_IN_FLIGHT_MS = 66L

        /** Leave at least this much of a low-latency playout window to the receiver. */
        private const val IN_FLIGHT_PLAYOUT_MARGIN_MS = 10L

        /**
         * Maximum in-flight media duration for a given offered playout delay and smoothed RTT.
         *
         * Low-latency offers get a target-aware budget independent of LAN RTT (40->33 ms,
         * 60->50 ms, 100->66 ms); larger targets keep the two-RTT rule capped at
         * `max(budget, targetDelay / 3)`. Targets below 40 ms clamp to the two-60 fps-frame floor.
         * Pure so `SenderLatencyStatsTest` can pin the mapping.
         */
        fun inFlightBudgetMs(targetPlayoutDelayMs: Int, roundTripTimeMs: Long): Long {
            val floor = (targetPlayoutDelayMs - IN_FLIGHT_PLAYOUT_MARGIN_MS)
                .coerceIn(MIN_SENDER_IN_FLIGHT_MS, MAX_SENDER_IN_FLIGHT_MS)
            val ceiling = maxOf(floor, targetPlayoutDelayMs / 3L)
            return (roundTripTimeMs * 2L).coerceIn(floor, ceiling)
        }

        /** Floor on an RTT measurement, in milliseconds. */
        const val MIN_RTT_MS = 1L

        /** How many recent sender-report ids to keep for RTT matching. */
        const val MAX_TRACKED_REPORTS = 64

        /**
         * Largest capture→enqueue latency treated as real, in milliseconds. A capture timestamp
         * from another clock epoch (for example a sample-relative PTS) is ignored instead of
         * poisoning the diagnostics with a nonsense value.
         */
        const val MAX_PIPELINE_LATENCY_MS = 10_000L

        /**
         * The asymmetric RTT smoother: "fast attack, slow decay".
         *
         * Rising measurements get half weight (react to congestion), falling ones one-eighth
         * (downward movement is usually the network settling, not a sustained improvement).
         */
        fun smoothRoundTripTime(estimate: Long, measurement: Long): Long = when {
            estimate == 0L -> measurement
            measurement > estimate -> (estimate + measurement) / 2
            else -> (7 * estimate + measurement) / 8
        }
    }
}
