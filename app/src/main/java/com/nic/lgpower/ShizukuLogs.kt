package com.nic.lgpower

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Looper
import com.nic.lgpower.cast.DiagLog
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional system-wide log capture through Shizuku ("System logs (Shizuku)" toggle, default off).
 *
 * Own-process capture in [Diagnostics] is unchanged and always runs. When the toggle is on and
 * the user has granted Shizuku permission, [capture] binds a short-lived Shizuku UserService
 * ([ShizukuShellService]) that runs read-only commands as the ADB shell user:
 *
 *  - `logs/system-logcat.txt`: system-wide `logcat -d -v threadtime -b main,system,crash -t 30000`
 *    (all PIDs: codec/audio daemons, Wi-Fi, other apps), capped like the own-process file.
 *  - `logs/system-diagnostics.txt`: bounded `dumpsys media.codec`, `dumpsys media.audio_flinger`,
 *    `dumpsys media.audio_policy`, `dumpsys audio`, `ip -s link` and filtered `getprop`, each with
 *    a hard timeout and byte cap. Wi-Fi link/ping diagnostics live in `logs/network.txt`
 *    ([NetworkDiagnostics]) and do not use Shizuku.
 *
 * Everything degrades: if Shizuku isn't running, permission was revoked, binding fails or a
 * command times out, the export continues with own-process logs and explanatory notes/warnings.
 * Every captured line passes through [DiagText.redact].
 *
 * The capture helper is blocking and serialized by [captureLock]; it must run on a background
 * thread because Shizuku delivers `ServiceConnection` callbacks on the main thread.
 */
object ShizukuLogs {

    // ── Preference keys ───────────────────────────────────────────────────────

    const val PREFS_NAME = "diagnostics"
    const val PREF_ENABLED = "shizuku_logs_enabled"
    const val REQUEST_CODE = 4201

    const val USER_SERVICE_TAG = "lgpower-shell"
    private const val USER_SERVICE_PROCESS_SUFFIX = "shell"

    /** Shizuku app package (the permission name says "manager", the package does not). */
    private val MANAGER_PACKAGES = listOf("moe.shizuku.privileged.api", "moe.shizuku.manager")

    private const val MIN_SHIZUKU_VERSION = 11
    private const val CONNECT_TIMEOUT_MS = 8_000L
    private const val CHUNK_BYTES = 192 * 1024

    private val captureLock = Any()

    // ── UI / state helpers ────────────────────────────────────────────────────

    enum class State { OFF, ACTIVE, NOT_RUNNING, NO_PERMISSION, UNSUPPORTED }

    /** Outcome of one export's system capture; never null for an enabled toggle. */
    data class CaptureResult(
        val enabled: Boolean,
        val active: Boolean,
        val state: State,
        val logcatText: String?,
        val diagnosticsText: String?,
        val logcatLines: List<String>,
        val logcatLineCount: Int,
        val diagnosticsLineCount: Int,
        val warnings: List<String>,
        val note: String,
        val shizukuInfo: String? = null,
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(PREF_ENABLED, false) }.getOrDefault(false)

    fun setEnabled(context: Context, enabled: Boolean) {
        runCatching { prefs(context).edit().putBoolean(PREF_ENABLED, enabled).apply() }
    }

    /** True while the Shizuku/Sui binder is alive. */
    fun isShizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** True when a binder is alive but its server API is older than Shizuku v11 (unsupported). */
    fun isUnsupported(): Boolean = runCatching {
        isShizukuRunning() && (Shizuku.isPreV11() || Shizuku.getVersion() < MIN_SHIZUKU_VERSION)
    }.getOrDefault(false)

    /** True when Shizuku is running and new enough to use UserService + permission APIs. */
    fun isAvailable(): Boolean = runCatching {
        isShizukuRunning() && !Shizuku.isPreV11() && Shizuku.getVersion() >= MIN_SHIZUKU_VERSION
    }.getOrDefault(false)

