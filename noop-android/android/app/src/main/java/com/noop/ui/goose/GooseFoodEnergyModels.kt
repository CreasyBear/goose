package com.noop.ui.goose

import com.noop.biohack.MealTimingClass
import com.noop.biohack.Pharmacokinetics
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.DayKey
import com.noop.data.SleepSession
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Underline tabs for [GooseFoodEnergyScreen]. */
enum class FoodEnergySegment(val label: String) {
    LOG("Log"),
    ENERGY("Energy"),
    PLAN("Plan"),
}

/** Comparison curve selector for the 24-hour burn-rate oscilloscope (`CoreEnergyDetail.read`). */
enum class EnergyComparisonMode(val wire: String, val label: String) {
    PREV_DAY("previousDay", "Prev Day"),
    SEVEN_DAY("sevenDay", "7D Med"),
    THIRTY_DAY("thirtyDay", "30D Med"),
}

/** 30-day energy history series switcher. */
enum class EnergyHistorySeries(val label: String) {
    BURNED("Burned"),
    EATEN("Eaten"),
    BALANCE("Balance"),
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

data class FoodEnergySummaryStrip(
    val eatenLabel: String,
    val targetLabel: String,
    val mgBurnLabel: String,
)

data class WeekAdherenceBar(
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

data class TdeeCorridorRow(
    val label: String,
    val detail: String,
    val valueText: String,
    val kcal: Double?,
)

data class TdeeCorridorSummary(
    val formulaRow: TdeeCorridorRow,
    val strapRow: TdeeCorridorRow,
    val adaptiveRow: TdeeCorridorRow,
    val spreadLine: String?,
    val tefLine: String?,
    val strapBiasLine: String?,
    val adaptiveLowKcal: Double? = null,
    val adaptiveHighKcal: Double? = null,
)

/** Normalized horizontal positions (`[0f, 1f]`) for the `36dp` spatial 3-route TDEE calibration rail. */
data class TdeeCalibrationRailGeometry(
    val domainMinKcal: Double,
    val domainMaxKcal: Double,
    val formulaFrac: Float?,
    val strapFrac: Float?,
    val adaptiveCenterFrac: Float?,
    val adaptiveLowFrac: Float?,
    val adaptiveHighFrac: Float?,
)

/** Single calendar slot for the unified `30D Intake vs Burn + Scale Weight` chart. */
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

/** Prepared model for the unified 30-day simultaneous burn + intake cap ticks + scale weight chart. */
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

data class EnergySplitCell(
    val label: String,
    val kcalText: String,
    val shareText: String,
)

data class EveningSentenceTag(
    val label: String,
    val isWatch: Boolean,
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

    private val HH_MM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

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
        return if (v < 10.0 && abs(v - v.roundToInt()) >= 0.05) {
            String.format(Locale.US, "%.1f", v)
        } else {
            v.roundToInt().toString()
        }
    }

    fun formatTimeOfDaySeconds(secondsOfDay: Double): String {
        if (!secondsOfDay.isFinite()) return "00:00"
        val clamped = secondsOfDay.roundToInt().coerceIn(0, 86_399)
        val hours = clamped / 3_600
        val minutes = (clamped % 3_600) / 60
        return String.format(Locale.US, "%02d:%02d", hours, minutes)
    }

    fun computeMacroProgress(
        eaten: Double,
        target: Double?,
    ): FoodMacroProgress {
        val safeEaten = eaten.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeTarget = target?.takeIf { it.isFinite() && it > 0.0 }
        if (safeTarget == null) {
            return FoodMacroProgress(
                eaten = safeEaten,
                target = null,
                fraction = 0f,
                status = if (safeEaten > 0.0) MacroProgressStatus.ON_TARGET else MacroProgressStatus.EMPTY,
            )
        }
        val ratio = safeEaten / safeTarget
        val status = when {
            safeEaten <= 0.0 -> MacroProgressStatus.EMPTY
            ratio > OVER_TARGET_RATIO -> MacroProgressStatus.OVER
            ratio >= ON_TARGET_FLOOR_RATIO -> MacroProgressStatus.ON_TARGET
            else -> MacroProgressStatus.UNDER
        }
        return FoodMacroProgress(
            eaten = safeEaten,
            target = safeTarget,
            fraction = ratio.coerceIn(0.0, 1.0).toFloat(),
            status = status,
        )
    }

    fun formatCalorieRemaining(
        eatenKcal: Double,
        targetKcal: Double?,
    ): CalorieBudgetStatus? {
        val safeTarget = targetKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val safeEaten = eatenKcal.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val delta = safeEaten - safeTarget
        val roundedDelta = delta.roundToInt()
        return if (roundedDelta > 0) {
            CalorieBudgetStatus(
                deltaKcal = delta,
                isOver = true,
                label = "+${formatKcalInt(roundedDelta)} OVER",
            )
        } else {
            val left = (-roundedDelta).coerceAtLeast(0)
            CalorieBudgetStatus(
                deltaKcal = delta,
                isOver = false,
                label = "${formatKcalInt(left)} LEFT",
            )
        }
    }

    fun buildFoodEnergySummaryStrip(
        eatenKcal: Double,
        targetKcal: Double?,
        mgBurnKcal: Double?,
    ): FoodEnergySummaryStrip {
        val safeEaten = eatenKcal.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val eatenText = formatKcalInt(safeEaten.roundToInt())
        val targetText = targetKcal?.takeIf { it.isFinite() && it > 0.0 }?.let { formatKcalInt(it.roundToInt()) } ?: "—"
        val burnText = mgBurnKcal?.takeIf { it.isFinite() && it > 0.0 }?.let { formatKcalInt(it.roundToInt()) } ?: "—"
        return FoodEnergySummaryStrip(
            eatenLabel = eatenText,
            targetLabel = targetText,
            mgBurnLabel = burnText,
        )
    }

    fun buildWeekAdherenceBars(
        week: CoreFood.Week?,
        targetKcal: Double?,
        selectedDayKey: String,
    ): List<WeekAdherenceBar> {
        val days = week?.days.orEmpty()
        if (days.isEmpty()) return emptyList()
        val safeTarget = targetKcal?.takeIf { it.isFinite() && it > 0.0 }
        val maxFallback = days.maxOfOrNull { d ->
            d.totals["energy_kcal"]?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        }?.coerceAtLeast(1.0) ?: 1.0

        return days.map { wd ->
            val eaten = wd.totals["energy_kcal"]?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val letter = dayOfWeekLetter(wd.day)
            val fraction: Float
            val isOver: Boolean
            if (safeTarget != null) {
                val ratio = eaten / safeTarget
                fraction = ratio.coerceIn(0.0, 1.0).toFloat()
                isOver = ratio > OVER_TARGET_RATIO
            } else {
                fraction = if (wd.logged && eaten > 0.0) (eaten / maxFallback).coerceIn(0.0, 1.0).toFloat() else 0f
                isOver = false
            }
            WeekAdherenceBar(
                dayKey = wd.day,
                dayLetter = letter,
                eatenKcal = eaten,
                targetKcal = safeTarget,
                fraction = fraction,
                isOverTarget = isOver,
                logged = wd.logged || eaten > 0.0,
                isSelected = wd.day == selectedDayKey,
            )
        }
    }

    internal fun dayOfWeekLetter(dayKey: String): String {
        val date = DayKey.parseOrNull(dayKey) ?: return "·"
        return when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "M"
            DayOfWeek.TUESDAY -> "T"
            DayOfWeek.WEDNESDAY -> "W"
            DayOfWeek.THURSDAY -> "T"
            DayOfWeek.FRIDAY -> "F"
            DayOfWeek.SATURDAY -> "S"
            DayOfWeek.SUNDAY -> "S"
            null -> "·"
        }
    }

