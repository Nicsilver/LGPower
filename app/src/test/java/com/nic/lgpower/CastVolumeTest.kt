package com.nic.lgpower

import com.nic.lgpower.cast.CastVolumeMath
import com.nic.lgpower.cast.PhoneVolumeWrite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the phone-step <-> TV-percent <-> AirPlay-dB mappings. */
class CastVolumeTest {

    @Test
    fun `phone media steps map proportionally to TV percent`() {
        assertEquals(0, CastVolumeMath.phonePercent(0, 15))
        assertEquals(50, CastVolumeMath.phonePercent(8, 16))
        assertEquals(100, CastVolumeMath.phonePercent(15, 15))
        assertEquals(100, CastVolumeMath.phonePercent(99, 15))
        assertEquals(8, CastVolumeMath.phoneIndex(50, 16))
        assertEquals(0, CastVolumeMath.phoneIndex(0, 16))
        assertEquals(16, CastVolumeMath.phoneIndex(100, 16))
        assertEquals(0, CastVolumeMath.phonePercent(5, 0))
    }

    @Test
    fun `LG AirPlay dB law matches the measured TV volume steps`() {
        // Measured on the G4: -15 dB -> TV 50, -10 dB -> TV 67, -9.9 dB -> TV 67.
        assertEquals(50, CastVolumeMath.airPlayDbToTvPercent(-15.0))
        assertEquals(67, CastVolumeMath.airPlayDbToTvPercent(-10.0))
        assertEquals(67, CastVolumeMath.airPlayDbToTvPercent(-9.9))
        assertEquals(0, CastVolumeMath.airPlayDbToTvPercent(-144.0))
        assertEquals(100, CastVolumeMath.airPlayDbToTvPercent(0.0))
        assertEquals(0, CastVolumeMath.airPlayDbToTvPercent(Double.NaN))
    }

    @Test
    fun `phone percent maps back to valid AirPlay dB values`() {
        assertEquals(-15.0, CastVolumeMath.airPlayDbForTvPercent(50), 0.0001)
        assertEquals(-29.7, CastVolumeMath.airPlayDbForTvPercent(1), 0.0001)
        assertEquals(0.0, CastVolumeMath.airPlayDbForTvPercent(100), 0.0001)
        assertEquals(-144.0, CastVolumeMath.airPlayDbForTvPercent(0), 0.0001)
        // Values the receiver's setLevel() accepts: -30..0 or -144.
        for (p in 1..100) {
            val db = CastVolumeMath.airPlayDbForTvPercent(p)
            require(db in -30.0..0.0) { "percent $p produced $db dB" }
        }
    }

    @Test
    fun `chromecast receiver level is a 0 to 1 fraction`() {
        assertEquals(0.0, CastVolumeMath.castLevelForTvPercent(0), 0.0001)
        assertEquals(0.5, CastVolumeMath.castLevelForTvPercent(50), 0.0001)
        assertEquals(1.0, CastVolumeMath.castLevelForTvPercent(150), 0.0001)
    }

    @Test
    fun `a stuck STREAM_MUSIC write is retried once, but lag when already there is not`() {
        // Vivo round-5 log: wanted 3, phone stayed 12 -> retry with FLAG_SHOW_UI.
        assertTrue(PhoneVolumeWrite.shouldRetry(before = 12, target = 3, observed = 12))
        // Any other unchanged read-back is also worth one retry.
        assertTrue(PhoneVolumeWrite.shouldRetry(before = 12, target = 3, observed = 10))
        // The first write stuck: nothing to retry.
        assertFalse(PhoneVolumeWrite.shouldRetry(before = 12, target = 3, observed = 3))
        // Already at the target before the write: a stale read is only lag.
        assertFalse(PhoneVolumeWrite.shouldRetry(before = 3, target = 3, observed = 2))
    }
}
