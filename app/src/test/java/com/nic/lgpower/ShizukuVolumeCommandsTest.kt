package com.nic.lgpower

import com.nic.lgpower.cast.ShizukuVolumeCommands
import com.nic.lgpower.cast.ShizukuVolumeCommands.StreamVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the pure command strings, clamps and parsers of the Shizuku volume fallback. */
class ShizukuVolumeCommandsTest {

    // ── Command strings ───────────────────────────────────────────────────────

    @Test
    fun `stream music is 3 and mute is index 0`() {
        assertEquals(3, ShizukuVolumeCommands.STREAM_MUSIC)
        assertEquals(0, ShizukuVolumeCommands.MUTE_INDEX)
        assertEquals(15, ShizukuVolumeCommands.VIVO_MAX_STREAM_INDEX)
        assertEquals(100, ShizukuVolumeCommands.GENERIC_MAX_STREAM_INDEX)
        assertEquals(15, ShizukuVolumeCommands.DEFAULT_MAX_STREAM_INDEX)
    }

    @Test
    fun `set media stream volume builds the AOSP media_session set command`() {
        assertEquals(
            "cmd media_session volume --stream 3 --set 0",
            ShizukuVolumeCommands.setMediaStreamVolume(ShizukuVolumeCommands.MUTE_INDEX),
        )
        assertEquals(
            "cmd media_session volume --stream 3 --set 6",
            ShizukuVolumeCommands.setMediaStreamVolume(6),
        )
        assertEquals(
            "cmd media_session volume --stream 3 --set 15",
            ShizukuVolumeCommands.setMediaStreamVolume(15),
        )
    }

    @Test
    fun `volume indices clamp to the Vivo 0 to 15 range by default`() {
        assertEquals(0, ShizukuVolumeCommands.clampStreamIndex(-1))
        assertEquals(0, ShizukuVolumeCommands.clampStreamIndex(Int.MIN_VALUE))
        assertEquals(15, ShizukuVolumeCommands.clampStreamIndex(16))
        assertEquals(15, ShizukuVolumeCommands.clampStreamIndex(100))
        assertEquals(15, ShizukuVolumeCommands.clampStreamIndex(Int.MAX_VALUE))

        assertEquals(
            "cmd media_session volume --stream 3 --set 0",
            ShizukuVolumeCommands.setMediaStreamVolume(-9),
        )
        assertEquals(
            "cmd media_session volume --stream 3 --set 15",
            ShizukuVolumeCommands.setMediaStreamVolume(99),
        )
    }

    @Test
    fun `a larger OEM max can be passed explicitly`() {
        // Generic device with a 0..100 music range (AOSP VolumeCtrl validates against --get's range).
        assertEquals(20, ShizukuVolumeCommands.clampStreamIndex(20, maxIndex = 100))
        assertEquals(
            "cmd media_session volume --stream 3 --set 100",
            ShizukuVolumeCommands.setMediaStreamVolume(100, maxIndex = ShizukuVolumeCommands.GENERIC_MAX_STREAM_INDEX),
        )
        assertEquals(
            "cmd media_session volume --stream 3 --set 20",
            ShizukuVolumeCommands.setMediaStreamVolume(20, maxIndex = 25),
        )
        assertEquals(
            "cmd media_session volume --stream 3 --set 25",
            ShizukuVolumeCommands.setMediaStreamVolume(30, maxIndex = 25),
        )
        // A zero/negative max cannot produce a negative index.
        assertEquals(0, ShizukuVolumeCommands.clampStreamIndex(5, maxIndex = 0))
        assertEquals(0, ShizukuVolumeCommands.clampStreamIndex(5, maxIndex = -4))
        assertEquals(
            "cmd media_session volume --stream 3 --set 0",
            ShizukuVolumeCommands.setMediaStreamVolume(5, maxIndex = -4),
        )
    }

    @Test
    fun `volume key commands send hardware keycodes 25 and 24`() {
        assertEquals(25, ShizukuVolumeCommands.KEYCODE_VOLUME_DOWN)
        assertEquals(24, ShizukuVolumeCommands.KEYCODE_VOLUME_UP)
        assertEquals("input keyevent 25", ShizukuVolumeCommands.volumeKeyDown())
        assertEquals("input keyevent 24", ShizukuVolumeCommands.volumeKeyUp())
    }

    @Test
    fun `get media stream volume uses AOSP --get not --show`() {
        // In AOSP VolumeCtrl, --show only adds FLAG_SHOW_UI; --get is the option that prints
        // "[V] volume is N in range [min..max]".
        assertEquals(
            "cmd media_session volume --stream 3 --get",
            ShizukuVolumeCommands.getMediaStreamVolume(),
        )
        assertFalse(ShizukuVolumeCommands.getMediaStreamVolume().contains("--show"))
    }

    @Test
    fun `command builders only emit single-line plain shell commands`() {
        val commands = listOf(
            ShizukuVolumeCommands.setMediaStreamVolume(0),
            ShizukuVolumeCommands.setMediaStreamVolume(15),
            ShizukuVolumeCommands.setMediaStreamVolume(Int.MAX_VALUE),
            ShizukuVolumeCommands.setMediaStreamVolume(Int.MIN_VALUE),
            ShizukuVolumeCommands.setMediaStreamVolume(100, maxIndex = 100),
            ShizukuVolumeCommands.getMediaStreamVolume(),
            ShizukuVolumeCommands.volumeKeyDown(),
            ShizukuVolumeCommands.volumeKeyUp(),
        )
        val allowed = Regex("^[a-z0-9 _-]+$")
        commands.forEach { command ->
            assertTrue("unexpected characters in `$command`", allowed.matches(command))
            assertFalse(command.contains('\n'))
        }
    }

