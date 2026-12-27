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
) {
    var mode = mode
        private set
    var searchOnly = searchOnly
        private set
    var sending = false
        private set
    private var focus = KeyboardFocus.UNKNOWN
    private var error: String? = null
    private val queue = TypeQueue(run, ::finished)
    private val backspace = EmptyBackspace()
    private var draft = ""
    // What the TV has been given of the Direct echo, waiting calls included
    private var sent = ""
    private var lastText = ""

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
            if (!direct && !searchOnly && text.isEmpty()) backspace.phoneEmptied(now())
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
        error = null
        if (direct) {
            sync(-1, -1)
            sent = ""
            show("")
        }
        queue.add(TypeOp.Enter)
        field.render()
    }

    /** Backspace from the phone's keyboard. False leaves it to the field. */
    fun emptyBackspace(source: BackspaceSource): Boolean {
        if (searchOnly || field.text.isNotEmpty()) return false
        if (backspace.press(source, now())) delete(1)
        return true
    }

    fun backspaceButton() {
        if (searchOnly) return
        val text = field.text
        if (direct && text.isNotEmpty()) {
            error = null
            show(text.substring(0, text.offsetByCodePoints(text.length, -1)))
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
        // Letters still waiting are not in the TV's count yet, and a backspace too many does nothing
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
        backspace.reset()
        show(if (to == KeyboardMode.DIRECT) "" else draft)
        saveMode(to)
        field.render()
    }

    fun focusChanged(value: KeyboardFocus) {
        focus = value
        field.render()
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
        if (direct) draft = draft.removePrefix(text)
        else if (field.text.startsWith(text)) show(field.text.substring(text.length))
    }

    companion object {
        const val SEARCH_ONLY_MESSAGE =
            "Newer LG TVs (webOS 25 and 26) block typing from apps. Send searches the web on the TV instead."
        private val LINE_BREAKS = Regex("\r\n|\r|\n")
    }
}
