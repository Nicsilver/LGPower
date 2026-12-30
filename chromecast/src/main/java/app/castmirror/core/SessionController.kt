package app.castmirror.core

import app.castmirror.core.cast.channel.CastChannel
import app.castmirror.core.cast.channel.CastChannelListener
import app.castmirror.core.cast.channel.ConnectParams
import app.castmirror.core.cast.channel.Namespaces
import app.castmirror.core.cast.channel.ReceiverMessageTypes
import app.castmirror.core.cast.channel.ReceiverStatus
import app.castmirror.core.cast.channel.ReceiverVolume
import app.castmirror.core.cast.channel.TlsCastSocket
import app.castmirror.core.cast.channel.responseType
import app.castmirror.core.cast.streaming.DatagramUdpTransport
import app.castmirror.core.cast.streaming.EncodedFrame
import app.castmirror.core.cast.streaming.EnqueueResult
import app.castmirror.core.cast.streaming.FrameSource
import app.castmirror.core.cast.streaming.Sender
import app.castmirror.core.cast.streaming.SenderPacketRouter
import app.castmirror.core.cast.streaming.UdpTransport
import app.castmirror.core.cast.streaming.messages.Answer
import app.castmirror.core.cast.streaming.messages.AnswerResult
import app.castmirror.core.cast.streaming.messages.AudioOfferStream
import app.castmirror.core.cast.streaming.messages.Offer
import app.castmirror.core.cast.streaming.messages.OfferBuilder
import app.castmirror.core.cast.streaming.messages.OfferProfile
import app.castmirror.core.cast.streaming.messages.OfferStream
import app.castmirror.core.cast.streaming.messages.ReceiverCapabilities
import app.castmirror.core.cast.streaming.messages.Resolution
import app.castmirror.core.cast.streaming.messages.SessionMessenger
import app.castmirror.core.cast.streaming.messages.VideoOfferStream
import app.castmirror.core.cast.streaming.messages.StreamType
import app.castmirror.core.util.Json
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The states a mirroring session moves through. */
enum class SessionState {
    /** Nothing started yet. */
    IDLE,

    /** TCP/TLS connect and platform virtual connection setup. */
    CONNECTING,

    /** Control channel is up; app availability is being probed. */
    CONNECTED,

    /** A `LAUNCH` is outstanding. */
    LAUNCHING,

    /** The app is running and OFFER/ANSWER is in progress. */
    NEGOTIATING,

    /** RTP is flowing. */
    STREAMING,

    /** Teardown is in progress. */
    STOPPING,

    /** The session ended cleanly. */
    TERMINATED,

    /** The session ended with an error; see [SessionController.failure]. */
    FAILED,
}

