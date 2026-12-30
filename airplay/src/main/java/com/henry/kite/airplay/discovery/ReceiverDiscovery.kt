package com.henry.kite.airplay.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Browses `_airplay._tcp.local` (mirroring receivers) and `_raop._tcp.local`
 * (classic AirPlay audio-only devices) via mDNS, plus the uxplay-style BLE
 * beacon (Apple data unit 0x09 carrying an IPv4:port) for networks where
 * multicast is blocked, and emits the merged receiver list on every change.
 *
 * JmDNS is used instead of [android.net.nsd.NsdManager] because NsdManager
 * resolves one service at a time and drops most TXT keys, and `features` decides
 * the entire pairing path.
 *
 * A multicast lock is held for the lifetime of the flow. Without it the Wi-Fi
 * driver filters the multicast group as soon as the screen turns off.
 */
class ReceiverDiscovery(private val context: Context) {

    /** Bumped by [refresh]; restarting the flows re-browses from scratch. */
    private val refreshTrigger = MutableStateFlow(0)

    /**
     * Last known discovery results, retained across flow restarts. Returning to
     * the app re-subscribes these flows; seeding from the snapshots keeps the
     * receiver list from flickering through empty on every re-entry.
     */
    @Volatile
    private var mdnsSnapshot: Map<String, AirPlayReceiver> = emptyMap()

    @Volatile
    private var bleSnapshot: Map<String, AirPlayReceiver> = emptyMap()

