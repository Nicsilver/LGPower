package com.nic.lgpower

import android.content.Context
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
        fun emptyBackspace(source: BackspaceSource): Boolean
        fun enter()
        val pinCaret: Boolean
    }

    var host: Host? = null
    private var batching = false
    private var replacing = false

    init {
        doAfterTextChanged { if (!batching) report() }
    }

    fun replace(text: String) {
        replacing = true
        setText(text)
        setSelection(length())
        replacing = false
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
        if (keyCode == KeyEvent.KEYCODE_DEL && text.isNullOrEmpty() &&
            host?.emptyBackspace(BackspaceSource.KEY) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent) = isEnter(keyCode) || super.onKeyUp(keyCode, event)

    private fun isEnter(keyCode: Int) = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        // An on-screen keyboard often sends no key event for Backspace on an empty field
        return object : InputConnectionWrapper(base, true) {
            private fun takenAsBackspace(before: Int) = before > 0 && text.isNullOrEmpty() &&
                host?.emptyBackspace(BackspaceSource.IME) == true

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
                takenAsBackspace(beforeLength) || super.deleteSurroundingText(beforeLength, afterLength)

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
                takenAsBackspace(beforeLength) || super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (text?.toString() != "\n") return super.commitText(text, newCursorPosition)
                host?.enter()
                return true
            }

            // Committing a composed syllable changes no text, so no watcher hears of it
            override fun finishComposingText() = super.finishComposingText().also { if (!batching) report() }
        }
    }
}
