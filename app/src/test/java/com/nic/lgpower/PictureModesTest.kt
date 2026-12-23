package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureModesTest {

    private fun ids(model: String?, software: String? = null) =
        PictureModes.list(model, software).map { it.first }

    private val modern = listOf("vivid", "normal", "eco", "cinema", "expert1", "expert2", "game", "filmMaker", "sports")
    private val technicolor = listOf("vivid", "normal", "eco", "cinema", "sports", "game", "technicolor", "expert1", "expert2")
    private val noTechnicolor = technicolor - "technicolor"
    private val y2026 = modern - "sports" + "personalized"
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

    @Test fun `2021 to 2025 keep the full list`() {
        for (m in listOf(
            "OLED55C14LB", "OLED48A16LA", "55NANO756PA", "43UP75006LF", "OLED55CS6LA",
            "OLED65C24LA", "OLED55C34LA", "OLED65C44LA", "OLED55B56LA", "OLED42LX3QKNA", "55QNED816QA",
            "65QNED86A6A", "65QNED996QB",
        )) assertEquals(m, modern, ids(m, "webOSTV 24 4 30 24"))
    }

    private fun ids2016or2026(model: String, release: String?) =
        PictureModes.list(model, null, release).map { it.first }

    @Test fun `2026 C6 has Personalized Picture and no Sports`() {
        for (m in listOf("OLED65C6PUA", "OLED65C64LA", "OLED55C6V", "OLED48B66LB", "OLED77G6WUA", "OLED83C6HUA")) {
            assertEquals(m, y2026, ids2016or2026(m, "11.1.0"))
        }
        assertEquals(y2026, ids("OLED65C6PUA", "43.22.38 11.1.0"))
        assertEquals("Game Optimizer", PictureModes.list("OLED65C6PUA", null, "11.1.0").first { it.first == "game" }.second)
        assertEquals("Personalized Picture", PictureModes.list("OLED65C6PUA", null, "11.1.0").last().second)
    }

    @Test fun `2016 C6 is not taken for the 2026 one`() {
        for (m in listOf("OLED55C6V", "OLED65C6P", "OLED55B6P", "OLED65G6V", "OLED55E6V")) {
            assertEquals(m, modern, ids2016or2026(m, "3.4.0"))
        }
        assertEquals(modern, ids("OLED55C6P", "webOSTV 3.0 05 70.30"))
    }

    @Test fun `a 6-series OLED without a webOS version keeps the full list`() {
        for (s in listOf(null, "43.22.38", "webOS 04 40.43")) assertEquals(s.toString(), modern, ids("OLED65C6PUA", s))
    }

    @Test fun `W6 and 2026 LCD names need no version`() {
        for (m in listOf("OLED77W6WUA", "65QNED86B6B", "65QNED86BSA", "43QNED75BUA", "43NU700BPUC", "65NU850BAUA", "86MRGB96B6B", "65LX7BPUA")) {
            assertEquals(m, y2026, ids(m))
        }
    }

    @Test fun `the version is only asked for where the name is shared by two years`() {
        assertTrue(PictureModes.needsOsRelease("OLED65C6PUA", null, null))
        assertTrue(PictureModes.needsOsRelease("OLED65C6PUA", "43.22.38", null))
        assertFalse(PictureModes.needsOsRelease("OLED65C6PUA", "webOSTV 3.0 05 70.30", null))
        assertFalse(PictureModes.needsOsRelease("OLED65C6PUA", null, "11.1.0"))
        for (m in listOf("OLED65C4PUA", "OLED77W6WUA", "OLED55CS6LA", "65QNED86B6B", null)) {
            assertFalse(m.toString(), PictureModes.needsOsRelease(m, null, null))
        }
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

    /** Two saved TVs, the first one active. */
    private fun twoTvs(): Triple<MemPrefs, String, String> {
        val prefs = MemPrefs()
        prefs.edit().putString("tv_ip", "10.0.0.1").apply()
        val first = TvStore.activeId(prefs)!!
        prefs.edit().putString("tv_ip", "10.0.0.2").apply()
        val second = TvStore.addFromLive(prefs, "Other").id
        TvStore.switchTo(prefs, first)
        PictureModes.noteModel(prefs, first, "OLED65C4PUA")
        PictureModes.noteModel(prefs, second, "OLED65C4PUA")
        return Triple(prefs, first, second)
    }

    private fun shown(prefs: MemPrefs, current: String?) =
        PictureModes.forSavedTv(prefs, TvStore.activeId(prefs), current).map { it.first }

    @Test fun `a mode outside the list stays once another one is active`() {
        val (prefs, first, _) = twoTvs()
        assertEquals(modern + "personalized", shown(prefs, "personalized"))
        assertEquals(modern + "personalized", shown(prefs, "cinema"))
        assertEquals(modern + "personalized" + "cinemaHome", shown(prefs, "cinemaHome"))
        assertEquals(modern + "personalized" + "cinemaHome", shown(prefs, null))
        assertEquals(
            listOf("Personalized Picture", "Cinema Home"),
            PictureModes.forSavedTv(prefs, first, "cinema").takeLast(2).map { it.second },
        )
    }

    @Test fun `learned modes belong to one TV`() {
        val (prefs, first, second) = twoTvs()
        shown(prefs, "personalized")
        TvStore.switchTo(prefs, second)
        assertEquals(modern, shown(prefs, "cinema"))
        assertEquals(modern + "cinemaHome", shown(prefs, "cinemaHome"))
        TvStore.switchTo(prefs, first)
        assertEquals(modern + "personalized", shown(prefs, "cinema"))
    }

    @Test fun `removing a TV drops what was remembered about it`() {
        val (prefs, first, _) = twoTvs()
        shown(prefs, "personalized")
        PictureModes.noteOsRelease(prefs, first, "9.2.2")
        TvStore.remove(prefs, first)
        assertEquals(emptyList<String>(), prefs.all.keys.filter { it.endsWith(first) })
    }

    @Test fun `another model on the same entry forgets the old modes`() {
        val (prefs, first, _) = twoTvs()
        shown(prefs, "personalized")
        PictureModes.noteModel(prefs, first, "OLED65C4PUA")
        assertEquals(modern + "personalized", shown(prefs, "cinema"))
        PictureModes.noteModel(prefs, first, "OLED65C34LA")
        assertEquals(modern, shown(prefs, "cinema"))
    }

    /** Opens the picker on a TV only its webOS version can place, and counts how often it is asked. */
    private fun timesAsked(greeting: String?): Int {
        val (prefs, first, _) = twoTvs()
        PictureModes.noteModel(prefs, first, "OLED65C6PUA")
        var asked = 0
        repeat(3) {
            PictureModes.askOsRelease(prefs, first) { asked++; greeting?.let { g -> PictureModes.osReleaseOf(g) } }
        }
        return asked
    }

    @Test fun `a failed hello is asked only once per run`() {
        assertEquals(1, timesAsked(null))
        assertEquals(1, timesAsked("not json"))
    }

    @Test fun `a hello without a version is asked only once per run`() {
        assertEquals(1, timesAsked("""{"type":"hello","id":"hello","payload":{"deviceOS":"webOS"}}"""))
    }

    @Test fun `an answered hello is stored and another TV is still asked`() {
        val (prefs, first, second) = twoTvs()
        for (tv in listOf(first, second)) PictureModes.noteModel(prefs, tv, "OLED65C6PUA")
        PictureModes.askOsRelease(prefs, first) { null }
        PictureModes.askOsRelease(prefs, second) {
            PictureModes.osReleaseOf("""{"type":"hello","payload":{"deviceOSReleaseVersion":"11.1.0"}}""")
        }
        assertEquals("11.1.0", prefs.getString("tv_os_$second", null))
        assertEquals(null, prefs.getString("tv_os_$first", null))
    }

    @Test fun `another model on the same entry is asked again`() {
        val (prefs, first, _) = twoTvs()
        PictureModes.noteModel(prefs, first, "OLED65C6PUA")
        PictureModes.askOsRelease(prefs, first) { null }
        PictureModes.noteModel(prefs, first, "OLED55C6V")
        var asked = 0
        PictureModes.askOsRelease(prefs, first) { asked++; null }
        assertEquals(1, asked)
    }

    @Test fun `another model drops the software version and refused mark`() {
        val (prefs, first, _) = twoTvs()
        TypingSupport.noteVersion(prefs, "webOSTV 3.0 05 70.30")
        TypingSupport.markRefused(prefs)
        PictureModes.noteModel(prefs, first, "OLED65C6PUA")
        assertEquals(null, TypingSupport.softwareVersion(prefs))
        assertFalse(TypingSupport.isRefused(prefs))
        assertTrue(PictureModes.needsOsRelease(prefs, first))
    }

    @Test fun `the first recorded model keeps the software version and refused mark`() {
        val prefs = MemPrefs()
        prefs.edit().putString("tv_ip", "10.0.0.1").apply()
        TypingSupport.noteVersion(prefs, "webOSTV 3.0 05 70.30")
        TypingSupport.markRefused(prefs)
        PictureModes.noteModel(prefs, TvStore.activeId(prefs), "OLED55C6P")
        assertEquals("webOSTV 3.0 05 70.30", TypingSupport.softwareVersion(prefs))
        assertTrue(TypingSupport.isRefused(prefs))
    }

    @Test fun `HDR ids are not remembered`() {
        val (prefs, _, _) = twoTvs()
        for (c in listOf(null, "", "expert1", "hdrCinema", "hdrTechnicolor", "dolbyHdrGame", "technicolorHdrVivid")) {
            assertEquals(c.toString(), modern, shown(prefs, c))
        }
        assertEquals(modern, shown(prefs, "cinema"))
    }

    @Test fun `hdrEffect is an SDR mode`() {
        val (prefs, first, _) = twoTvs()
        PictureModes.noteModel(prefs, first, "OLED55B9SLA")
        shown(prefs, "hdrEffect")
        assertEquals("hdrEffect" to "HDR Effect", PictureModes.forSavedTv(prefs, first, "cinema").last())
    }
}
