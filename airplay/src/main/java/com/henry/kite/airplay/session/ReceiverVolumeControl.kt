package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asBool
import com.henry.kite.airplay.plist.asDouble
import com.henry.kite.airplay.plist.asString
import com.henry.kite.airplay.rtsp.RtspClient
import com.henry.kite.airplay.rtsp.RtspRequest
import com.henry.kite.airplay.rtsp.RtspResponse
import kotlin.math.truncate

class ReceiverVolumeControl internal constructor(
    private val uri: String,
    private val send: suspend (RtspRequest) -> RtspResponse,
) {
    internal constructor(client: RtspClient, uri: String, session: String? = null) : this(uri, { request ->
        val headers = session?.let { request.headers + ("Session" to it) } ?: request.headers
        client.sendWithReadTimeout(request.copy(headers = headers), READ_TIMEOUT_MS)
    })
    /** Receiver volume in dB, or null while unknown (no GET_PARAMETER answer yet). */
    @Volatile
    var levelDb: Double? = null
        private set

    /** Diagnostic sink; the live tests point this at their log file. */
    var trace: (String) -> Unit = { Log.i(TAG, it) }

    suspend fun setLevel(db: Double): Boolean {
        require(db.isFinite() && (db in -30.0..0.0 || db == MUTED_VOLUME_DB))
        val reply = send(ModernSetupRequests.modernVolume(uri, db))
        if (reply.isSuccess) levelDb = db
        trace("SET_PARAMETER volume=${"%.3f".format(java.util.Locale.US, db)} -> ${reply.statusCode} level=${levelDb}")
        return reply.isSuccess
    }

    /**
     * Re-reads the receiver's current volume with GET_PARAMETER. Used by the
     * live tests to observe TV-originated changes, and available for a bridge
     * that wants to poll a receiver which does not push volume events.
     */
    suspend fun refreshLevel(): Double? {
        val parsed = getLevel() ?: return null
        levelDb = parsed
        return parsed
    }

    /** Applies a level the receiver reported out-of-band (event channel). */
    internal fun observeLevel(db: Double) {
        if (db.isFinite()) levelDb = db
    }

    internal suspend fun initialize(receiver: AirPlayReceiver, info: PlistValue.Dict?) {
        val initial = info?.get("initialVolume").asDouble()
            ?: if (receiver.features.supportsVolumeControl || sourceVersionAtLeast(receiver.sourceVersion, 120, 2, 0)) {
                getLevel()
            } else {
                null
            }
        trace(
            "initialize: uri=$uri initial=${initial ?: "<none>"} " +
                "volumeControlType=${info?.get("volumeControlType")} " +
                "supportVolume=${receiver.features.supportsVolumeControl}",
        )
        val target = initialReceiverLevel(receiver, info, initial)
        if (target.send) {
            checkNotNull(target.db) { "initial volume send requested without a value" }
            setLevel(target.db)
        } else {
            levelDb = target.db
        }
        trace("initialize: target db=${target.db} send=${target.send} -> levelDb=$levelDb")
    }

    private suspend fun getLevel(): Double? {
        val request = RtspRequest(
            "GET_PARAMETER",
            uri,
            headers = mapOf("Content-Type" to "text/parameters"),
            body = "volume\r\n".encodeToByteArray(),
        )
        val response = send(request)
        val parsed = if (response.isSuccess) parseReceiverVolume(response.body.decodeToString()) else null
        trace("GET_PARAMETER volume -> ${response.statusCode} body=${response.body.decodeToString().trim()} parsed=$parsed")
        return parsed
    }

    private companion object {
        const val READ_TIMEOUT_MS = 3_000
        const val TAG = "ReceiverVolume"
    }
}

internal class ReceiverInitialLevel(val db: Double?, val send: Boolean)

/** doubletake applyInitialVolumeHeuristics: preserve valid levels and explicit mute. */
internal fun initialReceiverLevel(
    receiver: AirPlayReceiver,
    info: PlistValue.Dict?,
    initial: Double?,
): ReceiverInitialLevel {
    val family = receiverVolumeFamily(receiver, info)
    val muted = info?.get("isMuted").asBool() == true || initial == MUTED_VOLUME_DB
    if (muted) return ReceiverInitialLevel(MUTED_VOLUME_DB, true)

    val known = initial != null && initial.isFinite() && initial <= 0.0
    if (!known || initial == null) {
        // Third-party TVs preserve their own level: never invent a default when
        // the GET_PARAMETER probe failed, or connecting would move TV volume.
        return if (family == VolumeFamily.PRESERVE) {
            ReceiverInitialLevel(null, false)
        } else {
            ReceiverInitialLevel(DEFAULT_VOLUME_DB, true)
        }
    }
    return when {
        family == VolumeFamily.PRESERVE -> ReceiverInitialLevel(initial.coerceIn(-30.0, 0.0), false)
        truncate(initial) <= -30.0 -> ReceiverInitialLevel(-27.0, true)
        family == VolumeFamily.GENERIC && truncate(initial) >= 0.0 -> ReceiverInitialLevel(DEFAULT_VOLUME_DB, true)
        else -> ReceiverInitialLevel(initial.coerceIn(-30.0, 0.0), family == VolumeFamily.GENERIC)
    }
}

private enum class VolumeFamily { PRESERVE, APPLE_PLAYER, GENERIC }

private fun receiverVolumeFamily(receiver: AirPlayReceiver, info: PlistValue.Dict?): VolumeFamily {
    val model = (info?.get("model").asString() ?: receiver.model).orEmpty().trim().lowercase()
    val apple = info?.get("manufacturer").asString().orEmpty().trim().startsWith("Apple", ignoreCase = true)
    return when {
        model.startsWith("appletv") || model.startsWith("airport") -> VolumeFamily.APPLE_PLAYER
        model.startsWith("audioaccessory") || apple || receiver.features.isThirdPartyTv -> VolumeFamily.PRESERVE
        else -> VolumeFamily.GENERIC
    }
}

internal fun parseReceiverVolume(text: String): Double? = text.lineSequence().mapNotNull { line ->
    val name = line.substringBefore(':').trim()
    if (name.equals("volume", ignoreCase = true)) {
        line.substringAfter(':', "").trim().toDoubleOrNull()?.takeIf(Double::isFinite)
    } else {
        null
    }
}.firstOrNull()

private const val DEFAULT_VOLUME_DB = -20.0
private const val MUTED_VOLUME_DB = -144.0
