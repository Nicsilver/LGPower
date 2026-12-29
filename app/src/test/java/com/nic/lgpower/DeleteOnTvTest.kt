package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A field on the TV. [onePerCall] is webOS 1.4, which takes one character whatever the count. */
private class Tv(var text: String, val onePerCall: Boolean = false) {
    val calls = mutableListOf<Int>()

    fun delete(count: Int): TypeResult {
        calls.add(count)
        repeat(if (onePerCall) 1 else count) { text = text.substring(0, TvBackspace.from(text, text.length)) }
        return TypeResult.Typed
    }
}

private fun frame(focus: Boolean, length: Int? = null) = JSONObject().put("payload", JSONObject().put("currentWidget",
    JSONObject().put("focus", focus).also { if (length != null) it.put("surroundingTextLength", length) }))

class DeleteOnTvTest {
    @Test fun aTvThatHonoursTheCountGetsOneCall() {
        val tv = Tv("abcdef")
        assertEquals(TypeResult.Typed, deleteOnTv(4, false, { null }, tv::delete))
        assertEquals(listOf(4), tv.calls)
        assertEquals("ab", tv.text)
    }

    @Test fun aTvThatDeletesOnePerCallGetsAsManyCalls() {
        val tv = Tv("abcdef", onePerCall = true)
        assertEquals(TypeResult.Typed, deleteOnTv(4, true, { null }, tv::delete))
        assertEquals(listOf(1, 1, 1, 1), tv.calls)
        assertEquals("ab", tv.text)
    }

    @Test fun singleDeletesTakeNoMoreOnATvThatHonoursTheCount() {
        val tv = Tv("abcdef")
        deleteOnTv(4, true, { null }, tv::delete)
        assertEquals("ab", tv.text)
    }

    @Test fun anErrorEndsTheRun() {
        var calls = 0
        val lost = TypeResult.Failed("Can't reach the TV")
        assertEquals(lost, deleteOnTv(5, true, { null }) { if (++calls == 3) lost else TypeResult.Typed })
        assertEquals(3, calls)
    }

    @Test fun anotherFieldEndsTheRun() {
        val tv = Tv("abcdef", onePerCall = true)
        val result = deleteOnTv(5, true, { if (tv.calls.size == 2) DELETE_FIELD_CHANGED else null }, tv::delete)
        assertEquals(TypeResult.Failed(DELETE_FIELD_CHANGED), result)
        assertEquals("abcd", tv.text)
    }

    @Test fun lettersTypedDuringTheRunGoAfterIt() {
        val sent = mutableListOf<String>()
        var finish: (() -> Unit)? = null
        val queue = TypeQueue({ op, done ->
            when (op) {
                is TypeOp.Delete -> finish = {
                    done(deleteOnTv(op.count, true, { null }) { sent.add("delete"); TypeResult.Typed })
                }
                is TypeOp.Insert -> { sent.add(op.text); done(TypeResult.Typed) }
                else -> {}
            }
        }, { _, _ -> })
        queue.add(TypeOp.Delete(3))
        queue.add(TypeOp.Insert("x"))
        finish!!()
        assertEquals(listOf("delete", "delete", "delete", "x"), sent)
    }

    @Test fun onlyWebOs1IgnoresTheCount() {
        assertTrue(releaseIgnoresDeleteCount("1.4.0"))
        for (release in listOf("3.9.0", "9.2.2", "11.2.0", "10")) assertFalse(releaseIgnoresDeleteCount(release))
    }

    @Test fun aTvWithAPowerServiceIsNotAskedForItsRelease() {
        val asked = { throw AssertionError("asked for the release") }
        assertFalse(ignoresDeleteCount(null, asked))
        assertFalse(ignoresDeleteCount("401 insufficient permissions", asked))
    }

    @Test fun withoutAPowerServiceTheReleaseDecides() {
        val missing = "404 no such service or method"
        assertTrue(ignoresDeleteCount(missing) { "1.4.0" })
        assertTrue(ignoresDeleteCount(missing) { null })
        // A newer TV says the same until its services are up
        assertFalse(ignoresDeleteCount(missing) { "9.2.2" })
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
