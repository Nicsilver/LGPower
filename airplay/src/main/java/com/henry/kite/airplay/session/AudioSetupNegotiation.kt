package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.PlistDictBuilder
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asInt
import com.henry.kite.airplay.plist.plistDict
import com.henry.kite.airplay.rtsp.RtspException
import com.henry.kite.airplay.rtsp.RtspRequest
import com.henry.kite.airplay.rtsp.RtspResponse

enum class AudioSetupLayout {
    CONTROL_PORT,
    STREAM_CONNECTIONS,
}

internal fun PlistDictBuilder.audioSetupPorts(layout: AudioSetupLayout, controlPort: Int, feedbackSeed: Long? = null) {
    when (layout) {
        AudioSetupLayout.CONTROL_PORT -> "controlPort" to controlPort

        AudioSetupLayout.STREAM_CONNECTIONS -> {
            "supportsDynamicStreamID" to true
            "streamConnections" to plistDict {
                "streamConnectionTypeRTP" to plistDict {
                    "streamConnectionKeyUseStreamEncryptionKey" to true
                }
                "streamConnectionTypeRTCP" to plistDict {
                    "streamConnectionKeyPort" to controlPort
                }
                if (feedbackSeed != null) {
                    "streamConnectionTypeMediaDataControl" to plistDict {
                        "streamConnectionKeyEncryptionSeed" to feedbackSeed
                    }
                }
            }
        }
    }
}

/** doubletake compatibilityForReceiver and setupShapeRejected. Order is negotiated separately. */
internal suspend fun negotiateAudioSetup(
    features: FeatureFlags,
    send: suspend (RtspRequest) -> RtspResponse,
    request: (AudioSetupLayout) -> RtspRequest,
): RtspResponse {
    val preferred = if (features.supportsAudioStreamConnections) {
        AudioSetupLayout.STREAM_CONNECTIONS
    } else {
        AudioSetupLayout.CONTROL_PORT
    }
    val first = send(request(preferred))
    return if (first.statusCode in AUDIO_SHAPE_REJECTIONS) {
        val alternate = when (preferred) {
            AudioSetupLayout.CONTROL_PORT -> AudioSetupLayout.STREAM_CONNECTIONS
            AudioSetupLayout.STREAM_CONNECTIONS -> AudioSetupLayout.CONTROL_PORT
        }
        send(request(alternate))
    } else {
        first
    }
}

internal data class AudioSetupPorts(val dataPort: Int, val controlPort: Int)

internal class MirrorAudioSetup(val response: RtspResponse, val feedbackSeed: Long?)

internal suspend fun negotiateMirrorAudioSetup(
    receiver: AirPlayReceiver,
    allowFeedback: Boolean,
    send: suspend (RtspRequest) -> RtspResponse,
    request: (AudioSetupLayout, Long?) -> RtspRequest,
): MirrorAudioSetup {
    val seed = if (allowFeedback) receiver.audioFeedbackSeed() else null
    if (seed != null) {
        val response = send(request(AudioSetupLayout.STREAM_CONNECTIONS, seed))
        if (response.statusCode !in AUDIO_SHAPE_REJECTIONS) return MirrorAudioSetup(response, seed)
    }
    val response = negotiateAudioSetup(receiver.features, send) { layout -> request(layout, null) }
    return MirrorAudioSetup(response, null)
}

internal fun RtspResponse.mediaDataControlPort(): Int? = BinaryPlistReader.read(body).asDict()
    ?.get("streams").asArray()?.firstOrNull().asDict()
    ?.get("streamConnections").asDict()?.get("streamConnectionTypeMediaDataControl").asDict()
    ?.get("streamConnectionKeyPort").asInt()?.takeIf { it in 1..65535 }

internal fun RtspResponse.audioSetupPorts(): AudioSetupPorts {
    val stream = BinaryPlistReader.read(body).asDict()?.get("streams").asArray()?.firstOrNull().asDict()
    val connections = stream?.get("streamConnections").asDict()
    fun port(type: String, legacyKey: String): Int =
        connections?.get("streamConnectionType$type").asDict()?.get("streamConnectionKeyPort").asInt()
            ?.takeIf { it in 1..65535 }
            ?: stream?.get(legacyKey).asInt()?.takeIf { it in 1..65535 }
            ?: throw RtspException("Audio SETUP reply carried no valid $type port")

    return AudioSetupPorts(port("RTP", "dataPort"), port("RTCP", "controlPort"))
}

private val AUDIO_SHAPE_REJECTIONS = setOf(400, 406, 415, 455, 501)
