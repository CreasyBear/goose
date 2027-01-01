package com.noop.ui.goose

import com.noop.biohack.MealTimingClass
import com.noop.biohack.Pharmacokinetics
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.CoreFoodItemView
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodWeekRequest
import com.noop.readmodel.MealEditRequest
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GooseFoodEnergyModelsTest {

    private val zone = ZoneOffset.UTC

    @Before
    fun setUp() {
        FoodAdapter.resetForTest()
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

    @Test
    fun foodDayProjectionHandlesLoggedEmptyAndNonFiniteTotalsCleanly() = runBlocking {
        val dayIso = "2026-11-20"
        val day = LocalDate.parse(dayIso)
        val fromSec = day.atTime(4, 0).toEpochSecond(zone)
        val throughSec = day.plusDays(1).atTime(4, 0).toEpochSecond(zone)
        val nowSec = day.atTime(20, 0).toEpochSecond(zone)

        FoodAdapter.hostFixedGoalReader = { 2420.0 }
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> JSONObject()
                    .put("day", dayIso)
                    .put("totals", JSONObject().put("energy_kcal", 1840.0).put("protein_g", 142.0))
                    .put(
                        "meals",
                        JSONArray().put(
                            JSONObject()
                                .put("kind", "dinner")
                                .put("start", day.atTime(19, 10).toEpochSecond(zone))
                                .put("totals", JSONObject().put("energy_kcal", 1840.0).put("protein_g", 142.0))
                                .put(
                                    "entries",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "e1")
                                            .put("loggedAt", day.atTime(19, 10).toEpochSecond(zone))
                                            .put("day", dayIso)
                                            .put("meal", "dinner")
                                            .put("name", "Salmon")
                                            .put("totals", JSONObject().put("energy_kcal", 1840.0).put("protein_g", 142.0)),
                                    ),
                                ),
                        ),
                    )
                    .put("otherKcal", 2180.0)
                    .toString()
                "food.goals" -> """{"calories":{"basis":"fixed","kcal":2420.0}}"""
                else -> null
            }
        }

        val logged = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, nowSec, dayIso, "UTC", fromSec, throughSec),
        ) as Result.Ok).value
        assertEquals(1840.0, logged.energyKcal!!, 1e-6)
        assertEquals(142.0, logged.proteinG!!, 1e-6)
        assertEquals(2420.0, logged.goalKcal!!, 1e-6)
        assertTrue("no_meals" !in logged.missingReasons)

        // Negative or zero target in food.goals is sanitized to null (no_target)
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """{"day":"$dayIso","meals":[],"totals":{}}"""
                "food.goals" -> """{"calories":{"basis":"fixed","kcal":-200.0}}"""
                else -> null
            }
        }
        val emptyNegTarget = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 2L, nowSec, dayIso, "UTC", fromSec, throughSec),
        ) as Result.Ok).value
        assertNull(emptyNegTarget.energyKcal)
        assertNull(emptyNegTarget.goalKcal)
        assertTrue("no_meals" in emptyNegTarget.missingReasons)
        assertTrue("no_target" in emptyNegTarget.missingReasons)
    }

    @Test
    fun foodWeekProjectionPreservesSixLoggedDaysAndKeepsUnloggedFridayNull() = runBlocking {
        val entriesByDay = mapOf(
            "2026-11-16" to 2_000.0,
            "2026-11-17" to 2_200.0,
            "2026-11-18" to 2_220.0,
            "2026-11-19" to 1_000.0,
            // 2026-11-20 Friday intentionally unlogged
            "2026-11-21" to 2_600.0,
            "2026-11-22" to 1_800.0,
        )
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostFixedGoalReader = { 2000.0 }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> {
                    val d = JSONObject(argsRaw).optString("day")
                    val kcal = entriesByDay[d]
                    if (kcal == null) {
                        """{"day":"$d","meals":[],"totals":{}}"""
                    } else {
                        """{"day":"$d","meals":[{"kind":"lunch","start":100,"entries":[],"totals":{"energy_kcal":$kcal}}],"totals":{"energy_kcal":$kcal}}"""
                    }
                }
                "food.goals" -> """{"calories":{"basis":"fixed","kcal":2000.0}}"""
                else -> null
            }
        }

        val sundayEnd = LocalDate.parse("2026-11-22").atTime(21, 0).toEpochSecond(zone)
        val week = (FoodAdapter.foodWeek(
            FoodWeekRequest(1L, "live", 1L, sundayEnd, "2026-11-18", "UTC", calendarWeek = true),
        ) as Result.Ok).value

        assertEquals(7, week.days.size)
        assertEquals(6, week.measuredDays)
        assertNull("Unlogged Friday must remain null rather than 0.0", week.kcal[4])
        assertEquals((2_000.0 + 2_200.0 + 2_220.0 + 1_000.0 + 2_600.0 + 1_800.0) / 6.0, week.meanKcal!!, 1e-6)
        assertEquals(List(7) { 2_000.0 }, week.targetsKcal)
    }

    @Test
    fun mealTimingClassificationCoversOptimalFastedAndLatePreBedMeals() {
        val day = LocalDate.of(2026, 11, 20)
        val bedtime = day.atTime(23, 0).toEpochSecond(zone)
        val earlyDinner = day.atTime(19, 10).toEpochSecond(zone)
        val lateDinner = day.atTime(21, 45).toEpochSecond(zone)

        val optimal = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = earlyDinner,
            manualOverrideEpochSec = null,
            bedtimeEpochSec = bedtime,
        )!!
        assertEquals(MealTimingClass.OPTIMAL_FASTED, optimal.assessment.classification)
        assertEquals(230.0 / 60.0, optimal.assessment.lastMealToBedtimeHours, 0.01)

        val late = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = lateDinner,
            manualOverrideEpochSec = null,
            bedtimeEpochSec = bedtime,
        )!!
        assertEquals(MealTimingClass.LATE_MEAL, late.assessment.classification)
        assertEquals(1.25, late.assessment.lastMealToBedtimeHours, 0.01)
    }

    @Test
    fun foodEnergyProjectionComputesCoverageAssumptionsSessionBandsAndGuardsZeroBurn() = runBlocking {
        val dayIso = "2026-11-20"
        val nowSec = LocalDate.parse(dayIso).atTime(21, 0).toEpochSecond(zone)
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """{"day":"$dayIso","meals":[{"kind":"dinner","start":100,"entries":[],"totals":{"energy_kcal":1840.0}}],"totals":{"energy_kcal":1840.0}}"""
                "energy.detail" -> JSONObject()
                    .put("today", "2026-11-21")
                    .put("day", dayIso)
                    .put("dayStartTs", 1_000.0)
                    .put("selected", JSONObject().put("day", dayIso).put("total", 2380.0).put("source", "estimate"))
                    .put(
                        "points",
                        JSONArray()
                            .put(JSONObject().put("start", 0.0).put("duration", 3600.0).put("kcalPerMinute", 1.5))
                            .put(JSONObject().put("start", 3600.0).put("duration", 3600.0).put("kcalPerMinute", 2.5)),
                    )
                    .put("bands", JSONArray().put(JSONObject().put("start", 600.0).put("end", 2400.0).put("sport", "Running")))
                    .toString()
                "energy.plan" -> JSONObject()
                    .put("measuredDays", 24)
                    .put("totalDays", 30)
                    .put("currentFormula", "mifflinStJeor")
                    .toString()
                else -> null
            }
        }

        val energy = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, nowSec, dayIso, "UTC", "default", null),
        ) as Result.Ok).value
        assertEquals(1840.0, energy.consumedKcal!!, 1e-6)
        assertEquals(2380.0, energy.measuredKcal!!, 1e-6)
        assertEquals(-540.0, energy.balanceKcal!!, 1e-6)
        assertEquals(2.0, energy.rate!!, 1e-6)
        assertEquals(0.8, energy.coverage!!, 1e-6)
        assertTrue("burn_source:estimate" in energy.assumptions)
        assertTrue("bmr_formula:mifflinStJeor" in energy.assumptions)
        assertEquals(listOf("Running:1600..3400"), energy.bands)

        // Zero burn on a closed past day must never report 0.0 expended or divide by zero
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """{"day":"$dayIso","meals":[],"totals":{}}"""
                "energy.detail" -> """{"today":"2026-11-21","day":"$dayIso","selected":{"day":"$dayIso","total":0.0}}"""
                "energy.plan" -> """{"burnedByDay":{"$dayIso":0.0}}"""
                else -> null
            }
        }
        val zeroBurn = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 2L, nowSec, dayIso, "UTC", "default", null),
        ) as Result.Ok).value
        assertNull(zeroBurn.measuredKcal)
        assertNull(zeroBurn.expendedKcal)
        assertNull(zeroBurn.balanceKcal)
        assertTrue("no_burn_telemetry" in zeroBurn.missingReasons)
    }

    @Test
    fun mealEditProjectionScalesPortionGramsAndFlagsInvalidAmounts() = runBlocking {
        val dayIso = "2026-11-20"
        val oatsView = CoreFoodItemView(
            id = "f1",
            source = "search",
            name = "Oats",
            brand = null,
            servingG = 100.0,
            servingLabel = null,
            per100g = mapOf("energy_kcal" to 380.0, "protein_g" to 14.0),
            barcode = null,
        )
        val scaledMap = oatsView.scaled(50.0)
        assertEquals(190.0, scaledMap["energy_kcal"]!!, 1e-6)
        assertEquals(7.0, scaledMap["protein_g"]!!, 1e-6)
        assertEquals(0.0, oatsView.scaled(Double.NaN)["energy_kcal"]!!, 1e-6)

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            if (op == "food.day") {
                JSONObject()
                    .put("day", dayIso)
                    .put(
                        "meals",
                        JSONArray().put(
                            JSONObject()
                                .put("kind", "breakfast")
                                .put("start", 1_763_625_600L)
                                .put(
                                    "entries",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "e1")
                                            .put("loggedAt", 1_763_625_600L)
                                            .put("day", dayIso)
                                            .put("meal", "breakfast")
                                            .put("foodId", "f1")
                                            .put("name", "Oats")
                                            .put("grams", 100.0)
                                            .put("totals", JSONObject().put("energy_kcal", 380.0).put("protein_g", 14.0))
                                            .put("per100g", JSONObject().put("energy_kcal", 380.0).put("protein_g", 14.0)),
                                    ),
                                ),
                        ),
                    )
                    .toString()
            } else {
                null
            }
        }

        val preview50g = (FoodAdapter.mealEdit(
            MealEditRequest(1L, "live", 1L, 1_763_630_000L, dayIso, "UTC", "e1", 0L, grams = 50.0, kcal = null, proteinG = null, fatG = null, carbsG = null, instantSec = null, slotId = null),
        ) as Result.Ok).value
        assertEquals("Oats", preview50g.title)
        assertEquals(190.0, preview50g.kcal!!, 1e-6)
        assertTrue(preview50g.fieldErrors.isEmpty())

        val invalidGrams = (FoodAdapter.mealEdit(
            MealEditRequest(1L, "live", 1L, 1_763_630_000L, dayIso, "UTC", "e1", 0L, grams = -25.0, kcal = null, proteinG = null, fatG = null, carbsG = null, instantSec = null, slotId = null),
        ) as Result.Ok).value
        assertTrue("invalid_grams" in invalidGrams.fieldErrors)
    }

    @Test
    fun foodDayTraceStepsFromMealsAndAccumulatesMonotonicBurn() = runBlocking {
        val dayKey = "2026-12-07"
        val day = LocalDate.parse(dayKey)
        val startSec = day.atStartOfDay().toEpochSecond(zone)
        val endSec = day.atTime(23, 0).toEpochSecond(zone)
        val bTs = day.atTime(8, 30).toEpochSecond(zone)
        val lTs = day.atTime(13, 0).toEpochSecond(zone)

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> JSONObject()
                    .put("day", dayKey)
                    .put("totals", JSONObject().put("energy_kcal", 1250.0))
                    .put(
                        "meals",
                        JSONArray()
                            .put(
                                JSONObject().put("kind", "breakfast").put("start", bTs)
                                    .put("totals", JSONObject().put("energy_kcal", 500.0))
                                    .put("entries", JSONArray().put(JSONObject().put("id", "b").put("loggedAt", bTs).put("day", dayKey).put("name", "b").put("totals", JSONObject().put("energy_kcal", 500.0)))),
                            )
                            .put(
                                JSONObject().put("kind", "lunch").put("start", lTs)
                                    .put("totals", JSONObject().put("energy_kcal", 750.0))
                                    .put("entries", JSONArray().put(JSONObject().put("id", "l").put("loggedAt", lTs).put("day", dayKey).put("name", "l").put("totals", JSONObject().put("energy_kcal", 750.0)))),
                            ),
                    )
                    .toString()
                "energy.detail" -> JSONObject()
                    .put("dayStartTs", startSec.toDouble())
                    .put(
                        "points",
                        JSONArray()
                            .put(JSONObject().put("start", 0.0).put("duration", 6.0 * 3600.0).put("kcalPerMinute", 1.0))
                            .put(JSONObject().put("start", 6.0 * 3600.0).put("duration", 6.0 * 3600.0).put("kcalPerMinute", 1.5))
                            .put(JSONObject().put("start", 12.0 * 3600.0).put("duration", 11.0 * 3600.0).put("kcalPerMinute", 2.0)),
                    )
                    .toString()
                else -> null
            }
        }

        val proj = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, endSec, dayKey, "UTC", startSec, endSec),
        ) as Result.Ok).value

        val eaten = proj.eatenKcal.filterNotNull()
        val burned = proj.burnedKcal.filterNotNull()
        assertEquals(0.0, eaten.first(), 1e-4)
        assertEquals(1250.0, eaten.last(), 1e-4)
        assertTrue(eaten.zipWithNext().all { (a, b) -> a <= b })

        assertEquals(0.0, burned.first(), 1e-4)
        assertEquals(2220.0, burned.last(), 1.0)
        assertTrue(burned.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun otherKcalIsIntakeNeverBurnAndGooseFoodDayReceivesEntryNamesZoneOffsetAndFloat32Channels() = runBlocking {
        val dayKey = "2026-12-08"
        val day = LocalDate.parse(dayKey)
        val startSec = day.atStartOfDay().toEpochSecond(zone)
        val endSec = day.atTime(22, 0).toEpochSecond(zone)

        // 1. Day with only otherKcal = 540.0 (e.g. Health Connect imported intake) and zero burn telemetry:
        //    otherKcal must count as intake across foodDay, foodWeek, and foodEnergy — NEVER as burned energy.
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> JSONObject()
                    .put("day", dayKey)
                    .put("meals", JSONArray())
                    .put("totals", JSONObject())
                    .put("otherKcal", 540.0)
                    .toString()
                else -> null
            }
        }

        val otherOnlyDay = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, endSec, dayKey, "UTC", startSec, endSec),
        ) as Result.Ok).value
        assertEquals(540.0, requireNotNull(otherOnlyDay.energyKcal), 1e-6)
        assertTrue("otherKcal must never populate burnedKcal", otherOnlyDay.burnedKcal.all { it == null })
        assertTrue("no_burn" in otherOnlyDay.missingReasons)

        val otherOnlyWeek = (FoodAdapter.foodWeek(
            FoodWeekRequest(1L, "live", 1L, endSec, dayKey, "UTC", calendarWeek = false),
        ) as Result.Ok).value
        assertEquals(540.0, requireNotNull(otherOnlyWeek.kcal.last()), 1e-6)
        assertTrue("otherKcal must never populate week burnKcal", otherOnlyWeek.burnKcal.all { it == null })

        val otherOnlyEnergy = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, endSec, dayKey, "UTC", "default", null),
        ) as Result.Ok).value
        assertEquals(540.0, requireNotNull(otherOnlyEnergy.consumedKcal), 1e-6)
        assertNull("otherKcal must never populate measuredKcal", otherOnlyEnergy.measuredKcal)
        assertNull("otherKcal must never populate expendedKcal", otherOnlyEnergy.expendedKcal)

        // 2. Logged meal + goose.foodDay Float32Base64 snapshot channels:
        //    Verify required entry `name` and `zone.offsetSec` are sent, and `intakeKcalPerHour` is decoded.
        val sampleCount = 512
        val intakeBuf = java.nio.ByteBuffer.allocate(sampleCount * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val burnBuf = java.nio.ByteBuffer.allocate(sampleCount * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) {
            intakeBuf.putFloat(200.0f) // Native intake flux, kcal/hour
            burnBuf.putFloat(100.0f)
        }
        val intakeB64 = java.util.Base64.getEncoder().encodeToString(intakeBuf.array())
        val burnB64 = java.util.Base64.getEncoder().encodeToString(burnBuf.array())
        var capturedGooseFoodDayArgs: JSONObject? = null

        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> JSONObject()
                    .put("day", dayKey)
                    .put("totals", JSONObject().put("energy_kcal", 640.0).put("protein_g", 48.0))
                    .put(
                        "meals",
                        JSONArray().put(
                            JSONObject()
                                .put("kind", "dinner")
                                .put("start", day.atTime(18, 30).toEpochSecond(zone))
                                .put("totals", JSONObject().put("energy_kcal", 640.0).put("protein_g", 48.0))
                                .put(
                                    "entries",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "e-salmon")
                                            .put("loggedAt", day.atTime(18, 30).toEpochSecond(zone))
                                            .put("day", dayKey)
                                            .put("meal", "dinner")
                                            .put("name", "Wild Salmon")
                                            .put("totals", JSONObject().put("energy_kcal", 640.0).put("protein_g", 48.0)),
                                    ),
                                ),
                        ),
                    )
                    .toString()
                "energy.detail" -> JSONObject()
                    .put("day", dayKey)
                    .put("dayStartTs", startSec.toDouble())
                    .put("selected", JSONObject().put("day", dayKey).put("total", 2400.0).put("basal", 1800.0).put("source", "strap"))
                    .toString()
                "goose.foodDay" -> {
                    capturedGooseFoodDayArgs = JSONObject(argsRaw)
                    JSONObject()
                        .put("dayIso", dayKey)
                        .put("dayStartEpochSec", startSec)
                        .put("intakeKcalPerHour", intakeB64)
                        .put("burnKcalPerHour", burnB64)
                        .toString()
                }
                else -> null
            }
        }

        val withSnapshot = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, endSec, dayKey, "Australia/Perth", startSec, endSec),
        ) as Result.Ok).value
        val sentArgs = requireNotNull(capturedGooseFoodDayArgs)
        assertEquals("Wild Salmon", sentArgs.getJSONArray("entries").getJSONObject(0).getString("name"))
        assertEquals(8 * 3_600, sentArgs.getJSONObject("zone").getInt("offsetSec"))
        assertEquals(200.0, requireNotNull(withSnapshot.fedState.first()), 1e-4)
        assertEquals(0.0, requireNotNull(withSnapshot.burnedKcal.first()), 1e-4)
        assertEquals(2200.0, requireNotNull(withSnapshot.burnedKcal.last()), 1e-4)
    }
}
