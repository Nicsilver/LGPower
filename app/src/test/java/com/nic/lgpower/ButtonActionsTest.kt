package com.nic.lgpower

import org.junit.Assert.assertEquals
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
}
