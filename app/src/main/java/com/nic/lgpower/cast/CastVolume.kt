package com.nic.lgpower.cast

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import com.nic.lgpower.ShizukuLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure mapping between the phone's media-volume step, TV percent and AirPlay dB. */
internal object CastVolumeMath {
    fun phonePercent(index: Int, max: Int): Int {
        if (max <= 0) return 0
        return (index.coerceIn(0, max) * 100.0 / max).roundToInt().coerceIn(0, 100)
    }

    fun phoneIndex(percent: Int, max: Int): Int {
        if (max <= 0) return 0
        return (percent.coerceIn(0, 100) * max / 100.0).roundToInt().coerceIn(0, max)
    }

    /**
     * LG's AirPlay volume law maps -30 dB..0 dB linearly to TV 0..100
     * (measured: -15 dB -> 50, -10 dB -> 67, -9.9 dB -> 67). -144 dB is muted.
     */
    fun airPlayDbToTvPercent(db: Double): Int {
        if (!db.isFinite() || db <= -60.0) return 0
        return ((db + 30.0) / 30.0 * 100.0).roundToInt().coerceIn(0, 100)
    }

    /** Inverse of [airPlayDbToTvPercent]; 0% is sent as the receiver's mute value. */
    fun airPlayDbForTvPercent(percent: Int): Double {
        val p = percent.coerceIn(0, 100)
        return if (p == 0) -144.0 else -30.0 + 30.0 * p / 100.0
    }

    /** Chromecast receiver volume level in [0,1]. */
    fun castLevelForTvPercent(percent: Int): Double = percent.coerceIn(0, 100) / 100.0
}

/** Pure decision helper for a programmatic STREAM_MUSIC write that did not stick. */
internal object PhoneVolumeWrite {
    /**
     * True when the first read-back did not match [target] and the stream was not
     * already at [target] before the write, so one retry (with FLAG_SHOW_UI) is
     * worth it. If the target was already current, a stale read is just lag.
     */
    fun shouldRetry(before: Int, target: Int, observed: Int): Boolean =
        observed != target && before != target
}

/** SharedPreferences used by the Cast screen and both casting services. */
internal object CastVolumePrefs {
    const val PREFS = "cast"
    const val KEY_LINK = "volume_link"
    const val KEY_MUTE = "mute_phone"

    fun linkEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LINK, true)

    fun mutePhone(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MUTE, true)

    fun setLinkEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LINK, enabled).apply()
    }

    fun setMutePhone(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_MUTE, enabled).apply()
    }
}

/** How the phone's STREAM_MUSIC is currently being kept silent. */
internal enum class CastMuteMethod(val wire: String) {
    /** Mute not requested, or already released. */
    NONE("none"),
    /** ADJUST_MUTE set the stream mute flag; verified with isStreamMute. */
    ADJUST_MUTE("adjust_mute"),
    /** ADJUST_MUTE was ignored; STREAM_MUSIC index is held at 0. */
    ZERO_VOLUME("volume_zero"),
    /** The stream was already muted or already at index 0 before the bridge acted. */
    ALREADY_SILENT("already_silent"),
    /** Both ADJUST_MUTE and the volume-0 fallback failed; the phone is audible. */
    FAILED("failed"),
}

