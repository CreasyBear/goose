package com.noop.ui.nutrition

import com.noop.biohack.MealTimingClass
import com.noop.biohack.Pharmacokinetics
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.DayKey
import com.noop.data.SleepSession
import com.noop.ui.sleep.GooseNocturnalNadirMath
import com.noop.ui.formatShortDayLabel as gooseShortDayLabel
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class FoodEnergySegment(val label: String) {
    LOG("Log"),
    ENERGY("Energy"),
    PLAN("Plan"),
}

enum class EnergyComparisonMode(val wire: String, val label: String) {
    PREV_DAY("previousDay", "Prev Day"),
    SEVEN_DAY("sevenDay", "7D Med"),
    THIRTY_DAY("thirtyDay", "30D Med"),
}

internal const val DEFAULT_FIBER_TARGET_G = 30.0

/**
 * Single canonical energy, burn, projection, balance, and macro-target model for a day.
 * Shared across Food Log, Energy, Diet Plan, and Strain burn resolution.
 */
data class CanonicalDayEnergy(
    val dayKey: String,
    val todayKey: String,
    val intakeKcal: Double?,
    val hasLoggedMeals: Boolean,
    val proteinG: Double,
    val carbsG: Double,
    val fatG: Double,
    val fiberG: Double,
    val burnKcal: Double?,
    val projectedMidnightBurnKcal: Double?,
    val isProjectedBurn: Boolean,
    val effectiveBurnKcal: Double?,
    val balanceKcal: Double?,
    val targetKcal: Double?,
    val targetProteinG: Double?,
    val targetCarbsG: Double?,
    val targetFatG: Double?,
    val targetFiberG: Double = DEFAULT_FIBER_TARGET_G,
)

/**
 * Resolves the canonical day energy state once from core food, energy, and diet-plan sources
 * so Food Log, Energy, Diet Plan, and Strain (`measuredDayBurnKcal`) never disagree.
 */
internal fun resolveCanonicalDayEnergy(
    dayKey: String,
    todayKey: String,
    summary: NutritionDaySummary,
    energyDetail: CoreEnergyDetail.Detail? = null,
    energyPlan: CoreEnergyPlan.Plan? = null,
    dietPlanDay: CoreDietPlan.PlanDay? = null,
    goals: CoreFood.Goals? = null,
    resolvedPlan: CoreDietPlan.Resolved? = null,
    fallbackBurn: CoreEnergyDetail.DailyBurn? = null,
    targetFiberG: Double? = null,
    explicitTargetKcal: Double? = null,
    explicitTargetProteinG: Double? = null,
    explicitTargetCarbsG: Double? = null,
    explicitTargetFatG: Double? = null,
    explicitBurnKcal: Double? = null,
): CanonicalDayEnergy {
    val hasLogged = summary.hasLoggedMeals
    val intakeKcal = summary.totalKcal.takeIf { hasLogged && it.isFinite() && it >= 0.0 }
        ?: summary.otherKcal?.takeIf { it.isFinite() && it > 0.0 }
    val proteinG = summary.proteinG.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val carbsG = summary.carbsG.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val fatG = summary.fatG.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val fiberG = summary.fiberG.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    val burnKcal = measuredDayBurnKcal(energyDetail, energyPlan, dayKey, fallbackBurn)
        ?: explicitBurnKcal?.takeIf { it.isFinite() && it > 0.0 }

    val selectedProj = energyDetail?.selected?.takeIf { it.day == dayKey }?.let { sel ->
        val lo = sel.projectedLow?.takeIf { it.isFinite() && it > 0.0 }
        val hi = sel.projectedHigh?.takeIf { it.isFinite() && it > 0.0 }
        when {
            lo != null && hi != null -> (lo + hi) / 2.0
            else -> sel.projected?.takeIf { it.isFinite() && it > 0.0 }
        }
    }
    // The plan's projection is for the core's today only; it never lands on another day across the 00:00–04:00 seam.
    val planProj = if (dayKey == todayKey && (energyPlan?.today == null || energyPlan.today == dayKey)) {
        energyPlan?.todayProjectedBurnKcal?.takeIf { it.isFinite() && it > 0.0 }
    } else {
        null
    }
    val projectedMidnightBurnKcal = if (dayKey == todayKey) {
        (selectedProj ?: planProj)?.takeIf { it.isFinite() && it > 0.0 }
    } else {
        null
    }
    val isProjected = dayKey == todayKey &&
        projectedMidnightBurnKcal != null &&
        (burnKcal == null || projectedMidnightBurnKcal >= burnKcal)
    val effectiveBurnKcal = if (isProjected) projectedMidnightBurnKcal else burnKcal
    val balanceKcal = if (intakeKcal != null && effectiveBurnKcal != null && effectiveBurnKcal > 0.0) {
        intakeKcal - effectiveBurnKcal
    } else {
        null
    }

    val targetKcal = dietPlanDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: resolvedPlan?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.kcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: explicitTargetKcal?.takeIf { it.isFinite() && it > 0.0 }
    val targetProteinG = dietPlanDay?.proteinG?.takeIf { it.isFinite() && it > 0.0 }
        ?: resolvedPlan?.dayProteinG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.proteinG?.takeIf { it.isFinite() && it > 0.0 }
        ?: explicitTargetProteinG?.takeIf { it.isFinite() && it > 0.0 }
    val targetCarbsG = dietPlanDay?.carbsG?.takeIf { it.isFinite() && it > 0.0 }
        ?: resolvedPlan?.dayCarbsG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.carbsG?.takeIf { it.isFinite() && it > 0.0 }
        ?: explicitTargetCarbsG?.takeIf { it.isFinite() && it > 0.0 }
    val targetFatG = dietPlanDay?.fatG?.takeIf { it.isFinite() && it > 0.0 }
        ?: resolvedPlan?.dayFatG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.fatG?.takeIf { it.isFinite() && it > 0.0 }
        ?: explicitTargetFatG?.takeIf { it.isFinite() && it > 0.0 }
    val resolvedFiberTarget = targetFiberG?.takeIf { it.isFinite() && it > 0.0 } ?: DEFAULT_FIBER_TARGET_G

    return CanonicalDayEnergy(
        dayKey = dayKey,
        todayKey = todayKey,
        intakeKcal = intakeKcal,
        hasLoggedMeals = hasLogged,
        proteinG = proteinG,
        carbsG = carbsG,
        fatG = fatG,
        fiberG = fiberG,
        burnKcal = burnKcal,
        projectedMidnightBurnKcal = projectedMidnightBurnKcal,
        isProjectedBurn = isProjected,
        effectiveBurnKcal = effectiveBurnKcal,
        balanceKcal = balanceKcal,
        targetKcal = targetKcal,
        targetProteinG = targetProteinG,
        targetCarbsG = targetCarbsG,
        targetFatG = targetFatG,
        targetFiberG = resolvedFiberTarget,
    )
}

