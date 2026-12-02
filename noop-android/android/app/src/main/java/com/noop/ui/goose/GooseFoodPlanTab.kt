package com.noop.ui.goose

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// =============================================================================
// PURE JVM-TESTABLE MODELS & MATH FOR THE PLAN TAB
// =============================================================================

enum class EfsaNutrientGroup(val label: String, val keys: List<String>) {
    MACROS_FATS(
        label = "MACROS & FATS",
        keys = listOf(
            "protein_g",
            "fiber_g",
            "sugar_g",
            "sat_fat_g",
            "mono_fat_g",
            "poly_fat_g",
            "omega3_g",
            "epa_g",
            "cholesterol_mg",
        ),
    ),
    MINERALS(
        label = "MINERALS",
        keys = listOf(
            "salt_g",
            "sodium_mg",
            "potassium_mg",
            "calcium_mg",
            "magnesium_mg",
            "phosphorus_mg",
            "iron_mg",
            "zinc_mg",
            "iodine_ug",
            "copper_mg",
            "manganese_mg",
        ),
    ),
    VITAMINS(
        label = "VITAMINS",
        keys = listOf(
            "vitamin_a_ug",
            "vitamin_d_ug",
            "vitamin_e_mg",
            "vitamin_k_ug",
            "thiamin_mg",
            "riboflavin_mg",
            "niacin_mg",
            "vitamin_b6_mg",
            "folate_ug",
            "vitamin_b12_ug",
            "vitamin_c_mg",
            "pantothenic_mg",
            "biotin_ug",
        ),
    ),
}

enum class NutrientSpan(val wire: String, val label: String) {
    WEEK("week", "7D AVG"),
    DAY("day", "TODAY"),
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

data class AheiLedgerRow(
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
    val adds: List<AheiLedgerRow>,
    val costs: List<AheiLedgerRow>,
)

/** One horizontal bar in the `160dp` Center-Zero Diverging AHEI-2010 Butterfly Chart. */
data class AheiButterflyBar(
    val component: String,
    val displayName: String,
    val signedPoints: Double,
    val signedPointsText: String,
    val isDeduction: Boolean,
    /** Normalized bar start/end fractions in `[0f, 1f]` relative to center-zero (`0.5f`). */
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

    val DIET_GOALS: List<Pair<String, String>> = listOf(
        "lose" to "Lose",
        "maintain" to "Maintain",
        "gain" to "Gain",
        "recomp" to "Recomp",
    )

    val DIET_PATTERNS: List<String> = listOf(
        "balanced",
        "highProtein",
        "mediterranean",
        "lowCarb",
        "fasting168",
        "dash",
        "flexitarian",
        "lowFat",
    )

    val DIET_ADDONS: List<Pair<String?, String>> = listOf(
        null to "None",
        "pescatarian" to "Pescatarian",
        "vegetarian" to "Vegetarian",
        "vegan" to "Vegan",
    )

    val DIET_STEERING_OPTIONS: List<Pair<String, String>> = listOf(
        "coached" to "Coached",
        "caloriesOnly" to "Calories Only",
        "manual" to "Manual",
    )

    val RECOMP_EXPERIENCE_OPTIONS: List<Pair<String, String>> = listOf(
        "new" to "New",
        "returning" to "Returning",
        "someYears" to "Some Years",
        "manyYears" to "Many Years",
    )

    /** Monday..Sunday display order mapped to Core/iOS weekday numbers (`1 = Sun .. 7 = Sat`). */
    val WEEKDAY_ORDER_IOS: List<Int> = listOf(2, 3, 4, 5, 6, 7, 1)

    fun normalizePinnedNutrients(
        raw: List<String>,
        maxPinned: Int = FoodDataPrefs.MAX_PINNED_NUTRIENTS,
    ): List<String> {
        val cap = maxPinned.coerceAtLeast(1)
        val cleaned = raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS.take(cap) else cleaned.take(cap)
    }

    /**
     * Toggles [key] in the pinned nutrient list, enforcing a strict cap of [maxPinned] (default 4).
     * Mirrors [FoodDataPrefs.togglePinnedNutrient]: unpins if already present, otherwise appends
     * and keeps the newest [maxPinned] entries.
     */
    fun togglePinnedNutrient(
        current: List<String>,
        key: String,
        maxPinned: Int = FoodDataPrefs.MAX_PINNED_NUTRIENTS,
    ): List<String> {
        val cap = maxPinned.coerceAtLeast(1)
        val cleanKey = key.trim()
        val list = current.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        if (cleanKey.isEmpty()) return list.take(cap)
        if (!list.remove(cleanKey)) {
            list.add(cleanKey)
        }
        return list.takeLast(cap)
    }

    fun nutrientDisplayName(key: String): String = when (key) {
        "protein_g" -> "Protein"
        "carbs_g" -> "Carbs"
        "fat_g" -> "Fat"
        "fiber_g" -> "Fiber"
        "sugar_g" -> "Sugar"
        "sat_fat_g" -> "Saturated Fat"
        "mono_fat_g" -> "Monounsaturated Fat"
        "poly_fat_g" -> "Polyunsaturated Fat"
        "omega3_g" -> "Omega-3 ALA"
        "epa_g" -> "Omega-3 EPA + DHA"
        "cholesterol_mg" -> "Cholesterol"
        "salt_g" -> "Salt"
        "sodium_mg" -> "Sodium"
        "potassium_mg" -> "Potassium"
        "calcium_mg" -> "Calcium"
        "magnesium_mg" -> "Magnesium"
        "phosphorus_mg" -> "Phosphorus"
        "iron_mg" -> "Iron"
        "zinc_mg" -> "Zinc"
        "iodine_ug" -> "Iodine"
        "copper_mg" -> "Copper"
        "manganese_mg" -> "Manganese"
        "vitamin_a_ug" -> "Vitamin A"
        "vitamin_d_ug" -> "Vitamin D"
        "vitamin_e_mg" -> "Vitamin E"
        "vitamin_k_ug" -> "Vitamin K"
        "thiamin_mg" -> "Vitamin B1 (Thiamin)"
        "riboflavin_mg" -> "Vitamin B2 (Riboflavin)"
        "niacin_mg" -> "Vitamin B3 (Niacin)"
        "vitamin_b6_mg" -> "Vitamin B6"
        "folate_ug" -> "Folate (B9)"
        "vitamin_b12_ug" -> "Vitamin B12"
        "vitamin_c_mg" -> "Vitamin C"
        "pantothenic_mg" -> "Pantothenic Acid (B5)"
        "biotin_ug" -> "Biotin (B7)"
        else -> key
    }

    fun formatNutrientAmount(value: Double, key: String): String {
        val safe = value.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        if (key == "epa_g" || key == "dha_g") {
            val mg = (safe * 1_000.0).roundToInt()
            return "${NumberFormat.getIntegerInstance(Locale.US).format(mg)} mg"
        }
        val unit = when (key.substringAfterLast('_')) {
            "mg" -> "mg"
            "ug" -> "µg"
            "kcal" -> "kcal"
            else -> "g"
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
        val est = (row.estimatedShare.takeIf { it.isFinite() } ?: 0.0) +
            (row.modelShare.takeIf { it.isFinite() } ?: 0.0)
        return when {
            row.status == "incomplete" -> "Too few logged days"
            row.status == "mostlyModel" -> "Mostly estimated (${(est.coerceIn(0.0, 1.0) * 100.0).roundToInt()}%)"
            est >= 0.25 -> "${(est.coerceIn(0.0, 1.0) * 100.0).roundToInt()}% estimated"
            else -> null
        }
    }

    fun formatNova4Share(processedShare: Double?): String? {
        val safe = processedShare?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val pct = (safe.coerceIn(0.0, 1.0) * 100.0).roundToInt()
        return "NOVA-4 $pct%"
    }

    fun aheiScoreLabel(score: Double): String = when {
        !score.isFinite() -> "—"
        score < 40.0 -> "ROOM TO GROW"
        score < 60.0 -> "FAIR"
        score < 75.0 -> "GOOD"
        else -> "VERY GOOD"
    }

    fun aheiComponentName(component: String): String = when (component) {
        "vegetables" -> "Vegetables"
        "fruit" -> "Fruit"
        "wholeGrains" -> "Whole Grains"
        "nutsLegumes" -> "Nuts & Legumes"
        "fishOmega3" -> "Fish / Omega-3"
        "polyFats" -> "Poly Fats"
        "sugaryDrinks" -> "Sugary Drinks"
        "redMeat" -> "Red Meat"
        "sodium" -> "Sodium"
        "alcohol" -> "Alcohol"
        else -> component
    }

    fun aheiComponentAmount(part: CoreFood.ScorePart): String {
        val a = part.amountPerDay.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        return when (part.component) {
            "wholeGrains" -> "${GooseFoodEnergyModels.formatGramsCompact(a)} g/d"
            "fishOmega3" -> "${GooseFoodEnergyModels.formatKcalInt(a.roundToInt())} mg/d"
            "polyFats" -> String.format(Locale.US, "%.1f%% kcal", a)
            "sodium" -> String.format(Locale.US, "%.1f g salt/d", a * 2.5 / 1_000.0)
            "alcohol" -> String.format(Locale.US, "%.1f drinks/d", a)
            else -> String.format(Locale.US, "%.1f srv/d", a)
        }
    }

    fun aheiComponentGoal(component: String, male: Boolean): String = when (component) {
        "vegetables" -> "5+ srv/d"
        "fruit" -> "4+ srv/d"
        "wholeGrains" -> if (male) "90 g/d" else "75 g/d"
        "nutsLegumes" -> "1+ srv/d"
        "fishOmega3" -> "250 mg/d"
        "polyFats" -> "10% kcal"
        "sodium" -> "≤ 5 g salt/d"
        "sugaryDrinks", "redMeat", "alcohol" -> "Lower is better"
        else -> ""
    }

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
                effect > 0.0 -> "+${formatCompactDecimal(absEffect)}"
                else -> "-${formatCompactDecimal(absEffect)}"
            }
            AheiLedgerRow(
                component = part.component,
                displayName = aheiComponentName(part.component),
                direction = direction,
                effectPoints = effect,
                fraction = (absEffect / 10.0).coerceIn(0.0, 1.0).toFloat(),
                signedPointsText = signed,
                amountText = aheiComponentAmount(part),
                goalText = aheiComponentGoal(part.component, male),
            )
        }
        val adds = rows
            .filter { it.direction == AheiDirection.ADDS }
            .sortedByDescending { it.effectPoints }
        val costs = rows
            .filter { it.direction == AheiDirection.COSTS }
            .sortedBy { it.effectPoints }

