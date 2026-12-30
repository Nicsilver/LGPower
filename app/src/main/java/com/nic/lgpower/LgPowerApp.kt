package com.nic.lgpower

import android.app.Application
import android.os.Build
import android.os.Process
import com.nic.lgpower.cast.DiagLog

/**
 * Application entry point that starts own-process log capture as early as possible.
 *
 * "Logs & diagnostics" must still show what happened during a cast after the cast has
 * stopped, so a lightweight logcat reader is started here, before the remote or cast
 * services are created. It only reads this app's own PID (no root, ADB or special
 * permission) and keeps a bounded in-memory ring plus a rotating file under
 * `filesDir/diag/`. All capture failures are non-fatal; export falls back to a one-shot
 * `logcat -d` dump.
 */
class LgPowerApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Both are defensive: Diagnostics never throws and DiagLog degrades to logcat-only.
        runCatching { DiagLog.init(this) }
        runCatching { Diagnostics.ensureCapture(this) }
        runCatching {
            DiagLog.event(
                "app",
                "process_start",
                "version" to BuildConfig.VERSION_NAME,
                "code" to BuildConfig.VERSION_CODE,
                "sdk" to Build.VERSION.SDK_INT,
                "pid" to Process.myPid(),
                "abi" to Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            )
        }
    }
}
