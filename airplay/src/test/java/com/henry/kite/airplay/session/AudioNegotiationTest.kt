package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.plistDict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * Pins the AAC-ELD-only mirroring audio policy: LG/Roku-class feature bits map
 * to the AAC-ELD screenStream bit, ALAC is never selectable or negotiated, and
 * receivers that do not advertise AAC-ELD simply get no audio policy fallback.
 */
class AudioNegotiationTest {

    private val lgFeatures = FeatureFlags(0x38bcf46007f8ad0L)

    private fun receiver(features: FeatureFlags, model: String = "OLED55C4PUA") = AirPlayReceiver(
        name = "[LG] webOS TV",
        address = InetAddress.getLoopbackAddress(),
        port = 7000,
        deviceId = "AA:BB:CC:DD:EE:FF",
        model = model,
        sourceVersion = "377.40.00",
        publicIdentifier = null,
        publicKeyHex = null,
        features = features,
    )

    private fun lgInfo(): PlistValue.Dict = PlistValue.Dict(
        mapOf(
            "model" to PlistValue.Str("OLED55C4PUA"),
            "manufacturer" to PlistValue.Str("LG"),
            "volumeControlType" to PlistValue.Integer(3),
            "sourceVersion" to PlistValue.Str("377.40.00"),
        ),
    )

    @Test
    fun `LG feature bits synthesize the doubletake screenStream mask`() {
        // Feature bits 18..21 = PCM, ALAC, AAC-LC, AAC-ELD.
        assertTrue(lgFeatures.receivesAudioPcm)
        assertTrue(lgFeatures.receivesAudioAlac)
        assertTrue(lgFeatures.receivesAudioAacLc)
        assertTrue(lgFeatures.receivesAudioAacEld)
        assertEquals(0x1440800L, screenAudioFormatMaskFromFeatures(lgFeatures))
        // No supportedFormats on LG /info, so the mask comes from the bits.
        assertEquals(0x1440800L, screenAudioFormatMask(lgInfo(), lgFeatures))
        assertTrue(receiverSupportsAacEld(lgInfo(), lgFeatures))
    }

    @Test
    fun `supportedFormats screenStream wins over feature bits`() {
        val alacOnly = plistDict {
            dict("supportedFormats") { "screenStream" to 0x40000L }
        }
        // Advertises ALAC only, even though LG's feature bits include ELD.
        assertEquals(0x40000L, screenAudioFormatMask(alacOnly, lgFeatures))
        assertFalse(receiverSupportsAacEld(alacOnly, lgFeatures))

        val eldOnly = plistDict {
            dict("supportedFormats") { "screenStream" to 0x1000000L }
        }
        assertEquals(0x1000000L, screenAudioFormatMask(eldOnly, lgFeatures))
        assertTrue(receiverSupportsAacEld(eldOnly, lgFeatures))
    }

    @Test
    fun `receivers without an AAC-ELD claim are not treated as ELD-capable`() {
        // Unknown audio mask: no ALAC default anymore, so not ELD-capable.
        assertFalse(receiverSupportsAacEld(lgInfo(), FeatureFlags(0L)))
        // ALAC-only feature bits: still not ELD-capable.
        val alacOnlyFeatures = FeatureFlags((1L shl 19) or (1L shl 18))
        assertFalse(receiverSupportsAacEld(lgInfo(), alacOnlyFeatures))
    }

    @Test
    fun `AAC-ELD is the only mirroring audio codec left`() {
        assertEquals(listOf(MirrorAudioCodec.AAC_ELD), MirrorAudioCodec.entries)
        assertEquals(8, MirrorAudioCodec.AAC_ELD.compressionType)
        assertEquals(480, MirrorAudioCodec.AAC_ELD.samplesPerFrame)
        assertEquals(1L shl 24, MirrorAudioCodec.AAC_ELD.formatMask)
    }

    @Test
    fun `third-party TV preserves its reported volume and never invents one`() {
        val lg = receiver(lgFeatures)
        // GET_PARAMETER gave a real level: preserve it, do not re-send.
        val valid = initialReceiverLevel(lg, lgInfo(), -20.1)
        assertEquals(-20.1, valid.db!!, 0.0001)
        assertFalse(valid.send)

        // GET_PARAMETER failed: unknown, so leave the TV alone (null level).
        val unknown = initialReceiverLevel(lg, lgInfo(), null)
        assertNull(unknown.db)
        assertFalse(unknown.send)

        // An invalid positive value must not be "corrected" to -20 dB on a TV.
        val invalid = initialReceiverLevel(lg, lgInfo(), 3.0)
        assertNull(invalid.db)
        assertFalse(invalid.send)

        // Explicit mute is still honoured.
        val muted = initialReceiverLevel(lg, lgInfo(), -144.0)
        assertEquals(-144.0, muted.db!!, 0.0001)
        assertTrue(muted.send)
    }

    @Test
    fun `LG event-channel volume command maps the TV fraction to percent`() {
        // Captured live after a TV remote press and after SET_PARAMETER:
        // {volume: 0.32, isMuted: false, type: sendMediaRemoteCommand, value: dvlc}
        val remote = plistDict {
            "volume" to 0.32
            "isMuted" to false
            "type" to "sendMediaRemoteCommand"
            "value" to "dvlc"
        }
        assertEquals(32, receiverVolumeEventPercent(remote))
        assertEquals(31, receiverVolumeEventPercent(plistDict { "volume" to 0.31; "isMuted" to false }))
        assertEquals(50, receiverVolumeEventPercent(plistDict { "volume" to 0.5; "isMuted" to false }))
        assertEquals(0, receiverVolumeEventPercent(plistDict { "volume" to 0.5; "isMuted" to true }))
        assertEquals(100, receiverVolumeEventPercent(plistDict { "volume" to 1.4; "isMuted" to false }))
        assertNull(receiverVolumeEventPercent(plistDict { "type" to "sendMediaRemoteCommand" }))
        assertNull(receiverVolumeEventPercent(plistDict { "volume" to Double.NaN }))
    }

    @Test
    fun `generic and Apple receivers keep doubletake's initial-volume corrections`() {
        val generic = receiver(FeatureFlags(0L), model = "SomeReceiver")
        val missing = initialReceiverLevel(generic, null, null)
        assertEquals(-20.0, missing.db!!, 0.0001)
        assertTrue(missing.send)

        val loud = initialReceiverLevel(generic, null, 0.0)
        assertEquals(-20.0, loud.db!!, 0.0001)
        assertTrue(loud.send)

        val appleTv = receiver(FeatureFlags(0L), model = "AppleTV11,1")
        val quiet = initialReceiverLevel(appleTv, null, -30.5)
        assertEquals(-27.0, quiet.db!!, 0.0001)
        assertTrue(quiet.send)
    }
}
