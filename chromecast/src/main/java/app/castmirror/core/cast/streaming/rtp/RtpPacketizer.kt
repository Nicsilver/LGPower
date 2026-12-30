package app.castmirror.core.cast.streaming.rtp

import app.castmirror.core.StreamingConstants
import app.castmirror.core.cast.streaming.EncryptedFrame
import app.castmirror.core.util.ByteWriter
import java.util.Random

/**
 * Turns a logical sequence of encrypted frames into Cast RTP packets.
 *
 * One instance per SSRC; audio and video have independent sequence-number and frame-id spaces.
 * Ported from `openscreen:cast/streaming/impl/rtp_packetizer.cc`.
 *
 * Wire layout: 12-byte RTP header, then the Cast header (7 bytes: key-frame/reference/ext-count
 * flags, 8-bit frame id, 16-bit packet id, 16-bit max packet id, 8-bit reference frame id), then
 * an optional 4-byte adaptive-latency extension on packet 0, then payload.
 *
 * Easy to get wrong:
 *  * Byte 0 is **always** exactly `0x80`; the marker bit means "last packet of this frame".
 *  * Byte 12 bit 6 (reference-frame-id present) is set **unconditionally**, so the reference id is
 *    always emitted and the base header is 19 bytes, not 18.
 *  * The sequence number increments on **every** packet, retransmissions included.
 *  * Chunking is byte-oriented and codec-agnostic: no NAL alignment or fragmentation header.
 *
 * @param payloadType the RTP payload type; must agree with the OFFER's `rtpPayloadType`.
 * @param maxPacketSize on-the-wire packet ceiling: 1472 for IPv4, 1452 for IPv6.
 * @param initialSequenceNumber random start required by several spec versions and implementations.
 */
class RtpPacketizer(
    private val payloadType: Int,
    private val senderSsrc: Long,
    val maxPacketSize: Int = StreamingConstants.MAX_RTP_PACKET_SIZE_IPV4,
    initialSequenceNumber: Int = randomSequenceNumberStart(),
) {
    init {
        require(RtpPayloadTypes.isValid(payloadType)) { "invalid RTP payload type $payloadType" }
        require(maxPacketSize > RtpDefines.MAX_RTP_HEADER_SIZE) {
            "maxPacketSize $maxPacketSize must exceed ${RtpDefines.MAX_RTP_HEADER_SIZE}"
        }
    }

    private var sequenceNumber: Int = initialSequenceNumber and 0xFFFF

    /**
     * Bytes of payload carried per packet.
     *
     * The 4 adaptive-latency bytes are **always** reserved so packet-0 and packet-N counts agree
     * and every packet advertises the same `max_packet_id`; most packets are 4 bytes under MTU.
     * With the IPv4 default this is 1472 - 23 = 1449.
     */
    val maxPayloadSize: Int get() = maxPacketSize - RtpDefines.MAX_RTP_HEADER_SIZE

    /**
     * Number of packets the frame of [encryptedLength] bytes will be split across.
     *
     * Always at least 1 (some audio codecs use a zero-byte frame for silence); `-1` if the frame
     * needs more than [RtpDefines.MAX_ALLOWED_FRAME_PACKET_ID] + 1 packets.
     */
    fun computeNumberOfPackets(encryptedLength: Int): Int {
        val n = maxOf(1, (encryptedLength + maxPayloadSize - 1) / maxPayloadSize)
        return if (n <= RtpDefines.MAX_ALLOWED_FRAME_PACKET_ID) n else -1
    }

    /** Number of packets [frame] will be split across. */
    fun computeNumberOfPackets(frame: EncryptedFrame): Int =
        computeNumberOfPackets(frame.ciphertext.size)

    /**
     * Serializes packet [packetId] of [frame].
     *
     * Call in transmission order (retransmissions included); each call consumes a sequence number.
     * Throws if [packetId] is out of range for the frame.
     */
    fun generatePacket(frame: EncryptedFrame, packetId: Int): ByteArray {
        val numPackets = computeNumberOfPackets(frame)
        require(numPackets > 0) { "frame is too large to packetize" }
        require(packetId in 0 until numPackets) { "packetId $packetId out of range [0,$numPackets)" }

        val isLastPacket = packetId == numPackets - 1
        val includeAdaptiveLatency = packetId == 0 && frame.frame.newPlayoutDelayMs > 0

        val chunkStart = maxPayloadSize * packetId
        val chunkSize =
            if (isLastPacket) frame.ciphertext.size - chunkStart else maxPayloadSize

        val w = ByteWriter(RtpDefines.MAX_RTP_HEADER_SIZE + maxOf(chunkSize, 0))

        // ---- RTP header (12 bytes) ----
        w.u8(RtpDefines.REQUIRED_FIRST_BYTE)
        w.u8((if (isLastPacket) RtpDefines.MARKER_BIT_MASK else 0) or (payloadType and RtpDefines.PAYLOAD_TYPE_MASK))
        w.u16(sequenceNumber)
        sequenceNumber = (sequenceNumber + 1) and 0xFFFF
        w.u32(frame.frame.rtpTimestamp and 0xFFFFFFFFL)
        w.u32(senderSsrc and 0xFFFFFFFFL)

        // ---- Cast header (7 bytes, reference-frame-id byte always present) ----
        w.u8(
            (if (frame.frame.isKeyFrame) RtpDefines.KEY_FRAME_BIT_MASK else 0) or
                RtpDefines.HAS_REFERENCE_FRAME_ID_BIT_MASK or
                (if (includeAdaptiveLatency) 1 else 0)
        )
        w.u8(frame.frame.frameId and 0xFF)
        w.u16(packetId)
        w.u16(numPackets - 1)
        w.u8(frame.frame.referencedFrameId and 0xFF)

        // ---- Optional adaptive-latency extension (4 bytes) ----
        if (includeAdaptiveLatency) {
            w.u16(RtpDefines.ADAPTIVE_LATENCY_FIRST_WORD)
            w.u16(frame.frame.newPlayoutDelayMs)
        }

        if (chunkSize > 0) w.bytes(frame.ciphertext, chunkStart, chunkSize)
        return w.toByteArray()
    }

    companion object {
        private val random = Random()

        /**
         * A random 16-bit sequence-number start.
         *
         * The reason is lost to history, but several spec versions and implementations require a
         * random start; a non-cryptographic PRNG is fine.
         */
        fun randomSequenceNumberStart(): Int = random.nextInt(0x10000)
    }
}
