package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * JVM checks for the standalone TV-access flow: per-install key generation/public-key
 * formatting and validation, per-install-only candidate ordering, key-source reporting in
 * status/diagnostics, the in-app setup guide text, and recovery advice when the per-install
 * key is unavailable. No network or Android framework is used here.
 */
class TvAccessKeyTest {

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private fun sshString(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = bytes.size
        out.write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun sshBlob(vararg fields: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fields.forEach { out.write(sshString(it)) }
        return out.toByteArray()
    }

    private fun syntheticRsaBlob(): ByteArray = sshBlob(
        "ssh-rsa".toByteArray(Charsets.US_ASCII),
        byteArrayOf(1, 0, 1),
        ByteArray(256) { 0x5A },
    )

    // ── Generated key + public-key formatting ─────────────────────────────────

    @Test
    fun perInstallKeyGenerationProducesAUsableOpenSshKeyAndCommand() {
        val key = TvDiagnostics.generateAccessKey()
        assertEquals(TvLogText.KeySource.PER_INSTALL, key.source)
        assertEquals(2048, TvDiagnostics.TV_ACCESS_KEY_BITS)
        assertNull("generated private key must load in JSch", TvDiagnostics.validateKeyBytes(key.privateKey))
        assertTrue("private key bytes should be substantial", key.privateKey.size > 1_000)

        val line = key.publicKeyLine
        assertTrue("public line should start with ssh-rsa: $line", line.startsWith("ssh-rsa "))
        assertTrue("public line should carry the per-install comment", line.endsWith(" ${TvLogText.PER_INSTALL_KEY_COMMENT}"))
        assertFalse("public line must be a single line", line.contains('\n') || line.contains('\r'))
        assertTrue("public line must validate", TvLogText.isValidPublicKeyLine(line))
        assertEquals(
            "the public key must be derivable from the persisted private key",
            line,
            TvDiagnostics.derivePublicKeyLine(key.privateKey, TvLogText.PER_INSTALL_KEY_COMMENT),
        )

        val command = TvLogText.authorizedKeysAppendCommand(line)
        assertEquals("echo '$line' >> /home/root/.ssh/authorized_keys", command)
        assertEquals(
            "mkdir -p /home/root/.ssh && chmod 700 /home/root/.ssh",
            TvLogText.authorizedKeysDirCommand(),
        )
        assertTrue("public line must be safe as a shell single-quoted argument", !line.contains('\''))
    }

    @Test
    fun publicKeyFormattingAndValidationRejectMalformedOrUnsafeLines() {
        val blob = syntheticRsaBlob()
        val line = TvLogText.formatPublicKeyLine("ssh-rsa", blob, TvLogText.PER_INSTALL_KEY_COMMENT)
        assertTrue(TvLogText.isValidPublicKeyLine(line))
        assertEquals("ssh-rsa ${java.util.Base64.getEncoder().encodeToString(blob)} lgpower-app@android", line)
        val noComment = TvLogText.formatPublicKeyLine("ssh-rsa", blob, "   ")
        assertTrue(TvLogText.isValidPublicKeyLine(noComment))
        assertFalse("empty comment must not leave a trailing space", noComment.endsWith(" "))

        // Other OpenSSH key types with the right field count also validate.
        val ed = TvLogText.formatPublicKeyLine("ssh-ed25519", sshBlob("ssh-ed25519".toByteArray(), ByteArray(32) { 7 }), "phone")
        assertTrue(TvLogText.isValidPublicKeyLine(ed))

        val invalid = listOf(
            "",
            "   ",
            "ssh-rsa",
            "ssh-rsa not-base64!!",
            "ssh-foo ${java.util.Base64.getEncoder().encodeToString(blob)}",
            "ssh-ed25519 ${java.util.Base64.getEncoder().encodeToString(blob)} wrong-type",
            "ssh-rsa ${java.util.Base64.getEncoder().encodeToString(blob)} comment\nssh-rsa AAAA evil",
            "ssh-rsa ${java.util.Base64.getEncoder().encodeToString(blob)} comment' ; rm -rf /",
            "ssh-rsa ${java.util.Base64.getEncoder().encodeToString(blob)}\u0000comment",
        )
        invalid.forEach { bad ->
            assertFalse("must reject: $bad", TvLogText.isValidPublicKeyLine(bad))
            assertNull("must not build a command for: $bad", TvLogText.authorizedKeysAppendCommand(bad))
        }

        // Safe command quoting/path checks.
        assertNull(TvLogText.authorizedKeysAppendCommand(line, "/home/root/.ssh/authorized_keys; rm -rf /"))
        assertNull(TvLogText.authorizedKeysAppendCommand(line, "relative/authorized_keys"))
        assertNull(TvLogText.authorizedKeysAppendCommand(line, "/home/root/.ssh/authorized keys"))
        assertNull(TvLogText.authorizedKeysDirCommand("relative/authorized_keys"))
        assertNull(TvLogText.authorizedKeysDirCommand("/home/root/.ssh/authorized_keys;rm"))
    }

    // ── Key source / candidate ordering ───────────────────────────────────────

    @Test
    fun perInstallIsTheOnlyRootKeySource() {
        assertEquals(listOf(TvLogText.KeySource.PER_INSTALL), TvLogText.KeySource.entries)
        assertEquals(listOf(TvLogText.KeySource.PER_INSTALL), TvLogText.KeySource.PREFERRED_ORDER)
        assertEquals(
            listOf(TvLogText.KeySource.PER_INSTALL),
            TvLogText.orderKeySources(perInstallAvailable = true),
        )
        assertTrue(TvLogText.orderKeySources(perInstallAvailable = false).isEmpty())

        assertEquals("lgpower-app@android", TvLogText.PER_INSTALL_KEY_COMMENT)
        assertEquals(TvLogText.PER_INSTALL_KEY_COMMENT, TvLogText.KeySource.PER_INSTALL.publicKeyComment)
        assertTrue(TvLogText.KeySource.PER_INSTALL.shortLabel.contains("per-install"))
        assertTrue(TvLogText.KeySource.PER_INSTALL.displayName.contains("per-install"))
        assertTrue(TvLogText.KeySource.PER_INSTALL.authLabel.contains("per-install"))
    }

    @Test
    fun credentialPlanTriesPerInstallKeyBeforeDeveloperModePassword() {
        val both = TvLogText.planCredentials(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            savedPassword = "dev-pass-123",
            keySources = listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertNull(both.skipReason)
        assertEquals(
            listOf(
                TvLogText.TvCredentials("root", 22, TvLogText.AuthMode.KEY, TvLogText.KeySource.PER_INSTALL),
                TvLogText.TvCredentials("prisoner", 9922, TvLogText.AuthMode.PASSWORD),
            ),
            both.candidates,
        )
        assertFalse(both.keyUnavailable)

        // Port 22 open but no key usable: password still works when saved.
        val noKeysWithPassword = TvLogText.planCredentials(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            savedPassword = "dev-pass-123",
            keySources = emptyList(),
            keyLoadError = "per-install key: boom",
        )
        assertEquals(
            listOf(TvLogText.TvCredentials("prisoner", 9922, TvLogText.AuthMode.PASSWORD)),
            noKeysWithPassword.candidates,
        )
        assertNull(noKeysWithPassword.skipReason)

        // Port 22 open, no key and no password: the skip reason names the per-install key error.
        val noKeysNoPassword = TvLogText.planCredentials(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = false,
            savedPassword = "",
            keySources = emptyList(),
            keyLoadError = "per-install key: boom",
        )
        assertTrue(noKeysNoPassword.candidates.isEmpty())
        assertTrue(noKeysNoPassword.keyUnavailable)
        assertTrue(noKeysNoPassword.skipReason!!.contains("LGPower root key is unavailable"))
        assertTrue(noKeysNoPassword.skipReason!!.contains("per-install key: boom"))
        assertTrue(noKeysNoPassword.skipReason!!.contains("Developer Mode SSH (9922) is closed"))
    }

    @Test
    fun keyAttemptSummaryReportsWinnerOrRejections() {
        assertNull(TvLogText.summarizeKeyAttempts(emptyList()).winner)
        assertFalse(TvLogText.summarizeKeyAttempts(emptyList()).keyRejected)

        val winner = TvLogText.summarizeKeyAttempts(
            listOf(TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, connected = true)),
        )
        assertEquals(TvLogText.KeySource.PER_INSTALL, winner.winner)
        assertFalse(winner.keyRejected)
        assertNull(winner.keyError)

        val rejected = TvLogText.summarizeKeyAttempts(
            listOf(TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, rejected = true)),
        )
        assertNull(rejected.winner)
        assertTrue(rejected.keyRejected)
        assertEquals("key rejected", rejected.keyError)

        val failed = TvLogText.summarizeKeyAttempts(
            listOf(TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, detail = "connect timed out")),
        )
        assertNull(failed.winner)
        assertFalse(failed.keyRejected)
        assertEquals("per-install key: failed: connect timed out", failed.keyError)

