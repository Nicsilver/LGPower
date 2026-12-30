package com.henry.kite.capture

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Ordered AAC-ELD encoder pipeline for one AirPlay cast.
 *
 * Candidates are tried in selection order (verified hardware MediaCodec ELD,
 * then the bundled software FDK encoder, then a verified software MediaCodec
 * ELD if FDK is unavailable). A candidate that throws while opening or before
 * producing its first non-config audio frame — for example a vendor encoder
 * that fails `configure`/`start` at runtime, or one whose runtime CSD is not
 * AirPlay's 480-sample config — is abandoned and the next candidate starts.
 *
 * Once a candidate has emitted a real audio frame it is the active path: later
 * failures propagate to the caller instead of switching encoders mid-stream.
 * If every candidate fails the last error is rethrown so the cast can continue
 * video-only. ALAC is never a fallback.
 */
class AirPlayEldAudioSource(
    private val candidates: List<Candidate>,
    private val onSelected: (AirPlayEldEncoder) -> Unit = {},
    private val onFallback: (failed: AirPlayEldEncoder, next: AirPlayEldEncoder, error: Throwable) -> Unit =
        { _, _, _ -> },
    private val onFailed: (failed: AirPlayEldEncoder, error: Throwable) -> Unit = { _, _ -> },
) : AudioFrameSource {

    init {
        require(candidates.isNotEmpty()) { "At least one AAC-ELD encoder candidate is required" }
    }

    /** One encoder route plus the lazy factory that opens its capture source. */
    class Candidate(
        val encoder: AirPlayEldEncoder,
        val open: () -> AudioFrameSource,
    )

    @Volatile
    private var activeSource: AudioFrameSource? = null

    @Volatile
    private var closed = false

    override fun frames(activity: PlaybackActivity?): Flow<EncodedAudioFrame> = flow {
        for ((index, candidate) in candidates.withIndex()) {
            if (closed) throw CancellationException("AirPlay audio source closed")
            var announced = false
            var emittedAudio = false
            var opened: AudioFrameSource? = null
            try {
                val source = candidate.open()
                opened = source
                activeSource = source
                source.use { stream ->
                    stream.frames(activity).collect { frame ->
                        if (!announced) {
                            announced = true
                            Log.i(TAG, "AirPlay audio encoder active: ${candidate.encoder.label}")
                            onSelected(candidate.encoder)
                        }
                        if (!frame.isCodecConfig) emittedAudio = true
                        emit(frame)
                    }
                }
                if (closed) throw CancellationException("AirPlay audio source closed")
                if (!emittedAudio) {
                    throw IllegalStateException(
                        "AirPlay AAC-ELD encoder ${candidate.encoder.label} ended without producing audio frames",
                    )
                }
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (closed) throw CancellationException("AirPlay audio source closed")
                if (emittedAudio) throw e
                val next = candidates.getOrNull(index + 1)
                if (next == null) {
                    Log.e(
                        TAG,
                        "AirPlay AAC-ELD encoder ${candidate.encoder.label} failed and no fallback remains; " +
                            "continuing video-only (ALAC is not used)",
                        e,
                    )
                    onFailed(candidate.encoder, e)
                    throw e
                }
                Log.w(
                    TAG,
                    "AirPlay AAC-ELD encoder ${candidate.encoder.label} failed before audio started " +
                        "(${e.message ?: e.javaClass.simpleName}); falling back to ${next.encoder.label}",
                    e,
                )
                onFallback(candidate.encoder, next.encoder, e)
            } finally {
                if (activeSource === opened) activeSource = null
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { activeSource?.close() }
        activeSource = null
    }

    private companion object {
        const val TAG = "AirPlayEldAudioSource"
    }
}
