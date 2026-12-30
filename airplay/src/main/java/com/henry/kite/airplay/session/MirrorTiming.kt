package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.rtsp.RtspException

/** Match doubletake's supportsPTPSourceVersion for encrypted mirroring. */
internal fun preferredMirrorTiming(features: FeatureFlags, sourceVersion: String?): String =
    if (features.supportsPtp && sourceVersionAtLeast(sourceVersion, 354, 54, 6)) "PTP" else "NTP"

internal fun sourceVersionAtLeast(
    sourceVersion: String?,
    minimumMajor: Int,
    minimumMinor: Int,
    minimumPatch: Int,
): Boolean {
    val parts = sourceVersion?.split('.')?.map { it.toIntOrNull() ?: return false } ?: return false
    val major = parts.getOrElse(0) { 0 }
    val minor = parts.getOrElse(1) { 0 }
    val patch = parts.getOrElse(2) { 0 }
    return when {
        major != minimumMajor -> major > minimumMajor
        minor != minimumMinor -> minor > minimumMinor
        else -> patch >= minimumPatch
    }
}

internal class PtpUnavailableException(message: String, val controlUri: String? = null) : RtspException(message)

/** doubletake setupOrderRejected: explicit protocol responses only. */
internal fun isSetupOrderRejected(statusCode: Int): Boolean = statusCode in SETUP_ORDER_REJECTIONS

private val SETUP_ORDER_REJECTIONS = setOf(400, 405, 406, 415, 455, 501)
