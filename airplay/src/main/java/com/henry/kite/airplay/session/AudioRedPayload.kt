package com.henry.kite.airplay.session

import java.nio.ByteBuffer

internal class AudioRedFrame(val samples: ByteArray, val rtp: Int)

internal class AudioRedPayload(val headers: ByteArray, val frames: ByteArray)

/** doubletake composeAudioREDPayload: choose recent fitting blocks and serialize oldest first. */
internal fun composeAudioRed(primary: AudioRedFrame, previous: List<AudioRedFrame>): AudioRedPayload? {
    val selected = ArrayDeque<AudioRedFrame>()
    var payloadSize = 1 + primary.samples.size
    if (payloadSize > MAX_RED_PAYLOAD) return null
    for (frame in previous.asReversed().take(2)) {
        val offset = (primary.rtp - frame.rtp).toUInt()
        val size = frame.samples.size
        if (offset > 0x3fffu || size > 0x3ff || payloadSize + 4 + size > MAX_RED_PAYLOAD) break
        selected.addFirst(frame)
        payloadSize += 4 + size
    }
    val headers = ByteBuffer.allocate(1 + 4 * selected.size)
    val frames = ByteBuffer.allocate(payloadSize - headers.capacity())
    for (frame in selected) {
        val offset = primary.rtp - frame.rtp
        headers.putInt(0xe0000000.toInt() or (offset shl 10) or frame.samples.size)
        frames.put(frame.samples)
    }
    return AudioRedPayload(headers.put(0x60).array(), frames.put(primary.samples).array())
}

/** A 1472-byte UDP datagram, less the RTP header, tag and nonce tail. */
private const val MAX_RED_PAYLOAD = 1472 - 12 - 16 - 8
