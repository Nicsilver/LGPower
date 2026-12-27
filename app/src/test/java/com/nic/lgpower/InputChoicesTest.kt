package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Test

class InputChoicesTest {
    private fun input(id: String, label: String, appId: String = "") = WebOsClient.InputSource(id, label, appId)

    @Test fun tvComesFirstAndTheTvsOwnNamesAndOrderStay() {
        val inputs = listOf(input("HDMI_2", "PlayStation 5"), input("HDMI_1", "TV", "com.webos.app.hdmi1"), input("AV_1", "AV"))
        val rows = inputChoices(inputs)
        assertEquals(LIVE_TV_APP to "TV", rows.first().let { it.id to it.label })
        assertEquals(inputs, rows.drop(1))
    }

    @Test fun aTunerTheTvListsItselfIsNotShownTwice() {
        for (tuner in listOf(input("TV", "Antenna"), input("DTV_1", "Digital"), input("INPUT_9", "Antenna", LIVE_TV_APP))) {
            val inputs = listOf(input("HDMI_1", "HDMI 1"), tuner)
            assertEquals(inputs, inputChoices(inputs))
        }
    }
}
