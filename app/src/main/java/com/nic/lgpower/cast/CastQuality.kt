package com.nic.lgpower.cast

/**
 * Video quality policy for the Cast screen and casting services. Pure functions so the
 * bitrate-unit conversion (kbps to bps, once off by 1000x) stays pinned by JVM tests.
 */
internal object CastQuality {
    const val RESOLUTION_720 = "720"
    const val RESOLUTION_1080 = "1080"

    const val AIRPLAY_QUALITY_BEST = "best"
    const val AIRPLAY_QUALITY_1080 = "1080"
    const val AIRPLAY_QUALITY_720 = "720"

    /**
     * LG Cast bitrate choices in Mbps, stored in the cast pref `lgcast_bitrate_mbps`.
     *
     * Appcasting is plain SRTP/UDP; TV decoder errors scale with packet rate (at 0.5% loss over
     * 7 s: 3 Mbps -> 11 errors, 6 Mbps -> 22, 10 Mbps -> 33). LG's sender runs at 1.5-6 Mbps, so
     * 6 Mbps is the safe Wi-Fi default; higher tiers are for strong links.
     */
    const val LGCAST_DEFAULT_BITRATE_MBPS = 6
    const val LGCAST_MIN_BITRATE_MBPS = 6
    const val LGCAST_MAX_BITRATE_MBPS = 32
    val LGCAST_BITRATE_CHOICES_MBPS = listOf(6, 8, 12, 16, 24)

    /** LG's /info advertises 60 fps and the legacy-HAP SETUP sets no refresh rate. */
    const val AIRPLAY_FRAME_RATE = 60

    /** Chromecast encode long edge. 1080p is the ceiling: 1440p/4K H.264 render black on the G4. */
    fun chromecastLongEdge(resolution: String?): Int =
        if (resolution == RESOLUTION_720) 1280 else 1920

    /** Chromecast video bitrate in bits per second: 24 Mbps at 1080p, 12 Mbps at 720p. */
    fun chromecastBitrateBps(longEdge: Int, bitrateKbps: Int? = null): Int {
        val kbps = bitrateKbps ?: if (longEdge >= 1920) 24_000 else 12_000
        return kbps.coerceIn(2_000, 40_000) * 1_000
    }

    /** AirPlay encoder long-edge cap; "best" keeps native resolution (up to 4K). */
    fun airplayMaxLongEdge(quality: String?): Int = when (quality) {
        AIRPLAY_QUALITY_720 -> 1280
        AIRPLAY_QUALITY_1080 -> 1920
        else -> 3840
    }

    /**
     * AirPlay bitrate override: 30 Mbps gives HEVC headroom for UI detail and full-range colour;
     * VideoSendRate backs off if the link cannot keep up.
     */
    fun airplayBitrateBps(quality: String?): Int? = when (quality) {
        AIRPLAY_QUALITY_720 -> 8_000_000
        AIRPLAY_QUALITY_1080 -> 16_000_000
        else -> 30_000_000
    }

    fun lgcastBitrateBps(): Int = LGCAST_DEFAULT_BITRATE_MBPS * 1_000_000

    /** LG Cast bitrate for a chosen Mbps tier, clamped to 6-32 Mbps. */
    fun lgcastBitrateBpsForMbps(mbps: Int): Int =
        mbps.coerceIn(LGCAST_MIN_BITRATE_MBPS, LGCAST_MAX_BITRATE_MBPS) * 1_000_000

    /**
     * Whether a tier uses the low-burst profile (CBR + capped max-bitrate). Large VBR IDRs
     * (130-315 KB at 12 Mbps) arrive as 90-225 packet bursts that can overflow Wi-Fi queues and
     * the TV jitterbuffer; 8-24 Mbps keep VBR.
     */
    fun lgcastLowBurst(mbps: Int): Boolean = mbps <= LGCAST_MIN_BITRATE_MBPS

    /** Short tier name shared by the Cast screen label and the picker sheet. */
    fun lgcastTierName(mbps: Int): String = when (mbps) {
        6 -> "Resilient"
        8 -> "Balanced"
        12 -> "High"
        16 -> "Max"
        24 -> "Ultra"
        else -> "Custom"
    }
}
