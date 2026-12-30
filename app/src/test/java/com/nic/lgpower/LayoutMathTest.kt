package com.nic.lgpower

import org.junit.Assert.assertNull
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

    @Test fun shortcutsFillOneRowUpToThreeAndTwoAfterThat() {
        fun rows(n: Int) = shortcutRows(n, most = 8, columns = 4)
        assertEquals(emptyList<Int>(), rows(0))
        assertEquals(listOf(1), rows(1))
        assertEquals(listOf(2), rows(2))
        assertEquals(listOf(3), rows(3))
        assertEquals(listOf(2, 2), rows(4))
        assertEquals(listOf(3, 2), rows(5))
        assertEquals(listOf(3, 3), rows(6))
        assertEquals(listOf(4, 3), rows(7))
        assertEquals(listOf(4, 4), rows(8))
        assertEquals(listOf(4, 4), rows(12))
    }

    @Test fun oneHandTakesTheFirstFourTwoToARow() {
        fun rows(n: Int) = shortcutRows(n, most = 4, columns = 2)
        assertEquals(listOf(2), rows(2))
        assertEquals(listOf(2, 1), rows(3))
        assertEquals(listOf(2, 2), rows(8))
    }

    @Test fun streamingMatchesTheDrawnSizes() {
        assertEquals(StreamSizes(tile = 84, dial = 316, volume = 96, strip = 125), streamSizes(412, 757, rows = 2))
        assertEquals(StreamSizes(tile = 92, dial = 364, volume = 112, strip = 147), streamSizes(412, 757, rows = 1))
        assertEquals(StreamSizes(tile = 74, dial = 300, volume = 92, strip = 117), streamSizes(390, 709, rows = 2))
    }

    @Test fun streamingCornerKeysStayClearOfTheDial() {
        for (width in listOf(360, 390, 412, 480)) for (height in listOf(560, 709, 757, 900)) for (rows in 1..2) {
            val dial = streamSizes(width, height, rows).dial
            val across = (width - 32) / 2.0 - STREAM_CORNER_KEY / 2
            val down = dial / 2.0 - STREAM_CORNER_KEY / 2
            val apart = Math.hypot(across, down) - dial / 2.0 - STREAM_CORNER_KEY / 2
            assertTrue("$width x $height, $rows rows: $apart", apart >= 0)
        }
    }

    @Test fun streamingFitsInItsOwnMinimumHeight() {
        for (rows in 1..2) {
            val h = streamMinHeight(rows)
            val s = streamSizes(412, h, rows)
            assertTrue(rows * s.tile + (rows - 1) * TILE_GAP + s.dial + s.volume + s.strip + 3 * 14 <= h)
        }
    }

    @Test fun oneHandMatchesTheDrawnSizes() {
        assertEquals(HandSizes(tile = 106, dial = 294, keys = 105, bottom = 112), handSizes(412, 757, rows = 1))
        assertEquals(HandSizes(tile = 58, dial = 294, keys = 85, bottom = 112), handSizes(412, 757, rows = 2))
        assertEquals(272, handSizes(390, 709, rows = 2).dial)
    }

    @Test fun oneHandFitsInItsOwnMinimumHeight() {
        for (rows in 1..2) {
            val h = handMinHeight(rows)
            val s = handSizes(412, h, rows)
            assertTrue(HAND_TOP + rows * s.tile + (rows - 1) * TILE_GAP + s.keys + s.dial + s.bottom + 4 * 14 <= h)
        }
    }

    @Test fun liveTvDialShrinksBeforeTheNumberKeysGetSmall() {
        assertEquals(220, liveDial(412, 757))
        assertEquals(198, liveDial(390, 709))
        assertEquals(150, liveDial(412, LIVE_MIN_HEIGHT))
    }

    @Test fun typedDigitsStartOverAfterFour() {
        assertEquals("12", typedAfter("1", "2"))
        assertEquals("1234", typedAfter("123", "4"))
        assertEquals("5", typedAfter("1234", "5"))
    }

    @Test fun picturesShrinkOnlyAsFarAsThePageNeeds() {
        fun fit(room: Int) = fittedPicture(room, content = 818, now = 196, rows = 2, least = 150, most = 196)
        assertEquals(196, fit(900))
        assertEquals(196, fit(818))
        assertEquals(187, fit(800))
        assertEquals(150, fit(600))
    }

    @Test fun touchKeepsItsSliderSlimAndItsKeysFromGrowing() {
        assertEquals(TouchSizes(slider = 64, keys = 88), touchSizes(709))
        assertEquals(TouchSizes(slider = 64, keys = 96), touchSizes(757))
        assertEquals(TouchSizes(slider = 64, keys = 96), touchSizes(842))
        assertEquals(TouchSizes(slider = 72, keys = 96), touchSizes(1000))
    }

    @Test fun touchFitsInItsOwnMinimumHeight() {
        val s = touchSizes(TOUCH_MIN_HEIGHT)
        assertEquals(TouchSizes(slider = 56, keys = 88), s)
        assertTrue(TOUCH_MIN_HEIGHT - 2 * 14 - s.slider - s.keys >= 220)
    }

    @Test fun aRowAsFullAsItEverWasIsLeftAlone() {
        assertNull(rowFit(4, 4, 360f, 20f, 68f))
        assertNull(rowFit(5, 5, 320f, 20f, 56f))
        assertNull(rowFit(1, 5, 360f, 20f, 56f))
    }

    @Test fun aFullerRowShrinksToFit() {
        assertEquals(RowFit(57f, 8f, 20f), rowFit(5, 4, 360f, 20f, 68f))
        assertEquals(RowFit(49f, 8f, 12f), rowFit(6, 5, 360f, 20f, 56f))
        assertEquals(RowFit(54f, 8f, 12f), rowFit(6, 4, 390f, 20f, 68f))
        assertEquals(RowFit(56f, 8f, 12f), rowFit(6, 5, 600f, 24f, 56f))
    }
}
