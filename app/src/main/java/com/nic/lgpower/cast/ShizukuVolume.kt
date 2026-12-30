package com.nic.lgpower.cast

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.nic.lgpower.BuildConfig
import com.nic.lgpower.IShizukuShellService
import com.nic.lgpower.ShizukuLogs
import com.nic.lgpower.ShizukuLogsText
import com.nic.lgpower.ShizukuShellService
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Result of one attempted Shizuku shell command. `invoked=false` means it never ran. */
internal data class ShizukuCommandResult(
    val invoked: Boolean,
    val exitCode: Int?,
    val timedOut: Boolean,
    val output: String,
    val error: String?,
    val durationMs: Long,
)

/**
 * Optional Shizuku-backed media-volume fallback for [CastVolumeBridge]. On some Vivo/OriginOS
 * builds, background `ADJUST_MUTE`/`setStreamVolume(0)` are no-ops; with Shizuku running and
 * permitted, the ADB-shell user can still set STREAM_MUSIC (`cmd media_session volume`, then
 * `input keyevent`). Binds its own [ShizukuShellService] UserService under a distinct tag/process
 * suffix so it runs alongside the logs exporter. Without Shizuku every call degrades to a clear
 * `false`/error result.
 *
 * Threading: [prepare]/[close] are non-blocking and any-thread; Shizuku callbacks arrive on the
 * main thread; [awaitReady] blocks up to its timeout, so call it off the main thread.
 */
internal class ShizukuVolume(context: Context) {

    private val tag = "ShizukuVolume"
    private val appContext = context.applicationContext
    private val lock = Any()

    @Volatile private var closed = false
    @Volatile private var service: IShizukuShellService? = null
    @Volatile private var lastBindError: String? = null

    private var args: Shizuku.UserServiceArgs? = null
    private var connection: ServiceConnection? = null
    private var connectLatch: CountDownLatch? = null

    fun isAvailable(): Boolean = !closed && runCatching {
        ShizukuLogs.isShizukuRunning() && !ShizukuLogs.isUnsupported() && ShizukuLogs.hasPermission()
    }.getOrDefault(false)

    /** Starts binding the UserService in the background. Idempotent and main-thread safe. */
    fun prepare() {
        if (closed || !isAvailable()) return
        startBind()
    }

