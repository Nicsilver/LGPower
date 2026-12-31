package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeField : KeyboardField {
    override var text = ""
    override var composingStart = -1
    override var composingEnd = -1
    var closed = false
    val failures = mutableListOf<String>()
    override fun replace(text: String) {
        this.text = text
        composingStart = -1
        composingEnd = -1
    }
    override fun render() {}
    override fun close() { closed = true }
    override fun failed(message: String) { failures.add(message) }
}

private class Sheet(mode: KeyboardMode = KeyboardMode.SEND, searchOnly: Boolean = false) {
    val field = FakeField()
    val sent = mutableListOf<TypeOp>()
    val saved = mutableListOf<KeyboardMode>()
    var time = 10_000L
    private var done: ((TypeResult) -> Unit)? = null
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    val session = KeyboardSession(mode, searchOnly, field, { op, d -> sent.add(op); done = d }, { saved.add(it) }, { time },
        { delay, action -> timers.add(time + delay to action) })

    fun type(text: String, composingFrom: Int = -1) {
        field.text = text
        field.composingStart = composingFrom
        field.composingEnd = if (composingFrom < 0) -1 else text.length
        session.textChanged()
    }

    fun pass(ms: Long) {
        time += ms
        val due = timers.filter { it.first <= time }
        timers.removeAll(due)
        due.forEach { it.second() }
    }

    fun answer(result: TypeResult = TypeResult.Typed) {
        val d = done!!
        done = null
        d(result)
    }

    fun drain() { while (done != null) answer() }

    /** What the TV's field holds after the calls so far, starting from [initial]. */
    fun tv(initial: String = ""): String {
        var tv = initial
        for (op in sent) tv = when (op) {
            is TypeOp.Insert -> tv + op.text
            is TypeOp.SendDraft -> tv + op.text
            is TypeOp.Delete -> (1..op.count).fold(tv) { t, _ -> t.substring(0, TvBackspace.from(t, t.length)) }
            else -> tv
        }
        return tv
    }
}

class KeyboardSessionTest {
    @Test fun directSendsEachChangeAndTheTvEndsUpWithTheField() {
        val s = Sheet(KeyboardMode.DIRECT)
        for (t in listOf("h", "he", "hel", "teh", "the ", "the cat", "the ", "the dog\nnow")) s.type(t)
        s.drain()
        assertEquals("the dog now", s.tv())
    }

    @Test fun directBackspaceOnAnEmptyEchoDeletesOnTheTv() {
        val s = Sheet(KeyboardMode.DIRECT)
        assertTrue(s.session.emptyBackspace(BackspaceSource.IME))
        s.drain()
        assertEquals(listOf<TypeOp>(TypeOp.Delete(1, backspace = true)), s.sent)
    }

