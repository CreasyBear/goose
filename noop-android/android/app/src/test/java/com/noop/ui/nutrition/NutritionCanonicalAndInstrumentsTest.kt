package com.noop.ui.nutrition

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.goose.GooseDarkTokens
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class NutritionCanonicalAndInstrumentsTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneOffset.UTC
    private val today = "2026-12-03"
    private val yesterday = "2026-12-02"

    private fun entry(
        id: String,
        day: String,
        hh: Int,
        mm: Int,
        meal: String,
        kcal: Double,
        protein: Double,
        fiber: Double,
    ): CoreFood.Entry {
        val ts = LocalDate.parse(day).atTime(hh, mm).toEpochSecond(zone)
        return CoreFood.Entry(
            id = id,
            loggedAt = ts,
            day = day,
            meal = meal,
            foodId = id,
            name = "Food $id",
            brand = null,
            grams = 200.0,
            portionLabel = null,
            totals = mapOf("energy_kcal" to kcal, "protein_g" to protein, "fiber_g" to fiber),
            per100g = null,
            origin = "search",
            healthId = null,
        )
    }

    @Test
    fun singleCanonicalProducerParityAcrossLogEnergyPlanAndStrain() {
        val breakfast = CoreFood.Meal(
            kind = "breakfast",
            start = LocalDate.parse(today).atTime(8, 0).toEpochSecond(zone),
            entries = listOf(entry("e1", today, 8, 0, "breakfast", 520.0, 38.0, 11.5)),
            totals = mapOf("energy_kcal" to 520.0, "protein_g" to 38.0),
        )
        val lunch = CoreFood.Meal(
            kind = "lunch",
            start = LocalDate.parse(today).atTime(13, 0).toEpochSecond(zone),
            entries = listOf(entry("e2", today, 13, 0, "lunch", 880.0, 62.0, 14.0)),
            totals = mapOf("energy_kcal" to 880.0, "protein_g" to 62.0),
        )
        val foodDay = CoreFood.Day(
            day = today,
            meals = listOf(breakfast, lunch),
            totals = mapOf("energy_kcal" to 1400.0, "protein_g" to 100.0, "carbs_g" to 155.0, "fat_g" to 44.0),
            otherKcal = null,
            otherSource = null,
        )
        val summary = extractNutritionDaySummary(foodDay, today, zone)
        assertEquals(25.5, summary.fiberG, 1e-6)

        val energyDetail = CoreEnergyDetail.Detail(
            today = today,
            day = today,
            summaries = emptyList(),
            selected = CoreEnergyDetail.Summary(
                day = today,
                total = 1620.0,
                active = 420.0,
                basal = 1200.0,
                bmr24h = 1720.0,
                projectedLow = 2500.0,
                projectedHigh = 2810.0,
                projected = 2640.0,
                source = "strap",
                sourceLabel = "Strap heart rate",
                confidence = "measured",
                confidenceLabel = "Measured",
                compactLine = null,
            ),
            points = emptyList(),
            bands = emptyList(),
            trainingKcal = 220.0,
            movementKcal = 200.0,
            comparison = "sevenDay",
            comparisonPoints = emptyList(),
            comparisonCaption = null,
            comparisonUnavailable = null,
        )
        val energyPlan = CoreEnergyPlan.Plan(
            available = true,
            measuredMeanKcal = 2600.0,
            allDaysMeanKcal = 2550.0,
            measuredDays = 20,
            totalDays = 30,
            burnQuality = "measured",
            balanceIntakeDays = 15,
            balanceKcal = 2500.0,
            balanceLowKcal = 2420.0,
            balanceHighKcal = 2580.0,
            intakeDays = 15,
            balanceWindowDays = 28,
            thermicEffectKcal = 180.0,
            todayIntakeKcal = 1400.0,
            todayProjectedBurnKcal = 2600.0,
            todayBalanceKcal = -1200.0,
            todayVerdict = "deficit",
            activity = "moderate",
            targetKgPerWeek = -0.5,
            dailyDeltaKcal = -500.0,
            observedKcalPerKg = 7700.0,
            currentFormula = "mifflinStJeor",
            formulaTdeeKcal = 2400.0,
            formulas = emptyList(),
            corridorKcal = emptyList(),
            corridorSpreadKcal = null,
            burnedByDay = mapOf(today to 1620.0, yesterday to 2310.0),
        )
        val dietPlanDay = CoreDietPlan.PlanDay(
            dayKcal = 2150.0,
            proteinG = 165.0,
            carbsG = 220.0,
            fatG = 68.0,
            burnKcal = 2600.0,
            averageKcal = 2100.0,
            phase = "main",
            activeBonusKcal = 150.0,
            isTrainingDay = true,
            planBurnKcal = 2600.0,
            dayComplete = false,
            expenditure = "estimate",
            realBurnKcal = 2500.0,
            realBurnLowKcal = 2420.0,
            realBurnHighKcal = 2580.0,
            strapKcal = 2600.0,
            trendKgPerWeek = -0.4,
            completeDays = 15,
            weighIns = 8,
            showsTrainingLabel = true,
            showsActiveBonus = true,
        )
        val goals = CoreFood.Goals(
            kcal = 1950.0,
            basis = "formula",
            burnKcal = 2400.0,
            planDeltaKcal = -450.0,
            proteinG = 140.0,
            carbsG = 200.0,
            fatG = 60.0,
        )

        val canonical = resolveCanonicalDayEnergy(
            dayKey = today,
            todayKey = today,
            summary = summary,
            energyDetail = energyDetail,
            energyPlan = energyPlan,
            dietPlanDay = dietPlanDay,
            goals = goals,
        )

        assertEquals(1400.0, canonical.intakeKcal!!, 1e-6)
        // Burn parity with Strain's measuredDayBurnKcal
        assertEquals(measuredDayBurnKcal(energyDetail, energyPlan, today)!!, canonical.burnKcal!!, 1e-6)
        assertEquals(1620.0, canonical.burnKcal!!, 1e-6)
        // Projected midnight burn midpoint (2500 + 2810) / 2 = 2655
        assertEquals(2655.0, canonical.projectedMidnightBurnKcal!!, 1e-6)
        assertTrue(canonical.isProjectedBurn)
        assertEquals(2655.0, canonical.effectiveBurnKcal!!, 1e-6)
        assertEquals(-1255.0, canonical.balanceKcal!!, 1e-6)
        // DietPlanDay wins over Goals fallback
        assertEquals(2150.0, canonical.targetKcal!!, 1e-6)
        assertEquals(165.0, canonical.targetProteinG!!, 1e-6)
        assertEquals(220.0, canonical.targetCarbsG!!, 1e-6)
        assertEquals(68.0, canonical.targetFatG!!, 1e-6)
        assertEquals(DEFAULT_FIBER_TARGET_G, canonical.targetFiberG, 1e-6)

        // FoodEnergySnapshot.canonicalEnergy() reproduces the exact same numbers
        val snap = FoodEnergySnapshot(
            dayKey = today,
            todayKey = today,
            foodDay = foodDay,
            summary = summary,
            week = null,
            goals = goals,
            dietPlanDay = dietPlanDay,
            dayComplete = false,
            sentence = emptyList(),
            energyDetail = energyDetail,
            energyPlan = energyPlan,
            bodySnapshot = null,
            unifiedDayProfile = null,
            targetKcal = canonical.targetKcal,
            targetProteinG = canonical.targetProteinG,
            targetCarbsG = canonical.targetCarbsG,
            targetFatG = canonical.targetFatG,
            mgBurnKcal = canonical.burnKcal,
            latestWeightKg = null,
            dayEnergy = canonical,
        )
        assertEquals(canonical, snap.canonicalEnergy())

        // Past day never projects to midnight and falls back to goals when dietPlanDay is absent
        val pastCanonical = resolveCanonicalDayEnergy(
            dayKey = yesterday,
            todayKey = today,
            summary = summary,
            energyDetail = null,
            energyPlan = energyPlan,
            dietPlanDay = null,
            goals = goals,
        )
        assertFalse(pastCanonical.isProjectedBurn)
        assertNull(pastCanonical.projectedMidnightBurnKcal)
        assertEquals(2310.0, pastCanonical.burnKcal!!, 1e-6)
        assertEquals(2310.0, pastCanonical.effectiveBurnKcal!!, 1e-6)
        assertEquals(1950.0, pastCanonical.targetKcal!!, 1e-6)
        assertEquals(140.0, pastCanonical.targetProteinG!!, 1e-6)
    }

    @Test
    fun fourMacroEmissionSpectrometerMappingCoversProteinCarbsFatAndFibre() {
        val tokens = GooseDarkTokens
        val canonical = CanonicalDayEnergy(
            dayKey = today,
            todayKey = today,
            intakeKcal = 1820.0,
            hasLoggedMeals = true,
            proteinG = 112.0,
            carbsG = 171.0,
            fatG = 63.0,
            fiberG = 24.0,
            burnKcal = 2117.0,
            projectedMidnightBurnKcal = null,
            isProjectedBurn = false,
            effectiveBurnKcal = 2117.0,
            balanceKcal = -297.0,
            targetKcal = 2189.0,
            targetProteinG = 150.0,
            targetCarbsG = 240.0,
            targetFatG = 73.0,
            targetFiberG = 30.0,
        )
        val specs = buildEmissionMacroSpecs(canonical, tokens)
        assertEquals(listOf("Protein", "Carbs", "Fat", "Fibre"), specs.map { it.label })
        assertEquals(listOf(112f, 171f, 63f, 24f), specs.map { it.currentGrams })
        assertEquals(listOf(150f, 240f, 73f, 30f), specs.map { it.targetGrams })
        assertEquals(
            listOf(tokens.signalProtein, tokens.signalFoodWarm, tokens.contentSecondary, tokens.signalNeutralSilver),
            specs.map { it.color },
        )
    }

    @Test
    fun signedBalanceAndThermalFluxWhisperFormatting() {
        assertEquals("−1,255", GooseFoodEnergyModels.formatSignedBalanceKcal(-1255.0))
        assertEquals("+240", GooseFoodEnergyModels.formatSignedBalanceKcal(240.0))
        assertEquals("0", GooseFoodEnergyModels.formatSignedBalanceKcal(0.0))
        assertEquals("0", GooseFoodEnergyModels.formatSignedBalanceKcal(Double.NaN))

        assertEquals(
            "in 1,400 logged · out 2,655 strap, projected to midnight",
            GooseFoodEnergyModels.formatThermalFluxWhisper(1400.0, 2655.0, isProjected = true),
        )
        assertEquals(
            "in 1,820 logged · out 2,117 strap",
            GooseFoodEnergyModels.formatThermalFluxWhisper(1820.0, 2117.0, isProjected = false),
        )
    }

    @Test
    fun repeatableMealSelectionAndCaptureLaunchRequestSaver() {
        val oldBreakfast = CoreFood.Meal(
            "breakfast",
            LocalDate.parse(yesterday).atTime(8, 0).toEpochSecond(zone),
            listOf(entry("p1", yesterday, 8, 0, "breakfast", 300.0, 20.0, 5.0)),
            emptyMap(),
        )
        val oldDinner = CoreFood.Meal(
            "dinner",
            LocalDate.parse(yesterday).atTime(19, 30).toEpochSecond(zone),
            listOf(entry("p2", yesterday, 19, 30, "dinner", 700.0, 48.0, 9.0)),
            emptyMap(),
        )
        val todayBreakfast = CoreFood.Meal(
            "breakfast",
            LocalDate.parse(today).atTime(7, 45).toEpochSecond(zone),
            listOf(entry("t1", today, 7, 45, "breakfast", 400.0, 25.0, 6.0)),
            emptyMap(),
        )

        assertEquals(oldDinner, findRepeatableMeal(listOf(oldBreakfast, oldDinner), listOf(todayBreakfast)))
        assertEquals(todayBreakfast, findRepeatableMeal(emptyList(), listOf(todayBreakfast)))
        assertNull(findRepeatableMeal(emptyList(), emptyList()))

        val req = FoodCaptureLaunchRequest(
            mealSlot = "dinner",
            atEpochSec = 1_764_700_000L,
            initialSubView = FoodCaptureSubView.CoachDescribe,
            initialVoiceStart = true,
        )
        val saved = with(FoodCaptureLaunchRequest.Saver) { SaverScope { true }.save(req)!! }
        assertEquals(req, FoodCaptureLaunchRequest.Saver.restore(saved))
    }

    @Test
    fun weighInsEmptyLeadsPlanMajorWithAheiQualityAndNeverMentionsNoWeighIns() {
        val score = CoreFood.Score(
            score = 76.4,
            loggedDays = 6,
            processedShare = 0.18,
            parts = listOf(
                CoreFood.ScorePart("vegetables", 8.5, 4.2),
                CoreFood.ScorePart("wholeGrains", 9.0, 81.0),
                CoreFood.ScorePart("nutsLegumes", 10.0, 1.5),
                CoreFood.ScorePart("sodium", 4.0, 2800.0),
            ),
        )
        val snapWithScore = FoodEnergySnapshot(
            dayKey = today,
            todayKey = today,
            foodDay = null,
            summary = NutritionDaySummary(today, 0.0, 0.0, 0.0, 0.0, null, null, emptyList(), null),
            week = CoreFood.Week(emptyList(), loggedDays = 6, score = score),
            goals = null,
            dietPlanDay = null,
            dayComplete = false,
            sentence = emptyList(),
            energyDetail = null,
            energyPlan = null,
            bodySnapshot = null,
            unifiedDayProfile = null,
            targetKcal = null,
            targetProteinG = null,
            targetCarbsG = null,
            targetFatG = null,
            mgBurnKcal = null,
            latestWeightKg = null,
            aheiScore = score,
        )

        compose.setContent {
            GooseTheme {
                Column {
                    FoodPlanMajor(snapWithScore, FoodEnergySegment.PLAN) {}
                    PlanNoWeighInsItem(snapWithScore)
                }
            }
        }

        compose.onNodeWithText("DIET QUALITY").assertExists()
        compose.onNodeWithText("Very good").assertExists()
        compose.onAllNodesWithText("VERY GOOD").assertCountEquals(0)
        compose.onNodeWithContentDescription("76").assertExists()
        compose.onNodeWithText("/ 100").assertExists()
        compose.onNodeWithText("6D LOGGED").assertExists()
        assertEquals(1, compose.onAllNodesWithText("No weigh-ins").fetchSemanticsNodes().size)
    }

    @Test
    fun dietQualityBlockRendersPlainLanguageUnitsAndSentenceCase() {
        val score = CoreFood.Score(
            score = 76.0,
            loggedDays = 6,
            processedShare = 0.18,
            parts = listOf(
                CoreFood.ScorePart("vegetables", 8.0, 4.2),
                CoreFood.ScorePart("wholeGrains", 7.0, 62.0),
            ),
        )
        compose.setContent {
            GooseTheme {
                AheiDietQualityBlock(score = score, male = true)
            }
        }
        compose.onNodeWithText("DIET QUALITY · 76 / 100").assertExists()
        compose.onNodeWithText("Very good · NOVA-4 18%").assertExists()
        compose.onNodeWithText("4.2 servings/day · goal 5+ servings/day").assertExists()
        compose.onNodeWithText("62 g/day · goal 90 g/day").assertExists()
        compose.onAllNodesWithText("AHEI-2010", substring = true).assertCountEquals(0)
    }

    @Test
    fun compactMealMarkersPreserveTimingAndAvoidLongLabelCollisions() {
        val m1 = CoreFood.Meal(
            "breakfast",
            LocalDate.parse(today).atTime(7, 30).toEpochSecond(zone),
            listOf(entry("b1", today, 7, 30, "breakfast", 399.0, 28.0, 5.0)),
            mapOf("energy_kcal" to 399.0),
        )
        val m2 = CoreFood.Meal(
            "lunch",
            LocalDate.parse(today).atTime(12, 30).toEpochSecond(zone),
            listOf(entry("l1", today, 12, 30, "lunch", 650.0, 45.0, 8.0)),
            mapOf("energy_kcal" to 650.0),
        )
        val model = FoodDayMajorModel(
            dayKey = today,
            steps = foodDaySteps(listOf(m1, m2)),
            eatenKcal = 1049.0,
            targetKcal = 2100.0,
            burnKcal = 2200.0,
            context = null,
            planContext = null,
            dayStartEpochSec = LocalDate.parse(today).atStartOfDay(zone).toEpochSecond(),
            untimedKcal = null,
        )
        val series24h = foodDaySeries(model, zone, GooseDateFormats(is24Hour = true, locale = Locale.US))
        assertEquals(listOf("07:30 · Breakfast", "12:30 · Lunch"), series24h.markers.map { it.label })
        val series12h = foodDaySeries(model, zone, GooseDateFormats(is24Hour = false, locale = Locale.US))
        assertEquals(listOf("7:30\u00A0AM · Breakfast", "12:30\u00A0PM · Lunch"), series12h.markers.map { it.label })
        assertEquals(7.5 / 24.0, series24h.markers[0].fraction, 1e-6)
        assertEquals(12.5 / 24.0, series24h.markers[1].fraction, 1e-6)
    }
}
