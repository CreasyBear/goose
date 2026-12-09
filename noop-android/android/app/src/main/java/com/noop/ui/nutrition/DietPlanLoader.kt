package com.noop.ui.nutrition

import android.content.Context
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun planNutrientDisplayName(key: String): String = when (key) {
    "protein_g" -> "Protein"; "carbs_g" -> "Carbs"; "fat_g" -> "Fat"; "fiber_g" -> "Fiber"
    "sugar_g" -> "Sugar"; "sat_fat_g" -> "Saturated Fat"; "mono_fat_g" -> "Monounsaturated Fat"
    "poly_fat_g" -> "Polyunsaturated Fat"; "omega3_g" -> "Omega-3 ALA"; "epa_g" -> "Omega-3 EPA + DHA"
    "cholesterol_mg" -> "Cholesterol"; "salt_g" -> "Salt"; "sodium_mg" -> "Sodium"; "potassium_mg" -> "Potassium"
    "calcium_mg" -> "Calcium"; "magnesium_mg" -> "Magnesium"; "phosphorus_mg" -> "Phosphorus"
    "iron_mg" -> "Iron"; "zinc_mg" -> "Zinc"; "iodine_ug" -> "Iodine"; "copper_mg" -> "Copper"
    "manganese_mg" -> "Manganese"; "vitamin_a_ug" -> "Vitamin A"; "vitamin_d_ug" -> "Vitamin D"
    "vitamin_e_mg" -> "Vitamin E"; "vitamin_k_ug" -> "Vitamin K"; "thiamin_mg" -> "Vitamin B1 (Thiamin)"
    "riboflavin_mg" -> "Vitamin B2 (Riboflavin)"; "niacin_mg" -> "Vitamin B3 (Niacin)"; "vitamin_b6_mg" -> "Vitamin B6"
    "folate_ug" -> "Folate (B9)"; "vitamin_b12_ug" -> "Vitamin B12"; "vitamin_c_mg" -> "Vitamin C"
    "pantothenic_mg" -> "Pantothenic Acid (B5)"; "biotin_ug" -> "Biotin (B7)"
    else -> key
}

internal fun planAheiComponentName(component: String): String = when (component) {
    "vegetables" -> "Vegetables"; "fruit" -> "Fruit"; "wholeGrains" -> "Whole Grains"
    "nutsLegumes" -> "Nuts & Legumes"; "fishOmega3" -> "Fish / Omega-3"; "polyFats" -> "Poly Fats"
    "sugaryDrinks" -> "Sugary Drinks"; "redMeat" -> "Red Meat"; "sodium" -> "Sodium"; "alcohol" -> "Alcohol"
    else -> component
}

internal fun planAheiComponentAmount(part: CoreFood.ScorePart): String {
    val a = part.amountPerDay.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    return when (part.component) {
        "wholeGrains" -> "${GooseFoodEnergyModels.formatGramsCompact(a)} g/day"
        "fishOmega3" -> "${GooseFoodEnergyModels.formatKcalInt(a.roundToInt())} mg/day"
        "polyFats" -> String.format(Locale.US, "%.1f%% kcal", a)
        "sodium" -> String.format(Locale.US, "%.1f g salt/day", a * 2.5 / 1_000.0)
        "alcohol" -> String.format(Locale.US, "%.1f drinks/day", a)
        else -> String.format(Locale.US, "%.1f servings/day", a)
    }
}

internal fun planAheiComponentGoal(component: String, male: Boolean): String = when (component) {
    "vegetables" -> "5+ servings/day"; "fruit" -> "4+ servings/day"; "wholeGrains" -> if (male) "90 g/day" else "75 g/day"
    "nutsLegumes" -> "1+ servings/day"; "fishOmega3" -> "250 mg/day"; "polyFats" -> "10% kcal"
    "sodium" -> "≤ 5 g salt/day"; "sugaryDrinks", "redMeat", "alcohol" -> "Lower is better"
    else -> ""
}

internal fun formatPlanKg(kg: Double): String {
    val safe = kg.takeIf { it.isFinite() } ?: return "—"
    val rounded = (safe * 10.0).roundToInt() / 10.0
    return String.format(Locale.US, "%.1f kg", if (rounded == 0.0) 0.0 else rounded)
}

internal fun formatPlanSigned(value: Double, decimals: Int): String {
    val safe = value.takeIf { it.isFinite() } ?: return "—"
    val mag = String.format(Locale.US, "%.${decimals.coerceIn(0, 2)}f", abs(safe))
    return when {
        safe > 0.0 -> "+$mag"; safe < 0.0 -> "-$mag"; else -> mag
    }
}

