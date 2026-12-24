package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

/** Volume and channel either side of a small dial, over the number pad with Guide and Info. */
@SuppressLint("ViewConstructor")
class LiveTvBody(ui: LayoutUi) : LayoutBody(ui) {
    private val volume = LevelSlider(ui, vertical = true, radiusDp = 999f, iconDp = 26, endPaddingDp = 18)
    private val dial = DialView(ui, okDp = 200, arrowDp = 30, okShare = 0.48f)
    private val mute = ui.key(R.drawable.ic_mute, 26, "Mute") { ui.actions.toggleMute() }
    private val top = LinearLayout(context).apply { isBaselineAligned = false }

    private var typed = ""
    private val clearTyped = Runnable {
        typed = ""
        showInTitle(null)
    }

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        val middle = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(dial, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(ui.row(14, ui.backKey(26) to 1f, mute to 1f), LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(LIVE_KEYS))
                .also { it.topMargin = ui.dp(LIVE_KEYS_GAP) })
        }
        top.addView(volume, LinearLayout.LayoutParams(ui.dp(68), MATCH_PARENT))
        top.addView(middle, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            .also { it.marginStart = ui.dp(14); it.marginEnd = ui.dp(14) })
        top.addView(ChannelRocker(ui, 26), LinearLayout.LayoutParams(ui.dp(68), MATCH_PARENT))
        addView(top, LayoutParams(MATCH_PARENT, 0))

        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("Guide", "0", "Info"))
            .forEachIndexed { i, keys ->
                addView(ui.row(8, *keys.map { padKey(it) to 1f }.toTypedArray()),
                    LayoutParams(MATCH_PARENT, 0, 1f).also { it.topMargin = ui.dp(if (i == 0) 14 else 8) })
            }
    }

    // The number page's keys: what they send, and the digits echoed at the top
    private fun padKey(label: String) = ui.text(label, 28f).apply {
        val digit = label.all { it.isDigit() }
        if (digit) typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        else {
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ColorUtils.setAlphaComponent(ui.theme.primaryText, 0xCC))
        }
        includeFontPadding = false
        // A step back from the tiles around it, towards the page
        background = ui.rounded(ColorUtil.mix(ui.theme.windowBg, ui.theme.circleBtnBg, 0.72f), LayoutUi.TILE_RADIUS)
        ui.tap(this, LayoutUi.TILE_RADIUS, LayoutUi.TILE_SCALE) {
            ui.actions.press(if (digit) label else label.uppercase())
            if (digit) echo(label)
        }
    }

    private fun echo(digit: String) {
        typed = typedAfter(typed, digit)
        showInTitle(typed)
        removeCallbacks(clearTyped)
        postDelayed(clearTyped, ECHO_MS)
    }

    override fun minHeight() = ui.dp(LIVE_MIN_HEIGHT)

    override fun render(state: RemoteState) {
        volume.render(state.volume, state.muted)
        ui.showMuted(mute, state.muted)
    }

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        val dialDp = liveDial((widthPx / d).roundToInt(), (heightPx / d).roundToInt())
        top.layoutParams.height = ui.dp(dialDp + LIVE_KEYS_GAP + LIVE_KEYS)
    }

    private companion object {
        const val ECHO_MS = 2_000L
    }
}
