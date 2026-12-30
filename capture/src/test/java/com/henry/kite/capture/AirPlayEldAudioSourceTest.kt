package com.henry.kite.capture

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the runtime fallback beyond static encoder selection: if a verified
 * hardware MediaCodec ELD encoder fails to open/start (or emits no audio), the
 * bundled FDK encoder takes over; if every encoder fails the error reaches the
 * service so the cast stays video-only instead of falling back to ALAC.
 */
class AirPlayEldAudioSourceTest {

    private val hardware = AirPlayEldEncoder.HardwareMediaCodec("vendor.hw.aac.eld")
    private val fdk = AirPlayEldEncoder.BundledFdk

    private fun audioFrame(byte: Byte) = EncodedAudioFrame(byteArrayOf(byte), 0L, isCodecConfig = false)

    private fun configFrame() = EncodedAudioFrame(byteArrayOf(1), 0L, isCodecConfig = true)

    private fun source(flow: Flow<EncodedAudioFrame>, onOpen: () -> Unit = {}) = object : AudioFrameSource {
        override fun frames(activity: PlaybackActivity?): Flow<EncodedAudioFrame> {
            onOpen()
            return flow
        }

        override fun close() = Unit
    }

    @Test
    fun `hardware open failure falls back to bundled FDK`() = runBlocking {
        val selected = mutableListOf<AirPlayEldEncoder>()
        val fallbacks = mutableListOf<Pair<AirPlayEldEncoder, AirPlayEldEncoder>>()
        val failed = mutableListOf<AirPlayEldEncoder>()
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) { throw IllegalStateException("configure failed") },
                AirPlayEldAudioSource.Candidate(fdk) { source(flow { emit(audioFrame(7)) }) },
            ),
            onSelected = selected::add,
            onFallback = { from, to, _ -> fallbacks += from to to },
            onFailed = { encoder, _ -> failed += encoder },
        )
        val frames = pipeline.frames(null).toList()

        assertEquals(1, frames.size)
        assertEquals(7.toByte(), frames.single().data.single())
        assertEquals(listOf(fdk), selected)
        assertEquals(listOf(hardware to fdk), fallbacks)
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `hardware failure after only a config frame still falls back to FDK`() = runBlocking {
        val selected = mutableListOf<AirPlayEldEncoder>()
        val fallbacks = mutableListOf<Pair<AirPlayEldEncoder, AirPlayEldEncoder>>()
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) {
                    source(
                        flow {
                            emit(configFrame())
                            throw IllegalStateException("start failed")
                        },
                    )
                },
                AirPlayEldAudioSource.Candidate(fdk) { source(flow { emit(audioFrame(9)) }) },
            ),
            onSelected = selected::add,
            onFallback = { from, to, _ -> fallbacks += from to to },
        )
        val frames = pipeline.frames(null).toList()

        assertEquals(2, frames.size)
        assertTrue(frames.first().isCodecConfig)
        assertEquals(9.toByte(), frames.last().data.single())
        assertEquals(listOf(hardware, fdk), selected)
        assertEquals(listOf(hardware to fdk), fallbacks)
    }

    @Test
    fun `failure after real audio started propagates instead of switching mid-stream`() = runBlocking {
        val selected = mutableListOf<AirPlayEldEncoder>()
        val fallbacks = mutableListOf<Pair<AirPlayEldEncoder, AirPlayEldEncoder>>()
        var fdkOpened = false
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) {
                    source(
                        flow {
                            emit(audioFrame(3))
                            throw IllegalStateException("encoder died mid-stream")
                        },
                    )
                },
                AirPlayEldAudioSource.Candidate(fdk) {
                    fdkOpened = true
                    source(flow { emit(audioFrame(4)) })
                },
            ),
            onSelected = selected::add,
            onFallback = { from, to, _ -> fallbacks += from to to },
        )
        val error = runCatching { pipeline.frames(null).toList() }.exceptionOrNull()

        assertNotNull(error)
        assertTrue(error!!.message!!.contains("encoder died mid-stream"))
        assertFalse(fdkOpened)
        assertEquals(listOf(hardware), selected)
        assertTrue(fallbacks.isEmpty())
    }

    @Test
    fun `all candidates failing reports the last error and no fallback content`() = runBlocking {
        val fallbacks = mutableListOf<Pair<AirPlayEldEncoder, AirPlayEldEncoder>>()
        val failed = mutableListOf<AirPlayEldEncoder>()
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) { throw IllegalStateException("hw failed") },
                AirPlayEldAudioSource.Candidate(fdk) {
                    source(flow { throw IllegalStateException("fdk failed") })
                },
            ),
            onFallback = { from, to, _ -> fallbacks += from to to },
            onFailed = { encoder, _ -> failed += encoder },
        )
        val error = runCatching { pipeline.frames(null).toList() }.exceptionOrNull()

        assertNotNull(error)
        assertTrue(error!!.message!!.contains("fdk failed"))
        assertEquals(listOf(hardware to fdk), fallbacks)
        assertEquals(listOf(fdk), failed)
    }

    @Test
    fun `candidate ending without audio frames is skipped for the next candidate`() = runBlocking {
        val fallbacks = mutableListOf<Pair<AirPlayEldEncoder, AirPlayEldEncoder>>()
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) { source(emptyFlow()) },
                AirPlayEldAudioSource.Candidate(fdk) { source(flow { emit(audioFrame(5)) }) },
            ),
            onFallback = { from, to, _ -> fallbacks += from to to },
        )
        val frames = pipeline.frames(null).toList()

        assertEquals(1, frames.size)
        assertEquals(5.toByte(), frames.single().data.single())
        assertEquals(listOf(hardware to fdk), fallbacks)
    }

    @Test
    fun `successful hardware path never opens the FDK fallback`() = runBlocking {
        val selected = mutableListOf<AirPlayEldEncoder>()
        var fdkOpened = false
        val pipeline = AirPlayEldAudioSource(
            candidates = listOf(
                AirPlayEldAudioSource.Candidate(hardware) { source(flow { emit(audioFrame(1)) }) },
                AirPlayEldAudioSource.Candidate(fdk) {
                    fdkOpened = true
                    source(flow { emit(audioFrame(2)) })
                },
            ),
            onSelected = selected::add,
        )
        val frames = pipeline.frames(null).toList()

        assertEquals(1, frames.size)
        assertEquals(1.toByte(), frames.single().data.single())
        assertFalse(fdkOpened)
        assertEquals(listOf(hardware), selected)
    }
}
