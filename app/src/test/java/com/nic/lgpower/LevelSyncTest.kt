package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelSyncTest {
    private var now = -5_000L
    private val sync = LevelSync { now }

    @Test fun takesAnAnswerAndAPushWhenNothingIsGoingOn() {
        assertTrue(sync.accepts(sync.asking()))
        assertEquals(0L, sync.pushWait())
    }

    @Test fun answerAskedBeforeAModeChangeIsDropped() {
        val old = sync.asking()
        sync.modeChanged()
        assertFalse(sync.accepts(old))
        // The new mode's level, pushed or asked for, is what the slider is waiting for
        assertEquals(0L, sync.pushWait())
        assertTrue(sync.accepts(sync.asking()))
    }

    @Test fun theFingerOutranksTheTv() {
        val before = sync.asking()
        sync.dragging()
        val during = sync.asking()
        assertNull(sync.pushWait())
        assertFalse(sync.accepts(during))
        sync.released()
        assertFalse(sync.accepts(before))
        assertFalse(sync.accepts(during))
        assertTrue(sync.accepts(sync.asking()))
    }

    @Test fun nothingIsTakenWhileAWriteIsOnItsWay() {
        sync.writeStarted()
        sync.writeStarted()
        val during = sync.asking()
        sync.writeDone()
        assertNull(sync.pushWait())
        sync.writeDone()
        assertFalse(sync.accepts(during))
        assertTrue(sync.accepts(sync.asking()))
    }

    @Test fun aLateEchoOfOurOwnChangeIsReadAgainInstead() {
        sync.writeStarted()
        sync.writeDone()
        assertEquals(LevelSync.ECHO_MS, sync.pushWait())
        now += LevelSync.ECHO_MS - 100
        assertEquals(100L, sync.pushWait())
        now += 100
        assertEquals(0L, sync.pushWait())
    }

    @Test fun thePollStaysOutUntilAnOwnChangeHasSettled() {
        sync.echoing(LevelSync.MUTE_ECHO_MS)
        val asked = sync.asking()
        assertFalse(sync.acceptsPoll(asked))
        now += LevelSync.MUTE_ECHO_MS
        assertTrue(sync.acceptsPoll(asked))
    }

    @Test fun stepsWaitForTheNewModesLevel() {
        assertFalse(sync.holdStep(5))
        val pick = sync.modeChanged()
        assertTrue(sync.holdStep(5))
        assertTrue(sync.holdStep(5))
        assertTrue(sync.holdStep(-5))
        assertEquals(5, sync.modeSettled(pick))
        assertFalse(sync.holdStep(5))
        assertEquals(0, sync.modeSettled(pick))
    }

    @Test fun aSecondSwitchKeepsTheStepsWaiting() {
        val first = sync.modeChanged()
        sync.holdStep(5)
        val second = sync.modeChanged()
        assertEquals(0, sync.modeSettled(first))
        assertTrue(sync.holdStep(5))
        assertEquals(10, sync.modeSettled(second))
    }

    @Test fun aDragOrALeftScreenForgetsWaitingSteps() {
        val pick = sync.modeChanged()
        sync.holdStep(5)
        sync.dragging()
        assertEquals(0, sync.modeSettled(pick))
        val next = sync.modeChanged()
        sync.holdStep(5)
        sync.forgetSteps()
        assertFalse(sync.holdStep(5))
        assertEquals(0, sync.modeSettled(next))
    }

    @Test fun aShorterEchoNeverCutsALongerOneShort() {
        sync.echoing(LevelSync.MUTE_ECHO_MS)
        sync.echoing()
        assertEquals(LevelSync.MUTE_ECHO_MS, sync.pushWait())
    }
}
