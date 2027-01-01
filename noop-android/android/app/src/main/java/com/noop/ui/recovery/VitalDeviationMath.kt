package com.noop.ui.recovery

import com.noop.biohack.format.GooseFormatter
import com.noop.domain.GooseLogic
import com.noop.domain.RecoveryTier

import com.noop.ui.trends.GooseMetricKey

import androidx.compose.runtime.Immutable
import com.noop.analytics.BaselineState
import com.noop.analytics.Baselines
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import java.time.LocalDate
import java.util.Locale

/**
 * Pure-JVM reducer for the Integrated Physiological Deviation Radar (`Workstream C1`).
 *
 * Unifies `IllnessSignalEngine` (corroboration + confounder dampening), `IllnessDistance`
 * (7-day Mahalanobis multivariate trajectory), 28-day personal baselines, same-day
 * Health Connect / Calibrated `SpO2`, `GooseRestMode`, and journal confounders into a single
 * `@Immutable` model shared across Recovery Detail, Health Monitor, and Today.
 */
object GooseDeviationRadarMath {

    /** Prior-day WHOOP-scale strain at or above this threshold counts as a heavy-load confounder. */
    const val HIGH_STRAIN_CONFOUNDER_THRESHOLD: Double = 14.0

    enum class StatusTier {
        ALL_IN_RANGE,
        CONFOUNDER_EXPLAINED,
        MULTI_SIGNAL_WATCH,
        PROTECTIVE_REST_ACTIVE,
    }

    @Immutable
    data class VitalDeviation(
        val key: String,
        val label: String,
        val metricKey: GooseMetricKey,
        val currentText: String,
        val deltaText: String,
        val zIllnessward: Double?,
        val normalizedPosition: Float,
        val isOutsideBand: Boolean,
        val provenanceBadge: String? = null,
        val hasData: Boolean = zIllnessward != null,
    )

    @Immutable
    data class DailyDeviationPoint(
        val date: LocalDate,
        val dayLabel: String,
        val distance: Double,
        val deviatingFeatures: Int,
        val fires: Boolean,
        val skinTempDevC: Double?,
    )

    @Immutable
    data class DeviationRadarUiModel(
        val selectedDate: LocalDate,
        val statusTier: StatusTier,
        val statusHeadline: String,
        val statusBadge: String,
        val compactSummary: String,
        val trajectoryHeadline: String,
        val trainingPrescription: String,
        val lanes: List<VitalDeviation>,
        val trajectory7d: List<DailyDeviationPoint>,
        val illnessResult: IllnessSignalEngine.Result?,
        val confoundersActive: List<String>,
        val restModeActive: Boolean,
        val taggedSickToday: Boolean,
        val feverFlagged: Boolean,
        val shiftedCount: Int,
        val measuredCount: Int,
        val autoExpanded: Boolean,
    )

