package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.biohack.MealTimingSource
import com.noop.biohack.ResolvedMealTiming
import com.noop.core.CoreFood
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

data class NutritionMealEntry(
    val kind: String,
    val label: String,
    val epochSec: Long,
    val timeLabel: String,
    val kcal: Double,
    val proteinG: Double,
    val itemSummary: String,
    val entryCount: Int,
)

data class NutritionDaySummary(
    val dayKey: String,
    val totalKcal: Double,
    val proteinG: Double,
    val carbsG: Double,
    val fatG: Double,
    val otherKcal: Double?,
    val otherSource: String?,
    val meals: List<NutritionMealEntry>,
    val latestMealEpochSec: Long?,
    val fiberG: Double = 0.0,
) {
    val hasLoggedMeals: Boolean get() = meals.isNotEmpty() || totalKcal > 0.0
}

internal fun formatMealKindLabel(rawKind: String): String = when (rawKind.trim().lowercase(Locale.US)) {
    "breakfast" -> "BREAKFAST"
    "lunch" -> "LUNCH"
    "dinner" -> "DINNER"
    "snack", "snacks" -> "SNACK"
    else -> rawKind.trim().uppercase(Locale.US).ifEmpty { "MEAL" }
}

fun extractNutritionDaySummary(
    day: CoreFood.Day?,
    fallbackDayKey: String,
    zone: ZoneId = ZoneId.systemDefault(),
): NutritionDaySummary {
    if (day == null) {
        return NutritionDaySummary(
            dayKey = fallbackDayKey,
            totalKcal = 0.0,
            proteinG = 0.0,
            carbsG = 0.0,
            fatG = 0.0,
            otherKcal = null,
            otherSource = null,
            meals = emptyList(),
            latestMealEpochSec = null,
            fiberG = 0.0,
        )
    }

    val mealRows = day.meals.map { meal ->
        val latestEntryTs = meal.entries.mapNotNull { it.loggedAt.takeIf { ts -> ts > 0L } }.maxOrNull()
        val effectiveTs = latestEntryTs ?: meal.start.takeIf { it > 0L } ?: 0L
        val timeLabel = if (effectiveTs > 0L) NutritionClock.formats.time(effectiveTs, zone) else "—"
        val kcal = (meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val protein = (meal.totals["protein_g"] ?: meal.entries.sumOf { it.totals["protein_g"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val names = meal.entries.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct()
        val summary = when {
            names.isEmpty() -> formatMealKindLabel(meal.kind)
            names.size <= 2 -> names.joinToString(", ")
            else -> "${names[0]}, ${names[1]} +${names.size - 2}"
        }
        NutritionMealEntry(
            kind = meal.kind,
            label = formatMealKindLabel(meal.kind),
            epochSec = effectiveTs,
            timeLabel = timeLabel,
            kcal = kcal,
            proteinG = protein,
            itemSummary = summary,
            entryCount = meal.entries.size,
        )
    }.sortedBy { it.epochSec }

    val latestMealSec = mealRows.mapNotNull { it.epochSec.takeIf { ts -> ts > 0L } }.maxOrNull()
    val totalKcal = (day.totals["energy_kcal"] ?: mealRows.sumOf { it.kcal }).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val proteinG = (day.totals["protein_g"] ?: mealRows.sumOf { it.proteinG }).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val carbsG = (day.totals["carbs_g"] ?: 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val fatG = (day.totals["fat_g"] ?: 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val fiberG = (
        day.totals["fiber_g"] ?: day.meals.sumOf { meal ->
            meal.totals["fiber_g"] ?: meal.entries.sumOf { it.totals["fiber_g"] ?: 0.0 }
        }
    ).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    return NutritionDaySummary(
        dayKey = day.day.ifBlank { fallbackDayKey },
        totalKcal = totalKcal,
        proteinG = proteinG,
        carbsG = carbsG,
        fatG = fatG,
        otherKcal = day.otherKcal?.takeIf { it.isFinite() && it > 0.0 },
        otherSource = day.otherSource?.takeIf { it.isNotBlank() },
        meals = mealRows,
        latestMealEpochSec = latestMealSec,
        fiberG = fiberG,
    )
}

@Composable
fun NutritionSummaryView(
    selectedDate: LocalDate,
    summary: NutritionDaySummary,
    resolvedMealTiming: ResolvedMealTiming?,
    zone: ZoneId = ZoneId.systemDefault(),
    onOpenFullFoodEnergy: (() -> Unit)? = null,
    onOpenFullCapture: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val dates = BindNutritionClock()
    var quickLogOpen by remember { mutableStateOf(false) }

    val trailingBase = when {
        summary.hasLoggedMeals -> "${summary.totalKcal.roundToInt()} kcal"
        summary.otherKcal != null -> "${summary.otherKcal.roundToInt()} kcal"
        else -> "0 meals"
    }
    val trailingText = if (onOpenFullFoodEnergy != null) "$trailingBase · Open ›" else trailingBase

    GooseSection(
        title = "Nutrition & meal timing",
        trailingDoor = trailingText,
        onTrailingClick = onOpenFullFoodEnergy,
    ) {
        GooseStatStrip(
            listOf(
                GooseStatCell("Kcal", if (summary.hasLoggedMeals) "${summary.totalKcal.roundToInt()}" else "—"),
                GooseStatCell("Protein", if (summary.hasLoggedMeals) "${summary.proteinG.roundToInt()}g" else "—"),
                GooseStatCell("Carbs", if (summary.hasLoggedMeals) "${summary.carbsG.roundToInt()}g" else "—"),
                GooseStatCell("Fat", if (summary.hasLoggedMeals) "${summary.fatG.roundToInt()}g" else "—"),
            ),
        )
        Spacer(Modifier.height(GooseSpacing.S8))

        if (summary.meals.isEmpty()) {
            GooseStatusStrip(
                title = "No meals logged for ${summary.dayKey}",
                detail = summary.otherKcal?.let {
                    "${it.roundToInt()} kcal via ${summary.otherSource ?: "imported nutrition"}"
                } ?: "Log a meal to feed last-meal timing automatically",
                dotColor = tokens.contentTertiary,
            )
        } else {
            summary.meals.forEach { meal ->
                GooseRecordRow(
                    title = meal.label,
                    subtitle = meal.itemSummary,
                    timeText = meal.timeLabel,
                    trailingText = "${meal.kcal.roundToInt()} kcal · ${meal.proteinG.roundToInt()}g P",
                    showChevron = false,
                )
            }
        }

        if (resolvedMealTiming != null) {
            Spacer(Modifier.height(GooseSpacing.S8))
            val lastMealStr = dates.time(resolvedMealTiming.lastMealEpochSec, zone)
            val sourceTag = when (resolvedMealTiming.source) {
                MealTimingSource.FOOD_LOG -> "Auto · food log"
                MealTimingSource.MANUAL_OVERRIDE -> "Manual"
            }
            Text(
                text = "Last meal $lastMealStr · $sourceTag",
                style = GooseType.Caption.copy(
                    color = if (resolvedMealTiming.source == MealTimingSource.FOOD_LOG) tokens.signalLabActive else tokens.contentSecondary,
                ),
            )
        }

        Spacer(Modifier.height(GooseSpacing.S12))
        GooseGhostButton(
            text = "Log meal",
            icon = Icons.Rounded.Add,
            onClick = {
                if (onOpenFullCapture != null) onOpenFullCapture() else quickLogOpen = true
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (quickLogOpen && onOpenFullCapture == null) {
        FoodCaptureSheet(
            selectedDate = selectedDate,
            zone = zone,
            onDismiss = { quickLogOpen = false },
            onLogged = { quickLogOpen = false },
        )
    }
}
