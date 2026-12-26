package com.nic.lgpower

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** The registered command session, as far as following the TV's power state needs it. */
internal interface PowerLink {
    /** Subscribes to the power state; [reply] gets every frame the TV tags with it. Null when it could not be sent. */
    fun askPowerState(reply: (JSONObject) -> Unit): String?
    /** Forgets the subscription [id], telling the TV only when it holds one. */
    fun endPowerState(id: String, tellTv: Boolean)
    val alive: Boolean
    fun awaitDeath()
    /** True when the socket is gone within [maxMs]. */
    fun awaitDeath(maxMs: Long): Boolean
    /** Closes a socket that stopped answering. */
    fun drop()
}

/** Stands in for the power state on a TV that has no way to report one; compared by identity. */
internal val ASSUMED_ON = WebOsClient.Presence.Reported("Active", null)

internal class SessionEnd(val pauseMs: Long, val retract: WebOsClient.Presence?)

/**
 * What the watcher does when a registered session is gone. One that lasted is a Wi-Fi blip and is
 * reconnected at once; a short-lived one waits [retryMs]. A TV with no power state never says it is
 * going off, so one that hangs up straight after registering takes its assumed "on" back.
 */
internal fun afterPowerSession(current: WebOsClient.Presence, livedMs: Long, replaced: Boolean, retryMs: Long): SessionEnd {
    if (livedMs >= 2_000 || replaced) return SessionEnd(0, null)
    return SessionEnd(retryMs, if (current === ASSUMED_ON) WebOsClient.Presence.Unreachable else null)
}

/** What a frame of the power subscription says about the TV, null when it says nothing. */
internal fun powerPresence(frame: JSONObject): WebOsClient.Presence? {
    when (frame.optString("type")) {
        "error" -> return WebOsClient.Presence.Unknown
        "response" -> {}
        else -> return null
    }
    val payload = frame.optJSONObject("payload") ?: return WebOsClient.Presence.Unknown
    val state = payload.optString("state")
    // A payload without a state says nothing about the TV, so it must not read as "on"
    if (state.isEmpty()) return null
    return WebOsClient.Presence.Reported(state, payload.optString("processing").ifEmpty { null })
}

/**
 * Follows the TV's power state on one registered session and returns once that session is gone.
 *
 * webOS 1.x has no power service and answers 404, which would leave presence unknown for good.
 * Such a TV counts as on for as long as it keeps answering. One 404 is not proof (a TV can say it
 * before its services are up), so it takes two, and the TV is still asked afterwards so that a
 * real state takes over. Nothing is ever pushed by such a TV, so those repeat asks are also how
 * one that went silent is noticed ahead of the ping.
 */
internal fun followPowerState(
    link: PowerLink,
    publish: (WebOsClient.Presence) -> Unit,
    confirmMs: Long = 500,
    askAgainMs: Long = 5_000,
    replyMs: Long = 5_000,
) {
    var refusals = 0
    while (true) {
        val answered = CountDownLatch(1)
        val noService = AtomicBoolean(false)
        val id = link.askPowerState { frame ->
            if (frame.optString("type") == "error" && isMissingService(frame.optString("error"))) noService.set(true)
            else powerPresence(frame)?.let(publish)
            answered.countDown()
        } ?: break
        try {
            // The first answer may take as long as it likes; a repeat that gets none means the TV is gone
            val limit = if (refusals == 0) Long.MAX_VALUE / 2 else replyMs
            if (!awaitReply(answered, { link.alive }, limit)) {
                if (refusals > 0 && link.alive) link.drop()
                break
            }
            if (!noService.get()) {
                link.awaitDeath()
                return
            }
        } finally {
            link.endPowerState(id, tellTv = !noService.get())
        }
        if (++refusals == 2) publish(ASSUMED_ON)
        if (link.awaitDeath(if (refusals < 2) confirmMs else askAgainMs)) return
    }
    link.awaitDeath()
}
