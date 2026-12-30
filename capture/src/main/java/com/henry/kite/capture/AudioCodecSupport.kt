package com.henry.kite.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.util.Log

/**
 * A concrete encoder path for AirPlay mirroring's AAC-ELD audio.
 *
 * AirPlay mirroring audio is AAC-ELD only in LGPower: ALAC was removed because
 * LG's receiver accepts it but plays it silently, and no ALAC encoder is
 * bundled. [label] is the human-readable path shown in logs and device.txt.
 */
sealed class AirPlayEldEncoder {
    abstract val label: String
    abstract val isHardware: Boolean

    /** A vendor MediaCodec encoder that passed the 480-sample ELD probe. */
    data class HardwareMediaCodec(val codecName: String) : AirPlayEldEncoder() {
        override val label: String get() = "hardware AAC-ELD ($codecName)"
        override val isHardware: Boolean get() = true
    }

    /** The bundled Fraunhofer FDK-AAC software encoder (`libfdkeld.so`). */
    data object BundledFdk : AirPlayEldEncoder() {
        override val label: String get() = "bundled software FDK AAC-ELD"
        override val isHardware: Boolean get() = false
    }

    /** A software MediaCodec encoder that still produced AirPlay 480-sample ELD. */
    data class SoftwareMediaCodec(val codecName: String) : AirPlayEldEncoder() {
        override val label: String get() = "software MediaCodec AAC-ELD ($codecName)"
        override val isHardware: Boolean get() = false
    }
}

/**
 * What AAC-ELD encoders are available to AirPlay on this phone.
 *
 * AirPlay negotiates AAC-ELD as compression type 8 with 480 samples per frame
 * at 44.1 kHz stereo. Android phones are inconsistent here: many (including
 * Vivo/MediaTek) expose no verified AAC-ELD profile at all, and the stock
 * software encoder emits 512-sample frames. LGPower therefore tries encoders in
 * this order:
 *
 *  1. verified **hardware** MediaCodec AAC-ELD (fastest, lowest battery);
 *  2. the bundled software FDK AAC-ELD encoder ([FdkEldNative]);
 *  3. a verified software MediaCodec ELD encoder, only if FDK is unavailable.
 *
 * A verification probe requires an AudioSpecificConfig of f8e85000 (44.1 kHz,
 * stereo, 480 samples) and a real encoded frame, rejecting stock 512-sample
 * encoders. There is no ALAC fallback.
 */
object AudioCodecSupport {

    private const val TAG = "AudioCodecSupport"
    private const val MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC

    /** One encoder and the AAC profiles it claims. */
    data class EncoderInfo(val name: String, val isHardwareAccelerated: Boolean, val profiles: Set<Int>) {
        val supportsEld: Boolean get() = CodecProfileLevel.AACObjectELD in profiles
        val supportsLc: Boolean get() = CodecProfileLevel.AACObjectLC in profiles
    }

    /**
     * Label of the encoder path most recently selected by an AirPlay cast in
     * this process, for logs and device.txt diagnostics. Null before the first
     * cast selects a path.
     */
    @Volatile
    var lastSelectedEncoderPath: String? = null
        private set