    fun evaluate(
        selectedDate: LocalDate,
        days: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double> = emptyMap(),
        restModeActive: Boolean = false,
        taggedSickToday: Boolean = false,
        confounderAlcohol: Boolean = false,
        confounderStress: Boolean = false,
        confounderSauna: Boolean = false,
        priorDayStrain: Double? = null,
        feverFlagged: Boolean = false,
        skinTempDevOverride: Double? = null,
        recoveryTier: RecoveryTier? = null,
        temp: TemperatureUnit,
        /**
         * Days the usual ranges must not learn from: Rest mode and sick days. They still show their own values. Null
         * when they could not be read: there is then no range, and the headline says so.
         */
        excludedDays: Set<String>? = emptySet(),
    ): DeviationRadarUiModel {
        val dayKey = selectedDate.toString()
        val eligible = days.filter { it.day <= dayKey }.sortedBy { it.day }
        val byDay = eligible.associateBy { it.day }
        val todayRow = byDay[dayKey]
        val leftOut = excludedDays ?: eligible.mapTo(HashSet()) { it.day }
        val historyBefore = eligible.filter { it.day < dayKey && it.day !in leftOut }

        val effectivePriorStrain = priorDayStrain
            ?: byDay[selectedDate.minusDays(1).toString()]?.strain?.let(GooseLogic::effortToWhoopStrain)
        val hardPriorStrain = effectivePriorStrain != null &&
            effectivePriorStrain.isFinite() &&
            effectivePriorStrain >= HIGH_STRAIN_CONFOUNDER_THRESHOLD

        val confounders = buildList {
            if (confounderAlcohol) add("alcohol")
            if (hardPriorStrain) add(String.format(Locale.US, "prior strain %.1f", effectivePriorStrain!!))
            if (confounderStress) add("high stress")
            if (confounderSauna) add("sauna")
        }

        val effectiveSkinVal = skinTempDevOverride ?: todayRow?.skinTempDevC
        val (rhrState, hrvState, respState, skinState, isAbsSkin) = vitalBaselines(historyBefore, dayKey, effectiveSkinVal)

        // 1. Skin Temp lane (illness-ward: UP)
        val skinLane = VitalDeviationSignals.buildSkinTempLane(effectiveSkinVal, isAbsSkin, skinState, feverFlagged, temp)

        // 2. Resting HR lane (illness-ward: UP)
        val rhrLane = VitalDeviationSignals.buildRhrLane(todayRow?.restingHr, rhrState)

        // 3. Respiratory Rate lane (illness-ward: UP)
        val respLane = VitalDeviationSignals.buildRespLane(todayRow?.respRateBpm, respState)

        // 4. Overnight HRV lane (illness-ward: DOWN -> negated z)
        val hrvLane = VitalDeviationSignals.buildHrvLane(todayRow?.avgHrv, hrvState)

        // 5. Optional SpO2 lane (ONLY when VALID_CALIBRATED or same-day IMPORTED_HEALTH_CONNECT)
        val spo2Lane = VitalDeviationSignals.buildOptionalSpo2Lane(
            selectedDate = selectedDate,
            dayKey = dayKey,
            todayRow = todayRow,
            historyBefore = historyBefore,
            hcSpo2ByDay = hcSpo2ByDay,
        )

        val lanes = buildList {
            add(skinLane)
            add(rhrLane)
            add(respLane)
            add(hrvLane)
            if (spo2Lane != null) add(spo2Lane)
        }

        val measuredCount = lanes.count { it.hasData && it.zIllnessward?.isFinite() == true }
        val shiftedCount = lanes.count { it.isOutsideBand }

        // Prior workout load alone must never silence a fever or >= 3 corroborated vital shifts
        val allowWorkoutSuppression = hardPriorStrain && !feverFlagged && shiftedCount < 3

        // IllnessSignalEngine evaluation
        val baselineTrusted = rhrState.trusted || hrvState.trusted || respState.trusted || skinState.trusted
        val firedLabels = buildMap {
            if (rhrLane.hasData) put("restingHR", "RHR ${rhrLane.currentText}")
            if (hrvLane.hasData) put("hrv", "HRV ${hrvLane.currentText}")
            if (respLane.hasData) put("respiration", "Resp ${respLane.currentText}")
            if (skinLane.hasData) put("skinTemp", "Temp ${skinLane.currentText}")
        }
        val illnessResult = if (todayRow != null || effectiveSkinVal != null) {
            IllnessSignalEngine.evaluate(
                inputs = IllnessSignalEngine.Inputs(
                    restingHR = rhrLane.zIllnessward?.takeIf { rhrState.trusted }
                        ?.let { IllnessSignalEngine.SignalReading(it) },
                    skinTemp = skinLane.zIllnessward
                        ?.let { IllnessSignalEngine.SignalReading(it) },
                    hrv = hrvLane.zIllnessward?.takeIf { hrvState.trusted }
                        ?.let { IllnessSignalEngine.SignalReading(it) },
                    respiration = respLane.zIllnessward?.takeIf { respState.trusted }
                        ?.let { IllnessSignalEngine.SignalReading(it) },
                ),
                context = IllnessSignalEngine.Context(
                    alcohol = confounderAlcohol,
                    stress = confounderStress,
                    sauna = confounderSauna,
                    hardOrLateWorkout = allowWorkoutSuppression,
                    alreadyUnwell = taggedSickToday,
                    baselineTrusted = baselineTrusted,
                ),
                firedLabels = firedLabels,
            )
        } else {
            null
        }

        // 7-day multivariate Mahalanobis distance trajectory
        val trajectory7d = VitalDeviationTrajectory.computeTrajectory7d(
            selectedDate = selectedDate,
            eligible = eligible,
            skinTempTodayOverride = skinTempDevOverride,
            excludedDays = leftOut,
        )

        val nonWorkoutConfounder = confounderAlcohol || confounderSauna || confounderStress
        val statusTier = when {
            restModeActive || taggedSickToday -> StatusTier.PROTECTIVE_REST_ACTIVE
            !feverFlagged && (
                (illnessResult?.level == IllnessSignalEngine.Level.SUPPRESSED &&
                    (nonWorkoutConfounder || shiftedCount < 3)) ||
                    (shiftedCount in 1..2 && confounders.isNotEmpty())
                ) ->
                StatusTier.CONFOUNDER_EXPLAINED
            feverFlagged ||
                shiftedCount >= 2 ||
                illnessResult?.level == IllnessSignalEngine.Level.RAISED ||
                illnessResult?.level == IllnessSignalEngine.Level.MILD ->
                StatusTier.MULTI_SIGNAL_WATCH
            else -> StatusTier.ALL_IN_RANGE
        }

        val statusHeadline = if (excludedDays == null) {
            GooseFormatter.comparisonNotLoaded("Usual ranges")
        } else when (statusTier) {
            StatusTier.PROTECTIVE_REST_ACTIVE -> when {
                restModeActive && taggedSickToday -> "Rest Mode active · Unwell logged · baselines quarantined"
                restModeActive -> "Rest Mode active · 28-day baselines quarantined"
                else -> "Unwell logged · recovery guidance shifted to restorative"
            }
            StatusTier.CONFOUNDER_EXPLAINED -> {
                val reason = confounders.joinToString(" / ").ifBlank { "logged context" }
                "Vitals shifted · matches $reason"
            }
            StatusTier.MULTI_SIGNAL_WATCH -> when {
                feverFlagged && shiftedCount >= 2 ->
                    "Elevated skin temp · $shiftedCount of ${measuredCount.coerceAtLeast(1)} vitals outside usual range"
                feverFlagged -> "Elevated skin temp · isolated thermal deviation"
                shiftedCount >= 2 ->
                    "Early baseline shift · $shiftedCount of ${measuredCount.coerceAtLeast(1)} vitals outside usual range"
                else -> "Mild overnight vital shift · monitor recovery load"
            }
            StatusTier.ALL_IN_RANGE -> {
                if (measuredCount == 0) "Awaiting overnight vitals for baseline radar"
                else formatUsualRangeCountSummary(measuredCount, shiftedCount = 0)
            }
        }

        val statusBadge = when (statusTier) {
            StatusTier.PROTECTIVE_REST_ACTIVE -> if (restModeActive) "Rest mode" else "Unwell"
            StatusTier.CONFOUNDER_EXPLAINED -> "Context"
            StatusTier.MULTI_SIGNAL_WATCH -> if (shiftedCount >= 2 || feverFlagged) "Shifted" else "Watch"
            StatusTier.ALL_IN_RANGE -> if (measuredCount > 0) "In range" else "Warming up"
        }

        val compactSummary = formatRangeSummary(statusTier, statusHeadline, measuredCount, shiftedCount, illnessResult?.level)

        val trajectoryHeadline = VitalDeviationTrajectory.summarizeTrajectory(trajectory7d, shiftedCount, temp)
        val trainingPrescription = VitalDeviationTrajectory.buildTrainingPrescription(
            statusTier = statusTier,
            feverFlagged = feverFlagged,
            shiftedCount = shiftedCount,
            confounders = confounders,
            recoveryTier = recoveryTier,
        )

        val autoExpanded = feverFlagged ||
            restModeActive ||
            taggedSickToday ||
            statusTier != StatusTier.ALL_IN_RANGE ||
            shiftedCount > 0

        return DeviationRadarUiModel(
            selectedDate = selectedDate,
            statusTier = statusTier,
            statusHeadline = statusHeadline,
            statusBadge = statusBadge,
            compactSummary = compactSummary,
            trajectoryHeadline = trajectoryHeadline,
            trainingPrescription = trainingPrescription,
            lanes = lanes,
            trajectory7d = trajectory7d,
            illnessResult = illnessResult,
            confoundersActive = confounders,
            restModeActive = restModeActive,
            taggedSickToday = taggedSickToday,
            feverFlagged = feverFlagged,
            shiftedCount = shiftedCount,
            measuredCount = measuredCount,
            autoExpanded = autoExpanded,
        )
    }

