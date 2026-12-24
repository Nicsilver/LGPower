package com.nic.lgpower

import kotlin.math.abs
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