    // A network switch or reconnect leaves JmDNS bound to the old interface,
    // where it never hears anything again. Restarting the browse is the only
    // recovery, so it happens here automatically on Wi-Fi changes — there is
    // deliberately no manual refresh button. The callback lives as long as the
    // process (application-scoped singleton); there is nothing to unregister.
    init {
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
        if (connectivity != null) {
            val wifi = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connectivity.registerNetworkCallback(
                wifi,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = refresh()

                    override fun onLost(network: Network) = refresh()
                },
            )
        }
    }

    /** Re-runs mDNS browsing and the BLE scan. */
    fun refresh() {
        refreshTrigger.value += 1
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun receivers(): Flow<List<AirPlayReceiver>> = combine(
        refreshTrigger.flatMapLatest { mdnsReceivers() },
        refreshTrigger.flatMapLatest { bleReceivers() },
    ) { mdns, ble ->
        // One endpoint often carries several mDNS services — a device can
        // advertise both _airplay (mirroring) and _raop (audio-only), and
        // TV boxes run several server apps side by side. The list keys on
        // host:port, so dedupe on exactly that; among duplicates prefer
        // the mirroring-capable advertisement (mDNS entries come first, so
        // their richer metadata wins over a bare BLE beacon). Genuinely
        // separate server apps listen on different ports and stay distinct.
        (mdns.values + ble.values)
            .sortedByDescending { it.supportsMirroring }
            .distinctBy { "${it.address.hostAddress}:${it.port}" }
            .sortedBy { it.name.lowercase() }
    }

    /** mDNS browsing, keyed by service instance name. */
    private fun mdnsReceivers(): Flow<Map<String, AirPlayReceiver>> = callbackFlow {
        val wifiManager = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as WifiManager

        val wifiInfo = runCatching { wifiManager.connectionInfo }
        Log.i(
            TAG,
            "Wi-Fi: ssid=${wifiInfo.getOrNull()?.ssid} " +
                "state=${runCatching { wifiManager.wifiState }.getOrDefault(-1)}",
        )

        val lock = wifiManager.createMulticastLock(MULTICAST_LOCK_TAG).apply {
            setReferenceCounted(true)
            acquire()
        }
        Log.i(TAG, "Multicast lock acquired: ${lock.isHeld}")

        /** Keyed by host:port — one entry per physical endpoint; seeded from
         *  the retained snapshot so a re-subscription starts populated. */
        val found = linkedMapOf<String, AirPlayReceiver>().apply { putAll(mdnsSnapshot) }

        /**
         * Instance names of every seen `_raop._tcp` service. JmDNS's resolve
         * for _raop services routinely never fires its resolved callback
         * (observed with macOS and UxPlay), but serviceAdded already carries
         * the identity: the instance name is "<MAC>@<Name>", and that MAC is
         * the same value the `_airplay` TXT's deviceid carries — enough to
         * know the endpoint also offers audio-only casting.
         */
        val raopServiceNames = mutableSetOf<String>()
        val raopByIdentity = mutableMapOf<Pair<InetAddress, String>, Int>()
        var jmdns: JmDNS? = null

        fun publish() {
            val snapshot = found.mapValues { (_, receiver) ->
                val id = receiver.deviceId?.replace(":", "")?.uppercase()
                val port = id?.let { raopByIdentity[receiver.address to it] }
                if (port != null) receiver.copy(hasAudioOnlyService = true, raopPort = port) else receiver
            }
            mdnsSnapshot = snapshot
            trySend(snapshot)
        }

        publish() // Seed the UI with the last known state immediately.

        /**
         * True when any seen `_raop` instance belongs to this endpoint. The
         * _raop instance name is "<MAC>@<Name>" and its MAC equals the
         * `_airplay` TXT deviceid, so a prefix match ties the audio service to
         * the mirroring endpoint even when JmDNS never resolves the _raop
         * record.
         */
        fun endpointHasRaopService(receiver: AirPlayReceiver, resolvedName: String): Boolean {
            // The _raop instance prefix is the MAC without separators
            // ("DE72B27FD155") while the _airplay TXT deviceid carries colons
            // ("DE:72:B2:7F:D1:55") — compare both stripped.
            val deviceId = receiver.deviceId?.replace(":", "") ?: return false
            return raopServiceNames.any { candidate ->
                candidate == resolvedName ||
                    candidate.substringBefore('@', missingDelimiterValue = "\u0000")
                        .equals(deviceId, ignoreCase = true)
            }
        }

        val listener = object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                // TXT records arrive with serviceResolved, so just ask for them.
                Log.i(TAG, "Service added: ${event.name}")
                if (event.type.startsWith("_raop.")) {
                    raopServiceNames.add(event.name)
                }
                event.dns.requestServiceInfo(event.type, event.name, RESOLVE_TIMEOUT_MS)
            }

            override fun serviceRemoved(event: ServiceEvent) {
                Log.i(TAG, "Service removed: ${event.name}")
                if (event.type.startsWith("_raop.")) {
                    raopServiceNames.remove(event.name)
                    val id = event.name.substringBefore('@').uppercase()
                    raopByIdentity.keys.removeAll { it.second == id }
                }
                val receiver = event.info.toReceiver()
                val key = receiver?.let { "${it.address.hostAddress}:${it.port}" } ?: event.name
                if (found.remove(key) != null) publish()
            }

            override fun serviceResolved(event: ServiceEvent) {
                val receiver = event.info.toReceiver()
                if (receiver == null) {
                    Log.w(TAG, "Resolved ${event.name} but no usable IPv4 address; skipping")
                    return
                }
                if (receiver.isAudioOnly) {
                    val id = event.name.substringBefore('@', "").uppercase()
                    if (id.length == 12) raopByIdentity[receiver.address to id] = receiver.port
                }
                // JmDNS re-resolves the same service repeatedly, and the
                // address set it reports drifts between a link-local IPv6 and
                // the LAN IPv4. Three guards keep one physical device as one
                // entry: an IPv4 resolution replaces any IPv6-only entry for
                // the same device id, an IPv6 resolution is skipped when we
                // already hold that device's IPv4, and different endpoints
                // with the same id (spoofed devices) still stay separate
                // because the merge below keys on the endpoint.
                val sameDeviceWithIpv4 = receiver.deviceId != null && found.values.any {
                    it.deviceId == receiver.deviceId && it.address is Inet4Address
                }
                if (receiver.address !is Inet4Address && sameDeviceWithIpv4) {
                    return
                }
                if (receiver.address is Inet4Address) {
                    // The LAN IPv4 supersedes any link-local IPv6 entry we
                    // collected first for the same device.
                    found.entries.removeAll {
                        it.value.deviceId == receiver.deviceId &&
                            it.value.address !is Inet4Address &&
                            it.key != "${receiver.address.hostAddress}:${receiver.port}"
                    }
                }
                // One physical device often advertises BOTH `_airplay` and
                // `_raop` on the same port (every Mac does). Key on the
                // endpoint and fold them together, or the list flickers an
                // "audio only" entry depending on which service resolved
                // first.
                val key = "${receiver.address.hostAddress}:${receiver.port}"
                val existing = found[key]
                val withAudioFlag = if (endpointHasRaopService(receiver, event.name)) {
                    receiver.copy(hasAudioOnlyService = true)
                } else {
                    receiver
                }
                val merged = if (existing == null) withAudioFlag else existing.mergedWith(withAudioFlag)
                Log.i(TAG, "Resolved receiver: $merged")
                found[key] = merged
                publish()
            }
        }

        try {
            // JmDNS.create() performs a reverse DNS lookup on the local address,
            // which blocks the thread. Move to IO before touching it. With a VPN
            // up, WifiManager reports no address; resolve via the Wi-Fi network's
            // LinkProperties so JmDNS binds to the right interface either way.
            val address = withContext(Dispatchers.IO) {
                WifiNetworkResolver.find(context).localAddress ?: wifiManager.localInet4Address()
            }
            Log.i(TAG, "Binding JmDNS to local address: $address")
            if (address == null) {
                Log.w(TAG, "No IPv4 Wi-Fi address; JmDNS will bind to the wildcard address")
            }

            val instance = withContext(Dispatchers.IO) { JmDNS.create(address, null) }
            jmdns = instance
            Log.i(TAG, "JmDNS created on interface ${instance.getInterface()}, host ${instance.getHostName()}")

            for (serviceType in SERVICE_TYPES) {
                instance.addServiceListener(serviceType, listener)
                Log.i(TAG, "Listening on $serviceType")
            }
            publish()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start mDNS browsing", e)
            close(e)
        }

        awaitClose {
            runCatching {
                for (serviceType in SERVICE_TYPES) {
                    jmdns?.removeServiceListener(serviceType, listener)
                }
                jmdns?.close()
            }.onFailure { Log.w(TAG, "Error shutting down JmDNS", it) }
            runCatching { lock.release() }
            raopServiceNames.clear()
        }
    }.conflate()

    /**
     * BLE beacon endpoints, keyed by host:port. The first emission — the last
     * known state, empty on a first run — keeps combine() alive even when
     * Bluetooth is off or not permitted; the scanner's flow completes without
     * emitting anything in that case.
     */
    private fun bleReceivers(): Flow<Map<String, AirPlayReceiver>> = flow {
        val known = LinkedHashMap<String, AirPlayReceiver>().apply { putAll(bleSnapshot) }
        emit(known.toMap())
        BleBeaconScanner.scan(context).collect { receiver ->
            val key = "${receiver.address.hostAddress}:${receiver.port}"
            if (known.put(key, receiver) != receiver) {
                val snapshot = known.toMap()
                bleSnapshot = snapshot
                emit(snapshot)
            }
        }
    }

    private companion object {
        const val TAG = "ReceiverDiscovery"
        val SERVICE_TYPES = arrayOf("_airplay._tcp.local.", "_raop._tcp.local.")
        const val MULTICAST_LOCK_TAG = "kite-mdns"
        const val RESOLVE_TIMEOUT_MS = 3_000L
    }
}

