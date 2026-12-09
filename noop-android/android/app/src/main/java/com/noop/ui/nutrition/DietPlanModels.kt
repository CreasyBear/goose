package com.noop.ui.nutrition

import com.noop.core.CoreDietPlan
import com.noop.core.CoreFood
import com.noop.food.FoodDataPrefs
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class EfsaNutrientGroup(val label: String, val keys: List<String>) {
    MACROS_FATS(
        label = "Macros & fats",
        keys = listOf("protein_g", "fiber_g", "sugar_g", "sat_fat_g", "mono_fat_g", "poly_fat_g", "omega3_g", "epa_g", "cholesterol_mg"),
    ),
    MINERALS(
        label = "Minerals",
        keys = listOf("salt_g", "sodium_mg", "potassium_mg", "calcium_mg", "magnesium_mg", "phosphorus_mg", "iron_mg", "zinc_mg", "iodine_ug", "copper_mg", "manganese_mg"),
    ),
    VITAMINS(
        label = "Vitamins",
        keys = listOf("vitamin_a_ug", "vitamin_d_ug", "vitamin_e_mg", "vitamin_k_ug", "thiamin_mg", "riboflavin_mg", "niacin_mg", "vitamin_b6_mg", "folate_ug", "vitamin_b12_ug", "vitamin_c_mg", "pantothenic_mg", "biotin_ug"),
    ),
}

enum class NutrientSpan(val wire: String, val label: String) {
    WEEK("week", "7d avg"),
    DAY("day", "Today"),
}

enum class NutrientBarTone {
    ON_TARGET,
    ATTENTION,
    MUTED,
}

enum class AheiDirection {
    ADDS,
    COSTS,
}

data class AheiLedgerEntry(
    val component: String,
    val displayName: String,
    val direction: AheiDirection,
    val effectPoints: Double,
    val fraction: Float,
    val signedPointsText: String,
    val amountText: String,
    val goalText: String,
)

data class AheiLedgerSummary(
    val scoreInt: Int,
    val scoreLabel: String,
    val loggedDays: Int,
    val nova4Text: String?,
    val adds: List<AheiLedgerEntry>,
    val costs: List<AheiLedgerEntry>,
)

data class AheiButterflyEntry(
    val component: String,
    val displayName: String,
    val signedPoints: Double,
    val signedPointsText: String,
    val isDeduction: Boolean,
    val barStartFrac: Float,
    val barEndFrac: Float,
    val amountText: String,
    val goalText: String,
)

enum class RecompSignalState {
    POSITIVE,
    ATTENTION,
    NEUTRAL,
}

data class DietProgressMetric(
    val label: String,
    val valueText: String,
    val state: RecompSignalState,
)

data class DietProgressSummary(
    val kind: String,
    val title: String,
    val detail: String,
    val trajectoryLine: String?,
    val forecastLine: String?,
    val fraction: Float?,
    val metrics: List<DietProgressMetric>,
)

data class BurnCalibrationSummary(
    val isOnScale: Boolean,
    val hasEstimate: Boolean,
    val realBurnKcal: Double?,
    val strapKcal: Double?,
    val scaleFraction: Float,
    val strapFraction: Float,
    val comparisonLine: String,
    val coverageLine: String,
    val toggleLabel: String,
)

data class WeeklyCheckInSummary(
    val isHold: Boolean,
    val headline: String,
    val detail: String,
    val changeKcal: Double,
    val applied: Boolean,
)

data class AdviceUiCopy(
    val title: String,
    val detail: String,
    val actionLabel: String,
)

data class ActivePlanDisplayTargets(
    val dayKcal: Double,
    val proteinG: Double,
    val carbsG: Double,
    val fatG: Double,
)

object GooseFoodPlanModels {
    val ALL_33_NUTRIENT_KEYS: List<String> = EfsaNutrientGroup.entries.flatMap { it.keys }
    val AHEI_LIMIT_COMPONENTS: Set<String> = setOf("sugaryDrinks", "redMeat", "sodium", "alcohol")
    val DIET_GOALS: List<Pair<String, String>> = listOf("lose" to "Lose", "maintain" to "Maintain", "gain" to "Gain", "recomp" to "Recomp")
    val DIET_PATTERNS: List<String> = listOf("balanced", "highProtein", "mediterranean", "lowCarb", "fasting168", "dash", "flexitarian", "lowFat")
    val DIET_ADDONS: List<Pair<String?, String>> = listOf(null to "None", "pescatarian" to "Pescatarian", "vegetarian" to "Vegetarian", "vegan" to "Vegan")
    val DIET_STEERING_OPTIONS: List<Pair<String, String>> = listOf("coached" to "Coached", "caloriesOnly" to "Calories only", "manual" to "Manual")
    val RECOMP_EXPERIENCE_OPTIONS: List<Pair<String, String>> = listOf("new" to "New", "returning" to "Returning", "someYears" to "Some years", "manyYears" to "Many years")
    val WEEKDAY_ORDER_IOS: List<Int> = listOf(2, 3, 4, 5, 6, 7, 1)

