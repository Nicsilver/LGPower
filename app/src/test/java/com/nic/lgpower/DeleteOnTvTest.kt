package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.junit.Assert.assertEquals
import org.junit.Test

private const val LOST = -1L

/** A field on a TV [roundTrip] away, on a clock that only moves when something waits. */
private class Tv(var text: String, var roundTrip: Long = 5) {
    var time = 10_000L
    /** A delete sooner than this after the last one that arrived is lost, as on webOS 1.4. */
    var dropUnder = 50L
    /** Deletes to lose whatever their timing, by number. */
    var lose = emptySet<Int>()
    var onSleep: () -> Unit = {}
    var reports = 0
    val sent = mutableListOf<Long>()
    val slept = mutableListOf<Long>()
    private var arrivedAt = LOST

    val pacer = EditPacer({ time }, { slept.add(it); time += it; onSleep() })

    fun field() = TextLength(text.length, reports, 0)

    fun delete(count: Int): TypeResult {
        assertEquals(1, count)
        sent.add(time)
        val early = arrivedAt != LOST && time - arrivedAt < dropUnder
        arrivedAt = time
        if (!early && sent.size !in lose && text.isNotEmpty()) {
            text = text.substring(0, TvBackspace.from(text, text.length))
            reports++
        }
        time += roundTrip
        return TypeResult.Typed
    }

    fun insert(added: String) {
        pacer.awaitGap()
        sent.add(time)
        text += added
        reports++
        time += roundTrip
    }

    fun run(count: Int, followed: () -> Boolean = { false }, stop: () -> String? = { null }) =
        pacer.deleteOnTv(count, stop, ::field, followed, ::delete)

    fun gaps() = sent.zipWithNext { a, b -> b - a }
}

class DeleteOnTvTest {
    @Test fun aRunOnAFastTvKeepsTheGapAndLosesNothing() {
        val tv = Tv("1234567890")
        assertEquals(TypeResult.Typed, tv.run(10))
        assertEquals("", tv.text)
        assertEquals(List(9) { DELETE_GAP_MS }, tv.gaps())
    }

    @Test fun aSlowRoundTripIsNotSlowedFurther() {
        val tv = Tv("abcdef", roundTrip = 120)
        tv.run(4, followed = { true })
        assertEquals(listOf(120L, 120L, 120L), tv.gaps())
        assertEquals(emptyList<Long>(), tv.slept)
    }

    @Test fun onlyTheRestOfTheGapIsWaited() {
        val tv = Tv("abc", roundTrip = 30)
        tv.run(2, followed = { true })
        assertEquals(listOf(40L), tv.slept)
    }

    @Test fun textAfterADeleteWaitsAcrossTheQueue() {
        val tv = Tv("teh ")
        lateinit var start: () -> Unit
        lateinit var queue: TypeQueue
        queue = TypeQueue({ op, done ->
            when (op) {
                is TypeOp.Delete -> start = { done(tv.run(op.count, followed = { queue.backlog })) }
                is TypeOp.Insert -> { tv.insert(op.text); done(TypeResult.Typed) }
                else -> {}
            }
        }, { _, _ -> })
        queue.add(TypeOp.Delete(3))
        queue.add(TypeOp.Insert("he "))
        start()
        assertEquals("the ", tv.text)
        // Three deletes and the word, and no settle before it
        assertEquals(listOf(70L, 70L, 70L), tv.gaps())
    }

    @Test fun aLoneBackspaceAndUnrelatedTextAreNotDelayed() {
        val tv = Tv("ab")
        tv.insert("c")
        tv.time += 1_000
        tv.run(1)
        tv.time += DELETE_GAP_MS
        tv.run(1)
        tv.time += DELETE_GAP_MS
        tv.insert("d")
        assertEquals(emptyList<Long>(), tv.slept)
    }

    @Test fun separateBackspacesKeepTheGapToo() {
        val tv = Tv("abc")
        tv.run(1)
        tv.run(1)
        assertEquals("a", tv.text)
        assertEquals(listOf(DELETE_GAP_MS), tv.gaps())
    }