internal fun buildPlanProgressSummary(progress: CoreDietPlan.Progress, resolved: CoreDietPlan.Resolved?): DietProgressSummary {
    val forecast = resolved?.takeIf { it.goal != "maintain" && it.goal != "recomp" }?.let { GooseFoodPlanModels.formatForecastRange(it) }
    return when (progress.kind) {
        "way" -> {
            val title = when (progress.stage) {
                "quarter" -> "Quarter Way"; "half" -> "Halfway"; "threeQuarter" -> "Three-Quarters"
                "goal" -> "Goal Reached"; else -> "On Track"
            }
            val detail = if (progress.stage == "goal") "Trend at ${formatPlanKg(progress.trendKg)}"
            else "${formatPlanKg(progress.doneKg)} done · ${formatPlanKg(progress.leftKg)} left"
            val goalText = progress.goalKg?.let(::formatPlanKg) ?: "—"
            DietProgressSummary(
                kind = "way", title = title, detail = detail,
                trajectoryLine = "${formatPlanKg(progress.startKg)} → ${formatPlanKg(progress.trendKg)} → $goalText",
                forecastLine = forecast,
                fraction = progress.fraction.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 0f,
                metrics = emptyList(),
            )
        }
        "hold" -> {
            val title = if (progress.inRange) "Holding Weight" else "Outside Target Band"
            val detail = when {
                progress.inRange && progress.weeksInRange >= 1 ->
                    "${progress.weeksInRange} ${if (progress.weeksInRange == 1) "week" else "weeks"} in range around ${formatPlanKg(progress.startKg)}"
                progress.inRange -> "Holding near ${formatPlanKg(progress.startKg)}"
                else -> "Trend ${formatPlanKg(progress.trendKg)} · ${formatPlanKg(abs(progress.trendKg - progress.startKg))} from ${formatPlanKg(progress.startKg)}"
            }
            DietProgressSummary("hold", title, detail, "Start ${formatPlanKg(progress.startKg)} · Trend ${formatPlanKg(progress.trendKg)}", null, if (progress.inRange) 1f else 0.35f, emptyList())
        }
        else -> {
            val title = if (progress.working) "Recomposition Active" else "Recomposition"
            val detail = when {
                progress.working -> "Weight steady with body-composition or strength gains"
                !progress.weightSteady -> "Weight shifted from baseline"
                else -> "Holding baseline while tracking body & strength shifts"
            }
            val metrics = buildList {
                add(DietProgressMetric("Weight", "${formatPlanKg(progress.trendKg)} (start ${formatPlanKg(progress.startKg)})", if (progress.weightSteady) RecompSignalState.POSITIVE else RecompSignalState.ATTENTION))
                when {
                    progress.bodyFatChange != null && progress.bodyFatChange.isFinite() ->
                        add(DietProgressMetric("Body fat", "${formatPlanSigned(progress.bodyFatChange, 1)} pp", if (progress.bodyFatChange < -0.3) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL))
                    progress.waistChangeCm != null && progress.waistChangeCm.isFinite() ->
                        add(DietProgressMetric("Waist", "${formatPlanSigned(progress.waistChangeCm, 1)} cm", if (progress.waistChangeCm < -0.5) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL))
                    else -> add(DietProgressMetric("Body comp", "No body-fat or waist delta", RecompSignalState.NEUTRAL))
                }
                val strength = progress.strengthChangePercent?.takeIf { it.isFinite() }
                if (strength != null) add(DietProgressMetric("Strength", "${formatPlanSigned(strength, 0)}%", if (strength > 1.0) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL))
                else add(DietProgressMetric("Strength", "No strength delta yet", RecompSignalState.NEUTRAL))
            }
            DietProgressSummary("recomp", title, detail, null, null, null, metrics)
        }
    }
}