    fun normalizePinnedNutrients(raw: List<String>, maxPinned: Int = FoodDataPrefs.MAX_PINNED_NUTRIENTS): List<String> {
        val cap = maxPinned.coerceAtLeast(1)
        val cleaned = raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS.take(cap) else cleaned.take(cap)
    }

    fun togglePinnedNutrient(current: List<String>, key: String, maxPinned: Int = FoodDataPrefs.MAX_PINNED_NUTRIENTS): List<String> {
        val cap = maxPinned.coerceAtLeast(1)
        val cleanKey = key.trim()
        val list = current.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        if (cleanKey.isEmpty()) return list.take(cap)
        if (!list.remove(cleanKey)) list.add(cleanKey)
        return list.takeLast(cap)
    }

    fun nutrientDisplayName(key: String): String = planNutrientDisplayName(key)

    fun formatNutrientAmount(value: Double, key: String): String {
        val safe = value.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        if (key == "epa_g" || key == "dha_g") {
            return "${NumberFormat.getIntegerInstance(Locale.US).format((safe * 1_000.0).roundToInt())} mg"
        }
        val unit = when (key.substringAfterLast('_')) {
            "mg" -> "mg"; "ug" -> "µg"; "kcal" -> "kcal"; else -> "g"
        }
        val formatted = when {
            safe < 1.0 && safe > 0.0 -> String.format(Locale.US, "%.2f", safe)
            safe < 10.0 && abs(safe - safe.roundToInt()) >= 0.05 -> String.format(Locale.US, "%.1f", safe)
            else -> NumberFormat.getIntegerInstance(Locale.US).format(safe.roundToInt())
        }
        return "$formatted $unit"
    }

    fun computeNutrientBarFraction(value: Double, reference: Double?): Float {
        val safeVal = value.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeRef = reference?.takeIf { it.isFinite() && it > 0.0 } ?: return 0f
        return (safeVal / maxOf(safeRef, safeVal, 0.0001)).coerceIn(0.0, 1.0).toFloat()
    }

    fun classifyNutrientTone(row: CoreFood.NutrientRow): NutrientBarTone = when (row.status) {
        "attention" -> NutrientBarTone.ATTENTION
        "incomplete", "mostlyModel" -> NutrientBarTone.MUTED
        else -> NutrientBarTone.ON_TARGET
    }

    fun formatEstimatedTag(row: CoreFood.NutrientRow): String? {
        val est = (row.estimatedShare.takeIf { it.isFinite() } ?: 0.0) + (row.modelShare.takeIf { it.isFinite() } ?: 0.0)
        return when {
            row.status == "incomplete" -> "Too few logged days"
            row.status == "mostlyModel" -> "Mostly estimated (${(est.coerceIn(0.0, 1.0) * 100.0).roundToInt()}%)"
            est >= 0.25 -> "${(est.coerceIn(0.0, 1.0) * 100.0).roundToInt()}% estimated"
            else -> null
        }
    }

    fun formatNova4Share(processedShare: Double?): String? =
        processedShare?.takeIf { it.isFinite() && it >= 0.0 }?.let { "NOVA-4 ${(it.coerceIn(0.0, 1.0) * 100.0).roundToInt()}%" }

    fun aheiScoreLabel(score: Double): String = when {
        !score.isFinite() -> "—"
        score < 40.0 -> "Room to grow"
        score < 60.0 -> "Fair"
        score < 75.0 -> "Good"
        else -> "Very good"
    }

    fun aheiComponentName(component: String): String = planAheiComponentName(component)
    fun aheiComponentAmount(part: CoreFood.ScorePart): String = planAheiComponentAmount(part)
    fun aheiComponentGoal(component: String, male: Boolean): String = planAheiComponentGoal(component, male)

    fun buildAheiLedger(score: CoreFood.Score, male: Boolean): AheiLedgerSummary {
        val safeScore = score.score.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0
        val rows = score.parts.map { part ->
            val pts = part.points.takeIf { it.isFinite() }?.coerceIn(0.0, 10.0) ?: 0.0
            val isCost = part.component in AHEI_LIMIT_COMPONENTS
            val direction = if (isCost) AheiDirection.COSTS else AheiDirection.ADDS
            val effect = if (isCost) -(10.0 - pts) else pts
            val absEffect = abs(effect)
            val signed = when {
                absEffect < 0.05 -> "0"
                effect > 0.0 -> "+${formatCompactNumber(absEffect)}"
                else -> "-${formatCompactNumber(absEffect)}"
            }
            AheiLedgerEntry(part.component, aheiComponentName(part.component), direction, effect, (absEffect / 10.0).coerceIn(0.0, 1.0).toFloat(), signed, aheiComponentAmount(part), aheiComponentGoal(part.component, male))
        }
        return AheiLedgerSummary(
            scoreInt = safeScore.roundToInt(),
            scoreLabel = aheiScoreLabel(safeScore),
            loggedDays = score.loggedDays.coerceAtLeast(0),
            nova4Text = formatNova4Share(score.processedShare),
            adds = rows.filter { it.direction == AheiDirection.ADDS }.sortedByDescending { it.effectPoints },
            costs = rows.filter { it.direction == AheiDirection.COSTS }.sortedBy { it.effectPoints },
        )
    }