    /**
     * Formats overnight nocturnal RHR nadir offset into factual Editorial Dawn status:
     * - `<= 4.0h` -> `"NOCTURNAL RHR NADIR 2.9h POST-ONSET (EARLY)"`
     * - `>= 4.5h` -> `"NOCTURNAL RHR NADIR 4.9h POST-ONSET (DELAYED · CONFOUNDER)"`
     * - `(4.0h, 4.5h)` -> `"NOCTURNAL RHR NADIR 4.2h POST-ONSET (MID-NIGHT)"`
     */
    fun formatNocturnalNadirLine(rhrNadirOffsetHours: Double?): Pair<String, Boolean>? {
        val hrs = rhrNadirOffsetHours?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val formatted = String.format(Locale.US, "%.1fh", hrs)
        return when {
            hrs >= NADIR_DELAYED_MIN_HOURS ->
                "NOCTURNAL RHR NADIR $formatted POST-ONSET (DELAYED · CONFOUNDER)" to true
            hrs <= NADIR_EARLY_MAX_HOURS ->
                "NOCTURNAL RHR NADIR $formatted POST-ONSET (EARLY)" to false
            else ->
                "NOCTURNAL RHR NADIR $formatted POST-ONSET (MID-NIGHT)" to false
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
        val resolved = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = foodLogLastMealEpochSec,
            manualOverrideEpochSec = manualOverrideEpochSec,
            bedtimeEpochSec = bedtime,
            rhrNadirOffsetHours = rhrNadirOffsetHours,
        ) ?: return null

        val lastMealClock = Instant.ofEpochSecond(resolved.lastMealEpochSec)
            .atZone(zone)
            .format(HH_MM_FORMATTER)
        val preBedHours = resolved.assessment.lastMealToBedtimeHours.coerceAtLeast(0.0)
        val preBedStr = String.format(Locale.US, "%.1fh", preBedHours)
        val lastMealLine = "LAST MEAL $lastMealClock · $preBedStr PRE-BED"
        val nadirPair = formatNocturnalNadirLine(rhrNadirOffsetHours)

        return MealTimingNadirReadout(
            lastMealLine = lastMealLine,
            statusLabel = resolved.assessment.classification.label,
            classification = resolved.assessment.classification,
            nadirLine = nadirPair?.first,
            nadirDelayed = nadirPair?.second,
        )
    }

