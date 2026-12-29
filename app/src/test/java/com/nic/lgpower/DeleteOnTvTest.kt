package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.junit.Assert.assertEquals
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
}
