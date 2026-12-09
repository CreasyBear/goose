package com.noop.ui.recovery

import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.size
import com.noop.ui.RecoveryTier
import com.noop.ui.designsystem.*
import com.noop.analytics.Baselines
import com.noop.analytics.IllnessDistance
import com.noop.analytics.VitalBands
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import java.time.LocalDate
import java.util.Locale
import com.noop.ui.recovery.GooseDeviationRadarMath.StatusTier
import com.noop.ui.recovery.GooseDeviationRadarMath.DailyDeviationPoint

internal object VitalDeviationTrajectory {
    fun computeTrajectory7d(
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
                dayLabel = d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US),
                distance = distResult.distance,
                deviatingFeatures = distResult.deviatingFeatures,
                fires = distResult.fires,
                skinTempDevC = skinVal?.takeIf { !VitalBands.isAbsoluteSkinTemp(it) },
            )
        }
    }

    fun summarizeTrajectory(
        points: List<DailyDeviationPoint>,
        shiftedCountToday: Int,
        temp: TemperatureUnit,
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
                "Day $daySpan · Trajectory improving: Skin temp ${VitalDeviationSignals.tempText(tempDelta, temp)} from peak"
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

    fun buildTrainingPrescription(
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
            "Vitals in range, Recovery low · Favor restorative aerobic work and early lights-out"
        else ->
            "All vitals inside personal band · Train to today's normal Strain target"
    }
}
