package app.castmirror.core.cast.streaming.messages

import app.castmirror.core.CastAppIds
import app.castmirror.core.StreamingConstants

/** RTP extension tokens that can appear in an OFFER's `rtpExtensions` array. */
object RtpExtensions {
    /**
     * The token GMS offers on every stream when adaptive playout delay is enabled.
     *
     * Not in openscreen's `message_constants.h` (which knows only [INPUT_EVENTS]); it is the
     * GMS/receiver-side token for openscreen's "Adaptive Latency" RTP header extension.
     */
    const val ADAPTIVE_PLAYOUT_DELAY = "adaptive_playout_delay"

    /** The only extension token openscreen defines. Not offered by either profile. */
    const val INPUT_EVENTS = "input_events"
}

/**
 * Which sender's OFFER dialect to speak.
 *
 * Which dialect is sent must match the receiver app launched:
 *  * [GMS_SYSTEM_MIRRORING] — Google's Android "Cast screen" dialect, the **default** and
 *    best-tested on Chromecast. Extra `udpPort`/`storeTime`/`intraRefreshEnable`, no
 *    `codecParameter`/`receiverRtcpDscp`/`protection`, profile `"main"`/level `"4"`,
 *    `errorRecoveryMode: "castv2"`, `rtpExtensions: ["adaptive_playout_delay"]`, 100 ms target
 *    delay, fixed small SSRCs and Android-TV payload types unconditionally.
 *  * [OPENSCREEN_CHROME] — Chrome/openscreen's `SenderSession` dialect, paired with `0F5096E8`.
 *
 * @property offerUdpPort constant GMS writes in `offer.udpPort`; vestigial (the socket layer picks
 *   the real port) but always present.
 * @property resolutionsHeightFirst GMS's Gson emits `height` before `width`; cosmetic to receivers.
 * @property sharedKeys one `(aesKey, aesIvMask)` reused across streams (GMS) vs per-stream.
 * @property fixedSsrcs fixed GMS constants (audio 1, video 11, 12, ...) vs random priority ranges.
 * @property initialSeqNum first `seqNum`: GMS starts at 1, Chrome uses a large random value.
 * @property androidTvPayloadTypes primary streams use audio PT 127 / video PT 96 (GMS always;
 *   openscreen only as runtime fallback via `PayloadTypeFallbackPolicy`).
 */
enum class OfferProfile(
    val audioVideoAppId: String,
    val audioOnlyAppId: String,
    val targetDelayMs: Int,
    val emitStoreTime: Boolean,
    val emitOfferUdpPort: Boolean,
    val offerUdpPort: Int,
    val emitIntraRefreshEnable: Boolean,
    val emitCodecParameter: Boolean,
    val emitProtection: Boolean,
    val resolutionsHeightFirst: Boolean,
    val rtpExtensions: List<String>,
    val errorRecoveryMode: String,
    val videoProfile: String,
    val videoLevel: String,
    val maxBitRate: Int,
    val maxFrameRate: String,
    val resolutions: List<Resolution>,
    val audioCodec: String,
    val videoCodecs: List<String>,
    val receiverRtcpEventLog: Boolean,
    val sharedKeys: Boolean,
    val fixedSsrcs: Boolean,
    val initialSeqNum: Int,
    val androidTvPayloadTypes: Boolean,
    val launchLanguage: String?,
    val launchSupportedAppTypes: List<String>?,
    val cliName: String,
) {
    /**
     * Google's Android "Cast screen" dialect, kept for compatibility with Google's Cast receiver.
     *
     * Only **`h264`** is listed although GMS also offers `vp9` as a second video stream: this core
     * starts one frame source per negotiated stream, so two video codecs imply two encoders. Pass
     * `videoCodecs = listOf("h264", "vp9")` to reproduce GMS exactly.
     */
    GMS_SYSTEM_MIRRORING(
        audioVideoAppId = CastAppIds.ANDROID_MIRRORING_AUDIO_VIDEO,
        audioOnlyAppId = CastAppIds.ANDROID_MIRRORING_AUDIO_ONLY,
        targetDelayMs = 100,
        emitStoreTime = true,
        emitOfferUdpPort = true,
        offerUdpPort = 2346,
        emitIntraRefreshEnable = true,
        emitCodecParameter = false,
        emitProtection = false,
        resolutionsHeightFirst = true,
        rtpExtensions = listOf(RtpExtensions.ADAPTIVE_PLAYOUT_DELAY),
        errorRecoveryMode = "castv2",
        videoProfile = "main",
        videoLevel = "4",
        maxBitRate = 6_000_000,
        maxFrameRate = "60000/1001",
        resolutions = listOf(Resolution(1280, 720)),
        audioCodec = "aac",
        videoCodecs = listOf("h264"),
        receiverRtcpEventLog = true,
        sharedKeys = true,
        fixedSsrcs = true,
        initialSeqNum = 1,
        androidTvPayloadTypes = true,
        launchLanguage = null,
        launchSupportedAppTypes = null,
        cliName = "gms",
    ),

    /** Chrome / openscreen `SenderSession` dialect, per the protocol spec. */
    OPENSCREEN_CHROME(
        audioVideoAppId = CastAppIds.CAST_STREAMING_AUDIO_VIDEO,
        audioOnlyAppId = CastAppIds.CAST_STREAMING_AUDIO_ONLY,
        targetDelayMs = StreamingConstants.DEFAULT_TARGET_DELAY_MS,
        emitStoreTime = false,
        emitOfferUdpPort = false,
        offerUdpPort = 0,
        emitIntraRefreshEnable = false,
        emitCodecParameter = true,
        emitProtection = true,
        resolutionsHeightFirst = false,
        rtpExtensions = emptyList(),
        errorRecoveryMode = "",
        videoProfile = "",
        videoLevel = "",
        maxBitRate = StreamingConstants.DEFAULT_VIDEO_MAX_BITRATE,
        maxFrameRate = "30",
        resolutions = listOf(Resolution(1920, 1080)),
        audioCodec = "opus",
        videoCodecs = listOf("h264", "vp8"),
        receiverRtcpEventLog = false,
        sharedKeys = false,
        fixedSsrcs = false,
        initialSeqNum = -1,   // -1 means "pick a large random start", as Chrome does
        androidTvPayloadTypes = false,
        launchLanguage = "en-US",
        launchSupportedAppTypes = listOf("WEB", "ANDROID_TV"),
        cliName = "openscreen",
    );

    /** Default audio bitrate for this dialect's audio codec. */
    val audioBitRate: Int get() = StreamingConstants.DEFAULT_AUDIO_BITRATE

    companion object {
        /** The profile this implementation uses unless told otherwise. */
        val DEFAULT = GMS_SYSTEM_MIRRORING
    }
}
