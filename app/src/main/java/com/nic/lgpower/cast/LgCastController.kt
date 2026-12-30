package com.nic.lgpower.cast

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val READY_MESSAGE = "Ready to mirror this phone with LG Cast."

/**
 * Process-wide status for the LG Cast (webOS native Screen Share) session, driven by
 * [LgCastService]. There is no PIN dialog: webOS shows the pairing prompt on the TV, and
 * [Status.message] reports when it is waiting for it.
 */
object LgCastController {

    data class Status(
        val active: Boolean = false,
        val failed: Boolean = false,
        val message: String = READY_MESSAGE,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /**
     * Starts LG Cast to [tvIp] with CastActivity's MediaProjection consent; progress and failures
     * arrive through [status]. An unpaired TV shows its prompt, then its key is remembered.
     */
    fun start(
        context: Context,
        tvIp: String,
        tvName: String,
        resultCode: Int,
        resultData: Intent,
    ) {
        LgCastService.start(context, tvIp, tvName, resultCode, resultData)
    }

    /** Stops an active session or cancels one that is still connecting or waiting for pairing. */
    fun stop(context: Context) {
        LgCastService.stop(context)
    }

    /** Clears the published state back to idle when the user switches methods while idle. */
    fun reset() {
        _status.value = Status()
    }

    internal fun publish(status: Status) {
        _status.value = status
    }
}
