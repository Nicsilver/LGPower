package com.nic.lgpower.cast

import app.castmirror.core.cast.streaming.Sender
import app.castmirror.core.cast.streaming.messages.OfferProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the playout delay Chromecast mirroring offers to the receiver.
 *
 * GMS's system-mirroring preset is 100 ms. The G4's built-in receiver was probed with real
 * 1080p60 H.264 + AAC-LC media at offered 100/60/40 ms (and a separate 17 Mbps fixture at
 * 40/60/30 ms) and reported `receiverPlayout` equal to the offer on both streams every time; the
 * 60/40/30 ms streams decoded with 0 errMbs (one startup underrun while the decoder opened).
 * 40 ms is the default: it is the lowest offer with a positive sender margin at 60 fps (two
 * frames are 33 ms, now the in-flight floor in [Sender.inFlightBudgetMs]).
 */
class ChromecastLatencyTest {

    @Test
    fun `chromecast offers a lower playout delay than GMS with safe margin`() {
        val offered = ChromecastService.TARGET_PLAYOUT_DELAY_MS
        assertEquals(40, offered)
        assertTrue(
            "must stay below GMS's 100 ms default",
            offered < OfferProfile.GMS_SYSTEM_MIRRORING.targetDelayMs,
        )
        assertTrue(
            "40 ms is the lowest value verified honoured by the G4 with a positive sender margin",
            offered >= 40,
        )
    }

    @Test
    fun `sender in-flight budget fits inside the offered playout window`() {
        val offered = ChromecastService.TARGET_PLAYOUT_DELAY_MS
        val budget = Sender.inFlightBudgetMs(offered, roundTripTimeMs = 5)
        assertEquals("two 60 fps frames", 33L, budget)
        assertTrue(
            "the sender must not hold more media in flight than the receiver's playout window",
            budget < offered,
        )
        // GMS's 100 ms default keeps the historical 66 ms ceiling.
        assertEquals(66L, Sender.inFlightBudgetMs(100, roundTripTimeMs = 5))
    }
}
