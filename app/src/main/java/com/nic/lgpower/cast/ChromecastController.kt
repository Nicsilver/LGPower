package com.nic.lgpower.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide status for the Chromecast mirroring session.
 *
 * The service owns the session and publishes here; [CastActivity] and the notification
 * read the same state. Kept separate from [CastController] because Chromecast has no PIN or
 * password handshake and a different set of failure states.
 */
object ChromecastController {

    /** One snapshot of the Chromecast session's state. */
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
