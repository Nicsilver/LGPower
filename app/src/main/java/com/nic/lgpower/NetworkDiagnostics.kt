package com.nic.lgpower

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Best-effort network context for the logs ZIP.
 *
 * Appcasting (LG Cast) is plain SRTP/UDP with no retransmission, and Chromecast recovers loss
 * with NACK/retransmission. The phone's Wi-Fi link quality and the loss/RTT to the TV are the
 * first things to look at when either shows blocky frames or latency spikes, so the diagnostics
 * ZIP records them next to the cast logs. Nothing here is required for casting and every step
 * degrades to an explanatory line, never an exception.
 */
internal object NetworkDiagnostics {

    /** Link summary plus a short ping to [tvIp] (when given). */
    fun collect(context: Context, tvIp: String?): String = buildString {
        appendLine("Network diagnostics")
        appendLine("Generated: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
        appendLine()
        appendLine("## Wi-Fi / local network")
        appendLine(wifiSummary(context))
        appendLine()
        appendLine("## TV reachability")
        val target = tvIp?.trim().orEmpty()
        if (target.isEmpty()) {
            appendLine("Skipped: no TV IP is configured.")
        } else {
            append(pingSummary(target))
        }
    }

    /** Phone Wi-Fi link details; SSID may be redacted by Android without location permission. */
    @Suppress("DEPRECATION")
    fun wifiSummary(context: Context): String {
        val lines = ArrayList<String>()
        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val info = wm?.connectionInfo
            if (info == null) {
                lines.add("Wi-Fi: not connected or unavailable.")
            } else {
                val band = when {
                    info.frequency in 2400..2500 -> "2.4 GHz"
                    info.frequency in 4900..5900 -> "5 GHz"
                    info.frequency in 5925..7125 -> "6 GHz"
                    else -> "${info.frequency} MHz"
                }
                val ssid = info.ssid?.takeIf { it.isNotBlank() && it != "<unknown ssid>" } ?: "<redacted>"
                lines.add(
                    "Wi-Fi: ssid=$ssid · rssi=${info.rssi} dBm · linkSpeed=${info.linkSpeed} Mbps · band=$band · " +
                        "frequency=${info.frequency} MHz · ip=${ipv4Address()}",
                )
                if (info.linkSpeed in 1..120 || info.rssi in -127..-72) {
                    lines.add(
                        "NOTE: weak or slow Wi-Fi link (${info.linkSpeed} Mbps, ${info.rssi} dBm) — " +
                            "unretransmitted UDP (LG Cast) is likely to lose packets; prefer 5 GHz / move closer to the AP.",
                    )
                }
            }
        }.onFailure {
            lines.add("Wi-Fi info unavailable: ${it.javaClass.simpleName}: ${it.message ?: "no detail"}")
        }
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val transports = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wi-Fi")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("Ethernet")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("Cellular")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }
            if (transports.isNotEmpty()) lines.add("Active transports: ${transports.joinToString(", ")}")
            if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                lines.add(
                    "Validated internet: ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} · " +
                        "down=${caps.linkDownstreamBandwidthKbps} kbps · up=${caps.linkUpstreamBandwidthKbps} kbps",
                )
            }
        }.onFailure {
            lines.add("Connectivity info unavailable: ${it.javaClass.simpleName}")
        }
        return lines.joinToString("\n")
    }

    /**
     * Runs the platform ping for a few packets. Apps normally can execute /system/bin/ping;
     * if SELinux denies it (or ping is absent), the failure is reported as data, not thrown.
     */
    fun pingSummary(tvIp: String, count: Int = 6, timeoutMs: Long = 8_000L): String {
        val exe = listOf("/system/bin/ping", "/vendor/bin/ping", "ping").firstOrNull { path ->
            path == "ping" || java.io.File(path).canExecute()
        } ?: "ping"
        val args = listOf(exe, "-c", count.coerceIn(1, 20).toString(), "-W", "1", tvIp)
        var process: Process? = null
        return try {
            val started = System.nanoTime()
            process = ProcessBuilder(args).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { process.destroy() }
                return "ping $tvIp: timed out after ${timeoutMs} ms (TV asleep, or ICMP blocked)."
            }
            val output = runCatching {
                process.inputStream.bufferedReader().use { it.readText().take(8_000) }
            }.getOrDefault("")
            val exit = runCatching { process.exitValue() }.getOrDefault(-1)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            buildString {
                appendLine("Command: ${args.joinToString(" ")}")
                appendLine("Exit: $exit · elapsed=${elapsedMs}ms")
                appendLine(output.trim().ifEmpty { "(no output)" })
                if (exit != 0) {
                    appendLine(
                        "NOTE: ping did not complete normally; Android may block ICMP for apps. " +
                            "Use a PC/ADB to check the link if this repeats, or see the Wi-Fi summary above.",
                    )
                }
            }.trimEnd()
        } catch (t: Throwable) {
            "ping $tvIp failed: ${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private fun ipv4Address(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
            ?: "unknown"
    }.getOrDefault("unknown")
}
