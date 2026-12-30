package com.nic.lgpower

import com.nic.lgpower.cast.CastQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the bitrate unit conversion and the per-method quality policy. */
class CastQualityTest {

    @Test
    fun `chromecast kbps is converted to bits per second`() {
        // The regression: 6000 was passed straight to the encoder as 6000 bps
        // and the status showed 9-12 kbps instead of 6 Mbps.
        assertEquals(6_000_000, CastQuality.chromecastBitrateBps(longEdge = 1280, bitrateKbps = 6_000))
        assertEquals(8_000_000, CastQuality.chromecastBitrateBps(longEdge = 1920, bitrateKbps = 8_000))
        assertEquals(12_000_000, CastQuality.chromecastBitrateBps(longEdge = 1920, bitrateKbps = 12_000))
    }

    @Test
    fun `chromecast defaults to 1080p at 24 Mbps and 720p at 12 Mbps`() {
        assertEquals(1920, CastQuality.chromecastLongEdge("1080"))
        assertEquals(1920, CastQuality.chromecastLongEdge(null))
        assertEquals(1280, CastQuality.chromecastLongEdge("720"))
        assertEquals(24_000_000, CastQuality.chromecastBitrateBps(1920))
        assertEquals(12_000_000, CastQuality.chromecastBitrateBps(1280))
    }

    @Test
    fun `chromecast bitrate is clamped to sane kbps bounds`() {
        assertEquals(2_000_000, CastQuality.chromecastBitrateBps(1920, 500))
        assertEquals(40_000_000, CastQuality.chromecastBitrateBps(1920, 50_000))
        assertEquals(32_000_000, CastQuality.chromecastBitrateBps(1920, 32_000))
    }

    @Test
    fun `airplay best keeps native resolution up to 4K`() {
        assertEquals(3840, CastQuality.airplayMaxLongEdge("best"))
        assertEquals(3840, CastQuality.airplayMaxLongEdge(null))
        assertEquals(30_000_000, CastQuality.airplayBitrateBps("best"))
    }

    @Test
    fun `airplay manual qualities cap size and raise 1080p bitrate`() {
        assertEquals(1920, CastQuality.airplayMaxLongEdge("1080"))
        assertEquals(16_000_000, CastQuality.airplayBitrateBps("1080"))
        assertEquals(1280, CastQuality.airplayMaxLongEdge("720"))
        assertEquals(8_000_000, CastQuality.airplayBitrateBps("720"))
    }

    @Test
    fun `lg cast defaults to 6 Mbps resilient and offers 6-24 Mbps tiers`() {
        // TV-side loss tests: at the same 0.5% packet loss, 3 Mbps produced 11 decoder errors,
        // 6 Mbps 22 and 10 Mbps 33 over 7 s. The default therefore matches LG's own 1.5-6 Mbps
        // Screen Share sender instead of the 12-24 Mbps tiers that presented more packets.
        assertEquals(6, CastQuality.LGCAST_DEFAULT_BITRATE_MBPS)
        assertEquals(6_000_000, CastQuality.lgcastBitrateBps())
        assertEquals(listOf(6, 8, 12, 16, 24), CastQuality.LGCAST_BITRATE_CHOICES_MBPS)
        assertEquals(6_000_000, CastQuality.lgcastBitrateBpsForMbps(6))
        assertEquals(8_000_000, CastQuality.lgcastBitrateBpsForMbps(8))
        assertEquals(12_000_000, CastQuality.lgcastBitrateBpsForMbps(12))
        assertEquals(24_000_000, CastQuality.lgcastBitrateBpsForMbps(24))
        assertEquals(6_000_000, CastQuality.lgcastBitrateBpsForMbps(1))
        assertEquals(32_000_000, CastQuality.lgcastBitrateBpsForMbps(100))
    }

    @Test
    fun `lg cast 6 Mbps tier is the low-burst CBR profile`() {
        assertTrue(CastQuality.lgcastLowBurst(6))
        assertFalse(CastQuality.lgcastLowBurst(8))
        assertFalse(CastQuality.lgcastLowBurst(12))
        assertFalse(CastQuality.lgcastLowBurst(24))
        assertEquals("Resilient", CastQuality.lgcastTierName(6))
        assertEquals("Balanced", CastQuality.lgcastTierName(8))
        assertEquals("High", CastQuality.lgcastTierName(12))
        assertEquals("Max", CastQuality.lgcastTierName(16))
        assertEquals("Ultra", CastQuality.lgcastTierName(24))
    }

    @Test
    fun `airplay mirrors at the TV's advertised 60 fps`() {
        assertEquals(60, CastQuality.AIRPLAY_FRAME_RATE)
    }
}
