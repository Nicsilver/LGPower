package com.nic.lgpower

import com.nic.lgpower.cast.buildHevcConfig
import com.nic.lgpower.cast.stripHevcAccessUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Pins the HEVC parameter-set assembly used for AirPlay's hvc1/hvcC config. */
class HevcConfigAssembleTest {
    // First byte of an HEVC NAL header: forbidden(1)=0, type(6), layer(6)=0...
    private val vps = byteArrayOf(0x40, 0x01, 0x0c, 0x01)
    private val sps = byteArrayOf(0x42, 0x01, 0x01, 0x01)
    private val pps = byteArrayOf(0x44, 0x01, 0xc1.toByte(), 0x72)

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    @Test
    fun `complete annex-b config is rebuilt in vps-sps-pps order`() {
        val input = annexB(sps, vps, pps)
        assertArrayEquals(annexB(vps, sps, pps), buildHevcConfig(input))
    }

    @Test
    fun `fragmented codec-config buffers accumulate until all three sets arrive`() {
        assertNull(buildHevcConfig(annexB(vps)))
        assertNull(buildHevcConfig(annexB(vps, sps)))
        assertArrayEquals(annexB(vps, sps, pps), buildHevcConfig(annexB(vps, sps, pps)))
    }

    @Test
    fun `access unit keeps slice and sei but drops vps sps pps and aud`() {
        val aud = byteArrayOf(0x46, 0x01, 0x50) // type 35
        val sei = byteArrayOf(0x4e, 0x01, 0x05, 0x00) // type 39
        val idr = byteArrayOf(0x28, 0x01, 0xaf.toByte(), 0x08) // type 20
        val input = annexB(vps, sps, pps, aud, sei, idr)
        val out = checkNotNull(stripHevcAccessUnit(input))
        assertArrayEquals(annexB(sei, idr), out)
        // A config-only buffer has no VCL unit and must be rejected as a frame.
        assertNull(stripHevcAccessUnit(annexB(vps, sps, pps)))
    }

    @Test
    fun `length-prefixed config is accepted too`() {
        val avcc = ByteArrayOutputStream()
        for (nal in listOf(vps, sps, pps)) {
            val len = nal.size
            avcc.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
            avcc.write(nal)
        }
        assertArrayEquals(annexB(vps, sps, pps), buildHevcConfig(avcc.toByteArray()))
    }
}
