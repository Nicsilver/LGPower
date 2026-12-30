package com.nic.lgpower

import java.util.Locale

/**
 * Pure text helpers for the in-app "Logs & diagnostics" screen.
 *
 * Everything here is Android-free so the parsing, category filtering, source
 * merging and secret redaction are pinned by plain JVM unit tests. The Android
 * side (logcat capture, device/settings/TV queries, ZIP export) lives in
 * [Diagnostics].
 */
object DiagText {

    enum class Category { AUDIO, VIDEO, CAST }

    /** One parsed `logcat -v threadtime` line. */
    data class ParsedLogLine(
        val timestamp: String,
        val pid: Int,
        val tid: Int,
        val level: Char,
        val tag: String,
        val message: String,
    )

    // `12-30 05:25:04.123  1234  1234 I CastService: message` (tag/message split separately).
    private val THREADTIME = Regex(
        """^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEFA])\s+(.*)$""",
    )

    /** App diagnostic event lines written by [com.nic.lgpower.cast.DiagLog]. */
    private val DIAG_LINE = Regex(
        """^(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+\[([a-z0-9_]+)]\s+(.*)$""",
    )

    private const val DIAG_TAG = "lgpowerdiag"

    // Mixed service tags appear in every view: session setup, bitrate choices and
    // encoder failures all matter when reading any one category.
    private val sharedTags = setOf(
        "castservice", "chromecastservice", "lgcast", "lgcastservice", "lgcastcontroller",
        "castquality", "mirrorsession",
    )

    private val audioTags = sharedTags + setOf(
        "audioencoder", "airplayeldaudiosource", "audioencoderframesource", "audioencodercapture",
        "fdkeldaudioencoder", "fdkeld", "fdkeldencoder", "aaceldaudioencoder",
        "audiocodecsupport", "audiopcmsource", "audiostream", "modernaudiostream",
        "raopaudiostream", "raopsession", "receivervolume", "eventchannel", "castvolume",
        "castaudiomonitor", "audioplaybackcapture", "audiocipher", "audiocontrolserver",
        "audiolatencyfeedback", "audiomanager", "audiorecord", "audiotrack", "audioflinger",
        "audioservice", "audio",
    )

    private val videoTags = sharedTags + setOf(
        "screenencoder", "videoencoderframesource", "mirrorpump", "screencapture",
        "letterboxcompositor", "mirrorstream", "lgpowercast", "videoencoder",
        "mediaprojection", "virtualdisplay",
    )

    private val castTags = sharedTags + setOf(
        "castcontroller", "castactivity", "castvolumemonitor", "castvolume", "castaudiomonitor",
        "mirrorpump", "mirrorstream", "lgpowercast", "webosclient", "eventchannel",
        "receivervolume", "airplay2session", "legacyhapsessionsetup", "modernsessionsetup",
        "pairsetup", "pairverify", "transientpairsetup", "rtspclient", "timingserver",
        "audiocontrolserver", "receiverdiscovery", "connectsdk", "connect sdk",
        "connect sdk socket", "mirroringservice", "screencapture", "screenencoder",
        "audioencoder", "audiocodecsupport", "airplayeldaudiosource", "modernaudiostream",
        "audiostream", "videoencoderframesource", "fdkeldaudioencoder", "fdkeld",
        "androidruntime",
    )

    private val AUDIO_KEYWORDS = Regex(
        "(?i)(\\baudio\\b|aac|aac-?eld|\\beld\\b|alac|\\bpcm\\b|raop|receiver.?volume|" +
            "\\bvolume\\b|\\bmute[d]?\\b|sound|audiorecord|audiotrack|audioplayback|fdk|" +
            "sample.?rate|samples.?per.?frame|44\\.1|48\\s?khz|audio: (live|silent|quiet|capturing|unavailable|off))",
    )

    private val VIDEO_KEYWORDS = Regex(
        "(?i)(\\bvideo\\b|h\\.?264|\\bavc\\b|hevc|h\\.?265|\\bvp9\\b|\\bencode[sd]?\\b|\\bencoding\\b|mirrorpump|" +
            "screen.?capture|virtual display|compositor|frame.?rate|\\bfps\\b|bitrate|\\bsurface\\b|" +
            "codec|mediaprojection|\\brtp\\b|key.?frame|\\bidr\\b|\\bsps\\b|\\bpps\\b|\\bvps\\b|" +
            "letterbox|resolution|1920x1080|1280x720|3840|1080p|720p|\\b4k\\b)",
    )

