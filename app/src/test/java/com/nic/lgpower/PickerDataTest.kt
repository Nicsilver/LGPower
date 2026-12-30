package com.nic.lgpower

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerDataTest {

    private val entries = PickerCatalog.build(
        apps = listOf("netflix" to "Netflix", "com.webos.app.browser" to "Web Browser", "tv2" to "TV 2 Play"),
        inputs = listOf("HDMI_1" to "PlayStation 5", "HDMI_2" to "HDMI 2"),
        pictureModes = listOf("cinema" to "Cinema"))

    private fun found(query: String) = searchButtons(entries, query).map { it.entry.id }

    @Test fun everyActionIsOnThePage() {
        val ids = entries.map { it.id }.toSet()
        assertEquals(emptyList<String>(), ButtonActions.fixed.map { it.id }.filterNot { it in ids })
    }

    @Test fun nothingIsListedTwice() = assertEquals(entries.size, entries.map { it.id }.toSet().size)

    @Test fun aNameIsFoundByItsStartFirst() {
        assertEquals(listOf("app:netflix", "app:com.webos.app.browser"), found("net"))
        assertEquals("internet", searchButtons(entries, "net")[1].alias)
    }

    @Test fun otherWordsFindAButton() {
        assertEquals("guide", found("tv guide").first())
        assertEquals("digit_2", found("two").first())
        assertEquals("digit_2", found("2").first())
        assertTrue("subtitles" in found("captions"))
        assertTrue("input:HDMI_1" in found("playstation"))
        assertTrue("picture_mode:cinema" in found("cinema picture"))
        assertTrue("sound_mode:standard" in found("sound standard"))
    }

    @Test fun aWordNothingHasFindsNothing() {
        assertEquals(emptyList<String>(), found("hulu"))
        assertEquals(emptyList<String>(), found("  "))
    }

    @Test fun anInputSaysWhatIsOnItOnlyWhenThatIsNews() {
        assertEquals("PlayStation 5", entries.first { it.id == "input:HDMI_1" }.sub)
        assertNull(entries.first { it.id == "input:HDMI_2" }.sub)
    }

    @Test fun whiteTextStaysReadable() {
        listOf(0xFFFFFFFF, 0xFFFFEE00, 0xFF00E5FF, 0xFF1DB954, 0xFFE5A00D).forEach {
            assertTrue(contrastWithWhite(readableUnderWhite(it.toInt())) >= 4.5)
        }
        assertEquals(0xFFAA0A12.toInt(), readableUnderWhite(0xFFAA0A12.toInt()))
    }

    @Test fun columnsAreEvenWhenTheWordsAllow() =
        assertArrayEquals(intArrayOf(97, 97, 96), fitColumns(306, 8, intArrayOf(50, 60, 70), intArrayOf(40, 40, 40), false))

    @Test fun aColumnWithLongerWordsMayBeTheWiderOne() =
        assertArrayEquals(intArrayOf(86, 116), fitColumns(210, 8, intArrayOf(80, 110), intArrayOf(40, 60), true))

    @Test fun wordsThatDoNotFitAskForFewerColumns() =
        assertNull(fitColumns(210, 8, intArrayOf(200, 200), intArrayOf(120, 120), true))

    @Test fun wrappingIsOnlyUsedWhenAllowed() {
        assertNull(fitColumns(210, 8, intArrayOf(150, 40), intArrayOf(60, 40), false, wrap = false))
        assertArrayEquals(intArrayOf(101, 101), fitColumns(210, 8, intArrayOf(150, 40), intArrayOf(60, 40), false))
    }

    // One letter is one unit wide at size 1
    private val width = { text: String, sp: Float -> text.length * sp }

    @Test fun aCrowdedRowShrinksItsNamesBeforeShorteningThem() {
        val names = listOf("Screen Off" to "Screen", "Mute" to "Mute")
        assertEquals(RowNames(11f, listOf("Screen Off", "Mute")), crowdedNames(names, 110f, width))
        assertEquals(RowNames(10f, listOf("Screen Off", "Mute")), crowdedNames(names, 100f, width))
        assertEquals(RowNames(9f, listOf("Screen", "Mute")), crowdedNames(names, 60f, width))
        assertNull(crowdedNames(names, 40f, width))
    }

    @Test fun modesHaveShortNamesAndDigitsAreWrittenOut() {
        assertEquals("Standard", ButtonActions.find("sound_mode:standard")?.short)
        assertEquals("Two", ButtonActions.find("digit_2")?.label)
        assertEquals("2", ButtonActions.find("digit_2")?.description)
        assertEquals("Dash", ButtonActions.find("dash")?.label)
    }

    @Test fun theListKeepsTheDigitItself() {
        val two = entries.first { it.id == "digit_2" }
        assertEquals(listOf("2", "2", "Two"), listOf(two.name, two.tile, two.called))
    }
}
