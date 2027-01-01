package com.noop.ui.nutrition

import android.app.Application
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.FoodDayRequest
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.honestSegments
import com.noop.ui.designsystem.preparePlot
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A plot breaks its line wherever a sample's `source` changes. Food day and multi-day energy/scale series keep
 * one consistent source per lane so prepared lanes have no unintended break between consecutive readings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NutritionPlotLineTest {
    private val zone = ZoneOffset.UTC

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

    private fun assertOneRun(lane: List<PlotSpec.Sample>) {
        assertTrue("no break between consecutive readings", lane.none { it.value == null })
        assertEquals(1, honestSegments(lane).size)
    }

    @Test
    fun theFoodDayIntakeIsOneLineAcrossMealsOfDifferentKinds() = runBlocking {
        val day = LocalDate.parse("2026-12-18")
        val bTs = day.atTime(8, 0).atZone(zone).toEpochSecond()
        val lTs = day.atTime(12, 0).atZone(zone).toEpochSecond()
        val dTs = day.atTime(19, 0).atZone(zone).toEpochSecond()
        val fromSec = day.atTime(4, 0).atZone(zone).toEpochSecond()
        val throughSec = day.plusDays(1).atTime(4, 0).atZone(zone).toEpochSecond()

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """
                    {
                      "day": "2026-12-18",
                      "meals": [
                        {"kind": "breakfast", "start": $bTs, "entries": [{"id": "b1", "loggedAt": $bTs, "day": "2026-12-18", "meal": "breakfast", "name": "Oats", "totals": {"energy_kcal": 400.0}}], "totals": {"energy_kcal": 400.0}},
                        {"kind": "lunch", "start": $lTs, "entries": [{"id": "l1", "loggedAt": $lTs, "day": "2026-12-18", "meal": "lunch", "name": "Bowl", "totals": {"energy_kcal": 600.0}}], "totals": {"energy_kcal": 600.0}},
                        {"kind": "dinner", "start": $dTs, "entries": [{"id": "d1", "loggedAt": $dTs, "day": "2026-12-18", "meal": "dinner", "name": "Salmon", "totals": {"energy_kcal": 700.0}}], "totals": {"energy_kcal": 700.0}}
                      ],
                      "totals": {"energy_kcal": 1700.0}
                    }
                """.trimIndent()
                else -> """{}"""
            }
        }

        val res = FoodAdapter.foodDay(
            FoodDayRequest(1L, "live:1", 1L, dTs + 1_800L, "2026-12-18", "UTC", fromSec, throughSec),
        )
        assertTrue(res is Result.Ok)
        val proj = (res as Result.Ok).value
        val samples = proj.traceEpochSec.mapIndexedNotNull { idx, sec ->
            proj.eatenKcal.getOrNull(idx)?.let { kcal -> PlotSpec.Sample(sec * 1_000L, kcal, "food") }
        }
        assertTrue(samples.size >= 4)
        val spec = PlotSpec(
            PlotSpec.Mode.Line,
            samples.first().epochMs..samples.last().epochMs,
            listOf(PlotSpec.Lane("eaten", Signal.Strain, samples)),
            spoken = "Food day intake",
        )
        assertOneRun(preparePlot(spec, 400).lanes.single())
    }

    @Test
    fun bothAdaptiveTdeeSeriesAreOneLineAcrossDays() {
        val epochs = (0..3).map { 1_765_800_000_000L + it * 86_400_000L }
        val expenditureValues = (0..3).map { 2_200.0 + it * 10.0 }
        val scaleValues = (0..3).map { 80.0 - it * 0.1 }
        val expenditure = epochs.mapIndexed { idx, ms -> PlotSpec.Sample(ms, expenditureValues[idx], "tdee") }
        val scale = epochs.mapIndexed { idx, ms -> PlotSpec.Sample(ms, scaleValues[idx], "scale") }

        for (samples in listOf(expenditure, scale)) {
            val plot = PlotSpec(
                PlotSpec.Mode.Line,
                epochs.first()..epochs.last(),
                listOf(PlotSpec.Lane("s", Signal.Strain, samples)),
                spoken = "TDEE",
            )
            assertOneRun(preparePlot(plot, 400).lanes.single())
        }
        assertEquals(expenditureValues, expenditure.map { it.value })
        assertEquals(scaleValues, scale.map { it.value })
    }
}
