package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Test

class LevelsPollTest {
    private val queue = mutableListOf<Pair<Runnable, Long>>()
    private var reads = 0
    private val poll = LevelsPoll(5_000, { tick, ms -> queue += tick to ms },
        { tick -> queue.removeAll { it.first === tick } }, { reads++ })

    private fun runNext(): Long {
        val (tick, ms) = queue.removeAt(0)
        tick.run()
        return ms
    }

    @Test fun readsAtOnceAndThenEveryInterval() {
        poll.report(true)
        assertEquals(0L, runNext())
        assertEquals(1, reads)
        assertEquals(5_000L, runNext())
        assertEquals(2, reads)
    }

    @Test fun startsAgainAfterAPauseThoughTheTvWasOnAllAlong() {
        poll.report(true)
        runNext()
        poll.stop()
        assertEquals(0, queue.size)
        poll.report(true)
        assertEquals(0L, runNext())
        assertEquals(2, reads)
        assertEquals(1, queue.size)
    }

    @Test fun repeatedReportsNeitherStackNorSpeedItUp() {
        repeat(3) { poll.report(true) }
        assertEquals(1, queue.size)
        runNext()
        repeat(3) { poll.report(true) }
        assertEquals(listOf(5_000L), queue.map { it.second })
        assertEquals(1, reads)
    }

    @Test fun aTvThatIsOffIsLeftAlone() {
        poll.report(false)
        assertEquals(0, queue.size)
        poll.report(true)
        val (tick, _) = queue.first()
        poll.report(false)
        assertEquals(0, queue.size)
        // One already taken off the queue when the TV went off
        tick.run()
        assertEquals(0, reads + queue.size)
    }
}
