package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Color
import android.text.TextUtils
import android.text.TextPaint
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/** An app name that shrinks until its longest word fits, so no word is broken over two lines. */
@SuppressLint("ViewConstructor", "AppCompatCustomView")
private class TileLabel(private val ui: LayoutUi, value: String) : TextView(ui.context) {
    init {
        text = value
        gravity = android.view.Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(ui.dp(6), 0, ui.dp(6), 0)
    }

    private val wanted by lazy { textSize }
    private var fittedFor = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val room = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        // Only on a new width: a size change asks for another layout pass
        if (room > 0 && room != fittedFor) {
            fittedFor = room
            var size = wanted
            val paint = TextPaint(paint).apply { textSize = size }
            fun longest() = text.split(' ').maxOf { paint.measureText(it) }
            // Glyph hinting makes width not quite proportional to size, so step down to a fit
            while (size > ui.px(10f) && longest() > room) {
                size -= 1f
                paint.textSize = size
            }
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * The first [most] shortcuts as coloured tiles in rows that fill the width. With none saved, one
 * tile that leads to where they are picked.
 */
@SuppressLint("ViewConstructor")
class ShortcutTiles(private val ui: LayoutUi, shortcuts: List<Shortcut>, most: Int, columns: Int) : LinearLayout(ui.context) {

    private val sizes = shortcutRows(shortcuts.size, most, columns)
    val rows = max(1, sizes.size)

    /** In px. */
    var rowHeight = ui.dp(84)
        set(value) {
            field = value
            for (i in 0 until childCount) getChildAt(i).layoutParams.height = value
        }

    init {
        orientation = VERTICAL
        if (sizes.isEmpty()) addRow(ui.row(TILE_GAP, addTile() to 1f))
        var next = 0
        sizes.forEach { n ->
            addRow(ui.row(TILE_GAP, *Array(n) { tile(shortcuts[next + it]) to 1f }))
            next += n
        }
    }

    private fun addRow(row: LinearLayout) = addView(row,
        LayoutParams(LayoutParams.MATCH_PARENT, rowHeight).also { if (childCount > 0) it.topMargin = ui.dp(TILE_GAP) })

    private fun tile(app: Shortcut) = TileLabel(ui, app.title).apply {
        textSize = 17f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(if (app.color == null) ui.theme.primaryText else Color.WHITE)
        background = ui.rounded(app.color ?: ui.theme.circleBtnBg, RADIUS)
        ui.tap(this, RADIUS, LayoutUi.TILE_SCALE) { ui.actions.launchApp(app.id) }
    }

    private fun addTile() = TileLabel(ui, "Add app shortcuts").apply {
        textSize = 17f
        setTextColor(ui.theme.secondaryText)
        background = ui.rounded(ui.theme.circleBtnBg, RADIUS)
        ui.tap(this, RADIUS, LayoutUi.TILE_SCALE) { ui.actions.openShortcutSettings() }
    }

    private companion object {
        const val RADIUS = 20f
    }
}