internal fun buildPlanBurnCalibration(planDay: CoreDietPlan.PlanDay, plan: CoreDietPlan.Plan): BurnCalibrationSummary {
    val isOnScale = plan.burnSource == "scale"
    val real = planDay.realBurnKcal?.takeIf { planDay.expenditure == "estimate" && it.isFinite() && it > 0.0 }
    val strap = planDay.strapKcal?.takeIf { it.isFinite() && it > 0.0 }
    val top = maxOf(real ?: 0.0, strap ?: 0.0, 1.0)
    val comparisonLine = if (real != null) {
        GooseFoodEnergyModels.formatStrapBias(strap, real) ?: "Food + scale burn ${GooseFoodEnergyModels.formatKcalPerDay(real)}"
    } else "Calibrating food + scale burn (${planDay.completeDays}/${planDay.needCompleteDays} complete days · ${planDay.weighIns ?: 0}/${planDay.needWeighIns} weigh-ins)"
    val coverageLine = if (real != null) "Based on ${planDay.completeDays} complete days" else "Mark complete days on Log and add weigh-ins to unlock scale burn"
    return BurnCalibrationSummary(
        isOnScale = isOnScale, hasEstimate = real != null, realBurnKcal = real, strapKcal = strap,
        scaleFraction = if (real != null) (real / top).coerceIn(0.0, 1.0).toFloat() else 0f,
        strapFraction = if (strap != null) (strap / top).coerceIn(0.0, 1.0).toFloat() else 0f,
        comparisonLine = comparisonLine, coverageLine = coverageLine,
        toggleLabel = if (isOnScale) "Base Plan on Strap Burn" else "Base Plan on Scale Burn",
    )
}

internal fun formatPlanWeeklyCheckIn(outcome: CoreDietPlan.Outcome, applied: Boolean): WeeklyCheckInSummary {
    if (outcome.hold != null) {
        val detail = when (outcome.hold) {
            "manualSteering" -> "Manual steering active — calories stay fixed."
            "tooEarly" -> "Plan started recently — holding target for initial calibration."
            "notAWeekYet" -> "Next weekly check-in runs 7 days after the previous update."
            "fewLoggedDays" -> "Log more complete days before adjusting daily calories."
            "fewWeighIns" -> "Add more weigh-ins for a stable weekly trend."
            else -> "Weight trend matches target pace — holding daily calories steady."
        }
        return WeeklyCheckInSummary(true, "Holding Current Target", detail, 0.0, false)
    }
    val delta = outcome.changeKcal.takeIf { it.isFinite() } ?: 0.0
    val rounded = abs(delta).roundToInt()
    val sign = if (delta < 0) "-" else "+"
    val headline = if (applied) "Adjusted $sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d" else "Suggested $sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d"
    val trendText = outcome.trendKgPerWeek?.takeIf { it.isFinite() }?.let { formatPlanSigned(it, 2) + " kg/wk" }
    val plannedText = outcome.plannedKgPerWeek.takeIf { it.isFinite() }?.let { formatPlanSigned(it, 2) + " kg/wk" }
    val detail = if (trendText != null && plannedText != null) "$sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d based on $trendText vs $plannedText target" else "Weekly adaptive steering update"
    return WeeklyCheckInSummary(false, headline, detail, delta, applied)
}

internal fun formatPlanAdviceCopy(advice: CoreDietPlan.Advice): AdviceUiCopy = AdviceUiCopy(
    title = when (advice.kind) {
        "proteinLow" -> "Protein below target"; "weighMore" -> "Add weigh-ins"
        "logMore" -> "Log complete days"; "strengthStalled" -> "Strength plateaued"; else -> "Consider diet break"
    },
    detail = when (advice.kind) {
        "proteinLow" -> "Weekly average protein trailed plan target."
        "weighMore" -> "More weigh-ins improve adaptive TDEE precision."
        "logMore" -> "Mark complete eating days to keep expenditure calibrated."
        "strengthStalled" -> "Recent training strength flattened during deficit."
        else -> "Extended deficit fatigue — a 1–2 week maintenance break can restore adherence."
    },
    actionLabel = when (advice.action) {
        "showProteinFoods" -> "Protein Breakdown"; "openWeight" -> "Weigh In"
        "openLog" -> "Log Meal"; "addKcal" -> "Raise Calories"; else -> "Start Diet Break"
    },
)

internal fun planProteinGroupDisplay(group: String): Pair<String, String> = when (group) {
    "poultry" -> "Poultry" to "150 g cooked breast"; "meat" -> "Lean Meat" to "150 g lean cut"
    "fish" -> "Fish & Seafood" to "150 g fillet"; "dairy" -> "Dairy & Skyr" to "250 g Greek yogurt / skyr"
    "legumes" -> "Legumes & Tofu" to "200 g cooked lentils / tofu"; else -> "Eggs" to "3 whole eggs"
}

