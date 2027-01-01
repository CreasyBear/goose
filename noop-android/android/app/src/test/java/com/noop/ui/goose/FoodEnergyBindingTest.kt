package com.noop.ui.goose

import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.presentFoodEnergy
import com.noop.readmodel.FoodEnergyRequest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FoodEnergyBindingTest {
    private val day = "2026-12-22"
    private val start = 1_797_883_200L // 04:00 Perth
    private val request = FoodEnergyRequest(1L, "sample", 1L, start + 17 * 3600, day, "Australia/Perth", "default", null)
    private val profile = FoodAdapter.EnergyProfile(72.0, 175.0, 31, 184, "female", "formula-log", listOf("dismissed"))
    private val calls = mutableMapOf<String, JSONObject>()

    @Before fun setUp() {
        FoodAdapter.resetForTest()
        FoodAdapter.runtimeAvailable = { true }
    }

    @After fun tearDown() = FoodAdapter.resetForTest()

    private fun respond(detail: String, plan: String) {
        FoodAdapter.runtimeCall = { op, args ->
            calls[op] = JSONObject(args)
            when (op) {
                "food.day" -> """{"day":"$day","totals":{"energy_kcal":1170},
                    "meals":[{"entries":[{"id":"one","loggedAt":${start + 5400},"totals":{"energy_kcal":1170}}]}]}"""
                "energy.detail" -> detail
                "energy.plan" -> plan
                "energy.burns" -> """{"burns":[]}"""
                else -> null
            }
        }
    }

    private fun assertProfile(op: String) {
        val args = calls.getValue(op)
        val body = args.getJSONObject("energyProfile")
        assertEquals(72.0, body.getDouble("weightKg"), 0.0)
        assertEquals(175.0, body.getDouble("heightCm"), 0.0)
        assertEquals(31, body.getInt("age"))
        assertEquals(184, body.getInt("maxHR"))
        assertEquals("female", args.getString("sex"))
        assertEquals("formula-log", args.getString("formulaLog"))
        assertEquals("dismissed", args.getJSONArray("dismissedWorkouts").getString(0))
    }

    @Test fun selectedDayUsesTimedEntriesAndElapsedBurnEvenWithAWholeDayForecast() = runBlocking<Unit> {
        respond(
            """{"day":"$day","today":"$day","dayStartTs":$start,
               "selected":{"day":"$day","source":"strap","total":180,"projected":2250},
               "points":[{"start":0,"duration":1800,"kcalPerMinute":2},
                         {"start":3600,"duration":1800,"kcalPerMinute":4}]}""",
            """{"today":"$day","measuredDays":24,"totalDays":30}""",
        )
        val projection = (FoodAdapter.foodEnergy(request, profile) as Result.Ok).value
        assertProfile("energy.detail")
        assertProfile("energy.plan")
        assertEquals(day, calls.getValue("energy.detail").getString("day"))
        assertFalse(calls.getValue("food.day").has("energyProfile"))
        assertEquals(0.8, projection.coverage!!, 1e-6)

        val state = presentFoodEnergy(projection)
        assertEquals(180.0, state.expendedKcal!!, 0.0)
        assertEquals(990.0, state.balanceKcal!!, 0.0)
        assertEquals(2250.0, state.predictedKcal!!, 0.0)
        assertEquals(1.0 / 24.0, state.coverage!!, 1e-6)
        assertEquals(start, state.traceEpochSec.first())
        assertEquals(listOf(0.0, 0.0, 1170.0), state.eatenKcal.take(3))
        assertEquals(listOf(0.0, 60.0, 180.0), state.burnedKcal.take(3))
        assertNull(state.burnedKcal[18])
    }

    @Test fun wrongDayDoesNotSupplyTelemetryOrTurnAPlanIntoMeasuredBurn() = runBlocking<Unit> {
        respond(
            """{"day":"2026-12-21","selected":{"total":1000},"points":[{"start":0,"duration":300,"kcalPerMinute":2}]}""",
            """{"today":"$day","todayProjectedBurnKcal":2290,"measuredDays":30,"totalDays":30}""",
        )
        val state = presentFoodEnergy((FoodAdapter.foodEnergy(request, profile) as Result.Ok).value)
        assertProfile("energy.burns")
        assertEquals(day, calls.getValue("energy.burns").getString("from"))
        assertEquals(day, calls.getValue("energy.burns").getString("to"))
        assertEquals(2290.0, state.predictedKcal!!, 0.0)
        assertNull(state.expendedKcal)
        assertNull(state.balanceKcal)
        assertNull(state.coverage)
        assertNull(state.rate)
        assertTrue(state.burnedKcal.all { it == null })
        assertTrue("no_burn_telemetry" in state.missingReasons)
    }

    @Test fun missingProfileLeavesIntakeVisibleWithoutFabricatingAProfileOrBurn() = runBlocking<Unit> {
        respond("""{"day":"$day","points":[],"summaries":[]}""", """{"available":false}""")
        val state = presentFoodEnergy((FoodAdapter.foodEnergy(request) as Result.Ok).value)
        assertTrue(calls.values.none { it.has("energyProfile") })
        assertEquals(1170.0, state.consumedKcal!!, 0.0)
        assertNull(state.measuredKcal)
        assertNull(state.predictedKcal)
        assertNull(state.balanceKcal)
        assertNull(state.coverage)
    }
}
