package com.noop.biohack.twin

import com.noop.biohack.BlockBootstrapResult
import com.noop.biohack.EffectDirection
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

class ActivityUnlockLedgerTest {

    private fun verifiedWorkout(
        sport: String,
        durationSec: Double,
        startSec: Long = 1_800_000_000L,
        source: String = "manual",
    ): ArchiveWorkoutInput = ArchiveWorkoutInput(
        sport = sport,
        source = source,
        startEpochSec = startSec,
        endEpochSec = startSec + durationSec.toLong(),
        durationSec = durationSec,
        avgHr = if (source == "lifting") null else 148,
        maxHr = if (source == "lifting") null else 174,
        strain = if (source == "lifting") null else 12.2,
        hrSampleCoverage = if (source == "lifting") null else 0.92,
    )

    private fun sampleEvidence(
        id: String,
        verdict: ProtocolState,
        adherencePct: Double = 92.9,
        confounderOverlapPct: Double = 7.1,
        baselineCount: Int = 14,
        activeCount: Int = 14,
    ): EvidenceEntry = EvidenceEntry(
        evidenceId = id,
        trialId = "T-$id",
        hypothesisId = "H-$id",
        compound = "Tart Cherry Extract",
        doseMg = 480.0,
        primaryMetric = PrimaryMetric.HRV_MS,
        expectedDirection = EffectDirection.INCREASE,
        verdict = verdict,
        effect = BlockBootstrapResult(
            metric = PrimaryMetric.HRV_MS,
            pointEstimate = if (verdict == ProtocolState.CONFIRMED) 4.8 else -0.4,
            ciLower95 = if (verdict == ProtocolState.CONFIRMED) 1.6 else -2.1,
            ciUpper95 = if (verdict == ProtocolState.CONFIRMED) 7.9 else 1.2,
            baselineMeanResidual = 0.0,
            activeMeanResidual = if (verdict == ProtocolState.CONFIRMED) 4.8 else -0.4,
            baselineCount = baselineCount,
            activeCount = activeCount,
            blockLengthDays = 3,
            bootstrapIterations = 2000,
            practicalThreshold = 3.0,
        ),
        adherencePct = adherencePct,
        confounderOverlapPct = confounderOverlapPct,
        observedConfounders = emptySet(),
        washoutCleanDays = 7,
        auditedAtEpochSec = 1_800_000_000L,
        rationale = "Synthetic test verdict",
    )