    /**
     * Waits up to [timeoutMs] for the UserService to connect; false when unavailable or timed
     * out. On the main thread only an already-connected service can be used.
     */
    fun awaitReady(timeoutMs: Long): Boolean {
        if (closed) return false
        if (service != null) return true
        if (!isAvailable()) return false
        startBind()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Blocking main would prevent the bind callback from ever running.
            lastBindError = "Shizuku shell not connected yet (not waiting on the main thread)"
            return false
        }
        val latch = synchronized(lock) { connectLatch } ?: return service != null
        return try {
            latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            service != null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Runs [command] as the ADB-shell user; bounded by [timeoutMs], never throws, output capped. */
    fun run(command: String, timeoutMs: Int = 2500): ShizukuCommandResult {
        val startedAt = SystemClock.elapsedRealtime()
        fun failed(error: String) = ShizukuCommandResult(
            invoked = false,
            exitCode = null,
            timedOut = false,
            output = "",
            error = error,
            durationMs = elapsed(startedAt),
        )

        if (closed) return failed("Shizuku volume helper is closed")
        if (command.isBlank()) return failed("empty command")
        if (!isAvailable()) return failed("Shizuku not running or permission not granted")
        if (!awaitReady(BIND_TIMEOUT_MS)) {
            return failed(lastBindError ?: "Shizuku shell service did not connect")
        }
        val svc = service ?: return failed("Shizuku shell service unavailable")
        return try {
            val metaText = svc.run(command, timeoutMs.coerceIn(500, 10_000), MAX_OUTPUT_BYTES, false)
            val meta = ShizukuLogsText.parseRunMeta(metaText)
            val expected = meta.bytes.coerceIn(0, MAX_OUTPUT_BYTES)
            val bytes = if (expected > 0) readChunks(svc, expected) else ByteArray(0)
            val output = String(bytes, Charsets.UTF_8).trim()
            // VolumeCtrl prints an Error: line and still exits 0 on an out-of-range index.
            val shellError = ShizukuVolumeCommands.shellError(output)
            val error = when {
                !meta.error.isNullOrBlank() -> meta.error
                meta.timedOut -> "timed out after ${meta.durationMs} ms"
                shellError != null -> shellError
                meta.exitCode != 0 -> "exit ${meta.exitCode}" +
                    if (output.isEmpty()) "" else ": ${output.lineSequence().firstOrNull().orEmpty().take(160)}"
                else -> null
            }
            ShizukuCommandResult(
                invoked = true,
                exitCode = if (meta.timedOut) null else meta.exitCode.takeIf { it >= 0 },
                timedOut = meta.timedOut,
                output = output,
                error = error,
                durationMs = if (meta.durationMs > 0) meta.durationMs else elapsed(startedAt),
            )
        } catch (t: Throwable) {
            ShizukuCommandResult(
                invoked = true,
                exitCode = null,
                timedOut = false,
                output = "",
                error = "${t.javaClass.simpleName}: ${t.message ?: "command failed"}",
                durationMs = elapsed(startedAt),
            )
        }
    }

    /** Unbinds and removes the UserService; idempotent, any thread. */
    fun close() {
        val userArgs: Shizuku.UserServiceArgs?
        val conn: ServiceConnection?
        synchronized(lock) {
            if (closed) return
            closed = true
            userArgs = args
            conn = connection
            service = null
            args = null
            connection = null
            connectLatch = null
        }
        // Release the app-side connection first (clears Shizuku's connection cache on recent
        // servers), then ask Shizuku to remove and destroy the user service, as ShizukuLogs does.
        runCatching { if (userArgs != null) Shizuku.unbindUserService(userArgs, conn, false) }
        runCatching { if (userArgs != null) Shizuku.unbindUserService(userArgs, null, true) }
    }

    private fun startBind() {
        synchronized(lock) {
            if (closed || service != null || connection != null) return
            val userArgs = Shizuku.UserServiceArgs(
                ComponentName(appContext, ShizukuShellService::class.java),
            )
                .tag(USER_SERVICE_TAG)
                .version(BuildConfig.VERSION_CODE)
                .debuggable(BuildConfig.DEBUG)
                .daemon(false)
                // Required: UserServiceArgs.forAdd() throws when the process-name suffix is null.
                .processNameSuffix(USER_SERVICE_PROCESS_SUFFIX)
            val latch = CountDownLatch(1)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (closed) {
                        latch.countDown()
                        return
                    }
                    if (binder == null) {
                        lastBindError = "Shizuku returned no binder"
                        service = null
                    } else {
                        service = IShizukuShellService.Stub.asInterface(binder)
                        lastBindError = null
                    }
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (!closed) {
                        service = null
                        lastBindError = "Shizuku shell service disconnected"
                    }
                    latch.countDown()
                }
            }
            args = userArgs
            connection = conn
            connectLatch = latch
            runCatching { Shizuku.bindUserService(userArgs, conn) }.onFailure { t ->
                lastBindError = "${t.javaClass.simpleName}: ${t.message ?: "bind failed"}"
                args = null
                connection = null
                connectLatch = null
                latch.countDown()
                Log.w(tag, "Could not bind Shizuku volume UserService: $lastBindError")
            }
        }
    }

    private fun readChunks(svc: IShizukuShellService, totalBytes: Int): ByteArray {
        val out = ByteArray(totalBytes)
        var offset = 0
        while (offset < totalBytes) {
            val want = minOf(CHUNK_BYTES, totalBytes - offset)
            val chunk = svc.readChunk(offset, want)
            if (chunk.isEmpty()) break
            val count = minOf(chunk.size, totalBytes - offset)
            System.arraycopy(chunk, 0, out, offset, count)
            offset += count
        }
        return if (offset == totalBytes) out else out.copyOf(offset)
    }

    private fun elapsed(startedAt: Long): Long =
        (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)

    private companion object {
        const val USER_SERVICE_TAG = "lgpower-volume"
        const val USER_SERVICE_PROCESS_SUFFIX = "volume"
        const val BIND_TIMEOUT_MS = 2_500L
        const val MAX_OUTPUT_BYTES = 32 * 1024
        const val CHUNK_BYTES = 16 * 1024
    }
}
