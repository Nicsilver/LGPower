package com.henry.kite.airplay.session

/**
 * Rewrites H.264/HEVC parameter-set VUI so the bitstream is tagged as
 * full-range BT.709 (0-255), matching what AirPlay receivers expect.
 *
 * LG's AirPlay receiver treats mirroring video as full-range: a limited-range
 * stream (the Android encoder default) arrives with lifted blacks and muted
 * colour. The encoder is also asked for full range through MediaFormat's
 * color-range/color-standard/color-transfer keys; these patchers are the
 * safety net for vendor encoders that encode 0-255 but still write
 * video_full_range_flag = 0 into the SPS (observed on MediaTek encoders).
 *
 * Both functions leave the input untouched when the SPS cannot be parsed, so a
 * future codec profile cannot break the cast.
 */

/** H.264: sets video_full_range_flag = 1 in an SPS NAL unit (no start code). */
fun h264SpsFullRange(sps: ByteArray): ByteArray {
    if (sps.size < 5) return sps
    return try {
        val rbsp = nalUnescape(sps)
        val body = rbsp.copyOfRange(1, rbsp.size)
        val bits = BitReader(body)
        skipH264ToVuiFlag(bits)
        val stop = lastOneBit(body, body.size * 8 - 1, bits.pos)
        if (stop < 0) return sps
        val head = bitsOf(body, 0, bits.pos)
        val rewritten: String
        if (bits.u(1) == 0) {
            // No VUI: insert a minimal one carrying only the video signal type.
            rewritten = head + "1" + "0" + "0" + "1" + "101" + "1" + "0" + "000000"
        } else {
            if (bits.u(1) == 1 && bits.u(8) == 255) bits.u(32)
            if (bits.u(1) == 1) bits.u(1)
            if (bits.u(1) == 1) {
                bits.u(3)
                val cut = bits.pos
                rewritten = bitsOf(body, 0, cut) + "1" + bitsOf(body, cut + 1, stop)
            } else {
                val cut = bits.pos
                rewritten = bitsOf(body, 0, cut - 1) + "1" + "101" + "1" + "0" +
                    bitsOf(body, cut, stop)
            }
        }
        val total = rewritten.length + 1
        val padded = rewritten + "1" + "0".repeat((8 - total % 8) % 8)
        sps.copyOfRange(0, 1) + nalEscape(stringToBytes(padded))
    } catch (_: Exception) {
        sps
    }
}

/** HEVC: sets video_full_range_flag = 1 in an SPS NAL unit (no start code). */
fun hevcSpsFullRange(sps: ByteArray): ByteArray {
    if (sps.size < 8) return sps
    return try {
        val rbsp = nalUnescape(sps)
        if (rbsp.size < 4) return sps
        val body = rbsp.copyOfRange(2, rbsp.size)
        val bitStart = parseHevcSpsToVui(body)
        val vuiPos = bitStart.pos
        val vuiFlag = bitStart.vui
        val bodyBits = body.size * 8
        val updated: String = if (vuiFlag == 0) {
            val insert = "1" + "0" + "0" + "1" + "101" + "1" + "0" + "0" + "0" + "0" + "0" + "0" + "0"
            bitsOf(body, 0, vuiPos) + insert + bitsOf(body, vuiPos + 1, bodyBits)
        } else {
            var p = vuiPos + 1
            val aspect = bitAt(body, p++)
            if (aspect == 1) {
                var idc = 0
                repeat(8) { idc = (idc shl 1) or bitAt(body, p++) }
                if (idc == 255) p += 32
            }
            val overscan = bitAt(body, p++)
            if (overscan == 1) p++
            val signalPos = p
            val signal = bitAt(body, p++)
            if (signal == 1) {
                p += 3
                val fullPos = p
                val full = bitAt(body, p++)
                val colourDesc = bitAt(body, p++)
                if (full == 1) return sps
                if (colourDesc == 1) p += 24
                bitsOf(body, 0, fullPos) + "1" + bitsOf(body, fullPos + 1, bodyBits)
            } else {
                val insert = "1" + "101" + "1" + "0"
                bitsOf(body, 0, signalPos) + insert + bitsOf(body, signalPos + 1, bodyBits)
            }
        }
        val padded = updated + if (updated.length % 8 == 0) "" else "0".repeat(8 - updated.length % 8)
        sps.copyOfRange(0, 2) + nalEscape(stringToBytes(padded))
    } catch (_: Exception) {
        sps
    }
}

