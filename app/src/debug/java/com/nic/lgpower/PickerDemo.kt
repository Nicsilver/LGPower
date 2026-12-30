package com.nic.lgpower

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import java.lang.ref.WeakReference

/**
 * Opens the "Add a button" page on the remote without the editor, adding to the end of the top row.
 * adb shell am broadcast -n com.nic.lgpower/.TestReceiver -a com.nic.lgpower.TEST_PICKER [--es swap mute] [--ez warm true]
 */
object PickerDemo {
    private var made: Pair<WeakReference<AppCompatActivity>, ButtonPicker>? = null

    fun open(intent: Intent) {
        val activity = TestLog.screen() as? AppCompatActivity ?: return
        val prefs = activity.getSharedPreferences("webos", Context.MODE_PRIVATE)
        val picker = made?.takeIf { it.first.get() === activity }?.second
            ?: ButtonPicker(activity, WebOsClient(activity), prefs).also { made = WeakReference(activity) to it }
        if (intent.getBooleanExtra("warm", false)) return picker.prewarm()

        val tv = TvStore.activeId(prefs) ?: return
        var layout = ButtonStore.load(prefs, tv)
        var before = layout
        val swap = intent.getStringExtra("swap")
        val mode = if (swap != null) PickMode.Swap(swap) else PickMode.Add
        picker.open(PickRequest(
            mode,
            onRemote = { layout.ids },
            onPick = { id ->
                val name = picker.nameOf(id)
                val next = if (swap != null) {
                    val row = layout.top[0].indexOf(swap).takeIf { it >= 0 }
                    val pos = if (row != null) ButtonPos(Zone.TOP, 0, row)
                        else ButtonPos(Zone.DIAL, 0, layout.dial.indexOf(swap))
                    layout.replace(pos, id, name)
                } else layout.add(Zone.TOP, 0, layout.top[0].size, id, name)
                Log.i(TAG, "pick $id $name")
                if (next === layout) PickResult.RowFull else {
                    before = layout
                    layout = next
                    ButtonStore.save(prefs, tv, layout)
                    PickResult.Landed
                }
            },
            onClosing = { Log.i(TAG, "closing") },
            onClosed = { Log.i(TAG, "closed") },
            onUndo = {
                layout = before
                ButtonStore.save(prefs, tv, layout)
            }
        ))
    }

    private const val TAG = "PickerDemo"
}
