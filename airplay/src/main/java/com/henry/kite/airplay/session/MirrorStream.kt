package com.henry.kite.airplay.session

import android.util.Log
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

/**
 * The TCP connection that carries mirrored video.
 *
 * Separate from RTSP: SETUP tells the receiver to listen, then the sender dials the port from its
 * reply. Every write is a 128-byte header followed by the payload.
 *
 * Two payload protections:
 *  - legacy (UxPlay class): AES-CTR payload, `header[0:4]` = ciphertext length.
 *  - modern (doubletake `sendFrame`): AVCC AU sealed with ChaCha20-Poly1305 (AAD = full header),
 *    `header[0:4]` = ciphertext+tag length, `header[5]` flags IDR, `header[40:48]` = receiver PTP.
 *
 * Not thread-safe: one writer thread keeps cipher counters and frame ordering consistent.
 */
class MirrorStream(
    private val address: InetAddress,
    private val port: Int,
    private val cipher: StreamCipher?,
    private val chacha: ChaChaFrameCipher?,
    private val modern: Boolean,
    private val clock: MirrorClock,
    private val playoutLeadMs: Int = 75,
) : Closeable {

    constructor(
        address: InetAddress,
        port: Int,
        cipher: StreamCipher,
        clock: MirrorClock,
    ) : this(address, port, cipher, null, false, clock)

    private var socket: Socket? = null
    internal var trace: (String) -> Unit = { Log.i(TAG, it) }
    private var output: BufferedOutputStream? = null

    private val bytesSent = AtomicLong(0)
    private val framesSent = AtomicLong(0)

    /** Timestamp of the codec config; the first video frame reuses it so the receiver prepends the
     *  SPS/PPS it just received. Legacy only; modern sessions use PTP timestamps. */
    private var configTimestampNtp: Long? = null

    private var firstFrameSent = false

    val statistics: Statistics
        get() = Statistics(bytesSent.get(), framesSent.get())

    data class Statistics(val bytes: Long, val frames: Long)

    fun connect(timeoutMs: Int = CONNECT_TIMEOUT_MS) {
        check(socket == null) { "Already connected" }
        // Build the endpoint outside any Socket receiver: inside `Socket().apply { }`, `port`
        // would resolve to Socket.getPort() (0) and shadow this class's field.
        val endpoint = InetSocketAddress(address, port)
        trace("Connecting data channel to $endpoint")

        val s = Socket()
        s.tcpNoDelay = true
        // A large send buffer smooths Wi-Fi jitter without adding steady-state latency.
        s.sendBufferSize = SEND_BUFFER_BYTES
        s.connect(endpoint, timeoutMs)

        socket = s
        output = BufferedOutputStream(s.getOutputStream(), SEND_BUFFER_BYTES)
        trace("Data connection open to ${address.hostAddress}:$port")
    }

    /**
     * Sends the codec configuration first: the receiver cannot initialise its decoder without
     * SPS/PPS and drops everything until it arrives. Legacy sends it unencrypted with source-rect
     * floats; modern (doubletake `sendCodecFrame`) adds the 0x16 H.264 descriptor and encoded raster.
     */
    fun sendCodecConfig(parameterSets: ParameterSets, width: Int, height: Int, presentationTimeUs: Long) {
        sendConfig(parameterSets.toAvcDecoderConfig(), width, height, presentationTimeUs, hevc = false)
    }

    fun sendHevcConfig(config: ByteArray, width: Int, height: Int, presentationTimeUs: Long) {
        sendConfig(hevcSampleDescription(config, width, height), width, height, presentationTimeUs, hevc = true)
    }

    private fun sendConfig(payload: ByteArray, width: Int, height: Int, presentationTimeUs: Long, hevc: Boolean) {
        val timestampNtp = clock.fromPresentationTimeUs(presentationTimeUs)
        if (!modern) configTimestampNtp = timestampNtp
        val header = if (modern || hevc) {
            MirrorPacket.modernCodecConfigHeader(
                payloadSize = payload.size,
                timestampNtp = timestampNtp,
                sourceWidth = width,
                sourceHeight = height,
                hevc = hevc,
            )
        } else {
            MirrorPacket.codecConfigHeader(
                payloadSize = payload.size,
                timestampNtp = timestampNtp,
                sourceWidth = width,
                sourceHeight = height,
            )
        }
        writePacket(header, payload)
        trace("Sent codec config (${payload.size} bytes) for ${width}x$height, ts=$timestampNtp")
    }

    /** Sends one access unit. [annexB] is MediaCodec output, converted here to AVCC. */
    fun sendVideoFrame(annexB: ByteArray, presentationTimeUs: Long, codecKeyFrame: Boolean? = null) {
        val avcc = NaluRepacker.toAvcc(annexB)
        if (avcc.isEmpty()) return

        val keyframe = codecKeyFrame ?: containsIdr(avcc)

        if (modern) {
            // 75 ms playout lead (doubletake latencies.video) so late packets still render on time.
            val (captureTime, timelineId) = clock.ptpAt(presentationTimeUs * 1_000)
            val timestampNtp = captureTime + (playoutLeadMs * FRACTION_SCALE) / 1_000
            val header = MirrorPacket.modernVideoHeader(
                payloadSize = avcc.size + (chacha?.overhead ?: 0),
                timestampNtp = timestampNtp,
                keyframe = keyframe,
                timelineId = timelineId,
            )
            val sealed = chacha?.seal(avcc, header) ?: avcc
            writePacket(header, sealed)
        } else {
            val payload = cipher!!.encrypt(avcc)
            // Receiver drops the SPS/PPS unless the first video frame repeats the config's timestamp.
            val timestampNtp = configTimestampNtp?.also { configTimestampNtp = null }
                ?: clock.fromPresentationTimeUs(presentationTimeUs)
            val header = MirrorPacket.videoHeader(
                payloadSize = payload.size,
                timestampNtp = timestampNtp,
            )
            writePacket(header, payload)
        }
        firstFrameSent = true
        framesSent.incrementAndGet()
    }

    /** Modern data-channel keepalive (doubletake dataHeartbeatLoop shape). */
    fun sendHeartbeat() {
        // Sound-only sessions never send video frames, yet still need the data-channel beat.
        if (!modern) return
        writePacket(MirrorPacket.modernHeartbeatHeader(), ByteArray(0))
    }

    /** True when any NAL in this AVCC access unit is an IDR (type 5). */
    @Suppress("ReturnCount")
    private fun containsIdr(avcc: ByteArray): Boolean {
        var pos = 0
        while (pos + 4 <= avcc.size) {
            val len = ((avcc[pos].toInt() and 0xFF) shl 24) or ((avcc[pos + 1].toInt() and 0xFF) shl 16) or
                ((avcc[pos + 2].toInt() and 0xFF) shl 8) or (avcc[pos + 3].toInt() and 0xFF)
            if (len <= 0 || pos + 4 + len > avcc.size) return false
            if ((avcc[pos + 4].toInt() and 0x1F) == 5) return true
            pos += 4 + len
        }
        return false
    }

    private fun writePacket(header: ByteArray, payload: ByteArray) {
        val out = output ?: throw IllegalStateException("Data connection is not open")
        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
        bytesSent.addAndGet((header.size + payload.size).toLong())
    }

    override fun close() {
        // Close the socket BEFORE touching the stream: a receiver that died mid-frame leaves the
        // TCP write blocked, and flushing the BufferedOutputStream would stall for minutes.
        // socket.close() unblocks the in-flight write immediately and flushes what was buffered.
        runCatching { socket?.close() }
        socket = null
        output = null
        trace("Data connection closed after ${framesSent.get()} frames, ${bytesSent.get() / 1024} KiB")
    }

    private companion object {
        const val TAG = "MirrorStream"
        const val CONNECT_TIMEOUT_MS = 5_000
        const val SEND_BUFFER_BYTES = 512 * 1024

        /** 75 ms playout lead in 32.32-fraction units per millisecond basis. */
        const val FRACTION_SCALE = 1L shl 32
    }
}
