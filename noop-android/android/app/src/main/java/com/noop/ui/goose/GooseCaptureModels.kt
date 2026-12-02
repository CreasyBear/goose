package com.noop.ui.goose

import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.pk.VialReconstitutionResult
import com.noop.core.CoreFood
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Resolves default capture timestamp (`epochSecond`) for [selectedDate].
 * Preserves local wall-clock `LocalTime` on historical dates so retro-logs never clamp to `23:59:59`.
 */
internal fun resolveDefaultCaptureEpochSec(
    selectedDate: LocalDate,
    nowInstant: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): Long {
    val dayStartSec = selectedDate.atStartOfDay(zone).toEpochSecond()
    val dayEndSec = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    val zonedNow = nowInstant.atZone(zone)
    if (zonedNow.toLocalDate() == selectedDate) {
        return nowInstant.epochSecond.coerceIn(dayStartSec, dayEndSec)
    }
    return selectedDate.atTime(zonedNow.toLocalTime()).atZone(zone).toEpochSecond()
        .coerceIn(dayStartSec, dayEndSec)
}

internal fun stepCaptureEpochSec(
    currentEpochSec: Long,
    deltaSec: Long,
    selectedDate: LocalDate,
    zone: ZoneId,
): Long {
    val dayStartSec = selectedDate.atStartOfDay(zone).toEpochSecond()
    val dayEndSec = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    return (currentEpochSec + deltaSec).coerceIn(dayStartSec, dayEndSec)
}

internal fun parseCaptureHmOrNull(
    hmText: String,
    selectedDate: LocalDate,
    zone: ZoneId,
): Long? {
    val parts = hmText.trim().split(':')
    if (parts.size != 2) return null
    val hour = parts[0].trim().toIntOrNull() ?: return null
    val minute = parts[1].trim().toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    val dayStartSec = selectedDate.atStartOfDay(zone).toEpochSecond()
    val dayEndSec = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    return selectedDate.atTime(hour, minute).atZone(zone).toEpochSecond().coerceIn(dayStartSec, dayEndSec)
}

/**
 * Resolves the authoritative capture timestamp (`epochSecond`) across standalone loggers and the
 * unified [GooseIntakeCaptureSheet] (`M-1`):
 * - Prefers [IntakeStagingState.Staging.takenAtEpochSec] once items are staged so tray edits and
 *   late-meal/PK previews stay locked to the staged commit timestamp.
 * - Otherwise prefers [externalTakenAtEpochSec] (from unified top-bar time chips) before staging,
 *   falling back to [controllerTakenAtEpochSec].
 */
internal fun resolveEffectiveCaptureEpochSec(
    stagingState: IntakeStagingState,
    externalTakenAtEpochSec: Long? = null,
    controllerTakenAtEpochSec: Long,
): Long = when (stagingState) {
    is IntakeStagingState.Staging -> stagingState.takenAtEpochSec
    else -> externalTakenAtEpochSec ?: controllerTakenAtEpochSec
}

/**
 * Atomically applies a user timestamp edit (`DoseQuickTimeStrip`, `FoodLoggerTopChrome`, or
 * `IntakeUnifiedTopChrome`) to both the local/external epoch holder and any active
 * [IntakeStagingState.Staging] tray (`M-1`).
 */
internal fun applyCaptureTimestampEdit(
    currentStaging: IntakeStagingState,
    nextEpochSec: Long,
): Pair<Long, IntakeStagingState> =
    nextEpochSec to IntakeStagingReducer.updateTimestamp(currentStaging, nextEpochSec)

/**
 * Parses `GooseDoseStepperCard` numeric input (`L-2`): blank or `<= 0` inputs resolve to `0.0` in
 * [unit] rather than falling back to `spec.defaultDose.amount` in a potentially switched unit.
 */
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
        } else {
            stripped
        }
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
                out.add(
                    FoodPortionUnitOption(
                        id = "srv_${formatCompactDecimal(mult)}",
                        label = "$household · ${formatCompactDecimal(grams)}g",
                        grams = grams,
                        portionLabel = household,
                        mode = FoodPortionStepMode.SERVING,
                        servingMultiplier = mult,
                    ),
                )
            }
        }
        val validLast = lastGrams?.takeIf { it.isFinite() && it > 0.0 }
        if (validLast != null && out.none { abs(it.grams - validLast) < 0.5 }) {
            out.add(
                FoodPortionUnitOption(
                    id = "last_${validLast.roundToInt()}",
                    label = "Last · ${formatCompactDecimal(validLast)}g",
                    grams = validLast,
                    portionLabel = null,
                    mode = FoodPortionStepMode.GRAMS,
                ),
            )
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
        StagedIntakeItem.Food(
            key = "food:combo:${part.item.id}:$idx",
            label = part.item.name,
            item = part.item,
            grams = part.suggestedGrams.coerceIn(1.0, 5_000.0),
            portionLabel = part.portionLabel,
            origin = origin,
        )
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
                key = "$keyPrefix:quick:${entry.id}:$idx",
                label = entry.name,
                origin = origin,
                quickKcal = kcal,
                quickProteinG = entry.totals["protein_g"],
                quickCarbsG = entry.totals["carbs_g"],
                quickFatG = entry.totals["fat_g"],
            )
        }
    }
}

