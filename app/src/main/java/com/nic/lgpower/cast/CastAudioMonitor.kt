package com.nic.lgpower.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live view of captured audio. The TV can accept the stream and still play silence when PCM is
 * silent (source app blocks capture); byte count and peak separate "audio: live" from "silent".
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
