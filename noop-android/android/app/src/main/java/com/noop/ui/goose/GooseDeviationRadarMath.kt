package com.noop.ui.goose

import androidx.compose.runtime.Immutable
import com.noop.analytics.BaselineState
import com.noop.analytics.Baselines
import com.noop.analytics.IllnessDistance
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.data.DailyMetric
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-JVM reducer for the Integrated Physiological Deviation Radar (`Workstream C1`).
 *
 * Unifies `IllnessSignalEngine` (corroboration + confounder dampening), `IllnessDistance`
 * (7-day Mahalanobis multivariate trajectory), 28-day personal baselines, same-day
 * Health Connect / Calibrated `SpO2`, `GooseRestMode`, and journal confounders into a single
 * `@Immutable` model shared across Recovery Detail, Health Monitor, and Today.
 */
object GooseDeviationRadarMath {

    private val shortDowFormatter = DateTimeFormatter.ofPattern("EEE", Locale.US)

    /** Prior-day WHOOP-scale strain at or above this threshold counts as a heavy-load confounder. */
    const val HIGH_STRAIN_CONFOUNDER_THRESHOLD: Double = 14.0

    enum class StatusTier {
        ALL_IN_RANGE,
        CONFOUNDER_EXPLAINED,
        MULTI_SIGNAL_WATCH,
        PROTECTIVE_REST_ACTIVE,
    }

