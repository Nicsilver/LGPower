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

    @Test fun aFeatureThatIsOffShowsTheFullRemoteAndKeepsTheChoice() {
        val tv = tv("Living room", "10.0.0.1")
        LayoutStore.choose(prefs, tv.id, RemoteLayout.SLABS)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        LayoutStore.setFeatureOn(prefs, true)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
        LayoutStore.setFeatureOn(prefs, false)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.SLABS, LayoutStore.chosen(prefs, tv.id))
    }

    @Test fun switchedOffNoTvShowsOrOffersAnyLayout() {
        val tvs = listOf(tv("Living room", "10.0.0.1"), tv("Bedroom", "10.0.0.2"))
        RemoteLayout.values().forEach { layout ->
            LayoutStore.setFeatureOn(prefs, true)
            tvs.forEach { LayoutStore.choose(prefs, it.id, layout); LayoutStore.setLeftHanded(prefs, it.id, true) }
            LayoutStore.setFeatureOn(prefs, false)
            tvs.forEach {
                TvStore.switchTo(prefs, it.id)
                for (forNow in listOf(null, it.id)) {
                    LayoutStore.fullForNow = forNow
                    assertEquals(RemoteLayout.FULL, LayoutStore.active(prefs))
                    assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
                    assertNull(LayoutStore.viewSwitchLabel(prefs))
                }
            }
        }
    }

    @Test fun aFeatureNeverTurnedOnWritesNothing() {
        val tv = tv("Living room", "10.0.0.1")
        val before = HashMap(prefs.map)
        assertFalse(LayoutStore.featureOn(prefs))
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertFalse(LayoutStore.leftHanded(prefs, tv.id))
        assertNull(LayoutStore.viewSwitchLabel(prefs))
        assertNull(LayoutStore.switchedOffNote(prefs))
        assertEquals(before, prefs.map)
    }

    @Test fun turningTheFeatureOffForgetsTheFullRemoteForNow() {
        val tv = tv("Living room", "10.0.0.1")
        LayoutStore.setFeatureOn(prefs, true)
        assertNull(LayoutStore.viewSwitchLabel(prefs))
        LayoutStore.choose(prefs, tv.id, RemoteLayout.SLABS)
        assertEquals("Show full remote", LayoutStore.viewSwitchLabel(prefs))
        LayoutStore.fullForNow = tv.id
        assertEquals("Back to Slabs", LayoutStore.viewSwitchLabel(prefs))
        LayoutStore.setFeatureOn(prefs, false)
        assertNull(LayoutStore.fullForNow)
        LayoutStore.setFeatureOn(prefs, true)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
    }

    @Test fun anInstallFromBeforeLayoutsStartsOnTheFullRemote() {
        prefs.edit().putString("tv_ip", "10.0.0.1").putString("client_key", "k").apply()
        LayoutStore.setFeatureOn(prefs, true)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertFalse(LayoutStore.leftHanded(prefs, TvStore.activeId(prefs)))
    }

    @Test fun noTvAndAnUnknownIdAreTheFullRemote() {
        LayoutStore.setFeatureOn(prefs, true)
        assertEquals(RemoteLayout.FULL, LayoutStore.shown(prefs))
        assertEquals(RemoteLayout.FULL, RemoteLayout.of("from-a-newer-build"))
    }

    @Test fun eachTvHasItsOwnAndSwitchingFollows() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        LayoutStore.setFeatureOn(prefs, true)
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
        LayoutStore.setFeatureOn(prefs, true)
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
        LayoutStore.setFeatureOn(prefs, true)
        LayoutStore.fullForNow = a.id
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        assertEquals(RemoteLayout.SLABS, LayoutStore.shown(prefs))
    }

    @Test fun theNoteNamesWhatWasSwitchedOff() {
        val a = tv("LG TV", "10.0.0.1")
        assertNull(LayoutStore.switchedOffNote(prefs))
        LayoutStore.choose(prefs, a.id, RemoteLayout.SLABS)
        assertEquals("LG TV is back on the full remote. Turn this on again to get Slabs back.",
            LayoutStore.switchedOffNote(prefs))
        val b = tv("Bedroom", "10.0.0.2")
        LayoutStore.choose(prefs, b.id, RemoteLayout.BIG_DIAL)
        assertEquals("All TVs are back on the full remote. Turn this on again to get your layouts back.",
            LayoutStore.switchedOffNote(prefs))
        LayoutStore.setFeatureOn(prefs, true)
        assertNull(LayoutStore.switchedOffNote(prefs))
    }
}
