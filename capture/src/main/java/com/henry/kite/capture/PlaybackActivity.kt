package com.henry.kite.capture

import android.os.SystemClock
import kotlin.math.abs

/** Tracks audible playback capture and PCM statistics for the casting diagnostics. */
class PlaybackActivity {

    /** Last time a sample at or above [AUDIBLE_PEAK] arrived, in elapsedRealtime ms. */
    @Volatile
    var lastAudibleAtMs: Long = 0L
        private set

    /** Total PCM bytes handed to [onPcm] since this object was created. */
    @Volatile
    var pcmBytes: Long = 0L
        private set

    /** Largest absolute 16-bit sample seen so far, 0..32768. */
    @Volatile
    var peak: Int = 0
        private set

    /** Last time any PCM arrived, in elapsedRealtime ms. */
    @Volatile
    var lastPcmAtMs: Long = 0L
        private set

    internal fun onPcm(buffer: ByteArray, length: Int) {
        if (length <= 0) return
        val now = SystemClock.elapsedRealtime()
        pcmBytes += length
        lastPcmAtMs = now
        var maxPeak = peak
        var audible = false
        var offset = 0
        while (offset + 1 < length) {
            val sample = (buffer[offset].toInt() and 0xFF) or (buffer[offset + 1].toInt() shl 8)
            val magnitude = abs(sample)
            if (magnitude >= AUDIBLE_PEAK) audible = true
            if (magnitude > maxPeak) maxPeak = magnitude
            offset += 2
        }
        peak = maxPeak
        if (audible) lastAudibleAtMs = now
    }

    private companion object {
        const val AUDIBLE_PEAK = 32
    }
}
