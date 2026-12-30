package com.nic.lgpower

import java.util.Locale

/**
 * Pure, Android-free helpers for the optional "System logs (Shizuku)" feature.
 *
 * The Android side (Shizuku binder/permission flow, UserService binding, process spawning
 * in the shell user) lives in [ShizukuLogs] and [ShizukuShellService]. Everything here is
 * plain JVM code so command planning, output capping, metadata parsing, section formatting
 * and redaction are pinned by unit tests in `ShizukuLogsTextTest`.
 *
 * Two bounds keep exports predictable:
 *  - `logs/system-logcat.txt` keeps the last [MAX_SYSTEM_LOG_LINES] lines / [MAX_SYSTEM_LOG_CHARS]
 *    characters of the system-wide logcat dump (same limits as the own-process all-logcat file).
 *  - `logs/system-diagnostics.txt` runs a fixed list of read-only commands, each with a hard
 *    timeout and byte cap, and the whole file is additionally held under [MAX_DIAGNOSTICS_BYTES].
 *
 * Network link quality and ping-to-TV live in `logs/network.txt` (collected app-side by
 * [NetworkDiagnostics], no Shizuku needed), so this command list only contains ADB-only data.
 */
object ShizukuLogsText {

    const val MAX_SYSTEM_LOG_LINES = 24_000
    const val MAX_SYSTEM_LOG_CHARS = 6_000_000
    const val MAX_SYSTEM_LOG_BYTES = 6_500_000
    const val MAX_DIAGNOSTICS_BYTES = 1_500_000

    const val LOGCAT_TIMEOUT_MS = 10_000L
    const val TOTAL_BUDGET_MS = 28_000L

    /** System logcat commands tried in order; the later ones cover missing buffers. */
    val LOGCAT_COMMANDS: List<String> = listOf(
        "logcat -d -v threadtime -b main,system,crash -t 30000",
        "logcat -d -v threadtime -b main,system -t 30000",
        "logcat -d -v threadtime -t 30000",
    )

    /** One read-only ADB-shell command. [maxBytes] is the per-command output cap. */
    data class CommandSpec(
        val title: String,
        val command: String,
        val maxBytes: Int,
        val timeoutMs: Long,
        val keepTail: Boolean = false,
        val fallbackCommand: String? = null,
    )

    /**
     * Fixed diagnostics list: codec/audio service dumps plus link and build state that is
     * only readable with shell privileges. The byte caps sum to ~1.23 MB, leaving room for
     * headers under [MAX_DIAGNOSTICS_BYTES].
     */
    val DIAGNOSTIC_COMMANDS: List<CommandSpec> = listOf(
        CommandSpec(
            title = "dumpsys media.codec",
            command = "dumpsys media.codec",
            maxBytes = 350_000,
            timeoutMs = 9_000L,
        ),
        CommandSpec(
            title = "dumpsys media.audio_flinger",
            command = "dumpsys media.audio_flinger",
            maxBytes = 300_000,
            timeoutMs = 9_000L,
        ),
        CommandSpec(
            title = "dumpsys media.audio_policy",
            command = "dumpsys media.audio_policy",
            maxBytes = 200_000,
            timeoutMs = 8_000L,
        ),
        CommandSpec(
            title = "dumpsys audio",
            command = "dumpsys audio",
            maxBytes = 250_000,
            timeoutMs = 8_000L,
        ),
        CommandSpec(
            title = "ip -s link",
            command = "ip -s link",
            maxBytes = 64_000,
            timeoutMs = 8_000L,
        ),
        CommandSpec(
            title = "getprop (ro.build*, ro.product*, ro.debuggable, …)",
            command = "getprop | grep -E '^\\[(ro\\.build|ro\\.product|ro\\.debuggable|ro\\.hardware|ro\\.board|ro\\.bootloader|ro\\.treble|ro\\.soc)'",
            maxBytes = 64_000,
            timeoutMs = 8_000L,
            fallbackCommand = "getprop ro.build.fingerprint; getprop ro.build.display.id; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.type; getprop ro.build.tags; getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.product.device; getprop ro.board.platform; getprop ro.hardware; getprop ro.debuggable; getprop ro.bootloader",
        ),
    )

