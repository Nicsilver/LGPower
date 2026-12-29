package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A field on the TV. */
private class Tv(var text: String) {
    val calls = mutableListOf<Int>()

    fun delete(count: Int): TypeResult {
        calls.add(count)
        text = text.substring(0, TvBackspace.from(text, text.length))
        return TypeResult.Typed
    }
}

private fun frame(focus: Boolean, length: Int? = null) = JSONObject().put("payload", JSONObject().put("currentWidget",
    JSONObject().put("focus", focus).also { if (length != null) it.put("surroundingTextLength", length) }))

class DeleteOnTvTest {
    @Test fun aRunIsOneCallOfOneForEachLetter() {
        val tv = Tv("abcdef")
        assertEquals(TypeResult.Typed, deleteOnTv(4, { null }, tv::delete))
        assertEquals(listOf(1, 1, 1, 1), tv.calls)
        assertEquals("ab", tv.text)
    }

    @Test fun anErrorEndsTheRun() {
        var calls = 0
        val lost = TypeResult.Failed("Can't reach the TV")
        assertEquals(lost, deleteOnTv(5, { null }) { if (++calls == 3) lost else TypeResult.Typed })
        assertEquals(3, calls)
    }

    @Test fun aClosedSheetOrAnotherFieldEndsTheRun() {
        val tv = Tv("abcdef")
        val result = deleteOnTv(5, { if (tv.calls.size == 2) DELETE_FIELD_CHANGED else null }, tv::delete)
        assertEquals(TypeResult.Failed(DELETE_FIELD_CHANGED), result)
        assertEquals("abcd", tv.text)
    }

    @Test fun aLoneBackspaceStillGoesOutAfterTheSheetCloses() {
        val tv = Tv("ab")
        assertEquals(TypeResult.Typed, deleteOnTv(1, { DELETE_KEYBOARD_CLOSED }, tv::delete))
        assertEquals("a", tv.text)
    }

    @Test fun theAddressBarsFocusReportsDoNotEndTheRun() {
        val tv = Tv("abcdef")
        var length = tv.text.length
        var changes = 0
        val result = deleteOnTv(4, { if (changes > 0) DELETE_FIELD_CHANGED else null }) { n ->
            tv.delete(n).also {
                // What the C4 sends after a delete there
                val report = frame(true, tv.text.length).also { it.getJSONObject("payload").put("focusChanged", true) }
                if (keyboardFieldChanged(report, keyboardFocusMoved(report), length)) changes++
                length = tv.text.length
            }
        }
        assertEquals(TypeResult.Typed, result)
        assertEquals("ab", tv.text)
    }

    @Test fun aCutGoesLetterByLetterAheadOfLaterLetters() {
        val sent = mutableListOf<String>()
        var finish: (() -> Unit)? = null
        val queue = TypeQueue({ op, done ->
            when (op) {
                is TypeOp.Delete -> finish = {
                    done(deleteOnTv(op.count, { null }) { sent.add("delete $it"); TypeResult.Typed })
                }
                is TypeOp.Insert -> { sent.add(op.text); done(TypeResult.Typed) }
                else -> {}
            }
        }, { _, _ -> })
        queue.add(TypeOp.Delete(3))
        queue.add(TypeOp.Insert("x"))
        finish!!()
        assertEquals(listOf("delete 1", "delete 1", "delete 1", "x"), sent)
    }

    @Test fun aLostFocusOrAnotherFieldIsSeen() {
        assertTrue(keyboardFieldChanged(frame(false), false, 6))
        // From one field to the next the TV first repeats the old length and says the focus moved
        assertTrue(keyboardFieldChanged(frame(true, 6), true, 6))
        assertTrue(keyboardFieldChanged(frame(true, 9), true, 6))
        assertTrue(keyboardFieldChanged(frame(true), true, null))
    }

    @Test fun ourOwnDeletesAndLateLettersAreNot() {
        assertFalse(keyboardFieldChanged(frame(true, 5), false, 6))
        // The browser's address bar claims a move after a backspace
        assertFalse(keyboardFieldChanged(frame(true, 5), true, 6))
        // The report of a letter sent before the delete can arrive during it
        assertFalse(keyboardFieldChanged(frame(true, 7), false, 6))
    }
}
