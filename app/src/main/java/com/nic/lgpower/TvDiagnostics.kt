package com.nic.lgpower

import android.content.Context
import android.content.SharedPreferences
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.nic.lgpower.cast.DiagLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Optional TV-side logs for the "TV logs (root / Dev mode)" toggle (default on).
 *
 * [detect] probes the saved TV for Homebrew root SSH (port 22) and Developer Mode SSH (port
 * 9922), tries the per-install root SSH key on 22, and reports which key source worked,
 * whether the TV answers with `uid=0`, plus Developer Mode flag, Homebrew channel service,
 * uname/uptime, `/var/log` sizes and listening SSH ports. It is bounded to ~3 s and never
 * throws.
 *
 * [capture] runs for ZIP exports when the toggle is on. It connects as `root@TV:22` with the
 * per-install key (public line `lgpower-app@android`, appended once to the TV's
 * `/home/root/.ssh/authorized_keys`), falling back to a Developer Mode password, and runs a
 * fixed list of bounded, read-only commands:
 * `id`, system info, Homebrew/Developer Mode/appcasting checks, `/var/log` listing, listening
 * ports, current + rotated `/var/log/legacy-log` and `/var/log/messages` tails and optional
 * `dmesg | tail -n 3000`. If root SSH fails and a Developer Mode password is saved
 * (`tv_ssh_password`), it falls back to user `prisoner` on port 9922. Every command has a hard
 * timeout and byte cap, the whole capture is bounded to ~18 s, output is stripped of
 * NUL/control/ANSI bytes and redacted with [DiagText.redact], and `tail -c` output is trimmed
 * to a record boundary.
 *
 * The only TV-side write is the optional post-fetch log cleanup: after a successful non-empty
 * fetch, only when root SSH authenticated (`uid=0`) and "Clear TV logs after fetching" is on
 * (default on), one bounded command in the same SSH session truncates `/var/log/legacy-log`
 * and `/var/log/messages`, removes their rotated files and syncs. It is skipped for Developer
 * Mode (non-root), failed/empty captures, a disabled toggle and insufficient budget; the
 * outcome is reported in [CaptureResult] and `logs/tv-diagnostics.txt`. No other TV file is
 * touched and no temp files are created on the TV.
 *
 * No Android permission is needed beyond INTERNET. The per-install private key is generated
 * once on this phone and kept in app-private `filesDir` ([TV_ACCESS_KEY_FILE]); it is never
 * written to logs, SharedPreferences or the ZIP. Only its OpenSSH public line is shown/copied
 * for the TV. Revoke access by removing the `lgpower-app@android` line from the TV's
 * `/home/root/.ssh/authorized_keys`. The Developer Mode password is stored in the app's
 * private `diagnostics` SharedPreferences (not in logs/ZIP).
 */
object TvDiagnostics {

    // ── Preference keys ───────────────────────────────────────────────────────

    const val PREFS_NAME = "diagnostics"
    const val PREF_TV_LOGS_ENABLED = "tv_logs_enabled"
    const val PREF_TV_CLEAR_AFTER_FETCH = "tv_clear_after_fetch"
    const val PREF_TV_SSH_PASSWORD = "tv_ssh_password"
    /** App-private file holding the per-install RSA private key; never included in logs or the ZIP. */
    const val TV_ACCESS_KEY_FILE = "tv_access_id_rsa"
    /** 2048-bit RSA: accepted by every dropbear/OpenSSH build and fast to generate on a phone. */
    const val TV_ACCESS_KEY_BITS = 2048
    private const val WEBOS_PREFS = "webos"
    private const val PREF_TV_IP = "tv_ip"
    private const val IDENTITY_NAME = "lgpower-tv"
    private const val DEFAULT_TV_NAME = "LG TV"

    private val captureLock = Any()
    private val keyLock = Any()

    // ── Result types ──────────────────────────────────────────────────────────

    /** Outcome of one ZIP export's TV capture; disabled/toggle-off returns an empty result. */
    data class CaptureResult(
        val enabled: Boolean,
        val active: Boolean,
        val detection: TvLogText.Detection?,
        val diagnosticsText: String?,
        val legacyLogText: String?,
        val messagesText: String?,
        val legacyLines: List<String>,
        val messagesLines: List<String>,
        /** Sanitised/redacted legacy + messages lines (capped) for the audio/video/cast views. */
        val mergeLines: List<String>,
        val legacyLineCount: Int,
        val messagesLineCount: Int,
        val warnings: List<String>,
        val note: String,
        val session: String? = null,
        val access: String? = null,
        /** Root SSH key source that authenticated; null when no root key was used. */
        val keySource: TvLogText.KeySource? = null,
        /** True only when the post-fetch TV log cleanup ran successfully on a rooted TV. */
        val logsCleared: Boolean = false,
        /** Cleanup success detail or the reason clearing was skipped/failed. */
        val clearLogsNote: String? = null,
    )

    /** Key material for one root SSH key source. [privateKey] must never be logged or exported. */
    internal data class AccessKey(
        val source: TvLogText.KeySource,
        val privateKey: ByteArray,
        val publicKeyLine: String,
    )

    /**
     * Result of loading/creating the TV access key for the "Set up TV access" flow. Contains
     * only the public key line and status — never private key bytes.
     */
    data class AccessKeyInfo(
        val publicKeyLine: String?,
        val source: TvLogText.KeySource?,
        val perInstallAvailable: Boolean,
        val error: String? = null,
    )

    /** [key] is usable when non-null; [error] then only carries a recovery note. */
    private data class KeyLoad(val key: AccessKey?, val error: String?)

    private data class KeySet(
        val candidates: List<AccessKey>,
        val perInstallError: String?,
        val note: String?,
    )

    private data class ExecResult(
        val outcome: TvLogText.CommandOutcome,
        /** Sanitised stdout, not redacted yet (used to build log lines and parse fields). */
        val rawOutput: String,
        val totalBytes: Long,
        val stderr: String,
    )

    private class ParsedState {
        var uid: Int? = null
        var idOutput: String? = null
        var uname: String? = null
        var uptime: String? = null
        var homebrew: Boolean? = null
        var devModeFlag: Boolean? = null
        var sizes: Map<String, Long> = emptyMap()
        var listeningPorts: Set<Int> = emptySet()
    }

    // ── Preferences and key helpers ───────────────────────────────────────────

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** TV logs are on by default: the user explicitly asked for TV logs in the ZIP. */
    fun isEnabled(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(PREF_TV_LOGS_ENABLED, true) }.getOrDefault(true)

    fun setEnabled(context: Context, enabled: Boolean) {
        runCatching { prefs(context).edit().putBoolean(PREF_TV_LOGS_ENABLED, enabled).apply() }
    }

    /** Clear TV logs after a successful fetch (root SSH only); on by default. */
    fun isClearAfterFetch(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(PREF_TV_CLEAR_AFTER_FETCH, true) }.getOrDefault(true)

    fun setClearAfterFetch(context: Context, enabled: Boolean) {
        runCatching { prefs(context).edit().putBoolean(PREF_TV_CLEAR_AFTER_FETCH, enabled).apply() }
    }

    /** Saved Developer Mode SSH password for user `prisoner` on port 9922; blank when unset. */
    fun savedPassword(context: Context): String =
        runCatching { prefs(context).getString(PREF_TV_SSH_PASSWORD, "").orEmpty() }.getOrDefault("")

    fun hasPassword(context: Context): Boolean = savedPassword(context).isNotBlank()

    /** Stores the Developer Mode password in normal app-private SharedPreferences; blank clears it. */
    fun setPassword(context: Context, password: String?) {
        val clean = password?.trim().orEmpty()
        runCatching {
            val edit = prefs(context).edit()
            if (clean.isEmpty()) edit.remove(PREF_TV_SSH_PASSWORD) else edit.putString(PREF_TV_SSH_PASSWORD, clean)
            edit.apply()
        }
    }

    /** Saved TV IP, read the same way as Diagnostics TV status/network checks. */
    fun savedTvIp(context: Context): String =
        context.applicationContext.getSharedPreferences(WEBOS_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_TV_IP, "").orEmpty().trim()

