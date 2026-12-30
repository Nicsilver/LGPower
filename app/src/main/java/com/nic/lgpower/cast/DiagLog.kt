package com.nic.lgpower.cast

import android.content.Context
import android.util.Log
import com.nic.lgpower.DiagText
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App-written diagnostic events for the "Logs & diagnostics" screen.
 *
 * Events are written both to logcat (tag [TAG]) and to a small rotating file under
 * `filesDir/diag/diag.log`, so a useful timeline survives even when logcat capture is
 * unavailable or the process was restarted. Logging must be cheap and must never crash:
 * file errors degrade to logcat-only, and nothing here runs on the capture thread (no
 * feedback loop).
 *
 * Callers log user actions and lifecycle milestones: cast start/stop, quality and audio
 * choices, export/copy, and so on. All values are redacted before writing.
 */
object DiagLog {

    const val TAG = "LGPowerDiag"

    private const val DIR_NAME = "diag"
    private const val FILE_NAME = "diag.log"
    private const val PREVIOUS_NAME = "diag.1.log"
    private const val MAX_FILE_BYTES = 512_000L
    private const val MAX_RECENT_LINES = 800
    private const val MAX_SNAPSHOT_LINES = 6_000
    private const val MAX_VALUE_CHARS = 240

    private val lock = Any()
    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var appContext: Context? = null
    private var writer: BufferedWriter? = null
    private var writtenBytes = 0L
    private var initialized = false
    private val recent = ArrayDeque<String>()

    /** Opens the diagnostic file. Call once from Application.onCreate (and defensively from activities). */
    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            appContext = context.applicationContext
            runCatching { openLocked() }
        }
    }

    /** Records one user/lifecycle event. Safe from any thread and never throws. */
    fun event(category: String, name: String, vararg fields: Pair<String, Any?>) {
        try {
            val cleanCategory = category.lowercase(Locale.ROOT)
                .filter { it.isLetterOrDigit() || it == '_' }
                .ifEmpty { "app" }
            val cleanName = name.lowercase(Locale.ROOT)
                .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                .ifEmpty { "event" }
            val fieldText = fields.joinToString(" ") { (key, value) -> "$key=${fieldValue(value)}" }
            val message = buildString {
                append('[').append(cleanCategory).append("] ").append(cleanName)
                if (fieldText.isNotEmpty()) append(' ').append(fieldText)
            }
            // Mirror to logcat with a stable tag so filtered views and `logcat -d` include it.
            Log.i(TAG, message)
            synchronized(lock) {
                val timestamp = runCatching { clock.format(Date()) }.getOrDefault("")
                val line = "$timestamp $message"
                recent.addLast(line)
                while (recent.size > MAX_RECENT_LINES) recent.removeFirst()
                appendLocked(line)
            }
        } catch (_: Throwable) {
            // Diagnostics must never take the app down.
        }
    }

    /** Flushes any buffered diagnostic lines to disk. */
    fun flush() {
        synchronized(lock) { runCatching { writer?.flush() } }
    }

    /**
     * All recorded diagnostic lines (oldest first), combining the rotating files with the
     * in-memory tail so lines written before a file error are not lost.
     */
    fun snapshotLines(): List<String> {
        synchronized(lock) {
            runCatching { writer?.flush() }
            val fromDisk = ArrayList<String>()
            val dir = appContext?.let { File(it.filesDir, DIR_NAME) }
            if (dir != null) {
                listOf(File(dir, PREVIOUS_NAME), File(dir, FILE_NAME)).forEach { file ->
                    runCatching {
                        if (file.isFile) {
                            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                                lines.forEach { fromDisk.add(it) }
                            }
                        }
                    }
                }
            }
            val merged = DiagText.mergeUnique(listOf(fromDisk, recent.toList()))
            return DiagText.capTail(merged, MAX_SNAPSHOT_LINES, 1_500_000)
        }
    }

    private fun fieldValue(value: Any?): String {
        val raw = when (value) {
            null -> "-"
            is Boolean -> value.toString()
            is Number -> value.toString()
            else -> value.toString()
        }
        val clean = DiagText.redact(
            raw.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim(),
        )
        val cut = if (clean.length > MAX_VALUE_CHARS) clean.take(MAX_VALUE_CHARS) + "…" else clean
        return if (cut.any { it.isWhitespace() } || cut.isEmpty()) {
            "\"${cut.replace('"', '\'')}\""
        } else {
            cut
        }
    }

    private fun openLocked() {
        val context = appContext ?: return
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) return
        val file = File(dir, FILE_NAME)
        if (file.isFile && file.length() > MAX_FILE_BYTES) rotateFilesLocked(dir)
        writer?.let { runCatching { it.close() } }
        writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        writtenBytes = if (file.isFile) file.length() else 0L
    }

    private fun rotateFilesLocked(dir: File) {
        runCatching { writer?.close() }
        writer = null
        val file = File(dir, FILE_NAME)
        val previous = File(dir, PREVIOUS_NAME)
        runCatching {
            if (previous.exists()) previous.delete()
            if (file.exists()) file.renameTo(previous)
        }
        runCatching {
            writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        }
        writtenBytes = if (file.isFile) file.length() else 0L
    }

    private fun appendLocked(line: String) {
        try {
            val context = appContext ?: return
            if (writtenBytes > MAX_FILE_BYTES) {
                rotateFilesLocked(File(context.filesDir, DIR_NAME))
            }
            val w = writer ?: return
            w.write(line)
            w.newLine()
            w.flush()
            writtenBytes += line.length + 1
        } catch (_: Throwable) {
            runCatching { writer?.close() }
            writer = null
        }
    }
}