enum class MacroProgressStatus {
    EMPTY,
    UNDER,
    ON_TARGET,
    OVER,
}

data class FoodMacroProgress(
    val eaten: Double,
    val target: Double?,
    val fraction: Float,
    val status: MacroProgressStatus,
)

data class CalorieBudgetStatus(
    val deltaKcal: Double,
    val isOver: Boolean,
    val label: String,
)

data class FoodEnergySummaryTotals(
    val eatenLabel: String,
    val targetLabel: String,
    val mgBurnLabel: String,
)

data class WeekAdherenceDay(
    val dayKey: String,
    val dayLetter: String,
    val eatenKcal: Double,
    val targetKcal: Double?,
    val fraction: Float,
    val isOverTarget: Boolean,
    val logged: Boolean,
    val isSelected: Boolean,
)

data class MealTimingNadirReadout(
    val lastMealLine: String,
    val statusLabel: String,
    val classification: MealTimingClass,
    val nadirLine: String?,
    val nadirDelayed: Boolean?,
)

data class TdeeCorridorEntry(
    val label: String,
    val detail: String,
    val valueText: String,
    val kcal: Double?,
)

data class TdeeCorridorSummary(
    val formulaRow: TdeeCorridorEntry,
    val strapRow: TdeeCorridorEntry,
    val adaptiveRow: TdeeCorridorEntry,
    val spreadLine: String?,
    val tefLine: String?,
    val strapBiasLine: String?,
    val adaptiveLowKcal: Double? = null,
    val adaptiveHighKcal: Double? = null,
)

data class TdeeCalibrationRailBounds(
    val domainMinKcal: Double,
    val domainMaxKcal: Double,
    val formulaFrac: Float?,
    val strapFrac: Float?,
    val adaptiveCenterFrac: Float?,
    val adaptiveLowFrac: Float?,
    val adaptiveHighFrac: Float?,
)

data class UnifiedEnergyHistoryDay(
    val dayKey: String,
    val slotIdx: Int,
    val basalKcal: Double?,
    val activeKcal: Double?,
    val totalBurnKcal: Double?,
    val intakeKcal: Double?,
    val netBalanceKcal: Double?,
    val scaleWeightKg: Double?,
)