    internal fun formatUsualRangeCountSummary(measuredCount: Int, shiftedCount: Int): String =
        if (shiftedCount <= 0) "All $measuredCount vitals in your usual range"
        else "$shiftedCount of $measuredCount vitals outside usual range"

    internal fun formatRangeSummary(
        statusTier: StatusTier,
        statusHeadline: String,
        measuredCount: Int,
        shiftedCount: Int,
        illness: IllnessSignalEngine.Level? = null,
    ): String = when {
        statusTier == StatusTier.MULTI_SIGNAL_WATCH && illness == IllnessSignalEngine.Level.RAISED && measuredCount > 0 ->
            "Signs of illness · ${formatUsualRangeCountSummary(measuredCount, shiftedCount)}"
        statusTier != StatusTier.ALL_IN_RANGE && statusTier != StatusTier.MULTI_SIGNAL_WATCH -> statusHeadline
        measuredCount == 0 -> statusHeadline
        else -> formatUsualRangeCountSummary(measuredCount, shiftedCount)
    }
}

/** Personal comparisons and each point of their history use the same padded nights, units and exclusions. */
internal data class VitalBaselines(
    val resting: BaselineState,
    val hrv: BaselineState,
    val respiration: BaselineState,
    val skin: BaselineState,
    val absoluteSkin: Boolean,
)

