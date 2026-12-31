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
    var stalls = 0
    /** Letters beyond this are not in the report. */
    var window = Int.MAX_VALUE
    private val length get() = minOf(text.length, window)
    var reported = text.length
    /** Deletes the TV takes but never reports, by number. */
    var unreported = emptySet<Int>()
    val sent = mutableListOf<Long>()
    val slept = mutableListOf<Long>()
    private var arrivedAt = LOST

    val pacer = EditPacer({ time }, { slept.add(it); time += it; onSleep() })

    fun field() = TextLength(minOf(reported, window), stalls)

    fun delete(count: Int): TypeResult {
        assertEquals(1, count)
        sent.add(time)
        val early = arrivedAt != LOST && time - arrivedAt < dropUnder
        arrivedAt = time
        if (!early && sent.size !in lose && text.isNotEmpty()) {
            text = text.substring(0, TvBackspace.from(text, text.length))
            if (sent.size !in unreported) report()
        }
        time += roundTrip
        return TypeResult.Typed
    }

    fun report() {
        if (length >= minOf(reported, window)) stalls++
        reported = text.length
    }

    fun insert(added: String) {
        pacer.awaitGap()
        sent.add(time)
        text += added
        report()
        time += roundTrip
    }

    fun press() = pacer.deleteOnTv(1, { null }, backspace = true, send = ::delete)

    fun run(count: Int, followed: () -> Boolean = { false }, stop: () -> String? = { null }) =
        pacer.deleteOnTv(count, stop, false, ::field, followed, ::delete)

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

    @Test fun aHeldBackspaceKeepsItsRateAndWhatFollowsItWaits() {
        val tv = Tv("12345678901234567890").apply { dropUnder = 0 }
        repeat(4) { tv.press(); tv.time += 50 }
        assertEquals(emptyList<Long>(), tv.slept)
        assertEquals(listOf(55L, 55L, 55L), tv.gaps())
        // The keyboard was faster than the TV, so its repeats piled up
        tv.pacer.deleteOnTv(3, { null }, backspace = true, send = tv::delete)
        assertEquals(listOf(5L, 5L), tv.gaps().takeLast(2))
        assertEquals(emptyList<Long>(), tv.slept)
        tv.insert("x")
        assertEquals(DELETE_GAP_MS, tv.gaps().last())
        tv.press()
        tv.run(2)
        assertEquals(listOf(DELETE_GAP_MS, DELETE_GAP_MS), tv.gaps().takeLast(2))
        // A press after another delete
        tv.press()
        assertEquals(DELETE_GAP_MS, tv.gaps().last())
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
        val tv = Tv("keep1234567890").apply { lose = setOf(4, 9) }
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
            tv.pacer.deleteOnTv(4, { null }, field = { if (asked++ < known) tv.field() else null }, send = tv::delete)
            assertEquals(4, tv.sent.size)
        }
    }

    @Test fun nothingMoreIsDeletedWhenTheReportsMayBeWrong() {
        val cases = listOf<Pair<String, Tv.() -> Unit>>(
            "the last report never came" to { unreported = setOf(10) },
            "the last two never came" to { unreported = setOf(9, 10) },
            "text from before was never reported" to { reported -= 1 },
            "only a window of the text is reported" to { window = text.length - 1 },
            "someone typed on the TV" to { onSleep = { if (sent.size == 5) { text += "x"; report(); onSleep = {} } } },
        )
        for ((name, change) in cases) {
            val tv = Tv("keep1234567890").apply(change)
            tv.run(10)
            assertEquals(name, 10, tv.sent.size)
        }
    }

    @Test fun onlyACertainShortfallCounts() {
        val before = TextLength(20, 5)
        fun missed(length: Int, count: Int = 10, stalls: Int = 5, first: Int = 19, last: Int = length + 1) =
            missedDeletes(count, before, TextLength(first, 5), TextLength(last, 5), TextLength(length, stalls))
        assertEquals(1, missed(11))
        assertEquals(2, missed(12))
        assertEquals(0, missed(10))
        // Emoji take more than one unit each
        assertEquals(0, missed(4))
        assertEquals(0, missed(11, stalls = 6))
        assertEquals(0, missed(11, first = 20))
        assertEquals(0, missed(11, last = 11))
        // More than dropped calls explain
        assertEquals(0, missed(13))
        // More deletes than the field had letters: only what is still there
        assertEquals(1, missed(1, count = 30))
    }
}
