package com.nic.lgpower

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket

/**
 * JVM-side checks for the TV transport. Normal tests do not touch the network and do not
 * require any repository key (they generate a per-install key in memory or exercise local
 * loopback/no-IP paths). Live tests against a real TV are skipped unless all of these are set:
 * `LG_LIVE_TEST=1`, `LG_LIVE_TV_IP=<tv-ip>` and `LG_TV_TEST_KEY=<path-to-private-key>` where
 * the key file is an external RSA private key authorized on that TV (for example a copy of
 * the phone's `tv_access_id_rsa`). There is no default TV IP and no repository key. The live
 * fetch test is read-only; the clearing live test additionally requires `LG_LIVE_CLEAR_LOGS=1`
 * because it truncates/removes the TV's legacy-log/messages files.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class TvDiagnosticsTest {

    private fun assumeLive(): Pair<String, ByteArray> {
        assumeTrue("Set LG_LIVE_TEST=1 to run against the real TV", System.getenv("LG_LIVE_TEST") == "1")
        val host = System.getenv("LG_LIVE_TV_IP")?.trim().orEmpty()
        assumeTrue("Set LG_LIVE_TV_IP to the TV's IP for live tests", host.isNotEmpty())
        val keyPath = System.getenv("LG_TV_TEST_KEY")?.trim().orEmpty()
        assumeTrue("Set LG_TV_TEST_KEY to an external private key authorized on the TV", keyPath.isNotEmpty())
        val file = File(keyPath)
        assumeTrue("LG_TV_TEST_KEY file not found: $keyPath", file.isFile)
        val bytes = runCatching { file.readBytes() }.getOrNull()
        assumeTrue("LG_TV_TEST_KEY is unreadable or empty: $keyPath", bytes != null && bytes.isNotEmpty())
        val validationError = TvDiagnostics.validateKeyBytes(bytes!!)
        assumeTrue("LG_TV_TEST_KEY is not a usable private key: $validationError", validationError == null)
        return host to bytes
    }

    // ── Non-live checks ───────────────────────────────────────────────────────

    @Test
    fun generatedPerInstallKeyIsUsableAndNoRepositoryKeyIsNeeded() {
        val key = TvDiagnostics.generateAccessKey()
        assertNull("generated key must load in JSch", TvDiagnostics.validateKeyBytes(key.privateKey))
        val line = key.publicKeyLine
        assertTrue(line.startsWith("ssh-rsa "))
        assertTrue(line.endsWith(" ${TvLogText.PER_INSTALL_KEY_COMMENT}"))
        assertTrue(TvLogText.isValidPublicKeyLine(line))
        assertEquals(line, TvDiagnostics.derivePublicKeyLine(key.privateKey, TvLogText.PER_INSTALL_KEY_COMMENT))

        // Broken or empty key material is reported, never thrown.
        assertNotNull(TvDiagnostics.validateKeyBytes("not a key".toByteArray()))
        assertNotNull(TvDiagnostics.validateKeyBytes(ByteArray(0)))
    }

    @Test
    fun probePortDetectsOpenAndClosedLocalPorts() {
        val port: Int
        ServerSocket(0).use { server ->
            port = server.localPort
            assertTrue(TvDiagnostics.probePort("127.0.0.1", port, 500))
        }
        // The listener is closed again; probing must fail quickly and not hang or throw.
        val started = System.currentTimeMillis()
        assertFalse(TvDiagnostics.probePort("127.0.0.1", port, 500))
        assertTrue(System.currentTimeMillis() - started < 1_500)
    }

    @Test
    fun detectWithoutTvIpReportsNoTvSavedWithoutTouchingTheNetwork() {
        val detection = TvDiagnostics.detectForTest("   ", keyBytes = null)
        assertEquals("TV access: no TV IP saved", detection.status)
        assertFalse(detection.reachable)
        assertFalse(detection.rootAuth)
        assertEquals("no TV IP is saved", detection.note)

        // An externally supplied key is accepted as the per-install source without any repo key.
        val generated = TvDiagnostics.generateAccessKey()
        val withKey = TvDiagnostics.detectForTest("   ", generated.privateKey)
        assertEquals("TV access: no TV IP saved", withKey.status)
    }

    @Test
    fun captureWithoutTvIpReportsNoCaptureAndNeverClears() {
        val capture = TvDiagnostics.captureForTest("   ", keyBytes = null)
        assertTrue(capture.enabled)
        assertFalse(capture.active)
        assertNull(capture.legacyLogText)
        assertNull(capture.messagesText)
        assertTrue(capture.mergeLines.isEmpty())
        assertFalse(capture.logsCleared)
        assertEquals("TV logs were not captured", capture.clearLogsNote)
        assertTrue(capture.note.startsWith("not captured: no TV IP is saved"))
        assertTrue(capture.warnings.any { it.contains("were not captured") })
        val diagnostics = capture.diagnosticsText!!
        assertTrue(diagnostics.contains("TV logs not captured"))
        assertTrue(diagnostics.contains("TV log cleanup: not cleared (TV logs were not captured)"))
    }

    @Test
    fun clearAfterFetchPreferenceKeyIsStable() {
        assertEquals("tv_clear_after_fetch", TvDiagnostics.PREF_TV_CLEAR_AFTER_FETCH)
        assertEquals("tv_logs_enabled", TvDiagnostics.PREF_TV_LOGS_ENABLED)
    }

    // ── Live checks (LG_LIVE_TEST=1 + LG_LIVE_TV_IP + LG_TV_TEST_KEY) ─────────

    @Test
    fun liveDetectReportsRootSshHomebrewAndDeveloperModeFlag() {
        val (host, keyBytes) = assumeLive()
        val detection = TvDiagnostics.detectForTest(host, keyBytes)
        assertTrue("root SSH port 22 should be open on $host: ${detection.status}", detection.port22Open)
        assertTrue("root key auth should succeed: ${detection.status}", detection.rootAuth)
        assertTrue("root key auth should succeed: ${detection.status}", detection.sshAuth)
        assertEquals(0, detection.uid)
        assertEquals(TvLogText.KeySource.PER_INSTALL, detection.keySource)
        assertEquals(true, detection.devModeFlag)
        assertEquals(true, detection.homebrew)
        assertTrue("listening SSH ports should include 22: ${detection.listeningSshPorts}", detection.listeningSshPorts.contains(22))
        assertNotNull("uname should be collected", detection.uname)
        assertNotNull("uptime should be collected", detection.uptime)
        assertNotNull("legacy-log size should be collected", detection.legacyLogBytes)
        assertNotNull("messages size should be collected", detection.messagesBytes)
        assertFalse(detection.keyRejected)
        assertFalse(detection.keyUnavailable)
        assertTrue(detection.status.startsWith("TV access: root SSH (22) ready"))
        assertTrue("detection must stay bounded: ${detection.durationMs} ms", detection.durationMs < 5_000)
    }

    @Test
    fun liveCaptureFetchesLegacyLogMessagesAndDiagnosticsReadOnly() {
        val (host, keyBytes) = assumeLive()
        val capture = TvDiagnostics.captureForTest(host, "LIVE TEST TV", keyBytes)
        assertTrue(capture.enabled)
        assertTrue("capture should connect: ${capture.note} / ${capture.warnings}", capture.active)
        val detection = capture.detection
        assertNotNull(detection)
        assertTrue(detection!!.rootAuth)
        assertEquals(0, detection.uid)
        assertEquals(TvLogText.KeySource.PER_INSTALL, detection.keySource)
        assertNotNull("tv-diagnostics.txt must be produced", capture.diagnosticsText)
        assertNotNull("tv-legacy-log.txt should have lines", capture.legacyLogText)
        assertNotNull("tv-messages.txt should have lines", capture.messagesText)
        assertTrue("legacy-log line count: ${capture.legacyLineCount}", capture.legacyLineCount > 0)
        assertTrue("messages line count: ${capture.messagesLineCount}", capture.messagesLineCount > 0)
        assertTrue("merge lines: ${capture.mergeLines.size}", capture.mergeLines.isNotEmpty())

        // Default live test path is read-only: clearing is off for captureForTest unless asked.
        assertFalse("captureForTest must not clear by default", capture.logsCleared)
        assertEquals("clearing is turned off", capture.clearLogsNote)
        assertTrue(capture.note.contains("TV logs not cleared (clearing is turned off)"))

        val legacy = capture.legacyLogText!!
        if (detection.legacyRotatedBytes != null) {
            assertTrue(legacy.contains("===== rotated file: /var/log/legacy-log.0.gz"))
        }
        assertTrue(legacy.contains("===== current log: /var/log/legacy-log"))
        assertTrue(legacy.contains("Lines: "))
        assertTrue(legacy.contains("Access: root@$host:22 (LGPower root SSH key (per-install), uid=0)"))
        assertTrue("legacy file must respect the combined cap", legacy.length <= TvLogText.MAX_LEGACY_TOTAL_CHARS + 10_000)
        val messages = capture.messagesText!!
        assertTrue(messages.contains("===== current log: /var/log/messages"))
        assertTrue(messages.contains("Lines: "))
        assertTrue(messages.length <= TvLogText.MAX_MESSAGES_TOTAL_CHARS + 10_000)

        val diagnostics = capture.diagnosticsText!!
        assertTrue(diagnostics.contains("Status: TV logs captured"))
        assertTrue(diagnostics.contains("Root SSH key source: per-install key (generated on this phone) (public key comment lgpower-app@android)"))
        assertTrue(diagnostics.contains("TV log cleanup: not cleared (clearing is turned off)"))
        assertTrue(diagnostics.contains("[SKIPPED] Clear fetched TV logs (root only)"))
        assertTrue(diagnostics.contains("===== TV log cleanup (root only) ====="))
        assertTrue(diagnostics.contains("(skipped: clearing is turned off)"))
        assertTrue(diagnostics.contains("Detection details"))
        assertTrue(diagnostics.contains("Command results"))
        assertTrue(diagnostics.contains("===== Identity (id) ====="))
        assertTrue(diagnostics.contains("uid=0(root)"))
        assertTrue(diagnostics.contains("===== /var/log listing and sizes ====="))

        // Sanitised/redacted merged lines: no NUL, ANSI escapes or control chars.
        capture.mergeLines.forEach { line ->
            assertFalse("NUL in merged TV line", line.contains('\u0000'))
            assertFalse("ANSI escape in merged TV line", line.contains('\u001B'))
            assertFalse("CR in merged TV line", line.contains('\r'))
        }
        assertEquals(true, capture.session?.startsWith("root@$host:22"))
        assertTrue(capture.note.contains("legacy-log"))
        assertTrue(
            "capture warnings should not claim the capture failed: ${capture.warnings}",
            capture.warnings.none { it.contains("were not captured") },
        )
    }

    @Test
    fun liveWrongKeyIsRejectedAndCaptureSkipsWithAReason() {
        val (host, _) = assumeLive()
        val jsch = JSch()
        val pair = KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
        val out = ByteArrayOutputStream()
        pair.writePrivateKey(out)
        val wrongKey = out.toByteArray()

        val detection = TvDiagnostics.detectForTest(host, wrongKey)
        assertTrue("port 22 should be open: ${detection.status}", detection.port22Open)
        assertTrue("a different key must be rejected: ${detection.status}", detection.keyRejected)
        assertFalse(detection.rootAuth)
        assertFalse(detection.sshAuth)
        assertTrue(detection.status.contains("key rejected"))

        val capture = TvDiagnostics.captureForTest(host, "LIVE TEST TV", wrongKey)
        assertTrue(capture.enabled)
        assertFalse("wrong key must not become active capture", capture.active)
        assertNull(capture.legacyLogText)
        assertNull(capture.messagesText)
        assertFalse(capture.logsCleared)
        assertEquals("TV logs were not captured", capture.clearLogsNote)
        assertNotNull(capture.diagnosticsText)
        assertTrue(capture.diagnosticsText!!.contains("Status: TV logs not captured"))
        assertTrue(capture.diagnosticsText!!.contains("TV log cleanup: not cleared (TV logs were not captured)"))
        assertTrue(capture.diagnosticsText!!.contains("root SSH (22) failed (key rejected)"))
        assertTrue(capture.warnings.any { it.contains("were not captured") })
        assertTrue(capture.note.contains("root SSH (22)"))
        assertTrue(capture.mergeLines.isEmpty())
    }

    @Test
    fun liveCaptureWithClearingClearsFetchedTvLogsWhenEnabled() {
        val (host, keyBytes) = assumeLive()
        assumeTrue(
            "Set LG_LIVE_CLEAR_LOGS=1 to run the live TV log cleanup check (it truncates TV logs)",
            System.getenv("LG_LIVE_CLEAR_LOGS") == "1",
        )
        val capture = TvDiagnostics.captureForTest(host, "LIVE TEST TV", keyBytes, clearAfterFetch = true)
        assertTrue(capture.enabled)
        assertTrue("capture should connect: ${capture.note} / ${capture.warnings}", capture.active)
        assertEquals(0, capture.detection?.uid)
        assertTrue("cleanup should run on rooted TV with fetched logs: ${capture.clearLogsNote}", capture.logsCleared)
        assertEquals(TvLogText.CLEAR_TV_LOGS_DONE_NOTE, capture.clearLogsNote)
        assertTrue(capture.note.endsWith("; TV logs cleared on TV"))
        val diagnostics = capture.diagnosticsText!!
        assertTrue(
            diagnostics.contains("TV log cleanup: cleared on TV (${TvLogText.CLEAR_TV_LOGS_DONE_NOTE})"),
        )
        assertTrue(diagnostics.contains("[OK] Clear fetched TV logs (root only)"))
        assertTrue(diagnostics.contains("===== TV log cleanup (root only) ====="))
        assertTrue(diagnostics.contains(TvLogText.CLEAR_TV_LOGS_MARKER))
        assertTrue(capture.warnings.none { it.contains("could not be cleared") })
    }
}
