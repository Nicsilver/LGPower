package com.nic.lgpower.cast

/**
 * AirPlay audio is AAC-ELD only: verified hardware MediaCodec first, then bundled software FDK.
 * ALAC was removed because LG's receiver plays it silently and no ALAC encoder ships. The old
 * `airplay_audio_codec` picker is gone: stored values are ignored and deleted on the next cast.
 */
internal object AirPlayAudioPrefs {

    const val KEY = "airplay_audio_codec"

    const val POLICY =
        "AAC-ELD only: verified hardware AAC-ELD first, then bundled software FDK AAC-ELD (ALAC removed)"

    val LEGACY_CHOICES = setOf("auto", "alac", "aac_eld")

    /** True when [stored] is one of the obsolete picker choices. */
    fun isLegacyChoice(stored: String?): Boolean =
        stored?.trim()?.lowercase() in LEGACY_CHOICES

    /** Any stored value is obsolete, so the next cast removes the key. */
    fun shouldRemove(stored: String?): Boolean = stored != null
}
