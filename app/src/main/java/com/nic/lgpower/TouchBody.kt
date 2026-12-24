package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** A large touch surface beside the volume, with Back, Play/Pause and Home under it. */
@SuppressLint("ViewConstructor")
class TouchBody(ui: LayoutUi) : LayoutBody(ui) {
    private val volume = LevelSlider(ui, vertical = true, radiusDp = 999f, iconDp = 28)
    private val bottom = ui.row(14,
        ui.backKey(32) to 1f,
        ui.playPauseKey(36) to 1.5f,
        ui.key(R.drawable.ic_home, 32, "Home") { ui.actions.press("HOME") } to 1f)

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        val surface = LinearLayout(context).apply {
            addView(TouchPadView(ui), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(volume, LinearLayout.LayoutParams(ui.dp(72), MATCH_PARENT).also { it.marginStart = ui.dp(14) })
        }
        addView(surface, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(bottom, LayoutParams(MATCH_PARENT, 0).also { it.topMargin = ui.dp(14) })
    }

    override fun minHeight() = ui.dp(PAD_MIN + 14 + BOTTOM_MIN)

    override fun render(state: RemoteState) = volume.render(state.volume, state.muted)

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        bottom.layoutParams.height = ui.dp(((heightPx / d).roundToInt() - 14 - PAD_MIN).coerceIn(BOTTOM_MIN, BOTTOM_MAX))
    }

    private companion object {
        const val PAD_MIN = 220
        const val BOTTOM_MIN = 80
        const val BOTTOM_MAX = 112
    }
}
