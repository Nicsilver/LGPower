package com.nic.lgpower

import android.app.ActivityManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process as AndroidProcess
import android.util.Range
import android.view.Display
import android.view.WindowManager
import androidx.core.content.FileProvider
import com.henry.kite.capture.AudioCodecSupport
import com.nic.lgpower.cast.AirPlayAudioPrefs
import com.nic.lgpower.cast.CastQuality
import com.nic.lgpower.cast.DiagLog
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * In-app logs & diagnostics: captures this app's own logcat (no root, ADB or extra
 * permission), gathers device/encoder/settings/TV context and builds either a copyable
 * text summary or a ZIP under `filesDir/diag/`.
 *
 * ZIP exports also include app-side network diagnostics (`logs/network.txt`, via
 * [NetworkDiagnostics], always on) and — when the default-off "System logs (Shizuku)"
 * toggle is enabled — system-wide logcat and ADB-only diagnostics through [ShizukuLogs]
 * (`logs/system-logcat.txt`, `logs/system-diagnostics.txt`). Own-process capture is never
 * replaced, and Shizuku failures degrade to notes/warnings. The default-on "TV logs (root /
 * Dev mode)" toggle adds TV-side `/var/log/legacy-log` + `/var/log/messages` (plus a
 * detection/access report) through [TvDiagnostics] and merges matching TV lines into the
 * audio/video/cast views; after a successful non-empty fetch on a rooted TV, the fetched TV
 * logs are cleared when "Clear TV logs after fetching" is on (default). TV failures also
 * degrade to notes/warnings.
 *
 * All capture and export failures are non-fatal: every section degrades to an explanatory
 * note, and the ZIP is written to a temp file and renamed only when complete.
 */
object Diagnostics {

    // ── Constants ─────────────────────────────────────────────────────────────

    private const val DIAG_DIR = "diag"
    private const val CAPTURE_DIR = "capture"
    private const val CAPTURE_CURRENT = "current.log"
    private const val CAPTURE_PREVIOUS = "previous.log"
    private const val LOG_PATH = "/system/bin/logcat"
    private const val FILE_PROVIDER_SUFFIX = ".fileprovider"

    private const val MAX_RING_LINES = 12_000
    private const val MAX_CAPTURE_BYTES = 3_000_000L
    private const val MAX_CAPTURE_RETRIES = 3
    private const val MAX_ALL_LOG_LINES = 24_000
    private const val MAX_ALL_LOG_CHARS = 6_000_000
    private const val MAX_FILTERED_LINES = 8_000
    private const val MAX_FILTERED_CHARS = 2_000_000
    private const val MAX_PREF_VALUE_CHARS = 4_000
    private const val MAX_DIAG_CHARS = 1_500_000
    private const val MAX_CLIPBOARD_CHARS = 300_000
    private const val MAX_KEEP_ZIPS = 6
    private const val TV_STATUS_TIMEOUT_MS = 14_000L
    private const val TV_STATUS_CACHE_MS = 5 * 60_000L
    private const val LIVE_TAIL_LINES = 400

    private val HINT_PATTERN = Regex(
        "(?i)(unrecognized option|unknown option|invalid option|usage:|unknown argument|bad option)",
    )

    private val TV_NAME_FALLBACK = "LG TV"

    // ── Capture state ─────────────────────────────────────────────────────────

    private val captureLock = Any()
    private val ring = ArrayDeque<String>()
    private var captureInitialized = false
    private var captureWriter: BufferedWriter? = null
    private var captureBytes = 0L
    private var lastCaptureFlushMs = 0L
    private var currentCaptureFile: File? = null
    private var previousCaptureFile: File? = null
    private var capturedTotal = 0L
    private var liveVersion = 0L
    @Volatile private var captureRunning = false
    @Volatile private var captureError: String? = null
    @Volatile private var captureNote: String? = null
    @Volatile private var captureStartedAt = 0L

    @Volatile private var lastTvStatus: String? = null
    @Volatile private var lastTvStatusAt = 0L

    // ── Public data types ─────────────────────────────────────────────────────

    data class LiveTail(
        val text: String,
        val shownLines: Int,
        val ringLines: Int,
        val capturedTotal: Long,
        val version: Long,
        val running: Boolean,
        val error: String?,
        val note: String?,
        val startedAt: Long,
    )

    data class CopyResult(
        val text: String,
        val chars: Int,
        val truncated: Boolean,
        val warnings: List<String>,
    )

    data class ExportResult(
        val file: File,
        val bytes: Long,
        val entryCount: Int,
        val warnings: List<String>,
    )

    private data class Snapshot(
        val generatedAt: Long,
        val readme: String,
        val device: String,
        val settings: String,
        val allLogcat: String,
        val audio: String,
        val video: String,
        val cast: String,
        val tvStatus: String,
        val diag: String,
        val network: String?,
        val system: ShizukuLogs.CaptureResult?,
        val tv: TvDiagnostics.CaptureResult?,
        val warnings: List<String>,
        val allLogcatLines: Int,
        val captureInfo: String,
    )

    private data class CaptureSnapshot(
        val previous: List<String>,
        val current: List<String>,
        val ring: List<String>,
        val totalRing: Long,
        val capturedTotal: Long,
        val running: Boolean,
        val error: String?,
        val note: String?,
        val startedAt: Long,
        val currentBytes: Long,
    )

    private data class LogcatDump(val lines: List<String>, val note: String?)

    private data class DumpRun(
        val lines: List<String>,
        val exitCode: Int,
        val timedOut: Boolean,
        val hint: String?,
    )

    private sealed class StreamOutcome {
        object Fallback : StreamOutcome()
        data class Ended(val why: String) : StreamOutcome()
    }

    // ── Continuous capture ────────────────────────────────────────────────────

    /**
     * Starts the own-process logcat reader once per process. Safe to call from
     * Application.onCreate and from activities; subsequent calls are no-ops.
     */
    fun ensureCapture(context: Context) {
        val app = context.applicationContext
        val start: Boolean
        synchronized(captureLock) {
            if (captureInitialized) return
            captureInitialized = true
            start = true
        }
        if (!start) return
        captureStartedAt = System.currentTimeMillis()
        thread(name = "lgpower-logcat-capture", isDaemon = true) {
            captureLoop(app)
        }
    }

