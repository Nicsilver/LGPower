package com.nic.lgpower

import android.content.Context
import android.content.SharedPreferences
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
internal class HealBudget(
    private val gapsMs: List<Long> = listOf(15_000L, 30_000L, 60_000L),
    private val refillGapMs: Long = 600_000L,
) {
    private var started = 0
    private var notBefore = 0L
    private var lastReset = 0L
    private var refillDue = false

    @Synchronized fun reset(now: Long, firstDelayMs: Long = 0) {
        started = 0
        notBefore = now + firstDelayMs
        lastReset = now
        refillDue = false
    }

    /**
     * A good connection proves the TV is where it is saved, so a later move deserves fresh sweeps.
     * Rate-limited: a TV that keeps connecting and dropping at its own address gets at most one
     * budget per [refillGapMs], not one per reconnect. Only noted here and given by [tryStart]: a
     * steady connection reports once, possibly long before the gap is over.
     */
    @Synchronized fun refill() { refillDue = true }

    @Synchronized fun tryStart(now: Long): Boolean {
        if (refillDue && now - lastReset >= refillGapMs) reset(now)
        if (started > gapsMs.size || now < notBefore) return false
        notBefore = now + (gapsMs.getOrNull(started) ?: 0L)
        started++
        return true
    }
}

/** What the search needs from the phone; tests replace it so no network or thread is involved. */
internal interface HealEnv {
    val prefs: SharedPreferences
    fun fingerprint(ip: String): String?
    fun discover(): List<TvDiscovery.Found>
    /** False when the phone has nothing but mobile data to search on. */
    fun hasLan(): Boolean
    fun now(): Long = System.currentTimeMillis()
    fun async(name: String, block: () -> Unit) { Thread(block, name).start() }
    fun log(msg: String) { android.util.Log.i("TvIpHeal", msg) }
}

private class AndroidHealEnv(private val app: Context) : HealEnv {
    override val prefs: SharedPreferences get() = app.getSharedPreferences("webos", Context.MODE_PRIVATE)
    override fun fingerprint(ip: String) = TvDiscovery.fingerprint(app, ip)
    override fun discover() = TvDiscovery.discoverDetailed(app, lanOnly = true)
    override fun hasLan() = LanNetwork.get(app) != null || LanNetwork.tetheredAddresses(app).isNotEmpty()
}

/** The state and decisions behind [TvIpHeal]. */
internal class TvIpHealer {
    private val budget = HealBudget()
    private val generation = AtomicInteger()
    private val searching = AtomicBoolean(false)
    private val filling = AtomicBoolean(false)
    private val fillTried = HashSet<String>()
    @Volatile private var active = false

    fun begin(now: Long) {
        generation.incrementAndGet()
        active = true
        budget.reset(now)
        synchronized(fillTried) { fillTried.clear() }
    }

    /** A result that arrives after this is dropped, and so is a report the watcher still delivers. */
    fun end() {
        active = false
        generation.incrementAndGet()
    }

    fun onWake(now: Long) { budget.reset(now, WAKE_FIRST_DELAY_MS) }

    fun onPresence(env: HealEnv, p: WebOsClient.Presence, neverOpened: Boolean, onMoved: () -> Unit) {
        // Read before [active], which [end] clears before it counts up: an end() at any point from
        // here on, on the main thread, then makes this generation stale
        val gen = generation.get()
        if (!active) return
        when (p) {
            // A different LG TV at the old address would ask for pairing, which also needs a search
            WebOsClient.Presence.Unreachable -> if (neverOpened) search(env, gen, requireKey = false, onMoved)
            WebOsClient.Presence.NeedsPairing -> search(env, gen, requireKey = true, onMoved)
            is WebOsClient.Presence.Reported -> { budget.refill(); fillUdn(env, gen) }
            else -> {}
        }
    }

