package com.henry.kite.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the AirPlay AAC-ELD encoder selection rules: verified hardware
 * MediaCodec ELD first, then the bundled software FDK encoder, then a verified
 * software MediaCodec ELD as a last resort. Empty means no audio (video-only);
 * ALAC is never selected.
 */
class AudioCodecSelectionTest {

    @Test
    fun `verified hardware MediaCodec ELD wins over bundled FDK and software MediaCodec`() {
        val order = AudioCodecSupport.selectAirPlayEldEncoders(
            hardwareEldNames = listOf("vendor.hw.aac.eld"),
            fdkAvailable = true,
            softwareEldNames = listOf("c2.android.aac.encoder"),
        )
        assertEquals(
            listOf(
                AirPlayEldEncoder.HardwareMediaCodec("vendor.hw.aac.eld"),
                AirPlayEldEncoder.BundledFdk,
                AirPlayEldEncoder.SoftwareMediaCodec("c2.android.aac.encoder"),
            ),
            order,
        )
        assertEquals("hardware AAC-ELD (vendor.hw.aac.eld)", order[0].label)
        assertTrue(order[0].isHardware)
        assertEquals("bundled software FDK AAC-ELD", order[1].label)
        assertFalse(order[1].isHardware)
    }

    @Test
    fun `bundled FDK is the software fallback when no hardware ELD is verified`() {
        val order = AudioCodecSupport.selectAirPlayEldEncoders(
            hardwareEldNames = emptyList(),
            fdkAvailable = true,
            softwareEldNames = listOf("c2.android.aac.encoder"),
        )
        assertEquals(
            listOf(
                AirPlayEldEncoder.BundledFdk,
                AirPlayEldEncoder.SoftwareMediaCodec("c2.android.aac.encoder"),
            ),
            order,
        )
    }

    @Test
    fun `verified software MediaCodec ELD is the last resort when FDK is unavailable`() {
        val order = AudioCodecSupport.selectAirPlayEldEncoders(
            hardwareEldNames = emptyList(),
            fdkAvailable = false,
            softwareEldNames = listOf("c2.android.aac.encoder"),
        )
        assertEquals(
            listOf(AirPlayEldEncoder.SoftwareMediaCodec("c2.android.aac.encoder")),
            order,
        )
    }

    @Test
    fun `no verified ELD encoder means no audio rather than ALAC`() {
        assertTrue(
            AudioCodecSupport.selectAirPlayEldEncoders(
                hardwareEldNames = emptyList(),
                fdkAvailable = false,
                softwareEldNames = emptyList(),
            ).isEmpty(),
        )
    }

    @Test
    fun `AirPlay ELD config is 44 point 1 kHz stereo 480 samples`() {
        // f8 e8 50 00 == AOT 39, 44.1 kHz, stereo, 480-sample granule.
        assertTrue(isAirPlayEldConfig(byteArrayOf(0xf8.toByte(), 0xe8.toByte(), 0x50, 0x00)))
        // 512-sample stock software encoder (f8 e8 40 00) is not AirPlay ELD.
        assertFalse(isAirPlayEldConfig(byteArrayOf(0xf8.toByte(), 0xe8.toByte(), 0x40, 0x00)))
        // 48 kHz 480 (f8 e6 50 00) is not 44.1 kHz.
        assertFalse(isAirPlayEldConfig(byteArrayOf(0xf8.toByte(), 0xe6.toByte(), 0x50, 0x00)))
        assertFalse(isAirPlayEldConfig(byteArrayOf(0xf8.toByte(), 0xe8.toByte())))
    }
}