internal fun planGoalLabel(goal: String): String = when (goal) { "maintain" -> "Maintain"; "gain" -> "Gain"; "recomp" -> "Recomp"; else -> "Lose" }
internal fun planFormLabel(form: String): String = when (form) {
    "mediterranean" -> "Mediterranean"; "dash" -> "DASH"; "highProtein" -> "High Protein"; "flexitarian" -> "Flexitarian"
    "lowFat" -> "Low Fat"; "lowCarb" -> "Low Carb"; "keto" -> "Keto"; "fasting168" -> "16:8 Fasting"
    "fasting52" -> "5:2 Fasting"; "alternateDay" -> "Alternate Day"; "alternateDayFull" -> "Alternate Day Full"; else -> "Balanced"
}
internal fun planFormSummary(form: String): String = when (form) {
    "mediterranean" -> "Olive oil, fish, legumes & whole grains"; "dash" -> "High potassium & fiber, lower sodium"
    "highProtein" -> "Elevated protein floor for lean mass"; "flexitarian" -> "Plant-forward with flexible animal protein"
    "lowFat" -> "Higher carb allocation, restrained fat"; "lowCarb" -> "Reduced carbs with higher fat & protein"
    "keto" -> "Very low carbohydrate allocation"; "fasting168" -> "8-hour eating window, standard daily split"
    else -> "Even protein, carb & fat distribution"
}
internal fun planSuggestionReasonLabel(reason: String): String = when (reason) {
    "closestToYourLog" -> "Matches log"; "keepsWhatYouLove" -> "Fits preferences"
    "likesRules" -> "Structured"; "strength" -> "Strength focus"; else -> "Recommended"
}
internal fun planAddonLabel(addon: String?): String = when (addon) { "pescatarian" -> "Pescatarian"; "vegetarian" -> "Vegetarian"; "vegan" -> "Vegan"; else -> "Standard" }
internal fun planSteeringLabel(steering: String): String = when (steering) { "caloriesOnly" -> "Calories Only"; "manual" -> "Manual"; else -> "Coached" }
internal fun planEffortLabel(effort: String): String = when (effort) { "doable" -> "Doable"; "demanding" -> "Demanding"; "veryHard" -> "Very hard"; else -> "Steady" }
internal fun planNoteDisplayText(note: String): String? = when (note) {
    "paceCapped" -> "Weekly pace capped for sustainability."
    "paceAboveRecommended" -> "Pace exceeds typical weekly target."
    "floorApplied" -> "Daily calorie floor applied."
    "proteinLow" -> "Protein floor tightened for lean-mass retention."
    "youngNoDeficit" -> "Calorie deficit disabled for age profile."
    "pregnancyNoDeficit" -> "Calorie deficit disabled during pregnancy/nursing."
    "underweightNoDeficit" -> "Calorie deficit disabled below minimum weight threshold."
    "goalWeightRaised" -> "Goal weight adjusted to safe lower bound."
    else -> null
}
internal fun planWeekdayShortLabel(iosWeekday: Int): String = when (iosWeekday) {
    1 -> "Sun"; 2 -> "Mon"; 3 -> "Tue"; 4 -> "Wed"; 5 -> "Thu"; 6 -> "Fri"; 7 -> "Sat"; else -> "—"
}

internal data class FoodPlanTabSnapshot(
    val dayKey: String,
    val todayKey: String,
    val person: CoreDietPlan.Person,
    val burnForPlan: Double?,
    val kcalPerKg: Double?,
    val plan: CoreDietPlan.Plan?,
    val resolved: CoreDietPlan.Resolved?,
    val planDay: CoreDietPlan.PlanDay?,
    val progress: CoreDietPlan.Progress?,
    val weeklyOutcome: CoreDietPlan.Outcome?,
    val weeklyAutoApplied: Boolean,
    val advice: CoreDietPlan.AdviceReport?,
    val weekNutrients: CoreFood.NutrientReport?,
    val dayNutrients: CoreFood.NutrientReport?,
    val pinnedNutrients: List<String>,
    val weekWithScore: CoreFood.Week?,
    val foodDataMode: String,
    val dayEnergy: CanonicalDayEnergy,
)

