package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.pairing.PairingCredentials
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asBool
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asInt
import com.henry.kite.airplay.plist.asLong
import com.henry.kite.airplay.rtsp.RtspClient
import com.henry.kite.airplay.rtsp.RtspException
import com.henry.kite.airplay.rtsp.RtspResponse
import java.io.IOException
import java.net.DatagramSocket
import java.util.UUID
import kotlin.random.Random

/**
 * Descriptor-only SETUP sequence for PD-paired (macOS class) receivers,
 * following doubletake's modern flow: the control SETUP creates the session
 * without root ekey/eiv, the video SETUP carries the mixed key inside the
 * stream descriptor, and identity headers stay off the wire.
 */
internal class ModernSessionSetup(
    private val client: RtspClient,
    private val receiver: AirPlayReceiver,
    private val sessionUuid: String,
    private val clientName: String,
    private val clock: MirrorClock,
    private val timingProtocol: String = preferredMirrorTiming(receiver.features, receiver.sourceVersion),
    private val allowAudioFeedback: Boolean = true,
    private val audioCodec: MirrorAudioCodec = MirrorAudioCodec.AAC_ELD,
    private val playout: MirrorPlayout = MirrorPlayout.NORMAL,
    private val receiverInfo: PlistValue.Dict? = null,
) {

    class SetupResult(
        /** Null for sound-only sessions: no video SETUP, no data channel. */
        val stream: MirrorStream?,
        val skipRecord: Boolean,
        val controlUri: String,
        /** The audio SETUP's URI — RECORD and SET_PARAMETER share it (doubletake). */
        val audioUri: String,
        val audio: ModernAudioStream,
    )

    var eventChannel: EventChannel? = null
        private set

    /** The audio SETUP's URI — RECORD and SET_PARAMETER share it. */
    var audioUri: String = ""
        private set
    var volume: ReceiverVolumeControl? = null
        private set

    private class ControlResult(
        val response: RtspResponse,
        val timing: String,
        val skipRecord: Boolean,
        val controlUri: String,
    )

    suspend fun setup(
        pairing: PairingCredentials,
        fairPlay: FairPlayKeys?,
        mixedKey: ByteArray,
        timing: TimingServer,
        sharedSecret: ByteArray,
        videoEnabled: Boolean = true,
    ): SetupResult {
        val control = sendControlSetup(pairing, timing.port)
        connectEventChannel(control, sharedSecret)

        val hostAddress = receiver.address.hostAddress
        val port = receiver.port
        if (control.timing == "NTP") timing.probeAdvertisedPort(receiver.address, control.response)

        // Video is phase 3 of the modern session; audio (phase 2) is a valid
        // stopping point — sound-only sessions end here with no video SETUP.
        var stream: MirrorStream? = null
        if (videoEnabled) {
            val videoConnectionId = Random.nextLong(1, Long.MAX_VALUE)
            val videoUri = "rtsp://$hostAddress:$port/$videoConnectionId"
            val videoIv = fairPlay?.eiv ?: ByteArray(16).also(java.security.SecureRandom()::nextBytes)
            val streamResponse = client.send(
                ModernSetupRequests.modernVideoSetup(
                    streamConnectionId = videoConnectionId,
                    shk = mixedKey,
                    shiv = videoIv,
                    uri = videoUri,
                    latencyMs = playout.videoMs,
                ),
            ).requireSuccess("SETUP (stream)")
            if (control.timing == "NTP") timing.probeAdvertisedPort(receiver.address, streamResponse)

            val dataPort = dataPort(streamResponse)
                ?: throw RtspException("SETUP reply carried no dataPort; cannot open the video channel")
            Log.i(TAG, "Resolved dataPort = $dataPort")
            stream = MirrorStream(
                address = receiver.address,
                port = dataPort,
                cipher = null,
                chacha = ChaChaFrameCipher(sharedSecret, videoConnectionId),
                modern = true,
                clock = clock,
                playoutLeadMs = playout.videoMs,
            )
        }

        val audio = announceAudio(control.timing, timing, sharedSecret)

        client.sendIdentityHeaders = true

        return SetupResult(stream, control.skipRecord, control.controlUri, audioUri, audio)
    }

    private suspend fun connectEventChannel(control: ControlResult, sharedSecret: ByteArray) {
        val asyncPtp = control.timing == "PTP" && !configureMediaClock(control.response)
        val info = runCatching { BinaryPlistReader.read(control.response.body).asDict() }.getOrNull()
        if (asyncPtp && info?.get("asyncPTPClockConfig").asBool() != true) {
            throw PtpUnavailableException("Receiver did not establish a PTP clock", control.controlUri)
        }
        val eventPort = info?.get("eventPort").asInt() ?: 0
        eventChannel = openEvents(eventPort, sharedSecret, asyncPtp)
        if (asyncPtp && (eventChannel == null || !clock.awaitPtpAnchor(ASYNC_PTP_TIMEOUT_MS))) {
            throw PtpUnavailableException("Receiver did not publish its asynchronous PTP clock", control.controlUri)
        }
    }

    private fun openEvents(port: Int, sharedSecret: ByteArray, asyncPtp: Boolean): EventChannel? = try {
        EventChannel.connect(receiver.address, port, sharedSecret, clock, asyncPtp)
    } catch (e: IOException) {
        if (!asyncPtp) throw e
        Log.w(TAG, "Could not open the asynchronous PTP event channel", e)
        null
    }

    /**
     * The macOS session pipeline advances past the first video frame only once
     * the screen-audio stream exists (doubletake always creates it in phase 2,
     * even for silent sessions). Announce it with a random ChaCha stream key,
     * send the initial TimeAnnounce, and keep the sockets for real audio.
     */
    private suspend fun announceAudio(
        timingProtocol: String,
        timing: TimingServer,
        sharedSecret: ByteArray,
    ): ModernAudioStream {
        val audioControl = DatagramSocket().apply { reuseAddress = true }
        try {
            val audioData = DatagramSocket()
            try {
                return configureAudio(timingProtocol, timing, audioControl, audioData, sharedSecret)
            } catch (e: Exception) {
                audioData.close()
                throw e
            }
        } catch (e: Exception) {
            audioControl.close()
            throw e
        }
    }

    private suspend fun configureAudio(
        timingProtocol: String,
        timing: TimingServer,
        audioControl: DatagramSocket,
        audioData: DatagramSocket,
        sharedSecret: ByteArray,
    ): ModernAudioStream {
        val audioShk = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
        // doubletake gives the audio stream its own connection id and shares it
        // between the SETUP URI path and the descriptor's streamConnectionID.
        // RECORD and SET_PARAMETER also share this URI (doubletake sends them
        // all to audioURI) — a volume sent to a different URI than the audio
        // stream's SETUP leaves the stream at whatever gain the receiver
        // defaulted to.
        val audioConnectionId = kotlin.random.Random.nextLong(1, Long.MAX_VALUE)
        audioUri = "rtsp://${receiver.address.hostAddress}:${receiver.port}/$audioConnectionId"
        val audioSetup = negotiateMirrorAudioSetup(receiver, allowAudioFeedback, client::send) { layout, seed ->
            ModernSetupRequests.modernAudioSetup(
                streamConnectionId = audioConnectionId,
                shk = audioShk,
                controlPort = audioControl.localPort,
                uri = audioUri,
                layout = layout,
                feedbackSeed = seed,
                codec = audioCodec,
                latencySamples = playout.audioSamples,
            )
        }
        val audioResponse = audioSetup.response.requireSuccess("SETUP (audio)")
        if (timingProtocol == "NTP") timing.probeAdvertisedPort(receiver.address, audioResponse)

        val audioPorts = audioResponse.audioSetupPorts()
        val sender = ModernAudioStream(
            remoteAddress = receiver.address,
            remoteDataPort = audioPorts.dataPort,
            remoteControlPort = audioPorts.controlPort,
            dataSocket = audioData,
            controlSocket = audioControl,
            streamKey = audioShk,
            clock = clock,
            timingProtocol = timingProtocol,
            codec = audioCodec,
            useRed = receiver.features.supportsAudioRed,
            playout = playout,
        )
        sender.start()

        // Real senders set the receiver volume after the audio SETUP — twice
        // in captured pcaps, on the audio URI itself. Without this the Mac
        // may start the stream muted.
        if (allowAudioFeedback) {
            volume = ReceiverVolumeControl(client, audioUri).also { it.initialize(receiver, receiverInfo) }
        }
        sender.startFeedback(audioSetup, sharedSecret)
        Log.i(
            TAG,
            "Screen-audio stream ready: data=" + audioPorts.dataPort + " ctrl=" + audioPorts.controlPort,
        )
        return sender
    }

    /**
     * Sends one control SETUP on this authenticated connection. The caller can
     * retry with NTP on a fresh connection after an explicit PTP failure.
     */
    private suspend fun sendControlSetup(pairing: PairingCredentials, timingPort: Int): ControlResult {
        client.sendIdentityHeaders = false

        val hostAddress = receiver.address.hostAddress
        val port = receiver.port
        // Stable per-pairing identity: derived from the Ed25519 public key the
        // receiver recorded at pair-setup, so every session on this pairing
        // advertises the same deviceID (like a real sender's WLAN MAC).
        val senderId = senderDeviceId(pairing.identity().publicKey.toHex())

        val controlConnectionId = Random.nextLong(1, Long.MAX_VALUE)
        val controlUri = "rtsp://$hostAddress:$port/$controlConnectionId"
        val response = client.send(
            ModernSetupRequests.modernSessionSetup(
                deviceId = senderId,
                sessionUuid = sessionUuid,
                clientName = clientName,
                timingPeerId = UUID.randomUUID().toString(),
                localAddress = client.localAddress?.hostAddress ?: hostAddress,
                timingProtocol = timingProtocol,
                timingPort = timingPort,
                uri = controlUri,
            ),
        )
        if (timingProtocol == "PTP" && isSetupOrderRejected(response.statusCode)) {
            throw PtpUnavailableException("Receiver rejected PTP SETUP (${response.statusCode})")
        }
        response.requireSuccess("SETUP (control, $timingProtocol)")
        Log.i(TAG, "Control SETUP accepted with $timingProtocol timing")
        val skipRecord = runCatching {
            BinaryPlistReader.read(response.body).asDict()
                ?.get("skipRecord")?.asBool()
        }.getOrNull() ?: false
        return ControlResult(response, timingProtocol, skipRecord, controlUri)
    }

    /**
     * Anchors the receiver's PTP timeline (doubletake configureFromSetup):
     * ClockID from the response's timingPeerInfo, and the receiver's clock at
     * received+processing from the private timestamp headers. NTP sessions
     * stay on the local clock.
     */
    private fun configureMediaClock(response: RtspResponse): Boolean {
        val receivedMs = response["X-Apple-RequestReceivedTimestamp"]?.toLongOrNull() ?: return false
        val processingMs = response["X-Apple-ProcessingTime"]?.toLongOrNull() ?: return false
        val clockId = runCatching {
            BinaryPlistReader.read(response.body).asDict()
                ?.get("timingPeerInfo").asDict()?.get("ClockID")?.asLong()
        }.getOrNull()
        if (clockId == null || clockId == 0L) return false
        val anchorMs = receivedMs + processingMs
        val seconds = anchorMs / 1_000
        val fraction = (anchorMs % 1_000) * 4_294_967_296L / 1_000
        clock.configurePtpAnchor((seconds shl 32) or (fraction and 0xFFFFFFFFL), clockId, System.nanoTime())
        Log.i(TAG, "PTP anchor set: timeline=0x%016x anchor=%dms".format(clockId, anchorMs))
        return true
    }

    private fun dataPort(response: RtspResponse): Int? {
        val plist = runCatching { BinaryPlistReader.read(response.body) }.getOrNull() ?: return null
        val stream = plist.asDict()?.get("streams").asArray()?.firstOrNull().asDict() ?: return null
        return stream["dataPort"].asInt()
    }

    /** Converts a UUID to a stable locally-administered MAC form (doubletake). */
    private fun senderDeviceId(id: String): String {
        val hex = id.lowercase().replace("-", "").removePrefix("0x")
        if (hex.length < 12) return "02:00:00:00:00:01"
        // 02 prefix = locally administered, unicast.
        val first = (hex.substring(0, 2).toInt(16) and 0xFC) or 0x02
        return (listOf("%02x".format(first)) + (1 until 6).map { hex.substring(it * 2, it * 2 + 2) })
            .joinToString(":")
    }

    private fun RtspResponse.requireSuccess(what: String): RtspResponse {
        if (!isSuccess) throw RtspException("$what failed: $statusCode $reason", statusCode)
        return this
    }

    private companion object {
        const val TAG = "ModernSessionSetup"
        const val ASYNC_PTP_TIMEOUT_MS = 2_000L
    }
}
