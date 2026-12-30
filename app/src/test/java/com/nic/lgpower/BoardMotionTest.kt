package com.nic.lgpower

import com.nic.lgpower.BoardMotion.ScreenMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardMotionTest {
    @Test fun aLowRowWaitsLongerForTheListPageToUncoverIt() {
        val top = BoardMotion.pagePast(0.2f)
        val bottom = BoardMotion.pagePast(0.85f)
        assertTrue("$top", top in 60..110)
        assertTrue("$bottom", bottom in top + 40..200)
        assertEquals(BoardMotion.pagePast(0.92f), BoardMotion.pagePast(1.5f))
    }

    @Test fun theFastestModeKeepsTheResolution() {
        val now = ScreenMode(1, 1440, 3168, 60f)
        val fast = ScreenMode(3, 1440, 3168, 120f)
        val all = listOf(now, ScreenMode(2, 1440, 3168, 90f), fast, ScreenMode(4, 1080, 2376, 144f))
        assertEquals(fast, BoardMotion.faster(all, now))
        assertNull(BoardMotion.faster(all, fast))
        assertNull(BoardMotion.faster(listOf(now), now))
    }
}
