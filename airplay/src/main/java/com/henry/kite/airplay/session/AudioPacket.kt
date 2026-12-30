package com.henry.kite.airplay.session

/**
 * Builds the 12-byte RTP header the audio stream uses (UxPlay `raop_rtp.c`): `0x80`, `0x60`
 * (payload type 96), big-endian sequence number and RTP timestamp, SSRC zero, then payload
 * (AES-CBC encrypted in whole blocks). The header itself is never encrypted — the receiver reads
 * sequence number and timestamp before decrypting.
 */
object AudioPacket {

    const val HEADER_BYTES = 12

    /**
     * Payload standing in for audio before the timeline runs: a 16-byte packet carrying this marker
     * is dropped by UxPlay without decrypting, while its sequence number and timestamp still count.
     */
    val NO_DATA_MARKER = byteArrayOf(0x00, 0x68, 0x34, 0x00)

    fun packet(sequenceNumber: Int, rtpTimestamp: Long, payload: ByteArray): ByteArray {
        val packet = ByteArray(HEADER_BYTES + payload.size)
        packet[0] = 0x80.toByte()
        packet[1] = PAYLOAD_TYPE_AUDIO
        packet[2] = (sequenceNumber ushr 8 and 0xFF).toByte()
        packet[3] = (sequenceNumber and 0xFF).toByte()
        packet[4] = (rtpTimestamp ushr 24 and 0xFF).toByte()
        packet[5] = (rtpTimestamp ushr 16 and 0xFF).toByte()
        packet[6] = (rtpTimestamp ushr 8 and 0xFF).toByte()
        packet[7] = (rtpTimestamp and 0xFF).toByte()
        // Bytes 8..11 stay zero; the receiver does not read them for mirroring.
        payload.copyInto(packet, HEADER_BYTES)
        return packet
    }

    private const val PAYLOAD_TYPE_AUDIO: Byte = 0x60
}
