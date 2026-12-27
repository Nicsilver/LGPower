package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LevelWritesTest {
    private val waiting = ArrayDeque<Runnable>()
    private val sent = mutableListOf<Int>()
    private var done = 0
    private var tv = "living room"
    private val writes = LevelWrites(waiting::add) { tv }

    private fun write(level: Int) = writes.write({ done++ }) { sent += level }
    private fun runNext() = waiting.removeFirst().run()

    @Test fun theLastLevelIsSentAfterTheOneOnItsWay() {
        writes.write({ done++ }) { write(60); sent += 57 }
        runNext()
        assertEquals(listOf(57), sent)
        runNext()
        assertEquals(listOf(57, 60), sent)
        assertEquals(2, done)
    }

    @Test fun aLevelWithANewerOneBehindItIsSkippedButStillDone() {
        for (level in listOf(20, 25, 30)) write(level)
        repeat(3) { runNext() }
        assertEquals(listOf(30), sent)
        assertEquals(3, done)
    }

    @Test fun aDroppedLevelIsNotSentAndALaterOneIs() {
        writes.drop(write(20))
        runNext()
        write(25)
        runNext()
        assertEquals(listOf(25), sent)
        assertEquals(2, done)
    }

    @Test fun droppingAnOlderLevelKeepsTheNewerOne() {
        val drag = write(20)
        write(25)
        writes.drop(drag)
        repeat(2) { runNext() }
        assertEquals(listOf(25), sent)
    }

    @Test fun aLevelForTheTvBeforeASwitchIsNotSentToTheNewOne() {
        write(20)
        tv = "bedroom"
        runNext()
        write(30)
        runNext()
        assertEquals(listOf(30), sent)
        assertEquals(2, done)
    }

    @Test fun aLevelIsNoLongerWantedOnceANewerOneWaits() {
        val wanted = mutableListOf<Boolean>()
        writes.write({ done++ }) { stillWanted ->
            wanted += stillWanted()
            write(60)
            wanted += stillWanted()
        }
        runNext()
        assertEquals(listOf(true, false), wanted)
    }

    @Test fun aFailedSendIsDoneAndDoesNotBlockTheNext() {
        writes.write({ done++ }) { error("socket") }
        assertThrows(IllegalStateException::class.java) { runNext() }
        write(30)
        runNext()
        assertEquals(listOf(30), sent)
        assertEquals(2, done)
    }
}
