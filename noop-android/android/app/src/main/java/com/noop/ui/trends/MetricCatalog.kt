package com.noop.ui.trends

import com.noop.data.CoreReadPoint
import com.noop.readmodel.MetricId
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.domain.ChartMarkStyle
import com.noop.domain.DomainPolicy
import com.noop.domain.GooseLogic

import com.noop.data.CoreReadMetric
import com.noop.ui.glossary.GooseGlossary
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.domain.UnitFormatter
import com.noop.domain.GooseChartColorRole
import com.noop.domain.GooseChartRange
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
    val id: MetricId,
    val title: String,
    val shortLabel: String,
    val group: GooseMetricGroup,
    val unit: String,
    val decimals: Int,
    val lowerIsBetter: Boolean,
    val colorRole: GooseChartColorRole,
    val coreReadMetric: CoreReadMetric? = null,
    val catalogKey: String? = null,
    val legalBounds: Pair<Double, Double>? = null,
    val minPadding: Double = 2.0,
    val maxRangeDays: Long = 3650L,
    val isPercentagePoints: Boolean = false,
) {
    Charge(
        MetricId.Charge, GooseGlossary.RECOVERY, GooseGlossary.RECOVERY, GooseMetricGroup.RECOVERY, "%", 0, false,
        GooseChartColorRole.RECOVERY, CoreReadMetric.Charge, "recovery", 0.0 to 100.0, 5.0, isPercentagePoints = true,
    ),
    Hrv(
        MetricId.Hrv, GooseGlossary.HRV, GooseGlossary.HRV_SHORT, GooseMetricGroup.RECOVERY, "ms", 0, false,
        GooseChartColorRole.PRIMARY, CoreReadMetric.Hrv, "hrv", 5.0 to 250.0, 5.0,
    ),
    RestingHr(
        MetricId.RestingHr, GooseGlossary.RESTING_HR, GooseGlossary.RESTING_HR_SHORT, GooseMetricGroup.RECOVERY, "bpm", 0, true,
        GooseChartColorRole.PRIMARY, CoreReadMetric.RestingHr, "rhr", 30.0 to 120.0, 2.0,
    ),
    SleepMinutes(
        MetricId.SleepMinutes, GooseGlossary.SLEEP_ASLEEP, "Duration", GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.SLEEP, CoreReadMetric.SleepMinutes, "sleep_total_min", 0.0 to 960.0, 30.0,
    ),
    SleepEfficiency(
        MetricId.SleepEfficiency, "Sleep efficiency", GooseGlossary.SLEEP_EFFICIENCY, GooseMetricGroup.SLEEP, "%", 0, false,
        GooseChartColorRole.SLEEP, null, "sleep_efficiency", 0.0 to 100.0, 5.0, isPercentagePoints = true,
    ),
    DeepMinutes(
        MetricId.DeepMinutes, "Deep sleep", GooseGlossary.STAGE_DEEP, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.DEEP, legalBounds = 0.0 to 360.0, minPadding = 15.0,
    ),
    RemMinutes(
        MetricId.RemMinutes, "REM sleep", GooseGlossary.STAGE_REM, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.REM, legalBounds = 0.0 to 360.0, minPadding = 15.0,
    ),
    LightMinutes(
        MetricId.LightMinutes, "Light sleep", GooseGlossary.STAGE_LIGHT, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.LIGHT, legalBounds = 0.0 to 600.0, minPadding = 20.0,
    ),
    SleepDebt(
        MetricId.SleepDebt, GooseGlossary.SLEEP_DEBT, GooseGlossary.SLEEP_DEBT_SHORT, GooseMetricGroup.SLEEP, "min", 0, false,
        GooseChartColorRole.SLEEP, legalBounds = -360.0 to 360.0, minPadding = 20.0, maxRangeDays = 30L,
    ),
    Sri(
        MetricId.Sri, GooseGlossary.SLEEP_CONSISTENCY, GooseGlossary.SLEEP_CONSISTENCY_SHORT, GooseMetricGroup.SLEEP, "", 0, false,
        GooseChartColorRole.SLEEP, legalBounds = 0.0 to 100.0, minPadding = 5.0, maxRangeDays = 30L,
    ),
    Midsleep(
        MetricId.Midsleep, "Midsleep time", "Midsleep", GooseMetricGroup.SLEEP, "clock", 0, false,
        GooseChartColorRole.SLEEP, minPadding = 30.0,
    ),
    Strain(
        MetricId.Strain, GooseGlossary.STRAIN, GooseGlossary.STRAIN, GooseMetricGroup.LOAD, "", 1, false,
        GooseChartColorRole.STRAIN, CoreReadMetric.Effort, "strain", 0.0 to 21.0, 1.5,
    ),
    Steps(
        MetricId.Steps, GooseGlossary.STEPS, GooseGlossary.STEPS_SHORT, GooseMetricGroup.LOAD, "steps", 0, false,
        GooseChartColorRole.STRAIN, CoreReadMetric.Steps,
    ),
    CaloriesBurned(
        MetricId.CaloriesBurned, GooseGlossary.CALORIES, GooseGlossary.CALORIES_SHORT, GooseMetricGroup.LOAD, "kcal", 0, false,
        GooseChartColorRole.STRAIN,
    ),
    ActiveMinutes(
        MetricId.ActiveMinutes, "Active time", "Active", GooseMetricGroup.LOAD, "min", 0, false,
        GooseChartColorRole.STRAIN, maxRangeDays = 30L,
    ),
    Distance(
        MetricId.Distance, "Workout distance", GooseGlossary.DISTANCE_SHORT, GooseMetricGroup.LOAD, "km", 1, false,
        GooseChartColorRole.STRAIN,
    ),
    WorkoutMinutes(
        MetricId.WorkoutMinutes, "Workout time", "Workouts", GooseMetricGroup.LOAD, "min", 0, false,
        GooseChartColorRole.STRAIN,
    ),
    PeakStrain(
        MetricId.PeakStrain, "Peak workout strain", "Peak", GooseMetricGroup.LOAD, "", 1, false,
        GooseChartColorRole.STRAIN, legalBounds = 0.0 to 21.0,
    ),
    Weight(
        MetricId.Weight, "Weight", "Weight", GooseMetricGroup.VITALS, "kg", 1, false,
        GooseChartColorRole.PRIMARY, CoreReadMetric.Weight,
    ),
    Stress(
        MetricId.Stress, GooseGlossary.DAYTIME_STRESS, GooseGlossary.DAYTIME_STRESS_SHORT, GooseMetricGroup.LOAD, "/ 3.0", 1, true,
        GooseChartColorRole.STRAIN, legalBounds = 0.0 to 3.0, minPadding = 0.3, maxRangeDays = 30L,
    ),
    SkinTemp(
        MetricId.SkinTemp, GooseGlossary.SKIN_TEMP, GooseGlossary.SKIN_TEMP_SHORT, GooseMetricGroup.VITALS, "°C", 1, false,
        GooseChartColorRole.PRIMARY, CoreReadMetric.SkinTemp, "skin_temp", -8.0 to 42.0, 0.3,
    ),
    RespRate(
        MetricId.RespRate, GooseGlossary.RESPIRATORY_RATE, GooseGlossary.RESPIRATORY_RATE_SHORT, GooseMetricGroup.VITALS, GooseGlossary.BREATHS_PER_MIN_UNIT, 1, true,
        GooseChartColorRole.PRIMARY, CoreReadMetric.RespRate, "resp_rate", 4.0 to 40.0, 0.5,
    ),
    SpO2(
        MetricId.SpO2, GooseGlossary.SPO2, GooseGlossary.SPO2_SHORT, GooseMetricGroup.VITALS, "%", 0, false,
        GooseChartColorRole.PRIMARY, CoreReadMetric.Spo2, "spo2", 70.0 to 100.0, 2.0,
    );

    val wireKey: String get() = id.wireKey

    /** The caps label above a chart of this metric: its name, never a pipeline tag. */
    val kicker: String get() = title

    fun supportsRange(range: GooseChartRange): Boolean = range.days <= maxRangeDays

    /** Returns true for multi-week windows (`14D / 30D / 90D`) where [LongitudinalExposureOverlay] applies. */
    fun supportsLongitudinalExposureOverlay(range: GooseChartRange): Boolean =
        supportsRange(range) &&
            (range == GooseChartRange.D14 || range == GooseChartRange.D30 || range == GooseChartRange.D90)

    fun markStyleFor(range: GooseChartRange): ChartMarkStyle = when (this) {
        Charge, SleepMinutes, DeepMinutes, RemMinutes, LightMinutes, Strain, Steps, CaloriesBurned, ActiveMinutes, Distance, WorkoutMinutes, PeakStrain -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D21, GooseChartRange.D30 -> ChartMarkStyle.BAR
            GooseChartRange.D90 -> ChartMarkStyle.LINE
            GooseChartRange.Y1, GooseChartRange.ALL -> ChartMarkStyle.BAR
        }
        SleepDebt -> ChartMarkStyle.SIGNED_BAR
        Midsleep -> ChartMarkStyle.DOTS
        Hrv, RestingHr, SleepEfficiency, Sri, Stress, SkinTemp, RespRate, SpO2, Weight -> when (range) {
            GooseChartRange.D7, GooseChartRange.D14, GooseChartRange.D21, GooseChartRange.D30 -> ChartMarkStyle.LINE_WITH_DOTS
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
        val shownDelta = if (this == SkinTemp && temp == TemperatureUnit.FAHRENHEIT) {
            UnitFormatter.celsiusDeltaToFahrenheit(delta)
        } else displayMagnitude(delta, system, temp)
        val mag = abs(shownDelta)
        if (mag < threshold) return "±0$suffix"
        val sign = if (shownDelta > 0) "+" else "−"
        val num = if (decimals == 0) mag.roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", mag)
        return "$sign$num$suffix"
    }

    companion object {
        private val byMetricId: Map<MetricId, GooseMetricKey> = entries.associateBy { it.id }

        val trendsSwitcherMetrics: List<GooseMetricKey> = listOf(
            Charge, Hrv, RestingHr,
            SleepMinutes, SleepEfficiency, DeepMinutes, RemMinutes, SleepDebt, Sri,
            Strain, Stress,
            SkinTemp, RespRate, SpO2,
        )

        fun fromId(id: MetricId): GooseMetricKey = byMetricId.getValue(id)

        fun fromWire(key: String): GooseMetricKey =
            MetricId.fromWireOrNull(key)?.let(::fromId)
                ?: entries.firstOrNull { it.catalogKey.equals(key, ignoreCase = true) }
                ?: Charge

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
            return com.noop.domain.GooseClockText.of(wrapped / 60, wrapped % 60)
        }
    }
}

/** Maps a pure `:readmodel` [MetricId] back to its `:app` catalog presentation entry. */
fun MetricId.toMetricKey(): GooseMetricKey = GooseMetricKey.fromId(this)

/** What an unfinished day of this metric says: strain and steps are still being counted, a night is still settling. */
internal val GooseMetricKey.openWord: String
    get() = if (this == GooseMetricKey.Strain || this == GooseMetricKey.Steps || this == GooseMetricKey.Stress) "So far" else "Settling"

/** What stands beside [point]: that its day is not finished, and where its score comes from. */
internal fun GooseMetricKey.dayNote(point: CoreReadPoint): String? =
    listOfNotNull(openWord.takeIf { point.isOpen }, GooseSourceLabel.scoreSource(point.source, point.alsoFrom, point.device, beingWorkedOut = point.isBeingWorkedOut))
        .joinToString(" \u00B7 ").ifEmpty { null }