    private val CAST_KEYWORDS = Regex(
        "(?i)(\\bcast\\b|casting|airplay|chromecast|lgcast|lg cast|appcasting|screen.?share|" +
            "connectsdk|connect sdk|ssap|webos|mirror|pair(ing|ed|setup|verify)?\\b|session|" +
            "stream|handshake|receiver|rtsp|projection|teardown|volume|audio: )",
    )

    private fun tagsFor(category: Category): Set<String> = when (category) {
        Category.AUDIO -> audioTags
        Category.VIDEO -> videoTags
        Category.CAST -> castTags
    }

    private fun keywordsFor(category: Category): Regex = when (category) {
        Category.AUDIO -> AUDIO_KEYWORDS
        Category.VIDEO -> VIDEO_KEYWORDS
        Category.CAST -> CAST_KEYWORDS
    }

    /**
     * Parses a `logcat -v threadtime` line. Native/AOSP tags are padded with spaces; the
     * tag is everything before the first colon after the priority column.
     */
    fun parseLogcatLine(line: String): ParsedLogLine? {
        val m = THREADTIME.matchEntire(line.trimEnd()) ?: return null
        val rest = m.groupValues[5]
        val colon = rest.indexOf(':')
        val tag: String
        val message: String
        if (colon >= 0) {
            tag = rest.substring(0, colon).trim()
            message = rest.substring(colon + 1).trimStart()
        } else {
            tag = ""
            message = rest.trim()
        }
        return ParsedLogLine(
            timestamp = m.groupValues[1],
            pid = m.groupValues[2].toIntOrNull() ?: -1,
            tid = m.groupValues[3].toIntOrNull() ?: -1,
            level = m.groupValues[4][0],
            tag = tag,
            message = message,
        )
    }

    /** True when [line] is one of [com.nic.lgpower.cast.DiagLog]'s event lines. */
    fun isDiagEventLine(line: String): Boolean = DIAG_LINE.matches(line.trimEnd())

    /** Category of an app diagnostic event, parsed from its `[category]` prefix (or null). */
    fun diagEventCategory(line: String): String? =
        DIAG_LINE.matchEntire(line.trimEnd())?.groupValues?.get(2)

    /** Whether [line] should appear in the [category] filtered view. */
    fun matchesCategory(line: String, category: Category): Boolean {
        val trimmed = line.trimEnd()
        if (trimmed.isEmpty()) return false
        // Section headers injected by the exporter are not log lines.
        if (trimmed.startsWith("=====") || trimmed.startsWith("#")) return false
        val parsed = parseLogcatLine(trimmed)
        if (parsed != null) {
            val tag = parsed.tag.lowercase(Locale.ROOT)
            // App diagnostic events are appended as their own section to each view.
            if (tag == DIAG_TAG) return false
            if (tag in tagsFor(category)) return true
            return keywordsFor(category).containsMatchIn("${parsed.tag} ${parsed.message}")
        }
        // Non-threadtime lines: match the raw text (e.g. plain native lines or stray diag lines).
        if (isDiagEventLine(trimmed)) return false
        return keywordsFor(category).containsMatchIn(trimmed)
    }

    fun filterLogcat(lines: List<String>, category: Category): List<String> =
        lines.filter { matchesCategory(it, category) }