    fun buildAheiButterflyBars(ledger: AheiLedgerSummary): List<AheiButterflyEntry> =
        (ledger.adds + ledger.costs).map { row ->
            val mag = row.fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            val isDeduction = row.direction == AheiDirection.COSTS
            val start = if (isDeduction) (0.5f - 0.5f * mag).coerceIn(0f, 0.5f) else 0.5f
            val end = if (isDeduction) 0.5f else (0.5f + 0.5f * mag).coerceIn(0.5f, 1f)
            AheiButterflyEntry(row.component, row.displayName, row.effectPoints, row.signedPointsText, isDeduction, start, end, row.amountText, row.goalText)
        }

    fun resolveActivePlanDisplayTargets(planDay: CoreDietPlan.PlanDay?, resolved: CoreDietPlan.Resolved?): ActivePlanDisplayTargets? {
        val kcal = planDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 } ?: resolved?.dayKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val protein = planDay?.proteinG?.takeIf { it.isFinite() && it >= 0.0 } ?: resolved?.dayProteinG?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val carbs = planDay?.carbsG?.takeIf { it.isFinite() && it >= 0.0 } ?: resolved?.dayCarbsG?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val fat = planDay?.fatG?.takeIf { it.isFinite() && it >= 0.0 } ?: resolved?.dayFatG?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        return ActivePlanDisplayTargets(kcal, protein, carbs, fat)
    }

    fun sanitizeForecastWeeks(weeks: List<CoreDietPlan.Week>, maxWeeks: Int = 53): List<CoreDietPlan.Week> =
        weeks.asSequence().filter { it.lowKg.isFinite() && it.midKg.isFinite() && it.highKg.isFinite() }.take(maxWeeks.coerceAtLeast(0)).toList()

    fun buildOrderedDietForms(suggestions: List<CoreDietPlan.Suggestion>, currentForm: String?): List<String> =
        (suggestions.map { it.form }.filter { it.isNotBlank() } + DIET_PATTERNS + listOfNotNull(currentForm?.takeIf { it.isNotBlank() })).distinct()

    fun formatForecastRange(resolved: CoreDietPlan.Resolved): String {
        if (resolved.goalWeightKg == null) return "52-week projected weight band"
        val range = resolved.goalWeeks ?: return "Goal beyond 52-week window"
        return when {
            range.first == range.second && range.first == 1 -> "~1 week to goal"
            range.first == range.second -> "~${range.first} weeks to goal"
            else -> "~${range.first}–${range.second} weeks to goal"
        }
    }

    fun buildDietProgressSummary(progress: CoreDietPlan.Progress, resolved: CoreDietPlan.Resolved?): DietProgressSummary =
        buildPlanProgressSummary(progress, resolved)

    fun switchBurnSource(plan: CoreDietPlan.Plan, useScale: Boolean): CoreDietPlan.Plan =
        plan.copy(burnSource = if (useScale) "scale" else "strap", adjustmentKcal = 0.0)

    fun buildBurnCalibration(planDay: CoreDietPlan.PlanDay, plan: CoreDietPlan.Plan): BurnCalibrationSummary =
        buildPlanBurnCalibration(planDay, plan)

    fun formatWeeklyCheckIn(outcome: CoreDietPlan.Outcome, applied: Boolean): WeeklyCheckInSummary =
        formatPlanWeeklyCheckIn(outcome, applied)

    fun formatAdviceCopy(advice: CoreDietPlan.Advice): AdviceUiCopy = formatPlanAdviceCopy(advice)
    fun proteinGroupDisplay(group: String): Pair<String, String> = planProteinGroupDisplay(group)
    fun goalLabel(goal: String): String = planGoalLabel(goal)
    fun formLabel(form: String): String = planFormLabel(form)
    fun formSummary(form: String): String = planFormSummary(form)
    fun suggestionReasonLabel(reason: String): String = planSuggestionReasonLabel(reason)
    fun addonLabel(addon: String?): String = planAddonLabel(addon)
    fun steeringLabel(steering: String): String = planSteeringLabel(steering)
    fun effortLabel(effort: String): String = planEffortLabel(effort)
    fun planNoteText(note: String): String? = planNoteDisplayText(note)
    fun weekdayShortLabel(iosWeekday: Int): String = planWeekdayShortLabel(iosWeekday)
    fun formatKg(kg: Double): String = formatPlanKg(kg)
    fun formatSigned(value: Double, decimals: Int): String = formatPlanSigned(value, decimals)

    private fun formatCompactNumber(value: Double): String =
        if (abs(value - value.roundToInt()) < 0.05) value.roundToInt().toString() else String.format(Locale.US, "%.1f", value)
}
