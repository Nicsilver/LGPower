package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.plist.PlistValue
import com.henry.kite.airplay.plist.asArray
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asDouble

data class VideoCanvas(val width: Int, val height: Int) {
    /** Fit portrait and landscape capture into the same decoder limits. */
    fun fit(sourceWidth: Int, sourceHeight: Int): VideoCanvas {
        val landscape = sourceWidth >= sourceHeight
        val widthLimit = if (landscape) maxOf(width, height) else minOf(width, height)
        val heightLimit = if (landscape) minOf(width, height) else maxOf(width, height)
        val scale = minOf(1.0, widthLimit.toDouble() / sourceWidth, heightLimit.toDouble() / sourceHeight)
        return VideoCanvas((sourceWidth * scale).toInt(), (sourceHeight * scale).toInt())
    }
}

data class ReceiverVideoCapabilities(val avc: VideoCanvas?, val hevc: VideoCanvas?)

/** doubletake MirrorSize, h264VideoCanvas and highResolutionVideoCanvas. */
internal fun receiverVideoCapabilities(features: FeatureFlags, info: PlistValue.Dict?): ReceiverVideoCapabilities {
    val display = info?.get("displays").asArray()?.firstOrNull().asDict()
    val ordinary = VideoCanvas(1920, 1080)
    val nominal = display?.canvas("widthPixels", "heightPixels")
        ?: display?.canvas("width", "height")
        ?: if (info != null && features.supportsScreenMirroring) {
            if (features.supports1080pScreen) ordinary else VideoCanvas(1280, 720)
        } else {
            null
        }
    val maximum = display?.canvas("widthPixelsMax", "heightPixelsMax") ?: nominal
    val avc = if (maximum != null && maximum.width <= ordinary.width && maximum.height <= ordinary.height) {
        nominal?.encompass(maximum) ?: maximum
    } else {
        nominal
    }
    val hevc = if (features.supportsScreenMultiCodec && maximum != null) {
        val canvas = nominal?.encompass(maximum) ?: maximum
        VideoCanvas(3840, 2160).fit(canvas.width, canvas.height)
    } else {
        null
    }
    return ReceiverVideoCapabilities(avc, hevc)
}

private fun VideoCanvas.encompass(other: VideoCanvas) =
    VideoCanvas(maxOf(width, other.width), maxOf(height, other.height))

private fun PlistValue.Dict.canvas(width: String, height: String): VideoCanvas? {
    val w = get(width).asDouble()?.takeIf { it in 16.0..16384.0 }?.toInt()
    val h = get(height).asDouble()?.takeIf { it in 16.0..16384.0 }?.toInt()
    return if (w != null && h != null) VideoCanvas(w, h) else null
}