internal suspend fun loadFoodPlanTabSnapshot(context: Context, dayKey: String, zone: ZoneId): FoodPlanTabSnapshot {
    CoreRead.open(context)
    runCatchingCancellable { CoreFood.prepare() }
    val todayKey = DayKey.today(zone)
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val sex = profile?.sex ?: "male"
    val age = profile?.age?.takeIf { it > 0 } ?: 30
    val weightKg = profile?.weightKg?.takeIf { it.isFinite() && it > 0.0 } ?: 75.0
    val heightCm = profile?.heightCm?.takeIf { it.isFinite() && it > 0.0 }
    val person = CoreDietPlan.Person(weightKg = weightKg, heightCm = heightCm, age = age, sex = sex)
    val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(context) }.getOrDefault(emptyList())
    val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(context, dismissed) }.getOrNull()
    val energyDetail = runCatchingCancellable { CoreEnergyDetail.read(context, dayKey, EnergyComparisonMode.SEVEN_DAY.wire, dismissed) }.getOrNull()
    val foodDay = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
    val summary = extractNutritionDaySummary(foodDay, dayKey, zone)
    val goals = runCatchingCancellable { loadFoodGoalsForScreen(context, energyPlan) }.getOrNull()
    val burnForPlan = energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal ?: energyPlan?.formulaTdeeKcal
    val kcalPerKg = energyPlan?.observedKcalPerKg
    val burnedByDay = energyPlan?.burnedByDay.orEmpty()

    var plan = runCatchingCancellable { CoreDietPlan.load(context) }.getOrNull()
    var weeklyOutcome: CoreDietPlan.Outcome? = null
    var weeklyAutoApplied = false
    if (plan != null && plan.lastAdjustedDay != todayKey) {
        val outcome = runCatchingCancellable { CoreDietPlan.weekly(plan!!, person, burnForPlan, kcalPerKg) }.getOrNull()
        weeklyOutcome = outcome
        if (outcome != null && outcome.hold == null && plan.mode == "simple" && plan.steering == "coached") {
            val updated = plan.copy(adjustmentKcal = plan.adjustmentKcal + outcome.changeKcal, lastAdjustedDay = todayKey)
            runCatchingCancellable { CoreDietPlan.save(context, updated) }
            plan = updated
            weeklyAutoApplied = true
        }
    }
    val resolved = plan?.let { p -> runCatchingCancellable { CoreDietPlan.resolve(p, person, burnForPlan, kcalPerKg, dayKey) }.getOrNull() }
    val planDay = plan?.let { p -> runCatchingCancellable { CoreDietPlan.day(p, person, burnForPlan, kcalPerKg, burnedByDay, dayKey, dismissed) }.getOrNull() }
    val progress = plan?.takeIf { !it.hideNumbers }?.let { p -> runCatchingCancellable { CoreDietPlan.progress(p, person, body = true) }.getOrNull() }
    val advice = plan?.let { p -> runCatchingCancellable { CoreDietPlan.advice(context, p, person, burnForPlan, kcalPerKg, burnedByDay, dismissed) }.getOrNull() }
    val dayEnergy = resolveCanonicalDayEnergy(
        dayKey = dayKey,
        todayKey = todayKey,
        summary = summary,
        energyDetail = energyDetail,
        energyPlan = energyPlan,
        dietPlanDay = planDay,
        goals = goals,
        resolvedPlan = resolved,
    )
    val targetKcal = dayEnergy.targetKcal ?: burnForPlan

    val weekNutrients = runCatchingCancellable { CoreFood.nutrients(dayKey, sex, age, weightKg, heightCm, targetKcal, NutrientSpan.WEEK.wire) }.getOrNull()
    val dayNutrients = runCatchingCancellable { CoreFood.nutrients(dayKey, sex, age, weightKg, heightCm, targetKcal, NutrientSpan.DAY.wire) }.getOrNull()
    val weekWithScore = runCatchingCancellable { CoreFood.week(dayKey, todayKey, withScore = true, sex = sex) }.getOrNull()
    val prefs = FoodDataPrefs(context)
    return FoodPlanTabSnapshot(
        dayKey = dayKey, todayKey = todayKey, person = person, burnForPlan = burnForPlan, kcalPerKg = kcalPerKg,
        plan = plan, resolved = resolved, planDay = planDay, progress = progress,
        weeklyOutcome = weeklyOutcome, weeklyAutoApplied = weeklyAutoApplied, advice = advice,
        weekNutrients = weekNutrients, dayNutrients = dayNutrients,
        pinnedNutrients = GooseFoodPlanModels.normalizePinnedNutrients(prefs.pinnedNutrients),
        weekWithScore = weekWithScore, foodDataMode = prefs.mode,
        dayEnergy = dayEnergy,
    )
}
