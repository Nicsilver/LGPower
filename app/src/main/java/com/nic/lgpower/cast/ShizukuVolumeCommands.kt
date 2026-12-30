package com.nic.lgpower.cast

/**
 * Pure command builders for the Shizuku volume fallback.
 *
 * Why a shell fallback: on some Vivo/OriginOS builds, `AudioManager.ADJUST_MUTE` and
 * `setStreamVolume(STREAM_MUSIC, 0, FLAG_SHOW_UI)` issued from our app process are logged by
 * AudioService as no-ops (`index:0 flags:0x1 oldIndex:6`, no `VOLUME_CHANGED`). Running the
 * platform's own `cmd media_session volume` helper as the ADB shell user routes the write
 * through AudioService under shell/system identity, and `input keyevent` injects real
 * hardware volume keys, which the vendor's volume policy handles differently from app writes.
 *
 * Verified against AOSP 14/15/16 `MediaShellCommand` and `VolumeCtrl`
 * (`frameworks/base/services/core/java/com/android/server/media/{MediaShellCommand,VolumeCtrl}.java`):
 *  - `cmd media_session volume --stream 3 --set N` calls
 *    `AudioService.setStreamVolume(stream, N, 0, "com.android.server.media")`. It **rejects**
 *    an out-of-range N by printing `Error: invalid volume index N for stream 3 (should be in
 *    [min..max])` to stderr and still returning **exit code 0** without changing anything; so
 *    callers must stay inside the device's [min..max] range and must not trust exit 0 alone
 *    ([shellError] catches that line and [ShizukuVolume.run] puts it in `error`).
 *  - `cmd media_session volume --stream 3 --get` prints
 *    `[V] volume is N in range [min..max]`, which [parseGetVolume] reads.
 *  - `--show` only adds `FLAG_SHOW_UI`; it does not print the volume. `--set` without `--show`
 *    is silent (no volume UI), which is what a background casting service wants.
 *
 * No Android types are used here so every command string, clamp and parser rule is pinned by
 * JVM tests in `ShizukuVolumeCommandsTest`.
 */
internal object ShizukuVolumeCommands {

    /** `AudioManager.STREAM_MUSIC`. */
    const val STREAM_MUSIC = 3

    /** Volume index 0 mutes the media stream; used as the mute command. */
    const val MUTE_INDEX = 0

    /** Common Vivo/OriginOS STREAM_MUSIC range (0..15); other OEM builds may use 0..100. */
    const val VIVO_MAX_STREAM_INDEX = 15

    /** Upper bound used by some OEM builds; pass it as `maxIndex` on such devices. */
    const val GENERIC_MAX_STREAM_INDEX = 100

    /**
     * Clamp used when no device max is supplied. 15 is the range common on Vivo/OriginOS
     * builds; on a device whose `AudioManager.getStreamMaxVolume(STREAM_MUSIC)` is
     * larger (e.g. 100), pass that value as `maxIndex` to [setMediaStreamVolume], otherwise
     * VolumeCtrl rejects the index as out of range (no volume change, exit 0).
     */
    const val DEFAULT_MAX_STREAM_INDEX = VIVO_MAX_STREAM_INDEX

    /** `KeyEvent.KEYCODE_VOLUME_DOWN`. */
    const val KEYCODE_VOLUME_DOWN = 25

    /** `KeyEvent.KEYCODE_VOLUME_UP`. */
    const val KEYCODE_VOLUME_UP = 24

    /** One parsed `[V] volume is N in range [min..max]` reading from `--get`. */
    data class StreamVolume(val index: Int, val minIndex: Int, val maxIndex: Int)

    private val GET_VOLUME = Regex("""volume is (-?\d+) in range \[(-?\d+)\.\.(-?\d+)]""")

    /**
     * A known failure line from the volume shell commands. `cmd media_session volume --set`
     * exits 0 after VolumeCtrl prints its validation error, and `cmd`/`input` print `Error:`
     * or an uncaught exception line for bad arguments; these lines are the only reliable
     * failure signal in that case.
     */
    private val SHELL_ERROR_LINE = Regex(
        """(?m)^(?:Error:.*|java\.lang\.[A-Za-z]+Exception:.*|cmd: Can't find service:.*)$""",
    )

    /** Clamps [index] into `0..maxIndex` (`maxIndex` below 0 is treated as 0). */
    fun clampStreamIndex(index: Int, maxIndex: Int = DEFAULT_MAX_STREAM_INDEX): Int =
        index.coerceIn(0, maxIndex.coerceAtLeast(0))

    /**
     * Builds the mute/restore command for STREAM_MUSIC. `index == 0` is the mute command;
     * `index == savedIndex` restores the pre-mute level read from AudioManager.
     *
     * [maxIndex] should be `AudioManager.getStreamMaxVolume(STREAM_MUSIC)`; it defaults to
     * 15 and must be raised on devices with a larger range because VolumeCtrl
     * rejects (silently, exit 0) any index above the stream maximum.
     */
    fun setMediaStreamVolume(index: Int, maxIndex: Int = DEFAULT_MAX_STREAM_INDEX): String =
        "cmd media_session volume --stream $STREAM_MUSIC --set ${clampStreamIndex(index, maxIndex)}"

    /** Read-back command; parse with [parseGetVolume] (AOSP's `--get`, not `--show`). */
    fun getMediaStreamVolume(): String = "cmd media_session volume --stream $STREAM_MUSIC --get"

    /** One hardware volume-down key event (`KEYCODE_VOLUME_DOWN`). */
    fun volumeKeyDown(): String = "input keyevent $KEYCODE_VOLUME_DOWN"

    /** One hardware volume-up key event (`KEYCODE_VOLUME_UP`). */
    fun volumeKeyUp(): String = "input keyevent $KEYCODE_VOLUME_UP"

    /**
     * Parses the `[V] volume is N in range [min..max]` line that `cmd media_session volume
     * --get` prints. Returns null for output without that line (e.g. an error or help text)
     * or with non-numeric values; never throws. If several lines match, the last wins.
     */
    fun parseGetVolume(output: String?): StreamVolume? {
        val match = GET_VOLUME.findAll(output.orEmpty()).lastOrNull() ?: return null
        val index = match.groupValues[1].toIntOrNull() ?: return null
        val min = match.groupValues[2].toIntOrNull() ?: return null
        val max = match.groupValues[3].toIntOrNull() ?: return null
        return StreamVolume(index = index, minIndex = min, maxIndex = max)
    }

    /**
     * Returns the first known failure line emitted by `cmd media_session volume` or `input
     * keyevent`, or null when the output contains none. The Shizuku shell UserService merges
     * stderr into stdout, so VolumeCtrl's `Error:` line is present in the captured output.
     * Tuned for the volume commands above, not a general shell-error parser.
     */
    fun shellError(output: String?): String? =
        SHELL_ERROR_LINE.find(output.orEmpty())?.value?.trim()?.takeIf { it.isNotEmpty() }
}
