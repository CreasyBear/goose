package com.noop.ui.goose

import com.noop.domain.TrendsRange


import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import com.noop.ui.trends.GooseTrendsAggregator
import com.noop.core.CoreRead
import com.noop.data.WhoopRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GooseTrendsAggregatorTest {

    @Test
    fun allRangeCaps950DayHistoryAt48BucketsWithoutTakeLast30TruncationAndPreservesGaps() {
        val anchor = LocalDate.of(2026, 11, 25)
        val start = anchor.minusDays(949)
        // 950-day span with a 45-day full-month wear gap around day 400..445
        val gapStart = start.plusDays(400)
        val gapEnd = start.plusDays(445)
        val pts = buildList {
            var d = start
            var idx = 0
            while (!d.isAfter(anchor)) {
                if (d.isBefore(gapStart) || d.isAfter(gapEnd)) {
                    add(CoreRead.Point(d.toString(), 50.0 + (idx % 30)))
                }
                d = d.plusDays(1)
                idx++
            }
        }

        val allBuckets = GooseTrendsAggregator.aggregate(pts, TrendsRange.All, anchor)
        assertTrue("ALL buckets (${allBuckets.size}) must be <= 48", allBuckets.size <= GooseTrendsAggregator.MAX_ALL_BUCKETS)
        assertTrue("ALL over 950 days must span full history (~31-33 monthly buckets, not truncated to 30 days)", allBuckets.size in 28..36)
        assertEquals(start.toString(), allBuckets.first().startDay)
        assertEquals(anchor.toString(), allBuckets.last().endDay)
        assertTrue("Calendar gap month must be preserved as an explicit gap bucket", allBuckets.any { it.isGap })

        // Verify 1,800-day (5-year) span steps up to quarterly buckets and stays <= 48
        val longStart = anchor.minusDays(1824)
        val longPts = (0 until 1825 step 2).map { off ->
            CoreRead.Point(longStart.plusDays(off.toLong()).toString(), 60.0 + (off % 20))
        }
        val longBuckets = GooseTrendsAggregator.aggregate(longPts, TrendsRange.All, anchor)
        assertTrue("5-year ALL buckets (${longBuckets.size}) must stay <= 48", longBuckets.size <= GooseTrendsAggregator.MAX_ALL_BUCKETS)
        assertTrue("5-year ALL should produce ~20-21 quarterly buckets", longBuckets.size in 18..24)

        // Recent days cap lifted to 3650 so 900+ day histories are never clipped
        assertTrue("RECENT_DAYS_CAP must be >= 3650", WhoopRepository.RECENT_DAYS_CAP >= 3650)
    }

    @Test
    fun sixMonthRangeProduces26WeeklyWhiskerBucketsAndPreservesGaps() {
        val anchor = LocalDate.of(2026, 11, 25)
        // Drop an entire week (days 88..98 before anchor) to verify gap preservation
        val pts = buildList {
            for (back in 0..220) {
                if (back in 88..98) continue
                val d = anchor.minusDays(back.toLong())
                add(CoreRead.Point(d.toString(), 40.0 + (back % 7) * 5.0))
            }
        }

        val buckets = GooseTrendsAggregator.aggregate(pts, TrendsRange.SixMonths, anchor)
        assertEquals(26, buckets.size)
        assertTrue("Gap week must be preserved with isGap == true", buckets.any { it.isGap })

        val populated = buckets.first { !it.isGap && it.sampleCount == 7 }
        assertTrue("Weekly bucket must carry min <= mean <= max whiskers", populated.minValue!! < populated.value!! && populated.value!! < populated.maxValue!!)
        assertEquals(40.0, populated.minValue!!, 1e-6)
        assertEquals(70.0, populated.maxValue!!, 1e-6)
    }

    @Test
    fun weekAndMonthRangesPreserveMissingCalendarDays() {
        val anchor = LocalDate.of(2026, 11, 25)
        val pts = listOf(
            CoreRead.Point(anchor.minusDays(6).toString(), 70.0),
            CoreRead.Point(anchor.minusDays(2).toString(), 80.0),
            CoreRead.Point(anchor.toString(), 75.0),
        )

        val week = GooseTrendsAggregator.aggregate(pts, TrendsRange.Week, anchor)
        assertEquals(7, week.size)
        assertFalse(week[0].isGap)
        assertTrue(week[1].isGap)
        assertNull(week[1].value)
        assertFalse(week[6].isGap)

        val month = GooseTrendsAggregator.aggregate(pts, TrendsRange.Month, anchor)
        assertEquals(30, month.size)
        assertEquals(3, month.count { !it.isGap })
        assertEquals(27, month.count { it.isGap })
    }

    @Test
    fun unknownSleepStageNeverAliasesToLightLane() {
        assertEquals(HypnogramStage.WAKE, resolveHypnogramStage("wake"))
        assertEquals(HypnogramStage.REM, resolveHypnogramStage("rem"))
        assertEquals(HypnogramStage.LIGHT, resolveHypnogramStage("light"))
        assertEquals(HypnogramStage.DEEP, resolveHypnogramStage("deep"))
        assertEquals(HypnogramStage.UNKNOWN, resolveHypnogramStage("unknown"))
        assertEquals(HypnogramStage.UNKNOWN, resolveHypnogramStage("abstained"))
        assertNotEquals(
            "Unknown sleep epochs must NEVER alias to LIGHT lane 2",
            HypnogramStage.LIGHT.lane,
            resolveHypnogramStage("unknown").lane,
        )
    }
}
