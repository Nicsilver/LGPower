package com.henry.kite.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/**
 * Host JNI verification for the bundled FDK AAC-ELD encoder.
 *
 * Normal Gradle builds skip this: the APK ships Android ABI libraries, which a
 * desktop JVM cannot load. To exercise the real JNI entry points and C++ core
 * on the host, build a host `libfdkeld.so` (same sources + host FDK-AAC static
 * library) and run:
 *
 *   LG_JDK_FDK_LIB=/tmp/lgpower-fdk-build/host/libfdkeld.so \
 *   LG_JDK_FDK_FIXTURE_OUT=/tmp/lgcast-fdk-ours.bin \
 *   ./gradlew :capture:testDebugUnitTest --tests '*FdkEldNativeTest*'
 *
 * The test also writes an AirPlay-framed ELD fixture for local receiver
 * testing (LG_ELD_FIXTURE=...).
 */
class FdkEldNativeTest {

    @Test
    fun `host JNI encoder produces AirPlay ELD frames with f8e85000 config`() {
        val hostLib = System.getenv("LG_JDK_FDK_LIB")
        assumeTrue("Set LG_JDK_FDK_LIB to a host-built libfdkeld.so", !hostLib.isNullOrBlank())
        System.setProperty("lgpower.fdkeld.lib", hostLib)
        assumeTrue("FDK library failed to load: ${FdkEldNative.loadError()}", FdkEldNative.isAvailable())

        val handle = FdkEldNative.create()
        assertTrue("nativeCreate returned 0", handle != 0L)
        try {
            val config = FdkEldNative.config(handle)
            assertArrayEquals(
                "AirPlay ELD AudioSpecificConfig must be f8e85000",
                byteArrayOf(0xf8.toByte(), 0xe8.toByte(), 0x50, 0x00),
                config,
            )

            // 183 frames x 480 samples = 1 second of a stereo tone (left 440 Hz,
            // right 660 Hz), matching the duration of the known-good fixture.
            val frameCount = 183
            val tones = encode(handle, frameCount) { sample ->
                val t = sample / 44_100.0
                Pair((sin(2 * PI * 440.0 * t) * 12000).toInt(), (sin(2 * PI * 660.0 * t) * 10000).toInt())
            }
            assertEquals("one ELD frame per 480-sample input frame", frameCount, tones.size)
            for ((index, frame) in tones.withIndex()) {
                assertTrue("frame $index size ${frame.size}", frame.size in 1..FdkEldNative.MAX_FRAME_BYTES)
                // Raw ELD, never ADTS (0xFFF syncword).
                assertFalse(
                    "frame $index looks like ADTS",
                    frame.size >= 2 && frame[0] == 0xff.toByte() && (frame[1].toInt() and 0xf0) == 0xf0,
                )
            }
            val sizes = tones.map { it.size }
            assertTrue("frames should carry payload, got $sizes", sizes.average() > 50.0)

            // Digital silence must also produce one frame per input frame (ELD
            // emits continuously); the payload is still valid raw ELD.
            val silence = encode(handle, 10) { Pair(0, 0) }
            assertEquals(10, silence.size)
            for ((index, frame) in silence.withIndex()) {
                assertTrue("silence frame $index size ${frame.size}", frame.size in 1..FdkEldNative.MAX_FRAME_BYTES)
                assertFalse(
                    "silence frame $index looks like ADTS",
                    frame.size >= 2 && frame[0] == 0xff.toByte() && (frame[1].toInt() and 0xf0) == 0xf0,
                )
            }
            println(
                "FDK ELD frame stats: tone avg=${"%.1f".format(sizes.average())}B " +
                    "min=${sizes.min()} max=${sizes.max()} firstBytes=" +
                    tones.take(3).joinToString(",") { "%02x".format(it[0]) } +
                    "; silence avg=${"%.1f".format(silence.map { it.size }.average())}B " +
                    "firstBytes=" + silence.take(3).joinToString(",") { "%02x".format(it[0]) },
            )

            System.getenv("LG_JDK_FDK_FIXTURE_OUT")?.takeIf { it.isNotBlank() }?.let { outPath ->
                writeFramed(File(outPath), tones)
                println("Wrote ${tones.size} FDK ELD frames to $outPath")
            }
        } finally {
            FdkEldNative.destroy(handle)
        }
    }

    private fun encode(
        handle: Long,
        frameCount: Int,
        sample: (Long) -> Pair<Int, Int>,
    ): List<ByteArray> {
        val pcm = ByteArray(FdkEldNative.PCM_BYTES_PER_FRAME)
        val out = ByteArray(FdkEldNative.MAX_FRAME_BYTES)
        val frames = ArrayList<ByteArray>(frameCount)
        for (frameIndex in 0 until frameCount) {
            for (i in 0 until AudioFormat.SAMPLES_PER_FRAME) {
                val sampleIndex = frameIndex.toLong() * AudioFormat.SAMPLES_PER_FRAME + i
                val (left, right) = sample(sampleIndex)
                val offset = i * 4
                pcm[offset] = (left and 0xff).toByte()
                pcm[offset + 1] = ((left shr 8) and 0xff).toByte()
                pcm[offset + 2] = (right and 0xff).toByte()
                pcm[offset + 3] = ((right shr 8) and 0xff).toByte()
            }
            val written = FdkEldNative.encode(handle, pcm, pcm.size, out)
            assertTrue("encode failed with $written at frame $frameIndex", written >= 0)
            if (written > 0) frames.add(out.copyOf(written))
        }
        return frames
    }

    private fun writeFramed(file: File, frames: List<ByteArray>) {
        val buffer = ByteArrayOutputStream()
        for (frame in frames) {
            buffer.write(ByteBuffer.allocate(4).putInt(frame.size).array())
            buffer.write(frame)
        }
        file.writeBytes(buffer.toByteArray())
    }
}