enum class MacroLockState { EMPTY, BUILDING, LOCKED, OVER }

data class LivePlateTargetSnapshot(
    val eatenKcal: Double,
    val plateKcal: Double,
    val combinedKcal: Double,
    val targetKcal: Double?,
    val eatenProteinG: Double,
    val plateProteinG: Double,
    val combinedProteinG: Double,
    val targetProteinG: Double?,
    val eatenCarbsG: Double,
    val plateCarbsG: Double,
    val combinedCarbsG: Double,
    val targetCarbsG: Double?,
    val eatenFatG: Double,
    val plateFatG: Double,
    val combinedFatG: Double,
    val targetFatG: Double?,
    val kcalEatenFraction: Float,
    val kcalPlateFraction: Float,
    val isKcalOverTarget: Boolean,
    val kcalStatusLabel: String,
    val proteinEatenFraction: Float,
    val proteinPlateFraction: Float,
    val proteinLockState: MacroLockState,
    val carbsEatenFraction: Float,
    val carbsPlateFraction: Float,
    val fatEatenFraction: Float,
    val fatPlateFraction: Float,
    val trainingBonusLabel: String?,
    val bedtimeGapHours: Double?,
    val isLateMealPreBed: Boolean,
    val bedtimeWarningLabel: String?,
) {
    val isProteinLocked: Boolean get() = proteinLockState == MacroLockState.LOCKED
}

object LivePlateTargetMath {
    private const val LOCK_LOW_RATIO = 0.95
    private const val LOCK_HIGH_RATIO = 1.10
    private const val LATE_MEAL_PRE_BED_HOURS = 3.0

    data class QuadMacros(val kcal: Double, val proteinG: Double, val carbsG: Double, val fatG: Double)

    fun stagedFoodMacros(food: StagedIntakeItem.Food): QuadMacros {
        val factor = food.count.coerceAtLeast(1).toDouble()
        val item = food.item ?: return QuadMacros(
            kcal = ((food.quickKcal ?: 0.0) * factor).coerceAtLeast(0.0),
            proteinG = ((food.quickProteinG ?: 0.0) * factor).coerceAtLeast(0.0),
            carbsG = ((food.quickCarbsG ?: 0.0) * factor).coerceAtLeast(0.0),
            fatG = ((food.quickFatG ?: 0.0) * factor).coerceAtLeast(0.0),
        )
        val s = item.scaled(food.totalGrams)
        return QuadMacros(
            kcal = (s["energy_kcal"] ?: 0.0).coerceAtLeast(0.0),
            proteinG = (s["protein_g"] ?: 0.0).coerceAtLeast(0.0),
            carbsG = (s["carbs_g"] ?: 0.0).coerceAtLeast(0.0),
            fatG = (s["fat_g"] ?: 0.0).coerceAtLeast(0.0),
        )
    }

    private fun dualFractions(eaten: Double, plate: Double, target: Double?): Pair<Float, Float> {
        val t = target?.takeIf { it.isFinite() && it > 0.0 } ?: return 0f to 0f
        val ef = (eaten / t).toFloat().coerceIn(0f, 1f)
        val cf = ((eaten + plate) / t).toFloat().coerceIn(0f, 1f)
        return ef to (cf - ef).coerceAtLeast(0f)
    }

    private fun resolveLockState(combined: Double, target: Double?): MacroLockState {
        if (combined <= 0.0) return MacroLockState.EMPTY
        val t = target?.takeIf { it.isFinite() && it > 0.0 } ?: return MacroLockState.BUILDING
        val ratio = combined / t
        return when {
            ratio > LOCK_HIGH_RATIO -> MacroLockState.OVER
            ratio >= LOCK_LOW_RATIO -> MacroLockState.LOCKED
            else -> MacroLockState.BUILDING
        }
    }

