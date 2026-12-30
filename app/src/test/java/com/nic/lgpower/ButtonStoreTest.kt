package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonStoreTest {
    private val prefs = MemPrefs()
    private val default = ButtonLayout.DEFAULT

    private fun tv(name: String, ip: String): TvStore.Tv {
        prefs.edit().putString("tv_ip", ip).putString("client_key", "k-$name").apply()
        return TvStore.addFromLive(prefs, name)
    }

    @Test fun nothingSavedIsTheDefaultAndSavingTheDefaultWritesNothing() {
        val a = tv("Living room", "10.0.0.1")
        val before = HashMap(prefs.map)
        assertEquals(default, ButtonStore.load(prefs, a.id))
        assertEquals(default, ButtonStore.load(prefs, null))
        ButtonStore.save(prefs, a.id, default)
        assertEquals(before, prefs.map)
    }

    @Test fun switchedOffShowsTheDefaultAndKeepsWhatWasSaved() {
        val a = tv("Living room", "10.0.0.1")
        val mine = default.replace(ButtonPos(Zone.TOP, 0, 2), "guide")
        ButtonStore.setEditingOn(prefs, true)
        ButtonStore.save(prefs, a.id, mine)
        ButtonStore.setEditingOn(prefs, false)
        assertEquals(default, ButtonStore.load(prefs, a.id))
        ButtonStore.setEditingOn(prefs, true)
        assertEquals(mine, ButtonStore.load(prefs, a.id))
    }

    @Test fun eachTvKeepsItsOwnUntilResetOrRemoved() {
        val a = tv("Living room", "10.0.0.1")
        val b = tv("Bedroom", "10.0.0.2")
        ButtonStore.setEditingOn(prefs, true)
        val mine = default.replace(ButtonPos(Zone.TOP, 0, 2), "app:netflix", "Netflix").remove(ButtonPos(Zone.DIAL, 0, 1))
        ButtonStore.save(prefs, a.id, mine)
        assertEquals(mine, ButtonStore.load(prefs, a.id))
        assertEquals(default, ButtonStore.load(prefs, b.id))
        ButtonStore.reset(prefs, a.id)
        assertEquals(default, ButtonStore.load(prefs, a.id))
        ButtonStore.save(prefs, b.id, mine)
        TvStore.remove(prefs, b.id)
        assertTrue(prefs.map.keys.none { it.endsWith(b.id) })
    }

    @Test fun whatCannotBeReadIsTheDefault() {
        listOf(null, "", "not json", "[]", "{}", """{"v":1,"top":7,"dial":"x","bottom":{}}""")
            .forEach { assertEquals(it, default, ButtonStore.decode(it)) }
    }

    @Test fun aNewerVersionKeepsWhatIsKnownAndUnknownIds() {
        val read = ButtonStore.decode("""{"v":9,"top":[["power","teleport",4],"junk"],"dial":["home"],
            "bottom":[["a","b","c","d","e","f","g","h"]],"new":true}""")
        assertEquals(listOf(listOf("power", "teleport")), read.top)
        assertEquals(listOf("home", "", "", "", "", ""), read.dial)
        assertEquals(listOf(listOf("a", "b", "c", "d", "e", "f"), listOf("g", "h")), read.bottom)
        assertEquals(read, ButtonStore.decode(ButtonStore.encode(read)))
    }

    @Test fun powerComesBack() {
        val read = ButtonStore.decode("""{"top":[["keyboard"]],"dial":["home"],"bottom":[[]]}""")
        assertEquals(listOf(listOf("power", "keyboard")), read.top)
        val crowded = ButtonStore.decode("""{"top":[["a","b","c","d","e","f"]]}""")
        assertEquals(listOf("power"), crowded.top[0])
        assertEquals(6, crowded.top[1].size)
    }

    @Test fun namesOfButtonsThatAreGoneAreNotKept() {
        val layout = default.replace(ButtonPos(Zone.TOP, 0, 2), "app:netflix", "Netflix")
            .replace(ButtonPos(Zone.TOP, 0, 2), "keyboard")
        assertFalse(ButtonStore.encode(layout).contains("Netflix"))
    }

    @Test fun theEditSwitchIsOffUntilTurnedOn() {
        assertFalse(ButtonStore.editingOn(prefs))
        ButtonStore.setEditingOn(prefs, true)
        assertTrue(ButtonStore.editingOn(prefs))
    }

    @Test fun lockedTheRemoteDoesNotLeadToTheEditorAndTheLayoutStays() {
        val a = tv("Living room", "10.0.0.1")
        val mine = default.replace(ButtonPos(Zone.TOP, 0, 2), "guide")
        ButtonStore.setEditingOn(prefs, true)
        ButtonStore.save(prefs, a.id, mine)
        assertFalse(ButtonStore.locked(prefs))
        assertTrue(ButtonStore.remoteEdits(prefs))
        ButtonStore.setLocked(prefs, true)
        assertFalse(ButtonStore.remoteEdits(prefs))
        assertTrue(ButtonStore.editingOn(prefs))
        assertEquals(mine, ButtonStore.load(prefs, a.id))
    }

    @Test fun theLockIsKeptWhileEditButtonsIsOff() {
        ButtonStore.setEditingOn(prefs, true)
        ButtonStore.setLocked(prefs, true)
        ButtonStore.setEditingOn(prefs, false)
        assertFalse(ButtonStore.remoteEdits(prefs))
        ButtonStore.setEditingOn(prefs, true)
        assertTrue(ButtonStore.locked(prefs))
        assertFalse(ButtonStore.remoteEdits(prefs))
        ButtonStore.setLocked(prefs, false)
        assertTrue(ButtonStore.remoteEdits(prefs))
    }
}