    @Immutable
    data class SignalDeviationLane(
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
        val lanes: List<SignalDeviationLane>,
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
    ): DeviationRadarUiModel {
        val dayKey = selectedDate.toString()
        val eligible = days.filter { it.day <= dayKey }.sortedBy { it.day }
        val byDay = eligible.associateBy { it.day }
        val todayRow = byDay[dayKey]
        val historyBefore = eligible.filter { it.day < dayKey }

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

        // Fold calendar-padded trailing personal baselines prior to selectedDate so wear gaps age out honestly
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

        val effectiveSkinVal = skinTempDevOverride ?: todayRow?.skinTempDevC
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

        // 1. Skin Temp lane (illness-ward: UP)
        val skinLane = buildSkinTempLane(effectiveSkinVal, isAbsSkin, skinState, feverFlagged)

        // 2. Resting HR lane (illness-ward: UP)
        val rhrLane = buildRhrLane(todayRow?.restingHr, rhrState)

        // 3. Respiratory Rate lane (illness-ward: UP)
        val respLane = buildRespLane(todayRow?.respRateBpm, respState)

        // 4. Overnight HRV lane (illness-ward: DOWN -> negated z)
        val hrvLane = buildHrvLane(todayRow?.avgHrv, hrvState)

        // 5. Optional SpO2 lane (ONLY when VALID_CALIBRATED or same-day IMPORTED_HEALTH_CONNECT)
        val spo2Lane = buildOptionalSpo2Lane(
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

        val measuredCount = lanes.count { it.hasData }
        val shiftedCount = lanes.count { it.isOutsideBand }

        // Prior workout load alone must never silence a fever or >= 3 corroborated vital shifts
        val allowWorkoutSuppression = hardPriorStrain && !feverFlagged && shiftedCount < 3

        // IllnessSignalEngine evaluation
        val baselineTrusted = rhrState.trusted || hrvState.trusted || respState.trusted || skinState.trusted
        val firedLabels = buildMap {
            todayRow?.restingHr?.let { put("restingHR", "RHR $it bpm") }
            todayRow?.avgHrv?.let { put("hrv", "HRV ${it.roundToInt()} ms") }
            todayRow?.respRateBpm?.let { put("respiration", String.format(Locale.US, "Resp %.1f rpm", it)) }
            effectiveSkinVal?.let { v ->
                val txt = if (isAbsSkin) String.format(Locale.US, "Temp %.1f °C", v)
                else String.format(Locale.US, "Temp %+.1f °C", v)
                put("skinTemp", txt)
            }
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
        val trajectory7d = computeTrajectory7d(
            selectedDate = selectedDate,
            eligible = eligible,
            skinTempTodayOverride = skinTempDevOverride,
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

        val statusHeadline = when (statusTier) {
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
                    "Elevated skin temp · $shiftedCount of ${measuredCount.coerceAtLeast(1)} vitals outside band"
                feverFlagged -> "Elevated skin temp · isolated thermal deviation"
                shiftedCount >= 2 ->
                    "Early baseline shift · $shiftedCount of ${measuredCount.coerceAtLeast(1)} vitals outside band"
                else -> "Mild overnight vital shift · monitor recovery load"
            }
            StatusTier.ALL_IN_RANGE -> {
                if (measuredCount == 0) "Awaiting overnight vitals for baseline radar"
                else "$measuredCount/$measuredCount vitals within personal baseline"
            }
        }

        val statusBadge = when (statusTier) {
            StatusTier.PROTECTIVE_REST_ACTIVE -> if (restModeActive) "REST MODE" else "UNWELL"
            StatusTier.CONFOUNDER_EXPLAINED -> "CONTEXT"
            StatusTier.MULTI_SIGNAL_WATCH -> if (shiftedCount >= 2 || feverFlagged) "SHIFTED" else "WATCH"
            StatusTier.ALL_IN_RANGE -> if (measuredCount > 0) "$measuredCount/$measuredCount IN BAND" else "WARMUP"
        }

        val compactSummary = if (measuredCount > 0 && shiftedCount == 0 && statusTier == StatusTier.ALL_IN_RANGE) {
            "Vitals Radar · $measuredCount/$measuredCount in personal band"
        } else {
            statusHeadline
        }

        val trajectoryHeadline = summarizeTrajectory(trajectory7d, shiftedCount)
        val trainingPrescription = buildTrainingPrescription(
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

    private fun normalizeZ(zIllnessward: Double?): Float {
        if (zIllnessward == null || !zIllnessward.isFinite()) return 0.5f
        return (((zIllnessward.coerceIn(-3.0, 3.0)) + 3.0) / 6.0).toFloat()
    }

    private fun buildSkinTempLane(
        value: Double?,
        isAbsolute: Boolean,
        state: BaselineState,
        feverFlagged: Boolean,
    ): SignalDeviationLane {
        if (value == null || !value.isFinite()) {
            return SignalDeviationLane(
                key = "skin",
                label = "Skin Temp",
                metricKey = GooseMetricKey.SkinTemp,
                currentText = "—",
                deltaText = "No overnight sample",
                zIllnessward = null,
                normalizedPosition = 0.5f,
                isOutsideBand = feverFlagged,
                hasData = false,
            )
        }
        val z = if (state.trusted) {
            Baselines.deviation(value, state).z
        } else if (!isAbsolute) {
            value / 0.30
        } else {
            0.0
        }
        val delta = if (state.nValid > 0) value - state.baseline else if (!isAbsolute) value else 0.0
        val currentText = if (isAbsolute) {
            String.format(Locale.US, "%.1f °C", value)
        } else {
            String.format(Locale.US, "%+.1f °C", value)
        }
        val deltaText = if (state.nValid > 0 || !isAbsolute) {
            String.format(Locale.US, "%+.1f °C vs base", delta)
        } else {
            "Building baseline"
        }
        val outside = feverFlagged || z >= IllnessSignalEngine.signalZThreshold
        return SignalDeviationLane(
            key = "skin",
            label = "Skin Temp",
            metricKey = GooseMetricKey.SkinTemp,
            currentText = currentText,
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = outside,
        )
    }

    private fun buildRhrLane(
        rhr: Int?,
        state: BaselineState,
    ): SignalDeviationLane {
        if (rhr == null || rhr <= 0) {
            return SignalDeviationLane(
                key = "rhr",
                label = "Resting HR",
                metricKey = GooseMetricKey.RestingHr,
                currentText = "—",
                deltaText = "No overnight sample",
                zIllnessward = null,
                normalizedPosition = 0.5f,
                isOutsideBand = false,
                hasData = false,
            )
        }
        val v = rhr.toDouble()
        val z = if (state.nValid >= 3) Baselines.deviation(v, state).z else 0.0
        val delta = if (state.nValid > 0) v - state.baseline else null
        val deltaText = if (delta != null) {
            String.format(Locale.US, "%+.0f bpm vs base", delta)
        } else {
            "Building baseline"
        }
        return SignalDeviationLane(
            key = "rhr",
            label = "Resting HR",
            metricKey = GooseMetricKey.RestingHr,
            currentText = "$rhr bpm",
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z >= IllnessSignalEngine.signalZThreshold,
        )
    }

    private fun buildRespLane(
        resp: Double?,
        state: BaselineState,
    ): SignalDeviationLane {
        if (resp == null || !resp.isFinite() || resp <= 0.0) {
            return SignalDeviationLane(
                key = "resp",
                label = "Resp Rate",
                metricKey = GooseMetricKey.RespRate,
                currentText = "—",
                deltaText = "No overnight sample",
                zIllnessward = null,
                normalizedPosition = 0.5f,
                isOutsideBand = false,
                hasData = false,
            )
        }
        val z = if (state.nValid >= 3) Baselines.deviation(resp, state).z else 0.0
        val delta = if (state.nValid > 0) resp - state.baseline else null
        val deltaText = if (delta != null) {
            String.format(Locale.US, "%+.1f rpm vs base", delta)
        } else {
            "Building baseline"
        }
        return SignalDeviationLane(
            key = "resp",
            label = "Resp Rate",
            metricKey = GooseMetricKey.RespRate,
            currentText = String.format(Locale.US, "%.1f rpm", resp),
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z >= IllnessSignalEngine.signalZThreshold,
        )
    }

    private fun buildHrvLane(
        hrvMs: Double?,
        state: BaselineState,
    ): SignalDeviationLane {
        val lnVal = hrvMs?.let(Baselines::hrvLn)
        if (hrvMs == null || lnVal == null) {
            return SignalDeviationLane(
                key = "hrv",
                label = "HRV",
                metricKey = GooseMetricKey.Hrv,
                currentText = "—",
                deltaText = "No overnight sample",
                zIllnessward = null,
                normalizedPosition = 0.5f,
                isOutsideBand = false,
                hasData = false,
            )
        }
        val zIllnessward = if (state.nValid >= 3) -Baselines.deviation(lnVal, state).z else 0.0
        val baseMs = if (state.nValid > 0) Baselines.hrvMsFromLn(state.baseline) else null
        val deltaText = if (baseMs != null) {
            String.format(Locale.US, "%+.0f ms vs base", hrvMs - baseMs)
        } else {
            "Building baseline"
        }
        return SignalDeviationLane(
            key = "hrv",
            label = "HRV",
            metricKey = GooseMetricKey.Hrv,
            currentText = "${hrvMs.roundToInt()} ms",
            deltaText = deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = state.trusted && zIllnessward >= IllnessSignalEngine.signalZThreshold,
        )
    }

    private fun buildOptionalSpo2Lane(
        selectedDate: LocalDate,
        dayKey: String,
        todayRow: DailyMetric?,
        historyBefore: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double>,
    ): SignalDeviationLane? {
        val resolved = GooseSpo2Data.resolveDaySpo2(dayKey, todayRow, hcSpo2ByDay)
        val pct: Double
        val badge: String
        when (resolved) {
            is GooseSpo2Data.ResolvedDaySpo2.CalibratedStrap -> {
                pct = resolved.spo2Pct
                badge = resolved.badge
            }
            is GooseSpo2Data.ResolvedDaySpo2.HealthConnect -> {
                if (resolved.ageDays != 0) return null
                pct = resolved.spo2Pct
                badge = resolved.badge
            }
            is GooseSpo2Data.ResolvedDaySpo2.WhoopCsv,
            GooseSpo2Data.ResolvedDaySpo2.Absent -> return null
        }

        // Trailing 28-calendar-day personal median over calibrated or Health Connect nights
        val cutoff28Key = selectedDate.minusDays(28).toString()
        val byDayBefore = historyBefore.associateBy { it.day }
        val candidateSpo2Days = LinkedHashSet<String>().apply {
            for (row in historyBefore) if (row.day >= cutoff28Key) add(row.day)
            for (dIso in hcSpo2ByDay.keys) if (dIso >= cutoff28Key && dIso < dayKey) add(dIso)
        }
        val recent28 = candidateSpo2Days.mapNotNull { dIso ->
            when (val prior = GooseSpo2Data.resolveDaySpo2(dIso, byDayBefore[dIso], hcSpo2ByDay)) {
                is GooseSpo2Data.ResolvedDaySpo2.CalibratedStrap -> prior.spo2Pct
                is GooseSpo2Data.ResolvedDaySpo2.HealthConnect -> prior.spo2Pct
                else -> null
            }
        }.sorted()

        val median = if (recent28.size >= 5) {
            val mid = recent28.size / 2
            if (recent28.size % 2 == 1) recent28[mid] else (recent28[mid - 1] + recent28[mid]) / 2.0
        } else {
            null
        }
        val delta = median?.let { pct - it }
        val zFromMedian = delta?.let { (-it) / 0.75 } ?: ((96.5 - pct) / 1.25)
        val zIllnessward = if (pct < 94.0) maxOf(zFromMedian, 2.3) else zFromMedian
        val isOutside = pct < 94.0 || (delta != null && delta <= -1.5)
        val deltaText = when {
            delta != null -> String.format(Locale.US, "%+.1f%% vs 28d", delta)
            pct < 94.0 -> "Below 94% floor"
            else -> "95-100% ref band"
        }

        return SignalDeviationLane(
            key = "spo2",
            label = "SpO2",
            metricKey = GooseMetricKey.SpO2,
            currentText = String.format(Locale.US, "%.1f%%", pct),
            deltaText = deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = isOutside,
            provenanceBadge = badge,
        )
    }

    private fun computeTrajectory7d(
        selectedDate: LocalDate,
        eligible: List<DailyMetric>,
        skinTempTodayOverride: Double?,
    ): List<DailyDeviationPoint> {
        val byDay = eligible.associateBy { it.day }
        return (6 downTo 0).map { daysAgo ->
            val d = selectedDate.minusDays(daysAgo.toLong())
            val dKey = d.toString()
            val row = byDay[dKey]
            val before = eligible.filter { it.day < dKey }

            val rhrCal = VitalBands.calendarSeries(
                before.map { it.day to it.restingHr?.toDouble() },
                endDayExclusive = dKey,
            )
            val hrvCal = VitalBands.calendarSeries(
                before.map { it.day to it.avgHrv?.let(Baselines::hrvLn) },
                endDayExclusive = dKey,
            )
            val respCal = VitalBands.calendarSeries(
                before.map { it.day to it.respRateBpm },
                endDayExclusive = dKey,
            )
            val rhrS = Baselines.foldHistory(rhrCal, Baselines.restingHRCfg)
            val hrvS = Baselines.foldHistory(hrvCal, Baselines.hrvLnCfg, rejectHardOutliers = false)
            val respS = Baselines.foldHistory(respCal, Baselines.respCfg)
            val skinVal = if (daysAgo == 0 && skinTempTodayOverride != null) {
                skinTempTodayOverride
            } else {
                row?.skinTempDevC
            }
            val skinCalRaw = VitalBands.calendarSeries(
                before.map { it.day to it.skinTempDevC },
                endDayExclusive = dKey,
            )
            val isAbs = skinVal != null && VitalBands.isAbsoluteSkinTemp(skinVal)
            val skinHist = if (skinVal != null) {
                VitalBands.skinTempHistory(skinVal, skinCalRaw)
            } else {
                skinCalRaw.map { v -> v?.takeIf { !VitalBands.isAbsoluteSkinTemp(it) } }
            }
            val skinS = Baselines.foldHistory(
                skinHist,
                if (isAbs) Baselines.metricCfg.getValue("skin_temp") else VitalBands.skinTempDeviationCfg,
            )

            val zRhr = row?.restingHr?.toDouble()?.takeIf { rhrS.nValid >= 5 }
                ?.let { Baselines.deviation(it, rhrS).z }
            val zHrv = row?.avgHrv?.let(Baselines::hrvLn)?.takeIf { hrvS.nValid >= 5 }
                ?.let { -Baselines.deviation(it, hrvS).z }
            val zResp = row?.respRateBpm?.takeIf { respS.nValid >= 5 }
                ?.let { Baselines.deviation(it, respS).z }
            val zSkin = skinVal?.let { v ->
                when {
                    skinS.nValid >= 5 -> Baselines.deviation(v, skinS).z
                    !isAbs -> v / 0.30
                    else -> null
                }
            }

            val distResult = IllnessDistance.evaluate(
                IllnessDistance.FeatureVector(
                    restingHR = zRhr,
                    rmssd = zHrv,
                    skinTemp = zSkin,
                    respiration = zResp,
                ),
            )
            DailyDeviationPoint(
                date = d,
                dayLabel = d.format(shortDowFormatter),
                distance = distResult.distance,
                deviatingFeatures = distResult.deviatingFeatures,
                fires = distResult.fires,
                skinTempDevC = skinVal?.takeIf { !VitalBands.isAbsoluteSkinTemp(it) },
            )
        }
    }

    private fun summarizeTrajectory(
        points: List<DailyDeviationPoint>,
        shiftedCountToday: Int,
    ): String {
        if (points.isEmpty()) return "7-day multivariate trajectory steady"
        val today = points.last()
        val elevatedIndices = points.indices.filter { idx ->
            points[idx].distance >= 2.0 || points[idx].fires
        }
        if (elevatedIndices.isEmpty() && shiftedCountToday == 0) {
            return "7-day multivariate trajectory steady inside personal band"
        }

        val peakIdx = points.indices.maxByOrNull { points[it].distance } ?: points.lastIndex
        val peak = points[peakIdx]
        val activeRunDays = points.takeLastWhile { it.distance >= 1.8 || it.fires }.size
            .coerceAtLeast(if (shiftedCountToday > 0) 1 else 0)

        if (peakIdx < points.lastIndex && peak.distance >= 2.2 && today.distance <= peak.distance - 0.35) {
            val daySpan = (points.lastIndex - elevatedIndices.first() + 1).coerceAtLeast(2)
            val tempDelta = if (today.skinTempDevC != null && peak.skinTempDevC != null) {
                today.skinTempDevC - peak.skinTempDevC
            } else {
                null
            }
            return if (tempDelta != null && tempDelta <= -0.2) {
                String.format(
                    Locale.US,
                    "Day %d · Trajectory improving: Skin temp %+.1f °C from peak",
                    daySpan,
                    tempDelta,
                )
            } else {
                String.format(
                    Locale.US,
                    "Day %d · Trajectory rebounding (%.1fσ vs %.1fσ peak)",
                    daySpan,
                    today.distance,
                    peak.distance,
                )
            }
        }

        val prevDist = points.getOrNull(points.lastIndex - 1)?.distance ?: 0.0
        return when {
            (today.fires || shiftedCountToday >= 2) && prevDist < 1.8 ->
                String.format(Locale.US, "Stepped above personal band overnight (%.1fσ)", today.distance)
            activeRunDays >= 2 ->
                String.format(Locale.US, "Day %d outside baseline · %.1fσ multivariate shift", activeRunDays, today.distance)
            else ->
                String.format(Locale.US, "Single-night baseline excursion · %.1fσ distance", today.distance)
        }
    }

    private fun buildTrainingPrescription(
        statusTier: StatusTier,
        feverFlagged: Boolean,
        shiftedCount: Int,
        confounders: List<String>,
        recoveryTier: RecoveryTier?,
    ): String = when {
        statusTier == StatusTier.PROTECTIVE_REST_ACTIVE || feverFlagged || shiftedCount >= 2 ->
            "Hold strain to 0.0-6.0 (walking / mobility / naps) · Skip Zone 4-5 & heavy axial loading until Skin Temp & RHR return inside band"
        statusTier == StatusTier.CONFOUNDER_EXPLAINED -> {
            val cause = confounders.firstOrNull() ?: "logged context"
            "Cap strain at 8.0-10.0 aerobic Zone 1-2 · Hydrate and clear $cause load before high-intensity intervals"
        }
        shiftedCount == 1 ->
            "Keep intensity aerobic (Zone 2, strain <= 10.0) · Re-check overnight RHR and HRV tomorrow morning"
        recoveryTier == RecoveryTier.High ->
            "All vitals centered · Cleared for progressive overload or Zone 4-5 intervals"
        recoveryTier == RecoveryTier.Low ->
            "Vitals inside band, Charge low · Favor restorative aerobic work and early lights-out"
        else ->
            "All vitals inside personal band · Train to today's normal Strain target"
    }
}