    @Test fun anErrorEndsTheRun() {
        var calls = 0
        val lost = TypeResult.Failed("Can't reach the TV")
        val pacer = EditPacer({ 0 }, {})
        assertEquals(lost, pacer.deleteOnTv(5, { null }) { if (++calls == 3) lost else TypeResult.Typed })
        assertEquals(3, calls)
    }

    @Test fun aClosedSheetOrAnotherFieldDuringAWaitEndsTheRun() {
        val tv = Tv("abcdef")
        var reason: String? = null
        tv.onSleep = { if (tv.sent.size == 2) reason = DELETE_FIELD_CHANGED }
        assertEquals(TypeResult.Failed(DELETE_FIELD_CHANGED), tv.run(5, stop = { reason }))
        assertEquals("abcd", tv.text)
    }

    @Test fun aLoneBackspaceStillGoesOutAfterTheSheetCloses() {
        val tv = Tv("abc")
        tv.run(1, stop = { DELETE_KEYBOARD_CLOSED })
        tv.run(1, stop = { DELETE_KEYBOARD_CLOSED })
        assertEquals("a", tv.text)
    }

    @Test fun aLostDeleteIsSentOnceMore() {
        val tv = Tv("keep1234567890").apply { lose = setOf(4) }
        assertEquals(TypeResult.Typed, tv.run(10))
        assertEquals("keep", tv.text)
        assertEquals(11, tv.sent.size)
    }

    @Test fun twoLostDeletesAreSentOnceMoreAndKeepTheGap() {
        val tv = Tv("keep1234567890").apply { lose = setOf(4, 10) }
        tv.run(10)
        assertEquals("keep", tv.text)
        assertEquals(12, tv.sent.size)
        assertEquals(DELETE_GAP_MS, tv.gaps().last())
    }

    @Test fun thereIsOneSuchRoundOnly() {
        val tv = Tv("keep1234567890").apply { lose = setOf(4, 11) }
        tv.run(10)
        assertEquals("keep1", tv.text)
        assertEquals(11, tv.sent.size)
    }

    @Test fun typingThatArrivesDuringTheSettleEndsTheCheck() {
        val tv = Tv("keep1234").apply { lose = setOf(2) }
        var typed = false
        tv.onSleep = { if (tv.sent.size == 4) typed = true }
        tv.run(4, followed = { typed })
        assertEquals(4, tv.sent.size)
        // Given up at the next look, not after the whole settle
        assertEquals(20L, tv.slept.last())
    }

    @Test fun aSheetClosedDuringTheSettleIsNotAFailure() {
        val tv = Tv("keep1234").apply { lose = setOf(2) }
        var reason: String? = null
        tv.onSleep = { if (tv.sent.size == 4) reason = DELETE_KEYBOARD_CLOSED }
        assertEquals(TypeResult.Typed, tv.run(4, stop = { reason }))
        assertEquals(4, tv.sent.size)
    }

    @Test fun nothingIsSentWhenTheFieldIsNotKnownBeforeOrAfter() {
        for (known in listOf(0, 1)) {
            val tv = Tv("keep1234").apply { lose = setOf(2) }
            var asked = 0
            tv.pacer.deleteOnTv(4, { null }, { if (asked++ < known) tv.field() else null }, { false }, tv::delete)
            assertEquals(4, tv.sent.size)
        }
    }

    @Test fun onlyACertainShortfallCounts() {
        val before = TextLength(20, 5, 0)
        fun missed(length: Int, reports: Int = 9, rises: Int = 0, count: Int = 10) =
            missedDeletes(count, before, TextLength(length, reports, rises))
        assertEquals(1, missed(11))
        assertEquals(2, missed(12))
        assertEquals(0, missed(10))
        // Emoji take more than one unit each
        assertEquals(0, missed(4))
        // No report since, something else wrote, no drop at all, more than dropped calls explain
        assertEquals(0, missed(11, reports = 5))
        assertEquals(0, missed(11, rises = 1))
        assertEquals(0, missed(20, count = 2))
        assertEquals(0, missed(13))
        assertEquals(0, missedDeletes(10, before, null))
        // More deletes than the field had letters: only what is still there
        assertEquals(1, missedDeletes(10, TextLength(6, 5, 0), TextLength(1, 9, 0)))
    }
}
