package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Verifies deterministic zero-stats historical matching (`PkSimilarDayMatcher`):
 * - Acute `±90 min` primary tier vs. diurnal bucket fallback when `< 3` primary matches
 * - Weekly GLP-1 `±10%` step isolation (2.5 mg never matches 5.0 mg)
 * - Ethanol `±14 g` tolerance and alias resolution
 * - Deterministic ranking & most-recent date tie-breaking, top-4 cap, 180d lookback, per-day dedupe
 * - Empty state and zero statistical verdict fields
 */
class PkSimilarDayMatcherTest {

    private val anchorDay: LocalDate = LocalDate.of(2026, 11, 20)

    private fun epochOn(daysBeforeAnchor: Long, hour: Int, minute: Int): Long =
        LocalDateTime.of(anchorDay.minusDays(daysBeforeAnchor), java.time.LocalTime.of(hour, minute))
            .toEpochSecond(ZoneOffset.UTC)

    private fun dayIso(daysBeforeAnchor: Long): String =
        anchorDay.minusDays(daysBeforeAnchor).toString()

    private fun outcome(daysBeforeAnchor: Long, deepMin: Double = 60.0, confounders: Set<String> = emptySet()): PkDayBodyOutcome =
        PkDayBodyOutcome(
            dayIso = dayIso(daysBeforeAnchor),
            sleepPerfPct = 78.0,
            asleepMinutes = 430.0,
            deepMinutes = deepMin,
            remMinutes = 95.0,
            restingHrBpm = 54.0,
            hrvMs = 62.0,
            recoveryPct = 70.0,
            dayStrain = 11.0,
            rhrNadirOffsetHours = 3.5,
            confounders = confounders,
        )

    private fun caffeineDose(id: String, daysBefore: Long, hour: Int, minute: Int, mg: Double): DoseEvent =
        DoseEvent(
            id = id,
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = mg,
            takenAtEpochSec = epochOn(daysBefore, hour, minute),
            halfLifeHours = 5.5,
            doseAmount = mg,
            doseUnit = DoseUnit.MG,
        )

    @Test
    fun acutePrimary90MinMatchesSuppressFallbackWhenAtLeastThreeExistAndFallbackFillsWhenFewerThanThree() {
        val target = caffeineDose("target", 0, 15, 30, 100.0)

        // Scenario A: 3 primary matches (within ±90 min) + 1 same-afternoon fallback outside 90 min (12:30 -> 180 min diff)
        val candidatesEnoughPrimary = listOf(
            caffeineDose("p1", 3, 15, 15, 105.0),  // 15 min, +5%
            caffeineDose("p2", 7, 16, 0, 110.0),   // 30 min, +10%
            caffeineDose("p3", 12, 14, 10, 90.0),  // 80 min, -10%
            caffeineDose("fb", 2, 12, 30, 100.0),  // 180 min (same afternoon bucket, outside 90 min)
        )
        val outcomesA = mapOf(
            dayIso(3) to outcome(3),
            dayIso(7) to outcome(7),
            dayIso(12) to outcome(12),
            dayIso(2) to outcome(2),
        )
        val primaryOnly = PkSimilarDayMatcher.findSimilarDays(target, candidatesEnoughPrimary, outcomesA)
        assertEquals(3, primaryOnly.size)
        assertTrue(primaryOnly.all { it.matchTierLabel == "Similar dose & time" })
        assertFalse("Fallback should not be included when >= 3 primary matches exist", primaryOnly.any { it.referenceDose.id == "fb" })

        // Scenario B: only 1 primary match -> broadens to same afternoon diurnal bucket (12:00..15:59)
        // Morning (11:30) and Evening (17:30) outside ±90 min must NOT be included!
        val candidatesSparsePrimary = listOf(
            caffeineDose("p1", 4, 15, 0, 100.0),    // 30 min -> primary
            caffeineDose("fb1", 6, 12, 15, 100.0),  // 195 min -> afternoon bucket fallback
            caffeineDose("fb2", 9, 13, 0, 120.0),   // 150 min -> afternoon bucket fallback
            caffeineDose("morn", 5, 11, 30, 100.0), // 240 min -> morning bucket (excluded)
            caffeineDose("eve", 8, 17, 30, 100.0),  // 120 min -> evening bucket (excluded)
        )
        val outcomesB = mapOf(
            dayIso(4) to outcome(4),
            dayIso(6) to outcome(6),
            dayIso(9) to outcome(9),
            dayIso(5) to outcome(5),
            dayIso(8) to outcome(8),
        )
        val broadened = PkSimilarDayMatcher.findSimilarDays(target, candidatesSparsePrimary, outcomesB)
        assertEquals(3, broadened.size)
        assertEquals("p1", broadened[0].referenceDose.id)
        assertEquals("Similar dose & time", broadened[0].matchTierLabel)
        assertTrue(broadened.drop(1).all { it.matchTierLabel == "Same afternoon window" })
        assertEquals(setOf("p1", "fb1", "fb2"), broadened.map { it.referenceDose.id }.toSet())
    }

