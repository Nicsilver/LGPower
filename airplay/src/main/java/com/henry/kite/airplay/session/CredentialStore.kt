package com.henry.kite.airplay.session

import com.henry.kite.airplay.pairing.PairingCredentials
import com.henry.kite.airplay.pairing.PairingException

/**
 * Persistence for pair-setup results, keyed by [com.henry.kite.airplay.discovery.AirPlayReceiver.stableId].
 *
 * Implementations hold an Ed25519 private seed, so app-private storage is the minimum.
 */
interface CredentialStore {
    suspend fun load(receiverId: String): PairingCredentials?

    /**
     * @param receiverName display name as seen at pairing time; persisted for the
     *   Saved receivers screen. Null leaves any stored name untouched.
     */
    suspend fun save(receiverId: String, credentials: PairingCredentials, receiverName: String? = null)

    suspend fun forget(receiverId: String)

    suspend fun pairedReceiverIds(): Set<String>

    /** The display name captured at pairing time; null for older entries. */
    suspend fun receiverName(receiverId: String): String? = null

    /** Erases everything stored for this receiver: credentials, name, and password. */
    suspend fun forgetReceiver(receiverId: String) {
        forget(receiverId)
        forgetPassword(receiverId)
    }

    /** The AirPlay password saved for this receiver, if the user chose to keep it. */
    suspend fun loadPassword(receiverId: String): String? = null

    suspend fun savePassword(receiverId: String, password: String) = Unit

    suspend fun forgetPassword(receiverId: String) = Unit
}

/** doubletake LookupReceiver compares the selected identity with the live receiver. */
internal fun requireMatchingReceiverId(expected: String?, reported: String?) {
    if (expected.isNullOrBlank() || reported.isNullOrBlank()) return
    val selected = expected.replace(":", "")
    val connected = reported.replace(":", "")
    if (!selected.equals(connected, ignoreCase = true)) throw PairingException("AirPlay receiver identity changed")
}
