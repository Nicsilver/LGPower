package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuLogsTextTest {

    // ── Command plans ─────────────────────────────────────────────────────────

    @Test
    fun logcatCommandsStartWithMainSystemCrashAndHaveFallbacks() {
        val commands = ShizukuLogsText.LOGCAT_COMMANDS
        assertTrue(commands.isNotEmpty())
        assertEquals(
            "logcat -d -v threadtime -b main,system,crash -t 30000",
            commands.first(),
        )
        assertTrue(commands.any { it.contains("-b main,system -t 30000") })
        assertTrue(commands.any { it == "logcat -d -v threadtime -t 30000" })
    }

    @Test
    fun diagnosticsKeepAdbOnlyDataAndDoNotDuplicateWifiOrPing() {
        val commands = ShizukuLogsText.DIAGNOSTIC_COMMANDS
        val joined = commands.joinToString("\n") { "${it.title} :: ${it.command}" }
        assertTrue(joined.contains("dumpsys media.codec"))
        assertTrue(joined.contains("dumpsys media.audio_flinger"))
        assertTrue(joined.contains("dumpsys media.audio_policy"))
        assertTrue(joined.contains("dumpsys audio"))
        assertTrue(joined.contains("ip -s link"))
        assertTrue(joined.contains("getprop"))
        // Wi-Fi link and ping-to-TV are collected app-side in logs/network.txt.
        assertFalse(joined.contains("cmd wifi"))
        assertFalse(joined.contains("dumpsys wifi"))
        assertFalse(joined.contains("ping "))

        // Per-command caps stay comfortably under the whole-file diagnostics budget.
        val capSum = commands.sumOf { it.maxBytes.toLong() }
        assertTrue("cap sum $capSum should be < 1.35 MB", capSum <= 1_350_000L)
        assertTrue("cap sum $capSum should be < file cap", capSum < ShizukuLogsText.MAX_DIAGNOSTICS_BYTES)
        commands.forEach { spec ->
            assertTrue("${spec.title} needs a hard timeout", spec.timeoutMs in 1_000L..10_000L)
            assertTrue("${spec.title} needs a byte cap", spec.maxBytes in 1_000..500_000)
        }
    }

    // ── Shell metadata ────────────────────────────────────────────────────────

    @Test
    fun runMetaRoundTrips() {
        val meta = ShizukuLogsText.RunMeta(
            exitCode = 0,
            timedOut = false,
            bytes = 12_345,
            truncated = true,
            durationMs = 842L,
            error = null,
        )
        val parsed = ShizukuLogsText.parseRunMeta(ShizukuLogsText.formatRunMeta(meta))
        assertEquals(meta.copy(error = null), parsed)

        val failed = ShizukuLogsText.RunMeta(-1, true, 0, false, 9_000L, "timed out\nwith newline")
        val parsedFailed = ShizukuLogsText.parseRunMeta(ShizukuLogsText.formatRunMeta(failed))
        assertEquals(-1, parsedFailed.exitCode)
        assertTrue(parsedFailed.timedOut)
        assertEquals("timed out with newline", parsedFailed.error)
    }

    @Test
    fun parseRunMetaDefaultsGracefully() {
        val parsed = ShizukuLogsText.parseRunMeta("garbage\nbytes=oops")
        assertEquals(-1, parsed.exitCode)
        assertFalse(parsed.timedOut)
        assertEquals(0, parsed.bytes)
        assertFalse(parsed.truncated)
        assertEquals(0L, parsed.durationMs)
        assertNull(parsed.error)
        assertNull(ShizukuLogsText.parseRunMeta(null).error)
    }

    // ── Bounded output sink ───────────────────────────────────────────────────

    @Test
    fun boundedSinkKeepsHeadAndDiscardsRest() {
        val sink = ShizukuLogsText.BoundedByteSink(5, keepTail = false)
        sink.append("abc".toByteArray())
        sink.append("defgh".toByteArray())
        assertEquals("abcde", String(sink.toByteArray()))
        assertTrue(sink.isTruncated)
        assertEquals(8L, sink.totalBytes)
    }

    @Test
    fun boundedSinkKeepsTailAcrossWraps() {
        val sink = ShizukuLogsText.BoundedByteSink(5, keepTail = true)
        sink.append("abc".toByteArray())
        assertFalse(sink.isTruncated)
        assertEquals("abc", String(sink.toByteArray()))
        sink.append("defg".toByteArray())
        assertEquals("cdefg", String(sink.toByteArray()))
        assertTrue(sink.isTruncated)
        sink.append("hi".toByteArray())
        assertEquals("efghi", String(sink.toByteArray()))
        assertEquals(9L, sink.totalBytes)
    }

    @Test
    fun boundedSinkHandlesZeroBudgetAndEmptyAppends() {
        val sink = ShizukuLogsText.BoundedByteSink(0, keepTail = true)
        sink.append(ByteArray(0))
        assertFalse(sink.isTruncated)
        sink.append("x".toByteArray())
        assertTrue(sink.isTruncated)
        assertEquals(0, sink.toByteArray().size)
    }

    // ── Logcat preparation ────────────────────────────────────────────────────

    @Test
    fun prepareLogcatLinesRedactsEveryLineAndStripsCrlf() {
        val raw = listOf(
            "12-30 05:25:04.000  1234  1234 I CastService: token=supersecret",
            "12-30 05:25:04.001  2000  2000 I AudioFlinger: Authorization: Bearer abc.def.ghi",
            "12-30 05:25:04.002  2000  2000 I SomeDaemon: normal line",
            "",
        ).joinToString("\r\n")
        val prepared = ShizukuLogsText.prepareLogcatLines(raw)
        assertEquals(3, prepared.lines.size)
        assertEquals(3, prepared.totalLines)
        assertEquals(0, prepared.droppedLines)
        val joined = prepared.lines.joinToString("\n")
        assertFalse(joined.contains("supersecret"))
        assertFalse(joined.contains("abc.def.ghi"))
        assertTrue(joined.contains("token=<redacted>"))
        assertTrue(joined.contains("Authorization: <redacted>"))
        assertTrue(joined.contains("SomeDaemon: normal line"))
    }

    @Test
    fun prepareLogcatLinesKeepsOnlyTailLines() {
        val raw = (0 until 25_005).joinToString("\n") { "12-30 05:25:04.000  1  1 I Tag: line-$it" }
        val prepared = ShizukuLogsText.prepareLogcatLines(raw)
        assertEquals(ShizukuLogsText.MAX_SYSTEM_LOG_LINES, prepared.lines.size)
        assertEquals(25_005, prepared.totalLines)
        assertEquals(25_005 - ShizukuLogsText.MAX_SYSTEM_LOG_LINES, prepared.droppedLines)
        assertTrue(prepared.lines.first().endsWith("line-1005"))
        assertTrue(prepared.lines.last().endsWith("line-25004"))
    }

    @Test
    fun prepareLogcatLinesHandlesEmptyOutput() {
        val prepared = ShizukuLogsText.prepareLogcatLines("")
        assertTrue(prepared.lines.isEmpty())
        assertEquals(0, prepared.totalLines)
        assertEquals(0, prepared.droppedLines)
    }

    // ── UTF-8 caps ────────────────────────────────────────────────────────────

    @Test
    fun utf8TruncationNeverSplitsCharactersAndRespectsBytes() {
        val text = "a\uD83D\uDE00b\u4E2Dc" // a + emoji(4B) + b + CJK(3B) + c
        assertEquals("a", ShizukuLogsText.truncateUtf8Prefix(text, 4))
        assertEquals("a\uD83D\uDE00", ShizukuLogsText.truncateUtf8Prefix(text, 5))
        assertEquals("c", ShizukuLogsText.truncateUtf8Suffix(text, 2))
        assertEquals("\u4E2Dc", ShizukuLogsText.truncateUtf8Suffix(text, 4))
        assertEquals(text, ShizukuLogsText.truncateUtf8Prefix(text, 100))
        assertEquals("", ShizukuLogsText.truncateUtf8Prefix(text, 0))
    }

    @Test
    fun capHeadTailKeepsBothEndsWithinTheByteBudget() {
        val text = "HEAD-" + "x".repeat(5_000) + "-TAIL"
        val capped = ShizukuLogsText.capHeadTailUtf8(text, 400)
        assertTrue(ShizukuLogsText.utf8Length(capped) <= 400)
        assertTrue(capped.startsWith("HEAD-"))
        assertTrue(capped.endsWith("-TAIL"))
        assertTrue(capped.contains("middle omitted"))
        assertEquals("short", ShizukuLogsText.capHeadTailUtf8("short", 400))
        assertEquals("", ShizukuLogsText.capHeadTailUtf8(text, 0))
    }

    @Test
    fun redactOutputPreservesLinesAndMasksSecrets() {
        val out = ShizukuLogsText.redactOutput("line1 token=abc\r\nline2\nline3 password=\"secret\"")
        assertEquals(
            "line1 token=<redacted>\nline2\nline3 password=<redacted>",
            out,
        )
    }

    // ── Failure detection ─────────────────────────────────────────────────────

    @Test
    fun commandFailureDetection() {
        assertTrue(ShizukuLogsText.looksLikeCommandFailure(1, "anything"))
        assertTrue(ShizukuLogsText.looksLikeCommandFailure(0, ""))
        assertTrue(ShizukuLogsText.looksLikeCommandFailure(0, "cmd: Unknown command: wifi"))
        assertTrue(ShizukuLogsText.looksLikeCommandFailure(0, "Can't find service: wifi"))
        assertTrue(ShizukuLogsText.looksLikeCommandFailure(0, "grep: usage: grep [-e] ..."))
        assertFalse(ShizukuLogsText.looksLikeCommandFailure(0, "[ro.build.version.sdk]: [36]"))
        assertFalse(ShizukuLogsText.looksLikeCommandFailure(0, "Wifi is enabled"))
    }

    // ── File builders ─────────────────────────────────────────────────────────

    @Test
    fun buildLogcatTextIncludesCommandCountsAndRedactsHeader() {
        val prepared = ShizukuLogsText.prepareLogcatLines(
            "12-30 05:25:04.000  2000  2000 I AudioFlinger: token=hidden\n" +
                "12-30 05:25:04.001  1234  1234 I CastService: own line",
        )
        val text = ShizukuLogsText.buildLogcatText(
            generatedAt = "2026-12-30 05:25:04 (UTC+00:00)",
            appInfo = "LG Power 1.48.0 token=leak",
            shizukuInfo = "API 13 · privilege ADB shell (uid 2000)",
            exec = ShizukuLogsText.LogcatExecInfo(
                command = "logcat -d -v threadtime -b main,system,crash -t 30000",
                fallbackUsed = true,
                fallbackNote = "primary failed; used fallback",
                exitCode = 0,
                timedOut = false,
                durationMs = 2_340L,
                error = null,
            ),
            prepared = prepared,
        )
        assertTrue(text.contains("LGPower system logcat — all processes (via Shizuku shell)"))
        assertTrue(text.contains("Command: logcat -d -v threadtime -b main,system,crash -t 30000"))
        assertTrue(text.contains("Fallback: primary failed; used fallback"))
        assertTrue(text.contains("Result: exit 0 · duration 2.34s"))
        assertTrue(text.contains("Lines: 2 shown of 2 captured"))
        assertTrue(text.contains("===== logcat (2 line(s)) ====="))
        assertTrue(text.contains("AudioFlinger: token=<redacted>"))
        assertFalse(text.contains("hidden"))
        assertFalse(text.contains("leak"))
        assertTrue(text.contains("token=<redacted>"))
    }

    @Test
    fun buildLogcatTextExplainsEmptyFailure() {
        val text = ShizukuLogsText.buildLogcatText(
            generatedAt = "now",
            appInfo = "app",
            shizukuInfo = "info",
            exec = ShizukuLogsText.LogcatExecInfo(
                command = "logcat -d -v threadtime -t 30000",
                fallbackUsed = false,
                fallbackNote = null,
                exitCode = null,
                timedOut = false,
                durationMs = 0L,
                error = "logcat: inaccessible",
            ),
            prepared = ShizukuLogsText.LogcatLines(emptyList(), 0, 0),
        )
        assertTrue(text.contains("Result: error: logcat: inaccessible"))
        assertTrue(text.contains("NOTE: no system logcat lines were captured"))
    }

    @Test
    fun buildDiagnosticsTextIncludesEchoStatusFallbackAndRedaction() {
        val outcomes = listOf(
            ShizukuLogsText.DiagnosticOutcome(
                title = "dumpsys media.codec",
                primaryCommand = "dumpsys media.codec",
                usedCommand = "dumpsys media.codec",
                exitCode = 0,
                timedOut = false,
                durationMs = 820L,
                output = "Codec list\ntoken=abc123\nAuthorization: Bearer swordfish",
                outputBytes = 99,
                truncatedByService = true,
                keepTail = false,
                fallbackUsed = false,
                fallbackNote = null,
                error = null,
                skippedReason = null,
                maxBytes = 350_000,
            ),
            ShizukuLogsText.DiagnosticOutcome(
                title = "dumpsys audio",
                primaryCommand = "dumpsys audio",
                usedCommand = "dumpsys audio",
                exitCode = null,
                timedOut = true,
                durationMs = 7_000L,
                output = "partial output",
                outputBytes = 14,
                truncatedByService = false,
                keepTail = false,
                fallbackUsed = false,
                fallbackNote = null,
                error = null,
                skippedReason = null,
                maxBytes = 250_000,
            ),
            ShizukuLogsText.DiagnosticOutcome(
                title = "getprop (ro.build*, ro.product*, ro.debuggable, …)",
                primaryCommand = "getprop | grep ...",
                usedCommand = "getprop ro.build.fingerprint; getprop ro.product.model",
                exitCode = 0,
                timedOut = false,
                durationMs = 120L,
                output = "fingerprint\nmodel",
                outputBytes = 16,
                truncatedByService = false,
                keepTail = false,
                fallbackUsed = true,
                fallbackNote = "primary `getprop | grep ...` failed (exit 1, no output); used fallback command",
                error = null,
                skippedReason = null,
                maxBytes = 64_000,
            ),
            ShizukuLogsText.DiagnosticOutcome(
                title = "ip -s link",
                primaryCommand = "ip -s link",
                usedCommand = "ip -s link",
                exitCode = null,
                timedOut = false,
                durationMs = 0L,
                output = "",
                outputBytes = 0,
                truncatedByService = false,
                keepTail = false,
                fallbackUsed = false,
                fallbackNote = null,
                error = null,
                skippedReason = "capture time budget reached",
                maxBytes = 64_000,
            ),
        )
        val text = ShizukuLogsText.buildDiagnosticsText(
            generatedAt = "2026-12-30 05:25:04 (UTC+00:00)",
            appInfo = "LG Power 1.48.0",
            shizukuInfo = "API 13 · privilege ADB shell (uid 2000)",
            outcomes = outcomes,
            elapsedMs = 8_500L,
        )
        assertTrue(text.contains("LGPower system diagnostics (read-only ADB shell commands via Shizuku)"))
        assertTrue(text.contains("===== [1/4] dumpsys media.codec ====="))
        assertTrue(text.contains("Command: dumpsys media.codec"))
        assertTrue(text.contains("Status: exit 0 · duration 0.82s · output 99 byte(s) (cap 350000 B, start kept)"))
        assertTrue(text.contains("NOTE: command output reached the 350000 byte cap; only the start was kept."))
        assertTrue(text.contains("Codec list"))
        assertTrue(text.contains("token=<redacted>"))
        assertTrue(text.contains("Authorization: <redacted>"))
        assertFalse(text.contains("abc123"))
        assertFalse(text.contains("swordfish"))
        assertTrue(text.contains("===== [2/4] dumpsys audio ====="))
        assertTrue(text.contains("Status: timed out after 7.00s"))
        assertTrue(text.contains("partial output"))
        assertTrue(text.contains("===== [3/4] getprop"))
        assertTrue(text.contains("Fallback: primary `getprop | grep ...` failed"))
        assertTrue(text.contains("Command: getprop ro.build.fingerprint; getprop ro.product.model"))
        assertTrue(text.contains("===== [4/4] ip -s link — SKIPPED ====="))
        assertTrue(text.contains("Skipped: capture time budget reached"))
        assertTrue(text.contains("steps: 4"))
    }

    @Test
    fun buildDiagnosticsTextHonoursWholeFileByteBudget() {
        val outcomes = (1..5).map { i ->
            ShizukuLogsText.DiagnosticOutcome(
                title = "command-$i",
                primaryCommand = "cmd-$i",
                usedCommand = "cmd-$i",
                exitCode = 0,
                timedOut = false,
                durationMs = 10L,
                output = ("line-$i " + "y".repeat(5_000)),
                outputBytes = 5_010,
                truncatedByService = false,
                keepTail = false,
                fallbackUsed = false,
                fallbackNote = null,
                error = null,
                skippedReason = null,
                maxBytes = 10_000,
            )
        }
        val budget = 2_500
        val text = ShizukuLogsText.buildDiagnosticsText(
            generatedAt = "now",
            appInfo = "app",
            shizukuInfo = "info",
            outcomes = outcomes,
            elapsedMs = 100L,
            maxBytes = budget,
        )
        assertTrue(
            "built ${ShizukuLogsText.utf8Length(text)} bytes > $budget",
            ShizukuLogsText.utf8Length(text) <= budget,
        )
        assertTrue(text.contains("output was capped/truncated") || text.contains("remaining diagnostics were omitted"))
        assertTrue(text.contains("LGPower system diagnostics"))
    }

    @Test
    fun buildDiagnosticsTextHandlesEmptyOutcomeList() {
        val text = ShizukuLogsText.buildDiagnosticsText(
            generatedAt = "now",
            appInfo = "app",
            shizukuInfo = "info",
            outcomes = emptyList(),
            elapsedMs = 0L,
        )
        assertTrue(text.contains("steps: 0"))
        assertTrue(ShizukuLogsText.utf8Length(text) <= ShizukuLogsText.MAX_DIAGNOSTICS_BYTES)
    }

    @Test
    fun buildNotCapturedTextStatesReasonAndOwnProcessFallback() {
        val text = ShizukuLogsText.buildNotCapturedText(
            kind = "system logcat (all processes via Shizuku)",
            generatedAt = "2026-12-30 05:25:04 (UTC+00:00)",
            appInfo = "LG Power 1.48.0",
            reason = "Shizuku isn't running.",
        )
        assertTrue(text.contains("NOT CAPTURED"))
        assertTrue(text.contains("Reason: Shizuku isn't running."))
        assertTrue(text.contains("logs/all-logcat.txt"))
    }

    @Test
    fun countLinesMatchesTextShape() {
        assertEquals(0, ShizukuLogsText.countLines(""))
        assertEquals(1, ShizukuLogsText.countLines("a"))
        assertEquals(1, ShizukuLogsText.countLines("a\n"))
        assertEquals(2, ShizukuLogsText.countLines("a\nb"))
        assertEquals(2, ShizukuLogsText.countLines("a\nb\n"))
        assertNotNull(ShizukuLogsText.fmtSeconds(1_500L))
        assertEquals("1.50s", ShizukuLogsText.fmtSeconds(1_500L))
    }
}
