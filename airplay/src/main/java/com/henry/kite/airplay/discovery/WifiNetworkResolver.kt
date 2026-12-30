package com.henry.kite.airplay.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Wi-Fi network + its IPv4 address, read through ConnectivityManager. With a
 * VPN up, `WifiManager.connectionInfo` reports no address and multicast routes
 * through the tunnel; this lookup goes straight to the Wi-Fi network's
 * LinkProperties instead. Also owns the process-wide local-network binding used
 * by the cast services.
 */
object WifiNetworkResolver {

    data class WifiNetwork(val network: Network?, val localAddress: InetAddress?)

    enum class Transport { WIFI, ETHERNET, OTHER }

    /**
     * Transport/route facts for one connected network, kept Android-free so the
     * selection policy can be pinned by JVM unit tests.
     */
    data class Candidate(
        val id: Int,
        val transport: Transport,
        val hasIpv4: Boolean,
        val hasInternet: Boolean,
        val validated: Boolean,
        val hasDefaultRoute: Boolean,
        val isVpn: Boolean,
    ) {
        /** Only a non-VPN Wi-Fi/Ethernet network can reach a TV on the LAN. */
        val isLocal: Boolean
            get() = !isVpn && (transport == Transport.WIFI || transport == Transport.ETHERNET)
    }

    /** Result of one process-binding attempt, for logging and for the caller's cleanup. */
    data class BindOutcome(
        val bound: Boolean,
        val network: Network?,
        val localAddress: InetAddress?,
        val vpnActive: Boolean,
        val hint: String,
    )

    /**
     * Picks non-VPN Wi-Fi/Ethernet with IPv4, preferring default route + internet
     * (dual-Wi-Fi / Wi-Fi + Ethernet phones); null when no usable local LAN network exists.
     */
    internal fun chooseLocalNetwork(candidates: List<Candidate>): Candidate? =
        candidates
            .filter { it.isLocal && it.hasIpv4 }
            .sortedWith(
                compareByDescending<Candidate> { it.hasDefaultRoute && it.hasInternet }
                    .thenByDescending { it.hasInternet }
                    .thenByDescending { it.hasDefaultRoute }
                    .thenByDescending { it.validated }
                    .thenByDescending { it.transport == Transport.WIFI },
            )
            .firstOrNull()

    /**
     * Explains a bind failure without touching Android, so the wording is identical
     * in tests and on-device logs.
     *
     * On AOSP `bindProcessToNetwork()` needs no runtime permission, but netd's
     * `SELECT_NETWORK` denies it with `-EPERM` when a non-bypassable ("secure") VPN
     * applies to the UID. `requestNetwork()` and per-socket binding hit the same
     * check, so the user must exclude LG Power from the VPN or use a bypassable VPN.
     */
    internal fun bindFailureHint(
        vpnActive: Boolean,
        exception: Throwable?,
        localCandidateCount: Int,
    ): String = when {
        exception is SecurityException ->
            "SecurityException: ${exception.message ?: "permission denied"}; check manifest permissions"

        exception != null ->
            "${exception.javaClass.simpleName}: ${exception.message ?: "bind threw"}"

        localCandidateCount == 0 ->
            "no non-VPN Wi-Fi/Ethernet network with an IPv4 address"

        vpnActive ->
            "bindProcessToNetwork returned false while a VPN is active; Android/netd denies " +
                "binding this process to the underlying Wi-Fi when the VPN is non-bypassable " +
                "(secure). Casting still works through the VPN's route. To bypass the tunnel, " +
                "exclude LG Power from the VPN or use a bypassable VPN."

        else ->
            "bindProcessToNetwork returned false (the network is no longer valid or binding " +
                "was denied); no VPN is active, so this is likely a transient network change"
    }

    private data class Resolved(
        val candidate: Candidate,
        val network: Network,
        val address: InetAddress?,
    )

    private class Survey(
        val connectivity: ConnectivityManager,
        val resolved: List<Resolved>,
        val vpnActive: Boolean,
    )

