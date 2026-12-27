package com.nic.lgpower

/**
 * Reads the levels every [intervalMs] while the TV is on and the remote is open. Every power report
 * goes in, not only a change of status: the status outlives a pause, the poll does not.
 */
internal class LevelsPoll(
    private val intervalMs: Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val read: () -> Unit,
) {
    private var running = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            read()
            schedule(this, intervalMs)
        }
    }

    fun report(tvOn: Boolean) {
        if (!tvOn) return stop()
        if (running) return
        running = true
        schedule(tick, 0)
    }

    fun stop() {
        running = false
        cancel(tick)
    }
}