/** Live state of the volume/phone-audio bridge, shown on the Cast screen. */
internal object CastVolumeMonitor {
    data class Status(
        val active: Boolean = false,
        val linkEnabled: Boolean = true,
        val mutePhoneRequested: Boolean = true,
        val audioPathActive: Boolean = false,
        /** True only when the stream is verified silent (mute flag set or index 0). */
        val phoneMuted: Boolean = false,
        /** [CastMuteMethod.wire] of the mechanism actually holding the phone silent. */
        val muteMethod: String = CastMuteMethod.NONE.wire,
        val tvVolume: Int? = null,
        val updatedAtMs: Long = 0L,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    fun publish(status: Status) {
        _status.value = status
    }

    fun reset() {
        _status.value = Status()
    }
}

/**
 * Deterministic phone-volume <-> TV-volume state machine.
 *
 * Kept free of Android types so the tricky parts — echo suppression after the
 * bridge itself moves the phone volume, vendors that ignore ADJUST_MUTE, and
 * volume keys pressed while muted — are pinned by JVM tests.
 *
 * The bridge polls STREAM_MUSIC instead of using a volume broadcast: volume keys
 * are handled by whichever app is in front, and the stream index is the one
 * source of truth for both directions. AudioPlaybackCapture (REMOTE_SUBMIX) is a
 * fixed-volume loopback path, so muting or zeroing the speaker does not silence
 * what the TV receives. Preferences are re-read while running, so the user can
 * un-mute the phone if the source app blocks capture (the "audio: silent" case).
 *
 * Rules that matter (learned on some Vivo/MediaTek phones driving an LG TV):
 *  - Try ADJUST_MUTE first and verify it with isStreamMute. If the vendor ignores
 *    it, fall back to saving the phone's current media index and
 *    setting STREAM_MUSIC to 0 with FLAG_SHOW_UI, then verify the read-back — the
 *    same mechanism LG's own MirroringVolume uses for LG Cast.
 *  - While muted by zero, any index > 0 is a key press or an app changing volume.
 *    Re-zero it immediately and never forward it to the TV. Forwarding that +1
 *    step is what used to march the TV to 100% ("airplay.service set volume 100").
 *  - Never invent a +1 step when only the mute flag changed. If a key press
 *    unmuted the stream without changing its index, re-mute and leave TV volume
 *    alone rather than guessing a direction.
 *  - A phone index write we initiated (align, TV-originated change, mute, restore)
 *    is never forwarded back to the TV, even if the platform's read lags.
 *  - If the phone was already muted or at index 0 before the cast, restore must
 *    not unexpectedly unmute it.
 */
internal class VolumeBridgeEngine(
    private val phoneMax: Int,
    initialPhoneIndex: Int,
    private val initialMuted: Boolean,
    private val readTvPercent: () -> Int?,
    private val setTvPercent: suspend (Int) -> Boolean,
    private val applyPhoneIndex: (Int) -> Int?,
    private val readPhoneIndex: () -> Int,
    private val readPhoneMuted: () -> Boolean,
    private val mutePhone: () -> Boolean,
    private val unmutePhone: () -> Unit,
    private val zeroPhoneVolume: () -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val log: (String) -> Unit = {},
) {
    @Volatile var tvPercent: Int? = null
        private set
    @Volatile var phoneMuted: Boolean = false
        private set
    @Volatile var linkEnabled: Boolean = true
        private set
    @Volatile var muteEnabled: Boolean = true
        private set
    @Volatile var audioPathActive: Boolean = false
        private set

    /** True while ADJUST_MUTE is believed to work; set false once the vendor ignores it. */
    @Volatile var muteSupported: Boolean = true
        private set

    /** True when this bridge muted the phone and should undo it (unless pre-muted). */
    @Volatile var mutedByBridge: Boolean = false
        private set

    /** True while the stream index is being held at 0 to keep the phone silent. */
    @Volatile var mutedByZero: Boolean = false
        private set

    /** Mechanism currently holding the phone silent; verified state is in [phoneMuted]. */
    @Volatile var muteMethod: CastMuteMethod = CastMuteMethod.NONE
        private set

    val initialIndex: Int get() = startIndex
    private val startIndex = initialPhoneIndex

    /** True when stop() should un-mute and put the phone back where it started. */
    val restorePhoneOnStop: Boolean get() = !initialMuted && mutedByBridge

    private val lock = Any()
    private var lastIndex = initialPhoneIndex
    private var started = false
    private var lastSetAt = 0L
    private var lastSetPercent = -1
    private var recentApply: RecentApply? = null

    /** Index to restore when "Mute phone" is turned off while casting continues. */
    private var preMuteIndex: Int? = null
    private var lastMuteFailureLogAt = -MUTE_FAILURE_LOG_MS
    private var lastMuteAttemptAt = -MUTE_RETRY_MS

    private data class RecentApply(val target: Int, val previous: Int, val at: Long)

    fun start(linkEnabled: Boolean, muteEnabled: Boolean, audioPathActive: Boolean) {
        synchronized(lock) {
            started = true
            this.linkEnabled = linkEnabled
            this.muteEnabled = muteEnabled
            this.audioPathActive = audioPathActive
            if (linkEnabled) alignFromTvLocked()
            if (shouldMuteLocked()) applyMuteLocked()
            refreshPhoneMutedLocked()
        }
    }

    /**
     * Polls the phone stream and reconciles it with the TV. Only a phone volume
     * change that is not one of our own writes is forwarded to the TV. While the
     * bridge holds the stream at index 0, a key press is re-zeroed and never
     * forwarded (so TV volume is left exactly where the user had set it).
     */
    suspend fun tick(linkEnabled: Boolean, muteEnabled: Boolean, audioPathActive: Boolean) {
        var sendToTv: Int? = null
        synchronized(lock) {
            if (!started) return
            updatePrefsLocked(linkEnabled, muteEnabled, audioPathActive)
            val timestamp = now()
            recentApply?.let { guard ->
                if (timestamp - guard.at >= APPLY_SETTLE_MS) recentApply = null
            }
            val actualIndex = readPhoneIndex()
            val muting = shouldMuteLocked()
            var zeroReaction = false

            if (muting && !mutedByZero && actualIndex == 0 && muteMethod == CastMuteMethod.FAILED) {
                // A volume-0 write can land asynchronously (notably over Bluetooth A2DP):
                // the immediate read-back said 6, but the next poll reports 0. Adopt the
                // verified silence instead of treating it as a key press and forwarding 0% to
                // the TV.
                val previousIndex = lastIndex
                mutedByZero = true
                mutedByBridge = mutedByBridge || previousIndex > 0 || (preMuteIndex ?: 0) > 0
                muteMethod = CastMuteMethod.ZERO_VOLUME
                lastIndex = 0
                recentApply = RecentApply(target = 0, previous = previousIndex, at = timestamp)
                phoneMuted = true
                log("Phone media volume reached 0 after the mute write; treating as zero-volume mute (TV unchanged)")
            }

            if (muting && mutedByZero && actualIndex > 0) {
                zeroReaction = true
                val guard = recentApply
                if (guard != null && actualIndex == guard.previous && timestamp - guard.at < APPLY_SETTLE_MS) {
                    // Read-back of our own zeroing has not landed yet; a stale
                    // non-zero index is not a key press.
                } else if (muteRetryDueLocked(timestamp)) {
                    log(
                        "Phone media volume moved to $actualIndex/$phoneMax while muted by " +
                            "volume 0; re-zeroing (TV volume unchanged)",
                    )
                    enforceZeroLocked(actualIndex, timestamp)
                }
            } else if (actualIndex != lastIndex) {
                val guard = recentApply
                if (guard != null && (actualIndex == guard.target || actualIndex == guard.previous)) {
                    // Our own write is settling: adopt the target, ignore a stale read.
                    if (actualIndex == guard.target) {
                        lastIndex = actualIndex
                        recentApply = null
                    }
                } else {
                    // Genuine external change (volume keys or another app).
                    recentApply = null
                    lastIndex = actualIndex
                    if (this.linkEnabled) sendToTv = CastVolumeMath.phonePercent(actualIndex, phoneMax)
                }
            }

            if (muting) {
                if (!zeroReaction) reassertMuteLocked()
            } else if (mutedByZero) {
                // Defensive: updatePrefsLocked normally releases the guard.
                mutedByZero = false
                muteMethod = CastMuteMethod.NONE
            }
            refreshPhoneMutedLocked()
        }

        val target = sendToTv ?: return
        val timestamp = now()
        val previous = synchronized(lock) {
            if (!started) return
            val previousPercent = tvPercent
            tvPercent = target
            lastSetAt = timestamp
            lastSetPercent = target
            previousPercent
        }
        val ok = runCatching { setTvPercent(target) }.getOrDefault(false)
        synchronized(lock) {
            if (!started) return
            if (ok) {
                log("Phone volume -> TV $target%")
            } else {
                if (tvPercent == target) tvPercent = previous
                log("TV volume update to $target% failed")
            }
            // A volume key may have unmuted the stream while the TV write was in flight.
            if (shouldMuteLocked()) {
                if (mutedByZero) {
                    val index = readPhoneIndex()
                    if (index > 0) enforceZeroLocked(index, now())
                } else {
                    reassertMuteLocked()
                }
            }
            refreshPhoneMutedLocked()
        }
    }

    /** Called when the TV reports a volume change (Chromecast events, AirPlay polls). */
    fun onTvVolumeChanged(percent: Int) {
        synchronized(lock) {
            if (!started || !linkEnabled) return
            // Poll fallback re-reports the level every couple of seconds; a
            // known unchanged value must not reset the self-write guard.
            if (percent == tvPercent) return
            val timestamp = now()
            if (timestamp - lastSetAt < ECHO_WINDOW_MS && abs(percent - lastSetPercent) <= ECHO_TOLERANCE) {
                return
            }
            tvPercent = percent
            if (shouldMuteLocked() && mutedByZero) {
                // Never write the aligned level to the stream while it is held at
                // 0: save it for unmute instead, and keep the phone silent.
                val target = CastVolumeMath.phoneIndex(percent, phoneMax)
                preMuteIndex = target
                lastIndex = 0
                val index = readPhoneIndex()
                if (index > 0) {
                    log("Phone media volume moved to $index/$phoneMax before TV volume change; re-zeroing")
                    enforceZeroLocked(index, timestamp)
                }
                log("TV volume -> $percent% (phone kept at 0 while muted; unmute target $target/$phoneMax)")
            } else {
                alignPhoneLocked(percent)
                if (shouldMuteLocked()) reassertMuteLocked()
                log("TV volume -> $percent% (phone $lastIndex/$phoneMax, mute=${muteMethod.wire})")
            }
            refreshPhoneMutedLocked()
        }
    }

    /**
     * Completes a cast-stop restore synchronously. Returns true when the phone
     * was un-muted and restored to [initialIndex]. Safe to call more than once.
     */
    fun restoreOnStop(): Boolean {
        synchronized(lock) {
            if (!started) return false
            started = false
            val shouldRestore = restorePhoneOnStop
            val wasMethod = muteMethod
            val wasMutedByBridge = mutedByBridge
            val before = readPhoneIndex()
            if (shouldRestore) {
                releaseMuteLocked("Stop", initialIndex)
            } else {
                val muted = readPhoneMuted()
                mutedByZero = false
                mutedByBridge = false
                preMuteIndex = null
                muteMethod = CastMuteMethod.NONE
                phoneMuted = muted || readPhoneIndex() == 0
                log(
                    "Stop; phone media left as-is (index $before/$phoneMax, streamMuted=$muted, " +
                        "was=$wasMethod.wire, mutedByBridge=$wasMutedByBridge, initialMuted=$initialMuted)",
                )
            }
            return shouldRestore
        }
    }

    private fun updatePrefsLocked(linkEnabled: Boolean, muteEnabled: Boolean, audioPathActive: Boolean) {
        val wasMuting = shouldMuteLocked()
        val linkChanged = linkEnabled != this.linkEnabled
        val muteChanged = muteEnabled != this.muteEnabled
        val audioChanged = audioPathActive != this.audioPathActive
        this.linkEnabled = linkEnabled
        this.muteEnabled = muteEnabled
        this.audioPathActive = audioPathActive
        if (linkChanged) {
            if (linkEnabled) {
                alignFromTvLocked()
                if (shouldMuteLocked()) reassertMuteLocked()
            }
            log("Volume link -> $linkEnabled")
        }
        if (muteChanged) log("Mute phone -> $muteEnabled")
        if (audioChanged) log("Audio path active -> $audioPathActive")
        val nowMuting = shouldMuteLocked()
        if (nowMuting && !wasMuting) {
            applyMuteLocked()
        } else if (!nowMuting && wasMuting) {
            releaseMuteLocked(
                reason = "Mute phone -> off (mute=$muteEnabled audioPath=$audioPathActive)",
                targetIndex = preMuteIndex ?: lastIndex,
            )
        }
    }

    private fun shouldMuteLocked(): Boolean = muteEnabled && audioPathActive

    private fun effectiveMuteLocked(): Boolean = readPhoneMuted() || readPhoneIndex() == 0

    private fun refreshPhoneMutedLocked() {
        phoneMuted = effectiveMuteLocked()
    }

    private fun alignFromTvLocked() {
        val tv = runCatching { readTvPercent() }.getOrNull() ?: return
        tvPercent = tv
        alignPhoneLocked(tv)
    }

    private fun alignPhoneLocked(percent: Int) {
        val target = CastVolumeMath.phoneIndex(percent, phoneMax)
        if (shouldMuteLocked() && mutedByZero) {
            // Do not raise STREAM_MUSIC out of a zero mute just to align it:
            // remember the target for unmute and leave the stream at 0.
            preMuteIndex = target
            lastIndex = 0
            log("Phone volume alignment deferred while muted by volume 0 (target $target/$phoneMax saved for unmute)")
            return
        }
        if (initialMuted && readPhoneMuted()) {
            // A phone muted before the cast must not be raised or un-muted by
            // alignment; stop() must leave it exactly as it started.
            log("Phone volume alignment deferred while phone was muted before the cast (target $target/$phoneMax)")
            return
        }
        if (shouldMuteLocked() && initialIndex == 0 && !mutedByBridge) {
            // A phone that started silent at index 0 must not be raised out of
            // silence just to align before muting.
            log("Phone volume alignment deferred while phone starts at volume 0 (target $target/$phoneMax)")
            return
        }
        val before = readPhoneIndex()
        val written = applyPhoneIndex(target)
        val observed = written ?: readPhoneIndex()
        lastIndex = observed
        recentApply = RecentApply(target = target, previous = before, at = now())
        if (shouldMuteLocked() && mutedByBridge) preMuteIndex = observed
        if (observed != target) {
            log("Phone volume write wanted $target, phone reports $observed (was $before)")
        }
    }

    /**
     * Keeps the phone silent when mute is wanted. Handles flag-mute re-application,
     * retries a failed mute (never short-circuiting on a stale muteSupported=false),
     * and enters zero-volume enforcement when the stream is already at index 0.
     */
    private fun reassertMuteLocked() {
        if (!shouldMuteLocked()) return
        when {
            mutedByZero -> {
                val index = readPhoneIndex()
                if (index > 0) {
                    val timestamp = now()
                    if (muteRetryDueLocked(timestamp)) enforceZeroLocked(index, timestamp)
                } else if (muteMethod == CastMuteMethod.FAILED || muteMethod == CastMuteMethod.NONE) {
                    mutedByBridge = mutedByBridge || (preMuteIndex ?: 0) > 0
                    muteMethod = CastMuteMethod.ZERO_VOLUME
                }
            }
            mutedByBridge && muteMethod == CastMuteMethod.ADJUST_MUTE -> {
                if (!readPhoneMuted()) {
                    // First key press often only clears the mute flag; re-mute
                    // without guessing a TV step if the index did not move.
                    applyMuteLocked()
                }
            }
            else -> {
                if (!effectiveMuteLocked()) {
                    // Not muted yet (e.g. an earlier mute failed, or a key press
                    // unmuted a pre-muted stream): apply now, but do not hammer the
                    // platform every 120 ms if both mute mechanisms were rejected.
                    val timestamp = now()
                    if (muteRetryDueLocked(timestamp)) applyMuteLocked()
                } else if (!readPhoneMuted() && readPhoneIndex() == 0 && !mutedByBridge) {
                    mutedByZero = true
                    muteMethod = CastMuteMethod.ALREADY_SILENT
                }
            }
        }
    }

    /**
     * A verified mute is re-applied immediately (a key press must not leave the
     * phone audible for long). Only a FAILED mute is retried at a bounded rate:
     * on some vendor builds, both mechanisms were rejected and the old per-tick
     * retry issued 256 setStreamVolume calls / 35 s, flooding the log and volume UI.
     */
    private fun muteRetryDueLocked(timestamp: Long): Boolean =
        muteMethod != CastMuteMethod.FAILED || timestamp - lastMuteAttemptAt >= MUTE_RETRY_MS

    /**
     * Applies the phone mute: ADJUST_MUTE first, then the volume-0 fallback LG's
     * MirroringVolume uses. Logs exactly which mechanism worked, or that both
     * failed, so diagnostics never claim the phone is muted when it is not.
     */
    private fun applyMuteLocked() {
        lastMuteAttemptAt = now()
        if (!mutedByBridge && !mutedByZero) {
            val index = readPhoneIndex()
            val muted = readPhoneMuted()
            if (muted || index == 0) {
                // Already silent before the bridge acted: report it, and never
                // unmute it later. Keep enforcing zero if that is why it is silent.
                mutedByZero = !muted
                muteMethod = CastMuteMethod.ALREADY_SILENT
                phoneMuted = true
                if (index > 0) preMuteIndex = index
                log(
                    if (muted) "Phone media already muted before cast; leaving it muted"
                    else "Phone media volume already 0 before cast; enforcing zero-volume mute",
                )
                return
            }
        }
        if (mutedByZero) {
            val index = readPhoneIndex()
            if (index > 0 && !readPhoneMuted()) {
                enforceZeroLocked(index, now())
            } else {
                mutedByBridge = mutedByBridge || index > 0
                muteMethod = if (index == 0) CastMuteMethod.ZERO_VOLUME else CastMuteMethod.ADJUST_MUTE
                phoneMuted = index == 0 || readPhoneMuted()
            }
            return
        }
        val beforeIndex = readPhoneIndex()
        val beforeMuted = readPhoneMuted()
        if (beforeMuted) {
            mutedByBridge = true
            muteMethod = if (muteSupported) CastMuteMethod.ADJUST_MUTE else CastMuteMethod.ALREADY_SILENT
            if (preMuteIndex == null) preMuteIndex = beforeIndex
            phoneMuted = true
            return
        }
        if (beforeIndex == 0) {
            mutedByZero = true
            muteMethod = if (mutedByBridge) CastMuteMethod.ZERO_VOLUME else CastMuteMethod.ALREADY_SILENT
            if (preMuteIndex == null) preMuteIndex = 0
            phoneMuted = true
            return
        }
        // Remember the level to return to if the user turns mute off while
        // casting, even if both mute attempts end up failing.
        preMuteIndex = beforeIndex
        if (muteSupported) {
            val adjusted = runCatching { mutePhone() }.getOrDefault(false)
            val afterMuted = readPhoneMuted()
            val afterIndex = readPhoneIndex()
            if (adjusted || afterMuted) {
                if (afterIndex != beforeIndex) {
                    lastIndex = afterIndex
                    recentApply = RecentApply(target = afterIndex, previous = beforeIndex, at = now())
                }
                mutedByBridge = true
                mutedByZero = false
                muteMethod = CastMuteMethod.ADJUST_MUTE
                preMuteIndex = beforeIndex
                phoneMuted = true
                log("Phone media muted via ADJUST_MUTE (index $afterIndex/$phoneMax, streamMuted=true)")
                return
            }
            muteSupported = false
            log("ADJUST_MUTE ignored (isStreamMute=false); falling back to STREAM_MUSIC volume 0")
        }
        muteByZeroFallbackLocked(beforeIndex, "Phone media")
    }

    /** Saves the current index and sets STREAM_MUSIC to 0; verifies the read-back. */
    private fun muteByZeroFallbackLocked(savedIndex: Int, subject: String) {
        lastMuteAttemptAt = now()
        val zeroed = runCatching { zeroPhoneVolume() }.getOrDefault(false)
        val afterIndex = readPhoneIndex()
        val afterMuted = readPhoneMuted()
        if (afterIndex == 0 || afterMuted) {
            lastIndex = afterIndex
            recentApply = RecentApply(target = afterIndex, previous = savedIndex, at = now())
            mutedByBridge = true
            mutedByZero = afterIndex == 0
            muteMethod = if (afterIndex == 0) CastMuteMethod.ZERO_VOLUME else CastMuteMethod.ADJUST_MUTE
            preMuteIndex = savedIndex
            phoneMuted = true
            log(
                "$subject muted via STREAM_MUSIC volume 0 (saved index $savedIndex/$phoneMax, " +
                    "read-back $afterIndex, streamMuted=$afterMuted)",
            )
        } else if (zeroed) {
            // The write callback verified 0, but our read still lags; treat as
            // zero-muted and let tick() adopt the read-back.
            lastIndex = 0
            recentApply = RecentApply(target = 0, previous = savedIndex, at = now())
            mutedByBridge = true
            mutedByZero = true
            muteMethod = CastMuteMethod.ZERO_VOLUME
            preMuteIndex = savedIndex
            phoneMuted = false
            log("Volume-0 mute write accepted but read-back is $afterIndex/$phoneMax; will verify on next tick")
        } else {
            muteMethod = CastMuteMethod.FAILED
            phoneMuted = false
            logMuteFailure(
                "$subject mute FAILED: ADJUST_MUTE ignored and STREAM_MUSIC volume 0 did not " +
                    "stick (index $afterIndex/$phoneMax; phone audio remains audible)",
            )
        }
    }

    /**
     * Re-applies zero-volume mute after the stream index was raised externally
     * (volume key or another app). Keeps the pre-mute index for a later unmute
     * and never forwards the key-press index to the TV.
     */
    private fun enforceZeroLocked(observedIndex: Int, timestamp: Long) {
        lastMuteAttemptAt = timestamp
        val saved = preMuteIndex?.takeIf { it > 0 } ?: lastIndex.takeIf { it > 0 }
        val zeroed = runCatching { zeroPhoneVolume() }.getOrDefault(false)
        val afterIndex = readPhoneIndex()
        val afterMuted = readPhoneMuted()
        if (afterIndex == 0 || afterMuted) {
            lastIndex = afterIndex
            recentApply = RecentApply(target = afterIndex, previous = observedIndex, at = timestamp)
            mutedByZero = afterIndex == 0
            mutedByBridge = mutedByBridge || saved != null
            muteMethod = if (afterIndex == 0) CastMuteMethod.ZERO_VOLUME else CastMuteMethod.ADJUST_MUTE
            if (saved != null && saved > 0) preMuteIndex = saved
            phoneMuted = true
            log(
                "Re-zeroed phone media volume (was $observedIndex -> $afterIndex/$phoneMax, " +
                    "streamMuted=$afterMuted; TV volume unchanged)",
            )
        } else if (zeroed) {
            lastIndex = 0
            recentApply = RecentApply(target = 0, previous = observedIndex, at = timestamp)
            mutedByZero = true
            mutedByBridge = mutedByBridge || saved != null
            muteMethod = CastMuteMethod.ZERO_VOLUME
            if (saved != null && saved > 0) preMuteIndex = saved
            phoneMuted = false
            log("Volume-0 re-zero write accepted but read-back is $afterIndex/$phoneMax; will verify on next tick")
        } else {
            recentApply = null
            mutedByZero = true
            muteMethod = CastMuteMethod.FAILED
            phoneMuted = false
            logMuteFailure(
                "Could not re-zero phone media volume (read-back $afterIndex/$phoneMax, " +
                    "streamMuted=$afterMuted); phone audio may be audible",
            )
        }
    }

    /**
     * Unmutes (when needed), restores [targetIndex], and clears the mute state.
     * Used both for "Mute phone" off while running (target = linked pre-mute
     * index) and for stop (target = initial pre-cast index).
     */
    private fun releaseMuteLocked(reason: String, targetIndex: Int) {
        val wasMethod = muteMethod
        val wasMutedByBridge = mutedByBridge
        val wasFlagMuted = readPhoneMuted()
        val before = readPhoneIndex()
        val target = targetIndex.coerceIn(0, phoneMax)
        var restoreOk = true
        if (wasMutedByBridge && !initialMuted) {
            var unmuted = false
            if (wasFlagMuted || wasMethod == CastMuteMethod.ADJUST_MUTE) {
                unmutePhone()
                unmuted = true
            }
            val observed = applyPhoneIndex(target) ?: readPhoneIndex()
            lastIndex = observed
            recentApply = RecentApply(target = target, previous = before, at = now())
            restoreOk = observed == target
            log(
                "$reason; restored phone media volume $before -> $observed/$phoneMax " +
                    "(target $target, unmuteAttempted=$unmuted, stillMuted=${readPhoneMuted()}, " +
                    "was=$wasMethod.wire)",
            )
            if (!restoreOk) {
                log("Restore write wanted $target/$phoneMax, phone reports $observed")
            }
        } else {
            log(
                "$reason; phone media left as-is (index $before/$phoneMax, streamMuted=$wasFlagMuted, " +
                    "was=$wasMethod.wire, mutedByBridge=$wasMutedByBridge, initialMuted=$initialMuted)",
            )
        }
        mutedByZero = false
        preMuteIndex = null
        muteMethod = CastMuteMethod.NONE
        // If a running restore failed, keep ownership so stop() retries the
        // original index; otherwise the bridge no longer owes the phone anything.
        mutedByBridge = wasMutedByBridge && !initialMuted && !restoreOk
        refreshPhoneMutedLocked()
    }

    private fun logMuteFailure(message: String) {
        val timestamp = now()
        if (timestamp - lastMuteFailureLogAt >= MUTE_FAILURE_LOG_MS) {
            lastMuteFailureLogAt = timestamp
            log(message)
        }
    }

    private companion object {
        const val APPLY_SETTLE_MS = 700L
        const val ECHO_WINDOW_MS = 900L
        const val ECHO_TOLERANCE = 2
        const val MUTE_FAILURE_LOG_MS = 5_000L
        const val MUTE_RETRY_MS = 1_500L
    }
}

/**
 * Android wrapper that keeps the phone's media volume and the TV's volume in
 * step while casting, and (optionally) mutes the phone's media stream so the TV
 * is the only speaker.
 *
 * Volume keys are observed by polling STREAM_MUSIC (the stream index is the
 * source of truth for both directions). Muting tries ADJUST_MUTE and, when a
 * vendor build ignores it, falls back to the
 * volume-0 + FLAG_SHOW_UI mechanism LG's own MirroringVolume uses, saving and
 * restoring the media index. AudioPlaybackCapture sits before device
 * volume/mute, so muting the speaker does not silence the TV feed.
 */
internal class CastVolumeBridge(
    private val context: Context,
    private val readTvPercent: () -> Int?,
    private val setTvPercent: suspend (Int) -> Boolean,
    /**
     * False for LG Cast: its TV volume is owned by the TV's Screen Share receiver, so this
     * bridge only mutes/restores the phone. Keeping the engine's link off stops phone volume
     * keys from being forwarded into a TV volume path that does not exist.
     */
    private val linkVolume: Boolean = true,
) {
    private val tag = "CastVolume"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)

