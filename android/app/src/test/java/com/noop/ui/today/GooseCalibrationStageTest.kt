package com.noop.ui.today

import com.noop.analytics.BaselineStatus
import com.noop.analytics.Baselines
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.twin.TwinStateReadout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Kotlin half of the calibration contract; `GooseCalibrationStageTests.swift` asserts the same ladder and words. */
class GooseCalibrationStageTest {

    @Test
    fun thresholdsAreBaselinesOwn() {
        assertEquals(Baselines.minNightsSeed, GooseCalibrationStage.SEED_NIGHTS)
        assertEquals(Baselines.earlyAdaptNights, GooseCalibrationStage.REFINE_NIGHTS)
        assertEquals(Baselines.minNightsTrust, GooseCalibrationStage.TRUST_NIGHTS)
        assertEquals(Baselines.vitalCarryDays, GooseCalibrationStage.VITAL_CARRY_DAYS)
        assertEquals(Baselines.staleDays, GooseCalibrationStage.STALE_NIGHTS)
        assertEquals(
            listOf(4, 8, 14, 7, 14),
            listOf(
                GooseCalibrationStage.SEED_NIGHTS, GooseCalibrationStage.REFINE_NIGHTS, GooseCalibrationStage.TRUST_NIGHTS,
                GooseCalibrationStage.VITAL_CARRY_DAYS, GooseCalibrationStage.STALE_NIGHTS,
            ),
        )
    }

    @Test
    fun theLadder() {
        val ladder = listOf(
            -2 to GooseCalibrationStage.DAY0_EMPTY, 0 to GooseCalibrationStage.DAY0_EMPTY, 1 to GooseCalibrationStage.SEEDING,
            3 to GooseCalibrationStage.SEEDING, 4 to GooseCalibrationStage.PROVISIONAL, 7 to GooseCalibrationStage.PROVISIONAL,
            8 to GooseCalibrationStage.REFINING, 13 to GooseCalibrationStage.REFINING, 14 to GooseCalibrationStage.CALIBRATED,
            400 to GooseCalibrationStage.CALIBRATED,
        )
        for ((nights, stage) in ladder) {
            assertEquals("$nights nights", stage, GooseCalibrationStage.resolve(nights))
            assertEquals("14 nights without one is not yet stale", stage, GooseCalibrationStage.resolve(nights, 14))
        }
        for (nights in listOf(4, 7, 8, 13, 14, 400)) {
            assertEquals("$nights nights", GooseCalibrationStage.STALE, GooseCalibrationStage.resolve(nights, 15))
        }
        for (nights in listOf(0, 1, 3)) {
            assertNotEquals("an unusable baseline cannot go stale", GooseCalibrationStage.STALE, GooseCalibrationStage.resolve(nights, 400))
        }
    }

    /** The live `Baselines.computeStatus`: the stage is that status with the provisional band split and zero named. */
    @Test
    fun everyStageRefinesTheBaselineStatus() {
        for (nights in 0..40) {
            for (since in 0..40) {
                val status = Baselines.computeStatus(nights, since)
                val stage = GooseCalibrationStage.resolve(nights, since)
                val expected = when (stage) {
                    GooseCalibrationStage.DAY0_EMPTY, GooseCalibrationStage.SEEDING -> BaselineStatus.CALIBRATING
                    GooseCalibrationStage.PROVISIONAL, GooseCalibrationStage.REFINING -> BaselineStatus.PROVISIONAL
                    GooseCalibrationStage.CALIBRATED -> BaselineStatus.TRUSTED
                    GooseCalibrationStage.STALE -> BaselineStatus.STALE
                }
                assertEquals("$nights nights, $since since", expected, status)
                val usable = status == BaselineStatus.PROVISIONAL || status == BaselineStatus.TRUSTED
                assertEquals("$nights nights, $since since", usable, stage.canShowRecoveryPct)
            }
        }
    }

