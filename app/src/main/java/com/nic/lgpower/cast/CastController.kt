package com.nic.lgpower.cast

import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.session.SessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared state between [CastService] and [com.nic.lgpower.CastActivity].
 *
 * The mirroring session outlives the activity that started it, so the session
 * state and the pending AirPlay pairing prompt live here instead of in a
 * ViewModel. One process can only run one cast at a time.
 */
object CastController {

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** Set by the activity while it is visible; the service calls it when a code is needed. */
    var onPinRequired: ((AirPlayReceiver) -> Unit)? = null
    var onPasswordRequired: ((AirPlayReceiver) -> Unit)? = null

    private var pendingPin: CompletableDeferred<String?>? = null
    private var pendingPassword: CompletableDeferred<String?>? = null

    internal fun publish(state: SessionState) {
        _state.value = state
    }

    /** Suspends until the user supplies the code shown on the TV, or cancels with null. */
    internal suspend fun requestPin(receiver: AirPlayReceiver): String? {
        val deferred = CompletableDeferred<String?>()
        pendingPin = deferred
        onPinRequired?.invoke(receiver)
        return try {
            deferred.await()
        } finally {
            if (pendingPin === deferred) pendingPin = null
        }
    }

    fun providePin(pin: String?) {
        pendingPin?.complete(pin)
    }

    /** Suspends until the user supplies the receiver's AirPlay password, or cancels with null. */
    internal suspend fun requestPassword(receiver: AirPlayReceiver): String? {
        val deferred = CompletableDeferred<String?>()
        pendingPassword = deferred
        onPasswordRequired?.invoke(receiver)
        return try {
            deferred.await()
        } finally {
            if (pendingPassword === deferred) pendingPassword = null
        }
    }

    fun providePassword(password: String?) {
        pendingPassword?.complete(password)
    }

    fun reset() {
        _state.value = SessionState.Idle
    }
}