    @Test
    fun retroactive900DayReplayIsByteIdenticalAcrossShuffledOrdersAndFast() {
        val startDate = LocalDate.of(2024, 6, 1)
        val days = (0 until 900).map { i ->
            val iso = startDate.plusDays(i.toLong()).toString()
            val worn = i % 11 != 0 // ~818 worn days
            val workouts = when {
                !worn -> emptyList()
                i % 30 == 0 -> listOf(verifiedWorkout("Sailing", 3_600.0))
                i % 15 == 0 -> listOf(
                    verifiedWorkout("Cycling", 3_600.0, startSec = 1_800_000_000L),
                    verifiedWorkout("Running", 2_100.0, startSec = 1_800_004_200L), // 10 min T2 brick
                )
                i % 7 == 0 -> listOf(verifiedWorkout("Running", 2_400.0))
                i % 9 == 0 -> listOf(verifiedWorkout("Strength", 2_700.0, source = "lifting"))
                else -> emptyList()
            }
            val evidence = when (i) {
                200 -> listOf(sampleEvidence("E-200", ProtocolState.CONFIRMED))
                500 -> listOf(sampleEvidence("E-500", ProtocolState.NEGATIVE))
                else -> emptyList()
            }
            ArchiveDayRecord(
                civilDateIso = iso,
                wristValid = worn,
                chargePct = if (i % 19 == 0) 28.0 else 74.0,
                sleepMinutes = if (worn) 455.0 else null,
                dayStrain = if (i % 19 == 0) 4.2 else 11.4,
                restModeHonored = i % 19 == 0,
                bedtimeCaffeineMg = if (i % 5 == 0) 32.0 else 8.0,
                hasConfirmedPkDose = worn && i % 2 == 0,
                awake01to05Excursion = i == 42,
                activeTrialPhase = if (i in 180..199) ProtocolState.ACTIVE_STACK else null,
                auditedEvidenceEntries = evidence,
                workouts = workouts,
            )
        }

        val t0 = System.nanoTime()
        val orderedResult = ActivityUnlockLedger.evaluate(days)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        val shuffled = days.shuffled(Random(7)) + listOf(days[10], days[200], days[500]) // inject duplicates
        val shuffledResult = ActivityUnlockLedger.evaluate(shuffled)

        assertEquals(900, orderedResult.daysScanned)
        assertEquals(orderedResult, shuffledResult)
        assertEquals(ActivityUnlockLedger.levelForXp(orderedResult.lifetimeXp), orderedResult.level)
        assertEquals(45, ActivityUnlockLedger.levelForXp(11_420L))
        assertTrue("Expected veteran level >= 42, got ${orderedResult.level}", orderedResult.level >= 42)
        assertTrue("Expected < 200ms replay, took ${elapsedMs}ms", elapsedMs < 200L)

        // All major modality gear categories unlocked legitimately
        assertTrue(orderedResult.isUnlocked(TwinPropId.CAPTAINS_HAT))
        assertTrue(orderedResult.isUnlocked(TwinPropId.TACKING_DINGHY_MOUNT))
        assertTrue(orderedResult.isUnlocked(TwinPropId.SEA_SPRAY_AURA))
        assertTrue(orderedResult.isUnlocked(TwinPropId.CARBON_RUNNING_SHOES))
        assertTrue(orderedResult.isUnlocked(TwinPropId.TERRY_SWEATBAND))
        assertTrue(orderedResult.isUnlocked(TwinPropId.SPEED_LINES_AURA))
        assertTrue(orderedResult.isUnlocked(TwinPropId.PIXEL_ROAD_BICYCLE))
        assertTrue(orderedResult.isUnlocked(TwinPropId.TRI_AERO_HELMET))
        assertTrue(orderedResult.isUnlocked(TwinPropId.TINY_KETTLEBELL))
        assertTrue(orderedResult.isUnlocked(TwinPropId.KNITTED_BAYER_BLANKET))
        assertTrue(orderedResult.isUnlocked(TwinPropId.CAMPFIRE_CHAIR))
        assertTrue(orderedResult.isUnlocked(TwinPropId.SLEEP_CAP))
        assertTrue(orderedResult.isUnlocked(TwinPropId.LAB_GOGGLES))
        assertTrue(orderedResult.isUnlocked(TwinPropId.MOKA_ESPRESSO_POT))
        assertTrue(orderedResult.isUnlocked(TwinPropId.MINING_HEADLAMP_0142))
        assertTrue(orderedResult.isUnlocked(TwinPropId.OCCAMS_RAZOR_CREST))
        assertTrue(orderedResult.isUnlocked(TwinPropId.TINFOIL_NOOTROPIC_CROWN))
    }

    @Test
    fun redDayRestModeParitySuppressesWorkoutGrindAndRewardsHonoredRest() {
        val redGrindDay = ArchiveDayRecord(
            civilDateIso = "2026-12-01",
            wristValid = true,
            chargePct = 28.0,
            dayStrain = 15.8,
            restModeHonored = false,
            workouts = listOf(verifiedWorkout("Running", 3_600.0)),
        )
        val grindEval = ActivityUnlockLedger.evaluate(listOf(redGrindDay))
        assertEquals(0, grindEval.verifiedRunningDays)
        assertFalse(grindEval.isUnlocked(TwinPropId.TERRY_SWEATBAND))
        assertEquals(ActivityUnlockLedger.XP_WORN_DAY, grindEval.lifetimeXp)

        val redRestDay = ArchiveDayRecord(
            civilDateIso = "2026-12-01",
            wristValid = true,
            chargePct = 28.0,
            dayStrain = 4.2,
            restModeHonored = true,
        )
        val restEval = ActivityUnlockLedger.evaluate(listOf(redRestDay))
        assertEquals(1, restEval.honoredRestDays)
        assertTrue(restEval.isUnlocked(TwinPropId.KNITTED_BAYER_BLANKET))
        assertEquals(
            ActivityUnlockLedger.XP_WORN_DAY + ActivityUnlockLedger.XP_REST_HONORED_PARITY,
            restEval.lifetimeXp,
        )

        // Gaming RestMode toggle on a high-strain day (>= 8.0) earns 0 rest credit
        val fakeRestDay = redRestDay.copy(dayStrain = 12.5)
        val fakeRestEval = ActivityUnlockLedger.evaluate(listOf(fakeRestDay))
        assertEquals(0, fakeRestEval.honoredRestDays)
        assertFalse(fakeRestEval.isUnlocked(TwinPropId.KNITTED_BAYER_BLANKET))

        // Leaving strap off all day (wristValid = false) with RestMode toggled on earns 0 XP and 0 rest gear
        val offWristRestDays = (1..5).map { d ->
            ArchiveDayRecord(
                civilDateIso = String.format(java.util.Locale.US, "2026-12-%02d", d),
                wristValid = false,
                chargePct = null,
                dayStrain = 0.0,
                restModeHonored = true,
            )
        }
        val offWristEval = ActivityUnlockLedger.evaluate(offWristRestDays)
        assertEquals(0, offWristEval.honoredRestDays)
        assertEquals(0L, offWristEval.lifetimeXp)
        assertFalse(offWristEval.isUnlocked(TwinPropId.KNITTED_BAYER_BLANKET))
        assertFalse(offWristEval.isUnlocked(TwinPropId.CAMPFIRE_CHAIR))
        assertFalse(offWristEval.isUnlocked(TwinPropId.SOURDOUGH_LOAF))

        // Non-finite dayStrain fails closed for RestMode credit
        val nanStrainEval = ActivityUnlockLedger.evaluate(listOf(redRestDay.copy(dayStrain = Double.NaN)))
        assertEquals(0, nanStrainEval.honoredRestDays)
    }

