package com.noop.data

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoSeederWorkoutHrTest {
    private val model = GooseWorkoutHrMath.ZoneModel(190.0)
    private val sports = listOf("Running", "Cycling", "HIIT", "Rowing", "Swimming", "Strength", "Walking", "Yoga")

    @Test fun seededHeartRateReachesTheHighestZoneItsWorkoutShowsMinutesIn() {
        val day = LocalDate.of(2026, 12, 4)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        for ((i, sport) in sports.withIndex()) {
            val start = dayStart + 3_600L * (i + 1) + 137L // off the 5-minute grid on purpose
            val w = WorkoutRow("d", start, start + 40 * 60L, sport, "demo", durationS = 2_400.0)
            val hr = DemoSeeder.buildDemoHeartRateSamples(
                "hr", listOf(DailyMetric("d", day.toString(), restingHr = 54)), emptyList(), listOf(w), ZoneOffset.UTC,
            ).filter { it.ts in w.startTs..w.endTs }
            val max = hr.maxOf { it.bpm }
            val slices = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(
                hr.map { TimedDatum(it.ts, it.bpm.toDouble()) }, EpochWindow(w.startTs, w.endTs), model,
            )
            val top = slices.indexOfLast { it.minutes > 0.0 }
            val floors = GooseWorkoutHrMath.zoneBands(model).map { it.lowBpm }
            assertTrue("$sport max $max under Z${top + 1} floor", top < 0 || max >= floors[top])
            if (sport in setOf("Running", "Cycling", "HIIT")) assertTrue("$sport max $max not in the zones", max >= floors[3])
            if (sport == "Strength") {
                assertTrue("Strength max $max", max in 120..150)
                assertTrue("Strength swing", max - hr.drop(hr.size / 4).take(hr.size / 2).minOf { it.bpm } >= 20)
            }
            // warm-up: the first minute sits well under the plateau
            assertTrue("$sport warm-up", hr.first().bpm < hr.map { it.bpm }.average())
        }
    }

    @Test fun nothingIsSeededAfterNow() {
        val day = LocalDate.of(2026, 12, 4)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val now = dayStart + 10 * 3600L
        val hr = DemoSeeder.buildDemoHeartRateSamples(
            "hr", listOf(DailyMetric("d", day.toString(), restingHr = 54)), emptyList(), emptyList(), ZoneOffset.UTC, untilEpochSec = now,
        )
        assertTrue(hr.isNotEmpty() && hr.all { it.ts <= now })
    }

    @Test fun atFiveFortyFiveNothingThatHasNotHappenedIsKept() {
        val day = LocalDate.of(2026, 12, 5)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val now = dayStart + 5 * 3600L + 45 * 60L
        // A 9:37 session of 71 minutes and doses planned for 8:30 and 13:30 are dropped, not moved earlier.
        assertFalse(DemoSeeder.hasHappened(dayStart + 9 * 3600L + 37 * 60L, 71 * 60L, now))
        assertFalse(com.noop.biohack.BiohackStoreProvider.demoDoseHasHappened(dayStart + 8 * 3600L + 30 * 60L, now))
        assertFalse(com.noop.biohack.BiohackStoreProvider.demoDoseHasHappened(dayStart + 13 * 3600L + 30 * 60L, now))
        // An earlier plan is kept at its own time.
        assertTrue(DemoSeeder.hasHappened(dayStart + 3600L, 40 * 60L, now))
        assertTrue(com.noop.biohack.BiohackStoreProvider.demoDoseHasHappened(dayStart + 3600L, now))
    }

    @Test fun theSeededHeartRateGivesEveryMinuteOfTheDayCreditAndTheNightIsTimed() {
        val day = LocalDate.of(2026, 12, 4)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val hr = DemoSeeder.buildDemoHeartRateSamples(
            "hr", listOf(DailyMetric("d", day.toString(), restingHr = 54)), emptyList(), emptyList(), ZoneOffset.UTC,
        )
        assertTrue("a gap over 120 s", hr.zipWithNext().all { (a, b) -> b.ts - a.ts <= com.noop.analytics.EffortScore.MAX_SAMPLE_GAP_SECONDS })
        assertEquals(dayStart, hr.first().ts)
    }

    @Test fun aRunAStrengthSessionAndYogaEachFollowTheirOwnSportAndYogaScoresLowest() {
        val day = LocalDate.of(2026, 12, 4)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val effort = HashMap<String, Double>()
        val means = HashMap<String, Double>()
        for (sport in listOf("Running", "Strength", "Yoga")) {
            val start = dayStart + 18 * 3600L
            val w = WorkoutRow("d", start, start + 45 * 60L, sport, "demo", durationS = 2_700.0)
            val hr = DemoSeeder.buildDemoHeartRateSamples(
                "hr", listOf(DailyMetric("d", day.toString(), restingHr = 54)), emptyList(), listOf(w), ZoneOffset.UTC,
            ).filter { it.ts in w.startTs..w.endTs }
            means[sport] = hr.map { it.bpm }.average()
            effort[sport] = com.noop.analytics.EffortScore.score(hr, w.startTs, w.endTs + 1, maxHR = 190.0, restingHR = 54.0).value ?: 0.0
        }
        assertTrue("run ${means["Running"]} strength ${means["Strength"]} yoga ${means["Yoga"]}",
            means["Running"]!! > means["Strength"]!! + 20 && means["Strength"]!! > means["Yoga"]!! + 15)
        assertTrue("yoga ${effort["Yoga"]} run ${effort["Running"]}", effort["Yoga"]!! < effort["Strength"]!! && effort["Strength"]!! < effort["Running"]!!)
    }

    @Test fun everyWeekWorkoutRunsAtLeastTwentyAboveTheDaysRestingLevel() {
        val rhr = 54
        for (back in 0..6) {
            val day = LocalDate.of(2026, 12, 4).minusDays(back.toLong())
            val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            val sport = sports[back % sports.size]
            val start = dayStart + 18 * 3600L
            val w = WorkoutRow("d", start, start + 45 * 60L, sport, "demo", durationS = 2_700.0)
            val hr = DemoSeeder.buildDemoHeartRateSamples(
                "hr", listOf(DailyMetric("d", day.toString(), restingHr = rhr)), emptyList(), listOf(w), ZoneOffset.UTC,
            ).filter { it.ts in w.startTs..w.endTs }
            assertTrue("$sport mean ${hr.map { it.bpm }.average()}", hr.map { it.bpm }.average() >= rhr + 20)
        }
    }

    @Test fun aSeededDayNeverScoresBelowAWorkoutInIt() {
        val day = LocalDate.of(2026, 12, 4)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val w = WorkoutRow("d", dayStart + 9 * 3600L, dayStart + 9 * 3600L + 56 * 60L, "Walking", "demo", durationS = 3_360.0)
        val hr = DemoSeeder.buildDemoHeartRateSamples(
            "hr", listOf(DailyMetric("d", day.toString(), restingHr = 54)), emptyList(), listOf(w), ZoneOffset.UTC,
        )
        val inWorkout = hr.filter { it.ts in w.startTs..w.endTs }
        val workout = com.noop.analytics.StrainScorer.strain(
            inWorkout, maxHR = 190.0, restingHR = 54.0, lowIntensity = com.noop.analytics.EffortScore.LowIntensity.Counted,
        ) ?: 0.0
        val dayScore = com.noop.analytics.StrainScorer.strain(
            hr, maxHR = 190.0, restingHR = 54.0, day = day.toString(),
            lowIntensity = com.noop.analytics.EffortScore.LowIntensity.CountedIn(listOf(w.startTs until w.endTs)),
        ) ?: 0.0
        assertTrue("day $dayScore under workout $workout", dayScore >= workout)
    }
}
