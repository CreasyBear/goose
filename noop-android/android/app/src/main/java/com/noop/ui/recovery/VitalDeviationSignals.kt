package com.noop.ui.recovery

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.designsystem.*
import com.noop.ui.glossary.GooseGlossary
import com.noop.analytics.BaselineState
import com.noop.analytics.Baselines
import com.noop.analytics.IllnessSignalEngine
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt
import com.noop.ui.recovery.GooseDeviationRadarMath.VitalDeviation

internal object VitalDeviationSignals {
    fun normalizeZ(zIllnessward: Double?): Float {
        if (zIllnessward == null || !zIllnessward.isFinite()) return 0.5f
        return (((zIllnessward.coerceIn(-3.0, 3.0)) + 3.0) / 6.0).toFloat()
    }

    /** Skin temperature in the person's unit; a deviation (|v| < 20) keeps its sign, an absolute reading does not. */
    fun tempText(value: Double, temp: TemperatureUnit): String =
        GooseMetricKey.SkinTemp.formatValue(value, system = UnitSystem.METRIC, temp = temp)

    fun buildSkinTempLane(
        value: Double?,
        isAbsolute: Boolean,
        state: BaselineState,
        feverFlagged: Boolean,
        temp: TemperatureUnit,
    ): VitalDeviation {
        if (value == null || !value.isFinite()) {
            return VitalDeviation(
                key = "skin",
                label = GooseGlossary.SKIN_TEMP,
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
        val currentText = tempText(value, temp)
        val deltaText = if (state.nValid > 0 || !isAbsolute) {
            "${tempText(delta, temp)} vs base"
        } else {
            "Building baseline"
        }
        val outside = feverFlagged || z >= IllnessSignalEngine.signalZThreshold
        return VitalDeviation(
            key = "skin",
            label = GooseGlossary.SKIN_TEMP,
            metricKey = GooseMetricKey.SkinTemp,
            currentText = currentText,
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = outside,
        )
    }

    fun buildRhrLane(
        rhr: Int?,
        state: BaselineState,
    ): VitalDeviation {
        if (rhr == null || rhr <= 0) {
            return VitalDeviation(
                key = "rhr",
                label = GooseGlossary.RESTING_HR,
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
        return VitalDeviation(
            key = "rhr",
            label = GooseGlossary.RESTING_HR,
            metricKey = GooseMetricKey.RestingHr,
            currentText = "$rhr bpm",
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z >= IllnessSignalEngine.signalZThreshold,
        )
    }

    fun buildRespLane(
        resp: Double?,
        state: BaselineState,
    ): VitalDeviation {
        if (resp == null || !resp.isFinite() || resp <= 0.0) {
            return VitalDeviation(
                key = "resp",
                label = GooseGlossary.RESPIRATORY_RATE_SHORT,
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
        return VitalDeviation(
            key = "resp",
            label = GooseGlossary.RESPIRATORY_RATE_SHORT,
            metricKey = GooseMetricKey.RespRate,
            currentText = String.format(Locale.US, "%.1f rpm", resp),
            deltaText = deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z >= IllnessSignalEngine.signalZThreshold,
        )
    }

    fun buildHrvLane(
        hrvMs: Double?,
        state: BaselineState,
    ): VitalDeviation {
        val lnVal = hrvMs?.let(Baselines::hrvLn)
        if (hrvMs == null || lnVal == null) {
            return VitalDeviation(
                key = "hrv",
                label = GooseGlossary.HRV,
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
        return VitalDeviation(
            key = "hrv",
            label = GooseGlossary.HRV,
            metricKey = GooseMetricKey.Hrv,
            currentText = "${hrvMs.roundToInt()} ms",
            deltaText = deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = state.trusted && zIllnessward >= IllnessSignalEngine.signalZThreshold,
        )
    }

    fun buildOptionalSpo2Lane(
        selectedDate: LocalDate,
        dayKey: String,
        todayRow: DailyMetric?,
        historyBefore: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double>,
    ): VitalDeviation? {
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

        return VitalDeviation(
            key = "spo2",
            label = GooseGlossary.SPO2,
            metricKey = GooseMetricKey.SpO2,
            currentText = String.format(Locale.US, "%.1f%%", pct),
            deltaText = deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = isOutside,
            provenanceBadge = badge,
        )
    }
}
