package com.nic.lgpower

import android.content.SharedPreferences
import com.nic.lgpower.WebOsClient.TypeResult

/** SEND writes on the phone first ("Type and send"), DIRECT types each letter on the TV. */
enum class KeyboardMode(val pref: String) {
    SEND("send"), DIRECT("direct");

    companion object {
        private const val KEY = "keyboard_mode"
        fun load(prefs: SharedPreferences) = entries.firstOrNull { it.pref == prefs.getString(KEY, null) } ?: SEND
        fun save(prefs: SharedPreferences, mode: KeyboardMode) = prefs.edit().putString(KEY, mode.pref).apply()
    }
}

/** [deletes] backspaces from the end of the old text, then [insert]. */
data class TextEdit(val deletes: Int, val insert: String)

object TextDiff {
    // Counted in code points: the TV's backspace takes a whole surrogate pair at once
    fun between(old: String, new: String): TextEdit {
        var same = 0
        while (same < old.length && same < new.length) {
            val c = old.codePointAt(same)
            if (c != new.codePointAt(same)) break
            same += Character.charCount(c)
        }
        return TextEdit(old.codePointCount(same, old.length), new.substring(same))
    }
}

object ComposingText {
    // Hangul, kana, bopomofo, Han and the full-width forms a romaji keyboard composes in
    private val HELD = listOf(
        0x1100..0x11FF, 0x2E80..0x9FFF, 0xA960..0xA97F, 0xAC00..0xD7FF,
        0xF900..0xFAFF, 0xFF00..0xFFEF, 0x20000..0x3FFFF)

    /**
     * What of the field may go to the TV now. A Japanese, Chinese or Korean syllable still being
     * composed waits for the commit; a Latin keyboard composes whole words, which must not wait.
     */
    fun ready(text: String, start: Int, end: Int, sent: String): String {
        val from = minOf(start, end).coerceIn(0, text.length)
        val to = maxOf(start, end).coerceIn(0, text.length)
        if (minOf(start, end) < 0 || from == to) return text
        var i = from
        var held = false
        while (i < to && !held) {
            val c = text.codePointAt(i)
            held = HELD.any { c in it }
            i += Character.charCount(c)
        }
        // A keyboard may reopen a syllable the TV already has; leaving it out would delete it there
        return if (!held || sent.startsWith(text.substring(0, to))) text else text.removeRange(from, to)
    }
}

/**
 * A keyboard whose Enter ends a composed word can commit the two as one string ("ok" and a line
 * break). A pasted text that ends in a line break is not a press.
 */
fun commitIsEnter(commit: String, composing: String) =
    commit.endsWith("\n") && commit.dropLast(1).let { it.isEmpty() || it == composing }

enum class BackspaceSource { IME, KEY }

/**
 * Which Backspace presses on an empty phone field belong to the TV. A keyboard can report one press
 * twice (a delete call and a DEL key), and a held Backspace that just cleared the phone's text must
 * not run on into what was on the TV before.
 */
class EmptyBackspace {
    private var ignoreUntil = NEVER
    private var swallowedAt = NEVER
    private var countedAt = NEVER
    private var countedFrom: BackspaceSource? = null

    fun phoneEmptied(now: Long, ignoreMs: Long = AFTER_EMPTY_MS) {
        ignoreUntil = now + ignoreMs
    }

    fun reset() {
        ignoreUntil = NEVER
        swallowedAt = NEVER
    }

    /** True when this press should delete on the TV. */
    fun press(source: BackspaceSource, now: Long): Boolean {
        if (source != countedFrom && now - countedAt < SAME_PRESS_MS) return false
        if (now < ignoreUntil || now - swallowedAt < REPEAT_GAP_MS) {
            swallowedAt = now
            return false
        }
        countedAt = now
        countedFrom = source
        return true
    }

    companion object {
        const val SAME_PRESS_MS = 50L
        // Longer than the delay before a held key starts to repeat
        const val AFTER_EMPTY_MS = 500L
        // Longer than the gap between two repeats
        const val REPEAT_GAP_MS = 200L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}

sealed class TypeOp {
    data class Insert(val text: String) : TypeOp()
    data class Delete(val count: Int) : TypeOp()
    object Enter : TypeOp()
    /** The written text of "Type and send", never merged so that its own success clears it. */
    data class SendDraft(val text: String) : TypeOp()
    data class Search(val text: String) : TypeOp()
}

/**
 * Calls to the TV strictly in order, one in flight. Waiting letters merge into one insert and waiting
 * deletes into one count; a failure drops everything waiting. Main thread only: [run] must call back there.
 */
class TypeQueue(
    private val run: (TypeOp, (TypeResult) -> Unit) -> Unit,
    private val finished: (TypeOp, TypeResult) -> Unit,
) {
    private val waiting = ArrayDeque<TypeOp>()
    private var busy = false

    fun add(op: TypeOp) {
        val last = waiting.lastOrNull()
        when {
            last is TypeOp.Insert && op is TypeOp.Insert -> waiting[waiting.lastIndex] = TypeOp.Insert(last.text + op.text)
            last is TypeOp.Delete && op is TypeOp.Delete -> waiting[waiting.lastIndex] = TypeOp.Delete(last.count + op.count)
            else -> waiting.addLast(op)
        }
        next()
    }

    private fun next() {
        if (busy) return
        val op = waiting.removeFirstOrNull() ?: return
        busy = true
        run(op) { result ->
            busy = false
            if (result !== TypeResult.Typed) waiting.clear()
            finished(op, result)
            next()
        }
    }
}
