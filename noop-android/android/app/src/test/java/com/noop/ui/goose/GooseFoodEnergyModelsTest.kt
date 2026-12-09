package com.noop.ui.goose

import com.noop.ui.nutrition.*

import com.noop.biohack.MealTimingClass
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.data.SleepSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class GooseFoodEnergyModelsTest {

    @Test
    fun macroProgressComputesFractionAndStatusBounds() {
        val empty = GooseFoodEnergyModels.computeMacroProgress(eaten = 0.0, target = 170.0)
        assertEquals(0f, empty.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.EMPTY, empty.status)

        val under = GooseFoodEnergyModels.computeMacroProgress(eaten = 100.0, target = 170.0)
        assertEquals(100f / 170f, under.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.UNDER, under.status)

        val onTarget = GooseFoodEnergyModels.computeMacroProgress(eaten = 160.0, target = 170.0)
        assertEquals(160f / 170f, onTarget.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.ON_TARGET, onTarget.status)

        val over = GooseFoodEnergyModels.computeMacroProgress(eaten = 220.0, target = 170.0)
        assertEquals(1f, over.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.OVER, over.status)

        val noTarget = GooseFoodEnergyModels.computeMacroProgress(eaten = 80.0, target = null)
        assertEquals(0f, noTarget.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.ON_TARGET, noTarget.status)

        val nonFinite = GooseFoodEnergyModels.computeMacroProgress(eaten = Double.NaN, target = 100.0)
        assertEquals(0.0, nonFinite.eaten, 1e-6)
        assertEquals(MacroProgressStatus.EMPTY, nonFinite.status)
    }

    @Test
    fun calorieRemainingAndSummaryStripFormatLeftOverAndMissing() {
        val left = GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 1_840.0, targetKcal = 2_420.0)
        assertNotNull(left)
        assertFalse(left!!.isOver)
        assertEquals("580 LEFT", left.label)

        val over = GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 2_560.0, targetKcal = 2_420.0)
        assertNotNull(over)
        assertTrue(over!!.isOver)
        assertEquals("+140 OVER", over.label)

        val exact = GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 2_000.0, targetKcal = 2_000.0)
        assertNotNull(exact)
        assertFalse(exact!!.isOver)
        assertEquals("0 LEFT", exact.label)

        assertNull(GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 1_500.0, targetKcal = null))
        assertNull(GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 1_500.0, targetKcal = 0.0))

        val strip = GooseFoodEnergyModels.buildFoodEnergySummaryStrip(
            eatenKcal = 1_840.0,
            targetKcal = 2_420.0,
            mgBurnKcal = 2_180.0,
        )
        assertEquals("1,840", strip.eatenLabel)
        assertEquals("2,420", strip.targetLabel)
        assertEquals("2,180", strip.mgBurnLabel)

        val sparseStrip = GooseFoodEnergyModels.buildFoodEnergySummaryStrip(0.0, null, null)
        assertEquals("0", sparseStrip.eatenLabel)
        assertEquals("—", sparseStrip.targetLabel)
        assertEquals("—", sparseStrip.mgBurnLabel)
    }

    @Test
    fun weekAdherenceBarsCapFractionAndFlagOverTargetAbove110Percent() {
        val week = CoreFood.Week(
            days = listOf(
                CoreFood.WeekDay("2026-11-16", mapOf("energy_kcal" to 2_000.0)), // Mon: 100%
                CoreFood.WeekDay("2026-11-17", mapOf("energy_kcal" to 2_200.0)), // Tue: 110% (boundary -> not over)
                CoreFood.WeekDay("2026-11-18", mapOf("energy_kcal" to 2_220.0)), // Wed: 111% -> over
                CoreFood.WeekDay("2026-11-19", mapOf("energy_kcal" to 1_000.0)), // Thu: 50%
                CoreFood.WeekDay("2026-11-20", emptyMap()),                      // Fri: unlogged
                CoreFood.WeekDay("2026-11-21", mapOf("energy_kcal" to 2_600.0)), // Sat: 130% -> capped at 1f + over
                CoreFood.WeekDay("2026-11-22", mapOf("energy_kcal" to 1_800.0)), // Sun: 90%
            ),
            loggedDays = 6,
            score = null,
        )

        val bars = GooseFoodEnergyModels.buildWeekAdherenceBars(
            week = week,
            targetKcal = 2_000.0,
            selectedDayKey = "2026-11-18",
        )
        assertEquals(7, bars.size)
        assertEquals(listOf("M", "T", "W", "T", "F", "S", "S"), bars.map { it.dayLetter })

        assertEquals(1.0f, bars[0].fraction, 1e-4f)
        assertFalse(bars[0].isOverTarget)

        assertEquals(1.0f, bars[1].fraction, 1e-4f)
        assertFalse("Exactly 1.10 ratio must not flag >1.10 over-target", bars[1].isOverTarget)

        assertEquals(1.0f, bars[2].fraction, 1e-4f)
        assertTrue(bars[2].isOverTarget)
        assertTrue(bars[2].isSelected)

        assertEquals(0.5f, bars[3].fraction, 1e-4f)
        assertFalse(bars[3].isOverTarget)

        assertEquals(0f, bars[4].fraction, 1e-4f)
        assertFalse(bars[4].logged)

        assertEquals(1.0f, bars[5].fraction, 1e-4f)
        assertTrue(bars[5].isOverTarget)
    }

    @Test
    fun mealTimingAndNocturnalNadirFormattingCoversEarlyAndDelayedConfounder() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val bedtime = day.atTime(23, 0).toEpochSecond(zone)
        val earlyDinner = day.atTime(19, 10).toEpochSecond(zone)
        val lateDinner = day.atTime(21, 45).toEpochSecond(zone)

        val optimal = GooseFoodEnergyModels.formatMealTimingNadirReadout(
            foodLogLastMealEpochSec = earlyDinner,
            bedtimeEpochSec = bedtime,
            rhrNadirOffsetHours = 2.9,
            zone = zone,
        )
        assertNotNull(optimal)
        assertEquals("LAST MEAL 7:10\u00A0PM · 3.8h PRE-BED", optimal!!.lastMealLine)
        assertEquals("OPTIMAL FAST", optimal.statusLabel)
        assertEquals(MealTimingClass.OPTIMAL_FASTED, optimal.classification)
        assertEquals("OVERNIGHT LOWEST RHR 2.9h POST-ONSET (EARLY)", optimal.nadirLine)
        assertEquals(false, optimal.nadirDelayed)

        val lateDelayed = GooseFoodEnergyModels.formatMealTimingNadirReadout(
            foodLogLastMealEpochSec = lateDinner,
            bedtimeEpochSec = bedtime,
            rhrNadirOffsetHours = 4.9,
            zone = zone,
        )
        assertNotNull(lateDelayed)
        assertEquals("LAST MEAL 9:45\u00A0PM · 1.3h PRE-BED", lateDelayed!!.lastMealLine)
        assertEquals("LATE MEAL", lateDelayed.statusLabel)
        assertEquals(MealTimingClass.LATE_MEAL, lateDelayed.classification)
        assertEquals("OVERNIGHT LOWEST RHR 4.9h POST-ONSET (DELAYED · OTHER FACTORS)", lateDelayed.nadirLine)
        assertEquals(true, lateDelayed.nadirDelayed)

        val midNight = GooseFoodEnergyModels.formatNocturnalNadirLine(4.2)
        assertNotNull(midNight)
        assertEquals("OVERNIGHT LOWEST RHR 4.2h POST-ONSET (MID-NIGHT)", midNight!!.first)
        assertFalse(midNight.second)
    }

    @Test
    fun selectNightSleepForDayPicksMainOvernightBlockFollowingEveningMeals() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val nap = SleepSession(
            deviceId = "strap",
            startTs = day.atTime(14, 0).toEpochSecond(zone),
            endTs = day.atTime(15, 0).toEpochSecond(zone),
        )
        val shortDoze = SleepSession(
            deviceId = "strap",
            startTs = day.atTime(21, 0).toEpochSecond(zone),
            endTs = day.atTime(22, 0).toEpochSecond(zone),
        )
        val mainNight = SleepSession(
            deviceId = "strap",
            startTs = day.atTime(23, 15).toEpochSecond(zone),
            endTs = day.plusDays(1).atTime(7, 5).toEpochSecond(zone),
        )
        val picked = GooseFoodEnergyModels.selectNightSleepForDay("2026-11-20", listOf(nap, shortDoze, mainNight), zone)
        assertEquals(mainNight, picked)
    }

    @Test
    fun tdeeCorridorComputesThreeRoutesSpreadTefAndStrapBias() {
        val energyPlan = CoreEnergyPlan.Plan(
            available = true,
            measuredMeanKcal = 2_664.0,
            allDaysMeanKcal = 2_610.0,
            measuredDays = 24,
            totalDays = 30,
            burnQuality = "measured",
            balanceIntakeDays = 18,
            balanceKcal = 2_490.0,
            balanceLowKcal = 2_405.0,
            balanceHighKcal = 2_575.0,
            intakeDays = 18,
            balanceWindowDays = 28,
            thermicEffectKcal = 190.0,
            todayIntakeKcal = 1_840.0,
            todayProjectedBurnKcal = 2_600.0,
            todayBalanceKcal = -760.0,
            todayVerdict = "deficit",
            activity = "moderate",
            targetKgPerWeek = -0.5,
            dailyDeltaKcal = -500.0,
            observedKcalPerKg = 7_700.0,
            currentFormula = "mifflinStJeor",
            formulaTdeeKcal = 2_410.0,
            formulas = emptyList(),
            corridorKcal = listOf(2_410.0, 2_664.0, 2_490.0),
            corridorSpreadKcal = 150.0,
        )
        val dietDayEstimate = CoreDietPlan.PlanDay(
            dayKcal = 2_050.0,
            proteinG = 165.0,
            carbsG = 210.0,
            fatG = 60.0,
            burnKcal = 2_490.0,
            averageKcal = 2_000.0,
            phase = "main",
            activeBonusKcal = 210.0,
            isTrainingDay = true,
            planBurnKcal = 2_490.0,
            dayComplete = true,
            expenditure = "estimate",
            realBurnKcal = 2_490.0,
            realBurnLowKcal = 2_405.0,
            realBurnHighKcal = 2_575.0,
            strapKcal = 2_664.0,
            trendKgPerWeek = -0.35,
            completeDays = 18,
            weighIns = 10,
            showsTrainingLabel = true,
            showsActiveBonus = true,
        )

        val corridor = GooseFoodEnergyModels.buildTdeeCorridorSummary(energyPlan, dietDayEstimate)
        assertEquals("2,410 kcal/d", corridor.formulaRow.valueText)
        assertEquals("Mifflin–St Jeor · Moderate", corridor.formulaRow.detail)
        assertEquals("2,664 kcal/d", corridor.strapRow.valueText)
        assertEquals("24/30d measured", corridor.strapRow.detail)
        assertEquals("2,490 ± 85 kcal/d", corridor.adaptiveRow.valueText)
        assertEquals("18 complete days", corridor.adaptiveRow.detail)
        assertEquals("150 kcal spread", corridor.spreadLine)
        assertEquals("TEF ~190 kcal/d", corridor.tefLine)
        assertEquals("Strap reads +7% above food+scale", corridor.strapBiasLine)

        // Calibrating progress branch
        val calibratingDietDay = dietDayEstimate.copy(
            expenditure = "missing",
            realBurnKcal = null,
            completeDays = 11,
            weighIns = 5,
            needCompleteDays = 14,
            needWeighIns = 6,
        )
        val calibratingCorridor = GooseFoodEnergyModels.buildTdeeCorridorSummary(
            energyPlan.copy(balanceKcal = null, corridorSpreadKcal = null),
            calibratingDietDay,
        )
        assertEquals("—", calibratingCorridor.adaptiveRow.valueText)
        assertEquals("11/14 complete days · 5/6 weigh-ins", calibratingCorridor.adaptiveRow.detail)
        assertNull(calibratingCorridor.strapBiasLine)
        assertEquals("254 kcal spread", calibratingCorridor.spreadLine)

        // Strap bias agree / below checks
        assertEquals("Strap agrees with food+scale", GooseFoodEnergyModels.formatStrapBias(2_520.0, 2_500.0))
        assertEquals("Strap reads -6% below food+scale", GooseFoodEnergyModels.formatStrapBias(2_350.0, 2_500.0))
    }

    @Test
    fun formatFoodEnergySummaryLineCoversLoggedEveningOtherUnloggedAndBaseline() {
        val loggedSummary = NutritionDaySummary(
            dayKey = "2026-11-20",
            totalKcal = 1_840.0,
            proteinG = 142.0,
            carbsG = 180.0,
            fatG = 62.0,
            otherKcal = null,
            otherSource = null,
            meals = listOf(
                NutritionMealEntry("dinner", "DINNER", 1_763_665_800L, "19:10", 680.0, 52.0, "Salmon", 1),
            ),
            latestMealEpochSec = 1_763_665_800L,
        )

        val loggedLine = formatFoodEnergySummaryLine(
            summary = loggedSummary,
            targetKcal = 2_420.0,
            mgBurnKcal = 2_340.0,
        )
        assertEquals("142g P · 180g C · 62g F · Burn 2,340 kcal", loggedLine.subtitle)
        assertEquals("1,840 / 2,420", loggedLine.trailing)
        assertFalse(loggedLine.emphasizeTrailing)

        val eveningLine = formatFoodEnergySummaryLine(
            summary = loggedSummary,
            targetKcal = null,
            mgBurnKcal = 2_340.0,
            latestMealTimeLabel = "19:10",
            hoursPreBed = 3.8,
            isEvening = true,
        )
        assertEquals("Last meal 19:10 · 3.8h pre-bed", eveningLine.subtitle)
        assertEquals("1,840 kcal", eveningLine.trailing)
        assertFalse(eveningLine.emphasizeTrailing)

        val emptyWithBurn = formatFoodEnergySummaryLine(
            summary = null,
            targetKcal = 2_420.0,
            mgBurnKcal = 1_620.0,
        )
        assertEquals("Burned 1,620 kcal · No meals logged", emptyWithBurn.subtitle)
        assertEquals("Log", emptyWithBurn.trailing)
        assertTrue(emptyWithBurn.emphasizeTrailing)

        val emptyBaseline = formatFoodEnergySummaryLine(summary = null)
        assertEquals("Meals, energy balance & macros", emptyBaseline.subtitle)
        assertEquals("Log", emptyBaseline.trailing)
        assertTrue(emptyBaseline.emphasizeTrailing)
    }

    @Test
    fun planDayContextEnergyBalanceAndWeightTrendHelpersFormatCleanly() {
        val planDay = CoreDietPlan.PlanDay(
            dayKcal = 2_400.0,
            proteinG = 170.0,
            carbsG = 250.0,
            fatG = 70.0,
            burnKcal = 2_500.0,
            averageKcal = 2_250.0,
            phase = "dietBreak",
            activeBonusKcal = 210.0,
            isTrainingDay = true,
            planBurnKcal = 2_500.0,
            dayComplete = false,
            expenditure = "missing",
            realBurnKcal = null,
            realBurnLowKcal = null,
            realBurnHighKcal = null,
            strapKcal = null,
            trendKgPerWeek = -0.35,
            completeDays = 8,
            weighIns = 4,
            showsTrainingLabel = true,
            showsActiveBonus = true,
        )
        assertEquals(
            "DIET BREAK · TRAINING DAY · +210 KCAL ACTIVE BONUS",
            GooseFoodEnergyModels.formatPlanDayContextLine(planDay),
        )

        val deficit = GooseFoodEnergyModels.computeEnergyBalance(eatenKcal = 1_840.0, burnedKcal = 2_380.0)
        assertNotNull(deficit)
        assertFalse(deficit!!.isSurplus)
        assertEquals("-540 KCAL DEFICIT", deficit.label)

        val surplus = GooseFoodEnergyModels.computeEnergyBalance(eatenKcal = 2_590.0, burnedKcal = 2_380.0)
        assertNotNull(surplus)
        assertTrue(surplus!!.isSurplus)
        assertEquals("+210 KCAL SURPLUS", surplus.label)

        val body = CoreBody.Snapshot(
            weight = listOf(CoreBody.Reading("2026-11-20", 74.2, "manual", "w1", 1_763_625_600L)),
            weighIns = listOf(CoreBody.Reading("2026-11-20", 74.2, "manual", "w1", 1_763_625_600L)),
            bodyFat = emptyList(),
            height = null,
            measured = emptyList(),
            unmeasured = emptyList(),
            changes = emptyList(),
            weightChangeKg = -1.2,
            navyEstimate = null,
            navyMissing = emptyList(),
        )
        val trend = GooseFoodEnergyModels.buildWeightTrendReadout(body, planDay)
        assertNotNull(trend)
        assertEquals("74.2 kg · -0.35 kg/wk", trend!!.summaryLine)

        val previewEntry = CoreFood.Entry(
            id = "e1",
            loggedAt = 1_763_625_600L,
            day = "2026-11-20",
            meal = "breakfast",
            foodId = "f1",
            name = "Oats",
            brand = null,
            grams = 100.0,
            portionLabel = null,
            totals = mapOf("energy_kcal" to 380.0, "protein_g" to 14.0),
            per100g = mapOf("energy_kcal" to 380.0, "protein_g" to 14.0),
            origin = "search",
            healthId = null,
        )
        val scaled = GooseFoodEnergyModels.previewEditedEntryTotals(previewEntry, 50.0)
        assertEquals(190.0, scaled["energy_kcal"]!!, 1e-6)
        assertEquals(7.0, scaled["protein_g"]!!, 1e-6)
    }

    @Test
    fun edgeCasesGuardNegativeInfiniteTargetsEmptyWeekZeroRealBurnAndFallbackBasalShare() {
        // Negative and infinite targets in macro progress & calorie remaining
        val negTarget = GooseFoodEnergyModels.computeMacroProgress(eaten = 120.0, target = -50.0)
        assertNull(negTarget.target)
        assertEquals(0f, negTarget.fraction, 1e-4f)
        assertEquals(MacroProgressStatus.ON_TARGET, negTarget.status)

        val infTarget = GooseFoodEnergyModels.computeMacroProgress(eaten = Double.POSITIVE_INFINITY, target = Double.POSITIVE_INFINITY)
        assertEquals(0.0, infTarget.eaten, 1e-6)
        assertNull(infTarget.target)
        assertEquals(MacroProgressStatus.EMPTY, infTarget.status)

        assertNull(GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 1_500.0, targetKcal = -200.0))
        assertNull(GooseFoodEnergyModels.formatCalorieRemaining(eatenKcal = 1_500.0, targetKcal = Double.POSITIVE_INFINITY))

        // Non-finite macro values never throw inside formatFoodEnergySummaryLine
        val nonFiniteSummary = NutritionDaySummary(
            dayKey = "2026-11-20",
            totalKcal = 1_200.0,
            proteinG = Double.NaN,
            carbsG = Double.POSITIVE_INFINITY,
            fatG = -5.0,
            otherKcal = null,
            otherSource = null,
            meals = listOf(NutritionMealEntry("lunch", "LUNCH", 1_763_640_000L, "12:00", 1_200.0, 0.0, "Bowl", 1)),
            latestMealEpochSec = 1_763_640_000L,
        )
        val safeLine = formatFoodEnergySummaryLine(summary = nonFiniteSummary, targetKcal = 2_000.0)
        assertEquals("0g P · 0g C · 0g F", safeLine.subtitle)
        assertEquals("1,200 / 2,000", safeLine.trailing)

        // Empty 7-day week & null week
        assertTrue(GooseFoodEnergyModels.buildWeekAdherenceBars(CoreFood.Week(emptyList(), 0, null), 2_000.0, "2026-11-20").isEmpty())
        assertTrue(GooseFoodEnergyModels.buildWeekAdherenceBars(null, 2_000.0, "2026-11-20").isEmpty())

        // realBurnKcal == 0.0 must not divide by zero or report estimate/strap bias
        val zeroBurnDietDay = CoreDietPlan.PlanDay(
            dayKcal = 2_000.0,
            proteinG = 150.0,
            carbsG = 200.0,
            fatG = 65.0,
            burnKcal = 2_400.0,
            averageKcal = 2_000.0,
            phase = "main",
            activeBonusKcal = 0.0,
            isTrainingDay = false,
            planBurnKcal = 2_400.0,
            dayComplete = false,
            expenditure = "estimate",
            realBurnKcal = 0.0,
            realBurnLowKcal = 0.0,
            realBurnHighKcal = 0.0,
            strapKcal = 2_400.0,
            trendKgPerWeek = null,
            completeDays = 10,
            weighIns = 4,
            showsTrainingLabel = false,
            showsActiveBonus = false,
        )
        val zeroBurnCorridor = GooseFoodEnergyModels.buildTdeeCorridorSummary(energyPlan = null, dietPlanDay = zeroBurnDietDay)
        assertEquals("—", zeroBurnCorridor.adaptiveRow.valueText)
        assertEquals("10/14 complete days · 4/6 weigh-ins", zeroBurnCorridor.adaptiveRow.detail)
        assertNull(zeroBurnCorridor.strapBiasLine)
        assertNull(GooseFoodEnergyModels.formatStrapBias(2_400.0, 0.0))

        // Energy split omits basal share % when basal is null and only 24h bmr24h fallback is present
        val fallbackSplit = GooseFoodEnergyModels.buildEnergySplitCells(
            total = 1_000.0,
            basal = null,
            movement = 200.0,
            training = 300.0,
            basalFallback = 1_720.0,
        )
        assertEquals("1,720", fallbackSplit[0].kcalText)
        assertEquals("—", fallbackSplit[0].shareText)
        assertEquals("20%", fallbackSplit[1].shareText)
        assertEquals("30%", fallbackSplit[2].shareText)

        val measuredSplit = GooseFoodEnergyModels.buildEnergySplitCells(
            total = 2_000.0,
            basal = 1_440.0,
            movement = 260.0,
            training = 300.0,
            basalFallback = 1_720.0,
        )
        assertEquals("1,440", measuredSplit[0].kcalText)
        assertEquals("72%", measuredSplit[0].shareText)
    }

    @Test
    fun m1_sameDayCoreRevisionBumpOnEnergyTabTriggersUnifiedProfileReloadWithoutRace() {
        val day = "2026-12-01"

        // 1. LOG tab never loads unifiedDayProfile eagerly
        assertFalse(
            shouldLoadUnifiedEnergyProfile(
                segment = FoodEnergySegment.LOG,
                activeDayKey = day,
                coreRevision = 1L,
                snapshotDayKey = day,
                snapshotCoreRevision = 1L,
                hasUnifiedDayProfile = false,
            ),
        )

        // 2. Switching to ENERGY with matching revision & null profile triggers load
        assertTrue(
            shouldLoadUnifiedEnergyProfile(
                segment = FoodEnergySegment.ENERGY,
                activeDayKey = day,
                coreRevision = 1L,
                snapshotDayKey = day,
                snapshotCoreRevision = 1L,
                hasUnifiedDayProfile = false,
            ),
        )

        // 3. Once loaded on revision 1, gate closes
        assertFalse(
            shouldLoadUnifiedEnergyProfile(
                segment = FoodEnergySegment.ENERGY,
                activeDayKey = day,
                coreRevision = 1L,
                snapshotDayKey = day,
                snapshotCoreRevision = 1L,
                hasUnifiedDayProfile = true,
            ),
        )

        // 4. Same-day coreRevision bump (1 -> 2) while old revision-1 snapshot is still in memory:
        //    gate stays FALSE until Effect 1 finishes writing the fresh revision-2 snapshot!
        assertFalse(
            shouldLoadUnifiedEnergyProfile(
                segment = FoodEnergySegment.ENERGY,
                activeDayKey = day,
                coreRevision = 2L,
                snapshotDayKey = day,
                snapshotCoreRevision = 1L,
                hasUnifiedDayProfile = true,
            ),
        )

        // 5. Effect 1 completes with revision-2 snapshot (unifiedDayProfile = null):
        //    gate transitions FALSE -> TRUE so Effect 2 MUST reload unifiedDayProfile!
        assertTrue(
            shouldLoadUnifiedEnergyProfile(
                segment = FoodEnergySegment.ENERGY,
                activeDayKey = day,
                coreRevision = 2L,
                snapshotDayKey = day,
                snapshotCoreRevision = 2L,
                hasUnifiedDayProfile = false,
            ),
        )
    }

    @Test
    fun energyBalanceSeriesBuildersStepFromMealsAndAccumulateMonotonicBurn() {
        val dayKey = "2026-12-07"
        val zone = ZoneOffset.UTC
        val day = LocalDate.parse(dayKey)
        fun mealAt(hour: Int, minute: Int, kcal: Double, id: String) = CoreFood.Meal(
            kind = "meal",
            start = day.atTime(hour, minute).atZone(zone).toEpochSecond(),
            entries = listOf(
                CoreFood.Entry(
                    id = id,
                    loggedAt = day.atTime(hour, minute).atZone(zone).toEpochSecond(),
                    day = dayKey,
                    meal = "meal",
                    foodId = null,
                    name = id,
                    brand = null,
                    grams = null,
                    portionLabel = null,
                    totals = mapOf("energy_kcal" to kcal),
                    per100g = null,
                    origin = "manual",
                    healthId = null,
                ),
            ),
            totals = mapOf("energy_kcal" to kcal),
        )

        val intakeSeries = buildEnergyIntakeSeries(
            meals = listOf(mealAt(8, 30, 500.0, "b"), mealAt(13, 0, 750.0, "l")),
            dayKey = dayKey,
            zone = zone,
            totalIntakeKcal = 1250f,
        )
        assertEquals(0f, intakeSeries.first().first, 1e-4f)
        assertEquals(0f, intakeSeries.first().second, 1e-4f)
        assertEquals(1f, intakeSeries.last().first, 1e-4f)
        assertEquals(1250f, intakeSeries.last().second, 1e-2f)
        assertTrue(intakeSeries.zipWithNext().all { (a, b) -> a.first <= b.first && a.second <= b.second })

        val burnPoints = listOf(
            CoreEnergyDetail.Point(start = 0.0, duration = 6.0 * 3600.0, kcalPerMinute = 1.0),
            CoreEnergyDetail.Point(start = 6.0 * 3600.0, duration = 6.0 * 3600.0, kcalPerMinute = 1.5),
            CoreEnergyDetail.Point(start = 12.0 * 3600.0, duration = 11.0 * 3600.0, kcalPerMinute = 2.0),
        )
        val burnSeries = buildEnergyBurnSeries(
            points = burnPoints,
            dayKey = dayKey,
            zone = zone,
            targetTotalBurnKcal = 2220f,
        )
        assertEquals(0f, burnSeries.first().first, 1e-4f)
        assertEquals(360f, burnSeries.first().second, 1f)
        assertEquals(1f, burnSeries.last().first, 1e-4f)
        assertEquals(2220f, burnSeries.last().second, 1f)
        assertTrue(burnSeries.zipWithNext().all { (a, b) -> a.first <= b.first && a.second <= b.second })
    }
}
