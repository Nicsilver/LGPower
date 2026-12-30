package com.nic.lgpower.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the removal of the AirPlay audio-codec picker: every old value is obsolete. */
class AirPlayAudioPrefsTest {

    @Test
    fun `all old picker choices are recognised as legacy`() {
        assertEquals("airplay_audio_codec", AirPlayAudioPrefs.KEY)
        assertEquals(setOf("auto", "alac", "aac_eld"), AirPlayAudioPrefs.LEGACY_CHOICES)
        for (value in listOf("auto", "alac", "aac_eld", "ALAC", " Auto ", "AAC_ELD")) {
            assertTrue("expected legacy: $value", AirPlayAudioPrefs.isLegacyChoice(value))
        }
        assertFalse(AirPlayAudioPrefs.isLegacyChoice(null))
        assertFalse(AirPlayAudioPrefs.isLegacyChoice(""))
        assertFalse(AirPlayAudioPrefs.isLegacyChoice("aac"))
    }

    @Test
    fun `any stored audio codec value is removed on the next cast`() {
        // All persisted values came from the removed picker; the engine no longer
        // reads a codec choice, so every present key is cleared on the next cast.
        assertTrue(AirPlayAudioPrefs.shouldRemove("alac"))
        assertTrue(AirPlayAudioPrefs.shouldRemove("auto"))
        assertTrue(AirPlayAudioPrefs.shouldRemove("aac_eld"))
        assertFalse(AirPlayAudioPrefs.shouldRemove(null))
    }

    @Test
    fun `policy describes AAC-ELD hardware-first with FDK fallback and no ALAC`() {
        assertTrue(AirPlayAudioPrefs.POLICY.contains("AAC-ELD only"))
        assertTrue(AirPlayAudioPrefs.POLICY.contains("hardware AAC-ELD"))
        assertTrue(AirPlayAudioPrefs.POLICY.contains("FDK"))
        assertFalse(AirPlayAudioPrefs.POLICY.contains("ALAC fallback"))
    }
}