    fun compute(
        eatenKcal: Double,
        eatenProteinG: Double,
        eatenCarbsG: Double,
        eatenFatG: Double,
        stagedFoods: List<StagedIntakeItem.Food>,
        targetKcal: Double?,
        targetProteinG: Double?,
        targetCarbsG: Double?,
        targetFatG: Double?,
        isTrainingDay: Boolean = false,
        activeBonusKcal: Double? = null,
        mealEpochSec: Long? = null,
        plannedBedtimeEpochSec: Long? = null,
    ): LivePlateTargetSnapshot {
        val ek = eatenKcal.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val ep = eatenProteinG.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val ec = eatenCarbsG.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val ef = eatenFatG.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        var pk = 0.0; var pp = 0.0; var pc = 0.0; var pf = 0.0
        for (food in stagedFoods) {
            val m = stagedFoodMacros(food)
            pk += m.kcal; pp += m.proteinG; pc += m.carbsG; pf += m.fatG
        }
        val ck = ek + pk; val cp = ep + pp; val cc = ec + pc; val cf = ef + pf
        val (kEf, kPf) = dualFractions(ek, pk, targetKcal)
        val (pEf, pPf) = dualFractions(ep, pp, targetProteinG)
        val (cEf, cPf) = dualFractions(ec, pc, targetCarbsG)
        val (fEf, fPf) = dualFractions(ef, pf, targetFatG)
        val validTargetKcal = targetKcal?.takeIf { it.isFinite() && it > 0.0 }
        val isKcalOver = validTargetKcal != null && ck > validTargetKcal * LOCK_HIGH_RATIO
        val kcalStatus = if (validTargetKcal != null) {
            val diff = (validTargetKcal - ck).roundToInt()
            if (diff >= 0) "$diff LEFT" else "+${abs(diff)} OVER"
        } else {
            "${pk.roundToInt()} KCAL ON PLATE"
        }
        val bonus = if (isTrainingDay && activeBonusKcal != null && activeBonusKcal.isFinite() && activeBonusKcal > 0.5) {
            "+${activeBonusKcal.roundToInt()} kcal Training Day"
        } else null
        val gapH = if (mealEpochSec != null && plannedBedtimeEpochSec != null) {
            (plannedBedtimeEpochSec - mealEpochSec) / 3_600.0
        } else null
        val isLate = gapH != null && gapH in -2.0..<LATE_MEAL_PRE_BED_HOURS
        val bedWarn = if (isLate && gapH != null) {
            String.format(Locale.US, "%.1fh pre-bed · Late meal window", gapH.coerceAtLeast(0.0))
        } else null
        return LivePlateTargetSnapshot(
            eatenKcal = ek, plateKcal = pk, combinedKcal = ck, targetKcal = validTargetKcal,
            eatenProteinG = ep, plateProteinG = pp, combinedProteinG = cp,
            targetProteinG = targetProteinG?.takeIf { it.isFinite() && it > 0.0 },
            eatenCarbsG = ec, plateCarbsG = pc, combinedCarbsG = cc,
            targetCarbsG = targetCarbsG?.takeIf { it.isFinite() && it > 0.0 },
            eatenFatG = ef, plateFatG = pf, combinedFatG = cf,
            targetFatG = targetFatG?.takeIf { it.isFinite() && it > 0.0 },
            kcalEatenFraction = kEf, kcalPlateFraction = kPf, isKcalOverTarget = isKcalOver, kcalStatusLabel = kcalStatus,
            proteinEatenFraction = pEf, proteinPlateFraction = pPf, proteinLockState = resolveLockState(cp, targetProteinG),
            carbsEatenFraction = cEf, carbsPlateFraction = cPf,
            fatEatenFraction = fEf, fatPlateFraction = fPf,
            trainingBonusLabel = bonus, bedtimeGapHours = gapH, isLateMealPreBed = isLate, bedtimeWarningLabel = bedWarn,
        )
    }
}

data class FrequentFoodCandidate(
    val item: CoreFood.Item,
    val timesLogged: Int,
    val lastLoggedAtEpochSec: Long,
    val rememberedGrams: Double,
    val rememberedPortionLabel: String?,
)

object FrequentFoodRanker {
    private class Acc(
        var item: CoreFood.Item,
        var count: Int = 0,
        var lastSec: Long = 0L,
        var lastGrams: Double? = null,
        var lastLabel: String? = null,
    )