    // ── --get parsing ─────────────────────────────────────────────────────────

    @Test
    fun `parseGetVolume reads the AOSP volume is N in range output`() {
        // Output shape from AOSP 14/15/16 VolumeCtrl.run() for
        // `cmd media_session volume --stream 3 --get`.
        val output = buildString {
            appendLine("[V] will get volume")
            appendLine("[V] will control stream=3 (STREAM_MUSIC)")
            appendLine("[V] Connecting to AudioService")
            appendLine("[V] volume is 6 in range [0..15]")
        }
        assertEquals(
            StreamVolume(index = 6, minIndex = 0, maxIndex = 15),
            ShizukuVolumeCommands.parseGetVolume(output),
        )
        assertEquals(
            StreamVolume(index = 0, minIndex = 0, maxIndex = 15),
            ShizukuVolumeCommands.parseGetVolume("[V] volume is 0 in range [0..15]"),
        )
        assertEquals(
            StreamVolume(index = 100, minIndex = 0, maxIndex = 100),
            ShizukuVolumeCommands.parseGetVolume("noise\n[V] volume is 100 in range [0..100]\n"),
        )
    }

    @Test
    fun `parseGetVolume ignores malformed or unrelated output`() {
        assertNull(ShizukuVolumeCommands.parseGetVolume(null))
        assertNull(ShizukuVolumeCommands.parseGetVolume(""))
        assertNull(ShizukuVolumeCommands.parseGetVolume("usage: media_session volume [options]"))
        assertNull(ShizukuVolumeCommands.parseGetVolume("[V] volume is 6"))
        assertNull(ShizukuVolumeCommands.parseGetVolume("[V] volume is 6 in range [0..]"))
        assertNull(ShizukuVolumeCommands.parseGetVolume("[V] volume is x in range [0..15]"))
        assertNull(
            ShizukuVolumeCommands.parseGetVolume(
                "Error: invalid volume index 20 for stream 3 (should be in [0..15])",
            ),
        )
    }

    @Test
    fun `parseGetVolume uses the last matching reading`() {
        val output = "[V] volume is 6 in range [0..15]\n[V] volume is 10 in range [0..15]\n"
        assertEquals(
            StreamVolume(index = 10, minIndex = 0, maxIndex = 15),
            ShizukuVolumeCommands.parseGetVolume(output),
        )
    }

    // ── Shell failure detection ───────────────────────────────────────────────

    @Test
    fun `shellError flags VolumeCtrl invalid index even though it exits 0`() {
        // AOSP VolumeCtrl.showError() prints help to stdout and the error to stderr, then
        // MediaShellCommand.onCommand() returns 0 without changing the volume.
        val output = buildString {
            appendLine("[V] will control stream=3 (STREAM_MUSIC)")
            appendLine("[V] will set volume to index=20")
            appendLine("usage: media_session [subcommand] [options]")
            appendLine("       media_session volume [options]")
            appendLine("Error: invalid volume index 20 for stream 3 (should be in [0..15])")
        }
        val error = ShizukuVolumeCommands.shellError(output)
        assertNotNull(error)
        assertEquals(
            "Error: invalid volume index 20 for stream 3 (should be in [0..15])",
            error,
        )
    }

    @Test
    fun `shellError flags unknown command and bad arguments`() {
        assertEquals(
            "Error: unknown command 'volume'",
            ShizukuVolumeCommands.shellError(
                "usage: media_session [subcommand] [options]\nError: unknown command 'volume'\n",
            ),
        )
        assertEquals(
            "java.lang.IllegalArgumentException: Unknown argument --bogus",
            ShizukuVolumeCommands.shellError(
                "[V] Connecting to AudioService\n" +
                    "java.lang.IllegalArgumentException: Unknown argument --bogus\n",
            ),
        )
        assertEquals(
            "cmd: Can't find service: media_session",
            ShizukuVolumeCommands.shellError("cmd: Can't find service: media_session\n"),
        )
    }

    @Test
    fun `shellError is null for successful volume set get and key event output`() {
        val setOutput = buildString {
            appendLine("[V] will control stream=3 (STREAM_MUSIC)")
            appendLine("[V] will set volume to index=0")
            appendLine("[V] Connecting to AudioService")
        }
        assertNull(ShizukuVolumeCommands.shellError(setOutput))
        assertNull(
            ShizukuVolumeCommands.shellError(
                "[V] will get volume\n[V] volume is 6 in range [0..15]\n",
            ),
        )
        // input keyevent prints nothing on success.
        assertNull(ShizukuVolumeCommands.shellError(""))
        assertNull(ShizukuVolumeCommands.shellError(null))
        // A stray occurrence of "error" inside normal text is not a failure line.
        assertNull(ShizukuVolumeCommands.shellError("[V] errorCode: 0\n"))
    }
}