    /** Every AAC encoder on the device, in the order the framework prefers them. */
    fun aacEncoders(): List<EncoderInfo> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .orEmpty()
            .filter { it.isEncoder && MIME_AAC in it.supportedTypes.map(String::lowercase) }
            .map { info ->
                val profiles = runCatching {
                    info.getCapabilitiesForType(MIME_AAC)
                        .profileLevels
                        .map { it.profile }
                        .toSet()
                }.getOrDefault(emptySet())
                EncoderInfo(
                    name = info.name,
                    isHardwareAccelerated = info.isHardwareAccelerated,
                    profiles = profiles,
                )
            }
    }.getOrDefault(emptyList())

    /** True when some MediaCodec encoder on this device offers the ELD profile. */
    fun hasEldEncoder(): Boolean = aacEncoders().any { it.supportsEld }

    /**
     * AirPlay AAC-ELD encoder candidates for this phone, in selection order:
     * verified hardware MediaCodec ELD first, then the bundled software FDK
     * encoder, then a verified software MediaCodec ELD only when FDK is
     * unavailable. Empty means no AAC-ELD encoder exists (cast video only; never
     * fall back to ALAC).
     *
     * Software MediaCodec encoders are not probed while hardware or FDK is
     * available, so the common paths stay fast and the stock 512-sample encoder
     * is never exercised unless it is the last resort.
     */
    fun findAirPlayEldEncoders(): List<AirPlayEldEncoder> {
        val encoders = aacEncoders()
        val hardware = verifiedEldNames(encoders.filter { it.isHardwareAccelerated && it.supportsEld })
        val fdkAvailable = FdkEldNative.isAvailable()
        if (hardware.isNotEmpty()) {
            val software = if (fdkAvailable) {
                emptyList()
            } else {
                verifiedEldNames(encoders.filter { !it.isHardwareAccelerated && it.supportsEld })
            }
            return selectAirPlayEldEncoders(hardware, fdkAvailable, software)
        }
        if (fdkAvailable) return selectAirPlayEldEncoders(emptyList(), fdkAvailable = true, emptyList())
        val software = verifiedEldNames(encoders.filter { !it.isHardwareAccelerated && it.supportsEld })
        return selectAirPlayEldEncoders(emptyList(), fdkAvailable = false, software)
    }

    /** First candidate from [findAirPlayEldEncoders], or null when none works. */
    fun findAirPlayEldEncoder(): AirPlayEldEncoder? = findAirPlayEldEncoders().firstOrNull()

    /** True when AirPlay can supply AAC-ELD frames from at least one encoder. */
    fun hasAirPlayEldEncoder(): Boolean = findAirPlayEldEncoders().isNotEmpty()

    /**
     * Pure ordering rule, pinned by [AudioCodecSelectionTest]:
     * verified hardware MediaCodec ELD > bundled software FDK > verified
     * software MediaCodec ELD.
     */
    internal fun selectAirPlayEldEncoders(
        hardwareEldNames: List<String>,
        fdkAvailable: Boolean,
        softwareEldNames: List<String>,
    ): List<AirPlayEldEncoder> = buildList {
        hardwareEldNames.forEach { add(AirPlayEldEncoder.HardwareMediaCodec(it)) }
        if (fdkAvailable) add(AirPlayEldEncoder.BundledFdk)
        softwareEldNames.forEach { add(AirPlayEldEncoder.SoftwareMediaCodec(it)) }
    }

    /**
     * Builds the ordered AAC-ELD capture pipeline for one cast. Hardware is
     * tried first and [AirPlayEldAudioSource] falls back to the next candidate
     * at runtime if creation/start fails; the last candidate's failure is
     * propagated so the service can continue video-only (never ALAC).
     */
    fun airPlayAudioSource(
        encoders: List<AirPlayEldEncoder>,
        projection: MediaProjection,
        onSelected: (AirPlayEldEncoder) -> Unit = {},
        onFallback: (failed: AirPlayEldEncoder, next: AirPlayEldEncoder, error: Throwable) -> Unit =
            { _, _, _ -> },
    ): AudioFrameSource = AirPlayEldAudioSource(
        candidates = encoders.map { encoder ->
            AirPlayEldAudioSource.Candidate(encoder) {
                when (encoder) {
                    is AirPlayEldEncoder.HardwareMediaCodec -> AudioEncoder(projection, encoderName = encoder.codecName)
                    is AirPlayEldEncoder.SoftwareMediaCodec -> AudioEncoder(projection, encoderName = encoder.codecName)
                    AirPlayEldEncoder.BundledFdk -> FdkEldAudioEncoder(projection)
                }
            }
        },
        onSelected = { encoder ->
            lastSelectedEncoderPath = encoder.label
            onSelected(encoder)
        },
        onFallback = onFallback,
    )

    private fun verifiedEldNames(candidates: List<EncoderInfo>): List<String> =
        candidates
            .filter { runCatching { checkEldConfiguration(it.name) }.getOrDefault(false) }
            .map { it.name }

    /**
     * Configures, starts and runs one MediaCodec AAC-ELD encoder on silence to
     * prove it emits AirPlay's 480-sample config (f8e85000) and real frames.
     */
    private fun checkEldConfiguration(name: String): Boolean {
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(eldEncoderFormat(AudioFormat()), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val silence = ByteArray(AudioFormat.SAMPLES_PER_FRAME * AudioFormat.CHANNEL_COUNT * 2)
            var csdOk = false
            var producedAudio = false
            var queued = 0
            val deadline = System.nanoTime() + PROBE_TIMEOUT_NS
            while (System.nanoTime() < deadline && (!csdOk || !producedAudio)) {
                if (queued < PROBE_MAX_FRAMES) {
                    val index = codec.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: continue
                        buffer.clear()
                        buffer.put(silence)
                        codec.queueInputBuffer(index, 0, silence.size, queued * 10_884L, 0)
                        queued++
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 20_000)
                when {
                    output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val csd = codec.outputFormat.getByteBuffer("csd-0")
                        val config = if (csd != null) {
                            ByteArray(csd.remaining()).also(csd.duplicate()::get)
                        } else {
                            ByteArray(0)
                        }
                        // The CSD's granule-length bits distinguish a usable
                        // 480-sample encoder from the stock 512-sample one.
                        csdOk = isAirPlayEldConfig(config)
                        if (!csdOk) return false
                    }
                    output == MediaCodec.INFO_TRY_AGAIN_LATER ||
                        output == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    output >= 0 -> {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val size = info.size
                        codec.releaseOutputBuffer(output, false)
                        if (!isConfig && size in 1..MAX_ELD_FRAME_BYTES) producedAudio = true
                    }
                }
            }
            return csdOk && producedAudio
        } finally {
            runCatching { codec.release() }
        }
    }

    /** Dumps what was found, so a device's real capabilities land in the log. */
    fun logSupport() {
        val encoders = aacEncoders()
        if (encoders.isEmpty()) {
            Log.w(TAG, "No AAC encoder found at all")
            return
        }
        encoders.forEach { encoder ->
            Log.i(
                TAG,
                "${encoder.name} (${if (encoder.isHardwareAccelerated) "hw" else "sw"}): " +
                    "ELD=${encoder.supportsEld} LC=${encoder.supportsLc} " +
                    "profiles=${encoder.profiles.map(::profileName)}",
            )
        }
        val order = runCatching { findAirPlayEldEncoders() }.getOrDefault(emptyList())
        Log.i(
            TAG,
            "AirPlay AAC-ELD selection order: " +
                order.joinToString(" -> ") { it.label }.ifEmpty { "none (video-only; ALAC is not used)" },
        )
    }

    private fun profileName(profile: Int): String = when (profile) {
        CodecProfileLevel.AACObjectMain -> "Main"
        CodecProfileLevel.AACObjectLC -> "LC"
        CodecProfileLevel.AACObjectSSR -> "SSR"
        CodecProfileLevel.AACObjectLTP -> "LTP"
        CodecProfileLevel.AACObjectHE -> "HE"
        CodecProfileLevel.AACObjectScalable -> "Scalable"
        CodecProfileLevel.AACObjectERLC -> "ER-LC"
        CodecProfileLevel.AACObjectERScalable -> "ER-Scalable"
        CodecProfileLevel.AACObjectLD -> "LD"
        CodecProfileLevel.AACObjectHE_PS -> "HE-PS"
        CodecProfileLevel.AACObjectELD -> "ELD"
        CodecProfileLevel.AACObjectXHE -> "xHE"
        else -> "profile$profile"
    }

    private const val PROBE_TIMEOUT_NS = 2_000_000_000L
    private const val PROBE_MAX_FRAMES = 32

    /** ELD at 44.1 kHz/480 stereo is far below 1 KiB; an ADTS stream would be larger. */
    private const val MAX_ELD_FRAME_BYTES = 1024
}

/** AudioSpecificConfig: escaped object 39, 44.1 kHz, stereo and 480-sample ELD. */
internal fun isAirPlayEldConfig(config: ByteArray): Boolean {
    if (config.size < 3) return false
    val a = config[0].toInt() and 0xff
    val b = config[1].toInt() and 0xff
    val c = config[2].toInt() and 0xff
    return a == 0xf8 && b == 0xe8 && c and 0xf1 == 0x50
}
