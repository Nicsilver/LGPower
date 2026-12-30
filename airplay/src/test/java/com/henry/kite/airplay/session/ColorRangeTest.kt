package com.henry.kite.airplay.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorRangeTest {

    @Test
    fun h264BaselineSpsWithVuiButNoSignalTypeGetsFullRangeVui() {
        // 1280x720 Constrained Baseline SPS: VUI present, video_signal_type absent.
        val input = hex("6742c01fda014016ec0440000003004000000f03c60ca8")
        val expected = hex("6742c01fda014016ec05b2000003000200000300781e306540")
        assertArrayEquals(expected, h264SpsFullRange(input))
        // Already full-range -> unchanged (idempotent).
        assertArrayEquals(expected, h264SpsFullRange(expected))
    }

    @Test
    fun h264MainSpsWithSignalTypeFlipsFullRangeBit() {
        // Main profile SPS from a 1080p60 stream; video_signal_type present and limited.
        val input = hex("674d402ada01e0089f97016a02020280000003008000003c078c1950")
        val expected = hex("674d402ada01e0089f97016e02020280000003008000003c078c1950")
        assertArrayEquals(expected, h264SpsFullRange(input))
        assertArrayEquals(expected, h264SpsFullRange(expected))
    }

    @Test
    fun hevcSpsFlipsFullRangeBit() {
        // 1080p HEVC Main SPS from a limited-range ffmpeg stream.
        val input = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05a808080820000003002000000303c1")
        val expected = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05b808080820000003002000000303c1")
        assertArrayEquals(expected, hevcSpsFullRange(input))
        assertArrayEquals(expected, hevcSpsFullRange(expected))
    }

    @Test
    fun hevcSpsFromOlderStreamGetsFullRange() {
        // 2800x1260 HEVC SPS without colour description.
        val input = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05a020000003002000000303c1")
        val patched = hevcSpsFullRange(input)
        assertTrue(patched.size >= input.size)
        assertEquals("4201", patched.copyOfRange(0, 2).joinToString("") { "%02x".format(it) })
        // Patching the already-patched SPS changes nothing.
        assertArrayEquals(patched, hevcSpsFullRange(patched))
    }

    @Test
    fun malformedSpsIsLeftAlone() {
        val junk = byteArrayOf(0x67, 0x00, 0x01)
        assertSame(junk, h264SpsFullRange(junk))
        val hevcJunk = byteArrayOf(0x42, 0x01, 0x00, 0x01)
        assertSame(hevcJunk, hevcSpsFullRange(hevcJunk))
    }

    @Test
    fun hevcConfigPatcherOnlyChangesSpsAndKeepsParameterSets() {
        val vps = hex("40010c01ffff016000000300900000030000030078a003c0")
        val sps = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05a808080820000003002000000303c1")
        val pps = hex("4401c0f2f0")
        fun annex(vararg units: ByteArray): ByteArray =
            units.fold(ByteArray(0)) { acc, unit -> acc + byteArrayOf(0, 0, 0, 1) + unit }
        val config = annex(vps, sps, pps)
        val patched = patchHevcConfigFullRange(config)
        val units = NaluRepacker.splitAnnexB(patched)
        assertEquals(3, units.size)
        assertArrayEquals(vps, units[0])
        assertArrayEquals(hevcSpsFullRange(sps), units[1])
        assertArrayEquals(pps, units[2])
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
