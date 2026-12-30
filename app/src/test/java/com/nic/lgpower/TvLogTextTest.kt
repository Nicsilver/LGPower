package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLogTextTest {

    // ── Command plan and budgets ──────────────────────────────────────────────

    @Test
    fun capturePlanCoversCurrentAndRotatedTvLogsWithHardBounds() {
        val commands = TvLogText.CAPTURE_COMMANDS
        val ids = commands.map { it.id }
        assertTrue(ids.containsAll(TvLogText.LEGACY_SECTION_IDS))
        assertTrue(ids.containsAll(TvLogText.MESSAGES_SECTION_IDS))
        assertTrue(ids.contains(TvLogText.ID_DMESG))

        val byId = commands.associateBy { it.id }
        assertTrue(byId.getValue(TvLogText.ID_LEGACY_CURRENT).command.contains("tail -c 2500000 /var/log/legacy-log"))
        assertTrue(
            byId.getValue(TvLogText.ID_LEGACY_ROTATED0).command
                .contains("zcat /var/log/legacy-log.0.gz 2>/dev/null | tail -c 1500000"),
        )
        assertTrue(
            byId.getValue(TvLogText.ID_LEGACY_ROTATED1).command
                .contains("zcat /var/log/legacy-log.1.gz 2>/dev/null | tail -c 1000000"),
        )
        assertTrue(byId.getValue(TvLogText.ID_MESSAGES_CURRENT).command.contains("tail -c 1000000 /var/log/messages"))
        assertTrue(
            byId.getValue(TvLogText.ID_MESSAGES_ROTATED0).command
                .contains("zcat /var/log/messages.0.gz 2>/dev/null | tail -c 1000000"),
        )
        assertTrue(byId.getValue(TvLogText.ID_DMESG).command.contains("tail -n 3000"))

        // Every command has a hard per-command timeout and a byte cap, and the whole capture
        // fits the documented total budget.
        commands.forEach { spec ->
            assertTrue("${spec.id} timeout", spec.timeoutMs in 1_000L..TvLogText.PER_COMMAND_TIMEOUT_MS)
            assertTrue("${spec.id} byte cap", spec.maxBytes in 512..2_600_000)
            assertTrue("${spec.id} command", spec.command.isNotBlank())
        }
        assertTrue(TvLogText.PER_COMMAND_TIMEOUT_MS <= 8_000L)
        assertTrue(TvLogText.TOTAL_BUDGET_MS in 15_000L..20_000L)
        assertTrue(TvLogText.DETECT_BUDGET_MS in 1_500L..3_500L)
        assertTrue(TvLogText.PROBE_TIMEOUT_MS in 200..600)

        // Output is assembled oldest-first: .1.gz, .0.gz, current; current is fetched before
        // the rotated files so a mid-capture rotation duplicates instead of losing a range.
        assertEquals(
            listOf(TvLogText.ID_LEGACY_ROTATED1, TvLogText.ID_LEGACY_ROTATED0, TvLogText.ID_LEGACY_CURRENT),
            TvLogText.LEGACY_SECTION_IDS,
        )
        assertTrue(ids.indexOf(TvLogText.ID_LEGACY_CURRENT) < ids.indexOf(TvLogText.ID_LEGACY_ROTATED0))
        assertTrue(ids.indexOf(TvLogText.ID_LEGACY_ROTATED0) < ids.indexOf(TvLogText.ID_LEGACY_ROTATED1))
        assertTrue(ids.indexOf(TvLogText.ID_MESSAGES_CURRENT) < ids.indexOf(TvLogText.ID_MESSAGES_ROTATED0))

        // Only the cheap metadata commands run for UI detection.
        val detectIds = TvLogText.DETECTION_COMMANDS.map { it.id }
        assertTrue(detectIds.isNotEmpty())
        assertTrue(detectIds.all { it == TvLogText.ID_ID || it == TvLogText.ID_SYSTEM || it == TvLogText.ID_CHECKS || it == TvLogText.ID_LOG_LISTING || it == TvLogText.ID_NETSTAT })
        assertTrue(TvLogText.specById(TvLogText.ID_ID)!!.command == "id")
        assertTrue(TvLogText.specById(TvLogText.ID_CHECKS)!!.command.contains("devmode_enabled"))
        assertTrue(TvLogText.specById(TvLogText.ID_CHECKS)!!.command.contains("org.webosbrew.hbchannel.service"))
        assertTrue(TvLogText.specById(TvLogText.ID_CHECKS)!!.command.contains("libpf-appcastingplugin"))
        assertTrue(TvLogText.specById(TvLogText.ID_LOG_LISTING)!!.command.contains("ls -l /var/log/legacy-log*"))
        assertTrue(TvLogText.specById(TvLogText.ID_NETSTAT)!!.command.contains("netstat -ltn"))
    }

    @Test
    fun onlyLogTailsAreMarkedAsTailCappedAndOptionalRotationIsOptional() {
        val logIds = TvLogText.LEGACY_SECTION_IDS + TvLogText.MESSAGES_SECTION_IDS
        TvLogText.CAPTURE_COMMANDS.forEach { spec ->
            if (spec.id in logIds) {
                assertTrue("${spec.id} keeps tail", spec.keepTail)
                assertNotNull("${spec.id} tail cap", spec.tailBytes)
                assertEquals(spec.tailBytes, spec.maxBytes)
                assertNull("${spec.id} is not a diagnostics section", spec.diagnosticsSection)
            } else {
                assertNull("${spec.id} is not a tail", spec.tailBytes)
            }
        }
        assertTrue(TvLogText.specById(TvLogText.ID_LEGACY_CURRENT)!!.optional.not())
        assertTrue(TvLogText.specById(TvLogText.ID_MESSAGES_CURRENT)!!.optional.not())
        assertTrue(TvLogText.specById(TvLogText.ID_LEGACY_ROTATED0)!!.optional)
        assertTrue(TvLogText.specById(TvLogText.ID_LEGACY_ROTATED1)!!.optional)
        assertTrue(TvLogText.specById(TvLogText.ID_MESSAGES_ROTATED0)!!.optional)
        assertTrue(TvLogText.specById(TvLogText.ID_DMESG)!!.optional)
        assertTrue(TvLogText.specById(TvLogText.ID_DMESG)!!.diagnosticsSection != null)
    }

    // ── Credential / password selection ───────────────────────────────────────

    @Test
    fun rootKeyIsPreferredAndPasswordIsOnlyAFallback() {
        val plan = TvLogText.planCredentials(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            savedPassword = "dev-pass-123",
            keySources = listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertNull(plan.skipReason)
        assertEquals(2, plan.candidates.size)
        assertEquals(
            TvLogText.TvCredentials("root", 22, TvLogText.AuthMode.KEY, TvLogText.KeySource.PER_INSTALL),
            plan.candidates[0],
        )
        assertEquals(
            TvLogText.TvCredentials("prisoner", 9922, TvLogText.AuthMode.PASSWORD),
            plan.candidates[1],
        )

        val keyOnly = TvLogText.planCredentials(
            "192.0.2.15",
            true,
            false,
            "dev-pass-123",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertEquals(
            listOf(TvLogText.TvCredentials("root", 22, TvLogText.AuthMode.KEY, TvLogText.KeySource.PER_INSTALL)),
            keyOnly.candidates,
        )

        val noPassword = TvLogText.planCredentials(
            "192.0.2.15",
            true,
            true,
            "",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertEquals(
            listOf(TvLogText.TvCredentials("root", 22, TvLogText.AuthMode.KEY, TvLogText.KeySource.PER_INSTALL)),
            noPassword.candidates,
        )
        assertNull(noPassword.skipReason)
    }

    @Test
    fun developerModePasswordUsesPrisonerOn9922() {
        // Root SSH not open: password is the only candidate.
        val plan = TvLogText.planCredentials(
            "192.0.2.15",
            false,
            true,
            "dev-pass-123",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertNull(plan.skipReason)
        assertEquals(listOf(TvLogText.TvCredentials("prisoner", 9922, TvLogText.AuthMode.PASSWORD)), plan.candidates)

        // Root key unusable while both ports are open: password still works.
        val brokenKey = TvLogText.planCredentials("192.0.2.15", true, true, "dev-pass-123", emptyList(), "invalid key")
        assertEquals(listOf(TvLogText.TvCredentials("prisoner", 9922, TvLogText.AuthMode.PASSWORD)), brokenKey.candidates)
        assertNull(brokenKey.skipReason)

        // Whitespace-only password is not a password.
        val blank = TvLogText.planCredentials(
            "192.0.2.15",
            false,
            true,
            "   ",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertTrue(blank.candidates.isEmpty())
        assertTrue(blank.skipReason!!.contains("no Developer Mode password"))
        assertTrue(blank.skipReason!!.contains("prisoner"))
    }

    @Test
    fun credentialSkipReasonsExplainWhyWithoutLeakingPasswords() {
        val bothClosed = TvLogText.planCredentials(
            "192.0.2.15",
            false,
            false,
            "dev-pass-123",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertTrue(bothClosed.candidates.isEmpty())
        assertTrue(bothClosed.skipReason!!.contains("both closed"))

        val keyClosed9922Closed = TvLogText.planCredentials(
            "192.0.2.15",
            true,
            false,
            "dev-pass-123",
            emptyList(),
            "bad key",
        )
        assertTrue(keyClosed9922Closed.candidates.isEmpty())
        assertTrue(keyClosed9922Closed.skipReason!!.contains("LGPower root key is unavailable"))
        assertTrue(keyClosed9922Closed.skipReason!!.contains("Developer Mode SSH (9922) is closed"))
        assertFalse(keyClosed9922Closed.skipReason!!.contains("dev-pass-123"))

        val keyBad9922Open = TvLogText.planCredentials("192.0.2.15", true, true, "", emptyList(), "bad key")
        assertTrue(keyBad9922Open.candidates.isEmpty())
        assertTrue(keyBad9922Open.skipReason!!.contains("no Developer Mode password is saved"))

        val noIp = TvLogText.planCredentials(
            "",
            true,
            true,
            "dev-pass-123",
            listOf(TvLogText.KeySource.PER_INSTALL),
        )
        assertTrue(noIp.candidates.isEmpty())
        assertTrue(noIp.skipReason!!.contains("no TV IP"))
    }

    @Test
    fun fallbackSkipReasonCoversKeyRejectedAndPasswordFallbackCases() {
        val keyRejectedNoPassword = TvLogText.fallbackSkipReason(
            port22Open = true,
            port9922Open = true,
            hasSavedPassword = false,
            keyFailure = "key rejected",
        )
        assertTrue(keyRejectedNoPassword.contains("root SSH (22) failed (key rejected)"))
        assertTrue(keyRejectedNoPassword.contains("no Developer Mode password"))
        assertTrue(keyRejectedNoPassword.contains("prisoner"))

        val keyRejectedClosed = TvLogText.fallbackSkipReason(
            port22Open = true,
            port9922Open = false,
            hasSavedPassword = false,
            keyFailure = "key rejected",
        )
        assertTrue(keyRejectedClosed.contains("Developer Mode SSH (9922) is closed"))

        val bothRejected = TvLogText.fallbackSkipReason(
            port22Open = true,
            port9922Open = true,
            hasSavedPassword = true,
            keyFailure = "key rejected",
            passwordAttempted = true,
            passwordFailure = "password rejected",
        )
        assertTrue(bothRejected.contains("key rejected"))
        assertTrue(bothRejected.contains("password rejected"))
        assertTrue(bothRejected.contains("prisoner@9922"))
        assertFalse(bothRejected.contains("dev-pass-123"))
    }

    // ── Detection status formatting ───────────────────────────────────────────

    @Test
    fun rootReadyStatusMatchesTheDocumentedCompactForm() {
        val ready = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = false,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            devModeFlag = true,
        )
        assertEquals(
            "TV access: root SSH (22) ready · Developer Mode flag on · SSH 9922 closed",
            ready.status,
        )
        assertTrue(ready.rootReady)
        assertFalse(ready.needsDevModePassword)
        assertEquals(TvLogText.uiStatus(ready, hasSavedPassword = false), ready.status)
    }

    @Test
    fun statusMentionsDeveloperModeFlagAndBothSshPorts() {
        val rootAndDev = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            devModeFlag = false,
        )
        assertEquals(
            "TV access: root SSH (22) ready · Developer Mode flag off · Developer Mode SSH (9922) ready",
            rootAndDev.status,
        )

        val devOnly = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = false,
            port9922Open = true,
            devModeFlag = null,
        )
        assertEquals("TV access: root SSH (22) closed · Developer Mode SSH (9922) ready", devOnly.status)
        assertTrue(devOnly.needsDevModePassword)
        assertEquals(
            "TV access: root SSH (22) closed · Developer Mode SSH (9922) ready · tap to set password",
            TvLogText.uiStatus(devOnly, hasSavedPassword = false),
        )
        assertEquals(
            "TV access: root SSH (22) closed · Developer Mode SSH (9922) ready · password saved",
            TvLogText.uiStatus(devOnly, hasSavedPassword = true),
        )
    }

    @Test
    fun statusCoversKeyFailuresUnreachableAndNonRoot() {
        val rejected = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = false,
            keyRejected = true,
            keyError = "key rejected",
        )
        assertEquals("TV access: root SSH (22) reachable, key rejected · SSH 9922 closed", rejected.status)
        assertTrue(rejected.keyRejected)

        val rejectedWithDev = rejected.copy(port9922Open = true)
        assertEquals(
            "TV access: root SSH (22) reachable, key rejected · Developer Mode SSH (9922) ready",
            rejectedWithDev.status,
        )
        assertTrue(rejectedWithDev.needsDevModePassword)

        val keyUnavailable = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            keyUnavailable = true,
        )
        assertTrue(keyUnavailable.status.contains("root SSH (22) open, LGPower key unavailable"))
        assertTrue(keyUnavailable.status.contains("SSH 9922 closed"))

        val sshError = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            keyError = "connect timed out",
        )
        assertTrue(sshError.status.contains("root SSH (22) open, SSH failed"))

        val nonRoot = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            sshAuth = true,
            uid = 1001,
            rootAuth = false,
            devModeFlag = true,
        )
        assertTrue(nonRoot.status.contains("key accepted but not root (uid=1001)"))
        assertFalse(nonRoot.rootReady)

        val unreachable = TvLogText.Detection(tvIp = "192.0.2.15")
        assertEquals(
            "TV access: unreachable (root SSH 22 closed, Developer Mode SSH 9922 closed)",
            unreachable.status,
        )
        assertFalse(unreachable.reachable)

        assertEquals("TV access: no TV IP saved", TvLogText.Detection(tvIp = "").status)
    }

    @Test
    fun detailLinesReportAccessChecksSizesAndSystemInfo() {
        val detection = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = true,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            homebrew = true,
            devModeFlag = true,
            uname = "Linux LGwebOSTV 5.4.268-320 aarch64 GNU/Linux",
            uptime = "13:59:06 up 13:46, 0 users, load average: 15.45",
            legacyLogBytes = 1_533_045L,
            legacyRotatedBytes = 241_329L,
            messagesBytes = 522_075L,
            listeningSshPorts = listOf(22, 9922),
            durationMs = 1_180L,
        )
        val text = TvLogText.detailLines(detection).joinToString("\n")
        assertTrue(text.contains("Root SSH (port 22): open — key auth ok (uid=0)"))
        assertTrue(text.contains("Developer Mode SSH (port 9922): open"))
        assertTrue(text.contains("Developer Mode flag (/var/luna/preferences/devmode_enabled): present"))
        assertTrue(text.contains("Homebrew channel service (/media/developer/apps/usr/palm/services/org.webosbrew.hbchannel.service): present"))
        assertTrue(text.contains("Listening SSH ports: 22, 9922"))
        assertTrue(text.contains("uname: Linux LGwebOSTV"))
        assertTrue(text.contains("uptime: 13:59:06 up 13:46"))
        assertTrue(text.contains("/var/log/legacy-log: 1.5 MB (1533045 bytes)"))
        assertTrue(text.contains("/var/log/legacy-log.0.gz: 235.7 KB (241329 bytes)"))
        assertTrue(text.contains("/var/log/messages: 509.8 KB (522075 bytes)"))
        assertTrue(text.contains("/var/log/messages.0.gz: unknown"))
        assertTrue(text.contains("Detection/capture time: 1.18 s"))

        val rejected = TvLogText.Detection(tvIp = "192.0.2.15", port22Open = true, keyRejected = true)
        val rejectedText = TvLogText.detailLines(rejected).joinToString("\n")
        assertTrue(rejectedText.contains("Root SSH (port 22): open — LGPower key rejected"))
        assertTrue(rejectedText.contains("Developer Mode flag (/var/luna/preferences/devmode_enabled): unknown"))
    }

    // ── Output parsing ────────────────────────────────────────────────────────

    @Test
    fun parsesIdentityPresenceSizesAndPorts() {
        assertEquals(0, TvLogText.parseUid("uid=0(root) gid=0(root) groups=0(root),10(wheel)\n"))
        assertEquals(1001, TvLogText.parseUid("uid=1001(prisoner) gid=1001(prisoner)\n"))
        assertNull(TvLogText.parseUid("bash: id: not found"))

        assertEquals(true, TvLogText.parsePresence("devmode_enabled=present\nhomebrew=present\n", "devmode_enabled"))
        assertEquals(true, TvLogText.parsePresence("devmode_enabled=present\nhomebrew=present\n", "homebrew"))
        assertEquals(false, TvLogText.parsePresence("devmode_enabled=missing\n", "devmode_enabled"))
        assertNull(TvLogText.parsePresence("garbage", "homebrew"))

        val listing = """
            -rw-r--r--    1 root     root       1533045 Dec 30 13:58 /var/log/legacy-log
            -rw-r--r--    1 root     root        241329 Dec 30 13:56 /var/log/legacy-log.0.gz
            -rw-r--r--    1 root     root         24904 Dec 30 13:50 /var/log/legacy-log.1.gz
            -rw-r--r--    1 root     root        522075 Dec 30 13:57 /var/log/messages
            lrwxrwxrwx    1 root     root            12 Jan  1  2023 /var/log -> /tmp/var/log
        """.trimIndent()
        val sizes = TvLogText.parseLsSizes(listing)
        assertEquals(1_533_045L, sizes["/var/log/legacy-log"])
        assertEquals(241_329L, sizes["/var/log/legacy-log.0.gz"])
        assertEquals(522_075L, sizes["/var/log/messages"])
        assertNull(sizes["/var/log/messages.0.gz"])
        assertNull(sizes["/var/log"])

        val netstat = """
            Active Internet connections (only servers)
            Proto Recv-Q Send-Q Local Address           Foreign Address         State
            tcp        0      0 0.0.0.0:22              0.0.0.0:*               LISTEN
            tcp        0      0 :::22                   :::*                    LISTEN
            tcp        0      0 0.0.0.0:9922            0.0.0.0:*               LISTEN
            tcp        0      0 127.0.0.1:45987         0.0.0.0:*               LISTEN
            tcp        0      0 192.0.2.15:3001       192.168.1.10:5555       ESTABLISHED
        """.trimIndent()
        val ports = TvLogText.parseListeningPorts(netstat)
        assertTrue(ports.contains(22))
        assertTrue(ports.contains(9922))
        assertTrue(ports.contains(45987))
        assertFalse(ports.contains(3001))

        val ss = "LISTEN 0 128 0.0.0.0:22 0.0.0.0:*\nLISTEN 0 128 [::]:9922 [::]:*\n"
        assertEquals(setOf(22, 9922), TvLogText.parseListeningPorts(ss))

        // /proc/net/tcp fallback: state 0A is LISTEN; 0016=22, 26C2=9922.
        val proc = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000:0016 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1 1 0
               1: 00000000:26C2 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 2 1 0
               2: 0100007F:B3A3 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 3 1 0
               3: 00000000:0BB8 0100007F:1F90 01 00000000:00000000 00:00000000 00000000     0        0 4 1 0
        """.trimIndent()
        val procPorts = TvLogText.parseListeningPorts(proc)
        assertTrue(procPorts.contains(22))
        assertTrue(procPorts.contains(9922))
        assertFalse(procPorts.contains(3000))
        assertFalse(procPorts.contains(3001))

        assertEquals(listOf(22), TvLogText.sshPorts(setOf(22, 45987), false, false))
        assertEquals(listOf(22, 9922), TvLogText.sshPorts(emptySet(), true, true))
        assertEquals(listOf(22, 9922), TvLogText.sshPorts(setOf(22), true, true))
    }

    @Test
    fun parsesSystemInfo() {
        val output = "Linux LGwebOSTV 5.4.268-320 #1 SMP PREEMPT Mon Jun 17 01:25:25 UTC 2024 aarch64 GNU/Linux\n\n" +
            " 13:59:06 up 13:46,  0 users,  load average: 15.45, 15.91, 15.99\n\nwebOS 24\n"
        assertEquals("Linux LGwebOSTV 5.4.268-320 #1 SMP PREEMPT Mon Jun 17 01:25:25 UTC 2024 aarch64 GNU/Linux", TvLogText.parseUname(output))
        assertEquals("13:59:06 up 13:46,  0 users,  load average: 15.45, 15.91, 15.99", TvLogText.parseUptime(output))
        assertNull(TvLogText.parseUptime("Linux only"))
    }

    // ── Sanitising, caps and bounded bytes ────────────────────────────────────

    @Test
    fun sanitizeStripsAnsiNulAndControlCharacters() {
        val raw = "\u001B[31mvideo\u001B[0m decoder\u0000 h264\r\nline\u0007 two\tX\u001B]0;title\u0007 end\rlast\u0008"
        val clean = TvLogText.sanitizeText(raw)
        assertFalse(clean.contains('\u0000'))
        assertFalse(clean.contains('\u0007'))
        assertFalse(clean.contains('\u001B'))
        assertFalse(clean.contains('\u0008'))
        assertFalse(clean.contains('\r'))
        assertTrue(clean.contains("video decoder h264\nline two\tX end\nlast"))
        assertEquals("kept \u001B[32mgreen\u001B[0m", "kept \u001B[32mgreen\u001B[0m") // sanity: literal untouched
        assertEquals("kept green", TvLogText.stripAnsi("kept \u001B[32mgreen\u001B[0m"))
        assertEquals("chr", TvLogText.stripAnsi("\u001B(Bchr"))
        assertEquals("a\nb\nc", TvLogText.sanitizeText("a\r\nb\rc"))
        assertEquals("no bom", TvLogText.sanitizeText("\uFEFFno bom"))
    }

    @Test
    fun trimPartialFirstLineDropsMidRecordTailStart() {
        val tail = "u: [49466.198] kern.debug partial record\n2026-12-30T08:26:47Z [1] first full line\nsecond full line\n"
        assertEquals("2026-12-30T08:26:47Z [1] first full line\nsecond full line\n", TvLogText.trimPartialFirstLine(tail))
        assertEquals("", TvLogText.trimPartialFirstLine("only a partial record without newline"))
        assertEquals("complete\n", TvLogText.trimPartialFirstLine("\ncomplete\n"))
    }

    @Test
    fun cleanLinesRedactsBlanksAndAppliesLineAndCharCaps() {
        val raw = "partial\n" +
            "line 1 password=hunter2\n" +
            "\n" +
            "line 2 token: abc123   \n" +
            "line 3 ok\n" +
            "line 4 ok\n"
        val all = TvLogText.cleanLines(raw, dropPartialFirstLine = true)
        assertEquals(4, all.size)
        assertEquals("line 1 password=<redacted>", all[0])
        assertEquals("line 2 token: <redacted>", all[1])
        assertEquals("line 3 ok", all[2])
        assertEquals("line 4 ok", all[3])

        val capped = TvLogText.cleanLines(raw, maxLines = 2, dropPartialFirstLine = true)
        assertEquals(listOf("line 3 ok", "line 4 ok"), capped)

        val chars = TvLogText.cleanLines("aaaa\nbbbb\ncccc\n", maxChars = 6)
        assertEquals(listOf("cccc"), chars)

        assertTrue(TvLogText.cleanLines("").isEmpty())
        assertTrue(TvLogText.cleanLines("\u0000\u001B[0m\n\n").isEmpty())
        assertTrue(TvLogText.cleanLines("partial only", dropPartialFirstLine = true).isEmpty())
    }

    @Test
    fun boundedBytesKeepsHeadOrTailWithinTheCap() {
        val tail = TvLogText.BoundedBytes(5, keepTail = true)
        tail.append("abcdefgh".toByteArray())
        assertEquals("defgh", tail.text())
        assertTrue(tail.isTruncated)
        assertEquals(8L, tail.totalBytes)

        val head = TvLogText.BoundedBytes(5, keepTail = false)
        head.append("abcdefgh".toByteArray())
        assertEquals("abcde", head.text())
        assertTrue(head.isTruncated)
        assertEquals(8L, head.totalBytes)

        val exact = TvLogText.BoundedBytes(5, keepTail = true)
        exact.append("abcde".toByteArray())
        assertEquals("abcde", exact.text())
        assertFalse(exact.isTruncated)

        val chunks = TvLogText.BoundedBytes(4, keepTail = true)
        chunks.append("ab".toByteArray())
        chunks.append("cdefg".toByteArray())
        assertEquals("defg", chunks.text())
        assertTrue(chunks.isTruncated)

        assertEquals("", TvLogText.BoundedBytes(0, keepTail = true).text())
    }

    // ── TV line filtering and merge into views ────────────────────────────────

    @Test
    fun tvFiltersPickVideoAudioAndCastEvidence() {
        val videoLines = listOf(
            "user.info gst_lx_videodec: open decoder",
            "kern.debug lxvideodec frame done",
            "krn vdec: errMbs=0",
            "video underrun detected",
            "SPS/PPS h264 init_codec ok",
            "HEVC display_picture 1920x1080",
            "vsc_bwm adjusted",
            "unrelated kernel message",
        )
        val matchedVideo = TvLogText.filterTvLines(videoLines, DiagText.Category.VIDEO)
        assertEquals(7, matchedVideo.size)
        assertFalse(matchedVideo.any { it.contains("unrelated") })

        val audioLines = listOf(
            "lgadec: stream started",
            "audiod [] AudioD NL_SOUND",
            "pulse jitter 0.2ms",
            "AAC-ELD frame ok",
            "video h264 decoder line",
            "kernel demod message",
        )
        val matchedAudio = TvLogText.filterTvLines(audioLines, DiagText.Category.AUDIO)
        assertEquals(4, matchedAudio.size)
        assertFalse(matchedAudio.any { it.contains("video h264") })
        assertFalse(matchedAudio.any { it.contains("demod") })

        val castLines = listOf(
            "appcasting: session started",
            "mirroring service ready",
            "airplay-adaptor connected",
            "screencast RTP packet",
            "SRTP key ok",
            "SSAP request from phone",
            "homebrew service hbchannel started",
            "user.info audiod audio line",
            "unrelated",
        )
        val matchedCast = TvLogText.filterTvLines(castLines, DiagText.Category.CAST)
        assertTrue(matchedCast.contains(castLines[0]))
        assertTrue(matchedCast.contains(castLines[1]))
        assertTrue(matchedCast.contains(castLines[2]))
        assertTrue(matchedCast.contains(castLines[3]))
        assertTrue(matchedCast.contains(castLines[4]))
        assertTrue(matchedCast.contains(castLines[5]))
        assertTrue(matchedCast.contains(castLines[6]))
        assertFalse(matchedCast.contains("unrelated"))
        assertFalse(matchedCast.contains("user.info audiod audio line"))
    }

    @Test
    fun tvFiltersSkipGeneratedHeadersAndMetadata() {
        val lines = listOf(
            "===== rotated file: /var/log/legacy-log.0.gz (older rotated history) =====",
            "===== current log: /var/log/legacy-log (newest entries) =====",
            "# comment video h264",
            "Lines: 10 shown of 10 captured",
            "Command: tail -c 2500000 /var/log/legacy-log",
            "Error: video h264 failed",
            "Result: [OK] exit 0",
            "real video h264 line",
        )
        assertEquals(listOf("real video h264 line"), TvLogText.filterTvLines(lines, DiagText.Category.VIDEO))
    }

    @Test
    fun mergeTvMatchesAppendsAfterExistingDedupesAndPreservesTvDuplicates() {
        val existing = listOf("own h264 line", "tv hevc duplicate")
        val tvLines = listOf(
            "tv hevc duplicate",
            "tv vdec errMbs",
            "tv vdec errMbs",
            "noise kernel message",
            "tv h264 display_picture",
        )
        val result = TvLogText.mergeTvMatches(existing, tvLines, DiagText.Category.VIDEO)
        assertEquals(5, result.tvSourceLines)
        assertEquals(4, result.tvMatching)
        assertEquals(3, result.tvNew)
        assertEquals(0, result.droppedByCap)
        assertEquals(listOf("tv vdec errMbs", "tv vdec errMbs", "tv h264 display_picture"), result.lines)

        // Empty TV input is a no-op.
        val none = TvLogText.mergeTvMatches(existing, emptyList(), DiagText.Category.AUDIO)
        assertTrue(none.lines.isEmpty())
        assertEquals(0, none.tvMatching)

        // Empty logcat keeps every matching TV line.
        val fresh = TvLogText.mergeTvMatches(emptyList(), listOf("pulse jitter", "lgadec"), DiagText.Category.AUDIO)
        assertEquals(listOf("pulse jitter", "lgadec"), fresh.lines)
    }

    @Test
    fun mergeTvMatchesCapsTheTailPerView() {
        val tv = (1..5_000).map { "tv vdec line $it" }
        val result = TvLogText.mergeTvMatches(emptyList(), tv, DiagText.Category.VIDEO)
        assertEquals(5_000, result.tvMatching)
        assertEquals(4_000, result.lines.size)
        assertEquals(1_000, result.droppedByCap)
        assertEquals("tv vdec line 1001", result.lines.first())
        assertEquals("tv vdec line 5000", result.lines.last())
        assertEquals(TvLogText.MAX_TV_MERGE_LINES, 4_000)

        // Per-view char cap keeps the newest lines too.
        val long = (1..20).map { "video h264 " + "x".repeat(100) + " $it" }
        val charCapped = TvLogText.mergeTvMatches(emptyList(), long, DiagText.Category.VIDEO, maxTvLines = 100, maxTvChars = 500)
        assertTrue(charCapped.lines.isNotEmpty())
        assertTrue(charCapped.lines.size < 20)
        assertTrue(charCapped.lines.last().endsWith(" 20"))
        assertTrue(charCapped.droppedByCap > 0)
    }

    // ── Combined TV log files ─────────────────────────────────────────────────

    private fun spec(id: String) = TvLogText.specById(id)!!

    private fun logSection(
        id: String,
        lines: List<String>,
        error: String? = null,
        exitCode: Int? = 0,
        timedOut: Boolean = false,
        truncated: Boolean = false,
        partialDropped: Boolean = false,
        durationMs: Long = 100L,
        rawBytes: Int = lines.sumOf { it.length + 1 },
    ): TvLogText.LogSectionInput = TvLogText.LogSectionInput(
        spec = spec(id),
        role = if (id.endsWith("current")) "current log" else "rotated file",
        roleNote = when (id) {
            TvLogText.ID_LEGACY_CURRENT, TvLogText.ID_MESSAGES_CURRENT -> "newest entries"
            TvLogText.ID_LEGACY_ROTATED1 -> "oldest rotated history"
            else -> "older rotated history"
        },
        source = when (id) {
            TvLogText.ID_LEGACY_CURRENT -> TvLogText.PATH_LEGACY_LOG
            TvLogText.ID_LEGACY_ROTATED0 -> TvLogText.PATH_LEGACY_ROTATED0
            TvLogText.ID_LEGACY_ROTATED1 -> TvLogText.PATH_LEGACY_ROTATED1
            TvLogText.ID_MESSAGES_CURRENT -> TvLogText.PATH_MESSAGES
            else -> TvLogText.PATH_MESSAGES_ROTATED0
        },
        exitCode = exitCode,
        timedOut = timedOut,
        durationMs = durationMs,
        rawBytes = rawBytes,
        truncatedByByteCap = truncated,
        partialFirstLineDropped = partialDropped,
        error = error,
        lines = lines,
    )

    private val session = TvLogText.SessionInfo(
        user = "root",
        port = 22,
        auth = TvLogText.KeySource.PER_INSTALL.authLabel,
        uid = 0,
        idOutput = "uid=0(root) gid=0(root)",
        keySource = TvLogText.KeySource.PER_INSTALL,
    )

    @Test
    fun combineLogSectionsKeepsOldestFirstTailAndReportsDroppedLines() {
        val rotated = logSection(TvLogText.ID_LEGACY_ROTATED0, listOf("r1", "r2", "r3"))
        val current = logSection(TvLogText.ID_LEGACY_CURRENT, listOf("c1", "c2", "c3"))
        val combined = TvLogText.combineLogSections(listOf(rotated, current), maxLines = 4, maxChars = 100_000)
        assertEquals(6, combined.totalLines)
        assertEquals(4, combined.shownLines)
        assertEquals(2, combined.droppedLines)
        assertEquals(listOf("r3"), combined.sections[0].shownLines)
        assertEquals(2, combined.sections[0].droppedLines)
        assertEquals(listOf("c1", "c2", "c3"), combined.sections[1].shownLines)
        assertEquals(0, combined.sections[1].droppedLines)
        assertEquals(listOf("r3", "c1", "c2", "c3"), combined.sections.flatMap { it.shownLines })

        val charCapped = TvLogText.combineLogSections(listOf(rotated, current), maxLines = 100, maxChars = 5)
        assertEquals(1, charCapped.shownLines)
        assertEquals(listOf("c3"), charCapped.sections[1].shownLines)
        assertTrue(charCapped.sections[0].shownLines.isEmpty())

        assertTrue(TvLogText.combineLogSections(emptyList(), 10, 10).sections.isEmpty())
    }

    @Test
    fun buildLogFileTextHasRotatedSeparatorsLineCountsAndRedaction() {
        val rotated1 = logSection(TvLogText.ID_LEGACY_ROTATED1, emptyList(), error = "skipped: total TV log capture budget reached", exitCode = null)
        val rotated0 = logSection(
            TvLogText.ID_LEGACY_ROTATED0,
            listOf("old 1", "old 2", "old 3"),
            rawBytes = 1_500_000,
            truncated = true,
            partialDropped = true,
            durationMs = 136L,
        )
        val current = logSection(TvLogText.ID_LEGACY_CURRENT, listOf("new 1", "new 2"), exitCode = null, timedOut = true, error = "timed out after 8.00 s")
        val combined = TvLogText.combineLogSections(listOf(rotated1, rotated0, current), 100, 1_000_000)
        val text = TvLogText.buildLogFileText(
            TvLogText.LogFileInfo(
                title = "TV legacy log",
                fileLabel = "logs/tv-legacy-log.txt",
                primarySource = TvLogText.PATH_LEGACY_LOG,
                generated = "2026-12-30 14:00:00 (UTC+00:00)",
                app = "LG Power 1.49.0 (versionCode 62)",
                tvName = "Living Room",
                tvIp = "192.0.2.15",
                session = session,
                combined = combined,
                capsSummary = "current tail -c 2500000; rotated tail -c 1500000; combined cap 1000",
                notes = listOf("root SSH (22) key used; secret password=hunter2 hidden"),
                warnings = listOf("TV legacy-log.1.gz timed out; password=topsecret redacted"),
            ),
        )
        assertTrue(text.startsWith("TV legacy log — /var/log/legacy-log (+ rotated history)"))
        assertTrue(text.contains("TV: Living Room · 192.0.2.15"))
        assertTrue(text.contains("Access: root@192.0.2.15:22 (LGPower root SSH key (per-install), uid=0)"))
        assertTrue(text.contains("File: logs/tv-legacy-log.txt"))
        assertTrue(text.contains("Lines: 5 shown of 5 captured (0 dropped by line/char caps)"))
        assertTrue(text.contains("/var/log/legacy-log.0.gz: 3 shown; /var/log/legacy-log: 2 shown"))
        assertTrue(text.contains("===== rotated file: /var/log/legacy-log.1.gz (oldest rotated history) ====="))
        assertTrue(text.contains("===== rotated file: /var/log/legacy-log.0.gz (older rotated history) ====="))
        assertTrue(text.contains("===== current log: /var/log/legacy-log (newest entries) ====="))
        assertTrue(text.contains("Command: tail -c 2500000 /var/log/legacy-log"))
        assertTrue(text.contains("Command: zcat /var/log/legacy-log.0.gz 2>/dev/null | tail -c 1500000"))
        assertTrue(text.contains("Lines: 3 shown of 3 captured · exit 0 · 136 ms · 1500000 B (reached byte cap 1500000) · first partial line dropped"))
        assertTrue(text.contains("Lines: 2 shown of 2 captured · exit n/a · 100 ms · 12 B · TIMED OUT"))
        assertTrue(text.contains("Error: timed out after 8.00 s"))
        assertTrue(text.contains("(no lines: skipped: total TV log capture budget reached)"))
        assertTrue(text.contains("old 1"))
        assertTrue(text.contains("new 2"))
        assertTrue(text.contains("old 1\nold 2\nold 3"))
        assertTrue(text.contains("new 1\nnew 2"))
        assertTrue(text.contains("root SSH (22) key used; secret password=<redacted> hidden"))
        assertTrue(text.contains("password=<redacted> redacted"))
        assertFalse(text.contains("hunter2"))
        assertFalse(text.contains("topsecret"))
    }

    @Test
    fun buildLogFileTextReportsCombinedCapDropsPerSection() {
        val rotated = logSection(TvLogText.ID_LEGACY_ROTATED0, (1..10).map { "old $it" })
        val current = logSection(TvLogText.ID_LEGACY_CURRENT, (1..10).map { "new $it" })
        val combined = TvLogText.combineLogSections(listOf(rotated, current), maxLines = 12, maxChars = 1_000_000)
        val text = TvLogText.buildLogFileText(
            TvLogText.LogFileInfo(
                title = "TV legacy log",
                fileLabel = "logs/tv-legacy-log.txt",
                primarySource = TvLogText.PATH_LEGACY_LOG,
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                session = session,
                combined = combined,
                capsSummary = "cap",
            ),
        )
        assertTrue(text.contains("Lines: 12 shown of 20 captured (8 dropped by line/char caps)"))
        assertTrue(text.contains("/var/log/legacy-log.0.gz: 2 shown (8 dropped); /var/log/legacy-log: 10 shown"))
        assertTrue(text.contains("Lines: 2 shown of 10 captured (8 dropped)"))
        assertTrue(text.contains("new 10"))
        assertFalse(text.contains("old 1\n"))
    }

    @Test
    fun emptyAndFailedSectionsStillRenderExplicitSeparators() {
        val rotated = logSection(TvLogText.ID_LEGACY_ROTATED0, emptyList(), error = "tail: cannot open '/var/log/legacy-log.0.gz'")
        val current = logSection(TvLogText.ID_LEGACY_CURRENT, emptyList(), exitCode = 1, error = "exit code 1")
        val combined = TvLogText.combineLogSections(listOf(rotated, current), 100, 100_000)
        val text = TvLogText.buildLogFileText(
            TvLogText.LogFileInfo(
                title = "TV legacy log",
                fileLabel = "logs/tv-legacy-log.txt",
                primarySource = TvLogText.PATH_LEGACY_LOG,
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                session = null,
                combined = combined,
                capsSummary = "cap",
            ),
        )
        assertTrue(text.contains("Lines: 0 shown of 0 captured (0 dropped by line/char caps)"))
        assertTrue(text.contains("Access: not connected"))
        assertTrue(text.contains("===== rotated file: /var/log/legacy-log.0.gz"))
        assertTrue(text.contains("===== current log: /var/log/legacy-log"))
        assertTrue(text.contains("(no lines: command failed)"))
        assertTrue(text.contains("Error: exit code 1"))
    }

    // ── tv-diagnostics.txt rendering ──────────────────────────────────────────

    private fun outcome(
        id: String,
        exitCode: Int? = 0,
        timedOut: Boolean = false,
        durationMs: Long = 37L,
        rawBytes: Int = 100,
        truncated: Boolean = false,
        output: String = "",
        error: String? = null,
        skippedReason: String? = null,
    ) = TvLogText.CommandOutcome(
        spec = spec(id),
        exitCode = exitCode,
        timedOut = timedOut,
        durationMs = durationMs,
        rawBytes = rawBytes,
        truncated = truncated,
        output = output,
        error = error,
        skippedReason = skippedReason,
    )

    @Test
    fun buildDiagnosticsTextIncludesDetectionCommandsWarningsAndRedaction() {
        val detection = TvLogText.Detection(
            tvIp = "192.0.2.15",
            port22Open = true,
            port9922Open = false,
            sshAuth = true,
            uid = 0,
            rootAuth = true,
            homebrew = true,
            devModeFlag = true,
            uname = "Linux LGwebOSTV 5.4.268-320 aarch64 GNU/Linux",
            uptime = "13:59:06 up 13:46, 0 users, load average: 15.45",
            legacyLogBytes = 1_533_045L,
            legacyRotatedBytes = 241_329L,
            messagesBytes = 522_075L,
            listeningSshPorts = listOf(22),
            durationMs = 1_180L,
        )
        val outcomes = listOf(
            outcome(TvLogText.ID_ID, output = "uid=0(root) gid=0(root) groups=0(root)"),
            outcome(TvLogText.ID_SYSTEM, output = "Linux LGwebOSTV 5.4.268-320 aarch64 GNU/Linux\n\n 13:59:06 up 13:46, 0 users, load average: 15.45", rawBytes = 180),
            outcome(
                TvLogText.ID_CHECKS,
                output = "devmode_enabled=present\nhomebrew=present\nlogin password=hunter2 token: abc123",
                rawBytes = 2_000,
            ),
            outcome(TvLogText.ID_LEGACY_CURRENT, rawBytes = 1_500_000, truncated = true, output = ""),
            outcome(
                TvLogText.ID_DMESG,
                exitCode = 0,
                output = "dmesg: klogctl: Operation not permitted",
                error = "dmesg not available (permission denied or missing)",
                rawBytes = 42,
            ),
            outcome(TvLogText.ID_CLEAR_LOGS, output = TvLogText.CLEAR_TV_LOGS_MARKER, rawBytes = TvLogText.CLEAR_TV_LOGS_MARKER.length),
            outcome(TvLogText.ID_NETSTAT, skippedReason = "total TV log capture budget reached"),
        )
        val text = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = "2026-12-30 14:00:00 (UTC+00:00)",
                app = "LG Power 1.49.0 (versionCode 62)",
                tvName = "Living Room",
                tvIp = "192.0.2.15",
                detection = detection,
                session = session,
                attempts = listOf(
                    "root@192.0.2.15:22 (${TvLogText.KeySource.PER_INSTALL.authLabel}): connected",
                    "prisoner@192.0.2.15:9922 (Developer Mode password): authentication failed",
                ),
                outcomes = outcomes,
                legacyLineCount = 123,
                messagesLineCount = 0,
                legacyFileIncluded = true,
                messagesFileIncluded = false,
                warnings = listOf(
                    "TV diagnostics: dmesg was not available (dmesg not available (permission denied or missing))",
                    "leaked password=topsecret should be redacted",
                ),
                notes = listOf("root SSH (22) closed; used Developer Mode password as prisoner@9922", "token=abc123"),
                logsCleared = true,
                clearLogsNote = TvLogText.CLEAR_TV_LOGS_DONE_NOTE,
            ),
        )
        assertTrue(text.startsWith("TV diagnostics — detection, access checks and command results"))
        assertTrue(text.contains("Status: TV logs captured"))
        assertTrue(text.contains("Detection: TV access: root SSH (22) ready · Developer Mode flag on · SSH 9922 closed"))
        assertTrue(text.contains("Capture session: root@192.0.2.15:22 (LGPower root SSH key (per-install), uid=0)"))
        assertTrue(text.contains("Legacy log: 123 line(s) · logs/tv-legacy-log.txt included"))
        assertTrue(text.contains("Messages log: 0 line(s) · logs/tv-messages.txt not included (no lines)"))
        assertTrue(text.contains("TV log cleanup: cleared on TV (${TvLogText.CLEAR_TV_LOGS_DONE_NOTE})"))
        assertTrue(text.contains("Warnings (2):"))
        assertTrue(text.contains("Notes:"))
        assertTrue(text.contains("Detection details"))
        assertTrue(text.contains("Homebrew channel service (/media/developer/apps/usr/palm/services/org.webosbrew.hbchannel.service): present"))
        assertTrue(text.contains("SSH / capture attempts"))
        assertTrue(text.contains("- root@192.0.2.15:22 (LGPower root SSH key (per-install)): connected"))
        assertTrue(text.contains("Command results"))
        assertTrue(text.contains("[OK] Identity · exit 0 · 37 ms · 100 B · command: id"))
        assertTrue(text.contains("[OK/CAPPED] legacy-log current (newest) · exit 0 · 37 ms · 1500000 B (capped)"))
        assertTrue(text.contains("[FAILED] dmesg (last 3000 lines) · exit 0 · 37 ms · 42 B · error: dmesg not available"))
        assertTrue(text.contains("[OK] Clear fetched TV logs (root only)"))
        assertTrue(text.contains("[SKIPPED] Listening TCP ports · skipped: total TV log capture budget reached"))
        assertTrue(text.contains("===== Identity (id) ====="))
        assertTrue(text.contains("===== Access checks (Homebrew / Developer Mode / appcasting) ====="))
        assertTrue(text.contains("===== dmesg (last 3000 lines; optional) ====="))
        assertTrue(text.contains("===== TV log cleanup (root only) ====="))
        assertTrue(text.contains(TvLogText.CLEAR_TV_LOGS_MARKER))
        assertTrue(text.contains("devmode_enabled=present"))
        assertTrue(text.contains("password=<redacted>"))
        assertTrue(text.contains("token: <redacted>"))
        assertTrue(text.contains("leaked password=<redacted> should be redacted"))
        assertTrue(text.contains("token=<redacted>"))
        assertTrue(text.contains("(skipped: total TV log capture budget reached)"))
        assertFalse(text.contains("hunter2"))
        assertFalse(text.contains("abc123"))
        assertFalse(text.contains("topsecret"))
    }

    @Test
    fun buildDiagnosticsTextHandlesFailureWithoutConnection() {
        val text = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                detection = null,
                session = null,
                attempts = listOf("root@192.0.2.15:22 (${TvLogText.KeySource.PER_INSTALL.authLabel}): authentication failed"),
                outcomes = emptyList(),
                legacyLineCount = 0,
                messagesLineCount = 0,
                legacyFileIncluded = false,
                messagesFileIncluded = false,
                warnings = listOf("TV logs were not captured: root SSH (22) failed (key rejected) and no Developer Mode password is saved"),
                notes = listOf("root SSH (22) failed (key rejected) and no Developer Mode password is saved for SSH 9922 (user \"prisoner\")"),
                logsCleared = false,
                clearLogsNote = "TV logs were not captured",
            ),
        )
        assertTrue(text.contains("Status: TV logs not captured"))
        assertTrue(text.contains("Detection: not available"))
        assertTrue(text.contains("Capture session: not connected"))
        assertTrue(text.contains("Detection was not available for this capture."))
        assertTrue(text.contains("(no commands were run)"))
        assertTrue(text.contains("Legacy log: 0 line(s) · logs/tv-legacy-log.txt not included (no lines)"))
        assertTrue(text.contains("TV log cleanup: not cleared (TV logs were not captured)"))
        assertTrue(text.contains("root SSH (22) failed (key rejected)"))
        assertFalse(text.contains("===== Identity"))
    }

    @Test
    fun buildDiagnosticsTextCapsTheFileButKeepsWarningsAtTheTop() {
        val huge = "x".repeat(TvLogText.MAX_DIAGNOSTICS_CHARS + 100_000)
        val text = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                detection = TvLogText.Detection(tvIp = "192.0.2.15"),
                session = null,
                attempts = emptyList(),
                outcomes = listOf(outcome(TvLogText.ID_DMESG, output = huge, rawBytes = huge.length)),
                legacyLineCount = 0,
                messagesLineCount = 0,
                legacyFileIncluded = false,
                messagesFileIncluded = false,
                warnings = listOf("important warning"),
                notes = emptyList(),
                clearLogsNote = "clearing is turned off",
            ),
        )
        assertTrue(text.length <= TvLogText.MAX_DIAGNOSTICS_CHARS + 200)
        assertTrue(text.contains("truncated at ${TvLogText.MAX_DIAGNOSTICS_CHARS} chars"))
        assertTrue(text.contains("Warnings (1):"))
        assertTrue(text.contains("- important warning"))
        assertTrue(text.contains("TV log cleanup: not cleared (clearing is turned off)"))
    }

    // ── Post-fetch TV log cleanup ─────────────────────────────────────────────

    @Test
    fun clearTvLogsCommandOnlyTouchesTargetLogsAndSyncs() {
        val command = TvLogText.CLEAR_TV_LOGS_COMMAND
        assertTrue(command.contains("if [ -e /var/log/legacy-log ]; then : > /var/log/legacy-log || exit 1; fi"))
        assertTrue(command.contains("if [ -e /var/log/messages ]; then : > /var/log/messages || exit 1; fi"))
        assertTrue(
            command.contains(
                "rm -f /var/log/legacy-log.[0-9]*.gz /var/log/messages.[0-9]*.gz /var/log/messages.[0-9]* || exit 1",
            ),
        )
        assertTrue(command.contains("sync || exit 1"))
        assertTrue(command.endsWith("echo ${TvLogText.CLEAR_TV_LOGS_MARKER}"))
        assertEquals("only the two current logs are truncated", 2, Regex(": >").findAll(command).count())

        // Every /var/log path referenced by the command is one of the intended patterns.
        val allowed = setOf(
            "/var/log/legacy-log",
            "/var/log/legacy-log.[0-9]*.gz",
            "/var/log/messages",
            "/var/log/messages.[0-9]*.gz",
            "/var/log/messages.[0-9]*",
        )
        val referenced = Regex("""/var/log/[^\s;|&]+""").findAll(command).map { it.value }.toSet()
        assertEquals(allowed, referenced)
        assertFalse("no recursive removal", command.contains("rm -rf"))
        assertFalse("no broad /var/log glob", command.contains("/var/log/*"))
        assertFalse("no temp files on the TV", command.contains("mktemp") || command.contains(".tmp") || command.contains("tee "))
        assertFalse("no dmesg clear", command.contains("dmesg"))

        val spec = TvLogText.CLEAR_TV_LOGS_SPEC
        assertEquals(TvLogText.ID_CLEAR_LOGS, spec.id)
        assertEquals(TvLogText.CLEAR_TV_LOGS_COMMAND, spec.command)
        assertEquals(spec, TvLogText.specById(TvLogText.ID_CLEAR_LOGS))
        assertTrue(spec.timeoutMs in 1_000L..6_000L)
        assertTrue(spec.timeoutMs <= TvLogText.TOTAL_BUDGET_MS)
        assertTrue(spec.maxBytes in 512..2_048)
        assertNotNull(spec.diagnosticsSection)
        assertNull(spec.tailBytes)
        assertFalse(spec.keepTail)
        assertTrue("cleanup must not run in the fixed capture loop", TvLogText.CAPTURE_COMMANDS.none { it.id == spec.id })
        assertTrue(TvLogText.CLEAR_TV_LOGS_MIN_BUDGET_MS <= spec.timeoutMs)
        assertTrue(TvLogText.CLEAR_TV_LOGS_TIMEOUT_MS <= 6_000L)
    }

    @Test
    fun clearLogsGatingRequiresToggleRootFetchedContentAndBudget() {
        val minBudget = TvLogText.CLEAR_TV_LOGS_MIN_BUDGET_MS
        fun reason(
            clearAfterFetch: Boolean = true,
            rootAuth: Boolean = true,
            uid: Int? = 0,
            fetchedLogSections: Int = 1,
            remainingBudgetMs: Long = 5_000L,
            developerMode: Boolean = false,
            sessionConnected: Boolean = true,
        ) = TvLogText.clearLogsSkipReason(
            clearAfterFetch = clearAfterFetch,
            rootAuth = rootAuth,
            uid = uid,
            fetchedLogSections = fetchedLogSections,
            remainingBudgetMs = remainingBudgetMs,
            developerMode = developerMode,
            sessionConnected = sessionConnected,
        )

        // Allowed only with the toggle on, root SSH as uid=0, fetched content and budget left.
        assertNull(reason(remainingBudgetMs = minBudget))
        assertTrue(TvLogText.shouldClearFetchedLogs(true, true, 0, 1, minBudget))

        assertEquals("clearing is turned off", reason(clearAfterFetch = false))
        assertFalse(TvLogText.shouldClearFetchedLogs(false, true, 0, 1, 5_000))
        // The toggle-off reason wins over every other missing condition.
        assertEquals(
            "clearing is turned off",
            reason(clearAfterFetch = false, rootAuth = false, uid = 1001, fetchedLogSections = 0, remainingBudgetMs = 0),
        )

        assertEquals("SSH session closed before clearing", reason(sessionConnected = false))
        assertFalse(TvLogText.shouldClearFetchedLogs(true, true, 0, 1, 5_000, sessionConnected = false))

        assertEquals("Developer Mode SSH is not root", reason(rootAuth = false, uid = 1001, developerMode = true))
        assertFalse(TvLogText.shouldClearFetchedLogs(true, false, 1001, 1, 5_000, developerMode = true))
        assertEquals("not root, uid=1001", reason(rootAuth = false, uid = 1001))
        assertEquals("root SSH on port 22 with uid=0 was not used", reason(rootAuth = false, uid = null))
        assertFalse(TvLogText.shouldClearFetchedLogs(true, false, null, 1, 5_000))

        assertEquals("no legacy-log or messages section was fetched successfully", reason(fetchedLogSections = 0))
        assertEquals("no legacy-log or messages section was fetched successfully", reason(fetchedLogSections = -1))
        assertFalse(TvLogText.shouldClearFetchedLogs(true, true, 0, 0, 5_000))

        assertEquals("capture budget reached", reason(remainingBudgetMs = minBudget - 1))
        assertEquals("capture budget reached", reason(remainingBudgetMs = -50))
        assertFalse(TvLogText.shouldClearFetchedLogs(true, true, 0, 1, minBudget - 1))
    }

    @Test
    fun onlySuccessfulNonEmptyLogSectionsCountTowardClearing() {
        val current = logSection(TvLogText.ID_LEGACY_CURRENT, listOf("line"))
        val rotatedEmpty = logSection(TvLogText.ID_LEGACY_ROTATED0, emptyList(), exitCode = 0)
        val skipped = logSection(
            TvLogText.ID_LEGACY_ROTATED1,
            emptyList(),
            error = "skipped: total TV log capture budget reached",
            exitCode = null,
        )
        val timedOut = logSection(
            TvLogText.ID_MESSAGES_CURRENT,
            listOf("partial"),
            exitCode = null,
            timedOut = true,
            error = "timed out after 8.00 s",
        )
        val failedWithLines = logSection(TvLogText.ID_MESSAGES_ROTATED0, listOf("line"), exitCode = 1, error = "exit code 1")

        assertTrue(TvLogText.fetchedLogSectionSucceeded(current))
        assertFalse(TvLogText.fetchedLogSectionSucceeded(rotatedEmpty))
        assertFalse(TvLogText.fetchedLogSectionSucceeded(skipped))
        assertFalse(TvLogText.fetchedLogSectionSucceeded(timedOut))
        assertFalse(TvLogText.fetchedLogSectionSucceeded(failedWithLines))

        assertEquals(
            1,
            TvLogText.countFetchedLogSections(listOf(current, rotatedEmpty, skipped, timedOut, failedWithLines)),
        )
        assertEquals(0, TvLogText.countFetchedLogSections(listOf(rotatedEmpty, skipped)))
        assertEquals(
            2,
            TvLogText.countFetchedLogSections(
                listOf(current, logSection(TvLogText.ID_MESSAGES_CURRENT, listOf("message"))),
            ),
        )
        // A server that does not report an exit status still counts when content was fetched.
        assertTrue(
            TvLogText.fetchedLogSectionSucceeded(
                logSection(TvLogText.ID_LEGACY_CURRENT, listOf("line"), exitCode = null),
            ),
        )
    }

    @Test
    fun cleanupOutcomeAndNoteHelpersReportSuccessSkipAndRedact() {
        assertTrue(TvLogText.clearLogsCommandSucceeded(outcome(TvLogText.ID_CLEAR_LOGS, output = TvLogText.CLEAR_TV_LOGS_MARKER)))
        assertFalse(TvLogText.clearLogsCommandSucceeded(outcome(TvLogText.ID_CLEAR_LOGS, output = "")))
        assertFalse(
            TvLogText.clearLogsCommandSucceeded(
                outcome(TvLogText.ID_CLEAR_LOGS, output = TvLogText.CLEAR_TV_LOGS_MARKER, timedOut = true),
            ),
        )
        assertFalse(
            TvLogText.clearLogsCommandSucceeded(
                outcome(TvLogText.ID_CLEAR_LOGS, output = TvLogText.CLEAR_TV_LOGS_MARKER, error = "exit code 1"),
            ),
        )
        assertFalse(
            TvLogText.clearLogsCommandSucceeded(
                outcome(TvLogText.ID_CLEAR_LOGS, output = TvLogText.CLEAR_TV_LOGS_MARKER, exitCode = 1),
            ),
        )
        assertFalse(
            TvLogText.clearLogsCommandSucceeded(
                outcome(TvLogText.ID_CLEAR_LOGS, skippedReason = "clearing is turned off"),
            ),
        )

        assertEquals("cleanup command timed out", TvLogText.clearLogsFailureNote(outcome(TvLogText.ID_CLEAR_LOGS, timedOut = true)))
        assertEquals(
            "cleanup command failed: rm: password=<redacted> denied",
            TvLogText.clearLogsFailureNote(
                outcome(TvLogText.ID_CLEAR_LOGS, exitCode = 1, error = "rm: password=hunter2 denied"),
            ),
        )
        assertEquals(
            "cleanup command did not confirm completion",
            TvLogText.clearLogsFailureNote(outcome(TvLogText.ID_CLEAR_LOGS)),
        )

        assertEquals(
            "TV log cleanup: cleared on TV (${TvLogText.CLEAR_TV_LOGS_DONE_NOTE})",
            TvLogText.clearLogsStatusLine(true, TvLogText.CLEAR_TV_LOGS_DONE_NOTE),
        )
        assertEquals(
            "TV log cleanup: not cleared (clearing is turned off)",
            TvLogText.clearLogsStatusLine(false, "clearing is turned off"),
        )
        assertEquals("TV log cleanup: not cleared (skipped)", TvLogText.clearLogsStatusLine(false, null))
        assertTrue(TvLogText.clearLogsStatusLine(false, "token=abc123").contains("token=<redacted>"))

        assertEquals("; TV logs cleared on TV", TvLogText.clearLogsNoteSuffix(true, TvLogText.CLEAR_TV_LOGS_DONE_NOTE))
        assertEquals(
            "; TV logs not cleared (Developer Mode SSH is not root)",
            TvLogText.clearLogsNoteSuffix(false, "Developer Mode SSH is not root"),
        )
        assertEquals("; TV logs not cleared (skipped)", TvLogText.clearLogsNoteSuffix(false, "  "))
        assertFalse(TvLogText.clearLogsNoteSuffix(true, "secret=hunter2").contains("hunter2"))
    }

    @Test
    fun buildDiagnosticsTextShowsNotClearedReasonAndRedactsIt() {
        val text = TvLogText.buildDiagnosticsText(
            TvLogText.DiagnosticsInput(
                generated = "now",
                app = "app",
                tvName = "TV",
                tvIp = "192.0.2.15",
                detection = TvLogText.Detection(tvIp = "192.0.2.15"),
                session = null,
                attempts = emptyList(),
                outcomes = listOf(
                    outcome(TvLogText.ID_CLEAR_LOGS, skippedReason = "not root, uid=1001"),
                ),
                legacyLineCount = 0,
                messagesLineCount = 0,
                legacyFileIncluded = false,
                messagesFileIncluded = false,
                warnings = emptyList(),
                notes = emptyList(),
                logsCleared = false,
                clearLogsNote = "cleanup command failed: password=hunter2",
            ),
        )
        assertTrue(text.contains("TV log cleanup: not cleared (cleanup command failed: password=<redacted>)"))
        assertTrue(text.contains("[SKIPPED] Clear fetched TV logs (root only) · skipped: not root, uid=1001"))
        assertFalse(text.contains("hunter2"))
    }

    @Test
    fun countAndDurationHelpers() {
        assertEquals(0, TvLogText.countLines(""))
        assertEquals(1, TvLogText.countLines("a"))
        assertEquals(2, TvLogText.countLines("a\nb\n"))
        assertEquals(2, TvLogText.countLines("a\nb"))
        assertEquals("0 ms", TvLogText.durationText(-5))
        assertEquals("37 ms", TvLogText.durationText(37))
        assertEquals("1.18 s", TvLogText.durationText(1_180))
        assertEquals("8.00 s", TvLogText.durationText(8_000))
    }
}
