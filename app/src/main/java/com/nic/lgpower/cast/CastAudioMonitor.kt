package com.nic.lgpower.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live view of what the casting audio pipeline is actually receiving.
 *
 * The TV can accept an AirPlay/Chromecast audio stream and still play silence
 * when the captured PCM is silent (the source app blocks capture, or the system
 * withheld playback capture). Publishing the PCM byte count and peak level lets
 * the Cast screen tell "audio: live" apart from "audio: silent" without adb.
 */
object CastAudioMonitor {

    data class Status(
        val active: Boolean = false,
        /** Short codec label: AAC-ELD (AirPlay, including FDK) or AAC-LC (Chromecast). */
        val source: String = "",
        val pcmBytes: Long = 0L,
        /** Largest absolute 16-bit PCM sample seen, 0..32768. */
        val peak: Int = 0,
        val framesSent: Long = 0L,
        /** elapsedRealtime() of the last sample at or above the audible threshold. */
        val audibleAtMs: Long = 0L,
        val updatedAtMs: Long = 0L,
    ) {
        /** True when real (non-silent) app audio arrived in the last few seconds. */
        fun audible(nowMs: Long): Boolean =
            audibleAtMs > 0L && nowMs - audibleAtMs <= AUDIBLE_WINDOW_MS
    }

    /** Silence below this 16-bit peak is treated as no usable signal. */
    const val AUDIBLE_PEAK = 32
    const val AUDIBLE_WINDOW_MS = 3_000L

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    fun publish(status: Status) {
        _status.value = status
    }

    fun reset() {
        _status.value = Status()
    }
}
