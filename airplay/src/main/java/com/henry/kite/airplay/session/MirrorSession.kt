package com.henry.kite.airplay.session

import android.util.Log
import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.discovery.PairingPath
import com.henry.kite.airplay.pairing.PairSetup
import com.henry.kite.airplay.pairing.PairVerify
import com.henry.kite.airplay.pairing.PairingCredentials
import com.henry.kite.airplay.pairing.PairingException
import com.henry.kite.airplay.pairing.PairingProtocol
import com.henry.kite.airplay.pairing.PairingTransport
import com.henry.kite.airplay.pairing.RawPairing
import com.henry.kite.airplay.pairing.SessionKeys
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asBool
import com.henry.kite.airplay.plist.asData
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asDouble
import com.henry.kite.airplay.plist.asInt
import com.henry.kite.airplay.plist.asLong
import com.henry.kite.airplay.plist.asString
import com.henry.kite.airplay.rtsp.DigestRejectedException
import com.henry.kite.airplay.rtsp.RtspClient
import com.henry.kite.airplay.rtsp.RtspException
import com.henry.kite.airplay.rtsp.RtspRequest
import com.henry.kite.airplay.rtsp.RtspResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Drives one mirroring session end to end: connect, pair, set up streams, then
 * hand back a [MirrorStream] the caller feeds encoded frames into.
 *
 * Pairing takes whichever path the receiver's feature bits ask for. On the HAP
 * path, stored credentials mean pair-verify alone; a first-time receiver needs
 * pair-setup, which is why [connect] takes a PIN provider.
 */
