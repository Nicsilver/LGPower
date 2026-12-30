package com.henry.kite.airplay.session

import java.nio.ByteBuffer

/** doubletake ptp_clock.go, IEEE 802.1AS messages carried by the direct audio clock. */
internal object PtpPackets {
    const val HEADER_SIZE = 34
    const val DELAY_REQUEST = 1
    const val PEER_DELAY_REQUEST = 2
    const val PEER_DELAY_RESPONSE = 3
    const val DELAY_RESPONSE = 9
    const val PEER_DELAY_FOLLOW_UP = 10
    const val SIGNALING = 12
    private const val UNICAST_TIME = 0x0408
    private const val TWO_STEP = 0x0200

    fun read(datagram: ByteArray, length: Int): ByteBuffer? {
        if (length !in HEADER_SIZE..datagram.size) return null
        val packet = ByteBuffer.wrap(datagram, 0, length)
        val declared = packet.getShort(2).toInt() and 0xffff
        if ((packet[1].toInt() and 15) != 2 || declared !in HEADER_SIZE..length) return null
        return packet.limit(declared) as ByteBuffer
    }

    fun sync(id: Long, sequence: Int): ByteArray =
        message(0, 44, id, sequence, flags = UNICAST_TIME or TWO_STEP, interval = -3).array()

    fun followUp(id: Long, sequence: Int, nanos: Long): ByteArray = message(8, 96, id, sequence, interval = -3).apply {
        putTimestamp(nanos)
        putShort(3)
        putShort(28)
        put(byteArrayOf(0, 0x80.toByte(), 0xc2.toByte(), 0, 0, 1))
        position(76)
        putShort(3)
        putShort(16)
        put(byteArrayOf(0, 0x0d, 0x93.toByte(), 0, 0, 4))
        putLong(id)
    }.array()

    fun announce(id: Long, sequence: Int): ByteArray = message(11, 76, id, sequence).apply {
        position(47)
        put(128.toByte())
        put(6)
        put(0x21)
        putShort(0x436a)
        put(128.toByte())
        putLong(id)
        putShort(0)
        put(0x20)
        putShort(8)
        putShort(8)
        putLong(id)
    }.array()

    fun signaling(id: Long, sequence: Int): ByteArray =
        message(SIGNALING, 106, id, sequence, control = 5, interval = -128).apply {
            position(44)
            putShort(3)
            putShort(22)
            put(byteArrayOf(0, 0x0d, 0x93.toByte(), 0, 0, 1, 0, 0, 3, 1))
            position(70)
            putShort(3)
            putShort(32)
            put(byteArrayOf(0, 0x0d, 0x93.toByte(), 0, 0, 5, 0, 0, 3, 1))
        }.array()

    fun timedResponse(request: ByteBuffer, type: Int, id: Long, nanos: Long): ByteArray = message(
        type,
        54,
        id,
        request.getShort(30).toInt(),
        interval = -3,
        flags = UNICAST_TIME or if (type == PEER_DELAY_FOLLOW_UP) 0 else TWO_STEP,
    ).apply {
        putTimestamp(nanos)
        put(request.array(), 20, 10)
    }.array()

    fun unicastGrant(request: ByteBuffer, id: Long): ByteArray? {
        var offset = 44
        val grants = ByteBuffer.allocate(8 * 12)
        while (offset + 4 <= request.limit() && grants.remaining() >= 12) {
            val type = request.getShort(offset).toInt() and 0xffff
            val length = request.getShort(offset + 2).toInt() and 0xffff
            offset += 4
            if (offset + length > request.limit()) return null
            if (type == 4 && length >= 6) {
                val duration = request.getInt(offset + 2)
                grants.putShort(5).putShort(8)
                    .put((request[offset].toInt() and 0xf0).toByte())
                    .put(request[offset + 1]).putInt(if (duration == 0) 300 else duration).put(0).put(1)
            }
            offset += length
        }
        return grants.position().takeIf { it > 0 }?.let { count ->
            message(SIGNALING, 44 + count, id, request.getShort(30).toInt(), 5, 127).apply {
                put(request.array(), 20, 10)
                put(grants.array(), 0, count)
            }.array()
        }
    }

    // The fixed header carries the platform's logical PTP source port (0x8005).
    @Suppress("LongParameterList")
    private fun message(
        type: Int,
        size: Int,
        id: Long,
        sequence: Int,
        control: Int = 0,
        interval: Int = 0,
        flags: Int = UNICAST_TIME,
    ): ByteBuffer = ByteBuffer.allocate(size).apply {
        put((0x10 or type).toByte())
        put(2)
        putShort(size.toShort())
        putShort(6, flags.toShort())
        putLong(20, id)
        putShort(28, 0x8005.toShort())
        putShort(30, sequence.toShort())
        put(32, control.toByte())
        put(33, interval.toByte())
        position(HEADER_SIZE)
    }

    private fun ByteBuffer.putTimestamp(nanos: Long) {
        val seconds = nanos / 1_000_000_000L
        putShort((seconds ushr 32).toShort())
        putInt(seconds.toInt())
        putInt((nanos % 1_000_000_000L).toInt())
    }
}
