package com.noop.ui.trends

import com.noop.core.CoreRead
import com.noop.ui.glossary.GooseGlossary
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.UnitFormatter
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.GooseLogic
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure catalog of every Goose chartable metric (`GooseMetricKey`): unit, formatting,
 * physiological direction, domain policy, range limits, and semantic color role.
 * Zero Compose or Android imports.
 */

enum class GooseMetricGroup(val label: String) {
    RECOVERY(GooseGlossary.RECOVERY),
    SLEEP(GooseGlossary.SLEEP),
    LOAD("Load"),
    VITALS("Vitals"),
}

enum class GooseMetricKey(
    val wireKey: String,
    val title: String,
    val shortLabel: String,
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
        "charge", GooseGlossary.RECOVERY, GooseGlossary.RECOVERY, GooseMetricGroup.RECOVERY, "%", 0, false,
        GooseChartColorRole.RECOVERY, CoreRead.Metric.Charge, "recovery", 0.0 to 100.0, 5.0, isPercentagePoints = true,
    ),
    Hrv(
        "hrv", GooseGlossary.HRV, GooseGlossary.HRV_SHORT, GooseMetricGroup.RECOVERY, "ms", 0, false,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.Hrv, "hrv", 5.0 to 250.0, 5.0,
    ),
    RestingHr(
        "rhr", GooseGlossary.RESTING_HR, GooseGlossary.RESTING_HR_SHORT, GooseMetricGroup.RECOVERY, "bpm", 0, true,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.RestingHr, "rhr", 30.0 to 120.0, 2.0,
    ),
    SleepMinutes(
        "sleepMinutes", GooseGlossary.SLEEP_ASLEEP, "Duration", GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.SLEEP, CoreRead.Metric.SleepMinutes, "sleep_total_min", 0.0 to 960.0, 30.0,
    ),
    SleepEfficiency(
        "sleepEfficiency", "Sleep efficiency", GooseGlossary.SLEEP_EFFICIENCY, GooseMetricGroup.SLEEP, "%", 0, false,
        GooseChartColorRole.SLEEP, null, "sleep_efficiency", 0.0 to 100.0, 5.0, isPercentagePoints = true,
    ),
    DeepMinutes(
        "deepMinutes", "Deep sleep", GooseGlossary.STAGE_DEEP, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.DEEP, legalBounds = 0.0 to 360.0, minPadding = 15.0,
    ),
    RemMinutes(
        "remMinutes", "REM sleep", GooseGlossary.STAGE_REM, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.REM, legalBounds = 0.0 to 360.0, minPadding = 15.0,
    ),
    LightMinutes(
        "lightMinutes", "Light sleep", GooseGlossary.STAGE_LIGHT, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.LIGHT, legalBounds = 0.0 to 600.0, minPadding = 20.0,
    ),
    SleepDebt(
        "sleepDebt", GooseGlossary.SLEEP_DEBT, GooseGlossary.SLEEP_DEBT_SHORT, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.SLEEP, legalBounds = -360.0 to 360.0, minPadding = 20.0, maxRangeDays = 30L,
    ),
    Sri(
        "sri", GooseGlossary.SLEEP_CONSISTENCY, GooseGlossary.SLEEP_CONSISTENCY_SHORT, GooseMetricGroup.SLEEP, "", 0, false,
        GooseChartColorRole.SLEEP, legalBounds = 0.0 to 100.0, minPadding = 5.0, maxRangeDays = 30L,
    ),
    Midsleep(
        "midsleep", "Midsleep time", "Midsleep", GooseMetricGroup.SLEEP, "clock", 0, false,
        GooseChartColorRole.SLEEP, minPadding = 30.0,
    ),
    Strain(
        "strain", GooseGlossary.STRAIN, GooseGlossary.STRAIN, GooseMetricGroup.LOAD, "", 1, false,
        GooseChartColorRole.STRAIN, CoreRead.Metric.Effort, "strain", 0.0 to 21.0, 1.5,
    ),
    Steps(
        "steps", GooseGlossary.STEPS, GooseGlossary.STEPS_SHORT, GooseMetricGroup.LOAD, "steps", 0, false,
        GooseChartColorRole.STRAIN, CoreRead.Metric.Steps,
    ),
    CaloriesBurned(
        "caloriesBurned", GooseGlossary.CALORIES, GooseGlossary.CALORIES_SHORT, GooseMetricGroup.LOAD, "kcal", 0, false,
        GooseChartColorRole.STRAIN,
    ),
    ActiveMinutes(
        "activeMinutes", "Active time", "Active", GooseMetricGroup.LOAD, "min", 0, false,
        GooseChartColorRole.STRAIN, maxRangeDays = 30L,
    ),
    Distance(
        "distance", "Workout distance", GooseGlossary.DISTANCE_SHORT, GooseMetricGroup.LOAD, "km", 1, false,
        GooseChartColorRole.STRAIN,
    ),
    WorkoutMinutes(
        "workoutMinutes", "Workout time", "Workouts", GooseMetricGroup.LOAD, "min", 0, false,
        GooseChartColorRole.STRAIN,
    ),
    PeakStrain(
        "peakStrain", "Peak workout strain", "Peak", GooseMetricGroup.LOAD, "", 1, false,
        GooseChartColorRole.STRAIN, legalBounds = 0.0 to 21.0,
    ),
    Weight(
        "weight", "Weight", "Weight", GooseMetricGroup.VITALS, "kg", 1, false,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.Weight,
    ),
    Stress(
        "stress", GooseGlossary.DAYTIME_STRESS, GooseGlossary.DAYTIME_STRESS_SHORT, GooseMetricGroup.LOAD, "/ 3.0", 1, true,
        GooseChartColorRole.STRAIN, legalBounds = 0.0 to 3.0, minPadding = 0.3, maxRangeDays = 30L,
    ),
    SkinTemp(
        "skinTemp", GooseGlossary.SKIN_TEMP, GooseGlossary.SKIN_TEMP_SHORT, GooseMetricGroup.VITALS, "°C", 1, false,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.SkinTemp, "skin_temp", -8.0 to 42.0, 0.3,
    ),
    RespRate(
        "respRate", GooseGlossary.RESPIRATORY_RATE, GooseGlossary.RESPIRATORY_RATE_SHORT, GooseMetricGroup.VITALS, GooseGlossary.BREATHS_PER_MIN_UNIT, 1, true,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.RespRate, "resp_rate", 4.0 to 40.0, 0.5,
    ),
    SpO2(
        "spo2", GooseGlossary.SPO2, GooseGlossary.SPO2_SHORT, GooseMetricGroup.VITALS, "%", 0, false,
        GooseChartColorRole.PRIMARY, CoreRead.Metric.Spo2, "spo2", 70.0 to 100.0, 2.0,
    );

    /** The caps label above a chart of this metric: its name, never a pipeline tag. */
    val kicker: String get() = title

    fun supportsRange(range: GooseChartRange): Boolean = range.days <= maxRangeDays

    /** Returns true for multi-week windows (`14D / 30D / 90D`) where [LongitudinalExposureOverlay] applies. */
    fun supportsLongitudinalExposureOverlay(range: GooseChartRange): Boolean =
        supportsRange(range) &&
            (range == GooseChartRange.D14 || range == GooseChartRange.D30 || range == GooseChartRange.D90)

    fun markStyleFor(range: GooseChartRange): ChartMarkStyle = when (this) {
        Charge, SleepMinutes, DeepMinutes, RemMinutes, LightMinutes, Strain, Steps, CaloriesBurned, ActiveMinutes, Distance, WorkoutMinutes, PeakStrain -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D30 -> ChartMarkStyle.BAR
            GooseChartRange.D90 -> ChartMarkStyle.LINE
            GooseChartRange.Y1, GooseChartRange.ALL -> ChartMarkStyle.BAR
        }
        SleepDebt -> ChartMarkStyle.SIGNED_BAR
        Midsleep -> ChartMarkStyle.DOTS
        Hrv, RestingHr, SleepEfficiency, Sri, Stress, SkinTemp, RespRate, SpO2, Weight -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D30 -> ChartMarkStyle.LINE_WITH_DOTS
            else -> ChartMarkStyle.LINE
        }
    }

    fun domainPolicy(): DomainPolicy = DomainPolicy(
        minPadding = minPadding,
        paddingFraction = 0.08,
        legalBounds = legalBounds,
    )

    fun displayUnit(system: UnitSystem, temp: TemperatureUnit = TemperatureUnit.CELSIUS): String = when (this) {
        SkinTemp -> UnitFormatter.temperatureUnit(temp)
        Distance -> UnitFormatter.distanceUnit(system)
        Weight -> UnitFormatter.massUnit(system)
        else -> unit
    }

    /**
     * The number alone as the person's units print it: Distance km or mi, Weight kg or lb, skin temperature °C or °F.
     * A skin value of 20 or more is an absolute reading (full conversion), anything smaller a deviation or a sigma
     * (scale only), so one rule serves values, deltas, ticks and spreads.
     */
    fun displayMagnitude(value: Double, system: UnitSystem, temp: TemperatureUnit = TemperatureUnit.CELSIUS): Double = when {
        this == SkinTemp && temp == TemperatureUnit.FAHRENHEIT ->
            if (abs(value) >= 20.0) UnitFormatter.celsiusToFahrenheit(value) else value * 9.0 / 5.0
        system != UnitSystem.IMPERIAL -> value
        this == Distance -> UnitFormatter.kmToMiles(value)
        this == Weight -> UnitFormatter.kgToPounds(value)
        else -> value
    }

    fun formatValue(
        value: Double?,
        showDecimalRhr: Boolean = false,
        system: UnitSystem = UnitSystem.METRIC,
        temp: TemperatureUnit = TemperatureUnit.CELSIUS,
    ): String {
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
            Steps -> "%,d".format(Locale.US, value.roundToInt())
            CaloriesBurned -> "%,d kcal".format(Locale.US, value.roundToInt())
            ActiveMinutes, WorkoutMinutes -> GooseLogic.formatDurationMinutes(value)
            Distance -> UnitFormatter.distanceFromMeters(value * 1000.0, system)
            Weight -> UnitFormatter.massFromKilograms(value, system)
            PeakStrain, Strain -> GooseLogic.formatStrain(value)
            Stress -> String.format(Locale.US, "%.1f / 3.0", value)
            SkinTemp -> {
                val u = UnitFormatter.temperatureUnit(temp)
                val shown = displayMagnitude(value, system, temp)
                if (abs(value) >= 20.0) String.format(Locale.US, "%.1f %s", shown, u)
                else if (abs(shown) < 0.05) "±0.0 $u"
                else String.format(Locale.US, "%s%.1f %s", if (shown > 0) "+" else "−", abs(shown), u)
            }
            RespRate -> String.format(Locale.US, "%.1f %s", value, GooseGlossary.BREATHS_PER_MIN_UNIT)
        }
    }

    fun formatAxisTick(value: Double, system: UnitSystem = UnitSystem.METRIC, temp: TemperatureUnit = TemperatureUnit.CELSIUS): String {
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
            Strain, PeakStrain, Distance, Weight, Stress, RespRate, SkinTemp -> String.format(Locale.US, "%.1f", displayMagnitude(value, system, temp)).replace('-', '−')
            else -> "${value.roundToInt()}".replace('-', '−')
        }
    }

    fun formatDelta(delta: Double?, system: UnitSystem = UnitSystem.METRIC, temp: TemperatureUnit = TemperatureUnit.CELSIUS): String? {
        if (delta == null || !delta.isFinite()) return null
        val threshold = if (decimals == 0) 0.5 else 0.05
        val suffix = when {
            isPercentagePoints -> " points"
            this == SleepMinutes || this == DeepMinutes || this == RemMinutes || this == LightMinutes || this == SleepDebt -> "m"
            this == Midsleep -> "m"
            this == Stress -> ""
            unit.isEmpty() -> ""
            unit == "%" -> "%"
            else -> " ${displayUnit(system, temp)}"
        }
        val shownDelta = displayMagnitude(delta, system, temp)
        val mag = abs(shownDelta)
        if (mag < threshold) return "±0$suffix"
        val sign = if (shownDelta > 0) "+" else "−"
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
                    it.name.equals(key, ignoreCase = true) ||
                    it.catalogKey.equals(key, ignoreCase = true)
            } ?: Charge

        fun fromVitalKey(vitalKey: String): GooseMetricKey = when (vitalKey.trim().lowercase(Locale.US)) {
            "hrv" -> Hrv
            "rhr", "resting_hr", "restinghr" -> RestingHr
            "resp", "resprate", "respiratory_rate" -> RespRate
            "spo2" -> SpO2
            "skin", "skintemp", "skin_temp" -> SkinTemp
            else -> Hrv
        }

        /** The Trends history behind an AgeLess measure (`CoreAgeLess.Measure.component`); null when Trends has none. */
        fun forHealthspanComponent(component: String): GooseMetricKey? = when (component) {
            "sleepDuration" -> SleepMinutes
            "sleepConsistency" -> Sri
            "dailySteps" -> Steps
            "restingHR" -> RestingHr
            else -> null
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
