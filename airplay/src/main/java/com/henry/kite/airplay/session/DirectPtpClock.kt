package com.henry.kite.airplay.session

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import kotlin.concurrent.thread

/** One direct audio receiver, following doubletake's sharedPTPClock packet exchange. */
internal class DirectPtpClock private constructor(
    private val peer: InetAddress,
    private val event: DatagramSocket,
    private val general: DatagramSocket,
) : Closeable {
    val clockId = SecureRandom().nextLong() or 1L
    val groupId = UUID.randomUUID().toString()
    private val baseMonoNanos = System.nanoTime()
    private val baseWallNanos = System.currentTimeMillis() * 1_000_000L
    private val networkLock = Any()
    private val exchangeLock = Any()
    private var firstExchange = 0L
    private var lastExchange = 0L
    private var exchangeCount = 0
    private var periodic: Thread? = null

    fun nanosAt(monotonicNanos: Long): Long = baseWallNanos + monotonicNanos - baseMonoNanos

    fun start() {
        thread(isDaemon = true, name = "kite-ptp-event") { receive(event) }
        thread(isDaemon = true, name = "kite-ptp-general") { receive(general) }
        periodic = thread(isDaemon = true, name = "kite-ptp-clock") { announceClock() }
    }

    suspend fun awaitPeer(): Boolean = withTimeoutOrNull(6_000L) {
        while (!peerReady() && !event.isClosed) delay(25)
        peerReady()
    } ?: false

    private fun peerReady(): Boolean = synchronized(exchangeLock) {
        val now = System.nanoTime()
        exchangeCount >= 3 && now - firstExchange >= 2_300_000_000L &&
            now - lastExchange <= EXCHANGE_GAP_NANOS
    }

    private fun announceClock() {
        var sequence = 0
        while (!event.isClosed) {
            try {
                synchronized(networkLock) { sendAnnouncements(sequence) }
                sequence++
                Thread.sleep(125)
            } catch (_: InterruptedException) {
                return
            } catch (e: IOException) {
                if (!event.isClosed) Log.w(TAG, "Could not send PTP clock messages", e)
                return
            }
        }
    }

    private fun sendAnnouncements(sequence: Int) {
        if (sequence % 8 == 0) {
            send(general, GENERAL_PORT, PtpPackets.announce(clockId, sequence / 8))
            send(general, GENERAL_PORT, PtpPackets.signaling(clockId, sequence / 8))
        }
        send(event, EVENT_PORT, PtpPackets.sync(clockId, sequence))
        send(general, GENERAL_PORT, PtpPackets.followUp(clockId, sequence, nanosAt(System.nanoTime())))
    }

    private fun receive(socket: DatagramSocket) {
        val buffer = ByteArray(512)
        while (!socket.isClosed) {
            try {
                val datagram = DatagramPacket(buffer, buffer.size)
                socket.receive(datagram)
                val receivedAt = nanosAt(System.nanoTime())
                val packet = PtpPackets.read(buffer, datagram.length)
                if (datagram.address == peer && packet != null && packet.getLong(20) != clockId) {
                    synchronized(networkLock) { respond(packet, receivedAt) }
                }
            } catch (e: IOException) {
                if (!socket.isClosed) Log.w(TAG, "PTP receive failed", e)
                return
            }
        }
    }

    private fun respond(packet: ByteBuffer, receivedAt: Long) {
        if (packet.limit() < PtpPackets.HEADER_SIZE + 10) return
        when (packet[0].toInt() and 15) {
            PtpPackets.DELAY_REQUEST -> {
                send(
                    general,
                    GENERAL_PORT,
                    PtpPackets.timedResponse(packet, PtpPackets.DELAY_RESPONSE, clockId, receivedAt),
                )
                recordExchange()
            }

            PtpPackets.PEER_DELAY_REQUEST -> {
                send(
                    event,
                    EVENT_PORT,
                    PtpPackets.timedResponse(packet, PtpPackets.PEER_DELAY_RESPONSE, clockId, receivedAt),
                )
                val followUp = PtpPackets.timedResponse(
                    packet,
                    PtpPackets.PEER_DELAY_FOLLOW_UP,
                    clockId,
                    nanosAt(System.nanoTime()),
                )
                send(general, GENERAL_PORT, followUp)
                recordExchange()
            }

            PtpPackets.SIGNALING -> PtpPackets.unicastGrant(packet, clockId)?.let { send(general, GENERAL_PORT, it) }
        }
    }

    private fun recordExchange() = synchronized(exchangeLock) {
        val now = System.nanoTime()
        if (exchangeCount == 0 || now - lastExchange > EXCHANGE_GAP_NANOS) {
            firstExchange = now
            exchangeCount = 0
        }
        lastExchange = now
        if (exchangeCount < 3) exchangeCount++
    }

    private fun send(socket: DatagramSocket, port: Int, packet: ByteArray) =
        socket.send(DatagramPacket(packet, packet.size, peer, port))

    override fun close() {
        event.close()
        general.close()
        periodic?.interrupt()
    }

    companion object {
        private const val TAG = "DirectPtpClock"
        private const val EVENT_PORT = 319
        private const val GENERAL_PORT = 320
        private const val EXCHANGE_GAP_NANOS = 3_000_000_000L

        fun bind(peer: InetAddress): DirectPtpClock {
            val event = DatagramSocket(EVENT_PORT)
            try {
                return DirectPtpClock(peer, event, DatagramSocket(GENERAL_PORT))
            } catch (e: Exception) {
                event.close()
                throw e
            }
        }
    }
}