    private fun captureLoop(app: Context) {
        try {
            setupCaptureFiles(app)
            var useFallback = false
            var attempts = 0
            while (attempts < MAX_CAPTURE_RETRIES) {
                when (val outcome = streamLogcat(useFallback)) {
                    is StreamOutcome.Fallback -> {
                        useFallback = true
                        synchronized(captureLock) {
                            captureNote = "logcat --pid was not accepted; reading unfiltered logcat and keeping pid ${AndroidProcess.myPid()}"
                            captureError = null
                        }
                    }
                    is StreamOutcome.Ended -> {
                        attempts++
                        synchronized(captureLock) {
                            captureRunning = false
                            captureError = if (attempts < MAX_CAPTURE_RETRIES) {
                                "logcat capture ended (${outcome.why}); retrying"
                            } else {
                                "logcat capture ended (${outcome.why}); export will fall back to logcat -d"
                            }
                        }
                        if (attempts < MAX_CAPTURE_RETRIES) {
                            runCatching { Thread.sleep(1_500) }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            synchronized(captureLock) {
                captureRunning = false
                captureError = "logcat capture failed: ${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
            }
        }
    }

    private fun setupCaptureFiles(app: Context) {
        val dir = File(app.filesDir, "$DIAG_DIR/$CAPTURE_DIR")
        val ready = dir.exists() || runCatching { dir.mkdirs() }.getOrDefault(false)
        synchronized(captureLock) {
            captureStartedAt = System.currentTimeMillis()
            val current = File(dir, CAPTURE_CURRENT)
            val previous = File(dir, CAPTURE_PREVIOUS)
            currentCaptureFile = current
            previousCaptureFile = previous
            if (!ready) return
            runCatching {
                // Keep the previous process run's capture so a cast that stopped before a
                // restart is still included in all-logcat.txt.
                if (current.isFile && current.length() > 0) {
                    if (previous.exists()) previous.delete()
                    if (!current.renameTo(previous)) {
                        previous.writeBytes(current.readBytes())
                        current.delete()
                    }
                }
            }
            runCatching {
                captureWriter = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(current, true), Charsets.UTF_8),
                    32 * 1024,
                )
                captureBytes = if (current.isFile) current.length() else 0L
                writeCaptureLineLocked(
                    "===== LGPower log capture started ${stamp(System.currentTimeMillis())} pid=${AndroidProcess.myPid()} =====",
                )
            }
        }
    }

    private fun streamLogcat(fallback: Boolean): StreamOutcome {
        val pid = AndroidProcess.myPid()
        val command = if (fallback) {
            listOf(LOG_PATH, "-v", "threadtime")
        } else {
            listOf(LOG_PATH, "-v", "threadtime", "--pid", pid.toString())
        }
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            return StreamOutcome.Ended("could not start logcat: ${t.javaClass.simpleName}: ${t.message ?: "no detail"}")
        }
        synchronized(captureLock) {
            captureRunning = true
            captureError = null
        }
        var parsedLines = 0
        var hint: String? = null
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val parsed = DiagText.parseLogcatLine(line)
                    if (parsed != null) {
                        parsedLines++
                        if (!fallback || parsed.pid == pid) appendCaptureLine(line)
                    } else {
                        if (hint == null && HINT_PATTERN.containsMatchIn(line)) hint = line.trim()
                        // Keep buffer markers ("--------- beginning of main").
                        if (line.startsWith("---------")) appendCaptureLine(line)
                    }
                }
            }
        } catch (t: Throwable) {
            hint = hint ?: "${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
        } finally {
            runCatching { process.destroy() }
        }
        val code = runCatching {
            if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else -1
        }.getOrDefault(-1)
        synchronized(captureLock) {
            captureRunning = false
        }
        if (!fallback && (hint != null || (parsedLines == 0 && code != 0))) {
            return StreamOutcome.Fallback
        }
        return StreamOutcome.Ended(hint ?: "exit $code, $parsedLines line(s)")
    }

    private fun appendCaptureLine(line: String) {
        synchronized(captureLock) {
            ring.addLast(line)
            while (ring.size > MAX_RING_LINES) ring.removeFirst()
            capturedTotal++
            liveVersion++
            writeCaptureLineLocked(line)
        }
    }

    /** Caller must hold [captureLock]. */
    private fun writeCaptureLineLocked(line: String) {
        try {
            if (captureWriter == null) return
            if (captureBytes > MAX_CAPTURE_BYTES) rotateCaptureLocked()
            val writer = captureWriter ?: return
            writer.write(line)
            writer.newLine()
            captureBytes += line.length + 1
            val now = System.currentTimeMillis()
            if (now - lastCaptureFlushMs >= 500) {
                writer.flush()
                lastCaptureFlushMs = now
            }
        } catch (_: Throwable) {
            runCatching { captureWriter?.close() }
            captureWriter = null
        }
    }

    /** Caller must hold [captureLock]. */
    private fun rotateCaptureLocked() {
        runCatching {
            captureWriter?.flush()
            captureWriter?.close()
        }
        captureWriter = null
        val current = currentCaptureFile ?: return
        val previous = previousCaptureFile ?: return
        runCatching {
            if (previous.exists()) previous.delete()
            if (current.exists() && !current.renameTo(previous)) {
                previous.writeBytes(current.readBytes())
                current.delete()
            }
            captureWriter = BufferedWriter(
                OutputStreamWriter(FileOutputStream(current, true), Charsets.UTF_8),
                32 * 1024,
            )
            captureBytes = if (current.isFile) current.length() else 0L
            lastCaptureFlushMs = System.currentTimeMillis()
            writeCaptureLineLocked("===== capture rotated ${stamp(System.currentTimeMillis())} =====")
        }
    }

    /** Latest captured lines for the live view; never blocks on export or network work. */
    fun liveTail(limit: Int = LIVE_TAIL_LINES): LiveTail {
        val safeLimit = limit.coerceAtLeast(1)
        return synchronized(captureLock) {
            val all = ring.toList()
            val tail = if (all.size > safeLimit) all.subList(all.size - safeLimit, all.size) else all
            LiveTail(
                // Redact at the display boundary too: a log line must never surface a key/token
                // even in the on-screen live viewer.
                text = tail.joinToString("\n") { DiagText.redact(it) },
                shownLines = tail.size,
                ringLines = all.size,
                capturedTotal = capturedTotal,
                version = liveVersion,
                running = captureRunning,
                error = captureError,
                note = captureNote,
                startedAt = captureStartedAt,
            )
        }
    }

    private fun captureSnapshot(app: Context): CaptureSnapshot {
        synchronized(captureLock) {
            runCatching { captureWriter?.flush() }
            val dir = File(app.filesDir, "$DIAG_DIR/$CAPTURE_DIR")
            val previous = readFileLines(File(dir, CAPTURE_PREVIOUS), MAX_ALL_LOG_LINES, MAX_ALL_LOG_CHARS)
            val current = readFileLines(File(dir, CAPTURE_CURRENT), MAX_ALL_LOG_LINES, MAX_ALL_LOG_CHARS)
            val ringCopy = ring.toList()
            val currentFile = File(dir, CAPTURE_CURRENT)
            return CaptureSnapshot(
                previous = previous,
                current = current,
                ring = ringCopy,
                totalRing = ringCopy.size.toLong(),
                capturedTotal = capturedTotal,
                running = captureRunning,
                error = captureError,
                note = captureNote,
                startedAt = captureStartedAt,
                currentBytes = if (currentFile.isFile) currentFile.length() else 0L,
            )
        }
    }

    // ── Fresh logcat dump ─────────────────────────────────────────────────────

    private fun logcatDump(app: Context): LogcatDump {
        val cache = app.cacheDir
        val directFile = runCatching { File.createTempFile("lgpower-logcat-d", ".txt", cache) }.getOrNull()
            ?: return LogcatDump(emptyList(), "fresh logcat -d skipped: could not create a temp file")
        val fallbackFile = runCatching { File.createTempFile("lgpower-logcat-a", ".txt", cache) }.getOrNull()
        try {
            val pid = AndroidProcess.myPid()
            val direct = runLogcatDump(
                listOf(LOG_PATH, "-d", "-v", "threadtime", "--pid", pid.toString()),
                directFile,
            )
            val directHasLogs = direct.lines.any { DiagText.parseLogcatLine(it) != null }
            if (!direct.timedOut && direct.exitCode == 0 && directHasLogs) {
                return LogcatDump(direct.lines, null)
            }
            if (fallbackFile != null) {
                val fallback = runLogcatDump(listOf(LOG_PATH, "-d", "-v", "threadtime"), fallbackFile)
                val own = fallback.lines.filter { line ->
                    line.startsWith("---------") || DiagText.parseLogcatLine(line)?.pid == pid
                }
                if (own.isNotEmpty()) {
                    val why = direct.hint ?: if (direct.timedOut) "timed out" else "exit ${direct.exitCode}"
                    return LogcatDump(
                        own,
                        "logcat -d --pid unavailable/failed ($why); used unfiltered logcat -d filtered to pid $pid",
                    )
                }
            }
            val why = direct.hint ?: when {
                direct.timedOut -> "timed out"
                direct.exitCode != 0 -> "exit ${direct.exitCode}"
                else -> "no lines"
            }
            return LogcatDump(direct.lines, "fresh logcat -d snapshot unavailable ($why)")
        } finally {
            runCatching { directFile.delete() }
            runCatching { fallbackFile?.delete() }
        }
    }

    private fun runLogcatDump(args: List<String>, outFile: File): DumpRun {
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(outFile).start()
            val finished = process.waitFor(6, TimeUnit.SECONDS)
            val exit = if (finished) {
                process.exitValue()
            } else {
                runCatching { process.destroy() }
                -1
            }
            val lines = readFileLines(outFile, MAX_ALL_LOG_LINES, MAX_ALL_LOG_CHARS)
            val parsedLines = lines.count { DiagText.parseLogcatLine(it) != null }
            val hint = if (parsedLines == 0) lines.firstOrNull { HINT_PATTERN.containsMatchIn(it) }?.trim() else null
            DumpRun(lines, exit, !finished, hint)
        } catch (t: Throwable) {
            DumpRun(emptyList(), -1, false, "${t.javaClass.simpleName}: ${t.message ?: "no detail"}")
        } finally {
            runCatching { process?.destroy() }
        }
    }

    // ── Collection ────────────────────────────────────────────────────────────

    /**
     * Builds the full diagnostics snapshot. Runs on a background thread; the TV status
     * query is skipped when [includeTvStatus] is false (clipboard copy) so copying stays
     * instant and does not touch the TV. [includeNetwork] and [includeSystemLogs] are set
     * for ZIP exports: `logs/network.txt` (app-side Wi-Fi/ping via [NetworkDiagnostics])
     * is always part of the ZIP, and when the default-off "System logs (Shizuku)" toggle is
      * on, [ShizukuLogs] adds `logs/system-logcat.txt` and `logs/system-diagnostics.txt`.
     * Own-process capture is unchanged; Shizuku failures degrade to warnings/notes.
     * [includeTvLogs] is set for ZIP exports only: when the default-on "TV logs (root / Dev
     * mode)" toggle is on, [TvDiagnostics] adds `logs/tv-diagnostics.txt` + TV log files and
     * matching TV lines are merged into the audio/video/cast views. TV capture is skipped for
     * the clipboard copy so Copy logs stays fast and bounded.
     */
    @Synchronized
    private fun collect(
        app: Context,
        includeTvStatus: Boolean,
        includeSystemLogs: Boolean,
        includeTvLogs: Boolean,
        includeNetwork: Boolean,
        progress: ((String) -> Unit)?,
    ): Snapshot {
        ensureCapture(app)
        val generatedAt = System.currentTimeMillis()
        val warnings = ArrayList<String>()

        progress?.invoke("device info")
        val device = section(warnings, "device.txt") { buildDeviceInfo(app) }

        progress?.invoke("settings")
        val settings = section(warnings, "settings.txt") { buildSettings(app) }

        progress?.invoke("logs")
        val capture = captureSnapshot(app)
        val dump = logcatDump(app)
        dump.note?.let { warnings.add(it) }

        val durable = DiagText.mergeUnique(listOf(capture.previous, capture.current, capture.ring))
        val freshExtras = DiagText.onlyIn(dump.lines, durable)
        val rawAll = ArrayList<String>(durable.size + freshExtras.size)
        rawAll.addAll(durable)
        rawAll.addAll(freshExtras)
        val allLines = DiagText.capTail(rawAll, MAX_ALL_LOG_LINES, MAX_ALL_LOG_CHARS)
        val dropped = rawAll.size - allLines.size
        // Every exported log line passes through redaction as a safety net: settings, TV status
        // and app diagnostic events are redacted at the source, but logcat may echo a key/token
        // from a library or a request header.
        val safeAllLines = allLines.map { DiagText.redact(it) }

        val captureInfo = buildString {
            append("Continuous capture: ${if (capture.running) "running" else "not running"}")
            if (capture.startedAt > 0) append(" since ${stamp(capture.startedAt)}")
            append(" · ring ${capture.ring.size} line(s) (captured this process: ${capture.capturedTotal})")
            append(" · current capture file ${DiagText.bytesText(capture.currentBytes)}")
            if (capture.previous.isNotEmpty()) append(" · previous run ${capture.previous.size} line(s)")
            if (!capture.error.isNullOrBlank()) append(" · error: ${capture.error}")
            if (!capture.note.isNullOrBlank()) append(" · note: ${capture.note}")
        }.let { DiagText.redact(it) }

        val diagLines = runCatching { DiagLog.snapshotLines() }.getOrElse {
            warnings.add("diag.txt: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}")
            emptyList()
        }.map { DiagText.redact(it) }
        val diagText = buildString {
            appendLine("LGPower app diagnostic events (diag.log)")
            appendLine("Generated: ${stamp(generatedAt)}")
            appendLine("Total events: ${diagLines.size}")
            appendLine()
            if (diagLines.isEmpty()) {
                appendLine("No app diagnostic events were recorded yet.")
            } else {
                diagLines.forEach { appendLine(it) }
            }
        }

        // Optional system-wide logs via Shizuku. The own-process capture above is untouched;
        // when the toggle is off this returns a disabled result and no extra ZIP entries or
        // warnings are produced. Any Shizuku failure is folded into warnings/notes.
        val systemCapture: ShizukuLogs.CaptureResult? = if (includeSystemLogs) {
            if (ShizukuLogs.isEnabled(app)) progress?.invoke("collecting system logs via Shizuku")
            runCatching { ShizukuLogs.capture(app, progress) }.getOrElse { error ->
                ShizukuLogs.failureCapture(app, error)
            }
        } else {
            null
        }
        systemCapture?.warnings?.let { warnings.addAll(it) }

        // Optional TV-side logs via root SSH / Developer Mode SSH. Skipped for the clipboard
        // copy; for ZIP exports a disabled toggle returns a disabled result with no entries or
        // warnings. TV failures are folded into warnings/notes and never abort the export.
        val tvCapture: TvDiagnostics.CaptureResult? = if (includeTvLogs) {
            if (TvDiagnostics.isEnabled(app)) progress?.invoke("collecting TV logs (root / Dev mode)")
            runCatching { TvDiagnostics.capture(app, progress) }.getOrElse { error ->
                TvDiagnostics.failureCapture(app, error)
            }
        } else {
            null
        }
        tvCapture?.warnings?.let { warnings.addAll(it) }

        val allLogcatText = buildString {
            appendLine("LGPower own-process logcat")
            appendLine("Generated: ${stamp(generatedAt)}")
            appendLine("App: ${appInfo()}")
            appendLine("Process: pid ${AndroidProcess.myPid()} · uid ${AndroidProcess.myUid()}")
            appendLine("Scope: own process only. System-wide logs via Shizuku, when enabled, are in logs/system-logcat.txt.")
            appendLine(captureInfo)
            appendLine(
                "Sources: previous run ${capture.previous.size} + current run ${capture.current.size} " +
                    "+ in-memory ring ${capture.ring.size} + fresh logcat -d ${dump.lines.size} " +
                    "(${freshExtras.size} line(s) not already captured)",
            )
            appendLine(
                "System logs via Shizuku: " + when {
                    systemCapture == null -> "not collected for this clipboard summary"
                    !systemCapture.enabled -> "off (own-process logs only)"
                    systemCapture.active -> "enabled — see logs/system-logcat.txt (all processes); this file remains own-process only"
                    else -> "enabled but not captured at export time; own-process logs only"
                },
            )
            appendLine(
                "TV logs (root / Dev mode): " + when {
                    tvCapture == null -> "not collected for this clipboard summary"
                    !tvCapture.enabled -> "off"
                    tvCapture.active -> "enabled — see logs/tv-legacy-log.txt, logs/tv-messages.txt and logs/tv-diagnostics.txt (TV logs cleared after fetch: ${tvCapture.logsCleared}); this file remains own-process only"
                    else -> "enabled but TV logs were not captured at export time (see logs/tv-diagnostics.txt)"
                },
            )
            if (dropped > 0) {
                appendLine("NOTE: $dropped older line(s) were truncated to keep this file bounded; the tail is the freshest.")
            }
            appendLine()
            safeAllLines.forEach { appendLine(it) }
        }

        progress?.invoke("filtering audio/video/cast logs")
        val systemLogcatLines = systemCapture?.logcatLines.orEmpty()
        val systemLogcatEnabled = systemCapture?.enabled == true
        val tvLines = tvCapture?.mergeLines.orEmpty()
        val tvEnabled = tvCapture?.enabled == true
        val audio = buildFiltered(
            "logs/audio.txt", "Audio", DiagText.Category.AUDIO, safeAllLines,
            systemLogcatLines, systemLogcatEnabled, tvLines, tvEnabled, diagLines, generatedAt,
        )
        val video = buildFiltered(
            "logs/video.txt", "Video", DiagText.Category.VIDEO, safeAllLines,
            systemLogcatLines, systemLogcatEnabled, tvLines, tvEnabled, diagLines, generatedAt,
        )
        val cast = buildFiltered(
            "logs/cast.txt", "Cast", DiagText.Category.CAST, safeAllLines,
            systemLogcatLines, systemLogcatEnabled, tvLines, tvEnabled, diagLines, generatedAt,
        )

        // App-side network diagnostics (Wi-Fi link + ping to the saved TV). Always part of
        // ZIP exports, even when Shizuku is off; skipped for the clipboard copy so Copy
        // logs stays fast and does not wait on an 8 s ping.
        val network: String? = if (includeNetwork) {
            progress?.invoke("network diagnostics")
            val tvIp = savedTvIp(app)
            section(warnings, "logs/network.txt") { NetworkDiagnostics.collect(app, tvIp) }
        } else {
            null
        }

        val tvStatus = if (includeTvStatus) {
            progress?.invoke("reading TV status")
            val status = section(warnings, "logs/tv-status.txt") { collectTvStatus(app) }
            lastTvStatus = status
            lastTvStatusAt = System.currentTimeMillis()
            status
        } else {
            val cached = lastTvStatus
            if (cached != null && generatedAt - lastTvStatusAt in 0..TV_STATUS_CACHE_MS) {
                cached
            } else {
                "TV status was not queried for this clipboard copy. Share the ZIP to include logs/tv-status.txt.\n"
            }
        }

        val readme = buildReadme(
            generatedAt = generatedAt,
            app = app,
            deviceLine = firstDeviceLine(device),
            captureInfo = captureInfo,
            allLogcatLines = allLines.size,
            audioLines = countLines(audio),
            videoLines = countLines(video),
            castLines = countLines(cast),
            diagLines = diagLines.size,
            tvStatus = tvStatus,
            network = network,
            system = systemCapture,
            tv = tvCapture,
            sizes = buildMap {
                put("device.txt", device.toByteArray(Charsets.UTF_8).size.toLong())
                put("settings.txt", settings.toByteArray(Charsets.UTF_8).size.toLong())
                put("logs/all-logcat.txt", allLogcatText.toByteArray(Charsets.UTF_8).size.toLong())
                systemCapture?.logcatText?.let { put("logs/system-logcat.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                systemCapture?.diagnosticsText?.let { put("logs/system-diagnostics.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                tvCapture?.diagnosticsText?.let { put("logs/tv-diagnostics.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                tvCapture?.legacyLogText?.let { put("logs/tv-legacy-log.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                tvCapture?.messagesText?.let { put("logs/tv-messages.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                put("logs/audio.txt", audio.toByteArray(Charsets.UTF_8).size.toLong())
                put("logs/video.txt", video.toByteArray(Charsets.UTF_8).size.toLong())
                put("logs/cast.txt", cast.toByteArray(Charsets.UTF_8).size.toLong())
                network?.let { put("logs/network.txt", it.toByteArray(Charsets.UTF_8).size.toLong()) }
                put("logs/tv-status.txt", tvStatus.toByteArray(Charsets.UTF_8).size.toLong())
                put("logs/diag.txt", diagText.toByteArray(Charsets.UTF_8).size.toLong())
            },
            warnings = warnings.map { DiagText.redact(it) },
            captureRunning = capture.running,
            captureError = capture.error,
            tvQueried = includeTvStatus || (lastTvStatus != null && generatedAt - lastTvStatusAt in 0..TV_STATUS_CACHE_MS),
        )

        return Snapshot(
            generatedAt = generatedAt,
            readme = readme,
            device = device,
            settings = settings,
            allLogcat = allLogcatText,
            audio = audio,
            video = video,
            cast = cast,
            tvStatus = tvStatus,
            diag = diagText,
            network = network,
            system = systemCapture,
            tv = tvCapture,
            warnings = warnings.map { DiagText.redact(it) },
            allLogcatLines = allLines.size,
            captureInfo = captureInfo,
        )
    }

    private fun buildFiltered(
        title: String,
        label: String,
        category: DiagText.Category,
        ownLines: List<String>,
        systemLines: List<String>,
        systemEnabled: Boolean,
        tvLines: List<String>,
        tvEnabled: Boolean,
        diagLines: List<String>,
        generatedAt: Long,
    ): String {
        // Merge matching system-logcat lines after the own-process lines, dropping exact
        // lines that are already in all-logcat.txt so shared own-PID output is not repeated.
        val mergedSystem = if (systemLines.isEmpty()) emptyList() else DiagText.onlyIn(systemLines, ownLines)
        val combined = if (mergedSystem.isEmpty()) ownLines else ownLines + mergedSystem
        val matching = DiagText.filterLogcat(combined, category)
        val capped = DiagText.capTail(matching, MAX_FILTERED_LINES, MAX_FILTERED_CHARS)
        // TV lines are merged AFTER own-process + Shizuku matches, deduped against every
        // logcat match (not just the capped tail) and capped to the last
        // TvLogText.MAX_TV_MERGE_LINES. Own-process/Shizuku filtering above is unchanged.
        val tvMerge = TvLogText.mergeTvMatches(matching, tvLines, category)
        val tvPresent = tvLines.isNotEmpty()
        val tvMerged = tvMerge.lines.isNotEmpty()
        val scope = when {
            tvPresent && mergedSystem.isNotEmpty() ->
                "filtered view of own-process + system logcat via Shizuku + TV logs (legacy-log/messages)"
            tvPresent -> "filtered view of own-process logcat + TV logs (legacy-log/messages)"
            mergedSystem.isNotEmpty() -> "filtered view of own-process + system logcat via Shizuku"
            systemEnabled -> "filtered view of own-process logcat (system logcat via Shizuku unavailable or empty)"
            else -> "filtered view of own-process logcat"
        }
        return buildString {
            appendLine("$label — $scope")
            appendLine("Generated: ${stamp(generatedAt)}")
            appendLine("App: ${appInfo()} · pid ${AndroidProcess.myPid()}")
            val source = buildString {
                append("Source: logs/all-logcat.txt (${ownLines.size} line(s))")
                if (systemEnabled || systemLines.isNotEmpty()) {
                    append(
                        " + logs/system-logcat.txt (${systemLines.size} line(s), " +
                            "${mergedSystem.size} not already in own logcat)",
                    )
                }
                if (tvPresent) {
                    append(
                        " + TV logs (${tvLines.size} line(s), ${tvMerge.tvMatching} matching, " +
                            "${tvMerge.tvNew} not already in logcat)",
                    )
                    if (tvMerge.droppedByCap > 0) append("; last ${tvMerge.lines.size} TV matches kept")
                } else if (tvEnabled) {
                    append(" + TV logs (enabled but no TV log lines were captured; see logs/tv-diagnostics.txt)")
                }
                append(" → ${matching.size} logcat matching line(s)")
                if (matching.size > capped.size) append("; showing the last ${capped.size}")
                if (tvMerged) append(" + ${tvMerge.lines.size} TV matching line(s)")
            }
            appendLine(source)
            appendLine("Matching tags and keywords are documented in README.txt; app diagnostic events are appended below.")
            appendLine()
            appendLine("===== logcat matches (${capped.size} of ${matching.size}) =====")
            capped.forEach { appendLine(it) }
            if (tvMerged) {
                appendLine()
                appendLine(
                    "===== TV log matches (${tvMerge.lines.size} of ${tvMerge.tvMatching} matching; " +
                        "${tvMerge.tvNew} new, deduped; from logs/tv-legacy-log.txt + logs/tv-messages.txt) =====",
                )
                tvMerge.lines.forEach { appendLine(it) }
            }
            appendLine()
            appendLine("===== app diagnostic events (${diagLines.size}; also in logs/diag.txt) =====")
            diagLines.forEach { appendLine(it) }
        }
    }

    private inline fun section(
        warnings: MutableList<String>,
        name: String,
        block: () -> String,
    ): String = try {
        block()
    } catch (t: Throwable) {
        val detail = "${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
        warnings.add("$name could not be collected ($detail)")
        "$name could not be collected: $detail\n"
    }

    // ── README ────────────────────────────────────────────────────────────────

    private fun buildReadme(
        generatedAt: Long,
        app: Context,
        deviceLine: String,
        captureInfo: String,
        allLogcatLines: Int,
        audioLines: Int,
        videoLines: Int,
        castLines: Int,
        diagLines: Int,
        tvStatus: String,
        network: String?,
        system: ShizukuLogs.CaptureResult?,
        tv: TvDiagnostics.CaptureResult?,
        sizes: Map<String, Long>,
        warnings: List<String>,
        captureRunning: Boolean,
        captureError: String?,
        tvQueried: Boolean,
    ): String = buildString {
        appendLine("LGPower logs & diagnostics")
        appendLine("==========================")
        appendLine("Generated: ${stamp(generatedAt)}")
        appendLine("App: ${appInfo()} · package ${app.packageName}")
        appendLine("Device: $deviceLine")
        appendLine()
        appendLine("How this archive was made")
        appendLine("-------------------------")
        appendLine("Created on the phone from Cast screen → Logs & diagnostics → Share ZIP.")
        appendLine("Own-process logs are captured inside this app's own UID without root, ADB, PC or")
        appendLine("storage permission; the ZIP is written to app-private storage (filesDir/diag/) and")
        appendLine("handed to the Android share sheet through a FileProvider.")
        when {
            system == null -> Unit
            !system.enabled -> {
                appendLine("System logs via Shizuku: off — only own-process logs are included. No root or ADB is needed.")
            }
            system.active -> {
                appendLine("System logs via Shizuku: on — the app also asked the Shizuku app (running as the ADB")
                appendLine("shell user, or root if Shizuku was started as root) to run read-only logcat/dumpsys/")
                appendLine("getprop/ip commands and return their output to this app. No root is needed when Shizuku")
                appendLine("runs as the ADB shell user; Shizuku itself must be started once via wireless debugging/ADB.")
            }
            else -> {
                appendLine("System logs via Shizuku: enabled, but not captured at export time — this archive falls")
                appendLine("back to own-process logs. Reason: ${DiagText.redact(system.note)}")
            }
        }
        when {
            tv == null -> Unit
            !tv.enabled -> {
                appendLine("TV logs (root / Dev mode): off — TV /var/log files are not included. Enable the toggle")
                appendLine("in Logs & diagnostics to add them; the app-side logs above need no root or ADB.")
            }
            tv.active -> {
                val cleanupStatus = TvLogText.clearLogsStatusLine(tv.logsCleared, tv.clearLogsNote)
                    .removePrefix("TV log cleanup: ")
                appendLine("TV logs (root / Dev mode): on — the app detected TV access and read the TV's own logs")
                appendLine("over SSH with bounded, read-only commands. Access: ${DiagText.redact(tv.access ?: "SSH")} via")
                appendLine("${DiagText.redact(tv.session ?: "the saved TV")}.")
                appendLine("Detection: ${DiagText.redact(tv.detection?.status ?: "see logs/tv-diagnostics.txt")}")
                tv.detection?.keySource?.let { source ->
                    appendLine("Root key used: ${source.displayName} (public comment ${source.publicKeyComment}).")
                }
                appendLine("Root SSH uses the app's per-install key only (generated on this phone; add its public")
                appendLine("line to /home/root/.ssh/authorized_keys). If root SSH is unavailable and a Developer")
                appendLine("Mode password is saved, the app falls back to user \"prisoner\" on Developer Mode SSH")
                appendLine("(port 9922), which is read-only. Casting and the remote need no TV setup or SSH; see")
                appendLine("docs/TV_LOGS.md for what works without TV access.")
                appendLine("Post-fetch TV log cleanup: $cleanupStatus.")
                appendLine("When \"Clear TV logs after fetching\" is on (default) and root SSH is used, the app")
                appendLine("truncates /var/log/legacy-log + /var/log/messages and removes their rotated files")
                appendLine("after a successful non-empty fetch, in the same SSH session. Nothing else is written")
                appendLine("on the TV; cleanup is skipped for Developer Mode (non-root), failed/empty captures,")
                appendLine("a disabled switch or a full capture budget.")
            }
            else -> {
                appendLine("TV logs (root / Dev mode): enabled, but TV logs could not be captured at export time —")
                appendLine("this archive contains app-side logs plus logs/tv-diagnostics.txt. Reason: ${DiagText.redact(tv.note)}")
                tv.detection?.let { appendLine("Detection: ${DiagText.redact(it.status)}") }
            }
        }
        appendLine()
        appendLine("Contents")
        appendLine("--------")
        appendLine("README.txt          this file")
        appendLine("device.txt          app version, Android/API, phone model, display modes/refresh/HDR,")
        appendLine("                    audio codec support (MediaCodec AAC profiles + ELD), video/audio encoders")
        appendLine("settings.txt        TV name/IP, cast method/quality/audio/volume choices and redacted")
        appendLine("                    preference dumps (client/pairing/service keys and passwords removed)")
        appendLine("logs/all-logcat.txt own-process logcat only: previous app run + continuous capture from app")
        appendLine("                    start + in-memory ring + fresh `logcat -d` snapshot")
        if (system?.enabled == true) {
            appendLine("logs/system-logcat.txt  system-wide logcat from all PIDs via Shizuku shell (codec/audio")
            appendLine("                    daemons, Wi-Fi, other apps); opt-in toggle; capped at 24,000 lines / 6 MB")
            appendLine("logs/system-diagnostics.txt  bounded read-only ADB shell diagnostics: dumpsys media.codec,")
            appendLine("                    media.audio_flinger, media.audio_policy, audio, ip -s link, filtered getprop")
        }
        if (tv?.enabled == true) {
            appendLine("logs/tv-diagnostics.txt  TV access detection + system/access checks and command results:")
            appendLine("                    root SSH (22) / Developer Mode SSH (9922), Homebrew, Developer Mode flag,")
            appendLine("                    uname/uptime, /var/log sizes, listening SSH ports and dmesg (bounded)")
            if (tv.legacyLogText != null) {
                appendLine("logs/tv-legacy-log.txt  TV /var/log/legacy-log current + rotated .0.gz/.1.gz history (read-only")
                appendLine("                    SSH tails; cleared on the TV after a successful fetch when enabled)")
            }
            if (tv.messagesText != null) {
                appendLine("logs/tv-messages.txt  TV /var/log/messages current + rotated .0.gz history (read-only SSH tails;")
                appendLine("                    cleared on the TV after a successful fetch when enabled)")
            }
        }
        val systemSuffix = if (system?.active == true) " + system logcat via Shizuku" else ""
        val tvSuffix = if (tv?.active == true) " + TV log matches" else ""
        appendLine("logs/audio.txt      audio-focused view of all-logcat$systemSuffix$tvSuffix + app diagnostic events")
        appendLine("logs/video.txt      video/encoder-focused view of all-logcat$systemSuffix$tvSuffix + app diagnostic events")
        appendLine("logs/cast.txt       cast/session-focused view of all-logcat$systemSuffix$tvSuffix + app diagnostic events")
        if (network != null) {
            appendLine("logs/network.txt    phone Wi-Fi link summary + ping to the saved TV IP (app-side, best-effort,")
            appendLine("                    no Shizuku or root needed; included even when the Shizuku toggle is off)")
        }
        appendLine("logs/tv-status.txt  read-only SSAP queries to the saved TV (volume, foreground app,")
        appendLine("                    airplay.service/getStatus), or why they were skipped/failed")
        appendLine("logs/diag.txt       app-written diagnostic event timeline (cast start/stop, choices, exports)")
        appendLine()
        appendLine("Line counts")
        appendLine("-----------")
        appendLine("all-logcat: $allLogcatLines line(s) · audio: $audioLines · video: $videoLines · cast: $castLines · diag events: $diagLines")
        if (network != null) appendLine("network: ${countLines(network)} line(s)")
        if (system?.enabled == true) {
            appendLine("system-logcat: ${system.logcatLineCount} line(s) · system-diagnostics: ${system.diagnosticsLineCount} line(s)")
        }
        if (tv?.enabled == true) {
            appendLine(
                "tv-legacy-log: ${tv.legacyLineCount} line(s) · tv-messages: ${tv.messagesLineCount} line(s) · " +
                    "tv-diagnostics: ${tv.diagnosticsText?.let { countLines(it) } ?: 0} line(s)",
            )
            appendLine(
                "TV logs: " + if (tv.active) {
                    "captured (${DiagText.redact(tv.access ?: "SSH")}; ${DiagText.redact(tv.note)})"
                } else {
                    "not captured (${DiagText.redact(tv.note)})"
                },
            )
        }
        appendLine("TV status: " + when {
            !tvQueried -> "not queried for this export"
            tvStatus.startsWith("TV status\n", ignoreCase = true) && tvStatus.contains("Skipped:", ignoreCase = true) -> "skipped (see logs/tv-status.txt)"
            tvStatus.contains("timed out", ignoreCase = true) -> "query timed out (see logs/tv-status.txt)"
            else -> "see logs/tv-status.txt"
        })
        appendLine()
        appendLine("How logs were captured")
        appendLine("----------------------")
        appendLine(captureInfo)
        appendLine("The app starts a lightweight `logcat -v threadtime --pid=<own pid>` reader in")
        appendLine("Application.onCreate and keeps a bounded ring plus a rotating capture file (max 3 MB")
        appendLine("each, current + previous run). Export also takes a fresh `logcat -d` snapshot, so")
        appendLine("the session is still covered if continuous capture failed or a cast was stopped before")
        appendLine("opening this screen. Android 10+ only lets an app read its own process's logs: lines")
        appendLine("logged by this process — including MediaCodec/native lines emitted under our PID — are")
        appendLine("included when readable; logs written by other processes/codec daemons are not.")
        if (captureError != null) appendLine("Capture warning: $captureError")
        if (!captureRunning && captureError == null) appendLine("Capture was not running at export time (a fresh logcat -d snapshot is still included).")
        if (system?.enabled == true) {
            appendLine()
            appendLine("System logs via Shizuku")
            appendLine("-----------------------")
            if (system.active) {
                appendLine("Toggle \"System logs (Shizuku)\" was on, Shizuku was running and permission was granted.")
                appendLine("Shizuku: ${DiagText.redact(system.shizukuInfo ?: "see logs/system-logcat.txt")}")
                appendLine("For this export the app bound a short-lived Shizuku UserService running as the ADB")
                appendLine("shell user (or root), executed each command sequentially and returned its output to")
                appendLine("the app. Commands: `logcat -d -v threadtime -b main,system,crash -t 30000` (with")
                appendLine("fallbacks), `dumpsys media.codec`, `dumpsys media.audio_flinger`,")
                appendLine("`dumpsys media.audio_policy`, `dumpsys audio`, `ip -s link` and a filtered `getprop`.")
                appendLine("Each command had a hard timeout (logcat 10 s, diagnostics 8-9 s) and a byte cap; a")
                appendLine("timed-out process is killed, and the whole capture is bounded to ~${ShizukuLogsText.TOTAL_BUDGET_MS / 1000}s.")
                appendLine("Wi-Fi link quality and ping to the saved TV are collected app-side in logs/network.txt")
                appendLine("and do not use Shizuku. logs/all-logcat.txt stays own-process only; the audio/video/cast")
                appendLine("views also merge matching system-logcat lines (lines already in all-logcat are not repeated).")
            } else {
                appendLine("Toggle \"System logs (Shizuku)\" was on, but system logs could not be captured:")
                appendLine(DiagText.redact(system.note))
                appendLine("Own-process logs are still included; see the warnings below for details.")
            }
            appendLine("Privacy: system logcat is system-wide and may contain logs from other apps, codec/audio")
            appendLine("daemons, Wi-Fi details and device state. It is captured only while this opt-in toggle is")
            appendLine("on. Every line still passes through the same redaction as own-process logs; review the")
            appendLine("archive before sharing it.")
        }
        if (tv?.enabled == true) {
            appendLine()
            appendLine("TV logs (root / Developer Mode)")
            appendLine("-------------------------------")
            if (tv.active) {
                appendLine("Toggle \"TV logs (root / Dev mode)\" was on; TV access was detected and the app connected")
                appendLine("over SSH as ${DiagText.redact(tv.session ?: "the saved TV")} (bounded, read-only commands).")
                appendLine("Detection: ${DiagText.redact(tv.detection?.status ?: "see logs/tv-diagnostics.txt")}")
                appendLine("Commands (each with a hard timeout of up to 8 s and a byte cap; total capture budget ~${TvLogText.TOTAL_BUDGET_MS / 1000}s):")
                appendLine("  `id`; uname/uptime; Homebrew + Developer Mode + appcasting checks; `ls -la /var/log/`;")
                appendLine("  `netstat -ltn`; `tail -c ${TvLogText.LEGACY_CURRENT_TAIL_BYTES} /var/log/legacy-log`;")
                appendLine("  `zcat /var/log/legacy-log.0.gz | tail -c ${TvLogText.LEGACY_ROTATED0_TAIL_BYTES}`;")
                appendLine("  `zcat /var/log/legacy-log.1.gz | tail -c ${TvLogText.LEGACY_ROTATED1_TAIL_BYTES}`;")
                appendLine("  `tail -c ${TvLogText.MESSAGES_CURRENT_TAIL_BYTES} /var/log/messages`;")
                appendLine("  `zcat /var/log/messages.0.gz | tail -c ${TvLogText.MESSAGES_ROTATED0_TAIL_BYTES}`;")
                appendLine("  `dmesg | tail -n ${TvLogText.MAX_DMESG_LINES}`.")
                appendLine("Optional post-fetch cleanup (root only, when \"Clear TV logs after fetching\" is on):")
                appendLine("  `${TvLogText.CLEAR_TV_LOGS_COMMAND}`")
                val cleanupStatus = TvLogText.clearLogsStatusLine(tv.logsCleared, tv.clearLogsNote)
                    .removePrefix("TV log cleanup: ")
                appendLine("Post-fetch TV log cleanup: $cleanupStatus.")
                appendLine("The TV rotates legacy-log every few minutes, so current + rotated .0.gz/.1.gz are combined")
                appendLine("oldest-first in logs/tv-legacy-log.txt; .1.gz is dropped first when the combined cap is hit.")
                appendLine("`tail -c` starts mid-line when a file exceeds the cap; that partial first record is dropped.")
                appendLine("NUL bytes, control characters and ANSI escapes are stripped; every line is redacted.")
                appendLine("logs/all-logcat.txt stays own-process only; the audio/video/cast views merge matching TV")
                appendLine("lines after the own-process/Shizuku matches (deduped, capped at the last ${TvLogText.MAX_TV_MERGE_LINES} TV lines).")
                appendLine("The TV is only read, except for the optional cleanup above: nothing else is written,")
                appendLine("installed or restarted on it. Cleanup only truncates /var/log/legacy-log and")
                appendLine("/var/log/messages, removes their rotated files and syncs; it runs in the same root SSH")
                appendLine("session only after a successful non-empty fetch, bounded to ${TvLogText.CLEAR_TV_LOGS_TIMEOUT_MS / 1000}s inside the")
                appendLine("capture budget. It is skipped for Developer Mode (non-root), failed/empty captures, a")
                appendLine("disabled switch or a full budget; the reason is recorded in logs/tv-diagnostics.txt.")
                if (tv.warnings.isNotEmpty()) {
                    appendLine("TV capture warnings: ${tv.warnings.size} (see the warnings below).")
                }
            } else {
                appendLine("Toggle \"TV logs (root / Dev mode)\" was on, but TV logs could not be captured:")
                appendLine(DiagText.redact(tv.note))
                tv.detection?.let { appendLine("Detection: ${DiagText.redact(it.status)}") }
                appendLine("App-side logs are still included; see logs/tv-diagnostics.txt and the warnings below.")
            }
            appendLine("Privacy: TV logs are the TV's own system logs and may contain IPs, MAC addresses, SSIDs,")
            appendLine("remote hostnames, app/device identifiers and other devices' connection attempts. They are")
            appendLine("redacted like the rest of the archive, but review the files before sharing. The per-install")
            appendLine("private key is stored in app-private storage (`tv_access_id_rsa`) and is never logged or")
            appendLine("exported; it is the only root SSH key the app uses. Revoke TV access by removing its")
            appendLine("public line (`lgpower-app@android`) from /home/root/.ssh/authorized_keys (or turn this")
            appendLine("toggle off). Post-fetch cleanup touches only the TV's legacy-log/messages files described")
            appendLine("above; nothing else on the TV is written.")
            appendLine("The optional Developer Mode password is stored unencrypted in the app's private")
            appendLine("diagnostics SharedPreferences (key `tv_ssh_password`) and is never written to logs,")
            appendLine("settings.txt or the ZIP; clear it in the TV logs dialog (or clear app data) to remove it.")
            appendLine("The SSH host key is not pinned: the app accepts the TV's key on the saved IP only, verifies")
            appendLine("the session with the dedicated key/password and never sends private key material to the TV.")
        }
        appendLine()
        appendLine("Filtered views")
        appendLine("--------------")
        appendLine("audio.txt: tags AudioEncoder, AirPlayEldAudioSource, FdkEldAudioEncoder, FdkEldNative,")
        appendLine("  AudioCodecSupport, AudioStream, ModernAudioStream, AirPlayEldAudioSource,")
        appendLine("  ReceiverVolume, EventChannel, CastVolume, CastAudioMonitor, CastService,")
        appendLine("  MirrorSession, ChromecastService, LgCast; plus audio/AAC/ELD/PCM/volume/mute")
        appendLine("  keywords and every app diagnostic event.")
        appendLine("video.txt: tags ScreenEncoder, VideoEncoderFrameSource, MirrorPump, ScreenCapture,")
        appendLine("  LetterboxCompositor, MirrorStream, MirrorSession, CastService, ChromecastService,")
        appendLine("  LgCast, LGPowerCast, CastQuality; plus video/H.264/HEVC/VP8/VP9/encoder/fps/bitrate/")
        appendLine("  codec/MediaProjection/IDR/SPS/PPS keywords and every app diagnostic event.")
        appendLine("cast.txt: cast/session tags (CastService, ChromecastService, LgCast, LGCAST,")
        appendLine("  ConnectSDK, MirrorSession, MirrorPump, WebOsClient, EventChannel,")
        appendLine("  PairSetup/PairVerify, RtspClient, ReceiverVolume, AndroidRuntime, …), cast/airplay/")
        appendLine("  session/SSAP/mirror keywords and every app diagnostic event.")
        if (system?.active == true) {
            appendLine("When system logs via Shizuku are enabled, matching lines from logs/system-logcat.txt are")
            appendLine("merged after the own-process lines (lines already in all-logcat.txt are not repeated).")
        }
        if (tv?.active == true) {
            appendLine("When TV logs are captured, matching TV lines from logs/tv-legacy-log.txt + logs/tv-messages.txt")
            appendLine("are merged after the own-process/Shizuku lines (exact duplicates already in logcat are not")
            appendLine("repeated; at most the last ${TvLogText.MAX_TV_MERGE_LINES} TV lines per view, in a separate")
            appendLine("`===== TV log matches =====` block). TV matching keywords:")
            appendLine("  audio: lgadec, audiod, audio, pulse, jitter, AAC/ELD/PCM, gst_lx_audio/lgaudiorender, underrun;")
            appendLine("  video: gst_lx_videodec, lxvideodec, vdec, errMbs, video underrun, h264/hevc/avc/vp9,")
            appendLine("    init_codec, display_picture, vsc_bwm, decoder/codec, fps/bitrate/keyframe/IDR/SPS/PPS/resolution;")
            appendLine("  cast: appcasting, libpf-appcastingplugin, mirroring, airplay, screencast, RTP/SRTP/SSAP,")
            appendLine("    webosbrew/homebrew/hbchannel, chromecast/raop/rtsp/pairing/receiver + app diagnostic events.")
        }
        appendLine("Section headers (lines starting with `=====` or `#`) and non-matching lines are skipped.")
        appendLine()
        appendLine("TV status")
        appendLine("---------")
        appendLine("Read-only SSAP queries (audio/getVolume, applicationManager/getForegroundAppInfo,")
        appendLine("airplay.service/getStatus) are sent to the saved TV only when it is reachable and")
        appendLine("already paired; an unpaired TV is never contacted (to avoid a pairing prompt on the TV).")
        appendLine("The queries open a short-lived local SSAP session, do not change TV state, have short")
        appendLine("timeouts and never abort the export. If the TV is off or unreachable the file says so.")
        appendLine()
        appendLine("Redaction")
        appendLine("---------")
        appendLine("Client keys, LG Cast/ConnectSDK keys, AirPlay pairing seeds/credentials, passwords,")
        appendLine("tokens, service keys and Authorization headers are replaced with <redacted> in")
        appendLine("settings.txt and in any log/TV-status line. The LG Cast/ConnectSDK package preferences")
        appendLine("are only counted, never dumped; cast_pairings values are never dumped. TV name, IP and")
        appendLine("MAC are intentionally kept because they identify which TV was cast to.")
        if (system?.enabled == true) {
            appendLine("System-logcat and system-diagnostics output (and the system command/header lines) also")
            appendLine("pass through the same redaction. System logs are opt-in and may still contain other")
            appendLine("apps' messages, SSIDs/BSSIDs, IPs and device state; review the archive before sharing.")
        }
        if (tv?.enabled == true) {
            appendLine("TV log output (tv-legacy-log.txt, tv-messages.txt, tv-diagnostics.txt and merged lines) passes")
            appendLine("through the same redaction, but TV logs may still contain IPs/MACs/SSIDs/device info — review")
            appendLine("before sharing. The per-install private key stays in app-private storage (`tv_access_id_rsa`)")
            appendLine("and is never exported; revoke TV access by removing the `lgpower-app@android` line from the")
            appendLine("TV's authorized_keys. The Developer Mode password stays in app-private SharedPreferences and")
            appendLine("is never exported.")
        }
        appendLine()
        appendLine("File sizes")
        appendLine("----------")
        sizes.forEach { (name, size) -> appendLine("$name: ${DiagText.bytesText(size)}") }
        appendLine("README.txt: ${DiagText.bytesText(length.toLong())} (this file, approximate)")
        appendLine()
        if (warnings.isEmpty()) {
            appendLine("Warnings: none")
        } else {
            appendLine("Warnings (${warnings.size}):")
            warnings.forEach { appendLine("- $it") }
        }
    }

    // ── Device info ───────────────────────────────────────────────────────────

    private fun buildDeviceInfo(context: Context): String {
        val sb = StringBuilder()
        val now = System.currentTimeMillis()
        sb.appendLine("LGPower device & encoder capabilities")
        sb.appendLine("Generated: ${stamp(now)}")
        sb.appendLine()
        sb.appendLine("## App")
        sb.appendLine("Package: ${context.packageName}")
        sb.appendLine("App: ${appInfo()}")
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        sb.appendLine("Build type: ${if (debuggable) "debug" else "release"} (BuildConfig.DEBUG=${BuildConfig.DEBUG})")
        sb.appendLine("Process: pid ${AndroidProcess.myPid()} · uid ${AndroidProcess.myUid()}")
        runCatching {
            val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
            sb.appendLine("Installed: ${stamp(pkg.lastUpdateTime)} · targetSdk ${context.applicationInfo.targetSdkVersion} · minSdk ${context.applicationInfo.minSdkVersion}")
        }
        sb.appendLine()

        sb.appendLine("## Android & hardware")
        val patch = Build.VERSION.SECURITY_PATCH
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})${if (!patch.isNullOrBlank()) " · security patch $patch" else ""}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} · device=${Build.DEVICE} · product=${Build.PRODUCT} · board=${Build.BOARD} · hardware=${Build.HARDWARE}")
        sb.appendLine("Build: ${Build.DISPLAY} · fingerprint ${Build.FINGERPRINT}")
        sb.appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            sb.appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        }
        runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            sb.appendLine("RAM: ${DiagText.bytesText(info.totalMem)} total · ${DiagText.bytesText(info.availMem)} available")
        }
        sb.appendLine()

        sb.appendLine("## Display")
        runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display == null) {
                sb.appendLine("DisplayManager returned no default display.")
            } else {
                val metrics = context.resources.displayMetrics
                sb.appendLine("Display metrics: ${metrics.widthPixels}x${metrics.heightPixels} @ ${metrics.densityDpi} dpi (density ${metrics.density})")
                val mode = display.mode
                sb.appendLine("Current mode: ${mode.physicalWidth}x${mode.physicalHeight} @ ${hz(mode.refreshRate)} Hz")
                val modes = display.supportedModes
                sb.appendLine("Supported modes (${modes.size}): " + modes.joinToString("; ") { "${it.physicalWidth}x${it.physicalHeight}@${hz(it.refreshRate)}Hz" })
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val wm = context.getSystemService(WindowManager::class.java)
                    val bounds = wm?.currentWindowMetrics?.bounds
                    if (bounds != null) sb.appendLine("Current window bounds: ${bounds.width()}x${bounds.height()}")
                }
                sb.appendLine("HDR active: ${display.isHdr} · wide colour gamut: ${display.isWideColorGamut}")
                val hdr = display.hdrCapabilities
                if (hdr == null) {
                    sb.appendLine("HDR capabilities: not reported")
                } else {
                    val types = hdr.supportedHdrTypes.map { hdrTypeName(it) }
                    sb.appendLine("HDR capabilities: types=[${types.joinToString(", ").ifEmpty { "none" }}]")
                    sb.appendLine("HDR luminance (cd/m²): desired max ${hdr.desiredMaxLuminance} · desired max average ${hdr.desiredMaxAverageLuminance} · desired min ${hdr.desiredMinLuminance}")
                }
            }
        }.onFailure {
            sb.appendLine("Display info unavailable: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}")
        }
        sb.appendLine()

        sb.appendLine("## Audio")
        runCatching {
            val am = context.getSystemService(AudioManager::class.java)
            if (am == null) {
                sb.appendLine("AudioManager unavailable.")
            } else {
                sb.appendLine("Output sample rate: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)} Hz · frames per buffer: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)}")
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                sb.appendLine("Media volume: ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/$max · music active: ${am.isMusicActive}")
                val devices = runCatching {
                    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(", ") { device ->
                        device.productName?.toString().orEmpty().ifBlank { "type${device.type}" }
                    }
                }.getOrElse { "unavailable" }
                sb.appendLine("Audio output devices: $devices")
            }
        }.onFailure {
            sb.appendLine("AudioManager info unavailable: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}")
        }
        sb.appendLine()

        sb.appendLine("## MediaCodec encoders")
        val infos = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }
            .getOrElse { emptyList() }
        val encoders = infos.filter { it.isEncoder }
        sb.appendLine("Codec list: ${infos.size} codec(s), ${encoders.size} encoder(s) (MediaCodecList.REGULAR_CODECS)")

        appendAacEncoders(sb, encoders)
        appendOtherAudioEncoders(sb, encoders)
        appendVideoEncoders(sb, encoders)
        return sb.toString()
    }

    private fun appendAacEncoders(sb: StringBuilder, encoders: List<MediaCodecInfo>) {
        sb.appendLine()
        sb.appendLine("### AAC encoders (MediaCodec)")
        val aacEncoders = encoders.filter { info ->
            info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }
        }
        if (aacEncoders.isEmpty()) {
            sb.appendLine("No AAC encoder is reported by MediaCodecList.")
        }
        var anyEld = false
        var anyHardwareEld = false
        for (info in aacEncoders) {
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_AAC) }.getOrNull()
            val profiles = caps?.profileLevels?.map { it.profile }?.distinct()?.sorted().orEmpty()
            val profileNames = profiles.map { aacProfileName(it) }
            val isHardware = info.isHardwareAccelerated
            val hasEld = CodecProfileLevel.AACObjectELD in profiles
            if (hasEld) anyEld = true
            if (hasEld && isHardware) anyHardwareEld = true
            sb.appendLine("- ${info.name} (${if (isHardware) "hardware" else "software"})")
            sb.appendLine("    AAC profiles: ${profileNames.joinToString(", ").ifEmpty { "none reported" }}")
            sb.appendLine("    AAC-ELD profile advertised: ${if (hasEld) "YES" else "no"}")
            runCatching {
                val audioCaps = caps?.audioCapabilities
                if (audioCaps != null) {
                    sb.appendLine(
                        "    bitrate: ${audioCaps.bitrateRange.lower}..${audioCaps.bitrateRange.upper} bps · " +
                            "sample rates: ${audioCaps.supportedSampleRates.joinToString(", ")} · " +
                            "max channels: ${audioCaps.maxInputChannelCount}",
                    )
                }
            }
        }
        sb.appendLine()
        sb.appendLine("AAC-ELD summary: any encoder advertises AAC-ELD=${if (anyEld) "YES" else "no"} · hardware AAC-ELD=${if (anyHardwareEld) "YES" else "no"}")
        val planned = runCatching { AudioCodecSupport.findAirPlayEldEncoders() }.getOrDefault(emptyList())
        sb.appendLine("AirPlay audio codec: AAC-ELD only — ALAC removed and never negotiated.")
        sb.appendLine("AirPlay encoder order: " + planned.joinToString(" -> ") { it.label }.ifEmpty { "none verified (video-only)" })
        sb.appendLine("AirPlay encoder path used by last cast: " + (AudioCodecSupport.lastSelectedEncoderPath ?: "no cast yet this process"))
        sb.appendLine("Hardware MediaCodec AAC-ELD is probed for a 480-sample f8e85000 AudioSpecificConfig")
        sb.appendLine("before use; the bundled software FDK AAC-ELD encoder is the fallback after it, and")
        sb.appendLine("stock 512-sample software MediaCodec encoders are rejected. If no encoder works, the")
        sb.appendLine("cast continues video-only rather than falling back to ALAC.")
    }

    private fun appendOtherAudioEncoders(sb: StringBuilder, encoders: List<MediaCodecInfo>) {
        val aacMime = MediaFormat.MIMETYPE_AUDIO_AAC
        val others = encoders.filter { info ->
            val audio = info.supportedTypes.filter { it.startsWith("audio/") }
            audio.isNotEmpty() && audio.none { it.equals(aacMime, ignoreCase = true) }
        }
        if (others.isEmpty()) return
        sb.appendLine()
        sb.appendLine("### Other audio encoders")
        others.forEach { info ->
            sb.appendLine("- ${info.name} (${if (info.isHardwareAccelerated) "hardware" else "software"}): ${info.supportedTypes.filter { it.startsWith("audio/") }.joinToString(", ")}")
        }
    }

    private fun appendVideoEncoders(sb: StringBuilder, encoders: List<MediaCodecInfo>) {
        val videoEncoders = encoders.filter { info -> info.supportedTypes.any { it.startsWith("video/") } }
        sb.appendLine()
        sb.appendLine("### Video encoders")
        if (videoEncoders.isEmpty()) {
            sb.appendLine("No video encoder is reported by MediaCodecList.")
            return
        }
        val shown = videoEncoders.take(24)
        shown.forEach { info ->
            sb.appendLine("- ${info.name} (${if (info.isHardwareAccelerated) "hardware" else "software"})")
            info.supportedTypes.filter { it.startsWith("video/") }.forEach { mime ->
                runCatching {
                    val caps = info.getCapabilitiesForType(mime)
                    val profiles = caps.profileLevels
                        .map { "${videoProfileName(mime, it.profile)}@L${it.level}" }
                        .distinct()
                    sb.appendLine("    $mime: profiles=[${profiles.joinToString(", ").ifEmpty { "none" }}]")
                    val vc = caps.videoCapabilities
                    if (vc != null) {
                        sb.appendLine(
                            "      size ${rangeInt(vc.supportedWidths)} x ${rangeInt(vc.supportedHeights)} " +
                                "(align ${vc.widthAlignment}x${vc.heightAlignment}) · " +
                                "fps ${rangeInt(vc.supportedFrameRates)} · " +
                                "bitrate ${rangeInt(vc.bitrateRange)} bps",
                        )
                        val hd60 = runCatching { vc.areSizeAndRateSupported(1920, 1080, 60.0) }.getOrDefault(false)
                        val uhd60 = runCatching { vc.areSizeAndRateSupported(3840, 2160, 60.0) }.getOrDefault(false)
                        sb.appendLine("      1920x1080@60=${if (hd60) "YES" else "no"} · 3840x2160@60=${if (uhd60) "YES" else "no"}")
                    }
                }.onFailure {
                    sb.appendLine("    $mime: capabilities unavailable (${it.javaClass.simpleName})")
                }
            }
        }
        if (videoEncoders.size > shown.size) {
            sb.appendLine("… ${videoEncoders.size - shown.size} further video encoder(s) omitted.")
        }
    }

    private fun rangeInt(range: Range<Int>?): String =
        if (range == null) "?" else "${range.lower}..${range.upper}"

    private fun hz(value: Float): String = String.format(Locale.US, "%.2f", value)

    private fun hdrTypeName(type: Int): String = when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        Display.HdrCapabilities.HDR_TYPE_INVALID -> "invalid"
        else -> "type$type"
    }

    private fun aacProfileName(profile: Int): String = when (profile) {
        CodecProfileLevel.AACObjectMain -> "AAC-Main"
        CodecProfileLevel.AACObjectLC -> "AAC-LC"
        CodecProfileLevel.AACObjectSSR -> "AAC-SSR"
        CodecProfileLevel.AACObjectLTP -> "AAC-LTP"
        CodecProfileLevel.AACObjectHE -> "HE-AAC"
        CodecProfileLevel.AACObjectScalable -> "AAC-Scalable"
        CodecProfileLevel.AACObjectERLC -> "ER-AAC-LC"
        CodecProfileLevel.AACObjectERScalable -> "ER-AAC-Scalable"
        CodecProfileLevel.AACObjectLD -> "AAC-LD"
        CodecProfileLevel.AACObjectHE_PS -> "HE-AAC-PS"
        CodecProfileLevel.AACObjectELD -> "AAC-ELD"
        CodecProfileLevel.AACObjectXHE -> "xHE-AAC"
        else -> "profile$profile"
    }

    private fun videoProfileName(mime: String, profile: Int): String = when (mime.lowercase(Locale.ROOT)) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> when (profile) {
            CodecProfileLevel.AVCProfileBaseline -> "Baseline"
            CodecProfileLevel.AVCProfileConstrainedBaseline -> "ConstrainedBaseline"
            CodecProfileLevel.AVCProfileMain -> "Main"
            CodecProfileLevel.AVCProfileExtended -> "Extended"
            CodecProfileLevel.AVCProfileHigh -> "High"
            CodecProfileLevel.AVCProfileHigh10 -> "High10"
            CodecProfileLevel.AVCProfileHigh422 -> "High422"
            CodecProfileLevel.AVCProfileHigh444 -> "High444"
            CodecProfileLevel.AVCProfileConstrainedHigh -> "ConstrainedHigh"
            else -> "profile$profile"
        }
        MediaFormat.MIMETYPE_VIDEO_HEVC -> when (profile) {
            CodecProfileLevel.HEVCProfileMain -> "Main"
            CodecProfileLevel.HEVCProfileMain10 -> "Main10"
            CodecProfileLevel.HEVCProfileMain10HDR10 -> "Main10HDR10"
            CodecProfileLevel.HEVCProfileMain10HDR10Plus -> "Main10HDR10+"
            CodecProfileLevel.HEVCProfileMainStill -> "MainStill"
            else -> "profile$profile"
        }
        MediaFormat.MIMETYPE_VIDEO_VP9 -> when (profile) {
            CodecProfileLevel.VP9Profile0 -> "Profile0"
            CodecProfileLevel.VP9Profile1 -> "Profile1"
            CodecProfileLevel.VP9Profile2 -> "Profile2"
            CodecProfileLevel.VP9Profile3 -> "Profile3"
            CodecProfileLevel.VP9Profile2HDR -> "Profile2HDR"
            CodecProfileLevel.VP9Profile2HDR10Plus -> "Profile2HDR10+"
            CodecProfileLevel.VP9Profile3HDR -> "Profile3HDR"
            CodecProfileLevel.VP9Profile3HDR10Plus -> "Profile3HDR10+"
            else -> "profile$profile"
        }
        else -> "profile$profile"
    }

    // ── Settings ──────────────────────────────────────────────────────────────

    private fun buildSettings(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine("LGPower settings (secrets redacted)")
        sb.appendLine("Generated: ${stamp(System.currentTimeMillis())}")
        sb.appendLine("Active TV and cast choices run first; redacted preference dumps follow.")
        sb.appendLine()
        val webos = context.getSharedPreferences("webos", Context.MODE_PRIVATE)
        val cast = context.getSharedPreferences("cast", Context.MODE_PRIVATE)
        val pairings = context.getSharedPreferences("cast_pairings", Context.MODE_PRIVATE)
        val active = runCatching { TvStore.active(webos) }.getOrNull()
        val liveIp = webos.getString("tv_ip", "").orEmpty()
        val liveMac = webos.getString("tv_mac", "").orEmpty()
        val activeName = active?.name ?: "LG TV"
        val activeIp = active?.ip?.takeIf { it.isNotBlank() } ?: liveIp
        val activeMac = active?.mac?.takeIf { it.isNotBlank() } ?: liveMac
        val paired = !webos.getString("client_key", null).isNullOrEmpty()

        sb.appendLine("## TV")
        sb.appendLine("Active TV: $activeName · ${activeIp.ifBlank { "(no IP)" }}")
        sb.appendLine("TV MAC: ${activeMac.ifBlank { "(not set)" }}")
        sb.appendLine("SSAP pairing (webos client_key): ${if (paired) "present (<redacted>)" else "not paired"}")
        val tvs = runCatching { TvStore.list(webos) }.getOrElse { emptyList() }
        sb.appendLine("Saved TVs (${tvs.size}): " + tvs.joinToString("; ") { "${it.name} (${it.ip.ifBlank { "no IP" }})" }.ifEmpty { "none" })
        sb.appendLine()
        sb.appendLine("## Cast choices")
        sb.appendLine(DiagText.settingLine("method", cast.getString("method", null) ?: "airplay (default)"))
        sb.appendLine(DiagText.settingLine("airplay_quality", cast.getString("airplay_quality", null) ?: "${CastQuality.AIRPLAY_QUALITY_BEST} (default)"))
        sb.appendLine(DiagText.settingLine("chromecast_resolution", cast.getString("chromecast_resolution", null) ?: "${CastQuality.RESOLUTION_1080} (default)"))
        val staleAudioChoice = cast.getString(AirPlayAudioPrefs.KEY, null)
        val staleAudioNote = if (staleAudioChoice != null) {
            " · stale '$staleAudioChoice' is ignored and cleared on the next cast"
        } else {
            ""
        }
        sb.appendLine(
            "airplay_audio_codec: legacy/removed — AirPlay audio is AAC-ELD only " +
                "(hardware AAC-ELD first, then bundled software FDK AAC-ELD)$staleAudioNote",
        )
        sb.appendLine(DiagText.settingLine("volume_link", cast.getBoolean("volume_link", true).toString() + if (cast.contains("volume_link")) "" else " (default)"))
        sb.appendLine(DiagText.settingLine("mute_phone", cast.getBoolean("mute_phone", true).toString() + if (cast.contains("mute_phone")) "" else " (default)"))
        sb.appendLine("tv_rooted: obsolete pref, no longer used (LG Cast needs no TV root; removed when the Cast screen opens)")
        sb.appendLine()
        sb.appendLine("## AirPlay pairing store (cast_pairings)")
        val pairingAll = runCatching { pairings.all }.getOrDefault(emptyMap())
        val receiverIds = pairingAll.keys.filter { it.startsWith("pairing/") }.map { it.removePrefix("pairing/") }.sorted()
        if (receiverIds.isEmpty()) {
            sb.appendLine("No saved AirPlay pairings.")
        } else {
            receiverIds.forEach { id ->
                val name = pairingAll["name/$id"] as? String
                val hasPassword = pairingAll.containsKey("password/$id")
                val label = if (name.isNullOrBlank()) "" else " (\"${DiagText.redact(name)}\")"
                sb.appendLine("- receiver $id$label: credentials present (<redacted>); password saved=${if (hasPassword) "yes (<redacted>)" else "no"}")
            }
            val otherKeys = pairingAll.keys.filter { !it.startsWith("pairing/") && !it.startsWith("name/") && !it.startsWith("password/") }
            if (otherKeys.isNotEmpty()) {
                sb.appendLine("Other keys present (values redacted): ${otherKeys.sorted().joinToString(", ")}")
            }
        }
        sb.appendLine()
        sb.appendLine("## Preferences: cast (redacted)")
        dumpPrefs(sb, cast)
        sb.appendLine()
        sb.appendLine("## Preferences: webos (redacted)")
        dumpPrefs(sb, webos)
        sb.appendLine()
        sb.appendLine("## Preferences: cast_pairings (keys/counts only; every value redacted)")
        dumpPrefs(sb, pairings, redactAllValues = true)
        sb.appendLine()
        sb.appendLine("## LG Cast / ConnectSDK preferences (omitted)")
        val lgcastPrefs = runCatching { context.getSharedPreferences(context.packageName, Context.MODE_PRIVATE) }.getOrNull()
        val lgcastKeys = runCatching { lgcastPrefs?.all?.keys?.sorted().orEmpty() }.getOrDefault(emptyList())
        sb.appendLine("Omitted: LG's Screen Share library stores pairing/client keys in SharedPreferences; values are never exported.")
        sb.appendLine("Key names present (${lgcastKeys.size}): ${lgcastKeys.joinToString(", ").ifEmpty { "none" }}")
        return sb.toString()
    }

    private fun dumpPrefs(sb: StringBuilder, prefs: SharedPreferences, redactAllValues: Boolean = false) {
        val all = runCatching { prefs.all }.getOrDefault(emptyMap())
        if (all.isEmpty()) {
            sb.appendLine("(empty)")
            return
        }
        all.toSortedMap().forEach { (key, value) ->
            val raw = when (value) {
                null -> null
                is String -> value
                is Set<*> -> value.joinToString(", ")
                else -> value.toString()
            }
            val sensitive = redactAllValues || DiagText.isSensitiveKey(key)
            val shown = when {
                sensitive -> "<redacted>"
                raw == null -> "<not set>"
                raw.isEmpty() -> "<empty>"
                raw.length > MAX_PREF_VALUE_CHARS -> {
                    DiagText.redact(raw.take(MAX_PREF_VALUE_CHARS)) +
                        "… <truncated; ${raw.length} chars total>"
                }
                else -> DiagText.redact(raw)
            }
            sb.appendLine("$key = $shown")
        }
    }

    // ── TV status over SSAP ───────────────────────────────────────────────────

    /** Saved TV IP, read the same way for TV status, network diagnostics and settings. */
    private fun savedTvIp(app: Context): String =
        app.getSharedPreferences("webos", Context.MODE_PRIVATE).getString("tv_ip", "").orEmpty().trim()

    private fun collectTvStatus(context: Context): String {
        val app = context.applicationContext
        val webos = app.getSharedPreferences("webos", Context.MODE_PRIVATE)
        val tvIp = savedTvIp(app)
        val tvName = runCatching { TvStore.active(webos)?.name }.getOrNull() ?: TV_NAME_FALLBACK
        val generated = stamp(System.currentTimeMillis())
        if (tvIp.isBlank()) {
            return "TV status\nGenerated: $generated\nSkipped: no TV IP is configured.\n"
        }
        if (webos.getString("client_key", null).isNullOrEmpty()) {
            return "TV status\nGenerated: $generated\nTV: $tvName · $tvIp\n" +
                "Skipped: the TV is not paired with LGPower yet; no SSAP session was opened so the TV cannot show a pairing prompt.\n"
        }
        val client = WebOsClient(app)
        val holder = AtomicReference<String?>()
        val worker = Thread({
            holder.set(
                runCatching { runTvQueries(client, tvName, tvIp) }
                    .getOrElse { "TV status\nGenerated: $generated\nTV: $tvName · $tvIp\nQuery failed: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}\n" },
            )
        }, "lgpower-tv-status")
        worker.isDaemon = true
        worker.start()
        worker.join(TV_STATUS_TIMEOUT_MS)
        if (worker.isAlive) {
            runCatching { worker.interrupt() }
            runCatching { client.resetConnection() }
            return "TV status\nGenerated: $generated\nTV: $tvName · $tvIp\n" +
                "Query timed out after ${TV_STATUS_TIMEOUT_MS / 1000}s (TV off, unreachable or busy); no TV state was collected.\n"
        }
        return holder.get() ?: "TV status\nGenerated: $generated\nTV: $tvName · $tvIp\nNo result returned.\n"
    }

    private fun runTvQueries(client: WebOsClient, tvName: String, tvIp: String): String {
        val sb = StringBuilder()
        sb.appendLine("TV status (read-only SSAP queries; no keys or pairing data)")
        sb.appendLine("Generated: ${stamp(System.currentTimeMillis())}")
        sb.appendLine("TV: $tvName · $tvIp · SSAP port 3001")
        sb.appendLine("The queries open a short-lived local SSAP session, only read state and never register without a saved key.")
        sb.appendLine()
        try {
            val volumeUri = "ssap://audio/getVolume"
            val volume = safeCall { client.rawRequest(volumeUri, JSONObject(), 3) }
            appendQuery(sb, "Volume", volumeUri, volume)
            if (volume.frame == null) {
                sb.appendLine("TV unreachable or SSAP rejected the connection (${volume.failure ?: "no reply"}).")
                sb.appendLine("Remaining TV queries were skipped.")
                return sb.toString()
            }

            val fgUri = "ssap://com.webos.applicationManager/getForegroundAppInfo"
            val fg = safeCall { client.rawRequest(fgUri, JSONObject(), 3) }
            if (fg.frame != null && !frameFailed(fg.frame)) {
                appendQuery(sb, "Foreground app", fgUri, fg)
            } else {
                val sub = subscribeOnce(client, fgUri, 2_500)
                if (sub != null) {
                    sb.appendLine("## Foreground app")
                    sb.appendLine("URI: $fgUri (one subscribe frame)")
                    sb.appendLine(prettyFrame(sub))
                    sb.appendLine()
                } else {
                    appendQuery(sb, "Foreground app", fgUri, fg)
                }
            }

            val airplayUri = "ssap://airplay.service/getStatus"
            val airplay = safeCall { client.rawRequest(airplayUri, JSONObject(), 3) }
            if (airplay.frame != null && !frameFailed(airplay.frame)) {
                appendQuery(sb, "AirPlay receiver status", airplayUri, airplay)
            } else {
                val sub = subscribeOnce(client, airplayUri, 2_000)
                if (sub != null) {
                    sb.appendLine("## AirPlay receiver status")
                    sb.appendLine("URI: $airplayUri (one subscribe frame)")
                    sb.appendLine(prettyFrame(sub))
                    sb.appendLine()
                } else {
                    appendQuery(sb, "AirPlay receiver status", airplayUri, airplay)
                    sb.appendLine("Note: `airplay.service/getStatus` is only available on some webOS builds; an error reply above does not affect casting.")
                    sb.appendLine()
                }
            }
        } finally {
            runCatching { client.resetConnection() }
        }
        return sb.toString()
    }

    private fun safeCall(block: () -> WebOsClient.RawCall): WebOsClient.RawCall =
        runCatching(block).getOrElse { t ->
            WebOsClient.RawCall(null, "exception: ${t.javaClass.simpleName}: ${t.message ?: "no detail"}")
        }

    private fun appendQuery(sb: StringBuilder, title: String, uri: String, call: WebOsClient.RawCall) {
        sb.appendLine("## $title")
        sb.appendLine("URI: $uri")
        if (call.frame != null) {
            sb.appendLine(prettyFrame(call.frame))
        } else {
            sb.appendLine("FAILED: ${call.failure ?: "no reply"}")
        }
        sb.appendLine()
    }

    private fun frameFailed(frame: String?): Boolean {
        if (frame == null) return true
        val json = runCatching { JSONObject(frame) }.getOrNull() ?: return false
        if (json.has("returnValue") && !json.optBoolean("returnValue", true)) return true
        val payload = json.optJSONObject("payload")
        if (payload != null && payload.has("returnValue") && !payload.optBoolean("returnValue", true)) return true
        return false
    }

    private fun prettyFrame(frame: String, maxChars: Int = 8_000): String {
        val pretty = runCatching { JSONObject(frame).toString(2) }.getOrElse { frame }
        val redacted = DiagText.redact(pretty)
        return if (redacted.length > maxChars) {
            redacted.take(maxChars) + "\n… (truncated; ${redacted.length} chars total)"
        } else {
            redacted
        }
    }

    private fun subscribeOnce(client: WebOsClient, uri: String, timeoutMs: Long): String? {
        val latch = CountDownLatch(1)
        val frame = AtomicReference<String?>()
        var stop: (() -> Unit)? = null
        return try {
            stop = client.rawSubscribe(
                uri,
                JSONObject(),
                onFail = { latch.countDown() },
                listener = { text ->
                    frame.compareAndSet(null, text)
                    latch.countDown()
                },
            )
            if (stop == null) return null
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            frame.get()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { stop?.invoke() }
        }
    }

    // ── Export, clipboard and sharing ─────────────────────────────────────────

    /**
     * Collects everything and writes `filesDir/diag/LGPower-logs-<timestamp>.zip`.
     * Throws only on real I/O failure; callers show the error and can retry.
     */
    @Synchronized
    fun exportZip(context: Context, progress: ((String) -> Unit)? = null): ExportResult {
        val app = context.applicationContext
        progress?.invoke("collecting logs")
        val snapshot = collect(
            app,
            includeTvStatus = true,
            includeSystemLogs = true,
            includeTvLogs = true,
            includeNetwork = true,
            progress = progress,
        )
        val dir = File(app.filesDir, DIAG_DIR).apply { if (!exists()) runCatching { mkdirs() } }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(snapshot.generatedAt))
        val zipFile = File(dir, "LGPower-logs-$stamp.zip")
        val tmpFile = File(dir, "LGPower-logs-$stamp.zip.tmp")
        val entries = linkedMapOf(
            "README.txt" to snapshot.readme,
            "device.txt" to snapshot.device,
            "settings.txt" to snapshot.settings,
            "logs/all-logcat.txt" to snapshot.allLogcat,
        )
        // System-wide logs are only added when the "System logs (Shizuku)" toggle is on
        // (ShizukuLogs.capture returns NOT-CAPTURED notes when it was enabled but unavailable).
        snapshot.system?.logcatText?.let { entries["logs/system-logcat.txt"] = it }
        snapshot.system?.diagnosticsText?.let { entries["logs/system-diagnostics.txt"] = it }
        // TV logs are added when the default-on "TV logs (root / Dev mode)" toggle is on.
        // tv-diagnostics.txt is always included when enabled (detection + why logs were
        // skipped); the log files themselves only when they have lines.
        snapshot.tv?.diagnosticsText?.let { entries["logs/tv-diagnostics.txt"] = it }
        snapshot.tv?.legacyLogText?.let { entries["logs/tv-legacy-log.txt"] = it }
        snapshot.tv?.messagesText?.let { entries["logs/tv-messages.txt"] = it }
        entries["logs/audio.txt"] = snapshot.audio
        entries["logs/video.txt"] = snapshot.video
        entries["logs/cast.txt"] = snapshot.cast
        // App-side Wi-Fi/ping diagnostics are always part of the ZIP, even with Shizuku off.
        entries["logs/network.txt"] = snapshot.network ?: "Network diagnostics were not collected for this export.\n"
        entries["logs/tv-status.txt"] = snapshot.tvStatus
        entries["logs/diag.txt"] = snapshot.diag
        progress?.invoke("writing ZIP")
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { zip ->
                for ((name, text) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            if (zipFile.exists()) zipFile.delete()
            if (!tmpFile.renameTo(zipFile)) {
                tmpFile.copyTo(zipFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
        cleanupOldZips(dir)
        val bytes = zipFile.length()
        DiagLog.event(
            "export",
            "zip_ready",
            "file" to zipFile.name,
            "bytes" to bytes,
            "entries" to entries.size,
            "warnings" to snapshot.warnings.size,
            "tv_logs" to when {
                snapshot.tv?.active == true -> "captured"
                snapshot.tv?.enabled == true -> "unavailable"
                else -> "off"
            },
        )
        snapshot.tv?.let { tv ->
            if (tv.enabled) {
                runCatching {
                    DiagLog.event(
                        "tv_logs",
                        if (tv.active) "export_included" else "export_skipped",
                        "legacy_lines" to tv.legacyLineCount,
                        "messages_lines" to tv.messagesLineCount,
                        "warnings" to tv.warnings.size,
                    )
                }
            }
        }
        return ExportResult(
            file = zipFile,
            bytes = bytes,
            entryCount = entries.size,
            warnings = snapshot.warnings,
        )
    }

    /**
     * Builds the clipboard summary: metadata, settings, diagnostic timeline and the three
     * filtered views (capped to stay well under the Binder clipboard limit). The ZIP adds
     * all-logcat.txt, device.txt, network.txt, a fresh TV status query and — when the
     * "System logs (Shizuku)" toggle is on — system-logcat.txt + system-diagnostics.txt.
     * When the "TV logs (root / Dev mode)" toggle is on, the ZIP also adds tv-diagnostics.txt
     * + tv-legacy-log.txt + tv-messages.txt and, on rooted TVs when "Clear TV logs after
     * fetching" is on, clears the fetched TV logs after a successful fetch. System, network
     * and TV capture are skipped here so Copy logs stays fast and bounded.
     */
    @Synchronized
    fun buildCopyText(context: Context, progress: ((String) -> Unit)? = null): CopyResult {
        val app = context.applicationContext
        progress?.invoke("collecting logs")
        val snapshot = collect(
            app,
            includeTvStatus = false,
            includeSystemLogs = false,
            includeTvLogs = false,
            includeNetwork = false,
            progress = progress,
        )
        val sb = StringBuilder()
        sb.appendLine("LGPower logs summary")
        sb.appendLine("Generated: ${stamp(snapshot.generatedAt)}")
        sb.appendLine("App: ${appInfo()} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("This is the clipboard summary. Cast screen → Logs & diagnostics → Share ZIP includes the complete all-logcat.txt, device.txt, network.txt, tv-status.txt and the same filtered views.")
        if (ShizukuLogs.isEnabled(app)) {
            val stateText = when (ShizukuLogs.state(app)) {
                ShizukuLogs.State.ACTIVE -> "active"
                ShizukuLogs.State.NOT_RUNNING -> "Shizuku isn't running right now; Share ZIP falls back to own-process logs"
                ShizukuLogs.State.NO_PERMISSION -> "permission isn't granted right now; Share ZIP falls back to own-process logs"
                ShizukuLogs.State.UNSUPPORTED -> "Shizuku 11+ is required; Share ZIP falls back to own-process logs"
                ShizukuLogs.State.OFF -> "off"
            }
            sb.appendLine("System logs via Shizuku: enabled ($stateText). Share ZIP adds logs/system-logcat.txt + logs/system-diagnostics.txt; this clipboard summary keeps own-process logs only.")
        }
        if (TvDiagnostics.isEnabled(app)) {
            sb.appendLine("TV logs (root / Dev mode): enabled. Share ZIP adds logs/tv-diagnostics.txt + logs/tv-legacy-log.txt + logs/tv-messages.txt (when the TV is reachable), merges matching TV lines into audio/video/cast and — on rooted TVs when \"Clear TV logs after fetching\" is on — clears the fetched /var/log/legacy-log + /var/log/messages after a successful fetch; this clipboard summary keeps own-process logs only.")
        }
        if (snapshot.warnings.isNotEmpty()) {
            sb.appendLine("Warnings: " + snapshot.warnings.joinToString(" | "))
        }
        sb.appendLine()
        appendCopySection(sb, "device.txt", snapshot.device, 60_000)
        appendCopySection(sb, "settings.txt (secrets redacted)", snapshot.settings, 60_000)
        appendCopySection(sb, "logs/diag.txt", snapshot.diag, 40_000)
        appendCopySection(sb, "logs/cast.txt", snapshot.cast, 70_000)
        appendCopySection(sb, "logs/audio.txt", snapshot.audio, 50_000)
        appendCopySection(sb, "logs/video.txt", snapshot.video, 50_000)
        appendCopySection(sb, "logs/tv-status.txt", snapshot.tvStatus, 20_000)
        var text = sb.toString()
        var truncated = false
        if (text.length > MAX_CLIPBOARD_CHARS) {
            text = text.take(MAX_CLIPBOARD_CHARS) +
                "\n… (truncated at ${MAX_CLIPBOARD_CHARS / 1000}k characters; share the ZIP for the full logs)\n"
            truncated = true
        }
        return CopyResult(text = text, chars = text.length, truncated = truncated, warnings = snapshot.warnings)
    }

    private fun appendCopySection(sb: StringBuilder, title: String, content: String, maxChars: Int) {
        sb.appendLine("===== $title =====")
        if (content.length <= maxChars) {
            sb.append(content)
            if (!content.endsWith("\n")) sb.append('\n')
        } else {
            sb.appendLine("(showing the last $maxChars of ${content.length} chars)")
            sb.append(content.takeLast(maxChars))
            if (!content.endsWith("\n")) sb.append('\n')
        }
        sb.appendLine()
    }

    /** Chooser intent that hands the ZIP to another app through our FileProvider. */
    fun buildShareChooser(context: Context, zip: File): Intent {
        val authority = context.packageName + FILE_PROVIDER_SUFFIX
        val uri = FileProvider.getUriForFile(context, authority, zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "LGPower logs — ${zip.name}")
            clipData = ClipData.newUri(context.contentResolver, "LGPower logs", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share logs").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun cleanupOldZips(dir: File) {
        runCatching {
            val zips = dir.listFiles { file ->
                file.isFile && file.name.startsWith("LGPower-logs-") && file.name.endsWith(".zip")
            }?.sortedByDescending { it.lastModified() }.orEmpty()
            zips.drop(MAX_KEEP_ZIPS).forEach { it.delete() }
        }
        runCatching {
            val cutoff = System.currentTimeMillis() - 10 * 60_000L
            dir.listFiles { file ->
                file.isFile && file.name.endsWith(".tmp") && file.lastModified() < cutoff
            }?.forEach { it.delete() }
        }
    }

    // ── Small helpers ─────────────────────────────────────────────────────────

    private fun readFileLines(file: File, maxLines: Int, maxChars: Int): List<String> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val lines = file.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            DiagText.capTail(lines, maxLines, maxChars)
        }.getOrDefault(emptyList())
    }

    private fun countLines(text: String): Int =
        if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith("\n")) 0 else 1

    private fun appInfo(): String =
        "LG Power ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})"

    private fun firstDeviceLine(deviceInfo: String): String {
        val line = deviceInfo.lineSequence().firstOrNull { it.startsWith("Device: ") }
        return line?.removePrefix("Device: ")?.substringBefore(" · ") ?: "unknown"
    }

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
