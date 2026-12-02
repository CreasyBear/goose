package com.noop.ui.goose

import com.noop.core.CoreRead
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure catalog of every Goose chartable metric (`GooseMetricKey`): unit, formatting,
 * physiological direction, domain policy, range limits, and semantic color role.
 * Zero Compose or Android imports.
 */

enum class GooseMetricGroup(val label: String) {
    RECOVERY("Recovery"),
    SLEEP("Sleep"),
    LOAD("Load"),
    VITALS("Vitals"),
}

enum class GooseMetricKey(
    val wireKey: String,
    val title: String,
    val shortLabel: String,
    val kicker: String,
    val group: GooseMetricGroup,
    val unit: String,
    val decimals: Int,
    val lowerIsBetter: Boolean,
    val colorRole: GooseChartColorRole,
    val coreReadMetric: CoreRead.Metric? = null,
    val catalogKey: String? = null,
    val legalBounds: Pair<Double, Double>? = null,
    val minPadding: Double = 2.0,
    val maxRangeDays: Long = 3650L,
    val isPercentagePoints: Boolean = false,
) {
    Charge(
        wireKey = "charge",
        title = "Recovery & HRV",
        shortLabel = "Charge",
        kicker = "CHARGE",
        group = GooseMetricGroup.RECOVERY,
        unit = "%",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.RECOVERY,
        coreReadMetric = CoreRead.Metric.Charge,
        catalogKey = "charge",
        legalBounds = 0.0 to 100.0,
        minPadding = 5.0,
        isPercentagePoints = true,
    ),
    Hrv(
        wireKey = "hrv",
        title = "Heart Rate Variability",
        shortLabel = "HRV",
        kicker = "HRV · RMSSD",
        group = GooseMetricGroup.RECOVERY,
        unit = "ms",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.PRIMARY,
        coreReadMetric = CoreRead.Metric.Hrv,
        catalogKey = "hrv",
        legalBounds = 5.0 to 250.0,
        minPadding = 5.0,
    ),
    RestingHr(
        wireKey = "rhr",
        title = "Resting Heart Rate",
        shortLabel = "RHR",
        kicker = "RESTING HR",
        group = GooseMetricGroup.RECOVERY,
        unit = "bpm",
        decimals = 0,
        lowerIsBetter = true,
        colorRole = GooseChartColorRole.PRIMARY,
        coreReadMetric = CoreRead.Metric.RestingHr,
        catalogKey = "resting_hr",
        legalBounds = 30.0 to 120.0,
        minPadding = 2.0,
    ),
    SleepMinutes(
        wireKey = "sleepMinutes",
        title = "Sleep Duration",
        shortLabel = "Duration",
        kicker = "SLEEP DURATION",
        group = GooseMetricGroup.SLEEP,
        unit = "min",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.SLEEP,
        coreReadMetric = CoreRead.Metric.SleepMinutes,
        catalogKey = "sleep_minutes",
        legalBounds = 0.0 to 960.0,
        minPadding = 30.0,
    ),
    SleepEfficiency(
        wireKey = "sleepEfficiency",
        title = "Sleep Efficiency",
        shortLabel = "Efficiency",
        kicker = "SLEEP EFFICIENCY",
        group = GooseMetricGroup.SLEEP,
        unit = "%",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.SLEEP,
        catalogKey = "sleep_efficiency",
        legalBounds = 0.0 to 100.0,
        minPadding = 5.0,
        isPercentagePoints = true,
    ),
    DeepMinutes(
        wireKey = "deepMinutes",
        title = "Deep Sleep (SWS)",
        shortLabel = "Deep",
        kicker = "DEEP SLEEP",
        group = GooseMetricGroup.SLEEP,
        unit = "min",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.DEEP,
        legalBounds = 0.0 to 360.0,
        minPadding = 15.0,
    ),
    RemMinutes(
        wireKey = "remMinutes",
        title = "REM Sleep",
        shortLabel = "REM",
        kicker = "REM SLEEP",
        group = GooseMetricGroup.SLEEP,
        unit = "min",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.REM,
        legalBounds = 0.0 to 360.0,
        minPadding = 15.0,
    ),
    LightMinutes(
        wireKey = "lightMinutes",
        title = "Light Sleep",
        shortLabel = "Light",
        kicker = "LIGHT SLEEP",
        group = GooseMetricGroup.SLEEP,
        unit = "min",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.LIGHT,
        legalBounds = 0.0 to 600.0,
        minPadding = 20.0,
    ),
    SleepDebt(
        wireKey = "sleepDebt",
        title = "Sleep Balance",
        shortLabel = "Debt",
        kicker = "SLEEP DEBT",
        group = GooseMetricGroup.SLEEP,
        unit = "min",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.SLEEP,
        legalBounds = -360.0 to 360.0,
        minPadding = 20.0,
        maxRangeDays = 30L,
    ),
    Sri(
        wireKey = "sri",
        title = "Sleep Regularity (SRI)",
        shortLabel = "SRI",
        kicker = "REGULARITY · SRI",
        group = GooseMetricGroup.SLEEP,
        unit = "",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.SLEEP,
        legalBounds = 0.0 to 100.0,
        minPadding = 5.0,
        maxRangeDays = 30L,
    ),
    Midsleep(
        wireKey = "midsleep",
        title = "Midsleep Clock Time",
        shortLabel = "Midsleep",
        kicker = "MIDSLEEP",
        group = GooseMetricGroup.SLEEP,
        unit = "clock",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.SLEEP,
        minPadding = 30.0,
    ),
    Strain(
        wireKey = "strain",
        title = "Daily Strain",
        shortLabel = "Strain",
        kicker = "CARDIOVASCULAR LOAD",
        group = GooseMetricGroup.LOAD,
        unit = "",
        decimals = 1,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.STRAIN,
        coreReadMetric = CoreRead.Metric.Effort,
        catalogKey = "effort",
        legalBounds = 0.0 to 21.0,
        minPadding = 1.5,
    ),
    Stress(
        wireKey = "stress",
        title = "Daytime Stress Mean",
        shortLabel = "Stress",
        kicker = "DAYTIME STRESS",
        group = GooseMetricGroup.LOAD,
        unit = "/ 3.0",
        decimals = 1,
        lowerIsBetter = true,
        colorRole = GooseChartColorRole.STRAIN,
        legalBounds = 0.0 to 3.0,
        minPadding = 0.3,
        maxRangeDays = 30L,
    ),
    SkinTemp(
        wireKey = "skinTemp",
        title = "Skin Temperature",
        shortLabel = "Skin Temp",
        kicker = "SKIN TEMP",
        group = GooseMetricGroup.VITALS,
        unit = "°C",
        decimals = 1,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.PRIMARY,
        coreReadMetric = CoreRead.Metric.SkinTemp,
        catalogKey = "skin_temp",
        legalBounds = -8.0 to 42.0,
        minPadding = 0.3,
    ),
    RespRate(
        wireKey = "respRate",
        title = "Respiratory Rate",
        shortLabel = "Resp Rate",
        kicker = "RESPIRATION",
        group = GooseMetricGroup.VITALS,
        unit = "rpm",
        decimals = 1,
        lowerIsBetter = true,
        colorRole = GooseChartColorRole.PRIMARY,
        coreReadMetric = CoreRead.Metric.RespRate,
        catalogKey = "resp",
        legalBounds = 4.0 to 40.0,
        minPadding = 0.5,
    ),
    SpO2(
        wireKey = "spo2",
        title = "Blood Oxygen (SpO2)",
        shortLabel = "SpO2",
        kicker = "SPO2",
        group = GooseMetricGroup.VITALS,
        unit = "%",
        decimals = 0,
        lowerIsBetter = false,
        colorRole = GooseChartColorRole.PRIMARY,
        coreReadMetric = CoreRead.Metric.Spo2,
        catalogKey = "spo2",
        legalBounds = 70.0 to 100.0,
        minPadding = 2.0,
    );

    fun supportsRange(range: GooseChartRange): Boolean = range.days <= maxRangeDays

    /** Returns true for multi-week windows (`14D / 30D / 90D`) where [LongitudinalExposureOverlay] applies. */
    fun supportsLongitudinalExposureOverlay(range: GooseChartRange): Boolean =
        supportsRange(range) &&
            (range == GooseChartRange.D14 || range == GooseChartRange.D30 || range == GooseChartRange.D90)

    fun markStyleFor(range: GooseChartRange): ChartMarkStyle = when (this) {
        Charge, SleepMinutes, DeepMinutes, RemMinutes, LightMinutes, Strain -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D30 -> ChartMarkStyle.BAR
            GooseChartRange.D90 -> ChartMarkStyle.LINE
            GooseChartRange.Y1, GooseChartRange.ALL -> ChartMarkStyle.BAR
        }
        SleepDebt -> ChartMarkStyle.SIGNED_BAR
        Midsleep -> ChartMarkStyle.DOTS
        Hrv, RestingHr, SleepEfficiency, Sri, Stress, SkinTemp, RespRate, SpO2 -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D30 -> ChartMarkStyle.LINE_WITH_DOTS
            else -> ChartMarkStyle.LINE
        }
    }

    fun domainPolicy(): DomainPolicy = DomainPolicy(
        minPadding = minPadding,
        paddingFraction = 0.08,
        legalBounds = legalBounds,
    )

    fun formatValue(value: Double?, showDecimalRhr: Boolean = false): String {
        if (value == null || !value.isFinite()) return "—"
        return when (this) {
            Charge, SleepEfficiency, SpO2 -> "${value.roundToInt()}%"
            Hrv -> "${value.roundToInt()} ms"
            RestingHr -> if (showDecimalRhr) {
                String.format(Locale.US, "%.1f bpm", value)
            } else {
                "${value.roundToInt()} bpm"
            }
            SleepMinutes, DeepMinutes, RemMinutes, LightMinutes -> GooseLogic.formatDurationMinutes(value)
            SleepDebt -> {
                val mins = value.roundToInt()
                if (mins == 0) "±0m" else {
                    val sign = if (mins > 0) "+" else "−"
                    "$sign${GooseLogic.formatDurationMinutes(abs(mins).toDouble())}"
                }
            }
            Sri -> "${value.roundToInt()}"
            Midsleep -> formatClockMinutes(value)
            Strain -> GooseLogic.formatStrain(value)
            Stress -> String.format(Locale.US, "%.1f / 3.0", value)
            SkinTemp -> {
                if (abs(value) >= 20.0) {
                    String.format(Locale.US, "%.1f °C", value)
                } else {
                    val sign = if (value > 0.05) "+" else if (value < -0.05) "−" else "±"
                    if (sign == "±") "±0.0 °C" else String.format(Locale.US, "%s%.1f °C", sign, abs(value))
                }
            }
            RespRate -> String.format(Locale.US, "%.1f rpm", value)
        }
    }

    fun formatAxisTick(value: Double): String {
        if (!value.isFinite()) return "—"
        return when (this) {
            Charge, SleepEfficiency, SpO2 -> "${value.roundToInt()}%"
            SleepMinutes, DeepMinutes, RemMinutes, LightMinutes -> {
                val hours = value / 60.0
                if (hours >= 1.0) String.format(Locale.US, "%.0fh", hours) else "${value.roundToInt()}m"
            }
            SleepDebt -> {
                val mins = value.roundToInt()
                if (mins == 0) "0" else if (mins > 0) "+${mins}m" else "−${abs(mins)}m"
            }
            Midsleep -> formatClockMinutes(value)
            Strain, Stress, RespRate, SkinTemp -> String.format(Locale.US, "%.1f", value).replace('-', '−')
            else -> "${value.roundToInt()}".replace('-', '−')
        }
    }

    fun formatDelta(delta: Double?): String? {
        if (delta == null || !delta.isFinite()) return null
        val threshold = if (decimals == 0) 0.5 else 0.05
        val suffix = when {
            isPercentagePoints -> " pp"
            this == SleepMinutes || this == DeepMinutes || this == RemMinutes || this == LightMinutes || this == SleepDebt -> "m"
            this == Midsleep -> "m"
            this == Stress -> ""
            unit.isEmpty() -> ""
            unit == "%" -> "%"
            else -> " $unit"
        }
        if (abs(delta) < threshold) return "±0$suffix"
        val sign = if (delta > 0) "+" else "−"
        val mag = abs(delta)
        val num = if (decimals == 0) mag.roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", mag)
        return "$sign$num$suffix"
    }

    companion object {
        val trendsSwitcherMetrics: List<GooseMetricKey> = listOf(
            Charge, Hrv, RestingHr,
            SleepMinutes, SleepEfficiency, DeepMinutes, RemMinutes, SleepDebt, Sri,
            Strain, Stress,
            SkinTemp, RespRate, SpO2,
        )

        fun fromWire(key: String): GooseMetricKey =
            entries.firstOrNull {
                it.wireKey.equals(key, ignoreCase = true) ||
                    it.name.equals(key, ignoreCase = true)
            } ?: Charge

        fun fromVitalKey(vitalKey: String): GooseMetricKey = when (vitalKey.trim().lowercase(Locale.US)) {
            "hrv" -> Hrv
            "rhr", "resting_hr", "restinghr" -> RestingHr
            "resp", "resprate", "respiratory_rate" -> RespRate
            "spo2" -> SpO2
            "skin", "skintemp", "skin_temp" -> SkinTemp
            else -> Hrv
        }

        fun fromOutcomeName(outcome: String): GooseMetricKey {
            val l = outcome.trim().lowercase(Locale.US)
            return when {
                l.contains("hrv") -> Hrv
                l.contains("rhr") || l.contains("resting") -> RestingHr
                l.contains("sleep") -> SleepMinutes
                l.contains("resp") -> RespRate
                l.contains("temp") || l.contains("skin") -> SkinTemp
                l.contains("strain") -> Strain
                else -> Charge
            }
        }

        fun formatClockMinutes(minutes: Double): String {
            val rounded = minutes.roundToInt()
            val wrapped = ((rounded % 1440) + 1440) % 1440
            return String.format(Locale.US, "%02d:%02d", wrapped / 60, wrapped % 60)
        }
    }
}
