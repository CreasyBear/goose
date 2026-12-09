package com.noop.ui.goose


import com.noop.ui.latestWeightKg
import com.noop.ui.nutrition.*

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.noop.core.CoreBody
import com.noop.core.CoreEnergyDetail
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

// Synthetic fixtures only. The week of Mon 30 Nov – Sun 6 Dec 2026 is opened on Thu 3 Dec, so Fri–Sun are still to come.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoodWeekEnergyPlanTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.parse("2026-12-03")
    private val monday = LocalDate.parse("2026-11-30")

    private fun foodDay(day: String, kcal: Double, protein: Double): CoreFood.Day {
        val at = LocalDate.parse(day).atTime(12, 0).toEpochSecond(zone)
        val entry = CoreFood.Entry("e-$day", at, day, "lunch", "rice", "Rice", null, 200.0, null,
            mapOf("energy_kcal" to kcal, "protein_g" to protein), null, "synthetic", null)
        return CoreFood.Day(day, listOf(CoreFood.Meal("lunch", at, listOf(entry), entry.totals)), entry.totals, null, null)
    }

    private val burns = mapOf("2026-11-30" to 2240.0, "2026-12-01" to 2305.0, "2026-12-02" to 2117.0, "2026-12-03" to 1400.0)
    private val loggedDays = mapOf(
        "2026-11-30" to foodDay("2026-11-30", 2100.0, 150.0),
        "2026-12-01" to null,
        "2026-12-02" to foodDay("2026-12-02", 1900.0, 120.0),
        "2026-12-03" to foodDay("2026-12-03", 1600.0, 140.0),
    )

    private fun week(days: Map<String, CoreFood.Day?>) = buildFoodWeek(monday, today, days, burns, 2189.0, 137.0, zone)

    private fun screenshot(view: View, name: String) {
        val directory = System.getenv("NOOP_FOOD_PROOF_DIR") ?: return
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun assertFitsTwoScreens() {
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
        val extent = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("Page must fit in two screens", extent <= scroll.boundsInRoot.height)
    }

    @Test fun weekRunsMondayToSundayAndReadsEachDaysProteinGap() {
        assertEquals(monday, foodWeekMonday(LocalDate.parse("2026-12-06")))
        assertEquals(monday, foodWeekMonday(monday))
        assertEquals("Mon, Nov 30 – Sun, Dec 6", foodWeekSubtitle(monday))
        val model = week(loggedDays)
        assertEquals(7, model.days.size)
        assertEquals(listOf(false, false, false, false, true, true, true), model.days.map { it.future })
        assertEquals(listOf(2100.0, null, 1900.0, 1600.0), model.days.take(4).map { it.eatenKcal })
        assertEquals(1866.67, model.meanEaten!!, 0.01)
        assertEquals("Wed, Dec 2 · eaten 1,900 kcal · protein 120 g, 17 g under target · burned 2,117", foodWeekReadout(model.days[2], model))
        assertEquals("Sat, Dec 5 · still to come", foodWeekReadout(model.days[5], model))
        assertEquals(FoodFrame("2026-12-03", week = true), FoodFrame.decode(FoodFrame("2026-12-03", week = true).encode()))
        assertEquals(FoodFrame("2026-12-03", "lunch@1#x"), FoodFrame.decode(FoodFrame("2026-12-03", "lunch@1#x").encode()))
    }

    @Test fun weekPageHasOneMajorAndEachDayOpensItsOwnDate() {
        val opened = mutableListOf<String>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodWeekBody(week(loggedDays), monday, onOpenDay = { opened += it }) }
        }
        screenshot(view, "food-week-logged")
        compose.onNodeWithText("1,867").assertExists()
        compose.onNodeWithText("target 2,189").assertExists()
        compose.onNodeWithText("Thu, Dec 3 · eaten 1,600 kcal · protein 140 g, 3 g over target · burned 1,400").assertExists()
        compose.onNodeWithText("Open day ›").performClick()
        assertEquals("2026-12-03", opened.last())
        // Tap Monday's column on the chart: the readout moves to Monday and its door opens Monday. The column starts
        // after the protein axis's tick labels, which take the chart's left gutter.
        compose.onNodeWithTag(FOOD_WEEK_CHART_TAG).performTouchInput { click(Offset(width * 0.15f, height * 0.5f)) }
        compose.onNodeWithText("Mon, Nov 30 · eaten 2,100 kcal · protein 150 g, 13 g over target · burned 2,240").assertExists()
        compose.onNodeWithText("Tue, Dec 1").performScrollTo().performClick()
        assertEquals("2026-12-01", opened.last())
        compose.onNodeWithText("3 OF 4 LOGGED").assertExists()
        assertEquals("Future days have no row", 0, compose.onAllNodesWithText("Sat, Dec 5").fetchSemanticsNodes().size)
        assertFitsTwoScreens()
    }

    @Test fun burnOnlyWeekShowsBurnAndAsksNothing() {
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodWeekBody(week(emptyMap()), monday, onOpenDay = {}) }
        }
        screenshot(view, "food-week-strap-only")
        compose.onNodeWithText("kcal/day burned").assertExists()
        for (word in listOf("eaten", "protein", "logged", "target", "+ ADD", "nothing logged")) {
            assertEquals(word, 0, compose.onAllNodesWithText(word, substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        }
    }

    private fun summary(day: String, total: Double?, basal: Double? = total?.times(0.7)) = CoreEnergyDetail.Summary(
        day, total, total?.let { t -> basal?.let { t - it } }, basal, null, null, null, null, "strap", "MG heart rate", "measured", "measured",
        "Strap heart rate · basal from profile")

    private fun detail(intake: Map<String, Double>) = CoreEnergyDetail.Detail(
        today = "2026-12-03", day = "2026-12-02",
        summaries = burns.map { (d, t) -> summary(d, t) }, selected = summary("2026-12-02", 2117.0), points = emptyList(),
        bands = emptyList(), trainingKcal = null, movementKcal = null, comparison = "7d", comparisonPoints = emptyList(),
        comparisonCaption = null, comparisonUnavailable = null, intake = intake, usualTotal = 2212.0,
    )

    @Test fun energyMajorCarriesTheThirtyDayChartAndOpensTheReadoutDay() {
        val opened = mutableListOf<String>()
        var segment: FoodEnergySegment? = null
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                FoodEnergyMajor(detail(mapOf("2026-12-02" to 1900.0, "2026-11-30" to 2100.0)), null, "2026-12-02", 1900.0,
                    FoodEnergySegment.ENERGY, { segment = it }, onSelectDay = {}, onOpenDay = { opened += it })
            }
        }
        screenshot(view, "food-energy-major")
        compose.onNodeWithText("2,117").assertExists()
        compose.onNodeWithText("usual 2,212").assertExists()
        compose.onNodeWithText(com.noop.ui.designsystem.keepClausesWhole("eaten 1,900 · 217 under burn")).assertExists()
        compose.onNodeWithText("EATEN").assertExists()
        compose.onNodeWithText("Dec 2 · burned 2,117 kcal · eaten 1,900").assertExists()
        compose.onNodeWithText("Open day ›").performClick()
        assertEquals("2026-12-02", opened.single())
        compose.onNodeWithText("Plan").performClick()
        assertEquals(FoodEnergySegment.PLAN, segment)
    }

    @Test fun energyMajorForAPersonWhoLogsNothingShowsBurnOnly() {
        compose.setContent {
            GooseTheme {
                FoodEnergyMajor(detail(emptyMap()), null, "2026-12-02", null, FoodEnergySegment.ENERGY, {}, onSelectDay = {}, onOpenDay = {})
            }
        }
        compose.onNodeWithText("2,117").assertExists()
        for (word in listOf("eaten", "meal", "logged")) {
            assertEquals(word, 0, compose.onAllNodesWithText(word, substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        }
        assertNull(energyBalanceContext(null, 2117.0))
        assertNull(energyBalanceContext(0.0, 2117.0))
    }

    @Test fun planHeadlineLastMarkAndReadoutReadTheSameWeighIn() {
        val reading = { day: String, kg: Double, at: Long -> CoreBody.Reading(day, kg, "scale", "w$day$at", at) }
        val body = CoreBody.Snapshot(
            // The smoothed series ends lower than the last weigh-in: the Plan major must not mix them.
            weight = listOf(CoreBody.Reading("2026-12-03", 81.0, "trend", null)),
            weighIns = listOf(reading("2026-11-01", 83.4, 1L), reading("2026-12-03", 81.6, 1L), reading("2026-12-03", 82.1, 2L),
                reading("2026-11-20", 82.6, 1L)),
            bodyFat = emptyList(), height = null, measured = emptyList(), unmeasured = emptyList(), changes = emptyList(),
            weightChangeKg = null, navyEstimate = null, navyMissing = emptyList(),
        )
        assertEquals(listOf("2026-11-01" to 83.4, "2026-11-20" to 82.6, "2026-12-03" to 82.1), planWeighIns(body, "2026-12-03").map { it.day to it.kg })
        val snap = FoodEnergySnapshot(
            dayKey = "2026-12-03", todayKey = "2026-12-03", foodDay = null,
            summary = NutritionDaySummary("2026-12-03", 0.0, 0.0, 0.0, 0.0, null, null, emptyList(), null),
            week = null, goals = null, dietPlanDay = null, dayComplete = false, sentence = emptyList(), energyDetail = null,
            energyPlan = null, bodySnapshot = body, unifiedDayProfile = null, targetKcal = null, targetProteinG = null,
            targetCarbsG = null, targetFatG = null, mgBurnKcal = null, latestWeightKg = 82.1,
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodPlanMajor(snap, FoodEnergySegment.PLAN) {} }
        }
        screenshot(view, "food-plan-major")
        compose.onNodeWithText("82.1").assertExists()
        compose.onNodeWithText("Dec 3 · 82.1 kg · weigh-in").assertExists()
        compose.onNodeWithText("no plan").assertExists()
        compose.onNodeWithTag(PLAN_WEIGHT_CHART_TAG).performTouchInput { click(Offset(2f, height * 0.5f)) }
        compose.onNodeWithText("Nov 1 · 83.4 kg · weigh-in").assertExists()
    }

    @Test fun noWeighInsSaysSoOnceInOneRowBelowTheQuality() {
        val snap = FoodEnergySnapshot(
            dayKey = "2026-12-03", todayKey = "2026-12-03", foodDay = null,
            summary = NutritionDaySummary("2026-12-03", 0.0, 0.0, 0.0, 0.0, null, null, emptyList(), null),
            week = null, goals = null, dietPlanDay = null, dayComplete = false, sentence = emptyList(), energyDetail = null,
            energyPlan = null, bodySnapshot = null, unifiedDayProfile = null, targetKcal = null, targetProteinG = null,
            targetCarbsG = null, targetFatG = null, mgBurnKcal = null, latestWeightKg = null,
        )
        compose.setContent { GooseTheme { Column { FoodPlanMajor(snap, FoodEnergySegment.PLAN) {}; PlanNoWeighInsItem(snap) } } }
        assertEquals(1, compose.onAllNodesWithText("No weigh-ins").fetchSemanticsNodes().size)
    }

    // Screenshot fixtures: a realistic synthetic past week (every day logged, plausible day-to-day variation), 30 days of
    // strap burn with intake on most days, and 28 weigh-ins drifting down over 90 days.
    private val fullMonday = LocalDate.parse("2026-11-23")
    private val fullEaten = listOf(2240.0, 1985.0, 2410.0, 2105.0, 2630.0, 2890.0, 1870.0)
    private val fullProtein = listOf(148.0, 126.0, 161.0, 139.0, 118.0, 104.0, 133.0)
    private val fullBurn = listOf(2380.0, 2295.0, 2655.0, 2210.0, 2470.0, 2905.0, 2140.0)

    @Test fun screenshotsWithRealisticData() {
        val days = (0..6).associate { i ->
            val key = fullMonday.plusDays(i.toLong()).toString()
            key to foodDay(key, fullEaten[i], fullProtein[i])
        }
        val burnMap = (0..6).associate { fullMonday.plusDays(it.toLong()).toString() to fullBurn[it] }
        val model = buildFoodWeek(fullMonday, today, days, burnMap, 2350.0, 140.0, zone)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodWeekBody(model, fullMonday, {}, zone) }
        }
        screenshot(view, "food-week-full")
        compose.onNodeWithText("2,304").assertExists()
    }

    @Test fun screenshotStrapOnlyWeek() {
        val burnMap = (0..6).associate { fullMonday.plusDays(it.toLong()).toString() to fullBurn[it] }
        val strapOnly = buildFoodWeek(fullMonday, today, emptyMap(), burnMap, 2350.0, 140.0, zone)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodWeekBody(strapOnly, fullMonday, {}, zone) }
        }
        screenshot(view, "food-week-strap-only-full")
        compose.onNodeWithText("kcal/day burned").assertExists()
    }

    private fun thirtyDays(): Triple<CoreEnergyDetail.Detail, CoreBody.Snapshot, Map<String, Double>> {
        val start = LocalDate.parse("2026-11-04")
        val burn = (0..29).associate { i ->
            val d = start.plusDays(i.toLong()).toString()
            d to 2180.0 + 260.0 * kotlin.math.sin(i * 0.9) + (if (i % 7 == 5) 420.0 else 0.0) + (i % 3) * 35.0
        }
        val intake = burn.filterKeys { it.takeLast(2).toInt() % 6 != 0 }.mapValues { (_, b) -> b - 180.0 + (b.toInt() % 7) * 55.0 }
        val sel = "2026-12-02"
        val det = CoreEnergyDetail.Detail(
            today = "2026-12-03", day = sel, summaries = burn.map { (d, t) -> summary(d, t) }, selected = summary(sel, burn[sel]),
            points = emptyList(), bands = emptyList(), trainingKcal = null, movementKcal = null, comparison = "7d",
            comparisonPoints = emptyList(), comparisonCaption = null, comparisonUnavailable = null, intake = intake, usualTotal = 2240.0,
        )
        val reading = { day: String, kg: Double -> CoreBody.Reading(day, kg, "scale", "w$day", 1L) }
        val body = CoreBody.Snapshot(
            weight = emptyList(),
            weighIns = (0..27).map { i -> val d = start.plusDays(i.toLong()); reading(d.toString(), 83.4 - i * 0.05 + (i % 4) * 0.15) },
            bodyFat = emptyList(), height = null, measured = emptyList(), unmeasured = emptyList(), changes = emptyList(),
            weightChangeKg = null, navyEstimate = null, navyMissing = emptyList(),
        )
        return Triple(det, body, intake)
    }

    @Test fun energyScreenshotWithThirtyRealisticDays() {
        val (det, body, intake) = thirtyDays()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodEnergyMajor(det, body, det.day, intake[det.day], FoodEnergySegment.ENERGY, {}, onSelectDay = {}, onOpenDay = {}) }
        }
        screenshot(view, "food-energy-30d")
    }

    @Test fun energyScreenshotStrapOnly() {
        val (det, _, _) = thirtyDays()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodEnergyMajor(det.copy(intake = emptyMap()), null, det.day, null, FoodEnergySegment.ENERGY, {}, onSelectDay = {}, onOpenDay = {}) }
        }
        screenshot(view, "food-energy-strap-only")
        assertEquals(0, compose.onAllNodesWithText("eaten", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
    }

    @Test fun planScreenshotWithTwentyEightWeighIns() {
        val (_, body, _) = thirtyDays()
        val snap = FoodEnergySnapshot(
            dayKey = "2026-12-03", todayKey = "2026-12-03", foodDay = null,
            summary = NutritionDaySummary("2026-12-03", 0.0, 0.0, 0.0, 0.0, null, null, emptyList(), null),
            week = null, goals = null, dietPlanDay = null, dayComplete = false, sentence = emptyList(), energyDetail = null,
            energyPlan = null, bodySnapshot = body, unifiedDayProfile = null, targetKcal = 2350.0, targetProteinG = 140.0,
            targetCarbsG = null, targetFatG = null, mgBurnKcal = null, latestWeightKg = null,
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme { FoodPlanMajor(snap, FoodEnergySegment.PLAN) {} }
        }
        screenshot(view, "food-plan-90d")
        compose.onNodeWithText("Scale weigh-ins · 28 in 90 days").assertExists()
    }

    @Test fun dayChartUsesTheRealCivilDayAndNamesUntimedIntake() {
        // The day chart reads the clock the last nutrition screen bound; pin 24 h so the result never depends on test order.
        val bound = com.noop.ui.nutrition.NutritionClock.formats
        com.noop.ui.nutrition.NutritionClock.formats = com.noop.ui.designsystem.GooseDateFormats(is24Hour = true, locale = java.util.Locale.US)
        try { civilDayChecks() } finally { com.noop.ui.nutrition.NutritionClock.formats = bound }
    }

    private fun civilDayChecks() {
        val london = java.time.ZoneId.of("Europe/London")
        val dstDay = "2026-03-29" // clocks go forward: a 23-hour day
        val noon = LocalDate.parse(dstDay).atTime(12, 0).atZone(london).toEpochSecond()
        val entry = CoreFood.Entry("n1", noon, dstDay, "lunch", "rice", "Rice", null, 200.0, null,
            mapOf("energy_kcal" to 600.0, "protein_g" to 20.0), null, "synthetic", null)
        val lunch = CoreFood.Meal("lunch", noon, listOf(entry), entry.totals)
        val model = FoodDayMajorModel(dstDay, foodDaySteps(listOf(lunch)), 900.0, 2000.0, 2100.0, null, null, 0L, 300.0)
        val series = foodDaySeries(model, london)
        assertEquals(11.0 / 23.0, series.markers.single().fraction, 1e-6)
        assertEquals(11.0 / 23.0, series.xTicks.first { it.label == "12:00" }.fraction, 1e-6)
        assertEquals("12:00 Lunch 600 kcal · 20 g protein · day\u00A0600 + 300 untimed",
            foodDayReadout(model, model.steps.last(), london))
        val importedOnly = FoodDayMajorModel(dstDay, emptyList(), 800.0, 2000.0, 2100.0, null, null, 0L, 800.0)
        assertEquals("800 kcal imported without a time", foodDayReadout(importedOnly, null, london))
    }

    @Test fun anItemFrameOpensTheExactServingTapped() {
        val at = 1_700_000_000L
        fun e(id: String) = CoreFood.Entry(id, at, "2026-12-02", "lunch", "walnut", "Walnut", null, 30.0, null,
            mapOf("energy_kcal" to 200.0), null, "synthetic", null)
        val entries = listOf(e("first"), e("second"))
        val frame = foodFrameItem(entries[1])
        assertEquals("second", foodFrameEntry(entries, frame)!!.id)
        assertEquals(foodItemKey(entries[0]), foodFrameItemKey(frame))
        assertEquals(FoodFrame("2026-12-02", "m", frame), FoodFrame.decode(FoodFrame("2026-12-02", "m", frame).encode()))
        assertEquals("12 SINCE AUG 6", foodHistoryCountLabel(12, "2026-12-03"))
    }

    @Test fun checkerRoundTwoBehaviour() {
        // N2: a weigh-in older than 90 days is not on the 90-day chart.
        val reading = { day: String, kg: Double -> CoreBody.Reading(day, kg, "scale", "w$day", 1L) }
        val body = CoreBody.Snapshot(weight = emptyList(), weighIns = listOf(reading("2026-01-10", 90.0), reading("2026-11-20", 82.6)),
            bodyFat = emptyList(), height = null, measured = emptyList(), unmeasured = emptyList(), changes = emptyList(),
            weightChangeKg = null, navyEstimate = null, navyMissing = emptyList())
        assertEquals(listOf("2026-11-20"), planWeighIns(body, "2026-12-03").map { it.day })
        // N4: two servings on one day are one point.
        assertEquals(listOf("2026-11-30" to 300.0, "2026-12-01" to 50.0),
            foodHistoryDays(listOf("2026-12-01" to 50.0, "2026-11-30" to 100.0, "2026-11-30" to 200.0)))
        assertEquals("Mon, Nov 30 · 2 servings · 300 kcal", foodItemReadout("2026-11-30", 2, 300.0, "2026-12-03"))
        // N9: a day older than the burn read says so instead of claiming no burn.
        val old = buildFoodWeek(LocalDate.parse("2026-10-05"), today, emptyMap(), burns, 2189.0, 137.0, zone)
        assertTrue(old.days.all { it.burnUnread })
        assertTrue(foodWeekReadout(old.days[0], old).endsWith("burn not read this far back"))
        // N6: a logged day carries burn as a second reference.
        val model = FoodDayMajorModel("2026-12-02", emptyList(), 0.0, 2000.0, 2117.0, null, null, 0L, 400.0)
        assertEquals("BURNED 2,117", foodDaySeries(model, zone).baselineBand!!.label)
    }
}
