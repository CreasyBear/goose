package com.noop.prefs

import android.content.Context
import android.os.Build
import java.util.Locale

// MARK: - Unit system preference
//
// NOOP stores EVERYTHING in SI (km, kg, cm, °C) — the importers normalise on the way in, so this is a
// purely cosmetic, display-only layer. There is no data migration and nothing in Room changes when the
// user flips this. Body measurements and exercise distance auto-infer from Android Locale / ICU
// LocaleData when unset, while still respecting any explicit user override stored in NoopPrefs.
//
// Persisted via NoopPrefs (SharedPreferences), the same mechanism every other Android preference uses.
// This mirrors the macOS Units.swift + @AppStorage side exactly.

/** A Metric/Imperial display choice. Body measurements and exercise distance persist separate values. */
enum class UnitSystem(val raw: String) {
    METRIC("metric"),
    IMPERIAL("imperial");

    /** Pairs temperature with the body-measurement choice when no explicit override is set. */
    val temperatureMatching: TemperatureUnit
        get() = if (this == IMPERIAL) TemperatureUnit.FAHRENHEIT else TemperatureUnit.CELSIUS

    companion object {
        fun fromRaw(raw: String?): UnitSystem = entries.firstOrNull { it.raw == raw } ?: METRIC
    }
}

/** Temperature display unit, overridable independently of [UnitSystem]. */
enum class TemperatureUnit(val raw: String) {
    CELSIUS("celsius"),
    FAHRENHEIT("fahrenheit");

    companion object {
        fun fromRaw(raw: String?): TemperatureUnit? = entries.firstOrNull { it.raw == raw }
    }
}

/**
 * How the Effort score is displayed (#268). NOOP stores Effort 0–100 (StrainScorer.maxStrain = 100);
 * people coming from WHOOP often think in its 0–21 Day Strain axis, so this purely cosmetic toggle lets
 * the SAME stored value be shown on either scale. Default is NOOP's own 0–100 — the data never changes.
 * Mirrors the macOS [EffortScale].
 */
enum class EffortScale(val raw: String) {
    /** NOOP's native 0–100 axis (the stored value, one decimal). */
    HUNDRED("hundred"),

    /** WHOOP's 0–21 Day Strain axis — the stored 0–100 value rescaled down for display only. */
    WHOOP("whoop");

    companion object {
        /** An unset/unknown value resolves to NOOP's native 0–100 axis. */
        fun fromRaw(raw: String?): EffortScale = entries.firstOrNull { it.raw == raw } ?: HUNDRED
    }
}

/**
 * How the Trends charts are drawn — line vs bar. A purely cosmetic, display-only toggle: the plotted
 * data is identical on both settings, only the mark geometry changes. Default is the classic line.
 * Distinct from [com.noop.ui.ChartStyle] (which picks the colour ramp); this picks the shape. Mirrors the macOS
 * [TrendChartStyle].
 */
enum class TrendChartStyle(val raw: String) {
    /** The classic gradient-stroked line with a soft area fill (the long-standing look). */
    LINE("line"),

    /** Vertical bars from the axis baseline, one per sample. */
    BAR("bar");

    companion object {
        /** An unset/unknown value resolves to the classic line. */
        fun fromRaw(raw: String?): TrendChartStyle = entries.firstOrNull { it.raw == raw } ?: LINE
    }
}

/**
 * Which sleep window the nightly HRV is measured over (#141). NOOP historically averages RMSSD across the
 * WHOLE night (every stage); WHOOP/Polar/etc. sample the last slow-wave-sleep window, which reads lower.
 * This lets a user match that. It CHANGES the computed avgHrv (not display-only), so a switch re-scores +
 * re-baselines. Default is the historical whole-night value. Mirrors the macOS [HrvWindow].
 */
enum class HrvWindow(val raw: String) {
    /** RMSSD averaged over every 5-min window of the night (NOOP's long-standing value). */
    WHOLE_NIGHT("whole"),

    /**
     * RMSSD over DEEP (slow-wave) sleep windows only — the window WHOOP samples.
     *
     * "Comparable to WHOOP" describes the METHOD, not the accuracy of the resulting number: the deep
     * windows come from NOOP's own stager, not the strap. `Tools/SleepPSG` scores that stager against
     * PSG truth over 31 subjects / 26 773 epochs and measures deep at 18.94 % predicted vs 13.76 %
     * truth — a +5.18 pp bias, roughly 38 % more deep epochs than exist, at four-class kappa 0.356.
     * An over-inclusive deep window pulls this value back toward the whole-night mean, which is the
     * one thing the setting exists not to be.
     *
     * So this stays opt-in and WHOLE_NIGHT stays the default. #1008 tracks moving it, gated on that
     * bias coming down; re-run the benchmark before changing the default rather than assuming it has.
     */
    DEEP_SLEEP("deep");