    @Test
    fun weeklyLongActingGlp1StrictlyIsolatesTitrationStepsAt10PctAndIgnoresTimeOfDay() {
        fun tirzDose(id: String, daysBefore: Long, hour: Int, mg: Double): DoseEvent = DoseEvent(
            id = id,
            compoundId = "tirzepatide_sc",
            compoundName = "Tirzepatide (SC Weekly)",
            doseMg = mg,
            takenAtEpochSec = epochOn(daysBefore, hour, 0),
            halfLifeHours = 120.0,
            doseAmount = mg,
            doseUnit = DoseUnit.MG,
            route = Route.SUBCUTANEOUS,
        )

        val target5mg = tirzDose("t_cur", 0, 8, 5.0)
        val candidates = listOf(
            tirzDose("w_25a", 42, 8, 2.5),  // 2.5 mg step -> MUST NOT match 5.0 mg
            tirzDose("w_25b", 35, 8, 2.5),  // 2.5 mg step -> MUST NOT match 5.0 mg
            tirzDose("w_50a", 21, 20, 5.0), // 5.0 mg at 20:00 (12h diff) -> STILL matches same step!
            tirzDose("w_50b", 14, 9, 5.0),  // 5.0 mg at 09:00
            tirzDose("w_50c", 7, 8, 5.0),   // 5.0 mg at 08:00
            tirzDose("w_75", 28, 8, 7.5),   // 7.5 mg step -> MUST NOT match 5.0 mg
        )
        val outcomes = listOf(42L, 35L, 28L, 21L, 14L, 7L).associate { dayIso(it) to outcome(it) }

        val matches = PkSimilarDayMatcher.findSimilarDays(target5mg, candidates, outcomes)
        assertEquals(3, matches.size)
        assertEquals(listOf("w_50c", "w_50b", "w_50a"), matches.map { it.referenceDose.id })
        assertTrue(matches.all { it.matchTierLabel == "Other 5 mg weeks" })

        // Reverse check: 2.5 mg target never matches 5.0 mg weeks
        val target25mg = tirzDose("t_25", 0, 8, 2.5)
        val matches25 = PkSimilarDayMatcher.findSimilarDays(target25mg, candidates, outcomes)
        assertEquals(2, matches25.size)
        assertEquals(listOf("w_25b", "w_25a"), matches25.map { it.referenceDose.id })
        assertTrue(matches25.all { it.matchTierLabel == "Other 2.5 mg weeks" })
    }