/** Patches an H.264 Annex-B access unit's in-band SPS, if it has one. */
fun patchH264AccessUnitFullRange(annexB: ByteArray): ByteArray {
    val units = NaluRepacker.splitAnnexB(annexB)
    if (units.none { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }) return annexB
    val out = java.io.ByteArrayOutputStream(annexB.size + 8)
    for (unit in units) {
        if (unit.isEmpty()) continue
        val patched = if ((unit[0].toInt() and 0x1F) == 7) h264SpsFullRange(unit) else unit
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(patched)
    }
    return out.toByteArray()
}

/** Patches the SPS inside a VPS+SPS+PPS Annex-B HEVC configuration blob. */
fun patchHevcConfigFullRange(config: ByteArray): ByteArray {
    val units = NaluRepacker.splitAnnexB(config)
    if (units.none { it.size >= 2 && ((it[0].toInt() ushr 1) and 0x3F) == 33 }) return config
    val out = java.io.ByteArrayOutputStream(config.size + 8)
    for (unit in units) {
        if (unit.isEmpty()) continue
        val patched = if (unit.size >= 2 && ((unit[0].toInt() ushr 1) and 0x3F) == 33) {
            hevcSpsFullRange(unit)
        } else {
            unit
        }
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(patched)
    }
    return out.toByteArray()
}

// ---- H.264 SPS syntax ----------------------------------------------------------------

private class BitReader(private val data: ByteArray) {
    var pos: Int = 0

    fun u(count: Int): Int {
        var value = 0
        repeat(count) {
            if (pos >= data.size * 8) throw IllegalArgumentException("SPS too short")
            value = (value shl 1) or bitAt(data, pos)
            pos++
        }
        return value
    }

    fun ue(): Int {
        var zeros = 0
        while (u(1) == 0) {
            zeros++
            if (zeros > 31) throw IllegalArgumentException("bad exp-golomb")
        }
        return (1 shl zeros) - 1 + u(zeros)
    }

    fun se(): Int {
        val k = ue()
        return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
    }
}

