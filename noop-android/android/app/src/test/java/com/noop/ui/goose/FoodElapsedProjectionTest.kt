package com.noop.ui.goose

import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.presentFoodDay
import com.noop.presentFoodEnergy
import com.noop.presentFoodWeek
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodKcalScale
import com.noop.readmodel.FoodWeekRequest
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FoodElapsedProjectionTest {
    private val zone = ZoneId.of("Australia/Perth")
    private val day = LocalDate.of(2026, 12, 22)
    private fun epoch(h: Int, m: Int = 0, s: Int = 0) = day.atTime(h, m, s).atZone(zone).toEpochSecond()
    private val start = epoch(4)
    private val end = day.plusDays(1).atTime(4, 0).atZone(zone).toEpochSecond()
    private val cutoff = epoch(9, 17, 13)
    private val bed = epoch(22, 37)
    private val breakfast = epoch(8, 10)
    private val profile = FoodAdapter.EnergyProfile(72.0, 175.0, 31, 184, "female", "history", listOf("ignore"), "moderate")
    private val dayRequest = FoodDayRequest(1, "sample", 1, cutoff, day.toString(), zone.id, start, end, bed)
    private val energyRequest = FoodEnergyRequest(1, "sample", 1, cutoff, day.toString(), zone.id, "default", null, bed)
    private val calls = mutableListOf<Pair<String, JSONObject>>()

    @Before fun setUp() {
        FoodAdapter.resetForTest()
        FoodAdapter.runtimeAvailable = { true }
    }

    @After fun tearDown() = FoodAdapter.resetForTest()

    private fun install(detail: String, food: String? = null, weekCutoff: Long = end - 1) {
        FoodAdapter.runtimeCall = { op, raw ->
            val args = JSONObject(raw)
            calls.add(op to args)
            val requested = args.optString("day")
            when (op) {
                "food.day" -> when (requested) {
                    day.toString() -> food ?: """{"day":"$day","meals":[{"entries":[{"id":"oats","loggedAt":$breakfast,
                        "totals":{"energy_kcal":400}}]}],"totals":{"energy_kcal":400}}"""
                    day.minusDays(2).toString() -> """{"day":"$requested","totals":{"energy_kcal":600}}"""
                    else -> """{"day":"$requested","meals":[]}"""
                }
                "energy.detail" -> detail
                "energy.plan" -> """{"today":"$day","currentFormula":"mifflinStJeor","formulaTdeeKcal":2000}"""
                "energy.burns" -> """{"today":"$day","cutoffSec":$weekCutoff,"burns":[{"day":"${day.minusDays(1)}","total":1800},
                    {"day":"$day","total":377.2},{"day":"${day.plusDays(1)}","total":2600}]}"""
                else -> null
            }
        }
    }

    @Test fun dayAndEnergyUseTheSameNativeCurveAtTheExactCutoff() = runBlocking<Unit> {
        // The raw rate describes the covered portion only. The core has already attributed the gap.
        install("""{"day":"$day","today":"$day","dayStartTs":$start,
            "selected":{"day":"$day","source":"strapWornTime","sourceLabel":"Strap, worn-time estimate","active":60,"confidenceLabel":"Partial","total":377.2},
            "points":[{"start":0,"duration":14400,"kcalPerMinute":1.25}],
            "elapsed":{"dayStartSec":$start,"dayEndSec":$end,"cutoffSec":$cutoff,"coveredSec":14400,
                "totalKcal":377.2,"coveredKcal":300,"uncoveredBasalKcal":77.2,"coverage":0.75658,"rateKcalPerHour":75,
                "points":[{"epochSec":$start,"kcal":0,"estimatedGap":false},
                          {"epochSec":${epoch(8)},"kcal":300,"estimatedGap":false},
                          {"epochSec":$cutoff,"kcal":377.2,"estimatedGap":true}]}}""")
        val food = presentFoodDay((FoodAdapter.foodDay(dayRequest, profile) as Result.Ok).value)
        val energy = presentFoodEnergy((FoodAdapter.foodEnergy(energyRequest, profile) as Result.Ok).value)
        val timeline = requireNotNull(food.timeline)
        assertEquals(timeline, energy.timeline)
        assertEquals(listOf(start, epoch(8), breakfast, cutoff), food.traceEpochSec)
        assertEquals(food.traceEpochSec, energy.traceEpochSec)
        assertEquals(listOf(0.0, 0.0, 400.0, 400.0), food.eatenKcal)
        assertEquals(food.eatenKcal, energy.eatenKcal)
        assertEquals(listOf(0.0, 300.0, null, 377.2), food.burnedKcal)
        assertEquals(food.burnedKcal, energy.burnedKcal)
        assertEquals(377.2, requireNotNull(energy.expendedKcal), 1e-6)
        assertEquals(22.8, requireNotNull(energy.balanceKcal), 1e-6)
        assertEquals(2000.0, requireNotNull(energy.formulaTdeeKcal), 1e-6)
        assertNull(energy.predictedKcal)
        assertEquals(75.0, requireNotNull(timeline.rateKcalPerHour), 0.0)
        assertEquals(1.25, requireNotNull(energy.rate), 0.0)
        assertEquals(0.75658, requireNotNull(timeline.elapsedCoverage), 1e-6)
        assertEquals(1.0 / 6, requireNotNull(energy.coverage), 1e-6)
        assertEquals(77.2, requireNotNull(timeline.uncoveredBasalKcal), 0.0)
        assertTrue(timeline.points.last().estimatedGap)
        assertEquals("Partial", timeline.confidenceLabel)
        assertEquals("Strap, worn-time estimate", energy.sourceLabel)
        assertEquals(cutoff, timeline.nowSec)
        assertEquals(250f / 1440f, requireNotNull(timeline.fraction(breakfast)), 1e-6f)
        assertEquals(1117f / 1440f, requireNotNull(timeline.fraction(requireNotNull(timeline.bedtimeSec))), 1e-6f)
        assertEquals(timeline.fraction(cutoff), timeline.fraction(food.traceEpochSec.last()))
        assertNull(timeline.fraction(start - 1))
        assertEquals(start, calls.first { it.first == "goose.foodDay" }.second.getLong("dayStartEpochSec"))
        val energyCalls = calls.filter { it.first.startsWith("energy.") }
        assertEquals(4, energyCalls.size)
        for ((_, args) in energyCalls) {
            assertEquals(184, args.getJSONObject("energyProfile").getInt("maxHR"))
            assertEquals("history", args.getString("formulaLog"))
            assertEquals("moderate", args.getString("activity"))
            assertEquals("ignore", args.getJSONArray("dismissedWorkouts").getString(0))
        }
    }

    @Test fun mealsAfterTheNativeCutoffAreExcludedFromAllThreeComparisons() = runBlocking<Unit> {
        val through = cutoff + 15
        install("""{"day":"$day","today":"$day","elapsed":{"dayStartSec":$start,"dayEndSec":$end,
            "cutoffSec":$through,"totalKcal":377.2,"points":[]}}""",
            food = """{"day":"$day","meals":[{"entries":[
                {"id":"a","loggedAt":$breakfast,"totals":{"energy_kcal":400}},
                {"id":"b","loggedAt":$through,"totals":{"energy_kcal":10}},
                {"id":"c","loggedAt":${through + 1},"totals":{"energy_kcal":100}}]}],"totals":{"energy_kcal":510}}""", weekCutoff = through)
        val food = (FoodAdapter.foodDay(dayRequest, profile) as Result.Ok).value
        val energy = (FoodAdapter.foodEnergy(energyRequest, profile) as Result.Ok).value
        val week = (FoodAdapter.foodWeek(FoodWeekRequest(1, "sample", 1, cutoff, day.toString(), zone.id, false), profile) as Result.Ok).value
        assertEquals(410.0, requireNotNull(food.energyKcal), 0.0)
        assertEquals(410.0, requireNotNull(food.eatenKcal.last()), 0.0)
        assertEquals(food.energyKcal, energy.consumedKcal)
        assertEquals(food.energyKcal, week.kcal.last())
    }

    @Test fun unavailableProfileShowsTimedIntakeWithoutAnInventedBurn() = runBlocking<Unit> {
        install("""{"day":"$day","summaries":[],"points":[]}""")
        val incomplete = FoodAdapter.EnergyProfile(null, 175.0, 31, 184, null, "", emptyList())
        val food = (FoodAdapter.foodDay(dayRequest.copy(bedtimeSec = null), incomplete) as Result.Ok).value
        assertTrue("missing_energy_profile" in food.missingReasons)
        assertNull(food.timeline?.bedtimeSec)
        assertTrue(food.burnedKcal.all { it == null })
        assertTrue(breakfast in food.traceEpochSec)
        assertEquals(cutoff, food.traceEpochSec.last())
        assertFalse(calls.any { it.second.has("energyProfile") })
    }

    @Test fun coveredTimeAloneCannotSupplyElapsedBurnOrNet() = runBlocking<Unit> {
        install("""{"day":"$day","today":"$day","points":[{"start":0,"duration":300,"kcalPerMinute":2}],
            "elapsed":{"dayStartSec":$start,"dayEndSec":$end,"cutoffSec":$cutoff,"coveredSec":300,
                "coveredKcal":10,"rateKcalPerHour":120,"points":[]}}""")
        val state = presentFoodEnergy((FoodAdapter.foodEnergy(energyRequest, profile) as Result.Ok).value)
        assertNull(state.expendedKcal)
        assertNull(state.balanceKcal)
        assertTrue(state.burnedKcal.all { it == null })
        assertEquals(10.0, requireNotNull(state.timeline?.coveredKcal), 0.0)
        assertEquals(120.0, requireNotNull(state.timeline?.rateKcalPerHour), 0.0)
        assertNull(state.timeline?.uncoveredBasalKcal)
    }

    @Test fun closedDayKeepsTheSummaryButNeverDrawsAnUnattributedCurve() = runBlocking<Unit> {
        install("""{"day":"$day","today":"${day.plusDays(1)}","selected":{"day":"$day","total":1715,"projected":2800},
            "points":[{"start":0,"duration":300,"kcalPerMinute":2}],
            "elapsed":{"dayStartSec":$start,"dayEndSec":$end,"cutoffSec":$end,"coveredSec":300,
                       "totalKcal":1715,"points":[]}}""")
        val energy = presentFoodEnergy((FoodAdapter.foodEnergy(energyRequest.copy(nowSec = end + 500), profile) as Result.Ok).value)
        assertEquals(end, energy.traceEpochSec.last())
        assertNull(energy.timeline?.nowSec)
        assertNull(energy.predictedKcal)
        assertNull(energy.formulaTdeeKcal)
        assertTrue(energy.burnedKcal.all { it == null })
        assertEquals(1715.0, requireNotNull(energy.expendedKcal), 0.0)
    }

    @Test fun weekPairsByDateAndKeepsTheOpenDayUntilFour() = runBlocking<Unit> {
        install("{}")
        val request = FoodWeekRequest(1, "sample", 1, end - 30, day.toString(), zone.id, false)
        val rolling = presentFoodWeek((FoodAdapter.foodWeek(request, profile) as Result.Ok).value)
        assertEquals(day.toString(), rolling.openDayISO)
        assertEquals(end - 1, rolling.cutoffSec)
        assertEquals(2, rolling.measuredDays)
        assertEquals(1, rolling.pairedCount)
        assertEquals(500.0, requireNotNull(rolling.meanKcal), 0.0)
        assertNull(rolling.kcal[5])
        assertEquals(1800.0, requireNotNull(rolling.burnKcal[5]), 0.0)
        assertEquals(400.0, requireNotNull(rolling.meanPairedIntake), 0.0)
        assertEquals(377.2, requireNotNull(rolling.meanPairedBurn), 1e-6)
        assertEquals(22.8, requireNotNull(rolling.meanPairedNet), 1e-6)
        val burns = calls.first { it.first == "energy.burns" }.second
        assertEquals(day.minusDays(6).toString(), burns.getString("from"))
        assertEquals(day.toString(), burns.getString("to"))
        assertEquals(184, burns.getJSONObject("energyProfile").getInt("maxHR"))
        assertEquals("moderate", burns.getString("activity"))
        val calendar = (FoodAdapter.foodWeek(request.copy(calendarWeek = true), profile) as Result.Ok).value
        assertNull(calendar.burnKcal[2])
        assertEquals(day.toString(), calendar.openDayISO)
    }

    @Test fun kcalTicksAndMarksUseTheSameLinearScale() {
        val scale = FoodKcalScale(listOf(null, 1170.0), listOf(979.448))
        assertEquals(listOf(0.0, 600.0, 1200.0), scale.ticks)
        assertEquals(0.5f, scale.fraction(600.0), 0f)
        assertEquals(0.975f, scale.fraction(1170.0), 1e-6f)
        assertTrue(scale.fraction(979.448) < scale.fraction(1170.0))
        assertTrue(FoodKcalScale(listOf(null)).ticks.isEmpty())
    }
}
