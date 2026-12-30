package com.nic.lgpower

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import kotlin.math.max

private val DIAL_PLACES = intArrayOf(R.id.place_0, R.id.place_1, R.id.place_2, R.id.place_3, R.id.place_4, R.id.place_5)

private val VIEW_IDS = mapOf(
    "power" to R.id.btn_power, "touchpad" to R.id.btn_touchpad, "keyboard" to R.id.btn_keyboard,
    "play_pause" to R.id.btn_play_pause, "home" to R.id.btn_home, "mute" to R.id.btn_mute, "input" to R.id.btn_input,
    "back" to R.id.btn_back, "media" to R.id.btn_media, "menu" to R.id.btn_settings,
    "screen_off" to R.id.btn_screen_off, "picture" to R.id.btn_picture, "numpad" to R.id.btn_numpad,
    "colors" to R.id.btn_colors, "sound" to R.id.btn_sound
)

/**
 * Finds the action behind a stored id without asking the TV. Once the TV's own list of apps is
 * [installed], that is what says whether an app is still there; until then the saved names do.
 */
fun actionFinder(prefs: SharedPreferences, client: WebOsClient, tvId: String?, layout: ButtonLayout,
                 installed: Map<String, String>? = null): (String) -> RemoteAction? {
    val shortcuts by lazy { client.loadShortcuts(tvId).associate { it.id to it.title } }
    val inputs by lazy { client.cachedInputs().associate { it.id to it.label } }
    val pictures by lazy { PictureModes.forSavedTv(prefs, tvId, current = null).toMap() }
    return { id ->
        ButtonActions.find(id,
            appTitle = { app -> if (installed != null) installed[app] else layout.names[id] ?: shortcuts[app] },
            inputLabel = { input -> inputs[input] ?: layout.names[id] },
            pictureLabel = { mode -> pictures[mode] ?: layout.names[id] })
    }
}

/**
 * The full remote's buttons, built into activity_main's containers from a [ButtonLayout]. The
 * default layout comes out as the XML once had it; only fuller rows are sized differently.
 */