/** Everything that went wrong, with the state it went wrong in. */
class SessionException(
    val state: SessionState,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Startup-phase timings for one session, in milliseconds.
 *
 * The relative milestones ([connectMs], [launchMs], [negotiateMs], [streamingMs],
 * [firstFeedbackMs]) are measured from the start of [SessionController.start]; the request
 * durations ([availabilityProbeMs], [launchRequestMs], [negotiateRequestMs]) are elapsed times of
 * that specific round trip. A milestone is `-1` when it did not happen.
 *
 * [launchMs] ends when the app's `transportId` is known, [negotiateMs] when OFFER/ANSWER completes
 * and media streams are built, [streamingMs] when the capture pumps are running. The back-pressure
 * fields count pump stalls while a sender was at its in-flight budget.
 */
data class StartupTiming(
    val connectMs: Long,
    val availabilityProbeMs: Long,
    val launchRequestMs: Long,
    val launchMs: Long,
    val negotiateRequestMs: Long,
    val negotiateMs: Long,
    val streamingMs: Long,
    val firstFeedbackMs: Long,
    val backpressureStalls: Long,
    val backpressureWaitMs: Long,
    val feedbackCount: Long,
)

/**
 * Decides whether to retry a session with the Android-TV RTP payload-type quirk values
 * (audio PT 127 / video PT 96).
 *
 * SPEC-UNVERIFIED: which receiver firmwares still need these is unknown (openscreen TODO,
 * issuetracker.google.com/184438154). The spec's heuristic, implemented by
 * [DefaultPayloadTypeFallbackPolicy]: if the ANSWER was fine but no RTCP arrives within ~2 s of
 * sending RTP, retry with the quirk values.
 */
interface PayloadTypeFallbackPolicy {
    /** How long to wait for the first inbound RTCP before deciding. */
    val probeWindowMs: Long

    /** @param attempt 0 for the first negotiation, 1 after one retry, ...; @param rtcpReceived whether RTCP arrived within [probeWindowMs]. */
    fun shouldRetryWithAndroidTvPayloadTypes(attempt: Int, rtcpReceived: Boolean): Boolean
}

/** The spec's default: one retry, if no RTCP arrived within 2 seconds. */
class DefaultPayloadTypeFallbackPolicy(
    override val probeWindowMs: Long = 2_000,
) : PayloadTypeFallbackPolicy {
    override fun shouldRetryWithAndroidTvPayloadTypes(attempt: Int, rtcpReceived: Boolean): Boolean =
        attempt == 0 && !rtcpReceived
}

/** One rung of the launch ladder: an app id paired with the OFFER dialect it expects. */
data class LaunchRung(val appId: String, val profile: OfferProfile)

/**
 * Tunables for a mirroring session.
 *
 * Codec/resolution/timing knobs default to `null`, taking values from the profile of whichever
 * launch rung succeeds; setting one pins it across rungs.
 *
 * @property launchLadder rungs to try, most-preferred first: GMS (`674A0243` with the GMS OFFER
 *   dialect) then the Chrome/openscreen pairing as a safety net. GMS has **no** fallback (it
 *   launches exactly one app id), so reaching rung 2 is worth logging.
 * @property probeAppAvailability send `GET_APP_AVAILABILITY` before launching and skip ids the
 *   receiver reports unavailable. GMS does not probe; off by default. A single-rung ladder never
 *   probes, since it cannot change which app is launched.
 * @property requestCapabilities send `GET_CAPABILITIES` after connecting to the app. GMS never
 *   sends it; informative only, **never** pick a mirroring codec from the response.
 * @property videoCodecs video codecs to offer, most-preferred first; `null` uses the profile's.
 * @property audioCodecs audio codecs to offer; `null` means **video only**. System-audio capture
 *   needs privileged routes (`REMOTE_SUBMIX`/`CAPTURE_AUDIO_OUTPUT`, `AudioPolicy`/
 *   `MODIFY_AUDIO_ROUTING`), so video-only is the default; the audio stream disappears and video
 *   moves to index 0, leaving every other OFFER field identical.
 * @property receiverRtcpDscp DSCP to request, or `null` to omit. All streams must share one value;
 *   GMS omits the key to avoid the "Mixed DSCP values" rejection.
 * @property fallbackPolicy Android-TV payload-type retry strategy; only applies to profiles that
 *   do not already use the quirk payload types (never GMS).
 * @property legacyTls enable old ciphers/TLSv1 for 2013-era receivers.
 * @property mediaTimeoutMs tear down after this long with no inbound RTCP once RTP flows; `0`
 *   disables. A receiver that answered the OFFER but never sends RTCP is not receiving media
 *   (AP client isolation, firewalled UDP, rejected payload type), and without the timeout the
 *   session sits in [SessionState.STREAMING] forever in front of a black screen.
 */
data class SessionConfig(
    val launchLadder: List<LaunchRung> = DEFAULT_LAUNCH_LADDER,
    val probeAppAvailability: Boolean = false,
    val requestCapabilities: Boolean = false,
    val videoCodecs: List<String>? = null,
    val audioCodecs: List<String>? = null,
    val resolutions: List<Resolution>? = null,
    val maxFrameRate: String? = null,
    val maxBitRate: Int? = null,
    val audioBitRate: Int? = null,
    val targetDelayMs: Int? = null,
    val receiverRtcpDscp: Int? = null,
    val receiverRtcpEventLog: Boolean? = null,
    val connectParams: ConnectParams = ConnectParams.gms(),
    val fallbackPolicy: PayloadTypeFallbackPolicy = DefaultPayloadTypeFallbackPolicy(),
    val legacyTls: Boolean = false,
    val mediaTimeoutMs: Long = StreamingConstants.MEDIA_TIMEOUT_MS,
) {
    companion object {
        /** GMS's app id and dialect first, the Chrome/openscreen pairing as a fallback rung. */
        val DEFAULT_LAUNCH_LADDER = listOf(
            LaunchRung(CastAppIds.ANDROID_MIRRORING_AUDIO_VIDEO, OfferProfile.GMS_SYSTEM_MIRRORING),
            LaunchRung(CastAppIds.CAST_STREAMING_AUDIO_VIDEO, OfferProfile.OPENSCREEN_CHROME),
        )

        /** Ladder for an audio-only Cast device (`ca & 0x01 == 0`). */
        val AUDIO_ONLY_LAUNCH_LADDER = listOf(
            LaunchRung(CastAppIds.ANDROID_MIRRORING_AUDIO_ONLY, OfferProfile.GMS_SYSTEM_MIRRORING),
            LaunchRung(CastAppIds.CAST_STREAMING_AUDIO_ONLY, OfferProfile.OPENSCREEN_CHROME),
        )
    }
}

/**
 * One negotiated stream: the OFFER stream the receiver accepted, paired with its receiver SSRC.
 */
class NegotiatedStream(
    val offerStream: OfferStream,
    val receiverSsrc: Long,
    val sender: Sender,
    /** The dialect this stream was offered in. */
    val profile: OfferProfile = OfferProfile.DEFAULT,
    /**
     * Resolution to encode at: the offered resolution unless the receiver's `display.dimensions`
     * was smaller in **both** axes, in which case GMS's rule replaces it. `null` for audio.
     */
    val effectiveResolution: Resolution? = null,
) {
    /** True for the audio stream. */
    val isAudio: Boolean get() = offerStream.common.type == StreamType.AUDIO_SOURCE

    /** The negotiated codec name. */
    val codecName: String get() = offerStream.common.codecName

    /** The stream's RTP timebase: 90000 for video, the sample rate for audio. */
    val rtpTimebase: Int get() = offerStream.common.rtpTimebase

    /** The OFFER index the receiver accepted this stream under. */
    val index: Int get() = offerStream.common.index
}

/** Observes session progress. */
interface SessionListener {
    /** The session moved from [from] to [to]. */
    fun onStateChanged(from: SessionState, to: SessionState) {}

    /** The receiver's app is running; [status] names its `transportId` and `sessionId`. */
    fun onApplicationLaunched(appId: String, status: ReceiverStatus) {}

    /** Negotiation succeeded. */
    fun onNegotiated(answer: Answer, streams: List<NegotiatedStream>) {}

    /** First inbound RTCP feedback arrived [delayMs] after streaming began. */
    fun onFirstRtcp(delayMs: Long) {}

    /** `GET_CAPABILITIES` returned. */
    fun onCapabilities(capabilities: ReceiverCapabilities) {}

    /** The receiver reported its volume (initial status, a push, or a SET_VOLUME reply). */
    fun onReceiverVolume(volume: ReceiverVolume) {}

    /** The session ended; [cause] is `null` for a clean stop. */
    fun onEnded(cause: Throwable?) {}
}

/**
 * Orchestrates a full mirroring session: discovery result in, pixels out.
 *
 * ```
 * TLS connect -> CONNECT (sender-0 -> receiver-0)
 *             -> [GET_APP_AVAILABILITY]
 *             -> LAUNCH <appId> -> RECEIVER_STATUS -> transportId, sessionId
 *             -> CONNECT (sender-XXXX -> transportId)     <- the step everyone forgets
 *             -> [GET_CAPABILITIES]
 *             -> OFFER -> ANSWER -> udpPort, sendIndexes, ssrcs
 *             -> RTP/RTCP over UDP
 *             -> STOP + CLOSE
 * ```
 *
 * Android-free: sockets are injected, so the flow is exercisable in memory.
 *
 * @param frameSourceProvider builds the encoder-backed frame source for a negotiated stream. It
 *   is called again after renegotiation, so implementations must restart from frame id 0.
 * @param channelProvider builds the control channel; @param udpProvider the media transport
 *   (both overridden in tests).
 */
class SessionController(
    val host: String,
    val port: Int = TlsCastSocket.DEFAULT_PORT,
    val config: SessionConfig = SessionConfig(),
    private val frameSourceProvider: (NegotiatedStream) -> FrameSource,
    private val channelProvider: (String, Int) -> CastChannel = { h, p ->
        CastChannel(
            TlsCastSocket.connect(h, p, legacyCiphers = config.legacyTls),
            connectParams = config.connectParams,
        )
    },
    private val udpProvider: (String, Int) -> UdpTransport = { h, p -> DatagramUdpTransport(h, p) },
) : AutoCloseable {

    private val listeners = CopyOnWriteArrayList<SessionListener>()
    private val stopped = AtomicBoolean(false)

    /** The current state. */
    @Volatile
    var state: SessionState = SessionState.IDLE
        private set

    /** The error that ended the session, if any. */
    @Volatile
    var failure: Throwable? = null
        private set

    /** The app id that was successfully launched. */
    @Volatile
    var launchedAppId: String? = null
        private set

    /** The OFFER dialect paired with [launchedAppId]. */
    @Volatile
    var activeProfile: OfferProfile = OfferProfile.DEFAULT
        private set

    /** The `sessionId` from `RECEIVER_STATUS`, used for `STOP`. */
    @Volatile
    var sessionId: String? = null
        private set

    /** The app's `transportId`, used as the OFFER/ANSWER destination. */
    @Volatile
    var transportId: String? = null
        private set

    /** The most recent ANSWER. */
    @Volatile
    var answer: Answer? = null
        private set

    /** The receiver's current volume, from the latest RECEIVER_STATUS. */
    @Volatile
    var receiverVolume: ReceiverVolume? = null
        private set

    /** The negotiated streams. */
    @Volatile
    var streams: List<NegotiatedStream> = emptyList()
        private set

    /** The media packet router, once negotiation has completed. */
    @Volatile
    var router: SenderPacketRouter? = null
        private set

    /** Monotonic ms at which [start] began, or 0 before it was called. */
    @Volatile
    var startedAtMs: Long = 0L
        private set

    /** Monotonic ms at which the control channel was connected. */
    @Volatile
    var connectedAtMs: Long = 0L
        private set

    /** Duration of the optional `GET_APP_AVAILABILITY` probe, or -1 when it was skipped. */
    @Volatile
    var availabilityProbeMs: Long = -1L
        private set

    /** Duration of the last `LAUNCH` request round trip, or -1 when no launch was attempted. */
    @Volatile
    var launchRequestMs: Long = -1L
        private set

    /** Number of `GET_STATUS` polls made while waiting for a launched app's `transportId`. */
    @Volatile
    var launchStatusPolls: Int = 0
        private set

    /** Monotonic ms at which the receiver app's `transportId` was known. */
    @Volatile
    var launchedAtMs: Long = 0L
        private set

    /** Duration of the last `OFFER`/`ANSWER` request round trip, or -1 before negotiation. */
    @Volatile
    var negotiateRequestMs: Long = -1L
        private set

    /** Monotonic ms at which OFFER/ANSWER completed and the media streams were built. */
    @Volatile
    var negotiatedAtMs: Long = 0L
        private set

    /** Monotonic ms at which capture/encoders were created and all pump threads were running. */
    @Volatile
    var streamingAtMs: Long = 0L
        private set

    /** Monotonic ms of the first parsed inbound RTCP feedback, or 0 before one arrived. */
    @Volatile
    var firstFeedbackAtMs: Long = 0L
        private set

    /** Monotonic ms of the most recent parsed inbound RTCP feedback, or 0 before one arrived. */
    @Volatile
    var lastFeedbackAtMs: Long = 0L
        private set

    /** Number of parsed inbound RTCP feedback datagrams. */
    @Volatile
    var feedbackCount: Long = 0L
        private set

    private val backpressureStallCount = AtomicLong(0L)
    private val backpressureWaitTotalMs = AtomicLong(0L)

    /** Number of times a pump held an encoded frame because its sender had no room (video + audio). */
    val backpressureStalls: Long get() = backpressureStallCount.get()

    /** Total monotonic ms pumps spent waiting for sender room. */
    val backpressureWaitMs: Long get() = backpressureWaitTotalMs.get()

    private var channel: CastChannel? = null
    private var messenger: SessionMessenger? = null
    private var sessionSenderId: String = Namespaces.PLATFORM_SENDER_ID
    private var transport: UdpTransport? = null
    private val pumpThreads = ArrayList<Thread>()
    private val frameSources = ArrayList<FrameSource>()
    private var negotiationAttempt = 0
    private var mediaHost: String = host

    /** Monotonic reading at which RTP started flowing; the media-timeout baseline. */
    @Volatile
    private var streamingSinceMs: Long = 0

    /** Registers a progress listener. */
    fun addListener(l: SessionListener) { listeners.add(l) }

    /**
     * Runs the whole bring-up sequence and starts streaming.
     *
     * Blocks until RTP is flowing (or the session fails). Frame pumping continues on background
     * threads afterwards.
     *
     * @throws SessionException if any step fails.
     */
    fun start() {
        startedAtMs = monotonicMs()
        try {
            connect()
            launch()
            negotiate(activeProfile, androidTvPayloadTypeHack = false)
            startStreaming()
            maybeApplyPayloadTypeFallback()
        } catch (e: Throwable) {
            // stop() tears down media, sends STOP/CLOSE, moves to FAILED and notifies listeners.
            stop(e)
            if (e is SessionException) throw e
            throw SessionException(state, "session failed: ${e.message}", e)
        }
    }

    // ---- phase 1: control channel ----

    private fun connect() {
        transition(SessionState.CONNECTING)
        val ch = channelProvider(host, port)
        channel = ch
        ch.addListener(object : CastChannelListener {
            override fun onReceiverStatus(status: ReceiverStatus) = onReceiverStatusChanged(status)
            override fun onVirtualConnectionClosed(sourceId: String) {
                // A CLOSE from the app's transportId means the receiver ended the session.
                if (sourceId == transportId) stop(SessionException(state, "receiver closed the session"))
            }
            override fun onClosed(cause: Throwable?) {
                if (state == SessionState.STREAMING || state == SessionState.NEGOTIATING) {
                    stop(cause ?: SessionException(state, "control channel closed"))
                }
            }
        })
        ch.start()
        // Virtual connection 1: platform control. Required before LAUNCH/GET_STATUS/STOP.
        ch.openVirtualConnection(Namespaces.PLATFORM_RECEIVER_ID)
        connectedAtMs = monotonicMs()
        transition(SessionState.CONNECTED)
    }

    // ---- phase 2: launch ----

    private fun launch() {
        val ch = channel ?: throw SessionException(state, "no channel")
        transition(SessionState.LAUNCHING)

        var rungs = config.launchLadder
        // A single-rung ladder cannot be narrowed by the probe; skip the extra round trip.
        if (shouldProbeAppAvailability(config)) {
            // Optional diagnostic: skip ids reported unavailable; an empty/unanswered probe
            // changes nothing.
            val probeStart = monotonicMs()
            val availability = runCatching { ch.getAppAvailability(rungs.map { it.appId }) }
                .getOrDefault(emptyMap())
            availabilityProbeMs = monotonicMs() - probeStart
            if (availability.isNotEmpty()) {
                val available = rungs.filter {
                    availability[it.appId]?.equals(ReceiverMessageTypes.APP_AVAILABLE, ignoreCase = true) ?: true
                }
                if (available.isNotEmpty()) rungs = available
            }
        }

        var lastError: Throwable? = null
        for (rung in rungs) {
            val launchStart = monotonicMs()
            val status = try {
                ch.launch(
                    rung.appId,
                    language = rung.profile.launchLanguage,
                    supportedAppTypes = rung.profile.launchSupportedAppTypes,
                ).also { launchRequestMs = monotonicMs() - launchStart }
            } catch (e: Throwable) {
                launchRequestMs = monotonicMs() - launchStart
                // LAUNCH_ERROR{NOT_FOUND}: this device does not know the app id; try the next rung.
                lastError = e
                continue
            }
            // Some receivers answer LAUNCH with a RECEIVER_STATUS taken before the app registers
            // its transportId. Falling through would STOP an app that did launch, so poll first.
            var app = status.applicationFor(rung.appId)
            var polls = 0
            while (app?.transportId == null && polls < LAUNCH_STATUS_POLLS) {
                polls++
                launchStatusPolls++
                try { Thread.sleep(LAUNCH_STATUS_POLL_INTERVAL_MS) } catch (_: InterruptedException) { break }
                app = runCatching { ch.getStatus().applicationFor(rung.appId) }.getOrNull()
            }
            if (app?.transportId == null) {
                lastError = SessionException(state, "RECEIVER_STATUS did not name ${rung.appId} with a transportId")
                continue
            }
            launchedAppId = rung.appId
            activeProfile = rung.profile
            transportId = app.transportId
            sessionId = app.sessionId
            launchedAtMs = monotonicMs()
            listeners.forEach { runCatching { it.onApplicationLaunched(rung.appId, status) } }

            // Virtual connection 2: to the app itself. Without it the receiver drops the OFFER.
            sessionSenderId = CastChannel.uniqueSenderId()
            ch.openVirtualConnection(app.transportId, sessionSenderId)
            messenger = SessionMessenger(
                channel = ch,
                sourceId = sessionSenderId,
                destinationId = app.transportId,
                initialSeqNum = rung.profile.initialSeqNum,
            )
            return
        }
        throw SessionException(
            SessionState.LAUNCHING,
            "could not launch any of ${rungs.map { it.appId }}",
            lastError,
        )
    }

    // ---- phase 3: negotiate ----

    private fun negotiate(profile: OfferProfile, androidTvPayloadTypeHack: Boolean) {
        val m = messenger ?: throw SessionException(state, "no session messenger")
        transition(SessionState.NEGOTIATING)

        if (config.requestCapabilities) {
            m.getCapabilities()?.let { caps -> listeners.forEach { runCatching { it.onCapabilities(caps) } } }
        }

        val offer = OfferBuilder.build(
            profile = profile,
            videoCodecs = config.videoCodecs ?: profile.videoCodecs,
            // null means video-only: audio disappears and video moves to index 0.
            audioCodecs = config.audioCodecs ?: emptyList(),
            resolutions = config.resolutions ?: profile.resolutions,
            maxFrameRate = config.maxFrameRate ?: profile.maxFrameRate,
            maxBitRate = config.maxBitRate ?: profile.maxBitRate,
            audioBitRate = config.audioBitRate ?: profile.audioBitRate,
            targetDelayMs = config.targetDelayMs ?: profile.targetDelayMs,
            androidTvPayloadTypeHack = androidTvPayloadTypeHack,
            receiverRtcpDscp = config.receiverRtcpDscp,
            receiverRtcpEventLog = config.receiverRtcpEventLog ?: profile.receiverRtcpEventLog,
        )

        val offerStart = monotonicMs()
        val result = m.sendOffer(offer)
        negotiateRequestMs = monotonicMs() - offerStart
        when (result) {
            is AnswerResult.Ok -> buildMediaPath(offer, result.answer)
            is AnswerResult.Error -> throw SessionException(
                SessionState.NEGOTIATING,
                "receiver rejected the OFFER: code=${result.error.code} ${result.error.description}",
            )
            is AnswerResult.Invalid -> throw SessionException(
                SessionState.NEGOTIATING,
                "malformed ANSWER: ${result.reason}",
            )
        }
    }

    private fun buildMediaPath(offer: Offer, a: Answer) {
        answer = a
        // The receiver's advertised `ipaddr` overrides the control-channel address for media,
        // which is what makes a multi-homed receiver reachable.
        mediaHost = a.ipaddr ?: host
        val udp = udpProvider(mediaHost, a.udpPort)
        transport = udp
        val r = SenderPacketRouter(udp)
        router = r
        r.onFeedback = { _, _ ->
            val now = monotonicMs()
            feedbackCount++
            lastFeedbackAtMs = now
            if (firstFeedbackAtMs == 0L) {
                firstFeedbackAtMs = now
                val delay = if (streamingSinceMs > 0L) now - streamingSinceMs else 0L
                listeners.forEach { runCatching { it.onFirstRtcp(delay) } }
            }
        }

        val negotiated = ArrayList<NegotiatedStream>()
        for ((position, index) in a.sendIndexes.withIndex()) {
            val offered = offer.streamAtIndex(index) ?: continue
            val receiverSsrc = a.ssrcs.getOrNull(position) ?: continue
            val common = offered.common
            val sender = Sender(
                senderSsrc = common.ssrc,
                receiverSsrc = receiverSsrc,
                rtpPayloadType = common.rtpPayloadType,
                rtpTimebase = common.rtpTimebase,
                aesKey = common.aesKey,
                aesIvMask = common.aesIvMask,
                targetPlayoutDelayMs = common.targetDelayMs,
                isAudio = offered is AudioOfferStream,
            )
            negotiated.add(
                NegotiatedStream(
                    offerStream = offered,
                    receiverSsrc = receiverSsrc,
                    sender = sender,
                    profile = offer.profile,
                    effectiveResolution = (offered as? VideoOfferStream)
                        ?.resolutions?.firstOrNull()
                        ?.let { a.effectiveResolution(it) },
                )
            )
            r.addSender(sender)
        }
        if (negotiated.isEmpty()) {
            throw SessionException(SessionState.NEGOTIATING, "no offered stream matched the ANSWER's sendIndexes")
        }
        streams = negotiated
        negotiatedAtMs = monotonicMs()
        listeners.forEach { runCatching { it.onNegotiated(a, negotiated) } }
    }

    // ---- phase 4: stream ----

    private fun startStreaming() {
        val r = router ?: throw SessionException(state, "no packet router")
        streamingSinceMs = monotonicMs()
        r.start()
        // Enter STREAMING before the pump threads start: they use the state as their run flag.
        transition(SessionState.STREAMING)
        for (ns in streams) {
            val source = frameSourceProvider(ns)
            frameSources.add(source)
            val t = Thread({ pump(ns, source) }, "cast-pump-${if (ns.isAudio) "audio" else "video"}")
            t.isDaemon = true
            pumpThreads.add(t)
            t.start()
        }
        streamingAtMs = monotonicMs()
    }

    /** A snapshot of the session's startup-phase timings, for diagnostics. */
    fun startupTiming(): StartupTiming {
        val base = startedAtMs.takeIf { it != 0L } ?: monotonicMs()
        fun rel(t: Long): Long = if (t == 0L) -1L else t - base
        return StartupTiming(
            connectMs = rel(connectedAtMs),
            availabilityProbeMs = availabilityProbeMs,
            launchRequestMs = launchRequestMs,
            launchMs = rel(launchedAtMs),
            negotiateRequestMs = negotiateRequestMs,
            negotiateMs = rel(negotiatedAtMs),
            streamingMs = rel(streamingAtMs),
            firstFeedbackMs = rel(firstFeedbackAtMs),
            backpressureStalls = backpressureStalls,
            backpressureWaitMs = backpressureWaitMs,
            feedbackCount = feedbackCount,
        )
    }

    /**
     * True when RTP has been flowing for longer than [SessionConfig.mediaTimeoutMs] without a
     * single inbound RTCP datagram (both readings use the monotonic clock).
     */
    private fun mediaTimedOut(): Boolean {
        val timeout = config.mediaTimeoutMs
        if (timeout <= 0) return false
        val r = router ?: return false
        val last = r.lastRtcpArrivalMs
        val since = if (last != SenderPacketRouter.NEVER) last else streamingSinceMs
        return monotonicMs() - since > timeout
    }

    /**
     * Drives one stream: pull encoded frames and enqueue them, applying backpressure at the
     * encoder input rather than by discarding encoder output.
     *
     * Dropping an already-encoded H.264 frame after the sender's in-flight budget fills would
     * leave the receiver's P-frames referencing content it never got (ids stay contiguous, so no
     * loss is reported, and the picture datamoshes until the next key frame). Holding one
     * [pending] frame until [Sender.canEnqueue] stops draining MediaCodec instead, so capture
     * frames drop pre-encode and every encoded frame is transmitted in order.
     */
    private fun pump(stream: NegotiatedStream, source: FrameSource) {
        var pending: EncodedFrame? = null
        var stallStartMs = 0L
        while (!stopped.get() && state == SessionState.STREAMING) {
            if (mediaTimedOut()) {
                stop(
                    SessionException(
                        state,
                        "no RTCP from the receiver for ${config.mediaTimeoutMs} ms; " +
                            "the media path is not reaching $mediaHost",
                    )
                )
                return
            }
            if (stream.sender.needsKeyFrame()) runCatching { source.requestKeyFrame() }

            // Pull the next encoded frame only when not already holding one for enqueue.
            if (pending == null) {
                val expectedFrameId = stream.sender.nextFrameId()
                val frame = try {
                    source.nextFrame(100, expectedFrameId)
                } catch (e: Throwable) {
                    // Video source failure is fatal; audio capture can fail at any moment (no
                    // route, rejected format, app opting out) and must never tear down video.
                    if (stream.isAudio) { runCatching { source.close() }; return }
                    stop(e); return
                } ?: continue
                // A source ignoring the requested id would break the sender's contiguity check.
                if (frame.frameId != expectedFrameId) continue
                pending = frame
            }
            val frame = pending

            // Sender at its in-flight budget: hold this frame, do not discard it.
            if (!stream.sender.canEnqueue(frame.rtpTimestamp)) {
                if (stallStartMs == 0L) {
                    stallStartMs = monotonicMs()
                    backpressureStallCount.incrementAndGet()
                }
                try { Thread.sleep(BACKPRESSURE_POLL_MS) } catch (_: InterruptedException) { return }
                continue
            }
            if (stallStartMs != 0L) {
                backpressureWaitTotalMs.addAndGet(monotonicMs() - stallStartMs)
                stallStartMs = 0L
            }

            when (stream.sender.enqueue(frame)) {
                EnqueueResult.OK -> pending = null
                // Unreachable after canEnqueue() except for an un-sendable frame; the reference
                // chain is about to break, so force a key frame and drop this one.
                EnqueueResult.REACHED_ID_SPAN_LIMIT,
                EnqueueResult.MAX_DURATION_IN_FLIGHT,
                EnqueueResult.PAYLOAD_TOO_LARGE -> {
                    pending = null
                    runCatching { source.requestKeyFrame() }
                }
            }
        }
    }

    /**
     * Applies the Android-TV payload-type fallback if the policy asks for it: wait
     * [PayloadTypeFallbackPolicy.probeWindowMs] for RTCP; if none arrives, tear down media and
     * renegotiate with the quirk payload types.
     */
    private fun maybeApplyPayloadTypeFallback() {
        val policy = config.fallbackPolicy
        if (policy.probeWindowMs <= 0) return
        // The GMS dialect already uses the quirk payload types; only openscreen can fall back.
        if (activeProfile.androidTvPayloadTypes) return
        val r = router ?: return
        val deadline = System.currentTimeMillis() + policy.probeWindowMs
        while (System.currentTimeMillis() < deadline) {
            if (r.lastRtcpArrivalMs != SenderPacketRouter.NEVER) break
            Thread.sleep(25)
        }
        val rtcpReceived = r.lastRtcpArrivalMs != SenderPacketRouter.NEVER
        if (!policy.shouldRetryWithAndroidTvPayloadTypes(negotiationAttempt, rtcpReceived)) return

        negotiationAttempt++
        teardownMediaPath()
        negotiate(activeProfile, androidTvPayloadTypeHack = true)
        startStreaming()
    }

    // ---- teardown ----

    /**
     * Changes the TV's volume through the Cast platform receiver: `SET_VOLUME` with a level in
     * [0,1] and a `RECEIVER_STATUS` reply. Independent of webOS pairing.
     */
    fun setVolume(level: Double, muted: Boolean? = null, timeoutMs: Long = 2_000L): Boolean {
        val ch = channel ?: return false
        val volume = Json.Obj().put("level", level.coerceIn(0.0, 1.0))
        if (muted != null) volume.put("muted", muted)
        val payload = Json.Obj()
            .put("type", ReceiverMessageTypes.SET_VOLUME)
            .put("volume", volume)
        return runCatching {
            ch.request(
                Namespaces.RECEIVER,
                Namespaces.PLATFORM_RECEIVER_ID,
                payload,
                timeoutMs,
            ) { it.responseType() == ReceiverMessageTypes.RECEIVER_STATUS }
        }.isSuccess
    }

    private fun onReceiverStatusChanged(status: ReceiverStatus) {
        status.volume?.let { volume ->
            receiverVolume = volume
            listeners.forEach { runCatching { it.onReceiverVolume(volume) } }
        }
        val sid = sessionId ?: return
        if (state != SessionState.STREAMING && state != SessionState.NEGOTIATING) return
        // Our session vanished from the receiver's list: user pressed Home or another sender
        // took over.
        val stillRunning = status.applications.any { it.sessionId == sid }
        if (!stillRunning && status.applications.isNotEmpty()) {
            stop(SessionException(state, "session terminated on the receiver"))
        }
    }

    private fun teardownMediaPath() {
        // Never interrupt the calling thread: a pump thread may be the one calling stop(), and
        // self-interrupting would make the next blocking teardown call throw InterruptedException,
        // abandoning the session in STOPPING (no STOP/CLOSE, no FAILED transition, no listeners).
        val self = Thread.currentThread()
        pumpThreads.forEach { if (it !== self) it.interrupt() }
        pumpThreads.clear()
        frameSources.forEach { runCatching { it.close() } }
        frameSources.clear()
        router?.let { runCatching { it.close() } }
        router = null
        transport = null
        streams = emptyList()
    }

    /** Stops the session, sending `STOP` and closing everything. Idempotent. */
    @JvmOverloads
    fun stop(cause: Throwable? = null) {
        if (!stopped.compareAndSet(false, true)) return
        transition(SessionState.STOPPING)
        failure = cause
        runCatching { teardownMediaPath() }
        // Best-effort: a dead control channel must not stop the terminal transition or listeners.
        val ch = channel
        runCatching { sessionId?.let { ch?.stop(it) } }
        runCatching { transportId?.let { ch?.closeVirtualConnection(it, sessionSenderId) } }
        runCatching { ch?.closeVirtualConnection(Namespaces.PLATFORM_RECEIVER_ID) }
        runCatching { messenger?.close() }
        runCatching { ch?.close() }
        channel = null
        transition(if (cause == null) SessionState.TERMINATED else SessionState.FAILED)
        listeners.forEach { runCatching { it.onEnded(cause) } }
    }

    override fun close() = stop(null)

    private fun transition(to: SessionState) {
        val from = state
        if (from == to) return
        state = to
        listeners.forEach { runCatching { it.onStateChanged(from, to) } }
    }

    companion object {
        /** The monotonic millisecond clock the media timeout and the packet router share. */
        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000

        /** Poll interval while the sender is at its in-flight budget and the pump is backpressured. */
        const val BACKPRESSURE_POLL_MS = 2L

        /** 10 x 150 ms keeps the original 1.5 s fallback window for a launched app's transportId. */
        const val LAUNCH_STATUS_POLLS = 10

        /** Delay between those polls, in milliseconds. */
        const val LAUNCH_STATUS_POLL_INTERVAL_MS = 150L

        /** True when the optional availability probe can actually change the launch ladder. */
        fun shouldProbeAppAvailability(config: SessionConfig): Boolean =
            config.probeAppAvailability && config.launchLadder.size > 1
    }
}
