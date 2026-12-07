package com.nic.lgpower

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** UDNs compare without the `uuid:` prefix and ignoring case; TVs and the SSDP reply don't always agree on either. */
internal fun sameUdn(a: String?, b: String?): Boolean {
    fun norm(s: String?) = s.orEmpty().trim().removePrefix("uuid:").removePrefix("UUID:").lowercase()
    return norm(a).isNotEmpty() && norm(a) == norm(b)
}

/**
 * Where the saved TV now is, or null when it should stay put. Only a TV that carries the same
 * UDN counts: an address alone says nothing about which TV answers there, and the key must never
 * go to one that has not been identified. A TV saved without a UDN is never healed.
 */
internal fun healTarget(savedUdn: String, savedIp: String, found: List<TvDiscovery.Found>): String? {
    if (savedUdn.isBlank()) return null
    val same = found.filter { sameUdn(it.udn, savedUdn) }.map { it.ip }.distinct()
    return when {
        same.isEmpty() || savedIp in same -> null
        else -> same.first()
    }
}

/**
 * Paces the searches so an unreachable TV costs a few sweeps, not a permanent one: one at once
 * the TV is found unreachable, then after each gap in [gapsMs], then no more until [reset].
 */
internal class HealBudget(private val gapsMs: List<Long> = listOf(15_000L, 30_000L, 60_000L)) {
    private var started = 0
    private var notBefore = 0L

    @Synchronized fun reset(now: Long, firstDelayMs: Long = 0) { started = 0; notBefore = now + firstDelayMs }

    @Synchronized fun tryStart(now: Long): Boolean {
        if (started > gapsMs.size || now < notBefore) return false
        notBefore = now + (gapsMs.getOrNull(started) ?: 0L)
        started++
        return true
    }
}

/**
 * Finds a saved TV again when its router handed it another address. Runs only while the remote is
 * in front, off the connect path, and never registers: the TV is recognised by the UDN it reports
 * over SSDP and its description, and only then is the saved address changed. The existing watcher
 * connects with the stored client key as it always does.
 */
object TvIpHeal {
    private const val TAG = "TvIpHeal"
    // A TV woken over the network needs a few seconds before it answers at all
    private const val WAKE_FIRST_DELAY_MS = 8_000L
    private const val MAX_ASKED = 8

    private val budget = HealBudget()
    private val generation = AtomicInteger()
    private val searching = AtomicBoolean(false)
    private val filling = AtomicBoolean(false)
    private val fillTried = HashSet<String>()

    fun begin() {
        generation.incrementAndGet()
        budget.reset(System.currentTimeMillis())
        synchronized(fillTried) { fillTried.clear() }
    }

    /** A result that arrives after this is dropped. */
    fun end() { generation.incrementAndGet() }

    /** A TV that wakes up may well have a new address, so the sweeps start over once it has had time to boot. */
    fun onWake() { budget.reset(System.currentTimeMillis(), WAKE_FIRST_DELAY_MS) }

    /**
     * Called for every report of the power watcher. [neverOpened] is true when the connection never
     * got past connect/TLS; a TV in standby opens the socket and closes it again, so it is not a
     * moved TV. [onMoved] runs on a background thread after the saved address was changed.
     */
    fun onPresence(context: Context, p: WebOsClient.Presence, neverOpened: Boolean, onMoved: () -> Unit) {
        val app = context.applicationContext
        when (p) {
            // A different LG TV at the old address would ask for pairing, which also needs a search
            WebOsClient.Presence.Unreachable -> if (neverOpened) search(app, requireKey = false, onMoved)
            WebOsClient.Presence.NeedsPairing -> search(app, requireKey = true, onMoved)
            is WebOsClient.Presence.Reported -> fillUdn(app)
            else -> {}
        }
    }

    private fun search(app: Context, requireKey: Boolean, onMoved: () -> Unit) {
        val prefs = app.getSharedPreferences("webos", Context.MODE_PRIVATE)
        val tv = TvStore.active(prefs) ?: return
        val ip = prefs.getString("tv_ip", "") ?: ""
        if (ip.isBlank() || tv.udn.isBlank()) return
        if (requireKey && prefs.getString("client_key", "").isNullOrEmpty()) return
        if (!searching.compareAndSet(false, true)) return
        if (!budget.tryStart(System.currentTimeMillis())) { searching.set(false); return }
        val gen = generation.get()
        Thread({
            try {
                // A TV that answers at its saved address is where it was; the trouble is something else
                if (sameUdn(TvDiscovery.fingerprint(app, ip), tv.udn)) return@Thread
                val found = withUdns(app, TvDiscovery.discoverDetailed(app))
                val target = healTarget(tv.udn, ip, found) ?: return@Thread
                if (gen != generation.get()) return@Thread
                if (TvStore.healIp(prefs, tv.id, ip, target)) {
                    android.util.Log.i(TAG, "moved saved TV to its new address")
                    onMoved()
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "search failed: ${e.javaClass.simpleName}")
            } finally {
                searching.set(false)
            }
        }, "tv-ip-heal").start()
    }

    // The multicast reply carries the UDN; TVs only the port scan saw get a unicast ask
    private fun withUdns(app: Context, found: List<TvDiscovery.Found>): List<TvDiscovery.Found> {
        val missing = found.filter { it.udn == null }.take(MAX_ASKED)
        if (missing.isEmpty()) return found
        val pool = Executors.newFixedThreadPool(missing.size)
        try {
            val asked = missing.associate { f -> f.ip to pool.submit<String?> { TvDiscovery.fingerprint(app, f.ip) } }
            return found.map { f -> asked[f.ip]?.let { TvDiscovery.Found(f.ip, it.get()) } ?: f }
        } finally {
            pool.shutdown()
        }
    }

    /** A TV saved without a fingerprint gets one once a registered connection proves which device is at its address. */
    private fun fillUdn(app: Context) {
        val prefs = app.getSharedPreferences("webos", Context.MODE_PRIVATE)
        val tv = TvStore.active(prefs) ?: return
        val ip = prefs.getString("tv_ip", "") ?: ""
        if (ip.isBlank() || tv.udn.isNotBlank()) return
        if (!filling.compareAndSet(false, true)) return
        if (!synchronized(fillTried) { fillTried.add("${tv.id}|$ip") }) { filling.set(false); return }
        val gen = generation.get()
        Thread({
            try {
                val udn = TvDiscovery.fingerprint(app, ip) ?: return@Thread
                if (gen == generation.get()) TvStore.fillUdn(prefs, tv.id, ip, udn)
            } finally {
                filling.set(false)
            }
        }, "tv-udn-fill").start()
    }
}
