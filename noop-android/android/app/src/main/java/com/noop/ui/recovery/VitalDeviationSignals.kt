package com.noop.ui.recovery

import com.noop.biohack.pk.Spo2DeviationRule
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.glossary.GooseGlossary
import com.noop.analytics.BaselineState
import com.noop.analytics.Baselines
import com.noop.analytics.IllnessSignalEngine
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.time.LocalDate
import java.util.Locale
import com.noop.biohack.format.GooseFormatter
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
            null
        }
        val delta = if (state.usable) value - state.baseline else value
        val currentText = tempText(value, temp)
        val deltaText = if (state.usable || !isAbsolute) {
            "${tempText(delta, temp)} vs base"
        } else {
            "Building baseline"
        }
        val outside = feverFlagged || (z != null && z >= IllnessSignalEngine.signalZThreshold)
        return VitalDeviation(
            key = "skin",
            label = GooseGlossary.SKIN_TEMP,
            metricKey = GooseMetricKey.SkinTemp,
            currentText = currentText,
            hasData = true,
            deltaText = if (state.usable && !state.trusted) "$deltaText · Provisional (${state.nValid} nights)" else deltaText,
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
        val z = if (state.usable) Baselines.deviation(v, state).z else null
        val delta = if (state.usable) v - state.baseline else null
        val deltaText = if (delta != null) {
            String.format(Locale.US, "%+.0f bpm vs base", delta)
        } else {
            "Building baseline"
        }
        return VitalDeviation(
            key = "rhr",
            label = GooseGlossary.RESTING_HR,
            metricKey = GooseMetricKey.RestingHr,
            currentText = GooseFormatter.heartRate(v).text,
            hasData = true,
            deltaText = if (state.usable && !state.trusted) "$deltaText · Provisional (${state.nValid} nights)" else deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z != null && z >= IllnessSignalEngine.signalZThreshold,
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
        val z = if (state.usable) Baselines.deviation(resp, state).z else null
        val delta = if (state.usable) resp - state.baseline else null
        val deltaText = if (delta != null) {
            String.format(Locale.US, "%+.1f rpm vs base", delta)
        } else {
            "Building baseline"
        }
        return VitalDeviation(
            key = "resp",
            label = GooseGlossary.RESPIRATORY_RATE_SHORT,
            metricKey = GooseMetricKey.RespRate,
            currentText = GooseFormatter.scaleEnd(resp, "", 1).text + " rpm",
            hasData = true,
            deltaText = if (state.usable && !state.trusted) "$deltaText · Provisional (${state.nValid} nights)" else deltaText,
            zIllnessward = z,
            normalizedPosition = normalizeZ(z),
            isOutsideBand = state.trusted && z != null && z >= IllnessSignalEngine.signalZThreshold,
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
        val zIllnessward = if (state.usable) -Baselines.deviation(lnVal, state).z else null
        val baseMs = if (state.usable) Baselines.hrvMsFromLn(state.baseline) else null
        val deltaText = if (baseMs != null) {
            String.format(Locale.US, "%+.0f ms vs base", hrvMs - baseMs)
        } else {
            "Building baseline"
        }
        return VitalDeviation(
            key = "hrv",
            label = GooseGlossary.HRV,
            metricKey = GooseMetricKey.Hrv,
            currentText = GooseFormatter.hrv(hrvMs).text,
            hasData = true,
            deltaText = if (state.usable && !state.trusted) "$deltaText · Provisional (${state.nValid} nights)" else deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = state.trusted && zIllnessward != null && zIllnessward >= IllnessSignalEngine.signalZThreshold,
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
            as? GooseSpo2Data.ResolvedDaySpo2.HealthConnect ?: return null
        val pct = resolved.spo2Pct

        // Trailing 28-calendar-day personal median over Health Connect nights.
        val cutoff28Key = selectedDate.minusDays(28).toString()
        val byDayBefore = historyBefore.associateBy { it.day }
        val recent28 = hcSpo2ByDay.keys.mapNotNull { dIso ->
            if (dIso < cutoff28Key || dIso >= dayKey) return@mapNotNull null
            (GooseSpo2Data.resolveDaySpo2(dIso, byDayBefore[dIso], hcSpo2ByDay)
                as? GooseSpo2Data.ResolvedDaySpo2.HealthConnect)?.spo2Pct
        }.sorted()

        // The median, the sigmas and the population fallback are `Spo2DeviationRule`'s (Gate 1 P0-1).
        val personalMedian = Spo2DeviationRule.personalMedian(recent28)
        val delta = personalMedian?.let { pct - it }
        val zFromMedian = Spo2DeviationRule.zScore(pct, personalMedian)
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
            currentText = GooseFormatter.scaleEnd(pct, "%", 1).text,
            deltaText = deltaText,
            zIllnessward = zIllnessward,
            normalizedPosition = normalizeZ(zIllnessward),
            isOutsideBand = isOutside,
            provenanceBadge = resolved.badge,
        )
    }
}