class RemoteButtons(
    private val root: View,
    val layout: ButtonLayout,
    private val find: (String) -> RemoteAction?,
    private val appIcon: (String) -> Bitmap?,
    private val appColor: (String) -> Int?,
    private val screenDp: Float = root.resources.configuration.screenWidthDp.toFloat()
) {
    /** A button on screen and what it does; [icon] is set where the button is not an ImageButton itself. */
    class Slot(val action: RemoteAction, val button: View, val icon: ImageView? = null)

    val slots = ArrayList<Slot>()

    /** The D-pad buttons, which take the Touchpad buttons' places while the pad replaces the arrows. */
    val dpads = ArrayList<Slot>()
    private val touchpadCells = ArrayList<View>()
    private val dpadCells = ArrayList<View>()

    private val context = root.context
    private val inflater = LayoutInflater.from(context)
    private val density = context.resources.displayMetrics.density
    private val margin = context.resources.getDimension(R.dimen.main_pad_h) / density
    private val claimed = HashSet<Int>()

    private class Name(val cell: View, val full: String, val short: String)

    private class Size(val button: Float, val labelGap: Float, val oneLine: Boolean = false, val maxName: Float? = null)

    init {
        fillTop()
        fillDial()
        fillBottom()
    }

    fun views(actionId: String): List<View> = slots.filter { it.action.id == actionId }.map { it.button }

    fun tint(theme: ThemeConfig) {
        val tint = ColorStateList.valueOf(theme.circleBtnIconTint)
        (slots + dpads).forEach { slot ->
            slot.icon?.imageTintList = tint
            val icon = slot.action.icon
            val button = slot.button
            if (button is ImageButton && icon is ActionIcon.Image && icon.tinted && slot.action.fill == null)
                button.imageTintList = tint
            if (button is Button && icon is ActionIcon.Word) button.setTextColor(theme.primaryText)
        }
    }

    // The Touchpad button answers to the finger moving off it, so a ripple would be left behind
    fun ripple(color: Int) = (slots.filter { it.action.hold !== ActionHold.Touchpad } + dpads)
        .forEach { it.button.setForegroundRipple(color) }

    fun showPadMode(pad: Boolean) {
        touchpadCells.forEach { it.visibility = if (pad) View.GONE else View.VISIBLE }
        dpadCells.forEach { it.visibility = if (pad) View.VISIBLE else View.GONE }
    }

    private fun px(dp: Float) = (dp * density + 0.5f).toInt()

    private fun fillTop() {
        val rows = root.findViewById<LinearLayout>(R.id.top_rows)
        rows.removeAllViews()
        val gap = context.resources.getDimensionPixelSize(R.dimen.power_row_gap)
        layout.top.forEachIndexed { index, ids ->
            val fit = rowFit(ids.size, ButtonLayout.DEFAULT.top[0].size, screenDp, margin, 68f)
            // Top aligned: a label that wraps at a large font size must not lift its button
            val row = row().apply { isBaselineAligned = false; gravity = Gravity.TOP }
            val named = ArrayList<Name>()
            ids.forEachIndexed { i, id ->
                if (fit == null) {
                    if (i > 0) row.addView(Space(context), LinearLayout.LayoutParams(gap, px(1f)))
                    // A mode's two words wrap under the button rather than pushing its neighbours apart
                    add(row, id, Size(68f, 5f, maxName = 68f + 16f)) { wrapped() }
                } else {
                    // The gap is part of the cell, which gives the name under the button that much more room
                    add(row, id, Size(fit.button, 5f, oneLine = true), named) {
                        LinearLayout.LayoutParams(px(fit.button + fit.gap), ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                }
            }
            fit?.let { fitNames(named, it.button + it.gap) }
            rows.addView(row, rowParams(ViewGroup.LayoutParams.WRAP_CONTENT, index, fit?.let { margin - it.side + it.gap / 2 }))
        }
    }

    private fun fillDial() {
        DIAL_PLACES.forEachIndexed { i, id ->
            val place = root.findViewById<FrameLayout>(id)
            place.removeAllViews()
            val width = if (place.layoutParams.width == ViewGroup.LayoutParams.WRAP_CONTENT)
                ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            add(place, layout.dial[i], Size(52f, 4f)) { FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
    }

    private fun fillBottom() {
        val rows = root.findViewById<LinearLayout>(R.id.normal_bottom_row)
        rows.removeAllViews()
        val usual = ButtonLayout.DEFAULT.bottom[0].size
        layout.bottom.forEachIndexed { index, ids ->
            val fit = rowFit(ids.size, usual, screenDp, margin, 56f)
            // A row with fewer keeps the usual spacing and stays together in the middle
            val row = row().apply { weightSum = max(ids.size, usual).toFloat(); gravity = Gravity.CENTER_HORIZONTAL }
            val named = ArrayList<Name>()
            ids.forEach { id ->
                add(row, id, Size(fit?.button ?: 56f, 5f, oneLine = fit != null), named) {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            }
            fit?.let { fitNames(named, (screenDp - 2 * it.side) / ids.size) }
            rows.addView(row, rowParams(ViewGroup.LayoutParams.MATCH_PARENT, index, fit?.let { margin - it.side }))
        }
    }

    /** A crowded row's names, fitted to the [cell] each has. */
    private fun fitNames(named: List<Name>, cell: Float) {
        val paint = android.graphics.Paint()
        val fitted = crowdedNames(named.map { it.full to it.short }, px(cell).toFloat()) { text, sp ->
            paint.textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp,
                context.resources.displayMetrics)
            paint.measureText(text)
        }
        named.forEachIndexed { i, name ->
            val view = name.cell.findViewById<TextView>(R.id.remote_label)
            view.text = fitted?.names?.get(i)?.ifEmpty { " " } ?: " "
            fitted?.let { view.textSize = it.sp }
        }
    }

    private fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    private fun wrapped() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** [overhang] is how far into the side margins a crowded row reaches. */
    private fun rowParams(width: Int, index: Int, overhang: Float?) =
        LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (index > 0) topMargin = px(10f)
            if (overhang != null && overhang > 0f) {
                marginStart = -px(overhang)
                marginEnd = -px(overhang)
                unclip()
            }
        }

    private fun unclip() {
        for (id in intArrayOf(R.id.top_rows, R.id.normal_bottom_row)) {
            var group = root.findViewById<ViewGroup>(id)
            while (group !== root) {
                group.clipChildren = false
                group.clipToPadding = false
                if (group.parent is android.widget.ScrollView) break
                group = group.parent as ViewGroup
            }
        }
    }

    private fun add(parent: ViewGroup, id: String, size: Size,
                    named: MutableList<Name>? = null, params: () -> ViewGroup.LayoutParams) {
        val action = if (id.isEmpty()) null else find(id)
        if (action == null) {
            // An empty slot holds its place
            cell(parent, Space(context), " ", size, params).visibility = View.INVISIBLE
            return
        }
        if (action.hold === ActionHold.Touchpad) {
            val (pad, padIcon) = surface(parent, R.drawable.ic_touchpad, action.description)
            claim(pad, VIEW_IDS.getValue(action.id))
            claim(padIcon, R.id.iv_touchpad_icon)
            slots += Slot(action, pad, padIcon)
            touchpadCells += cell(parent, pad, action.label, size, params).also {
                claim(it, R.id.touchpad_col)
                named?.add(Name(it, action.label, action.short))
            }
            val (dpad, dpadIcon) = surface(parent, R.drawable.ic_dpad, "D-pad")
            claim(dpad, R.id.btn_dpad)
            claim(dpadIcon, R.id.iv_dpad_icon)
            dpads += Slot(action, dpad, dpadIcon)
            dpadCells += cell(parent, dpad, "D-pad", size, params).also {
                claim(it, R.id.dpad_btn_col)
                it.visibility = View.GONE
                named?.add(Name(it, "D-pad", "D-pad"))
            }
            return
        }
        val button = button(parent, action, size.button)
        VIEW_IDS[action.id]?.let { claim(button, it) }
        slots += Slot(action, button)
        val cell = cell(parent, button, action.label.ifEmpty { " " }, size, params)
        // Only mode names are long enough to need it
        if (':' in action.label) size.maxName?.let { cell.findViewById<TextView>(R.id.remote_label).maxWidth = px(it) }
        named?.add(Name(cell, action.label, action.short))
    }

    private fun claim(view: View, id: Int) {
        if (claimed.add(id)) view.id = id
    }

    private fun cell(parent: ViewGroup, button: View, label: String, size: Size, params: () -> ViewGroup.LayoutParams): View {
        val cell = inflater.inflate(R.layout.remote_cell, parent, false) as LinearLayout
        val side = px(size.button)
        cell.addView(button, 0, LinearLayout.LayoutParams(side, side))
        cell.findViewById<TextView>(R.id.remote_label).apply {
            text = label
            (layoutParams as LinearLayout.LayoutParams).topMargin = px(size.labelGap)
            if (size.oneLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        parent.addView(cell, params())
        return cell
    }

    private fun surface(parent: ViewGroup, res: Int, description: String): Pair<View, ImageView> {
        val surface = inflater.inflate(R.layout.remote_btn_surface, parent, false)
        val icon = surface.findViewById<ImageView>(R.id.remote_icon)
        icon.id = View.NO_ID
        icon.setImageResource(res)
        icon.contentDescription = description
        return surface to icon
    }

    private fun button(parent: ViewGroup, action: RemoteAction, side: Float): View {
        fun image() = inflater.inflate(R.layout.remote_btn_icon, parent, false) as ImageButton
        fun word(text: String) = (inflater.inflate(R.layout.remote_btn_word, parent, false) as Button).also {
            it.text = text
            // A digit is the whole button's name, so it fills the disc; sized in dp to stay inside it
            if (action.group == ActionGroup.NUMBERS)
                it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, side * 0.44f)
        }
        val button: View = when (val icon = action.icon) {
            is ActionIcon.Image -> image().apply { setImageResource(icon.res) }
            ActionIcon.Blank -> image()
            is ActionIcon.Word -> word(icon.text)
            is ActionIcon.App -> appIcon(icon.appId)?.let { bitmap ->
                image().apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val inset = px(12f)
                    setPadding(inset, inset, inset, inset)
                }
            } ?: word(action.name.take(2))
        }
        button.contentDescription = action.description
        // A fill of its own has no theme tag, which would paint the theme's colour over it
        val color = (action.icon as? ActionIcon.App)?.let { appColor(it.appId) }
        if (action.fill != null) {
            button.setBackgroundResource(action.fill)
            button.tag = null
        } else if (color != null) {
            button.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            button.tag = null
        }
        return button
    }
}
