package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.core.CoreDietPlan
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.ensureFoodAdapterHostBound
import com.noop.prefs.NoopPrefs
import com.noop.presentFoodDay
import com.noop.presentFoodEnergy
import com.noop.presentFoodWeek
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodWeekRequest
import com.noop.ui.FoodDayPage
import com.noop.ui.FoodEnergyPage
import com.noop.ui.FoodWeekPage
import com.noop.ui.designsystem.GooseTheme
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoodGoalSourceTest {
    @get:Rule val compose = createComposeRule()
    private val today = LocalDate.of(2026, 11, 12)
    private val past = today.minusDays(1)
    private val now = today.atTime(18, 0).toEpochSecond(ZoneOffset.UTC)
    private val prefs get() = NoopPrefs.of(RuntimeEnvironment.getApplication())
    private val goalRequests = mutableListOf<JSONObject>()
    private var basis = "fixed"
    private var energyInput: String? = "formulaTdeeKcal"
    private var forecast: Double? = null
    private var generation = 0L

    @Before fun setUp() {
        FoodAdapter.resetForTest()
        generation = ensureFoodAdapterHostBound(RuntimeEnvironment.getApplication()).second
        FoodAdapter.hostJournalPathProvider = null
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            val args = JSONObject(raw)
            val day = args.optString("day")
            when (op) {
                "food.day" -> if (day == today.toString()) """{"day":"$day","meals":[],"totals":{"energy_kcal":600}}"""
                    else """{"day":"$day","meals":[]}"""
                "energy.plan" -> JSONObject().put("today", today.toString()).apply {
                    energyInput?.let { put(it, 2150.0) }
                }.toString()
                "energy.detail" -> JSONObject().put("today", today.toString()).put("day", day)
                    .put("selected", JSONObject().put("day", day).put("total", 450).put("projected", forecast)).toString()
                "energy.burns" -> """{"today":"$today","cutoffSec":$now,"burns":[
                    {"day":"${today.minusDays(5)}","total":1730},{"day":"${today.minusDays(3)}","total":1620},
                    {"day":"$past","total":1800},{"day":"$today","total":450}]}"""
                "food.goals" -> {
                    goalRequests.add(args)
                    """{"calories":{"basis":"$basis","kcal":${args.optDouble("fixedKcal", 2150.0)}}}"""
                }
                "food.planDay" -> if (day == today.toString()) """{"dayKcal":2330}""" else null
                else -> null
            }
        }
    }

    @After fun tearDown() {
        prefs.edit().remove("food.goal.kcal").remove(CoreDietPlan.KEY).commit()
        FoodAdapter.resetForTest()
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { content() }
            }
        }
    }

    private suspend fun day(date: LocalDate, session: String = "live") = presentFoodDay((FoodAdapter.foodDay(
        FoodDayRequest(generation, session, 1, now, date.toString(), "UTC",
            date.atTime(4, 0).toEpochSecond(ZoneOffset.UTC), date.plusDays(1).atTime(4, 0).toEpochSecond(ZoneOffset.UTC)),
    ) as Result.Ok).value)

    private suspend fun week() = presentFoodWeek((FoodAdapter.foodWeek(
        FoodWeekRequest(generation, "live", 1, now, today.toString(), "UTC", false),
    ) as Result.Ok).value)

    private suspend fun energy(date: LocalDate) = presentFoodEnergy((FoodAdapter.foodEnergy(
        FoodEnergyRequest(generation, "live", 1, now, date.toString(), "UTC", "default", null),
    ) as Result.Ok).value)

    @Test fun noGoalOrDerivedEnergyLeavesOpenAndClosedTargetsUnset() = runBlocking<Unit> {
        for (input in listOf(null, "formulaTdeeKcal", "measuredMeanKcal", "allDaysMeanKcal", "dailyDeltaKcal")) {
            energyInput = input
            assertNull(day(today).goalKcal)
            assertNull(day(past).goalKcal)
            assertEquals(List(7) { null }, week().targetsKcal)
        }
        val state = week()
        assertEquals(listOf(null, 1730.0, null, 1620.0, null, 1800.0, 450.0), state.burnKcal)
        assertEquals(now, state.cutoffSec)
        assertEquals(1, state.pairedCount)
        assertEquals(150.0, requireNotNull(state.meanPairedNet), 0.0)
        assertTrue(goalRequests.isEmpty())
        val closed = day(past)
        assertFalse(closed.complete)
        assertNull(closed.timeline?.nowSec)
        show { FoodDayPage(closed) {} }
        compose.onNodeWithText("Eaten so far").assertDoesNotExist()
        compose.onNodeWithText("No target set").assertExists()
    }

    @Test fun fixedPreferenceEqualToFormulaSurvivesOnBothDatesWithoutImplyingAPlan() = runBlocking<Unit> {
        prefs.edit().putFloat("food.goal.kcal", 2150f).commit()
        assertEquals(2150.0, requireNotNull(day(today).goalKcal), 0.0)
        assertEquals(2150.0, requireNotNull(day(past).goalKcal), 0.0)
        assertNull(day(today, "sample").goalKcal)
        val state = week()
        assertEquals(List(7) { 2150.0 }, state.targetsKcal)
        assertFalse(state.hasDietPlan)
        assertFalse(energy(today).hasDietPlan)
        assertEquals(3, goalRequests.size)
        for (args in goalRequests) {
            assertEquals(setOf("fixedKcal"), args.keys().asSequence().toSet())
            assertEquals(2150.0, args.getDouble("fixedKcal"), 0.0)
        }
        show { FoodWeekPage(state) {} }
        compose.onNodeWithText("Fixed daily target").assertExists()
        compose.onNodeWithText("2,150 kcal").assertExists()
        compose.onNodeWithText("None ›").assertExists()
    }

    @Test fun openDayDisplaysTheFixedGoalWithoutCreditingADietPlan() = runBlocking<Unit> {
        prefs.edit().putFloat("food.goal.kcal", 2150f).commit()
        val state = day(today)
        show { FoodDayPage(state) {} }
        compose.onNodeWithText("Eaten so far").assertExists()
        compose.onNodeWithText("Target 2,150 kcal").assertExists()
        compose.onNodeWithText("2,150 kcal ›").assertDoesNotExist()
        compose.onNodeWithText("None ›").assertExists()
    }

    @Test fun derivedOrUnknownReplyCannotBecomeAFixedTarget() = runBlocking<Unit> {
        prefs.edit().putFloat("food.goal.kcal", 2150f).commit()
        for (source in listOf("measured", "formula", "unknown")) {
            basis = source
            assertNull(day(today).goalKcal)
            assertNull(day(past).goalKcal)
            assertTrue(week().targetsKcal.all { it == null })
        }
    }

    @Test fun activePlanWinsAndMissingDatesNeverBorrowItsAnchorTarget() = runBlocking<Unit> {
        val plan = CoreDietPlan.Plan(startDay = past.toString(), startWeightKg = 72.0)
        prefs.edit().putFloat("food.goal.kcal", 2150f).putString(CoreDietPlan.KEY, plan.json()).commit()
        val state = week()
        assertTrue(state.hasDietPlan)
        assertTrue(energy(today).hasDietPlan)
        assertTrue(day(past).hasDietPlan)
        assertEquals(listOf(null, null, null, null, null, null, 2330.0), state.targetsKcal)
        assertEquals(2330.0, requireNotNull(day(today).goalKcal), 0.0)
        prefs.edit().putString(CoreDietPlan.KEY, plan.copy(hideNumbers = true).json()).commit()
        assertNull(day(today).goalKcal)
        assertTrue(week().targetsKcal.all { it == null })
        assertTrue(goalRequests.isEmpty())
        val energy = energy(today)
        show { FoodEnergyPage(energy) {} }
        compose.onNodeWithText("View plan").assertExists()
        compose.onNodeWithText("Set up a plan").assertDoesNotExist()
    }

    @Test fun formulaRemainsVisibleAsAnEstimateWithoutAForecast() = runBlocking<Unit> {
        val state = energy(today)
        assertNull(state.predictedKcal)
        assertEquals(2150.0, requireNotNull(state.formulaTdeeKcal), 0.0)
        show { FoodEnergyPage(state) {} }
        compose.onNodeWithText("Formula estimate").assertExists()
        compose.onNodeWithText("2,150 kcal").assertExists()
        compose.onNodeWithText("Set up a plan").assertExists()
        compose.onNodeWithText("Projected whole day").assertDoesNotExist()
    }

    @Test fun openDayShowsAnActualForecastSeparatelyFromTheFormula() = runBlocking<Unit> {
        forecast = 1830.0
        val state = energy(today)
        show { FoodEnergyPage(state) {} }
        compose.onNodeWithText("Projected whole day").assertExists()
        compose.onNodeWithText("1,830 kcal est.").assertExists()
        compose.onNodeWithText("2,150 kcal").assertExists()
    }

    @Test fun closedDateDoesNotShowAnOpenDayForecast() = runBlocking<Unit> {
        forecast = 1830.0
        val state = energy(past)
        assertNull(state.predictedKcal)
        assertNull(state.formulaTdeeKcal)
        show { FoodEnergyPage(state) {} }
        compose.onNodeWithText("Projected whole day").assertDoesNotExist()
        compose.onNodeWithText("04:00 to 04:00 forecast").assertDoesNotExist()
    }
}
