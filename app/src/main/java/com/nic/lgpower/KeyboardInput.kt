package com.nic.lgpower

import android.content.Context
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.widget.doAfterTextChanged

/** The sheet's text field: reports typing once per keyboard batch, and Backspace and Enter wherever they come from. */
class KeyboardInput @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    AppCompatEditText(context, attrs) {

    interface Host {
        fun changed()
        /** True when the press is used up. */
        fun emptyBackspace(source: BackspaceSource, at: Long): Boolean
        fun enter()
        val pinCaret: Boolean
    }

    var host: Host? = null
    private var batching = false
    private var replacing = false
    private var fullHint = ""

    init {
        doAfterTextChanged { if (!batching) report() }
    }

    fun replace(text: String) {
        replacing = true
        setText(text)
        setSelection(length())
        replacing = false
    }

    fun showHint(text: String) {
        if (text == fullHint) return
        fullHint = text
        fitHint()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) post { fitHint() }
    }

    // A hint is cut off without an ellipsis, so on a narrow phone with large text it shrinks instead
    private fun fitHint() {
        val room = width - paddingLeft - paddingRight
        val needed = paint.measureText(fullHint)
        hint = if (room <= 0 || needed <= room) fullHint else SpannableString(fullHint).apply {
            setSpan(RelativeSizeSpan(room / needed * 0.98f), 0, length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
    }

    private fun report() {
        if (!replacing) host?.changed()
    }

    // An autocorrection is a delete and an insert in one batch; only the result counts
    override fun onBeginBatchEdit() {
        batching = true
    }

    override fun onEndBatchEdit() {
        batching = false
        report()
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        val content = text ?: return
        // Also called from the superclass constructor, when host is still null
        if (host?.pinCaret == true && selStart == selEnd && selEnd != content.length &&
            BaseInputConnection.getComposingSpanStart(content) < 0) {
            setSelection(content.length)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isEnter(keyCode)) {
            if (event.repeatCount == 0) host?.enter()
            return true
        }
        // The event's own time: a stutter here would otherwise look like a held key let go. Some
        // keyboards leave it at 0
        val at = if (event.eventTime > 0) event.eventTime else SystemClock.uptimeMillis()
        if (keyCode == KeyEvent.KEYCODE_DEL && text.isNullOrEmpty() &&
            host?.emptyBackspace(BackspaceSource.KEY, at) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent) = isEnter(keyCode) || super.onKeyUp(keyCode, event)

    private fun composing(): String {
        val content = text ?: return ""
        val a = BaseInputConnection.getComposingSpanStart(content)
        val b = BaseInputConnection.getComposingSpanEnd(content)
        return if (a < 0 || b < 0) "" else content.substring(minOf(a, b), maxOf(a, b))
    }

    private fun isEnter(keyCode: Int) = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        // An on-screen keyboard often sends no key event for Backspace on an empty field
        return object : InputConnectionWrapper(base, true) {
            private fun takenAsBackspace(before: Int) = before > 0 && text.isNullOrEmpty() &&
                host?.emptyBackspace(BackspaceSource.IME, SystemClock.uptimeMillis()) == true

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
                takenAsBackspace(beforeLength) || super.deleteSurroundingText(beforeLength, afterLength)

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
                takenAsBackspace(beforeLength) || super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val commit = text?.toString().orEmpty()
                if (!commitIsEnter(commit, composing())) return super.commitText(text, newCursorPosition)
                if (commit.length > 1) super.commitText(commit.dropLast(1), newCursorPosition)
                host?.enter()
                return true
            }

            // Committing a composed syllable changes no text, so no watcher hears of it
            override fun finishComposingText() = super.finishComposingText().also { if (!batching) report() }
        }
    }
}
