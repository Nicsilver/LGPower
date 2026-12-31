package com.nic.lgpower

import com.nic.lgpower.WebOsClient.TypeResult

/** The text field as the session sees it. */
interface KeyboardField {
    val text: String
    val composingStart: Int
    val composingEnd: Int
    /** Replaces the text with the caret at the end, without reporting it back as typing. */
    fun replace(text: String)
    fun render()
    fun close()
    /** A call failed; the sheet may already be closed. */
    fun failed(message: String)
}

enum class FieldButtons { KEYS, SEND, SEARCH }

data class KeyboardStatus(val text: String, val isError: Boolean)

/**
 * The keyboard sheet's behaviour. [searchOnly] is a TV that refuses typing: no modes, and Send
 * searches the web on the TV.
 */
class KeyboardSession(
    mode: KeyboardMode,
    searchOnly: Boolean,
    private val field: KeyboardField,
    run: (TypeOp, (TypeResult) -> Unit) -> Unit,
    private val saveMode: (KeyboardMode) -> Unit,
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> Unit,
) {
    var mode = mode
        private set
    var searchOnly = searchOnly
        private set
    var sending = false
        private set
    private var focus = KeyboardFocus.UNKNOWN
    private var focusChanges = 0
    private var fieldSeen = false
    private var noFieldSettled = false
    private var error: String? = null
    private val queue = TypeQueue(run, ::finished)
    // Which press of the sheet's Backspace may still repeat
    private var hold = 0
    // The held Backspace skipped its turn, so a delete is wanted that the queue does not show
    @Volatile private var holdWaits = false
    private var shortenedAt = Long.MIN_VALUE / 2
    private val backspace = EmptyBackspace()
    private var draft = ""
    // What the TV has been given of the Direct echo, waiting calls included
    private var sent = ""
    private var lastText = ""
    private var draftSentAt = Long.MIN_VALUE / 2

    /** More typing waits behind the call that is out. */
    val typingWaits get() = queue.backlog || holdWaits

    val direct get() = mode == KeyboardMode.DIRECT && !searchOnly

    val buttons get() = when {
        searchOnly -> FieldButtons.SEARCH
        direct || field.text.isEmpty() -> FieldButtons.KEYS
        else -> FieldButtons.SEND
    }

    val placeholder get() = when {
        searchOnly -> "Search the web on the TV…"
        !direct -> "Type here…"
        focus == KeyboardFocus.NO_FIELD -> "Waiting for a text field"
        else -> "Letters go to the TV"
    }

    val status: KeyboardStatus? get() {
        error?.let { return KeyboardStatus(it, true) }
        return when {
            searchOnly -> KeyboardStatus(SEARCH_ONLY_MESSAGE, false)
            focus == KeyboardFocus.NO_FIELD -> KeyboardStatus("Select a text field on the TV first", false)
            else -> null
        }
    }

    /** The field's text or composing region changed by the user's keyboard. */
    fun textChanged() {
        val text = field.text
        if (text != lastText) {
            error = null
            if (text.isEmpty()) phoneEmptied()
            lastText = text
        }
        if (direct) sync(field.composingStart, field.composingEnd)
        field.render()
    }

    /** The keyboard's action or Enter key, and the send button. */
    fun action() {
        when {
            searchOnly -> if (field.text.isEmpty()) field.close() else send()
            direct || field.text.isEmpty() -> enter()
            else -> send()
        }
    }

    fun enter() {
        if (searchOnly) return
        // The second tap of a double tap on Send lands here, on a field that was just cleared
        if (!direct && now() - draftSentAt < DOUBLE_TAP_MS) return
        error = null
        if (direct) {
            sync(-1, -1)
            sent = ""
            show("")
        }
        queue.add(TypeOp.Enter)
        field.render()
    }

    /** Backspace from the phone's keyboard, pressed [at]. False leaves it to the field. */
    fun emptyBackspace(source: BackspaceSource, at: Long = now()): Boolean {
        if (searchOnly || field.text.isNotEmpty()) return false
        // Emptied in a keyboard batch that is still open, so textChanged has not run yet
        if (lastText.isNotEmpty()) phoneEmptied()
        if (backspace.press(source, at)) pressOnTv()
        return true
    }

    fun backspaceButton() {
        if (searchOnly) return
        val text = field.text
        if (direct && text.isNotEmpty()) {
            error = null
            show(text.substring(0, TvBackspace.from(text, text.length)))
            sync(-1, -1)
            field.render()
        } else pressOnTv()
    }

    /** The sheet's Backspace held: one letter now, then more for as long as [held] says so. */
    fun holdBackspace(held: () -> Boolean) = repeatBackspace(++hold, held)

    private fun repeatBackspace(press: Int, held: () -> Boolean) {
        // Skipped rather than queued while the TV is behind, so nothing runs on after the release
        holdWaits = queue.deletePending
        if (!holdWaits) backspaceButton()
        later(REPEAT_MS) { if (press == hold && held()) repeatBackspace(press, held) else holdWaits = false }
    }

    fun switchMode(to: KeyboardMode) {
        if (searchOnly || to == mode) return
        if (direct) sync(-1, -1) else draft = field.text
        mode = to
        sent = ""
        error = null
        show(if (to == KeyboardMode.DIRECT) "" else draft)
        backspace.reset()
        saveMode(to)
        field.render()
    }

    /** [moved]: the TV says another field took over, which it reports without a "no field" in between. */
    fun focusChanged(value: KeyboardFocus, moved: Boolean = false) {
        // Unknown after a known state: the connection is gone, and the next delete would open a new one
        if (moved || value == KeyboardFocus.NO_FIELD || (value == KeyboardFocus.UNKNOWN && value != focus)) hold++
        if (value != focus) {
            focus = value
            val change = ++focusChanges
            if (value == KeyboardFocus.FIELD) {
                fieldSeen = true
                // Letters typed with no field on the TV are not in the one that opened now, and
                // deleting them would eat into what it holds
                if (noFieldSettled) dropEcho()
                noFieldSettled = false
            }
            if (value == KeyboardFocus.NO_FIELD) later(FIELD_GONE_MS) {
                if (change == focusChanges) fieldGone()
            }
        }
        if (moved && value == KeyboardFocus.FIELD) dropEcho()
        field.render()
    }

    private fun fieldGone() {
        noFieldSettled = true
        if (fieldSeen) dropEcho()
        fieldSeen = false
        field.render()
    }

    private fun dropEcho() {
        if (!direct) return
        sent = ""
        if (field.text.isNotEmpty()) show("")
    }

    private fun phoneEmptied() {
        if (!searchOnly) backspace.phoneEmptied(now())
    }

    fun refusalLifted() {
        if (!searchOnly) return
        searchOnly = false
        if (direct) {
            if (field.text.isNotEmpty()) draft = field.text
            sent = ""
            show("")
        }
        field.render()
    }

    private fun show(text: String) {
        // Backspace may be held down while the sheet clears the field
        if (text.isEmpty() && lastText.isNotEmpty()) backspace.phoneEmptied(now(), EmptyBackspace.REPEAT_GAP_MS)
        lastText = text
        field.replace(text)
    }

    private fun pressOnTv() {
        error = null
        queue.add(TypeOp.Delete(1, backspace = true))
        field.render()
    }

    private fun sync(composingStart: Int, composingEnd: Int) {
        // A pasted line break would submit the TV's field
        val target = ComposingText.ready(field.text, composingStart, composingEnd, sent).replace(LINE_BREAKS, " ")
        val edit = TextDiff.between(sent, target)
        sent = target
        val shortens = edit.deletes > 0 && edit.insert.isEmpty()
        // A keyboard's held Backspace may go on to take several letters or a word per repeat
        val press = shortens && (edit.deletes == 1 || now() - shortenedAt < EmptyBackspace.REPEAT_GAP_MS)
        if (shortens) shortenedAt = now()
        if (edit.deletes > 0) queue.add(TypeOp.Delete(edit.deletes, press))
        if (edit.insert.isNotEmpty()) queue.add(TypeOp.Insert(edit.insert))
    }

    private fun send() {
        if (sending) return
        sending = true
        error = null
        val text = field.text
        queue.add(if (searchOnly) TypeOp.Search(text) else TypeOp.SendDraft(text))
        field.render()
    }

    private fun finished(op: TypeOp, result: TypeResult) {
        if (result !== TypeResult.Typed) hold++
        if (result !== TypeResult.Typed || op is TypeOp.SendDraft || op is TypeOp.Search) sending = false
        when (result) {
            TypeResult.Typed -> when (op) {
                is TypeOp.Search -> field.close()
                is TypeOp.SendDraft -> clearSent(op.text)
                else -> {}
            }
            // The text stays in the field, so it can be searched instead
            TypeResult.Refused -> {
                val echoEmpty = direct && field.text.isEmpty()
                searchOnly = true
                error = null
                sent = ""
                if (echoEmpty) show(draft)
            }
            TypeResult.NeedsPairing -> fail("Accept pairing on your TV, then try again")
            is TypeResult.Failed -> fail(result.message.ifEmpty { "The TV rejected the text" })
        }
        field.render()
    }

    private fun fail(message: String) {
        error = message
        // The echo must not claim text the TV never got
        if (direct) {
            sent = ""
            show("")
        }
        field.failed(message)
    }

    // More may have been typed while the text was on its way
    private fun clearSent(text: String) {
        draftSentAt = now()
        if (direct) draft = draft.removePrefix(text)
        else if (field.text.startsWith(text)) show(field.text.substring(text.length))
    }

    companion object {
        // A focus report can flicker while the TV redraws or its keyboard opens
        const val FIELD_GONE_MS = 700L
        const val DOUBLE_TAP_MS = 300L
        const val REPEAT_MS = 55L
        const val SEARCH_ONLY_MESSAGE =
            "Newer LG TVs (webOS 25 and 26) block typing from apps. Send searches the web on the TV instead."
        private val LINE_BREAKS = Regex("\r\n|\r|\n")
    }
}