    /** Negative control: three valid nights never show a Recovery, whatever the scorer returned; the fourth does. */
    @Test
    fun threeNightsSuppressRecovery() {
        val three = GooseCalibrationStatus(3)
        assertEquals(GooseCalibrationStage.SEEDING, three.stage)
        assertFalse(three.canShowRecoveryPct)
        assertNull(three.displayedRecoveryPct(64.0))
        assertEquals(1, three.nightsUntilRecovery)
        for (nights in 0 until 4) {
            assertFalse("$nights nights", GooseCalibrationStatus(nights).canShowRecoveryPct)
            assertNull("$nights nights", GooseCalibrationStatus(nights).displayedRecoveryPct(99.0))
        }
        val four = GooseCalibrationStatus(4)
        assertTrue(four.canShowRecoveryPct)
        assertEquals(64.0, four.displayedRecoveryPct(64.0))
        assertNull(four.displayedRecoveryPct(Double.NaN))
        assertNull(four.displayedRecoveryPct(null))
        val stale = GooseCalibrationStatus(30, 15)
        assertFalse(stale.canShowRecoveryPct)
        assertNull(stale.displayedRecoveryPct(64.0))
    }

    @Test
    fun progressWordsAreFactual() {
        val lines = listOf(
            GooseCalibrationStatus(0) to "No nights yet · Recovery needs 4 nights",
            GooseCalibrationStatus(2) to "Night 2 of 4 · Calibrating HRV & RHR",
            GooseCalibrationStatus(5) to "Night 5 of 14 · Provisional baseline",
            GooseCalibrationStatus(9) to "Night 9 of 14 · Refining baseline",
            GooseCalibrationStatus(37) to "Baseline calibrated · 37 nights",
            GooseCalibrationStatus(37, 16) to "Baseline stale · No valid night in 16 nights",
        )
        assertEquals(GooseCalibrationStage.entries.toSet(), lines.map { it.first.stage }.toSet())
        for ((status, line) in lines) {
            assertEquals(line, status.progressDescriptor)
            assertEquals(line, emptyList<TwinStateReadout.Violation>(), TwinStateReadout.violations(line))
        }
        assertEquals(
            "the word check is live",
            listOf(TwinStateReadout.Violation.CHEERLEADING), TwinStateReadout.violations("Night 2 of 4 · Great start!"),
        )
    }

    @Test
    fun vitalsCarrySevenDays() {
        assertTrue(GooseCalibrationStatus(5, 7).canCarryVitals)
        assertFalse(GooseCalibrationStatus(5, 8).canCarryVitals)
        assertFalse(GooseCalibrationStatus(0).canCarryVitals)
    }

    @Test
    fun countsAreReadAsNonNegative() {
        val status = GooseCalibrationStatus(-4, -1)
        assertEquals(GooseCalibrationStatus(0), status)
        assertEquals(GooseCalibrationStatus(0).hashCode(), status.hashCode())
        assertEquals(GooseCalibrationStage.DAY0_EMPTY, status.stage)
        assertNotEquals(GooseCalibrationStatus(9, 2), GooseCalibrationStatus(9, 3))
        assertEquals(
            listOf("DAY0_EMPTY", "SEEDING", "PROVISIONAL", "REFINING", "CALIBRATED", "STALE"),
            GooseCalibrationStage.entries.map { it.name },
        )
    }

    @Test
    fun twinReadout() {
        val signals = TwinStateReadout.Signals(heartRateBpm = 58, restingHrBpm = 52, sleepMinutes = 462.0, caffeineActiveMg = 142.0)
        fun text(status: GooseCalibrationStatus, past: Boolean = false, state: TwinStateId = TwinStateId.IDLE_PERCH): String =
            status.twinReadout(past, state, signals).text
        assertEquals("Past day · Resting HR 52 · Sleep 7h 42m", text(GooseCalibrationStatus(9), past = true, state = TwinStateId.CAFFEINE_PEAK))
        assertEquals("No data yet · Connect a source", text(GooseCalibrationStatus(0)))
        assertEquals("Calibrating · Night 2 of 4", text(GooseCalibrationStatus(2), state = TwinStateId.CAFFEINE_PEAK))
        assertEquals("Calibrating · Night 3 of 4", text(GooseCalibrationStatus(3)))
        assertEquals("Baseline stale · No valid night in 16 nights", text(GooseCalibrationStatus(20, 16)))
        assertEquals("Calm baseline · HR 58 · Sleep 7h 42m", text(GooseCalibrationStatus(4)))
        assertEquals("Caffeine peak · 142 mg active · HR 58", text(GooseCalibrationStatus(4), state = TwinStateId.CAFFEINE_PEAK))
        assertEquals(TwinStateReadout.live(TwinStateId.IDLE_PERCH), GooseCalibrationStatus(4).twinReadout(false, TwinStateId.IDLE_PERCH))
    }
}
