package com.noop.ui.goose


import com.noop.ui.latestWeightKg
import com.noop.ui.nutrition.*

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.noop.core.CoreFood
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoodDayScreenTest {
    @get:Rule val compose = createComposeRule()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }
    private val zone = ZoneOffset.UTC
    private val day = "2026-12-02"
    private fun at(day: String, hh: Int, mm: Int) = LocalDate.parse(day).atTime(hh, mm).toEpochSecond(zone)

    private fun entry(id: String, day: String, at: Long, meal: String, name: String, kcal: Double, protein: Double, grams: Double, foodId: String? = name.lowercase()) =
        CoreFood.Entry(id, at, day, meal, foodId, name, null, grams, null,
            mapOf("energy_kcal" to kcal, "protein_g" to protein), null, "synthetic", null)

    private fun meal(kind: String, start: Long, vararg entries: CoreFood.Entry) = CoreFood.Meal(kind, start, entries.toList(),
        mapOf("energy_kcal" to entries.sumOf { it.totals["energy_kcal"]!! }, "protein_g" to entries.sumOf { it.totals["protein_g"]!! }))

    // Breakfast and dinner deliberately share an ingredient and lunch is last, so a wrong lookup opens the wrong one.
    private val breakfast = meal("breakfast", at(day, 7, 30),
        entry("b1", day, at(day, 7, 30), "breakfast", "Skyr", 160.0, 22.0, 200.0),
        entry("b2", day, at(day, 7, 31), "breakfast", "Walnut", 239.0, 6.0, 36.0))
    private val dinner = meal("dinner", at(day, 13, 0),
        entry("d1", day, at(day, 13, 0), "dinner", "Rice", 350.0, 7.0, 270.0),
        entry("d2", day, at(day, 13, 1), "dinner", "Walnut", 258.0, 6.0, 39.0))
    private val lunch = meal("lunch", at(day, 20, 45),
        entry("l1", day, at(day, 20, 45), "lunch", "Pasta", 813.0, 55.0, 300.0))
    private val meals = listOf(dinner, lunch, breakfast)

    private fun snapshot(meals: List<CoreFood.Meal>, loggedDays: Int, target: Double? = 2189.0) = FoodEnergySnapshot(
        dayKey = day, todayKey = "2026-12-03",
        foodDay = CoreFood.Day(day, meals, emptyMap(), null, null),
        summary = NutritionDaySummary(day, meals.sumOf(::mealKcal), meals.sumOf(::mealProtein), 171.0, 83.0, null, null,
            emptyList(), null),
        week = CoreFood.Week((0L..6L).map { back ->
            val d = LocalDate.parse(day).minusDays(6 - back).toString()
            CoreFood.WeekDay(d, if (back < loggedDays) mapOf("energy_kcal" to 1800.0 + back * 50) else emptyMap())
        }, loggedDays, null),
        goals = null, dietPlanDay = null, dayComplete = false, sentence = emptyList(), energyDetail = null,
        energyPlan = null, bodySnapshot = null, unifiedDayProfile = null, targetKcal = target,
        targetProteinG = 137.0, targetCarbsG = 246.0, targetFatG = 73.0, mgBurnKcal = 2117.0, latestWeightKg = null,
    )

    private fun screenshot(view: View, name: String) {
        val directory = System.getenv("NOOP_FOOD_PROOF_DIR") ?: return
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun stepsAccumulateInTimeOrderAndTheReadoutDefaultsToTheHeadlineInstant() {
        val steps = foodDaySteps(meals)
        assertEquals(listOf("breakfast", "dinner", "lunch"), steps.map { it.meal.kind })
        assertEquals(listOf(399.0, 1007.0, 1820.0), steps.map { it.cumulative })
        assertNull(foodStepAt(steps, at(day, 7, 0)))
        assertEquals("dinner", foodStepAt(steps, at(day, 15, 0))!!.meal.kind)
    }

    @Test fun equilibriumFieldTakesOnlyTheRealDayTotals() {
        assertEquals(FoodFluxTotals(1979.0, 2302.0, isProjectedBurn = true), foodFluxTotals(1979.0, 2302.0, true, burnOnly = false))
        // Nothing eaten yet but a real burn: the field shows a zero intake, never an invented one.
        assertEquals(FoodFluxTotals(0.0, 2117.0, isProjectedBurn = false), foodFluxTotals(null, 2117.0, false, burnOnly = false))
        // No burn total, or a burn-only day: no equilibrium to draw.
        assertNull(foodFluxTotals(1820.0, null, false, burnOnly = false))
        assertNull(foodFluxTotals(1820.0, 0.0, false, burnOnly = false))
        assertNull(foodFluxTotals(null, 2117.0, false, burnOnly = true))
    }

    @Test fun mealKeysSurviveAnEditedFirstItemAndRefuseAmbiguousTies() {
        val key = foodMealKey(breakfast)
        val edited = breakfast.copy(entries = listOf(breakfast.entries[1]))
        assertEquals(edited, findFoodMeal(listOf(edited, dinner), key))
        val twin = meal("breakfast", breakfast.start, entry("t1", day, breakfast.start, "breakfast", "Egg", 70.0, 6.0, 50.0))
        assertNull("Two same-kind meals at the same time cannot be told apart once the first item changed",
            findFoodMeal(listOf(edited, twin), key))
        assertEquals(twin, findFoodMeal(listOf(breakfast, twin), foodMealKey(twin)))
        assertEquals(FoodFrame(day, key, "id:walnut"), FoodFrame.decode(FoodFrame(day, key, "id:walnut").encode()))
    }

    @Test fun historiesFollowTheMealKindAndTheExactItem() {
        val earlier = "2026-11-30"
        val oldBreakfast = meal("breakfast", at(earlier, 8, 0), entry("ob", earlier, at(earlier, 8, 0), "breakfast", "Walnut", 200.0, 5.0, 30.0))
        val oldLunch = meal("lunch", at(earlier, 12, 0), entry("ol", earlier, at(earlier, 12, 0), "lunch", "Skyr", 160.0, 22.0, 200.0))
        val days = listOf(CoreFood.Day(day, meals, emptyMap(), null, null), CoreFood.Day(earlier, listOf(oldBreakfast, oldLunch), emptyMap(), null, null))
        assertEquals(listOf(breakfast, oldBreakfast), everyMealOfKind(days, "breakfast").map { it.meal })
        assertEquals(listOf(dinner), everyMealOfKind(days, "dinner").map { it.meal })
        val walnut = everyItemOccurrence(days, foodItemKey(dinner.entries[1]))
        assertEquals(listOf("d2", "b2", "ob"), walnut.map { it.entry.id })
        assertEquals(listOf(dinner, breakfast, oldBreakfast), walnut.map { it.meal })
    }

    @Test fun populatedFoodDiary() {
        val diary = GooseRealisticFixture
        val date = diary.selected.toString()
        val food = diary.foodDays.single { it.day == date }
        val week = diary.foodDays.map { CoreFood.WeekDay(it.day, it.totals) }
        val snap = snapshot(food.meals, loggedDays = 7).copy(dayKey = date, todayKey = diary.today.toString(),
            foodDay = food, week = CoreFood.Week(week, 7, null))
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                FoodLogTabView(snap, zone, onSelectDay = {}, onSegment = {}, onOpenMeal = {},
                    onToggleDayComplete = {}, onOpenCapture = {}, onOpenFoodSettings = {})
            }
        }
        compose.onNodeWithText(formatFoodKcal(food.totals.getValue("energy_kcal"))).assertExists()
        screenshot(view, "food-day-full")
    }

    @Test fun loggedDayHasOneMajorAndMealRowsOpenTheirOwnMeal() {
        var opened: CoreFood.Meal? = null
        var segment: FoodEnergySegment? = null
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                FoodLogTabView(snapshot(meals, loggedDays = 6), zone, onSelectDay = {}, onSegment = { segment = it },
                    onOpenMeal = { opened = it }, onToggleDayComplete = {}, onOpenCapture = {}, onOpenFoodSettings = {})
            }
        }
        screenshot(view, "food-day-logged")
        compose.onNodeWithText("1,820").assertExists()
        // The major is the r206 equilibrium field, placed by the two real day totals only (1,820 in, 2,117 out):
        // no meal-time step chart and no synthetic burn ramp on the Log; timed series live on the Energy tab.
        assertEquals(0, compose.onAllNodesWithTag(FOOD_DAY_CHART_TAG).fetchSemanticsNodes().size)
        compose.onNode(hasContentDescription("Energy balance \u2212297 kcal, 46 percent eaten to 54 percent burned", substring = true)).assertExists()
        compose.onNodeWithText("in 1,820 logged · out 2,117 strap · 46\u00A0:\u00A054").assertExists()
        compose.onNodeWithText("369 left of 2,189").assertExists()
        assertEquals(0, compose.onAllNodesWithText("2026-", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("— AVG", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("20:45 Lunch 813 kcal · 55 g protein · day\u00A01,820").assertExists()
        compose.onNodeWithText("Breakfast").performScrollTo().performClick()
        assertEquals(breakfast, opened)
        compose.onNodeWithText("Dinner").performScrollTo().performClick()
        assertEquals(dinner, opened)
        compose.onNodeWithText("Energy").performScrollTo().performClick()
        assertEquals(FoodEnergySegment.ENERGY, segment)
        compose.onNodeWithText("Open ›").performScrollTo().performClick()
        assertEquals(lunch, opened)
        compose.onNodeWithText("SEVEN-DAY ADHERENCE · 6 OF 7").performScrollTo()
        compose.onNodeWithText("Week ›").assertExists()
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
        val extent = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("Food day must fit in two screens", extent <= scroll.boundsInRoot.height)
    }

    @Test fun personWhoLogsNothingSeesBurnAloneAndNoPrompt() {
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                FoodLogTabView(snapshot(emptyList(), loggedDays = 0), zone, onSelectDay = {}, onSegment = {},
                    onOpenMeal = {}, onToggleDayComplete = {}, onOpenCapture = {}, onOpenFoodSettings = {})
            }
        }
        screenshot(view, "food-day-strap-only")
        compose.onNodeWithText("kcal burned").assertExists()
        assertEquals(0, compose.onAllNodesWithText("meals", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        for (prompt in listOf("+ Add", "Log Meal", "Day completely logged", "SEVEN-DAY ADHERENCE", "MACROS · EATEN / TARGET", "Open ›")) {
            assertEquals(prompt, 0, compose.onAllNodesWithText(prompt, substring = true).fetchSemanticsNodes().size)
        }
        assertEquals(0, compose.onAllNodesWithText("dose", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
    }

    @Test fun mealHistoryMarksThisMealAndOpensAnotherDatedMeal() {
        val earlier = "2026-11-30"
        val oldBreakfast = meal("breakfast", at(earlier, 8, 0), entry("ob", earlier, at(earlier, 8, 0), "breakfast", "Walnut", 200.0, 5.0, 30.0))
        val history = everyMealOfKind(listOf(CoreFood.Day(day, meals, emptyMap(), null, null),
            CoreFood.Day(earlier, listOf(oldBreakfast), emptyMap(), null, null)), "breakfast")
        var opened: FoodMealOccurrence? = null
        var item: FoodItemOccurrence? = null
        var showItem by mutableStateOf(false)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column {
                    if (!showItem) {
                        FoodMealHistoryList(history, foodMealKey(breakfast), day, "2026-12-03", zone, "Breakfast") { opened = it }
                    } else {
                        FoodItemHistoryContent("Walnut", everyItemOccurrence(listOf(CoreFood.Day(day, meals, emptyMap(), null, null),
                            CoreFood.Day(earlier, listOf(oldBreakfast), emptyMap(), null, null)), "id:walnut"), "b2", "2026-12-03", zone) { item = it }
                    }
                }
            }
        }
        compose.onNodeWithText("Wed, Dec 2 · 07:30").performClick()
        assertNull("This meal is marked, not reopened", opened)
        compose.onNodeWithText("Mon, Nov 30 · 08:00").performClick()
        assertEquals(earlier, opened!!.day)
        assertEquals(oldBreakfast, opened!!.meal)
        showItem = true
        screenshot(view, "food-item-history")
        compose.onNodeWithText("Wed, Dec 2 · 13:01").performClick()
        assertEquals(dinner, item!!.meal)
    }
}
