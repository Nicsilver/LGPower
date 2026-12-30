package com.nic.lgpower

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure text helpers for "Logs & diagnostics": logcat parsing, category filtering, merging, secret
 * redaction and shared formatting. Android-free; the Android side lives in [Diagnostics].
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
        "audiocontrolserver", "connectsdk", "connect sdk",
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

    /** Parses a `logcat -v threadtime` line; the tag is everything before the first colon. */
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
     * Merges lines from several sources, removing occurrences already seen in an earlier source
     * while keeping genuine duplicates within one source.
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
    // e.g. `Authorization: Basic <base64>` or the second half of a Bearer token.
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
        // Order matters: mask whole headers and Bearer tokens before the key=value pass so no
        // fragment of "Bearer <token>" survives.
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

    /** "950 B" / "12.3 KB" / "4.5 MB". */
    fun bytesText(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    /** Number of lines in [text]; a trailing newline does not add an extra line. */
    fun countLines(text: String): Int =
        if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith("\n")) 0 else 1

    /** `yyyy-MM-dd HH:mm:ss (UTC±HH:MM)` timestamp used in exported files. */
    fun timestamp(timeMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val zone = TimeZone.getDefault()
        format.timeZone = zone
        val offsetMin = zone.getOffset(timeMs) / 60_000
        val sign = if (offsetMin >= 0) "+" else "-"
        val abs = kotlin.math.abs(offsetMin)
        val offset = String.format(Locale.US, "UTC%s%02d:%02d", sign, abs / 60, abs % 60)
        return "${format.format(Date(timeMs))} ($offset)"
    }

    /** App name and version printed in exported files and diagnostics headers. */
    fun appInfo(): String =
        "LG Power ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})"

    /**
     * Fixed-budget byte sink shared by TV and Shizuku capture: retains the last (or first)
     * [maxBytes] bytes. Not thread-safe; one instance per command.
     */
    open class BoundedBytes(private val maxBytes: Int, private val keepTail: Boolean) {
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
}