    // ── Shell UserService metadata ────────────────────────────────────────────

    data class RunMeta(
        val exitCode: Int,
        val timedOut: Boolean,
        val bytes: Int,
        val truncated: Boolean,
        val durationMs: Long,
        val error: String?,
    )

    /** Small key=value payload returned by `IShizukuShellService.run`. */
    fun formatRunMeta(meta: RunMeta): String = buildString {
        appendLine("exit=${meta.exitCode}")
        appendLine("timedOut=${meta.timedOut}")
        appendLine("bytes=${meta.bytes}")
        appendLine("truncated=${meta.truncated}")
        appendLine("durationMs=${meta.durationMs}")
        appendLine("error=${(meta.error ?: "").replace('\n', ' ').replace('\r', ' ')}")
    }

    fun parseRunMeta(text: String?): RunMeta {
        val values = HashMap<String, String>()
        text.orEmpty().lineSequence().forEach { line ->
            val split = line.indexOf('=')
            if (split > 0) {
                values[line.substring(0, split).trim()] = line.substring(split + 1).trim()
            }
        }
        return RunMeta(
            exitCode = values["exit"]?.toIntOrNull() ?: -1,
            timedOut = values["timedOut"]?.toBooleanStrictOrNull() ?: false,
            bytes = values["bytes"]?.toIntOrNull() ?: 0,
            truncated = values["truncated"]?.toBooleanStrictOrNull() ?: false,
            durationMs = values["durationMs"]?.toLongOrNull() ?: 0L,
            error = values["error"]?.takeIf { it.isNotEmpty() },
        )
    }

    // ── Bounded output sink (used in the shell UserService) ───────────────────

    /**
     * Fixed-budget byte sink for command output. With [keepTail] the last [maxBytes] bytes
     * are retained in a ring buffer; otherwise the first [maxBytes] bytes are kept and the
     * rest discarded. Not thread-safe; one instance per command.
     */
    class BoundedByteSink(private val maxBytes: Int, private val keepTail: Boolean) {

        private val cap = maxBytes.coerceAtLeast(0)
        private val buffer = ByteArray(cap)
        private var size = 0
        private var start = 0
        private var truncated = false

        var totalBytes: Long = 0L
            private set

        val isTruncated: Boolean get() = truncated

        fun append(source: ByteArray, offset: Int = 0, length: Int = source.size) {
            if (length <= 0) return
            totalBytes += length
            if (cap == 0) {
                truncated = true
                return
            }
            var off = offset
            var remaining = length
            if (!keepTail) {
                if (size >= cap) {
                    truncated = true
                    return
                }
                val n = minOf(remaining, cap - size)
                System.arraycopy(source, off, buffer, size, n)
                size += n
                if (n < remaining) truncated = true
                return
            }
            while (remaining > 0) {
                if (size < cap) {
                    val n = minOf(remaining, cap - size)
                    System.arraycopy(source, off, buffer, size, n)
                    size += n
                    off += n
                    remaining -= n
                } else {
                    // Full: overwrite the oldest bytes and advance the ring start.
                    val n = minOf(remaining, cap)
                    val first = minOf(n, cap - start)
                    System.arraycopy(source, off, buffer, start, first)
                    if (n > first) System.arraycopy(source, off + first, buffer, 0, n - first)
                    start = (start + n) % cap
                    off += n
                    remaining -= n
                    truncated = true
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (size == 0) return ByteArray(0)
            if (!keepTail || start == 0) return buffer.copyOf(size)
            val out = ByteArray(size)
            val first = minOf(size, cap - start)
            System.arraycopy(buffer, start, out, 0, first)
            if (size > first) System.arraycopy(buffer, 0, out, first, size - first)
            return out
        }
    }

    // ── Logcat preparation ────────────────────────────────────────────────────

    data class LogcatLines(
        val lines: List<String>,
        val totalLines: Int,
        val droppedLines: Int,
    )

    /**
     * Splits raw `logcat -v threadtime` output into lines, keeps the latest
     * [MAX_SYSTEM_LOG_LINES] lines / [MAX_SYSTEM_LOG_CHARS] characters and redacts every
     * line through [DiagText.redact]. The returned lines are the exact lines written to
     * `logs/system-logcat.txt` and merged into the filtered views.
     */
    fun prepareLogcatLines(rawOutput: String): LogcatLines {
        if (rawOutput.isEmpty()) return LogcatLines(emptyList(), 0, 0)
        val cleaned = ArrayList<String>()
        rawOutput.split('\n').forEach { raw -> cleaned.add(raw.trimEnd('\r')) }
        while (cleaned.isNotEmpty() && cleaned.last().isEmpty()) cleaned.removeAt(cleaned.size - 1)
        val capped = DiagText.capTail(cleaned, MAX_SYSTEM_LOG_LINES, MAX_SYSTEM_LOG_CHARS)
        return LogcatLines(
            lines = capped.map { DiagText.redact(it) },
            totalLines = cleaned.size,
            droppedLines = cleaned.size - capped.size,
        )
    }

    // ── UTF-8-aware caps and redaction ────────────────────────────────────────

    fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Longest prefix of [text] whose UTF-8 encoding fits in [maxBytes]. */
    fun truncateUtf8Prefix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (utf8Length(text) <= maxBytes) return text
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val codePoint = text.codePointAt(end)
            val chars = Character.charCount(codePoint)
            val size = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            end += chars
        }
        return text.substring(0, end)
    }