    @Test
    fun ethanolUsesPlusMinus14GramsToleranceAndResolvesAlcoholAlias() {
        fun drink(id: String, compoundId: String, daysBefore: Long, hour: Int, grams: Double): DoseEvent = DoseEvent(
            id = id,
            compoundId = compoundId,
            compoundName = "Ethanol (Alcohol)",
            doseMg = grams * 1_000.0,
            takenAtEpochSec = epochOn(daysBefore, hour, 0),
            halfLifeHours = 0.0,
            doseAmount = grams,
            doseUnit = DoseUnit.G,
        )

        val target = drink("e_cur", "ethanol", 0, 20, 28.0) // 2 standard drinks
        val candidates = listOf(
            drink("e_14g", "alcohol", 4, 20, 14.0),  // -14 g exact boundary + alias -> MATCH
            drink("e_42g", "ethanol", 8, 20, 42.0),  // +14 g exact boundary -> MATCH
            drink("e_45g", "ethanol", 6, 20, 45.0),  // +17 g -> REJECTED
            drink("e_10g", "ethanol", 5, 20, 10.0),  // -18 g -> REJECTED
            drink("e_28g", "ethanol", 10, 20, 28.0), // exact match -> ranks #1
        )
        val outcomes = listOf(4L, 5L, 6L, 8L, 10L).associate { dayIso(it) to outcome(it, confounders = setOf("ALCOHOL")) }

        val matches = PkSimilarDayMatcher.findSimilarDays(target, candidates, outcomes)
        assertEquals(3, matches.size)
        assertEquals("e_28g", matches[0].referenceDose.id)
        assertEquals(setOf("e_28g", "e_14g", "e_42g"), matches.map { it.referenceDose.id }.toSet())
    }

    @Test
    fun deterministicRankingTieBreaksByMostRecentDateCapsAt4Respects180DayLookbackAndDeduplicatesSameDay() {
        val target = caffeineDose("t", 0, 10, 0, 100.0)

        val candidates = listOf(
            // Same day as target -> excluded
            caffeineDose("same_day", 0, 9, 45, 100.0),
            // Exact score ties (doseDiff=0, timeDiff=0): more recent dates must rank first
            caffeineDose("tie_old", 30, 10, 0, 100.0),
            caffeineDose("tie_mid", 15, 10, 0, 100.0),
            caffeineDose("tie_new", 5, 10, 0, 100.0),
            // Two doses on day -10: better dose (10:05 100mg) must win and day -10 must appear at most once
            caffeineDose("d10_worse", 10, 11, 0, 125.0),
            caffeineDose("d10_best", 10, 10, 5, 100.0),
            // 5th valid candidate within 180d (should be cut by top-4 cap)
            caffeineDose("fifth", 180, 10, 30, 110.0),
            // 181 days ago -> strictly outside 180d lookback
            caffeineDose("too_old", 181, 10, 0, 100.0),
            // Dose out of ±35% tolerance (136 mg) -> excluded
            caffeineDose("too_high", 2, 10, 0, 136.0),
            // Wrong unit family (IU) -> excluded
            DoseEvent("wrong_unit", "caffeine", "Caffeine", 100.0, epochOn(3, 10, 0), 5.5, doseAmount = 100.0, doseUnit = DoseUnit.IU),
        )
        val outcomes = listOf(0L, 2L, 3L, 5L, 10L, 15L, 30L, 180L, 181L).associate { dayIso(it) to outcome(it) }

        val matches = PkSimilarDayMatcher.findSimilarDays(target, candidates, outcomes)
        assertEquals(4, matches.size)
        assertEquals(
            listOf("tie_new", "tie_mid", "tie_old", "d10_best"),
            matches.map { it.referenceDose.id },
        )

        // Exact boundary 180d IS included when fewer than 4 closer matches exist
        val edgeOnly = PkSimilarDayMatcher.findSimilarDays(
            target,
            candidates.filter { it.id in setOf("fifth", "too_old") },
            outcomes,
        )
        assertEquals(1, edgeOnly.size)
        assertEquals("fifth", edgeOnly.single().referenceDose.id)
    }

