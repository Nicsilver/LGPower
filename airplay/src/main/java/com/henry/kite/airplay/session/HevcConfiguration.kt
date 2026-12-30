package com.henry.kite.airplay.session

import java.nio.ByteBuffer

/** doubletake buildHEVCSampleDescription. AirPlay carries a complete hvc1 visual sample entry. */
internal fun hevcSampleDescription(config: ByteArray, width: Int, height: Int): ByteArray {
    val units = NaluRepacker.splitAnnexB(config)
    val sets = (32..34).map { type ->
        requireNotNull(units.firstOrNull { it.size >= 2 && (it[0].toInt() ushr 1 and 63) == type })
    }
    val hvcc = hevcDecoderConfiguration(sets)
    return ByteBuffer.allocate(94 + hvcc.size).apply {
        putInt(capacity())
        put("hvc1".encodeToByteArray())
        putShort(14, 1)
        putShort(32, width.toShort())
        putShort(34, height.toShort())
        putInt(36, 0x00480000)
        putInt(40, 0x00480000)
        putShort(48, 1)
        putShort(82, 0x18)
        putShort(84, -1)
        position(86)
        putInt(8 + hvcc.size)
        put("hvcC".encodeToByteArray())
        put(hvcc)
    }.array()
}

private fun hevcDecoderConfiguration(sets: List<ByteArray>): ByteArray {
    require(sets.all { it.size <= 0xffff })
    val sps = removePreventionBytes(sets[1])
    val format = parseSpsFormat(sps)
    val layers = (sps[0].toInt() ushr 1) and 7
    return ByteBuffer.allocate(23 + 5 * sets.size + sets.sumOf { it.size }).apply {
        put(1)
        put(sps, 1, 12)
        putShort(0xf000.toShort())
        put(0xfc.toByte())
        put((0xfc or format.chroma).toByte())
        put((0xf8 or format.lumaDepth).toByte())
        put((0xf8 or format.chromaDepth).toByte())
        putShort(0)
        put((((layers + 1) shl 3) or ((sps[0].toInt() and 1) shl 2) or 3).toByte())
        put(3)
        sets.forEachIndexed { index, nal ->
            put((0xa0 + index).toByte())
            putShort(1)
            putShort(nal.size.toShort())
            put(nal)
        }
    }.array()
}

private class SpsFormat(val chroma: Int, val lumaDepth: Int, val chromaDepth: Int)

/** Read the profile and chroma fields that also appear in hvcC. */
private fun parseSpsFormat(sps: ByteArray): SpsFormat {
    require(sps.size >= 13)
    val layers = (sps[0].toInt() ushr 1) and 7
    val bits = SpsBits(sps, 104)
    val fields = List(layers) { bits.get(2) }
    if (layers > 0) bits.skip((8 - layers) * 2)
    fields.forEach { field ->
        if (field and 2 != 0) bits.skip(88)
        if (field and 1 != 0) bits.skip(8)
    }
    bits.ue() // SPS ID
    val chroma = bits.ue()
    require(chroma in 0..3)
    if (chroma == 3) bits.skip(1)
    bits.ue() // coded width
    bits.ue() // coded height
    if (bits.get(1) != 0) repeat(4) { bits.ue() }
    val luma = bits.ue()
    val color = bits.ue()
    require(luma in 0..7 && color in 0..7)
    return SpsFormat(chroma, luma, color)
}

private fun removePreventionBytes(nal: ByteArray): ByteArray {
    val rbsp = ByteArray(nal.size - 2)
    var written = 0
    var zeros = 0
    for (index in 2 until nal.size) {
        val value = nal[index]
        if (zeros == 2 && value == 3.toByte()) {
            zeros = 0
        } else {
            rbsp[written++] = value
            zeros = if (value == 0.toByte()) (zeros + 1).coerceAtMost(2) else 0
        }
    }
    return rbsp.copyOf(written)
}

private class SpsBits(private val data: ByteArray, private var position: Int) {
    fun skip(count: Int) {
        require(position + count <= data.size * 8) { "Truncated HEVC parameter set" }
        position += count
    }

    fun get(count: Int): Int {
        val start = position
        skip(count)
        var result = 0
        for (index in start until position) {
            result = (result shl 1) or (data[index / 8].toInt() ushr (7 - index % 8) and 1)
        }
        return result
    }

    fun ue(): Int {
        var zeros = 0
        while (get(1) == 0) {
            zeros++
            require(zeros <= 30)
        }
        return (1 shl zeros) - 1 + get(zeros)
    }
}