    fun rank(
        historyEntries: List<CoreFood.Entry>,
        recents: List<Pair<CoreFood.Item, Double?>>,
        extraCatalogItems: List<CoreFood.Item> = emptyList(),
        maxResults: Int = 30,
    ): List<FrequentFoodCandidate> {
        if (maxResults <= 0) return emptyList()
        val catalogById = LinkedHashMap<String, CoreFood.Item>()
        val recentGrams = HashMap<String, Double>()
        for ((item, g) in recents) {
            catalogById[item.id] = item
            if (g != null && g.isFinite() && g > 0.0) recentGrams[item.id] = g
        }
        for (item in extraCatalogItems) catalogById.putIfAbsent(item.id, item)
        val byId = LinkedHashMap<String, Acc>()
        for (entry in historyEntries.sortedBy { it.loggedAt }) {
            val fid = entry.foodId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val resolved = FoodPortionPresetResolver.reconstructItemFromEntryOrNull(entry, catalogById) ?: continue
            val acc = byId.getOrPut(fid) { Acc(resolved) }
            acc.item = catalogById[fid] ?: resolved
            acc.count += 1
            if (entry.loggedAt >= acc.lastSec) {
                acc.lastSec = entry.loggedAt
                entry.grams?.takeIf { it.isFinite() && it > 0.0 }?.let { acc.lastGrams = it }
                entry.portionLabel?.takeIf { it.isNotBlank() }?.let { acc.lastLabel = it }
            }
        }
        for ((item, g) in recents) {
            val ex = byId[item.id]
            if (ex == null) {
                byId[item.id] = Acc(item, 1, 0L, g?.takeIf { it.isFinite() && it > 0.0 }, item.servingLabel)
            } else if (ex.lastGrams == null && g != null && g.isFinite() && g > 0.0) {
                ex.lastGrams = g
            }
        }
        return byId.values
            .sortedWith(compareByDescending<Acc> { it.count }.thenByDescending { it.lastSec }.thenBy { it.item.name.lowercase(Locale.US) })
            .take(maxResults)
            .map { acc ->
                val grams = acc.lastGrams ?: recentGrams[acc.item.id] ?: acc.item.servingG?.takeIf { it > 0.0 } ?: 100.0
                FrequentFoodCandidate(acc.item, acc.count, acc.lastSec, grams, acc.lastLabel ?: acc.item.servingLabel)
            }
    }
}

data class PkStackItemStatus(
    val itemKey: String,
    val compoundSpec: PkCompoundSpec,
    val displayLabel: String,
    val quantity: DoseQuantity,
    val route: Route,
    val formulation: Formulation,
    val timingNote: String,
    val takenToday: Boolean,
    val stagedDose: StagedIntakeItem.Dose,
)

