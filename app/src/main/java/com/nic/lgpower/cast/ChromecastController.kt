package com.nic.lgpower.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide status for the Chromecast mirroring session.
 *
 * The service publishes here; [CastActivity] and the notification read it. Separate from
 * [CastController] because Chromecast has no pairing handshake.
 */
object ChromecastController {

    /** One snapshot of the session's state. */
    data class Status(
        val active: Boolean = false,
        val message: String = "Ready to mirror this phone with Chromecast.",
        val failed: Boolean = false,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    fun publish(status: Status) {
        _status.value = status
    }

    fun reset() {
        _status.value = Status()
    }
}
