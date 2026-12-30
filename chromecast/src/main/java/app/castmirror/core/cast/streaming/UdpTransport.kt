package app.castmirror.core.cast.streaming

import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel

/** One received UDP datagram. */
class ReceivedDatagram(
    val data: ByteArray,
    /** Number of valid bytes in [data]. */
    val length: Int,
)

/**
 * The UDP abstraction the media path runs over.
 *
 * All RTP and RTCP for **all** streams of a session are multiplexed on one socket, demultiplexed
 * by SSRC and packet type. The receiver replies to the source address and port of your RTP, so
 * never open a second socket.
 */
interface UdpTransport : AutoCloseable {
    /** Sends one datagram to the negotiated receiver endpoint. */
    fun send(data: ByteArray, length: Int = data.size)

    /** Blocks for up to [timeoutMs] waiting for a datagram; `null` on timeout. */
    fun receive(timeoutMs: Long): ReceivedDatagram?
}

/**
 * A [UdpTransport] over a real [DatagramChannel].
 *
 * The channel is **bound** to an ephemeral local port and left *unconnected*, as openscreen's
 * `Environment` does. Connecting would filter stray datagrams, but the kernel would then discard
 * datagrams whose source is not exactly `answer.ipaddr:answer.udpPort`. A multi-homed receiver
 * that answers with one address and transmits from another, or sources RTCP from a different
 * port, would look dead: no RTCP, no ACKs, no retransmits, no picture. Datagrams are accepted
 * from any source and filtered by SSRC in the RTCP parsers.
 *
 * @param host receiver address — `answer.ipaddr` when present, else the control-channel host.
 * @param port the `udpPort` from the ANSWER.
 * @param sendBufferBytes socket buffer size; generous sizing absorbs pacer bursts.
 * @param dscp DSCP value to request via the IP traffic class, or `null`. Best effort — Android
 *   silently ignores it on many devices.
 */
class DatagramUdpTransport(
    host: String,
    port: Int,
    sendBufferBytes: Int = 256 * 1024,
    dscp: Int? = null,
) : UdpTransport {

    /** Where RTP and RTCP are sent (passed on every send, since the socket is unconnected). */
    private val remote = InetSocketAddress(host, port)

    private val channel: DatagramChannel = DatagramChannel.open().apply {
        bind(InetSocketAddress(0))
        setOption(StandardSocketOptions.SO_SNDBUF, sendBufferBytes)
        setOption(StandardSocketOptions.SO_RCVBUF, sendBufferBytes)
        if (dscp != null) {
            // DSCP occupies the top 6 bits of the 8-bit IP traffic class field.
            runCatching { setOption(StandardSocketOptions.IP_TOS, (dscp shl 2) and 0xFF) }
        }
        configureBlocking(true)
    }

    /** The local port the socket was bound to. */
    val localPort: Int get() = (channel.localAddress as InetSocketAddress).port

    override fun send(data: ByteArray, length: Int) {
        channel.send(ByteBuffer.wrap(data, 0, length), remote)
    }

    override fun receive(timeoutMs: Long): ReceivedDatagram? {
        // DatagramChannel has no read timeout, so drive the underlying socket. A fresh buffer
        // per datagram keeps the returned array owned by the caller.
        channel.socket().soTimeout = timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val packet = java.net.DatagramPacket(ByteArray(MAX_DATAGRAM_SIZE), MAX_DATAGRAM_SIZE)
        return try {
            channel.socket().receive(packet)
            ReceivedDatagram(packet.data, packet.length)
        } catch (_: java.net.SocketTimeoutException) {
            null
        }
    }

    override fun close() {
        runCatching { channel.close() }
    }

    companion object {
        /** Above any Cast RTP or compound RTCP datagram. */
        const val MAX_DATAGRAM_SIZE = 2048
    }
}
