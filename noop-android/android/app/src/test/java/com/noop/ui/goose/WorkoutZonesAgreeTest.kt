package com.noop.ui.goose


import com.noop.ui.WorkoutEditing
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutZonesAgreeTest {
    private val model = GooseWorkoutHrMath.ZoneModel(190.0)
    private val window = EpochWindow(0L, 1_800L)
    private fun trace(bpm: Double) = (0L..1_800L step 15L).map { TimedDatum(it, bpm) }
    private fun stored() = WorkoutZoneMath.slicesFromAuthoritativeMinutes(listOf(5.0, 10.0, 8.0, 4.0, 1.0), model)

    @Test fun samplesBeatStoredZones() {
        val z = WorkoutZoneMath.zonesFromTraceOr(stored(), model, trace(76.0), window)
        // 76 bpm is below the Z1 floor: the trace says no zone minutes, and the stored 28 do not come back.
        assertEquals(0.0, z.sumOf { it.minutes }, 0.01)
    }

    @Test fun aTraceInTheZonesFillsThem() {
        val z = WorkoutZoneMath.zonesFromTraceOr(stored(), model, trace(150.0), window)
        assertEquals(30.0, z.sumOf { it.minutes }, 0.5)
        assertTrue(z.single { it.minutes > 0.0 }.zone >= 3)
    }

    @Test fun samplesFillZonesWhenCoreHadNone() {
        val z = WorkoutZoneMath.zonesFromTraceOr(emptyList(), model, trace(170.0), window)
        assertTrue(z.any { it.minutes > 0.0 })
    }

    @Test fun withoutSamplesStoredZonesStand() =
        assertEquals(stored(), WorkoutZoneMath.zonesFromTraceOr(stored(), model, emptyList(), window))

    @Test fun zoneRowsIncludingBelowZoneOneSumToTheDuration() {
        // 20 of 30 minutes at 150 bpm; the other 10 sit below zone 1.
        val zones = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(
            (0L..1_200L step 15L).map { TimedDatum(it, 150.0) } + (1_215L..1_800L step 15L).map { TimedDatum(it, 70.0) },
            window, model,
        )
        val rows = WorkoutZoneMath.sessionZoneRows(zones, 30.0)
        assertEquals(30.0, rows.sumOf { it.minutes }, 0.5)
        assertEquals(1.0, rows.sumOf { it.fraction.toDouble() }, 0.02)
        assertEquals(0, rows.first().zone)
    }
}

class WorkoutEndAndAverageTest {
    @Test fun aStrapDropoutIsNoHeartRateNotTimeBelowZoneOne() {
        val model = GooseWorkoutHrMath.ZoneModel(190.0)
        val window = EpochWindow(0L, 1_800L)
        // 20 min at 150, 8 min with no samples, 2 min at 70 (below zone 1).
        val samples = (0L..1_200L step 15L).map { TimedDatum(it, 150.0) } + (1_680L..1_800L step 15L).map { TimedDatum(it, 70.0) }
        val zones = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(samples, window, model)
        val gap = WorkoutZoneMath.noReadingMinutes(samples, 0L, 1_800L)
        val rows = WorkoutZoneMath.sessionZoneRows(zones, 30.0, gap)
        assertEquals(2.0, rows.single { it.name == "Below zone 1" }.minutes, 0.5)
        assertEquals(8.0, rows.single { it.name == "No heart rate" }.minutes, 0.5)
        assertEquals(30.0, rows.sumOf { it.minutes }, 0.5)
    }

    @Test fun trimmedWarmUpWithReadingsIsBelowZoneOneNotNoHeartRate() {
        val model = GooseWorkoutHrMath.ZoneModel(190.0)
        // 40 min session: 5 min walk-in at 90 bpm (outside the scored window), then 35 min at 150.
        val samples = (0L..300L step 15L).map { TimedDatum(it, 90.0) } + (315L..2_400L step 15L).map { TimedDatum(it, 150.0) }
        val zones = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(samples, EpochWindow(300L, 2_400L), model)
        val rows = WorkoutZoneMath.sessionZoneRows(zones, 40.0, WorkoutZoneMath.noReadingMinutes(samples, 0L, 2_400L))
        assertEquals(5.0, rows.single { it.name == "Below zone 1" }.minutes, 0.5)
        assertTrue(rows.none { it.name == "No heart rate" })
        assertEquals(40.0, rows.sumOf { it.minutes }, 0.5)
    }

    @Test fun storedZonesKeepTheirRemainderAsBelowZoneOne() {
        val zones = WorkoutZoneMath.slicesFromAuthoritativeMinutes(listOf(0.0, 10.0, 10.0, 5.0, 5.0, 0.0), null)
        val rows = WorkoutZoneMath.sessionZoneRows(zones, 40.0)
        assertEquals(10.0, rows.single { it.name == "Below zone 1" }.minutes, 0.01)
    }

    @Test fun anEndedSessionWithNoHeartRateIsKeptOnceItRunsAMinute() {
        assertTrue(com.noop.ui.WorkoutEditing.keepsEndedSession(300L))
        assertTrue(com.noop.ui.WorkoutEditing.keepsEndedSession(60L))
    }

    @Test fun aSessionUnderAMinuteIsNotKeptAndTheNoticeSaysSo() {
        assertTrue(!com.noop.ui.WorkoutEditing.keepsEndedSession(23L))
        assertTrue(com.noop.ui.WorkoutEditing.TOO_SHORT_NOTICE.isNotBlank())
    }

    @Test fun tileAndTraceReadOneAverageEvenWhenTheStoredOneIsOff() {
        // Samples average 100.5 -> 101; a stored 100 (integer division) must not show for a manual row.
        val samples = listOf(TimedDatum(0L, 100.0), TimedDatum(10L, 101.0), TimedDatum(20L, 100.0), TimedDatum(30L, 101.0))
        val stats = GooseWorkoutHrMath.windowStats(samples, 0L, 30L)
        val (tile, _) = GooseWorkoutHrMath.headerAvgMax(100, 101, manual = true, stats = stats)
        assertEquals(101, tile)
    }
}
