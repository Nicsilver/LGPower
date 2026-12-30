package com.henry.kite.capture

/**
 * Keeps the receiver's H.264 reference chain valid if the encoder outruns the
 * sender. After a dropped access unit, resume at the next keyframe.
 */
internal class VideoFrameQueue(
    private val enqueue: (EncodedFrame) -> Boolean,
    private val requestKeyFrame: () -> Unit,
) {
    private var pendingConfig: EncodedFrame? = null
    private var waitingForKeyFrame = true

    fun submit(frame: EncodedFrame) {
        if (frame.isCodecConfig) {
            waitingForKeyFrame = true
            pendingConfig = frame.takeUnless(enqueue)
            if (pendingConfig != null) requestKeyFrame()
            return
        }
        if (waitingForKeyFrame && !frame.isKeyFrame) return
        pendingConfig?.let {
            if (!enqueue(it)) {
                requestKeyFrame()
                return
            }
            pendingConfig = null
        }
        waitingForKeyFrame = !enqueue(frame)
        if (waitingForKeyFrame) requestKeyFrame()
    }
}
