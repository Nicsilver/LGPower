package com.nic.lgpower

import android.app.Application
import android.os.Build
import android.os.Process
import com.nic.lgpower.cast.DiagLog

/**
 * Starts own-process log capture at startup so "Logs & diagnostics" still shows what
 * happened during a cast after the cast has stopped. Capture failures are non-fatal.
 */
class LgPowerApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Defensive: keep startup alive even if capture/DiagLog init misbehaves.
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
