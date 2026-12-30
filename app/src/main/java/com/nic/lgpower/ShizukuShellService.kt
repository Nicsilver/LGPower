package com.nic.lgpower

import android.content.Context
import androidx.annotation.Keep
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService used by the optional "System logs (Shizuku)" feature.
 *
 * Shizuku instantiates this class from our APK inside a dedicated `app_process` that runs
 * with the ADB shell UID (2000), or root (0) if the user started Shizuku as root. It is not
 * an Android Service component (no manifest entry is needed): Shizuku's server creates the
 * process and loads the class. Binder calls are limited to read-only diagnostics commands:
 * `logcat -d`, `dumpsys`, `ip -s link` and `getprop`.
 *
 * Output never travels back in one large Binder reply (that would hit the ~1 MB Binder
 * transaction limit for a 30k-line system logcat). [run] keeps the captured output in
 * memory bounded by `maxBytes` and returns small key=value metadata; the app then pulls
 * the bytes in chunks through [readChunk].
 *
 * The service is bound once per export with `daemon(false)` and removed in the export's
 * `finally` block; Shizuku then calls [destroy], which exits this process so no shell
 * `app_process` is left behind.
 */
@Keep
class ShizukuShellService : IShizukuShellService.Stub {

    /** Required by Shizuku (used by Shizuku pre-v13, which cannot pass a Context). */
    constructor() : super()

    /**
     * Preferred constructor on Shizuku v13+. The Context is a package context created by
     * Shizuku; this service does not rely on it, but the constructor must exist and be
     * kept for R8.
     */
    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    private var lastOutput: ByteArray = ByteArray(0)

    @Synchronized
    override fun run(command: String?, timeoutMs: Int, maxBytes: Int, keepTail: Boolean): String {
        val startedAt = System.currentTimeMillis()
        val safeTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val safeMaxBytes = maxBytes.coerceIn(MIN_BYTES, MAX_BYTES)
        val sink = ShizukuLogsText.BoundedByteSink(safeMaxBytes, keepTail)
        var exitCode = -1
        var timedOut = false
        var error: String? = null
        var process: Process? = null
        var reader: Thread? = null
        val cmd = command.orEmpty()
        try {
            if (cmd.isBlank()) {
                error = "empty command"
            } else {
                val builder = ProcessBuilder(SHELL, "-c", cmd).redirectErrorStream(true)
                // UserService processes are plain app_process children; make sure the standard
                // Android binary directories are on PATH even if the inherited environment is bare.
                val env = builder.environment()
                val currentPath = env["PATH"].orEmpty()
                if (currentPath.split(':').none { it == "/system/bin" }) {
                    env["PATH"] = if (currentPath.isBlank()) {
                        "/sbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/odm/bin"
                    } else {
                        "$currentPath:/system/bin:/system/xbin:/vendor/bin:/odm/bin"
                    }
                }
                val started = builder.start()
                process = started
                reader = Thread({
                    try {
                        started.inputStream.use { input ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                sink.append(buffer, 0, n)
                            }
                        }
                    } catch (_: Throwable) {
                        // Process killed on timeout or stream closed; partial output is kept.
                    }
                }, "lgpower-shizuku-output").also {
                    it.isDaemon = true
                    it.start()
                }

                val finished = runCatching { started.waitFor(safeTimeout.toLong(), TimeUnit.MILLISECONDS) }
                    .getOrDefault(false)
                if (!finished) {
                    timedOut = true
                    destroyProcess(started)
                }
                // The pipe normally closes as soon as the process (and its children) exit.
                // If a grandchild still holds the pipe open, stop waiting on it: the reader
                // is a daemon, and closing the stream unblocks it.
                reader.join(1_500L)
                if (reader.isAlive) {
                    runCatching { started.inputStream.close() }
                    reader.join(500L)
                }
                exitCode = if (timedOut) -1 else runCatching { started.exitValue() }.getOrDefault(-1)
            }
        } catch (t: Throwable) {
            error = "${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
            if (process != null && reader != null) {
                // Make sure a failed/timed-out command cannot keep running.
                destroyProcess(process)
            }
        } finally {
            if (process != null) {
                if (timedOut || error != null) {
                    runCatching { process.destroyForcibly() }
                } else {
                    runCatching { process.destroy() }
                }
            }
            if (reader != null && reader.isAlive) {
                runCatching { reader.interrupt() }
            }
        }
        val output = sink.toByteArray()
        lastOutput = output
        val duration = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        return ShizukuLogsText.formatRunMeta(
            ShizukuLogsText.RunMeta(
                exitCode = exitCode,
                timedOut = timedOut,
                bytes = output.size,
                truncated = sink.isTruncated,
                durationMs = duration,
                error = error,
            ),
        )
    }

    @Synchronized
    override fun readChunk(offset: Int, length: Int): ByteArray {
        val output = lastOutput
        if (offset < 0 || offset >= output.size || length <= 0) return ByteArray(0)
        val count = minOf(length, MAX_CHUNK_BYTES, output.size - offset)
        return output.copyOfRange(offset, offset + count)
    }

    override fun destroy() {
        // Shizuku sends this reserved transaction when the app removes the UserService.
        // Exit the app_process; otherwise the shell process would stay alive as an orphan.
        lastOutput = ByteArray(0)
        System.exit(0)
    }

    private fun destroyProcess(process: Process) {
        runCatching { process.destroy() }
        if (!runCatching { process.waitFor(400, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(600, TimeUnit.MILLISECONDS) }
        }
    }

    private companion object {
        const val SHELL = "/system/bin/sh"
        const val MIN_TIMEOUT_MS = 500
        const val MAX_TIMEOUT_MS = 30_000
        const val MIN_BYTES = 1_024
        const val MAX_BYTES = 16_000_000
        const val MAX_CHUNK_BYTES = 256 * 1024
    }
}