    /**
     * Verifies that [keyBytes] is an OpenSSH/PEM private key JSch can load. Returns null when
     * usable, otherwise a short reason. Exposed for JVM tests and the live self-test.
     */
    internal fun validateKeyBytes(keyBytes: ByteArray): String? = try {
        val jsch = JSch()
        jsch.addIdentity(IDENTITY_NAME, keyBytes, null, null)
        null
    } catch (t: Throwable) {
        "${t.javaClass.simpleName}: ${t.message ?: "invalid OpenSSH private key"}"
    }

    /**
     * Derives an OpenSSH public key line (`ssh-rsa AAAA... <comment>`) from private key bytes
     * JSch can load. Android-free; returns null on any failure and never exposes private data.
     */
    internal fun derivePublicKeyLine(privateKeyBytes: ByteArray, comment: String): String? = try {
        val jsch = JSch()
        val pair = KeyPair.load(jsch, privateKeyBytes, null)
        try {
            val line = TvLogText.formatPublicKeyLine(pair.keyTypeString, pair.publicKeyBlob, comment)
            line.takeIf { TvLogText.isValidPublicKeyLine(it) }
        } finally {
            runCatching { pair.dispose() }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Generates a fresh per-install RSA key pair with JSch and returns its private key bytes
     * (persisted by the Android path) and OpenSSH public key line. Android-free so JVM tests
     * can pin the key/public-key format; throws only on a real generation failure.
     */
    internal fun generateAccessKey(bits: Int = TV_ACCESS_KEY_BITS): AccessKey {
        val jsch = JSch()
        val pair = KeyPair.genKeyPair(jsch, KeyPair.RSA, bits)
        try {
            val out = ByteArrayOutputStream()
            pair.writePrivateKey(out)
            val privateBytes = out.toByteArray()
            val publicLine = TvLogText.formatPublicKeyLine(
                pair.keyTypeString,
                pair.publicKeyBlob,
                TvLogText.PER_INSTALL_KEY_COMMENT,
            )
            val validationError = validateKeyBytes(privateBytes)
            require(validationError == null) { "generated per-install key is not loadable: $validationError" }
            require(TvLogText.isValidPublicKeyLine(publicLine)) { "generated per-install public key line is invalid" }
            return AccessKey(TvLogText.KeySource.PER_INSTALL, privateBytes, publicLine)
        } finally {
            runCatching { pair.dispose() }
        }
    }

    /**
     * Loads the per-install key or generates + persists it once in app-private `filesDir`.
     * An existing valid file is always reused; an unreadable/corrupt file is replaced only
     * after a new key has been generated. Any failure returns no key plus the reason (there
     * is no fallback key). Blocking; call off the main thread.
     */
    private fun ensurePerInstallKey(app: Context): KeyLoad = synchronized(keyLock) {
        try {
            val file = File(app.filesDir, TV_ACCESS_KEY_FILE)
            var recoveryNote: String? = null
            if (file.exists()) {
                val readResult = runCatching { file.readBytes() }
                val existing = readResult.getOrNull()
                if (existing == null) {
                    val t = readResult.exceptionOrNull()
                    return@synchronized KeyLoad(
                        null,
                        "cannot read stored per-install key (${t?.javaClass?.simpleName ?: "I/O error"}: ${t?.message ?: "read failed"})",
                    )
                }
                if (existing.isNotEmpty()) {
                    val validation = validateKeyBytes(existing)
                    if (validation == null) {
                        val publicLine = derivePublicKeyLine(existing, TvLogText.PER_INSTALL_KEY_COMMENT)
                        if (publicLine != null) {
                            return@synchronized KeyLoad(
                                AccessKey(TvLogText.KeySource.PER_INSTALL, existing, publicLine),
                                null,
                            )
                        }
                        return@synchronized KeyLoad(null, "stored per-install key could not be converted to a public key")
                    }
                    recoveryNote = "stored per-install key was unusable ($validation); generated a replacement"
                }
            }
            val generated = generateAccessKey(TV_ACCESS_KEY_BITS)
            writePrivateKeyAtomically(file, generated.privateKey)
            val stored = runCatching { file.readBytes() }.getOrNull()
            if (stored == null || stored.isEmpty() || !stored.contentEquals(generated.privateKey)) {
                KeyLoad(null, "per-install key could not be stored reliably in app-private storage")
            } else {
                KeyLoad(generated, recoveryNote)
            }
        } catch (t: Throwable) {
            KeyLoad(null, "${t.javaClass.simpleName}: ${t.message ?: "per-install key generation failed"}")
        }
    }

    /** Writes the private key to a temp file, restricts it to the app user and renames into place. */
    private fun writePrivateKeyAtomically(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: error("app files directory is unavailable")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) error("cannot create app files directory")
        val tmp = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
            if (file.exists() && !file.delete()) error("cannot replace the existing per-install key file")
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    /**
     * Loads the per-install root SSH key set and records a load error for diagnostics/notes.
     * The per-install key is the only root key source. Never throws.
     */
    private fun loadKeySet(app: Context): KeySet {
        val perInstall = ensurePerInstallKey(app)
        val candidates = TvLogText.orderKeySources(perInstallAvailable = perInstall.key != null)
            .mapNotNull { source -> perInstall.key?.takeIf { it.source == source } }
        val note = if (perInstall.key == null) {
            "per-install key unavailable (${perInstall.error ?: "key generation failed"}); root SSH (22) needs this key"
        } else {
            perInstall.error?.let { "per-install key: $it" }
        }
        return KeySet(
            candidates = candidates,
            perInstallError = perInstall.error,
            note = note,
        )
    }

    /**
     * Blocking helper for the "Set up TV access" help flow: returns the OpenSSH public key line
     * to show/copy for the per-install key, its source and any error (with recovery advice when
     * generation/storage fails). Never throws and never returns private key bytes. Call off
     * the main thread.
     */
    fun ensureAccessKey(context: Context): AccessKeyInfo {
        val app = context.applicationContext
        return try {
            val keys = loadKeySet(app)
            val perInstall = keys.candidates.firstOrNull { it.source == TvLogText.KeySource.PER_INSTALL }
            val error = if (perInstall == null) {
                val reason = keys.perInstallError ?: "key generation failed"
                "per-install key unavailable: $reason. Recovery: ${TvLogText.KEY_RECOVERY_HINT}."
            } else {
                keys.perInstallError?.let { "per-install key: $it" }
            }
            AccessKeyInfo(
                publicKeyLine = perInstall?.publicKeyLine,
                source = perInstall?.source,
                perInstallAvailable = perInstall != null,
                error = error?.takeIf { it.isNotBlank() }?.let { DiagText.redact(it) },
            )
        } catch (t: Throwable) {
            AccessKeyInfo(
                publicKeyLine = null,
                source = null,
                perInstallAvailable = false,
                error = "per-install key unavailable: ${t.javaClass.simpleName}: ${t.message ?: "key setup failed"}. " +
                    "Recovery: ${TvLogText.KEY_RECOVERY_HINT}.",
            )
        }
    }

    /** Convenience: the OpenSSH public key line for the TV access key, or null when none is usable. */
    fun accessPublicKeyLine(context: Context): String? = ensureAccessKey(context).publicKeyLine

    // ── Detection ─────────────────────────────────────────────────────────────

    /**
     * Probes the TV (blocking; call on a background thread). Bounded to [TvLogText.DETECT_BUDGET_MS]
     * and never throws. Pass `null` for [tvIp] to use the saved TV IP.
     */
    fun detect(context: Context, tvIp: String? = null, logEvent: Boolean = true): TvLogText.Detection {
        val app = context.applicationContext
        val ip = (tvIp ?: savedTvIp(app)).trim()
        return try {
            runDetection(ip, loadKeySet(app), logEvent)
        } catch (t: Throwable) {
            val failed = TvLogText.Detection(
                tvIp = ip,
                note = "detection failed (${t.javaClass.simpleName}: ${t.message ?: "unknown"})",
            )
            if (logEvent) logDetected(failed)
            failed
        }
    }

    /**
     * Android-free detection entry point used by the `LG_LIVE_TEST=1` JVM test: [keyBytes] is
     * an externally supplied private key (e.g. `LG_TV_TEST_KEY`) authorized on the TV. No
     * repository key is used; null/empty bytes mean no key was supplied.
     */
    internal fun detectForTest(tvIp: String, keyBytes: ByteArray?): TvLogText.Detection {
        return runDetection(tvIp.trim(), singleKeySet(resolveTestKey(keyBytes)), logEvent = false)
    }

    /** Wraps externally supplied test key bytes as the per-install key source. */
    private fun resolveTestKey(bytes: ByteArray?): KeyLoad {
        if (bytes == null || bytes.isEmpty()) return KeyLoad(null, "no test key was supplied")
        val validationError = validateKeyBytes(bytes)
        if (validationError != null) return KeyLoad(null, validationError)
        val publicLine = derivePublicKeyLine(bytes, TvLogText.PER_INSTALL_KEY_COMMENT)
            ?: return KeyLoad(null, "test key did not yield a public key")
        return KeyLoad(AccessKey(TvLogText.KeySource.PER_INSTALL, bytes, publicLine), null)
    }

    /** Wraps one externally supplied key in the same [KeySet] shape the Android path uses. */
    private fun singleKeySet(loaded: KeyLoad): KeySet = KeySet(
        candidates = listOfNotNull(loaded.key),
        perInstallError = if (loaded.key == null) loaded.error else null,
        note = loaded.error?.takeIf { loaded.key == null }
            ?.let { "per-install key unavailable (${DiagText.redact(it)})" },
    )

    private fun keySourcesOf(keys: KeySet): List<TvLogText.KeySource> =
        keys.candidates.map { it.source }

    private fun keyLoadErrorOf(keys: KeySet): String? =
        keys.perInstallError?.let { "per-install key: ${DiagText.redact(it)}" }

    private fun keyBytesFor(keys: KeySet, source: TvLogText.KeySource?): ByteArray? =
        keys.candidates.firstOrNull { it.source == source }?.privateKey

    private fun keySourceLabel(source: TvLogText.KeySource?): String =
        source?.shortLabel ?: TvLogText.KeySource.PER_INSTALL.shortLabel

    private fun authLabelFor(candidate: TvLogText.TvCredentials): String =
        if (candidate.mode == TvLogText.AuthMode.KEY) {
            candidate.keySource?.authLabel ?: TvLogText.KeySource.PER_INSTALL.authLabel
        } else {
            "Developer Mode password"
        }

    private fun describeKeyAttempts(attempts: List<TvLogText.KeyAttempt>): String =
        attempts.joinToString("; ") { "${it.source.shortLabel}: ${it.outcomeText}" }

    private fun runDetection(
        tvIp: String,
        keys: KeySet,
        logEvent: Boolean,
    ): TvLogText.Detection {
        val started = System.currentTimeMillis()
        if (tvIp.isBlank()) {
            val none = TvLogText.Detection(tvIp = "", note = "no TV IP is saved")
            if (logEvent) logDetected(none)
            return none
        }
        val deadline = started + TvLogText.DETECT_BUDGET_MS
        val port22 = probePort(tvIp, TvLogText.ROOT_SSH_PORT)
        val port9922 = probePort(tvIp, TvLogText.DEV_MODE_SSH_PORT)
        val keyUnavailable = keys.candidates.isEmpty()
        val state = ParsedState()
        val notes = ArrayList<String>()
        keys.note?.takeIf { it.isNotBlank() }?.let { notes.add(it) }
        val keyAttempts = ArrayList<TvLogText.KeyAttempt>()
        var sshAuth = false
        var keySource: TvLogText.KeySource? = null

        if (port22 && !keyUnavailable) {
            for (candidate in keys.candidates) {
                if (sshAuth) break
                val remaining = deadline - System.currentTimeMillis()
                if (remaining < TvLogText.MIN_COMMAND_BUDGET_MS) {
                    notes.add("detection budget reached before trying the ${candidate.source.shortLabel}")
                    break
                }
                var session: Session? = null
                try {
                    val timeout = minOf(TvLogText.DETECT_CONNECT_TIMEOUT_MS, remaining).toInt().coerceAtLeast(1)
                    val opened = openSession(
                        host = tvIp,
                        port = TvLogText.ROOT_SSH_PORT,
                        user = TvLogText.ROOT_USER,
                        keyBytes = candidate.privateKey,
                        password = null,
                        connectTimeoutMs = timeout,
                        socketTimeoutMs = timeout,
                    )
                    session = opened
                    sshAuth = true
                    keySource = candidate.source
                    keyAttempts.add(TvLogText.KeyAttempt(candidate.source, connected = true))
                    for (spec in TvLogText.DETECTION_COMMANDS) {
                        val left = deadline - System.currentTimeMillis()
                        if (left < TvLogText.MIN_COMMAND_BUDGET_MS) {
                            notes.add("detection budget reached; some checks were skipped")
                            break
                        }
                        if (!opened.isConnected) {
                            notes.add("SSH session closed during detection")
                            break
                        }
                        val result = runCommand(opened, spec, left)
                        applyMetadata(spec.id, result.rawOutput, state)
                        if (spec.id == TvLogText.ID_ID && !result.outcome.ok) {
                            notes.add("id command failed (${result.outcome.error ?: "unknown"})")
                        }
                    }
                } catch (t: Throwable) {
                    if (isAuthFailure(t)) {
                        keyAttempts.add(TvLogText.KeyAttempt(candidate.source, rejected = true))
                    } else {
                        keyAttempts.add(TvLogText.KeyAttempt(candidate.source, detail = describeFailure(t)))
                    }
                } finally {
                    runCatching { session?.disconnect() }
                }
            }
        }
        val keySummary = TvLogText.summarizeKeyAttempts(keyAttempts)
        if (sshAuth && keyAttempts.count { !it.connected } > 0) {
            notes.add(
                "root SSH (22): ${describeKeyAttempts(keyAttempts)}; connected with the ${keySourceLabel(keySource)}",
            )
        }
        val uid = state.uid
        if (sshAuth && uid != null && uid != 0) {
            notes.add("SSH key authenticated as uid=$uid (not root); TV checks may be limited")
        }
        val detection = TvLogText.Detection(
            tvIp = tvIp,
            port22Open = port22,
            port9922Open = port9922,
            sshAuth = sshAuth,
            uid = uid,
            rootAuth = sshAuth && uid == 0,
            keyRejected = keySummary.keyRejected,
            keyUnavailable = keyUnavailable,
            keyError = keySummary.keyError,
            keySource = keySource,
            keyAttempts = keyAttempts.toList(),
            homebrew = state.homebrew,
            devModeFlag = state.devModeFlag,
            uname = state.uname,
            uptime = state.uptime,
            legacyLogBytes = state.sizes[TvLogText.PATH_LEGACY_LOG],
            legacyRotatedBytes = state.sizes[TvLogText.PATH_LEGACY_ROTATED0],
            messagesBytes = state.sizes[TvLogText.PATH_MESSAGES],
            messagesRotatedBytes = state.sizes[TvLogText.PATH_MESSAGES_ROTATED0],
            listeningSshPorts = TvLogText.sshPorts(state.listeningPorts, port22, port9922),
            durationMs = System.currentTimeMillis() - started,
            note = notes.joinToString("; ").ifBlank { null },
        )
        if (logEvent) logDetected(detection)
        return detection
    }

    private fun logDetected(detection: TvLogText.Detection) {
        runCatching {
            DiagLog.event(
                "tv_logs",
                "detected",
                "ip" to detection.tvIp.ifBlank { "-" },
                "root" to detection.rootAuth,
                "key_source" to (detection.keySource?.name ?: "none"),
                "key_rejected" to detection.keyRejected,
                "key_unavailable" to detection.keyUnavailable,
                "ssh22" to detection.port22Open,
                "ssh9922" to detection.port9922Open,
                "devmode" to detection.devModeFlag,
                "homebrew" to detection.homebrew,
                "ms" to detection.durationMs,
            )
        }
    }

    // ── Capture ───────────────────────────────────────────────────────────────

    /**
     * Captures TV logs for a ZIP export when the toggle is on. Blocking and serialized by
     * [captureLock]; call from the background export path. Never throws: every failure returns
     * a [CaptureResult] with a note/warnings and, when enabled, a `logs/tv-diagnostics.txt`
     * explaining what was detected and why logs were skipped.
     */
    fun capture(context: Context, progress: ((String) -> Unit)? = null): CaptureResult {
        val app = context.applicationContext
        if (!isEnabled(app)) {
            runCatching { DiagLog.event("tv_logs", "skipped", "reason" to "toggle_off") }
            return disabledResult()
        }
        synchronized(captureLock) {
            return try {
                val webos = app.getSharedPreferences(WEBOS_PREFS, Context.MODE_PRIVATE)
                val tvIp = savedTvIp(app)
                val tvName = runCatching { TvStore.active(webos)?.name }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_TV_NAME
                runCapture(
                    tvIp = tvIp,
                    tvName = tvName,
                    keys = loadKeySet(app),
                    savedPassword = savedPassword(app),
                    clearAfterFetch = isClearAfterFetch(app),
                    progress = progress,
                )
            } catch (t: Throwable) {
                failureCapture(app, t)
            }
        }
    }

    /**
     * Android-free capture entry point used by the `LG_LIVE_TEST=1` JVM test: [keyBytes] is an
     * externally supplied private key authorized on the TV (no repository key). Cleanup
     * defaults to off so a live fetch test stays read-only; pass `clearAfterFetch = true` to
     * exercise the post-fetch cleanup on a rooted TV.
     */
    internal fun captureForTest(
        tvIp: String,
        tvName: String = DEFAULT_TV_NAME,
        keyBytes: ByteArray?,
        password: String? = null,
        clearAfterFetch: Boolean = false,
    ): CaptureResult {
        return runCapture(
            tvIp = tvIp.trim(),
            tvName = tvName,
            keys = singleKeySet(resolveTestKey(keyBytes)),
            savedPassword = password.orEmpty(),
            clearAfterFetch = clearAfterFetch,
            progress = null,
        )
    }

    private fun disabledResult(): CaptureResult = CaptureResult(
        enabled = false,
        active = false,
        detection = null,
        diagnosticsText = null,
        legacyLogText = null,
        messagesText = null,
        legacyLines = emptyList(),
        messagesLines = emptyList(),
        mergeLines = emptyList(),
        legacyLineCount = 0,
        messagesLineCount = 0,
        warnings = emptyList(),
        note = "TV logs are turned off",
        session = null,
        access = null,
        logsCleared = false,
        clearLogsNote = "TV logs are turned off",
    )

    /** Last-resort result when TV capture threw unexpectedly; never aborts the ZIP. */
    fun failureCapture(context: Context, error: Throwable): CaptureResult {
        val app = context.applicationContext
        val tvIp = runCatching { savedTvIp(app) }.getOrDefault("")
        val reason = "TV log capture failed (${error.javaClass.simpleName}: ${error.message ?: "no detail"})"
        val warnings = listOf("TV logs were not captured: ${DiagText.redact(reason)} (see logs/tv-diagnostics.txt)")
        val generated = stamp(System.currentTimeMillis())
        val diagnostics = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = generated,
                app = appInfo(),
                tvName = DEFAULT_TV_NAME,
                tvIp = tvIp,
                detection = null,
                session = null,
                attempts = emptyList(),
                outcomes = emptyList(),
                legacyLineCount = 0,
                messagesLineCount = 0,
                legacyFileIncluded = false,
                messagesFileIncluded = false,
                warnings = warnings,
                notes = listOf(reason),
                logsCleared = false,
                clearLogsNote = "TV capture failed",
            ),
        )
        runCatching { DiagLog.event("tv_logs", "failed", "error" to DiagText.redact(reason).take(180)) }
        return CaptureResult(
            enabled = true,
            active = false,
            detection = null,
            diagnosticsText = diagnostics,
            legacyLogText = null,
            messagesText = null,
            legacyLines = emptyList(),
            messagesLines = emptyList(),
            mergeLines = emptyList(),
            legacyLineCount = 0,
            messagesLineCount = 0,
            warnings = warnings,
            note = reason,
            session = null,
            access = null,
            logsCleared = false,
            clearLogsNote = "TV capture failed",
        )
    }

