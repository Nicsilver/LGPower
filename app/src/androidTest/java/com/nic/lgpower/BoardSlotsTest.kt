package com.nic.lgpower

import android.content.res.Configuration
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

/** Holds [slots] to the remote Android lays out, at several sizes, densities and font sizes. */
@RunWith(AndroidJUnit4::class)
class BoardSlotsTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val default = ButtonLayout.DEFAULT
    private val crowded = ButtonLayout(
        listOf(listOf("power", "touchpad", "keyboard", "play_pause", "digit_2")),
        default.dial,
        listOf(listOf("screen_off", "picture", "numpad", "colors", "sound", "guide")))
    private val twoRows = ButtonLayout(
        listOf(listOf("power", "touchpad", "keyboard", "play_pause", "digit_2", "digit_4"),
            listOf("guide", "info", "live_tv", "subtitles", "app:youtube", "app:netflix")),
        default.dial,
        listOf(listOf("screen_off", "picture", "numpad", "colors", "sound"), listOf("channel_up", "channel_down")),
        mapOf("app:youtube" to "YouTube", "app:netflix" to "Netflix"))
    private val emptyPlaces = default.copy(dial = listOf("home", "", "input", "", "media", ""),
        keys = ButtonKeys.fresh(default.top, listOf("home", "", "input", "", "media", ""), default.bottom))
    private val longNames = ButtonLayout(
        listOf(listOf("power", "sound_mode:standard", "channel_list")),
        listOf("picture_mode:cinema", "brightness_down", "app:long", "keyboard", "screen_off", "sound_mode:music"),
        listOf(listOf("app:long", "sound_mode:sports", "subtitles", "digit_7")),
        mapOf("app:long" to "Amazon Prime Video", "picture_mode:cinema" to "Cinema"))
    private val digits = ButtonLayout(
        listOf(listOf("digit_1", "digit_2", "digit_3", "dash")),
        listOf("digit_7", "mute", "digit_8", "back", "digit_3", "menu"),
        listOf(listOf("digit_4", "digit_5", "digit_6", "digit_7", "digit_8", "digit_9")))
    private val emptied = ButtonLayout(listOf(listOf("power", "keyboard")), default.dial, listOf(emptyList()))

    private val layouts = mapOf("default" to default, "crowded" to crowded, "two rows" to twoRows,
        "empty places" to emptyPlaces, "long names" to longNames, "emptied row" to emptied, "digits" to digits)

    @Test fun slotsAreWhereTheRemotePutsItsButtons() {
        val failures = ArrayList<String>()
        var checked = 0
        for (density in listOf(2.625f, 3f, 2f))
            for (width in listOf(360, 390, 402, 412))
                for (height in listOf(560, 842))
                    for (font in listOf(1f, 1.3f, 2f))
                        for (shortcuts in listOf(0, 4)) {
                            instrumentation.runOnMainSync {
                                layouts.forEach { (name, layout) ->
                                    val where = "$name ${width}x$height d$density font$font s$shortcuts"
                                    checked += check(where, layout, width, height, density, font, shortcuts, failures)
                                }
                            }
                        }
        assertTrue("${failures.size} of $checked differ:\n${failures.take(25).joinToString("\n")}", failures.isEmpty())
    }

    private fun check(
        where: String, layout: ButtonLayout, width: Int, height: Int, density: Float, font: Float, shortcuts: Int,
        failures: MutableList<String>
    ): Int {
        val base = instrumentation.targetContext
        val config = Configuration(base.resources.configuration).also {
            it.screenWidthDp = width
            it.smallestScreenWidthDp = width
            it.screenHeightDp = height
            it.densityDpi = (density * 160).roundToInt()
            it.fontScale = font
        }
        // A dialog's context inflates the AppCompat widgets, as the activity does
        val context = AppCompatDialog(base.createConfigurationContext(config), R.style.Theme_LGRemote).context
        val widthPx = (width * density + 0.5f).toInt()
        val heightPx = (height * density + 0.5f).toInt()
        val root = View.inflate(context, R.layout.activity_main, null)
        val theme = ThemeManager.getActiveTheme(context)
        val prefs = context.getSharedPreferences("slots-test", 0)
        val find = actionFinder(prefs, WebOsClient(context), null, layout)
        val buttons = RemoteButtons(root, layout, find, { null }, { null }, screenDp = width.toFloat(), screenPx = widthPx)
        styleRemoteViews(root, theme, buttons)
        styleRemoteTitle(root.findViewById(R.id.tv_main_title), theme)
        fillShortcutRows(root.findViewById(R.id.shortcuts_row),
            (1..shortcuts).map { WebOsClient.TvApp("app$it", "App $it") }, theme, { null }, null)
        root.findViewById<TextView>(R.id.volume_label).text = "18"
        fun layOut() {
            root.measure(MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY))
            root.layout(0, 0, widthPx, heightPx)
        }
        layOut()
        layOut()

        val board = slots(layout, boardSpec(root), { id -> find(id).underName() }, TextNameMeasure(context))
        val content = root.findViewById<ViewGroup>(R.id.main_scroll).getChildAt(0)
        fun place(view: View): Pair<Int, Int> {
            var x = 0
            var y = 0
            var at = view
            while (at !== content) {
                x += at.left
                y += at.top
                at = at.parent as View
            }
            return x to y
        }
        // Half a dp
        val slack = density / 2
        var checked = 0
        fun near(what: String, real: Float, worked: Float) {
            checked++
            if (abs(real - worked) > slack) failures += "$where: $what real $real, slots $worked"
        }
        buttons.slots.filter { it.action != null }.forEach { slot ->
            val spot = board.spot(slot.pos)!!
            val button = slot.button!!
            val (x, y) = place(button)
            val what = "${slot.action!!.id} at ${slot.pos.zone} ${slot.pos.row}/${slot.pos.index}"
            near("$what x", x + button.width / 2f, spot.cx)
            near("$what y", y + button.height / 2f, spot.cy)
            near("$what size", button.width.toFloat(), spot.disc)
            val label = slot.cell.findViewById<TextView>(R.id.remote_label)
            if (label.visibility == View.VISIBLE) {
                near("$what name left", place(label).first.toFloat(), spot.nameLeft)
                near("$what name top", place(label).second.toFloat(), spot.nameTop)
                near("$what name width", label.width.toFloat(), spot.nameWidth.toFloat())
                near("$what name height", label.height.toFloat(), spot.nameHeight)
                if (spot.name.text != label.text.toString()) failures += "$where: $what name '${label.text}', slots '${spot.name.text}'"
                if (label.layout.getEllipsisCount(0) > 0) failures += "$where: $what name '${label.text}' is cut off"
            } else if (spot.name.text.isNotEmpty() && label.visibility == View.INVISIBLE)
                failures += "$where: $what has no name, slots '${spot.name.text}'"
        }
        near("content height", content.height.toFloat(), board.contentHeight.toFloat())
        return checked
    }
}
