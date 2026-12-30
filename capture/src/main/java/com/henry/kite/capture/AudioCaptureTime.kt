package com.henry.kite.capture

/** Converts an AudioRecord monotonic timestamp to the first sample of a read. */
internal fun audioCaptureTime(
    firstSample: Long,
    samplesRead: Int,
    sampleRate: Int,
    readFinishedAt: Long,
    deviceFrame: Long?,
    deviceTime: Long,
): Long {
    val fallback = readFinishedAt - audioDurationNanos(samplesRead.toLong(), sampleRate)
    if (deviceFrame == null) return fallback
    val recordedAt = deviceTime + audioDurationNanos(firstSample - deviceFrame, sampleRate)
    return if (recordedAt in (readFinishedAt - MAX_TIMESTAMP_AGE_NS)..readFinishedAt) recordedAt else fallback
}

private fun audioDurationNanos(frames: Long, sampleRate: Int): Long =
    frames / sampleRate * NANOS_PER_SECOND + frames % sampleRate * NANOS_PER_SECOND / sampleRate

private const val NANOS_PER_SECOND = 1_000_000_000L
private const val MAX_TIMESTAMP_AGE_NS = NANOS_PER_SECOND
