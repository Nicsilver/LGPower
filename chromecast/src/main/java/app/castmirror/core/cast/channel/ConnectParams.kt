package app.castmirror.core.cast.channel

import app.castmirror.core.util.Json
import app.castmirror.core.util.jsonObj

/**
 * The `senderInfo` sub-object of a `CONNECT` payload (field names/values from GMS's
 * `ConnectionControlChannel`). Google's sender writes **`sdkType`**, not openscreen's
 * `kMessageKeySdkType` constant value `"skdType"` — that constant is an openscreen typo that
 * never reached the wire.
 *
 * @property sdkType 1 in GMS (Android Cast SDK); openscreen-style senders use 2.
 * @property version sender version string (GMS puts its numeric version code here).
 * @property platform 1 in GMS (Android); `systemVersion`/`model` from the device (`null` omits).
 * @property connectionType 1 when the receiver is local/on-network, 2 otherwise.
 * @property browserVersion emitted (as `""`) only by openscreen-style senders.
 * @property alsoEmitSkdTypeAlias also emit openscreen's misspelled `skdType`; off by default,
 *   kept as an escape hatch for unusual receivers.
 */
data class SenderInfo(
    val sdkType: Int = 1,
    val version: String = "0",
    val platform: Int = 1,
    val systemVersion: String? = null,
    val model: String? = null,
    val connectionType: Int = 1,
    val browserVersion: String? = null,
    val alsoEmitSkdTypeAlias: Boolean = false,
) {
    /** Serializes in GMS's field order. */
    fun toJson(): Json.Obj = jsonObj {
        put("sdkType", sdkType)
        if (alsoEmitSkdTypeAlias) put("skdType", sdkType)
        put("version", version)
        put("platform", platform)
        systemVersion?.let { put("systemVersion", it) }
        model?.let { put("model", it) }
        browserVersion?.let { put("browserVersion", it) }
        put("connectionType", connectionType)
    }
}

/**
 * The `CONNECT` payload sent on `urn:x-cast:com.google.cast.tp.connection`. One TLS socket
 * multiplexes virtual connections keyed by `(source_id, destination_id)`, and **nothing** may be
 * sent to an endpoint before one is opened to it.
 *
 * @property userAgent free-text sender id. GMS sends
 *   `"Android CastSDK,<gmsVersionCode>,<Build.MODEL>,<Build.PRODUCT>,<Build.VERSION.RELEASE>"`.
 * @property originPackage `origin.package`; `null` sends an empty `origin` object (old Chrome's
 *   form, still accepted).
 * @property senderInfo / @property multiplexed / @property protocolVersion / @property connType
 *   optional keys; `null` omits. GMS sends protocolVersion 3 (clamped to [0,3]), never `connType`.
 */
data class ConnectParams(
    val userAgent: String,
    val originPackage: String? = null,
    val senderInfo: SenderInfo? = null,
    val multiplexed: Boolean? = null,
    val protocolVersion: Int? = null,
    val connType: Int? = null,
) {
    /** Serializes the `CONNECT` payload. */
    fun toJson(): Json.Obj = jsonObj {
        put("type", ReceiverMessageTypes.CONNECT)
        put("origin", if (originPackage == null) Json.Obj() else jsonObj { put("package", originPackage) })
        put("userAgent", userAgent)
        senderInfo?.let { put("senderInfo", it.toJson()) }
        multiplexed?.let { put("multiplexed", it) }
        protocolVersion?.let { put("protocolVersion", it) }
        connType?.let { put("connType", it) }
    }

    companion object {
        /** Version reported by openscreen-style senders. */
        const val OPENSCREEN_SENDER_VERSION = "19.0.0"

        /**
         * The CONNECT GMS's system mirroring sends. The core is Android-free, so device strings
         * are injected by the Android layer; defaults are honest placeholders.
         *
         * @param appPackage calling app's package for `origin.package`.
         * @param senderVersion value GMS fills with its version code.
         * @param localNetwork true when the receiver is on the local network (`connectionType` 1).
         */
        fun gms(
            appPackage: String = "app.castmirror",
            senderVersion: String = "1",
            deviceModel: String = "castmirror",
            deviceProduct: String = "castmirror",
            androidRelease: String = "15",
            localNetwork: Boolean = true,
        ): ConnectParams = ConnectParams(
            userAgent = "Android CastSDK,$senderVersion,$deviceModel,$deviceProduct,$androidRelease",
            originPackage = appPackage,
            senderInfo = SenderInfo(
                sdkType = 1,
                version = senderVersion,
                platform = 1,
                systemVersion = androidRelease,
                model = deviceModel,
                connectionType = if (localNetwork) 1 else 2,
            ),
            multiplexed = false,
            protocolVersion = 3,
        )

        /** The CONNECT an openscreen/Chrome-style sender sends. */
        fun openscreen(userAgent: String = "castmirror/1.0 (Linux; Android)"): ConnectParams =
            ConnectParams(
                userAgent = userAgent,
                originPackage = null,
                senderInfo = SenderInfo(
                    sdkType = 2,
                    version = OPENSCREEN_SENDER_VERSION,
                    platform = 2,
                    browserVersion = "",
                    connectionType = 1,
                ),
                connType = 0,
            )

        /** The smallest CONNECT known to work: `type`, `origin`, `userAgent` and nothing else. */
        fun minimal(userAgent: String = "castmirror"): ConnectParams = ConnectParams(userAgent)
    }
}
