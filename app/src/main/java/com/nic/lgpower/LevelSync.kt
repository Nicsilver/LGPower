package com.nic.lgpower

/**
 * Whether a level slider may take what the TV says. The finger and the app's own change on its way
 * outrank it, and an answer to a question asked before either is out of date. Main thread only.
 */
internal class LevelSync(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var changes = 0
    private var writes = 0
    private var held = false
    private var echoUntil: Long? = null
    private var modePick = 0
    private var modePending = false
    private var heldSteps = 0

    /** Taken before asking the TV, and handed to [accepts] with the answer. */
    fun asking(): Int = changes

    fun accepts(asked: Int): Boolean = !held && writes == 0 && asked == changes

    /** As [accepts], for the routine poll: a change still settling has a read of its own coming. */
    fun acceptsPoll(asked: Int): Boolean = accepts(asked) && pushWait() == 0L

    /**
     * For what the TV pushes by itself: 0 to show it, or how long to wait before reading the level
     * instead. Null to drop it, because a read follows the finger or the write anyway.
     */
    fun pushWait(): Long? {
        if (held || writes > 0) return null
        return ((echoUntil ?: return 0) - now()).coerceAtLeast(0)
    }

    fun dragging() { held = true; changes++; forgetSteps() }
    fun released() { held = false; echoing() }
    fun writeStarted() { writes++; changes++ }
    fun writeDone() { writes--; echoing() }

    /** The app just changed the level, and the TV can still be pushing the steps on the way there. */
    fun echoing(forMs: Long = ECHO_MS) {
        changes++
        val until = now() + forMs
        echoUntil = maxOf(echoUntil ?: until, until)
    }

    /**
     * The TV is switching picture mode, so earlier questions were about the old one, and a step
     * would start from its level. Returns what [modeSettled] wants once the new level was read.
     */
    fun modeChanged(): Int { changes++; modePending = true; return ++modePick }

    /** Keeps a step of [by] for [modeSettled]; false when there is nothing to wait for. */
    fun holdStep(by: Int): Boolean {
        if (modePending) heldSteps += by
        return modePending
    }

    /** The steps kept meanwhile, to take now. A newer switch keeps them waiting. */
    fun modeSettled(pick: Int): Int = if (pick != modePick) 0 else heldSteps.also { forgetSteps() }

    fun forgetSteps() { modePending = false; heldSteps = 0 }

    companion object {
        const val ECHO_MS = 700L
        // What a TV needs to settle a mute
        const val MUTE_ECHO_MS = 1_500L
        // A TV can still answer with the old mode's level for a moment after a switch
        val MODE_CHANGE_READS_MS = longArrayOf(200, 1_000, 3_000)
    }
}