    private fun survey(context: Context): Survey? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val resolved = ArrayList<Resolved>()
        var vpnActive = false
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (isVpn) vpnActive = true
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
                else -> Transport.OTHER
            }
            val link = cm.getLinkProperties(network)
            val address = link?.linkAddresses
                ?.map { it.address }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull()
            val hasDefaultRoute = link?.routes.orEmpty().any { route ->
                route.isDefaultRoute &&
                    (route.gateway == null || route.gateway is Inet4Address)
            }
            // Keep networks without IPv4 in the survey for diagnostics; chooseLocalNetwork
            // ignores anything that is not a local network with an IPv4 address.
            resolved += Resolved(
                Candidate(
                    id = network.hashCode(),
                    transport = transport,
                    hasIpv4 = address != null,
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    hasDefaultRoute = hasDefaultRoute,
                    isVpn = isVpn,
                ),
                network,
                address,
            )
        }
        // VPN can also be the active default network; check it explicitly in case
        // allNetworks omits it on some vendor builds.
        if (!vpnActive) {
            val active = runCatching { cm.activeNetwork }.getOrNull()
            val caps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        return Survey(cm, resolved, vpnActive)
    }

    private fun Resolved.describe(): String =
        "id=${candidate.id} ${candidate.transport} vpn=${candidate.isVpn} ipv4=${
            address?.hostAddress ?: "-"
        } defaultRoute=${candidate.hasDefaultRoute} internet=${candidate.hasInternet} " +
            "validated=${candidate.validated} network=$network"

    /** Finds the non-VPN Wi-Fi/Ethernet network and its IPv4 address; null when absent. */
    fun find(context: Context): WifiNetwork {
        val s = survey(context) ?: return WifiNetwork(null, null)
        val chosen = chooseLocalNetwork(s.resolved.map { it.candidate })
        val resolved = chosen?.let { c -> s.resolved.firstOrNull { it.candidate == c } }
        return WifiNetwork(resolved?.network, resolved?.address)
    }

    /**
     * Binds this process to the local Wi-Fi/Ethernet network so sockets created
     * afterwards reach the TV over the LAN instead of a VPN tunnel. **Must be called
     * before the first receiver/session socket is opened.**
     *
     * Never throws; logs the survey, the chosen target, the result and, on failure,
     * the likely cause (including the secure-VPN denial in [bindFailureHint]).
     * [tag] is the caller's logcat tag so the result lands next to its session lines.
     */
    fun bindProcessToLocalNetwork(context: Context, tag: String): BindOutcome {
        val s = survey(context)
        if (s == null) {
            val hint = "ConnectivityManager is unavailable"
            Log.w(tag, "Local-network bind: $hint")
            return BindOutcome(false, null, null, vpnActive = false, hint = hint)
        }
        val chosen = chooseLocalNetwork(s.resolved.map { it.candidate })
        val target = chosen?.let { c -> s.resolved.firstOrNull { it.candidate == c } }
        val vpnText = if (s.vpnActive) "active" else "none"
        val surveyText = s.resolved.joinToString(prefix = "[", postfix = "]") { it.describe() }
        if (target == null) {
            val localWithIpv4 = s.resolved.count { it.candidate.isLocal && it.candidate.hasIpv4 }
            val hint = bindFailureHint(s.vpnActive, null, localWithIpv4)
            Log.w(tag, "Local-network bind skipped: $hint (vpn=$vpnText networks=$surveyText)")
            return BindOutcome(false, null, null, s.vpnActive, hint)
        }
        var failure: Throwable? = null
        val bound = try {
            s.connectivity.bindProcessToNetwork(target.network)
        } catch (e: Throwable) {
            failure = e
            false
        }
        val boundNetwork = runCatching { s.connectivity.boundNetworkForProcess }.getOrNull()
        val hint = if (bound) "" else bindFailureHint(s.vpnActive, failure, 1)
        Log.i(
            tag,
            "Bound process to local network: $bound (target=${target.candidate.transport} " +
                "ip=${target.address?.hostAddress ?: "-"} network=${target.network} " +
                "boundNetwork=${boundNetwork?.toString() ?: "none"} vpn=$vpnText " +
                "networks=$surveyText)" + (if (bound) "" else "; $hint"),
        )
        if (!bound) Log.w(tag, "Local-network bind failed: $hint")
        return BindOutcome(
            bound = bound,
            network = if (bound) target.network else null,
            localAddress = target.address,
            vpnActive = s.vpnActive,
            hint = hint,
        )
    }

    /** Clears a process binding created by [bindProcessToLocalNetwork]. Never throws. */
    fun unbindProcessFromLocalNetwork(context: Context, tag: String) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cleared = runCatching { cm.bindProcessToNetwork(null) }.getOrDefault(false)
        Log.i(tag, "Unbound process from local network: $cleared")
    }
}
