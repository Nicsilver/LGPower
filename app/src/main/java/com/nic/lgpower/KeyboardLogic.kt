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

/**
 * What one backspace takes on the TV. Its fields are Chromium's, which delete a flag or a joined emoji
 * in one press but letters with loose accents mark by mark (measured on webOS 24). A press too many
 * would eat the text before the emoji.
 */
object TvBackspace {
    private const val ZWJ = 0x200D
    private const val KEYCAP = 0x20E3
    private val VARIATION = listOf(0xFE00..0xFE0F, 0xE0100..0xE01EF)
    private val SKIN_TONE = 0x1F3FB..0x1F3FF
    private val REGIONAL = 0x1F1E6..0x1F1FF
    private val KEYCAP_BASE = "0123456789#*".map { it.code }
    // Only looked at next to a joiner, so blocks that also hold other symbols do no harm
    private val EMOJI = listOf(0x2190..0x2BFF, 0x3030..0x303D, 0x3297..0x3299, 0x1F000..0x1FAFF)
    // Unicode's Emoji_Modifier_Base; Android only has it from API 28
    private val TAKES_SKIN_TONE = listOf(
        0x261D..0x261D, 0x26F9..0x26F9, 0x270A..0x270D, 0x1F385..0x1F385, 0x1F3C2..0x1F3C4, 0x1F3C7..0x1F3C7,
        0x1F3CA..0x1F3CC, 0x1F442..0x1F443, 0x1F446..0x1F450, 0x1F466..0x1F478, 0x1F47C..0x1F47C,
        0x1F481..0x1F483, 0x1F485..0x1F487, 0x1F48F..0x1F48F, 0x1F491..0x1F491, 0x1F4AA..0x1F4AA,
        0x1F574..0x1F575, 0x1F57A..0x1F57A, 0x1F590..0x1F590, 0x1F595..0x1F596, 0x1F645..0x1F647,
        0x1F64B..0x1F64F, 0x1F6A3..0x1F6A3, 0x1F6B4..0x1F6B6, 0x1F6C0..0x1F6C0, 0x1F6CC..0x1F6CC,
        0x1F90C..0x1F90C, 0x1F90F..0x1F90F, 0x1F918..0x1F91F, 0x1F926..0x1F926, 0x1F930..0x1F939,
        0x1F93C..0x1F93E, 0x1F977..0x1F977, 0x1F9B5..0x1F9B6, 0x1F9B8..0x1F9B9, 0x1F9BB..0x1F9BB,
        0x1F9CD..0x1F9CF, 0x1F9D1..0x1F9DD, 0x1FAC3..0x1FAC5, 0x1FAF0..0x1FAF8)

    private fun List<IntRange>.has(c: Int) = any { c in it }

    /** Where the text ends after one backspace at [end]. */
    fun from(text: String, end: Int): Int {
        if (end <= 0) return 0
        fun at(i: Int) = if (i > 0) text.codePointBefore(i) else -1
        fun prev(i: Int) = i - Character.charCount(text.codePointBefore(i))
        fun skipVariation(i: Int) = if (VARIATION.has(at(i))) prev(i) else i

        val last = at(end)
        val start = prev(end)
        if (last in REGIONAL) {
            var i = start
            var before = 0
            while (at(i) in REGIONAL) { i = prev(i); before++ }
            return if (before % 2 == 1) prev(start) else start
        }
        if (last == KEYCAP) {
            val base = skipVariation(start)
            return if (at(base) in KEYCAP_BASE) prev(base) else start
        }
        // With a skin tone the press ends there, even when the emoji is joined to one before it
        if (last in SKIN_TONE) {
            val base = skipVariation(start)
            return if (TAKES_SKIN_TONE.has(at(base))) prev(base) else start
        }
        var i = when {
            VARIATION.has(last) -> {
                if (start == 0 || VARIATION.has(at(start))) return start
                val base = prev(start)
                if (!EMOJI.has(at(start))) return base
                base
            }
            EMOJI.has(last) -> start
            else -> return start
        }
        while (at(i) == ZWJ) {
            var j = skipVariation(prev(i))
            if (at(j) in SKIN_TONE) {
                val base = skipVariation(prev(j))
                return if (TAKES_SKIN_TONE.has(at(base))) prev(base) else prev(j)
            }
            if (!EMOJI.has(at(j))) break
            i = prev(j)
        }
        return i
    }
}

