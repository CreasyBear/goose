package com.noop.ui.goose

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import com.noop.ProcessWriterAdmission
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.DietPlanRequest
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.DietComponent
import com.noop.readmodel.DietNutrient
import com.noop.readmodel.DietQualityState
import com.noop.readmodel.DietScorePart
import com.noop.readmodel.FoodEnergyIntent
import com.noop.readmodel.FoodEnergyState
import com.noop.readmodel.FoodWeekIntent
import com.noop.readmodel.FoodWeekRequest
import com.noop.readmodel.FoodWeekState
import com.noop.readmodel.PageAction
import com.noop.ui.DietPlanPage
import com.noop.ui.DietQualityPage
import com.noop.ui.FoodEnergyPage
import com.noop.ui.FoodWeekPage
import com.noop.ui.designsystem.GooseTheme
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Synthetic week, energy, plan, and diet-quality fixtures (`DC-P3FBW-541`).
 * Anchor day is Thu 3 Dec 2026 (`2026-12-03`), so calendar week `Mon 30 Nov .. Sun 6 Dec` has
 * `Fri 4 Dec .. Sun 6 Dec` in the future and `Tue 1 Dec` (`2026-12-01`) as an explicit missing observation,
 * while rolling 7-day `Fri 27 Nov .. Thu 3 Dec` is a distinct 7-date window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoodWeekEnergyPlanTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneOffset.UTC
    private val todayIso = "2026-12-03"
    private val nowSec = LocalDate.parse(todayIso).atTime(18, 0).toEpochSecond(zone)

    private val burnsByIso = mapOf(
        "2026-11-27" to 2190.0,
        "2026-11-28" to 2410.0,
        "2026-11-29" to 2150.0,
        "2026-11-30" to 2240.0,
        "2026-12-01" to 2305.0,
        "2026-12-02" to 2117.0,
        "2026-12-03" to 1400.0,
    )

    // Note: 2026-12-01 is intentionally omitted (null) as a missing observation, distinct from 0 kcal.
    private val loggedKcalByIso: Map<String, Pair<Double, Double>?> = mapOf(
        "2026-11-27" to (2050.0 to 138.0),
        "2026-11-28" to (2250.0 to 146.0),
        "2026-11-29" to (1950.0 to 131.0),
        "2026-11-30" to (2100.0 to 150.0),
        "2026-12-01" to null,
        "2026-12-02" to (1900.0 to 120.0),
        "2026-12-03" to (1600.0 to 140.0),
    )

    @Before
    fun setUp() {
        FoodAdapter.resetForTest()
        // The synthetic reads belong to this fixture, independent of any previously mounted app.
        FoodAdapter.hostGenerationProvider = ProcessWriterAdmission(initialGeneration = 1L)::currentGeneration
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

    private fun installWeekRuntime(loggedMap: Map<String, Pair<Double, Double>?> = loggedKcalByIso) {
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> {
                    val reqDay = JSONObject(argsRaw).optString("day")
                    val logged = loggedMap[reqDay]
                    if (logged == null) {
                        JSONObject()
                            .put("day", reqDay)
                            .put("meals", JSONArray())
                            .put("totals", JSONObject())
                            .toString()
                    } else {
                        val (kcal, protein) = logged
                        val entry = JSONObject()
                            .put("id", "e-$reqDay")
                            .put("loggedAt", LocalDate.parse(reqDay).atTime(12, 0).toEpochSecond(zone))
                            .put("day", reqDay)
                            .put("meal", "lunch")
                            .put("foodId", "rice")
                            .put("name", "Rice")
                            .put("grams", 200.0)
                            .put("origin", "synthetic")
                            .put("totals", JSONObject().put("energy_kcal", kcal).put("protein_g", protein))
                        val meal = JSONObject()
                            .put("kind", "lunch")
                            .put("start", LocalDate.parse(reqDay).atTime(12, 0).toEpochSecond(zone))
                            .put("entries", JSONArray().put(entry))
                            .put("totals", JSONObject().put("energy_kcal", kcal).put("protein_g", protein))
                        JSONObject()
                            .put("day", reqDay)
                            .put("meals", JSONArray().put(meal))
                            .put("totals", JSONObject().put("energy_kcal", kcal).put("protein_g", protein))
                            .toString()
                    }
                }
                "energy.burns" -> {
                    val burnsArr = JSONArray()
                    burnsByIso.forEach { (d, b) -> burnsArr.put(JSONObject().put("day", d).put("total", b)) }
                    JSONObject().put("burns", burnsArr).toString()
                }
                "energy.plan" -> JSONObject()
                    .put("burnedByDay", JSONObject(burnsByIso))
                    .put("measuredMeanKcal", 2189.0)
                    .toString()
                "food.goals" -> """{"calories":{"basis":"measured","kcal":2189.0}}"""
                else -> null
            }
        }
    }

    private fun screenshot(view: View, name: String) {
        val directory = System.getenv("NOOP_FOOD_PROOF_DIR") ?: return
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    /**
     * DC-P3FBW-541: Preserve the Monday..Sunday calendar week case, add a distinct rolling 7-day
     * week and an explicit missing observation (`2026-12-01` -> `null`), and verify opening any
     * bar carries its exact ISO date.
     */
    @Test
    fun calendarMondayWeekAndDistinctRollingWeekKeepMissingObservationsNull() = runBlocking {
        installWeekRuntime()

        // 1. Monday..Sunday calendar week (2026-11-30 .. 2026-12-06)
        val calendarWeek = (FoodAdapter.foodWeek(
            FoodWeekRequest(
                generation = 1L,
                sessionId = "live",
                sourceRevision = 1L,
                nowSec = nowSec,
                dayISO = todayIso,
                zoneID = "UTC",
                calendarWeek = true,
            ),
        ) as Result.Ok).value

        assertEquals(
            listOf("2026-11-30", "2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04", "2026-12-05", "2026-12-06"),
            calendarWeek.days,
        )
        assertEquals(
            "Tue 2026-12-01 missing observation and Fri..Sun future days must stay null, never 0.0",
            listOf(2100.0, null, 1900.0, 1600.0, null, null, null),
            calendarWeek.kcal,
        )
        assertEquals(listOf(2240.0, 2305.0, 2117.0, 1400.0, null, null, null), calendarWeek.burnKcal)
        assertTrue(calendarWeek.targetsKcal.all { it == null })
        assertEquals(3, calendarWeek.measuredDays)
        assertEquals((2100.0 + 1900.0 + 1600.0) / 3.0, calendarWeek.meanKcal!!, 1e-6)
        assertTrue("future_days_excluded" in calendarWeek.missingReasons)

        // 2. Distinct rolling 7-day window ending on 2026-12-03 (2026-11-27 .. 2026-12-03)
        val rollingWeek = (FoodAdapter.foodWeek(
            FoodWeekRequest(
                generation = 1L,
                sessionId = "live",
                sourceRevision = 1L,
                nowSec = nowSec,
                dayISO = todayIso,
                zoneID = "UTC",
                calendarWeek = false,
            ),
        ) as Result.Ok).value

        assertEquals(
            listOf("2026-11-27", "2026-11-28", "2026-11-29", "2026-11-30", "2026-12-01", "2026-12-02", "2026-12-03"),
            rollingWeek.days,
        )
        assertNotEquals("Rolling 7-day window must be distinct from Monday calendar week", calendarWeek.days, rollingWeek.days)
        assertEquals(listOf(2050.0, 2250.0, 1950.0, 2100.0, null, 1900.0, 1600.0), rollingWeek.kcal)
        assertNull("Missing observation 2026-12-01 stays null in rolling week", rollingWeek.kcal[4])
        assertEquals(6, rollingWeek.measuredDays)
        assertEquals((2050.0 + 2250.0 + 1950.0 + 2100.0 + 1900.0 + 1600.0) / 6.0, rollingWeek.meanKcal!!, 1e-6)
        assertTrue("future_days_excluded" !in rollingWeek.missingReasons)
    }

    @Test
    fun weekPageOpeningABarOrDayRowCarriesItsExactDate() = runBlocking {
        installWeekRuntime()
        val calendarWeek = (FoodAdapter.foodWeek(
            FoodWeekRequest(1L, "live", 1L, nowSec, todayIso, "UTC", calendarWeek = true),
        ) as Result.Ok).value

        val intents = mutableListOf<FoodWeekIntent>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodWeekPage(
                        state = FoodWeekState(
                            generation = calendarWeek.generation,
                            sourceRevision = calendarWeek.sourceRevision,
                            dayISO = calendarWeek.dayISO,
                            zoneID = calendarWeek.zoneID,
                            source = calendarWeek.source,
                            missingReasons = calendarWeek.missingReasons,
                            days = calendarWeek.days,
                            kcal = calendarWeek.kcal,
                            measuredDays = calendarWeek.measuredDays,
                            meanKcal = calendarWeek.meanKcal,
                            burnKcal = calendarWeek.burnKcal,
                            targetsKcal = calendarWeek.targetsKcal,
                            complete = calendarWeek.complete,
                        ),
                        send = { intents += it },
                    )
                }
            }
        }
        screenshot(view, "food-week-logged")

        compose.onNodeWithTag("food_week_page").assertExists()
        compose.onNodeWithText("1,867 kcal").assertExists()
        compose.onNodeWithText("1,919 kcal est.").assertExists()
        compose.onNodeWithText("−52 kcal est.").assertExists()
        compose.onNodeWithText("2,500").assertExists()
        compose.onNodeWithText("3 of 7 days logged").assertExists()
        compose.onNodeWithContentDescription("Tue 1 Dec: Not logged, 2,305 kcal burned").assertExists()

        // Tap Monday's bar -> exact date 2026-11-30
        compose.onNodeWithTag("food_week_col_2026-11-30").performClick()
        assertEquals(PageAction.selectDay, intents.last().action)
        assertEquals("2026-11-30", intents.last().dayISO)
        assertEquals("2026-11-30", intents.last().entityId)

        // Tap Tuesday's missing-observation bar -> exact date 2026-12-01
        compose.onNodeWithTag("food_week_col_2026-12-01").performClick()
        assertEquals(PageAction.selectDay, intents.last().action)
        assertEquals("2026-12-01", intents.last().dayISO)

        // Tap Thursday's bar -> exact date 2026-12-03
        compose.onNodeWithTag("food_week_col_2026-12-03").performClick()
        assertEquals("2026-12-03", intents.last().dayISO)

        // Tap Wednesday's day list row -> exact date 2026-12-02
        compose.onNodeWithText("Wed 2 Dec").performScrollTo().performClick()
        assertEquals(PageAction.selectDay, intents.last().action)
        assertEquals("2026-12-02", intents.last().dayISO)

        // The paired summary above is 1,919. The link opens Thursday's 1,400 estimate.
        compose.onNode(hasText("Energy") and hasText("1,400 kcal est. burned ›")).performScrollTo().performClick()
        assertEquals("food_energy", intents.last().entityId)
        assertEquals(todayIso, intents.last().dayISO)

        // Window switch tabs emit rolling_7d and calendar_week
        compose.onNodeWithText("7 days").performScrollTo().performClick()
        assertEquals(PageAction.selectWindow, intents.last().action)
        assertEquals("rolling_7d", intents.last().entityId)
    }

    @Test
    fun burnOnlyWeekKeepsAllIntakeNullAndShowsZeroLoggedCount() = runBlocking<Unit> {
        installWeekRuntime(loggedMap = emptyMap())
        val burnOnly = (FoodAdapter.foodWeek(
            FoodWeekRequest(1L, "live", 1L, nowSec, todayIso, "UTC", calendarWeek = true),
        ) as Result.Ok).value
        assertEquals(0, burnOnly.measuredDays)
        assertNull(burnOnly.meanKcal)
        assertTrue(burnOnly.kcal.all { it == null })
        assertTrue("no_logged_days" in burnOnly.missingReasons)

        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodWeekPage(
                        state = FoodWeekState(
                            generation = burnOnly.generation,
                            sourceRevision = burnOnly.sourceRevision,
                            dayISO = burnOnly.dayISO,
                            zoneID = burnOnly.zoneID,
                            source = burnOnly.source,
                            missingReasons = burnOnly.missingReasons,
                            days = burnOnly.days,
                            kcal = burnOnly.kcal,
                            measuredDays = burnOnly.measuredDays,
                            meanKcal = burnOnly.meanKcal,
                            burnKcal = burnOnly.burnKcal,
                            targetsKcal = burnOnly.targetsKcal,
                            complete = burnOnly.complete,
                        ),
                        send = {},
                    )
                }
            }
        }
        screenshot(view, "food-week-strap-only")
        compose.onNodeWithText("0 of 7 days logged").assertExists()
    }

    @Test
    fun foodEnergyPageShowsMeasuredBurnNetAndBurnOnlyState() {
        val intents = mutableListOf<FoodEnergyIntent>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodEnergyPage(
                        state = FoodEnergyState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = "2026-12-02",
                            zoneID = "UTC",
                            source = "strap",
                            missingReasons = emptyList(),
                            consumedKcal = 1900.0,
                            expendedKcal = 2117.0,
                            balanceKcal = -217.0,
                            rate = 1.47,
                            measuredKcal = 2117.0,
                            predictedKcal = null,
                            coverage = 1.0,
                            assumptions = listOf("bmr_formula:mifflinStJeor"),
                            bands = listOf("Running:100..200"),
                        ),
                        send = { intents += it },
                    )
                }
            }
        }
        screenshot(view, "food-energy-major")
        compose.onNodeWithTag("food_energy_page").assertExists()
        compose.onNodeWithText("1,900 kcal").assertExists()
        compose.onNodeWithText("2,117 kcal est.").assertExists()
        compose.onNodeWithText("−217 kcal est.").assertExists()
        compose.onNodeWithText("In session · Running").assertExists()
        compose.onNodeWithText("88.2 kcal/h").assertExists()
        compose.onNodeWithText("Projected whole day").assertDoesNotExist()
        compose.onNodeWithText("Mifflin–St Jeor").assertExists()
        compose.onNodeWithText("Food week").performScrollTo().performClick()
        assertEquals(PageAction.selectItem, intents.last().action)
        assertEquals("food_week", intents.last().entityId)
    }

    @Test
    fun dietPlanWeighInsAndDietQualityUnitTypographyMatchDesignB() = runBlocking {
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostPlanReader = { """{"goal":"lose","mode":"simple","steering":"coached","startDay":"2026-11-01","startWeightKg":83.4}""" }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "body.snapshot" -> JSONObject().put(
                    "weighIns",
                    JSONArray()
                        .put(JSONObject().put("day", "2026-11-01").put("value", 83.4))
                        .put(JSONObject().put("day", "2026-11-20").put("value", 82.6))
                        .put(JSONObject().put("day", "2026-12-03").put("value", 82.1)),
                ).toString()
                "food.planDay" -> """{"dayKcal":2150.0,"dayMacros":{"proteinG":165.0,"carbsG":220.0,"fatG":65.0},"trendKgPerWeek":-0.38}"""
                else -> null
            }
        }

        val planProj = (FoodAdapter.dietPlan(
            DietPlanRequest(1L, "live", 1L, nowSec, todayIso, "UTC", "wearer", 1L, "strap", emptyList()),
        ) as Result.Ok).value
        assertEquals(listOf(83.4, 82.6, 82.1), planProj.weighInsKg)
        assertEquals(2150.0, planProj.targetKcal!!, 1e-6)

        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DietPlanPage(
                        state = DietPlanState(
                            generation = planProj.generation,
                            sourceRevision = planProj.sourceRevision,
                            dayISO = planProj.dayISO,
                            zoneID = planProj.zoneID,
                            source = planProj.source,
                            missingReasons = planProj.missingReasons,
                            revision = planProj.revision,
                            targetKcal = planProj.targetKcal,
                            changePending = planProj.changePending,
                            advice = planProj.advice,
                            trainingGoals = planProj.trainingGoals,
                            weighInsKg = planProj.weighInsKg,
                            weeklyChangeKg = planProj.weeklyChangeKg,
                        ),
                        send = {},
                    )
                    DietQualityPage(
                        state = DietQualityState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = todayIso,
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
                }
            }
        }

        compose.onNode(hasContentDescription("2,150 kcal daily target")).assertExists()
        compose.onNodeWithText("82.1 kg").assertExists()
        compose.onNode(hasContentDescription("76 of 100 AHEI score")).assertExists()

        val unitLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("/ 100", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(unitLayouts)
        val unitStyle = unitLayouts.single().layoutInput.style
        assertEquals(16f, unitStyle.fontSize.value, 0.01f)
        assertEquals(FontWeight.Medium, unitStyle.fontWeight)
    }
}