private fun ServiceInfo.toReceiver(): AirPlayReceiver? {
    // Prefer IPv4: some receivers advertise a link-local IPv6 that needs a scope id.
    val address: InetAddress = inet4Addresses.firstOrNull()
        ?: inetAddresses.firstOrNull()
        ?: return null

    val txt = propertyNames.asSequence().mapNotNull { key ->
        getPropertyString(key)?.let { key to it }
    }.toMap()

    // RAOP instances are named "<mac>@<Name>"; the AirPlay ones are just "<Name>".
    val isAudioOnly = type.startsWith("_raop.")
    val name = name.substringAfter('@', name)

    return AirPlayReceiver(
        name = name,
        address = address,
        port = port,
        deviceId = txt["deviceid"],
        model = txt["am"] ?: txt["model"],
        sourceVersion = txt["srcvers"],
        publicIdentifier = txt["pi"],
        publicKeyHex = txt["pk"],
        features = FeatureFlags.parse(txt["features"]),
        isAudioOnly = isAudioOnly,
        txtRecords = txt,
    )
}

/** JmDNS needs the interface address to bind to; guessing wrong means no responses. */
private fun WifiManager.localInet4Address(): InetAddress? {
    @Suppress("DEPRECATION")
    val ip = connectionInfo.ipAddress
    if (ip == 0) return null // Not on Wi-Fi, or an IPv6-only network. Let JmDNS pick.
    val bytes = byteArrayOf(
        (ip and 0xFF).toByte(),
        (ip shr 8 and 0xFF).toByte(),
        (ip shr 16 and 0xFF).toByte(),
        (ip shr 24 and 0xFF).toByte(),
    )
    return runCatching { Inet4Address.getByAddress(bytes) }.getOrNull()
}

