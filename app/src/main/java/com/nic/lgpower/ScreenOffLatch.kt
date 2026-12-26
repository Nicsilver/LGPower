package com.nic.lgpower

/** Whether the Screen Off button is lit: lit at the tap, put out again unless the TV took the call. */
internal class ScreenOffLatch(private val show: (Boolean) -> Unit) {
    var lit = false
        private set

    fun set(off: Boolean) {
        lit = off
        show(off)
    }

    /** False while already lit, when a tap has nothing to do. */
    fun tap(): Boolean {
        if (lit) return false
        set(true)
        return true
    }

    fun settled(result: WebOsClient.Result?) {
        if (result !is WebOsClient.Result.Success) set(false)
    }
}

internal const val NO_SCREEN_OFF_MESSAGE = "This TV can't turn off only its screen"

internal fun screenOffResult(result: WebOsClient.Result): WebOsClient.Result =
    if (result is WebOsClient.Result.Error && isMissingService(result.message)) WebOsClient.Result.Error(NO_SCREEN_OFF_MESSAGE)
    else result