    fun hasPermission(): Boolean {
        if (!isAvailable()) return false
        return runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)
    }

    /** Combined state for the toggle row, summary/footer and export warnings. */
    fun state(context: Context): State {
        if (!isEnabled(context)) return State.OFF
        if (!isShizukuRunning()) return State.NOT_RUNNING
        if (isUnsupported()) return State.UNSUPPORTED
        if (!hasPermission()) return State.NO_PERMISSION
        return State.ACTIVE
    }

    fun requestPermission(requestCode: Int): Result<Unit> =
        runCatching { Shizuku.requestPermission(requestCode) }

    /**
     * Launch intent for the Shizuku manager app, or null when it isn't installed (e.g. Sui
     * or a Shizuku-free device). Never throws.
     */
    fun shizukuManagerIntent(context: Context): Intent? {
        val pm = context.packageManager
        for (pkg in MANAGER_PACKAGES) {
            val intent = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull() ?: continue
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return intent
        }
        return null
    }

    /** One-line state for the Logs screen summary and export notes. */
    fun summaryLine(state: State): String = when (state) {
        State.OFF -> "system logs via Shizuku: off"
        State.ACTIVE -> "system logs via Shizuku: on (system logcat + ADB diagnostics in ZIP)"
        State.NOT_RUNNING -> "system logs via Shizuku: on, Shizuku not running (ZIP falls back to own-process logs)"
        State.NO_PERMISSION -> "system logs via Shizuku: on, permission missing (ZIP falls back to own-process logs)"
        State.UNSUPPORTED -> "system logs via Shizuku: on, Shizuku 11+ required (ZIP falls back to own-process logs)"
    }

    /** Longer state text for the Logs screen status line. */
    fun statusLine(state: State): String = when (state) {
        State.OFF -> "System logs via Shizuku: off — own-process logs only."
        State.ACTIVE -> "System logs via Shizuku: on — full system logcat + ADB diagnostics will be included in Share ZIP."
        State.NOT_RUNNING -> "System logs via Shizuku is on, but Shizuku isn't running. Start Shizuku (wireless debugging / ADB); exports fall back to own-process logs until then."
        State.NO_PERMISSION -> "System logs via Shizuku is on, but permission isn't granted. Toggle off and on to allow it; exports fall back to own-process logs until then."
        State.UNSUPPORTED -> "System logs via Shizuku is on, but Shizuku 11 or newer is required. Update the Shizuku app; exports fall back to own-process logs."
    }

    // ── Capture entry points ──────────────────────────────────────────────────

    /**
     * Captures system logs for a ZIP export when the toggle is on. Runs on a background thread
     * (the caller's export path), serialized by [captureLock]. Never throws and always returns
     * a [CaptureResult]: disabled, fallback (enabled but not captured) or active.
     */
    fun capture(context: Context, progress: ((String) -> Unit)? = null): CaptureResult {
        val app = context.applicationContext
        if (!isEnabled(app)) return disabledResult()
        val generatedAt = System.currentTimeMillis()
        val info = appInfo()
        val current = state(app)
        if (current != State.ACTIVE) {
            DiagLog.event("export", "shizuku_capture_skipped", "state" to current.name)
            return unavailableResult(app, generatedAt, current, info)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return unavailableResult(
                app,
                generatedAt,
                current,
                info,
                extraReason = "system capture was requested on the main thread; it only runs from the background export path",
            )
        }
        synchronized(captureLock) {
            val lockedState = state(app)
            if (lockedState != State.ACTIVE) {
                return unavailableResult(app, generatedAt, lockedState, info)
            }
            return runCapture(app, generatedAt, info, progress)
        }
    }

    /** Defensive fallback for [Diagnostics] if [capture] somehow throws (e.g. OOM). */
    fun failureCapture(context: Context, error: Throwable): CaptureResult {
        val app = context.applicationContext
        val current = runCatching { state(app) }.getOrDefault(State.NOT_RUNNING)
        val reason = "system capture failed (${error.javaClass.simpleName}: ${error.message ?: "no detail"})"
        return unavailableResult(app, System.currentTimeMillis(), current, appInfo(), extraReason = reason)
    }

    // ── Session implementation ────────────────────────────────────────────────

    private fun runCapture(
        app: Context,
        generatedAt: Long,
        appInfo: String,
        progress: ((String) -> Unit)?,
    ): CaptureResult {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + ShizukuLogsText.TOTAL_BUDGET_MS
        val shizukuInfo = buildShizukuInfo(app)
        val warnings = ArrayList<String>()
        val args = buildArgs(app)
        val latch = CountDownLatch(1)
        val serviceRef = AtomicReference<IShizukuShellService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null) {
                    serviceRef.set(IShizukuShellService.Stub.asInterface(binder))
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceRef.set(null)
                latch.countDown()
            }
        }
        var bindAttempted = false
        try {
            progress?.invoke("connecting to Shizuku shell")
            val connectTimeout = minOf(CONNECT_TIMEOUT_MS, deadline - System.currentTimeMillis())
            if (connectTimeout < 1_000L) {
                return unavailableResult(
                    app,
                    generatedAt,
                    State.ACTIVE,
                    appInfo,
                    shizukuInfo,
                    "the capture time budget was already exhausted before connecting",
                )
            }
            bindAttempted = true
            val bind = runCatching { Shizuku.bindUserService(args, conn) }
            if (bind.isFailure) {
                val error = bind.exceptionOrNull()
                val reason = "could not bind the Shizuku shell service " +
                    "(${error?.javaClass?.simpleName}: ${error?.message ?: "unknown error"})"
                DiagLog.event("export", "shizuku_capture_failed", "reason" to reason)
                return unavailableResult(app, generatedAt, State.ACTIVE, appInfo, shizukuInfo, reason)
            }
            val connected = latch.await(connectTimeout, TimeUnit.MILLISECONDS)
            val service = serviceRef.get()
            if (!connected || service == null) {
                val reason = if (connected) {
                    "the Shizuku shell service disconnected while connecting"
                } else {
                    "the Shizuku shell service did not connect within ${connectTimeout / 1000}s"
                }
                DiagLog.event("export", "shizuku_capture_failed", "reason" to reason)
                return unavailableResult(app, generatedAt, State.ACTIVE, appInfo, shizukuInfo, reason)
            }

            progress?.invoke("collecting system logcat via Shizuku")
            val logcat = runLogcat(service, deadline)
            val prepared = ShizukuLogsText.prepareLogcatLines(logcat.output)
            val logcatInfo = ShizukuLogsText.LogcatExecInfo(
                command = logcat.command,
                fallbackUsed = logcat.fallbackUsed,
                fallbackNote = logcat.fallbackNote,
                exitCode = logcat.exitCode,
                timedOut = logcat.timedOut,
                durationMs = logcat.durationMs,
                error = logcat.error,
            )
            val logcatText = ShizukuLogsText.buildLogcatText(
                generatedAt = stamp(generatedAt),
                appInfo = appInfo,
                shizukuInfo = shizukuInfo,
                exec = logcatInfo,
                prepared = prepared,
            )
            when {
                logcat.error != null -> warnings.add("system logcat via Shizuku failed: ${logcat.error}")
                logcat.timedOut -> warnings.add(
                    "system logcat via Shizuku timed out after ${ShizukuLogsText.fmtSeconds(logcat.durationMs)}; " +
                        "partial output (${prepared.lines.size} line(s)) was kept",
                )
            }

            progress?.invoke("collecting ADB diagnostics via Shizuku")
            val outcomes = ArrayList<ShizukuLogsText.DiagnosticOutcome>()
            val commands = ShizukuLogsText.DIAGNOSTIC_COMMANDS
            commands.forEachIndexed { index, spec ->
                progress?.invoke("ADB diagnostics ${index + 1}/${commands.size}: ${spec.title}")
                val remaining = deadline - System.currentTimeMillis()
                if (remaining < 1_500L) {
                    outcomes.add(skippedOutcome(spec, "capture time budget (~${ShizukuLogsText.TOTAL_BUDGET_MS / 1000}s) reached"))
                    warnings.add("system diagnostics: ${spec.title} skipped (time budget reached)")
                    return@forEachIndexed
                }
                val timeout = minOf(spec.timeoutMs, remaining)
                val primary = execute(service, spec.command, timeout, spec.maxBytes, spec.keepTail)
                var used = primary
                var fallbackUsed = false
                var fallbackNote: String? = null
                if (spec.fallbackCommand != null &&
                    (primary.error != null || ShizukuLogsText.looksLikeCommandFailure(primary.exitCode ?: -1, primary.output))
                ) {
                    val primaryReason = describeFailure(primary)
                    val remainingForFallback = deadline - System.currentTimeMillis()
                    if (remainingForFallback >= 1_500L) {
                        val fallback = execute(
                            service,
                            spec.fallbackCommand,
                            minOf(spec.timeoutMs, remainingForFallback),
                            spec.maxBytes,
                            spec.keepTail,
                        )
                        fallbackUsed = true
                        fallbackNote = "primary `${spec.command}` failed ($primaryReason); used fallback command"
                        used = fallback
                    } else {
                        fallbackNote = "primary `${spec.command}` failed ($primaryReason); fallback skipped (time budget reached)"
                    }
                }
                outcomes.add(
                    ShizukuLogsText.DiagnosticOutcome(
                        title = spec.title,
                        primaryCommand = spec.command,
                        usedCommand = used.command,
                        exitCode = used.exitCode,
                        timedOut = used.timedOut,
                        durationMs = used.durationMs,
                        output = used.output,
                        outputBytes = used.bytes,
                        truncatedByService = used.truncated,
                        keepTail = spec.keepTail,
                        fallbackUsed = fallbackUsed,
                        fallbackNote = fallbackNote,
                        error = used.error,
                        skippedReason = null,
                        maxBytes = spec.maxBytes,
                    ),
                )
                val fallbackAlsoFailed = fallbackUsed && spec.fallbackCommand != null &&
                    ShizukuLogsText.looksLikeCommandFailure(used.exitCode ?: -1, used.output)
                val failed = used.error != null || used.timedOut || (used.exitCode ?: -1) != 0 ||
                    used.output.isBlank() || fallbackAlsoFailed
                when {
                    used.timedOut -> warnings.add(
                        "system diagnostics: ${spec.title} timed out after ${ShizukuLogsText.fmtSeconds(used.durationMs)}; " +
                            "partial output was kept",
                    )
                    failed -> warnings.add(
                        "system diagnostics: ${spec.title} failed" +
                            (if (fallbackUsed) " via fallback" else "") +
                            " (${describeFailure(used)})",
                    )
                }
            }

            val elapsedMs = System.currentTimeMillis() - startedAt
            val okCommands = outcomes.count {
                it.skippedReason == null && it.error == null && !it.timedOut && (it.exitCode ?: -1) == 0
            }
            // If neither system logcat nor any diagnostic command produced output, treat the
            // session as a clean fallback (NOT-CAPTURED notes + README warning) rather than an
            // active capture with empty files — e.g. the Shizuku binder died mid-export.
            if (logcat.error != null && okCommands == 0) {
                val diagReason = outcomes.firstNotNullOfOrNull { outcome ->
                    when {
                        outcome.error != null -> outcome.error
                        outcome.timedOut -> "timed out"
                        outcome.skippedReason == null && (outcome.exitCode ?: -1) != 0 ->
                            "exit ${outcome.exitCode ?: "?"}"
                        else -> null
                    }
                }
                val reason = buildString {
                    append("Shizuku shell commands failed (logcat: ${logcat.error}")
                    if (diagReason != null) append("; diagnostics: $diagReason")
                    append(")")
                }
                DiagLog.event("export", "shizuku_capture_failed", "reason" to reason)
                return unavailableResult(app, generatedAt, State.ACTIVE, appInfo, shizukuInfo, reason)
            }
            val diagnosticsText = ShizukuLogsText.buildDiagnosticsText(
                generatedAt = stamp(generatedAt),
                appInfo = appInfo,
                shizukuInfo = shizukuInfo,
                outcomes = outcomes,
                elapsedMs = elapsedMs,
                budgetMs = ShizukuLogsText.TOTAL_BUDGET_MS,
            )
            val note = buildString {
                append("Shizuku system logs: active")
                append(" · logcat ").append(if (logcat.error == null) "${prepared.lines.size} line(s)" else "failed")
                append(" · diagnostics $okCommands/${outcomes.size} command(s) ok")
            }
            DiagLog.event(
                "export",
                "shizuku_capture",
                "active" to true,
                "logcat_lines" to prepared.lines.size,
                "diagnostics_ok" to okCommands,
                "warnings" to warnings.size,
            )
            return CaptureResult(
                enabled = true,
                active = true,
                state = State.ACTIVE,
                logcatText = logcatText,
                diagnosticsText = diagnosticsText,
                logcatLines = prepared.lines,
                logcatLineCount = prepared.lines.size,
                diagnosticsLineCount = ShizukuLogsText.countLines(diagnosticsText),
                warnings = warnings,
                note = note,
                shizukuInfo = shizukuInfo,
            )
        } catch (t: Throwable) {
            val reason = "system capture failed (${t.javaClass.simpleName}: ${t.message ?: "no detail"})"
            DiagLog.event("export", "shizuku_capture_failed", "reason" to reason)
            return unavailableResult(app, generatedAt, State.ACTIVE, appInfo, shizukuInfo, reason)
        } finally {
            if (bindAttempted) unbind(args, conn)
        }
    }

    private data class ExecResult(
        val command: String,
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val bytes: Int,
        val truncated: Boolean,
        val output: String,
        val error: String?,
    )

    private data class LogcatRun(
        val output: String,
        val command: String,
        val fallbackUsed: Boolean,
        val fallbackNote: String?,
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val error: String?,
    )

    private fun runLogcat(service: IShizukuShellService, deadline: Long): LogcatRun {
        val failures = ArrayList<String>()
        var last: ExecResult? = null
        for ((index, command) in ShizukuLogsText.LOGCAT_COMMANDS.withIndex()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining < 1_200L) {
                failures.add("`$command` skipped: time budget reached")
                break
            }
            val timeout = minOf(ShizukuLogsText.LOGCAT_TIMEOUT_MS, remaining)
            val exec = execute(service, command, timeout, ShizukuLogsText.MAX_SYSTEM_LOG_BYTES, keepTail = true)
            last = exec
            val parsed = exec.output.lineSequence().count { DiagText.parseLogcatLine(it) != null }
            if (exec.error == null && parsed > 0) {
                return LogcatRun(
                    output = exec.output,
                    command = command,
                    fallbackUsed = index > 0,
                    fallbackNote = if (index > 0) "earlier logcat command(s) failed: ${failures.joinToString("; ")}" else null,
                    exitCode = exec.exitCode,
                    timedOut = exec.timedOut,
                    durationMs = exec.durationMs,
                    error = null,
                )
            }
            val why = when {
                exec.error != null -> exec.error
                exec.timedOut -> "timed out after ${ShizukuLogsText.fmtSeconds(exec.durationMs)}"
                (exec.exitCode ?: -1) != 0 -> "exit ${exec.exitCode ?: "?"}"
                else -> "no threadtime logcat lines"
            }
            failures.add("`$command`: $why")
        }
        val combined = failures.joinToString("; ").ifEmpty { "no logcat command could run" }
        return LogcatRun(
            output = "",
            command = last?.command ?: ShizukuLogsText.LOGCAT_COMMANDS.first(),
            fallbackUsed = false,
            fallbackNote = null,
            exitCode = last?.exitCode,
            timedOut = last?.timedOut ?: false,
            durationMs = last?.durationMs ?: 0L,
            error = combined,
        )
    }

    private fun execute(
        service: IShizukuShellService,
        command: String,
        timeoutMs: Long,
        maxBytes: Int,
        keepTail: Boolean,
    ): ExecResult {
        val safeTimeout = timeoutMs.coerceIn(500L, 30_000L).toInt()
        val startedAt = System.currentTimeMillis()
        return try {
            val metaText = service.run(command, safeTimeout, maxBytes, keepTail)
            val meta = ShizukuLogsText.parseRunMeta(metaText)
            val expected = meta.bytes.coerceIn(0, maxBytes.coerceAtLeast(0))
            val bytes = if (expected > 0) readChunks(service, expected) else ByteArray(0)
            val output = String(bytes, Charsets.UTF_8)
            val duration = if (meta.durationMs > 0) meta.durationMs else System.currentTimeMillis() - startedAt
            ExecResult(
                command = command,
                exitCode = if (meta.timedOut) null else meta.exitCode.takeIf { it >= 0 },
                timedOut = meta.timedOut,
                durationMs = duration,
                bytes = meta.bytes,
                truncated = meta.truncated,
                output = output,
                error = meta.error,
            )
        } catch (t: Throwable) {
            ExecResult(
                command = command,
                exitCode = null,
                timedOut = false,
                durationMs = System.currentTimeMillis() - startedAt,
                bytes = 0,
                truncated = false,
                output = "",
                error = "${t.javaClass.simpleName}: ${t.message ?: "no detail"}",
            )
        }
    }

    private fun readChunks(service: IShizukuShellService, totalBytes: Int): ByteArray {
        val out = ByteArray(totalBytes)
        var offset = 0
        while (offset < totalBytes) {
            val want = minOf(CHUNK_BYTES, totalBytes - offset)
            val chunk = service.readChunk(offset, want)
            if (chunk.isEmpty()) break
            val count = minOf(chunk.size, totalBytes - offset)
            System.arraycopy(chunk, 0, out, offset, count)
            offset += count
        }
        return if (offset == totalBytes) out else out.copyOf(offset)
    }

    private fun skippedOutcome(spec: ShizukuLogsText.CommandSpec, reason: String): ShizukuLogsText.DiagnosticOutcome =
        ShizukuLogsText.DiagnosticOutcome(
            title = spec.title,
            primaryCommand = spec.command,
            usedCommand = spec.command,
            exitCode = null,
            timedOut = false,
            durationMs = 0L,
            output = "",
            outputBytes = 0,
            truncatedByService = false,
            keepTail = spec.keepTail,
            fallbackUsed = false,
            fallbackNote = null,
            error = null,
            skippedReason = reason,
            maxBytes = spec.maxBytes,
        )

    private fun describeFailure(result: ExecResult): String {
        if (result.error != null) return result.error
        if (result.timedOut) return "timed out after ${ShizukuLogsText.fmtSeconds(result.durationMs)}"
        if ((result.exitCode ?: -1) != 0) {
            return "exit ${result.exitCode ?: "?"}" + if (result.output.isBlank()) ", no output" else ""
        }
        if (result.output.isBlank()) return "no output"
        return "exit ${result.exitCode ?: "?"}"
    }

    private fun buildArgs(context: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(context, ShizukuShellService::class.java))
            .tag(USER_SERVICE_TAG)
            .version(BuildConfig.VERSION_CODE)
            .debuggable(BuildConfig.DEBUG)
            .daemon(false)
            // Required: UserServiceArgs.forAdd() throws if the process-name suffix is null.
            .processNameSuffix(USER_SERVICE_PROCESS_SUFFIX)

    private fun unbind(args: Shizuku.UserServiceArgs, conn: ServiceConnection) {
        // Release the app-side connection first (this clears Shizuku's connection cache on
        // recent servers), then ask Shizuku to remove and destroy the user service so its
        // app_process exits via ShizukuShellService.destroy().
        runCatching { Shizuku.unbindUserService(args, conn, false) }
        runCatching { Shizuku.unbindUserService(args, null, true) }
    }

    // ── Fallback / disabled results ───────────────────────────────────────────

    private fun disabledResult(): CaptureResult = CaptureResult(
        enabled = false,
        active = false,
        state = State.OFF,
        logcatText = null,
        diagnosticsText = null,
        logcatLines = emptyList(),
        logcatLineCount = 0,
        diagnosticsLineCount = 0,
        warnings = emptyList(),
        note = "System logs via Shizuku: off (own-process logs only)",
    )

    private fun unavailableReason(state: State): String = when (state) {
        State.NOT_RUNNING -> "Shizuku isn't running. Start Shizuku (wireless debugging / ADB), then export again."
        State.NO_PERMISSION -> "Shizuku permission is not granted. Toggle System logs (Shizuku) off and on to allow it."
        State.UNSUPPORTED -> "Shizuku 11 or newer is required for system logs."
        State.ACTIVE, State.OFF -> "system capture is unavailable."
    }

    private fun unavailableResult(
        app: Context,
        generatedAt: Long,
        state: State,
        appInfo: String,
        shizukuInfo: String? = null,
        extraReason: String? = null,
    ): CaptureResult {
        val reason = extraReason?.takeIf { it.isNotBlank() } ?: unavailableReason(state)
        val info = shizukuInfo ?: runCatching { buildShizukuInfo(app) }.getOrNull()
        val fileReason = buildString {
            append(reason)
            if (!info.isNullOrBlank()) append("\nShizuku: $info")
        }
        val stampText = stamp(generatedAt)
        return CaptureResult(
            enabled = true,
            active = false,
            state = state,
            logcatText = ShizukuLogsText.buildNotCapturedText(
                "system logcat (all processes via Shizuku)",
                stampText,
                appInfo,
                fileReason,
            ),
            diagnosticsText = ShizukuLogsText.buildNotCapturedText(
                "system diagnostics (read-only ADB shell commands via Shizuku)",
                stampText,
                appInfo,
                fileReason,
            ),
            logcatLines = emptyList(),
            logcatLineCount = 0,
            diagnosticsLineCount = 0,
            warnings = listOf(
                "System logs via Shizuku were enabled but not captured: $reason Own-process logs are still included.",
            ),
            note = "Shizuku system logs: not captured ($reason)",
            shizukuInfo = info,
        )
    }

    // ── Small helpers ─────────────────────────────────────────────────────────

    private fun buildShizukuInfo(context: Context): String {
        val apiVersion = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val identity = when (uid) {
            0 -> "root"
            2000 -> "ADB shell"
            -1 -> "unknown"
            else -> "uid $uid"
        }
        val manager = runCatching {
            MANAGER_PACKAGES.mapNotNull { pkg ->
                runCatching { context.packageManager.getPackageInfo(pkg, 0) }
                    .getOrNull()
                    ?.let { info -> "$pkg ${info.versionName ?: "?"}" }
            }.firstOrNull()
        }.getOrNull()
        return buildString {
            append("API $apiVersion · privilege $identity (uid $uid)")
            if (manager != null) append(" · manager $manager")
        }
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