        return AheiLedgerSummary(
            scoreInt = safeScore.roundToInt(),
            scoreLabel = aheiScoreLabel(safeScore),
            loggedDays = score.loggedDays.coerceAtLeast(0),
            nova4Text = formatNova4Share(score.processedShare),
            adds = adds,
            costs = costs,
        )
    }

    /**
     * Converts an [AheiLedgerSummary] into center-zero (`0.5f`) diverging butterfly bars:
     * - Positive contributors (`ADDS`) extend right from `0.5f` to `0.5f + 0.5f * frac` (emerald).
     * - Limit deductions (`COSTS`) extend left from `0.5f - 0.5f * frac` to `0.5f` (amber).
     */
    fun buildAheiButterflyBars(ledger: AheiLedgerSummary): List<AheiButterflyBar> {
        val ordered = ledger.adds + ledger.costs
        return ordered.map { row ->
            val mag = row.fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            val isDeduction = row.direction == AheiDirection.COSTS
            val start = if (isDeduction) (0.5f - 0.5f * mag).coerceIn(0f, 0.5f) else 0.5f
            val end = if (isDeduction) 0.5f else (0.5f + 0.5f * mag).coerceIn(0.5f, 1f)
            AheiButterflyBar(
                component = row.component,
                displayName = row.displayName,
                signedPoints = row.effectPoints,
                signedPointsText = row.signedPointsText,
                isDeduction = isDeduction,
                barStartFrac = start,
                barEndFrac = end,
                amountText = row.amountText,
                goalText = row.goalText,
            )
        }
    }

    fun resolveActivePlanDisplayTargets(
        planDay: CoreDietPlan.PlanDay?,
        resolved: CoreDietPlan.Resolved?,
    ): ActivePlanDisplayTargets? {
        val kcal = planDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
            ?: resolved?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
            ?: return null
        val protein = planDay?.proteinG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: resolved?.dayProteinG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: 0.0
        val carbs = planDay?.carbsG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: resolved?.dayCarbsG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: 0.0
        val fat = planDay?.fatG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: resolved?.dayFatG?.takeIf { it.isFinite() && it >= 0.0 }
            ?: 0.0
        return ActivePlanDisplayTargets(
            dayKcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
        )
    }

    fun sanitizeForecastWeeks(
        weeks: List<CoreDietPlan.Week>,
        maxWeeks: Int = 53,
    ): List<CoreDietPlan.Week> = weeks
        .asSequence()
        .filter { it.lowKg.isFinite() && it.midKg.isFinite() && it.highKg.isFinite() }
        .take(maxWeeks.coerceAtLeast(0))
        .toList()

    fun buildOrderedDietForms(
        suggestions: List<CoreDietPlan.Suggestion>,
        currentForm: String?,
    ): List<String> {
        val suggestedOrder = suggestions.map { it.form }.filter { it.isNotBlank() }
        val active = currentForm?.takeIf { it.isNotBlank() }
        return (suggestedOrder + DIET_PATTERNS + listOfNotNull(active)).distinct()
    }

    fun formatForecastRange(resolved: CoreDietPlan.Resolved): String {
        if (resolved.goalWeightKg == null) return "52-week projected weight band"
        val range = resolved.goalWeeks ?: return "Goal beyond 52-week window"
        return when {
            range.first == range.second && range.first == 1 -> "~1 week to goal"
            range.first == range.second -> "~${range.first} weeks to goal"
            else -> "~${range.first}–${range.second} weeks to goal"
        }
    }

    fun buildDietProgressSummary(
        progress: CoreDietPlan.Progress,
        resolved: CoreDietPlan.Resolved?,
    ): DietProgressSummary {
        val forecast = resolved
            ?.takeIf { it.goal != "maintain" && it.goal != "recomp" }
            ?.let { formatForecastRange(it) }

        return when (progress.kind) {
            "way" -> {
                val title = when (progress.stage) {
                    "quarter" -> "Quarter Way"
                    "half" -> "Halfway"
                    "threeQuarter" -> "Three-Quarters"
                    "goal" -> "Goal Reached"
                    else -> "On Track"
                }
                val detail = if (progress.stage == "goal") {
                    "Trend at ${formatKg(progress.trendKg)}"
                } else {
                    "${formatKg(progress.doneKg)} done · ${formatKg(progress.leftKg)} left"
                }
                val goalText = progress.goalKg?.let { formatKg(it) } ?: "—"
                val trajectory = "${formatKg(progress.startKg)} → ${formatKg(progress.trendKg)} → $goalText"
                DietProgressSummary(
                    kind = "way",
                    title = title,
                    detail = detail,
                    trajectoryLine = trajectory,
                    forecastLine = forecast,
                    fraction = progress.fraction.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 0f,
                    metrics = emptyList(),
                )
            }

            "hold" -> {
                val title = if (progress.inRange) "Holding Weight" else "Outside Target Band"
                val detail = when {
                    progress.inRange && progress.weeksInRange >= 1 ->
                        "${progress.weeksInRange} ${if (progress.weeksInRange == 1) "week" else "weeks"} in range around ${formatKg(progress.startKg)}"
                    progress.inRange ->
                        "Holding near ${formatKg(progress.startKg)}"
                    else ->
                        "Trend ${formatKg(progress.trendKg)} · ${formatKg(abs(progress.trendKg - progress.startKg))} from ${formatKg(progress.startKg)}"
                }
                DietProgressSummary(
                    kind = "hold",
                    title = title,
                    detail = detail,
                    trajectoryLine = "Start ${formatKg(progress.startKg)} · Trend ${formatKg(progress.trendKg)}",
                    forecastLine = null,
                    fraction = if (progress.inRange) 1f else 0.35f,
                    metrics = emptyList(),
                )
            }

            else -> {
                val title = if (progress.working) "Recomposition Active" else "Recomposition"
                val detail = when {
                    progress.working -> "Weight steady with body-composition or strength gains"
                    !progress.weightSteady -> "Weight shifted from baseline"
                    else -> "Holding baseline while tracking body & strength shifts"
                }
                val metrics = buildList {
                    add(
                        DietProgressMetric(
                            label = "WEIGHT",
                            valueText = "${formatKg(progress.trendKg)} (start ${formatKg(progress.startKg)})",
                            state = if (progress.weightSteady) RecompSignalState.POSITIVE else RecompSignalState.ATTENTION,
                        ),
                    )
                    when {
                        progress.bodyFatChange != null && progress.bodyFatChange.isFinite() -> add(
                            DietProgressMetric(
                                label = "BODY FAT",
                                valueText = "${formatSigned(progress.bodyFatChange, 1)} pp",
                                state = if (progress.bodyFatChange < -0.3) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL,
                            ),
                        )

                        progress.waistChangeCm != null && progress.waistChangeCm.isFinite() -> add(
                            DietProgressMetric(
                                label = "WAIST",
                                valueText = "${formatSigned(progress.waistChangeCm, 1)} cm",
                                state = if (progress.waistChangeCm < -0.5) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL,
                            ),
                        )

                        else -> add(
                            DietProgressMetric(
                                label = "BODY COMP",
                                valueText = "No body-fat or waist delta",
                                state = RecompSignalState.NEUTRAL,
                            ),
                        )
                    }
                    val strength = progress.strengthChangePercent?.takeIf { it.isFinite() }
                    if (strength != null) {
                        add(
                            DietProgressMetric(
                                label = "STRENGTH",
                                valueText = "${formatSigned(strength, 0)}%",
                                state = if (strength > 1.0) RecompSignalState.POSITIVE else RecompSignalState.NEUTRAL,
                            ),
                        )
                    } else {
                        add(
                            DietProgressMetric(
                                label = "STRENGTH",
                                valueText = "No strength delta yet",
                                state = RecompSignalState.NEUTRAL,
                            ),
                        )
                    }
                }
                DietProgressSummary(
                    kind = "recomp",
                    title = title,
                    detail = detail,
                    trajectoryLine = null,
                    forecastLine = null,
                    fraction = null,
                    metrics = metrics,
                )
            }
        }
    }

    fun switchBurnSource(
        plan: CoreDietPlan.Plan,
        useScale: Boolean,
    ): CoreDietPlan.Plan = plan.copy(
        burnSource = if (useScale) "scale" else "strap",
        adjustmentKcal = 0.0,
    )

    fun buildBurnCalibration(
        planDay: CoreDietPlan.PlanDay,
        plan: CoreDietPlan.Plan,
    ): BurnCalibrationSummary {
        val isOnScale = plan.burnSource == "scale"
        val real = planDay.realBurnKcal?.takeIf {
            planDay.expenditure == "estimate" && it.isFinite() && it > 0.0
        }
        val strap = planDay.strapKcal?.takeIf { it.isFinite() && it > 0.0 }
        val hasEstimate = real != null
        val top = maxOf(real ?: 0.0, strap ?: 0.0, 1.0)

        val comparisonLine = if (real != null) {
            GooseFoodEnergyModels.formatStrapBias(strap, real)
                ?: "Food + scale burn ${GooseFoodEnergyModels.formatKcalPerDay(real)}"
        } else {
            "Calibrating food + scale burn (${planDay.completeDays}/${planDay.needCompleteDays} complete days · ${planDay.weighIns ?: 0}/${planDay.needWeighIns} weigh-ins)"
        }
        val coverageLine = if (real != null) {
            "Based on ${planDay.completeDays} complete days"
        } else {
            "Mark complete days on Log and add weigh-ins to unlock scale burn"
        }
        val toggleLabel = if (isOnScale) "Base Plan on Strap Burn" else "Base Plan on Scale Burn"

        return BurnCalibrationSummary(
            isOnScale = isOnScale,
            hasEstimate = hasEstimate,
            realBurnKcal = real,
            strapKcal = strap,
            scaleFraction = if (real != null) (real / top).coerceIn(0.0, 1.0).toFloat() else 0f,
            strapFraction = if (strap != null) (strap / top).coerceIn(0.0, 1.0).toFloat() else 0f,
            comparisonLine = comparisonLine,
            coverageLine = coverageLine,
            toggleLabel = toggleLabel,
        )
    }

    fun formatWeeklyCheckIn(
        outcome: CoreDietPlan.Outcome,
        applied: Boolean,
    ): WeeklyCheckInSummary {
        val hold = outcome.hold
        if (hold != null) {
            val detail = when (hold) {
                "manualSteering" -> "Manual steering active — calories stay fixed."
                "tooEarly" -> "Plan started recently — holding target for initial calibration."
                "notAWeekYet" -> "Next weekly check-in runs 7 days after the previous update."
                "fewLoggedDays" -> "Log more complete days before adjusting daily calories."
                "fewWeighIns" -> "Add more weigh-ins for a stable weekly trend."
                else -> "Weight trend matches target pace — holding daily calories steady."
            }
            return WeeklyCheckInSummary(
                isHold = true,
                headline = "Holding Current Target",
                detail = detail,
                changeKcal = 0.0,
                applied = false,
            )
        }

        val delta = outcome.changeKcal.takeIf { it.isFinite() } ?: 0.0
        val rounded = abs(delta).roundToInt()
        val sign = if (delta < 0) "-" else "+"
        val headline = if (applied) {
            "Adjusted $sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d"
        } else {
            "Suggested $sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d"
        }
        val trendText = outcome.trendKgPerWeek?.takeIf { it.isFinite() }?.let { formatSigned(it, 2) + " kg/wk" }
        val plannedText = outcome.plannedKgPerWeek.takeIf { it.isFinite() }?.let { formatSigned(it, 2) + " kg/wk" }
        val detail = if (trendText != null && plannedText != null) {
            "$sign${GooseFoodEnergyModels.formatKcalInt(rounded)} kcal/d based on $trendText vs $plannedText target"
        } else {
            "Weekly adaptive steering update"
        }
        return WeeklyCheckInSummary(
            isHold = false,
            headline = headline,
            detail = detail,
            changeKcal = delta,
            applied = applied,
        )
    }

    fun formatAdviceCopy(advice: CoreDietPlan.Advice): AdviceUiCopy {
        val title = when (advice.kind) {
            "proteinLow" -> "Protein below target"
            "weighMore" -> "Add weigh-ins"
            "logMore" -> "Log complete days"
            "strengthStalled" -> "Strength plateaued"
            else -> "Consider diet break"
        }
        val detail = when (advice.kind) {
            "proteinLow" -> "Weekly average protein trailed plan target."
            "weighMore" -> "More weigh-ins improve adaptive TDEE precision."
            "logMore" -> "Mark complete eating days to keep expenditure calibrated."
            "strengthStalled" -> "Recent training strength flattened during deficit."
            else -> "Extended deficit fatigue — a 1–2 week maintenance break can restore adherence."
        }
        val actionLabel = when (advice.action) {
            "showProteinFoods" -> "Protein Breakdown"
            "openWeight" -> "Weigh In"
            "openLog" -> "Log Meal"
            "addKcal" -> "Raise Calories"
            else -> "Start Diet Break"
        }
        return AdviceUiCopy(title = title, detail = detail, actionLabel = actionLabel)
    }

    fun proteinGroupDisplay(group: String): Pair<String, String> = when (group) {
        "poultry" -> "Poultry" to "150 g cooked breast"
        "meat" -> "Lean Meat" to "150 g lean cut"
        "fish" -> "Fish & Seafood" to "150 g fillet"
        "dairy" -> "Dairy & Skyr" to "250 g Greek yogurt / skyr"
        "legumes" -> "Legumes & Tofu" to "200 g cooked lentils / tofu"
        else -> "Eggs" to "3 whole eggs"
    }

    fun goalLabel(goal: String): String = when (goal) {
        "maintain" -> "Maintain"
        "gain" -> "Gain"
        "recomp" -> "Recomp"
        else -> "Lose"
    }

    fun formLabel(form: String): String = when (form) {
        "mediterranean" -> "Mediterranean"
        "dash" -> "DASH"
        "highProtein" -> "High Protein"
        "flexitarian" -> "Flexitarian"
        "lowFat" -> "Low Fat"
        "lowCarb" -> "Low Carb"
        "keto" -> "Keto"
        "fasting168" -> "16:8 Fasting"
        "fasting52" -> "5:2 Fasting"
        "alternateDay" -> "Alternate Day"
        "alternateDayFull" -> "Alternate Day Full"
        else -> "Balanced"
    }

    fun formSummary(form: String): String = when (form) {
        "mediterranean" -> "Olive oil, fish, legumes & whole grains"
        "dash" -> "High potassium & fiber, lower sodium"
        "highProtein" -> "Elevated protein floor for lean mass"
        "flexitarian" -> "Plant-forward with flexible animal protein"
        "lowFat" -> "Higher carb allocation, restrained fat"
        "lowCarb" -> "Reduced carbs with higher fat & protein"
        "keto" -> "Very low carbohydrate allocation"
        "fasting168" -> "8-hour eating window, standard daily split"
        else -> "Even protein, carb & fat distribution"
    }

    fun suggestionReasonLabel(reason: String): String = when (reason) {
        "closestToYourLog" -> "MATCHES LOG"
        "keepsWhatYouLove" -> "FITS PREFERENCES"
        "likesRules" -> "STRUCTURED"
        "strength" -> "STRENGTH FOCUS"
        else -> "RECOMMENDED"
    }

    fun addonLabel(addon: String?): String = when (addon) {
        "pescatarian" -> "Pescatarian"
        "vegetarian" -> "Vegetarian"
        "vegan" -> "Vegan"
        else -> "Standard"
    }

    fun steeringLabel(steering: String): String = when (steering) {
        "caloriesOnly" -> "Calories Only"
        "manual" -> "Manual"
        else -> "Coached"
    }

    fun effortLabel(effort: String): String = when (effort) {
        "doable" -> "DOABLE"
        "demanding" -> "DEMANDING"
        "veryHard" -> "VERY HARD"
        else -> "STEADY"
    }

    fun planNoteText(note: String): String? = when (note) {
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

    fun weekdayShortLabel(iosWeekday: Int): String = when (iosWeekday) {
        1 -> "Sun"
        2 -> "Mon"
        3 -> "Tue"
        4 -> "Wed"
        5 -> "Thu"
        6 -> "Fri"
        7 -> "Sat"
        else -> "—"
    }

    fun formatKg(kg: Double): String {
        val safe = kg.takeIf { it.isFinite() } ?: return "—"
        val rounded = (safe * 10.0).roundToInt() / 10.0
        return String.format(Locale.US, "%.1f kg", if (rounded == 0.0) 0.0 else rounded)
    }

    fun formatSigned(value: Double, decimals: Int): String {
        val safe = value.takeIf { it.isFinite() } ?: return "—"
        val pattern = "%.${decimals.coerceIn(0, 2)}f"
        val mag = String.format(Locale.US, pattern, abs(safe))
        return when {
            safe > 0.0 -> "+$mag"
            safe < 0.0 -> "-$mag"
            else -> mag
        }
    }

    private fun formatCompactDecimal(value: Double): String =
        if (abs(value - value.roundToInt()) < 0.05) {
            value.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.1f", value)
        }
}