    @Test fun directHoldThatStartsRepeatingLateStaysOutOfTheTvsText() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("a")
        s.type("")
        s.time += 400
        repeat(30) { s.session.emptyBackspace(BackspaceSource.KEY); s.time += 50 }
        s.drain()
        assertEquals("movie", s.tv("movie"))
    }

    @Test fun directEmptyingTheEchoDoesNotDeleteFurtherOnTheTv() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("a")
        s.type("")
        // The same press reported again, then the held key's repeats
        s.session.emptyBackspace(BackspaceSource.KEY)
        repeat(30) { s.time += 50; s.session.emptyBackspace(BackspaceSource.KEY) }
        s.drain()
        assertEquals("movie", s.tv("movie"))
        s.time += 200
        s.session.emptyBackspace(BackspaceSource.KEY)
        s.drain()
        assertEquals("movi", s.tv("movie"))
    }

    @Test fun repeatsThatArriveLateStillCountAsHeld() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("a")
        s.type("")
        val emptied = s.time
        s.time += 900
        s.session.emptyBackspace(BackspaceSource.KEY, emptied + 50)
        s.session.emptyBackspace(BackspaceSource.KEY, emptied + 100)
        s.drain()
        assertEquals("movie", s.tv("movie"))
    }

    @Test fun aSecondDeleteInsideTheBatchThatEmptiedTheFieldStaysOffTheTv() {
        for (mode in KeyboardMode.entries) {
            val s = Sheet(mode)
            s.type("a")
            s.field.text = ""
            s.session.emptyBackspace(BackspaceSource.KEY)
            s.session.textChanged()
            s.drain()
            assertEquals("movie", s.tv("movie"))
        }
    }

    @Test fun aHeldBackspaceStopsWhenAFailureClearsTheEcho() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("abc")
        s.answer(TypeResult.Failed("gone"))
        repeat(10) { s.time += 50; s.session.emptyBackspace(BackspaceSource.KEY) }
        assertEquals(1, s.sent.size)
    }

    @Test fun losingTheTvFieldClearsTheEchoButAFlickerDoesNot() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.session.focusChanged(KeyboardFocus.FIELD)
        s.type("abc")
        s.session.focusChanged(KeyboardFocus.NO_FIELD)
        s.pass(300)
        s.session.focusChanged(KeyboardFocus.FIELD)
        s.pass(2_000)
        assertEquals("abc", s.field.text)
        s.session.focusChanged(KeyboardFocus.NO_FIELD)
        s.pass(300)
        // The TV repeating itself does not start the wait over
        s.session.focusChanged(KeyboardFocus.NO_FIELD)
        s.pass(500)
        assertEquals("", s.field.text)
        s.type("x")
        s.pass(2_000)
        assertEquals("x", s.field.text)
    }

    @Test fun lettersTypedWithNoFieldAreNotDeletedFromTheFieldThatOpens() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.session.focusChanged(KeyboardFocus.NO_FIELD)
        s.type("abc")
        s.pass(2_000)
        assertEquals("abc", s.field.text)
        s.session.focusChanged(KeyboardFocus.FIELD)
        assertEquals("", s.field.text)
        s.type("d")
        s.drain()
        assertEquals(listOf<TypeOp>(TypeOp.Insert("abc"), TypeOp.Insert("d")), s.sent)
    }

    @Test fun movingStraightToAnotherFieldClearsTheEchoAndDeletesNothingThere() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.session.focusChanged(KeyboardFocus.FIELD)
        s.type("abc")
        s.drain()
        s.session.focusChanged(KeyboardFocus.FIELD, moved = true)
        assertEquals("", s.field.text)
        s.type("d")
        s.drain()
        assertEquals(listOf<TypeOp>(TypeOp.Insert("abc"), TypeOp.Insert("d")), s.sent)
    }

    @Test fun movingToAnotherFieldKeepsADraft() {
        val s = Sheet()
        s.session.focusChanged(KeyboardFocus.FIELD)
        s.type("draft")
        s.session.focusChanged(KeyboardFocus.FIELD, moved = true)
        assertEquals("draft", s.field.text)
    }

    @Test fun losingTheTvFieldKeepsADraft() {
        val s = Sheet()
        s.session.focusChanged(KeyboardFocus.FIELD)
        s.type("draft")
        s.session.focusChanged(KeyboardFocus.NO_FIELD)
        s.pass(2_000)
        assertEquals("draft", s.field.text)
    }

    @Test fun aDoubleTapOnSendDoesNotPressEnter() {
        val s = Sheet()
        s.type("abc")
        s.session.action()
        s.answer()
        s.time += 200
        s.session.enter()
        assertEquals(1, s.sent.size)
        s.time += 200
        s.session.enter()
        assertEquals(TypeOp.Enter, s.sent.last())
    }

    @Test fun directEnterSendsWhatIsPendingThenEnterAndClearsTheEcho() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("ab")
        s.type("ab한", composingFrom = 2)
        s.session.action()
        s.drain()
        assertEquals(listOf(TypeOp.Insert("ab"), TypeOp.Insert("한"), TypeOp.Enter), s.sent)
        assertEquals("", s.field.text)
    }

    @Test fun directHoldsAComposedSyllableUntilItIsCommitted() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("ㅎ", composingFrom = 0)
        s.type("하", composingFrom = 0)
        assertTrue(s.sent.isEmpty())
        // finishComposingText changes no text
        s.type("하")
        s.drain()
        assertEquals("하", s.tv())
    }

    @Test fun deletingTheLastLetterDoesNotAlsoDeleteOnTheTv() {
        val s = Sheet()
        s.type("a")
        // The keyboard empties the field, then reports the same press as a DEL key
        s.type("")
        assertTrue(s.session.emptyBackspace(BackspaceSource.KEY))
        assertTrue(s.sent.isEmpty())
        s.time += 700
        assertTrue(s.session.emptyBackspace(BackspaceSource.IME))
        s.drain()
        assertEquals(listOf<TypeOp>(TypeOp.Delete(1, backspace = true)), s.sent)
    }

    @Test fun backspaceWithTextInTheFieldIsLeftToTheField() {
        val s = Sheet()
        s.type("ab")
        assertFalse(s.session.emptyBackspace(BackspaceSource.KEY))
        assertTrue(s.sent.isEmpty())
    }

    @Test fun emptyFieldShowsKeysAndEnterPressesEnterOnTheTv() {
        val s = Sheet()
        assertEquals(FieldButtons.KEYS, s.session.buttons)
        s.type("x")
        assertEquals(FieldButtons.SEND, s.session.buttons)
        s.type("")
        s.session.action()
        assertEquals(listOf<TypeOp>(TypeOp.Enter), s.sent)
        assertFalse(s.field.closed)
    }

    @Test fun aSentDraftClearsTheFieldAndKeepsTheSheet() {
        val s = Sheet()
        s.type("stranger things")
        s.session.action()
        s.session.action()
        assertTrue(s.session.sending)
        s.answer()
        assertEquals(listOf<TypeOp>(TypeOp.SendDraft("stranger things")), s.sent)
        assertEquals("", s.field.text)
        assertFalse(s.session.sending)
        assertFalse(s.field.closed)
        assertEquals(FieldButtons.KEYS, s.session.buttons)
    }

    @Test fun lettersTypedWhileTheDraftWasOnItsWayStay() {
        val s = Sheet()
        s.type("ab")
        s.session.action()
        s.type("abc")
        s.answer()
        assertEquals("c", s.field.text)
    }

    @Test fun aFailedSendKeepsTheDraftAndSaysWhy() {
        val s = Sheet()
        s.type("abc")
        s.session.action()
        s.answer(TypeResult.Failed("Not connected"))
        assertEquals("abc", s.field.text)
        assertEquals(KeyboardStatus("Not connected", true), s.session.status)
        assertFalse(s.session.sending)
        s.type("abcd")
        assertNull(s.session.status)
    }

    @Test fun aFailureInDirectClearsTheEchoAndDropsWhatWaits() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("a")
        s.type("ab")
        s.answer(TypeResult.NeedsPairing)
        assertEquals("", s.field.text)
        assertEquals("Accept pairing on your TV, then try again", s.session.status?.text)
        assertEquals(1, s.sent.size)
        s.type("z")
        assertEquals(TypeOp.Insert("z"), s.sent.last())
    }

    @Test fun switchingModesKeepsTheDraftAndNeverSendsIt() {
        val s = Sheet()
        s.type("draft")
        s.session.switchMode(KeyboardMode.DIRECT)
        assertEquals("", s.field.text)
        assertTrue(s.sent.isEmpty())
        s.type("x")
        s.drain()
        s.session.switchMode(KeyboardMode.SEND)
        assertEquals("draft", s.field.text)
        s.drain()
        assertEquals(listOf<TypeOp>(TypeOp.Insert("x")), s.sent)
        assertEquals(listOf(KeyboardMode.DIRECT, KeyboardMode.SEND), s.saved)
    }

    @Test fun refusedInDirectTurnsIntoSearchWithTheTypedTextKept() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("c")
        s.type("cats")
        s.answer(TypeResult.Refused)
        assertTrue(s.session.searchOnly)
        assertEquals("cats", s.field.text)
        assertEquals(FieldButtons.SEARCH, s.session.buttons)
        assertEquals(KeyboardSession.SEARCH_ONLY_MESSAGE, s.session.status?.text)
        assertEquals("Search the web on the TV…", s.session.placeholder)
        s.type("cats and dogs")
        assertEquals(1, s.sent.size)
        assertFalse(s.session.emptyBackspace(BackspaceSource.KEY))
        s.session.action()
        assertEquals(TypeOp.Search("cats and dogs"), s.sent.last())
        s.answer()
        assertTrue(s.field.closed)
    }

    @Test fun refusedBackspaceInDirectBringsTheDraftBack() {
        val s = Sheet()
        s.type("draft")
        s.session.switchMode(KeyboardMode.DIRECT)
        s.session.backspaceButton()
        s.answer(TypeResult.Refused)
        assertEquals("draft", s.field.text)
    }

    @Test fun backspaceReachesTheTvRightAfterSwitchingMode() {
        val s = Sheet()
        s.type("draft")
        s.session.switchMode(KeyboardMode.DIRECT)
        s.session.emptyBackspace(BackspaceSource.KEY)
        assertEquals(listOf<TypeOp>(TypeOp.Delete(1, backspace = true)), s.sent)
    }

    @Test fun liftingTheRefusalBringsTheModesBackWithoutClaimingAnEcho() {
        val s = Sheet(KeyboardMode.DIRECT, searchOnly = true)
        s.type("cats")
        assertTrue(s.sent.isEmpty())
        s.session.refusalLifted()
        assertFalse(s.session.searchOnly)
        assertEquals("", s.field.text)
        s.session.switchMode(KeyboardMode.SEND)
        assertEquals("cats", s.field.text)
    }

    @Test fun aHintShowsInBothModesWithNoFieldOnTheTv() {
        for (mode in KeyboardMode.entries) {
            val s = Sheet(mode)
            s.session.focusChanged(KeyboardFocus.NO_FIELD)
            assertEquals("Select a text field on the TV first", s.session.status?.text)
        }
    }

    @Test fun backspaceButtonKeepsTheEchoInStep() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("a😀")
        s.session.backspaceButton()
        assertEquals("a", s.field.text)
        s.session.backspaceButton()
        s.session.backspaceButton()
        s.drain()
        assertEquals("ke", s.tv("key"))
    }

    @Test fun backspaceButtonTakesAWholeEmojiLikeTheTv() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("abc👨‍👩‍👧‍👦")
        s.session.backspaceButton()
        assertEquals("abc", s.field.text)
        s.drain()
        assertEquals("abc", s.tv())
    }

    @Test fun aHeldBackspaceRepeatsAndSendsNothingAfterTheRelease() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("abcdef")
        s.drain()
        var held = true
        s.session.holdBackspace { held }
        repeat(3) { s.answer(); s.pass(KeyboardSession.REPEAT_MS) }
        held = false
        s.answer()
        repeat(5) { s.pass(KeyboardSession.REPEAT_MS) }
        assertEquals(List(4) { TypeOp.Delete(1, backspace = true) }, s.sent.drop(1))
        assertEquals("ab", s.field.text)
        assertEquals("ab", s.tv())
    }

    @Test fun onlyBackspacesOnThePhoneCountAsPresses() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("one two three four")
        // Held: letters, then a word per repeat
        for (t in listOf("one two three fou", "one two three ", "one two ")) { s.time += 60; s.type(t) }
        s.time += 1_000
        // Corrected, then cut
        s.type("one too ")
        s.time += 1_000
        s.type("")
        s.drain()
        assertEquals(listOf(true, false, false), s.sent.filterIsInstance<TypeOp.Delete>().map { it.backspace })
        assertEquals(listOf(10, 3, 8), s.sent.filterIsInstance<TypeOp.Delete>().map { it.count })
    }

    @Test fun aHoldThatWaitsForADeleteCallsOffTheLeftoverCheck() {
        val s = Sheet(KeyboardMode.DIRECT)
        s.type("abcdef")
        s.type("abc")
        s.answer()
        assertFalse(s.session.typingWaits)
        var held = true
        s.session.holdBackspace { held }
        assertTrue(s.session.typingWaits)
        s.answer()
        s.pass(KeyboardSession.REPEAT_MS)
        assertFalse(s.session.typingWaits)
        assertEquals(TypeOp.Delete(1, backspace = true), s.sent.last())
        s.pass(KeyboardSession.REPEAT_MS)
        held = false
        s.pass(KeyboardSession.REPEAT_MS)
        assertFalse(s.session.typingWaits)
    }

    @Test fun aHeldBackspaceSkipsATurnWhileTheLastDeleteIsUnanswered() {
        val s = Sheet()
        s.session.holdBackspace { true }
        repeat(5) { s.pass(KeyboardSession.REPEAT_MS) }
        assertEquals(1, s.sent.size)
        s.answer()
        assertEquals(1, s.sent.size)
        s.pass(KeyboardSession.REPEAT_MS)
        assertEquals(2, s.sent.size)
    }

    @Test fun aHeldBackspaceEndsOnAnErrorOrAChangeOfFieldOnTheTv() {
        val ends = listOf<(Sheet) -> Unit>(
            { it.answer(TypeResult.Failed("Can't reach the TV")) },
            { it.session.focusChanged(KeyboardFocus.FIELD, moved = true) },
            { it.session.focusChanged(KeyboardFocus.NO_FIELD) },
            // The connection dropped
            { it.session.focusChanged(KeyboardFocus.FIELD); it.session.focusChanged(KeyboardFocus.UNKNOWN) },
        )
        for (end in ends) {
            val s = Sheet()
            s.session.holdBackspace { true }
            end(s)
            s.drain()
            repeat(5) { s.pass(KeyboardSession.REPEAT_MS); s.drain() }
            assertEquals(1, s.sent.size)
        }
    }
}