data class UnifiedEnergyHistoryModel(
    val days: List<UnifiedEnergyHistoryDay>,
    val burnMaxKcal: Double,
    val usualBurnKcal: Double?,
    val weightDomainKg: Pair<Double, Double>?,
    val todayKey: String,
    val firstDateIso: String,
    val lastDateIso: String,
)

data class FoodEnergySummaryLine(
    val subtitle: String,
    val trailing: String,
    val emphasizeTrailing: Boolean,
)

data class EnergyBalanceReadout(
    val balanceKcal: Double,
    val isSurplus: Boolean,
    val fraction: Float,
    val label: String,
)

data class EnergySplitShare(
    val label: String,
    val kcalText: String,
    val shareText: String,
)

data class WeightTrendReadout(
    val latestKg: Double,
    val trendKgPerWeek: Double?,
    val summaryLine: String,
)

object GooseFoodEnergyModels {
    const val OVER_TARGET_RATIO: Double = 1.10
    const val ON_TARGET_FLOOR_RATIO: Double = 0.85
    const val STRAP_BIAS_AGREE_PCT: Int = 3
    const val NADIR_EARLY_MAX_HOURS: Double = 4.0
    const val NADIR_DELAYED_MIN_HOURS: Double = 4.5

    fun safeNonNegInt(value: Double?): Int =
        value?.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt() ?: 0

    fun formatKcalInt(value: Int): String =
        NumberFormat.getIntegerInstance(Locale.US).format(value)

    fun formatKcalRounded(value: Double?): String {
        val v = value?.takeIf { it.isFinite() } ?: return "—"
        return formatKcalInt(v.roundToInt())
    }