@Suppress("LargeClass", "TooManyFunctions")
class MirrorSession(
    private val receiver: AirPlayReceiver,
    private val credentialStore: CredentialStore,
    private val clientName: String,
    private val allowAudioFeedback: Boolean = true,
    wirelessNetwork: Boolean = false,
) : Closeable {

    /** Asked for the PIN on screen. Returning null aborts pairing. */
    fun interface PinProvider {
        suspend fun requestPin(): String?
    }

    /**
     * Asked for the receiver's AirPlay password when RTSP answers 401. Returning
     * null aborts the session.
     */
    fun interface PasswordProvider {
        suspend fun requestPassword(): String?
    }

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /**
     * Called when the receiver side of the session dies while it is up (the
     * data channel resets, the control connection vanishes). The owner ends
     * the session and reports the reason; without it a dead receiver would
     * leave the sender streaming into a closed socket until something breaks.
     */
    var onConnectionLost: ((Throwable) -> Unit)? = null

    /**
     * Called when the receiver reports its own volume changed (TV remote, LG
     * event-channel `sendMediaRemoteCommand`/`dvlc` command). Value is the TV
     * master volume in 0..100.
     */
    var onReceiverVolumeChanged: ((Int) -> Unit)? = null

    private val sessionUuid = UUID.randomUUID().toString()
    private var clock = MirrorClock()

    /**
     * Diagnostic sink for the handshake, volume and teardown steps. The default
     * goes to logcat; the live JVM tests replace it so their logs file shows the
     * RTSP wire activity (including the TEARDOWN status and any event-channel
     * commands the receiver sends).
     */
    var trace: (String) -> Unit = { Log.i(TAG, it) }

    /**
     * TEARDOWN shape used by [close]. Null picks the per-path default: no
     * TEARDOWN for legacy-HAP TV sessions (LG treats TEARDOWN as "AirPlay off"
     * and the adaptor then refuses to restart the receiver), and the historical
     * audio-URI TEARDOWN for modern/legacy receivers. The live tests override
     * it to probe LG.
     */
    internal var teardownMode: TeardownMode? = null

    /** True when this session used the media-first third-party TV SETUP dialect. */
    private var legacyHapSession = false

    /** Carries the feedback heartbeat for as long as the session is up. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var rtsp: RtspClient? = null
    private var stream: MirrorStream? = null
    private var sessionKeys: SessionKeys? = null
    private var timingServer: TimingServer? = null
    private var feedbackJob: Job? = null
    private var audioControl: AudioControlServer? = null

    /** Asked for the receiver's AirPlay password on a 401; null means give up. */
    private var passwordProvider: PasswordProvider? = null

    /** Modern sessions: the control SETUP may tell us RECORD is unnecessary. */
    private var skipRecord = false
    private var modernControlUri: String = ""

    /** Modern screen-audio RTP sender; null until a modern session sets it up. */
    var modernAudio: ModernAudioStream? = null
        private set

    /** Owns the modern session's event channel for later teardown. */
    private var modernSetup: ModernSessionSetup? = null

    /** The receiver's event channel, connected after the control SETUP. */
    var eventChannel: com.henry.kite.airplay.session.EventChannel? = null
        private set

    /**
     * The pairing that produced this session's keys, kept so the FairPlay
     * stream key knows whether to mix the pair-verify secret in (PD pairings).
     */
    private var activeCredentials: PairingCredentials? = null

    /** Shared secret from a raw (plaintext) pairing; there are no control keys. */
    private var rawSharedSecret: ByteArray? = null

    /** mDNS features merged with GET /info; drives FairPlay and media policy. */
    private var activeFeatures: FeatureFlags = receiver.features
    private var activeSourceVersion: String? = receiver.sourceVersion
    private var receiverInfo: PlistValue.Dict? = null
    private val playout = if (wirelessNetwork) MirrorPlayout.WIFI else MirrorPlayout.NORMAL

    /**
     * AirPlay mirroring audio is AAC-ELD only: ALAC was removed from the app
     * because LG's receiver accepts it but plays it silently. The encoder
     * (verified hardware MediaCodec ELD, then bundled FDK) is chosen by the
     * caller; if none is available the cast continues video-only.
     */
    val audioCodec: MirrorAudioCodec = MirrorAudioCodec.AAC_ELD
    val receiverVolume: ReceiverVolumeControl? get() = modernSetup?.volume ?: legacyHapVolume
    private var legacyHapVolume: ReceiverVolumeControl? = null

    /** Previous sample, so [refreshStatistics] can turn totals into a rate. */
    private var lastStatsBytes = 0L
    private var lastStatsAt = 0L

    /**
     * The audio channel, once the receiver has accepted the type-96 stream.
     *
     * Null means this session is video-only — either the receiver declined the
     * audio stream or its SETUP reply carried no port.
     */
    var audioStream: AudioStream? = null
        private set

    /**
     * Runs the whole handshake and returns a connected data stream.
     *
     * @param width encoder output width; must match what SETUP announced.
     */
    // Sequential handshake (pairing → FairPlay → SETUP phases); splitting it
    // would scatter the session state it threads through.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    suspend fun connect(
        width: Int,
        height: Int,
        frameRate: Int,
        pinProvider: PinProvider,
        passwordProvider: PasswordProvider? = null,
        videoEnabled: Boolean = true,
        selectCanvas: ((ReceiverVideoCapabilities) -> VideoCanvas)? = null,
    ): MirrorStream? {
        _state.value = SessionState.Connecting(receiver)
        this.passwordProvider = passwordProvider

        val client = RtspClient(
            address = receiver.address,
            port = receiver.port,
            clientName = clientName,
        )
        client.trace = { trace("RTSP $it") }
        rtsp = client

        try {
            client.connect()

            // A "require password" receiver challenges every request — pairing
            // included — so the Digest answerer must be live before the first
            // one goes out.
            client.digestPasswordProvider = { resolvePassword() }

            // Modern receivers (macOS, Apple TV) pair before anything else:
            // they answer 403 to every request from an unpaired client —
            // OPTIONS and fp-setup included. FairPlay and the SETUPs then run
            // on the encrypted control channel, which is what real senders do
            // (pair-verify → fp-setup → SETUP).
            val keys = if (receiver.pairingPath == PairingPath.HAP) {
                authenticate(client, pinProvider)
            } else {
                sendAuthorized(client, SetupRequests.options()).requireSuccess("OPTIONS")
                if (videoEnabled && selectCanvas != null) loadReceiverInfo(client)
                null
            }

            val canvas = if (videoEnabled && selectCanvas != null) {
                selectCanvas(receiverVideoCapabilities(activeFeatures, receiverInfo))
            } else {
                VideoCanvas(width, height)
            }

            // FairPlay key exchange: receivers unwrap the `ekey` from the first
            // SETUP with the keymsg we send here, and both sides derive the video
            // stream key from the result. Skipping it leaves receivers that do a
            // real FairPlay decrypt (爱思投屏 among them) with a mismatched key.
            val fairPlay = fairPlayOrNull(client, keys != null && activeFeatures.supportsCoreUtilsPairing)
            sessionKeys = keys

            _state.value = SessionState.SettingUp(receiver)

            val deviceId = receiver.deviceId ?: sessionUuid

            // The receiver polls this for clock sync; without it frames get a
            // zero local timestamp and never render.
            val timing = TimingServer(clock::ntpNow).also { it.start() }
            timingServer = timing

            // Encrypted HAP receivers use the pair-verify secret for media when
            // they advertise CoreUtils (bit 38/43/46/48). That covers Apple's
            // modern macOS flow and FairPlay-free Smart TVs (Samsung/LG), which
            // still need the legacy media-first SETUP dialect.
            val credentials = activeCredentials
            val modern = keys != null && credentials != null && !activeFeatures.isThirdPartyReceiver &&
                (activeFeatures.usesModernPairing || credentials.protocol.usesPdMixing)
            val legacyHap = keys != null && credentials != null && activeFeatures.supportsCoreUtilsPairing
            val audioMask = screenAudioFormatMask(receiverInfo, activeFeatures)
            val advertisesEld = receiverSupportsAacEld(receiverInfo, activeFeatures)
            Log.i(
                TAG,
                "Audio codec: $audioCodec (AAC-ELD only; ALAC removed, " +
                    "screenStreamMask=0x%X, receiverAdvertisesEld=$advertisesEld, " +
                    "modern=$modern, legacyHap=$legacyHap)".format(audioMask),
            )
            if (!advertisesEld) {
                Log.w(
                    TAG,
                    "Receiver did not advertise AAC-ELD; no ALAC fallback exists, so audio may be silent",
                )
            }

            var dataStream: MirrorStream?
            if (modern) {
                val result = setupModernWithFallback(client, fairPlay, timing, videoEnabled)
                dataStream = result.stream
                skipRecord = result.skipRecord
                modernControlUri = result.controlUri
                modernAudio = result.audio
                modernSetup?.eventChannel?.trace = { trace("EVENT $it") }
                modernSetup?.eventChannel?.onCommand = { command -> handleReceiverCommand(command) }
                modernSetup?.volume?.trace = { trace("VOLUME $it") }
                modernAudio?.trace = { trace("AUDIO $it") }

                if (skipRecord) {
                    Log.i(TAG, "Receiver returned skipRecord=true; skipping RECORD")
                } else {
                    sendAuthorized(
                        checkNotNull(rtsp),
                        ModernSetupRequests.modernRecord(result.audioUri, sessionUuid),
                    ).requireSuccess("RECORD")
                }
            } else if (legacyHap) {
                legacyHapSession = true
                val setup = LegacyHapSessionSetup(
                    client,
                    sessionReceiver(),
                    sessionUuid,
                    clientName,
                    clock,
                    allowAudioFeedback,
                    receiverInfo,
                    audioCodec = audioCodec,
                )
                val result = setup.setup(
                    credentials,
                    keys.sharedSecret,
                    timing,
                    videoEnabled = videoEnabled,
                )
                eventChannel = result.eventChannel
                legacyHapVolume = result.volume
                eventChannel?.trace = { trace("EVENT $it") }
                eventChannel?.onCommand = { command -> handleReceiverCommand(command) }
                legacyHapVolume?.trace = { trace("VOLUME $it") }
                dataStream = result.stream
                skipRecord = result.skipRecord
                modernAudio = result.audio
                modernControlUri = result.audioUri
                modernAudio?.trace = { trace("AUDIO $it") }
            } else {
                dataStream = setupLegacySession(
                    client,
                    deviceId,
                    timing,
                    checkNotNull(fairPlay) { "Legacy SETUP requires a completed FairPlay exchange" },
                    canvas.width,
                    canvas.height,
                    frameRate,
                    videoEnabled,
                )
            }

            // Sound-only modern sessions have no video channel to open.
            dataStream?.connect()
            stream = dataStream

            startFeedbackLoop(checkNotNull(rtsp))

            // Sound-only has no video geometry to report — a StreamingAudio
            // state keeps the resolution line out of the status panel and the
            // notification, while the rate still updates from the audio bytes.
            _state.value = if (videoEnabled) {
                SessionState.Mirroring(receiver, canvas.width, canvas.height, frameRate)
            } else {
                SessionState.StreamingAudio(receiver)
            }
            Log.i(TAG, "Mirroring session up: ${canvas.width}x${canvas.height}@$frameRate to $receiver")
            return dataStream
        } catch (e: Exception) {
            val requiresRepairing = e is PairingException &&
                (e.repairRequired || e.message?.contains("re-pairing", ignoreCase = true) == true)
            if (e is DigestRejectedException) {
                // A rejected password must not survive: the next session has to
                // ask the user again instead of looping on a known-bad value.
                runCatching { credentialStore.forgetPassword(receiver.stableId) }
            }
            _state.value = SessionState.Failed(
                receiver = receiver,
                reason = e.message ?: e::class.simpleName.orEmpty(),
                cause = e,
                requiresRepairing = requiresRepairing,
            )
            close()
            throw e
        }
    }

    private fun sessionReceiver(): AirPlayReceiver =
        receiver.copy(features = activeFeatures, sourceVersion = activeSourceVersion)

    /**
     * Handles receiver commands from the event channel. LG pushes its master
     * volume as `{volume: 0..1, isMuted: Bool, type: "sendMediaRemoteCommand",
     * value: "dvlc"}` whenever the TV remote or a SET_PARAMETER changes it.
     */
    private fun handleReceiverCommand(command: PlistValue.Dict) {
        val fraction = command["volume"].asDouble() ?: return
        if (!fraction.isFinite()) return
        val muted = command["isMuted"].asBool() == true
        val percent = receiverVolumeEventPercent(command) ?: return
        val db = if (percent == 0) MUTED_VOLUME_DB else -30.0 + 30.0 * percent / 100.0
        receiverVolume?.observeLevel(db)
        trace(
            "receiver volume command: fraction=$fraction muted=$muted -> $percent% " +
                "(${"%.2f".format(java.util.Locale.US, db)} dB)",
        )
        onReceiverVolumeChanged?.invoke(percent)
    }

    /**
     * Polls GET_PARAMETER volume for receivers that do not push volume events
     * (or as a safety net if an event was lost). Returns the dB value.
     */
    suspend fun refreshReceiverVolume(): Double? = receiverVolume?.refreshLevel()

    private suspend fun setupModernWithFallback(
        client: RtspClient,
        fairPlay: FairPlayKeys?,
        timing: TimingServer,
        videoEnabled: Boolean,
    ): ModernSessionSetup.SetupResult {
        val target = sessionReceiver()
        val preferredTiming = preferredMirrorTiming(target.features, target.sourceVersion)
        return try {
            setupModern(client, fairPlay, timing, videoEnabled, preferredTiming)
        } catch (e: PtpUnavailableException) {
            Log.i(TAG, "[SETUP] ${e.message}; reconnecting once with NTP")
            modernSetup?.eventChannel?.close()
            e.controlUri?.let { uri ->
                runCatching {
                    client.sendWithReadTimeout(
                        RtspRequest("TEARDOWN", uri, headers = mapOf("Session" to sessionUuid)),
                        readTimeoutMs = 500,
                    )
                }
            }
            client.close()
            // A late event on the old connection must not anchor the NTP retry.
            clock = MirrorClock()
            val replacement = RtspClient(receiver.address, receiver.port, clientName)
            replacement.digestPasswordProvider = client.digestPasswordProvider
            rtsp = replacement
            replacement.connect()
            val credentials = checkNotNull(activeCredentials)
            sessionKeys = if (credentials.protocol == PairingProtocol.HAP_TRANSIENT) {
                transientPairing(replacement)
            } else {
                checkNotNull(verifyStored(replacement, credentials))
            }
            val freshFairPlay = if (fairPlay != null) doFairPlay(replacement) else null
            _state.value = SessionState.SettingUp(receiver)
            setupModern(replacement, freshFairPlay, timing, videoEnabled, "NTP")
        }
    }

    private suspend fun setupModern(
        client: RtspClient,
        fairPlay: FairPlayKeys?,
        timing: TimingServer,
        videoEnabled: Boolean,
        timingProtocol: String,
    ): ModernSessionSetup.SetupResult {
        val setup = ModernSessionSetup(
            client,
            sessionReceiver(),
            sessionUuid,
            clientName,
            clock,
            timingProtocol,
            allowAudioFeedback,
            audioCodec = audioCodec,
            playout = playout,
            receiverInfo = receiverInfo,
        )
        modernSetup = setup
        val mixedKey = fairPlay?.let(::streamMasterKey) ?: ByteArray(16).also(SecureRandom()::nextBytes)
        return setup.setup(
            checkNotNull(activeCredentials),
            fairPlay,
            mixedKey,
            timing,
            checkNotNull(sessionKeys).sharedSecret,
            videoEnabled,
        )
    }

    /**
     * Returns session keys once the control channel is authenticated, or null when
     * the receiver wants no pairing at all.
     *
     * The decision tree is doubletake's (`Pair` + `performTransientSetupAndVerify`),
     * driven by GET /info status flags merged with the advertised features:
     *
     *   - saved credentials → pair-verify alone;
     *   - password required + modern receiver → transient pairing, because on
     *     such receivers (macOS) the password belongs to HTTP Digest and feeding
     *     it to SRP is rejected as a bad code;
     *   - password required + legacy receiver → full pair-setup with the
     *     password as the SRP secret;
     *   - on-screen PIN advertised → pair-pin-start + full pair-setup under
     *     HKP 5 with the screen-capture ACL;
     *   - otherwise → silent pairing first (transient when modern, raw binary
     *     otherwise), falling back to code pairing on a fresh connection.
     */
    private suspend fun authenticate(client: RtspClient, pinProvider: PinProvider): SessionKeys? {
        if (receiver.pairingPath != PairingPath.HAP) {
            Log.w(TAG, "[PAIR] pairing path: ${receiver.pairingPath}; continuing unauthenticated")
            return null
        }

        val info = loadReceiverInfo(client)
        val features = activeFeatures
        Log.i(TAG, "[PAIR] pairing path: HAP (features=0x%X)".format(features.raw))

        val stored = credentialStore.load(receiver.stableId)
        requireMatchingReceiverId(receiver.deviceId, info?.deviceId)
        Log.i(
            TAG,
            "[PAIR] stored credentials: " + when {
                stored == null -> "none — establishing pairing"
                else -> "found (${stored.protocol}) — verifying"
            },
        )
        return when {
            stored != null -> verifyStored(client, stored)
            else -> establishPairing(client, pinProvider, features, info?.statusFlags)
        }
    }

    /** Re-uses a stored pairing: plain pair-verify, or raw verify on plaintext. */
    private suspend fun verifyStored(client: RtspClient, stored: PairingCredentials): SessionKeys? {
        _state.value = SessionState.Pairing(receiver)
        if (stored.protocol == PairingProtocol.RAW) {
            verifyRaw(client, stored)
            return null // Raw pairings leave the control channel plaintext.
        }
        return PairVerify(
            client,
            stored,
            stored.protocol,
            mixStreamKey = stored.protocol.usesPdMixing ||
                activeFeatures.supportsCoreUtilsPairing,
        ).verify().also {
            client.enableEncryption(it)
            activeCredentials = stored
        }
    }

    private suspend fun establishPairing(
        client: RtspClient,
        pinProvider: PinProvider,
        features: FeatureFlags,
        statusFlags: Long?,
    ): SessionKeys? {
        val passwordRequired = (statusFlags != null && statusFlags and STATUS_FLAG_PASSWORD != 0L) ||
            receiver.requiresPassword
        val pinRequired = statusFlags != null && statusFlags and STATUS_FLAG_PIN_PAIRING != 0L
        val modern = features.usesModernPairing
        val transientCapable = features.supportsSystemPairing || features.supportsCoreUtilsPairingAndEncryption
        Log.i(
            TAG,
            "Pairing plan: modern=$modern password=$passwordRequired pin=$pinRequired " +
                "transient=$transientCapable features=$features",
        )

        return when {
            // The password belongs to Digest, never SRP — but Mac-class
            // receivers also refuse transient pairing outright (doubletake's
            // own code is rejected the same way, verified live). Fall back to
            // the on-screen PIN flow, which is what actually pairs.
            passwordRequired && modern && transientCapable ->
                tryTransientThenCode(client, pinProvider)

            passwordRequired -> codePairing(client, pinProvider, PairingProtocol.HAP_LEGACY)

            pinRequired -> codePairing(client, pinProvider, PairingProtocol.HAP_SCREEN_CAPTURE)

            !transientCapable -> codePairing(client, pinProvider, hkpProtocol(modern))

            else -> silentPairing(client, pinProvider, modern)
        }
    }

    /**
     * Modern password receiver: try the silent transient exchange, and when
     * the receiver refuses it, ask for the on-screen PIN on a fresh
     * connection — pair-pin-start with HKP 5 is what makes the code appear.
     */
    private suspend fun tryTransientThenCode(client: RtspClient, pinProvider: PinProvider): SessionKeys = try {
        transientPairing(client)
    } catch (e: PairingException) {
        Log.i(TAG, "Transient pairing refused (${e.message}); falling back to on-screen PIN")
        runCatching { client.close() }
        client.connect()
        codePairing(client, pinProvider, PairingProtocol.HAP_SCREEN_CAPTURE)
    }

    /**
     * Silent pairing (nothing displayed, nothing asked): transient when the
     * receiver is modern, raw binary otherwise. On refusal the state machine
     * needs a clean connection before code pairing.
     */
    private suspend fun silentPairing(client: RtspClient, pinProvider: PinProvider, modern: Boolean): SessionKeys? {
        val silent = runCatching {
            if (modern) transientPairing(client) else legacySilent(client)
        }.onFailure { Log.i(TAG, "Silent pairing refused: ${it.message}") }
            .getOrNull()
        if (silent != null) return silent
        if (rawSharedSecret != null) return null // Raw pairing completed, plaintext.

        Log.i(TAG, "Silent pairing refused; reconnecting for code pairing")
        runCatching { client.close() }
        client.connect()
        return codePairing(client, pinProvider, hkpProtocol(modern))
    }

    /** Legacy receivers pair under HKP 3; modern ones under HKP 5 with the ACL. */
    private fun hkpProtocol(modern: Boolean): PairingProtocol =
        if (modern) PairingProtocol.HAP_SCREEN_CAPTURE else PairingProtocol.HAP_LEGACY

    /** Silent transient pairing; credentials are stored, nothing is shown anywhere. */
    private suspend fun transientPairing(client: RtspClient): SessionKeys {
        _state.value = SessionState.Pairing(receiver)
        val result = TransientPairSetup(client).perform()
            ?: throw PairingException("Receiver refused transient pairing")
        credentialStore.save(receiver.stableId, result.credentials, receiver.name)
        activeCredentials = result.credentials
        client.enableEncryption(result.keys)
        return result.keys
    }

    /**
     * Silent pairing for legacy-classified receivers: the original raw binary
     * protocol first, TLV8 transient at HKP 3 as the fallback — doubletake's
     * legacy chain. Null means the control channel stays plaintext (raw
     * succeeded) or nothing silent was accepted; [rawSharedSecret] tells the
     * two apart.
     */
    private suspend fun legacySilent(client: RtspClient): SessionKeys? {
        val serverKey = fetchReceiverInfo(client).publicKey
        if (serverKey == null) {
            Log.i(TAG, "Raw pairing needs /info pk; none advertised, trying TLV8 transient")
            return transientLegacy(client)
        }
        _state.value = SessionState.Pairing(receiver)
        val pairing = RawPairing(client, serverKey, mixStreamKey = !receiver.features.supportsLegacyPairing)
        val result = try {
            pairing.setupAndVerify()
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            // Some HAP-only TVs advertise the raw receiver key but accept only
            // the TLV8 transient exchange under HKP 3 (doubletake's
            // performLegacySetupAndVerify probe order).
            Log.i(TAG, "Raw pairing refused (${error.message}); trying TLV8 transient")
            runCatching { client.close() }
            client.connect()
            return transientLegacy(client)
        }
        credentialStore.save(receiver.stableId, result.credentials, receiver.name)
        activeCredentials = result.credentials
        rawSharedSecret = result.sharedSecret
        Log.i(TAG, "Raw pairing complete; control channel stays plaintext")
        return null
    }

    private suspend fun transientLegacy(client: RtspClient): SessionKeys? {
        val result = TransientPairSetup(
            client,
            hkpVersion = PairingTransport.HKP_LEGACY,
            protocol = PairingProtocol.HAP_LEGACY,
            mixStreamKey = activeFeatures.supportsCoreUtilsPairing,
        ).perform() ?: return null
        credentialStore.save(receiver.stableId, result.credentials, receiver.name)
        activeCredentials = result.credentials
        client.enableEncryption(result.keys)
        return result.keys
    }

    private suspend fun verifyRaw(client: RtspClient, stored: PairingCredentials) {
        val serverKey = fetchReceiverInfo(client).publicKey ?: stored.receiverPublicKey
        val pairing = RawPairing(client, serverKey, mixStreamKey = !receiver.features.supportsLegacyPairing)
        val result = pairing.verifyOnly(stored)
        activeCredentials = result.credentials
        rawSharedSecret = result.sharedSecret
    }

    /**
     * Code/password pairing: raises the receiver's prompt (pair-pin-start is
     * what makes macOS open its pairing window and Apple TV display its code),
     * collects the code, runs full pair-setup and pair-verify, and stores the
     * credentials only once the receiver has accepted them.
     */
    private suspend fun codePairing(
        client: RtspClient,
        pinProvider: PinProvider,
        protocol: PairingProtocol,
    ): SessionKeys {
        val hkp = protocol.hkpVersion ?: PairingTransport.HKP_LEGACY
        runCatching {
            client.send(
                RtspRequest(
                    "POST",
                    "/pair-pin-start",
                    headers = buildMap {
                        put("X-Apple-HKP", hkp)
                        if (hkp != PairingTransport.HKP_LEGACY) put("X-Apple-SupportedPINLengths", "4")
                    },
                ),
            )
        }.onFailure { Log.w(TAG, "pair-pin-start failed; continuing", it) }

        _state.value = SessionState.AwaitingPin(receiver)
        val pin = pinProvider.requestPin()
            ?: throw PairingException("Pairing cancelled before the code was entered")

        _state.value = SessionState.Pairing(receiver)
        val setup = PairSetup(
            client,
            hkpVersion = hkp,
            screenCaptureAcl = protocol == PairingProtocol.HAP_SCREEN_CAPTURE,
        )
        setup.begin()
        val credentials = setup.complete(pin.trim())

        val keys = PairVerify(
            client,
            credentials,
            protocol,
            mixStreamKey = protocol.usesPdMixing || activeFeatures.supportsCoreUtilsPairing,
        ).verify()
        client.enableEncryption(keys)
        credentialStore.save(receiver.stableId, credentials, receiver.name)
        activeCredentials = credentials
        Log.i(TAG, "Paired with ${receiver.name} ($protocol) and stored credentials")
        return keys
    }

    private class ReceiverProbe(
        val statusFlags: Long?,
        val features: Long?,
        val publicKey: ByteArray?,
        val sourceVersion: String?,
        val deviceId: String?,
        val plist: PlistValue.Dict,
    )

    private suspend fun loadReceiverInfo(client: RtspClient): ReceiverProbe? {
        val info = try {
            fetchReceiverInfo(client)
        } catch (e: RtspException) {
            if (e is DigestRejectedException) throw e
            Log.d(TAG, "GET /info unavailable", e)
            null
        }
        receiverInfo = info?.plist
        activeFeatures = FeatureFlags(receiver.features.raw or (info?.features ?: 0L))
        activeSourceVersion = info?.sourceVersion ?: receiver.sourceVersion
        return info
    }

    /**
     * GET /info, the same probe doubletake runs before pairing. It reports the
     * status flags that select the pairing path and, for the raw protocol, the
     * receiver's long-term Ed25519 key.
     */
    private suspend fun fetchReceiverInfo(client: RtspClient): ReceiverProbe {
        val response = client.send(
            RtspRequest(
                "GET",
                "/info",
                headers = mapOf("Content-Type" to "application/x-apple-binary-plist"),
            ),
        )
        if (!response.isSuccess) {
            throw RtspException("GET /info returned ${response.statusCode} ${response.reason}")
        }
        val dict = runCatching { BinaryPlistReader.read(response.body).asDict() }.getOrNull()
            ?: throw RtspException("GET /info body was not a plist dictionary")
        Log.i(
            TAG,
            "[INFO] keys=${dict.entries.keys}\n" +
                "[INFO] features=${dict["features"]?.asLong()} " +
                "statusFlags=${dict["statusFlags"]?.asLong()} " +
                "volumeControlType=${dict["volumeControlType"]?.asLong()} " +
                "audioLatencies=${dict["audioLatencies"]}\n" +
                "[INFO] displays=${dict["displays"]}",
        )
        return ReceiverProbe(
            statusFlags = dict["statusFlags"]?.asLong(),
            features = dict["features"]?.asLong(),
            publicKey = dict["pk"]?.asData(),
            sourceVersion = dict["sourceVersion"]?.asString(),
            deviceId = (dict["deviceID"] ?: dict["deviceid"]).asString(),
            plist = dict,
        )
    }

    /**
     * Runs FairPlay when the receiver supports it. Receivers without feature
     * bit 14 (Samsung/LG TVs) have no `/fp-setup` at all; their media keys
     * come from the encrypted pair-verify session instead.
     */
    private suspend fun fairPlayOrNull(client: RtspClient, hasCoreUtilsMedia: Boolean): FairPlayKeys? {
        if (hasCoreUtilsMedia && !activeFeatures.supportsFairPlaySap) {
            Log.i(
                TAG,
                "[FAIRPLAY] feature bit 14 is clear; skipping /fp-setup " +
                    "(features=0x%X)".format(activeFeatures.raw),
            )
            return null
        }
        return try {
            doFairPlay(client)
        } catch (e: RtspException) {
            if (!hasCoreUtilsMedia || e.statusCode != 404) throw e
            // Some authenticated CoreUtils receivers advertise this endpoint
            // but explicitly report it absent.
            Log.w(TAG, "[FAIRPLAY] unavailable (${e.message}); continuing without FairPlay")
            null
        }
    }

    /**
     * Runs the real FairPlay SAP v3 handshake (doubletake FairPlaySetup).
     *
     * Round trips on `POST /fp-setup`: the fixed FPLY m1, the receiver's m2
     * naming the mode, and our m3 carrying the local SAP plus the white-box
     * exchange tail. The receiver validates the record structure — the old
     * random-keymsg shortcut is answered with 403. The stream key it will
     * unwrap from the SETUP's `ekey` is the raw key we chose, mixed with the
     * pair-verify secret when the pairing carried X-Apple-PD.
     */
    private suspend fun doFairPlay(client: RtspClient): FairPlayKeys {
        val random = SecureRandom()
        val fpsap = FpsapSession(random)

        val m2 = client.send(octetStream("/fp-setup", fpsap.message1().toUByteByteArray(), et = true))
            .requireSuccess("fp-setup (setup)")
        Log.i(TAG, "[FAIRPLAY] m1/m2 complete (${m2.body.size}B reply)")
        val m3 = fpsap.exchangeM3(m2.body.toUByteInts())
        val m4 = client.send(octetStream("/fp-setup", m3.toUByteByteArray(), et = true))
            .requireSuccess("fp-setup (handshake)")
        fpsap.confirmM4(m4.body.toUByteInts())
        Log.i(TAG, "[FAIRPLAY] SAP v3 handshake verified")

        val eiv = ByteArray(16).also(random::nextBytes)
        val aeskey = ByteArray(16).also(random::nextBytes)
        val ekey = fpsap.wrapKey(aeskey)
        return FairPlayKeys(aeskey = aeskey, eiv = eiv, ekey = ekey)
    }

    /** Legacy UxPlay-form SETUP sequence: root ekey/eiv, media streams, RECORD. */
    private suspend fun setupLegacySession(
        client: RtspClient,
        deviceId: String,
        timing: TimingServer,
        fairPlay: FairPlayKeys,
        width: Int,
        height: Int,
        frameRate: Int,
        videoEnabled: Boolean,
    ): MirrorStream? {
        val streamConnectionId = Random.nextLong(1, Long.MAX_VALUE)
        val sessionResponse = sendAuthorized(
            client,
            SetupRequests.sessionSetup(
                deviceId = deviceId,
                sessionUuid = sessionUuid,
                clientName = clientName,
                timingPort = timing.port,
                eiv = fairPlay.eiv,
                ekey = fairPlay.ekey,
            ),
        ).requireSuccess("SETUP (session)")
        timing.probeAdvertisedPort(receiver.address, sessionResponse)

        val videoStream = if (videoEnabled) {
            setupLegacyVideo(client, deviceId, timing, streamConnectionId, width, height, frameRate, fairPlay)
        } else {
            null
        }
        setUpAudio(client, deviceId, streamConnectionId, fairPlay, timing)
        if (!videoEnabled && audioStream == null) throw RtspException("Receiver accepted no mirror audio stream")
        sendAuthorized(client, SetupRequests.record(deviceId, sessionUuid)).requireSuccess("RECORD")
        return videoStream
    }

    private suspend fun setupLegacyVideo(
        client: RtspClient,
        deviceId: String,
        timing: TimingServer,
        streamConnectionId: Long,
        width: Int,
        height: Int,
        frameRate: Int,
        fairPlay: FairPlayKeys,
    ): MirrorStream {
        val streamResponse = sendAuthorized(
            client,
            SetupRequests.videoStreamSetup(
                deviceId = deviceId,
                sessionUuid = sessionUuid,
                streamConnectionId = streamConnectionId,
                width = width,
                height = height,
                frameRate = frameRate,
            ),
        ).requireSuccess("SETUP (stream)")
        timing.probeAdvertisedPort(receiver.address, streamResponse)

        val dataPort = parseDataPort(streamResponse)
            ?: throw RtspException("SETUP reply carried no dataPort; cannot open the video channel")
        Log.i(TAG, "Resolved dataPort = $dataPort (streamConnectionId=$streamConnectionId)")

        val streamKey = streamMasterKey(fairPlay)
        return MirrorStream(
            address = receiver.address,
            port = dataPort,
            cipher = buildCipher(streamConnectionId, streamKey),
            clock = clock,
        )
    }

    /**
     * Negotiates the audio stream and opens its socket.
     *
     * The control port has to be listening before SETUP announces it, because
     * the receiver may start sending resend requests as soon as it replies.
     */
    private suspend fun setUpAudio(
        client: RtspClient,
        deviceId: String,
        streamConnectionId: Long,
        fairPlay: FairPlayKeys,
        timing: TimingServer,
    ) {
        runCatching {
            val control = AudioControlServer().also { it.start() }
            audioControl = control

            val response = sendAuthorized(
                client,
                SetupRequests.audioStreamSetup(
                    deviceId = deviceId,
                    sessionUuid = sessionUuid,
                    streamConnectionId = streamConnectionId,
                    controlPort = control.port,
                ),
            ).requireSuccess("SETUP (audio)")
            timing.probeAdvertisedPort(receiver.address, response)

            val audioPort = parseDataPort(response)
                ?: throw RtspException("Audio SETUP reply carried no dataPort")
            // The receiver's control port carries our 0xd4 clock sync; without
            // it UxPlay-class receivers drop every audio frame as stale.
            val receiverControlPort = parseControlPort(response) ?: 0

            // Same stream key as video, but CBC with the eiv we sent in SETUP.
            // The legacy stream is AAC-ELD — 480-sample frames (see SetupRequests).
            val stream = AudioStream(
                address = receiver.address,
                port = audioPort,
                cipher = AudioCipher(streamMasterKey(fairPlay), fairPlay.eiv),
                samplesPerFrame = MirrorAudioCodec.AAC_ELD.samplesPerFrame.toLong(),
                remoteControlPort = receiverControlPort,
                clock = clock,
            )
            stream.connect()
            // Resend requests arrive on the control channel; the stream answers
            // them from its own packet cache on the same socket it sends with.
            control.onResend = { startSeq, count -> stream.resend(startSeq, count) }
            audioStream = stream
            Log.i(TAG, "Audio channel up: UDP $audioPort, control ${control.port}")
        }.onFailure { error ->
            Log.w(TAG, "Audio stream unavailable; continuing without sound", error)
            runCatching { audioControl?.close() }
            audioControl = null
            audioStream = null
        }
    }

    /**
     * Keeps the receiver from declaring us offline.
     *
     * UxPlay wants `POST /feedback` every two seconds once RECORD has gone out,
     * and tears the session down after 15 seconds of silence. This runs on the
     * RTSP control connection, whose own mutex serialises it against any other
     * request in flight. A failure here is not fatal on its own — the receiver
     * decides when to give up — so it is logged and retried on the next tick.
     */
    private fun startFeedbackLoop(client: RtspClient) {
        feedbackJob?.cancel()
        feedbackJob = scope.launch {
            // A dead receiver times out the feedback POST repeatedly; two
            // consecutive failures mean it is gone (the RTSP read timeout is
            // 15 s, so this adds at most ~30 s of grace before declaring it).
            var feedbackFailures = 0
            while (isActive && client.isConnected) {
                delay(FEEDBACK_INTERVAL_MS)
                if (!isActive || !client.isConnected) break
                // Modern sessions also carry the data-channel keepalive the
                // reference sends every second (doubletake dataHeartbeatLoop).
                // A receiver that stopped mirroring resets this TCP channel; the
                // write then throws within a tick or two. That must end the
                // session gracefully — an unguarded throw here kills the whole
                // process, which is exactly what it used to do.
                runCatching { stream?.sendHeartbeat() }
                    .onFailure { error ->
                        Log.w(TAG, "Data channel heartbeat failed; receiver is gone", error)
                        onConnectionLost?.invoke(error)
                        return@launch
                    }
                runCatching { client.send(SetupRequests.feedback()) }
                    .onFailure { error ->
                        feedbackFailures++
                        if (feedbackFailures >= 2) {
                            Log.w(TAG, "Feedback failed twice; receiver is gone", error)
                            onConnectionLost?.invoke(error)
                            return@launch
                        }
                        Log.w(TAG, "Feedback request failed ($feedbackFailures)", error)
                    }
                    .onSuccess { feedbackFailures = 0 }
            }
        }
    }

    private fun octetStream(uri: String, body: ByteArray, et: Boolean = false): RtspRequest = RtspRequest(
        method = "POST",
        uri = uri,
        headers = buildMap {
            put("Content-Type", CONTENT_TYPE_OCTET_STREAM)
            // Encryption type 32 = FairPlay SAP; the receiver 403s fp-setup without it.
            if (et) put("X-Apple-ET", "32")
        },
        body = body,
    )

    private fun ByteArray.toUByteInts(): IntArray = IntArray(size) { this[it].toInt() and 0xFF }

    private fun IntArray.toUByteByteArray(): ByteArray = ByteArray(size) { this[it].toByte() }

    /**
     * Builds the AES-128-CTR payload cipher.
     *
     * The receiver derives the stream key from the FairPlay-decrypted audio key
     * (the `ekey` in the first SETUP) with the key material from our m3.
     */
    private fun buildCipher(streamConnectionId: Long, audioKey: ByteArray): StreamCipher =
        StreamCipher.forAudioKey(audioKey, streamConnectionId)

    /**
     * The FairPlay stream master key: the raw key for unmixed pairings, or
     * `SHA-512(fpKey || ecdh_secret)[:16]` when pair-verify carried
     * X-Apple-PD: 1 (doubletake deriveStreamMasterKey). Raw pairings mix only
     * when the receiver does not advertise feature bit 27.
     */
    private fun streamMasterKey(fairPlay: FairPlayKeys): ByteArray {
        val credentials = activeCredentials
        val mixSecret = when {
            credentials?.protocol == PairingProtocol.RAW ->
                rawSharedSecret?.takeIf { !receiver.features.supportsLegacyPairing }

            credentials?.protocol?.usesPdMixing == true -> sessionKeys?.sharedSecret

            else -> null
        } ?: return fairPlay.aeskey

        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(fairPlay.aeskey)
        digest.update(mixSecret)
        return digest.digest().copyOf(FAIRPLAY_KEY_BYTES)
    }

    private fun parseDataPort(response: RtspResponse): Int? {
        if (response.body.isEmpty()) {
            Log.w(TAG, "SETUP reply had an empty body; headers=${response.headers}")
            return null
        }
        Log.d(TAG, "SETUP reply body (${response.body.size} bytes): ${response.body.toHex()}")
        val plist = runCatching { BinaryPlistReader.read(response.body) }
            .onFailure { Log.w(TAG, "SETUP reply was not a readable plist", it) }
            .getOrNull() ?: return null

        val root = plist.asDict()
        Log.d(TAG, "Parsed SETUP reply keys: ${root?.entries?.keys ?: "<not a dict>"}")
        val streams = root?.get("streams").asArray()
            ?: run {
                Log.w(TAG, "No 'streams' array in SETUP reply")
                return null
            }
        val first = streams.firstOrNull().asDict()
            ?: run {
                Log.w(TAG, "Streams array was empty")
                return null
            }
        Log.d(TAG, "First stream keys: ${first.entries.keys}, dataPort=${first["dataPort"].asInt()}")
        return first["dataPort"].asInt() ?: first["port"].asInt()
    }

    /** The receiver's audio control port from the type-96 SETUP reply, if any. */
    private fun parseControlPort(response: RtspResponse): Int? {
        val plist = runCatching { BinaryPlistReader.read(response.body) }.getOrNull() ?: return null
        val stream = plist.asDict()?.get("streams").asArray()?.firstOrNull().asDict() ?: return null
        return stream["controlPort"].asInt()
    }

    /**
     * Recomputes the send rate from the bytes moved since the last call.
     *
     * A rate says something a running total does not: whether the link is
     * keeping up right now. Audio counts toward it too, since both streams
     * share the same Wi-Fi.
     */
    fun refreshStatistics() {
        val current = _state.value
        if (current !is SessionState.Mirroring && current !is SessionState.StreamingAudio) return
        // Sound-only sessions have no video channel; a video-only session has no
        // audio. Missing pieces count as zero rather than skipping the tick.
        val videoBytes = stream?.statistics?.bytes ?: 0L
        val audioBytes = (audioStream?.statistics?.bytes ?: 0L) + (modernAudio?.statistics?.bytes ?: 0L)
        val totalBytes = videoBytes + audioBytes
        val now = System.nanoTime()

        val previousBytes = lastStatsBytes
        val previousAt = lastStatsAt
        lastStatsBytes = totalBytes
        lastStatsAt = now

        // First tick has no interval to divide by.
        if (previousAt == 0L) return
        val elapsedNanos = now - previousAt
        if (elapsedNanos <= 0) return

        val bits = (totalBytes - previousBytes) * 8
        val kilobitsPerSecond = bits * NANOS_PER_SECOND / elapsedNanos / 1000
        _state.value = when (current) {
            is SessionState.Mirroring -> current.copy(kilobitsPerSecond = kilobitsPerSecond)
            is SessionState.StreamingAudio -> current.copy(kilobitsPerSecond = kilobitsPerSecond)
            else -> current
        }

        // doubletake-style periodic sender report, one per stats window.
        Log.i(
            TAG,
            "[TX] video=%s frames=%d audio=%s packets=%d total=%.2f Mbps".format(
                formatKbps((videoBytes - lastVideoBytes) * 8 * NANOS_PER_SECOND / elapsedNanos / 1000),
                stream?.statistics?.frames ?: 0,
                formatKbps((audioBytes - lastAudioBytes) * 8 * NANOS_PER_SECOND / elapsedNanos / 1000),
                audioStream?.statistics?.packets ?: 0L,
                kilobitsPerSecond / 1000.0,
            ),
        )
        lastVideoBytes = videoBytes
        lastAudioBytes = audioBytes
    }

    fun updateVideoFormat(width: Int, height: Int, frameRate: Int) {
        val current = _state.value as? SessionState.Mirroring ?: return
        _state.compareAndSet(current, current.copy(width = width, height = height, frameRate = frameRate))
    }

    private var lastVideoBytes = 0L
    private var lastAudioBytes = 0L

    private fun formatKbps(kbps: Long): String = if (kbps >= 10_000) "%.1f Mbps".format(kbps / 1000.0) else "$kbps kbps"

    override fun close() {
        // Stop the heartbeat before TEARDOWN so it cannot race the closing socket.
        feedbackJob?.cancel()
        feedbackJob = null
        val client = rtsp
        val deviceId = receiver.deviceId ?: sessionUuid
        val mode = teardownMode ?: if (legacyHapSession) TeardownMode.NONE else TeardownMode.AUDIO_URI
        val teardown: RtspRequest? = when (mode) {
            TeardownMode.NONE -> null
            TeardownMode.SESSION_URI -> SetupRequests.teardown(deviceId, sessionUuid)
            TeardownMode.HOST_SESSION_URI -> RtspRequest(
                "TEARDOWN",
                "rtsp://${receiver.address.hostAddress}:${receiver.port}/$sessionUuid",
                headers = mapOf("Session" to sessionUuid),
            )
            TeardownMode.AUDIO_URI_NO_SESSION, TeardownMode.AUDIO_URI_NO_SESSION_READ -> RtspRequest(
                "TEARDOWN",
                modernControlUri.ifEmpty { "rtsp://$deviceId/$sessionUuid" },
            )
            TeardownMode.AUDIO_URI, TeardownMode.AUDIO_URI_READ ->
                if (modernControlUri.isNotEmpty()) {
                    RtspRequest("TEARDOWN", modernControlUri, headers = mapOf("Session" to sessionUuid))
                } else {
                    SetupRequests.teardown(deviceId, sessionUuid)
                }
        }
        val readTeardownReply = mode == TeardownMode.AUDIO_URI_READ ||
            mode == TeardownMode.AUDIO_URI_NO_SESSION_READ
        if (teardown == null) {
            trace("TEARDOWN skipped (mode=$mode, session=$sessionUuid)")
        } else if (client?.isConnected == true) {
            if (readTeardownReply) {
                val reply = runBlocking {
                    withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) {
                        runCatching { client.sendWithReadTimeout(teardown, TEARDOWN_TIMEOUT_MS.toInt()) }
                            .getOrNull()
                    }
                }
                trace(
                    "TEARDOWN read -> ${teardown.uri} reply=${reply?.statusCode ?: "none/timeout"} " +
                        "(session=$sessionUuid)",
                )
            } else {
                // Fire-and-forget: reading the response would block the caller (the
                // main service thread) for up to the read timeout on receivers that
                // just walked away. The receiver also tears down when we close.
                runCatching { client.writeOnly(teardown) }
                    .onFailure { Log.d(TAG, "TEARDOWN did not complete", it) }
                trace("TEARDOWN write-only -> ${teardown.uri} (session=$sessionUuid)")
            }
        }
        runCatching { modernSetup?.eventChannel?.close() }
        runCatching { eventChannel?.close() }
        runCatching { stream?.close() }
        runCatching { audioStream?.close() }
        runCatching { modernAudio?.close() }
        runCatching { audioControl?.close() }
        runCatching { client?.close() }
        runCatching { timingServer?.close() }
        stream = null
        audioStream = null
        modernAudio = null
        eventChannel = null
        audioControl = null
        rtsp = null
        sessionKeys = null
        timingServer = null
        scope.cancel()
        if (_state.value !is SessionState.Failed) _state.value = SessionState.Idle
    }

    /**
     * Sends [request] with whatever Digest authorization the control connection
     * has already established. Password-protected receivers challenge the very
     * first request; [RtspClient] answers it and stamps the cached nonce onto
     * everything that follows.
     */
    private suspend fun sendAuthorized(client: RtspClient, request: RtspRequest): RtspResponse = client.send(request)

    /**
     * The Digest credential: the stored password first, then a fresh dialog
     * answer (kept for next time). Null means the user dismissed the prompt.
     */
    private suspend fun resolvePassword(): String =
        runCatching { credentialStore.loadPassword(receiver.stableId) }.getOrNull()
            ?: passwordProvider?.requestPassword()?.also { entered ->
                runCatching { credentialStore.savePassword(receiver.stableId, entered) }
            }
            ?: throw PasswordRequiredException(receiver)

    private fun RtspResponse.requireSuccess(what: String): RtspResponse {
        if (!isSuccess) {
            throw RtspException("$what failed: $statusCode $reason", statusCode)
        }
        return this
    }

    private companion object {
        const val TAG = "MirrorSession"
        const val CONTENT_TYPE_OCTET_STREAM = "application/octet-stream"

        /**
         * /info statusFlags bit 7: a playback password is configured — for
         * modern receivers it answers Digest challenges only, never SRP.
         */
        const val STATUS_FLAG_PASSWORD = 1L shl 7

        /** /info statusFlags bit 9: the receiver displays a one-time code for pairing. */
        const val STATUS_FLAG_PIN_PAIRING = 1L shl 9

        const val FAIRPLAY_KEY_BYTES = 16

        /** UxPlay expects feedback every two seconds and gives up after 15. */
        const val FEEDBACK_INTERVAL_MS = 2_000L

        /** Cap for reading a TEARDOWN reply before closing the socket. */
        const val TEARDOWN_TIMEOUT_MS = 1_200L

        const val MUTED_VOLUME_DB = -144.0
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

/** Result of the FairPlay handshake: the shared AES key plus the wrapped form. */
internal class FairPlayKeys(val aeskey: ByteArray, val eiv: ByteArray, val ekey: ByteArray)

/**
 * Which TEARDOWN (if any) [MirrorSession.close] sends. Default is the URI the
 * receiver's session was created on ([AUDIO_URI]); the other modes exist so the
 * live reconnect probe can find out which close sequence leaves LG's AirPlay
 * receiver armed for the next connection.
 */
internal enum class TeardownMode {
    AUDIO_URI,
    AUDIO_URI_READ,
    AUDIO_URI_NO_SESSION,
    AUDIO_URI_NO_SESSION_READ,
    SESSION_URI,
    HOST_SESSION_URI,
    NONE,
}

/** Convenience accessor used while reading receiver capability plists. */
internal fun PlistValue?.dictValue(key: String): PlistValue? = asDict()?.get(key)

/**
 * LG's event-channel volume command:
 * `{volume: 0..1, isMuted: Bool, type: "sendMediaRemoteCommand", value: "dvlc"}`.
 * Returns TV master volume 0..100, or null when the command carries no volume.
 */
internal fun receiverVolumeEventPercent(command: PlistValue.Dict): Int? {
    val fraction = command["volume"].asDouble() ?: return null
    if (!fraction.isFinite()) return null
    if (command["isMuted"].asBool() == true) return 0
    return (fraction.coerceIn(0.0, 1.0) * 100.0).roundToInt().coerceIn(0, 100)
}

/** Hex dump for tracing binary bodies in the log. */
internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) sb.append("0123456789ABCDEF"[b.toInt() shr 4 and 0xF]).append("0123456789ABCDEF"[b.toInt() and 0xF])
    return sb.toString()
}
