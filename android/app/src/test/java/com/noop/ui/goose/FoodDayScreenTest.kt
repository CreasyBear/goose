package com.noop.ui.goose

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.presentFoodDay
import com.noop.readmodel.FoodDayIntent
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.MealDetailIntent
import com.noop.readmodel.MealDetailRequest
import com.noop.readmodel.MealDetailState
import com.noop.readmodel.PageAction
import com.noop.ui.FoodDayPage
import com.noop.ui.MealDetailPage
import com.noop.ui.designsystem.GooseTheme
import java.io.File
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
class FoodDayScreenTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneOffset.UTC
    private val day = "2026-12-02"
    private val today = "2026-12-03"

    @Before
    fun use24HourClock() {
        FoodAdapter.resetForTest()
        Settings.System.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.System.TIME_12_24,
            "24",
        )
    }

    @After
    fun resetAdapter() {
        FoodAdapter.resetForTest()
    }

    private fun at(dayIso: String, hh: Int, mm: Int): Long =
        LocalDate.parse(dayIso).atTime(hh, mm).toEpochSecond(zone)

    private fun entryJson(
        id: String,
        dayIso: String,
        atSec: Long,
        meal: String,
        name: String,
        kcal: Double,
        protein: Double,
        grams: Double,
        foodId: String? = name.lowercase(),
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("loggedAt", atSec)
        .put("day", dayIso)
        .put("meal", meal)
        .put("name", name)
        .put("grams", grams)
        .put("origin", "synthetic")
        .put("totals", JSONObject().put("energy_kcal", kcal).put("protein_g", protein))
        .apply {
            if (foodId != null) put("foodId", foodId) else put("foodId", JSONObject.NULL)
        }

    private fun mealJson(kind: String, startSec: Long, vararg entries: JSONObject): JSONObject {
        val kcal = entries.sumOf { it.getJSONObject("totals").getDouble("energy_kcal") }
        val protein = entries.sumOf { it.getJSONObject("totals").getDouble("protein_g") }
        return JSONObject()
            .put("kind", kind)
            .put("start", startSec)
            .put("entries", JSONArray(entries.toList()))
            .put("totals", JSONObject().put("energy_kcal", kcal).put("protein_g", protein))
    }

    private val breakfastJson = mealJson(
        "breakfast",
        at(day, 7, 30),
        entryJson("b1", day, at(day, 7, 30), "breakfast", "Skyr", 160.0, 22.0, 200.0),
        entryJson("b2", day, at(day, 7, 31), "breakfast", "Walnut", 239.0, 6.0, 36.0),
    )
    private val dinnerJson = mealJson(
        "dinner",
        at(day, 13, 0),
        entryJson("d1", day, at(day, 13, 0), "dinner", "Rice", 350.0, 7.0, 270.0),
        entryJson("d2", day, at(day, 13, 1), "dinner", "Walnut", 258.0, 6.0, 39.0),
    )
    private val lunchJson = mealJson(
        "lunch",
        at(day, 20, 45),
        entryJson("l1", day, at(day, 20, 45), "lunch", "Pasta", 813.0, 55.0, 300.0),
    )

    private fun dayJsonWithMeals(dayIso: String, meals: List<JSONObject>, burnKcal: Double? = 2117.0): JSONObject {
        val totalKcal = meals.sumOf { it.getJSONObject("totals").getDouble("energy_kcal") }
        val totalProtein = meals.sumOf { it.getJSONObject("totals").getDouble("protein_g") }
        val totals = if (meals.isEmpty()) {
            JSONObject()
        } else {
            JSONObject().put("energy_kcal", totalKcal).put("protein_g", totalProtein)
        }
        return JSONObject()
            .put("day", dayIso)
            .put("meals", JSONArray(meals))
            .put("totals", totals)
            .apply { if (burnKcal != null) put("otherKcal", burnKcal) }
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

    @Test
    fun stepsAccumulateInTimeOrderThroughFoodDayProjection() = runBlocking {
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> dayJsonWithMeals(day, listOf(dinnerJson, lunchJson, breakfastJson)).toString()
                "food.goals" -> """{"calories":{"kcal":2189.0}}"""
                else -> null
            }
        }
        val fromSec = at(day, 6, 0)
        val throughSec = at(day, 22, 0)
        val proj = (FoodAdapter.foodDay(
            FoodDayRequest(
                generation = 1L,
                sessionId = "live",
                sourceRevision = 1L,
                nowSec = throughSec,
                dayISO = day,
                zoneID = "UTC",
                fromSec = fromSec,
                throughSec = throughSec,
            ),
        ) as Result.Ok).value

        assertEquals(1820.0, requireNotNull(proj.energyKcal), 1e-6)
        assertEquals(96.0, requireNotNull(proj.proteinG), 1e-6)
        // Blocker #22: FoodDayProjection.meals carries real entry titles, times, slots, and totals keyed by scoped ID.
        assertEquals(
            listOf("meal:2026-12-02:b1+b2", "meal:2026-12-02:d1+d2", "meal:2026-12-02:l1"),
            proj.meals.map { it.id },
        )
        assertEquals(listOf("Skyr, Walnut", "Rice, Walnut", "Pasta"), proj.meals.map { it.title })
        assertEquals(listOf(399.0, 608.0, 813.0), proj.meals.map { it.kcal })
        assertEquals(listOf("breakfast", "dinner", "lunch"), proj.meals.map { it.slot })
        // Blocker #23: otherKcal on food.day is other intake, never spread as energy burned when burn telemetry is absent.
        assertTrue(proj.burnedKcal.all { it == null })
        assertTrue("no_burn" in proj.missingReasons)

        val idx0700 = proj.traceEpochSec.indexOf(at(day, 7, 0))
        val idx0800 = proj.traceEpochSec.indexOf(at(day, 8, 0))
        val idx1500 = proj.traceEpochSec.indexOf(at(day, 15, 0))
        val idx2100 = proj.traceEpochSec.indexOf(at(day, 21, 0))
        assertEquals(0.0, proj.eatenKcal[idx0700]!!, 1e-6)
        assertEquals(399.0, proj.eatenKcal[idx0800]!!, 1e-6)
        assertEquals(1007.0, proj.eatenKcal[idx1500]!!, 1e-6)
        assertEquals(1820.0, proj.eatenKcal[idx2100]!!, 1e-6)
    }

    @Test
    fun energyBalanceTakesOnlyRealDayTotalsWithoutInventingIntakeOrBurn() = runBlocking {
        FoodAdapter.runtimeAvailable = { true }

        // 1. Logged intake + projected burn on today
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """{"day":"$today","meals":[{"kind":"lunch","start":100,"entries":[],"totals":{"energy_kcal":1979.0}}],"totals":{"energy_kcal":1979.0}}"""
                "energy.detail" -> """{"today":"$today","day":"$today","selected":{"day":"$today","total":1400.0,"projected":2302.0,"source":"strap"}}"""
                else -> null
            }
        }
        val todayEnergy = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, at(today, 18, 0), today, "UTC", "default", null),
        ) as Result.Ok).value
        assertEquals(1979.0, todayEnergy.consumedKcal!!, 1e-6)
        assertEquals(2302.0, todayEnergy.expendedKcal!!, 1e-6)
        assertEquals(-323.0, todayEnergy.balanceKcal!!, 1e-6)

        // 2. Burn-only day: null consumedKcal, real measured burn, null net balance (never invents intake)
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> """{"day":"$day","meals":[],"totals":{}}"""
                "energy.detail" -> """{"today":"$today","day":"$day","selected":{"day":"$day","total":2117.0,"source":"strap"}}"""
                else -> null
            }
        }
        val burnOnly = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, at(today, 18, 0), day, "UTC", "default", null),
        ) as Result.Ok).value
        assertNull(burnOnly.consumedKcal)
        assertEquals(2117.0, burnOnly.measuredKcal!!, 1e-6)
        assertNull(burnOnly.balanceKcal)
        assertTrue("no_meals_logged" in burnOnly.missingReasons)

        // 3. Logged intake with zero/absent burn telemetry: null expendedKcal and null balanceKcal
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.day" -> dayJsonWithMeals(day, listOf(dinnerJson, lunchJson, breakfastJson), burnKcal = null).toString()
                "energy.detail" -> """{"today":"$today","day":"$day","selected":{"day":"$day","total":0.0}}"""
                else -> null
            }
        }
        val noBurn = (FoodAdapter.foodEnergy(
            FoodEnergyRequest(1L, "live", 1L, at(today, 18, 0), day, "UTC", "default", null),
        ) as Result.Ok).value
        assertEquals(1820.0, noBurn.consumedKcal!!, 1e-6)
        assertNull(noBurn.expendedKcal)
        assertNull(noBurn.balanceKcal)
        assertTrue("no_burn_telemetry" in noBurn.missingReasons)
    }

    /**
     * DC-P3FBW-540: Transfer the identity fixture to the detail projection.
     * Reorder two same-name entries, edit the first, verify meal identity survives,
     * and verify ambiguous history routing is refused rather than guessed.
     */
    @Test
    fun mealIdentitySurvivesReorderedEditedSameNameEntriesAndRefusesAmbiguousHistoryRoute() = runBlocking {
        val earlier = "2026-11-30"
        val walnutA = entryJson("w1", day, at(day, 7, 30), "breakfast", "Walnut", 200.0, 5.0, 30.0, foodId = null)
        val walnutB = entryJson("w2", day, at(day, 7, 31), "breakfast", "Walnut", 300.0, 7.5, 45.0, foodId = null)
        val priorWalnut = entryJson("ob", earlier, at(earlier, 8, 0), "breakfast", "Walnut", 200.0, 5.0, 30.0, foodId = null)

        var currentBreakfast = mealJson("breakfast", at(day, 7, 30), walnutA, walnutB)

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> {
                    val reqDay = JSONObject(argsRaw).optString("day")
                    when (reqDay) {
                        day -> dayJsonWithMeals(day, listOf(currentBreakfast, dinnerJson)).toString()
                        earlier -> dayJsonWithMeals(earlier, listOf(mealJson("breakfast", at(earlier, 8, 0), priorWalnut))).toString()
                        else -> """{"day":"$reqDay","meals":[],"totals":{}}"""
                    }
                }
                else -> null
            }
        }

        val initialDay = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 1L, at(day, 21, 0), day, "UTC", at(day, 4, 0), at(day, 23, 0)),
        ) as Result.Ok).value
        val originalMealId = initialDay.mealIds.first()
        assertEquals("meal:2026-12-02:w1+w2", originalMealId)

        // Reorder the two same-name entries ([walnutB, walnutA]) AND edit the new first item's portion (45 g -> 60 g, 300 -> 400 kcal)
        val editedFirstWalnutB = entryJson("w2", day, at(day, 7, 31), "breakfast", "Walnut", 400.0, 10.0, 60.0, foodId = null)
        currentBreakfast = mealJson("breakfast", at(day, 7, 30), editedFirstWalnutB, walnutA)

        val reorderedDay = (FoodAdapter.foodDay(
            FoodDayRequest(1L, "live", 2L, at(day, 21, 0), day, "UTC", at(day, 4, 0), at(day, 23, 0)),
        ) as Result.Ok).value
        assertEquals("Meal identity must survive reordering and editing the first item", originalMealId, reorderedDay.mealIds.first())

        // Resolve MealDetailProjection with implicit item and with same-name "Walnut" route: both must refuse ambiguous history
        val detailImplicit = (FoodAdapter.mealDetail(
            MealDetailRequest(1L, "live", 2L, at(day, 21, 0), day, "UTC", mealId = originalMealId, itemId = null),
        ) as Result.Ok).value
        assertEquals(originalMealId, detailImplicit.mealId)
        assertEquals(listOf("w2", "w1"), detailImplicit.entryIds)
        assertEquals(600.0, detailImplicit.kcal!!, 1e-6)
        assertTrue("ambiguous_item_history" in detailImplicit.missingReasons)
        assertTrue(detailImplicit.historyIds.isEmpty())

        val detailByAmbiguousName = (FoodAdapter.mealDetail(
            MealDetailRequest(1L, "live", 2L, at(day, 21, 0), day, "UTC", mealId = originalMealId, itemId = "Walnut"),
        ) as Result.Ok).value
        assertTrue("ambiguous_item_history" in detailByAmbiguousName.missingReasons)
        assertTrue(detailByAmbiguousName.historyIds.isEmpty())

        val detailByUnkeyedEntry = (FoodAdapter.mealDetail(
            MealDetailRequest(1L, "live", 2L, at(day, 21, 0), day, "UTC", mealId = originalMealId, itemId = "w2"),
        ) as Result.Ok).value
        assertTrue("ambiguous_item_history" in detailByUnkeyedEntry.missingReasons)
        assertTrue(detailByUnkeyedEntry.historyIds.isEmpty())

        // Mount MealDetailPage and confirm explicit ambiguity disclosure with zero guessed history rows
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MealDetailPage(
                        state = MealDetailState(
                            generation = detailImplicit.generation,
                            sourceRevision = detailImplicit.sourceRevision,
                            dayISO = detailImplicit.dayISO,
                            zoneID = detailImplicit.zoneID,
                            source = detailImplicit.source,
                            missingReasons = detailImplicit.missingReasons,
                            mealId = detailImplicit.mealId,
                            title = detailImplicit.title,
                            kcal = detailImplicit.kcal,
                            proteinG = detailImplicit.proteinG,
                            entryIds = detailImplicit.entryIds,
                            historyIds = detailImplicit.historyIds,
                            channels = detailImplicit.channels,
                            capabilities = detailImplicit.capabilities,
                        ),
                        send = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("meal_detail_page").assertExists()
        compose.onNodeWithText("Duplicate items with identical names are not merged automatically.", substring = true).assertExists()
        assertEquals(0, compose.onAllNodesWithText("Logged occurrence", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun distinctItemHistoryFollows14DayOccurrencesInMealDetail() = runBlocking {
        val earlier = "2026-11-30"
        val oldBreakfast = mealJson(
            "breakfast",
            at(earlier, 8, 0),
            entryJson("ob", earlier, at(earlier, 8, 0), "breakfast", "Walnut", 200.0, 5.0, 30.0, foodId = "walnut"),
        )
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> when (JSONObject(argsRaw).optString("day")) {
                    day -> dayJsonWithMeals(day, listOf(breakfastJson, dinnerJson, lunchJson)).toString()
                    earlier -> dayJsonWithMeals(earlier, listOf(oldBreakfast)).toString()
                    else -> """{"day":"empty","meals":[],"totals":{}}"""
                }
                else -> null
            }
        }

        val detail = (FoodAdapter.mealDetail(
            MealDetailRequest(1L, "live", 1L, at(day, 21, 0), day, "UTC", mealId = "meal:2026-12-02:b1+b2", itemId = "b2"),
        ) as Result.Ok).value
        assertTrue(detail.missingReasons.isEmpty())
        assertEquals(listOf("ob"), detail.historyIds)

        val intents = mutableListOf<MealDetailIntent>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MealDetailPage(
                        state = MealDetailState(
                            generation = detail.generation,
                            sourceRevision = detail.sourceRevision,
                            dayISO = detail.dayISO,
                            zoneID = detail.zoneID,
                            source = detail.source,
                            missingReasons = detail.missingReasons,
                            mealId = detail.mealId,
                            title = detail.title,
                            kcal = detail.kcal,
                            proteinG = detail.proteinG,
                            entryIds = detail.entryIds,
                            historyIds = detail.historyIds,
                            channels = detail.channels,
                            capabilities = detail.capabilities,
                        ),
                        send = { intents += it },
                    )
                }
            }
        }
        screenshot(view, "food-item-history")
        compose.onNode(hasContentDescription("399 kcal")).assertExists()
        compose.onNodeWithText("Logged occurrence 1").performScrollTo().performClick()
        assertEquals(PageAction.selectItem, intents.last().action)
        assertEquals("ob", intents.last().entityId)
    }

    @Test
    fun repeatUsesLatestEntryTimeAndTheDisplayedMealGroup() {
        // A group can begin before another meal and have its last entry after it.
        val latest = mealJson(
            "snack", at(day, 12, 55),
            entryJson("s2", day, at(day, 12, 55), "snack", "Greek yoghurt", 150.0, 14.0, 150.0),
            entryJson("s1", day, at(day, 13, 5), "snack", "Berries", 20.0, 0.0, 35.0),
        )
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostGenerationProvider = { 7L }
        FoodAdapter.runtimeCall = { op, _ ->
            if (op == "food.day") dayJsonWithMeals(day, listOf(dinnerJson, latest, breakfastJson)).toString() else null
        }
        val state = runBlocking {
            val query = FoodDayRequest(7L, "live", 1L, at(day, 21, 0), day, "UTC", at(day, 4, 0), at(today, 4, 0))
            presentFoodDay((FoodAdapter.foodDay(query) as Result.Ok).value)
        }
        val group = "meal:$day:s1+s2"
        assertEquals(listOf("meal:$day:b1+b2", group, "meal:$day:d1+d2"), state.mealIds)
        val intents = mutableListOf<FoodDayIntent>()
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(state) { intents += it }
                }
            }
        }
        compose.onNodeWithTag("food_day_repeat_cta").performScrollTo()
            .assert(hasText("Log 170 kcal Greek yoghurt, Berries again")).performClick()
        assertEquals(FoodDayIntent(PageAction.confirm, 7L, day, group, operationId = "repeat:$group"), intents.single())
        val rows = compose.onAllNodes(hasText("Greek yoghurt, Berries") or hasText("Rice, Walnut") or hasText("Skyr, Walnut"))
            .fetchSemanticsNodes()
        assertEquals(listOf("Greek yoghurt, Berries", "Rice, Walnut", "Skyr, Walnut"),
            rows.map { it.config[SemanticsProperties.Text].first().text })
        compose.onNodeWithText("Greek yoghurt, Berries").performScrollTo().performClick()
        assertEquals(FoodDayIntent(PageAction.openMealDetail, 7L, day, group, at(day, 13, 5)), intents.last())
    }

    @Test
    fun repeatKeepsTiesStableAndFollowsTheSelectedFourAmDay() {
        val before = FoodMealSummary("meal:$day:early", "Oats", at(day, 4, 0), 380.0)
        val last = FoodMealSummary("meal:$day:z", "Yoghurt", at(today, 3, 59), 170.0)
        val tied = last.copy(id = "meal:$day:a", title = "Fruit", kcal = 70.0)
        val next = FoodMealSummary("meal:$today:early", "Toast", at(today, 4, 0), 120.0)
        fun selected(iso: String, meals: List<FoodMealSummary>) = FoodDayState(
            generation = 9L, sourceRevision = 3L, dayISO = iso, zoneID = "UTC", source = "core",
            missingReasons = if (iso == day) listOf("past_day") else emptyList(),
            mealIds = meals.map { it.id }, mealTimesSec = meals.map { it.epochSec }, meals = meals,
            energyKcal = meals.sumOf { it.kcal }, proteinG = null, goalKcal = null,
            fedState = emptyList(), traceEpochSec = emptyList(), eatenKcal = emptyList(), burnedKcal = emptyList(),
            complete = false, undoTokens = emptyList(),
        )
        val state = mutableStateOf(selected(day, listOf(before, last, tied)))
        val intents = mutableListOf<FoodDayIntent>()
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(state.value) { intents += it }
                }
            }
        }
        fun repeatMeal(label: String) {
            compose.onNodeWithTag("food_day_repeat_cta").performScrollTo().assert(hasText(label)).performClick()
        }
        repeatMeal("Log 170 kcal Yoghurt again")
        repeatMeal("Log 170 kcal Yoghurt again")
        val request = FoodDayIntent(PageAction.confirm, 9L, day, last.id, operationId = "repeat:${last.id}")
        assertEquals(listOf(request, request), intents)
        compose.runOnIdle { state.value = state.value.copy(undoTokens = listOf("receipt")) }
        compose.onNodeWithText("Undo").performScrollTo().performClick()
        assertEquals(FoodDayIntent(PageAction.undo, 9L, day, "receipt", operationId = "receipt"), intents.last())
        compose.runOnIdle { state.value = selected(today, emptyList()) }
        compose.onNodeWithTag("food_day_repeat_cta").assertDoesNotExist()
        compose.runOnIdle { state.value = selected(today, listOf(next)) }
        repeatMeal("Log 120 kcal Toast again")
        assertEquals(FoodDayIntent(PageAction.confirm, 9L, today, next.id, operationId = "repeat:${next.id}"), intents.last())
        compose.runOnIdle { state.value = state.value.copy(missingReasons = listOf("failed")) }
        compose.onNodeWithTag("food_day_repeat_cta").assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(FoodDayIntent(PageAction.retry, 9L, today), intents.last())
        assertEquals(5, intents.size)
    }

    @Test
    fun loggedDayPageOpensExactMealRowsAndWeeklyWindow() {
        val intents = mutableListOf<FoodDayIntent>()
        val mealRows = listOf(
            FoodMealSummary("meal:2026-12-02:b1+b2", "Breakfast", at(day, 7, 30), 399.0, proteinG = 28.0, slot = "breakfast"),
            FoodMealSummary("meal:2026-12-02:d1+d2", "Dinner", at(day, 13, 0), 608.0, proteinG = 13.0, slot = "dinner"),
            FoodMealSummary("meal:2026-12-02:l1", "Lunch", at(day, 20, 45), 813.0, proteinG = 55.0, slot = "lunch"),
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(
                        state = FoodDayState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = day,
                            zoneID = "UTC",
                            source = "core",
                            missingReasons = emptyList(),
                            mealIds = mealRows.map { it.id },
                            energyKcal = 1820.0,
                            proteinG = 96.0,
                            goalKcal = 2189.0,
                            mealTimesSec = mealRows.map { it.epochSec },
                            fedState = listOf(0.0, 0.45, 0.7),
                            traceEpochSec = listOf(at(day, 6, 0), at(day, 13, 0), at(day, 21, 0)),
                            eatenKcal = listOf(0.0, 1007.0, 1820.0),
                            burnedKcal = listOf(0.0, 1200.0, 2117.0),
                            complete = false,
                            undoTokens = emptyList(),
                            meals = mealRows,
                        ),
                        send = { intents += it },
                    )
                }
            }
        }
        screenshot(view, "food-day-logged")
        compose.onNodeWithTag("food_day_page").assertExists()
        compose.onNode(hasContentDescription("1,820 kcal")).assertExists()
        compose.onNodeWithText("Target 2,189 kcal").assertExists()
        compose.onNodeWithText("2,117").assertExists()
        compose.onNodeWithText("Net −297 kcal est.").assertExists()
        assertEquals(0, compose.onAllNodesWithText("+ Add").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("2026-", substring = true).fetchSemanticsNodes().size)

        compose.onNodeWithText("Breakfast").performScrollTo().performClick()
        assertEquals(PageAction.openMealDetail, intents.last().action)
        assertEquals("meal:2026-12-02:b1+b2", intents.last().entityId)

        compose.onNodeWithText("Dinner").performScrollTo().performClick()
        assertEquals("meal:2026-12-02:d1+d2", intents.last().entityId)

        compose.onNodeWithText("Lunch").performScrollTo().performClick()
        assertEquals("meal:2026-12-02:l1", intents.last().entityId)

        compose.onNodeWithText("7 days").performScrollTo().performClick()
        assertEquals(PageAction.selectWindow, intents.last().action)
        assertEquals("week", intents.last().entityId)
    }

    @Test
    fun withThePhoneOnTwelveHourFoodClocksStay24Hour() {
        val app = RuntimeEnvironment.getApplication()
        Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
        assertEquals("the phone is on the 12-hour clock", false, DateFormat.is24HourFormat(app))

        val lunchRow = FoodMealSummary("meal:2026-12-02:l1", "Lunch", at(day, 20, 45), 813.0, proteinG = 55.0, slot = "lunch")
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(
                        state = FoodDayState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = day,
                            zoneID = "UTC",
                            source = "core",
                            missingReasons = emptyList(),
                            mealIds = listOf(lunchRow.id),
                            energyKcal = 813.0,
                            proteinG = 55.0,
                            goalKcal = 2189.0,
                            mealTimesSec = listOf(lunchRow.epochSec),
                            fedState = listOf(0.5),
                            traceEpochSec = listOf(at(day, 6, 0), at(day, 21, 0)),
                            eatenKcal = listOf(0.0, 813.0),
                            burnedKcal = listOf(0.0, 2117.0),
                            complete = false,
                            undoTokens = emptyList(),
                            meals = listOf(lunchRow),
                        ),
                        send = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            "meal subtitle prints 20:45 in 24-hour clock",
            compose.onAllNodesWithText("20:45", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertEquals(
            "no Food clock reads 8:45 PM",
            0,
            compose.onAllNodesWithText("8:45", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size,
        )
    }

    @Test
    fun personWhoLogsNothingSeesBurnAndHonestEmptyStateWithoutLegacyPrompts() {
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoodDayPage(
                        state = FoodDayState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = day,
                            zoneID = "UTC",
                            source = "core",
                            missingReasons = listOf("no_meals"),
                            mealIds = listOf("meal:2026-12-02:ghost"),
                            energyKcal = null,
                            proteinG = null,
                            goalKcal = null,
                            mealTimesSec = listOf(at(day, 12, 0)),
                            fedState = listOf(null, null),
                            traceEpochSec = listOf(at(day, 6, 0), at(day, 21, 0)),
                            eatenKcal = listOf(null, null),
                            burnedKcal = listOf(0.0, 2117.0),
                            complete = false,
                            undoTokens = emptyList(),
                            meals = emptyList(),
                        ),
                        send = {},
                    )
                }
            }
        }
        screenshot(view, "food-day-strap-only")
        compose.onNode(hasContentDescription("Not logged")).assertExists()
        compose.onNodeWithText("2,117").assertExists()
        assertEquals(
            "FoodDayPage must never render numbered zero-kcal placeholder meals when state.meals is empty",
            0,
            compose.onAllNodesWithText("Meal 1", substring = true).fetchSemanticsNodes().size,
        )
        for (legacyPrompt in listOf("+ Add", "Log Meal", "SEVEN-DAY ADHERENCE", "MACROS · EATEN / TARGET", "dose")) {
            assertEquals(legacyPrompt, 0, compose.onAllNodesWithText(legacyPrompt, substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        }
    }
}
