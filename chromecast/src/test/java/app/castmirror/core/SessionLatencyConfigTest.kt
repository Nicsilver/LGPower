package app.castmirror.core

import app.castmirror.core.cast.streaming.messages.OfferBuilder
import app.castmirror.core.cast.streaming.messages.OfferProfile
import app.castmirror.core.cast.streaming.messages.Resolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the startup and offer-delay knobs added for the Chromecast latency work.
 */
class SessionLatencyConfigTest {

    private fun rung() = LaunchRung(
        CastAppIds.ANDROID_MIRRORING_AUDIO_VIDEO,
        OfferProfile.GMS_SYSTEM_MIRRORING,
    )

    @Test
    fun singleRungLadderNeverProbesAppAvailabilityEvenWhenEnabled() {
        val config = SessionConfig(
            launchLadder = listOf(rung()),
            probeAppAvailability = true,
        )
        assertFalse(SessionController.shouldProbeAppAvailability(config))
    }

    @Test
    fun multiRungLadderStillHonoursTheProbeFlag() {
        val ladder = listOf(
            rung(),
            LaunchRung(CastAppIds.CAST_STREAMING_AUDIO_VIDEO, OfferProfile.OPENSCREEN_CHROME),
        )
        assertTrue(
            SessionController.shouldProbeAppAvailability(
                SessionConfig(launchLadder = ladder, probeAppAvailability = true),
            ),
        )
        assertFalse(
            SessionController.shouldProbeAppAvailability(
                SessionConfig(launchLadder = ladder, probeAppAvailability = false),
            ),
        )
    }

    @Test
    fun gmsDefaultDoesNotProbe() {
        assertFalse(SessionConfig().probeAppAvailability)
        assertFalse(SessionController.shouldProbeAppAvailability(SessionConfig()))
    }

    @Test
    fun launchStatusPollBudgetKeepsTheSameFallbackWindow() {
        // 5 x 300 ms before; 10 x 150 ms now, but the first recheck happens 150 ms sooner.
        assertEquals(1_500L, SessionController.LAUNCH_STATUS_POLLS * SessionController.LAUNCH_STATUS_POLL_INTERVAL_MS)
        assertEquals(150L, SessionController.LAUNCH_STATUS_POLL_INTERVAL_MS)
    }

    @Test
    fun startupTimingIsUnsetBeforeStart() {
        val controller = SessionController(host = "127.0.0.1", frameSourceProvider = { error("unused") })
        val timing = controller.startupTiming()
        assertEquals(-1L, timing.connectMs)
        assertEquals(-1L, timing.availabilityProbeMs)
        assertEquals(-1L, timing.launchRequestMs)
        assertEquals(-1L, timing.launchMs)
        assertEquals(-1L, timing.negotiateRequestMs)
        assertEquals(-1L, timing.negotiateMs)
        assertEquals(-1L, timing.streamingMs)
        assertEquals(-1L, timing.firstFeedbackMs)
        assertEquals(0L, timing.backpressureStalls)
        assertEquals(0L, timing.backpressureWaitMs)
        assertEquals(0L, timing.feedbackCount)
    }

    @Test
    fun gmsProfileDefaultsTo100msTargetDelay() {
        assertEquals(100, OfferProfile.GMS_SYSTEM_MIRRORING.targetDelayMs)
    }

    @Test
    fun targetDelayOverrideReachesEveryGmsOfferStreamAndStoreTime() {
        // ChromecastService offers 40 ms (down from GMS's 100 ms) to cut receiver buffering; the
        // one override must reach audio, video and storeTime together or the streams desync.
        val targetDelayMs = 40
        assertTrue(targetDelayMs in StreamingConstants.MIN_TARGET_DELAY_MS..StreamingConstants.MAX_TARGET_DELAY_MS)
        val offer = OfferBuilder.build(
            profile = OfferProfile.GMS_SYSTEM_MIRRORING,
            videoCodecs = listOf("h264"),
            audioCodecs = listOf("aac"),
            resolutions = listOf(Resolution(1920, 1080)),
            targetDelayMs = targetDelayMs,
        )
        assertEquals(2, offer.streams.size)
        for (stream in offer.streams) {
            assertEquals(targetDelayMs, stream.common.targetDelayMs)
            assertEquals(targetDelayMs, stream.common.storeTimeMs)
        }
        // The adaptive-playout-delay extension is still offered; only the initial delay changes.
        assertEquals(listOf("adaptive_playout_delay"), offer.streams[0].common.rtpExtensions)
    }
}