// =============================================================================
// OFF-MAIN DATA SNAPSHOT FOR PLAN TAB
// =============================================================================

private data class FoodPlanTabSnapshot(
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
)

private suspend fun loadFoodPlanTabSnapshot(
    context: Context,
    dayKey: String,
    zone: ZoneId,
): FoodPlanTabSnapshot {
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
    val burnForPlan = energyPlan?.measuredMeanKcal
        ?: energyPlan?.allDaysMeanKcal
        ?: energyPlan?.formulaTdeeKcal
    val kcalPerKg = energyPlan?.observedKcalPerKg
    val burnedByDay = energyPlan?.burnedByDay.orEmpty()

    val loadedPlan = runCatchingCancellable { CoreDietPlan.load(context) }.getOrNull()
    var plan = loadedPlan
    var weeklyOutcome: CoreDietPlan.Outcome? = null
    var weeklyAutoApplied = false
    if (loadedPlan != null && loadedPlan.lastAdjustedDay != todayKey) {
        val outcome = runCatchingCancellable {
            CoreDietPlan.weekly(loadedPlan, person, burnForPlan, kcalPerKg)
        }.getOrNull()
        weeklyOutcome = outcome
        if (outcome != null && outcome.hold == null && loadedPlan.mode == "simple" && loadedPlan.steering == "coached") {
            val updated = loadedPlan.copy(
                adjustmentKcal = loadedPlan.adjustmentKcal + outcome.changeKcal,
                lastAdjustedDay = todayKey,
            )
            runCatchingCancellable { CoreDietPlan.save(context, updated) }
            plan = updated
            weeklyAutoApplied = true
        }
    }

    val resolved = plan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.resolve(p, person, burnForPlan, kcalPerKg, dayKey)
        }.getOrNull()
    }
    val planDay = plan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.day(p, person, burnForPlan, kcalPerKg, burnedByDay, dayKey, dismissed)
        }.getOrNull()
    }
    val progress = plan?.takeIf { !it.hideNumbers }?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.progress(p, person, body = true)
        }.getOrNull()
    }
    val advice = plan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.advice(context, p, person, burnForPlan, kcalPerKg, burnedByDay, dismissed)
        }.getOrNull()
    }

    val targetKcal = planDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: resolved?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: burnForPlan

    val weekNutrients = runCatchingCancellable {
        CoreFood.nutrients(
            day = dayKey,
            sex = sex,
            age = age,
            weightKg = weightKg,
            heightCm = heightCm,
            energyKcal = targetKcal,
            span = NutrientSpan.WEEK.wire,
        )
    }.getOrNull()
    val dayNutrients = runCatchingCancellable {
        CoreFood.nutrients(
            day = dayKey,
            sex = sex,
            age = age,
            weightKg = weightKg,
            heightCm = heightCm,
            energyKcal = targetKcal,
            span = NutrientSpan.DAY.wire,
        )
    }.getOrNull()

    val weekWithScore = runCatchingCancellable {
        CoreFood.week(day = dayKey, today = todayKey, withScore = true, sex = sex)
    }.getOrNull()

    val prefs = FoodDataPrefs(context)
    val pinned = GooseFoodPlanModels.normalizePinnedNutrients(prefs.pinnedNutrients)
    val mode = prefs.mode

    return FoodPlanTabSnapshot(
        dayKey = dayKey,
        todayKey = todayKey,
        person = person,
        burnForPlan = burnForPlan,
        kcalPerKg = kcalPerKg,
        plan = plan,
        resolved = resolved,
        planDay = planDay,
        progress = progress,
        weeklyOutcome = weeklyOutcome,
        weeklyAutoApplied = weeklyAutoApplied,
        advice = advice,
        weekNutrients = weekNutrients,
        dayNutrients = dayNutrients,
        pinnedNutrients = pinned,
        weekWithScore = weekWithScore,
        foodDataMode = mode,
    )
}

// =============================================================================
// TAB 3 — PLAN COMPOSABLE
// =============================================================================