    private fun runCapture(
        tvIp: String,
        tvName: String,
        keys: KeySet,
        savedPassword: String,
        clearAfterFetch: Boolean,
        progress: ((String) -> Unit)?,
    ): CaptureResult {
        val started = System.currentTimeMillis()
        val deadline = started + TvLogText.TOTAL_BUDGET_MS
        val generated = stamp(started)
        val appLabel = appInfo()
        val warnings = ArrayList<String>()
        val notes = ArrayList<String>()
        val attempts = ArrayList<String>()
        val keySources = keySourcesOf(keys)
        val keyLoadError = keyLoadErrorOf(keys)
        val keyUsable = keySources.isNotEmpty()
        keys.note?.takeIf { it.isNotBlank() }?.let { notes.add(it) }
        val password = savedPassword.trim()
        val hasSavedPassword = password.isNotEmpty()

        if (tvIp.isBlank()) {
            val reason = "no TV IP is saved (open Setup and pick the TV first)"
            val detection = TvLogText.Detection(tvIp = "", note = reason)
            warnings.add("TV logs were not captured: $reason (see logs/tv-diagnostics.txt)")
            val diagnostics = TvLogText.buildDiagnosticsText(
                TvLogText.DiagnosticsInput(
                    generated = generated,
                    app = appLabel,
                    tvName = tvName,
                    tvIp = "",
                    detection = detection,
                    session = null,
                    attempts = emptyList(),
                    outcomes = emptyList(),
                    legacyLineCount = 0,
                    messagesLineCount = 0,
                    legacyFileIncluded = false,
                    messagesFileIncluded = false,
                    warnings = warnings,
                    notes = listOfNotNull(reason, keys.note?.takeIf { it.isNotBlank() }).distinct(),
                    logsCleared = false,
                    clearLogsNote = "TV logs were not captured",
                ),
            )
            runCatching { DiagLog.event("tv_logs", "skipped", "reason" to "no_tv_ip") }
            return CaptureResult(
                enabled = true,
                active = false,
                detection = detection,
                diagnosticsText = diagnostics,
                legacyLogText = null,
                messagesText = null,
                legacyLines = emptyList(),
                messagesLines = emptyList(),
                mergeLines = emptyList(),
                legacyLineCount = 0,
                messagesLineCount = 0,
                warnings = warnings.toList(),
                note = "not captured: $reason",
                session = null,
                access = null,
                logsCleared = false,
                clearLogsNote = "TV logs were not captured",
            )
        }

        val port22 = probePort(tvIp, TvLogText.ROOT_SSH_PORT)
        val port9922 = probePort(tvIp, TvLogText.DEV_MODE_SSH_PORT)
        val plan = TvLogText.planCredentials(tvIp, port22, port9922, password, keySources, keyLoadError)

        if (plan.candidates.isEmpty()) {
            val reason = plan.skipReason ?: "no usable SSH access to the TV"
            val detection = TvLogText.Detection(
                tvIp = tvIp,
                port22Open = port22,
                port9922Open = port9922,
                keyUnavailable = !keyUsable,
                keyError = if (!keyUsable) keyLoadError else null,
                listeningSshPorts = TvLogText.sshPorts(emptySet(), port22, port9922),
                durationMs = System.currentTimeMillis() - started,
                note = reason,
            )
            logDetected(detection)
            warnings.add("TV logs were not captured: $reason (see logs/tv-diagnostics.txt)")
            val diagnostics = TvLogText.buildDiagnosticsText(
                TvLogText.DiagnosticsInput(
                    generated = generated,
                    app = appLabel,
                    tvName = tvName,
                    tvIp = tvIp,
                    detection = detection,
                    session = null,
                    attempts = emptyList(),
                    outcomes = emptyList(),
                    legacyLineCount = 0,
                    messagesLineCount = 0,
                    legacyFileIncluded = false,
                    messagesFileIncluded = false,
                    warnings = warnings,
                    notes = listOfNotNull(reason, keyLoadError?.takeIf { it.isNotBlank() }),
                    logsCleared = false,
                    clearLogsNote = "TV logs were not captured",
                ),
            )
            runCatching {
                DiagLog.event(
                    "tv_logs",
                    "skipped",
                    "reason" to reason.take(180),
                    "ssh22" to port22,
                    "ssh9922" to port9922,
                )
            }
            return CaptureResult(
                enabled = true,
                active = false,
                detection = detection,
                diagnosticsText = diagnostics,
                legacyLogText = null,
                messagesText = null,
                legacyLines = emptyList(),
                messagesLines = emptyList(),
                mergeLines = emptyList(),
                legacyLineCount = 0,
                messagesLineCount = 0,
                warnings = warnings.toList(),
                note = "not captured: $reason",
                session = null,
                access = null,
                logsCleared = false,
                clearLogsNote = "TV logs were not captured",
            )
        }

        var session: Session? = null
        var used: TvLogText.TvCredentials? = null
        val keyAttempts = ArrayList<TvLogText.KeyAttempt>()
        var passwordAttempted = false
        var passwordFailure: String? = null

        for (candidate in plan.candidates) {
            if (session != null) break
            val remaining = deadline - System.currentTimeMillis()
            if (remaining < TvLogText.MIN_COMMAND_BUDGET_MS) {
                notes.add("capture budget reached before trying ${candidate.user}@${candidate.port}")
                break
            }
            val authLabel = authLabelFor(candidate)
            val connectTimeout = minOf(TvLogText.CONNECT_TIMEOUT_MS, remaining).toInt().coerceAtLeast(1)
            try {
                val opened = openSession(
                    host = tvIp,
                    port = candidate.port,
                    user = candidate.user,
                    keyBytes = if (candidate.mode == TvLogText.AuthMode.KEY) keyBytesFor(keys, candidate.keySource) else null,
                    password = if (candidate.mode == TvLogText.AuthMode.PASSWORD) password else null,
                    connectTimeoutMs = connectTimeout,
                    socketTimeoutMs = minOf(TvLogText.PER_COMMAND_TIMEOUT_MS, remaining).toInt().coerceAtLeast(1),
                )
                session = opened
                used = candidate
                attempts.add("${candidate.user}@$tvIp:${candidate.port} ($authLabel): connected")
                if (candidate.mode == TvLogText.AuthMode.KEY) {
                    keyAttempts.add(
                        TvLogText.KeyAttempt(candidate.keySource ?: TvLogText.KeySource.PER_INSTALL, connected = true),
                    )
                }
            } catch (t: Throwable) {
                val authFail = isAuthFailure(t)
                val detail = if (authFail) "authentication failed" else describeFailure(t)
                attempts.add("${candidate.user}@$tvIp:${candidate.port} ($authLabel): $detail")
                if (candidate.mode == TvLogText.AuthMode.KEY) {
                    val source = candidate.keySource ?: TvLogText.KeySource.PER_INSTALL
                    if (authFail) {
                        keyAttempts.add(TvLogText.KeyAttempt(source, rejected = true))
                    } else {
                        keyAttempts.add(TvLogText.KeyAttempt(source, detail = detail))
                    }
                } else {
                    passwordAttempted = true
                    passwordFailure = if (authFail) "password rejected" else detail
                }
            }
        }
        val keySummary = TvLogText.summarizeKeyAttempts(keyAttempts)
        val keyAuthFailed = keySummary.keyRejected
        val keyFailure = keySummary.keyError

        if (session == null || used == null) {
            val reason = when {
                keyFailure != null || keyAuthFailed || passwordAttempted ->
                    TvLogText.fallbackSkipReason(
                        port22Open = port22,
                        port9922Open = port9922,
                        hasSavedPassword = hasSavedPassword,
                        keyFailure = keyFailure,
                        passwordAttempted = passwordAttempted,
                        passwordFailure = passwordFailure,
                    )
                else -> plan.skipReason ?: "could not connect to the TV over SSH"
            }
            val detection = TvLogText.Detection(
                tvIp = tvIp,
                port22Open = port22,
                port9922Open = port9922,
                keyRejected = keyAuthFailed,
                keyUnavailable = !keyUsable,
                keyError = keyFailure,
                keySource = null,
                keyAttempts = keyAttempts.toList(),
                listeningSshPorts = TvLogText.sshPorts(emptySet(), port22, port9922),
                durationMs = System.currentTimeMillis() - started,
                note = reason,
            )
            logDetected(detection)
            warnings.add("TV logs were not captured: $reason (see logs/tv-diagnostics.txt)")
            val diagnostics = TvLogText.buildDiagnosticsText(
                TvLogText.DiagnosticsInput(
                    generated = generated,
                    app = appLabel,
                    tvName = tvName,
                    tvIp = tvIp,
                    detection = detection,
                    session = null,
                    attempts = attempts.toList(),
                    outcomes = emptyList(),
                    legacyLineCount = 0,
                    messagesLineCount = 0,
                    legacyFileIncluded = false,
                    messagesFileIncluded = false,
                    warnings = warnings,
                    notes = (listOf(reason) + notes).distinct(),
                    logsCleared = false,
                    clearLogsNote = "TV logs were not captured",
                ),
            )
            runCatching {
                DiagLog.event(
                    "tv_logs",
                    "skipped",
                    "reason" to reason.take(180),
                    "ssh22" to port22,
                    "ssh9922" to port9922,
                    "key_rejected" to keyAuthFailed,
                )
            }
            return CaptureResult(
                enabled = true,
                active = false,
                detection = detection,
                diagnosticsText = diagnostics,
                legacyLogText = null,
                messagesText = null,
                legacyLines = emptyList(),
                messagesLines = emptyList(),
                mergeLines = emptyList(),
                legacyLineCount = 0,
                messagesLineCount = 0,
                warnings = warnings.toList(),
                note = "not captured: $reason",
                session = null,
                access = null,
                logsCleared = false,
                clearLogsNote = "TV logs were not captured",
            )
        }

        // Connected. Run the fixed command plan; every command is bounded and isolated.
        val activeSession = session
        val credentials = used
        val state = ParsedState()
        val outcomes = ArrayList<TvLogText.CommandOutcome>()
        val sectionInputs = LinkedHashMap<String, TvLogText.LogSectionInput>()
        var metadataFailures = 0
        var dmesgCaptured = false
        val keySession = credentials.mode == TvLogText.AuthMode.KEY
        val keyUsed = if (keySession) keySummary.winner ?: credentials.keySource else null

        if (!keySession) {
            val why = keyFailure ?: if (!port22) "root SSH (22) closed" else "root SSH (22) unavailable"
            notes.add("root SSH (22) was not used ($why); connected as ${credentials.user} via Developer Mode SSH (9922)")
            if (keyAuthFailed) {
                warnings.add("TV logs: LGPower's root SSH key was rejected on SSH 22; used the saved Developer Mode password (prisoner@9922) instead.")
            }
        } else if (keyAttempts.count { !it.connected } > 0) {
            notes.add(
                "root SSH (22): ${describeKeyAttempts(keyAttempts)}; connected with the ${keySourceLabel(keyUsed)}",
            )
        }

        var logsCleared = false
        var clearLogsNote: String? = null

        try {
            progress?.invoke("TV: system info")
            for (spec in TvLogText.CAPTURE_COMMANDS) {
                val remaining = deadline - System.currentTimeMillis()
                val skipReason: String? = when {
                    remaining < TvLogText.MIN_COMMAND_BUDGET_MS -> "total TV log capture budget reached"
                    !activeSession.isConnected -> "SSH session closed"
                    else -> null
                }
                if (skipReason != null) {
                    val skipped = TvLogText.CommandOutcome(spec, skippedReason = skipReason)
                    outcomes.add(skipped)
                    if (spec.diagnosticsSection == null) {
                        sectionInputs[spec.id] = emptyLogSection(spec, "skipped: $skipReason")
                    } else if (!spec.optional) {
                        metadataFailures++
                    }
                    notes.add("${spec.title}: skipped ($skipReason)")
                    continue
                }
                if (spec.id == TvLogText.ID_LEGACY_CURRENT || spec.id == TvLogText.ID_MESSAGES_CURRENT) {
                    progress?.invoke("TV: reading /var/log")
                }
                val result = runCommand(activeSession, spec, remaining)
                var outcome = result.outcome
                applyMetadata(spec.id, result.rawOutput, state)

                if (spec.id == TvLogText.ID_DMESG) {
                    val denied = !outcome.ok || looksLikeDmesgDenied(outcome.output)
                    if (denied) {
                        outcome = outcome.copy(error = outcome.error ?: "dmesg not available (permission denied or missing)")
                        warnings.add("TV diagnostics: dmesg was not available (${outcome.error})")
                    } else {
                        dmesgCaptured = result.rawOutput.isNotBlank()
                    }
                }
                outcomes.add(outcome)

                if (spec.diagnosticsSection == null) {
                    val partial = spec.tailBytes != null && result.totalBytes >= spec.tailBytes
                    val lines = TvLogText.cleanLines(result.rawOutput, dropPartialFirstLine = partial, redact = true)
                    sectionInputs[spec.id] = TvLogText.LogSectionInput(
                        spec = spec,
                        role = if (isCurrentLog(spec.id)) "current log" else "rotated file",
                        roleNote = roleNote(spec.id),
                        source = logSourcePath(spec.id),
                        exitCode = outcome.exitCode,
                        timedOut = outcome.timedOut,
                        durationMs = outcome.durationMs,
                        rawBytes = outcome.rawBytes,
                        truncatedByByteCap = outcome.truncated,
                        partialFirstLineDropped = partial && result.rawOutput.isNotBlank(),
                        error = outcome.error,
                        lines = lines,
                    )
                    val current = isCurrentLog(spec.id)
                    if (!outcome.ok && current) {
                        warnings.add("TV ${logLabel(spec.id)} could not be read (${outcome.error ?: "unknown error"})")
                    } else if (outcome.timedOut && !current) {
                        warnings.add("TV ${spec.title} timed out")
                    }
                } else if (!outcome.ok && !spec.optional) {
                    metadataFailures++
                }
            }

            // Optional post-fetch cleanup in the same root SSH session, bounded by the
            // remaining capture budget. Skipped with a recorded reason in every other case.
            val fetchedUid = state.uid
            val fetchedRootAuth = keySession && fetchedUid == 0
            val fetchedLogSections = (TvLogText.LEGACY_SECTION_IDS + TvLogText.MESSAGES_SECTION_IDS)
                .mapNotNull { sectionInputs[it] }
                .let { TvLogText.countFetchedLogSections(it) }
            val clearBudgetMs = deadline - System.currentTimeMillis()
            val clearSkipReason = TvLogText.clearLogsSkipReason(
                clearAfterFetch = clearAfterFetch,
                rootAuth = fetchedRootAuth,
                uid = fetchedUid,
                fetchedLogSections = fetchedLogSections,
                remainingBudgetMs = clearBudgetMs,
                developerMode = !keySession,
                sessionConnected = activeSession.isConnected,
            )
            if (clearSkipReason != null) {
                clearLogsNote = clearSkipReason
                outcomes.add(TvLogText.CommandOutcome(TvLogText.CLEAR_TV_LOGS_SPEC, skippedReason = clearSkipReason))
            } else {
                progress?.invoke("TV: clearing fetched logs")
                val clearResult = runCommand(activeSession, TvLogText.CLEAR_TV_LOGS_SPEC, clearBudgetMs)
                outcomes.add(clearResult.outcome)
                if (TvLogText.clearLogsCommandSucceeded(clearResult.outcome)) {
                    logsCleared = true
                    clearLogsNote = TvLogText.CLEAR_TV_LOGS_DONE_NOTE
                } else {
                    clearLogsNote = TvLogText.clearLogsFailureNote(clearResult.outcome)
                    warnings.add("TV logs were fetched but could not be cleared on the TV ($clearLogsNote)")
                }
            }
        } finally {
            runCatching { activeSession.disconnect() }
        }

        if (metadataFailures > 0) {
            warnings.add("TV diagnostics: $metadataFailures metadata command(s) failed or timed out (see logs/tv-diagnostics.txt)")
        }

        val uid = state.uid
        val rootAuth = keySession && uid == 0
        if (uid != null && uid != 0) {
            warnings.add("TV logs: connected as uid=$uid (not root); some TV logs or commands may be restricted.")
            notes.add("connected as ${credentials.user} (uid=$uid), not root; some files or commands may be restricted")
        } else if (uid == null) {
            notes.add("id did not report a uid; root status could not be confirmed")
        }

        val sessionInfo = TvLogText.SessionInfo(
            user = credentials.user,
            port = credentials.port,
            auth = if (keySession) {
                keyUsed?.authLabel ?: TvLogText.KeySource.PER_INSTALL.authLabel
            } else {
                "Developer Mode password"
            },
            uid = uid,
            idOutput = state.idOutput,
            keySource = keyUsed,
        )
        val access = when {
            keySession && rootAuth -> "root SSH (22), ${keySourceLabel(keyUsed)}"
            keySession -> "root SSH (22), non-root uid=${uid ?: "unknown"}, ${keySourceLabel(keyUsed)}"
            else -> "Developer Mode SSH (9922)"
        }
        val detection = TvLogText.Detection(
            tvIp = tvIp,
            port22Open = port22,
            port9922Open = port9922,
            sshAuth = keySession,
            uid = uid,
            rootAuth = rootAuth,
            keyRejected = keyAuthFailed,
            keyUnavailable = !keyUsable,
            keyError = keyFailure,
            keySource = keyUsed,
            keyAttempts = keyAttempts.toList(),
            homebrew = state.homebrew,
            devModeFlag = state.devModeFlag,
            uname = state.uname,
            uptime = state.uptime,
            legacyLogBytes = state.sizes[TvLogText.PATH_LEGACY_LOG],
            legacyRotatedBytes = state.sizes[TvLogText.PATH_LEGACY_ROTATED0],
            messagesBytes = state.sizes[TvLogText.PATH_MESSAGES],
            messagesRotatedBytes = state.sizes[TvLogText.PATH_MESSAGES_ROTATED0],
            listeningSshPorts = TvLogText.sshPorts(state.listeningPorts, port22, port9922),
            durationMs = System.currentTimeMillis() - started,
            note = if (keySession) null else "connected via Developer Mode SSH as ${credentials.user}",
        )

        val legacyInputs = TvLogText.LEGACY_SECTION_IDS.map { id ->
            sectionInputs[id] ?: emptyLogSection(TvLogText.specById(id)!!, "not executed")
        }
        val messagesInputs = TvLogText.MESSAGES_SECTION_IDS.map { id ->
            sectionInputs[id] ?: emptyLogSection(TvLogText.specById(id)!!, "not executed")
        }
        val legacyCombined = TvLogText.combineLogSections(
            legacyInputs,
            TvLogText.MAX_LEGACY_TOTAL_LINES,
            TvLogText.MAX_LEGACY_TOTAL_CHARS,
        )
        val messagesCombined = TvLogText.combineLogSections(
            messagesInputs,
            TvLogText.MAX_MESSAGES_TOTAL_LINES,
            TvLogText.MAX_MESSAGES_TOTAL_CHARS,
        )
        val legacyLines = legacyCombined.sections.flatMap { it.shownLines }
        val messagesLines = messagesCombined.sections.flatMap { it.shownLines }
        val legacyLineCount = legacyCombined.shownLines
        val messagesLineCount = messagesCombined.shownLines
        val legacyFileIncluded = legacyLineCount > 0
        val messagesFileIncluded = messagesLineCount > 0

        if (!legacyFileIncluded && !messagesFileIncluded) {
            warnings.add("TV logs: connected to the TV but no log lines were returned (see logs/tv-diagnostics.txt)")
        }

        val legacyLogText = if (legacyFileIncluded) {
            TvLogText.buildLogFileText(
                TvLogText.LogFileInfo(
                    title = "TV legacy log",
                    fileLabel = "logs/tv-legacy-log.txt",
                    primarySource = TvLogText.PATH_LEGACY_LOG,
                    generated = generated,
                    app = appLabel,
                    tvName = tvName,
                    tvIp = tvIp,
                    session = sessionInfo,
                    combined = legacyCombined,
                    capsSummary = "current `tail -c ${TvLogText.LEGACY_CURRENT_TAIL_BYTES}`; rotated `.0.gz` `zcat | tail -c ${TvLogText.LEGACY_ROTATED0_TAIL_BYTES}`; " +
                        "extra rotated `.1.gz` `zcat | tail -c ${TvLogText.LEGACY_ROTATED1_TAIL_BYTES}`; " +
                        "combined cap ${TvLogText.MAX_LEGACY_TOTAL_CHARS} chars / ${TvLogText.MAX_LEGACY_TOTAL_LINES} lines",
                    notes = notes.toList(),
                    warnings = warnings.toList(),
                ),
            )
        } else {
            null
        }
        val messagesText = if (messagesFileIncluded) {
            TvLogText.buildLogFileText(
                TvLogText.LogFileInfo(
                    title = "TV messages log",
                    fileLabel = "logs/tv-messages.txt",
                    primarySource = TvLogText.PATH_MESSAGES,
                    generated = generated,
                    app = appLabel,
                    tvName = tvName,
                    tvIp = tvIp,
                    session = sessionInfo,
                    combined = messagesCombined,
                    capsSummary = "current `tail -c ${TvLogText.MESSAGES_CURRENT_TAIL_BYTES}`; rotated `.0.gz` `zcat | tail -c ${TvLogText.MESSAGES_ROTATED0_TAIL_BYTES}`; " +
                        "combined cap ${TvLogText.MAX_MESSAGES_TOTAL_CHARS} chars / ${TvLogText.MAX_MESSAGES_TOTAL_LINES} lines",
                    notes = notes.toList(),
                    warnings = warnings.toList(),
                ),
            )
        } else {
            null
        }

        val diagnosticsText = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = generated,
                app = appLabel,
                tvName = tvName,
                tvIp = tvIp,
                detection = detection,
                session = sessionInfo,
                attempts = attempts.toList(),
                outcomes = outcomes,
                legacyLineCount = legacyLineCount,
                messagesLineCount = messagesLineCount,
                legacyFileIncluded = legacyFileIncluded,
                messagesFileIncluded = messagesFileIncluded,
                warnings = warnings.toList(),
                notes = notes.toList(),
                logsCleared = logsCleared,
                clearLogsNote = clearLogsNote,
            ),
        )

        val mergeLines = TvLogText.truncateForMerge(legacyLines + messagesLines)
        val note = buildString {
            append("captured via $access")
            if (!keySession) append(" as ${credentials.user}")
            append(" — legacy-log $legacyLineCount line(s)")
            append(", messages ")
            append(if (messagesFileIncluded) "$messagesLineCount line(s)" else "not available")
            if (dmesgCaptured) append(", dmesg included")
            if (legacyLineCount == 0 && messagesLineCount == 0) append(" (no log lines returned)")
            append(TvLogText.clearLogsNoteSuffix(logsCleared, clearLogsNote))
        }
        val sessionLabel = sessionInfo.label(tvIp)

        logDetected(detection)
        if (credentials.mode == TvLogText.AuthMode.PASSWORD) {
            runCatching {
                DiagLog.event("tv_logs", "password_fallback", "reason" to (keyFailure ?: "root_ssh_unavailable"))
            }
        }
        runCatching {
            DiagLog.event(
                "tv_logs",
                "captured",
                "ip" to tvIp,
                "access" to if (keySession) "root_key" else "devmode_password",
                "key_source" to (keyUsed?.name ?: "none"),
                "legacy_lines" to legacyLineCount,
                "messages_lines" to messagesLineCount,
                "dmesg" to dmesgCaptured,
                "logs_cleared" to logsCleared,
                "warnings" to warnings.size,
                "ms" to (System.currentTimeMillis() - started),
            )
        }

        return CaptureResult(
            enabled = true,
            active = true,
            detection = detection,
            diagnosticsText = diagnosticsText,
            legacyLogText = legacyLogText,
            messagesText = messagesText,
            legacyLines = legacyLines,
            messagesLines = messagesLines,
            mergeLines = mergeLines,
            legacyLineCount = legacyLineCount,
            messagesLineCount = messagesLineCount,
            warnings = warnings.toList(),
            note = note,
            session = sessionLabel,
            access = access,
            keySource = keyUsed,
            logsCleared = logsCleared,
            clearLogsNote = clearLogsNote,
        )
    }

    // ── SSH transport (JSch) ──────────────────────────────────────────────────

    /**
     * Probes one TCP port with a short timeout; the socket is always closed.
     * Port 9922 on webOS often drops packets instead of refusing, so the timeout matters.
     */
    internal fun probePort(ip: String, port: Int, timeoutMs: Int = TvLogText.PROBE_TIMEOUT_MS): Boolean {
        var socket: Socket? = null
        return try {
            socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Pins JSch to algorithms Android's JCE can verify on API 26+ without BouncyCastle:
     * webOS Homebrew dropbear also offers RSA/ECDSA host keys, so Ed25519 is excluded (JSch
     * needs Java 15 or BouncyCastle for it, neither of which exists on older Android).
     * `ssh-rsa` is kept last for older dropbear builds; modern ones negotiate rsa-sha2-*.
     */
    private fun configureSession(session: Session) {
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "publickey,password,keyboard-interactive")
        session.setConfig("PubkeyAcceptedAlgorithms", "rsa-sha2-512,rsa-sha2-256,ssh-rsa")
        session.setConfig(
            "server_host_key",
            "rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521",
        )
        session.setConfig(
            "kex",
            "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256",
        )
        session.setConfig("cipher.s2c", "aes128-ctr,aes256-ctr")
        session.setConfig("cipher.c2s", "aes128-ctr,aes256-ctr")
        session.setConfig("mac.s2c", "hmac-sha2-256,hmac-sha2-512")
        session.setConfig("mac.c2s", "hmac-sha2-256,hmac-sha2-512")
    }

    private fun openSession(
        host: String,
        port: Int,
        user: String,
        keyBytes: ByteArray?,
        password: String?,
        connectTimeoutMs: Int,
        socketTimeoutMs: Int,
    ): Session {
        val jsch = JSch()
        if (keyBytes != null) {
            // OpenSSH-format RSA key straight from memory (app-private file or test bytes); no temp files.
            jsch.addIdentity(IDENTITY_NAME, keyBytes, null, null)
        }
        val session = jsch.getSession(user, host, port)
        configureSession(session)
        if (password != null) session.setPassword(password)
        session.setTimeout(socketTimeoutMs.coerceAtLeast(1))
        return try {
            session.connect(connectTimeoutMs.coerceAtLeast(1))
            session
        } catch (t: Throwable) {
            runCatching { session.disconnect() }
            throw t
        }
    }

    /**
     * Runs one bounded command over an established session. Reads the output through a
     * fixed byte sink, enforces a hard deadline/socket timeout, always disconnects the channel
     * and captures stderr separately. Never throws.
     */
    private fun runCommand(session: Session, spec: TvLogText.CommandSpec, remainingBudgetMs: Long): ExecResult {
        if (remainingBudgetMs < TvLogText.MIN_COMMAND_BUDGET_MS) {
            val skipped = TvLogText.CommandOutcome(spec, skippedReason = "total TV log capture budget reached")
            return ExecResult(skipped, "", 0L, "")
        }
        val started = System.currentTimeMillis()
        val timeoutMs = minOf(spec.timeoutMs, remainingBudgetMs).coerceAtLeast(1L)
        val sink = TvLogText.BoundedBytes(spec.maxBytes, spec.keepTail)
        val errBuffer = ByteArrayOutputStream()
        var channel: ChannelExec? = null
        var timedOut = false
        var exitCode: Int? = null
        var error: String? = null
        try {
            runCatching { session.setTimeout(timeoutMs.toInt().coerceAtLeast(1)) }
            val ch = session.openChannel("exec") as ChannelExec
            channel = ch
            ch.setCommand(spec.command)
            ch.setPty(false)
            ch.setErrStream(errBuffer, true)
            val input = ch.inputStream
            ch.connect(minOf(2_000L, timeoutMs).toInt().coerceAtLeast(1))
            val deadline = started + timeoutMs
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) sink.append(buffer, 0, read)
                if (System.currentTimeMillis() >= deadline) {
                    timedOut = true
                    break
                }
            }
            if (timedOut) {
                error = "timed out after ${TvLogText.durationText(timeoutMs)}"
                runCatching { ch.disconnect() }
            } else {
                val closeDeadline = System.currentTimeMillis() + 1_500L
                while (!ch.isClosed && System.currentTimeMillis() < closeDeadline) {
                    runCatching { Thread.sleep(20) }
                }
                if (!ch.isClosed) {
                    timedOut = true
                    error = "timed out waiting for command to exit"
                    runCatching { ch.disconnect() }
                } else {
                    exitCode = runCatching { ch.exitStatus }.getOrNull()?.takeIf { it >= 0 }
                }
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            val elapsed = System.currentTimeMillis() - started
            if (elapsed >= timeoutMs || t is SocketTimeoutException ||
                t.message?.contains("timeout", ignoreCase = true) == true
            ) {
                timedOut = true
                error = "timed out after ${TvLogText.durationText(timeoutMs)}"
            } else {
                error = describeFailure(t)
            }
        } finally {
            runCatching { channel?.disconnect() }
        }
        val durationMs = System.currentTimeMillis() - started
        val rawOutput = TvLogText.sanitizeText(sink.text())
        val stderr = TvLogText.sanitizeText(runCatching { errBuffer.toString("UTF-8") }.getOrDefault("")).trim()
        val byteCapped = spec.tailBytes != null && sink.totalBytes >= spec.tailBytes
        val truncated = sink.isTruncated || byteCapped
        if (error == null && exitCode != null && exitCode != 0) {
            error = stderr.lineSequence().firstOrNull { it.isNotBlank() }?.take(200) ?: "exit code $exitCode"
        } else if (error == null && exitCode == null && rawOutput.isEmpty()) {
            error = stderr.lineSequence().firstOrNull { it.isNotBlank() }?.take(200) ?: "no exit status"
        }
        val outputText = if (spec.diagnosticsSection != null) {
            val lines = TvLogText.cleanLines(rawOutput, redact = true)
            if (lines.isEmpty() && stderr.isNotEmpty()) {
                TvLogText.cleanLines(stderr, redact = true).joinToString("\n")
            } else {
                lines.joinToString("\n")
            }
        } else {
            ""
        }
        val outcome = TvLogText.CommandOutcome(
            spec = spec,
            exitCode = exitCode,
            timedOut = timedOut,
            durationMs = durationMs,
            rawBytes = sink.totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            truncated = truncated,
            output = outputText,
            error = error?.let { DiagText.redact(it) },
        )
        return ExecResult(outcome = outcome, rawOutput = rawOutput, totalBytes = sink.totalBytes, stderr = stderr)
    }

    private fun isAuthFailure(t: Throwable): Boolean {
        val text = buildString {
            append(t.message.orEmpty())
            var cause = t.cause
            var depth = 0
            while (cause != null && depth < 3) {
                append(' ').append(cause.message.orEmpty())
                cause = cause.cause
                depth++
            }
        }
        return text.contains("Auth fail", ignoreCase = true) ||
            text.contains("Auth cancel", ignoreCase = true) ||
            text.contains("USERAUTH", ignoreCase = true)
    }

    private fun describeFailure(t: Throwable): String {
        val message = (t.message ?: "").trim()
        val primary = if (message.isNotEmpty()) message else t.javaClass.simpleName
        val short = primary.lineSequence().firstOrNull().orEmpty().take(160)
        val cause = t.cause
        val causeMessage = cause?.message?.trim().orEmpty()
        return if (cause != null && causeMessage.isNotEmpty() && !short.contains(causeMessage)) {
            "$short (${cause.javaClass.simpleName}: $causeMessage)".take(220)
        } else {
            short
        }
    }

    // ── Parsing / small helpers ───────────────────────────────────────────────

    private fun applyMetadata(specId: String, rawOutput: String, state: ParsedState) {
        when (specId) {
            TvLogText.ID_ID -> {
                state.uid = TvLogText.parseUid(rawOutput)
                state.idOutput = rawOutput.trim().takeIf { it.isNotEmpty() }
            }
            TvLogText.ID_SYSTEM -> {
                state.uname = TvLogText.parseUname(rawOutput)
                state.uptime = TvLogText.parseUptime(rawOutput)
            }
            TvLogText.ID_CHECKS -> {
                state.devModeFlag = TvLogText.parsePresence(rawOutput, "devmode_enabled")
                state.homebrew = TvLogText.parsePresence(rawOutput, "homebrew")
            }
            TvLogText.ID_LOG_LISTING -> state.sizes = TvLogText.parseLsSizes(rawOutput)
            TvLogText.ID_NETSTAT -> state.listeningPorts = TvLogText.parseListeningPorts(rawOutput)
        }
    }

    private fun isCurrentLog(specId: String): Boolean =
        specId == TvLogText.ID_LEGACY_CURRENT || specId == TvLogText.ID_MESSAGES_CURRENT

    private fun logLabel(specId: String): String =
        if (specId == TvLogText.ID_LEGACY_CURRENT) "legacy-log" else "messages"

    private fun roleNote(specId: String): String = when (specId) {
        TvLogText.ID_LEGACY_ROTATED1 -> "oldest rotated history"
        TvLogText.ID_LEGACY_ROTATED0, TvLogText.ID_MESSAGES_ROTATED0 -> "older rotated history"
        else -> "newest entries"
    }

    private fun logSourcePath(specId: String): String = when (specId) {
        TvLogText.ID_LEGACY_CURRENT -> TvLogText.PATH_LEGACY_LOG
        TvLogText.ID_LEGACY_ROTATED0 -> TvLogText.PATH_LEGACY_ROTATED0
        TvLogText.ID_LEGACY_ROTATED1 -> TvLogText.PATH_LEGACY_ROTATED1
        TvLogText.ID_MESSAGES_CURRENT -> TvLogText.PATH_MESSAGES
        TvLogText.ID_MESSAGES_ROTATED0 -> TvLogText.PATH_MESSAGES_ROTATED0
        else -> TvLogText.PATH_LEGACY_LOG
    }

    private fun emptyLogSection(spec: TvLogText.CommandSpec, reason: String?): TvLogText.LogSectionInput =
        TvLogText.LogSectionInput(
            spec = spec,
            role = if (isCurrentLog(spec.id)) "current log" else "rotated file",
            roleNote = roleNote(spec.id),
            source = logSourcePath(spec.id),
            exitCode = null,
            timedOut = false,
            durationMs = 0L,
            rawBytes = 0,
            truncatedByByteCap = false,
            partialFirstLineDropped = false,
            error = reason,
            lines = emptyList(),
        )

    private fun looksLikeDmesgDenied(output: String): Boolean {
        val text = output.trim()
        if (text.isEmpty()) return false
        return Regex("(?i)(operation not permitted|permission denied|not permitted|dmesg:.*(denied|not permitted|not found)|dmesg: applet not found)")
            .containsMatchIn(text)
    }

    private fun appInfo(): String =
        "LG Power ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})"

    private fun stamp(timeMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val zone = TimeZone.getDefault()
        format.timeZone = zone
        val offsetMin = zone.getOffset(timeMs) / 60_000
        val sign = if (offsetMin >= 0) "+" else "-"
        val abs = kotlin.math.abs(offsetMin)
        val offset = String.format(Locale.US, "UTC%s%02d:%02d", sign, abs / 60, abs % 60)
        return "${format.format(Date(timeMs))} ($offset)"
    }
}
