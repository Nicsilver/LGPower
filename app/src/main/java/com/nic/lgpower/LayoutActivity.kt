package com.nic.lgpower

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import kotlin.math.roundToInt

/** "<TV name> layout": the full remote and a picture of every other layout. */
class LayoutActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("webos", MODE_PRIVATE) }
    private val theme by lazy { ThemeManager.getActiveTheme(this) }
    private lateinit var tv: TvStore.Tv
    private val pictures = ArrayList<View>()
    private val cards = HashMap<RemoteLayout, View>()
    private lateinit var content: LinearLayout
    private val shortcuts by lazy { WebOsClient(this).layoutShortcuts(tv.id) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_TV_ID)
        val found = TvStore.list(prefs).firstOrNull { it.id == id }
        if (found == null) { finish(); return }
        tv = found
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = object : NestedScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                fitPictures(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight,
                    MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            setBackgroundColor(theme.windowBg)
            addView(content)
        }
        setContentView(scroll)
        SystemBars.applyTo(this, scroll, theme.windowBg)
        applySystemBarColors(theme)
        build()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun text(value: String, sp: Float, color: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    // The thumb choice under the pictures would otherwise be off the screen on a shorter phone
    private fun fitPictures(width: Int, room: Int) {
        if (!LayoutStore.chosen(prefs, tv.id).hasThumbSide) return
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val now = pictures.first().layoutParams.height
        val height = fittedPicture(room, content.measuredHeight, now, rows = 2, least = dp(150), most = dp(196))
        if (height != now) pictures.forEach { it.layoutParams.height = height; it.requestLayout() }
    }

    private fun build() {
        content.removeAllViews()
        cards.clear()
        pictures.clear()
        val chosen = LayoutStore.chosen(prefs, tv.id)
        content.setPadding(dp(16), 0, dp(16), dp(if (chosen.hasThumbSide) 16 else 40))
        val left = LayoutStore.leftHanded(prefs, tv.id)

        content.addView(text("${tv.name} layout", 30f, theme.primaryText).apply { typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(-1, -2).also { it.setMargins(dp(6), dp(20), dp(6), dp(14)) })

        val full = card(RemoteLayout.FULL, horizontal = true).apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(fullRemotePicture(tv.id, tv.name, theme), LinearLayout.LayoutParams(dp(78), dp(148)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(RemoteLayout.FULL.label, 17f, theme.primaryText, medium = true))
                addView(text("Every button. All TVs start with this one.", 15f, theme.secondaryText),
                    LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(3) })
            }, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(16) })
            if (ButtonStore.remoteEdits(prefs) && tv.id == TvStore.activeId(prefs)) addView(pencil(), LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        content.addView(full, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) })

        // Shorter pictures when the thumb choice has to fit under them
        val pictureHeight = if (chosen.hasThumbSide) 196 else 222
        RemoteLayout.values().filter { it != RemoteLayout.FULL }.chunked(3).forEachIndexed { row, three ->
            val line = LinearLayout(this).apply { isBaselineAligned = false }
            for (i in 0 until 3) {
                val layout = three.getOrNull(i)
                val cell = if (layout == null) View(this) else card(layout, horizontal = false).apply {
                    setPadding(dp(4), dp(4), dp(4), dp(9))
                    addView(layoutPicture(layout, left, tv.name, theme, shortcuts).also { pictures += it }, LinearLayout.LayoutParams(-1, dp(pictureHeight)))
                    addView(text(layout.label, 16f, theme.primaryText, medium = true).apply { gravity = Gravity.CENTER },
                        LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
                }
                line.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).also { if (i > 0) it.marginStart = dp(8) })
            }
            content.addView(line, LinearLayout.LayoutParams(-1, -2).also { if (row > 0) it.topMargin = dp(10) })
        }

        if (chosen.hasThumbSide) content.addView(thumbRow(left),
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) })
    }

    private fun pencil() = android.widget.ImageButton(this).apply {
        setImageResource(R.drawable.ic_kb_pen)
        imageTintList = ColorStateList.valueOf(theme.primaryText)
        background = RippleDrawable(ColorStateList.valueOf(rippleColor(theme)), null, null)
        contentDescription = "Edit remote"
        setOnClickListener {
            RemoteEditor.requested = true
            // Straight back to the remote, over this page and Settings
            startActivity(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    /** A tappable card for [layout], outlined when it is the chosen one. */
    private fun card(layout: RemoteLayout, horizontal: Boolean) = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (horizontal) gravity = Gravity.CENTER_VERTICAL
        val selected = LayoutStore.chosen(prefs, tv.id) == layout
        val shape = GradientDrawable().apply {
            setColor(theme.surfaceBg)
            cornerRadius = dp(18).toFloat()
            if (selected) setStroke(dp(2), theme.primaryText)
        }
        background = RippleDrawable(ColorStateList.valueOf(rippleColor(theme)), shape, null)
        isClickable = true; isFocusable = true
        isSelected = selected
        contentDescription = layout.label
        setOnClickListener { pick(layout) }
        cards[layout] = this
    }

    private fun pick(layout: RemoteLayout) {
        if (LayoutStore.chosen(prefs, tv.id) == layout) return
        LayoutStore.choose(prefs, tv.id, layout)
        build()
        cards[layout]?.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
    }

    private fun thumbRow(left: Boolean) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(4), dp(4), dp(4))
        background = GradientDrawable().apply { setColor(theme.surfaceBg); cornerRadius = dp(16).toFloat() }
        addView(text("Thumb", 17f, theme.primaryText), LinearLayout.LayoutParams(0, -2, 1f))
        val segments = LinearLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(ColorUtil.mix(theme.surfaceBg, theme.primaryText, 0.06f)); cornerRadius = dp(13).toFloat()
            }
        }
        listOf("Left" to true, "Right" to false).forEach { (label, value) ->
            val on = left == value
            segments.addView(text(label, 17f, if (on) theme.btnAccentText else theme.secondaryText, medium = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(56)
                if (on) background = GradientDrawable().apply { setColor(theme.btnAccentBg); cornerRadius = dp(13).toFloat() }
                isSelected = on
                contentDescription = "Thumb $label"
                setOnClickListener {
                    LayoutStore.setLeftHanded(prefs, tv.id, value)
                    build()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        addView(segments, LinearLayout.LayoutParams(dp(190), -2))
    }

    companion object {
        const val EXTRA_TV_ID = "tv_id"
    }
}
