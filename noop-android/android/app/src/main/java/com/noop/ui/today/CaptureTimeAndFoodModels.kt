package com.noop.ui.today

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreFood
import com.noop.ui.LOGICAL_DAY_ROLLOVER_HOUR
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.StagedIntakeItem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.json.JSONObject

internal fun captureInstantSec(date: LocalDate, time: LocalTime, zone: ZoneId, logical: Boolean = true): Long {
    val calendarDate = if (logical && time.hour < LOGICAL_DAY_ROLLOVER_HOUR) date.plusDays(1) else date
    return calendarDate.atTime(time).atZone(zone).toEpochSecond()
}

internal fun captureWindowSec(date: LocalDate, zone: ZoneId, logical: Boolean = true): LongRange {
    val hours = if (logical) LOGICAL_DAY_ROLLOVER_HOUR.toLong() else 0L
    return date.atStartOfDay(zone).plusHours(hours).toEpochSecond()..
        date.plusDays(1).atStartOfDay(zone).plusHours(hours).toEpochSecond() - 1L
}

internal fun resolveDefaultCaptureEpochSec(
    selectedDate: LocalDate,
    nowInstant: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    logical: Boolean = true,
): Long {
    val window = captureWindowSec(selectedDate, zone, logical)
    if (nowInstant.epochSecond in window) return nowInstant.epochSecond
    return captureInstantSec(selectedDate, nowInstant.atZone(zone).toLocalTime(), zone, logical)
        .coerceIn(window).coerceAtMost(nowInstant.epochSecond)
}

internal fun stepCaptureEpochSec(
    currentEpochSec: Long,
    deltaSec: Long,
    selectedDate: LocalDate,
    zone: ZoneId,
    logical: Boolean = true,
): Long = (currentEpochSec + deltaSec).coerceIn(captureWindowSec(selectedDate, zone, logical))

internal fun stepEditedDoseEpochSec(currentEpochSec: Long, deltaSec: Long, nowEpochSec: Long): Long =
    boundEditedDoseEpochSec(currentEpochSec + deltaSec, currentEpochSec, nowEpochSec)

internal fun boundEditedDoseEpochSec(candidate: Long, currentEpochSec: Long, nowEpochSec: Long): Long =
    candidate.coerceAtMost(maxOf(nowEpochSec, currentEpochSec))

internal fun parseCaptureHmOrNull(
    hmText: String,
    selectedDate: LocalDate,
    zone: ZoneId,
    logical: Boolean = true,
): Long? {
    val parts = hmText.trim().split(':')
    if (parts.size != 2) return null
    val hour = parts[0].trim().toIntOrNull() ?: return null
    val minute = parts[1].trim().toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return captureInstantSec(selectedDate, LocalTime.of(hour, minute), zone, logical).coerceIn(captureWindowSec(selectedDate, zone, logical))
}

internal fun resolveEffectiveCaptureEpochSec(
    stagingState: IntakeStagingState,
    externalTakenAtEpochSec: Long? = null,
    controllerTakenAtEpochSec: Long,
): Long = when (stagingState) {
    is IntakeStagingState.Staging -> stagingState.takenAtEpochSec
    else -> externalTakenAtEpochSec ?: controllerTakenAtEpochSec
}

internal fun applyCaptureTimestampEdit(
    currentStaging: IntakeStagingState,
    nextEpochSec: Long,
): Pair<Long, IntakeStagingState> =
    nextEpochSec to IntakeStagingReducer.updateTimestamp(currentStaging, nextEpochSec)

internal fun resolveStepperPreviewQuantity(
    amountText: String,
    unit: DoseUnit,
): Pair<Double?, DoseQuantity> {
    val parsed = amountText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    return parsed to DoseQuantity(parsed ?: 0.0, unit)
}

enum class FoodPortionStepMode { SERVING, GRAMS }

data class FoodPortionUnitOption(
    val id: String,
    val label: String,
    val grams: Double,
    val portionLabel: String?,
    val mode: FoodPortionStepMode,
    val servingMultiplier: Double? = null,
)