    companion object {
        /** An unset/unknown value resolves to the historical whole-night window. */
        fun fromRaw(raw: String?): HrvWindow = entries.firstOrNull { it.raw == raw } ?: WHOLE_NIGHT
    }
}

/**
 * How the Sleep tab draws the night's stage timeline (#sleep-chart-style). Display-only — no metric or
 * stored value changes; it only picks which chart renders. Default [CLASSIC] so nobody's view changes
 * unless they opt in.
 */
enum class SleepChartStyle(val raw: String) {
    /** The long-standing per-stage-rows timeline (Awake/Light/Deep/REM each on their own track). */
    CLASSIC("classic"),

    /** A single stepped hypnogram FILLED to the baseline, in NOOP's sleep colours. Needs the night's real
     *  timestamped segments, else falls back to CLASSIC. */
    FILLED("filled"),

    /** The same filled chart drawn in Garmin's blue/magenta ramp. */
    GARMIN_FILLED("garminFilled"),

    /** The stepped chart drawn as a slim RIBBON (a uniform band at each stage level, not filled to the
     *  baseline), in Oura's cream/blue ramp. */
    RIBBON("ribbon");

    /** Whether the stepped chart fills to the baseline (Fill / Garmin Fill) or draws a slim ribbon. */
    val isFilled: Boolean get() = this == FILLED || this == GARMIN_FILLED

    /** The stage-colour ramp this style draws with. */
    val stagePalette: SleepStagePalette
        get() = when (this) {
            CLASSIC, FILLED -> SleepStagePalette.NOOP
            GARMIN_FILLED -> SleepStagePalette.GARMIN
            RIBBON -> SleepStagePalette.OURA
        }

    companion object {
        fun fromRaw(raw: String?): SleepChartStyle = entries.firstOrNull { it.raw == raw } ?: CLASSIC
    }
}

/** Which stage-colour ramp a sleep chart draws with. Twin of the Swift `SleepStagePalette`. */
enum class SleepStagePalette { NOOP, OURA, GARMIN }

/**
 * Reads the display preferences and resolves backwards-compatible fallbacks. SharedPreferences isn't
 * reactive, so Compose screens read these once into remembered state (exactly like other toggles).
 */
object UnitPrefs {
    private val IMPERIAL_BODY_COUNTRIES = setOf("US", "LR", "MM")
    private val IMPERIAL_DISTANCE_COUNTRIES = setOf("US", "GB", "LR", "MM")
    private val FAHRENHEIT_COUNTRIES = setOf("US", "BS", "KY", "LR", "PW")

