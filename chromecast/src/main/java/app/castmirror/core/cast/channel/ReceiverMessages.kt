package app.castmirror.core.cast.channel

import app.castmirror.core.util.Json

/**
 * One entry of `RECEIVER_STATUS.status.applications[]`.
 *
 * @property transportId endpoint id for app-level messages; becomes `destination_id` for
 *   OFFER/ANSWER.
 * @property sessionId id passed back to the platform receiver in `STOP`.
 * @property isIdleScreen true for the Backdrop/idle application — never your session.
 */
data class ReceiverApplication(
    val appId: String,
    val transportId: String?,
    val sessionId: String?,
    val displayName: String? = null,
    val statusText: String? = null,
    val namespaces: List<String> = emptyList(),
    val isIdleScreen: Boolean = false,
) {
    companion object {
        /** Parses one application object; returns `null` if `appId` is missing. */
        fun parse(o: Json.Obj): ReceiverApplication? {
            val appId = o["appId"]?.asStringOrNull() ?: return null
            val namespaces = o["namespaces"]?.asArrOrNull()?.items
                ?.mapNotNull { it.asObjOrNull()?.get("name")?.asStringOrNull() }
                ?: emptyList()
            return ReceiverApplication(
                appId = appId,
                transportId = o["transportId"]?.asStringOrNull(),
                sessionId = o["sessionId"]?.asStringOrNull(),
                displayName = o["displayName"]?.asStringOrNull(),
                statusText = o["statusText"]?.asStringOrNull(),
                namespaces = namespaces,
                isIdleScreen = o["isIdleScreen"]?.asBoolOrNull() ?: false,
            )
        }
    }
}

/** Receiver volume state from `RECEIVER_STATUS.status.volume`. */
data class ReceiverVolume(
    /** `"attenuation"`, `"fixed"`, or absent. */
    val controlType: String? = null,
    val level: Double? = null,
    val muted: Boolean? = null,
    val stepInterval: Double? = null,
) {
    companion object {
        /** Parses a volume object. */
        fun parse(o: Json.Obj): ReceiverVolume = ReceiverVolume(
            controlType = o["controlType"]?.asStringOrNull(),
            level = o["level"]?.asDoubleOrNull(),
            muted = o["muted"]?.asBoolOrNull(),
            stepInterval = o["stepInterval"]?.asDoubleOrNull(),
        )
    }
}

/**
 * A parsed `RECEIVER_STATUS`. Arrives both as a reply and unsolicited with `requestId: 0` when
 * receiver state changes; an unsolicited status without your `sessionId` means external teardown.
 */
data class ReceiverStatus(
    /** Echoed request id, or 0 for an unsolicited broadcast. */
    val requestId: Int,
    val applications: List<ReceiverApplication>,
    val volume: ReceiverVolume? = null,
) {
    /**
     * Finds the application matching [appId], ignoring case as libcast's `EqualsIgnoreCase` does,
     * and skipping the idle screen.
     */
    fun applicationFor(appId: String): ReceiverApplication? =
        applications.firstOrNull { !it.isIdleScreen && it.appId.equals(appId, ignoreCase = true) }

    companion object {
        /** Parses a `RECEIVER_STATUS` payload object. */
        fun parse(payload: Json.Obj): ReceiverStatus {
            val status = payload["status"]?.asObjOrNull()
            val apps = status?.get("applications")?.asArrOrNull()?.items
                ?.mapNotNull { it.asObjOrNull()?.let(ReceiverApplication::parse) }
                ?: emptyList()
            return ReceiverStatus(
                requestId = payload["requestId"]?.asIntOrNull() ?: 0,
                applications = apps,
                volume = status?.get("volume")?.asObjOrNull()?.let(ReceiverVolume::parse),
            )
        }
    }
}

/** Message type / response type strings on the `receiver` and `tp.*` namespaces. */
object ReceiverMessageTypes {
    const val CONNECT = "CONNECT"

    const val CLOSE = "CLOSE"

    /** Optional receiver acknowledgement of CONNECT; do not wait for it. */
    const val CONNECTED = "CONNECTED"

    const val PING = "PING"

    const val PONG = "PONG"

    const val GET_STATUS = "GET_STATUS"

    const val LAUNCH = "LAUNCH"

    const val STOP = "STOP"

    const val SET_VOLUME = "SET_VOLUME"

    const val GET_APP_AVAILABILITY = "GET_APP_AVAILABILITY"

    const val RECEIVER_STATUS = "RECEIVER_STATUS"

    const val LAUNCH_STATUS = "LAUNCH_STATUS"

    const val LAUNCH_ERROR = "LAUNCH_ERROR"

    const val INVALID_REQUEST = "INVALID_REQUEST"

    /** `availability` map value: the app can be launched. */
    const val APP_AVAILABLE = "APP_AVAILABLE"

    /** `availability` map value: the app is not supported here. */
    const val APP_UNAVAILABLE = "APP_UNAVAILABLE"

    /** `LAUNCH_ERROR.reason` meaning the app id is unknown to this device — trigger a fallback. */
    const val REASON_NOT_FOUND = "NOT_FOUND"
}

/** Thrown when the receiver replies with `LAUNCH_ERROR` or `INVALID_REQUEST`. */
class CastProtocolException(
    message: String,
    /** The `reason` string from the receiver, when present. */
    val reason: String? = null,
) : RuntimeException(message)
