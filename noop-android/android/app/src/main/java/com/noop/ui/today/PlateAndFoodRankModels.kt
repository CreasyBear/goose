package com.noop.ui.today

import com.noop.core.CoreFood
import com.noop.ui.biohack.StagedIntakeItem
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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
            carbsEatenFraction = cEf, carbsPlateFraction = cPf, fatEatenFraction = fEf, fatPlateFraction = fPf,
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
