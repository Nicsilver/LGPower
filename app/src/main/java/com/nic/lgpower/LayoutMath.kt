package com.nic.lgpower

import kotlin.math.floor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Level of a control [length] long at [pos]: vertical ones fill upwards, horizontal ones rightwards. */
fun levelAt(pos: Float, length: Float, vertical: Boolean): Int {
    if (length <= 0f) return 0
    val fraction = if (vertical) 1f - pos / length else pos / length
    return (fraction * 100).toInt().coerceIn(0, 100)
}

enum class LevelTap { UP, DOWN, UNMUTE }

/** A tap steps toward the end it lands on; while muted, one on the number unmutes. */
fun levelTap(pos: Float, length: Float, vertical: Boolean, muted: Boolean, numberReach: Float): LevelTap = when {
    muted && abs(pos - length / 2) <= numberReach -> LevelTap.UNMUTE
    (pos < length / 2) == vertical -> LevelTap.UP
    else -> LevelTap.DOWN
}

enum class Arrow { UP, RIGHT, DOWN, LEFT }

/** Which arrow a touch belongs to, measured from the middle of the dial. */
fun dialArrow(dx: Float, dy: Float): Arrow = when {
    abs(dx) > abs(dy) -> if (dx > 0) Arrow.RIGHT else Arrow.LEFT
    else -> if (dy > 0) Arrow.DOWN else Arrow.UP
}

/** Sizes in dp. */
data class BigDialSizes(val dial: Int, val slider: Int, val keys: Int, val gap: Int)

private const val DIAL_MAX = 440
private const val DIAL_MIN = 232
private const val SLIDER_MIN = 56
private const val SLIDER_MAX = 164
private const val KEYS_MIN = 72
private const val KEYS_MAX = 180

const val BIG_DIAL_MIN_HEIGHT = DIAL_MIN + 2 * 22 + SLIDER_MIN + KEYS_MIN

/**
 * The circle is as wide as the screen allows; the slider and the keys share what it leaves.
 * Only when those would get too small does the circle give up height.
 */
fun bigDialSizes(width: Int, height: Int): BigDialSizes {
    val gap = if (height >= 820) 26 else 22
    var dial = (width - 16).coerceIn(DIAL_MIN, DIAL_MAX)
    // A little air above and below, so the block does not touch the header
    var rest = height - dial - 2 * gap - 11
    if (rest < SLIDER_MIN + KEYS_MIN) {
        dial = (height - 2 * gap - SLIDER_MIN - KEYS_MIN).coerceIn(DIAL_MIN, dial)
        rest = SLIDER_MIN + KEYS_MIN
    }
    val slider = (rest * 0.425f).roundToInt().coerceIn(SLIDER_MIN, SLIDER_MAX)
    val keys = (rest - slider).coerceIn(KEYS_MIN, KEYS_MAX)
    return BigDialSizes(dial, slider, keys, gap)
}

/** [h] between the sizes drawn for the three reference phones, flat beyond them. */
private fun along(h: Int, short: Int, mid: Int, tall: Int): Int = when {
    h <= 709 -> short
    h <= 757 -> short + (mid - short) * (h - 709) / (757 - 709)
    h <= 842 -> mid + (tall - mid) * (h - 757) / (842 - 757)
    else -> tall
}

/** How many shortcut tiles each row holds: one row up to 3, then two that fill edge to edge. */
fun shortcutRows(count: Int, most: Int, columns: Int): List<Int> {
    val n = min(count, most)
    if (n <= 0) return emptyList()
    val perRow = if (n <= 2 || (n <= 3 && columns > 2)) n else (n + 1) / 2
    return (0 until n step perRow).map { min(perRow, n - it) }
}

const val STREAM_CORNER_KEY = 60

/** The widest circle a box [width] wide can hold with a round key still clear of it in each corner. */
fun dialBetweenCorners(width: Int): Int {
    val key = STREAM_CORNER_KEY / 2
    val across = width / 2 - key
    return (across * across / (2 * key + CORNER_AIR) - CORNER_AIR).coerceIn(0, width)
}

private const val CORNER_AIR = 4
private const val GAP = 14
private const val STREAM_DIAL_MIN = 232
private const val STREAM_TILE_MIN = 56
private const val STREAM_VOLUME_MIN = 56
private const val STREAM_STRIP_MIN = 72
private const val STREAM_STRIP_MAX = 200

data class StreamSizes(val tile: Int, val dial: Int, val volume: Int, val strip: Int)

fun streamMinHeight(rows: Int) =
    rows * STREAM_TILE_MIN + (rows - 1) * TILE_GAP + STREAM_DIAL_MIN + STREAM_VOLUME_MIN + STREAM_STRIP_MIN + 3 * GAP

const val TILE_GAP = 10

