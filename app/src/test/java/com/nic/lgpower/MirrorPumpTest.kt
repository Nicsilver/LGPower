package com.nic.lgpower

import com.henry.kite.airplay.session.ReceiverVideoCapabilities
import com.henry.kite.airplay.session.VideoCanvas
import com.henry.kite.capture.VideoFormat
import com.nic.lgpower.cast.MirrorVideoCapture
import com.nic.lgpower.cast.VideoSendRate
import com.nic.lgpower.cast.selectMirrorVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the 60 fps AirPlay send-rate adaptation and frame-rate propagation. */
class MirrorPumpTest {

    @Test
    fun `60 fps send rate starts at 60 and stays there on a healthy link`() {
        val rate = VideoSendRate(nominalRate = 16_000_000, frameRate = 60)
        assertEquals(60, rate.framesPerSecond)
        var changed: Int? = null
        repeat(150) { changed = rate.afterWrite(4_000_000) ?: changed }
        assertEquals(60, rate.framesPerSecond)
        assertEquals(null, changed)
    }

    @Test
    fun `a slow link backs off bitrate and frame rate, then recovers to 60`() {
        val rate = VideoSendRate(nominalRate = 16_000_000, frameRate = 60)
        var changed: Int? = null
        // 30 ms per frame is slower than 60 fps (16.7 ms budget).
        repeat(30) { rate.afterWrite(30_000_000)?.let { changed = it } }

        assertNotNull(changed)
        assertTrue("bitrate should back off", changed!! < 16_000_000)
        assertTrue("frame rate should back off from 60", rate.framesPerSecond < 60)

        // Once the link is healthy again the rate recovers to the 60 fps nominal.
        repeat(3_000) { rate.afterWrite(1_000_000) }
        assertEquals(60, rate.framesPerSecond)
    }

    @Test
    fun `quality selection keeps 60 fps for 1080p AVC`() {
        val requested = VideoFormat.forDisplay(
            displayWidth = 2800,
            displayHeight = 1260,
            maxLongEdge = 3840,
            frameRate = 60,
            bitRate = 16_000_000,
        )
        assertEquals(60, requested.frameRate)
        assertEquals(2800, requested.width)
        // Existing encoder-alignment policy rounds 1260 down to a multiple of 16.
        assertEquals(1248, requested.height)

        val caps = ReceiverVideoCapabilities(
            avc = VideoCanvas(1920, 1080),
            hevc = null,
        )
        val capture: MirrorVideoCapture = selectMirrorVideo(requested, caps, bitRateOverride = 16_000_000)
        assertFalse(capture.hevc)
        assertEquals(1920, capture.format.width)
        assertEquals(848, capture.format.height)
        assertEquals(60, capture.format.frameRate)
        assertEquals(16_000_000, capture.format.bitRate)
    }

    @Test
    fun `native 2800x1260 request stays at 60 fps and 1080p quality keeps 60 fps`() {
        val requested = VideoFormat.forDisplay(
            displayWidth = 2800,
            displayHeight = 1260,
            maxLongEdge = 3840,
            frameRate = 60,
            bitRate = 16_000_000,
        )
        // 20:9 phone raster: 1260 rounds to the 16-aligned 1248; width stays 2800.
        assertEquals("2800x1248@60", "${requested.width}x${requested.height}@${requested.frameRate}")
        assertEquals(16_000_000, requested.bitRate)

        val quality1080 = VideoFormat.forDisplay(
            displayWidth = 2800,
            displayHeight = 1260,
            maxLongEdge = 1920,
            frameRate = 60,
            bitRate = 12_000_000,
        )
        assertEquals("1920x864@60", "${quality1080.width}x${quality1080.height}@${quality1080.frameRate}")
        assertEquals(12_000_000, quality1080.bitRate)
    }
}
