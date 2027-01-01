package com.noop.ui.goose

import com.noop.analytics.BaselineKind
import com.noop.analytics.BounceBackTier
import com.noop.analytics.DailyRecoverySample
import com.noop.analytics.SessionBounceBackVerdict
import com.noop.analytics.GooseSportBounceBackCalculator
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.analytics.ActivityCostEngine
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class GooseSportBounceBackTest {

    @Test
    fun tier1UntouchedRestMatchesActivityCostEngineParityAndComputesHrvRhrDeltas() {
        // 30-day synthetic calendar: Days 1..10 untouched rest (Charge=80, HRV=70, RHR=50).
        // HIIT tagged on days 11, 16, 21, 26 (spaced 5 days apart so D+1..D+4 are unconfounded).
        // D+1: Charge=66 (-14 cost), HRV=58 (-12 ms), RHR=54 (+4 bpm)
        // D+2: Charge=74 (still >3 pts below 80)
        // D+3: Charge=78 (within 3 pts of 80 -> daysToBaseline = 3)
        val start = LocalDate.of(2026, 9, 1)
        val hiitDays = listOf(10, 15, 20, 25).map { start.plusDays(it.toLong()).toString() }.toSet()
        val daily = LinkedHashMap<String, DailyRecoverySample>()
        for (offset in 0 until 30) {
            val d = start.plusDays(offset.toLong()).toString()
            daily[d] = DailyRecoverySample(day = d, charge = 80.0, hrvMs = 70.0, rhrBpm = 50.0)
        }
        for (hd in hiitDays) {
            val d1 = LocalDate.parse(hd).plusDays(1).toString()
            val d2 = LocalDate.parse(hd).plusDays(2).toString()
            val d3 = LocalDate.parse(hd).plusDays(3).toString()
            daily[d1] = DailyRecoverySample(d1, charge = 66.0, hrvMs = 58.0, rhrBpm = 54.0)
            daily[d2] = DailyRecoverySample(d2, charge = 74.0, hrvMs = 65.0, rhrBpm = 52.0)
            daily[d3] = DailyRecoverySample(d3, charge = 78.0, hrvMs = 69.0, rhrBpm = 50.5)
        }

        val activityMap = mapOf("HIIT" to hiitDays)
        val parity = ActivityCostEngine.evaluate(
            activityDaysBySport = activityMap,
            recoveryByDay = daily.mapValues { it.value.charge!! },
        ).single()

        val summary = GooseSportBounceBackCalculator.evaluate(activityMap, daily)
        assertEquals(BaselineKind.UNTOUCHED_REST, summary.baselineKind)
        val hiit = summary.profiles.single()
        assertEquals(BounceBackTier.BUILDING, hiit.tier)
        assertEquals(parity.n, hiit.n)
        assertEquals(parity.baselineMean, hiit.baselineChargeMean!!, 1e-6)
        assertEquals(parity.meanNextMorning, hiit.nextMorningChargeMean!!, 1e-6)
        assertEquals(parity.delta, hiit.chargeCostPts!!, 1e-6)
        assertEquals(parity.daysToBaseline, hiit.daysToBaseline)
        assertEquals(-12.0, hiit.hrvDeltaMs!!, 1e-6)
        assertEquals(4.0, hiit.rhrDeltaBpm!!, 1e-6)
    }

    @Test
    fun tier2ConsistentWeeklyAthleteWithoutVacationResolvesRestMorningBaseline() {
        // 60-day schedule training Mon/Wed/Fri/Sat every single week (zero 8-day rest windows).
        // ActivityCostEngine.evaluate returns emptyList() here because every day sits inside D+1..D+7!
        val start = LocalDate.of(2026, 9, 7) // Monday
        val runningDays = LinkedHashSet<String>()
        val cyclingDays = LinkedHashSet<String>()
        val daily = LinkedHashMap<String, DailyRecoverySample>()

        for (i in 0 until 60) {
            val date = start.plusDays(i.toLong())
            val key = date.toString()
            when (date.dayOfWeek.value) {
                1, 5 -> runningDays.add(key) // Mon, Fri: Running
                3, 6 -> cyclingDays.add(key) // Wed, Sat: Cycling
            }
            // Default rest-morning baseline (Mon, Wed, Fri mornings after Sun/Tue/Thu rest):
            // Charge = 82, HRV = 72, RHR = 49
            daily[key] = DailyRecoverySample(key, charge = 82.0, hrvMs = 72.0, rhrBpm = 49.0)
        }
        // Apply post-workout next-morning effects:
        // Running D+1 (Tue, Sat): Charge = 70 (-12 cost), HRV = 63 (-9 ms), RHR = 52 (+3 bpm)
        for (rd in runningDays) {
            val d1 = LocalDate.parse(rd).plusDays(1).toString()
            if (d1 in daily) {
                daily[d1] = DailyRecoverySample(d1, charge = 70.0, hrvMs = 63.0, rhrBpm = 52.0)
            }
        }
        // Cycling D+1 (Thu, Sun): Charge = 79 (-3 cost), HRV = 70 (-2 ms), RHR = 50 (+1 bpm)
        for (cd in cyclingDays) {
            val d1 = LocalDate.parse(cd).plusDays(1).toString()
            if (d1 in daily) {
                daily[d1] = DailyRecoverySample(d1, charge = 79.0, hrvMs = 70.0, rhrBpm = 50.0)
            }
        }

        val activityMap = mapOf("Running" to runningDays, "Cycling" to cyclingDays)
        // Confirm the blind spot in raw ActivityCostEngine:
        val legacy = ActivityCostEngine.evaluate(activityMap, daily.mapValues { it.value.charge!! })
        assertTrue("Consistent weekly athlete triggers 8-day blind spot in ActivityCostEngine", legacy.isEmpty())

        // GooseSportBounceBackCalculator resolves cleanly via REST_MORNING tier:
        val summary = GooseSportBounceBackCalculator.evaluate(activityMap, daily)
        assertEquals(BaselineKind.REST_MORNING, summary.baselineKind)
        assertEquals("vs rest-day mornings", summary.baselineKind!!.provenanceLabel)
        assertEquals(82.0, summary.baselineChargeMean!!, 1e-6)

        val running = summary.profiles.first { it.sport == "Running" }
        val cycling = summary.profiles.first { it.sport == "Cycling" }
        assertEquals(BounceBackTier.SOLID, running.tier)
        assertEquals(12.0, running.chargeCostPts!!, 0.2)
        assertEquals(-9.0, running.hrvDeltaMs!!, 0.2)
        assertEquals(3.0, running.rhrDeltaBpm!!, 0.2)
        // Running unconfounded D+2 lands on Wed morning (Charge=82 >= 79) -> 2 days to bounce back!
        assertEquals(2, running.daysToBaseline)

        assertEquals(BounceBackTier.SOLID, cycling.tier)
        assertEquals(3.0, cycling.chargeCostPts!!, 0.2)
        assertEquals(1, cycling.daysToBaseline)
        // Ranked by |cost| descending: Running ahead of Cycling
        assertEquals("Running", summary.profiles.first().sport)
    }

    @Test
    fun epistemicSampleGateWithholdsNumbersBelow3AndStepsThroughConfidenceTiers() {
        val start = LocalDate.of(2026, 10, 1)
        val daily = (0 until 25).associate { i ->
            val d = start.plusDays(i.toLong()).toString()
            d to DailyRecoverySample(d, charge = 80.0, hrvMs = 70.0, rhrBpm = 50.0)
        }.toMutableMap()

        val s1Days = setOf(start.plusDays(10).toString())
        val s2Days = setOf(start.plusDays(12).toString(), start.plusDays(14).toString())
        val s3Days = setOf(start.plusDays(16).toString(), start.plusDays(18).toString(), start.plusDays(20).toString())
        for (d in s1Days + s2Days + s3Days) {
            val d1 = LocalDate.parse(d).plusDays(1).toString()
            daily[d1] = DailyRecoverySample(d1, charge = 68.0, hrvMs = 60.0, rhrBpm = 53.0)
        }

        val summary = GooseSportBounceBackCalculator.evaluate(
            activityDaysBySport = mapOf(
                "Sailing" to s1Days,
                "Rowing" to s2Days,
                "Swimming" to s3Days,
            ),
            dailyByDay = daily,
        )

        val sailing = summary.profiles.first { it.sport == "Sailing" }
        assertEquals(BounceBackTier.INSUFFICIENT, sailing.tier)
        assertEquals(1, sailing.n)
        assertEquals(2, sailing.neededForEstimate)
        assertNull(sailing.chargeCostPts)
        assertNull(sailing.hrvDeltaMs)
        assertNull(sailing.daysToBaseline)
        assertTrue(sailing.trajectory.isEmpty())

        val rowing = summary.profiles.first { it.sport == "Rowing" }
        assertEquals(BounceBackTier.INSUFFICIENT, rowing.tier)
        assertEquals(2, rowing.n)
        assertEquals(1, rowing.neededForEstimate)
        assertNull(rowing.chargeCostPts)

        val swimming = summary.profiles.first { it.sport == "Swimming" }
        assertEquals(BounceBackTier.EARLY, swimming.tier)
        assertEquals(3, swimming.n)
        assertEquals(0, swimming.neededForEstimate)
        assertNotNull(swimming.chargeCostPts)
    }

    @Test
    fun singleSessionComparisonClassifiesFasterTypicalAndHeavierBounceBack() {
        val start = LocalDate.of(2026, 10, 1)
        val runDays = listOf(5, 8, 11, 14).map { start.plusDays(it.toLong()).toString() }.toSet()
        val daily = (0 until 25).associate { i ->
            val d = start.plusDays(i.toLong()).toString()
            d to DailyRecoverySample(d, charge = 82.0)
        }.toMutableMap()

        // Typical Running D+1 mean = (78 + 69 + 69 + 60) / 4 = 69.0%
        daily[start.plusDays(6).toString()] = DailyRecoverySample(start.plusDays(6).toString(), charge = 78.0) // +9 vs 69
        daily[start.plusDays(9).toString()] = DailyRecoverySample(start.plusDays(9).toString(), charge = 69.0) // 0 vs 69
        daily[start.plusDays(12).toString()] = DailyRecoverySample(start.plusDays(12).toString(), charge = 69.0)
        daily[start.plusDays(15).toString()] = DailyRecoverySample(start.plusDays(15).toString(), charge = 60.0) // -9 vs 69

        val summary = GooseSportBounceBackCalculator.evaluate(mapOf("Running" to runDays), daily)

        val faster = GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = start.plusDays(5).toString(),
            rawSport = "Running",
            summary = summary,
            dailyByDay = daily,
        )!!
        assertEquals(SessionBounceBackVerdict.FASTER_THAN_USUAL, faster.verdict)
        assertTrue(faster.headline.contains("+9 pts stronger"))

        val typical = GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = start.plusDays(8).toString(),
            rawSport = "Running",
            summary = summary,
            dailyByDay = daily,
        )!!
        assertEquals(SessionBounceBackVerdict.TYPICAL, typical.verdict)

        val heavier = GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = start.plusDays(14).toString(),
            rawSport = "Running",
            summary = summary,
            dailyByDay = daily,
        )!!
        assertEquals(SessionBounceBackVerdict.HEAVIER_THAN_USUAL, heavier.verdict)
        assertTrue(heavier.headline.contains("9 pts more"))
    }

    @Test
    fun fromWorkoutsAndMetricsNormalizesCamelCaseSportsAndDedupesCrossSource() {
        val baseDate = LocalDate.of(2026, 8, 1)
        val metrics = (0 until 20).map { i ->
            val day = baseDate.plusDays(i.toLong()).toString()
            val isPostStrength = i in setOf(11, 14, 17)
            DailyMetric(
                deviceId = "strap",
                day = day,
                recovery = if (isPostStrength) 68.0 else 80.0,
                avgHrv = if (isPostStrength) 58.0 else 68.0,
                restingHr = if (isPostStrength) 53 else 50,
            )
        }
        val workouts = listOf(10, 13, 16).flatMap { dayOffset ->
            val startSec = baseDate.plusDays(dayOffset.toLong()).atStartOfDay(ZoneOffset.UTC).toEpochSecond() + 3600L
            listOf(
                WorkoutRow(deviceId = "strap", startTs = startSec, endTs = startSec + 3600L, sport = "TraditionalStrengthTraining", source = "whoop", avgHr = 132),
                WorkoutRow(deviceId = "hc", startTs = startSec + 60L, endTs = startSec + 3540L, sport = "Traditional Strength Training", source = "health-connect"),
            )
        }

        val (summary, _) = GooseSportBounceBackCalculator.fromWorkoutsAndMetrics(
            workouts = workouts,
            dailyMetrics = metrics,
            zone = ZoneOffset.UTC,
        )
        val prof = summary.profiles.single()
        assertEquals("Traditional Strength Training", prof.sport)
        assertEquals(3, prof.n)
        assertEquals(BounceBackTier.EARLY, prof.tier)
        assertEquals(12.0, prof.chargeCostPts!!, 0.2)
    }

    @Test
    fun r2_m4_and_l1_distinguishesMissingRestDayFromThinSampleIgnoresPreWearDMinus1AndNotesSharedDay() {
        // 1. Athlete trained every single day Day 0..Day 6 (7 consecutive days, n=6 D+1 pairs, 0 rest days).
        // Day 0's D-1 (-1) is NOT in dailyByDay, so Day 0 must NOT be treated as a rest morning!
        val start = LocalDate.of(2026, 11, 1)
        val allDays = (0 until 7).map { start.plusDays(it.toLong()).toString() }
        val dailyEveryDay = allDays.associateWith { d -> DailyRecoverySample(d, charge = 72.0, hrvMs = 62.0, rhrBpm = 52.0) }
        val noRestSummary = GooseSportBounceBackCalculator.evaluate(
            activityDaysBySport = mapOf("Running" to allDays.toSet()),
            dailyByDay = dailyEveryDay,
        )
        assertNull("Zero observed rest mornings must leave baselineKind null", noRestSummary.baselineKind)
        val runNoRest = noRestSummary.profiles.single()
        assertEquals(BounceBackTier.INSUFFICIENT, runNoRest.tier)
        assertEquals(6, runNoRest.n)
        assertEquals(0, runNoRest.neededForEstimate)
        assertEquals("Need rest day", runNoRest.tierBadge)
        assertEquals("Awaiting rest", runNoRest.chargeCostBadge)
        assertTrue(
            "Summary must ask for a rest day, not another Running session: ${runNoRest.autonomicSummaryLine}",
            runNoRest.autonomicSummaryLine.contains("rest day", ignoreCase = true) &&
                !runNoRest.autonomicSummaryLine.contains("more Running", ignoreCase = true),
        )

        // 2. L-1: Same-day Walking + HIIT discloses shared-day confounding on single-session comparison
        val sharedStart = LocalDate.of(2026, 10, 1)
        val walkDays = listOf(5, 8, 11, 14).map { sharedStart.plusDays(it.toLong()).toString() }.toSet()
        val hiitDays = setOf(sharedStart.plusDays(14).toString()) // Day 14 had BOTH Walking and HIIT!
        val sharedDaily = (0 until 22).associate { i ->
            val d = sharedStart.plusDays(i.toLong()).toString()
            d to DailyRecoverySample(d, charge = 80.0)
        }.toMutableMap()
        // Usual Walking D+1 = 79,79,79, but Day 15 (after Walking + HIIT on Day 14) dropped to 63!
        sharedDaily[sharedStart.plusDays(6).toString()] = DailyRecoverySample(sharedStart.plusDays(6).toString(), charge = 79.0)
        sharedDaily[sharedStart.plusDays(9).toString()] = DailyRecoverySample(sharedStart.plusDays(9).toString(), charge = 79.0)
        sharedDaily[sharedStart.plusDays(12).toString()] = DailyRecoverySample(sharedStart.plusDays(12).toString(), charge = 79.0)
        sharedDaily[sharedStart.plusDays(15).toString()] = DailyRecoverySample(sharedStart.plusDays(15).toString(), charge = 63.0)

        val sharedSummary = GooseSportBounceBackCalculator.evaluate(
            activityDaysBySport = mapOf("Walking" to walkDays, "HIIT" to hiitDays),
            dailyByDay = sharedDaily,
        )
        val walkingComp = GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = sharedStart.plusDays(14).toString(),
            rawSport = "Walking",
            summary = sharedSummary,
            dailyByDay = sharedDaily,
        )!!
        assertTrue(
            "Expected shared-day disclosure naming HIIT, got: ${walkingComp.headline}",
            walkingComp.headline.contains("HIIT"),
        )
    }
}
