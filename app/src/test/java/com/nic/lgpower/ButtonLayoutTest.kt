package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ButtonLayoutTest {
    private val default = ButtonLayout.DEFAULT
    private fun top(index: Int, row: Int = 0) = ButtonPos(Zone.TOP, row, index)
    private fun bottom(index: Int, row: Int = 0) = ButtonPos(Zone.BOTTOM, row, index)
    private fun place(index: Int) = ButtonPos(Zone.DIAL, 0, index)

    @Test fun everyDefaultButtonIsAnAction() {
        default.ids.forEach { assertNotNull(it, ButtonActions.find(it)) }
    }

    @Test fun replaceChangesOnePlaceAndRemembersAName() {
        val changed = default.replace(top(1), "app:netflix", "Netflix")
        assertEquals(listOf("power", "app:netflix", "keyboard", "play_pause"), changed.top[0])
        assertEquals("Netflix", changed.names["app:netflix"])
        assertEquals("guide", default.replace(place(4), "guide").dial[4])
        assertSame(default, default.replace(top(9), "guide"))
    }

    @Test fun powerCanMoveOrBeThereTwiceButNeverBeGone() {
        assertSame(default, default.remove(top(0)))
        assertSame(default, default.replace(top(0), "guide"))
        val twice = default.replace(top(3), "power")
        assertEquals(listOf("touchpad", "keyboard", "power"), twice.remove(top(0)).top[0])
        assertEquals("power", default.move(top(0), bottom(0)).bottom[0].first())
    }

    @Test fun theSameButtonMayBeThereTwice() {
        assertEquals(listOf("power", "touchpad", "keyboard", "play_pause", "keyboard"),
            default.add(Zone.TOP, 0, 4, "keyboard").top[0])
    }

    @Test fun aRowTakesSixAndTheNextGoesOnANewRow() {
        val full = default.add(Zone.BOTTOM, 0, 0, "guide")
        assertEquals(6, full.bottom[0].size)
        assertSame(full, full.add(Zone.BOTTOM, 0, 0, "info"))
        assertEquals(listOf("info"), full.add(Zone.BOTTOM, 1, 0, "info").bottom[1])
        assertSame(full, full.add(Zone.BOTTOM, 2, 0, "info"))
    }

    @Test fun droppingOnAFullRowTradesPlaces() {
        val full = default.add(Zone.BOTTOM, 0, 0, "guide")
        val traded = full.move(top(1), bottom(2))
        assertEquals(listOf("power", "picture", "keyboard", "play_pause"), traded.top[0])
        assertEquals(listOf("guide", "screen_off", "touchpad", "numpad", "colors", "sound"), traded.bottom[0])
        assertEquals("sound", full.move(place(0), bottom(6)).dial[0])
        assertEquals("home", full.move(place(0), bottom(6)).bottom[0].last())
    }

    @Test fun movingInARowMakesRoom() {
        assertEquals(listOf("picture", "numpad", "screen_off", "colors", "sound"), default.move(bottom(0), bottom(2)).bottom[0])
        assertEquals(listOf("sound", "screen_off", "picture", "numpad", "colors"), default.move(bottom(4), bottom(0)).bottom[0])
    }

    @Test fun movingBetweenRowsMakesRoomAndAnEmptiedRowGoes() {
        val moved = default.move(top(2), bottom(1))
        assertEquals(listOf("power", "touchpad", "play_pause"), moved.top[0])
        assertEquals(listOf("screen_off", "keyboard", "picture", "numpad", "colors", "sound"), moved.bottom[0])
        val two = default.add(Zone.BOTTOM, 1, 0, "guide")
        assertEquals(1, two.move(bottom(0, row = 1), bottom(0)).bottom.size)
        assertEquals(1, two.remove(bottom(0, row = 1)).bottom.size)
    }

    @Test fun theLastRowOfAZoneStaysWhenEmptied() {
        var layout = default
        repeat(5) { layout = layout.remove(bottom(0)) }
        assertEquals(listOf(emptyList<String>()), layout.bottom)
    }

    @Test fun aDialPlaceEmptiesAndFills() {
        val emptied = default.remove(place(1))
        assertEquals(listOf("home", "", "input", "back", "media", "menu"), emptied.dial)
        assertNull(emptied.at(place(1)))
        assertEquals("guide", emptied.add(Zone.DIAL, 0, 1, "guide").dial[1])
        assertSame(default, default.add(Zone.DIAL, 0, 1, "guide"))
    }

    @Test fun aButtonFromARowChangesPlacesWithTheOneInTheDial() {
        val moved = default.move(top(2), place(0))
        assertEquals("keyboard", moved.dial[0])
        assertEquals(listOf("power", "touchpad", "home", "play_pause"), moved.top[0])
        val filled = default.remove(place(2)).move(top(2), place(2))
        assertEquals("keyboard", filled.dial[2])
        assertEquals(listOf("power", "touchpad", "play_pause"), filled.top[0])
    }

    @Test fun aButtonLeavingTheDialLeavesItsPlaceEmpty() {
        val moved = default.move(place(0), bottom(5))
        assertEquals("", moved.dial[0])
        assertEquals("home", moved.bottom[0].last())
    }

    @Test fun swapAndReset() {
        val swapped = default.swap(top(0), place(3))
        assertEquals("back", swapped.top[0][0])
        assertEquals("power", swapped.dial[3])
        assertEquals(default, swapped.reset())
    }
}
