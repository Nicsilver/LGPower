package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asLong

/** doubletake AudioCodec.Info, matching the sender encoder and RTP sample step. */
enum class MirrorAudioCodec(val compressionType: Int, val samplesPerFrame: Int, val formatMask: Long) {
    /** AAC-ELD: the only AirPlay mirroring audio codec LGPower ships and negotiates. */
    AAC_ELD(8, 480, 1L shl 24),
}

/** Bits of `supportedFormats.screenStream`, as doubletake/Schwupp define them. */
private const val SCREEN_FORMAT_PCM = 1L shl 11
private const val SCREEN_FORMAT_ALAC = 1L shl 18
private const val SCREEN_FORMAT_AAC_LC = 1L shl 22
private const val SCREEN_FORMAT_AAC_ELD = 1L shl 24

/**
 * Screen-audio format mask. Receivers that publish `supportedFormats.screenStream`
 * (Apple's modern receivers) are authoritative; Samsung/LG-class TVs omit it and
 * only advertise feature bits 18..21, which doubletake/Schwupp translate into the
 * same screenStream mask (see [screenAudioFormatMaskFromFeatures]).
 *
 * The ALAC bit is decoded only to report the receiver's capabilities — LGPower
 * never selects or encodes ALAC.
 */
internal fun screenAudioFormatMask(info: PlistValue.Dict?, features: FeatureFlags): Long {
    val advertised = info?.get("supportedFormats").asDict()?.get("screenStream").asLong() ?: 0L
    return if (advertised != 0L) advertised else screenAudioFormatMaskFromFeatures(features)
}

/** doubletake client.go: synthesize missing screenStream bits from feature bits 18..21. */
internal fun screenAudioFormatMaskFromFeatures(features: FeatureFlags): Long {
    var mask = 0L
    if (features.receivesAudioPcm) mask = mask or SCREEN_FORMAT_PCM
    if (features.receivesAudioAlac) mask = mask or SCREEN_FORMAT_ALAC
    if (features.receivesAudioAacLc) mask = mask or SCREEN_FORMAT_AAC_LC
    if (features.receivesAudioAacEld) mask = mask or SCREEN_FORMAT_AAC_ELD
    return mask
}

/**
 * True when the receiver advertises AirPlay mirroring AAC-ELD (`screenStream`
 * bit 24 or feature bit 21). LGPower still negotiates AAC-ELD only: there is no
 * ALAC fallback if this is false, and an unknown/empty mask is not treated as
 * AAC-ELD support.
 */
internal fun receiverSupportsAacEld(info: PlistValue.Dict?, features: FeatureFlags): Boolean {
    val mask = screenAudioFormatMask(info, features)
    return mask and MirrorAudioCodec.AAC_ELD.formatMask != 0L
}

/** doubletake screenLatenciesForHint, retaining the normal profile for unknown routes. */
internal enum class MirrorPlayout(val audioMs: Int, val videoMs: Int) {
    NORMAL(85, 75),
    WIFI(170, 100),
    ;

    val audioSamples: Int get() = audioMs * 44_100 / 1_000
}