    @Test
    fun emptyStateReturnsZeroMatchesAndModelsContainZeroStatisticalVerdictFields() {
        val target = caffeineDose("t", 0, 16, 0, 100.0)
        assertTrue(PkSimilarDayMatcher.findSimilarDays(target, emptyList(), emptyMap()).isEmpty())

        // Unknown target dose never fabricates matches
        val unknownTarget = target.copy(doseUnknown = true)
        assertTrue(
            PkSimilarDayMatcher.findSimilarDays(
                unknownTarget,
                listOf(caffeineDose("c1", 2, 16, 0, 100.0)),
                mapOf(dayIso(2) to outcome(2)),
            ).isEmpty(),
        )

        // Structural zero-stats guard: PkSimilarDayMatch & PkDayBodyOutcome expose zero statistical verdict fields
        val forbiddenFieldFragments = listOf("pvalue", "p_value", "confidence", "ci_", "slope", "regression", "verdict", "forecast", "effect", "zscore")
        val inspectedFields = (PkSimilarDayMatch::class.java.declaredFields + PkDayBodyOutcome::class.java.declaredFields)
            .map { it.name.lowercase() }
        for (field in inspectedFields) {
            for (forbidden in forbiddenFieldFragments) {
                assertFalse("Prohibited statistical field '$field' found", field.contains(forbidden))
            }
        }
    }

    @Test
    fun primary90MinTierStrictlyOutranksCloserDoseDiurnalFallbackMatches() {
        val target = caffeineDose("target", 0, 15, 30, 100.0)

        // 2 primary matches with high dose diff (+35%) and 75-80m time diff (score ~0.77-0.79)
        // vs 4 exact-dose afternoon fallbacks at 13:50 (100m diff, score ~0.56).
        // Primary matches MUST rank #1 and #2 and NEVER be evicted by lower-score fallbacks!
        val candidates = listOf(
            caffeineDose("prim_a", 10, 14, 15, 135.0), // primary (75 min, +35%)
            caffeineDose("prim_b", 12, 14, 10, 135.0), // primary (80 min, +35%)
            caffeineDose("fb_1", 1, 13, 50, 100.0),    // fallback (100 min, 0%)
            caffeineDose("fb_2", 2, 13, 50, 100.0),    // fallback (100 min, 0%)
            caffeineDose("fb_3", 3, 13, 50, 100.0),    // fallback (100 min, 0%)
            caffeineDose("fb_4", 4, 13, 50, 100.0),    // fallback (100 min, 0%)
        )
        val outcomes = listOf(1L, 2L, 3L, 4L, 10L, 12L).associate { dayIso(it) to outcome(it) }

        val matches = PkSimilarDayMatcher.findSimilarDays(target, candidates, outcomes)
        assertEquals(4, matches.size)
        assertEquals(listOf("prim_a", "prim_b", "fb_1", "fb_2"), matches.map { it.referenceDose.id })
        assertEquals("Similar dose & time", matches[0].matchTierLabel)
        assertEquals("Similar dose & time", matches[1].matchTierLabel)
        assertEquals("Same afternoon window", matches[2].matchTierLabel)
        assertEquals("Same afternoon window", matches[3].matchTierLabel)
    }

