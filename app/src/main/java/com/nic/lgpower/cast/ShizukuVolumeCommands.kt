package com.nic.lgpower.cast

/**
 * Pure command builders and parsers for the Shizuku volume fallback.
 *
 * Some Vivo/OriginOS builds log app-issued `ADJUST_MUTE` / `setStreamVolume(0)` as no-ops; AOSP
 * `cmd media_session volume` and `input keyevent` as the ADB shell user reach AudioService under
 * shell identity.
 *
 * AOSP `MediaShellCommand`/`VolumeCtrl`: `--set N` out of range prints `Error: invalid volume
 * index ...` and still exits 0, so callers clamp and check output via [shellError]; `--get`
 * prints `[V] volume is N in range [min..max]`; `--show` only adds FLAG_SHOW_UI.
 */
internal object ShizukuVolumeCommands {

    const val STREAM_MUSIC = 3

    /** Volume index 0 mutes the media stream. */
    const val MUTE_INDEX = 0

    /** Common Vivo/OriginOS STREAM_MUSIC range (0..15); other OEM builds may use 0..100. */
    const val VIVO_MAX_STREAM_INDEX = 15

    /** Upper bound on OEM builds with a 0..100 media range. */
    const val GENERIC_MAX_STREAM_INDEX = 100

    /**
     * Default clamp; pass `getStreamMaxVolume(STREAM_MUSIC)` as `maxIndex` on larger-range
     * devices, because VolumeCtrl silently rejects (exit 0) out-of-range indices.
     */
    const val DEFAULT_MAX_STREAM_INDEX = VIVO_MAX_STREAM_INDEX

    const val KEYCODE_VOLUME_DOWN = 25

    const val KEYCODE_VOLUME_UP = 24

    /** One parsed `[V] volume is N in range [min..max]` reading from `--get`. */
    data class StreamVolume(val index: Int, val minIndex: Int, val maxIndex: Int)

    private val GET_VOLUME = Regex("""volume is (-?\d+) in range \[(-?\d+)\.\.(-?\d+)]""")

    /**
     * Failure lines from the volume shell commands: `--set` exits 0 after VolumeCtrl prints its
     * validation error, and the Shizuku shell UserService merges stderr into stdout.
     */
    private val SHELL_ERROR_LINE = Regex(
        """(?m)^(?:Error:.*|java\.lang\.[A-Za-z]+Exception:.*|cmd: Can't find service:.*)$""",
    )

    fun clampStreamIndex(index: Int, maxIndex: Int = DEFAULT_MAX_STREAM_INDEX): Int =
        index.coerceIn(0, maxIndex.coerceAtLeast(0))

    /**
     * Builds the mute/restore command: [MUTE_INDEX] mutes, else sets that level. Pass
     * `getStreamMaxVolume(STREAM_MUSIC)` as [maxIndex]; VolumeCtrl silently rejects (exit 0)
     * indices above it.
     */
    fun setMediaStreamVolume(index: Int, maxIndex: Int = DEFAULT_MAX_STREAM_INDEX): String =
        "cmd media_session volume --stream $STREAM_MUSIC --set ${clampStreamIndex(index, maxIndex)}"

    /** Read-back command; parse with [parseGetVolume] (AOSP's `--get`, not `--show`). */
    fun getMediaStreamVolume(): String = "cmd media_session volume --stream $STREAM_MUSIC --get"

    fun volumeKeyDown(): String = "input keyevent $KEYCODE_VOLUME_DOWN"

    fun volumeKeyUp(): String = "input keyevent $KEYCODE_VOLUME_UP"

    /** Parses the last `[V] volume is N in range [min..max]` line; null if absent or malformed. */
    fun parseGetVolume(output: String?): StreamVolume? {
        val match = GET_VOLUME.findAll(output.orEmpty()).lastOrNull() ?: return null
        val index = match.groupValues[1].toIntOrNull() ?: return null
        val min = match.groupValues[2].toIntOrNull() ?: return null
        val max = match.groupValues[3].toIntOrNull() ?: return null
        return StreamVolume(index = index, minIndex = min, maxIndex = max)
    }

    /** First known failure line in [output], or null. Tuned for the volume commands above. */
    fun shellError(output: String?): String? =
        SHELL_ERROR_LINE.find(output.orEmpty())?.value?.trim()?.takeIf { it.isNotEmpty() }
}
