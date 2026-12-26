package com.nic.lgpower

internal const val NO_SETTINGS_MESSAGE = "This TV can't change picture or sound settings from an app"

internal fun settingsResult(result: WebOsClient.Result): WebOsClient.Result =
    if (result is WebOsClient.Result.Error && isMissingService(result.message)) WebOsClient.Result.Error(NO_SETTINGS_MESSAGE)
    else result

/**
 * Says once per drag that the TV takes no brightness: a drag sends dozens of levels. Any other
 * failure stays silent, since the next level usually gets through.
 */
internal class SettingsNotice(private val show: (String) -> Unit) {
    private var told = false

    /** A new drag or tap. */
    fun begin() { told = false }

    fun result(result: WebOsClient.Result) {
        if (told || (result as? WebOsClient.Result.Error)?.message != NO_SETTINGS_MESSAGE) return
        told = true
        show(NO_SETTINGS_MESSAGE)
    }
}