/** [width] is the whole screen's, [rows] how many rows of shortcut tiles there are (at least 1). */
fun streamSizes(width: Int, height: Int, rows: Int): StreamSizes {
    val content = width - 32
    var tile = if (rows == 1) along(height, 84, 92, 112) else along(height, 74, 84, 106)
    var volume = if (rows == 1) along(height, 104, 112, 128) else along(height, 92, 96, 108)
    val wanted = if (rows == 1) min(along(height, 340, 364, 380), content)
                 else min(along(height, 300, 316, 332), content - 48)
    var dial = min(wanted, dialBetweenCorners(content))
    fun left() = height - rows * tile - (rows - 1) * TILE_GAP - dial - volume - 3 * GAP
    // Short of room, the dial gives up height first, then the tiles and the slider
    if (left() < STREAM_STRIP_MIN) dial = max(min(dial, STREAM_DIAL_MIN), dial - (STREAM_STRIP_MIN - left()))
    if (left() < STREAM_STRIP_MIN) {
        volume = max(STREAM_VOLUME_MIN, volume - (STREAM_STRIP_MIN - left()))
        if (left() < STREAM_STRIP_MIN) tile = max(STREAM_TILE_MIN, tile - (STREAM_STRIP_MIN - left() + rows - 1) / rows)
    }
    return StreamSizes(tile, dial, volume, left().coerceIn(STREAM_STRIP_MIN, STREAM_STRIP_MAX))
}

const val HAND_TOP = 84
const val HAND_VOLUME = 72
private const val HAND_DIAL_MIN = 200
private const val HAND_KEYS_MIN = 72
private const val HAND_TILE_MIN = 52
private const val HAND_BOTTOM_MIN = 72

data class HandSizes(val tile: Int, val dial: Int, val keys: Int, val bottom: Int)

fun handMinHeight(rows: Int) = HAND_TOP + rows * HAND_TILE_MIN + (rows - 1) * TILE_GAP +
    HAND_KEYS_MIN + HAND_DIAL_MIN + HAND_BOTTOM_MIN + 4 * GAP

/** The dial and slider row is as tall as the dial is wide; the three small keys get what is left. */
fun handSizes(width: Int, height: Int, rows: Int): HandSizes {
    var tile = when {
        rows == 1 -> along(height, 92, 106, 130)
        width < 400 -> 56
        else -> 58
    }
    var dial = max(HAND_DIAL_MIN, width - 32 - HAND_VOLUME - GAP)
    var bottom = along(height, 100, 112, 124)
    fun left() = height - HAND_TOP - rows * tile - (rows - 1) * TILE_GAP - dial - bottom - 4 * GAP
    if (left() < HAND_KEYS_MIN) dial = max(HAND_DIAL_MIN, dial - (HAND_KEYS_MIN - left()))
    if (left() < HAND_KEYS_MIN) {
        tile = max(HAND_TILE_MIN, tile - (HAND_KEYS_MIN - left() + rows - 1) / rows)
        bottom = max(HAND_BOTTOM_MIN, bottom - max(0, HAND_KEYS_MIN - left()))
    }
    return HandSizes(tile, dial, max(HAND_KEYS_MIN, left()), bottom)
}

private const val LIVE_DIAL_MIN = 150
private const val LIVE_PAD_MIN = 4 * 48 + 3 * 8
const val LIVE_KEYS = 88
const val LIVE_KEYS_GAP = 12
const val LIVE_MIN_HEIGHT = LIVE_DIAL_MIN + LIVE_KEYS_GAP + LIVE_KEYS + GAP + LIVE_PAD_MIN

/** The dial's height; the number pad under it takes whatever is left, so it is what gives on a small screen. */
fun liveDial(width: Int, height: Int): Int =
    min(width - 192, height - LIVE_KEYS_GAP - LIVE_KEYS - GAP - LIVE_PAD_MIN).coerceAtLeast(LIVE_DIAL_MIN)

/** A number typed after [shown], as the channel display echoes it: four digits at most. */
fun typedAfter(shown: String, key: String) = (if (shown.length >= 4) "" else shown) + key

/** The height each of [rows] rows of pictures can have so that [content], drawn with them [now] high, fits [room]. */
fun fittedPicture(room: Int, content: Int, now: Int, rows: Int, least: Int, most: Int): Int =
    ((room - (content - rows * now)) / rows).coerceIn(least, most)

private const val TOUCH_PAD_MIN = 220
private const val TOUCH_SLIDER = 64
private const val TOUCH_SLIDER_MAX = 72
private const val TOUCH_KEYS_MIN = 88
private const val TOUCH_KEYS_MAX = 96
const val TOUCH_MIN_HEIGHT = TOUCH_PAD_MIN + GAP + SLIDER_MIN + GAP + TOUCH_KEYS_MIN

data class TouchSizes(val slider: Int, val keys: Int)

/** The slider stays slim and the keys stop growing early, so spare height goes to the pad. */
fun touchSizes(height: Int): TouchSizes {
    val keys = along(height, TOUCH_KEYS_MIN, TOUCH_KEYS_MAX, TOUCH_KEYS_MAX)
    val slider = (TOUCH_SLIDER + (height - 842) / 8).coerceIn(TOUCH_SLIDER, TOUCH_SLIDER_MAX)
    val spare = height - 2 * GAP - keys - TOUCH_PAD_MIN
    return TouchSizes(min(slider, spare).coerceAtLeast(SLIDER_MIN), keys)
}

/** How a row of the full remote that is fuller than it used to be fits the screen, in dp. */
data class RowFit(val button: Float, val gap: Float, val side: Float)

/**
 * Up to [usual] buttons a row is as it always was (null). Past that the buttons shrink to fit, and
 * from six the side margin narrows as well so they stay big enough to hit.
 */
fun rowFit(count: Int, usual: Int, screen: Float, margin: Float, button: Float): RowFit? {
    if (count <= usual) return null
    val side = if (count >= 6) min(12f, margin) else margin
    val gap = 8f
    return RowFit(min(button, floor((screen - 2 * side - (count - 1) * gap) / count)), gap, side)
}