    /** Longest suffix of [text] whose UTF-8 encoding fits in [maxBytes]. */
    fun truncateUtf8Suffix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (utf8Length(text) <= maxBytes) return text
        var bytes = 0
        var start = text.length
        while (start > 0) {
            val codePoint = text.codePointBefore(start)
            val chars = Character.charCount(codePoint)
            val size = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            start -= chars
        }
        return text.substring(start)
    }

    /**
     * Caps [text] to at most [maxBytes] UTF-8 bytes, keeping the start and the end with a
     * short omission marker in the middle. Used per command and when the file budget is
     * tight so tails of dumpsys output (recent tracks/state) are not lost to a head-only cut.
     */
    fun capHeadTailUtf8(
        text: String,
        maxBytes: Int,
        marker: String = "\n… (output capped; middle omitted) …\n",
    ): String {
        if (maxBytes <= 0) return ""
        if (utf8Length(text) <= maxBytes) return text
        val markerBytes = utf8Length(marker)
        if (maxBytes <= markerBytes + 2) return truncateUtf8Prefix(text, maxBytes)
        val available = maxBytes - markerBytes
        val headBudget = available / 3
        val tailBudget = available - headBudget
        return truncateUtf8Prefix(text, headBudget) + marker + truncateUtf8Suffix(text, tailBudget)
    }

    /** Redacts every line of command output with [DiagText.redact], preserving line breaks. */
    fun redactOutput(text: String): String {
        if (text.isEmpty()) return ""
        return text.split('\n').joinToString("\n") { line -> DiagText.redact(line.trimEnd('\r')) }
    }

    fun countLines(text: String): Int =
        if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith("\n")) 0 else 1

    fun fmtSeconds(ms: Long): String = String.format(Locale.US, "%.2fs", ms / 1000.0)

    // ── Command failure detection (used to decide on fallbacks) ────────────────

    private val COMMAND_FAILURE = Regex(
        "(?i)(unknown command|unknown option|invalid option|usage:|inaccessible or not found|" +
            "can't find service|cannot find service|no such service|unknown service|permission denied)",
    )

    /** True when a command clearly failed: non-zero exit, empty output, or a shell error. */
    fun looksLikeCommandFailure(exitCode: Int, output: String): Boolean {
        if (exitCode != 0) return true
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return true
        return COMMAND_FAILURE.containsMatchIn(trimmed.take(2_000))
    }

    // ── File builders ─────────────────────────────────────────────────────────

    data class LogcatExecInfo(
        val command: String,
        val fallbackUsed: Boolean,
        val fallbackNote: String?,
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val error: String?,
    )

    /** Builds `logs/system-logcat.txt` from the capped/redacted [prepared] lines. */
    fun buildLogcatText(
        generatedAt: String,
        appInfo: String,
        shizukuInfo: String,
        exec: LogcatExecInfo,
        prepared: LogcatLines,
    ): String = buildString {
        appendLine("LGPower system logcat — all processes (via Shizuku shell)")
        appendLine("Generated: ${DiagText.redact(generatedAt)}")
        appendLine("App: ${DiagText.redact(appInfo)}")
        appendLine("Shizuku: ${DiagText.redact(shizukuInfo)}")
        appendLine("Command: ${DiagText.redact(exec.command)}")
        if (exec.fallbackUsed) {
            appendLine("Fallback: ${DiagText.redact(exec.fallbackNote ?: "earlier logcat command failed; used an equivalent command")}")
        }
        if (exec.error != null) {
            appendLine("Result: error: ${DiagText.redact(exec.error)}")
        } else {
            val result = buildString {
                append("Result: exit ${exec.exitCode ?: "?"}")
                if (exec.timedOut) append(" · timed out (partial output kept)")
                append(" · duration ${fmtSeconds(exec.durationMs)}")
            }
            appendLine(result)
        }
        val capNote = if (prepared.droppedLines > 0) {
            " (capped to the last $MAX_SYSTEM_LOG_LINES lines / $MAX_SYSTEM_LOG_CHARS chars; " +
                "${prepared.droppedLines} older line(s) dropped)"
        } else {
            ""
        }
        appendLine("Lines: ${prepared.lines.size} shown of ${prepared.totalLines} captured$capNote")
        appendLine(
            "Scope: system-wide logcat from all PIDs and the main/system/crash buffers — codec and " +
                "audio daemons, Wi-Fi and other apps, not just LGPower. Opt-in via the System logs " +
                "(Shizuku) toggle; every line is redacted.",
        )
        appendLine()
        appendLine("===== logcat (${prepared.lines.size} line(s)) =====")
        if (prepared.lines.isEmpty()) {
            appendLine("NOTE: no system logcat lines were captured; own-process logs remain in logs/all-logcat.txt.")
        } else {
            prepared.lines.forEach { appendLine(it) }
        }
    }

    /** Builds a short explanation file when system capture was enabled but did not run. */
    fun buildNotCapturedText(
        kind: String,
        generatedAt: String,
        appInfo: String,
        reason: String,
    ): String = buildString {
        appendLine("LGPower $kind — NOT CAPTURED")
        appendLine("Generated: ${DiagText.redact(generatedAt)}")
        appendLine("App: ${DiagText.redact(appInfo)}")
        appendLine("Reason: ${DiagText.redact(reason)}")
        appendLine("Own-process logs are still included in logs/all-logcat.txt.")
    }

    data class DiagnosticOutcome(
        val title: String,
        val primaryCommand: String,
        val usedCommand: String,
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val output: String,
        val outputBytes: Int,
        val truncatedByService: Boolean,
        val keepTail: Boolean,
        val fallbackUsed: Boolean,
        val fallbackNote: String?,
        val error: String?,
        val skippedReason: String?,
        val maxBytes: Int,
    )

    private fun formatOutcomeStatus(outcome: DiagnosticOutcome): String {
        if (!outcome.error.isNullOrBlank()) return "Result: error: ${DiagText.redact(outcome.error)}"
        val parts = ArrayList<String>()
        if (outcome.timedOut) {
            parts.add("timed out after ${fmtSeconds(outcome.durationMs)}")
        } else {
            parts.add("exit ${outcome.exitCode ?: "?"}")
        }
        parts.add("duration ${fmtSeconds(outcome.durationMs)}")
        val cap = if (outcome.maxBytes > 0) {
            " (cap ${outcome.maxBytes} B, ${if (outcome.keepTail) "end" else "start"} kept)"
        } else {
            ""
        }
        parts.add("output ${outcome.outputBytes} byte(s)$cap")
        return "Status: " + parts.joinToString(" · ")
    }

    /**
     * Builds `logs/system-diagnostics.txt`: header, one section per command/skipped step
     * with command echo, exit/timed-out status and redacted output, hard-capped to
     * [maxBytes] UTF-8 bytes in total.
     */
    fun buildDiagnosticsText(
        generatedAt: String,
        appInfo: String,
        shizukuInfo: String,
        outcomes: List<DiagnosticOutcome>,
        elapsedMs: Long,
        budgetMs: Long = TOTAL_BUDGET_MS,
        maxBytes: Int = MAX_DIAGNOSTICS_BYTES,
    ): String {
        val limit = maxBytes.coerceAtLeast(0)
        val header = buildString {
            appendLine("LGPower system diagnostics (read-only ADB shell commands via Shizuku)")
            appendLine("Generated: ${DiagText.redact(generatedAt)}")
            appendLine("App: ${DiagText.redact(appInfo)}")
            appendLine("Shizuku: ${DiagText.redact(shizukuInfo)}")
            appendLine("Scope: read-only dumpsys/ip/getprop commands run sequentially as the Shizuku shell user (ADB shell or root).")
            appendLine(
                "Limits: hard timeout per command (8-9 s), per-command byte cap (start kept), total capture " +
                    "budget ~${String.format(Locale.US, "%.0f", budgetMs / 1000.0)} s.",
            )
            appendLine("Elapsed: ${fmtSeconds(elapsedMs)} of ${fmtSeconds(budgetMs)} · steps: ${outcomes.size}")
            appendLine("NOTE: Wi-Fi link quality and ping to the saved TV are collected app-side in logs/network.txt (no Shizuku needed), not here.")
            appendLine("Every line is redacted; review before sharing.")
            appendLine()
        }
        val sb = StringBuilder()
        var used = 0
        val reserve = 192
        fun appendChunk(chunk: String): Boolean {
            val bytes = utf8Length(chunk)
            if (used + bytes > limit) return false
            sb.append(chunk)
            used += bytes
            return true
        }
        appendChunk(header)
        var omitted = false
        for ((index, outcome) in outcomes.withIndex()) {
            val total = outcomes.size
            val sectionHeader = buildString {
                append("===== [${index + 1}/$total] ${outcome.title}")
                if (outcome.skippedReason != null) append(" — SKIPPED")
                append(" =====")
                appendLine()
                if (outcome.skippedReason != null) {
                    appendLine("Skipped: ${DiagText.redact(outcome.skippedReason)}")
                    appendLine()
                } else {
                    appendLine("Command: ${DiagText.redact(outcome.usedCommand)}")
                    if (outcome.fallbackUsed) {
                        appendLine("Fallback: ${DiagText.redact(outcome.fallbackNote ?: "primary command failed; used fallback")}")
                    }
                    appendLine(formatOutcomeStatus(outcome))
                    appendLine()
                }
            }
            if (used + utf8Length(sectionHeader) + reserve > limit) {
                omitted = true
                break
            }
            appendChunk(sectionHeader)
            if (outcome.skippedReason != null) continue

            var body = redactOutput(outcome.output)
            if (body.isBlank()) body = "(no output)"
            var bodyTruncated = false
            val commandCap = if (outcome.maxBytes > 0) outcome.maxBytes else Int.MAX_VALUE
            if (utf8Length(body) > commandCap) {
                body = capHeadTailUtf8(body, commandCap)
                bodyTruncated = true
            }
            val remaining = limit - used - reserve - 64
            if (remaining < 64) {
                appendChunk("(output omitted: file size budget reached)\n\n")
                omitted = true
                break
            }
            if (utf8Length(body) > remaining) {
                body = capHeadTailUtf8(body, remaining)
                bodyTruncated = true
            }
            if (body.isNotEmpty()) {
                if (!appendChunk(body)) {
                    omitted = true
                    break
                }
                appendChunk("\n")
            }
            if (bodyTruncated) {
                appendChunk("NOTE: output was capped/truncated to keep this command and file bounded.\n")
            } else if (outcome.truncatedByService) {
                appendChunk(
                    "NOTE: command output reached the ${outcome.maxBytes} byte cap; only the " +
                        "${if (outcome.keepTail) "end" else "start"} was kept.\n",
                )
            }
            appendChunk("\n")
        }
        if (omitted) {
            val note = "\nNOTE: remaining diagnostics were omitted so this file stays under ${DiagText.bytesText(limit.toLong())}.\n"
            if (used + utf8Length(note) <= limit) appendChunk(note)
        }
        val result = sb.toString()
        return if (utf8Length(result) <= limit) result else truncateUtf8Prefix(result, limit)
    }
}
