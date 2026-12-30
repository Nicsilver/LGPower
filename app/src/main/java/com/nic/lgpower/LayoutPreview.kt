package com.nic.lgpower

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec.EXACTLY
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

// The room under the status bar on the 412 x 915 dp phone the sizes are drawn for
private const val REF_WIDTH = 412
private const val REF_HEIGHT = 842

/**
 * A picture of a remote made of the remote's own views, laid out at phone size and scaled
 * down, so it cannot drift from the app.
 */
@SuppressLint("ViewConstructor")
class RemotePicture(context: Context, private val remote: View, theme: ThemeConfig) : ViewGroup(context) {

    private val density = resources.displayMetrics.density
    private val refWidth = (REF_WIDTH * density).roundToInt()
    private val refHeight = (REF_HEIGHT * density).roundToInt()

    init {
        addView(remote)
        background = GradientDrawable().apply { setColor(theme.windowBg); cornerRadius = 13 * density }
        clipToOutline = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        remote.measure(MeasureSpec.makeMeasureSpec(refWidth, EXACTLY), MeasureSpec.makeMeasureSpec(refHeight, EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val scale = min((r - l).toFloat() / refWidth, (b - t).toFloat() / refHeight)
        remote.layout(0, 0, refWidth, refHeight)
        remote.pivotX = 0f
        remote.pivotY = 0f
        remote.scaleX = scale
        remote.scaleY = scale
        remote.translationX = ((r - l) - refWidth * scale) / 2
    }

    // Taps belong to the card around the picture
    override fun onInterceptTouchEvent(ev: MotionEvent) = true
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = false
}

private object NoActions : RemoteActions {
    override val volume = object : LevelActions {
        override fun step(up: Boolean) {}
        override fun dragTo(level: Int) {}
        override fun dragEnd(level: Int) {}
        override fun dragCancel(level: Int) {}
        override fun swipeEnabled() = false
    }
    override fun arrow(arrow: Arrow) = object : HoldKey {
        override fun down() {}
        override fun up() {}
    }
    override fun ok() {}
    override fun touchpad(pad: View) {}
    override fun press(key: String) {}
    override fun playPause() {}
    override fun power() {}
    override fun powerIr() {}
    override fun toggleMute() {}
    override fun channel(up: Boolean) {}
    override fun launchApp(appId: String) {}
    override fun notOnTv(name: String) {}
    override fun openInputs() {}
    override fun openKeyboard() {}
    override fun openShortcutSettings() {}
    override fun playKey(key: String) {}
    override fun stepVolume(up: Boolean) {}
    override fun stepBrightness(up: Boolean) {}
    override fun liveTv() {}
    override fun switchInput(inputId: String) {}
    override fun screenOff() {}
    override fun openPictureModes() {}
    override fun openSoundModes() {}
    override fun setPictureMode(mode: String) {}
    override fun setSoundMode(mode: String) {}
    override fun openColorKeys() {}
    override fun openMediaKeys() {}
    override fun openNumpad() {}
    override fun openServiceMenu() {}
    override fun touchpadButton(button: View) {}
}

private fun dot(context: Context) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF4CAF50.toInt()) }

fun Activity.layoutPicture(
    layout: RemoteLayout,
    leftHanded: Boolean,
    tvName: String,
    theme: ThemeConfig,
    shortcuts: List<Shortcut>
): View {
    val ui = LayoutUi(this, theme, NoActions, live = false)
    val remote = LayoutScreen(ui, layout, leftHanded, shortcuts)
    remote.title.text = tvName
    remote.render(RemoteState(volume = 18, now = NowLine(shortcuts.firstOrNull()?.title ?: "YouTube", "Playing")))
    // The dot and gear sit above the layout on the real screen
    val corner = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(View(context).apply { background = dot(context) },
            LinearLayout.LayoutParams(ui.dp(6), ui.dp(6)).also { it.marginEnd = ui.dp(4) })
        addView(ui.icon(R.drawable.ic_settings, theme.primaryText).apply {
            scaleType = ImageView.ScaleType.CENTER; alpha = 0.35f
        }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
    }
    val screen = FrameLayout(this).apply {
        addView(remote)
        addView(corner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END).also { it.topMargin = ui.dp(12); it.marginEnd = ui.dp(8) })
    }
    return RemotePicture(this, screen, theme)
}

fun Activity.fullRemotePicture(tvId: String, tvName: String, theme: ThemeConfig): View {
    val prefs = getSharedPreferences("webos", Context.MODE_PRIVATE)
    val client = WebOsClient(this)
    val root = LayoutInflater.from(this).inflate(R.layout.activity_main, null)
    val layout = ButtonStore.load(prefs, tvId)
    val buttons = RemoteButtons(root, layout, actionFinder(prefs, client, tvId, layout), client::loadCachedIcon,
        client::loadCachedColor, screenDp = REF_WIDTH.toFloat(),
        screenPx = (REF_WIDTH * resources.displayMetrics.density).roundToInt())
    styleRemoteViews(root, theme, buttons)
    root.findViewById<TextView>(R.id.tv_main_title).apply { styleRemoteTitle(this, theme); text = tvName }
    fillShortcutRows(root.findViewById(R.id.shortcuts_row), client.loadShortcuts(tvId), theme, client::loadCachedColor, null)
    showPadMode(root, buttons, prefs.getBoolean(MainActivity.PREF_PAD_INSTEAD_OF_DPAD, false), swapped = false)
    val channel = RightPill.get(prefs) == RightPill.CHANNEL
    showRightPillMode(root, channel)
    val pill = resources.getDimensionPixelSize(R.dimen.dpad_size)
    fun level(label: Int, bar: Int, value: Int) {
        root.findViewById<TextView>(label).text = value.toString()
        root.findViewById<View>(bar).layoutParams.height = pill * value / 100
    }
    level(R.id.volume_label, R.id.volume_bar, 18)
    if (!channel) level(R.id.brightness_label, R.id.brightness_bar, 70)
    root.findViewById<View>(R.id.status_dot).background = dot(this)
    return RemotePicture(this, root, theme)
}
