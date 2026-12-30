package com.nic.lgpower

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw

fun Activity.showPickerSheet(
    title: String,
    items: List<Triple<String, String, Boolean>>,
    onLongPress: ((String) -> Unit)? = null,
    footer: List<Pair<String, String>> = emptyList(),
    onSelect: (String) -> Unit
) {
    val dialog = Dialog(this)
    dialog.setContentView(R.layout.dialog_input_picker)
    val theme = ThemeManager.getActiveTheme(this)
    val d = resources.displayMetrics.density

    dialog.window?.apply {
        setBackgroundDrawableResource(android.R.color.transparent)
        setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        setGravity(Gravity.BOTTOM)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(0.5f)
        attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
    }

    val root = dialog.findViewById<LinearLayout>(R.id.picker_root)
    root.background = GradientDrawable().apply {
        setColor(theme.windowBg)
        val r = 20 * d
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }

    dialog.findViewById<TextView>(R.id.dialog_picker_title).apply {
        text = title.uppercase()
        setTextColor(theme.sectionLabel)
    }

    fun newCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(theme.surfaceBg)
            cornerRadius = 14 * d
        }
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    fun addRow(card: LinearLayout, id: String, label: String, isActive: Boolean, longPress: Boolean) {
        if (card.childCount > 0) {
            card.addView(android.view.View(this).apply {
                setBackgroundColor(theme.divider)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    .also { it.marginStart = (16 * d).toInt() }
            })
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true; isFocusable = true
            // Pressed feedback; rows had none, so a tap looked like nothing happened
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x2A)),
                null, android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE))
            setPadding((16*d).toInt(), 0, (16*d).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (52*d).toInt())
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(theme.primaryText)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (isActive) {
            row.addView(TextView(this).apply {
                text = "✓"
                textSize = 18f
                setTextColor(theme.btnAccentBg)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
        }
        // Let the ripple show before the sheet goes away
        row.setOnClickListener { row.postDelayed({ dialog.dismiss(); onSelect(id) }, 110) }
        if (longPress && onLongPress != null) row.setOnLongClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            dialog.dismiss(); onLongPress(id); true
        }
        card.addView(row)
        // Moves nothing unless the sheet is too tall for the screen and the row starts out below it
        if (isActive) row.doOnPreDraw { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true) }
    }

    val container = dialog.findViewById<LinearLayout>(R.id.inputs_container)
    val card = newCard()
    items.forEach { (id, label, isActive) -> addRow(card, id, label, isActive, longPress = true) }
    container.addView(card)
    // A card of its own for what is not one of the choices above
    if (footer.isNotEmpty()) {
        val extra = newCard()
        footer.forEach { (id, label) -> addRow(extra, id, label, isActive = false, longPress = false) }
        (extra.layoutParams as LinearLayout.LayoutParams).topMargin = (14 * d).toInt()
        container.addView(extra)
    }
    dialog.show()
}