    /**
     * Merges lines from several sources, removing occurrences that already appeared in an
     * earlier source while keeping genuine duplicate lines inside one source. Used to combine
     * continuous capture files, the in-memory ring and a fresh `logcat -d` dump.
     */
    fun mergeUnique(sources: List<List<String>>): List<String> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<String>()
        for (source in sources) {
            val local = HashMap<String, Int>()
            for (line in source) {
                val n = local.getOrDefault(line, 0) + 1
                local[line] = n
                if (n <= seen.getOrDefault(line, 0)) continue
                out.add(line)
            }
            for ((line, count) in local) seen[line] = seen.getOrDefault(line, 0) + count
        }
        return out
    }

    /** Lines from [candidate] whose occurrences are not already accounted for in [existing]. */
    fun onlyIn(candidate: List<String>, existing: List<String>): List<String> {
        val remaining = HashMap<String, Int>()
        for (line in existing) remaining[line] = remaining.getOrDefault(line, 0) + 1
        val out = ArrayList<String>()
        for (line in candidate) {
            val left = remaining.getOrDefault(line, 0)
            if (left > 0) {
                remaining[line] = left - 1
            } else {
                out.add(line)
            }
        }
        return out
    }

    /** Keeps the last [maxLines] lines and at most [maxChars] characters (tail-first). */
    fun capTail(lines: List<String>, maxLines: Int, maxChars: Int): List<String> {
        if (maxLines <= 0 || maxChars <= 0) return emptyList()
        val tail = if (lines.size > maxLines) lines.subList(lines.size - maxLines, lines.size) else lines
        var chars = 0
        var start = tail.size
        while (start > 0) {
            val len = tail[start - 1].length + 1
            if (chars + len > maxChars) break
            chars += len
            start--
        }
        return ArrayList(tail.subList(start, tail.size))
    }

    // ── Redaction ──────────────────────────────────────────────────────────────

    private const val JSON_KEYS =
        "client[_-]?key|client[_-]?seed|pairing[_-]?key|pairing[_-]?data|pairing[_-]?secret|" +
            "service[_-]?key|private[_-]?key|session[_-]?key|access[_-]?token|refresh[_-]?token|" +
            "auth[_-]?token|client[_-]?secret|secret|token|password|passwd|passphrase|" +
            "authorization|credential[s]?|seed|key"

    private const val ASSIGN_KEYS =
        "client[_-]?key|client[_-]?seed|pairing[_-]?key|pairing[_-]?data|pairing[_-]?secret|" +
            "service[_-]?key|private[_-]?key|session[_-]?key|access[_-]?token|refresh[_-]?token|" +
            "auth[_-]?token|client[_-]?secret|secret|token|password|passwd|passphrase|" +
            "authorization|credential[s]?|seed"

    private val JSON_SECRET = Regex(
        "(?i)\"($JSON_KEYS)\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"",
    )

    private val ASSIGN_SECRET = Regex(
        "(?i)\\b($ASSIGN_KEYS)\\b(\\s*[=:]\\s*)(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;]+)",
    )

    private val BEARER = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+")

    // Header values run to the end of the line: masking only the first token would leak
    // e.g. `Authorization: Basic <base64>` or `Bearer <token>`'s second half.
    private val HEADER_SECRET = Regex(
        "(?i)((?:authorization|x-[a-z-]*(?:key|token|secret)|proxy-authorization)\\s*:\\s*)[^\\r\\n]+",
    )

    private val SENSITIVE_KEY = Regex(
        "(?i)(client.?key|client.?seed|pairing|password|passwd|passphrase|secret|token|" +
            "credential|private.?key|service.?key|session.?key|(^|[_-])key($|[_-])|^key$|^seed$)",
    )

    /** True when a preference key's value must never be exported. */
    fun isSensitiveKey(key: String): Boolean = SENSITIVE_KEY.containsMatchIn(key)

    /** Redacts keys, seeds, passwords, tokens and pairing credentials from free text. */
    fun redact(value: String): String {
        if (value.isEmpty()) return value
        // Order matters: whole authorization headers and Bearer tokens are masked before the
        // key=value pass so only the first word of "Bearer <token>" cannot survive.
        var out = BEARER.replace(value) { m -> "${m.groupValues[1]}<redacted>" }
        out = HEADER_SECRET.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        out = JSON_SECRET.replace(out) { m -> "\"${m.groupValues[1]}\":\"<redacted>\"" }
        out = ASSIGN_SECRET.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}<redacted>" }
        return out
    }

    /** One `key = value` line for settings.txt; sensitive keys never reveal their value. */
    fun settingLine(key: String, value: String?): String {
        val shown = when {
            isSensitiveKey(key) -> "<redacted>"
            value == null -> "<not set>"
            value.isEmpty() -> "<empty>"
            else -> redact(value)
        }
        return "$key = $shown"
    }

    /** "30 Mbps" / "16.5 Mbps" / "500 kbps" from bits per second. */
    fun bitrateText(bps: Int?): String {
        if (bps == null || bps <= 0) return "auto"
        if (bps >= 1_000_000) {
            val mbps = bps / 1_000_000.0
            val whole = mbps.toInt()
            return if (mbps == whole.toDouble()) "$whole Mbps"
            else String.format(Locale.US, "%.1f Mbps", mbps)
        }
        return "${(bps + 500) / 1000} kbps"
    }

    /** "950 B" / "12.3 KB" / "4.5 MB". */
    fun bytesText(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