data class PkStackBundle(
    val bundleId: String,
    val title: String,
    val subtitle: String,
    val items: List<PkStackItemStatus>,
    val isCustomUserStack: Boolean = false,
) {
    val totalCount: Int get() = items.size
    val takenCount: Int get() = items.count { it.takenToday }
    val remainingItemsToStage: List<StagedIntakeItem.Dose>
        get() = items.filterNot { it.takenToday }.map { it.stagedDose }
    val progressFraction: Float
        get() = if (totalCount <= 0) 0f else (takenCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
    val isComplete: Boolean get() = totalCount > 0 && takenCount >= totalCount
}

object PkStackBundleResolver {
    private const val CUSTOM_STACK_PREFIX = "Stack:"
    private val BUILTIN_ORDER = listOf("Morning Stack", "Workout / Daytime", "Pre-Sleep Stack", "Daily Stack")

    fun parseStackGroupAndNote(rawTimingLabel: String): Pair<String, String> {
        val trimmed = rawTimingLabel.trim()
        if (trimmed.startsWith(CUSTOM_STACK_PREFIX, true)) {
            val rest = trimmed.substring(CUSTOM_STACK_PREFIX.length).trim()
            val name = rest.substringBefore('|').trim().ifEmpty { "Custom Stack" }
            val note = rest.substringAfter('|', "").trim().ifEmpty { name }
            return name to note
        }
        val lower = trimmed.lowercase(Locale.US)
        val group = when {
            (lower.contains("pre-bed") && !lower.contains("am")) || lower.contains("pre-sleep") ||
                lower.contains("bedtime") || lower.contains("evening") || lower.contains("night") -> "Pre-Sleep Stack"
            lower.contains("post-session") || lower.contains("workout") || lower.contains("training") -> "Workout / Daytime"
            lower.contains("am") || lower.contains("morning") || lower.contains("before 2 pm") ||
                lower.contains("with meal") || lower.contains("breakfast") -> "Morning Stack"
            else -> "Daily Stack"
        }
        return group to trimmed.ifEmpty { group }
    }

    internal fun resolveSpecForStackCompound(sc: StackCompound, allCompounds: List<PkCompoundSpec>): PkCompoundSpec {
        val cid = resolveCanonicalPkCompoundId(sc.id, allCompounds) ?: resolveCanonicalPkCompoundId(sc.name, allCompounds)
        cid?.let { id -> allCompounds.firstOrNull { it.id.equals(id, true) } }?.let { return it }
        return PkCompoundSpec(
            id = sc.id.trim().lowercase(Locale.US),
            name = sc.name,
            category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
            defaultRoute = Route.ORAL,
            defaultFormulation = Formulation.IMMEDIATE_RELEASE,
            unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(sc.defaultDoseMg.coerceAtLeast(1.0), DoseUnit.MG),
            model = KineticModel.HomeostaticIntake(null, refusalReason = "User stack entry without clinical plasma curve."),
            provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, "User stack entry"),
            qualitativeNotes = sc.timingLabel,
        )
    }

    internal fun resolveStackQuantity(sc: StackCompound, spec: PkCompoundSpec): DoseQuantity {
        val raw = sc.defaultDoseMg.takeIf { it.isFinite() && it > 0.0 }
        return when (spec.unitFamily) {
            UnitFamily.MASS -> when {
                raw == null -> spec.defaultDose
                raw >= 1_000.0 && spec.defaultDose.unit == DoseUnit.G -> DoseQuantity(raw / 1_000.0, DoseUnit.G)
                else -> DoseQuantity(raw, DoseUnit.MG)
            }
            UnitFamily.ACTIVITY -> DoseQuantity(raw ?: spec.defaultDose.amount, DoseUnit.IU)
            UnitFamily.VOLUME -> DoseQuantity(raw ?: spec.defaultDose.amount, DoseUnit.ML)
        }
    }

    fun resolveBundles(
        stackItems: List<StackCompound>,
        savedPresets: List<PkPreset>,
        todayDoses: List<DoseEvent>,
        allCompounds: List<PkCompoundSpec>,
        lastDoseMemory: Map<String, PkLastDoseMemory> = emptyMap(),
    ): List<PkStackBundle> {
        val takenIds = todayDoses.mapNotNullTo(HashSet()) { d ->
            (resolveCanonicalPkCompoundId(d.compoundId, allCompounds) ?: d.compoundId).lowercase(Locale.US)
        }
        val byStack = LinkedHashMap<String, MutableList<PkStackItemStatus>>()
        for (sc in stackItems) {
            if (!sc.active) continue
            val (stackName, note) = parseStackGroupAndNote(sc.timingLabel)
            val spec = resolveSpecForStackCompound(sc, allCompounds)
            val mem = lastDoseMemory[spec.id.lowercase(Locale.US)]
            val qty = resolveStackQuantity(sc, spec)
            val route = mem?.route ?: spec.defaultRoute
            val form = mem?.formulation ?: spec.defaultFormulation
            val key = "dose:stack:${stackName.lowercase(Locale.US).replace(' ', '_')}:${spec.id}"
            val taken = spec.id.lowercase(Locale.US) in takenIds
            val list = byStack.getOrPut(stackName) { mutableListOf() }
            if (list.any { it.compoundSpec.id.equals(spec.id, true) }) continue
            val staged = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec), quantity = qty,
                route = route, formulation = form, note = note,
                isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            )
            list.add(PkStackItemStatus(key, spec, formatPkChipLabel(spec), qty, route, form, note, taken, staged))
        }
        for (preset in savedPresets) {
            if (!preset.label.trim().startsWith(CUSTOM_STACK_PREFIX, true)) continue
            val (stackName, itemLabel) = parseStackGroupAndNote(preset.label)
            val cid = resolveCanonicalPkCompoundId(preset.compoundId, allCompounds) ?: preset.compoundId
            val spec = allCompounds.firstOrNull { it.id.equals(cid, true) } ?: continue
            val list = byStack.getOrPut(stackName) { mutableListOf() }
            if (list.any { it.compoundSpec.id.equals(spec.id, true) }) continue
            val qty = resolvePresetDoseQuantity(preset)
            val key = "dose:stack_preset:${preset.id}"
            val taken = spec.id.lowercase(Locale.US) in takenIds
            val staged = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec), quantity = qty,
                note = itemLabel, isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            )
            list.add(PkStackItemStatus(key, spec, formatPkChipLabel(spec), qty, spec.defaultRoute, spec.defaultFormulation, itemLabel, taken, staged))
        }
        val ordered = byStack.keys.sortedWith { a, b ->
            val ia = BUILTIN_ORDER.indexOfFirst { it.equals(a, true) }
            val ib = BUILTIN_ORDER.indexOfFirst { it.equals(b, true) }
            when {
                ia >= 0 && ib >= 0 -> ia.compareTo(ib)
                ia >= 0 -> -1
                ib >= 0 -> 1
                else -> a.lowercase(Locale.US).compareTo(b.lowercase(Locale.US))
            }
        }
        return ordered.mapNotNull { name ->
            val list = byStack[name]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val isCustom = BUILTIN_ORDER.none { it.equals(name, true) }
            val sub = list.joinToString(" · ") { "${it.displayLabel} ${it.quantity.formatCompact()}" }
            PkStackBundle("bundle_${name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")}", name, sub, list, isCustom)
        }
    }

    fun saveCustomStackFromStagedDoses(
        stackName: String,
        stagedDoses: List<StagedIntakeItem.Dose>,
        store: BiohackStore,
        nowEpochSec: Long = System.currentTimeMillis() / 1_000L,
    ): Int {
        val cleanName = stackName.trim().replace('|', '-').ifEmpty { return 0 }
        val isBuiltIn = BUILTIN_ORDER.any { it.equals(cleanName, true) }
        var count = 0
        for (dose in stagedDoses) {
            val spec = dose.compoundSpec
            val totalQty = dose.totalQuantity
            val scalarAmount = if (spec.unitFamily == UnitFamily.MASS) totalQty.toCanonical() else totalQty.amount
            if (!scalarAmount.isFinite() || scalarAmount <= 0.0) continue
            val slug = cleanName.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")
            if (isBuiltIn) {
                store.upsertStackCompound(
                    StackCompound(
                        id = spec.id, name = spec.name, defaultDoseMg = scalarAmount,
                        halfLifeHours = spec.halfLifeHours ?: 6.0,
                        timingLabel = "$CUSTOM_STACK_PREFIX $cleanName | ${dose.route.label}", active = true,
                    ),
                )
            } else {
                store.upsertPreset(
                    PkPreset(
                        id = "preset_stack_${slug}_${spec.id.lowercase(Locale.US)}",
                        compoundId = spec.id,
                        label = "$CUSTOM_STACK_PREFIX $cleanName | ${formatPkChipLabel(spec)}",
                        mode = PkPresetMode.CAPSULE_TABLET,
                        defaultCountOrDose = totalQty.amount,
                        unit = totalQty.unit,
                        createdAtEpochSec = nowEpochSec,
                    ),
                )
            }
            count++
        }
        return count
    }
}

