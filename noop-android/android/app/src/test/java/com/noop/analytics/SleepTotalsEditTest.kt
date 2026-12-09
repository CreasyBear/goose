package com.noop.analytics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Editing the wake time of a totals-only night (WHOOP CSV / Health Connect imports, the demo) when the strap has no
 * dense raw to restage from. This is the fallback WhoopRepository.updateSleepSessionTimes writes.
 */
class SleepTotalsEditTest {
    private val start = 1_764_890_000L
    private val end = start + 9L * 3600L + 30L * 60L
    // The demo seeder's / CSV importer's shape: ordered stage totals, no timeline.
    private val totals = """[{"stage":"light","min":90},{"stage":"deep","min":60},{"stage":"light","min":80},""" +
        """{"stage":"rem","min":70},{"stage":"deep","min":40},{"stage":"light","min":120},{"stage":"rem","min":50},{"stage":"awake","min":60}]"""

    private fun mins(json: String?) = checkNotNull(SleepStageTotals.minutes(json)) { "the night has no stage minutes" }

    @Test fun wakeFiveMinutesLaterKeepsEveryStagedMinute() {
        val before = mins(totals)
        val written = SleepWindowReclip.reclipPreservingUnscored(totals, start, end, start, end + 300)!!
        // The minute dict is the totals shape the core's day rollup reads; it drops a [{"stage","min"}] list.
        assertEquals('{', written.first())
        val after = mins(written)
        assertEquals(before.asleep, after.asleep, 1e-9)
        assertEquals(before.deep, after.deep, 1e-9)
        assertEquals(before.rem, after.rem, 1e-9)
        assertEquals(before.awake, after.awake, 1e-9)
        assertEquals(5.0, after.unscored, 1e-9)
    }

    @Test fun editingTwiceKeepsTheNight() {
        val once = SleepWindowReclip.reclipPreservingUnscored(totals, start, end, start, end + 300)
        val twice = mins(SleepWindowReclip.reclipPreservingUnscored(once, start, end + 300, start, end + 600))
        assertEquals(mins(totals).asleep, twice.asleep, 1e-9)
        assertEquals(10.0, twice.unscored, 1e-9)
        // Moving the wake back where it was gives the original night again.
        val back = mins(SleepWindowReclip.reclipPreservingUnscored(once, start, end + 300, start, end))
        assertEquals(mins(totals), back)
    }

    @Test fun anEarlierWakeComesOffAwakeFirst() {
        val after = mins(SleepWindowReclip.reclipPreservingUnscored(totals, start, end, start, end - 30L * 60L))
        assertEquals(30.0, after.awake, 1e-9)
        assertEquals(mins(totals).asleep, after.asleep, 1e-9)
    }

    @Test fun aMinuteDictKeepsItsStagesToo() {
        val dict = """{"awake":40,"light":250,"deep":90,"rem":100}"""
        val after = mins(SleepWindowReclip.reclipPreservingUnscored(dict, start, end, start, end + 300))
        assertEquals(440.0, after.asleep, 1e-9)
        assertEquals(5.0, after.unscored, 1e-9)
    }

    @Test fun aTimedNightIsStillClippedAndItsNewTailUnscored() {
        val timed = """[{"start":$start,"end":${start + 3600},"stage":"light"},{"start":${start + 3600},"end":$end,"stage":"deep"}]"""
        val after = mins(SleepWindowReclip.reclipPreservingUnscored(timed, start, end, start, end + 300))
        assertEquals((end - start) / 60.0, after.asleep, 1e-9)
        assertEquals(5.0, after.unscored, 1e-9)
    }
}
