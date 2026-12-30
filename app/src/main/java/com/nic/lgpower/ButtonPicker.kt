package com.nic.lgpower

import android.content.SharedPreferences
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/** Whether the list page puts a new button on the remote or changes one. */
sealed interface PickMode {
    /** Stays open for more. */
    object Add : PickMode
    /** Closes after one pick; [current] is the action id being replaced. */
    data class Swap(val current: String) : PickMode
}

enum class PickResult { Landed, RowFull }

class PickRequest(
    val mode: PickMode,
    /** The action ids on the remote right now; asked again after every change. */
    val onRemote: () -> Collection<String>,
    /** Called at once on a tap. */
    val onPick: (id: String) -> PickResult,
    /** The page starts to leave. */
    val onClosing: () -> Unit = {},
    val onClosed: () -> Unit = {},
    /** Takes the last pick back again; without it the message offers no Undo. */
    val onUndo: (() -> Unit)? = null
)

/**
 * A stand-in for the "Add a button" page: every action in one plain list. The real page takes its
 * place with the same [open], [isOpen], [prewarm] and [nameOf].
 */
class ButtonPicker(
    private val activity: AppCompatActivity,
    private val client: WebOsClient,
    private val prefs: SharedPreferences
) {
    private var page: View? = null
    private var request: PickRequest? = null
    private var slide: Sprung<View>? = null

    val isOpen: Boolean get() = request != null

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = close()
    }

    fun prewarm() {}

    fun nameOf(id: String): String? {
        val tv = TvStore.activeId(prefs)
        val titles = client.loadShortcuts(tv).associate { it.id to it.title } + client.cachedApps(tv).orEmpty()
        val inputs = client.cachedInputs(tv).associate { it.id to it.label }
        val pictures = PictureModes.forSavedTv(prefs, tv, current = null).toMap()
        return ButtonActions.find(id, appTitle = { titles[it] }, inputLabel = { inputs[it] },
            pictureLabel = { pictures[it] })?.name
    }

    private fun ids(): List<String> {
        val tv = TvStore.activeId(prefs)
        val apps = client.cachedApps(tv)?.keys ?: client.loadShortcuts(tv).map { it.id }
        return ButtonActions.fixed.map { it.id } +
            ButtonActions.soundModes.map { ButtonActions.SOUND_PREFIX + it.first } +
            PictureModes.forSavedTv(prefs, tv, current = null).map { ButtonActions.PICTURE_PREFIX + it.first } +
            client.cachedInputs(tv).map { ButtonActions.INPUT_PREFIX + it.id } +
            apps.map { ButtonActions.APP_PREFIX + it }
    }

    fun open(request: PickRequest) {
        if (this.request != null) return
        this.request = request
        val theme = ThemeManager.getActiveTheme(activity)
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        fun row(text: String, click: () -> Unit) = TextView(activity).apply {
            this.text = text
            textSize = 16f
            setTextColor(theme.primaryText)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpPx(48f)
            setPadding(dpPx(24f), 0, dpPx(24f), 0)
            setForegroundRipple(rippleColor(theme))
            setOnClickListener { click() }
        }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpPx(48f), 0, dpPx(48f))
            addView(row("Close") { close() })
            ids().forEach { id ->
                addView(row(nameOf(id) ?: id) {
                    val current = this@ButtonPicker.request ?: return@row
                    val result = current.onPick(id)
                    Toast.makeText(activity, if (result == PickResult.RowFull) "This row is full. Six is the most."
                        else "${nameOf(id)} is on your remote", Toast.LENGTH_SHORT).show()
                    if (current.mode is PickMode.Swap && result == PickResult.Landed) postDelayed({ close() }, BoardMotion.SEEN_MS)
                })
            }
        }
        val sheet = ScrollView(activity).apply {
            setBackgroundColor(theme.windowBg)
            isClickable = true
            addView(list)
        }
        content.addView(sheet, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        page = sheet
        val height = content.height.toFloat()
        sheet.translationY = height
        slide = Sprung<View>(sheet, floatProperty("y", { it.translationY }, { v, y -> v.translationY = y }), 0.5f)
            .also { it.to(0f, BoardMotion.PAGE) }
        back.remove()
        activity.onBackPressedDispatcher.addCallback(activity, back)
        back.isEnabled = true
    }

    fun close() {
        val current = request ?: return
        request = null
        back.isEnabled = false
        val sheet = page ?: return
        page = null
        current.onClosing()
        slide?.to((sheet.parent as View).height.toFloat(), BoardMotion.PAGE)
        sheet.postScaled(350) {
            (sheet.parent as? ViewGroup)?.removeView(sheet)
            current.onClosed()
        }
    }
}
