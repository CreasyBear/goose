package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.analytics.EffortScore
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Strain day panel and a workout page resolve one zone model, so the same labels and the same header. */
class GooseStrainDayZonesTest {
    private val model = GooseWorkoutHrMath.ZoneModel(190.0, 60.0, EffortScore.ZoneScheme.HRR50)
    private val window = EpochWindow(0L, 86_400L)

    @Test fun coreMinutesAreLabelledByTheModelNotByPercentOfMax() {
        val day = WorkoutZoneMath.slicesFromAuthoritativeMinutes(listOf(10.0, 5.0, 6.0, 7.0, 8.0, 9.0), model)
        assertEquals(GooseWorkoutHrMath.zoneBands(model).map { it.rangeLabel }, day.map { it.rangeLabel })
        assertEquals(listOf(5.0, 6.0, 7.0, 8.0, 9.0), day.map { it.minutes })
    }

    @Test fun samplesAreBinnedByTheModelsEdges() {
        // 120 bpm is 46% of reserve under HRR (zone 0) but 63% of max (zone 2): the model decides.
        val samples = (0L..600L step 60L).map { TimedDatum(it, 120.0) }
        val hrr = strainDayZones(null, EpochWindow(0L, 600L), model) { samples.map { com.noop.core.CoreRead.HeartPoint(it.ts, it.value!!) } }
        assertEquals(0.0, hrr.sumOf { it.minutes }, 1e-9)
        val max = strainDayZones(null, EpochWindow(0L, 600L), GooseWorkoutHrMath.ZoneModel(190.0)) { samples.map { com.noop.core.CoreRead.HeartPoint(it.ts, it.value!!) } }
        assertEquals(10.0, max.first { it.zone == 2 }.minutes, 1e-9)
    }

    @Test fun headerComesFromTheModel() {
        assertEquals("HRR 60–190 BPM", GooseWorkoutHrMath.zoneHeaderMeta(model))
        assertEquals("MAX 190 BPM", GooseWorkoutHrMath.zoneHeaderMeta(GooseWorkoutHrMath.ZoneModel(190.0)))
    }
}