    @Test
    fun midnightWrapAndNonUtcTimezoneOffsetPreserveLocalDayIsolationAndCircularTimeDiff() {
        // 1. Midnight wraparound in UTC: 23:30 vs 00:15 on an earlier calendar day -> 45 min primary match
        val lateTarget = caffeineDose("late_target", 0, 23, 30, 100.0)
        val earlyPast = caffeineDose("early_past", 2, 0, 15, 100.0)
        val wrapMatches = PkSimilarDayMatcher.findSimilarDays(
            targetDose = lateTarget,
            candidateDoses = listOf(earlyPast),
            // 00:15 is of the evening before.
            outcomesByDayIso = mapOf(dayIso(3) to outcome(3)),
            zoneId = ZoneOffset.UTC,
        )
        assertEquals(1, wrapMatches.size)
        assertEquals(45, wrapMatches.single().timeDiffMinutes)
        assertEquals("Similar dose & time", wrapMatches.single().matchTierLabel)

        // 2. Non-UTC ZoneId (America/Los_Angeles, UTC-8 in November):
        //    2026-11-20 20:00 PST is 2026-11-21 04:00 UTC (UTC date differs from local date).
        val laZone = ZoneId.of("America/Los_Angeles")
        fun laDose(id: String, localDate: LocalDate, hour: Int, minute: Int, mg: Double): DoseEvent = DoseEvent(
            id = id,
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = mg,
            takenAtEpochSec = ZonedDateTime.of(localDate, LocalTime.of(hour, minute), laZone).toEpochSecond(),
            halfLifeHours = 5.5,
            doseAmount = mg,
            doseUnit = DoseUnit.MG,
        )

        val targetLa = laDose("la_target", LocalDate.of(2026, 11, 20), 20, 0, 100.0)
        val sameLocalDayLa = laDose("la_same_day", LocalDate.of(2026, 11, 20), 19, 30, 100.0)
        val prevLocalDayLa = laDose("la_prev_day", LocalDate.of(2026, 11, 19), 20, 15, 105.0)
        val laOutcomes = mapOf(
            "2026-11-20" to PkDayBodyOutcome(dayIso = "2026-11-20", sleepPerfPct = 70.0),
            "2026-11-19" to PkDayBodyOutcome(dayIso = "2026-11-19", sleepPerfPct = 82.0),
        )

        val laMatches = PkSimilarDayMatcher.findSimilarDays(
            targetDose = targetLa,
            candidateDoses = listOf(sameLocalDayLa, prevLocalDayLa),
            outcomesByDayIso = laOutcomes,
            zoneId = laZone,
        )
        assertEquals(1, laMatches.size)
        assertEquals("la_prev_day", laMatches.single().referenceDose.id)
        assertEquals("2026-11-19", laMatches.single().outcome.dayIso)
        assertEquals(15, laMatches.single().timeDiffMinutes)
        assertEquals("Similar dose & time", laMatches.single().matchTierLabel)
    }

    @Test
    fun westwardTimezoneShiftUsesCaptureOffsetSoMorningDosesNeverPairWithPriorNight() {
        // User logs 06:30 AM morning caffeine at capture zone UTC+0 (offset = 0) across days,
        // plus an evening 22:30 PM dose on the prior calendar night in UTC+0,
        // then travels -8 h westward so the current device ZoneId is UTC-8.
        // Without capture utcOffsetSeconds, 06:30 UTC+0 would look like 22:30 of the *prior day*!
        val captureZone = ZoneOffset.UTC
        val currentDeviceZone = ZoneOffset.ofHours(-8)

        fun morningDose(daysBack: Long): DoseEvent {
            val d = anchorDay.minusDays(daysBack)
            return DoseEvent(
                id = "morning_$daysBack",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 120.0,
                takenAtEpochSec = d.atTime(6, 30).toEpochSecond(captureZone),
                halfLifeHours = 5.5,
                doseAmount = 120.0,
                doseUnit = DoseUnit.MG,
                utcOffsetSeconds = 0,
            )
        }

        val target = morningDose(daysBack = 0L)
        val morningCandidates = (1L..4L).map { morningDose(it) }
        val priorNightEveningWrongBucket = DoseEvent(
            id = "wrong_night_2230",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 120.0,
            takenAtEpochSec = anchorDay.minusDays(1L).atTime(22, 30).toEpochSecond(captureZone),
            halfLifeHours = 5.5,
            doseAmount = 120.0,
            doseUnit = DoseUnit.MG,
            utcOffsetSeconds = 0,
        )
        val outcomes = (1L..5L).associate { back ->
            val iso = anchorDay.minusDays(back).toString()
            iso to PkDayBodyOutcome(dayIso = iso, deepMinutes = 70.0 - back)
        }

        val matches = PkSimilarDayMatcher.findSimilarDays(
            targetDose = target,
            candidateDoses = morningCandidates + priorNightEveningWrongBucket,
            outcomesByDayIso = outcomes,
            zoneId = currentDeviceZone,
            maxMatches = 4,
        )

        assertEquals(4, matches.size)
        // 0% of matches may come from the wrong prior-night 22:30 bucket or shifted prior calendar day.
        assertTrue(matches.none { it.referenceDose.id == "wrong_night_2230" })
        assertEquals(
            listOf("morning_1", "morning_2", "morning_3", "morning_4"),
            matches.map { it.referenceDose.id },
        )
        assertTrue(matches.all { it.timeDiffMinutes == 0 })
    }
}