/**
 * Wi-Fi network + its IPv4 address, read through ConnectivityManager. With a
 * VPN up, [WifiManager.connectionInfo] reports no address and multicast routes
 * through the tunnel — this lookup goes straight to the Wi-Fi network's
 * LinkProperties instead. The same object also owns the process-wide
 * local-network binding used by the cast services.
 */
object WifiNetworkResolver {

    data class WifiNetwork(val network: android.net.Network?, val localAddress: InetAddress?)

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
        /** A non-VPN Wi-Fi/Ethernet network is the only kind a TV on the LAN can be reached on. */
        val isLocal: Boolean
            get() = !isVpn && (transport == Transport.WIFI || transport == Transport.ETHERNET)
    }

    /** Result of one process-binding attempt, for logging and for the caller's cleanup. */
    data class BindOutcome(
        val bound: Boolean,
        val network: android.net.Network?,
        val localAddress: InetAddress?,
        val vpnActive: Boolean,
        val hint: String,
    )

    /**
     * Picks the best local network: non-VPN Wi-Fi/Ethernet with IPv4, preferring the
     * network that carries the default route and internet capability (dual-Wi-Fi /
     * Wi-Fi + Ethernet phones). Returns null when the phone has no usable local LAN
     * network (e.g. mobile data only or VPN-only).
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
     * Explains a bind failure without touching Android, so the wording is identical in
     * tests and on-device logs.
     *
     * On AOSP `ConnectivityManager.bindProcessToNetwork()` has no runtime permission
     * requirement. It calls netd's `SELECT_NETWORK`, which denies the selection with
     * `-EPERM` when a **non-bypassable ("secure") VPN** applies to the app's UID and the
     * app cannot protect its sockets. `requestNetwork()` and per-socket binding go through
     * the same netd check, so there is no app-side bypass; the user has to exclude
     * LGPower from the VPN or use a bypassable VPN.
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
        val network: android.net.Network,
        val address: InetAddress?,
    )

    private class Survey(
        val connectivity: android.net.ConnectivityManager,
        val resolved: List<Resolved>,
        val vpnActive: Boolean,
    )

    private fun survey(context: Context): Survey? {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            ?: return null
        val resolved = ArrayList<Resolved>()
        var vpnActive = false
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            val isVpn = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
            if (isVpn) vpnActive = true
            val transport = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
                else -> Transport.OTHER
            }
            val link = cm.getLinkProperties(network)
            val address = link?.linkAddresses
                ?.map { it.address }
                ?.filterIsInstance<java.net.Inet4Address>()
                ?.firstOrNull()
            val hasDefaultRoute = link?.routes.orEmpty().any { route ->
                route.isDefaultRoute &&
                    (route.gateway == null || route.gateway is java.net.Inet4Address)
            }
            // Some networks (mobile data, unvalidated, VPN) are tracked but have no IPv4;
            // keeping them in the survey is useful for diagnostics, while chooseLocalNetwork
            // ignores anything that is not a local network with an IPv4 address.
            resolved += Resolved(
                Candidate(
                    id = network.hashCode(),
                    transport = transport,
                    hasIpv4 = address != null,
                    hasInternet = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    hasDefaultRoute = hasDefaultRoute,
                    isVpn = isVpn,
                ),
                network,
                address,
            )
        }
        // VPN can also be the active default network; check it explicitly so the failure
        // explanation still mentions it when allNetworks omits it for some vendor builds.
        if (!vpnActive) {
            val active = runCatching { cm.activeNetwork }.getOrNull()
            val caps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            vpnActive = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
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
     * Binds this process to the local Wi-Fi/Ethernet network so sockets created afterwards
     * reach the TV over the LAN instead of a VPN tunnel. **Must be called before the first
     * receiver/session socket is opened** — Android only affects sockets created after the
     * binding.
     *
     * Never throws; logs the survey, the chosen target, the returned result and, on failure,
     * the most likely cause (including the secure-VPN denial described in [bindFailureHint]).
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
                "networks=$surveyText)" + (if (bound) "" else " — $hint"),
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
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cleared = runCatching { cm.bindProcessToNetwork(null) }.getOrDefault(false)
        Log.i(tag, "Unbound process from local network: $cleared")
    }

    @Volatile
    private var appContext: android.content.Context? = null

    /** Called once from the app so [boundTo] can reach ConnectivityManager. */
    fun init(context: android.content.Context) {
        appContext = context.applicationContext
    }
}
