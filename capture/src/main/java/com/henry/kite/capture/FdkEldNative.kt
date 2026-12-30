package com.henry.kite.capture

import android.util.Log

/**
 * JNI binding to the bundled Fraunhofer FDK-AAC AAC-ELD encoder (libfdkeld.so).
 *
 * Phones without a usable MediaCodec AAC-ELD encoder (e.g. Vivo/MediaTek) use
 * this software encoder so AirPlay can always negotiate AAC-ELD on LG TVs,
 * which accept ALAC but play it silently. It is the software fallback after
 * verified hardware MediaCodec AAC-ELD ([AudioCodecSupport.findAirPlayEldEncoders]);
 * no ALAC encoder is shipped. The library is built from
 * third_party/fdk-aac (AOT 39, 44.1 kHz stereo, 480 samples/frame, 256 kbps,
 * TT_MP4_RAW, SBR off); its AudioSpecificConfig is f8 e8 50 00.
 *
 * On the JVM the library can be loaded explicitly with the system property
 * `lgpower.fdkeld.lib` (used by the host JNI verification test); Android loads
 * `libfdkeld.so` from the APK's jniLibs.
 */
internal object FdkEldNative {

    /** Largest valid AirPlay ELD payload we accept; FDK 44.1k/480 emits ~320-650 B. */
    const val MAX_FRAME_BYTES = 1024

    /** Bytes of PCM per 480-sample stereo S16LE frame; must match FdkEldEncoder. */
    const val PCM_BYTES_PER_FRAME = AudioFormat.SAMPLES_PER_FRAME * AudioFormat.CHANNEL_COUNT * 2

    private val loadError: Throwable? = runCatching {
        val explicit = System.getProperty("lgpower.fdkeld.lib")
        if (!explicit.isNullOrBlank()) System.load(explicit) else System.loadLibrary("fdkeld")
    }.exceptionOrNull()

    private val available: Boolean by lazy {
        if (loadError != null) {
            Log.w(TAG, "libfdkeld.so unavailable: ${loadError.message}")
            false
        } else {
            runCatching {
                val handle = nativeCreate()
                if (handle == 0L) {
                    false
                } else {
                    nativeDestroy(handle)
                    true
                }
            }.onFailure { Log.w(TAG, "FDK AAC-ELD probe failed", it) }.getOrDefault(false)
        }
    }

    /** True when libfdkeld.so loaded and opened a valid 480-sample ELD encoder. */
    fun isAvailable(): Boolean = available

    /** Load failure for diagnostics/logging (null when the library loaded). */
    fun loadError(): Throwable? = loadError

    /** Creates an encoder instance, or 0 when unavailable/failed. Caller must [destroy]. */
    fun create(): Long = if (available) nativeCreate() else 0L

    fun destroy(handle: Long) {
        if (handle != 0L) runCatching { nativeDestroy(handle) }
    }

    /** Returns the 4-byte AudioSpecificConfig (f8 e8 50 00), or null on failure. */
    fun config(handle: Long): ByteArray? {
        if (handle == 0L) return null
        val out = ByteArray(16)
        val size = nativeConfig(handle, out)
        return if (size in 3..out.size) out.copyOf(size) else null
    }

    /**
     * Encodes exactly one 480-sample stereo S16LE frame into [out] (>= [MAX_FRAME_BYTES]).
     * Returns payload bytes (>0), 0 when no frame was emitted yet, or a negative error.
     */
    fun encode(handle: Long, pcm: ByteArray, pcmBytes: Int, out: ByteArray): Int {
        if (handle == 0L) return -1
        return nativeEncode(handle, pcm, pcmBytes, out)
    }

    @JvmStatic private external fun nativeCreate(): Long

    @JvmStatic private external fun nativeDestroy(handle: Long)

    @JvmStatic private external fun nativeConfig(handle: Long, out: ByteArray): Int

    @JvmStatic private external fun nativeEncode(handle: Long, pcm: ByteArray, pcmBytes: Int, out: ByteArray): Int

    private const val TAG = "FdkEldNative"
}