data class PkLastDoseMemory(
    val compoundId: String,
    val quantity: DoseQuantity,
    val route: Route,
    val formulation: Formulation,
    val fedState: FedState,
    val lastTakenAtEpochSec: Long,
)

object PkLastDoseMemoryResolver {
    fun resolveMap(recentDoses: List<DoseEvent>, allCompounds: List<PkCompoundSpec>): Map<String, PkLastDoseMemory> {
        val out = LinkedHashMap<String, PkLastDoseMemory>()
        for (dose in recentDoses.sortedByDescending { it.takenAtEpochSec }) {
            if (dose.doseUnknown || dose.doseAmount <= 0.0 || !dose.doseAmount.isFinite()) continue
            val cid = (resolveCanonicalPkCompoundId(dose.compoundId, allCompounds) ?: dose.compoundId).lowercase(Locale.US)
            if (out.containsKey(cid)) continue
            val spec = allCompounds.firstOrNull { it.id.equals(cid, true) }
            if (spec != null && dose.doseUnit.family != spec.unitFamily) continue
            out[cid] = PkLastDoseMemory(
                compoundId = spec?.id ?: cid,
                quantity = DoseQuantity(dose.doseAmount, dose.doseUnit),
                route = dose.route,
                formulation = dose.formulation,
                fedState = dose.fedState,
                lastTakenAtEpochSec = dose.takenAtEpochSec,
            )
        }
        return out
    }

    fun resolveDefaultForSpec(spec: PkCompoundSpec, memoryByCompoundId: Map<String, PkLastDoseMemory>): PkLastDoseMemory =
        memoryByCompoundId[spec.id.lowercase(Locale.US)] ?: PkLastDoseMemory(
            spec.id, spec.defaultDose, spec.defaultRoute, spec.defaultFormulation, FedState.AUTO, 0L,
        )

    fun resolveSmartDoseStep(spec: PkCompoundSpec, unit: DoseUnit): Double = when (unit) {
        DoseUnit.G -> when {
            spec.id == PkCompoundCatalog.ETHANOL.id -> 7.0
            spec.defaultDose.amount >= 3.0 -> 1.0
            else -> 0.5
        }
        DoseUnit.MG -> when {
            spec.category == PkCompoundCategory.GLP1_INCRETIN && spec.defaultRoute != Route.ORAL -> 0.25
            spec.defaultDose.amount < 2.0 -> 0.25
            spec.defaultDose.amount <= 15.0 -> 1.0
            spec.defaultDose.amount <= 120.0 -> 25.0
            spec.defaultDose.amount <= 400.0 -> 50.0
            else -> 100.0
        }
        DoseUnit.MCG -> if (spec.defaultDose.amount >= 200.0) 50.0 else 25.0
        DoseUnit.IU -> if (spec.defaultDose.amount >= 1_000.0) 500.0 else 100.0
        DoseUnit.ML -> 0.1
    }
}

data class LiveDosePreviewSummary(
    val compoundId: String,
    val peakEpochSec: Long?,
    val peakLabel: String?,
    val bedtimeResidualMg: Double?,
    val exceedsCaffeineWiredThreshold: Boolean,
    val bedtimeWarningLabel: String?,
    val ethanolClearedByEpochSec: Long?,
    val ethanolClearedByLabel: String?,
    val ethanolDisclaimer: String?,
    val creatineCurrentPct: Double?,
    val creatineProjectedPct: Double?,
    val creatineDeltaPct: Double?,
    val u100Reconstitution: VialReconstitutionResult?,
    val u100SummaryLabel: String?,
    val u100Disclaimer: String?,
    val inventoryBefore: Double?,
    val inventoryAfter: Double?,
    val inventoryUnitLabel: String?,
    val inventoryPreviewLabel: String?,
    val isLowSupplyAfterCommit: Boolean,
)