        val redacted = TvLogText.KeyAttempt(
            TvLogText.KeySource.PER_INSTALL,
            detail = "password=hunter2",
        ).outcomeText
        assertTrue("attempt detail must be redacted: $redacted", redacted.contains("<redacted>"))
        assertFalse("attempt detail must not leak secrets: $redacted", redacted.contains("hunter2"))
    }

    // ── Key source reporting in status/diagnostics ────────────────────────────

    @Test
    fun statusAndDetailLinesReportThePerInstallKeySource() {
        val perInstall = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            keySource = TvLogText.KeySource.PER_INSTALL,
            keyAttempts = listOf(
                TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, connected = true),
            ),
            devModeFlag = true,
        )
        assertEquals(
            "TV access: root SSH (22) ready (per-install key) · Developer Mode flag on · SSH 9922 closed",
            perInstall.status,
        )
        val perInstallDetails = TvLogText.detailLines(perInstall).joinToString("\n")
        assertTrue(
            perInstallDetails.contains(
                "Root SSH key source: per-install key (generated on this phone) (public key comment lgpower-app@android)",
            ),
        )
        assertTrue(perInstallDetails.contains("Root SSH key attempts: per-install key: connected"))

        // Non-ready states keep the help hint so the status line stays tappable for setup.
        val unreachable = TvLogText.Detection(tvIp = "192.0.2.15")
        assertEquals(
            "TV access: unreachable (root SSH 22 closed, Developer Mode SSH 9922 closed) · tap for setup help",
            TvLogText.uiStatus(unreachable, hasSavedPassword = false),
        )
        assertEquals(
            "TV access: no TV IP saved · tap for setup help",
            TvLogText.uiStatus(TvLogText.Detection(tvIp = ""), hasSavedPassword = false),
        )
        val rejected = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            keyRejected = true,
            keyError = "key rejected",
            keyAttempts = listOf(
                TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, rejected = true),
            ),
        )
        assertTrue(TvLogText.uiStatus(rejected, hasSavedPassword = false).endsWith(" · tap for setup help"))
    }

    @Test
    fun diagnosticsAndLogFilesIncludeTheKeySourceAndCleanupLines() {
        val session = TvLogText.SessionInfo(
            user = "root",
            port = 22,
            auth = TvLogText.KeySource.PER_INSTALL.authLabel,
            uid = 0,
            idOutput = "uid=0(root)",
            keySource = TvLogText.KeySource.PER_INSTALL,
        )
        val detection = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            keySource = TvLogText.KeySource.PER_INSTALL,
            keyAttempts = listOf(
                TvLogText.KeyAttempt(TvLogText.KeySource.PER_INSTALL, connected = true),
            ),
        )
        val diagnostics = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                detection = detection,
                session = session,
                attempts = listOf("root@192.0.2.15:22 (${TvLogText.KeySource.PER_INSTALL.authLabel}): connected"),
                outcomes = emptyList(),
                legacyLineCount = 1,
                messagesLineCount = 1,
                legacyFileIncluded = true,
                messagesFileIncluded = true,
                warnings = emptyList(),
                notes = emptyList(),
                logsCleared = true,
                clearLogsNote = TvLogText.CLEAR_TV_LOGS_DONE_NOTE,
            ),
        )
        assertTrue(diagnostics.contains("Detection: TV access: root SSH (22) ready (per-install key)"))
        assertTrue(diagnostics.contains("Capture session: root@192.0.2.15:22 (LGPower root SSH key (per-install), uid=0)"))
        assertTrue(diagnostics.contains("Root SSH key source: per-install key (generated on this phone)"))
        assertTrue(diagnostics.contains("Root SSH key attempts: per-install key: connected"))
        assertTrue(diagnostics.contains("(LGPower root SSH key (per-install)): connected"))
        assertTrue(
            diagnostics.contains(
                "TV log cleanup: cleared on TV (${TvLogText.CLEAR_TV_LOGS_DONE_NOTE})",
            ),
        )

        val logText = TvLogText.buildLogFileText(
            TvLogText.LogFileInfo(
                title = "TV legacy log",
                fileLabel = "logs/tv-legacy-log.txt",
                primarySource = TvLogText.PATH_LEGACY_LOG,
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                session = session,
                combined = TvLogText.combineLogSections(emptyList(), 10, 10),
                capsSummary = "cap",
            ),
        )
        assertTrue(logText.contains("Key source: per-install key (generated on this phone) (public key comment lgpower-app@android)"))
        assertTrue(logText.contains("Access: root@192.0.2.15:22 (LGPower root SSH key (per-install), uid=0)"))
        assertTrue(logText.contains("plus optional post-fetch TV log cleanup on rooted TVs when enabled"))
    }

    // ── Setup guide text ──────────────────────────────────────────────────────

    private val samplePublicKey: String =
        TvLogText.formatPublicKeyLine("ssh-rsa", syntheticRsaBlob(), TvLogText.PER_INSTALL_KEY_COMMENT)

    @Test
    fun setupGuideExplainsNoSetupDevModeRootAndNoSshPaths() {
        val guide = TvLogText.buildSetupGuide(
            TvLogText.SetupGuideInput(
                tvIp = "192.0.2.15",
                detection = TvLogText.Detection(
                    tvIp = "192.0.2.15",
                    port22Open = true,
                    keyRejected = true,
                ),
                publicKeyLine = samplePublicKey,
                keySource = TvLogText.KeySource.PER_INSTALL,
                hasSavedPassword = false,
            ),
        )
        // What works with no TV-side setup at all.
        assertTrue(guide.contains("Saved TV: 192.0.2.15"))
        assertTrue(guide.contains("Detected: TV access: root SSH (22) reachable, key rejected"))
        assertTrue(guide.contains("These work with no TV-side setup at all"))
        assertTrue(guide.contains("Remote control"))
        assertTrue(guide.contains("AirPlay, Chromecast (built-in) or LG Cast / Screen Share"))
        assertTrue(guide.contains("App-side logs and diagnostics in Share ZIP"))
        assertTrue(guide.contains("TV status via the paired remote"))
        assertTrue(guide.contains("They need SSH on the TV"))
        assertTrue(guide.contains("Without either, TV logs cannot be read"))

        // Path A: LG Developer Mode, no root, never clears TV logs.
        assertTrue(guide.contains("PATH A — Developer Mode (recommended; no root)"))
        assertTrue(guide.contains("LG Content Store"))
        assertTrue(guide.contains("Sign in with an LG account"))
        assertTrue(guide.contains("the TV restarts"))
        assertTrue(guide.contains("passphrase"))
        assertTrue(guide.contains("user \"prisoner\" on SSH port 9922 and only reads logs"))
        assertTrue(guide.contains("never clears them"))
        assertTrue(guide.contains("cannot enable it from the phone"))
        assertTrue(guide.contains("expire"))

        // Path B: rooted TV, per-install public key + command + automatic clearing + limits.
        assertTrue(guide.contains("PATH B — Rooted TV (root SSH on port 22)"))
        assertTrue(guide.contains("per-install key (generated on this phone)"))
        assertTrue(guide.contains(samplePublicKey))
        assertTrue(guide.contains("echo '$samplePublicKey' >> /home/root/.ssh/authorized_keys"))
        assertTrue(guide.contains("cannot root the TV, enable SSH, or add the key remotely"))
        assertTrue(guide.contains("the phone cannot do it for you"))
        assertTrue(guide.contains("This per-install key is the only root SSH key LGPower uses"))
        assertTrue(guide.contains("tv_access_id_rsa"))
        assertTrue(guide.contains("never written to logs or the ZIP"))
        assertTrue(guide.contains("Automatic clearing"))
        assertTrue(guide.contains("\"Clear TV logs after fetching\" is on (default) and root SSH is used"))
        assertTrue(guide.contains("truncates /var/log/legacy-log and /var/log/messages and removes their rotated files"))
        assertTrue(guide.contains("after a successful non-empty fetch, in the same SSH session"))
        assertTrue(guide.contains("It writes nothing else on the TV"))

        // Path C: no SSH.
        assertTrue(guide.contains("PATH C — No SSH on the TV"))
        assertTrue(guide.contains("TV logs cannot be read"))
        assertTrue(guide.contains("Leave the \"TV logs\" toggle off"))
        assertTrue(guide.contains("casting and app-side logs/diagnostics still work"))

        // Security/privacy.
        assertTrue(guide.contains("never leaves this phone"))
        assertTrue(guide.contains("never included in logs or the ZIP"))
        assertTrue(guide.contains("Revoke access"))
        assertTrue(guide.contains("lgpower-app@android"))
        assertTrue(guide.contains("touches only /var/log/legacy-log, /var/log/messages and their rotated files"))
        assertTrue(guide.contains("nothing else on the TV is written"))
        assertTrue(guide.contains("review files before sharing"))
    }

    @Test
    fun setupGuideShowsRecoveryWhenPerInstallKeyIsUnavailable() {
        val noKeyGuide = TvLogText.buildSetupGuide(
            TvLogText.SetupGuideInput(
                tvIp = "",
                publicKeyLine = null,
                keySource = null,
                keyError = "per-install key: disk full",
            ),
        )
        assertTrue(noKeyGuide.contains("Saved TV: none yet — pair your TV in Setup first"))
        assertTrue(noKeyGuide.contains("No TV access key is available on this phone right now"))
        assertTrue(noKeyGuide.contains("per-install key: disk full"))
        assertTrue(noKeyGuide.contains("Root SSH (Path B) cannot be used until the per-install key is generated and stored again"))
        assertTrue(noKeyGuide.contains("Recovery: ${TvLogText.KEY_RECOVERY_HINT}."))
        assertTrue(noKeyGuide.contains("clear app data"))
        assertTrue(noKeyGuide.contains("PATH A — Developer Mode (recommended; no root)"))
        assertFalse(noKeyGuide.contains("echo 'ssh-rsa"))
        assertTrue(noKeyGuide.contains("No TV access key"))

        // Recovery advice embedded by ensureAccessKey is not duplicated in the guide.
        val recoveryGuide = TvLogText.buildSetupGuide(
            TvLogText.SetupGuideInput(
                tvIp = "",
                publicKeyLine = null,
                keySource = null,
                keyError = "per-install key unavailable: disk full. Recovery: ${TvLogText.KEY_RECOVERY_HINT}.",
            ),
        )
        assertEquals(
            1,
            Regex("Recovery:").findAll(recoveryGuide).count(),
        )
        assertTrue(recoveryGuide.contains("disk full"))

        // A key that was replaced after corruption still guides Path B normally.
        val replacedGuide = TvLogText.buildSetupGuide(
            TvLogText.SetupGuideInput(
                tvIp = "192.0.2.15",
                publicKeyLine = samplePublicKey,
                keySource = TvLogText.KeySource.PER_INSTALL,
                keyError = "stored per-install key was unusable (bad); generated a replacement",
            ),
        )
        assertTrue(replacedGuide.contains("LGPower generated this phone's own per-install key"))
        assertTrue(replacedGuide.contains(samplePublicKey))
        assertTrue(replacedGuide.contains("echo '$samplePublicKey' >> /home/root/.ssh/authorized_keys"))
        assertTrue(replacedGuide.contains("Automatic clearing"))
    }

    @Test
    fun setupGuideNeverClaimsTvLogsWorkWithoutTvSsh() {
        val guide = TvLogText.buildSetupGuide(TvLogText.SetupGuideInput(tvIp = "192.0.2.15"))
        assertTrue(guide.contains("TV logs only add the TV's own /var/log/legacy-log + /var/log/messages"))
        assertTrue(guide.contains("They need SSH on the TV — Developer Mode (Path A) or root (Path B)"))
        assertFalse(guide.contains("TV logs need no root or ADB"))
        assertFalse(guide.contains("TV logs need no TV setup"))
        assertFalse("guide must not include a Dev Mode password", guide.contains("password="))
    }
}