@Composable
fun GooseFoodPlanTab(
    dayKey: String,
    onMutated: () -> Unit,
    onOpenFoodSettings: () -> Unit,
    onOpenWeighIn: () -> Unit = {},
    onOpenLogMeal: () -> Unit = {},
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    var localRevision by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<FoodPlanTabSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }

    var nutrientSpan by rememberSaveable { mutableStateOf(NutrientSpan.WEEK) }
    var allNutrientsExpanded by rememberSaveable { mutableStateOf(false) }
    var expandedNutrientKey by remember { mutableStateOf<String?>(null) }

    var setupOpen by remember { mutableStateOf(false) }
    var endPlanConfirmOpen by remember { mutableStateOf(false) }
    var proteinBreakdownOpen by remember { mutableStateOf(false) }
    var localWeeklyOutcome by remember { mutableStateOf<CoreDietPlan.Outcome?>(null) }
    var localWeeklyApplied by remember { mutableStateOf(false) }
    var weeklyMutating by remember { mutableStateOf(false) }

    LaunchedEffect(dayKey, coreRevision, localRevision) {
        val loaded = withContext(Dispatchers.IO) {
            loadFoodPlanTabSnapshot(context, dayKey, zone)
        }
        snapshot = loaded
        if (loaded.plan == null) {
            localWeeklyOutcome = null
            localWeeklyApplied = false
        } else if (loaded.weeklyOutcome != null) {
            localWeeklyOutcome = loaded.weeklyOutcome
            localWeeklyApplied = loaded.weeklyAutoApplied
        }
        loading = false
        if (loaded.weeklyAutoApplied) {
            onMutated()
        }
    }

    fun mutatePlan(
        onDone: (Boolean) -> Unit = {},
        block: suspend () -> Boolean,
    ) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    CoreRead.open(context)
                    block()
                }.getOrDefault(false)
            }
            onDone(ok)
            if (ok) {
                localRevision++
                onMutated()
            }
        }
    }

    val snap = snapshot
    if (snap == null && loading) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.TopStart,
        ) {
            GooseStatusStrip(
                title = "Loading adaptive plan & micronutrients",
                detail = dayKey,
                dotColor = tokens.contentTertiary,
            )
        }
        return
    }

    if (snap == null) return

    val listState = rememberLazyListState()
    val activePlan = snap.plan
    val activeReport = if (nutrientSpan == NutrientSpan.WEEK) snap.weekNutrients else snap.dayNutrients
    val rowsByKey = remember(activeReport) {
        activeReport?.rows?.associateBy { it.nutrient }.orEmpty()
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Active Adaptive Diet Plan (only promoted to top when actively configured)
        if (activePlan != null) {
            item(key = "active_diet_plan", contentType = "active_plan") {
                ActiveDietPlanSection(
                    plan = activePlan,
                    resolved = snap.resolved,
                    planDay = snap.planDay,
                    progress = snap.progress,
                    weeklyOutcome = localWeeklyOutcome,
                    weeklyApplied = localWeeklyApplied,
                    weeklyMutating = weeklyMutating,
                    adviceReport = snap.advice,
                    onWeekAccept = {
                        if (weeklyMutating) return@ActiveDietPlanSection
                        val outcome = localWeeklyOutcome ?: return@ActiveDietPlanSection
                        weeklyMutating = true
                        mutatePlan(
                            onDone = { ok ->
                                weeklyMutating = false
                                if (ok) localWeeklyApplied = true
                            },
                        ) {
                            val latest = CoreDietPlan.load(context) ?: return@mutatePlan false
                            val updated = latest.copy(
                                adjustmentKcal = latest.adjustmentKcal + outcome.changeKcal,
                                lastAdjustedDay = snap.todayKey,
                            )
                            CoreDietPlan.save(context, updated)
                            true
                        }
                    },
                    onWeekKeepOrUndo = {
                        if (weeklyMutating) return@ActiveDietPlanSection
                        val outcome = localWeeklyOutcome ?: return@ActiveDietPlanSection
                        val wasApplied = localWeeklyApplied
                        weeklyMutating = true
                        mutatePlan(
                            onDone = { ok ->
                                weeklyMutating = false
                                if (ok) {
                                    localWeeklyOutcome = null
                                    localWeeklyApplied = false
                                }
                            },
                        ) {
                            val latest = CoreDietPlan.load(context) ?: return@mutatePlan false
                            val restoredAdj = if (wasApplied) {
                                latest.adjustmentKcal - outcome.changeKcal
                            } else {
                                latest.adjustmentKcal
                            }
                            val updated = latest.copy(
                                adjustmentKcal = restoredAdj,
                                lastAdjustedDay = snap.todayKey,
                            )
                            CoreDietPlan.save(context, updated)
                            true
                        }
                    },
                    onSwitchBurnSource = { useScale ->
                        mutatePlan(
                            onDone = { ok ->
                                if (ok) {
                                    localWeeklyOutcome = null
                                    localWeeklyApplied = false
                                }
                            },
                        ) {
                            val latest = CoreDietPlan.load(context) ?: activePlan
                            val updated = GooseFoodPlanModels.switchBurnSource(latest, useScale)
                            CoreDietPlan.save(context, updated)
                            true
                        }
                    },
                    onAdviceAction = { adviceItem ->
                        when (adviceItem.action) {
                            "showProteinFoods" -> proteinBreakdownOpen = true
                            "openWeight" -> onOpenWeighIn()
                            "openLog" -> onOpenLogMeal()
                            else -> mutatePlan {
                                val updated = CoreDietPlan.applyAdvice(activePlan, adviceItem)
                                if (updated != null) {
                                    CoreDietPlan.save(context, updated)
                                    snap.advice?.week?.let { week ->
                                        CoreDietPlan.dismissAdvice(context, week, adviceItem.kind)
                                    }
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    },
                    onAdviceDismiss = { adviceItem ->
                        val week = snap.advice?.week ?: return@ActiveDietPlanSection
                        mutatePlan {
                            CoreDietPlan.dismissAdvice(context, week, adviceItem.kind)
                            true
                        }
                    },
                    onToggleActiveDays = { enabled ->
                        mutatePlan {
                            CoreDietPlan.save(context, activePlan.copy(activeDays = enabled))
                            true
                        }
                    },
                    onToggleHideNumbers = { hide ->
                        mutatePlan {
                            CoreDietPlan.save(context, activePlan.copy(hideNumbers = hide))
                            true
                        }
                    },
                    onEditPlan = { setupOpen = true },
                    onEndPlan = { endPlanConfirmOpen = true },
                )
            }
        }

        // 2. WEEKLY NUTRITION QUALITY — ALWAYS-VISIBLE 160dp AHEI-2010 BUTTERFLY CHART
        item(key = "ahei_quality_butterfly", contentType = "ahei_butterfly") {
            AheiScoreSection(
                week = snap.weekWithScore,
                male = snap.person.sex.equals("male", ignoreCase = true),
            )
        }

        // 3. EFSA MICRONUTRIENT INSTRUMENT PANEL (PINNED + VIRTUALIZED 33 NUTRIENTS)
        item(key = "efsa_micronutrients_header", contentType = "efsa_header") {
            EfsaMicronutrientSection(
                weekReport = snap.weekNutrients,
                dayReport = snap.dayNutrients,
                span = nutrientSpan,
                onSelectSpan = { nutrientSpan = it },
                pinnedKeys = snap.pinnedNutrients,
                allExpanded = allNutrientsExpanded,
                onToggleAllExpanded = { allNutrientsExpanded = !allNutrientsExpanded },
                expandedNutrientKey = expandedNutrientKey,
                onToggleNutrientExpand = { key ->
                    expandedNutrientKey = if (expandedNutrientKey == key) null else key
                },
                onTogglePin = { key ->
                    mutatePlan {
                        FoodDataPrefs(context).togglePinnedNutrient(key)
                        true
                    }
                },
            )
        }

        if (allNutrientsExpanded) {
            EfsaNutrientGroup.entries.forEach { group ->
                item(key = "efsa_group_${group.name}", contentType = "efsa_group_hdr") {
                    Text(
                        text = group.label,
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                itemsIndexed(
                    items = group.keys,
                    key = { idx, key -> "efsa_row_${group.name}_${key}_$idx" },
                    contentType = { _, _ -> "efsa_row" },
                ) { idx, key ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument)
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        NutrientMetricRow(
                            key = key,
                            row = rowsByKey[key],
                            span = nutrientSpan,
                            isPinned = key in snap.pinnedNutrients,
                            expanded = expandedNutrientKey == key,
                            showPinAction = true,
                            onToggleExpand = {
                                expandedNutrientKey = if (expandedNutrientKey == key) null else key
                            },
                            onTogglePin = {
                                mutatePlan {
                                    FoodDataPrefs(context).togglePinnedNutrient(key)
                                    true
                                }
                            },
                        )
                        if (idx < group.keys.lastIndex) {
                            Spacer(Modifier.height(6.dp))
                            GooseHairlineDivider(color = tokens.borderHairline)
                        }
                    }
                }
            }
        }

        // 4. CONFIGURE ADAPTIVE DIET PLAN (below Quality & Micronutrients when not configured)
        if (activePlan == null) {
            item(key = "configure_adaptive_diet_plan", contentType = "configure_plan") {
                GooseInstrumentPanel(
                    title = "ADAPTIVE DIET PLAN",
                    trailing = "OPTIONAL",
                    trailingColor = tokens.contentTertiary,
                ) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Tune,
                        iconTint = tokens.contentSecondary,
                        title = "Configure Adaptive Diet Plan",
                        subtitle = "Weekly goal, dietary pattern & scale-calibrated steering",
                        trailingText = "Set up",
                        onClick = { setupOpen = true },
                        subtitleMaxLines = 2,
                    )
                }
            }
        }

        // 5. OFFLINE FOOD DATA & SYNC FOOTER ROW
        item(key = "food_data_sync", contentType = "food_data_sync") {
            GooseInstrumentPanel(
                title = "FOOD DATA & SYNC",
                trailing = foodDataModeBadge(snap.foodDataMode),
                trailingColor = if (snap.foodDataMode == FoodDataPrefs.NONE) {
                    tokens.signalRecoveryHigh
                } else {
                    tokens.contentSecondary
                },
            ) {
                GooseHairlineRow(
                    icon = Icons.Rounded.Tune,
                    iconTint = tokens.contentSecondary,
                    title = "Food Settings & CSV Import",
                    subtitle = foodDataModeDetail(snap.foodDataMode),
                    trailingText = "Open",
                    onClick = onOpenFoodSettings,
                    subtitleMaxLines = 2,
                )
            }
        }
    }

    if (setupOpen) {
        GooseDietSetupSheet(
            existingPlan = snap.plan,
            person = snap.person,
            burnKcal = snap.burnForPlan,
            kcalPerKg = snap.kcalPerKg,
            todayKey = snap.todayKey,
            onDismiss = { setupOpen = false },
            onSaved = { savedPlan ->
                setupOpen = false
                mutatePlan(
                    onDone = { ok ->
                        if (ok) {
                            localWeeklyOutcome = null
                            localWeeklyApplied = false
                        }
                    },
                ) {
                    CoreDietPlan.save(context, savedPlan)
                    true
                }
            },
        )
    }

    if (endPlanConfirmOpen) {
        AlertDialog(
            onDismissRequest = { endPlanConfirmOpen = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = {
                Text(
                    text = "End Adaptive Diet Plan",
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                )
            },
            text = {
                Text(
                    text = "Logged meals and weigh-ins remain intact. Daily calorie targets will revert to baseline goals.",
                    style = GooseType.Body.copy(color = tokens.contentSecondary),
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GooseGhostButton(
                        text = "Cancel",
                        onClick = { endPlanConfirmOpen = false },
                        accent = tokens.contentPrimary,
                        containerColor = tokens.surfaceElevated,
                        borderColor = tokens.borderGridRule,
                        modifier = Modifier.weight(1f),
                    )
                    GooseGhostButton(
                        text = "End Plan",
                        onClick = {
                            endPlanConfirmOpen = false
                            mutatePlan(
                                onDone = { ok ->
                                    if (ok) {
                                        localWeeklyOutcome = null
                                        localWeeklyApplied = false
                                    }
                                },
                            ) {
                                CoreDietPlan.save(context, null)
                                true
                            }
                        },
                        accent = tokens.signalWarning,
                        containerColor = tokens.surfaceInstrument,
                        borderColor = tokens.signalWarning.copy(alpha = 0.55f),
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }

    if (proteinBreakdownOpen) {
        snap.advice?.let { report ->
            ProteinGapBreakdownDialog(
                report = report,
                onDismiss = { proteinBreakdownOpen = false },
            )
        }
    }
}

private fun foodDataModeBadge(mode: String): String = when (mode) {
    FoodDataPrefs.PACKS -> "PACKS"
    FoodDataPrefs.ONLINE -> "ONLINE"
    else -> "OFFLINE BLS"
}

private fun foodDataModeDetail(mode: String): String = when (mode) {
    FoodDataPrefs.PACKS -> "Downloaded country packs · Health Connect · Nutrition CSV"
    FoodDataPrefs.ONLINE -> "Open Food Facts online · Health Connect · Nutrition CSV"
    else -> "Offline BLS catalog · Health Connect · Nutrition CSV"
}

// =============================================================================
// ACTIVE DIET PLAN SECTION
// =============================================================================

@Composable
private fun ActiveDietPlanSection(
    plan: CoreDietPlan.Plan,
    resolved: CoreDietPlan.Resolved?,
    planDay: CoreDietPlan.PlanDay?,
    progress: CoreDietPlan.Progress?,
    weeklyOutcome: CoreDietPlan.Outcome?,
    weeklyApplied: Boolean,
    weeklyMutating: Boolean,
    adviceReport: CoreDietPlan.AdviceReport?,
    onWeekAccept: () -> Unit,
    onWeekKeepOrUndo: () -> Unit,
    onSwitchBurnSource: (Boolean) -> Unit,
    onAdviceAction: (CoreDietPlan.Advice) -> Unit,
    onAdviceDismiss: (CoreDietPlan.Advice) -> Unit,
    onToggleActiveDays: (Boolean) -> Unit,
    onToggleHideNumbers: (Boolean) -> Unit,
    onEditPlan: () -> Unit,
    onEndPlan: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val goal = resolved?.goal ?: plan.goal
    val displayTargets = remember(planDay, resolved) {
        GooseFoodPlanModels.resolveActivePlanDisplayTargets(planDay, resolved)
    }
    val summaryMeta = buildList {
        add(GooseFoodPlanModels.formLabel(plan.form))
        plan.addon?.let { add(GooseFoodPlanModels.addonLabel(it)) }
        if (goal != "maintain" && goal != "recomp" && !plan.hideNumbers && resolved != null) {
            add("${String.format(Locale.US, "%.2f", resolved.pacePercent)}%/wk")
        }
        add(GooseFoodPlanModels.steeringLabel(plan.steering))
    }.joinToString(" · ")

    // Plan Header + Progress Telemetry + 52-week Forecast
    GooseInstrumentPanel(
        title = "ADAPTIVE DIET PLAN",
        trailing = GooseFoodPlanModels.goalLabel(goal).uppercase(Locale.US),
        trailingColor = tokens.contentPrimary,
    ) {
        Text(
            text = summaryMeta,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (!plan.hideNumbers && displayTargets != null) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = GooseFoodEnergyModels.formatKcalRounded(displayTargets.dayKcal),
                        style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "KCAL/DAY",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                resolved?.let { r ->
                    Text(
                        text = GooseFoodPlanModels.effortLabel(r.effort),
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlanMacroCell("PROTEIN", "${GooseFoodEnergyModels.safeNonNegInt(displayTargets.proteinG)}g", tokens.signalRecoveryHigh, Modifier.weight(1f))
                PlanMacroCell("CARBS", "${GooseFoodEnergyModels.safeNonNegInt(displayTargets.carbsG)}g", tokens.signalStrain, Modifier.weight(1f))
                PlanMacroCell("FAT", "${GooseFoodEnergyModels.safeNonNegInt(displayTargets.fatG)}g", tokens.signalRecoveryMid, Modifier.weight(1f))
            }
        }

        // Progress Telemetry (`way`, `hold`, `recomp`)
        if (progress != null && !plan.hideNumbers) {
            val progSummary = remember(progress, resolved) {
                GooseFoodPlanModels.buildDietProgressSummary(progress, resolved)
            }
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(12.dp))
            DietProgressTelemetryBlock(progSummary)
        }

        // 52-Week Forecast Band Chart
        if (!plan.hideNumbers && resolved != null && resolved.goal != "maintain" && resolved.weeks.size >= 2) {
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "52-WEEK FORECAST",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = GooseFoodPlanModels.formatForecastRange(resolved),
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            Spacer(Modifier.height(8.dp))
            ForecastConfidenceBandChart(
                weeks = resolved.weeks,
                goalWeightKg = resolved.goalWeightKg,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(112.dp),
            )
        }

        // Weekly Check-In Card
        if (weeklyOutcome != null) {
            val checkIn = remember(weeklyOutcome, weeklyApplied) {
                GooseFoodPlanModels.formatWeeklyCheckIn(weeklyOutcome, weeklyApplied)
            }
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(12.dp))
            WeeklyCheckInBlock(
                summary = checkIn,
                busy = weeklyMutating,
                onAccept = onWeekAccept,
                onKeepOrUndo = onWeekKeepOrUndo,
            )
        }

        // Strap vs Scale Burn Calibration
        if (!plan.hideNumbers && plan.steering != "manual" && planDay != null) {
            val burn = remember(planDay, plan) {
                GooseFoodPlanModels.buildBurnCalibration(planDay, plan)
            }
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(12.dp))
            BurnCalibrationBlock(
                summary = burn,
                onToggleScale = { onSwitchBurnSource(!burn.isOnScale) },
            )
        }

        // Actionable Weekly Advice (<= 3 rows)
        val suggestions = adviceReport?.suggestions.orEmpty().take(3)
        if (suggestions.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "WEEKLY ADVICE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Spacer(Modifier.height(8.dp))
            suggestions.forEachIndexed { idx, item ->
                val copy = remember(item) { GooseFoodPlanModels.formatAdviceCopy(item) }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = copy.title,
                        style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    )
                    Text(
                        text = copy.detail,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GooseGhostButton(
                            text = copy.actionLabel,
                            onClick = { onAdviceAction(item) },
                            accent = tokens.contentPrimary,
                            containerColor = tokens.surfaceElevated,
                            borderColor = tokens.borderGridRule,
                        )
                        GooseGhostButton(
                            text = "Dismiss",
                            onClick = { onAdviceDismiss(item) },
                            accent = tokens.contentSecondary,
                            containerColor = tokens.surfaceInstrument,
                            borderColor = tokens.borderHairline,
                        )
                    }
                }
                if (idx < suggestions.lastIndex) {
                    Spacer(Modifier.height(10.dp))
                    GooseHairlineDivider(color = tokens.borderHairline)
                    Spacer(Modifier.height(10.dp))
                }
            }
        }

        // Quick Toggles & Edit/End Actions
        Spacer(Modifier.height(14.dp))
        GooseHairlineDivider(color = tokens.borderHairline)
        Spacer(Modifier.height(8.dp))
        if (plan.steering != "manual") {
            PlanSwitchRow(
                title = "Active-day extra allowance",
                subtitle = "Add calories on higher-burn days",
                checked = plan.activeDays == true,
                onCheckedChange = onToggleActiveDays,
            )
        }
        PlanSwitchRow(
            title = "Hide calorie numbers",
            subtitle = "Keep steering active while hiding numeric targets",
            checked = plan.hideNumbers,
            onCheckedChange = onToggleHideNumbers,
        )

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GooseGhostButton(
                text = "Edit Plan",
                onClick = onEditPlan,
                accent = tokens.contentPrimary,
                containerColor = tokens.surfaceElevated,
                borderColor = tokens.borderGridRule,
                modifier = Modifier.weight(1f),
            )
            GooseGhostButton(
                text = "End Plan",
                onClick = onEndPlan,
                accent = tokens.signalWarning,
                containerColor = tokens.surfaceInstrument,
                borderColor = tokens.signalWarning.copy(alpha = 0.45f),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun PlanMacroCell(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(text = label, style = GooseType.MonoLabel.copy(color = accent), maxLines = 1)
        Text(text = value, style = GooseType.MonoValue.copy(color = tokens.contentPrimary), maxLines = 1)
    }
}

@Composable
private fun DietProgressTelemetryBlock(summary: DietProgressSummary) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "PROGRESS",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = summary.title.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = tokens.signalRecoveryHigh),
            )
        }
        Text(
            text = summary.detail,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
        )
        summary.trajectoryLine?.let { line ->
            Text(
                text = line,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }
        summary.fraction?.let { frac ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(GooseShapes.Hairline)
                    .background(tokens.trackSubtle),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(frac.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(tokens.signalRecoveryHigh),
                )
            }
        }
        if (summary.metrics.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            summary.metrics.forEach { m ->
                val color = when (m.state) {
                    RecompSignalState.POSITIVE -> tokens.signalRecoveryHigh
                    RecompSignalState.ATTENTION -> tokens.signalWarning
                    RecompSignalState.NEUTRAL -> tokens.contentSecondary
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(text = m.label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                    Text(text = m.valueText, style = GooseType.MonoCaption.copy(color = color))
                }
            }
        }
    }
}

