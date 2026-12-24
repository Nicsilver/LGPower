package com.nic.lgpower

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

// Pieces the settings pages share

fun Activity.applySystemBarColors(theme: ThemeConfig) {
    window.statusBarColor = theme.windowBg
    window.navigationBarColor = theme.windowBg
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val flags = window.decorView.systemUiVisibility
        window.decorView.systemUiVisibility = if (theme.statusBarLightIcons)
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        else
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
    }
}

fun Switch.tintFor(theme: ThemeConfig) {
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    trackTintList = ColorStateList(states, intArrayOf(theme.switchTrackOn, theme.switchTrackOff))
    thumbTintList = ColorStateList(states, intArrayOf(theme.switchThumbOn, theme.switchThumbOff))
}

private fun Context.pressableBackground(): Int =
    TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId

// The whole row is the touch target; the Switch only draws state, so a tap on it reaches the row
// once instead of toggling twice.
fun makeRowToggle(sw: Switch) {
    val row = sw.parent as View
    row.setBackgroundResource(row.context.pressableBackground())
    row.isClickable = true
    row.isFocusable = true
    sw.isClickable = false
    sw.isFocusable = false
    sw.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    row.setOnClickListener { sw.toggle() }
    row.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Switch::class.java.name
            info.isCheckable = true
            info.isChecked = sw.isChecked
        }
    }
}

/** An indented row under another one: what it sets, the current value and a chevron. */
fun Context.subRow(theme: ThemeConfig, label: String, value: String, textSp: Float, heightDp: Int, onClick: () -> Unit): View {
    val d = resources.displayMetrics.density
    fun dp(v: Int) = (v * d).roundToInt()
    return LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(heightDp)
        setPadding(dp(32), dp(8), dp(12), dp(8))
        setBackgroundResource(pressableBackground())
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
        addView(TextView(context).apply { text = label; textSize = textSp; setTextColor(theme.primaryText) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).also { it.marginEnd = dp(8) })
        addView(TextView(context).apply { text = value; textSize = textSp; setTextColor(theme.secondaryText) })
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = ColorStateList.valueOf(if (theme.statusBarLightIcons) 0xFF555555.toInt() else 0xFFAAAAAA.toInt())
        }, LinearLayout.LayoutParams(dp(16), dp(16)).also { it.marginStart = dp(8) })
    }
}

fun Context.rowDivider(theme: ThemeConfig, startDp: Int): View = View(this).apply {
    setBackgroundColor(theme.divider)
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        .also { it.marginStart = (startDp * resources.displayMetrics.density).roundToInt() }
}