object FoodPortionPresetResolver {
    private val LEADING_QTY_REGEX = Regex("""^\s*\d+(?:[./]\d+)?\s*(?:x|×)?\s*""", RegexOption.IGNORE_CASE)
    private val TRAILING_PAREN_GRAMS_REGEX = Regex("""\s*\([^)]*\)\s*$""")
    private val STANDARD_GRAM_PRESETS = listOf(50.0, 100.0, 150.0, 200.0)
    private val SERVING_MULTIPLIERS = listOf(0.5, 1.0, 1.5, 2.0, 3.0)

    fun extractHouseholdUnitBase(servingLabel: String?): String {
        if (servingLabel.isNullOrBlank()) return "serving"
        val withoutParens = TRAILING_PAREN_GRAMS_REGEX.replace(servingLabel.trim(), "")
        val stripped = LEADING_QTY_REGEX.replace(withoutParens, "").trim()
        if (stripped.isEmpty() || stripped.equals("g", true) || stripped.equals("ml", true)) return "serving"
        return if (stripped.length > 2 && stripped.endsWith("s", true) && !stripped.endsWith("ss", true)) {
            stripped.dropLast(1)
        } else stripped
    }

    fun formatHouseholdPortionLabel(multiplier: Double, servingLabel: String?): String {
        val base = extractHouseholdUnitBase(servingLabel)
        val multStr = formatCompactDecimal(multiplier)
        val unitWord = when {
            abs(multiplier - 1.0) < 0.01 || multiplier < 1.0 -> base
            base.endsWith("s", true) || base.endsWith("sh", true) || base.endsWith("ch", true) -> "${base}es"
            else -> "${base}s"
        }
        return "$multStr $unitWord"
    }

    fun resolveOptions(
        servingG: Double?,
        servingLabel: String?,
        lastGrams: Double? = null,
    ): List<FoodPortionUnitOption> {
        val out = mutableListOf<FoodPortionUnitOption>()
        val validServing = servingG?.takeIf { it.isFinite() && it > 0.0 }
        if (validServing != null) {
            for (mult in SERVING_MULTIPLIERS) {
                val grams = validServing * mult
                if (grams !in 5.0..2_500.0) continue
                val household = formatHouseholdPortionLabel(mult, servingLabel)
                out.add(FoodPortionUnitOption("srv_${formatCompactDecimal(mult)}", "$household · ${formatCompactDecimal(grams)}g", grams, household, FoodPortionStepMode.SERVING, mult))
            }
        }
        val validLast = lastGrams?.takeIf { it.isFinite() && it > 0.0 }
        if (validLast != null && out.none { abs(it.grams - validLast) < 0.5 }) {
            out.add(FoodPortionUnitOption("last_${validLast.roundToInt()}", "Last · ${formatCompactDecimal(validLast)}g", validLast, null, FoodPortionStepMode.GRAMS))
        }
        for (presetG in STANDARD_GRAM_PRESETS) {
            if (out.none { abs(it.grams - presetG) < 0.5 }) {
                val gInt = presetG.roundToInt()
                out.add(FoodPortionUnitOption("g_$gInt", "${gInt}g", presetG, null, FoodPortionStepMode.GRAMS))
            }
        }
        return out
    }

    fun stepPortion(
        currentGrams: Double,
        direction: Int,
        servingG: Double?,
        servingLabel: String?,
        preferServingStep: Boolean = servingG != null && servingG > 0.0,
    ): Pair<Double, String?> {
        val safeCurrent = currentGrams.takeIf { it.isFinite() && it > 0.0 } ?: (servingG ?: 100.0)
        if (direction == 0) return safeCurrent to null
        val validServing = servingG?.takeIf { it.isFinite() && it > 0.0 }
        if (preferServingStep && validServing != null) {
            val rawHalf = (safeCurrent / validServing) * 2.0
            val nextHalf = if (direction > 0) floor(rawHalf + 1e-6) + 1.0 else ceil(rawHalf - 1e-6) - 1.0
            val nextMult = (nextHalf / 2.0).coerceIn(0.25, 20.0)
            return (nextMult * validServing).coerceIn(5.0, 5_000.0) to formatHouseholdPortionLabel(nextMult, servingLabel)
        }
        val step = if (safeCurrent < 100.0 || (safeCurrent <= 100.0 && direction < 0)) 10.0 else 25.0
        return (safeCurrent + if (direction > 0) step else -step).coerceIn(5.0, 5_000.0) to null
    }

