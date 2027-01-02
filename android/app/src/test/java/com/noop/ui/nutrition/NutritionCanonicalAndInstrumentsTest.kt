package com.noop.ui.nutrition

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.DietComponent
import com.noop.readmodel.DietNutrient
import com.noop.readmodel.DietQualityState
import com.noop.readmodel.DietScorePart
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodMealSummary
import com.noop.ui.DietPlanPage
import com.noop.ui.DietQualityPage
import com.noop.ui.FoodDayPage
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodCaptureLaunch
import com.noop.ui.designsystem.GooseTheme
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NutritionCanonicalAndInstrumentsTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneOffset.UTC
    private val today = "2026-12-03"
    private val yesterday = "2026-12-02"

    @Before
    fun setUp() {
        FoodAdapter.resetForTest()
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

    @Test
    fun singleCanonicalProducerParityAcrossFoodDayAndFoodEnergy() = runBlocking {
        val bTs = LocalDate.parse(today).atTime(8, 0).toEpochSecond(zone)
        val lTs = LocalDate.parse(today).atTime(13, 0).toEpochSecond(zone)
        val nowSec = LocalDate.parse(today).atTime(18, 0).toEpochSecond(zone)

        var activePlanJson: String? = """{"goal":"lose","mode":"simple","steering":"coached","startDay":"2026-11-01","startWeightKg":80.0}"""
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostPlanReader = { activePlanJson }
        FoodAdapter.hostFixedGoalReader = { 1950.0 }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> JSONObject()
                    .put("day", JSONObject(argsRaw).optString("day"))
                    .put("totals", JSONObject().put("energy_kcal", 1400.0).put("protein_g", 100.0).put("carbs_g", 155.0).put("fat_g", 44.0))
                    .put(
                        "meals",
                        JSONArray()
                            .put(
                                JSONObject().put("kind", "breakfast").put("start", bTs)
                                    .put("totals", JSONObject().put("energy_kcal", 520.0).put("protein_g", 38.0))
                                    .put("entries", JSONArray().put(JSONObject().put("id", "e1").put("loggedAt", bTs).put("day", today).put("name", "Food e1").put("totals", JSONObject().put("energy_kcal", 520.0).put("protein_g", 38.0).put("fiber_g", 11.5)))),
                            )
                            .put(
                                JSONObject().put("kind", "lunch").put("start", lTs)
                                    .put("totals", JSONObject().put("energy_kcal", 880.0).put("protein_g", 62.0))
                                    .put("entries", JSONArray().put(JSONObject().put("id", "e2").put("loggedAt", lTs).put("day", today).put("name", "Food e2").put("totals", JSONObject().put("energy_kcal", 880.0).put("protein_g", 62.0).put("fiber_g", 14.0)))),
                            ),
                    )
                    .toString()
                "energy.detail" -> {
                    val d = JSONObject(argsRaw).optString("day")
                    if (d == today) {
                        JSONObject()
                            .put("today", today)
                            .put("day", today)
                            .put(
                                "selected",
                                JSONObject()
                                    .put("day", today)
                                    .put("total", 1620.0)
                                    .put("projectedLow", 2500.0)
                                    .put("projectedHigh", 2810.0)
                                    .put("projected", 2640.0)
                                    .put("source", "strap"),
                            )
                            .toString()
                    } else {
                        null
                    }
                }
                "energy.plan" -> JSONObject()
                    .put("today", today)
                    .put("measuredMeanKcal", 2600.0)
                    .put("todayProjectedBurnKcal", 2600.0)
                    .put("burnedByDay", JSONObject().put(today, 1620.0).put(yesterday, 2310.0))
                    .toString()
                "food.planDay" -> """{"dayKcal":2150.0,"dayMacros":{"proteinG":165.0,"carbsG":220.0,"fatG":68.0}}"""
                "food.goals" -> """{"calories":{"basis":"fixed","kcal":1950.0}}"""
                else -> null
            }
        }

        // Today: 1,400 eaten, 1,620 measured burn, (2500 + 2810)/2 = 2,655 projected midpoint burn, -1,255 net, 2,150 planDay target
        val dayProj = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, nowSec, today, "UTC", bTs - 3600L, nowSec + 3600L),
        ) as Result.Ok).value
        val energyProj = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, nowSec, today, "UTC", "default", null),
        ) as Result.Ok).value

        assertEquals(1400.0, dayProj.energyKcal!!, 1e-6)
        assertEquals(1400.0, energyProj.consumedKcal!!, 1e-6)
        assertEquals(1620.0, energyProj.measuredKcal!!, 1e-6)
        assertEquals(2655.0, energyProj.predictedKcal!!, 1e-6)
        assertEquals(2655.0, energyProj.expendedKcal!!, 1e-6)
        assertEquals(-1255.0, energyProj.balanceKcal!!, 1e-6)
        assertEquals(2150.0, dayProj.goalKcal!!, 1e-6)
        assertEquals(true, dayProj.hasDietPlan)

        // Closed past day: never projects to midnight, uses 2,310 burnedByDay, and falls back to 1,950 food.goals when no plan is active
        activePlanJson = null
        val pastDayProj = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 2L, nowSec, yesterday, "UTC", bTs - 86_400L, lTs - 80_000L),
        ) as Result.Ok).value
        val pastEnergyProj = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 2L, nowSec, yesterday, "UTC", "default", null),
        ) as Result.Ok).value

        assertNull(pastEnergyProj.predictedKcal)
        assertEquals(2310.0, pastEnergyProj.measuredKcal!!, 1e-6)
        assertEquals(2310.0, pastEnergyProj.expendedKcal!!, 1e-6)
        assertEquals(1950.0, pastDayProj.goalKcal!!, 1e-6)
        assertEquals(false, pastDayProj.hasDietPlan)
    }

    @Test
    fun foodDayPageRendersMacroRowsAndSignedNetBalance() {
        val meal = FoodMealSummary(
            id = "meal:2026-12-03:m1",
            title = "Dinner",
            epochSec = LocalDate.parse(today).atTime(19, 0).toEpochSecond(zone),
            kcal = 1820.0,
            proteinG = 112.0,
            carbsG = 171.0,
            fatG = 63.0,
            slot = "dinner",
        )
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(
                        state = FoodDayState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = today,
                            zoneID = "UTC",
                            source = "core",
                            missingReasons = emptyList(),
                            mealIds = listOf(meal.id),
                            energyKcal = 1820.0,
                            proteinG = 112.0,
                            goalKcal = 2189.0,
                            mealTimesSec = listOf(meal.epochSec),
                            fedState = listOf(0.5),
                            traceEpochSec = listOf(100L, 200L),
                            eatenKcal = listOf(0.0, 1820.0),
                            burnedKcal = listOf(0.0, 2117.0),
                            complete = false,
                            undoTokens = emptyList(),
                            meals = listOf(meal),
                        ),
                        send = {},
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("1,820 kcal").assertExists()
        compose.onNodeWithText("Net −297 kcal est.").assertExists()
        compose.onNodeWithText("Protein").assertExists()
        compose.onNodeWithText("Carbs").assertExists()
        compose.onNodeWithText("Fat").assertExists()
        compose.onNodeWithText("112").assertExists()
        compose.onNodeWithText("171").assertExists()
        compose.onNodeWithText("63").assertExists()
    }

    @Test
    fun captureLaunchSaverRoundTrips() {
        val req = FoodCaptureLaunch(
            mode = FoodCaptureEntryMode.Voice,
            mealSlot = "dinner",
            atEpochSec = 1_764_700_000L,
            autoStartVoice = true,
        )
        val saved = with(FoodCaptureLaunch.Saver) { SaverScope { true }.save(req)!! }
        assertEquals(req, FoodCaptureLaunch.Saver.restore(saved))
    }

    @Test
    fun dietQualityAndDietPlanPagesRenderPlainLanguageUnitsAndSentenceCase() {
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DietQualityPage(
                        state = DietQualityState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = today,
                            zoneID = "UTC",
                            source = "core",
                            missingReasons = emptyList(),
                            daysMeasured = 6,
                            ahei = 76.4,
                            parts = listOf(
                                DietScorePart(DietComponent.vegetables, 8.5, 4.25),
                                DietScorePart(DietComponent.fruit, 6.0, 2.4),
                                DietScorePart(DietComponent.wholeGrains, 9.0, 67.5),
                                DietScorePart(DietComponent.nutsLegumes, 10.0, 1.0),
                            ),
                            processedShare = 0.18,
                            nutrients = listOf(DietNutrient("fiber_g", 31.0, 1.0, 30.0)),
                            nutrientLoggedDays = 6,
                            weekNeeded = 4,
                            today = false,
                        ),
                        send = {},
                    )
                    DietPlanPage(
                        state = DietPlanState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = today,
                            zoneID = "UTC",
                            source = "strap",
                            missingReasons = emptyList(),
                            revision = 1L,
                            targetKcal = 2150.0,
                            changePending = false,
                            advice = emptyList(),
                            trainingGoals = listOf(2150.0, 165.0, 220.0, 68.0),
                            weighInsKg = emptyList(),
                            weeklyChangeKg = null,
                        ),
                        send = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Diet quality (AHEI)").assertExists()
        compose.onNodeWithContentDescription("76 of 100 AHEI score").assertExists()
        compose.onNodeWithText("Worked out over 6 logged days").assertExists()
        compose.onNodeWithText("18%").assertExists()
        compose.onNodeWithText("Vegetables").assertExists()
        compose.onNodeWithText("Whole grains").assertExists()
        compose.onNodeWithText("Latest weigh-in").assertExists()
        compose.onAllNodesWithText("Harvard AHEI-2010", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("AHEI-2010").assertCountEquals(0)
        compose.onAllNodesWithText("VERY GOOD").assertCountEquals(0)
    }
}
