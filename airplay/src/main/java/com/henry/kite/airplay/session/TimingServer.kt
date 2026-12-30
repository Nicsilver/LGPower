package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asInt
import com.henry.kite.airplay.rtsp.RtspResponse
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The AirPlay NTP timing server the receiver polls during mirroring.
 *
 * Without it the receiver's `raop_ntp` client times out, `client_time_received`
 * never flips true, and `raop_ntp_convert_remote_time` returns 0 for every frame
 * — which is why a session can connect fine yet show nothing.
 *
 * Protocol (UxPlay `raop_ntp.c` / doubletake `respondToNTPTiming`): the
 * receiver sends a 32-byte request with its own timestamps, and the sender
 * replies with a 32-byte packet:
 *
 *   response[0]      = 0x80 (no leap, v2, response mode)
 *   response[1]      = 0xd3 (timing response; 0xd2 is the request)
 *   response[8..15]  = echo of request[24..31] (client's transmit time, t1)
 *   response[16..23] = server NTP timestamp (receive time, t2)
 *   response[24..31] = server NTP timestamp (transmit time, t3)
 *
 * An NTP timestamp here is `(seconds_since_1900 << 32) | binary_fraction`,
 * written big-endian. The server just echoes bytes and stamps its own clock;
 * the receiver does all the offset/delay math.
 */
class TimingServer(
    private val timestamp: () -> Long = { airPlayNtpTimestamp(System.currentTimeMillis() * 1_000_000L) },
) : AutoCloseable {

    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    private var probeThread: Thread? = null
    private val running = AtomicBoolean(false)

    /** The UDP port this server bound to; feed it into the first SETUP's `timingPort`. */
    val port: Int
        get() = socket?.localPort ?: 0

    @Synchronized
    fun start() {
        check(socket == null) { "Already started" }
        val s = DatagramSocket(0)
        socket = s
        running.set(true)
        thread = Thread({ receiveLoop(s) }, "kite-timing").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Timing server listening on UDP port ${s.localPort}")
    }

    private fun receiveLoop(s: DatagramSocket) {
        val request = ByteArray(PACKET_SIZE)
        while (running.get()) {
            val packet = DatagramPacket(request, request.size)
            try {
                s.receive(packet)
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "Timing receive failed", e)
                break
            }
            // doubletake's isNTPTimingRequest ignores replies and short datagrams.
            if (packet.length == PACKET_SIZE && request[0] == HEADER && request[1] == REQUEST) {
                val response = buildResponse(request)
                runCatching {
                    s.send(DatagramPacket(response, response.size, packet.address, packet.port))
                }.onFailure { Log.w(TAG, "Timing send failed", it) }
            }
        }
    }

    private fun buildResponse(request: ByteArray): ByteArray {
        val response = request.copyOf()
        response[1] = RESPONSE
        request.copyInto(response, 8, 24, 32)
        val now = timestamp()
        ByteBuffer.wrap(response)
            .putLong(16, now)
            .putLong(24, now)
        return response
    }

    /** Starts doubletake's sendNTPTimingProbes on the advertised sender port. */
    @Synchronized
    fun probe(receiver: InetAddress, receiverPort: Int) {
        val s = socket ?: return
        if (receiverPort !in 1..MAX_PORT || probeThread != null) return
        probeThread = thread(name = "kite-timing-probe", isDaemon = true) {
            try {
                for (sequence in 1..PROBE_COUNT) {
                    if (sequence > 1) Thread.sleep(PROBE_INTERVAL_MS)
                    val request = ByteArray(PACKET_SIZE)
                    request[0] = HEADER
                    request[1] = REQUEST
                    ByteBuffer.wrap(request)
                        .putShort(2, sequence.toShort())
                        .putLong(24, timestamp())
                    s.send(DatagramPacket(request, request.size, receiver, receiverPort))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                if (!s.isClosed) Log.w(TAG, "Timing probe failed", e)
            }
        }
    }

    @Synchronized
    override fun close() {
        running.set(false)
        probeThread?.interrupt()
        probeThread = null
        runCatching { socket?.close() }
        socket = null
        thread = null
        Log.i(TAG, "Timing server stopped")
    }

    private companion object {
        const val TAG = "TimingServer"
        const val PACKET_SIZE = 32
        const val HEADER: Byte = -128 // 0x80
        const val REQUEST: Byte = -46 // 0xd2
        const val RESPONSE: Byte = -45 // 0xd3
        const val MAX_PORT = 65_535
        const val PROBE_COUNT = 3
        const val PROBE_INTERVAL_MS = 100L
    }
}

/** Observes the receiver's optional timing port on any successful NTP SETUP. */
internal fun TimingServer.probeAdvertisedPort(receiver: InetAddress, response: RtspResponse) {
    val receiverPort = runCatching {
        BinaryPlistReader.read(response.body).asDict()?.get("timingPort")?.asInt()
    }.getOrNull() ?: return
    probe(receiver, receiverPort)
}

/** Encodes seconds from the supplied clock with the AirPlay NTP epoch offset. */
internal fun airPlayNtpTimestamp(nanos: Long): Long {
    val seconds = Math.floorDiv(nanos, NANOS_PER_SECOND) + SECONDS_1900_TO_1970
    val fraction = (Math.floorMod(nanos, NANOS_PER_SECOND) shl 32) / NANOS_PER_SECOND
    return (seconds shl 32) or fraction
}

private const val NANOS_PER_SECOND = 1_000_000_000L
private const val SECONDS_1900_TO_1970 = 2_208_988_800L
