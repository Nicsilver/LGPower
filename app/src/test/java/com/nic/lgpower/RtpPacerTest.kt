package com.nic.lgpower

import com.connectsdk.service.webos.lgcast.common.streaming.RtpPacer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Round-6 LG Cast fixes:
 *  - external encoder PTS is milliseconds and must reach the native payloader as nanoseconds
 *    (round-6 TV capture showed a 90 kHz RTP clock advancing only ~8 Hz, while audio was correct);
 *  - the loopback pacer must spread a burst of packets instead of forwarding it instantly, while
 *    preserving packet bytes and order.
 */
class RtpPacerTest {
    @Test
    fun videoTimestampNanosConvertsExternalMillisecondsAndKeepsStockPath() {
        // nextPtsMs() emits whole milliseconds: 60 fps -> 16/17 ms -> 16/17 million ns.
        assertEquals(16_000_000L, RtpPacer.videoTimestampNanos(16L, true))
        assertEquals(17_000_000L, RtpPacer.videoTimestampNanos(17L, true))
        assertEquals(0L, RtpPacer.videoTimestampNanos(0L, true))
        // Stock MediaData.pts is LG's 90 kHz PES PTS; keep the existing legacy conversion.
        assertEquals(1_500L * 90L, RtpPacer.videoTimestampNanos(1_500L, false))
    }

    @Test
    fun pacingRateScalesWithTargetButKeepsResilientFloor() {
        assertEquals(32_000_000, RtpPacer.pacingBitrateFor(6_000_000))
        assertEquals(32_000_000, RtpPacer.pacingBitrateFor(8_000_000))
        assertEquals(36_000_000, RtpPacer.pacingBitrateFor(12_000_000))
        assertEquals(48_000_000, RtpPacer.pacingBitrateFor(16_000_000))
        assertEquals(72_000_000, RtpPacer.pacingBitrateFor(24_000_000))
        assertTrue(RtpPacer.pacingBitrateFor(200_000_000) <= 100_000_000)
    }

    @Test
    fun pacerSpreadsBurstAndPreservesPacketsInOrder() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val receiver = DatagramSocket(0, loopback)
        receiver.soTimeout = 2_000
        val tvPort = receiver.localPort
        val pacer = RtpPacer("127.0.0.1", tvPort, tvPort, 6_000_000, false) { }
        try {
            assertTrue("pacer should start", pacer.start())
            val localPort = pacer.videoLocalPort
            assertTrue(localPort > 0)

            val sender = DatagramSocket(0, loopback)
            val packetCount = 90
            val payloadSize = 1400
            val sent = ArrayList<ByteArray>(packetCount)
            val sendAt = System.nanoTime()
            for (i in 0 until packetCount) {
                val data = ByteArray(payloadSize)
                data[0] = (i shr 8).toByte()
                data[1] = i.toByte()
                data[2] = 0x5A
                sent.add(data)
                sender.send(DatagramPacket(data, data.size, loopback, localPort))
            }
            sender.close()

            val received = ArrayList<ByteArray>(packetCount)
            var firstAt = 0L
            var lastAt = 0L
            val buf = ByteArray(2048)
            while (received.size < packetCount) {
                val p = DatagramPacket(buf, buf.size)
                receiver.receive(p)
                val now = System.nanoTime()
                if (firstAt == 0L) firstAt = now
                lastAt = now
                received.add(p.data.copyOfRange(0, p.length))
            }
            val elapsedMs = (lastAt - firstAt) / 1_000_000.0
            // 90 packets x 1428 B on the wire = ~1.03 Mbit; after the 12 KB burst the token bucket
            // at 32 Mbit/s needs ~29 ms. An unpaced udpsink forwards the whole burst in ~1 ms.
            assertTrue("pacer did not spread the burst: ${elapsedMs}ms", elapsedMs >= 12.0)
            assertTrue("pacer took too long: ${elapsedMs}ms", elapsedMs <= 500.0)
            assertTrue("first packet should be forwarded promptly", (firstAt - sendAt) / 1_000_000.0 < 250.0)
            for (i in 0 until packetCount) {
                assertArrayEquals("packet $i changed", sent[i], received[i])
            }
        } finally {
            pacer.close()
            receiver.close()
        }
    }

    @Test
    fun closeIsIdempotentAndSummaryReportsForwardedTraffic() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val receiver = DatagramSocket(0, loopback)
        val pacer = RtpPacer("127.0.0.1", receiver.localPort, receiver.localPort, 6_000_000, false) { }
        try {
            assertTrue(pacer.start())
            val sender = DatagramSocket(0, loopback)
            val data = ByteArray(1200) { 7 }
            sender.send(DatagramPacket(data, data.size, loopback, pacer.videoLocalPort))
            sender.close()
            val buf = ByteArray(2048)
            receiver.soTimeout = 1_000
            receiver.receive(DatagramPacket(buf, buf.size))
            pacer.close()
            pacer.close()
            val summary = pacer.summary()
            assertTrue(summary, summary.contains("video=1pkts"))
            assertTrue(summary, summary.contains("rate=32.0Mbps"))
        } finally {
            receiver.close()
        }
    }
}
