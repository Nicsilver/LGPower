package com.henry.kite.airplay.session

import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asInt
import com.henry.kite.airplay.plist.asLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins every mirroring audio descriptor to AAC-ELD only (ct=8, 480 samples,
 * audioFormat bit 24, 44.1 kHz stereo). ALAC (ct=2, 352 samples, bit 18) is no
 * longer negotiated; descriptor builders reject the dead ALAC enum explicitly.
 */
class AudioCodecSetupTest {

    @Test
    fun `legacy HAP audio descriptor defaults to AAC-ELD`() {
        val request = ModernSetupRequests.hapAudioSetup(
            streamConnectionId = 7L,
            shk = ByteArray(32) { it.toByte() },
            controlPort = 6001,
            uri = "rtsp://127.0.0.1:7000/1",
        )
        val stream = descriptor(request.body!!)
        assertEquals(96, stream?.get("type").asInt())
        assertEquals(8, stream?.get("ct").asInt())
        assertEquals(480, stream?.get("spf").asInt())
        assertEquals(44_100, stream?.get("sr").asInt())
        assertEquals(1L shl 24, stream?.get("audioFormat").asLong())
        assertEquals(6001, stream?.get("controlPort").asInt())
    }

    @Test
    fun `modern audio descriptor defaults to AAC-ELD`() {
        val request = ModernSetupRequests.modernAudioSetup(
            streamConnectionId = 7L,
            shk = ByteArray(32) { it.toByte() },
            controlPort = 6001,
            uri = "rtsp://127.0.0.1:7000/1",
        )
        val stream = descriptor(request.body!!)
        assertEquals(8, stream?.get("ct").asInt())
        assertEquals(480, stream?.get("spf").asInt())
        assertEquals(44_100, stream?.get("sr").asInt())
        assertEquals(1L shl 24, stream?.get("audioFormat").asLong())
    }

    @Test
    fun `legacy FairPlay audio descriptor is AAC-ELD too`() {
        val request = SetupRequests.audioStreamSetup(
            deviceId = "02:00:00:00:00:01",
            sessionUuid = "session",
            streamConnectionId = 7L,
            controlPort = 6001,
        )
        val stream = descriptor(request.body!!)
        assertEquals(96, stream?.get("type").asInt())
        assertEquals(8, stream?.get("ct").asInt())
        assertEquals(480, stream?.get("spf").asInt())
        assertEquals(1L shl 24, stream?.get("audioFormat").asLong())
    }

    @Test
    fun `AAC-ELD is the only mirroring audio codec left`() {
        assertEquals(listOf(MirrorAudioCodec.AAC_ELD), MirrorAudioCodec.entries)
        assertEquals(8, MirrorAudioCodec.AAC_ELD.compressionType)
        assertEquals(480, MirrorAudioCodec.AAC_ELD.samplesPerFrame)
        assertEquals(1L shl 24, MirrorAudioCodec.AAC_ELD.formatMask)
    }

    private fun descriptor(body: ByteArray) =
        BinaryPlistReader.read(body).asDict()?.get("streams").asArray()?.single().asDict()
}
