package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.MealTimingSource
import com.noop.biohack.ResolvedMealTiming
import com.noop.core.CoreFood
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

data class NutritionMealRow(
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
    val meals: List<NutritionMealRow>,
    val latestMealEpochSec: Long?,
) {
    val hasLoggedMeals: Boolean get() = meals.isNotEmpty() || totalKcal > 0.0
}

private val nutritionTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

internal fun formatMealKindLabel(rawKind: String): String = when (rawKind.trim().lowercase(Locale.US)) {
    "breakfast" -> "BREAKFAST"
    "lunch" -> "LUNCH"
    "dinner" -> "DINNER"
    "snack", "snacks" -> "SNACK"
    else -> rawKind.trim().uppercase(Locale.US).ifEmpty { "MEAL" }
}

/**
 * Pure extractor turning a [CoreFood.Day] snapshot into daily calorie/macro totals, chronological
 * meal rows, and the exact latest meal timestamp (`latestMealEpochSec`) used to auto-populate
 * [com.noop.biohack.Pharmacokinetics.classifyMealTiming].
 */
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
        )
    }

    val mealRows = day.meals.mapNotNull { meal ->
        val latestEntryTs = meal.entries.mapNotNull { it.loggedAt.takeIf { ts -> ts > 0L } }.maxOrNull()
        val effectiveTs = latestEntryTs ?: meal.start.takeIf { it > 0L } ?: 0L
        val timeLabel = if (effectiveTs > 0L) {
            Instant.ofEpochSecond(effectiveTs).atZone(zone).format(nutritionTimeFmt)
        } else {
            "—"
        }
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
        NutritionMealRow(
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

    val latestMealSec = mealRows
        .mapNotNull { it.epochSec.takeIf { ts -> ts > 0L } }
        .maxOrNull()

    val totalKcal = (day.totals["energy_kcal"] ?: mealRows.sumOf { it.kcal })
        .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val proteinG = (day.totals["protein_g"] ?: mealRows.sumOf { it.proteinG })
        .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val carbsG = (day.totals["carbs_g"] ?: 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val fatG = (day.totals["fat_g"] ?: 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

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
    )
}

/**
 * Layer B Nutrition & Meal-Timing Instrument Panel backed 100% by `CoreFood.kt`.
 * Uses [LocalGooseTokens] exclusively (zero raw hex literals, zero CoreShadow/SwiftCore imports).
 */
@Composable
fun GooseNutritionPanel(
    selectedDate: LocalDate,
    summary: NutritionDaySummary,
    resolvedMealTiming: ResolvedMealTiming?,
    zone: ZoneId = ZoneId.systemDefault(),
    onOpenFullFoodEnergy: (() -> Unit)? = null,
    onOpenFullCapture: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    var quickLogOpen by remember { mutableStateOf(false) }

    val trailingBase = when {
        summary.hasLoggedMeals -> "${summary.totalKcal.roundToInt()} KCAL"
        summary.otherKcal != null -> "${summary.otherKcal.roundToInt()} KCAL"
        else -> "0 MEALS"
    }
    val trailingText = if (onOpenFullFoodEnergy != null) "$trailingBase · OPEN ›" else trailingBase

    GooseInstrumentPanel(
        title = "NUTRITION & MEAL TIMING",
        trailing = trailingText,
        trailingColor = if (summary.hasLoggedMeals) tokens.contentPrimary else tokens.contentTertiary,
        onTrailingClick = onOpenFullFoodEnergy,
    ) {
        // 4-Column Mono Energy & Macro Strip
        GooseHairlineDivider(color = tokens.borderHairline)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            NutritionMacroCell(
                label = "KCAL",
                value = if (summary.hasLoggedMeals) "${summary.totalKcal.roundToInt()}" else "—",
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
            NutritionMacroCell(
                label = "PROTEIN",
                value = if (summary.hasLoggedMeals) "${summary.proteinG.roundToInt()}g" else "—",
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
            NutritionMacroCell(
                label = "CARBS",
                value = if (summary.hasLoggedMeals) "${summary.carbsG.roundToInt()}g" else "—",
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
            NutritionMacroCell(
                label = "FAT",
                value = if (summary.hasLoggedMeals) "${summary.fatG.roundToInt()}g" else "—",
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider(color = tokens.borderHairline)

        Spacer(Modifier.height(10.dp))

        // Chronological meals list
        if (summary.meals.isEmpty()) {
            GooseStatusStrip(
                title = "No meals logged for ${summary.dayKey}",
                detail = summary.otherKcal?.let {
                    "${it.roundToInt()} kcal via ${summary.otherSource ?: "imported nutrition"}"
                } ?: "Log a meal to feed last-meal timing automatically",
                dotColor = tokens.contentTertiary,
            )
        } else {
            summary.meals.forEachIndexed { idx, meal ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = meal.timeLabel,
                            style = GooseType.MonoValue.copy(fontSize = 12.sp, color = tokens.contentPrimary),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = meal.label,
                                style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                                maxLines = 1,
                            )
                            Text(
                                text = meal.itemSummary,
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "${meal.kcal.roundToInt()} kcal · ${meal.proteinG.roundToInt()}g P",
                        style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                        maxLines = 1,
                    )
                }
                if (idx < summary.meals.lastIndex) {
                    GooseHairlineDivider(color = tokens.borderHairline)
                }
            }
        }

        // Meal-timing source summary line
        if (resolvedMealTiming != null) {
            Spacer(Modifier.height(8.dp))
            val lastMealStr = Instant.ofEpochSecond(resolvedMealTiming.lastMealEpochSec)
                .atZone(zone)
                .format(nutritionTimeFmt)
            val sourceTag = when (resolvedMealTiming.source) {
                MealTimingSource.FOOD_LOG -> "AUTO · FOOD LOG"
                MealTimingSource.MANUAL_OVERRIDE -> "MANUAL OVERRIDE"
            }
            Text(
                text = "LAST MEAL $lastMealStr · $sourceTag",
                style = GooseType.MonoLabel.copy(
                    fontSize = 9.sp,
                    color = if (resolvedMealTiming.source == MealTimingSource.FOOD_LOG) {
                        tokens.signalLabActive
                    } else {
                        tokens.contentSecondary
                    },
                ),
            )
        }

        Spacer(Modifier.height(12.dp))
        GooseGhostButton(
            text = "Log Meal",
            icon = Icons.Rounded.Add,
            onClick = {
                if (onOpenFullCapture != null) {
                    onOpenFullCapture()
                } else {
                    quickLogOpen = true
                }
            },
            accent = tokens.contentPrimary,
            containerColor = tokens.surfaceElevated,
            borderColor = tokens.borderGridRule,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (quickLogOpen && onOpenFullCapture == null) {
        GooseFoodCaptureSheet(
            selectedDate = selectedDate,
            zone = zone,
            onDismiss = { quickLogOpen = false },
            onLogged = { quickLogOpen = false },
        )
    }
}

@Composable
private fun NutritionMacroCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(vertical = 10.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                fontSize = 8.5.sp,
                letterSpacing = 0.7.sp,
                color = tokens.contentTertiary,
            ),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(fontSize = 13.sp, color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

internal fun defaultMealKindForHour(hour: Int): String = when {
    hour < 11 -> "breakfast"
    hour < 16 -> "lunch"
    hour < 21 -> "dinner"
    else -> "snack"
}
