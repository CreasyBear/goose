package com.noop.ui.strain

import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.prefs.UnitSystem
import com.noop.ui.StrainTargetBand
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class R4StrainWorkoutAxisAndCopyTest {

    @Test
    fun workoutHrSeriesAlignsEndTickToStopTimeAndRemovesDuplicateStopLabel() {
        val day = LocalDate.of(2026, 12, 5)
        val start = day.atTime(17, 45).toEpochSecond(ZoneOffset.UTC)
        val stop = day.atTime(18, 35).toEpochSecond(ZoneOffset.UTC)
        val viewport = EpochWindow(start, stop + 120L) // +2 min tail -> 6:37 PM
        val dates = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val samples = (0..52).map { m -> TimedDatum(start + m * 60L, 120.0 + (m % 15)) }
        val zoneModel = WorkoutZoneMath.resolveZoneBreakdown(null, samples, viewport, 190, 60.0).zoneModel

        val series = workoutHrSeries(
            key = DatasetKey("strap", "workout_hr", "$start:$stop", "UTC", 1L),
            samples = samples,
            viewport = viewport,
            workoutEndTs = stop,
            zoneModel = zoneModel,
            recovery = null,
            doseEpochs = emptyList(),
            zone = ZoneOffset.UTC,
            dates = dates,
        )

        assertEquals("bpm", series.unit)
        assertEquals("Stop 6:35\u00A0PM", series.xTicks.last().label)
        assertEquals(stop, series.xTicks.last().instantS)
        assertFalse(series.xTicks.any { it.label.contains("6:37") })
        assertTrue(
            "Stop marker must stay visually anchored without duplicating 'Stop 6:35 PM' label",
            series.markers.none { it.label.startsWith("Stop") },
        )
    }

    @Test
    fun strainDaySummaryUsesLowercaseSessionCountAndHourLabels() {
        val day = LocalDate.of(2026, 12, 5)
        val start = day.atTime(0, 0).toEpochSecond(ZoneOffset.UTC)
        val end = day.plusDays(1).atTime(0, 0).toEpochSecond(ZoneOffset.UTC)
        val window = EpochWindow(start, end)
        val summary = summarizeDayStrainMetrics(
            dayEffortScore = 0.0,
            dayEffortResult = null,
            dayWorkouts = emptyList(),
            zoneTotalMinutes = 0.0,
            dayWindow = window,
            nowEpochSec = start + 3600L,
        )
        assertEquals("0 sessions", summary.workoutSubText)
        assertNull(summary.distanceKm)

        val model = computeCumulativeStrainChronograph(
            curve = listOf(start + 3600L to 0.0, end to 0.0),
            hrPoints = listOf(TimedDatum(start + 3600L, 68.0), TimedDatum(start + 7200L, 74.0)),
            dayWindow = window,
            workouts = emptyList<WorkoutRow>(),
            target = StrainTargetBand(10.0, 14.0, "10.0–14.0"),
            authoritativeDayStrain0To21 = 0.0,
        )
        val us12h = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val series = strainDaySeries(
            model = model,
            key = DatasetKey("strap", "strain", day.toString(), "UTC", 1L),
            date = day,
            zone = ZoneOffset.UTC,
            dates = us12h,
            workouts = emptyList<WorkoutRow>(),
        )
        assertEquals(listOf("12 AM", "6 AM", "12 PM", "6 PM"), series.xTicks.map { it.label })
        assertEquals("—", com.noop.ui.trends.GooseMetricKey.Distance.formatValue(summary.distanceKm, system = UnitSystem.METRIC))
        assertEquals("0", com.noop.ui.trends.GooseMetricKey.Steps.formatValue(CoreRead.Point(day.toString(), 0.0).value))
    }
}