    fun formatKcalPerDay(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it > 0.0 } ?: return "—"
        return "${formatKcalInt(v.roundToInt())} kcal/d"
    }

    fun formatGramsCompact(value: Double?): String {
        val v = value?.takeIf { it.isFinite() && it >= 0.0 } ?: return "—"
        return if (v < 10.0 && abs(v - v.roundToInt()) >= 0.05) String.format(Locale.US, "%.1f", v) else v.roundToInt().toString()
    }

    fun formatTimeOfDaySeconds(secondsOfDay: Double): String {
        if (!secondsOfDay.isFinite()) return "00:00"
        val clamped = secondsOfDay.roundToInt().coerceIn(0, 86_399)
        return String.format(Locale.US, "%02d:%02d", clamped / 3_600, (clamped % 3_600) / 60)
    }

    /** Formats a signed energy balance in kcal using typographical minus (`−`) for negative values. */
    fun formatSignedBalanceKcal(balanceKcal: Double): String {
        if (!balanceKcal.isFinite()) return "0"
        val rounded = balanceKcal.roundToInt()
        return when {
            rounded < 0 -> "\u2212${formatKcalInt(abs(rounded))}"
            rounded > 0 -> "+${formatKcalInt(rounded)}"
            else -> "0"
        }
    }

    /** Formats the ThermalFluxField coordinate whisper (`in X logged · out Y strap[, projected to midnight]`). */
    fun formatThermalFluxWhisper(
        intakeKcal: Double,
        burnKcal: Double,
        isProjected: Boolean,
    ): String {
        val inText = formatKcalInt(safeNonNegInt(intakeKcal))
        val outText = formatKcalInt(safeNonNegInt(burnKcal))
        return if (isProjected) {
            "in $inText logged · out $outText strap, projected to midnight"
        } else {
            "in $inText logged · out $outText strap"
        }
    }

    fun computeMacroProgress(eaten: Double, target: Double?): FoodMacroProgress {
        val safeEaten = eaten.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeTarget = target?.takeIf { it.isFinite() && it > 0.0 }
        if (safeTarget == null) {
            return FoodMacroProgress(safeEaten, null, 0f, if (safeEaten > 0.0) MacroProgressStatus.ON_TARGET else MacroProgressStatus.EMPTY)
        }
        val ratio = safeEaten / safeTarget
        val status = when {
            safeEaten <= 0.0 -> MacroProgressStatus.EMPTY
            ratio > OVER_TARGET_RATIO -> MacroProgressStatus.OVER
            ratio >= ON_TARGET_FLOOR_RATIO -> MacroProgressStatus.ON_TARGET
            else -> MacroProgressStatus.UNDER
        }
        return FoodMacroProgress(safeEaten, safeTarget, ratio.coerceIn(0.0, 1.0).toFloat(), status)
    }

    fun formatCalorieRemaining(eatenKcal: Double, targetKcal: Double?): CalorieBudgetStatus? {
        val safeTarget = targetKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val safeEaten = eatenKcal.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val delta = safeEaten - safeTarget
        val roundedDelta = delta.roundToInt()
        return if (roundedDelta > 0) CalorieBudgetStatus(delta, true, "+${formatKcalInt(roundedDelta)} OVER")
        else CalorieBudgetStatus(delta, false, "${formatKcalInt((-roundedDelta).coerceAtLeast(0))} LEFT")
    }

    fun buildFoodEnergySummaryStrip(eatenKcal: Double, targetKcal: Double?, mgBurnKcal: Double?): FoodEnergySummaryTotals {
        val safeEaten = eatenKcal.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        return FoodEnergySummaryTotals(
            eatenLabel = formatKcalInt(safeEaten.roundToInt()),
            targetLabel = targetKcal?.takeIf { it.isFinite() && it > 0.0 }?.let { formatKcalInt(it.roundToInt()) } ?: "—",
            mgBurnLabel = mgBurnKcal?.takeIf { it.isFinite() && it > 0.0 }?.let { formatKcalInt(it.roundToInt()) } ?: "—",
        )
    }

    fun buildWeekAdherenceBars(week: CoreFood.Week?, targetKcal: Double?, selectedDayKey: String): List<WeekAdherenceDay> {
        val days = week?.days.orEmpty()
        if (days.isEmpty()) return emptyList()
        val safeTarget = targetKcal?.takeIf { it.isFinite() && it > 0.0 }
        val maxFallback = days.maxOfOrNull { d -> d.totals["energy_kcal"]?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0 }?.coerceAtLeast(1.0) ?: 1.0
        return days.map { wd ->
            val eaten = wd.totals["energy_kcal"]?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val letter = dayOfWeekLetter(wd.day)
            val (fraction, isOver) = if (safeTarget != null) {
                val ratio = eaten / safeTarget
                ratio.coerceIn(0.0, 1.0).toFloat() to (ratio > OVER_TARGET_RATIO)
            } else {
                (if (wd.logged && eaten > 0.0) (eaten / maxFallback).coerceIn(0.0, 1.0).toFloat() else 0f) to false
            }
            WeekAdherenceDay(wd.day, letter, eaten, safeTarget, fraction, isOver, wd.logged || eaten > 0.0, wd.day == selectedDayKey)
        }
    }

    internal fun dayOfWeekLetter(dayKey: String): String = when (DayKey.parseOrNull(dayKey)?.dayOfWeek) {
        DayOfWeek.MONDAY -> "M"
        DayOfWeek.TUESDAY -> "T"
        DayOfWeek.WEDNESDAY -> "W"
        DayOfWeek.THURSDAY -> "T"
        DayOfWeek.FRIDAY -> "F"
        DayOfWeek.SATURDAY -> "S"
        DayOfWeek.SUNDAY -> "S"
        null -> "·"
    }

    fun formatNocturnalNadirLine(rhrNadirOffsetHours: Double?): Pair<String, Boolean>? {
        val hrs = rhrNadirOffsetHours?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val formatted = String.format(Locale.US, "%.1fh", hrs)
        return when {
            hrs >= NADIR_DELAYED_MIN_HOURS -> "OVERNIGHT LOWEST RHR $formatted POST-ONSET (DELAYED · OTHER FACTORS)" to true
            hrs <= NADIR_EARLY_MAX_HOURS -> "OVERNIGHT LOWEST RHR $formatted POST-ONSET (EARLY)" to false
            else -> "OVERNIGHT LOWEST RHR $formatted POST-ONSET (MID-NIGHT)" to false
        }
    }

    fun formatMealTimingNadirReadout(
        foodLogLastMealEpochSec: Long?,
        manualOverrideEpochSec: Long? = null,
        bedtimeEpochSec: Long?,
        rhrNadirOffsetHours: Double?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): MealTimingNadirReadout? {
        val bedtime = bedtimeEpochSec?.takeIf { it > 0L } ?: return null
        val resolved = Pharmacokinetics.resolveMealTiming(foodLogLastMealEpochSec, manualOverrideEpochSec, bedtime, rhrNadirOffsetHours) ?: return null
        val lastMealClock = NutritionClock.formats.time(resolved.lastMealEpochSec, zone)
        val preBedStr = String.format(Locale.US, "%.1fh", resolved.assessment.lastMealToBedtimeHours.coerceAtLeast(0.0))
        val nadirPair = formatNocturnalNadirLine(rhrNadirOffsetHours)
        return MealTimingNadirReadout(
            lastMealLine = "LAST MEAL $lastMealClock · $preBedStr PRE-BED",
            statusLabel = resolved.assessment.classification.label,
            classification = resolved.assessment.classification,
            nadirLine = nadirPair?.first,
            nadirDelayed = nadirPair?.second,
        )
    }

    fun selectNightSleepForDay(dayKey: String, sessions: List<SleepSession>, zone: ZoneId = ZoneId.systemDefault()): SleepSession? {
        val date = DayKey.parseOrNull(dayKey) ?: return null
        val minStart = date.atTime(18, 0).atZone(zone).toEpochSecond()
        val maxStart = date.plusDays(1).atTime(12, 0).atZone(zone).toEpochSecond()
        return sessions.asSequence()
            .filter { s -> s.startTs in minStart..maxStart && (s.endTs - s.startTs) >= GooseNocturnalNadirMath.MIN_SLEEP_COVERAGE_SEC }
            .maxByOrNull { it.endTs - it.startTs }
    }

    fun formulaDisplayName(wire: String?): String = when (wire) {
        "revisedHarrisBenedict" -> "Revised Harris–Benedict"
        "katchMcArdle" -> "Katch–McArdle"
        else -> "Mifflin–St Jeor"
    }

    fun activityDisplayName(wire: String?): String = when (wire) {
        "sedentary" -> "Sedentary"
        "light" -> "Light"
        "moderate" -> "Moderate"
        "high" -> "High"
        "veryHigh" -> "Very High"
        else -> "Light"
    }

    fun formatStrapBias(strapKcal: Double?, adaptiveKcal: Double?): String? {
        val strap = strapKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val adaptive = adaptiveKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val pct = ((strap - adaptive) / adaptive * 100.0).roundToInt()
        return when {
            abs(pct) < STRAP_BIAS_AGREE_PCT -> "Strap agrees with food+scale"
            pct > 0 -> "Strap reads +$pct% above food+scale"
            else -> "Strap reads $pct% below food+scale"
        }
    }

    fun buildTdeeCorridorSummary(energyPlan: CoreEnergyPlan.Plan?, dietPlanDay: CoreDietPlan.PlanDay?): TdeeCorridorSummary {
        val formulaKcal = energyPlan?.formulaTdeeKcal?.takeIf { it.isFinite() && it > 0.0 }
        val formulaDetail = if (energyPlan != null) "${formulaDisplayName(energyPlan.currentFormula)} · ${activityDisplayName(energyPlan.activity)}" else "Profile basal + activity"
        val formulaRow = TdeeCorridorEntry("Formula TDEE", formulaDetail, formatKcalPerDay(formulaKcal), formulaKcal)

        val strapKcal = (dietPlanDay?.strapKcal ?: energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal)?.takeIf { it.isFinite() && it > 0.0 }
        val strapDetail = when {
            energyPlan != null && energyPlan.totalDays > 0 -> {
                val qTag = if (energyPlan.burnQuality == "measured" || energyPlan.burnQuality == "mixed") energyPlan.burnQuality else "modelled"
                "${energyPlan.measuredDays}/${energyPlan.totalDays}d $qTag"
            }
            strapKcal != null -> "Heart-rate burn"
            else -> "Awaiting strap burn"
        }
        val strapRow = TdeeCorridorEntry("Strap measured", strapDetail, formatKcalPerDay(strapKcal), strapKcal)

        val dietReal = dietPlanDay?.realBurnKcal?.takeIf { dietPlanDay.expenditure == "estimate" && it.isFinite() && it > 0.0 }
        val planBalance = energyPlan?.balanceKcal?.takeIf { it.isFinite() && it > 0.0 }
        val adaptiveKcal = dietReal ?: planBalance
        val adaptiveLow = if (dietReal != null) dietPlanDay.realBurnLowKcal else energyPlan?.balanceLowKcal
        val adaptiveHigh = if (dietReal != null) dietPlanDay.realBurnHighKcal else energyPlan?.balanceHighKcal
        val adaptiveValueText = if (adaptiveKcal != null) {
            val halfSpan = if (adaptiveLow != null && adaptiveHigh != null && adaptiveLow.isFinite() && adaptiveHigh.isFinite() && adaptiveHigh > adaptiveLow) {
                ((adaptiveHigh - adaptiveLow) / 2.0).roundToInt()
            } else null
            if (halfSpan != null && halfSpan > 0) "${formatKcalInt(adaptiveKcal.roundToInt())} ± $halfSpan kcal/d" else formatKcalPerDay(adaptiveKcal)
        } else "—"
        val adaptiveDetail = when {
            dietReal != null -> "${dietPlanDay.completeDays} complete days"
            planBalance != null && energyPlan.balanceIntakeDays != null && energyPlan.balanceWindowDays != null -> "${energyPlan.balanceIntakeDays}/${energyPlan.balanceWindowDays}d logged"
            dietPlanDay != null -> "${dietPlanDay.completeDays}/${dietPlanDay.needCompleteDays} complete days · ${dietPlanDay.weighIns ?: 0}/${dietPlanDay.needWeighIns} weigh-ins"
            energyPlan != null -> "${energyPlan.intakeDays}/14 complete days · weigh-ins calibrating"
            else -> "0/14 complete days · 0/6 weigh-ins"
        }
        val adaptiveRow = TdeeCorridorEntry("Adaptive food + scale", adaptiveDetail, adaptiveValueText, adaptiveKcal)

        val computedSpread = energyPlan?.corridorSpreadKcal?.takeIf { it.isFinite() && it >= 0.0 } ?: run {
            val present = listOfNotNull(formulaKcal, strapKcal, adaptiveKcal)
            if (present.size >= 2) present.max() - present.min() else null
        }
        return TdeeCorridorSummary(
            formulaRow = formulaRow,
            strapRow = strapRow,
            adaptiveRow = adaptiveRow,
            spreadLine = computedSpread?.let { "${formatKcalInt(it.roundToInt())} kcal spread" },
            tefLine = energyPlan?.thermicEffectKcal?.takeIf { it.isFinite() && it > 0.0 }?.let { "TEF ~${formatKcalInt(it.roundToInt())} kcal/d" },
            strapBiasLine = formatStrapBias(strapKcal, adaptiveKcal),
            adaptiveLowKcal = adaptiveLow?.takeIf { it.isFinite() && it > 0.0 },
            adaptiveHighKcal = adaptiveHigh?.takeIf { it.isFinite() && it > 0.0 },
        )
    }

    fun computeTdeeCalibrationRailGeometry(corridor: TdeeCorridorSummary): TdeeCalibrationRailBounds? {
        val f = corridor.formulaRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val s = corridor.strapRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val a = corridor.adaptiveRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val loBand = corridor.adaptiveLowKcal?.takeIf { it.isFinite() && it > 0.0 }
        val hiBand = corridor.adaptiveHighKcal?.takeIf { it.isFinite() && it > 0.0 }
        val values = listOfNotNull(f, s, a, loBand, hiBand)
        if (values.isEmpty()) return null
        val pad = maxOf(values.max() - values.min(), 250.0) * 0.16
        val domainMin = (values.min() - pad).coerceAtLeast(0.0)
        val domainMax = maxOf(values.max() + pad, domainMin + 100.0)
        val span = (domainMax - domainMin).coerceAtLeast(1.0)
        fun norm(v: Double?): Float? = v?.let { ((it - domainMin) / span).toFloat().coerceIn(0f, 1f) }
        val validBand = loBand != null && hiBand != null && hiBand > loBand
        return TdeeCalibrationRailBounds(domainMin, domainMax, norm(f), norm(s), norm(a), if (validBand) norm(loBand) else null, if (validBand) norm(hiBand) else null)
    }

    fun buildUnifiedEnergyHistory30d(detail: CoreEnergyDetail.Detail, bodySnapshot: CoreBody.Snapshot?): UnifiedEnergyHistoryModel {
        val todayDate = DayKey.parseOrNull(detail.today) ?: LocalDate.now()
        val firstDate = todayDate.minusDays(29)
        val summaryByDay = detail.summaries.associateBy { it.day }
        val weightByDay = LinkedHashMap<String, Double>()
        bodySnapshot?.weighIns?.forEach { if (it.value.isFinite() && it.value > 0.0) weightByDay[it.day] = it.value }
        bodySnapshot?.weight?.forEach { if (it.value.isFinite() && it.value > 0.0) weightByDay[it.day] = it.value }
        val days = ArrayList<UnifiedEnergyHistoryDay>(30)
        for (idx in 0 until 30) {
            val key = DayKey.format(firstDate.plusDays(idx.toLong()))
            if (key == detail.today) continue
            val sum = summaryByDay[key]
            val total = sum?.total?.takeIf { it.isFinite() && it > 0.0 }
            val basal = sum?.basal?.takeIf { it.isFinite() && it > 0.0 }
            val active = sum?.active?.takeIf { it.isFinite() && it >= 0.0 }
            val intake = detail.intake[key]?.takeIf { it.isFinite() && it > 0.0 }
            val weight = weightByDay[key]?.takeIf { it.isFinite() && it > 0.0 }
            if (total != null || intake != null || weight != null) {
                days.add(UnifiedEnergyHistoryDay(key, idx, basal, active, total, intake, if (intake != null && total != null) intake - total else null, weight))
            }
        }
        val usual = detail.usualTotal?.takeIf { it.isFinite() && it > 0.0 }
        val maxKcalVal = maxOf(days.mapNotNull { it.totalBurnKcal }.maxOrNull() ?: 0.0, days.mapNotNull { it.intakeKcal }.maxOrNull() ?: 0.0, usual ?: 0.0)
        val weights = days.mapNotNull { it.scaleWeightKg }
        val weightDomain = if (weights.isNotEmpty()) {
            val wPad = maxOf(0.5, (weights.max() - weights.min()) * 0.20)
            (weights.min() - wPad).coerceAtLeast(1.0) to (weights.max() + wPad)
        } else null
        return UnifiedEnergyHistoryModel(days, maxOf(maxKcalVal * 1.12, 100.0), usual, weightDomain, detail.today, DayKey.format(firstDate), DayKey.format(todayDate.minusDays(1)))
    }

    fun computeEnergyBalance(eatenKcal: Double?, burnedKcal: Double?): EnergyBalanceReadout? {
        val eaten = eatenKcal?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val burned = burnedKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val balance = eaten - burned
        val rounded = balance.roundToInt()
        val label = when {
            rounded > 0 -> "+${formatKcalInt(rounded)} KCAL SURPLUS"
            rounded < 0 -> "-${formatKcalInt(abs(rounded))} KCAL DEFICIT"
            else -> "0 kcal balanced"
        }
        return EnergyBalanceReadout(balance, rounded > 0, (abs(balance) / maxOf(burned, 1.0)).coerceIn(0.0, 1.0).toFloat(), label)
    }

    fun buildEnergySplitCells(total: Double?, basal: Double?, movement: Double?, training: Double?, basalFallback: Double? = null): List<EnergySplitShare> {
        val denom = total?.takeIf { it.isFinite() && it > 0.0 }
        fun cell(label: String, value: Double?, allowShare: Boolean = true): EnergySplitShare {
            val v = value?.takeIf { it.isFinite() && it >= 0.0 }
            val kcal = v?.let { formatKcalInt(it.roundToInt()) } ?: "—"
            val share = if (allowShare && v != null && denom != null) "${((v / denom) * 100.0).coerceIn(0.0, 100.0).roundToInt()}%" else "—"
            return EnergySplitShare(label, kcal, share)
        }
        val measuredBasal = basal?.takeIf { it.isFinite() && it >= 0.0 }
        return listOf(
            if (measuredBasal != null) cell("Basal", measuredBasal, true) else cell("Basal", basalFallback, false),
            cell("Movement", movement),
            cell("Training", training),
        )
    }

    fun formatOtherIntakeSource(source: String?): String = when (source?.trim()) {
        "healthConnect" -> "Health Connect"
        "appleHealth" -> "Apple Health"
        "csv" -> "Nutrition CSV"
        "manual" -> "Manual Entry"
        else -> source?.trim()?.takeIf { it.isNotEmpty() } ?: "Imported Nutrition"
    }

    fun formatOtherIntakeNote(kcal: Double?, source: String?): String? =
        kcal?.takeIf { it.isFinite() && it > 0.0 }?.let { "${formatKcalInt(it.roundToInt())} kcal via ${formatOtherIntakeSource(source)}" }

    fun formatPlanDayContextLine(planDay: CoreDietPlan.PlanDay?): String? {
        if (planDay == null) return null
        val parts = mutableListOf<String>()
        when (planDay.phase) {
            "dietBreak" -> parts += "DIET BREAK"
            "transition" -> parts += "TRANSITION"
            "holding" -> parts += "HOLDING"
        }
        if (planDay.showsTrainingLabel) parts += if (planDay.isTrainingDay) "TRAINING DAY" else "REST DAY"
        if (planDay.showsActiveBonus && planDay.activeBonusKcal.isFinite() && planDay.activeBonusKcal >= 1.0) {
            parts += "+${formatKcalInt(planDay.activeBonusKcal.roundToInt())} KCAL ACTIVE BONUS"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun buildWeightTrendReadout(snapshot: CoreBody.Snapshot?, dietPlanDay: CoreDietPlan.PlanDay?): WeightTrendReadout? {
        val latest = snapshot?.weighIns?.maxByOrNull { it.takenAt ?: DayKey.parseEpochMsOrNull(it.day) ?: 0L } ?: snapshot?.weight?.lastOrNull() ?: return null
        if (!latest.value.isFinite() || latest.value <= 0.0) return null
        val trend = dietPlanDay?.trendKgPerWeek?.takeIf { it.isFinite() }
        val latestStr = String.format(Locale.US, "%.1f kg", latest.value)
        val summary = when {
            trend != null -> "$latestStr · ${if (trend > 0.005) "+" else ""}${String.format(Locale.US, "%.2f", trend)} kg/wk"
            snapshot?.weightChangeKg?.isFinite() == true -> {
                val ch = snapshot.weightChangeKg
                "$latestStr · ${if (ch > 0.05) "+" else ""}${String.format(Locale.US, "%.1f", ch)} kg"
            }
            else -> latestStr
        }
        return WeightTrendReadout(latest.value, trend, summary)
    }

    fun formatFoodEnergySummaryLine(
        summary: NutritionDaySummary?,
        targetKcal: Double? = null,
        mgBurnKcal: Double? = null,
        latestMealTimeLabel: String? = null,
        hoursPreBed: Double? = null,
        isEvening: Boolean = false,
    ): FoodEnergySummaryLine {
        val logged = summary != null && summary.hasLoggedMeals
        val eaten = if (logged) summary!!.totalKcal.takeIf { it.isFinite() && it > 0.0 } else null
        val other = summary?.otherKcal?.takeIf { it.isFinite() && it > 0.0 }
        val effectiveKcal = eaten ?: other
        val burn = mgBurnKcal?.takeIf { it.isFinite() && it > 0.0 }
        val target = targetKcal?.takeIf { it.isFinite() && it > 0.0 }
        val subtitle = when {
            logged && isEvening && !latestMealTimeLabel.isNullOrBlank() && hoursPreBed != null && hoursPreBed.isFinite() && hoursPreBed >= 0.0 ->
                "Last meal $latestMealTimeLabel · ${String.format(Locale.US, "%.1fh", hoursPreBed)} pre-bed"
            logged -> {
                val base = "${safeNonNegInt(summary!!.proteinG)}g P · ${safeNonNegInt(summary.carbsG)}g C · ${safeNonNegInt(summary.fatG)}g F"
                if (burn != null) "$base · Burn ${formatKcalInt(burn.roundToInt())} kcal" else base
            }
            other != null -> {
                val base = "${formatKcalInt(other.roundToInt())} kcal via ${formatOtherIntakeSource(summary.otherSource)}"
                if (burn != null) "$base · Burn ${formatKcalInt(burn.roundToInt())} kcal" else base
            }
            burn != null -> "Burned ${formatKcalInt(burn.roundToInt())} kcal · No meals logged"
            else -> "Meals, energy balance & macros"
        }
        val (trailing, emphasize) = when {
            effectiveKcal != null && target != null -> "${formatKcalInt(effectiveKcal.roundToInt())} / ${formatKcalInt(target.roundToInt())}" to false
            effectiveKcal != null -> "${formatKcalInt(effectiveKcal.roundToInt())} kcal" to false
            else -> "Log" to true
        }
        return FoodEnergySummaryLine(subtitle, trailing, emphasize)
    }

    fun formatShortDayLabel(dayKey: String): String =
        DayKey.parseOrNull(dayKey)?.let(::gooseShortDayLabel) ?: dayKey

    fun nextDayKey(dayKey: String): String =
        DayKey.format((DayKey.parseOrNull(dayKey) ?: LocalDate.now()).plusDays(1))

    fun previewEditedEntryTotals(entry: CoreFood.Entry, newGrams: Double): Map<String, Double> {
        val safeGrams = newGrams.takeIf { it.isFinite() && it > 0.0 } ?: return emptyMap()
        val per100 = entry.per100g
        if (!per100.isNullOrEmpty()) return per100.mapValues { it.value * safeGrams / 100.0 }
        val oldGrams = entry.grams?.takeIf { it.isFinite() && it > 0.0 } ?: return entry.totals
        return entry.totals.mapValues { it.value * (safeGrams / oldGrams) }
    }
}

fun formatFoodEnergySummaryLine(
    summary: NutritionDaySummary?,
    targetKcal: Double? = null,
    mgBurnKcal: Double? = null,
    latestMealTimeLabel: String? = null,
    hoursPreBed: Double? = null,
    isEvening: Boolean = false,
): FoodEnergySummaryLine = GooseFoodEnergyModels.formatFoodEnergySummaryLine(
    summary = summary,
    targetKcal = targetKcal,
    mgBurnKcal = mgBurnKcal,
    latestMealTimeLabel = latestMealTimeLabel,
    hoursPreBed = hoursPreBed,
    isEvening = isEvening,
)
