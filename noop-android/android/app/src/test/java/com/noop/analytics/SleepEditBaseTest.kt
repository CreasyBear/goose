package com.noop.analytics

import com.noop.data.SleepSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every edit is cut from the original night, so shorten-then-restore gives the original back. */
class SleepEditBaseTest {
    private val start = 1_764_890_000L
    private val end = start + 9L * 3600L

    private fun mins(json: String?) = checkNotNull(SleepStageTotals.minutes(json))

    private fun roundTrip(stages: String) {
        val base = SleepEditBase(start, end, stages)
        val shorter = base.stagesFor(start + 3600, end - 3600, null)
        assertTrue("a shorter window holds less sleep", mins(shorter).asleep < mins(stages).asleep)
        // The second edit starts from the original, not from the shortened night.
        val longer = base.stagesFor(start, end + 1800, null)
        assertEquals(mins(stages).asleep, mins(longer).asleep, 1e-9)
        assertEquals(stages, base.stagesFor(start, end, null))
    }

    @Test fun aTotalsOnlyNightComesBackAfterShortening() = roundTrip(
        """[{"stage":"light","min":200},{"stage":"deep","min":80},{"stage":"rem","min":110},{"stage":"awake","min":60}]""",
    )

    @Test fun aTimedNightComesBackAfterShortening() = roundTrip(
        AnalyticsEngine.encodeStages(listOf(
            StageSegment(start, start + 3 * 3600, "light"), StageSegment(start + 3 * 3600, start + 5 * 3600, "deep"),
            StageSegment(start + 5 * 3600, end - 1800, "rem"), StageSegment(end - 1800, end, "wake"),
        ))!!,
    )

    @Test fun aSecondEditIsTheSameAsEditingTheOriginalOnce() {
        val totals = """[{"stage":"light","min":300},{"stage":"deep","min":100},{"stage":"awake","min":60}]"""
        val base = SleepEditBase(start, end, totals)
        base.stagesFor(start + 7200, end, null)   // a first edit, which must leave no trace in the second
        assertEquals(base.stagesFor(start, end - 1800, null), SleepEditBase(start, end, totals).stagesFor(start, end - 1800, null))
    }

    private fun fragment(s: Long, e: Long, stage: String) = SleepSession(
        deviceId = "strap-noop", startTs = s, endTs = e,
        stagesJSON = AnalyticsEngine.encodeStages(listOf(StageSegment(s, e, stage))),
    )

    @Test fun aSplitNightComesBackAfterShortening() {
        val first = fragment(start, start + 4 * 3600, "light")
        val second = fragment(start + 4 * 3600 + 1200, end, "deep")
        val originals = listOf(first, second)
        val shorter = SleepGroupEdit.plan(originals, start + 3600, end - 3600)
        assertTrue("both parts still overlap the window, so none is deleted", shorter.dropped.isEmpty())
        assertTrue(shorter.clipped.sumOf { mins(it.stagesJSON).asleep } < originals.sumOf { mins(it.stagesJSON).asleep })
        // Cut again from the originals at the original window: the parts are back.
        val back = SleepGroupEdit.plan(originals, start, end)
        assertEquals(originals.sumOf { mins(it.stagesJSON).asleep }, back.clipped.sumOf { mins(it.stagesJSON).asleep }, 1e-9)
    }

    @Test fun aWindowThatLeavesAPartOutIsReportedAsDroppingIt() {
        val first = fragment(start, start + 3600, "light")
        val second = fragment(start + 7200, end, "deep")
        assertEquals(listOf(first), SleepGroupEdit.plan(listOf(first, second), start + 5400, end).dropped)
    }

    @Test fun aPickedMinuteInTheOriginalMinuteIsTheOriginalToTheSecond() {
        val base = SleepEditBase(start + 37, end + 12, "[]", edited = false)
        assertEquals((start + 37) to (end + 12), base.snap(start, end))
        assertEquals((start - 300) to (end + 12), base.snap(start - 300, end))
        assertTrue(base.isOriginalWindow(start + 37, end + 12))
    }

    @Test fun puttingTheOriginalBackRestoresItsEditedFlagAndWindow() {
        val row = SleepSession(deviceId = "strap-noop", startTs = start, endTs = end - 3600, userEdited = true, startTsAdjusted = start + 600, stagesJSON = "x")
        val back = SleepEditBase(start, end, "orig", edited = false).original(row)
        assertEquals(SleepSession("strap-noop", start, end, stagesJSON = "orig"), back)
    }

    @Test fun theKeptOriginalSurvivesItsJson() {
        val base = SleepEditBase(start, end, "[{\"stage\":\"deep\",\"min\":5}]", edited = false)
        assertEquals(base, SleepEditBase.parse(base.toJson()))
        // A copy kept before the flag existed was of an edited row.
        assertEquals(true, SleepEditBase.parse("{\"start\":1,\"end\":2}")?.edited)
    }
}