@Composable
private fun WeeklyCheckInBlock(
    summary: WeeklyCheckInSummary,
    busy: Boolean,
    onAccept: () -> Unit,
    onKeepOrUndo: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "WEEKLY CHECK-IN",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Text(
            text = summary.headline,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
        )
        Text(
            text = summary.detail,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        if (!summary.isHold) {
            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (summary.applied) {
                    GooseGhostButton(
                        text = "Undo",
                        enabled = !busy,
                        onClick = onKeepOrUndo,
                        accent = tokens.signalWarning,
                        containerColor = tokens.surfaceInstrument,
                        borderColor = tokens.signalWarning.copy(alpha = 0.5f),
                    )
                } else {
                    GoosePrimaryButton(
                        text = "Accept",
                        enabled = !busy,
                        onClick = onAccept,
                        modifier = Modifier.weight(1f),
                    )
                    GooseGhostButton(
                        text = "Keep",
                        enabled = !busy,
                        onClick = onKeepOrUndo,
                        accent = tokens.contentPrimary,
                        containerColor = tokens.surfaceElevated,
                        borderColor = tokens.borderGridRule,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun BurnCalibrationBlock(
    summary: BurnCalibrationSummary,
    onToggleScale: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "BURN CALIBRATION",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = if (summary.isOnScale) "SOURCE: SCALE" else "SOURCE: STRAP",
                style = GooseType.MonoLabel.copy(
                    color = if (summary.isOnScale) tokens.signalRecoveryHigh else tokens.signalStrain,
                ),
            )
        }
        if (summary.hasEstimate && summary.realBurnKcal != null) {
            BurnBarLine(
                label = "FOOD + SCALE REAL BURN",
                valueText = GooseFoodEnergyModels.formatKcalPerDay(summary.realBurnKcal),
                fraction = summary.scaleFraction,
                accent = tokens.signalRecoveryHigh,
            )
            summary.strapKcal?.let { strap ->
                BurnBarLine(
                    label = "MG STRAP BURN",
                    valueText = GooseFoodEnergyModels.formatKcalPerDay(strap),
                    fraction = summary.strapFraction,
                    accent = tokens.signalStrain,
                )
            }
        }
        Text(
            text = summary.comparisonLine,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
        )
        Text(
            text = summary.coverageLine,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        if (summary.hasEstimate || summary.isOnScale) {
            GooseGhostButton(
                text = summary.toggleLabel,
                onClick = onToggleScale,
                accent = tokens.contentPrimary,
                containerColor = tokens.surfaceElevated,
                borderColor = tokens.borderGridRule,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun BurnBarLine(
    label: String,
    valueText: String,
    fraction: Float,
    accent: Color,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
            Text(text = valueText, style = GooseType.MonoValue.copy(color = tokens.contentPrimary))
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(GooseShapes.Hairline)
                .background(tokens.trackSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(accent),
            )
        }
    }
}

@Composable
private fun ForecastConfidenceBandChart(
    weeks: List<CoreDietPlan.Week>,
    goalWeightKg: Double?,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val shown = remember(weeks) { GooseFoodPlanModels.sanitizeForecastWeeks(weeks) }
    if (shown.size < 2) return

    val bandColor = tokens.signalRecoveryHigh.copy(alpha = 0.22f)
    val lineColor = tokens.signalRecoveryHigh
    val goalColor = tokens.contentSecondary
    val ruleColor = tokens.borderGridRule

    val cacheModifier = remember(shown, goalWeightKg, bandColor, lineColor, goalColor, ruleColor) {
        Modifier.drawWithCache {
            val allVals = buildList {
                shown.forEach { w ->
                    if (w.lowKg.isFinite()) add(w.lowKg)
                    if (w.highKg.isFinite()) add(w.highKg)
                    if (w.midKg.isFinite()) add(w.midKg)
                }
                goalWeightKg?.takeIf { it.isFinite() }?.let { add(it) }
            }
            val minVal = (allVals.minOrNull() ?: 60.0) - 1.0
            val maxVal = (allVals.maxOrNull() ?: 80.0) + 1.0
            val span = (maxVal - minVal).coerceAtLeast(1.0)
            val padTop = 6.dp.toPx()
            val padBot = 6.dp.toPx()
            val usableH = (size.height - padTop - padBot).coerceAtLeast(1f)
            val count = shown.size

            fun xAt(i: Int): Float = size.width * i.toFloat() / (count - 1).coerceAtLeast(1).toFloat()
            fun yAt(v: Double): Float {
                val norm = ((v - minVal) / span).coerceIn(0.0, 1.0)
                return (padTop + usableH * (1.0 - norm)).toFloat()
            }

            val bandPath = Path().apply {
                moveTo(xAt(0), yAt(shown[0].highKg))
                for (i in 1 until count) {
                    lineTo(xAt(i), yAt(shown[i].highKg))
                }
                for (i in count - 1 downTo 0) {
                    lineTo(xAt(i), yAt(shown[i].lowKg))
                }
                close()
            }
            val midPath = Path().apply {
                moveTo(xAt(0), yAt(shown[0].midKg))
                for (i in 1 until count) {
                    lineTo(xAt(i), yAt(shown[i].midKg))
                }
            }
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
            val goalY = goalWeightKg?.takeIf { it.isFinite() }?.let { yAt(it) }
            val strokeStyle = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

            onDrawBehind {
                drawLine(
                    color = ruleColor,
                    start = Offset(0f, size.height - 0.5.dp.toPx()),
                    end = Offset(size.width, size.height - 0.5.dp.toPx()),
                    strokeWidth = 0.5.dp.toPx(),
                )
                drawPath(path = bandPath, color = bandColor)
                if (goalY != null) {
                    drawLine(
                        color = goalColor,
                        start = Offset(0f, goalY),
                        end = Offset(size.width, goalY),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashEffect,
                    )
                }
                drawPath(path = midPath, color = lineColor, style = strokeStyle)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = modifier.then(cacheModifier))
        val first = shown.first()
        val last = shown.last()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "W0 ${GooseFoodPlanModels.formatKg(first.midKg)}",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
            goalWeightKg?.let { g ->
                Text(
                    text = "GOAL ${GooseFoodPlanModels.formatKg(g)}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            Text(
                text = "W${last.week} ${GooseFoodPlanModels.formatKg(last.midKg)}",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun PlanSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
            Text(text = subtitle, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.contentOnPrimarySurface,
                checkedTrackColor = tokens.contentPrimary,
                uncheckedThumbColor = tokens.contentSecondary,
                uncheckedTrackColor = tokens.surfaceSlab,
                uncheckedBorderColor = tokens.borderGridRule,
            ),
        )
    }
}

// =============================================================================
// 4-STEP LAYER B DIET PLAN SETUP SHEET
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseDietSetupSheet(
    existingPlan: CoreDietPlan.Plan?,
    person: CoreDietPlan.Person,
    burnKcal: Double?,
    kcalPerKg: Double?,
    todayKey: String,
    onDismiss: () -> Unit,
    onSaved: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var step by rememberSaveable { mutableIntStateOf(0) }
    var draft by remember(existingPlan) {
        mutableStateOf(
            existingPlan ?: CoreDietPlan.Plan(
                goal = "lose",
                mode = "simple",
                pacePercent = 0.5,
                form = "balanced",
                steering = "coached",
                startDay = todayKey,
                startWeightKg = person.weightKg,
            ),
        )
    }
    var resolved by remember { mutableStateOf<CoreDietPlan.Resolved?>(null) }
    var suggestions by remember { mutableStateOf<List<CoreDietPlan.Suggestion>>(emptyList()) }
    var training by remember { mutableStateOf(CoreDietPlan.Training(emptyList(), emptyList())) }

    LaunchedEffect(Unit) {
        val loadedTraining = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(context) }.getOrDefault(emptyList())
            runCatchingCancellable { CoreDietPlan.training(dismissed) }
                .getOrDefault(CoreDietPlan.Training(emptyList(), emptyList()))
        }
        training = loadedTraining
        if (draft.trainingWeekdays == null && loadedTraining.usualWeekdays.isNotEmpty()) {
            draft = draft.copy(trainingWeekdays = loadedTraining.usualWeekdays)
        }
    }

    LaunchedEffect(draft) {
        resolved = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            runCatchingCancellable {
                CoreDietPlan.resolve(draft, person, burnKcal, kcalPerKg, todayKey)
            }.getOrNull()
        }
    }

    LaunchedEffect(draft.strength, draft.mode) {
        suggestions = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            runCatchingCancellable {
                CoreDietPlan.suggest(draft.keep, likesRules = false, strength = draft.strength, mode = draft.mode)
            }.getOrDefault(emptyList())
        }
    }

    val stepTitles = listOf("Goal & Pace", "Pattern & Addon", "Training Cycling", "Review & Steering")

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header + 4-step progress strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "STEP ${step + 1} OF 4",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = stepTitles[step],
                        style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                    )
                }
                resolved?.let { r ->
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${GooseFoodEnergyModels.formatKcalRounded(r.averageKcal)} kcal/d",
                            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        )
                        Text(
                            text = GooseFoodPlanModels.effortLabel(r.effort),
                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (i in 0..3) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(3.dp)
                            .clip(GooseShapes.Hairline)
                            .background(if (i <= step) tokens.contentPrimary else tokens.trackSubtle),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (step) {
                    0 -> SetupStepGoalAndPace(
                        draft = draft,
                        person = person,
                        usualWeekdays = training.usualWeekdays,
                        onUpdate = { draft = it },
                    )

                    1 -> SetupStepPatternAndAddon(
                        draft = draft,
                        suggestions = suggestions,
                        onUpdate = { draft = it },
                    )

                    2 -> SetupStepTrainingCycling(
                        draft = draft,
                        training = training,
                        onUpdate = { draft = it },
                    )

                    else -> SetupStepReviewAndSteering(
                        draft = draft,
                        resolved = resolved,
                        onUpdate = { draft = it },
                    )
                }
            }

            GooseHairlineDivider(color = tokens.borderHairline)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GooseGhostButton(
                    text = if (step == 0) "Cancel" else "Back",
                    onClick = {
                        if (step == 0) onDismiss() else step--
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceElevated,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = if (step < 3) "Next" else "Start Plan",
                    onClick = {
                        if (step < 3) {
                            step++
                        } else {
                            val resetStart = existingPlan == null ||
                                existingPlan.goal != draft.goal ||
                                existingPlan.form != draft.form
                            val finalPlan = draft.copy(
                                startWeightKg = person.weightKg,
                                startDay = if (resetStart) todayKey else draft.startDay,
                            )
                            onSaved(finalPlan)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SetupStepGoalAndPace(
    draft: CoreDietPlan.Plan,
    person: CoreDietPlan.Person,
    usualWeekdays: List<Int>,
    onUpdate: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Text(
        text = "GOAL",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GooseFoodPlanModels.DIET_GOALS.forEach { (wire, label) ->
            val selected = draft.goal == wire
            SelectableChipBox(
                label = label,
                selected = selected,
                modifier = Modifier.weight(1f),
                onClick = {
                    var next = draft.copy(goal = wire)
                    val gw = next.goalWeightKg
                    if (gw != null && ((wire == "gain" && gw <= person.weightKg) || (wire == "lose" && gw >= person.weightKg))) {
                        next = next.copy(goalWeightKg = null)
                    }
                    if (wire == "recomp" || wire == "gain") {
                        next = next.copy(strength = true)
                        if (next.trainingWeekdays == null && usualWeekdays.isNotEmpty()) {
                            next = next.copy(trainingWeekdays = usualWeekdays)
                        }
                    }
                    next = when (wire) {
                        "recomp" -> next.copy(goalWeightKg = null)
                        "gain" -> next.copy(pacePercent = 0.25)
                        "maintain" -> next.copy(goalWeightKg = null)
                        else -> next.copy(pacePercent = next.pacePercent.coerceIn(0.25, 1.0))
                    }
                    onUpdate(next)
                },
            )
        }
    }

    if (draft.goal == "lose" || draft.goal == "gain") {
        val kgPerWk = person.weightKg * draft.pacePercent / 100.0
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "WEEKLY PACE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = "${String.format(Locale.US, "%.2f", draft.pacePercent)}%/wk · ${GooseFoodPlanModels.formatKg(kgPerWk)}/wk",
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            )
        }
        Slider(
            value = draft.pacePercent.toFloat().coerceIn(0.25f, 1.0f),
            onValueChange = { raw ->
                val snapped = ((raw * 20f).roundToInt() / 20.0).coerceIn(0.25, 1.0)
                onUpdate(draft.copy(pacePercent = snapped))
            },
            valueRange = 0.25f..1.0f,
            colors = SliderDefaults.colors(
                thumbColor = tokens.contentPrimary,
                activeTrackColor = tokens.contentPrimary,
                inactiveTrackColor = tokens.trackSubtle,
            ),
        )

        // Optional Goal Weight
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SelectableChipBox(
                label = "No Goal Weight",
                selected = draft.goalWeightKg == null,
                modifier = Modifier.weight(1f),
                onClick = { onUpdate(draft.copy(goalWeightKg = null)) },
            )
            SelectableChipBox(
                label = "Set Goal Weight",
                selected = draft.goalWeightKg != null,
                modifier = Modifier.weight(1f),
                onClick = {
                    if (draft.goalWeightKg == null) {
                        val factor = if (draft.goal == "lose") 0.9 else 1.05
                        val seeded = ((person.weightKg * factor) * 2.0).roundToInt() / 2.0
                        onUpdate(draft.copy(goalWeightKg = seeded))
                    }
                },
            )
        }
        draft.goalWeightKg?.let { goalKg ->
            val minKg = if (draft.goal == "gain") (person.weightKg + 0.5).toFloat() else (person.weightKg * 0.65).toFloat()
            val maxKg = (if (draft.goal == "gain") (person.weightKg * 1.25).toFloat() else (person.weightKg - 0.5).toFloat())
                .coerceAtLeast(minKg + 1f)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "TARGET WEIGHT", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                Text(text = GooseFoodPlanModels.formatKg(goalKg), style = GooseType.MonoValue.copy(color = tokens.contentPrimary))
            }
            Slider(
                value = goalKg.toFloat().coerceIn(minKg, maxKg),
                onValueChange = { v ->
                    val halfKg = (v * 2.0).roundToInt() / 2.0
                    onUpdate(draft.copy(goalWeightKg = halfKg))
                },
                valueRange = minKg..maxKg,
                colors = SliderDefaults.colors(
                    thumbColor = tokens.contentPrimary,
                    activeTrackColor = tokens.contentPrimary,
                    inactiveTrackColor = tokens.trackSubtle,
                ),
            )
        }
    } else if (draft.goal == "recomp") {
        Text(
            text = "TRAINING EXPERIENCE",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GooseFoodPlanModels.RECOMP_EXPERIENCE_OPTIONS.forEach { (wire, label) ->
                SelectableChipBox(
                    label = label,
                    selected = draft.experience == wire,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdate(draft.copy(experience = wire)) },
                )
            }
        }
    } else {
        Text(
            text = "Maintenance holds current weight (${GooseFoodPlanModels.formatKg(person.weightKg)}) with adaptive calorie steering.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun SetupStepPatternAndAddon(
    draft: CoreDietPlan.Plan,
    suggestions: List<CoreDietPlan.Suggestion>,
    onUpdate: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val suggestedMap = remember(suggestions) { suggestions.associate { it.form to it.reason } }
    val orderedForms = remember(suggestions, draft.form) {
        GooseFoodPlanModels.buildOrderedDietForms(suggestions, draft.form)
    }

    Text(
        text = "DIETARY PATTERN",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        orderedForms.forEach { form ->
            val selected = draft.form == form
            val reason = suggestedMap[form]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(if (selected) tokens.surfaceElevated else tokens.surfaceInstrument)
                    .border(
                        width = if (selected) 1.dp else 0.5.dp,
                        color = if (selected) tokens.contentPrimary else tokens.borderHairline,
                        shape = GooseShapes.Control,
                    )
                    .goosePressable(pressedScale = 0.985f, role = Role.RadioButton) {
                        val nextAddon = if (form == "keto" && draft.addon == "vegan") null else draft.addon
                        onUpdate(draft.copy(form = form, addon = nextAddon))
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = GooseFoodPlanModels.formLabel(form),
                        style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    )
                    Text(
                        text = GooseFoodPlanModels.formSummary(form),
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (reason != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = GooseFoodPlanModels.suggestionReasonLabel(reason),
                        style = GooseType.MonoLabel.copy(color = tokens.signalRecoveryHigh),
                        maxLines = 1,
                    )
                }
            }
        }
    }

    Text(
        text = "DIETARY ADDON",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GooseFoodPlanModels.DIET_ADDONS.forEach { (wire, label) ->
            val blocked = wire == "vegan" && draft.form == "keto"
            SelectableChipBox(
                label = label,
                selected = draft.addon == wire,
                enabled = !blocked,
                modifier = Modifier.weight(1f),
                onClick = { onUpdate(draft.copy(addon = wire)) },
            )
        }
    }
}

@Composable
private fun SetupStepTrainingCycling(
    draft: CoreDietPlan.Plan,
    training: CoreDietPlan.Training,
    onUpdate: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val chosen = draft.trainingWeekdays.orEmpty()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "TRAINING WEEKDAYS",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        if (training.usualWeekdays.isNotEmpty() && training.usualWeekdays != chosen) {
            Text(
                text = "USE LOGGED",
                style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                modifier = Modifier
                    .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                        onUpdate(draft.copy(trainingWeekdays = training.usualWeekdays))
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GooseFoodPlanModels.WEEKDAY_ORDER_IOS.forEach { iosDay ->
            val active = iosDay in chosen
            SelectableChipBox(
                label = GooseFoodPlanModels.weekdayShortLabel(iosDay),
                selected = active,
                modifier = Modifier.weight(1f),
                onClick = {
                    val next = if (active) chosen - iosDay else chosen + iosDay
                    onUpdate(draft.copy(trainingWeekdays = next.sorted(), strength = next.isNotEmpty()))
                },
            )
        }
    }

    val fasting = draft.form == "fasting52" || draft.form == "alternateDay" || draft.form == "alternateDayFull"
    if (!fasting) {
        val shift = draft.dayShift ?: if (draft.goal == "recomp") 0.10 else 0.0
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "TRAINING-DAY CARB/KCAL SHIFT",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = "+${(shift * 100.0).roundToInt()}%",
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            )
        }
        Slider(
            value = shift.toFloat().coerceIn(0f, 0.25f),
            onValueChange = { raw ->
                val snapped = (raw * 100.0).roundToInt() / 100.0
                onUpdate(draft.copy(dayShift = snapped))
            },
            valueRange = 0f..0.25f,
            colors = SliderDefaults.colors(
                thumbColor = tokens.contentPrimary,
                activeTrackColor = tokens.contentPrimary,
                inactiveTrackColor = tokens.trackSubtle,
            ),
        )
    }

    PlanSwitchRow(
        title = "Active-day extra allowance",
        subtitle = "Increase intake budget on high-expenditure days",
        checked = draft.activeDays == true,
        onCheckedChange = { onUpdate(draft.copy(activeDays = it)) },
    )
}

@Composable
private fun SetupStepReviewAndSteering(
    draft: CoreDietPlan.Plan,
    resolved: CoreDietPlan.Resolved?,
    onUpdate: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    if (resolved != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PlanMacroCell("KCAL", GooseFoodEnergyModels.formatKcalRounded(resolved.averageKcal), tokens.contentPrimary, Modifier.weight(1f))
            PlanMacroCell("PROTEIN", "${GooseFoodEnergyModels.safeNonNegInt(resolved.proteinG)}g", tokens.signalRecoveryHigh, Modifier.weight(1f))
            PlanMacroCell("CARBS", "${GooseFoodEnergyModels.safeNonNegInt(resolved.carbsG)}g", tokens.signalStrain, Modifier.weight(1f))
            PlanMacroCell("FAT", "${GooseFoodEnergyModels.safeNonNegInt(resolved.fatG)}g", tokens.signalRecoveryMid, Modifier.weight(1f))
        }
        if (resolved.goal != "maintain" && resolved.weeks.size >= 2) {
            Text(
                text = GooseFoodPlanModels.formatForecastRange(resolved),
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
            ForecastConfidenceBandChart(
                weeks = resolved.weeks,
                goalWeightKg = resolved.goalWeightKg,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp),
            )
        }
        resolved.notes.mapNotNull { GooseFoodPlanModels.planNoteText(it) }.forEach { note ->
            Text(text = note, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
    }

    Text(
        text = "STEERING MODE",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GooseFoodPlanModels.DIET_STEERING_OPTIONS.forEach { (wire, label) ->
            SelectableChipBox(
                label = label,
                selected = draft.steering == wire,
                modifier = Modifier.weight(1f),
                onClick = {
                    val nextMode = if (wire == "coached") draft.mode else "advanced"
                    onUpdate(draft.copy(steering = wire, mode = nextMode))
                },
            )
        }
    }

    if (draft.steering == "manual") {
        val currentKcal = (draft.fixedKcal ?: resolved?.averageKcal ?: 2_000.0).coerceIn(1_200.0, 5_000.0)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "MANUAL DAILY KCAL", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Text(
                text = "${GooseFoodEnergyModels.formatKcalRounded(currentKcal)} kcal",
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            )
        }
        Slider(
            value = currentKcal.toFloat(),
            onValueChange = { raw ->
                val snapped = (raw / 25f).roundToInt() * 25.0
                onUpdate(draft.copy(fixedKcal = snapped))
            },
            valueRange = 1_200f..5_000f,
            colors = SliderDefaults.colors(
                thumbColor = tokens.contentPrimary,
                activeTrackColor = tokens.contentPrimary,
                inactiveTrackColor = tokens.trackSubtle,
            ),
        )
    }

    PlanSwitchRow(
        title = "Hide calorie numbers",
        subtitle = "Keep adaptive plan without displaying daily calorie targets",
        checked = draft.hideNumbers,
        onCheckedChange = { onUpdate(draft.copy(hideNumbers = it)) },
    )
}

@Composable
private fun SelectableChipBox(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(GooseShapes.Control)
            .background(
                when {
                    !enabled -> tokens.surfaceInstrument.copy(alpha = 0.5f)
                    selected -> tokens.contentPrimary
                    else -> tokens.surfaceInstrument
                },
            )
            .border(
                width = 0.5.dp,
                color = if (selected) tokens.contentPrimary else tokens.borderGridRule,
                shape = GooseShapes.Control,
            )
            .goosePressable(enabled = enabled, pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                color = when {
                    !enabled -> tokens.contentTertiary
                    selected -> tokens.contentOnPrimarySurface
                    else -> tokens.contentSecondary
                },
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// =============================================================================
// PROTEIN GAP BREAKDOWN DIALOG (ADVICE REPORT)
// =============================================================================

@Composable
private fun ProteinGapBreakdownDialog(
    report: CoreDietPlan.AdviceReport,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = {
            Text(
                text = "Protein Breakdown",
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val goal = GooseFoodEnergyModels.safeNonNegInt(report.proteinGoalG)
                val mean = report.proteinMeanG?.let { GooseFoodEnergyModels.safeNonNegInt(it) }
                Text(
                    text = if (mean != null) {
                        val gap = (goal - mean).coerceAtLeast(0)
                        "Target ${goal}g/d · 7d mean ${mean}g/d · Gap ${gap}g/d"
                    } else {
                        "Target ${goal}g/d"
                    },
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                )
                if (report.proteinPortions > 0) {
                    Text(
                        text = "+${report.proteinPortions} high-protein ${if (report.proteinPortions == 1) "portion" else "portions"} per day closes the gap",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                }
                GooseHairlineDivider(color = tokens.borderHairline)
                report.proteinFoods.forEach { food ->
                    val (name, portion) = GooseFoodPlanModels.proteinGroupDisplay(food.group)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = name, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                            Text(text = portion, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        }
                        Text(
                            text = "${food.grams}g P",
                            style = GooseType.MonoValue.copy(color = tokens.signalRecoveryHigh),
                        )
                    }
                }
            }
        },
        confirmButton = {
            GoosePrimaryButton(
                text = "Done",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

// =============================================================================
// EFSA 33-MICRONUTRIENT INSTRUMENT PANEL
// =============================================================================

@Composable
private fun EfsaMicronutrientSection(
    weekReport: CoreFood.NutrientReport?,
    dayReport: CoreFood.NutrientReport?,
    span: NutrientSpan,
    onSelectSpan: (NutrientSpan) -> Unit,
    pinnedKeys: List<String>,
    allExpanded: Boolean,
    onToggleAllExpanded: () -> Unit,
    expandedNutrientKey: String?,
    onToggleNutrientExpand: (String) -> Unit,
    onTogglePin: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val activeReport = if (span == NutrientSpan.WEEK) weekReport else dayReport
    val rowsByKey = remember(activeReport) {
        activeReport?.rows?.associateBy { it.nutrient }.orEmpty()
    }
    val spanSubtitle = activeReport?.let {
        if (span == NutrientSpan.WEEK) "${it.loggedDays}/7d · ${it.fine}/${it.judged} ON TARGET" else "${it.fine}/${it.judged} ON TARGET"
    }

    GooseInstrumentPanel(
        title = "EFSA MICRONUTRIENTS",
        trailing = spanSubtitle,
        trailingColor = tokens.contentSecondary,
    ) {
        // Header toggle: 7D AVG | TODAY
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            NutrientSpan.entries.forEach { option ->
                SelectableChipBox(
                    label = option.label,
                    selected = span == option,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectSpan(option) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Pinned 4 priority nutrients always visible
        Text(
            text = "PINNED (${pinnedKeys.size}/${FoodDataPrefs.MAX_PINNED_NUTRIENTS})",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(8.dp))
        pinnedKeys.forEachIndexed { idx, key ->
            val row = rowsByKey[key]
            NutrientMetricRow(
                key = key,
                row = row,
                span = span,
                isPinned = true,
                expanded = expandedNutrientKey == key,
                showPinAction = false,
                onToggleExpand = { onToggleNutrientExpand(key) },
                onTogglePin = { onTogglePin(key) },
            )
            if (idx < pinnedKeys.lastIndex) {
                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(14.dp))
        GooseHairlineDivider(color = tokens.borderHairline)

        // Expandable All 33 Nutrients toggle (rows virtualized directly in parent LazyColumn)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onToggleAllExpanded)
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ALL 33 NUTRIENTS",
                style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            )
            Icon(
                imageVector = if (allExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (allExpanded) "Collapse all 33 nutrients" else "Expand all 33 nutrients",
                tint = tokens.contentSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun NutrientMetricRow(
    key: String,
    row: CoreFood.NutrientRow?,
    span: NutrientSpan,
    isPinned: Boolean,
    expanded: Boolean,
    showPinAction: Boolean,
    onToggleExpand: () -> Unit,
    onTogglePin: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val eaten = when {
        row == null -> 0.0
        span == NutrientSpan.DAY -> row.today
        else -> row.average
    }
    val ref = row?.reference
    val tone = row?.let { GooseFoodPlanModels.classifyNutrientTone(it) } ?: NutrientBarTone.MUTED
    val barColor = when (tone) {
        NutrientBarTone.ON_TARGET -> tokens.signalRecoveryHigh
        NutrientBarTone.ATTENTION -> tokens.signalWarning
        NutrientBarTone.MUTED -> tokens.contentTertiary
    }
    val fraction = GooseFoodPlanModels.computeNutrientBarFraction(eaten, ref)
    val estimatedTag = row?.let { GooseFoodPlanModels.formatEstimatedTag(it) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onToggleExpand),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = GooseFoodPlanModels.nutrientDisplayName(key),
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (estimatedTag != null) {
                    Text(
                        text = estimatedTag,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            val valueText = buildString {
                append(GooseFoodPlanModels.formatNutrientAmount(eaten, key))
                if (ref != null) {
                    append(if (row.atMost) " / ≤ " else " / ")
                    append(GooseFoodPlanModels.formatNutrientAmount(ref, key))
                }
            }
            Text(
                text = valueText,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
            if (showPinAction) {
                IconButton(
                    onClick = onTogglePin,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = if (isPinned) "Unpin ${GooseFoodPlanModels.nutrientDisplayName(key)}" else "Pin ${GooseFoodPlanModels.nutrientDisplayName(key)}",
                        tint = if (isPinned) tokens.contentPrimary else tokens.contentTertiary.copy(alpha = 0.55f),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }

        // Thin 3dp progress bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(GooseShapes.Hairline)
                .background(tokens.trackSubtle),
        ) {
            if (ref != null && fraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(barColor),
                )
            }
        }

        // Expanded topFoods contributors
        if (expanded) {
            val topFoods = row?.topFoods.orEmpty()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, start = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (topFoods.isEmpty()) {
                    Text(
                        text = "No contributors recorded in this window",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                } else {
                    Text(
                        text = "TOP CONTRIBUTORS",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    topFoods.take(5).forEach { (foodName, amount) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = foodName,
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = GooseFoodPlanModels.formatNutrientAmount(amount, key),
                                style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                            )
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// WEEKLY NUTRITION QUALITY SCORE — ALWAYS-VISIBLE 160dp AHEI-2010 BUTTERFLY CHART
// =============================================================================

@Composable
private fun AheiScoreSection(
    week: CoreFood.Week?,
    male: Boolean,
) {
    val tokens = GooseTheme.tokens
    val score = week?.score
    val loggedDays = score?.loggedDays ?: week?.loggedDays ?: 0

    GooseInstrumentPanel(
        title = "WEEKLY QUALITY · AHEI-2010",
        trailing = "$loggedDays/7d",
        trailingColor = tokens.contentSecondary,
    ) {
        if (score == null) {
            Text(
                text = "$loggedDays of 5 logged days needed for weekly AHEI-2010 score.",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            return@GooseInstrumentPanel
        }

        val ledger = remember(score, male) {
            GooseFoodPlanModels.buildAheiLedger(score, male)
        }
        val bars = remember(ledger) {
            GooseFoodPlanModels.buildAheiButterflyBars(ledger)
        }
        var selectedIdx by remember(bars) { mutableStateOf<Int?>(null) }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = ledger.scoreInt.toString(),
                    style = GooseType.MonoHero.copy(color = tokens.contentPrimary),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "/ 100 · ${ledger.scoreLabel}",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            ledger.nova4Text?.let { nova4 ->
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = nova4,
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "← LIMIT DEDUCTIONS (-)",
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
            Text(
                text = "POSITIVES (+) →",
                style = GooseType.MonoCaption.copy(color = tokens.signalRecoveryHigh),
            )
        }
        Spacer(Modifier.height(6.dp))

        AheiDivergingButterflyChart(
            bars = bars,
            selectedIdx = selectedIdx,
            onSelectIdx = { idx -> selectedIdx = if (selectedIdx == idx) null else idx },
        )

        val activeBar = selectedIdx?.let { bars.getOrNull(it) }
        if (activeBar != null) {
            Spacer(Modifier.height(8.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${activeBar.displayName} · ${activeBar.amountText}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${activeBar.signedPointsText} pts · ${activeBar.goalText}",
                    style = GooseType.MonoCaption.copy(
                        color = if (activeBar.isDeduction) tokens.signalWarning else tokens.signalRecoveryHigh,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun AheiDivergingButterflyChart(
    bars: List<AheiButterflyBar>,
    selectedIdx: Int?,
    onSelectIdx: (Int) -> Unit,
) {
    if (bars.isEmpty()) return
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = remember(tokens.contentSecondary) {
        GooseType.MonoCaption.copy(color = tokens.contentSecondary)
    }
    val selectedLabelStyle = remember(tokens.contentPrimary) {
        GooseType.MonoCaption.copy(color = tokens.contentPrimary)
    }
    val posValueStyle = remember(tokens.signalRecoveryHigh) {
        GooseType.MonoCaption.copy(color = tokens.signalRecoveryHigh)
    }
    val negValueStyle = remember(tokens.signalWarning) {
        GooseType.MonoCaption.copy(color = tokens.signalWarning)
    }
    val zeroValueStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(color = tokens.contentTertiary)
    }

    val chartModifier = remember(
        bars,
        selectedIdx,
        tokens,
        textMeasurer,
        labelStyle,
        selectedLabelStyle,
        posValueStyle,
        negValueStyle,
        zeroValueStyle,
    ) {
        Modifier
            .fillMaxWidth()
            .height(160.dp)
            .drawWithCache {
                val count = bars.size.coerceAtLeast(1)
                val rowH = size.height / count.toFloat()
                val labelW = 92.dp.toPx()
                val valW = 34.dp.toPx()
                val chartLeft = labelW + 6.dp.toPx()
                val chartRight = (size.width - valW - 6.dp.toPx()).coerceAtLeast(chartLeft + 24f)
                val chartW = (chartRight - chartLeft).coerceAtLeast(16f)
                val zeroX = chartLeft + chartW * 0.5f
                val barH = (rowH * 0.52f).coerceIn(4.dp.toPx(), 8.dp.toPx())
                val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val oneDp = 1.dp.toPx()

                val labelLayouts = bars.mapIndexed { idx, b ->
                    textMeasurer.measure(
                        text = b.displayName,
                        style = if (idx == selectedIdx) selectedLabelStyle else labelStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val valueLayouts = bars.map { b ->
                    val style = when {
                        b.signedPointsText == "0" -> zeroValueStyle
                        b.isDeduction -> negValueStyle
                        else -> posValueStyle
                    }
                    textMeasurer.measure(b.signedPointsText, style = style, maxLines = 1)
                }

                onDrawBehind {
                    drawLine(
                        color = tokens.borderGridRule,
                        start = Offset(zeroX, 0f),
                        end = Offset(zeroX, size.height),
                        strokeWidth = oneDp,
                    )
                    bars.forEachIndexed { idx, b ->
                        val cy = rowH * (idx + 0.5f)
                        val barTop = cy - barH / 2f
                        val isSel = selectedIdx == null || selectedIdx == idx
                        val alpha = if (isSel) 1f else 0.40f

                        // Background track
                        drawRoundRect(
                            color = tokens.trackSubtle.copy(alpha = 0.55f),
                            topLeft = Offset(chartLeft, barTop),
                            size = Size(chartW, barH),
                            cornerRadius = corner,
                        )

                        // Diverging bar (left amber for deductions, right emerald for positives)
                        val bLeft = chartLeft + b.barStartFrac * chartW
                        val bRight = chartLeft + b.barEndFrac * chartW
                        val bWidth = (bRight - bLeft).coerceAtLeast(0f)
                        if (bWidth > 0.5f) {
                            val color = if (b.isDeduction) tokens.signalWarning else tokens.signalRecoveryHigh
                            drawRoundRect(
                                color = color.copy(alpha = alpha),
                                topLeft = Offset(bLeft, barTop),
                                size = Size(bWidth, barH),
                                cornerRadius = corner,
                            )
                        }

                        val lbl = labelLayouts[idx]
                        drawText(
                            textLayoutResult = lbl,
                            topLeft = Offset(0f, (cy - lbl.size.height / 2f).coerceIn(0f, (size.height - lbl.size.height).coerceAtLeast(0f))),
                        )
                        val vLay = valueLayouts[idx]
                        drawText(
                            textLayoutResult = vLay,
                            topLeft = Offset(
                                x = (size.width - vLay.size.width).coerceAtLeast(chartRight + 2f),
                                y = (cy - vLay.size.height / 2f).coerceIn(0f, (size.height - vLay.size.height).coerceAtLeast(0f)),
                            ),
                        )
                    }
                }
            }
    }

    Box(
        modifier = chartModifier
            .semantics(mergeDescendants = true) {
                contentDescription = "AHEI-2010 center-zero diverging butterfly chart with ${bars.size} components"
            }
            .pointerInput(bars) {
                detectTapGestures { offset ->
                    val idx = ((offset.y / size.height) * bars.size).toInt().coerceIn(0, bars.lastIndex)
                    onSelectIdx(idx)
                }
            },
    )
}
