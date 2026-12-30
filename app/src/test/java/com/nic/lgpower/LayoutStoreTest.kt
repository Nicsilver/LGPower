package com.nic.lgpower

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutStoreTest {
    private val prefs = MemPrefs()

    @After fun forgetTheTemporaryView() { LayoutStore.fullForNow = null }

    private fun tv(name: String, ip: String): TvStore.Tv {
        prefs.edit().putString("tv_ip", ip).putString("client_key", "k-$name").apply()
        return TvStore.addFromLive(prefs, name)
    }

    @Test fun whoeverHadTheOldSwitchOnKeepsTheirChoices() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        prefs.edit().putBoolean("remote_layouts", true)
            .putString("remote_layout_${a.id}", "slabs").putBoolean("remote_layout_left_${a.id}", true)
            .putString("remote_layout_${b.id}", "big").apply()
        assertEquals(RemoteLayout.BIG_DIAL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.SLABS, LayoutStore.chosen(prefs, a.id))
        assertTrue(LayoutStore.leftHanded(prefs, a.id))
        assertFalse(prefs.contains("remote_layouts"))
    }

    @Test fun whoeverHadTheOldSwitchOffStaysOnTheFullRemoteUntilPicking() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        prefs.edit().putBoolean("remote_layouts", false)
            .putString("remote_layout_${a.id}", "slabs").putString("remote_layout_${b.id}", "big").apply()
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.FULL, LayoutStore.chosen(prefs, a.id))
        assertNull(LayoutStore.viewSwitchLabel(prefs))
        assertFalse(LayoutStore.anyInUse(prefs))
        LayoutStore.choose(prefs, a.id, RemoteLayout.TOUCH)
        assertEquals(RemoteLayout.TOUCH, LayoutStore.chosen(prefs, a.id))
    }

    @Test fun aChoiceMadeBeforeAnythingWasReadSurvivesTheOldSwitch() {
        val a = tv("Living room", "10.0.0.1")
        prefs.edit().putBoolean("remote_layouts", false).apply()
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
    }

    @Test fun anInstallThatNeverPickedWritesNothing() {
        val tv = tv("Living room", "10.0.0.1")
        val before = HashMap(prefs.map)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertFalse(LayoutStore.leftHanded(prefs, tv.id))
        assertNull(LayoutStore.viewSwitchLabel(prefs))
        assertFalse(LayoutStore.anyInUse(prefs))
        assertEquals(before, prefs.map)
    }

    @Test fun theTvSheetOffersTheFullRemoteOnlyBesideALayout() {
        val tv = tv("Living room", "10.0.0.1")
        assertNull(LayoutStore.viewSwitchLabel(prefs))
        LayoutStore.choose(prefs, tv.id, RemoteLayout.SLABS)
        assertEquals("Show full remote", LayoutStore.viewSwitchLabel(prefs))
        assertTrue(LayoutStore.anyInUse(prefs))
        LayoutStore.fullForNow = tv.id
        assertEquals("Back to Slabs", LayoutStore.viewSwitchLabel(prefs))
    }

    @Test fun anInstallFromBeforeLayoutsStartsOnTheFullRemote() {
        prefs.edit().putString("tv_ip", "10.0.0.1").putString("client_key", "k").apply()
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertFalse(LayoutStore.leftHanded(prefs, TvStore.activeId(prefs)))
    }

    @Test fun noTvAndAnUnknownIdAreTheFullRemote() {
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.FULL, RemoteLayout.of("from-a-newer-build"))
    }

    @Test fun eachTvHasItsOwnAndSwitchingFollows() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        LayoutStore.setLeftHanded(prefs, a.id, true)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs)) // a newly added TV
        TvStore.switchTo(prefs, a.id)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
        assertTrue(LayoutStore.leftHanded(prefs, a.id))
        assertFalse(LayoutStore.leftHanded(prefs, b.id))
    }

    @Test fun renamingKeepsTheChoiceAndRemovingDropsIt() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        LayoutStore.choose(prefs, b.id, RemoteLayout.BIG_DIAL)
        LayoutStore.setLeftHanded(prefs, b.id, true)
        TvStore.rename(prefs, a.id, "Den")
        assertEquals(RemoteLayout.SLABS, LayoutStore.chosen(prefs, a.id))
        TvStore.remove(prefs, b.id)
        assertEquals(RemoteLayout.SLABS, LayoutStore.chosen(prefs, a.id))
        assertTrue(prefs.map.keys.none { it.endsWith(b.id) })
    }

    @Test fun theFullRemoteForNowLastsUntilTheTvIsSwitched() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        LayoutStore.choose(prefs, b.id, RemoteLayout.BIG_DIAL)
        LayoutStore.fullForNow = b.id
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.BIG_DIAL, LayoutStore.active(prefs)) // what "Back to" names
        TvStore.switchTo(prefs, a.id)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
        TvStore.switchTo(prefs, b.id)
        assertEquals(RemoteLayout.BIG_DIAL, LayoutStore.shown(prefs))
    }

    @Test fun pickingALayoutEndsTheFullRemoteForNow() {
        val a = tv("Living room", "10.0.0.1")
        LayoutStore.fullForNow = a.id
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
    }
}
