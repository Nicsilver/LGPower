package app.castmirror.core.cast.streaming

/**
 * The two distinguished frame-id values from `openscreen:cast/streaming/public/frame_id.h`.
 *
 * Getting these wrong is invisible on the sender and fatal on the receiver.
 */
object FrameIds {
    /**
     * `FrameId::first()` — the id of the first frame of a stream. Zero, not one.
     *
     * libcast's "null" frame id is `INT64_MIN`; openscreen's receiver starts at
     * `leader + 1 = 0` and (with `allow_skip_to_keyframe = false`) never skips ahead, so a sender
     * starting at 1 stalls the receiver forever.
     */
    const val FIRST = 0

    /** `FrameId::leader()` — "the frame before the first"; never transmitted. */
    const val LEADER = -1
}

/**
 * One encoded access unit handed to the [Sender].
 *
 * @property frameId full 32-bit logical frame id, starting at [FrameIds.FIRST] and incrementing
 *   per frame per stream; only the low 8 bits go on the wire. Audio and video have independent
 *   frame-id spaces.
 * @property isKeyFrame true for an IDR / VP8 key frame.
 * @property referencedFrameId frame this one depends on: equal to [frameId] for a key frame,
 *   `frameId - 1` for a delta frame in a simple chain.
 * @property rtpTimestamp presentation time in the stream's RTP timebase (90 kHz video, 48 kHz
 *   audio). Must be strictly increasing — libcast `CHECK`s this, and MediaCodec can emit equal
 *   timestamps on a static screen, so coalesce or drop such frames.
 * @property data the complete encoded frame, unencrypted. H.264 is Annex-B with SPS/PPS prepended
 *   in-band to every key frame (Cast has no out-of-band codec-config channel).
 * @property captureTimeMs monotonic capture time in milliseconds, used for in-flight accounting
 *   and the sender report's NTP/RTP anchor.
 * @property newPlayoutDelayMs when > 0, packet 0 carries the adaptive-latency extension announcing
 *   a new playout delay; leave 0 unless changing the delay mid-session.
 *
 * ### Audio frames
 *
 * Audio has its own stream (SSRC, frame-id and sequence-number spaces) and uses the same
 * RTP/RTCP path with opaque bytes. Each audio access unit must be:
 *  - `isKeyFrame = true` and `referencedFrameId = frameId` (independently decodable);
 *  - `rtpTimestamp` in 48 kHz ticks, strictly increasing (1024 per AAC-LC frame, 480/960 per
 *    10/20 ms Opus frame), derived from sample counts, never a wall clock;
 *  - `data` = one encoded AU. **AAC** (GMS profile, PT 127) is ADTS-framed: a 7-byte ADTS header
 *    (syncword 0xFFF, MPEG-4, AAC-LC, 48 kHz index 3, stereo config 2) followed by the raw AU.
 *    MediaCodec emits raw AUs plus a `csd-0` config buffer, which is consumed and discarded, never
 *    sent. ADTS is inferred from GMS's `aac_ld_adts` codec (SPEC-UNVERIFIED live); fallback if
 *    silent is raw AUs. **Opus** (openscreen profile, PT 96) is one raw Opus packet, 48 kHz
 *    stereo, 10 or 20 ms.
 *
 * Audio frames may be dropped under backpressure (each is independent); video frames must not be.
 */
data class EncodedFrame(
    val frameId: Int,
    val isKeyFrame: Boolean,
    val referencedFrameId: Int,
    val rtpTimestamp: Long,
    val data: ByteArray,
    val captureTimeMs: Long = System.nanoTime() / 1_000_000,
    val newPlayoutDelayMs: Int = 0,
) {
    init {
        require(frameId >= FrameIds.FIRST) { "frame id must be >= ${FrameIds.FIRST}, was $frameId" }
        if (isKeyFrame) {
            require(referencedFrameId == frameId) {
                "a key frame must reference itself (frameId=$frameId ref=$referencedFrameId)"
            }
        }
        require(newPlayoutDelayMs in 0..65535) { "newPlayoutDelay must fit in a uint16" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedFrame) return false
        return frameId == other.frameId && isKeyFrame == other.isKeyFrame &&
            referencedFrameId == other.referencedFrameId && rtpTimestamp == other.rtpTimestamp &&
            data.contentEquals(other.data) && captureTimeMs == other.captureTimeMs &&
            newPlayoutDelayMs == other.newPlayoutDelayMs
    }

    override fun hashCode(): Int {
        var h = frameId
        h = 31 * h + isKeyFrame.hashCode()
        h = 31 * h + referencedFrameId
        h = 31 * h + rtpTimestamp.hashCode()
        h = 31 * h + data.contentHashCode()
        return h
    }
}

/**
 * A frame that has been encrypted and is ready to packetize.
 *
 * @property frame the metadata of the source [EncodedFrame].
 * @property ciphertext the AES-128-CTR output; the same length as the plaintext.
 */
class EncryptedFrame(val frame: EncodedFrame, val ciphertext: ByteArray)

/**
 * The source of encoded frames the [SessionController] pumps. On Android this wraps
 * `MediaCodec`; in tests it is a synthetic generator. Keeping it an interface keeps the protocol
 * core free of Android APIs.
 */
interface FrameSource {
    /**
     * Blocks for up to [timeoutMs] and returns the next frame, or `null` if none is available.
     *
     * The source owns reference-id and RTP-timestamp assignment (it knows the encoder's
     * presentation-time clock), but not the frame id: the sender passes the id it expects as
     * [nextFrameId], and the returned frame must carry it or it is skipped. When the sender sheds a
     * frame (in-flight budget or 120-frame id span exhausted) the id is not consumed, so a source
     * with its own counter would desynchronise; this mirrors libcast's `GetNextFrameId()`.
     * A shed frame breaks the reference chain; the receiver responds with a PLI and
     * [requestKeyFrame] follows.
     */
    fun nextFrame(timeoutMs: Long, nextFrameId: Int): EncodedFrame?

    /**
     * Called when the receiver asks for a key frame (PLI or stalled checkpoint). On Android this
     * maps to `MediaCodec.setParameters(PARAMETER_KEY_REQUEST_SYNC_FRAME)`.
     */
    fun requestKeyFrame() {}

    /** Called when the sender wants the encoder to target a different bitrate. */
    fun requestBitrate(bitsPerSecond: Int) {}

    /** Releases any resources held by the source. */
    fun close() {}
}

/** Conversions between monotonic time and RTP timestamps. */
object RtpTime {
    /** Converts a duration in microseconds into RTP ticks at [timebase] (90000 video, 48000 audio). */
    fun ticksFromMicros(micros: Long, timebase: Int): Long = micros * timebase / 1_000_000L

    /** Converts RTP ticks at [timebase] into milliseconds. */
    fun millisFromTicks(ticks: Long, timebase: Int): Long = ticks * 1_000L / timebase
}
