package com.nic.lgpower

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DragTargetsTest {
    private val default = ButtonLayout.DEFAULT
    private fun top(index: Int, row: Int = 0) = ButtonPos(Zone.TOP, row, index)
    private fun bottom(index: Int, row: Int = 0) = ButtonPos(Zone.BOTTOM, row, index)
    private fun place(index: Int) = ButtonPos(Zone.DIAL, 0, index)

    // A 412 x 842 dp phone at one px a dp, with names measured roughly
    private val spec = BoardSpec(
        width = 412, height = 842, density = 1f, screenDp = 412f, margin = 24, marginDp = 24f, powerGap = 22,
        powerGapDp = 22f, dpad = 230, pillWidth = 54, pillGap = 10, pillMirror = 64, dialTopGap = 37,
        dialBottomGap = 126, titleHeight = 36, shortcutsHeight = 0, pillLabelHeight = 20)
    private val measure = NameMeasure { text, sp, max -> minOf((text.length * sp * 0.55f).toInt(), max) to (sp * 1.35f).toInt() }
    private val name = { id: String -> ButtonActions.resolve(id, null).underName() }

    private fun board(layout: ButtonLayout, hold: Pair<Zone, Int>? = null, more: Boolean = false) =
        slots(layout, spec, name, measure, more, hold)

    private fun drag(layout: ButtonLayout, from: ButtonPos, more: Boolean = false) =
        DragTargets(layout, from, 1f) { board(it, from.zone to from.row, more) }

    private var now = 1000L

    /** Holds the button still at ([x], [y]) for [ms] and says where it would go. */
    private fun DragTargets.at(x: Float, y: Float, ms: Long = 200): Hover {
        var passed = 0L
        while (passed <= ms) {
            update(x, y, 0f, now)
            now += 16
            passed += 16
        }
        return hover
    }

    private fun spot(layout: ButtonLayout, pos: ButtonPos) = board(layout).spot(pos)!!

    @Test fun theGapMovesAtSixtyPercentAndHoldsTillTheWayBackIsAsFar() {
        val targets = drag(default, bottom(0))
        val first = spot(default, bottom(0))
        val pitch = spot(default, bottom(1)).cx - first.cx
        assertEquals(Hover.Home, targets.at(first.cx + pitch * 0.55f, first.cy))
        assertEquals(Hover.Insert(Zone.BOTTOM, 0, 1), targets.at(first.cx + pitch * 0.65f, first.cy))
        assertEquals(Hover.Insert(Zone.BOTTOM, 0, 1), targets.at(first.cx + pitch * 0.5f, first.cy))
        assertEquals(Hover.Home, targets.at(first.cx + pitch * 0.3f, first.cy))
    }

    @Test fun aButtonOnItsWayPastDoesNotLightUpToTrade() {
        val targets = drag(default, top(1))
        val home = spot(default, place(1))
        repeat(20) { targets.update(home.cx, home.cy, 400f, now); now += 16 }
        assertEquals(Hover.Home, targets.hover)
        // Slower it does, faster again it stops, and letting go counts at any speed
        assertEquals(Hover.Trade(place(1)), targets.at(home.cx, home.cy))
        repeat(20) { targets.update(home.cx, home.cy, 400f, now); now += 16 }
        assertEquals(Hover.Home, targets.hover)
        assertEquals(Hover.Trade(place(1)), targets.release(home.cx, home.cy))
    }

    @Test fun aFingerShakingOnABorderChangesTheTargetOnce() {
        val targets = drag(default, bottom(0))
        val first = spot(default, bottom(0))
        val border = first.cx + (spot(default, bottom(1)).cx - first.cx) * 0.6f
        var changes = 0
        repeat(10) {
            for (x in floatArrayOf(border - 2.5f, border + 2.5f)) {
                if (targets.update(x, first.cy, 0f, now)) changes++
                now += 16
            }
        }
        assertEquals(1, changes)
    }

    @Test fun anotherRowTakesAMomentAndASwipeThroughOpensNothing() {
        val targets = drag(default, bottom(0))
        val goal = spot(default, top(1))
        assertEquals(false, targets.update(goal.cx, goal.cy, 2500f, now))
        now += 16
        assertEquals(false, targets.update(goal.cx, goal.cy, 0f, now))
        now += 40
        assertEquals(Hover.Home, targets.hover)
        val there = targets.at(goal.cx, goal.cy)
        assertTrue("$there", there is Hover.Insert && there.zone == Zone.TOP)
    }

    @Test fun outsideEveryRowTheGapGoesHomeAfterAWhile() {
        val targets = drag(default, bottom(0))
        val goal = spot(default, top(1))
        targets.at(goal.cx, goal.cy)
        assertTrue(targets.at(goal.cx, 10f, ms = 100) is Hover.Insert)
        assertEquals(Hover.Home, targets.at(goal.cx, 10f, ms = 100))
    }

    @Test fun aFullRowTradesOnlyOnAButton() {
        val full = default.add(Zone.BOTTOM, 0, 5, "guide")
        val targets = drag(full, top(1))
        val goal = spot(full, bottom(2))
        val next = spot(full, bottom(3))
        assertEquals(Hover.Trade(bottom(2)), targets.at(goal.cx + 3, goal.cy))
        assertEquals(Hover.Home, targets.at((goal.cx + next.cx) / 2, goal.cy + goal.disc / 2 + 20))
        // The row it came from is not full while it is in the air
        val within = drag(full, bottom(0))
        val second = spot(full, bottom(1))
        assertEquals(Hover.Insert(Zone.BOTTOM, 0, 1), within.at(second.cx, second.cy))
    }

    @Test fun theDialTradesWhatItHoldsAndTakesWhatIsEmpty() {
        val holed = default.remove(place(1))
        val targets = drag(holed, top(1))
        val taken = spot(holed, place(0))
        val empty = spot(holed, place(1))
        assertEquals(Hover.Trade(place(0)), targets.at(taken.cx, taken.cy))
        assertEquals(Hover.Place(1), targets.at(empty.cx + 30, empty.cy))
        assertEquals(Hover.Place(1), targets.at(empty.cx + 40, empty.cy))
        assertEquals("touchpad", targets.layoutFor(targets.hover).dial[1])
    }

    @Test fun theLastButtonOfARowLeavesItStandingUntilTheDrop() {
        val two = default.add(Zone.BOTTOM, 1, 0, "guide")
        val targets = drag(two, bottom(0, row = 1))
        val goal = spot(two, top(1))
        targets.at(goal.cx, goal.cy)
        val held = targets.boardFor(targets.hover)
        assertEquals(0, held.row(Zone.BOTTOM, 1)!!.count)
        assertTrue(held.row(Zone.BOTTOM, 1)!!.bottom > held.row(Zone.BOTTOM, 1)!!.top)
    }

    @Test fun withMoreRowsAButtonCanStartOne() {
        val targets = drag(default, top(2), more = true)
        val extra = board(default, more = true).row(Zone.BOTTOM, 1)!!
        assertEquals(Hover.Insert(Zone.BOTTOM, 1, 0), targets.at(206f, extra.cy))
    }
}