object TextDiff {
    fun between(old: String, new: String): TextEdit {
        var same = 0
        while (same < old.length && same < new.length) {
            val c = old.codePointAt(same)
            if (c != new.codePointAt(same)) break
            same += Character.charCount(c)
        }
        // A press can take more than what differs, and the rest of that emoji is then typed again
        var end = old.length
        var deletes = 0
        while (end > same) {
            end = TvBackspace.from(old, end)
            deletes++
        }
        return TextEdit(deletes, new.substring(end))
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

const val DELETE_FIELD_CHANGED = "Stopped deleting, the field on the TV changed"
const val DELETE_KEYBOARD_CLOSED = "Stopped deleting, the keyboard was closed"

/** webOS 1.x drops a delete, or keeps a letter, when the next delete or text comes sooner than this after one. */
const val DELETE_GAP_MS = 70L
/** How long the TV gets to report the field after a run of deletes. */
const val LEFTOVER_SETTLE_MS = 300L
private const val LEFTOVER_POLL_MS = 20L

/** The focused field's text length. [stalls] counts the reports in which it did not drop. */
data class TextLength(val length: Int, val stalls: Int)

/**
 * How many of [count] deletes the TV did not take. 0 whenever that is not certain: one delete too many
 * eats text that was meant to stay. [first] is the length once the first delete had its gap, [last] the
 * one right before the last delete.
 */
fun missedDeletes(count: Int, before: TextLength, first: TextLength?, last: TextLength?, after: TextLength?): Int {
    if (first == null || last == null || after == null) return 0
    // Something else wrote in the field, or the TV put back what a delete took
    if (after.stalls != before.stalls) return 0
    // Without a drop for the first delete [before] may be old, or only a window of a longer text
    if (first.length >= before.length) return 0
    // Without one for the last delete its report may just be missing
    if (after.length >= last.length) return 0
    val missed = after.length - maxOf(before.length - count, 0)
    // Dropped calls are a few; more than that says the report is not about these deletes
    return if (missed in 1..maxOf(2, count / 10)) missed else 0
}

/**
 * Keeps edits of the TV's field [DELETE_GAP_MS] behind the last delete. The gap counts from when that was
 * sent, so a slow network adds nothing. [sleep] blocks.
 */
class EditPacer(private val now: () -> Long, private val sleep: (Long) -> Unit) {
    @Volatile private var deletedAt = Long.MIN_VALUE / 2
    @Volatile private var afterBackspace = false

    /** Before anything that must not run into a delete. */
    fun awaitGap() {
        val wait = deletedAt + DELETE_GAP_MS - now()
        if (wait > 0) sleep(wait)
    }

    /**
     * [count] letters as that many deletes of one, each sent once the last was answered: webOS 1.x takes one
     * per call whatever count says. [stopReason] is asked before each letter of a run, so the rest never
     * reaches another field. [backspace]: these are key presses, which follow each other without the gap,
     * because a held key repeats faster than that and would run on after the release. Other deletes the TV
     * missed are sent once more, unless [followed] says that more typing waits. [field] is null when the
     * TV's report cannot be trusted.
     */
    fun deleteOnTv(
        count: Int,
        stopReason: () -> String?,
        backspace: Boolean = false,
        field: () -> TextLength? = { null },
        followed: () -> Boolean = { false },
        send: (Int) -> TypeResult,
    ): TypeResult {
        // With two there is no delete between the first and the last that could be known as missed
        val before = if (count > 2 && !backspace) field() else null
        var first: TextLength? = null
        var last: TextLength? = null
        repeat(count) { i ->
            if (!backspace || !afterBackspace) awaitGap()
            // A lone Backspace still goes out when the sheet is closed right after it
            if (count > 1) stopReason()?.let { return TypeResult.Failed(it) }
            if (before != null && i == 1) first = field()
            if (before != null && i == count - 1) last = field()
            val result = delete(backspace, send)
            if (result !== TypeResult.Typed) return result
        }
        if (before == null) return TypeResult.Typed
        val skip = { followed() || stopReason() != null }
        var waited = 0L
        while (waited < LEFTOVER_SETTLE_MS) {
            if (skip()) return TypeResult.Typed
            sleep(LEFTOVER_POLL_MS)
            waited += LEFTOVER_POLL_MS
        }
        repeat(missedDeletes(count, before, first, last, field())) {
            awaitGap()
            if (skip()) return TypeResult.Typed
            val result = delete(false, send)
            if (result !== TypeResult.Typed) return result
        }
        return TypeResult.Typed
    }

    private fun delete(backspace: Boolean, send: (Int) -> TypeResult): TypeResult {
        deletedAt = now()
        afterBackspace = backspace
        return send(1)
    }
}

sealed class TypeOp {
    data class Insert(val text: String) : TypeOp()
    /** [backspace]: presses of Backspace, maybe a held one, not one edit that takes several letters. */
    data class Delete(val count: Int, val backspace: Boolean = false) : TypeOp()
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
    private var current: TypeOp? = null

    /** Something waits behind the call that is out. Read from the thread making that call. */
    @Volatile var backlog = false
        private set

    /** A delete the TV has not answered yet, sent or still waiting. */
    val deletePending get() = current is TypeOp.Delete || waiting.any { it is TypeOp.Delete }

    fun add(op: TypeOp) {
        val last = waiting.lastOrNull()
        when {
            last is TypeOp.Insert && op is TypeOp.Insert -> waiting[waiting.lastIndex] = TypeOp.Insert(last.text + op.text)
            last is TypeOp.Delete && op is TypeOp.Delete && last.backspace == op.backspace ->
                waiting[waiting.lastIndex] = last.copy(count = last.count + op.count)
            else -> waiting.addLast(op)
        }
        next()
    }

    private fun next() {
        val op = if (current == null) waiting.removeFirstOrNull() else null
        backlog = waiting.isNotEmpty()
        if (op == null) return
        current = op
        run(op) { result ->
            current = null
            if (result !== TypeResult.Typed) waiting.clear()
            finished(op, result)
            next()
        }
    }
}