    @Test
    fun editedSleepRequiresOpticalCoverageToUnlockSleepCap() {
        val spoofedDays = (1..7).map { d ->
            ArchiveDayRecord(
                civilDateIso = String.format(java.util.Locale.US, "2026-11-%02d", d),
                wristValid = true,
                sleepMinutes = 510.0,
                editedSleep = true,
                sleepHrCoverage = 0.35, // < 0.75 rejected!
            )
        }
        val spoofEval = ActivityUnlockLedger.evaluate(spoofedDays)
        assertEquals(0, spoofEval.verifiedSleepNights)
        assertFalse(spoofEval.isUnlocked(TwinPropId.SLEEP_CAP))

        val verifiedDays = spoofedDays.map { it.copy(sleepHrCoverage = 0.88) }
        val verifiedEval = ActivityUnlockLedger.evaluate(verifiedDays)
        assertEquals(7, verifiedEval.verifiedSleepNights)
        assertTrue(verifiedEval.isUnlocked(TwinPropId.SLEEP_CAP))
    }

    @Test
    fun karlPopperNullVerdictAwardsDoubleXpAndEpistemicGearWhileRejectingConfoundedOrZeroDayTrials() {
        val confirmedEval = ActivityUnlockLedger.evaluate(
            listOf(
                ArchiveDayRecord(
                    civilDateIso = "2026-12-01",
                    wristValid = true,
                    auditedEvidenceEntries = listOf(sampleEvidence("E-1", ProtocolState.CONFIRMED)),
                ),
            ),
        )
        val popperEval = ActivityUnlockLedger.evaluate(
            listOf(
                ArchiveDayRecord(
                    civilDateIso = "2026-12-01",
                    wristValid = true,
                    auditedEvidenceEntries = listOf(sampleEvidence("E-2", ProtocolState.NEGATIVE)),
                ),
            ),
        )

        // Popper null verdict awards 2x the trial XP of CONFIRMED (+60 vs +30)
        assertEquals(ActivityUnlockLedger.XP_WORN_DAY + 30L, confirmedEval.lifetimeXp)
        assertEquals(ActivityUnlockLedger.XP_WORN_DAY + 60L, popperEval.lifetimeXp)
        assertEquals(1, popperEval.popperNullVerdictCount)
        assertTrue(popperEval.isUnlocked(TwinPropId.OCCAMS_RAZOR_CREST))
        assertTrue(popperEval.isUnlocked(TwinPropId.TINFOIL_NOOTROPIC_CROWN))
        assertFalse(confirmedEval.isUnlocked(TwinPropId.OCCAMS_RAZOR_CREST))

        // Confounded or 0-day fake trial gets 0 Popper bonus and 0 Lab Goggles
        val fakeEval = ActivityUnlockLedger.evaluate(
            listOf(
                ArchiveDayRecord(
                    civilDateIso = "2026-12-01",
                    wristValid = true,
                    auditedEvidenceEntries = listOf(
                        sampleEvidence("E-3", ProtocolState.NEGATIVE, adherencePct = 50.0, baselineCount = 0, activeCount = 0),
                    ),
                ),
            ),
        )
        assertEquals(0, fakeEval.popperNullVerdictCount)
        assertFalse(fakeEval.isUnlocked(TwinPropId.OCCAMS_RAZOR_CREST))
        assertFalse(fakeEval.isUnlocked(TwinPropId.LAB_GOGGLES))
        assertEquals(ActivityUnlockLedger.XP_WORN_DAY, fakeEval.lifetimeXp)
    }

    @Test
    fun splitMix64IsDeterministicAndAntiSaveScum() {
        val seed = 0x123456789ABCDEF0L
        assertEquals(SplitMix64.mix(seed, 42L), SplitMix64.mix(seed, 42L))
        assertNotEquals(SplitMix64.mix(seed, 42L), SplitMix64.mix(seed, 43L))
        val u = SplitMix64.unitDouble(seed, 7L)
        assertTrue(u >= 0.0 && u < 1.0)
    }
}
