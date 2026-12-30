package com.nic.lgpower

import android.content.SharedPreferences

/** The full remote's buttons as saved on the phone. */
object ButtonStore {

    private const val EDITING = "edit_buttons"

    fun editingOn(prefs: SharedPreferences) = prefs.getBoolean(EDITING, false)

    fun setEditingOn(prefs: SharedPreferences, on: Boolean) = prefs.edit().putBoolean(EDITING, on).apply()
}
