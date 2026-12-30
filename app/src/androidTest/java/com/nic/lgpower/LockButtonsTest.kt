package com.nic.lgpower

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Lock buttons on the real screens. Wipes the app's settings. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LockButtonsTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.getSharedPreferences("webos", Context.MODE_PRIVATE)
    private lateinit var tv: TvStore.Tv

    private val buttons = listOf(R.id.btn_power, R.id.btn_touchpad, R.id.btn_keyboard, R.id.btn_play_pause,
        R.id.btn_home, R.id.btn_mute, R.id.btn_input, R.id.btn_back, R.id.btn_media, R.id.btn_settings,
        R.id.btn_screen_off, R.id.btn_picture, R.id.btn_numpad, R.id.btn_colors, R.id.btn_sound)

    @Before fun oneTv() {
        prefs.edit().clear().putString("tv_ip", "127.0.0.1").putString("client_key", "k")
            .putInt("last_seen_version", BuildConfig.VERSION_CODE).commit()
        tv = TvStore.addFromLive(prefs, "Living room")
    }

    @After fun wipe() {
        prefs.edit().clear().commit()
    }

    private fun set(editing: Boolean, locked: Boolean) {
        ButtonStore.setEditingOn(prefs, editing)
        ButtonStore.setLocked(prefs, locked)
    }

    private fun <A : Activity, T> ActivityScenario<A>.read(block: (A) -> T): T {
        instrumentation.waitForIdleSync()
        var result: T? = null
        onActivity { result = block(it) }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** All that decides what a hold on each button does, and what a screen reader offers. */
    private fun holds(activity: Activity) = buttons.map { id ->
        val button = activity.findViewById<View>(id)
        val actions = button.createAccessibilityNodeInfo().actionList.mapNotNull { it.label?.toString() }
        Triple(button.isLongClickable, button.hasOnLongClickListeners(), actions)
    }

    private fun remoteHolds() = ActivityScenario.launch(MainActivity::class.java).use { it.read(::holds) }

    /** In any window, sheets and dialogs included. */
    private fun onScreen(text: String): Boolean {
        var found = false
        instrumentation.runOnMainSync { found = WindowInspector.getGlobalWindowViews().any { hasText(it, text) } }
        return found
    }

    private fun hasText(view: View, text: String): Boolean = (view as? TextView)?.text?.toString() == text ||
        (view as? ViewGroup)?.let { g -> (0 until g.childCount).any { hasText(g.getChildAt(it), text) } } == true

    private fun find(view: View, description: String): View? =
        if (view.contentDescription == description) view
        else (view as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it), description) } }

    @Test fun lockedHoldsAreThoseOfTheSwitchOff() {
        set(editing = false, locked = false)
        val off = remoteHolds()
        set(editing = true, locked = true)
        assertEquals(off, remoteHolds())
        set(editing = true, locked = false)
        val open = remoteHolds()
        val mute = buttons.indexOf(R.id.btn_mute)
        assertEquals(listOf("Edit remote"), open[mute].third)
        assertFalse(off[mute].first)
        // Power, Back and Menu keep their own holds either way
        listOf(R.id.btn_power, R.id.btn_back, R.id.btn_settings).map(buttons::indexOf)
            .forEach { assertEquals(off[it], open[it]) }
    }

    @Test fun aHoldOpensTheEditorOnlyUnlockedAndTheLockAppliesOnTheWayBack() {
        set(editing = true, locked = false)
        ActivityScenario.launch(MainActivity::class.java).use { remote ->
            // Locked while Settings covers the remote
            remote.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            ButtonStore.setLocked(prefs, true)
            remote.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            assertFalse(remote.read { it.findViewById<View>(R.id.btn_mute).performLongClick() })
            assertFalse(onScreen("Done"))

            remote.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            ButtonStore.setLocked(prefs, false)
            remote.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            assertTrue(remote.read { it.findViewById<View>(R.id.btn_mute).performLongClick() })
            Thread.sleep(1500)
            assertTrue(onScreen("Done"))
        }
    }

    @Test fun theTvSheetLosesEditRemoteWhileLocked() {
        for (locked in listOf(false, true)) {
            set(editing = true, locked = locked)
            ActivityScenario.launch(MainActivity::class.java).use { remote ->
                remote.read { it.findViewById<View>(R.id.tv_main_title).performClick() }
                Thread.sleep(1500)
                assertTrue(onScreen("Add another TV…"))
                assertEquals(!locked, onScreen("Edit remote"))
            }
        }
    }

    @Test fun theLayoutPencilGoesAndTheSettingsRowStays() {
        for (locked in listOf(false, true)) {
            set(editing = true, locked = locked)
            val layouts = Intent(context, LayoutActivity::class.java).putExtra(LayoutActivity.EXTRA_TV_ID, tv.id)
            ActivityScenario.launch<LayoutActivity>(layouts).use { page ->
                val pencil = page.read { find(it.findViewById(android.R.id.content), "Edit remote") }
                if (locked) assertEquals(null, pencil) else assertNotNull(pencil)
            }
            ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
                assertEquals(View.VISIBLE, settings.read { it.findViewById<View>(R.id.row_edit_remote).visibility })
                assertEquals(View.VISIBLE, settings.read { it.findViewById<View>(R.id.row_lock_buttons).visibility })
                assertEquals(locked, settings.read { it.findViewById<Switch>(R.id.switch_lock_buttons).isChecked })
            }
        }
    }

    @Test fun theRowShowsOnlyWithEditButtonsAndTheChoiceStays() {
        set(editing = true, locked = false)
        ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
            settings.read { it.findViewById<View>(R.id.row_lock_buttons).performClick() }
            assertTrue(ButtonStore.locked(prefs))
        }
        ButtonStore.setEditingOn(prefs, false)
        ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
            assertEquals(View.GONE, settings.read { it.findViewById<View>(R.id.row_lock_buttons).visibility })
        }
        ButtonStore.setEditingOn(prefs, true)
        ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
            assertTrue(settings.read { it.findViewById<Switch>(R.id.switch_lock_buttons).isChecked })
        }
    }
}