    private fun search(env: HealEnv, gen: Int, requireKey: Boolean, onMoved: () -> Unit) {
        val prefs = env.prefs
        val tv = TvStore.active(prefs) ?: return
        val ip = prefs.getString("tv_ip", "") ?: ""
        if (ip.isBlank() || tv.udn.isBlank()) return
        if (requireKey && prefs.getString("client_key", "").isNullOrEmpty()) return
        // Checked before the budget is spent: sweeps used up on mobile data would be missing once Wi-Fi is back
        if (!env.hasLan()) return
        if (!searching.compareAndSet(false, true)) return
        if (!budget.tryStart(env.now())) { searching.set(false); return }
        env.async("tv-ip-heal") {
            try {
                // A TV that answers at its saved address is where it was; the trouble is something else
                if (sameUdn(env.fingerprint(ip), tv.udn)) return@async
                // The fingerprint takes up to a second, in which the app can have left the foreground
                if (gen != generation.get()) return@async
                val found = withUdns(env, env.discover())
                val target = healTarget(tv.udn, ip, found) ?: return@async
                if (gen != generation.get()) return@async
                if (TvStore.healIp(prefs, tv.id, ip, target)) {
                    env.log("moved saved TV to its new address")
                    onMoved()
                }
            } catch (e: Exception) {
                env.log("search failed: ${e.javaClass.simpleName}")
            } finally {
                searching.set(false)
            }
        }
    }

    // The multicast reply carries the UDN; TVs only the port scan saw get a unicast ask
    private fun withUdns(env: HealEnv, found: List<TvDiscovery.Found>): List<TvDiscovery.Found> {
        val missing = found.filter { it.udn == null }.take(MAX_ASKED)
        if (missing.isEmpty()) return found
        val pool = Executors.newFixedThreadPool(missing.size)
        try {
            val asked = missing.associate { f -> f.ip to pool.submit<String?> { env.fingerprint(f.ip) } }
            return found.map { f -> asked[f.ip]?.let { TvDiscovery.Found(f.ip, it.get()) } ?: f }
        } finally {
            pool.shutdown()
        }
    }

    /** A TV saved without a fingerprint gets one once a registered connection proves which device is at its address. */
    private fun fillUdn(env: HealEnv, gen: Int) {
        val prefs = env.prefs
        val tv = TvStore.active(prefs) ?: return
        val ip = prefs.getString("tv_ip", "") ?: ""
        if (ip.isBlank() || tv.udn.isNotBlank()) return
        if (!filling.compareAndSet(false, true)) return
        if (!synchronized(fillTried) { fillTried.add("${tv.id}|$ip") }) { filling.set(false); return }
        env.async("tv-udn-fill") {
            try {
                val udn = env.fingerprint(ip) ?: return@async
                if (gen == generation.get()) TvStore.fillUdn(prefs, tv.id, ip, udn)
            } finally {
                filling.set(false)
            }
        }
    }

    private companion object {
        // A TV woken over the network needs a few seconds before it answers at all
        const val WAKE_FIRST_DELAY_MS = 8_000L
        const val MAX_ASKED = 8
    }
}

/**
 * Finds a saved TV again when its router handed it another address. Runs only while the remote is
 * in front, off the connect path, and never registers: the TV is recognised by the UDN it reports
 * over SSDP and its description, and only then is the saved address changed. The existing watcher
 * connects with the stored client key as it always does.
 */
object TvIpHeal {
    private val core = TvIpHealer()

    fun begin() = core.begin(System.currentTimeMillis())

    fun end() = core.end()

    /** A TV that wakes up may well have a new address, so the sweeps start over once it has had time to boot. */
    fun onWake() = core.onWake(System.currentTimeMillis())

    /**
     * Called for every report of the power watcher. [neverOpened] is true when the connection never
     * got past connect/TLS; a TV in standby opens the socket and closes it again, so it is not a
     * moved TV. [onMoved] runs on a background thread after the saved address was changed.
     */
    fun onPresence(context: Context, p: WebOsClient.Presence, neverOpened: Boolean, onMoved: () -> Unit) =
        core.onPresence(AndroidHealEnv(context.applicationContext), p, neverOpened, onMoved)
}