private fun skipH264ToVuiFlag(r: BitReader) {
    val profile = r.u(8)
    r.u(16)
    r.ue()
    if (profile in HIGH_PROFILES) {
        val chroma = r.ue()
        if (chroma == 3) r.u(1)
        r.ue()
        r.ue()
        r.u(1)
        if (r.u(1) == 1) {
            for (i in 0 until if (chroma == 3) 12 else 8) {
                if (r.u(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
            }
        }
    }
    r.ue()
    when (r.ue()) {
        0 -> r.ue()
        1 -> {
            r.u(1)
            r.se()
            r.se()
            repeat(r.ue()) { r.se() }
        }
    }
    r.ue()
    r.u(1)
    r.ue()
    r.ue()
    if (r.u(1) == 0) r.u(1)
    r.u(1)
    if (r.u(1) == 1) repeat(4) { r.ue() }
}

private fun skipScalingList(r: BitReader, size: Int) {
    var last = 8
    var next = 8
    repeat(size) {
        if (next != 0) next = (last + r.se()) % 256
        last = if (next != 0) next else last
    }
}

private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

// ---- HEVC SPS syntax ----------------------------------------------------------------

private class HevcSpsVui(val pos: Int, val vui: Int)

private fun parseHevcSpsToVui(body: ByteArray): HevcSpsVui {
    val b = BitReader(body)
    b.u(4) // sps_video_parameter_set_id
    val maxSubLayers = b.u(3) // sps_max_sub_layers_minus1
    b.u(1) // sps_temporal_id_nesting_flag
    // profile_tier_level(1, maxSubLayers)
    b.u(2)
    b.u(1)
    b.u(5)
    b.u(32)
    b.u(1)
    b.u(1)
    b.u(1)
    b.u(1)
    b.u(43)
    b.u(1)
    b.u(8)
    val subProfile = BooleanArray(maxSubLayers)
    val subLevel = BooleanArray(maxSubLayers)
    for (i in 0 until maxSubLayers) {
        subProfile[i] = b.u(1) == 1
        subLevel[i] = b.u(1) == 1
    }
    if (maxSubLayers > 0) for (i in maxSubLayers until 8) b.u(2)
    for (i in 0 until maxSubLayers) {
        if (subProfile[i]) {
            b.u(2); b.u(1); b.u(5); b.u(32); b.u(1); b.u(1); b.u(1); b.u(1); b.u(43); b.u(1)
        }
        if (subLevel[i]) b.u(8)
    }
    b.ue() // sps_seq_parameter_set_id
    val chroma = b.ue()
    if (chroma == 3) b.u(1)
    b.ue() // pic_width_in_luma_samples
    b.ue() // pic_height_in_luma_samples
    if (b.u(1) == 1) repeat(4) { b.ue() } // conformance window
    b.ue() // bit_depth_luma_minus8
    b.ue() // bit_depth_chroma_minus8
    val log2MaxPocLsbMinus4 = b.ue()
    val orderingPresent = b.u(1) == 1
    val start = if (orderingPresent) 0 else maxSubLayers
    for (i in start..maxSubLayers) {
        b.ue()
        b.ue()
        b.ue()
    }
    repeat(6) { b.ue() }
    if (b.u(1) == 1 && b.u(1) == 1) {
        throw IllegalArgumentException("scaling list unsupported")
    }
    b.u(1) // amp_enabled_flag
    b.u(1) // sample_adaptive_offset_enabled_flag
    if (b.u(1) == 1) { // pcm_enabled_flag
        b.u(4); b.u(4); b.ue(); b.ue(); b.u(1)
    }
    val numShortTerm = b.ue()
    for (index in 0 until numShortTerm) {
        if (index != 0 && b.u(1) == 1) {
            throw IllegalArgumentException("inter RPS unsupported")
        }
        val negative = b.ue()
        val positive = b.ue()
        repeat(negative) { b.ue(); b.u(1) }
        repeat(positive) { b.ue(); b.u(1) }
    }
    if (b.u(1) == 1) { // long_term_ref_pics_present_flag
        repeat(b.ue()) { b.u(log2MaxPocLsbMinus4 + 4); b.u(1) }
    }
    b.u(1) // sps_temporal_mvp_enabled_flag
    b.u(1) // strong_intra_smoothing_enabled_flag
    val vuiPos = b.pos
    val vui = b.u(1)
    return HevcSpsVui(vuiPos, vui)
}

// ---- bit helpers --------------------------------------------------------------------

private fun bitAt(data: ByteArray, bit: Int): Int =
    (data[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1

private fun bitsOf(data: ByteArray, from: Int, toExclusive: Int): String {
    if (toExclusive <= from) return ""
    val out = StringBuilder(toExclusive - from)
    for (i in from until toExclusive) out.append(bitAt(data, i))
    return out.toString()
}

private fun lastOneBit(data: ByteArray, from: Int, min: Int): Int {
    var i = from
    while (i >= min && bitAt(data, i) == 0) i--
    return i
}

private fun stringToBytes(bits: String): ByteArray {
    require(bits.length % 8 == 0)
    val out = ByteArray(bits.length / 8)
    for (i in out.indices) {
        var v = 0
        for (j in 0 until 8) v = (v shl 1) or (bits[i * 8 + j] - '0')
        out[i] = v.toByte()
    }
    return out
}

/** Removes emulation-prevention bytes (00 00 03) from an RBSP. */
private fun nalUnescape(nal: ByteArray): ByteArray {
    val out = ByteArray(nal.size)
    var written = 0
    var zeros = 0
    for (b in nal) {
        if (zeros >= 2 && b == 3.toByte()) {
            zeros = 0
            continue
        }
        out[written++] = b
        zeros = if (b == 0.toByte()) zeros + 1 else 0
    }
    return out.copyOf(written)
}

/** Reinserts emulation-prevention bytes (00 00 03) into an RBSP. */
private fun nalEscape(rbsp: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream(rbsp.size + 8)
    var zeros = 0
    for (b in rbsp) {
        if (zeros >= 2 && (b.toInt() and 0xFF) <= 3) {
            out.write(3)
            zeros = 0
        }
        out.write(b.toInt() and 0xFF)
        zeros = if (b == 0.toByte()) zeros + 1 else 0
    }
    return out.toByteArray()
}