    fun inferFoodItemSource(foodId: String?): String {
        val id = foodId?.trim().orEmpty()
        return when {
            id.startsWith("bls:", true) -> "bls"
            id.startsWith("off:", true) -> "off"
            id.startsWith("recipe:", true) -> "recipe"
            id.startsWith("own:", true) -> "own"
            else -> "usda"
        }
    }

    fun reconstructItemFromEntryOrNull(
        entry: CoreFood.Entry,
        catalogById: Map<String, CoreFood.Item> = emptyMap(),
    ): CoreFood.Item? {
        val fid = entry.foodId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        catalogById[fid]?.let { return it }
        val per100 = entry.per100g?.takeIf { it.isNotEmpty() } ?: return null
        val source = inferFoodItemSource(fid)
        val servingG = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
        val json = JSONObject().put("id", fid).put("source", source).put("name", entry.name).put("per100g", JSONObject(per100))
        entry.brand?.takeIf { it.isNotBlank() }?.let { json.put("brand", it) }
        servingG?.let { json.put("servingG", it) }
        entry.portionLabel?.takeIf { it.isNotBlank() }?.let { json.put("servingLabel", it) }
        return CoreFood.Item(json, fid, source, entry.name, entry.brand, servingG, entry.portionLabel, per100, null)
    }

    fun stageHabitEntries(
        habit: CoreFood.Habit,
        catalogById: Map<String, CoreFood.Item> = emptyMap(),
    ): List<StagedIntakeItem.Food> = stageEntriesList(habit.entries, "food:habit:${habit.kind}", "habit", catalogById)

    fun stageMealEntries(
        meal: CoreFood.Meal,
        catalogById: Map<String, CoreFood.Item> = emptyMap(),
        origin: String = "copy",
    ): List<StagedIntakeItem.Food> = stageEntriesList(meal.entries, "food:meal:${meal.kind}:${meal.start}", origin, catalogById)

    fun stageComboParts(
        combo: CoreFood.ComboSuggestion,
        origin: String = "search",
    ): List<StagedIntakeItem.Food> = combo.parts.mapIndexed { idx, part ->
        StagedIntakeItem.Food("food:combo:${part.item.id}:$idx", part.item.name, part.item, part.suggestedGrams.coerceIn(1.0, 5_000.0), part.portionLabel, origin)
    }

    private fun stageEntriesList(
        entries: List<CoreFood.Entry>,
        keyPrefix: String,
        origin: String,
        catalogById: Map<String, CoreFood.Item>,
    ): List<StagedIntakeItem.Food> = entries.mapIndexed { idx, entry ->
        val item = reconstructItemFromEntryOrNull(entry, catalogById)
        if (item != null) {
            val grams = (entry.grams?.takeIf { it.isFinite() && it > 0.0 } ?: item.servingG ?: 100.0).coerceIn(1.0, 5_000.0)
            StagedIntakeItem.Food("$keyPrefix:${item.id}:$idx", item.name, item, grams, entry.portionLabel, origin)
        } else {
            val kcal = (entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(1.0)
            StagedIntakeItem.Food(
                key = "$keyPrefix:quick:${entry.id}:$idx", label = entry.name, origin = origin,
                quickKcal = kcal, quickProteinG = entry.totals["protein_g"],
                quickCarbsG = entry.totals["carbs_g"], quickFatG = entry.totals["fat_g"],
            )
        }
    }
}

internal fun formatCompactDecimal(value: Double, maxDecimals: Int = 2): String {
    if (!value.isFinite()) return "0"
    val formatted = String.format(Locale.US, "%.${maxDecimals.coerceIn(0, 4)}f", value)
    return if (formatted.contains('.')) formatted.trimEnd('0').trimEnd('.') else formatted
}