internal fun vitalBaselines(historyBefore: List<DailyMetric>, dayKey: String, effectiveSkinVal: Double?): VitalBaselines {
    val rhrCalendar = VitalBands.calendarSeries(
        historyBefore.map { it.day to it.restingHr?.toDouble() },
        endDayExclusive = dayKey,
    )
    val hrvCalendar = VitalBands.calendarSeries(
        historyBefore.map { it.day to it.avgHrv?.let(Baselines::hrvLn) },
        endDayExclusive = dayKey,
    )
    val respCalendar = VitalBands.calendarSeries(
        historyBefore.map { it.day to it.respRateBpm },
        endDayExclusive = dayKey,
    )
    val rhrState = Baselines.foldHistory(rhrCalendar, Baselines.restingHRCfg)
    val hrvState = Baselines.foldHistory(hrvCalendar, Baselines.hrvLnCfg, rejectHardOutliers = false)
    val respState = Baselines.foldHistory(respCalendar, Baselines.respCfg)
    val skinCalendarRaw = VitalBands.calendarSeries(
        historyBefore.map { it.day to it.skinTempDevC },
        endDayExclusive = dayKey,
    )
    val isAbsSkin = effectiveSkinVal != null && VitalBands.isAbsoluteSkinTemp(effectiveSkinVal)
    val skinCfg = if (isAbsSkin) Baselines.metricCfg.getValue("skin_temp") else VitalBands.skinTempDeviationCfg
    val skinHistory = if (effectiveSkinVal != null) {
        VitalBands.skinTempHistory(effectiveSkinVal, skinCalendarRaw)
    } else {
        skinCalendarRaw.map { v -> if (v != null && !VitalBands.isAbsoluteSkinTemp(v)) v else null }
    }
    val skinState = Baselines.foldHistory(skinHistory, skinCfg)
    return VitalBaselines(rhrState, hrvState, respState, skinState, isAbsSkin)
}
