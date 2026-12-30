package com.nic.lgpower.cast

/**
 * Video quality policy shared by the Cast screen and the two casting services.
 *
 * Kept as pure functions so the bitrate-unit conversion — the bug that made the
 * Chromecast stream run at 6-8 kbps instead of 6-8 Mbps — is pinned by a JVM test.
 */
internal object CastQuality {
    /** Preference values stored in the "cast" SharedPreferences file. */
    const val RESOLUTION_720 = "720"
    const val RESOLUTION_1080 = "1080"

    const val AIRPLAY_QUALITY_BEST = "best"
    const val AIRPLAY_QUALITY_1080 = "1080"
    const val AIRPLAY_QUALITY_720 = "720"

    /**
     * LG Cast bitrate choices in Mbps; stored in the cast pref `lgcast_bitrate_mbps`.
     *
     * The TV's appcasting receiver is plain SRTP/UDP with no retransmission, so every lost or
     * late packet damages a frame until the next IDR. TV-side tests show decoder errors scale
     * with the packet rate: at the same 0.5% loss, a 3 Mbps stream produced 11 errors, 6 Mbps
     * 22 and 10 Mbps 33 over 7 s. LG's own Screen Share sender runs at 1.5-6 Mbps; 6 Mbps is
     * therefore the safest default on Wi-Fi, with higher tiers available for strong links.
     */
    const val LGCAST_DEFAULT_BITRATE_MBPS = 6
    const val LGCAST_MIN_BITRATE_MBPS = 6
    const val LGCAST_MAX_BITRATE_MBPS = 32
    val LGCAST_BITRATE_CHOICES_MBPS = listOf(6, 8, 12, 16, 24)

    /**
     * AirPlay mirroring cadence. LG's /info advertises maxFPS 60 and the
     * legacy-HAP SETUP carries no explicit refresh rate, so the receiver
     * renders at whatever rate the sender encodes and timestamps.
     */
    const val AIRPLAY_FRAME_RATE = 60

    /** Chromecast encode long edge. Defaults to 1080p now that the TV accepts it. */
    fun chromecastLongEdge(resolution: String?): Int =
        if (resolution == RESOLUTION_720) 1280 else 1920

    /**
     * Chromecast video bitrate in bits per second. The TV's built-in Cast
     * receiver mirrors at 1080p60 H.264; 24 Mbps keeps text and gradients
     * clean, and 12 Mbps is the 720p tier. 1440p and 4K H.264 offers are
     * accepted at the control layer but render black on the G4 receiver, so
     * 1080p remains the ceiling.
     */
    fun chromecastBitrateBps(longEdge: Int, bitrateKbps: Int? = null): Int {
        val kbps = bitrateKbps ?: if (longEdge >= 1920) 24_000 else 12_000
        return kbps.coerceIn(2_000, 40_000) * 1_000
    }

    /**
     * AirPlay encoder long-edge cap. "best" keeps the phone's native resolution
     * (up to 4K); the receiver's own canvas limits and HEVC availability are
     * applied later by selectMirrorVideo().
     */
    fun airplayMaxLongEdge(quality: String?): Int = when (quality) {
        AIRPLAY_QUALITY_720 -> 1280
        AIRPLAY_QUALITY_1080 -> 1920
        else -> 3840
    }

    /**
     * AirPlay bitrate override. "Best" mirrors the phone's native resolution
     * (up to 4K; 2800x1248 on the target phone); 30 Mbps gives HEVC enough
     * headroom for fine UI detail and full-range colour, and VideoSendRate
     * backs off automatically if the link cannot keep up.
     */
    fun airplayBitrateBps(quality: String?): Int? = when (quality) {
        AIRPLAY_QUALITY_720 -> 8_000_000
        AIRPLAY_QUALITY_1080 -> 16_000_000
        else -> 30_000_000
    }

    /**
     * LG Cast (webOS appcasting) target bitrate. The TV's stock Screen Share
     * receiver is H.264 SDR at up to 1080p60, but appcasting is plain SRTP/UDP
     * with no retransmission. LG's own sender runs at 1.5-6 Mbps; 12-24 Mbps
     * targets increased the packet rate and the TV decoder's errMbs count on
     * the reference link. Default to the 6 Mbps resilient tier.
     */
    fun lgcastBitrateBps(): Int = LGCAST_DEFAULT_BITRATE_MBPS * 1_000_000

    /** LG Cast bitrate for a chosen Mbps tier, clamped to the supported 6-32 range. */
    fun lgcastBitrateBpsForMbps(mbps: Int): Int =
        mbps.coerceIn(LGCAST_MIN_BITRATE_MBPS, LGCAST_MAX_BITRATE_MBPS) * 1_000_000

    /**
     * Whether a tier uses the low-burst encoder profile (CBR + capped max-bitrate).
     *
     * Large VBR IDRs (observed 130-315 KB at 12 Mbps) arrive as a 90-225 packet burst that can
     * overflow Wi-Fi queues and the TV jitterbuffer. The 6 Mbps resilient tier asks the encoder
     * for CBR so packet rate stays smooth; 8-24 Mbps keep VBR and act as the A/B comparison.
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
