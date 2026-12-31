package com.nic.lgpower

import org.json.JSONObject
import kotlin.math.max

/**
 * Follows the TV's keyboard reports and tells when typing no longer goes to the same field.
 *
 * Moving from one field to the next, the TV first claims a move with the old field's length, then
 * reports the new field without claiming one. The browser's address bar also claims a move after each
 * of our own backspaces, so a claim shortly after one only counts once a length turns up that our own
 * edits do not explain.
 */
class FieldWatch(private val now: () -> Long) {
    @Volatile var focus = KeyboardFocus.UNKNOWN
        private set
    /** Length of the focused field's text as last reported, null when the TV gave none. */
    @Volatile var length: Int? = null
        private set
    /** How often another field took over, or none was left. */
    @Volatile var changes = 0
        private set
    private var deletedAt = Long.MIN_VALUE / 2
    private var insertedAt = Long.MIN_VALUE / 2
    private var enteredAt = Long.MIN_VALUE / 2
    private var reports = 0
    private var rises = 0
    // Deletes sent that no report has shown yet
    private var unseenDeletes = 0
    private var claimed = false

    /** One backspace of ours is about to be sent. */
    @Synchronized fun deleting() {
        if (!recent(deletedAt)) unseenDeletes = 0
        unseenDeletes++
        deletedAt = now()
    }

    /** Text of ours is about to be sent, or was just taken. */
    @Synchronized fun inserting() { insertedAt = now() }

    /** An Enter of ours is about to be sent; in some fields it adds a line. */
    @Synchronized fun entering() { enteredAt = now() }

    /** The focused field's length, null while unknown or while text or an Enter of ours may not show in it yet. */
    @Synchronized fun textLength(): TextLength? {
        val length = length ?: return null
        if (focus != KeyboardFocus.FIELD || now() - max(insertedAt, enteredAt) < LEFTOVER_SETTLE_MS) return null
        return TextLength(length, reports, rises)
    }

    /** The reports ended. */
    @Synchronized fun reset() {
        focus = KeyboardFocus.UNKNOWN
        length = null
        claimed = false
    }

    /** True when [frame] means another field took over, or none is left. [moved]: it claims so. */
    @Synchronized fun report(frame: JSONObject, moved: Boolean): Boolean {
        val focus = keyboardFocusOf(frame)
        val length = keyboardTextLengthOf(frame)
        val ours = recent(deletedAt)
        val changed = when {
            focus == KeyboardFocus.NO_FIELD -> true
            focus != KeyboardFocus.FIELD -> false
            !ours -> moved
            else -> (moved || claimed) && !explained(length)
        }
        claimed = moved && ours && !changed
        if (changed) changes++
        if (focus != KeyboardFocus.UNKNOWN) this.focus = focus
        if (length != null) {
            val gone = max(0, (this.length ?: length) - length)
            unseenDeletes = if (length == 0) 0 else max(0, unseenDeletes - gone)
            reports++
            if (length > (this.length ?: length)) rises++
            this.length = length
        // A focused field without a length is a hidden one; the last field's length is not its own
        } else if (focus != KeyboardFocus.UNKNOWN) this.length = null
        return changed
    }

    private fun recent(at: Long) = now() - at < OWN_EDIT_MS

    private fun explained(length: Int?): Boolean {
        val before = this.length
        if (length == null || before == null) return length == before
        // Two for one backspace: an emoji
        return if (length > before) recent(insertedAt) else before - length <= max(2, unseenDeletes + 1)
    }

    private companion object {
        // The address bar's claim came up to 115 ms after the call on webOS 24
        const val OWN_EDIT_MS = 500L
    }
}
