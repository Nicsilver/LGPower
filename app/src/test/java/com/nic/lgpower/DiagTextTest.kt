package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagTextTest {

    // ── Parsing ───────────────────────────────────────────────────────────────

    @Test
    fun parsesThreadtimeLines() {
        val parsed = DiagText.parseLogcatLine(
            "12-30 05:25:04.123  1234  5678 I CastService: Audio source: AAC_ELD (capture=AudioPlaybackCapture)",
        )
        assertNotNull(parsed)
        assertEquals("12-30 05:25:04.123", parsed!!.timestamp)
        assertEquals(1234, parsed.pid)
        assertEquals(5678, parsed.tid)
        assertEquals('I', parsed.level)
        assertEquals("CastService", parsed.tag)
        assertEquals("Audio source: AAC_ELD (capture=AudioPlaybackCapture)", parsed.message)

        val padded = DiagText.parseLogcatLine("12-30 05:25:04.124  1234  1234 W AudioFlinger: underrun")
        assertNotNull(padded)
        assertEquals("AudioFlinger", padded!!.tag)
        assertEquals("underrun", padded.message)

        assertNull(DiagText.parseLogcatLine("--------- beginning of main"))
        assertNull(DiagText.parseLogcatLine("2026-12-30 05:25:04.123 [cast] start_requested method=airplay"))
    }

    @Test
    fun parsesAppDiagnosticLines() {
        val line = "2026-12-30 05:25:04.123 [cast] start_requested method=airplay tv=\"LG TV\""
        assertTrue(DiagText.isDiagEventLine(line))
        assertEquals("cast", DiagText.diagEventCategory(line))
        assertFalse(DiagText.isDiagEventLine("12-30 05:25:04.123  1234  1234 I CastService: hi"))
        assertNull(DiagText.diagEventCategory("hello"))
    }

    // ── Category filtering ────────────────────────────────────────────────────

    private val sampleLogs = listOf(
        "12-30 05:25:04.000  1234  1234 I CastService: Starting AirPlay cast to 192.168.1.15",
        "12-30 05:25:04.001  1234  1235 I AirPlayEldAudioSource: AirPlay audio encoder active: bundled software FDK AAC-ELD",
        "12-30 05:25:04.002  1234  1235 I ScreenEncoder: configured 1920x1080@60 30 Mbps",
        "12-30 05:25:04.003  1234  1236 I ReceiverVolume: TV volume changed to 42",
        "12-30 05:25:04.004  1234  1234 D WebOsClient: SSAP response ok",
        "12-30 05:25:04.005  1234  1234 I LGPowerDiag: [cast] quality_selected method=airplay",
        "12-30 05:25:04.006  1234  1234 I AndroidRuntime: FATAL EXCEPTION: main",
        "12-30 05:25:04.007  1234  1234 I SomeRandomTag: nothing relevant here",
        "12-30 05:25:04.008  1234  1234 I ChromecastService: receiver app launched",
        "===== logcat matches =====",
    )

    @Test
    fun audioViewUsesAudioTagsAndKeywords() {
        val audio = DiagText.filterLogcat(sampleLogs, DiagText.Category.AUDIO)
        val joined = audio.joinToString("\n")
        assertTrue(joined.contains("AirPlayEldAudioSource: AirPlay audio encoder active"))
        assertTrue(joined.contains("ReceiverVolume: TV volume changed"))
        // Shared session tags carry audio context; the diagnostic lines are appended separately.
        assertTrue(joined.contains("CastService: Starting AirPlay"))
        assertFalse(joined.contains("SomeRandomTag"))
        assertFalse(joined.contains("LGPowerDiag"))
        assertFalse(joined.contains("====="))
    }

    @Test
    fun audioViewKeepsEncoderPathAndFallbackDiagnostics() {
        val lines = listOf(
            "12-30 05:25:04.000  1234  1234 I CastService: AirPlay audio encoder order: hardware AAC-ELD (vendor.hw.eld) -> bundled software FDK AAC-ELD",
            "12-30 05:25:04.001  1234  1234 I AirPlayEldAudioSource: AirPlay audio encoder active: hardware AAC-ELD (vendor.hw.eld)",
            "12-30 05:25:04.002  1234  1234 W AirPlayEldAudioSource: AirPlay AAC-ELD encoder hardware AAC-ELD (vendor.hw.eld) failed before audio started; falling back to bundled software FDK AAC-ELD",
            "12-30 05:25:04.003  1234  1234 W FdkEldAudioEncoder: FDK AAC-ELD playback capture started",
        )
        val joined = DiagText.filterLogcat(lines, DiagText.Category.AUDIO).joinToString("\n")
        assertTrue(joined.contains("hardware AAC-ELD (vendor.hw.eld)"))
        assertTrue(joined.contains("falling back to bundled software FDK AAC-ELD"))
        assertTrue(joined.contains("FdkEldAudioEncoder: FDK AAC-ELD playback capture started"))
    }

    @Test
    fun videoViewUsesVideoTagsAndKeywords() {
        val video = DiagText.filterLogcat(sampleLogs, DiagText.Category.VIDEO)
        val joined = video.joinToString("\n")
        assertTrue(joined.contains("ScreenEncoder: configured 1920x1080@60 30 Mbps"))
        assertTrue(joined.contains("CastService: Starting AirPlay"))
        assertFalse(joined.contains("SomeRandomTag"))
        assertFalse(joined.contains("LGPowerDiag"))
    }

    @Test
    fun castViewUsesCastTagsAndKeywords() {
        val cast = DiagText.filterLogcat(sampleLogs, DiagText.Category.CAST)
        val joined = cast.joinToString("\n")
        assertTrue(joined.contains("CastService: Starting AirPlay"))
        assertTrue(joined.contains("WebOsClient: SSAP response ok"))
        assertTrue(joined.contains("ChromecastService: receiver app launched"))
        assertTrue(joined.contains("AndroidRuntime: FATAL EXCEPTION"))
        assertFalse(joined.contains("SomeRandomTag"))
        assertFalse(joined.contains("LGPowerDiag"))
    }

    // ── Merging / capping ─────────────────────────────────────────────────────

    @Test
    fun mergeUniqueKeepsDuplicatesWithinOneSourceAndDropsCopiesAcrossSources() {
        val previous = listOf("A", "B", "B")
        val current = listOf("B", "C", "C")
        val ring = listOf("B", "C", "D")
        val merged = DiagText.mergeUnique(listOf(previous, current, ring))
        assertEquals(listOf("A", "B", "B", "C", "C", "D"), merged)
    }

    @Test
    fun onlyInReturnsMultisetDifference() {
        val existing = listOf("A", "B", "B")
        val candidate = listOf("A", "B", "B", "B", "C", "A")
        assertEquals(listOf("B", "C", "A"), DiagText.onlyIn(candidate, existing))
    }

    @Test
    fun capTailKeepsNewestLinesAndRespectsCharLimit() {
        val lines = (1..10).map { "line$it" }
        assertEquals(listOf("line8", "line9", "line10"), DiagText.capTail(lines, 3, 10_000))
        assertEquals(listOf("line9", "line10"), DiagText.capTail(lines, 10, 14))
        assertEquals(emptyList<String>(), DiagText.capTail(lines, 0, 100))
    }

    // ── Redaction ─────────────────────────────────────────────────────────────

    @Test
    fun redactsJsonKeysSeedsAndPasswords() {
        val tvs = """{"tvs":[{"id":"x","name":"Living Room","ip":"192.168.1.15","mac":"aa:bb:cc:dd:ee:ff","key":"SUPER_SECRET_KEY"}]}"""
        val redactedTvs = DiagText.redact(tvs)
        assertFalse(redactedTvs.contains("SUPER_SECRET_KEY"))
        assertTrue(redactedTvs.contains("\"key\":\"<redacted>\""))
        assertTrue(redactedTvs.contains("192.168.1.15"))
        assertTrue(redactedTvs.contains("Living Room"))

        val credentials = """{"clientKey":"ck-123","clientSeed":"BASE64SEED==","pairingKey":"pk-9","name":"TV"}"""
        val redacted = DiagText.redact(credentials)
        assertFalse(redacted.contains("ck-123"))
        assertFalse(redacted.contains("BASE64SEED"))
        assertFalse(redacted.contains("pk-9"))
        assertTrue(redacted.contains("\"clientKey\":\"<redacted>\""))
        assertTrue(redacted.contains("\"name\":\"TV\""))
    }

    @Test
    fun redactsAssignmentsBearerTokensAndHeaders() {
        val line = "client_key=abc123 password=hunter2 pairing_key=pk token=tok123 service_key=sk"
        val redacted = DiagText.redact(line)
        for (secret in listOf("abc123", "hunter2", "pk", "tok123", "sk")) {
            assertFalse("leaked $secret in: $redacted", redacted.contains(secret))
        }
        assertTrue(redacted.contains("client_key=<redacted>"))
        assertTrue(redacted.contains("password=<redacted>"))

        val auth = DiagText.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        assertFalse(auth.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(auth.contains("<redacted>"))

        val basic = DiagText.redact("Authorization: Basic dXNlcjpwYXNz")
        assertFalse(basic.contains("dXNlcjpwYXNz"))

        val xKey = DiagText.redact("x-api-key: secret-value-42")
        assertFalse(xKey.contains("secret-value-42"))
        assertTrue(xKey.contains("x-api-key: <redacted>"))
    }

    @Test
    fun leavesSafeContextAlone() {
        val safe = "Casting to 192.168.1.15 (aa:bb:cc:dd:ee:ff) key frame sent, Super Monkey Ball, client_key absent"
        val out = DiagText.redact(safe)
        assertTrue(out.contains("192.168.1.15"))
        assertTrue(out.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(out.contains("key frame sent"))
        assertTrue(out.contains("Super Monkey Ball"))
    }

    @Test
    fun detectsSensitivePreferenceKeys() {
        assertTrue(DiagText.isSensitiveKey("client_key"))
        assertTrue(DiagText.isSensitiveKey("pairing/receiver-1"))
        assertTrue(DiagText.isSensitiveKey("password/receiver-1"))
        assertTrue(DiagText.isSensitiveKey("serviceKey"))
        assertTrue(DiagText.isSensitiveKey("private_key"))
        assertTrue(DiagText.isSensitiveKey("lgcast_key_192.168.1.15"))
        assertFalse(DiagText.isSensitiveKey("tv_ip"))
        assertFalse(DiagText.isSensitiveKey("volume_link"))
        assertFalse(DiagText.isSensitiveKey("keep_screen_on"))
        assertFalse(DiagText.isSensitiveKey("monkey"))
    }

    @Test
    fun redactsSecretsEchoedInsideLogcatLinesWithoutLosingTheTag() {
        val line = "12-30 05:25:04.123  1234  1234 I WebOsClient: register client_key=abc123 Authorization: Bearer tok.en.sig"
        val out = DiagText.redact(line)
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("tok.en.sig"))
        assertTrue(out.contains("WebOsClient"))
        assertTrue(out.contains("<redacted>"))
        // The tag/message split used by filtering still works after redaction.
        val parsed = DiagText.parseLogcatLine(out)
        assertNotNull(parsed)
        assertEquals("WebOsClient", parsed!!.tag)
        assertTrue(DiagText.matchesCategory(out, DiagText.Category.CAST))
    }

    @Test
    fun settingLineRedactsSensitiveKeysOnly() {
        assertEquals("client_key = <redacted>", DiagText.settingLine("client_key", "abc123"))
        assertEquals("tv_ip = 192.168.1.15", DiagText.settingLine("tv_ip", "192.168.1.15"))
        assertEquals("airplay_quality = best", DiagText.settingLine("airplay_quality", "best"))
        assertEquals("missing = <not set>", DiagText.settingLine("missing", null))
    }

    // ── Formatting ────────────────────────────────────────────────────────────

    @Test
    fun formatsBitratesAndSizes() {
        assertEquals("30 Mbps", DiagText.bitrateText(30_000_000))
        assertEquals("16 Mbps", DiagText.bitrateText(16_000_000))
        assertEquals("8 Mbps", DiagText.bitrateText(8_000_000))
        assertEquals("24 Mbps", DiagText.bitrateText(24_000_000))
        assertEquals("16.5 Mbps", DiagText.bitrateText(16_500_000))
        assertEquals("500 kbps", DiagText.bitrateText(500_000))
        assertEquals("auto", DiagText.bitrateText(null))
        assertEquals("auto", DiagText.bitrateText(0))

        assertEquals("950 B", DiagText.bytesText(950))
        assertEquals("1.0 KB", DiagText.bytesText(1024))
        assertEquals("4.5 MB", DiagText.bytesText(4_718_592))
    }
}
