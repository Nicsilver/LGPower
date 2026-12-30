package com.nic.lgpower.cast

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Default status text; matches the "Ready to mirror…" wording of the other cast methods. */
private const val READY_MESSAGE = "Ready to mirror this phone with LG Cast."

/**
 * Process-wide status for the LG Cast (webOS native Screen Share) session.
 *
 * LG Cast uses the TV's stock `com.webos.service.appcasting` receiver through ConnectSDK's
 * webOS + LG Cast stack. The session itself runs in [LgCastService] (which drives LG's
 * foreground `MirroringService`); [com.nic.lgpower.CastActivity] and the notification read the
 * same state from here, matching how [ChromecastController] / [CastController] work.
 *
 * No root or SSH is involved on either the phone or the TV: LG Cast talks to the TV's built-in
 * Screen Share receiver over the saved IP. Video is encoded by LGPower's own 1080p60 H.264
 * surface encoder at up to 24 Mbps (see [LgExternalVideo]), with LG's stock MediaRecorder capture
 * as a fallback; audio stays on LG's native AAC path.
 *
 * There is no PIN dialog: webOS asks for pairing with a prompt on the TV itself. While that
 * prompt is showing [Status.message] says so; if the user declines, the session fails with a
 * `failed = true` status explaining it.
 */
object LgCastController {

    /** One snapshot of the LG Cast session's state. */
    data class Status(
        val active: Boolean = false,
        val failed: Boolean = false,
        val message: String = READY_MESSAGE,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /**
     * Starts LG Cast screen sharing to [tvIp] using the MediaProjection consent already
     * captured by CastActivity ([resultCode] / [resultData] from the screen-capture prompt).
     *
     * The call returns immediately; progress and failures arrive through [status]. A TV that
     * has not been paired with this app before will show its webOS pairing prompt; accepting it
     * starts mirroring and the returned client key is remembered for later casts.
     */
    fun start(
        context: Context,
        tvIp: String,
        tvName: String,
        resultCode: Int,
        resultData: Intent,
    ) {
        LgCastService.start(context, tvIp, tvName, resultCode, resultData)
    }

    /** Stops an active session (or cancels one that is still connecting / waiting for pairing). */
    fun stop(context: Context) {
        LgCastService.stop(context)
    }

    /**
     * Clears the published state back to idle without touching a running session. Call it
     * when the user switches connection methods while LG Cast is not active, as
     * CastActivity does for Chromecast.
     */
    fun reset() {
        _status.value = Status()
    }

    internal fun publish(status: Status) {
        _status.value = status
    }
}
