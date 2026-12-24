package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout

/** Every control a tile that reaches the edge; all of them grow by the same share. */
@SuppressLint("ViewConstructor")
class SlabsBody(ui: LayoutUi) : LayoutBody(ui) {
    private val volume = LevelSlider(ui, vertical = false, radiusDp = LayoutUi.TILE_RADIUS, iconDp = 30)

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        band(arrow(Arrow.UP, R.drawable.ic_arrow_up, "Up"), 3f)
        band(ui.row(GAP, arrow(Arrow.LEFT, R.drawable.ic_arrow_left, "Left") to 1f, ok() to 1.5f,
            arrow(Arrow.RIGHT, R.drawable.ic_arrow_right, "Right") to 1f), 4.2f)
        band(arrow(Arrow.DOWN, R.drawable.ic_arrow_down, "Down"), 3f)
        band(volume, 2f)
        band(ui.row(GAP, ui.backKey(34) to 1f, ui.playPauseKey(38) to 1.5f), 2.6f)
    }

    private fun band(view: View, weight: Float) =
        addView(view, LayoutParams(MATCH_PARENT, 0, weight).also { if (childCount > 0) it.topMargin = ui.dp(GAP) })

    private fun arrow(arrow: Arrow, icon: Int, label: String) = FrameLayout(context).apply {
        background = ui.rounded(ui.theme.dpadRingBg, LayoutUi.TILE_RADIUS)
        contentDescription = label
        addView(ui.icon(icon), FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER))
        ui.hold(this, LayoutUi.TILE_RADIUS, LayoutUi.TILE_SCALE, ui.actions.arrow(arrow))
    }

    // One shade off the arrows, so the middle can be told apart without reading it
    private fun ok() = ui.text("OK", 34f, bold = true).apply {
        val lift = if (isDark(ui.theme)) 0.06f else 0.1f
        background = ui.rounded(ColorUtil.mix(ui.theme.dpadRingBg, ui.theme.primaryText, lift), LayoutUi.TILE_RADIUS)
        ui.tap(this, LayoutUi.TILE_RADIUS, LayoutUi.TILE_SCALE) { ui.actions.ok() }
    }

    // Below this the bottom keys fall under 72 dp
    override fun minHeight() = ui.dp((SHARES * 28).toInt() + 4 * GAP)

    override fun render(state: RemoteState) = volume.render(state.volume, state.muted)

    private companion object {
        const val GAP = 14
        const val SHARES = 14.8f
    }
}
