package com.nic.lgpower.cast

/**
 * AirPlay audio is AAC-ELD only: verified hardware MediaCodec AAC-ELD first,
 * then the bundled software FDK AAC-ELD encoder. ALAC was removed because LG's
 * receiver accepts it but plays it silently, and no ALAC encoder is shipped.
 *
 * The old `airplay_audio_codec` picker choices (`auto`, `alac`, `aac_eld`) are
 * obsolete. The engine ignores all of them (every value means AAC-ELD) and
 * deletes the key on the next cast; the Cast screen no longer offers a picker.
 */
internal object AirPlayAudioPrefs {

    const val KEY = "airplay_audio_codec"

    const val POLICY =
        "AAC-ELD only: verified hardware AAC-ELD first, then bundled software FDK AAC-ELD (ALAC removed)"

    /** Values written by the removed picker. */
    val LEGACY_CHOICES = setOf("auto", "alac", "aac_eld")

    /** True when [stored] is one of the obsolete picker choices. */
    fun isLegacyChoice(stored: String?): Boolean =
        stored?.trim()?.lowercase() in LEGACY_CHOICES

    /**
     * Any stored `airplay_audio_codec` value is obsolete now that the picker is
     * gone and audio is AAC-ELD only, so the next cast removes it.
     */
    fun shouldRemove(stored: String?): Boolean = stored != null
}
