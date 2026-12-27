package com.nic.lgpower

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends levels one at a time through [oneByOne], a single-threaded executor: two writes at once can
 * reach the TV in the wrong order, and it keeps the last to arrive. A level with a newer one behind
 * it, or meant for another TV than the active [tv], is skipped.
 */
internal class LevelWrites(private val oneByOne: Executor, private val tv: () -> String?) {
    private val latest = AtomicInteger()

    /**
     * Runs [send] when its turn comes and [done] once it was sent or skipped, both on the executor's
     * thread. `wanted` turns false when a newer level comes along. Returns the turn, for [drop].
     */
    fun write(done: () -> Unit, send: (wanted: () -> Boolean) -> Unit): Int {
        val turn = latest.incrementAndGet()
        val target = tv()
        val wanted = { turn == latest.get() && target == tv() }
        oneByOne.execute { try { if (wanted()) send(wanted) } finally { done() } }
        return turn
    }

    /** Skips the level of [turn] if it still waits. One written after it stays. */
    fun drop(turn: Int) { latest.compareAndSet(turn, turn + 1) }
}
