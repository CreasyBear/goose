package com.noop.ui.goose

import android.app.Application
import com.noop.core.CoreDietPlan
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.data.JournalStore
import com.noop.food.FoodDataPrefs
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.DietPlanRequest
import com.noop.readmodel.DietQualityRequest
import com.noop.readmodel.PlanChange
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseFoodPlanModelsTest {

    private val zone = ZoneOffset.UTC

    @Before
    fun setUp() {
        FoodAdapter.resetForTest()
        NoopPrefs.of(RuntimeEnvironment.getApplication()).edit().clear().commit()
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
        NoopPrefs.of(RuntimeEnvironment.getApplication()).edit().clear().commit()
    }

    @Test
    fun foodDataPrefsDefaultsStrictlyToOfflineNoneAndEnforcesMax4PinnedCap() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = FoodDataPrefs(context)
        assertEquals(FoodDataPrefs.NONE, prefs.mode)
        assertFalse(prefs.consent)
        assertFalse(prefs.unknownBarcodesOnline)
        assertFalse(prefs.estimateMissing)
        assertEquals(listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"), FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS)
        assertEquals(listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"), prefs.pinnedNutrients)

        // Adding a 5th nutrient drops the oldest pinned entry to keep size == 4
        val afterAdd = prefs.togglePinnedNutrient("iron_mg")
        assertEquals(4, afterAdd.size)
        assertEquals(listOf("epa_g", "sat_fat_g", "salt_g", "iron_mg"), afterAdd)

        // Toggling an already-pinned nutrient unpins it
        val afterUnpin = prefs.togglePinnedNutrient("sat_fat_g")
        assertEquals(listOf("epa_g", "salt_g", "iron_mg"), afterUnpin)

        // Adding back brings it to 4 without exceeding cap and persists durably
        val afterReAdd = prefs.togglePinnedNutrient("vitamin_d_ug")
        assertEquals(listOf("epa_g", "salt_g", "iron_mg", "vitamin_d_ug"), afterReAdd)
        assertEquals(afterReAdd, FoodDataPrefs(context).pinnedNutrients)
    }

    @Test
    fun dietQualityUsesTheSelectedEndAndThePerthRolloverForBothSpans() = runBlocking<Unit> {
        val perth = ZoneId.of("Australia/Perth")
        val tuesday = LocalDate.of(2026, 12, 22)
        val rollover = tuesday.atTime(4, 0).atZone(perth).toEpochSecond()
        val calls = mutableListOf<JSONObject>()
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            if (op != "food.week") null else {
                val args = JSONObject(raw)
                calls += args
                val day = args.getString("day")
                val count = if (day == tuesday.toString()) 1 else 0
                """{"loggedDays":$count,"nutrients":{"to":"$day","loggedDays":$count,
                    "rows":[{"nutrient":"protein_g","today":10,"average":10}]}}"""
            }
        }
        suspend fun read(date: LocalDate, now: Long, days: Int = 7) = (FoodAdapter.dietQuality(
            DietQualityRequest(1, "sample", 1, now, date.toString(), perth.id, null, "ahei2010", days),
        ) as Result.Ok).value
        for (day in listOf(19, 21, 22)) {
            val date = tuesday.withDayOfMonth(day)
            val quality = read(date, rollover)
            assertEquals(date.toString(), quality.dayISO)
            assertEquals(if (day == 22) 1 else 0, quality.daysMeasured)
            assertNull(quality.ahei)
            assertNull(quality.averages.single())
            assertEquals("week", calls.last().getString("qualitySpan"))
            assertTrue(calls.last().getBoolean("score"))
        }
        val before = read(tuesday.plusDays(1), rollover - 1, 1)
        assertEquals("2026-12-21", before.dayISO)
        assertNull(before.averages.single())
        assertEquals(rollover - 1, calls.last().getLong("cutoffSec"))
        val at = read(tuesday.plusDays(1), rollover, 1)
        assertEquals("2026-12-22", at.dayISO)
        assertEquals(10.0, requireNotNull(at.averages.single()), 0.0)
        assertEquals("day", calls.last().getString("qualitySpan"))
        assertEquals(rollover, calls.last().getLong("cutoffSec"))
        assertEquals(5, calls.size)
    }

    @Test
    fun dietQualityProjectionEnforcesMinimumFiveDaysForAheiAndWeekAverages() = runBlocking {
        val dayIso = "2026-12-03"
        val nowSec = LocalDate.parse(dayIso).atTime(18, 0).toEpochSecond(zone)
        var loggedDays = 6

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.week" -> JSONObject()
                    .put("loggedDays", loggedDays)
                    .put(
                        "score",
                        JSONObject()
                            .put("score", 76.4)
                            .put("loggedDays", loggedDays)
                            .put("processedShare", 0.184)
                            .put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("component", "vegetables").put("points", 8.5))
                                    .put(JSONObject().put("component", "fruit").put("points", 6.0))
                                    .put(JSONObject().put("component", "wholeGrains").put("points", 9.0))
                                    .put(JSONObject().put("component", "nutsLegumes").put("points", 10.0))
                                    .put(JSONObject().put("component", "fishOmega3").put("points", 7.0))
                                    .put(JSONObject().put("component", "polyFats").put("points", 5.5))
                                    .put(JSONObject().put("component", "sugaryDrinks").put("points", 10.0))
                                    .put(JSONObject().put("component", "redMeat").put("points", 7.5))
                                    .put(JSONObject().put("component", "sodium").put("points", 4.0))
                                    .put(JSONObject().put("component", "alcohol").put("points", 8.0)),
                            ),
                    )
                    .put("nutrients", JSONObject()
                        .put("loggedDays", loggedDays)
                        .put(
                            "rows",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("nutrient", "fiber_g")
                                        .put("average", 32.0)
                                        .put("today", 34.0)
                                        .put("reference", JSONObject().put("amount", 30.0)),
                                )
                                .put(
                                    JSONObject()
                                        .put("nutrient", "epa_g")
                                        .put("average", 0.25)
                                        .put("today", 0.30)
                                        .put("reference", JSONObject().put("amount", 0.25)),
                                ),
                        )
                    )
                    .toString()
                else -> null
            }
        }

        // 1. 6 logged days (>= 5 minimum): AHEI, processed share, 10 components, and week averages are populated
        val covered = (FoodAdapter.dietQuality(
            DietQualityRequest(1L, "live", 1L, nowSec, dayIso, "UTC", "male", "ahei", nutrientDays = 7),
        ) as Result.Ok).value
        assertEquals(6, covered.daysMeasured)
        assertEquals(76.4, covered.ahei!!, 1e-6)
        assertEquals(0.184, covered.processedShare!!, 1e-6)
        assertEquals(10, covered.components.size)
        assertEquals(listOf("fiber_g", "epa_g"), covered.nutrientIds)
        assertEquals(listOf(32.0, 0.25), covered.averages)
        assertEquals(listOf(30.0, 0.25), covered.references)
        assertTrue(covered.missingReasons.isEmpty())

        // 2. 3 logged days (< 5 minimum): AHEI and weekly averages are withheld (never fabricated!)
        loggedDays = 3
        val underCovered = (FoodAdapter.dietQuality(
            DietQualityRequest(1L, "live", 2L, nowSec, dayIso, "UTC", "male", "ahei", nutrientDays = 7),
        ) as Result.Ok).value
        assertEquals(3, underCovered.daysMeasured)
        assertNull(underCovered.ahei)
        assertNull(underCovered.processedShare)
        assertTrue(underCovered.components.isEmpty())
        assertEquals(listOf(null, null), underCovered.averages)
        assertTrue("too_few_days:3/5" in underCovered.missingReasons)

        // Single-day nutrient span (nutrientDays = 1) still reports today's measured intake
        val singleDay = (FoodAdapter.dietQuality(
            DietQualityRequest(1L, "live", 3L, nowSec, dayIso, "UTC", "male", "ahei", nutrientDays = 1),
        ) as Result.Ok).value
        assertEquals(listOf(34.0, 0.30), singleDay.averages)
    }

    @Test
    fun activePlanTargetsPreferPlanDayFallBackToResolvedAndOmitFiguresWhenNumbersHidden() = runBlocking {
        val dayIso = "2026-12-03"
        val nowSec = LocalDate.parse(dayIso).atTime(18, 0).toEpochSecond(zone)
        var currentPlanJson = """{"goal":"lose","mode":"simple","steering":"coached","startDay":"2026-11-01","startWeightKg":80.0,"hideNumbers":false}"""
        var returnPlanDay = true

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostPlanReader = { currentPlanJson }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "energy.plan" -> """{"measuredMeanKcal":2500.0,"observedKcalPerKg":7700.0}"""
                "food.planDay" -> if (returnPlanDay) {
                    """{"dayKcal":2310.0,"dayMacros":{"proteinG":172.0,"carbsG":248.0,"fatG":68.0},"trendKgPerWeek":-0.35}"""
                } else {
                    null
                }
                "food.planResolve" -> """{"dayKcal":2000.0,"result":{"averageKcal":2000.0,"proteinG":160.0,"carbsG":200.0,"fatG":60.0,"paceKgPerWeek":-0.40}}"""
                "body.snapshot" -> """{"weighIns":[{"day":"2026-12-03","value":78.5}]}"""
                else -> null
            }
        }

        // planDay wins over planResolve when present
        val fromPlanDay = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 1L, nowSec, dayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(2310.0, fromPlanDay.targetKcal!!, 1e-6)
        assertEquals(listOf(2310.0, 172.0, 248.0, 68.0), fromPlanDay.trainingGoals)
        assertEquals(-0.35, fromPlanDay.weeklyChangeKg!!, 1e-6)

        // Falls back cleanly to planResolve when planDay is absent
        returnPlanDay = false
        val fromResolved = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 2L, nowSec, dayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(2000.0, fromResolved.targetKcal!!, 1e-6)
        assertEquals(listOf(2000.0, 160.0, 200.0, 60.0), fromResolved.trainingGoals)

        // hideNumbers = true omits all calorie/macro/weigh-in figures
        currentPlanJson = """{"goal":"lose","mode":"simple","steering":"coached","startDay":"2026-11-01","startWeightKg":80.0,"hideNumbers":true}"""
        val hidden = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 3L, nowSec, dayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertTrue("numbers_hidden" in hidden.missingReasons)
        assertNull(hidden.targetKcal)
        assertTrue(hidden.trainingGoals.isEmpty())
        assertTrue(hidden.weighInsKg.isEmpty())
        assertNull(hidden.weeklyChangeKg)
    }

    /**
     * DC-P3FBW-543: Use a synthetic active plan with a pending weekly adjustment.
     * Force persistence failure. Assert original targets and no acknowledgement until durable success.
     */
    @Test
    fun pendingWeeklyAdjustmentForcedPersistenceFailureKeepsOriginalTargetsAndNoAckUntilDurableSuccess() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val todayIso = "2026-12-03"
        val priorAdjustedIso = "2026-11-26"
        val nowSec = LocalDate.parse(todayIso).atTime(18, 0).toEpochSecond(zone)

        var durablePlanJson = JSONObject()
            .put("goal", "lose")
            .put("mode", "simple")
            .put("steering", "coached")
            .put("startDay", "2026-11-01")
            .put("startWeightKg", 80.0)
            .put("adjustmentKcal", 0.0)
            .put("lastAdjustedDay", priorAdjustedIso)
            .toString()
        var allowPersistence = false

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostPlanReader = { durablePlanJson }
        FoodAdapter.hostPlanWriter = { _, nextJson ->
            if (!allowPersistence) {
                false
            } else {
                durablePlanJson = requireNotNull(nextJson)
                true
            }
        }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "energy.plan" -> """{"measuredMeanKcal":2550.0,"observedKcalPerKg":7700.0}"""
                "food.planWeekly" -> """{"changeKcal":-75.0,"trendKgPerWeek":-0.22,"plannedKgPerWeek":-0.40}"""
                "food.planDay" -> {
                    val planArg = JSONObject(JSONObject(argsRaw).getString("plan"))
                    val adj = planArg.optDouble("adjustmentKcal", 0.0)
                    val target = 2050.0 + adj
                    JSONObject()
                        .put("dayKcal", target)
                        .put("dayMacros", JSONObject().put("proteinG", 165.0).put("carbsG", 210.0).put("fatG", 60.0))
                        .put("trendKgPerWeek", -0.22)
                        .toString()
                }
                else -> null
            }
        }

        // 1. Render-time read surfaces changePending = true while keeping original 2,050 kcal target unmutated
        val beforeSave = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 1L, nowSec, todayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(2050.0, beforeSave.targetKcal!!, 1e-6)
        assertTrue("Pending weekly adjustment must be flagged without auto-applying on read", beforeSave.changePending)
        assertEquals(priorAdjustedIso, JSONObject(durablePlanJson).optString("lastAdjustedDay"))

        // 2. Force persistence failure during weekly adjustment save
        val candidatePlanJson = JSONObject(durablePlanJson)
            .put("adjustmentKcal", -75.0)
            .put("lastAdjustedDay", todayIso)
            .toString()
        FoodAdapter.stagePlanDraft("weekly_draft_1", candidatePlanJson)
        val failedSave = FoodAdapter.saveDietPlan(
            PlanChange(
                sessionId = "live",
                generation = 1L,
                dayISO = todayIso,
                zoneID = "UTC",
                operationId = "op_weekly_fail",
                expectedRevision = beforeSave.sourceRevision,
                draftId = "weekly_draft_1",
                burnRevision = 1L,
            ),
        )
        assertEquals(Result.Err(CoreStoreError.Storage), failedSave)

        // Original targets and unacknowledged pending status must remain intact after failed save!
        val afterFailedSave = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 2L, nowSec, todayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals("Original 2,050 kcal target must survive failed persistence", 2050.0, afterFailedSave.targetKcal!!, 1e-6)
        assertTrue("Weekly adjustment must stay unacknowledged (changePending = true) after failed persistence", afterFailedSave.changePending)
        assertEquals(priorAdjustedIso, JSONObject(durablePlanJson).optString("lastAdjustedDay"))

        // Also verify JournalStore.applyWeeklyDietPlanAdjustment fails closed under forced persistence failure
        val initialHostPlan = CoreDietPlan.Plan(
            goal = "lose",
            mode = "simple",
            steering = "coached",
            startDay = "2026-11-01",
            startWeightKg = 80.0,
            adjustmentKcal = 0.0,
            lastAdjustedDay = priorAdjustedIso,
        )
        assertTrue(JournalStore.saveDietPlan(context, initialHostPlan))
        val outcome = CoreDietPlan.Outcome(changeKcal = -75.0, hold = null, trendKgPerWeek = -0.22, plannedKgPerWeek = -0.40)

        val failedHostApply = JournalStore.applyWeeklyDietPlanAdjustment(
            context = context,
            todayKey = todayIso,
            expectedLastAdjustedDay = priorAdjustedIso,
            outcome = outcome,
            persistOverride = { false },
        )
        assertNull("Forced persistence failure in JournalStore must return null without acknowledging", failedHostApply)
        val reloadedAfterHostFail = CoreDietPlan.load(context)!!
        assertEquals(0.0, reloadedAfterHostFail.adjustmentKcal, 1e-6)
        assertEquals(priorAdjustedIso, reloadedAfterHostFail.lastAdjustedDay)

        // 3. Allow durable persistence to succeed -> targets update to 1,975 kcal and acknowledgement records todayIso
        allowPersistence = true
        val succeededSave = FoodAdapter.saveDietPlan(
            PlanChange(
                sessionId = "live",
                generation = 1L,
                dayISO = todayIso,
                zoneID = "UTC",
                operationId = "op_weekly_ok",
                expectedRevision = afterFailedSave.sourceRevision,
                draftId = "weekly_draft_1",
                burnRevision = 1L,
            ),
        )
        assertTrue(succeededSave is Result.Ok)

        val afterDurableSuccess = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 3L, nowSec, todayIso, "UTC", "wearer", 2L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(1975.0, afterDurableSuccess.targetKcal!!, 1e-6)
        assertFalse("Weekly adjustment is acknowledged once durable save succeeds", afterDurableSuccess.changePending)
        assertEquals(todayIso, JSONObject(durablePlanJson).optString("lastAdjustedDay"))

        val succeededHostApply = JournalStore.applyWeeklyDietPlanAdjustment(
            context = context,
            todayKey = todayIso,
            expectedLastAdjustedDay = priorAdjustedIso,
            outcome = outcome,
        )
        assertNotNull(succeededHostApply)
        assertEquals(-75.0, CoreDietPlan.load(context)!!.adjustmentKcal, 1e-6)
        assertEquals(todayIso, CoreDietPlan.load(context)!!.lastAdjustedDay)
    }

    @Test
    fun saveDietPlanRoutesWeighInSeparatelyFailsClosedWithoutWritersAndSeparatesGenerationFromRevision() = runBlocking {
        val dayIso = "2026-12-03"
        val nowSec = LocalDate.parse(dayIso).atTime(18, 0).toEpochSecond(zone)
        var persistedPlan: String? = """{"goal":"lose","mode":"simple","steering":"coached","startDay":"2026-11-01","startWeightKg":80.0}"""
        val recordedWeights = mutableListOf<Triple<String, String, Double>>()

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { _, _ -> null }
        FoodAdapter.hostPlanReader = { persistedPlan }

        // 1. Fail closed when hostWeightWriter / hostPlanWriter are unbound (no volatile memory-only success!)
        assertEquals(
            Result.Err(CoreStoreError.Unavailable),
            FoodAdapter.saveDietPlan(PlanChange("live", 7L, dayIso, "UTC", "op_w_unbound", FoodAdapter.currentRevision(), "weightKg=78.4", 1L)),
        )
        assertEquals(
            Result.Err(CoreStoreError.Unavailable),
            FoodAdapter.saveDietPlan(PlanChange("live", 7L, dayIso, "UTC", "op_p_unbound", FoodAdapter.currentRevision(), "__END_PLAN__", 1L)),
        )

        // 2. Bind live admission generation (7L) separately from data revision counter
        var activeGeneration = 7L
        FoodAdapter.hostGenerationProvider = { activeGeneration }
        FoodAdapter.hostPlanWriter = { _, next ->
            persistedPlan = next
            true
        }
        FoodAdapter.hostWeightWriter = { session, day, kg ->
            recordedWeights += Triple(session, day, kg)
            true
        }

        // Read passes generation = 7L and arbitrary caller sourceRevision = 99L:
        // FoodAdapter returns its own authoritative data revision (`1L`), NOT max(99L, 1L)!
        val readProj = (FoodAdapter.dietPlan(
            DietPlanRequest(7L, "live", 99L, nowSec, dayIso, "UTC", "wearer", 99L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(FoodAdapter.currentRevision(), readProj.sourceRevision)

        // Stale admission generation (6L != 7L) is rejected with Stale
        assertEquals(
            Result.Err(CoreStoreError.Stale),
            FoodAdapter.saveDietPlan(PlanChange("live", 6L, dayIso, "UTC", "op_stale_gen", readProj.sourceRevision, "weightKg=78.4", 1L)),
        )
        // Live generation (7L) with mismatched expectedRevision (99L != readProj.sourceRevision) is rejected with Stale
        assertEquals(
            Result.Err(CoreStoreError.Stale),
            FoodAdapter.saveDietPlan(PlanChange("live", 7L, dayIso, "UTC", "op_stale_rev", 99L, "weightKg=78.4", 1L)),
        )

        // 3. Weigh-in draft ("weightKg=78.4") with live generation + matching readProj.sourceRevision routes ONLY to hostWeightWriter
        val weighRes = FoodAdapter.saveDietPlan(
            PlanChange("live", 7L, dayIso, "UTC", "op_weigh_ok", readProj.sourceRevision, "weightKg=78.4", 1L),
        )
        assertTrue(weighRes is Result.Ok)
        assertEquals(listOf(Triple("live", dayIso, 78.4)), recordedWeights)
        assertNotNull("Weigh-in save must never overwrite or clear persisted plan JSON", persistedPlan)
    }
}
