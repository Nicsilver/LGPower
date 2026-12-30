package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonActionsTest {

    // Ids are on people's phones: a failure here means a stored button would turn into an empty slot
    @Test fun storedIdsStayAsTheyAre() {
        val stored = ("power power_ir screen_off input home menu back exit service_menu up down left right ok " +
            "guide info live_tv channel_list channel_up channel_down subtitles " +
            "digit_0 digit_1 digit_2 digit_3 digit_4 digit_5 digit_6 digit_7 digit_8 digit_9 dash " +
            "play_pause play pause rewind forward mute volume_up volume_down sound picture brightness_up brightness_down " +
            "touchpad keyboard numpad colors media red green yellow blue").split(" ")
        assertEquals(stored, ButtonActions.fixed.map { it.id })
        assertEquals("app:netflix", ButtonActions.app("netflix", "Netflix").id)
        assertEquals("input:HDMI_1", ButtonActions.input("HDMI_1", "PlayStation").id)
        assertEquals("picture_mode:cinema", ButtonActions.pictureMode("cinema", "Cinema").id)
        assertEquals("sound_mode:news", ButtonActions.soundMode("news", "News").id)
    }

    @Test fun anUnknownIdIsAnEmptySlot() {
        assertNull(ButtonActions.find("from_a_newer_version"))
        assertNull(ButtonActions.find(""))
    }

    @Test fun appsAndInputsNeedAName() {
        assertNull(ButtonActions.find("app:gone"))
        assertNull(ButtonActions.find("input:HDMI_9"))
        assertEquals("Netflix", ButtonActions.find("app:netflix", appTitle = { "Netflix" })?.name)
        assertEquals(setOf(Need.INPUT), ButtonActions.find("input:HDMI_1", inputLabel = { "PlayStation" })?.needs)
    }

    @Test fun aModeButtonIsNamedWithItsGroup() {
        assertEquals("Sound: News", ButtonActions.find("sound_mode:news")?.name)
        assertEquals("Picture: Cinema", ButtonActions.find("picture_mode:cinema", pictureLabel = { "Cinema" })?.label)
        assertNull(ButtonActions.find("sound_mode:gone"))
        assertNull(ButtonActions.find("picture_mode:gone"))
    }

    @Test fun onlyTheFourAndTheArrowsHaveAHold() {
        assertEquals(listOf("power", "menu", "back", "up", "down", "left", "right", "touchpad"),
            ButtonActions.fixed.filter { it.hold != null }.map { it.id })
        assertTrue(ButtonActions.find("touchpad")?.hold === ActionHold.Touchpad)
    }

    @Test fun aStoredIdIsNeverInvisible() {
        listOf("from_a_newer_version", "app:gone", "input:HDMI_9", "picture_mode:gone", "sound_mode:gone").forEach {
            val action = ButtonActions.resolve(it, saved = null)
            assertEquals(it, action.id)
            assertTrue(it, action.label.isNotEmpty())
        }
        assertFalse(ButtonActions.resolve("from_a_newer_version", saved = null).available)
        assertEquals("Teleport", ButtonActions.resolve("teleport", saved = "Teleport").name)
    }

    @Test fun anAppTakesTheTvsNameThenTheSavedOneThenTheShortcuts() {
        fun app(installed: Map<String, String>?, saved: String?) =
            ButtonActions.resolve("app:a", saved, installed = { installed }, shortcut = { "Shortcut" })
        assertEquals("On TV", app(mapOf("a" to "On TV"), "Saved").name)
        assertEquals("Saved", app(null, "Saved").name)
        assertEquals("Shortcut", app(null, null).name)
        assertTrue(app(null, "Saved").available)
        // Gone from the TV: still named, and marked
        val gone = app(mapOf("b" to "Other"), "Saved")
        assertEquals("Saved", gone.name)
        assertFalse(gone.available)
    }

    @Test fun anInputTheTvNoLongerListsIsMarkedButTheAntennaNever() {
        fun input(id: String, listed: Map<String, String>) =
            ButtonActions.resolve("input:$id", saved = null, inputs = { listed })
        assertEquals("PlayStation", input("HDMI_1", mapOf("HDMI_1" to "PlayStation")).name)
        assertFalse(input("HDMI_2", mapOf("HDMI_1" to "PlayStation")).available)
        assertTrue(input("HDMI_2", emptyMap()).available)
        val antenna = input(LIVE_TV_APP, mapOf("HDMI_1" to "PlayStation"))
        assertEquals("TV", antenna.name)
        assertTrue(antenna.available)
    }
}
