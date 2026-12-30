package com.nic.lgpower.cast

import android.content.Context
import android.util.Base64
import com.henry.kite.airplay.pairing.PairingCredentials
import com.henry.kite.airplay.pairing.PairingException
import com.henry.kite.airplay.pairing.PairingProtocol
import com.henry.kite.airplay.session.CredentialStore
import org.json.JSONObject

/**
 * Persists the AirPlay pairing for each TV in app-private SharedPreferences.
 *
 * The stored Ed25519 seed is what lets the TV remember this phone after the
 * first 4-digit pairing code, so it stays in the app's private storage. It is
 * not hardware-backed: signing pair-verify needs the raw seed on every Android
 * version LGPower supports.
 */
class SharedPrefsCredentialStore(context: Context) : CredentialStore {

    private val prefs = context.applicationContext
        .getSharedPreferences("cast_pairings", Context.MODE_PRIVATE)

    override suspend fun load(receiverId: String): PairingCredentials? {
        val raw = prefs.getString(KEY_PREFIX + receiverId, null) ?: return null
        return runCatching { decode(raw) }.getOrElse { error ->
            throw PairingException("Saved AirPlay pairing cannot be read", repairRequired = true)
                .also { it.initCause(error) }
        }
    }

    override suspend fun save(receiverId: String, credentials: PairingCredentials, receiverName: String?) {
        val editor = prefs.edit().putString(KEY_PREFIX + receiverId, encode(credentials))
        if (receiverName != null) editor.putString(NAME_KEY_PREFIX + receiverId, receiverName)
        editor.apply()
    }

    override suspend fun forget(receiverId: String) {
        prefs.edit().remove(KEY_PREFIX + receiverId).apply()
    }

    override suspend fun pairedReceiverIds(): Set<String> =
        prefs.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .toSet()

    override suspend fun receiverName(receiverId: String): String? =
        prefs.getString(NAME_KEY_PREFIX + receiverId, null)

    override suspend fun forgetReceiver(receiverId: String) {
        prefs.edit()
            .remove(KEY_PREFIX + receiverId)
            .remove(NAME_KEY_PREFIX + receiverId)
            .remove(PASSWORD_KEY_PREFIX + receiverId)
            .apply()
    }

    override suspend fun loadPassword(receiverId: String): String? =
        prefs.getString(PASSWORD_KEY_PREFIX + receiverId, null)

    override suspend fun savePassword(receiverId: String, password: String) {
        prefs.edit().putString(PASSWORD_KEY_PREFIX + receiverId, password).apply()
    }

    override suspend fun forgetPassword(receiverId: String) {
        prefs.edit().remove(PASSWORD_KEY_PREFIX + receiverId).apply()
    }

    private fun encode(credentials: PairingCredentials): String = JSONObject().apply {
        put(FIELD_CLIENT_ID, credentials.clientId)
        put(FIELD_CLIENT_SEED, credentials.clientSeed.toBase64())
        put(FIELD_RECEIVER_KEY, credentials.receiverPublicKey.toBase64())
        put(FIELD_RECEIVER_ID, credentials.receiverId)
        put(FIELD_PROTOCOL, credentials.protocol.name)
    }.toString()

    private fun decode(raw: String): PairingCredentials {
        val json = JSONObject(raw)
        val protocolName = json.optString(FIELD_PROTOCOL)
        val protocol = if (protocolName.isEmpty()) PairingProtocol.HAP_LEGACY else PairingProtocol.valueOf(protocolName)
        val credentials = PairingCredentials(
            clientId = json.getString(FIELD_CLIENT_ID),
            clientSeed = json.getString(FIELD_CLIENT_SEED).fromBase64(),
            receiverPublicKey = json.getString(FIELD_RECEIVER_KEY).fromBase64(),
            receiverId = json.getString(FIELD_RECEIVER_ID),
            protocol = protocol,
        )
        require(credentials.clientSeed.size == 32)
        require(credentials.receiverPublicKey.size in setOf(0, 32))
        when (protocol) {
            PairingProtocol.RAW -> require(credentials.receiverPublicKey.size == 32)
            PairingProtocol.HAP_SCREEN_CAPTURE -> require(
                credentials.receiverPublicKey.size == 32 && credentials.receiverId.isNotBlank(),
            )
            else -> require(credentials.receiverPublicKey.isEmpty() == credentials.receiverId.isEmpty())
        }
        return credentials
    }

    private fun ByteArray.toBase64(): String = Base64.encodeToString(this, Base64.NO_WRAP)

    private fun String.fromBase64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)

    private companion object {
        const val KEY_PREFIX = "pairing/"
        const val NAME_KEY_PREFIX = "name/"
        const val PASSWORD_KEY_PREFIX = "password/"
        const val FIELD_CLIENT_ID = "clientId"
        const val FIELD_CLIENT_SEED = "clientSeed"
        const val FIELD_RECEIVER_KEY = "receiverPublicKey"
        const val FIELD_RECEIVER_ID = "receiverId"
        const val FIELD_PROTOCOL = "protocol"
    }
}
