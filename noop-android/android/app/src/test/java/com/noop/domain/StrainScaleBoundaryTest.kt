package com.noop.domain

import android.app.Application
import com.noop.biohack.pkDaySummaryOf
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalStore
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import com.noop.data.buildNamedWeek
import com.noop.prefs.EffortScale
import com.noop.prefs.TemperatureUnit
import com.noop.ui.RecoveryUiState
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.concierge.buildBiometricSnapshot
import com.noop.ui.journal.strainWeekWorkoutStrain
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.strain.workoutHistory
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TodayFacts
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayMetricKind
import com.noop.ui.today.TodayMetrics
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.twin.assembleGooseTwinSignalSnapshot
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.twin.todayTwinGearRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The scale rule on [GooseLogic.effortToWhoopStrain], held by value at every live boundary where the stored 0–100
 * Effort leaves the data layer: a stored Effort of 60 goes in, WHOOP's Strain 12.6 comes out. A new reader on one of
 * these paths that skips the conversion (60 out) or converts twice (2.646 out) fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class StrainScaleBoundaryTest {

    private val date = LocalDate.of(2026, 12, 9)
    private val iso = date.toString()
    private val zone = ZoneOffset.UTC
    private val stored = 60.0
    private val shown = 12.6

    private fun coreDay(effort: Double?) = CoreRead.Day(
        day = iso,
        charge = 62.0, effort = effort, rest = 80.0,
        sleepMinutes = 450.0, deepMinutes = 80.0, remMinutes = 95.0, lightMinutes = 275.0,
        efficiency = 91.0, restingHr = 52, hrv = 61.0, respRate = 14.5, spo2 = 97.0,
        skinTempDev = 0.1, steps = 8000,
    )

    private fun dailyRow(day: String, effort: Double?) = DailyMetric(
        deviceId = "strap", day = day, totalSleepMin = 450.0, restingHr = 52, avgHrv = 61.0, recovery = 62.0, strain = effort,
    )

    private fun workout(effort: Double?) = WorkoutRow(
        deviceId = "strap",
        startTs = date.atTime(17, 0).toEpochSecond(zone),
        endTs = date.atTime(17, 40).toEpochSecond(zone),
        sport = "Running",
        source = "strap",
        durationS = 2_400.0,
        avgHr = 148,
        maxHr = 172,
        strain = effort,
    )

    @Test
    fun theConversionItself() {
        assertEquals(shown, GooseLogic.effortToWhoopStrain(stored)!!, 1e-9)
        assertEquals(stored, GooseLogic.whoopStrainToStoredEffort(shown), 1e-9)
        assertEquals("12.6", GooseLogic.formatStrainFromEffort(stored))
    }

    @Test
    fun todaysStrainRow() {
        val day = TodayGolden.ofDay(date, ZoneOffset.UTC, coreDay(stored))
        val row = TodayMetrics.rows(TodayFacts(day, failed = false, isToday = true)).single { it.kind == TodayMetricKind.Strain }
        assertEquals(shown, row.track.marker!!, 1e-9)
        assertEquals("12.6", (row.shown as GooseShown.Value).readout.text)
    }

    @Test
    fun theTwinOnToday() {
        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = date,
            matchedSnapshot = null,
            day = coreDay(stored),
            recoveryState = RecoveryUiState.Unscored(UnscoredRecoveryReason.OFF_WRIST),
            dayWorkouts = emptyList(),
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
            wallEpochSec = date.atTime(12, 0).toEpochSecond(zone),
            localMinuteOfDay = 12 * 60,
        )
        assertEquals(shown, snap.dayStrain!!, 1e-9)
    }

    @Test
    fun theTwinsUnlockLedgerRow() {
        // Today's twin and the row Today sends the Swift core (`TodayUiState` → `TodayCoreStream.archiveDayOf`) are
        // built by this one function: the day's strain and each session's strain reach the ledger and the verifier on
        // 0–21. The Pond's own ArchiveWorkoutInput (`assemblePondUnlockInputsPure`) is not exposed by value; its verdicts
        // are held in `TwinLedgerStrainScaleTest`.
        val record = todayTwinGearRecord(iso, coreDay(stored), 62.0, listOf(workout(stored)))
        assertEquals(shown, record.dayStrain, 1e-9)
        assertEquals(shown, record.workouts.single().strain!!, 1e-9)
    }

    @Test
    fun theConciergesBiometricSnapshot() {
        val today = GooseTodaySnapshot(
            datasetKey = DatasetKey("strap", "today", "24h", "UTC", 1L),
            date = date,
            day = coreDay(stored),
            baselines = emptyMap(),
            hrPoints = emptyList(),
            journalCount = 0,
            provenance = null,
            chargeProvenance = null,
        )
        assertEquals(shown, buildBiometricSnapshot(date, today)!!.strain!!, 1e-9)
    }

    @Test
    fun thePkDaySummary() {
        assertEquals(shown, pkDaySummaryOf(coreDay(stored)).dayStrain!!, 1e-9)
        assertEquals(shown, pkDaySummaryOf(dailyRow(iso, stored)).dayStrain!!, 1e-9)
    }

    @Test
    fun theJournalsDaySummaries() {
        assertEquals(shown, JournalStore.daySummaryOf(coreDay(stored)).dayStrain!!, 1e-9)
        assertEquals(shown, JournalStore.daySummaryOf(dailyRow(iso, stored)).dayStrain!!, 1e-9)
    }

    @Test
    fun thePondsStrainSeries() {
        assertEquals(shown, GooseStoreGateway.pondStrainSeries(listOf(CoreRead.Point(iso, stored))).single().value, 1e-9)
    }

    @Test
    fun theStrainWeek() {
        val week = buildNamedWeek(
            range = NamedWeekRange.containing(date, zone),
            today = date,
            effort = listOf(CoreRead.Point(iso, stored)),
            workouts = listOf(workout(stored)),
            doses = null,
            nights = emptyList(),
        )
        assertEquals(shown, week.days.single { it.date == date }.strain!!, 1e-9)
        assertEquals("12.6", strainWeekWorkoutStrain(workout(stored)))
    }

    @Test
    fun trendsAndItsBaselines() {
        val peak = workoutHistory(GooseMetricKey.PeakStrain, listOf(workout(stored)), emptyList(), iso, iso, zone).single()
        assertEquals(shown, peak.value, 1e-9)
    }

    @Test
    fun everyWorkoutSurface() {
        assertEquals(shown, GooseLogic.resolveSessionStrain21(workout(stored))!!, 1e-9)
        assertEquals("12.6", GooseLogic.formatSessionStrain(workout(stored)))
    }

    @Test
    fun theStrainTargetNotifierInput() {
        // AppViewModelDaily hands StrainTargetNotifier `UnitFormatter.effortValue(row.strain, EffortScale.WHOOP)`.
        assertEquals(shown, UnitFormatter.effortValue(stored, EffortScale.WHOOP), 1e-9)
    }

    @Test
    fun theRadarsPriorDayStrain() {
        // The radar names yesterday's strain when it is 14 or more on 0–21: Effort 70 is 14.7, Effort 60 is 12.6.
        fun confounders(yesterdayEffort: Double) = GooseDeviationRadarMath.evaluate(
            selectedDate = date,
            days = listOf(dailyRow(date.minusDays(1).toString(), yesterdayEffort), dailyRow(iso, stored)),
            temp = TemperatureUnit.CELSIUS,
        ).confoundersActive
        assertTrue(confounders(70.0).contains("prior strain 14.7"))
        assertFalse(confounders(stored).any { it.startsWith("prior strain") })
    }
}