    private var engine: VolumeBridgeEngine? = null
    private var mediaMax = 1
    private var initialIndex = 0
    private var initialMuted = false
    private var lastObservedIndex = 0
    private var lastPrefsAt = 0L
    private var started = false
    private var stopped = false
    private var lastDiagMuteState: String? = null
    private var outputRoute = "unknown"
    /** How the last volume-0 mute was achieved: direct, shizuku, adjust_lower. */
    @Volatile private var mutePath: String = ""
    private val shizuku = ShizukuVolume(context)
    private var shizukuNotice: String? = null

    fun start(audioPathActive: Boolean) {
        if (started) return
        started = true
        val manager = audio
        if (manager == null) {
            Log.w(tag, "No AudioManager; volume pairing disabled")
            publish()
            return
        }
        mediaMax = runCatching { manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(1).coerceAtLeast(1)
        initialIndex = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        initialMuted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
        lastObservedIndex = initialIndex
        outputRoute = describeOutputs(manager)
        // Bind Shizuku off the main thread before the bridge starts, so the very first mute
        // attempt has the fallback ready on phones (Vivo/OriginOS) that reject background
        // volume writes. No-op when Shizuku is not running or permission was not granted.
        if (CastVolumePrefs.mutePhone(context)) shizuku.prepare()
        Log.i(
            tag,
            "Volume bridge start: link=${linkVolume && CastVolumePrefs.linkEnabled(context)} " +
                "mutePhone=${CastVolumePrefs.mutePhone(context)} audioPath=$audioPathActive " +
                "phone=$initialIndex/$mediaMax phoneMuted=$initialMuted route=$outputRoute " +
                "shizukuVolume=${shizukuAvailability()}",
        )

        val bridgeEngine = VolumeBridgeEngine(
            phoneMax = mediaMax,
            initialPhoneIndex = initialIndex,
            initialMuted = initialMuted,
            readTvPercent = readTvPercent,
            setTvPercent = setTvPercent,
            applyPhoneIndex = { index -> setMediaVolume(manager, index) },
            readPhoneIndex = { readIndex(manager) },
            readPhoneMuted = { isMediaMuted(manager) },
            mutePhone = { muteMedia(manager) },
            unmutePhone = { unmuteMedia(manager) },
            zeroPhoneVolume = { zeroMediaVolume(manager) },
            now = { SystemClock.elapsedRealtime() },
            log = { Log.i(tag, it) },
        )
        engine = bridgeEngine

        scope.launch {
            try {
                bridgeEngine.start(
                    linkEnabled = linkVolume && CastVolumePrefs.linkEnabled(context),
                    muteEnabled = CastVolumePrefs.mutePhone(context),
                    audioPathActive = audioPathActive,
                )
                publish()
                while (isActive && !stopped) {
                    delay(POLL_MS)
                    tick(bridgeEngine)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(tag, "Volume bridge stopped", e)
            }
        }
    }

    /** Called by the cast session when the TV reports its own volume changed. */
    fun onTvVolumeChanged(percent: Int) {
        val bridgeEngine = engine ?: return
        if (!started || stopped) return
        bridgeEngine.onTvVolumeChanged(percent)
        publish()
    }

    fun stop() {
        stopped = true
        if (!started) {
            CastVolumeMonitor.reset()
            return
        }
        started = false
        scope.cancel()
        val bridgeEngine = engine
        val restored = bridgeEngine?.restoreOnStop() ?: false
        runCatching { shizuku.close() }
        publish()
        Log.i(
            tag,
            "Volume bridge stopped (restored=$restored phone=${bridgeEngine?.initialIndex ?: initialIndex}/$mediaMax " +
                "muted=$initialMuted mutedByBridge=${bridgeEngine?.mutedByBridge ?: false} " +
                "muteMethod=${bridgeEngine?.muteMethod?.wire ?: CastMuteMethod.NONE.wire} " +
                "phoneMuted=${bridgeEngine?.phoneMuted ?: false})",
        )
        CastVolumeMonitor.reset()
        lastDiagMuteState = null
    }

    private suspend fun tick(bridgeEngine: VolumeBridgeEngine) {
        val manager = audio ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPrefsAt >= PREFS_INTERVAL_MS) {
            lastPrefsAt = now
        }
        bridgeEngine.tick(
            linkEnabled = linkVolume && CastVolumePrefs.linkEnabled(context),
            muteEnabled = CastVolumePrefs.mutePhone(context),
            audioPathActive = bridgeEngine.audioPathActive,
        )
        readIndex(manager)
        publish()
    }

    private fun readIndex(manager: AudioManager): Int {
        val actual = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(lastObservedIndex)
        lastObservedIndex = actual
        return actual
    }

    private fun isMediaMuted(manager: AudioManager): Boolean =
        runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)

