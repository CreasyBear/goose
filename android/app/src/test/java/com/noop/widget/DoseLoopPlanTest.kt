package com.noop.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Refresh discipline for the doses widget and reminders: nothing placed and reminders off costs nothing, a
 * placed widget redraws once per pass, and the loop only ever arms a single one-time wake.
 */
class DoseLoopPlanTest {
    private val now = 1_800_000_000L

    @Test
    fun `no widget and no reminders schedules nothing even with a dose coming due`() {
        assertEquals(DoseLoopPlan(refreshWidget = false, wakeAtSec = null), planDoseLoop(0, false, now + 600, now))
    }

    @Test
    fun `enabling the first widget redraws it once and arms no work when nothing is due`() {
        assertEquals(DoseLoopPlan(refreshWidget = true, wakeAtSec = null), planDoseLoop(1, false, null, now))
    }

    @Test
    fun `reminders alone wake for the next due dose without drawing a widget`() {
        assertEquals(DoseLoopPlan(refreshWidget = false, wakeAtSec = now + 600), planDoseLoop(0, true, now + 600, now))
    }

    @Test
    fun `a wake in the past is never armed`() {
        assertEquals(null, planDoseLoop(1, true, now - 1, now).wakeAtSec)
    }

    @Test
    fun `a low supply alerts once per crossing`() {
        val (first, alerted) = lowSupplyCrossings(setOf("creatine"), emptySet())
        assertEquals(setOf("creatine"), first)
        val (again, still) = lowSupplyCrossings(setOf("creatine"), alerted)
        assertEquals(emptySet<String>(), again)
        val (_, recovered) = lowSupplyCrossings(emptySet(), still)
        assertEquals(setOf("creatine"), lowSupplyCrossings(setOf("creatine"), recovered).first)
    }

    @Test
    fun `the stress refresh is not scheduled with no stress widget pinned`() {
        assertFalse(StressWidgetRefresh.shouldScheduleStressWidgetRefresh(0))
    }

    /** A2: a placed widget showing Undo wakes when the window closes, so the button does not outlive it. */
    @Test
    fun `a live undo wakes the widget when its window closes`() {
        assertEquals(now + 900, planDoseLoop(1, false, now + 86_400, now, undoClosesAtSec = now + 900).wakeAtSec)
        assertEquals(null, planDoseLoop(0, true, null, now, undoClosesAtSec = now + 900).wakeAtSec)
        assertEquals(null, planDoseLoop(1, true, null, now, undoClosesAtSec = now - 1).wakeAtSec)
    }
}