    /**
     * Auto-infer body measurement system from [locale] using Android ICU [android.icu.util.LocaleData]
     * on API 28+ with deterministic country-code fallback (`US`/`LR`/`MM` → [UnitSystem.IMPERIAL],
     * all other locales → [UnitSystem.METRIC]).
     */
    fun inferBodySystem(locale: Locale = Locale.getDefault()): UnitSystem {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val inferred = runCatching {
                val uLocale = android.icu.util.ULocale.forLocale(locale)
                when (android.icu.util.LocaleData.getMeasurementSystem(uLocale)) {
                    android.icu.util.LocaleData.MeasurementSystem.US -> UnitSystem.IMPERIAL
                    else -> UnitSystem.METRIC
                }
            }.getOrNull()
            if (inferred != null) return inferred
        }
        return if (locale.country.uppercase(Locale.US) in IMPERIAL_BODY_COUNTRIES) {
            UnitSystem.IMPERIAL
        } else {
            UnitSystem.METRIC
        }
    }

    /**
     * Auto-infer exercise distance unit from [locale]: `US`/`GB`/`LR`/`MM` → [UnitSystem.IMPERIAL]
     * (`mi`), all other locales → [UnitSystem.METRIC] (`km`).
     */
    fun inferDistanceSystem(locale: Locale = Locale.getDefault()): UnitSystem =
        if (locale.country.uppercase(Locale.US) in IMPERIAL_DISTANCE_COUNTRIES) {
            UnitSystem.IMPERIAL
        } else {
            UnitSystem.METRIC
        }

    /**
     * Auto-infer temperature unit from [locale]: `US`/`BS`/`KY`/`LR`/`PW` → [TemperatureUnit.FAHRENHEIT],
     * all other locales → [TemperatureUnit.CELSIUS].
     */
    fun inferTemperatureUnit(locale: Locale = Locale.getDefault()): TemperatureUnit =
        if (locale.country.uppercase(Locale.US) in FAHRENHEIT_COUNTRIES) {
            TemperatureUnit.FAHRENHEIT
        } else {
            TemperatureUnit.CELSIUS
        }

    /** Body measurement system: explicit stored override wins, else auto-inferred from [locale]. */
    fun system(context: Context, locale: Locale = Locale.getDefault()): UnitSystem {
        val raw = NoopPrefs.of(context).getString(NoopPrefs.KEY_UNIT_SYSTEM, null)
        return UnitSystem.entries.firstOrNull { it.raw == raw } ?: inferBodySystem(locale)
    }

    /** Exercise distance + pace: explicit distance override wins, else explicit body override, else locale. */
    fun distanceSystem(context: Context, locale: Locale = Locale.getDefault()): UnitSystem {
        val prefs = NoopPrefs.of(context)
        val distanceOverride = prefs.getString(NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM, null)
        UnitSystem.entries.firstOrNull { it.raw == distanceOverride }?.let { return it }
        val bodyOverride = prefs.getString(NoopPrefs.KEY_UNIT_SYSTEM, null)
        UnitSystem.entries.firstOrNull { it.raw == bodyOverride }?.let { return it }
        return inferDistanceSystem(locale)
    }

    /** Pure resolver shared with tests and Apple: an explicit valid value wins, otherwise legacy wins. */
    fun resolveDistance(system: UnitSystem, override: String?): UnitSystem =
        UnitSystem.entries.firstOrNull { it.raw == override } ?: system

    /**
     * Canonical Goose skin-temp display (Bucket 2): lead with ±baseline deviation and show absolute
     * temperature secondary. Always returns [com.noop.analytics.SkinTempDisplay.Kind.DEVIATION].
     */
    fun skinTempPreferred(@Suppress("UNUSED_PARAMETER") context: Context): com.noop.analytics.SkinTempDisplay.Kind =
        com.noop.analytics.SkinTempDisplay.Kind.DEVIATION

    /** Resolved temperature unit: explicit override wins, else explicit body override, else locale. */
    fun temperature(context: Context, locale: Locale = Locale.getDefault()): TemperatureUnit {
        val prefs = NoopPrefs.of(context)
        TemperatureUnit.fromRaw(prefs.getString(NoopPrefs.KEY_TEMPERATURE_UNIT, null))?.let { return it }
        val bodyOverride = prefs.getString(NoopPrefs.KEY_UNIT_SYSTEM, null)
        UnitSystem.entries.firstOrNull { it.raw == bodyOverride }?.let { return it.temperatureMatching }
        return inferTemperatureUnit(locale)
    }

    /** Pure resolver shared with the tests: explicit override wins, else follow the system. */
    fun resolveTemperature(system: UnitSystem, override: String?): TemperatureUnit =
        TemperatureUnit.fromRaw(override) ?: system.temperatureMatching

    /** SharedPreferences key for the Effort display scale (#268). Mirrors macOS @AppStorage("effort.scale"). */
    const val KEY_EFFORT_SCALE = "effort.scale"

    /** Canonical Goose Effort display scale (Bucket 2): 0–21 strain axis. */
    fun effortScale(@Suppress("UNUSED_PARAMETER") context: Context): EffortScale = EffortScale.WHOOP

    /** Retained for source compatibility; Goose locks the canonical 0–21 Effort display axis. */
    fun setEffortScale(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") scale: EffortScale) {
        // Canonical Bucket 2 collapse: no-op so legacy callers cannot drift from Goose 0–21.
    }

    /** SharedPreferences key for the Trends chart style. Mirrors macOS @AppStorage("trend.chart.style"). */
    const val KEY_TREND_CHART_STYLE = "trend.chart.style"

    /** Canonical Goose Trends chart style (Bucket 2): classic continuous line. */
    fun trendChartStyle(@Suppress("UNUSED_PARAMETER") context: Context): TrendChartStyle = TrendChartStyle.LINE

    /** Retained for source compatibility; Goose locks the canonical LINE trend chart style. */
    fun setTrendChartStyle(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") style: TrendChartStyle) {
        // Canonical Bucket 2 collapse: no-op.
    }

    /** SharedPreferences key for the nightly-HRV window (#141). Mirrors macOS @AppStorage("hrv.window"). */
    const val KEY_HRV_WINDOW = "hrv.window"

    /** Canonical Goose nightly-HRV window (Bucket 2): WHOLE_NIGHT (deep-only has +5.18 pp bias). */
    fun hrvWindow(@Suppress("UNUSED_PARAMETER") context: Context): HrvWindow = HrvWindow.WHOLE_NIGHT

    /** Retained for source compatibility; Goose locks WHOLE_NIGHT HRV window. */
    fun setHrvWindow(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") window: HrvWindow) {
        // Canonical Bucket 2 collapse: no-op.
    }

    /** SharedPreferences key for the Sleep tab's stage-chart style (#sleep-chart-style). */
    const val KEY_SLEEP_CHART_STYLE = "sleep.chart.style"

    /** Canonical Goose Sleep stage-chart style (Bucket 2): native CLASSIC per-stage timeline. */
    fun sleepChartStyle(@Suppress("UNUSED_PARAMETER") context: Context): SleepChartStyle = SleepChartStyle.CLASSIC

    /** Retained for source compatibility; Goose locks the canonical Sleep stage-chart style. */
    fun setSleepChartStyle(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") style: SleepChartStyle) {
        // Canonical Bucket 2 collapse: no-op.
    }
}
