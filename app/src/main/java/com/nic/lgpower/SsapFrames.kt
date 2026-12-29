package com.nic.lgpower

import org.json.JSONObject

/**
 * Error text of an SSAP frame. Most failures carry it in payload.errorText, but a permission
 * failure puts it in the top-level `error` and sends an empty payload.
 */
fun frameErrorText(frame: JSONObject): String? =
    frame.optJSONObject("payload")?.optString("errorText")?.takeIf { it.isNotEmpty() }
        ?: frame.optString("error").takeIf { it.isNotEmpty() }

// What a TV answers for a call its firmware does not have, such as the power service on webOS 1.x
fun isMissingService(message: String) =
    message.trimStart().startsWith("404 no such service or method", ignoreCase = true)

fun isPermissionError(message: String) =
    message.trimStart().startsWith("401") || message.contains("insufficient permission", ignoreCase = true)

/**
 * A response frame fails when the payload says returnValue false, or when it carries a top-level
 * `error` without returnValue true: a TV that adds a stray error to a good reply must not break the call.
 * Real failures (401s included) arrive as type "error" and are handled before this.
 */
fun responseFailed(frame: JSONObject): Boolean {
    val payload = frame.optJSONObject("payload")
    if (payload?.has("returnValue") == true) return !payload.optBoolean("returnValue", true)
    return frame.optString("error").isNotEmpty()
}

enum class KeyboardFocus { UNKNOWN, FIELD, NO_FIELD }

/**
 * Reads a registerRemoteKeyboard frame. Only an explicit focus:false counts as "no field": the TV
 * omits currentWidget (or its keys) when its state is not valid, and LG's IME is closed source, so
 * a missing focus key is unknown rather than a reason to show a hint.
 */
fun keyboardFocusOf(frame: JSONObject): KeyboardFocus {
    if (frame.optString("type") == "error") return KeyboardFocus.UNKNOWN
    val payload = frame.optJSONObject("payload") ?: return KeyboardFocus.UNKNOWN
    if (!payload.optBoolean("returnValue", true)) return KeyboardFocus.UNKNOWN
    val widget = payload.optJSONObject("currentWidget") ?: return KeyboardFocus.UNKNOWN
    if (!widget.has("focus")) return KeyboardFocus.UNKNOWN
    return if (widget.optBoolean("focus")) KeyboardFocus.FIELD else KeyboardFocus.NO_FIELD
}

/** True when the frame says the focus moved. From one field straight to another, focus stays true throughout. */
fun keyboardFocusMoved(frame: JSONObject) = frame.optJSONObject("payload")?.optBoolean("focusChanged") == true

/**
 * True when a frame means typing no longer goes to the same field. [before] is the length reported
 * until now. Our own backspace can claim a focus change too (the browser's address bar), but it
 * always shortens the text, while a move to another field first repeats the old field's length.
 */
fun keyboardFieldChanged(frame: JSONObject, moved: Boolean, before: Int?): Boolean {
    val focus = keyboardFocusOf(frame)
    if (focus == KeyboardFocus.NO_FIELD) return true
    if (focus != KeyboardFocus.FIELD || !moved) return false
    val length = keyboardTextLengthOf(frame)
    return length == null || before == null || length >= before
}

/** The text length the TV reports for the focused field, null when the frame has none (hidden fields omit it). */
fun keyboardTextLengthOf(frame: JSONObject): Int? {
    if (frame.optString("type") == "error") return null
    val widget = frame.optJSONObject("payload")?.optJSONObject("currentWidget") ?: return null
    return if (widget.has("surroundingTextLength")) widget.optInt("surroundingTextLength") else null
}