    /**
     * Selects the primary overnight [SleepSession] following [dayKey]'s evening meals
     * (start inside `[dayKey 18:00, (dayKey + 1) 12:00]`, duration `>= 2h`, longest wins).
     */
    fun selectNightSleepForDay(
        dayKey: String,
        sessions: List<SleepSession>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): SleepSession? {
        val date = DayKey.parseOrNull(dayKey) ?: return null
        val minStart = date.atTime(18, 0).atZone(zone).toEpochSecond()
        val maxStart = date.plusDays(1).atTime(12, 0).atZone(zone).toEpochSecond()
        return sessions
            .asSequence()
            .filter { s ->
                s.startTs in minStart..maxStart &&
                    (s.endTs - s.startTs) >= GooseNocturnalNadirMath.MIN_SLEEP_COVERAGE_SEC
            }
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

    fun formatStrapBias(
        strapKcal: Double?,
        adaptiveKcal: Double?,
    ): String? {
        val strap = strapKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val adaptive = adaptiveKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val pct = ((strap - adaptive) / adaptive * 100.0).roundToInt()
        return when {
            abs(pct) < STRAP_BIAS_AGREE_PCT -> "Strap agrees with food+scale"
            pct > 0 -> "Strap reads +$pct% above food+scale"
            else -> "Strap reads $pct% below food+scale"
        }
    }

    fun buildTdeeCorridorSummary(
        energyPlan: CoreEnergyPlan.Plan?,
        dietPlanDay: CoreDietPlan.PlanDay?,
    ): TdeeCorridorSummary {
        val formulaKcal = energyPlan?.formulaTdeeKcal?.takeIf { it.isFinite() && it > 0.0 }
        val formulaDetail = if (energyPlan != null) {
            "${formulaDisplayName(energyPlan.currentFormula)} · ${activityDisplayName(energyPlan.activity)}"
        } else {
            "Profile basal + activity"
        }
        val formulaRow = TdeeCorridorRow(
            label = "FORMULA TDEE",
            detail = formulaDetail,
            valueText = formatKcalPerDay(formulaKcal),
            kcal = formulaKcal,
        )

        val strapKcal = (dietPlanDay?.strapKcal ?: energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal)
            ?.takeIf { it.isFinite() && it > 0.0 }
        val strapDetail = when {
            energyPlan != null && energyPlan.totalDays > 0 -> {
                val qTag = when (energyPlan.burnQuality) {
                    "measured" -> "measured"
                    "mixed" -> "mixed"
                    else -> "modelled"
                }
                "${energyPlan.measuredDays}/${energyPlan.totalDays}d $qTag"
            }
            strapKcal != null -> "MG heart-rate burn"
            else -> "Awaiting strap burn"
        }
        val strapRow = TdeeCorridorRow(
            label = "MG STRAP MEASURED",
            detail = strapDetail,
            valueText = formatKcalPerDay(strapKcal),
            kcal = strapKcal,
        )

        val dietReal = dietPlanDay?.realBurnKcal
            ?.takeIf { dietPlanDay.expenditure == "estimate" && it.isFinite() && it > 0.0 }
        val planBalance = energyPlan?.balanceKcal?.takeIf { it.isFinite() && it > 0.0 }
        val adaptiveKcal = dietReal ?: planBalance
        val adaptiveLow = if (dietReal != null) dietPlanDay.realBurnLowKcal else energyPlan?.balanceLowKcal
        val adaptiveHigh = if (dietReal != null) dietPlanDay.realBurnHighKcal else energyPlan?.balanceHighKcal

        val adaptiveValueText = if (adaptiveKcal != null) {
            val halfSpan = if (adaptiveLow != null && adaptiveHigh != null &&
                adaptiveLow.isFinite() && adaptiveHigh.isFinite() && adaptiveHigh > adaptiveLow
            ) {
                ((adaptiveHigh - adaptiveLow) / 2.0).roundToInt()
            } else {
                null
            }
            if (halfSpan != null && halfSpan > 0) {
                "${formatKcalInt(adaptiveKcal.roundToInt())} ± $halfSpan kcal/d"
            } else {
                formatKcalPerDay(adaptiveKcal)
            }
        } else {
            "—"
        }

        val adaptiveDetail = when {
            dietReal != null -> "${dietPlanDay.completeDays} complete days"
            planBalance != null && energyPlan.balanceIntakeDays != null && energyPlan.balanceWindowDays != null ->
                "${energyPlan.balanceIntakeDays}/${energyPlan.balanceWindowDays}d logged"
            dietPlanDay != null ->
                "${dietPlanDay.completeDays}/${dietPlanDay.needCompleteDays} complete days · ${dietPlanDay.weighIns ?: 0}/${dietPlanDay.needWeighIns} weigh-ins"
            energyPlan != null ->
                "${energyPlan.intakeDays}/14 complete days · weigh-ins calibrating"
            else -> "0/14 complete days · 0/6 weigh-ins"
        }
        val adaptiveRow = TdeeCorridorRow(
            label = "ADAPTIVE FOOD + SCALE",
            detail = adaptiveDetail,
            valueText = adaptiveValueText,
            kcal = adaptiveKcal,
        )

        val computedSpread = energyPlan?.corridorSpreadKcal?.takeIf { it.isFinite() && it >= 0.0 }
            ?: run {
                val present = listOfNotNull(formulaKcal, strapKcal, adaptiveKcal)
                if (present.size >= 2) present.max() - present.min() else null
            }
        val spreadLine = computedSpread?.let { "${formatKcalInt(it.roundToInt())} kcal spread" }
        val tefLine = energyPlan?.thermicEffectKcal
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { "TEF ~${formatKcalInt(it.roundToInt())} kcal/d" }
        val strapBiasLine = formatStrapBias(strapKcal, adaptiveKcal)

        val safeAdaptiveLow = adaptiveLow?.takeIf { it.isFinite() && it > 0.0 }
        val safeAdaptiveHigh = adaptiveHigh?.takeIf { it.isFinite() && it > 0.0 }

        return TdeeCorridorSummary(
            formulaRow = formulaRow,
            strapRow = strapRow,
            adaptiveRow = adaptiveRow,
            spreadLine = spreadLine,
            tefLine = tefLine,
            strapBiasLine = strapBiasLine,
            adaptiveLowKcal = safeAdaptiveLow,
            adaptiveHighKcal = safeAdaptiveHigh,
        )
    }

    /**
     * Normalizes the 3 TDEE routes (`Formula`, `Strap`, `28d Adaptive low..high`) onto a
     * shared `0f..1f` calibration rail with breathing padding so all markers stay legible.
     */
    fun computeTdeeCalibrationRailGeometry(
        corridor: TdeeCorridorSummary,
    ): TdeeCalibrationRailGeometry? {
        val f = corridor.formulaRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val s = corridor.strapRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val a = corridor.adaptiveRow.kcal?.takeIf { it.isFinite() && it > 0.0 }
        val loBand = corridor.adaptiveLowKcal?.takeIf { it.isFinite() && it > 0.0 }
        val hiBand = corridor.adaptiveHighKcal?.takeIf { it.isFinite() && it > 0.0 }

        val values = listOfNotNull(f, s, a, loBand, hiBand)
        if (values.isEmpty()) return null
        val rawMin = values.min()
        val rawMax = values.max()
        val baseSpan = maxOf(rawMax - rawMin, 250.0)
        val pad = baseSpan * 0.16
        val domainMin = (rawMin - pad).coerceAtLeast(0.0)
        val domainMax = maxOf(rawMax + pad, domainMin + 100.0)
        val span = (domainMax - domainMin).coerceAtLeast(1.0)
        fun norm(v: Double?): Float? = v?.let { ((it - domainMin) / span).toFloat().coerceIn(0f, 1f) }

        val validBand = loBand != null && hiBand != null && hiBand > loBand
        return TdeeCalibrationRailGeometry(
            domainMinKcal = domainMin,
            domainMaxKcal = domainMax,
            formulaFrac = norm(f),
            strapFrac = norm(s),
            adaptiveCenterFrac = norm(a),
            adaptiveLowFrac = if (validBand) norm(loBand) else null,
            adaptiveHighFrac = if (validBand) norm(hiBand) else null,
        )
    }

    /**
     * Builds the unified 30-day Intake vs Burn + Scale Weight dataset (eliminating the legacy
     * 3-way `Burned | Eaten | Balance` radio switcher).
     */
    fun buildUnifiedEnergyHistory30d(
        detail: CoreEnergyDetail.Detail,
        bodySnapshot: CoreBody.Snapshot?,
    ): UnifiedEnergyHistoryModel {
        val todayDate = DayKey.parseOrNull(detail.today) ?: LocalDate.now()
        val firstDate = todayDate.minusDays(29)
        val summaryByDay = detail.summaries.associateBy { it.day }

        // Prefer smooth trend weight series when available, falling back to raw weigh-ins per day
        val weightByDay = LinkedHashMap<String, Double>()
        bodySnapshot?.weighIns?.forEach { w ->
            if (w.value.isFinite() && w.value > 0.0) weightByDay[w.day] = w.value
        }
        bodySnapshot?.weight?.forEach { w ->
            if (w.value.isFinite() && w.value > 0.0) weightByDay[w.day] = w.value
        }

        val days = ArrayList<UnifiedEnergyHistoryDay>(30)
        for (idx in 0 until 30) {
            val d = firstDate.plusDays(idx.toLong())
            val key = DayKey.format(d)
            if (key == detail.today) continue
            val sum = summaryByDay[key]
            val total = sum?.total?.takeIf { it.isFinite() && it > 0.0 }
            val basal = sum?.basal?.takeIf { it.isFinite() && it > 0.0 }
            val active = sum?.active?.takeIf { it.isFinite() && it >= 0.0 }
            val intake = detail.intake[key]?.takeIf { it.isFinite() && it > 0.0 }
            val weight = weightByDay[key]?.takeIf { it.isFinite() && it > 0.0 }
            val net = if (intake != null && total != null) intake - total else null
            if (total != null || intake != null || weight != null) {
                days.add(
                    UnifiedEnergyHistoryDay(
                        dayKey = key,
                        slotIdx = idx,
                        basalKcal = basal,
                        activeKcal = active,
                        totalBurnKcal = total,
                        intakeKcal = intake,
                        netBalanceKcal = net,
                        scaleWeightKg = weight,
                    ),
                )
            }
        }

        val usual = detail.usualTotal?.takeIf { it.isFinite() && it > 0.0 }
        val maxKcalVal = maxOf(
            days.mapNotNull { it.totalBurnKcal }.maxOrNull() ?: 0.0,
            days.mapNotNull { it.intakeKcal }.maxOrNull() ?: 0.0,
            usual ?: 0.0,
        )
        val burnMaxKcal = maxOf(maxKcalVal * 1.12, 100.0)

        val weights = days.mapNotNull { it.scaleWeightKg }
        val weightDomain = if (weights.isNotEmpty()) {
            val wMin = weights.min()
            val wMax = weights.max()
            val wPad = maxOf(0.5, (wMax - wMin) * 0.20)
            (wMin - wPad).coerceAtLeast(1.0) to (wMax + wPad)
        } else {
            null
        }

        return UnifiedEnergyHistoryModel(
            days = days,
            burnMaxKcal = burnMaxKcal,
            usualBurnKcal = usual,
            weightDomainKg = weightDomain,
            todayKey = detail.today,
            firstDateIso = DayKey.format(firstDate),
            lastDateIso = DayKey.format(todayDate.minusDays(1)),
        )
    }

    fun computeEnergyBalance(
        eatenKcal: Double?,
        burnedKcal: Double?,
    ): EnergyBalanceReadout? {
        val eaten = eatenKcal?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val burned = burnedKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val balance = eaten - burned
        val rounded = balance.roundToInt()
        val frac = (abs(balance) / maxOf(burned, 1.0)).coerceIn(0.0, 1.0).toFloat()
        val label = when {
            rounded > 0 -> "+${formatKcalInt(rounded)} KCAL SURPLUS"
            rounded < 0 -> "-${formatKcalInt(abs(rounded))} KCAL DEFICIT"
            else -> "0 KCAL BALANCED"
        }
        return EnergyBalanceReadout(
            balanceKcal = balance,
            isSurplus = rounded > 0,
            fraction = frac,
            label = label,
        )
    }

    fun buildEnergySplitCells(
        total: Double?,
        basal: Double?,
        movement: Double?,
        training: Double?,
        basalFallback: Double? = null,
    ): List<EnergySplitCell> {
        val denom = total?.takeIf { it.isFinite() && it > 0.0 }
        fun cell(label: String, value: Double?, allowShare: Boolean = true): EnergySplitCell {
            val v = value?.takeIf { it.isFinite() && it >= 0.0 }
            val kcal = v?.let { formatKcalInt(it.roundToInt()) } ?: "—"
            val share = if (allowShare && v != null && denom != null) {
                "${((v / denom) * 100.0).coerceIn(0.0, 100.0).roundToInt()}%"
            } else {
                "—"
            }
            return EnergySplitCell(label = label, kcalText = kcal, shareText = share)
        }
        val measuredBasal = basal?.takeIf { it.isFinite() && it >= 0.0 }
        val basalCell = if (measuredBasal != null) {
            cell("BASAL", measuredBasal, allowShare = true)
        } else {
            cell("BASAL", basalFallback, allowShare = false)
        }
        return listOf(
            basalCell,
            cell("MOVEMENT", movement),
            cell("TRAINING", training),
        )
    }

    fun formatOtherIntakeSource(source: String?): String = when (source?.trim()) {
        "healthConnect" -> "Health Connect"
        "appleHealth" -> "Apple Health"
        "csv" -> "Nutrition CSV"
        "manual" -> "Manual Entry"
        else -> source?.trim()?.takeIf { it.isNotEmpty() } ?: "Imported Nutrition"
    }

    fun formatOtherIntakeNote(kcal: Double?, source: String?): String? {
        val v = kcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return "${formatKcalInt(v.roundToInt())} kcal via ${formatOtherIntakeSource(source)}"
    }

    fun formatPlanDayContextLine(planDay: CoreDietPlan.PlanDay?): String? {
        if (planDay == null) return null
        val parts = mutableListOf<String>()
        when (planDay.phase) {
            "dietBreak" -> parts += "DIET BREAK"
            "transition" -> parts += "TRANSITION"
            "holding" -> parts += "HOLDING"
        }
        if (planDay.showsTrainingLabel) {
            parts += if (planDay.isTrainingDay) "TRAINING DAY" else "REST DAY"
        }
        if (planDay.showsActiveBonus && planDay.activeBonusKcal.isFinite() && planDay.activeBonusKcal >= 1.0) {
            parts += "+${formatKcalInt(planDay.activeBonusKcal.roundToInt())} KCAL ACTIVE BONUS"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun formatEveningSentenceTags(points: List<CoreFood.SentencePoint>): List<EveningSentenceTag> =
        points.mapNotNull { p ->
            when (p.nutrient) {
                "protein_g" -> if (p.plenty) EveningSentenceTag("Protein on target", false) else EveningSentenceTag("Protein low", true)
                "fiber_g" -> if (p.plenty) EveningSentenceTag("Fiber on target", false) else EveningSentenceTag("Fiber low", true)
                "sat_fat_g" -> EveningSentenceTag("Sat fat high", true)
                "sugar_g" -> EveningSentenceTag("Sugar high", true)
                "salt_g" -> EveningSentenceTag("Sodium high", true)
                else -> null
            }
        }

    fun buildWeightTrendReadout(
        snapshot: CoreBody.Snapshot?,
        dietPlanDay: CoreDietPlan.PlanDay?,
    ): WeightTrendReadout? {
        val latest = snapshot?.weighIns?.maxByOrNull { it.takenAt ?: DayKey.parseEpochMsOrNull(it.day) ?: 0L }
            ?: snapshot?.weight?.lastOrNull()
            ?: return null
        if (!latest.value.isFinite() || latest.value <= 0.0) return null
        val trend = dietPlanDay?.trendKgPerWeek?.takeIf { it.isFinite() }
        val latestStr = String.format(Locale.US, "%.1f kg", latest.value)
        val summary = if (trend != null) {
            val sign = if (trend > 0.005) "+" else ""
            "$latestStr · $sign${String.format(Locale.US, "%.2f", trend)} kg/wk"
        } else {
            val change = snapshot?.weightChangeKg?.takeIf { it.isFinite() }
            if (change != null) {
                val sign = if (change > 0.05) "+" else ""
                "$latestStr · $sign${String.format(Locale.US, "%.1f", change)} kg"
            } else {
                latestStr
            }
        }
        return WeightTrendReadout(
            latestKg = latest.value,
            trendKgPerWeek = trend,
            summaryLine = summary,
        )
    }

    /**
     * Pure formatter for the calm Today / More hairline row (`GooseHairlineRow("Food & Energy")`).
     * Tested now so Wave 3 shell wiring is a single one-line hookup.
     */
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
            logged && isEvening && !latestMealTimeLabel.isNullOrBlank() &&
                hoursPreBed != null && hoursPreBed.isFinite() && hoursPreBed >= 0.0 -> {
                "Last meal $latestMealTimeLabel · ${String.format(Locale.US, "%.1fh", hoursPreBed)} pre-bed"
            }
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
            effectiveKcal != null && target != null ->
                "${formatKcalInt(effectiveKcal.roundToInt())} / ${formatKcalInt(target.roundToInt())}" to false
            effectiveKcal != null ->
                "${formatKcalInt(effectiveKcal.roundToInt())} kcal" to false
            else ->
                "Log" to true
        }

        return FoodEnergySummaryLine(
            subtitle = subtitle,
            trailing = trailing,
            emphasizeTrailing = emphasize,
        )
    }

    /** Formats a 30-day chart summary date key (`yyyy-MM-dd`) as compact `d MMM` (e.g. `20 Nov`). */
    fun formatShortDayLabel(dayKey: String): String {
        val date = DayKey.parseOrNull(dayKey) ?: return dayKey
        return date.format(DateTimeFormatter.ofPattern("d MMM", Locale.US))
    }

    /** Computes the next day key (`yyyy-MM-dd`) for `Copy to Tomorrow`. */
    fun nextDayKey(dayKey: String): String {
        val date = DayKey.parseOrNull(dayKey) ?: LocalDate.now()
        return DayKey.format(date.plusDays(1))
    }

    /** Computes a live scaled nutrient preview map when editing an entry's grams. */
    fun previewEditedEntryTotals(entry: CoreFood.Entry, newGrams: Double): Map<String, Double> {
        val safeGrams = newGrams.takeIf { it.isFinite() && it > 0.0 } ?: return emptyMap()
        val per100 = entry.per100g
        if (!per100.isNullOrEmpty()) {
            return per100.mapValues { it.value * safeGrams / 100.0 }
        }
        val oldGrams = entry.grams?.takeIf { it.isFinite() && it > 0.0 } ?: return entry.totals
        val factor = safeGrams / oldGrams
        return entry.totals.mapValues { it.value * factor }
    }
}

/** Top-level alias matching the Wave 3 shell wiring specification. */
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
