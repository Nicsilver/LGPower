package com.nic.lgpower

import android.content.Context
import androidx.annotation.Keep
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService for the optional "System logs (Shizuku)" feature: runs read-only
 * diagnostics commands inside a dedicated `app_process` as the ADB shell UID (2000) or root,
 * started by Shizuku's server rather than as a manifest Service.
 *
 * Output stays in memory bounded by `maxBytes` and is pulled in chunks via [readChunk], since
 * a large Binder reply would hit the ~1 MB transaction limit. The export removes the service
 * in `finally`; [destroy] exits this process so no shell `app_process` is left behind.
 */
@Keep
class ShizukuShellService : IShizukuShellService.Stub {

    /** Required by Shizuku pre-v13, which cannot pass a Context. */
    constructor() : super()

    /** Preferred on Shizuku v13+; the supplied package Context is unused but kept for R8. */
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
                // UserService children can inherit a bare environment; add the standard bin dirs.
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
                        // Process killed or stream closed; partial output is kept.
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
                // The pipe closes when the process (and its children) exit. If a grandchild holds
                // it open, don't wait forever: close the stream to unblock the daemon reader.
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
                // Don't leave a failed/timed-out command running.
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
        // Shizuku calls this when removing the UserService; exit or the process stays as an orphan.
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
