package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Test

class PictureModesTest {

    private fun ids(model: String?, software: String? = null) =
        PictureModes.list(model, software).map { it.first }

    private val modern = listOf("vivid", "normal", "eco", "cinema", "expert1", "expert2", "game", "filmMaker", "sports")
    private val technicolor = listOf("vivid", "normal", "eco", "cinema", "sports", "game", "technicolor", "expert1", "expert2")
    private val noTechnicolor = technicolor - "technicolor"
    private val y2020 = listOf("vivid", "normal", "eco", "cinema", "sports", "game", "filmMaker", "expert1", "expert2")

    @Test fun `2018 OLED and premium LCD have Technicolor`() {
        for (m in listOf("OLED55C8PLA", "OLED65B8PUA", "OLED77W8PLA", "55SK8500PLA")) assertEquals(m, technicolor, ids(m))
    }

    @Test fun `2018 and 2019 entry LCDs have no Technicolor`() {
        for (m in listOf("43UK6300PLB", "32LK6100PLB", "43UM7400PLB", "32LM6300PLA")) assertEquals(m, noTechnicolor, ids(m))
    }

    @Test fun `2019 B9 matches the TV's own list`() {
        assertEquals(
            listOf("Vivid", "Standard", "Eco", "Cinema", "Sports", "Game", "Technicolor Expert",
                "ISF Expert (Bright Room)", "ISF Expert (Dark Room)"),
            PictureModes.list("OLED55B9SLA", null).map { it.second },
        )
        for (m in listOf("OLED65C9PUA", "55SM8600PLA")) assertEquals(m, technicolor, ids(m))
    }

    @Test fun `2020 has Filmmaker and Game`() {
        for (m in listOf("OLED55CX6LA", "OLED65BXPUA", "43UN7100PTA", "55NANO906NA", "65NANO81ANA")) {
            assertEquals(m, y2020, ids(m))
        }
        assertEquals("Game", PictureModes.list("OLED55CX6LA", null).first { it.first == "game" }.second)
    }

    @Test fun `2021 and newer keep the full list`() {
        for (m in listOf(
            "OLED55C14LB", "OLED48A16LA", "55NANO756PA", "43UP75006LF",
            "OLED65C24LA", "OLED55C34LA", "OLED65C44LA", "OLED42LX3QKNA", "55QNED816QA",
        )) assertEquals(m, modern, ids(m))
    }

    @Test fun `2026 C6 is not taken for the 2016 one, both keep the full list`() {
        for (m in listOf("OLED65C6PUA", "OLED65C64LA", "OLED55C6V")) assertEquals(m, modern, ids(m))
        assertEquals("Game Optimizer", PictureModes.list("OLED65C6PUA", null).first { it.first == "game" }.second)
    }

    @Test fun `unknown or unread model keeps the full list`() {
        for (m in listOf(null, "", "HU80KG")) assertEquals(m.toString(), modern, ids(m))
        assertEquals(modern, ids(null, "webOS 04 40.43"))
        assertEquals(modern, ids(null, "04.50.60"))
    }

    @Test fun `webOS version stands in for an unread model`() {
        assertEquals(noTechnicolor, ids(null, "webOSTV 4.0 05 30.00"))
        assertEquals(noTechnicolor, ids("", "04.50.60 4.5.0"))
        assertEquals(y2020, ids(null, "webOSTV 5.0 03 10.20"))
        assertEquals(modern, ids(null, "webOSTV 24 4 30 24"))
    }

    @Test fun `a newer webOS outranks an older looking model code`() {
        assertEquals(modern, ids("32LM637BPLA", "webOSTV 6.0 03 20.00"))
    }

    @Test fun `a current mode outside the list is added`() {
        val added = PictureModes.list("OLED55B9SLA", null, "filmMaker")
        assertEquals("filmMaker" to "Filmmaker Mode", added.last())
        assertEquals(technicolor.size + 1, added.size)
        assertEquals("personalized" to "Personalized Picture", PictureModes.list(null, null, "personalized").last())
        assertEquals("cinemaHome" to "Cinema Home", PictureModes.list(null, null, "cinemaHome").last())
    }

    @Test fun `listed, empty and HDR current modes add nothing`() {
        for (c in listOf(null, "", "expert1", "hdrCinema", "hdrEffect", "dolbyHdrGame", "technicolorHdrVivid")) {
            assertEquals(c.toString(), technicolor, PictureModes.list("OLED55B9SLA", null, c).map { it.first })
        }
    }
}