    /**
     * Writes STREAM_MUSIC and returns the read-back.
     *
     * Direct writes are tried twice (plain, then FLAG_SHOW_UI — the flag LG's MirroringVolume
     * uses). Some vendor builds log every one of those writes as a no-op while the app is in
     * the background, so the remaining fallbacks are: Shizuku
     * (`cmd media_session volume --set ...`, then volume key events) and finally
     * ADJUST_RAISE/LOWER, which some OEM builds honour when they reject setStreamVolume.
     */
    private fun setMediaVolume(manager: AudioManager, target: Int): Int? {
        val before = readIndex(manager)
        val first = runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            readIndex(manager)
        }.onFailure { Log.w(tag, "Could not set phone media volume to $target", it) }.getOrNull()
        if (isTargetReached(manager, target)) return first
        if (PhoneVolumeWrite.shouldRetry(before, target, first ?: before)) {
            val second = runCatching {
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                readIndex(manager)
            }.onFailure { Log.w(tag, "Retry of phone media volume write to $target failed", it) }.getOrNull()
            Log.i(
                tag,
                "Phone volume write retry: wanted $target (was $before), first=${first ?: "error"}, " +
                    "second=${second ?: "error"}${if (second == target) " via FLAG_SHOW_UI" else " (still not applied)"}",
            )
            if (isTargetReached(manager, target)) return second
        }
        val afterDirect = readIndex(manager)
        if (isTargetReached(manager, target)) return afterDirect
        if (afterDirect != target) {
            if (tryShizukuVolume(manager, target, "set")) return readIndex(manager)
            if (adjustWithKeys(manager, target, "set")) return readIndex(manager)
        }
        return readIndex(manager)
    }

    private fun isTargetReached(manager: AudioManager, target: Int): Boolean =
        readIndex(manager) == target || (target == 0 && isMediaMuted(manager))

    /**
     * Mute fallback used when ADJUST_MUTE / setStreamMute are ignored.
     *
     * On some vendor builds the direct `setStreamVolume(STREAM_MUSIC, 0, FLAG_SHOW_UI)` write is
     * also a no-op when called from our background service. The layers here are, in order:
     * direct volume 0, Shizuku shell (including key events), then ADJUST_LOWER. Each level is
     * verified by reading STREAM_MUSIC / isStreamMute back, so `muteMethod=failed` is only
     * reported when the phone really is still audible. A partial ADJUST_LOWER is rolled back.
     */
    private fun zeroMediaVolume(manager: AudioManager): Boolean {
        val before = readIndex(manager)
        if (before == 0 || isMediaMuted(manager)) {
            mutePath = if (isMediaMuted(manager)) "already_muted" else "already_zero"
            Log.i(tag, "Phone media already silent before mute write (index=$before/$mediaMax)")
            return true
        }
        // 1) LG's own MirroringVolume mechanism: STREAM_MUSIC = 0 with FLAG_SHOW_UI.
        val direct = runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
        }.onFailure { Log.w(tag, "Could not zero phone media volume for mute", it) }.isSuccess
        var observed = readIndex(manager)
        var muted = isMediaMuted(manager)
        if (observed == 0 || muted) {
            mutePath = "direct"
            Log.i(tag, "Volume-0 mute write verified via direct setStreamVolume: STREAM_MUSIC=$observed/$mediaMax (streamMuted=$muted)")
            return true
        }
        Log.w(
            tag,
            "Direct volume-0 mute write${if (direct) "" else " (failed)"} read back " +
                "STREAM_MUSIC=$observed/$mediaMax (streamMuted=$muted); trying fallbacks",
        )
        // 2) Shizuku shell: works on Vivo/OriginOS where background volume writes are ignored.
        if (tryShizukuVolume(manager, 0, "mute")) {
            Log.i(tag, "Volume-0 mute verified via Shizuku ($mutePath): STREAM_MUSIC=${readIndex(manager)}/$mediaMax")
            return true
        }
        // 3) Step down through ADJUST_LOWER; some builds reject setStreamVolume but honour this.
        if (adjustWithKeys(manager, 0, "mute")) {
            mutePath = "adjust_lower"
            Log.i(tag, "Volume-0 mute verified via ADJUST_LOWER: STREAM_MUSIC=${readIndex(manager)}/$mediaMax")
            return true
        }
        observed = readIndex(manager)
        if (observed != before) {
            Log.w(tag, "Mute fallbacks left STREAM_MUSIC=$observed/$mediaMax (was $before); restoring pre-mute index")
            restoreBestEffort(manager, before)
        }
        return false
    }

    /**
     * Shizuku fallback: set STREAM_MUSIC through the ADB shell user, verify the read-back, then
     * fall back to injected volume key events if `cmd media_session` is unavailable or ignored.
     */
    private fun tryShizukuVolume(manager: AudioManager, target: Int, why: String): Boolean {
        if (!shizuku.isAvailable()) {
            noteShizukuUnavailable(shizukuAvailability())
            return false
        }
        shizuku.prepare()
        if (!shizuku.awaitReady(SHIZUKU_BIND_WAIT_MS)) {
            noteShizukuUnavailable("shell service did not connect")
            return false
        }
        val command = ShizukuVolumeCommands.setMediaStreamVolume(target, mediaMax)
        val result = shizuku.run(command, SHIZUKU_COMMAND_TIMEOUT_MS)
        Log.i(
            tag,
            "Shizuku volume $why: cmd=\"$command\" invoked=${result.invoked} exit=${result.exitCode} " +
                "timedOut=${result.timedOut} ms=${result.durationMs} " +
                "out=${clipForLog(result.output)} err=${clipForLog(result.error.orEmpty())}",
        )
        // Exit code 0 is not proof of success: AOSP VolumeCtrl rejects an out-of-range index
        // (or an unknown subcommand) with an Error: line and still returns 0. ShizukuVolume
        // folds those lines into result.error; only a clean exit may skip the key-event fallback.
        if (result.invoked && !result.timedOut && result.exitCode == 0 && result.error == null) {
            Thread.sleep(SHIZUKU_SETTLE_MS)
            val observed = readIndex(manager)
            val muted = isMediaMuted(manager)
            if (observed == target || (target == 0 && muted)) {
                if (target == 0) mutePath = "shizuku"
                return true
            }
            // AudioService may apply a shell write a little after the process exits; one short
            // extra wait avoids firing volume key events on top of an already-applied change.
            Thread.sleep(SHIZUKU_SETTLE_SLOW_MS)
            val settled = readIndex(manager)
            val settledMuted = isMediaMuted(manager)
            if (settled == target || (target == 0 && settledMuted)) {
                if (target == 0) mutePath = "shizuku"
                Log.i(tag, "Shizuku volume $why applied after a short settle (STREAM_MUSIC=$settled/$mediaMax)")
                return true
            }
            Log.w(
                tag,
                "Shizuku volume $why command exited 0 but read-back is STREAM_MUSIC=$settled/$mediaMax " +
                    "(streamMuted=$settledMuted, wanted $target); trying volume key events",
            )
        }
        if (shizukuVolumeWithKeyEvents(manager, target, why)) {
            if (target == 0) mutePath = "shizuku_key"
            return true
        }
        return false
    }

    /** Injects KEYCODE_VOLUME_DOWN/UP as the ADB shell user until STREAM_MUSIC reaches [target]. */
    private fun shizukuVolumeWithKeyEvents(manager: AudioManager, target: Int, why: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + SHIZUKU_KEY_BUDGET_MS
        var current = readIndex(manager)
        var steps = 0
        while (current != target && steps < MAX_VOLUME_KEY_STEPS && SystemClock.elapsedRealtime() < deadline) {
            val command = if (current > target) {
                ShizukuVolumeCommands.volumeKeyDown()
            } else {
                ShizukuVolumeCommands.volumeKeyUp()
            }
            val result = shizuku.run(command, SHIZUKU_COMMAND_TIMEOUT_MS)
            if (result.error != null) {
                Log.w(tag, "Shizuku volume key failed: ${clipForLog(result.error)}")
                return false
            }
            val next = waitForIndexChange(manager, current)
            if (next == current) {
                Log.w(
                    tag,
                    "Shizuku $why key event did not move STREAM_MUSIC ($current/$mediaMax); " +
                        "stopping (screen may be locked or the event was blocked)",
                )
                break
            }
            current = next
            steps++
        }
        val ok = current == target || (target == 0 && isMediaMuted(manager))
        Log.i(tag, "Shizuku $why key events: steps=$steps STREAM_MUSIC=$current/$mediaMax wanted=$target ok=$ok")
        return ok
    }

    /**
     * `input keyevent` returns once the event is injected, but AudioService/vendor volume UI may
     * apply the step a little later. Poll briefly before concluding the key was blocked.
     */
    private fun waitForIndexChange(manager: AudioManager, current: Int): Int {
        val deadline = SystemClock.elapsedRealtime() + SHIZUKU_KEY_SETTLE_MS
        while (true) {
            Thread.sleep(60)
            val next = readIndex(manager)
            if (next != current || SystemClock.elapsedRealtime() >= deadline) return next
        }
    }

    /**
     * ADJUST_LOWER / ADJUST_RAISE fallback for builds that reject direct setStreamVolume. Bounded
     * to the stream's 0..mediaMax range and a short time budget so it never spins.
     */
    private fun adjustWithKeys(manager: AudioManager, target: Int, why: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ADJUST_BUDGET_MS
        var current = readIndex(manager)
        var steps = 0
        while (current != target && steps < mediaMax && SystemClock.elapsedRealtime() < deadline) {
            val direction = if (current > target) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE
            runCatching {
                manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            }.onFailure { Log.w(tag, "adjustStreamVolume($direction) failed", it) }
            Thread.sleep(ADJUST_SETTLE_MS)
            val next = readIndex(manager)
            if (next == current) break
            current = next
            steps++
        }
        val ok = current == target || (target == 0 && isMediaMuted(manager))
        if (ok) {
            Log.i(tag, "Phone volume $why adjusted with ADJUST_* (steps=$steps, index=$current/$mediaMax)")
        } else if (steps > 0) {
            Log.w(tag, "Phone volume $why ADJUST_* stopped at $current/$mediaMax (wanted $target, steps=$steps)")
        }
        return ok
    }

    /** Best-effort rollback after a partial fallback, used only when mute ultimately fails. */
    private fun restoreBestEffort(manager: AudioManager, index: Int) {
        runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, index, AudioManager.FLAG_SHOW_UI) }
        if (readIndex(manager) == index) return
        if (shizuku.isAvailable()) {
            shizuku.prepare()
            if (shizuku.awaitReady(1_000L)) {
                shizuku.run(ShizukuVolumeCommands.setMediaStreamVolume(index, mediaMax), SHIZUKU_COMMAND_TIMEOUT_MS)
                Thread.sleep(SHIZUKU_SETTLE_MS)
            }
        }
        Log.i(tag, "Best-effort restore wanted STREAM_MUSIC=$index/$mediaMax, reads ${readIndex(manager)}")
    }

    /**
     * Tries ADJUST_MUTE (plain then FLAG_SHOW_UI) and the deprecated setStreamMute. Returns true
     * only when isStreamMute confirms the flag; the volume-0 fallback runs from the engine when
     * this returns false.
     */
    private fun muteMedia(manager: AudioManager): Boolean {
        for (flags in intArrayOf(0, AudioManager.FLAG_SHOW_UI)) {
            runCatching {
                manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, flags)
            }.onFailure { Log.w(tag, "ADJUST_MUTE(flags=$flags) failed", it) }
            if (isMediaMuted(manager)) {
                mutePath = if (flags == 0) "adjust_mute" else "adjust_mute_ui"
                Log.i(tag, "ADJUST_MUTE${if (flags == 0) "" else " with FLAG_SHOW_UI"} verified (streamMuted=true)")
                return true
            }
        }
        // Deprecated public API; some vendor builds route it differently from ADJUST_MUTE.
        @Suppress("DEPRECATION")
        val setMute = runCatching { manager.setStreamMute(AudioManager.STREAM_MUSIC, true) }
        setMute.onFailure { Log.w(tag, "setStreamMute(STREAM_MUSIC,true) failed", it) }
        if (isMediaMuted(manager)) {
            mutePath = "set_stream_mute"
            Log.i(tag, "setStreamMute(STREAM_MUSIC,true) verified (streamMuted=true)")
            return true
        }
        Log.i(tag, "ADJUST_MUTE ignored (isStreamMute=false); falling back to STREAM_MUSIC volume 0")
        return false
    }

    private fun unmuteMedia(manager: AudioManager) {
        runCatching {
            manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            if (isMediaMuted(manager)) {
                Log.i(tag, "ADJUST_UNMUTE did not clear the mute flag; retrying with FLAG_SHOW_UI")
                manager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE,
                    AudioManager.FLAG_SHOW_UI,
                )
            }
            if (isMediaMuted(manager)) {
                @Suppress("DEPRECATION")
                manager.setStreamMute(AudioManager.STREAM_MUSIC, false)
            }
        }.onFailure { Log.w(tag, "Could not unmute phone media stream", it) }
        if (!isMediaMuted(manager)) {
            Log.i(tag, "Phone media unmuted (was mutePath=${mutePath.ifEmpty { "none" }})")
        }
    }

    private fun noteShizukuUnavailable(detail: String) {
        val message = "Shizuku volume fallback unavailable: $detail"
        if (shizukuNotice != message) {
            shizukuNotice = message
            Log.w(tag, message)
        }
    }

    private fun shizukuAvailability(): String = when {
        shizuku.isAvailable() -> "available"
        !ShizukuLogs.isShizukuRunning() -> "not-running"
        ShizukuLogs.isUnsupported() -> "unsupported"
        else -> "permission-missing"
    }

    private fun clipForLog(text: String, max: Int = 160): String {
        val flat = text.replace('\n', ' ').replace('\r', ' ').trim()
        return if (flat.length <= max) flat else flat.take(max) + "…"
    }

    private fun publish() {
        val bridgeEngine = engine
        val mutedNow = bridgeEngine?.phoneMuted ?: false
        val method = bridgeEngine?.muteMethod ?: CastMuteMethod.NONE
        val status = CastVolumeMonitor.Status(
            active = started && !stopped,
            linkEnabled = bridgeEngine?.linkEnabled ?: CastVolumePrefs.linkEnabled(context),
            mutePhoneRequested = bridgeEngine?.muteEnabled ?: CastVolumePrefs.mutePhone(context),
            audioPathActive = bridgeEngine?.audioPathActive ?: false,
            phoneMuted = mutedNow,
            muteMethod = method.wire,
            tvVolume = bridgeEngine?.tvPercent,
            updatedAtMs = SystemClock.elapsedRealtime(),
        )
        CastVolumeMonitor.publish(status)
        val diagState = "${status.active}|${status.phoneMuted}|${status.muteMethod}|" +
            "${status.mutePhoneRequested}|${status.audioPathActive}|$outputRoute|$mutePath"
        if (diagState != lastDiagMuteState) {
            lastDiagMuteState = diagState
            runCatching {
                DiagLog.event(
                    "audio",
                    "phone_mute_state",
                    "active" to status.active,
                    "muted" to status.phoneMuted,
                    "method" to status.muteMethod,
                    "requested" to status.mutePhoneRequested,
                    "audio_path" to status.audioPathActive,
                    "index" to lastObservedIndex,
                    "max" to mediaMax,
                    "route" to outputRoute,
                    "mute_path" to mutePath,
                )
            }
        }
    }

    /**
     * Active output route summary for diagnostics. A Bluetooth A2DP headset can route media
     * away from the speaker, which explains a silent phone more reliably than a mute write
     * that AudioService logged as a no-op.
     */
    private fun describeOutputs(manager: AudioManager): String = runCatching {
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .map { deviceTypeName(it.type) }
            .distinct()
            .joinToString("+")
            .ifEmpty { "none" }
    }.getOrDefault("unknown")

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"
        else -> "type$type"
    }

    private companion object {
        const val POLL_MS = 120L
        const val PREFS_INTERVAL_MS = 500L
        // Bounded so a stop() on the main thread never waits on a long bind/fallback: prepare()
        // runs at bridge start, and if the bind is not ready yet the engine retries after 1.5 s.
        const val SHIZUKU_BIND_WAIT_MS = 1_800L
        const val SHIZUKU_COMMAND_TIMEOUT_MS = 2_500
        const val SHIZUKU_SETTLE_MS = 150L
        const val SHIZUKU_SETTLE_SLOW_MS = 300L
        const val SHIZUKU_KEY_SETTLE_MS = 650L
        const val SHIZUKU_KEY_BUDGET_MS = 3_000L
        const val ADJUST_SETTLE_MS = 70L
        const val ADJUST_BUDGET_MS = 3_000L
        const val MAX_VOLUME_KEY_STEPS = 16
    }
}
