package app.castmirror.core.cast.streaming.messages

import app.castmirror.core.util.Json
import app.castmirror.core.util.jsonObj

/**
 * The body of a `CAPABILITIES_RESPONSE` (only relevant to media remoting, but occasionally
 * informative).
 *
 * **Never choose a mirroring codec from [mediaCaps]**: legacy receivers may report `vp9`/`hevc`
 * they cannot remote; `video` is deprecated. Offer several codecs and let the receiver pick.
 *
 * @property remoting remoting version (absent = 1; libcast supports up to 2).
 * @property mediaCaps tokens such as `audio`, `aac`, `opus`, `video`, `4k`, `h264`, `vp8`,
 *   `vp9`, `hevc`, `av1`; `audio` is magic for "the baseline codec set".
 */
data class ReceiverCapabilities(
    val remoting: Int = 1,
    val mediaCaps: List<String> = emptyList(),
) {
    companion object {
        /** Parses a `capabilities` body object. */
        fun parse(o: Json.Obj): ReceiverCapabilities = ReceiverCapabilities(
            remoting = o["remoting"]?.asIntOrNull() ?: 1,
            mediaCaps = o["mediaCaps"]?.asArrOrNull()?.items?.mapNotNull { it.asStringOrNull() }
                ?: emptyList(),
        )
    }
}

/** Message type strings on `urn:x-cast:com.google.cast.webrtc` and `...remoting`. */
object StreamingMessageTypes {
    const val OFFER = "OFFER"

    const val GET_CAPABILITIES = "GET_CAPABILITIES"

    const val RPC = "RPC"

    const val INPUT = "INPUT"

    const val ANSWER = "ANSWER"

    const val CAPABILITIES_RESPONSE = "CAPABILITIES_RESPONSE"

    /**
     * Receiver to sender: periodic streaming statistics. `OFFER`, `ANSWER` and `STATISTICS` are
     * GMS's entire mirroring vocabulary; GMS parses and discards these, so this core reports them
     * to [SessionMessengerListener.onStatistics].
     */
    const val STATISTICS = "STATISTICS"

    const val RESULT_OK = "ok"

    const val RESULT_ERROR = "error"

    /**
     * `GET_STATUS`/`STATUS_RESPONSE` and `PRESENTATION` are deliberately not implemented: they
     * appear in openscreen's `CastMessageType` but have no parser/serializer in libcast and no
     * documented bodies (spec §4.9, §11 item 8). Inbound instances reach
     * [SessionMessengerListener.onUnhandled].
     */
    const val UNIMPLEMENTED_NOTE = "GET_STATUS/STATUS_RESPONSE/PRESENTATION are not implemented"
}

/**
 * An `RPC` message on the remoting namespace. Mirroring senders drop these; the type exists so a
 * future remoting caller has envelope handling. RPC and INPUT carry no `seqNum` and no `result`.
 *
 * @property base64Payload base64-encoded `remoting.proto` message.
 */
data class RpcMessage(val base64Payload: String) {
    /** Serializes `{"type":"RPC","rpc":"<base64>"}`. */
    fun toJson(): Json.Obj = jsonObj {
        put("type", StreamingMessageTypes.RPC)
        put("rpc", base64Payload)
    }

    companion object {
        /** Parses an RPC envelope, or `null` if it is not one. */
        fun parse(o: Json.Obj): RpcMessage? {
            if (o["type"]?.asStringOrNull()?.uppercase() != StreamingMessageTypes.RPC) return null
            val body = o["rpc"]?.asStringOrNull() ?: return null
            return RpcMessage(body)
        }
    }
}
