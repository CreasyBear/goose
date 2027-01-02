package com.noop.ui.twin

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ProvenanceRejection
import com.noop.biohack.twin.TwinModality
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.WorkoutProvenanceResult
import com.noop.biohack.twin.WorkoutProvenanceVerifier
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.domain.RecoveryTier
import com.noop.prefs.TemperatureUnit
import com.noop.ui.ChargeConfidenceLevel
import com.noop.ui.RecoveryUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The goose's own unlock rules get their inputs on the scale they were written for. `WorkoutRow.strain` and
 * `CoreRead.Day.effort` are the stored 0–100 Effort; the ledger's `dayStrain` and the verifier's workout `strain`
 * compare on WHOOP's 0–21 Strain (`RED_DAY_MAX_STRENGTH_STRAIN = 8.0`, `MAX_REST_HONORED_STRAIN = 8.0`).
 * Both hosts are covered: Today's twin ([todayTwinGearRecord]) and the Pond ([assemblePondUnlockInputsPure]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class TwinLedgerStrainScaleTest {

    private val date = LocalDate.of(2026, 12, 9)
    private val zone = ZoneOffset.UTC
    private val redCharge = 30.0

    private fun strength(day: LocalDate, storedEffort: Double?) = WorkoutRow(
        deviceId = "strap",
        startTs = day.atTime(18, 0).toEpochSecond(zone),
        endTs = day.atTime(18, 40).toEpochSecond(zone),
        sport = "Strength Training",
        source = "strap",
        durationS = 2_400.0,
        avgHr = 118,
        maxHr = 152,
        strain = storedEffort,
    )

    private fun coreDay(effort: Double?) = CoreRead.Day(
        day = date.toString(),
        charge = redCharge, effort = effort, rest = 70.0,
        sleepMinutes = 420.0, deepMinutes = 70.0, remMinutes = 90.0, lightMinutes = 260.0,
        efficiency = 90.0, restingHr = 58, hrv = 41.0, respRate = 15.0, spo2 = 97.0,
        skinTempDev = 0.2, steps = 6000,
    )

    /** What Today's twin hands the verifier for one session, on a Charge-30 day. */
    private fun todayVerdict(storedEffort: Double?): WorkoutProvenanceResult {
        val record = todayTwinGearRecord(date.toString(), coreDay(storedEffort), redCharge, listOf(strength(date, storedEffort)))
        return WorkoutProvenanceVerifier.verify(record.workouts.single(), record.chargePct)
    }

    @Test
    fun `a light strength session on a red day is not suppressed, a hard one is`() {
        // Effort 30 is strain 6.3: under 8.0, so the session counts.
        assertEquals(WorkoutProvenanceResult.Verified(TwinModality.STRENGTH, "TIER_A_OPTICAL_HR"), todayVerdict(30.0))
        // Effort 60 is strain 12.6: 8.0 or more on a red day is suppressed, as the rule was written.
        assertEquals(WorkoutProvenanceResult.Rejected(ProvenanceRejection.SUPPRESSED_LOW_CHARGE), todayVerdict(60.0))
    }

    @Test
    fun `the workout reaches the verifier on 0 to 21`() {
        val record = todayTwinGearRecord(date.toString(), coreDay(30.0), redCharge, listOf(strength(date, 30.0)))
        assertEquals(6.3, record.workouts.single().strain!!, 1e-9)
        assertEquals(6.3, record.dayStrain, 1e-9)
    }

    @Test
    fun `a stored Effort of 0 and a missing strain behave as before`() {
        // 0 stays 0: under 8.0 and present, so the session is verified on its heart rate.
        assertEquals(WorkoutProvenanceResult.Verified(TwinModality.STRENGTH, "TIER_A_OPTICAL_HR"), todayVerdict(0.0))
        // Missing stays missing: no strain and no zones is an unverified entry, as it was.
        val missing = todayTwinGearRecord(date.toString(), coreDay(null), redCharge, listOf(strength(date, null)))
        assertNull(missing.workouts.single().strain)
        assertEquals(0.0, missing.dayStrain, 0.0)
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY),
            WorkoutProvenanceVerifier.verify(missing.workouts.single(), missing.chargePct),
        )
    }

    @Test
    fun `a day on Today unlocks the kettlebell for a light red-day strength session`() {
        val light = ActivityUnlockLedger.evaluate(
            listOf(todayTwinGearRecord(date.toString(), coreDay(30.0), redCharge, listOf(strength(date, 30.0)))),
        )
        assertEquals(1, light.verifiedStrengthDays)
        assertTrue(light.isUnlocked(TwinPropId.TINY_KETTLEBELL))
        val hard = ActivityUnlockLedger.evaluate(
            listOf(todayTwinGearRecord(date.toString(), coreDay(60.0), redCharge, listOf(strength(date, 60.0)))),
        )
        assertEquals(0, hard.verifiedStrengthDays)
        assertFalse(hard.isUnlocked(TwinPropId.TINY_KETTLEBELL))
    }

    /** What the host hands the goose for today: Scored at Charge 30, one strength session at [storedEffort]. */
    private fun snapshotModalities(storedEffort: Double): Set<TwinModality> = assembleGooseTwinSignalSnapshot(
        selectedDate = date,
        matchedSnapshot = null,
        day = coreDay(storedEffort),
        recoveryState = RecoveryUiState.Scored(
            score = redCharge,
            tier = RecoveryTier.Low,
            confidence = ChargeConfidenceLevel.SOLID,
            baselineNights = 14,
            feverFlagged = false,
            skinTempDevC = null,
            temp = TemperatureUnit.CELSIUS,
        ),
        dayWorkouts = listOf(strength(date, storedEffort)),
        liveBpm = null,
        activeWorkoutSportName = null,
        activeWorkoutZone = null,
        restModeActive = false,
        persisted = GooseTwinPersistedState(),
        activeTrial = null,
        latestFalsifiedTrialId = null,
        hasUnseenCoachCue = false,
        plannedBedtimeMinutes = 23 * 60,
        habitualMidsleepMinutes = null,
        z4ThresholdBpm = 150,
        honkTapImpulseId = 0L,
        monotonicElapsedMs = 1_000L,
        wallEpochSec = date.atTime(20, 0).toEpochSecond(zone),
        localMinuteOfDay = 20 * 60,
    ).verifiedTodayModalities

    @Test
    fun `the goose's own snapshot verifies a light red-day strength session and not a hard one`() {
        // verifiedTodayModalities drives the beak kettlebell, the sprint prop and the Pond goose's Cedar Track weight.
        assertTrue(TwinModality.STRENGTH in snapshotModalities(storedEffort = 30.0))
        assertFalse(TwinModality.STRENGTH in snapshotModalities(storedEffort = 60.0))
    }

    @Test
    fun `eight light strength days on red days earn the eight-day strength prop in the Pond`() {
        assertEquals(8, pondStrength(storedEffort = 30.0).verifiedStrengthDays)
        assertTrue(pondStrength(storedEffort = 30.0).isUnlocked(TwinPropId.CHALK_CLAP_AURA))
        assertEquals(0, pondStrength(storedEffort = 60.0).verifiedStrengthDays)
        assertFalse(pondStrength(storedEffort = 60.0).isUnlocked(TwinPropId.CHALK_CLAP_AURA))
    }

    private fun pondStrength(storedEffort: Double) = (1L..8L).map { date.minusDays(it) }.let { days ->
        assemblePondUnlockInputsPure(
            store = InMemoryBiohackStore(),
            selectedDate = date,
            workouts = days.map { strength(it, storedEffort) },
            sleepPoints = emptyList(),
            chargePoints = days.map { CoreRead.Point(it.toString(), redCharge) },
            effortPoints = emptyList(),
            zone = zone,
        ).ledger
    }
}