object LiveDosePreviewMath {
    const val CAFFEINE_WIRED_THRESHOLD_MG: Double = 28.0

    fun compute(
        spec: PkCompoundSpec,
        quantity: DoseQuantity,
        takenAtEpochSec: Long,
        route: Route = spec.defaultRoute,
        formulation: Formulation = spec.defaultFormulation,
        fedState: FedState = FedState.AUTO,
        doseUnknown: Boolean = false,
        overrideHalfLifeHours: Double? = null,
        existingDoses: List<DoseEvent> = emptyList(),
        plannedBedtimeEpochSec: Long? = null,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
        savedPresets: List<PkPreset> = emptyList(),
        inventoryItem: PkInventoryItem? = null,
        vialMgOverride: Double? = null,
        diluentMlOverride: Double? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): LiveDosePreviewSummary {
        val compoundPresets = savedPresets.filter { it.compoundId.equals(spec.id, true) }
        var u100Result: VialReconstitutionResult? = null
        var u100Summary: String? = null
        var u100Disc: String? = null
        val hasPositiveAmount = quantity.family == spec.unitFamily && quantity.amount.isFinite() && quantity.amount > 0.0
        if (!doseUnknown && hasPositiveAmount && quantity.family == UnitFamily.MASS && isInjectableOrVialCompound(spec, compoundPresets)) {
            val matchingVial = compoundPresets.firstOrNull {
                it.mode == PkPresetMode.VIAL_RECONSTITUTION && it.vialMg != null && it.diluentMl != null
            }
            val calc = PkReconstitutionMath.computeVialReconstitutionOrNull(
                vialTotalMg = vialMgOverride ?: matchingVial?.vialMg,
                diluentMl = diluentMlOverride ?: matchingVial?.diluentMl,
                targetDoseMg = quantity.toCanonical(),
            )
            if (calc != null) {
                u100Result = calc
                u100Summary = "Draw ${calc.formatDrawMl()} (${calc.formatU100Units()}) · ${calc.formatConcentration()}"
                u100Disc = PkReconstitutionMath.ARITHMETIC_DISCLAIMER
            }
        }

        var invBefore: Double? = null; var invAfter: Double? = null; var invUnit: String? = null
        var invLabel: String? = null; var invLowAfter = false
        if (inventoryItem != null && (doseUnknown || hasPositiveAmount)) {
            val safeQty = if (hasPositiveAmount) quantity else spec.defaultDose
            val previewEv = createDoseEventForSpec(
                id = "preview_inv", spec = spec, quantity = safeQty, takenAtEpochSec = takenAtEpochSec,
                route = route, formulation = formulation, fedState = fedState, doseUnknown = doseUnknown,
                overrideHalfLifeHours = overrideHalfLifeHours,
            )
            val dec = BiohackStoreValidation.computeInventoryDecrement(previewEv, inventoryItem, compoundPresets)
            val nextRem = (inventoryItem.remainingAmount - dec).coerceAtLeast(0.0)
            invBefore = inventoryItem.remainingAmount; invAfter = nextRem; invUnit = inventoryItem.unitLabel
            invLabel = "${formatCompactDecimal(inventoryItem.remainingAmount)} → ${formatCompactDecimal(nextRem)} ${inventoryItem.unitLabel} left"
            invLowAfter = inventoryItem.lowThreshold > 0.0 && nextRem <= inventoryItem.lowThreshold
        }

        if (doseUnknown || quantity.family != spec.unitFamily || !quantity.amount.isFinite() || quantity.amount <= 0.0) {
            return LiveDosePreviewSummary(
                spec.id, null, null, null, false, null, null, null, null, null, null, null,
                u100Result, u100Summary, u100Disc, invBefore, invAfter, invUnit, invLabel, invLowAfter,
            )
        }

        val priorInputs = existingDoses.mapNotNull { d ->
            val cid = resolveCanonicalPkCompoundId(d.compoundId) ?: d.compoundId
            if (!cid.equals(spec.id, true) || (!d.doseUnknown && d.doseUnit.family != spec.unitFamily)) return@mapNotNull null
            PkDoseInput(
                id = d.id, compoundId = spec.id,
                quantity = DoseQuantity(d.doseAmount.coerceAtLeast(0.0), d.doseUnit),
                takenAtEpochSec = d.takenAtEpochSec, route = d.route, formulation = d.formulation,
                fedState = d.fedState, doseUnknown = d.doseUnknown, overrideHalfLifeHours = d.overrideHalfLifeHours,
            )
        }
        val previewInput = PkDoseInput(
            id = "preview_dose", compoundId = spec.id, quantity = quantity, takenAtEpochSec = takenAtEpochSec,
            route = route, formulation = formulation, fedState = fedState, doseUnknown = false,
            overrideHalfLifeHours = overrideHalfLifeHours,
        )
        val combined = priorInputs + previewInput
        val horizonH = if ((spec.halfLifeHours ?: 0.0) >= 24.0) 72L else 24L
        val endSec = maxOf(takenAtEpochSec + horizonH * 3_600L, plannedBedtimeEpochSec ?: (takenAtEpochSec + 16L * 3_600L))
        val stepSec = if (horizonH > 24L) 900L else 300L
        val curve = PkEngine.evaluateCurve(spec, combined, takenAtEpochSec, endSec, stepSec, bodyContext, mealEpochsSec)

        var peakEpoch: Long? = null; var peakLabel: String? = null
        var bedtimeResidual: Double? = null; var exceedsWired = false; var bedtimeWarn: String? = null
        var ethClearEpoch: Long? = null; var ethClearLabel: String? = null; var ethDisc: String? = null
        var crBefore: Double? = null; var crAfter: Double? = null; var crDelta: Double? = null

        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val peakPt = curve.points.maxByOrNull { it.centralCanonical }
                if (peakPt != null && peakPt.centralCanonical > 0.0) {
                    peakEpoch = peakPt.epochSec
                    val deltaMin = ((peakPt.epochSec - takenAtEpochSec) / 60L).coerceAtLeast(0L)
                    val deltaTag = if (deltaMin >= 120L) "+${deltaMin / 60L}h" else "+${deltaMin}m"
                    peakLabel = "Peak ${formatEpochHm(peakPt.epochSec, zone)} ($deltaTag)"
                }
                if (plannedBedtimeEpochSec != null && plannedBedtimeEpochSec >= takenAtEpochSec && spec.unitFamily == UnitFamily.MASS) {
                    val bedCurve = PkEngine.evaluateCurve(
                        spec, combined, plannedBedtimeEpochSec, plannedBedtimeEpochSec, 60L, bodyContext, mealEpochsSec,
                    ) as? PkCurveResult.SystemicMassCurve
                    val residualMg = bedCurve?.points?.firstOrNull()?.centralCanonical
                    if (residualMg != null && residualMg.isFinite()) {
                        bedtimeResidual = residualMg
                        if (spec.id.equals(PkCompoundCatalog.CAFFEINE.id, true) && residualMg > CAFFEINE_WIRED_THRESHOLD_MG) {
                            exceedsWired = true
                            bedtimeWarn = "${residualMg.roundToInt()} mg at ${formatEpochHm(plannedBedtimeEpochSec, zone)} (>28 mg threshold)"
                        }
                    }
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                ethClearEpoch = curve.clearedByEpochSec
                ethClearLabel = curve.clearedByEpochSec?.let { "Cleared by ${formatEpochHm(it, zone)}" }
                ethDisc = PkEthanolModel.EPISTEMIC_DISCLAIMER
            }
            is PkCurveResult.SaturationTimeline -> {
                val startWin = (priorInputs.minOfOrNull { it.takenAtEpochSec } ?: takenAtEpochSec) - 28L * 86_400L
                val beforeC = PkEngine.evaluateCurve(spec, priorInputs, startWin, takenAtEpochSec, bodyContext = bodyContext) as? PkCurveResult.SaturationTimeline
                val afterC = PkEngine.evaluateCurve(spec, combined, startWin, takenAtEpochSec + 86_400L, bodyContext = bodyContext) as? PkCurveResult.SaturationTimeline
                crBefore = beforeC?.currentSaturationPct ?: 0.0
                crAfter = afterC?.currentSaturationPct ?: curve.currentSaturationPct
                crDelta = (crAfter - crBefore).coerceAtLeast(0.0)
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pSec = curve.peakStartNominalEpochSec ?: curve.points.maxByOrNull { it.centralCanonical }?.epochSec
                if (pSec != null) {
                    peakEpoch = pSec
                    peakLabel = "Peak window ~${formatEpochHm(pSec, zone)}"
                }
            }
            is PkCurveResult.NonKinetic -> Unit
        }
        return LiveDosePreviewSummary(
            spec.id, peakEpoch, peakLabel, bedtimeResidual, exceedsWired, bedtimeWarn,
            ethClearEpoch, ethClearLabel, ethDisc, crBefore, crAfter, crDelta,
            u100Result, u100Summary, u100Disc, invBefore, invAfter, invUnit, invLabel, invLowAfter,
        )
    }
}

internal fun formatCompactDecimal(value: Double, maxDecimals: Int = 2): String {
    if (!value.isFinite()) return "0"
    val formatted = String.format(Locale.US, "%.${maxDecimals.coerceIn(0, 4)}f", value)
    return if (formatted.contains('.')) formatted.trimEnd('0').trimEnd('.') else formatted
}
