package com.nic.lgpower

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The report sequences are the ones an LG C4 sends
class FieldWatchTest {
    private var time = 10_000L
    private val watch = FieldWatch { time }

    private fun report(length: Int?, moved: Boolean = false, focus: Boolean = true): Boolean {
        val widget = JSONObject().put("focus", focus)
        if (length != null) widget.put("surroundingTextLength", length)
        val frame = JSONObject().put("payload", JSONObject().put("currentWidget", widget).put("focusChanged", moved))
        return watch.report(frame, moved)
    }

    private fun delete() { time += 55; watch.deleting() }

    @Test fun theLengthIsOnlyTrustedOnceOurTextHasShown() {
        assertNull(watch.textLength())
        report(6)
        time += 1_000
        assertEquals(TextLength(6, 1), watch.textLength())
        for (edit in listOf(watch::inserting, watch::entering)) {
            edit()
            time += LEFTOVER_SETTLE_MS - 1
            assertNull(watch.textLength())
            time += 1
            assertEquals(6, watch.textLength()?.length)
        }
        delete()
        report(5)
        assertEquals(TextLength(5, 1), watch.textLength())
        report(5)
        report(8)
        assertEquals(TextLength(8, 3), watch.textLength())
        report(null)
        assertNull(watch.textLength())
        report(8, focus = false)
        assertNull(watch.textLength())
    }

    @Test fun theAddressBarsClaimsAfterOurDeletesAreNoMove() {
        report(26)
        for (length in 25 downTo 0) {
            delete()
            // Either a plain report and a claim with the same length, or the claim alone
            if (length % 2 == 0) assertFalse(report(length))
            assertFalse(report(length, moved = true))
        }
        assertEquals(0, watch.changes)
    }

    @Test fun norAreAnEmojiAndAFastRunWithReportsLeftOut() {
        report(40)
        delete()
        assertFalse(report(38, moved = true))
        repeat(6) { watch.deleting() }
        assertFalse(report(37, moved = true))
        assertFalse(report(32, moved = true))
    }

    @Test fun norAreLettersTypedRightAfterADelete() {
        report(20)
        delete()
        watch.inserting()
        assertFalse(report(19, moved = true))
        assertFalse(report(26))
        assertFalse(report(26, moved = true))
    }

    @Test fun aMoveDuringOurDeletesIsSeenOnceTheNewFieldReports() {
        report(26)
        delete()
        assertFalse(report(25))
        delete()
        assertFalse(report(24, moved = true))
        assertTrue(report(3))
        assertEquals(1, watch.changes)
    }

    @Test fun leavingTheAddressBarForAPageFieldIsAMove() {
        report(27)
        delete()
        assertTrue(report(24, moved = true))
    }

    @Test fun fromAnEmptyFieldToOneWithText() {
        report(1)
        delete()
        report(0)
        repeat(20) { delete() }
        assertFalse(report(0, moved = true))
        assertTrue(report(3))
    }

    @Test fun withoutADeleteOfOursAClaimIsAMove() {
        report(6)
        assertTrue(report(6, moved = true))
        assertFalse(report(9))
        delete()
        assertFalse(report(8))
        time += 500
        assertTrue(report(8, moved = true))
    }

    @Test fun aFieldThatTakesOverWithoutALengthIsAMove() {
        report(6)
        delete()
        assertFalse(report(5, moved = true))
        assertTrue(report(null))
        // Reports that never have a length say nothing against our own delete
        delete()
        assertFalse(report(null, moved = true))
    }

    @Test fun noFieldLeftAlwaysCounts() {
        report(6)
        delete()
        assertTrue(report(null, focus = false))
    }

    @Test fun lettersReportedLateAreNoMove() {
        report(6)
        delete()
        assertFalse(report(7))
        assertFalse(report(6))
    }
}
