package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardLogicTest {
    @Test fun diffIsBackspacesToTheSharedStartThenAnInsert() {
        assertEquals(TextEdit(0, "c"), TextDiff.between("ab", "abc"))
        assertEquals(TextEdit(1, ""), TextDiff.between("abc", "ab"))
        assertEquals(TextEdit(2, "he "), TextDiff.between("teh", "the "))
        assertEquals(TextEdit(0, "pasted text"), TextDiff.between("", "pasted text"))
        assertEquals(TextEdit(0, ""), TextDiff.between("same", "same"))
        // Editing in the middle retypes the tail, since the TV only deletes backwards
        assertEquals(TextEdit(4, "Xllo"), TextDiff.between("hello", "hXllo"))
    }

    @Test fun diffCountsAnEmojiAsOneBackspaceAndNeverSplitsIt() {
        assertEquals(TextEdit(1, ""), TextDiff.between("a😀", "a"))
        assertEquals(TextEdit(1, "😁"), TextDiff.between("a😀", "a😁"))
    }

    /** Counted on an LG C4 (webOS 24): backspaces until only the text before is left. */
    @Test fun backspacesPerEmojiMatchTheTv() {
        val presses = mapOf(
            "😀" to 1, "❤️" to 1, "👍🏽" to 1, "🇩🇰" to 1, "🇩🇰🇸🇪" to 2, "👨‍👩‍👧‍👦" to 1, "👩🏽‍💻" to 1, "1️⃣" to 1,
            "🏳️‍🌈" to 1, "❤️‍🔥" to 1, "😀🏽" to 2, "👨🏻‍🤝‍👨🏿" to 3, "🫱🏻‍🫲🏿" to 3,
            "å" to 1, "한" to 1, "e\u0301" to 2, "कि" to 2, "กำ" to 2,
            "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F" to 7)
        for ((emoji, count) in presses)
            assertEquals(emoji, TextEdit(count, ""), TextDiff.between("abc$emoji", "abc"))
    }

    @Test fun changingPartOfAnEmojiTypesAllOfItAgain() {
        assertEquals(TextEdit(1, "👨‍👩‍👦"), TextDiff.between("a👨‍👩‍👧", "a👨‍👩‍👦"))
        assertEquals(TextEdit(1, "👍🏿"), TextDiff.between("a👍🏽", "a👍🏿"))
        assertEquals(TextEdit(0, "‍👧"), TextDiff.between("a👨‍👩", "a👨‍👩‍👧"))
    }

    @Test fun addingToOrTakingFromASentEmojiLeavesTheSameTextOnTheTv() {
        val steps = listOf("ab", "ab👍", "ab👍🏽", "ab👍", "ab👍🏿x", "ab👍x", "ab👨", "ab👨\u200D", "ab👨‍👩", "ab👨‍👩‍👧", "ab👨‍👩",
            "ab👨🏻‍🤝‍👨🏿", "ab👨🏻", "ab❤", "ab❤️", "ab❤️‍🔥", "ab❤", "ab1", "ab1️⃣", "ab1", "ab🇩", "ab🇩🇰", "ab🇩🇰🇸",
            "ab🇩🇰", "ab🇩🇪", "abe", "abe\u0301", "abe", "ab")
        for (old in steps) for (new in steps) {
            val edit = TextDiff.between(old, new)
            var end = old.length
            repeat(edit.deletes) { assertTrue("$old to $new", end > 0); end = TvBackspace.from(old, end) }
            assertEquals("$old to $new", new, old.substring(0, end) + edit.insert)
            assertTrue("$old to $new", end >= 2 || !new.startsWith("ab"))
        }
    }

    @Test fun composingLatinGoesAtOnce() {
        assertEquals("hel", ComposingText.ready("hel", 0, 3, ""))
        assertEquals("go straße", ComposingText.ready("go straße", 3, 9, "go "))
    }

    @Test fun composingKoreanJapaneseAndChineseWaitsForTheCommit() {
        assertEquals("", ComposingText.ready("ㅎ", 0, 1, ""))
        assertEquals("안", ComposingText.ready("안녕", 1, 2, "안"))
        assertEquals("go ", ComposingText.ready("go にほ", 3, 5, "go "))
        assertEquals("", ComposingText.ready("ｋ", 0, 1, ""))
        assertEquals("你", ComposingText.ready("你好", 1, 2, "你"))
        assertEquals("안녕", ComposingText.ready("안녕", -1, -1, "안"))
        // The span can be reported backwards
        assertEquals("a", ComposingText.ready("a한", 2, 1, "a"))
    }

    @Test fun aReopenedSyllableTheTvHasIsNotDeleted() {
        assertEquals("하", ComposingText.ready("하", 0, 1, "하"))
        assertEquals("", ComposingText.ready("한", 0, 1, "하"))
    }

    @Test fun enterCommittedTogetherWithTheWordIsAPressButAPasteIsNot() {
        assertTrue(commitIsEnter("\n", ""))
        assertTrue(commitIsEnter("ok\n", "ok"))
        assertFalse(commitIsEnter("ok\n", ""))
        assertFalse(commitIsEnter("ok", "ok"))
    }

    @Test fun onePressReportedTwiceCountsOnce() {
        val b = EmptyBackspace()
        assertTrue(b.press(BackspaceSource.IME, 1_000))
        assertFalse(b.press(BackspaceSource.KEY, 1_010))
        assertTrue(b.press(BackspaceSource.KEY, 1_200))
        // The same source twice in a hurry is two presses
        assertTrue(b.press(BackspaceSource.KEY, 1_220))
    }

    @Test fun aHeldBackspaceThatEmptiedThePhoneStopsThere() {
        val b = EmptyBackspace()
        b.phoneEmptied(1_000)
        assertFalse(b.press(BackspaceSource.KEY, 1_400))
        var t = 1_400L
        repeat(40) { t += 50; assertFalse(b.press(BackspaceSource.KEY, t)) }
        // Letting go and pressing again is meant for the TV
        assertTrue(b.press(BackspaceSource.KEY, t + 200))
    }

    @Test fun tapsAfterTheLastLetterReachTheTvOnceTheHoldWindowIsOver() {
        val b = EmptyBackspace()
        b.phoneEmptied(1_000)
        assertFalse(b.press(BackspaceSource.IME, 1_200))
        assertFalse(b.press(BackspaceSource.IME, 1_400))
        assertTrue(b.press(BackspaceSource.IME, 1_600))
    }

    /** Runs nothing by itself: each test answers the call in flight when it likes. */
    private class Calls {
        val sent = mutableListOf<TypeOp>()
        val failures = mutableListOf<TypeResult>()
        private var done: ((TypeResult) -> Unit)? = null
        val queue = TypeQueue({ op, d -> sent.add(op); done = d }, { _, r -> if (r !== TypeResult.Typed) failures.add(r) })
        fun answer(result: TypeResult = TypeResult.Typed) {
            val d = done!!
            done = null
            d(result)
        }
        val inFlight get() = done != null
    }

    @Test fun queueKeepsOrderWithOneCallInFlightAndMergesWhatWaits() {
        val c = Calls()
        c.queue.add(TypeOp.Insert("a"))
        c.queue.add(TypeOp.Insert("b"))
        c.queue.add(TypeOp.Insert("c"))
        c.queue.add(TypeOp.Delete(1))
        c.queue.add(TypeOp.Delete(2))
        c.queue.add(TypeOp.Delete(1, backspace = true))
        c.queue.add(TypeOp.Delete(1, backspace = true))
        c.queue.add(TypeOp.Insert("d"))
        c.queue.add(TypeOp.Enter)
        c.queue.add(TypeOp.Enter)
        assertEquals(1, c.sent.size)
        while (c.inFlight) c.answer()
        assertEquals(listOf(TypeOp.Insert("a"), TypeOp.Insert("bc"), TypeOp.Delete(3),
            TypeOp.Delete(2, backspace = true), TypeOp.Insert("d"),
            TypeOp.Enter, TypeOp.Enter), c.sent)
    }

    @Test fun aWrittenDraftIsNeverMergedWithLetters() {
        val c = Calls()
        c.queue.add(TypeOp.Enter)
        c.queue.add(TypeOp.Insert("a"))
        c.queue.add(TypeOp.SendDraft("b"))
        c.queue.add(TypeOp.Insert("c"))
        while (c.inFlight) c.answer()
        assertEquals(listOf(TypeOp.Enter, TypeOp.Insert("a"), TypeOp.SendDraft("b"), TypeOp.Insert("c")), c.sent)
    }

    @Test fun aFailureDropsWhatWaitsAndTheQueueStaysUsable() {
        val c = Calls()
        c.queue.add(TypeOp.Insert("a"))
        c.queue.add(TypeOp.Insert("b"))
        c.queue.add(TypeOp.Enter)
        c.answer(TypeResult.Failed("gone"))
        assertFalse(c.inFlight)
        assertEquals(listOf<TypeResult>(TypeResult.Failed("gone")), c.failures)
        c.queue.add(TypeOp.Insert("c"))
        assertEquals(listOf(TypeOp.Insert("a"), TypeOp.Insert("c")), c.sent)
    }

    @Test fun theModeIsRememberedAndStartsAsTypeAndSend() {
        val prefs = MemPrefs()
        assertEquals(KeyboardMode.SEND, KeyboardMode.load(prefs))
        KeyboardMode.save(prefs, KeyboardMode.DIRECT)
        assertEquals(KeyboardMode.DIRECT, KeyboardMode.load(prefs))
        KeyboardMode.save(prefs, KeyboardMode.SEND)
        assertEquals(KeyboardMode.SEND, KeyboardMode.load(prefs))
    }
}
