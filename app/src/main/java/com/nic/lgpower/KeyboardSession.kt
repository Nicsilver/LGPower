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
    private val queue = TypeQueue({ op, done ->
        if (op is TypeOp.Delete) deleting = true
        run(op) { result ->
            if (op is TypeOp.Delete) {
                deleting = false
                deletedAt = now()
            }
            done(result)
        }
    }, ::finished)
    private var deleting = false
    private var deletedAt = Long.MIN_VALUE / 2
    private val backspace = EmptyBackspace()
    private var draft = ""
    // What the TV has been given of the Direct echo, waiting calls included
    private var sent = ""
    private var lastText = ""
    private var draftSentAt = Long.MIN_VALUE / 2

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
        if (backspace.press(source, at)) delete(1)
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
        } else delete(1)
    }

    /**
     * Backspace held. [tvLength] is the text length the TV reports; false when it reports none, so
     * the caller repeats single backspaces for as long as the button is held.
     */
    fun clearField(tvLength: Int?): Boolean {
        if (searchOnly || tvLength == null || tvLength <= 0) return false
        // Letters still waiting are not in the TV's count yet, and a backspace too many does nothing.
        // The count is in UTF-16 units, so emoji only make it larger than needed
        val count = tvLength + if (direct) sent.codePointCount(0, sent.length) else 0
        if (direct) {
            sent = ""
            show("")
        }
        delete(count)
        return true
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
        // The browser's address bar also claims a move after a backspace of ours
        if (moved && value == KeyboardFocus.FIELD && !deleting && now() - deletedAt >= DELETE_ECHO_MS) dropEcho()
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

    // Direct only skips the press that emptied the echo and a held key's repeats: a new press is
    // meant for the TV right away
    private fun phoneEmptied() {
        if (searchOnly) return
        backspace.phoneEmptied(now(), if (direct) EmptyBackspace.REPEAT_GAP_MS else EmptyBackspace.AFTER_EMPTY_MS)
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

    private fun delete(count: Int) {
        error = null
        queue.add(TypeOp.Delete(count))
        field.render()
    }

    private fun sync(composingStart: Int, composingEnd: Int) {
        // A pasted line break would submit the TV's field
        val target = ComposingText.ready(field.text, composingStart, composingEnd, sent).replace(LINE_BREAKS, " ")
        val edit = TextDiff.between(sent, target)
        sent = target
        if (edit.deletes > 0) queue.add(TypeOp.Delete(edit.deletes))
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
        const val DELETE_ECHO_MS = 500L
        const val SEARCH_ONLY_MESSAGE =
            "Newer LG TVs (webOS 25 and 26) block typing from apps. Send searches the web on the TV instead."
        private val LINE_BREAKS = Regex("\r\n|\r|\n")
    }
}
