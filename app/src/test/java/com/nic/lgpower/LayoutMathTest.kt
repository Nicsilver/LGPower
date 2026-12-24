package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutMathTest {
    @Test fun bigDialMatchesTheDrawnSizes() {
        assertEquals(BigDialSizes(dial = 396, slider = 130, keys = 176, gap = 22), bigDialSizes(412, 757))
        assertEquals(374, bigDialSizes(390, 709).dial)
        // A tall phone: the circle is as wide as it gets, the slider and keys top out
        assertEquals(BigDialSizes(dial = 396, slider = 163, keys = 180, gap = 26), bigDialSizes(412, 842))
    }

    @Test fun bigDialGivesUpCircleBeforeTheKeysGetSmall() {
        val s = bigDialSizes(412, 480)
        assertEquals(72, s.keys)
        assertEquals(56, s.slider)
        assertEquals(480 - 2 * 22 - 56 - 72, s.dial)
    }

    @Test fun bigDialFitsInItsOwnMinimumHeight() {
        val s = bigDialSizes(412, BIG_DIAL_MIN_HEIGHT)
        assertTrue(s.dial + s.slider + s.keys + 2 * s.gap <= BIG_DIAL_MIN_HEIGHT)
    }

    @Test fun levelFillsUpwardsOrRightwardsAndStaysInRange() {
        assertEquals(75, levelAt(25f, 100f, vertical = true))
        assertEquals(25, levelAt(25f, 100f, vertical = false))
        assertEquals(0, levelAt(-10f, 100f, vertical = false))
        assertEquals(100, levelAt(-10f, 100f, vertical = true))
        assertEquals(0, levelAt(5f, 0f, vertical = false))
    }

    @Test fun aTapStepsTowardTheEndItLandsOn() {
        assertEquals(LevelTap.UP, levelTap(10f, 100f, vertical = true, muted = false, numberReach = 20f))
        assertEquals(LevelTap.DOWN, levelTap(90f, 100f, vertical = true, muted = false, numberReach = 20f))
        assertEquals(LevelTap.DOWN, levelTap(10f, 100f, vertical = false, muted = false, numberReach = 20f))
        assertEquals(LevelTap.UP, levelTap(90f, 100f, vertical = false, muted = false, numberReach = 20f))
    }

    @Test fun onlyAMutedTapOnTheNumberUnmutes() {
        assertEquals(LevelTap.UNMUTE, levelTap(55f, 100f, vertical = false, muted = true, numberReach = 20f))
        assertEquals(LevelTap.UP, levelTap(55f, 100f, vertical = false, muted = false, numberReach = 20f))
        assertEquals(LevelTap.UP, levelTap(90f, 100f, vertical = false, muted = true, numberReach = 20f))
    }

    @Test fun theDialIsSplitOnItsDiagonals() {
        assertEquals(Arrow.UP, dialArrow(10f, -50f))
        assertEquals(Arrow.DOWN, dialArrow(-10f, 50f))
        assertEquals(Arrow.LEFT, dialArrow(-50f, 10f))
        assertEquals(Arrow.RIGHT, dialArrow(50f, -10f))
    }
}
