package com.noop.ui.goose

import com.noop.ui.nutrition.*

import android.app.Application
import com.noop.core.CoreDietPlan
import com.noop.core.CoreFood
import com.noop.food.FoodDataPrefs
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseFoodPlanModelsTest {

    @Test
    fun efsaCatalogCoversAll33DistinctNutrientsAcrossThreeGroups() {
        assertEquals(33, GooseFoodPlanModels.ALL_33_NUTRIENT_KEYS.size)
        assertEquals(33, GooseFoodPlanModels.ALL_33_NUTRIENT_KEYS.toSet().size)
        assertEquals(9, EfsaNutrientGroup.MACROS_FATS.keys.size)
        assertEquals(11, EfsaNutrientGroup.MINERALS.keys.size)
        assertEquals(13, EfsaNutrientGroup.VITAMINS.keys.size)

        // Default 4 pinned priority nutrients all belong to the 33-nutrient catalog
        assertEquals(listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"), FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS)
        assertTrue(FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS.all { it in GooseFoodPlanModels.ALL_33_NUTRIENT_KEYS })
    }

    @Test
    fun efsaPinToggleRespectsMax4CapAndDefaults() {
        val defaults = GooseFoodPlanModels.normalizePinnedNutrients(emptyList())
        assertEquals(listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"), defaults)

        // Adding a 5th nutrient drops the oldest pinned entry to keep size == 4
        val afterAdd = GooseFoodPlanModels.togglePinnedNutrient(defaults, "iron_mg")
        assertEquals(4, afterAdd.size)
        assertEquals(listOf("epa_g", "sat_fat_g", "salt_g", "iron_mg"), afterAdd)

        // Toggling an already-pinned nutrient unpins it
        val afterUnpin = GooseFoodPlanModels.togglePinnedNutrient(afterAdd, "sat_fat_g")
        assertEquals(listOf("epa_g", "salt_g", "iron_mg"), afterUnpin)

        // Adding back brings it to 4 without exceeding cap
        val afterReAdd = GooseFoodPlanModels.togglePinnedNutrient(afterUnpin, "vitamin_d_ug")
        assertEquals(listOf("epa_g", "salt_g", "iron_mg", "vitamin_d_ug"), afterReAdd)

        // Blank keys are ignored
        assertEquals(afterReAdd, GooseFoodPlanModels.togglePinnedNutrient(afterReAdd, "   "))
    }

    @Test
    fun efsaNutrientFormattingToneAndEstimatedTags() {
        assertEquals("250 mg", GooseFoodPlanModels.formatNutrientAmount(0.25, "epa_g"))
        assertEquals("30 g", GooseFoodPlanModels.formatNutrientAmount(30.0, "fiber_g"))
        assertEquals("4.5 g", GooseFoodPlanModels.formatNutrientAmount(4.5, "salt_g"))
        assertEquals("0.85 mg", GooseFoodPlanModels.formatNutrientAmount(0.85, "copper_mg"))
        assertEquals("15 µg", GooseFoodPlanModels.formatNutrientAmount(15.0, "vitamin_d_ug"))
        assertEquals("0 g", GooseFoodPlanModels.formatNutrientAmount(Double.NaN, "fiber_g"))

        val fineRow = CoreFood.NutrientRow(
            nutrient = "fiber_g",
            average = 32.0,
            today = 34.0,
            reference = 30.0,
            atMost = false,
            source = "EFSA",
            coverage = 1.0,
            estimatedShare = 0.1,
            modelShare = 0.0,
            status = "fine",
            topFoods = listOf("Oats" to 12.0),
        )
        assertEquals(NutrientBarTone.ON_TARGET, GooseFoodPlanModels.classifyNutrientTone(fineRow))
        assertNull(GooseFoodPlanModels.formatEstimatedTag(fineRow))
        assertEquals(1.0f, GooseFoodPlanModels.computeNutrientBarFraction(32.0, 30.0), 1e-4f)

        val attentionEstimated = fineRow.copy(status = "attention", estimatedShare = 0.35, modelShare = 0.05)
        assertEquals(NutrientBarTone.ATTENTION, GooseFoodPlanModels.classifyNutrientTone(attentionEstimated))
        assertEquals("40% estimated", GooseFoodPlanModels.formatEstimatedTag(attentionEstimated))

        val incomplete = fineRow.copy(status = "incomplete")
        assertEquals(NutrientBarTone.MUTED, GooseFoodPlanModels.classifyNutrientTone(incomplete))
        assertEquals("Too few logged days", GooseFoodPlanModels.formatEstimatedTag(incomplete))

        val mostlyModel = fineRow.copy(status = "mostlyModel", estimatedShare = 0.2, modelShare = 0.6)
        assertEquals(NutrientBarTone.MUTED, GooseFoodPlanModels.classifyNutrientTone(mostlyModel))
        assertEquals("Mostly estimated (80%)", GooseFoodPlanModels.formatEstimatedTag(mostlyModel))
    }

    @Test
    fun aheiLedgerClassifiesAddsRightAndCostsLeftAndFormatsNova4() {
        val score = CoreFood.Score(
            score = 76.4,
            loggedDays = 6,
            processedShare = 0.184,
            parts = listOf(
                CoreFood.ScorePart("vegetables", 8.5, 4.2),
                CoreFood.ScorePart("fruit", 6.0, 2.4),
                CoreFood.ScorePart("wholeGrains", 9.0, 81.0),
                CoreFood.ScorePart("nutsLegumes", 10.0, 1.5),
                CoreFood.ScorePart("fishOmega3", 7.0, 175.0),
                CoreFood.ScorePart("polyFats", 5.5, 6.2),
                CoreFood.ScorePart("sugaryDrinks", 10.0, 0.0),
                CoreFood.ScorePart("redMeat", 7.5, 0.4),
                CoreFood.ScorePart("sodium", 4.0, 2_800.0),
                CoreFood.ScorePart("alcohol", 8.0, 0.5),
            ),
        )

        val ledger = GooseFoodPlanModels.buildAheiLedger(score, male = true)
        assertEquals(76, ledger.scoreInt)
        assertEquals("Very good", ledger.scoreLabel)
        assertEquals(6, ledger.loggedDays)
        assertEquals("NOVA-4 18%", ledger.nova4Text)

        // 6 positive add components (right-growing) + 4 limit cost components (left-growing)
        assertEquals(6, ledger.adds.size)
        assertEquals(4, ledger.costs.size)
        assertTrue(ledger.adds.all { it.direction == AheiDirection.ADDS && it.effectPoints >= 0.0 })
        assertTrue(ledger.costs.all { it.direction == AheiDirection.COSTS && it.effectPoints <= 0.0 })

        // Adds sorted descending by points
        assertEquals("nutsLegumes", ledger.adds.first().component)
        assertEquals("+10", ledger.adds.first().signedPointsText)
        assertEquals(1.0f, ledger.adds.first().fraction, 1e-4f)
        assertEquals("90 g/day", ledger.adds.first { it.component == "wholeGrains" }.goalText)

        // Costs sorted ascending by effect (largest deduction first: sodium points=4 -> -6)
        assertEquals("sodium", ledger.costs.first().component)
        assertEquals("≤ 5 g salt/day", ledger.costs.first().goalText)
        assertEquals(-6.0, ledger.costs.first().effectPoints, 1e-6)
        assertEquals("-6", ledger.costs.first().signedPointsText)
        assertEquals(0.6f, ledger.costs.first().fraction, 1e-4f)

        // Zero deduction for sugaryDrinks (points=10 -> effect=0 -> "0")
        val sugary = ledger.costs.first { it.component == "sugaryDrinks" }
        assertEquals(0.0, sugary.effectPoints, 1e-6)
        assertEquals("0", sugary.signedPointsText)

        // NOVA-4 null / non-finite handling
        assertNull(GooseFoodPlanModels.formatNova4Share(null))
        assertNull(GooseFoodPlanModels.formatNova4Share(Double.NaN))
        assertEquals("NOVA-4 100%", GooseFoodPlanModels.formatNova4Share(1.5))
    }

    @Test
    fun dietProgressFormattingCoversWayHoldRecompAndForecastRanges() {
        val baseResolved = CoreDietPlan.Resolved(
            goal = "lose",
            averageKcal = 2_050.0,
            eatingDayKcal = 2_050.0,
            fastingDayKcal = null,
            proteinG = 165.0,
            carbsG = 210.0,
            fatG = 62.0,
            burnKcal = 2_550.0,
            dailyDeltaKcal = -500.0,
            pacePercent = 0.5,
            paceKgPerWeek = -0.4,
            adjustmentKcal = 0.0,
            effortScore = 2.0,
            effort = "doable",
            goalWeightKg = 75.0,
            notes = emptyList(),
            weeks = emptyList(),
            goalWeeks = 10 to 14,
            dayKcal = 2_050.0,
            dayProteinG = 165.0,
            dayCarbsG = 210.0,
            dayFatG = 62.0,
        )

        assertEquals("~10–14 weeks to goal", GooseFoodPlanModels.formatForecastRange(baseResolved))
        assertEquals("~1 week to goal", GooseFoodPlanModels.formatForecastRange(baseResolved.copy(goalWeeks = 1 to 1)))
        assertEquals("~8 weeks to goal", GooseFoodPlanModels.formatForecastRange(baseResolved.copy(goalWeeks = 8 to 8)))
        assertEquals("Goal beyond 52-week window", GooseFoodPlanModels.formatForecastRange(baseResolved.copy(goalWeeks = null)))
        assertEquals("52-week projected weight band", GooseFoodPlanModels.formatForecastRange(baseResolved.copy(goalWeightKg = null)))

        // way
        val wayProgress = CoreDietPlan.Progress(
            kind = "way",
            startKg = 82.0,
            trendKg = 78.5,
            goalKg = 75.0,
            fraction = 0.5,
            stage = "half",
            doneKg = 3.5,
            leftKg = 3.5,
            inRange = false,
            weeksInRange = 0,
            weightSteady = false,
            working = false,
            bodyFatChange = null,
            waistChangeCm = null,
            strengthChangePercent = null,
        )
        val waySummary = GooseFoodPlanModels.buildDietProgressSummary(wayProgress, baseResolved)
        assertEquals("Halfway", waySummary.title)
        assertEquals("3.5 kg done · 3.5 kg left", waySummary.detail)
        assertEquals("82.0 kg → 78.5 kg → 75.0 kg", waySummary.trajectoryLine)
        assertEquals("~10–14 weeks to goal", waySummary.forecastLine)
        assertEquals(0.5f, waySummary.fraction!!, 1e-4f)

        // hold
        val holdProgress = wayProgress.copy(kind = "hold", startKg = 75.0, trendKg = 75.2, inRange = true, weeksInRange = 4)
        val holdSummary = GooseFoodPlanModels.buildDietProgressSummary(holdProgress, baseResolved.copy(goal = "maintain"))
        assertEquals("Holding Weight", holdSummary.title)
        assertEquals("4 weeks in range around 75.0 kg", holdSummary.detail)
        assertEquals(1.0f, holdSummary.fraction!!, 1e-4f)

        // recomp
        val recompProgress = wayProgress.copy(
            kind = "recomp",
            startKg = 78.0,
            trendKg = 78.1,
            weightSteady = true,
            working = true,
            bodyFatChange = -1.2,
            waistChangeCm = -2.0,
            strengthChangePercent = 6.0,
        )
        val recompSummary = GooseFoodPlanModels.buildDietProgressSummary(recompProgress, baseResolved.copy(goal = "recomp"))
        assertEquals("Recomposition Active", recompSummary.title)
        assertEquals(3, recompSummary.metrics.size)
        assertEquals(RecompSignalState.POSITIVE, recompSummary.metrics[0].state)
        assertEquals("-1.2 pp", recompSummary.metrics[1].valueText)
        assertEquals(RecompSignalState.POSITIVE, recompSummary.metrics[1].state)
        assertEquals("+6%", recompSummary.metrics[2].valueText)
        assertEquals(RecompSignalState.POSITIVE, recompSummary.metrics[2].state)
    }

    @Test
    fun strapVsScaleBurnCalibrationAndSourceSwitchMath() {
        val plan = CoreDietPlan.Plan(
            goal = "lose",
            startDay = "2026-11-01",
            startWeightKg = 80.0,
            adjustmentKcal = -75.0,
            burnSource = "strap",
        )
        val planDay = CoreDietPlan.PlanDay(
            dayKcal = 2_000.0,
            proteinG = 160.0,
            carbsG = 210.0,
            fatG = 60.0,
            burnKcal = 2_500.0,
            averageKcal = 2_000.0,
            phase = "main",
            activeBonusKcal = 0.0,
            isTrainingDay = false,
            planBurnKcal = 2_500.0,
            dayComplete = true,
            expenditure = "estimate",
            realBurnKcal = 2_400.0,
            realBurnLowKcal = 2_320.0,
            realBurnHighKcal = 2_480.0,
            strapKcal = 2_640.0,
            trendKgPerWeek = -0.35,
            completeDays = 18,
            weighIns = 10,
            showsTrainingLabel = false,
            showsActiveBonus = false,
        )

        val cal = GooseFoodPlanModels.buildBurnCalibration(planDay, plan)
        assertFalse(cal.isOnScale)
        assertTrue(cal.hasEstimate)
        assertEquals("Base Plan on Scale Burn", cal.toggleLabel)
        assertEquals("Strap reads +10% above food+scale", cal.comparisonLine)
        assertEquals(1.0f, cal.strapFraction, 1e-4f)
        assertEquals(2_400f / 2_640f, cal.scaleFraction, 1e-4f)

        val switchedToScale = GooseFoodPlanModels.switchBurnSource(plan, useScale = true)
        assertEquals("scale", switchedToScale.burnSource)
        assertEquals(0.0, switchedToScale.adjustmentKcal, 1e-6)

        val calOnScale = GooseFoodPlanModels.buildBurnCalibration(planDay, switchedToScale)
        assertTrue(calOnScale.isOnScale)
        assertEquals("Base Plan on Strap Burn", calOnScale.toggleLabel)

        val switchedBackToStrap = GooseFoodPlanModels.switchBurnSource(switchedToScale, useScale = false)
        assertEquals("strap", switchedBackToStrap.burnSource)
        assertEquals(0.0, switchedBackToStrap.adjustmentKcal, 1e-6)

        // Weekly check-in formatting
        val weeklyUpdate = CoreDietPlan.Outcome(
            changeKcal = -75.0,
            hold = null,
            trendKgPerWeek = -0.22,
            plannedKgPerWeek = -0.40,
        )
        val summary = GooseFoodPlanModels.formatWeeklyCheckIn(weeklyUpdate, applied = false)
        assertFalse(summary.isHold)
        assertEquals("Suggested -75 kcal/d", summary.headline)
        assertTrue(summary.detail.contains("-75 kcal/d"))
        assertTrue(summary.detail.contains("-0.22 kg/wk"))
        assertTrue(summary.detail.contains("-0.40 kg/wk"))

        val holdOutcome = weeklyUpdate.copy(changeKcal = 0.0, hold = "fewWeighIns")
        val holdSummary = GooseFoodPlanModels.formatWeeklyCheckIn(holdOutcome, applied = false)
        assertTrue(holdSummary.isHold)
        assertEquals("Holding Current Target", holdSummary.headline)
    }

    @Test
    fun foodDataPrefsDefaultsStrictlyToOfflineNoneAndPersistsPinnedCap() {
        val context = RuntimeEnvironment.getApplication()
        NoopPrefs.of(context).edit().clear().commit()

        val prefs = FoodDataPrefs(context)
        assertEquals(FoodDataPrefs.NONE, prefs.mode)
        assertFalse(prefs.unknownBarcodesOnline)
        assertFalse(prefs.estimateMissing)
        assertEquals(listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"), prefs.pinnedNutrients)

        val next = prefs.togglePinnedNutrient("magnesium_mg")
        assertEquals(4, next.size)
        assertEquals(listOf("epa_g", "sat_fat_g", "salt_g", "magnesium_mg"), next)
        assertEquals(next, FoodDataPrefs(context).pinnedNutrients)
        assertNotNull(GooseFoodPlanModels.formatAdviceCopy(CoreDietPlan.Advice("proteinLow", "showProteinFoods")))
    }

    @Test
    fun activePlanTargetsPreferPlanDaySanitizeForecastWeeksAndPreserveAdvancedForms() {
        val resolved = CoreDietPlan.Resolved(
            goal = "lose",
            averageKcal = 2_000.0,
            eatingDayKcal = 2_000.0,
            fastingDayKcal = null,
            proteinG = 160.0,
            carbsG = 200.0,
            fatG = 60.0,
            burnKcal = 2_500.0,
            dailyDeltaKcal = -500.0,
            pacePercent = 0.5,
            paceKgPerWeek = -0.4,
            adjustmentKcal = 0.0,
            effortScore = 2.0,
            effort = "doable",
            goalWeightKg = 75.0,
            notes = emptyList(),
            weeks = emptyList(),
            goalWeeks = 10 to 14,
            dayKcal = 2_000.0,
            dayProteinG = 160.0,
            dayCarbsG = 200.0,
            dayFatG = 60.0,
        )
        val planDay = CoreDietPlan.PlanDay(
            dayKcal = 2_310.0,
            proteinG = 172.0,
            carbsG = 248.0,
            fatG = 68.0,
            burnKcal = 2_500.0,
            averageKcal = 2_100.0,
            phase = "dietBreak",
            activeBonusKcal = 210.0,
            isTrainingDay = true,
            planBurnKcal = 2_400.0,
            dayComplete = false,
            expenditure = "estimate",
            realBurnKcal = 2_400.0,
            realBurnLowKcal = 2_320.0,
            realBurnHighKcal = 2_480.0,
            strapKcal = 2_500.0,
            trendKgPerWeek = -0.35,
            completeDays = 18,
            weighIns = 10,
            showsTrainingLabel = true,
            showsActiveBonus = true,
        )

        // M1: planDay wins over resolved when present; falls back cleanly to resolved when planDay is null
        val fromPlanDay = GooseFoodPlanModels.resolveActivePlanDisplayTargets(planDay, resolved)
        assertNotNull(fromPlanDay)
        assertEquals(2_310.0, fromPlanDay!!.dayKcal, 1e-6)
        assertEquals(172.0, fromPlanDay.proteinG, 1e-6)
        assertEquals(248.0, fromPlanDay.carbsG, 1e-6)
        assertEquals(68.0, fromPlanDay.fatG, 1e-6)

        val fallback = GooseFoodPlanModels.resolveActivePlanDisplayTargets(null, resolved)
        assertNotNull(fallback)
        assertEquals(2_000.0, fallback!!.dayKcal, 1e-6)
        assertEquals(160.0, fallback.proteinG, 1e-6)

        // L2: ForecastConfidenceBandChart drops NaN / infinite week points before drawing paths
        val dirtyWeeks = listOf(
            CoreDietPlan.Week(0, 79.0, 80.0, 81.0, false),
            CoreDietPlan.Week(1, Double.NaN, 79.5, 80.5, false),
            CoreDietPlan.Week(2, 78.0, Double.POSITIVE_INFINITY, 80.0, false),
            CoreDietPlan.Week(3, 77.5, 78.5, 79.5, false),
        )
        val cleanWeeks = GooseFoodPlanModels.sanitizeForecastWeeks(dirtyWeeks)
        assertEquals(2, cleanWeeks.size)
        assertEquals(listOf(0, 3), cleanWeeks.map { it.week })

        // L3: Advanced existing form (e.g. keto) stays visible in orderedForms
        val forms = GooseFoodPlanModels.buildOrderedDietForms(
            suggestions = listOf(CoreDietPlan.Suggestion("highProtein", "strength")),
            currentForm = "keto",
        )
        assertEquals("highProtein", forms.first())
        assertTrue("keto must be retained in orderedForms when editing an advanced-form plan", "keto" in forms)
        assertEquals(forms.size, forms.toSet().size)
    }
}
