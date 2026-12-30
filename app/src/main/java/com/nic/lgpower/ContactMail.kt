package com.nic.lgpower

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.os.Build

object ContactMail {
    const val ISSUES_URL = "https://github.com/tirth0jain/LGPower/issues/new"

    fun subject(context: Context): String =
        "${context.getString(R.string.app_name)} feedback (${BuildConfig.VERSION_NAME})"

    fun body(): String = buildString {
        append("\n\n\n")
        append("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
        append("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        append("Phone: ${Build.MANUFACTURER} ${Build.MODEL}\n")
    }

    fun uri(context: Context): Uri =
        Uri.parse("$ISSUES_URL?title=${Uri.encode(subject(context))}&body=${Uri.encode(body())}")

    fun open(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, uri(context))
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GitHub Issues", ISSUES_URL))
            Toast.makeText(context, "No browser found. Link copied: $ISSUES_URL", Toast.LENGTH_LONG).show()
        }
    }
}
