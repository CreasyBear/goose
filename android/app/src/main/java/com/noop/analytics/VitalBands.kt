package com.noop.analytics

import kotlin.math.abs

/*
 * VitalBands.kt — personal-baseline banding for the Health Monitor's vital tiles.
 * Faithful Kotlin port of StrandAnalytics/VitalBands.swift (verified on macOS).
 *
 * In-range is judged against the user's OWN trailing baseline (the Winsorized EWMA the rest
 * of [Baselines] builds) once it is trusted — minNightsTrust (14) valid nights and not stale.
 * Until then, and again whenever a wear gap makes the baseline stale, the fixed population
 * range is the fallback.
 *
 * MetricCfg's physiological bounds stay an absolute outer guard either way. They are
 * deliberately NOT used as the in-range band: that would resurrect the exact false positive
 * this fixes — a perfectly normal personal HRV of 35 ms reading permanently out-of-range
 * against the 40–120 population band. The bounds only catch values implausible for any human.
 *
 * Outputs are APPROXIMATE and not medical advice.
 */
object VitalBands {

    enum class Band(val raw: String) {
        IN_RANGE("inRange"), OUT_OF_RANGE("outOfRange"), NO_DATA("noData")
    }

    /** How the band was judged — drives the tile's caption wording. */
    enum class Basis(val raw: String) { PERSONAL("personal"), POPULATION("population") }

    data class Result(val band: Band, val basis: Basis, val nights: Int)

    /** |z| at or below this is in-range vs the personal baseline (~95% of the user's own
     *  normal nights; the |z| <= 1 of [Baselines.deviation] would flag ~32% — too noisy for
     *  a passive tile). */
    const val sigmaK: Double = 2.0

    /**
     * A trusted personal band read in display units: [evalLow]/[evalHigh] are `baseline ± sigmaK · sigma` in the
     * baseline's own domain (log for HRV), and [low]/[high]/[center] are the same edges back in display units.
     */
    data class DisplayBand(
        val evalLow: Double,
        val evalHigh: Double,
        val low: Double,
        val high: Double,
        val center: Double,
    )

    /**
     * The personal band a vitals row draws, from the baseline engine's centre and sigma. HRV's baseline is built on
     * `ln(ms)`, so its edges are exponentiated back; the Compose file used to do that itself (Gate 1 R3 P0-1).
     */
    fun personalDisplayBand(baseline: Double, sigma: Double, logDomain: Boolean): DisplayBand {
        val evalLow = baseline - sigmaK * sigma
        val evalHigh = baseline + sigmaK * sigma
        return if (logDomain) {
            DisplayBand(evalLow, evalHigh, kotlin.math.exp(evalLow), kotlin.math.exp(evalHigh), kotlin.math.exp(baseline))
        } else {
            DisplayBand(evalLow, evalHigh, evalLow, evalHigh, baseline)
        }
    }

    /** The middle of a population range or a metric's bounds. */
    fun midpoint(low: Double, high: Double): Double = (low + high) * 0.5

    /**
     * Where [value] sits against a personal band, in sigmas from [center]. The band's own half-width is the spread it
     * was drawn with (`sigmaK` sigmas each side), read in the log domain for HRV. `0` where any edge is unusable.
     */
    fun personalZPosition(value: Double, lowerEdge: Double, upperEdge: Double, center: Double, isLogDomain: Boolean): Double {
        fun domain(x: Double): Double = if (isLogDomain) kotlin.math.ln(x.coerceAtLeast(1.0)) else x
        val spread = ((domain(upperEdge) - domain(lowerEdge)) / (2.0 * sigmaK)).coerceAtLeast(1e-6)
        return com.noop.biohack.pk.GooseSeriesStats.zScore(domain(value), domain(center), spread) ?: 0.0
    }

    /** Where [value] sits across a population band: 0 at the lower edge and 1 at the upper. */
    fun populationPosition(value: Double, lowerEdge: Double, upperEdge: Double): Double =
        (value - lowerEdge) / (upperEdge - lowerEdge).coerceAtLeast(1e-6)

    /**
     * Band a single vital [value].
     *
     * [history] is nightly values oldest→newest EXCLUDING the displayed day (null = missing
     * night; run [calendarSeries] first to pad real wear gaps so staleness sees them).
     * [populationRange] is the typical-adult fallback used until the baseline is trusted.
     * A null [cfg] disables the personal path entirely (SpO₂ stays population-only — there is
     * no SpO₂ MetricCfg and an absolute floor is meaningful regardless of personal history).
     */
    fun band(
        value: Double?,
        history: List<Double?>,
        populationRange: ClosedFloatingPointRange<Double>,
        cfg: MetricCfg?,
        logTransform: Boolean = false,
    ): Result {
        if (value == null) return Result(Band.NO_DATA, Basis.POPULATION, 0)
        if (cfg == null) {
            return Result(
                if (populationRange.contains(value)) Band.IN_RANGE else Band.OUT_OF_RANGE,
                Basis.POPULATION, 0,
            )
        }
        val effectiveLog = logTransform || cfg == Baselines.hrvLnCfg || cfg == Baselines.readinessHRVLnCfg
        val evalValue: Double
        val evalHistory: List<Double?>
        val rejectOutliers: Boolean
        if (effectiveLog) {
            evalValue = Baselines.hrvLn(value)
                ?: return Result(Band.OUT_OF_RANGE, Basis.POPULATION, 0)
            evalHistory = history.map { it?.let(Baselines::hrvLn) }
            rejectOutliers = false
        } else {
            evalValue = value
            evalHistory = history
            rejectOutliers = true
        }
        val state = Baselines.History.window(evalHistory, rejectHardOutliers = rejectOutliers).fold(cfg)
        // Absolute-plausibility outer guard: a value outside the physiological bounds is
        // out-of-range no matter how wide the personal spread happens to be.
        if (!(cfg.minVal <= evalValue && evalValue <= cfg.maxVal)) {
            return Result(Band.OUT_OF_RANGE, Basis.POPULATION, state.nValid)
        }
        if (state.trusted) {   // >= 14 valid nights and not stale
            val z = Baselines.deviation(evalValue, state).z
            return Result(
                if (abs(z) <= sigmaK) Band.IN_RANGE else Band.OUT_OF_RANGE,
                Basis.PERSONAL, state.nValid,
            )
        }
        return Result(
            if (populationRange.contains(value)) Band.IN_RANGE else Band.OUT_OF_RANGE,
            Basis.POPULATION, state.nValid,
        )
    }

    /**
     * Folds raw HRV history (ms) in `ln(RMSSD)` space with [Baselines.hrvLnCfg] and
     * `rejectHardOutliers = false`, returning the back-transformed display baseline in `ms`
     * (`exp(mu_ln)`) once seeded, or null if no valid nights exist.
     */
    fun hrvBaselineCenterMs(history: List<Double?>): Double? {
        val lnHistory = history.map { it?.let(Baselines::hrvLn) }
        val state = Baselines.History.window(lnHistory, rejectHardOutliers = false).fold(Baselines.hrvLnCfg)
        return if (state.nValid > 0) Baselines.hrvMsFromLn(state.baseline) else null
    }

    // ── Skin temp (mixed semantics: absolute °C from CSV import vs ±°C on-device deviation) ──

    /** A skin-temp value >= 20 °C is read as ABSOLUTE skin temperature; smaller magnitudes as a
     *  ±°C deviation. The WHOOP CSV export stores absolute °C while the on-device pipeline stores
     *  a deviation — a merged series is bimodal, so the displayed value picks which kind its
     *  history keeps. Heuristic but physically safe: no real wrist temp is below 20 °C and no
     *  real deviation reaches ±20 °C. */
    fun isAbsoluteSkinTemp(v: Double): Boolean = v >= 20.0

    /** Keep only history entries of the SAME kind (absolute vs deviation) as the displayed
     *  [value]; entries of the other kind become null (missing nights) so the baseline isn't
     *  folded across two incompatible scales. */
    fun skinTempHistory(value: Double, history: List<Double?>): List<Double?> {
        val absolute = isAbsoluteSkinTemp(value)
        return history.map { v ->
            if (v != null && isAbsoluteSkinTemp(v) == absolute) v else null
        }
    }

    /** Deviation-semantics config for on-device skin-temp rows: ±°C around the personal mean,
     *  guarded to a physically sane ±8 °C. (The standard `skin_temp` config in [Baselines] is
     *  the ABSOLUTE-°C one, used for CSV-imported rows.) */
    val skinTempDeviationCfg = MetricCfg(
        minVal = -8.0, maxVal = 8.0, floorSpread = 0.3, halfLifeB = 14.0, halfLifeS = 21.0,
    )

    // ── Calendar padding ────────────────────────────────────────────────────────────────────

    /** Calendar-align (day, value) rows keyed "yyyy-MM-dd" into a nightly series with null for
     *  every absent day, so the baseline's staleness logic sees real wear gaps (otherwise a user
     *  returning after months would be banded against an ancient still-"trusted" baseline).
     *  Malformed keys are dropped; last write wins for a duplicated day. */
    fun calendarSeries(
        rows: List<Pair<String, Double?>>,
        endDayExclusive: String? = null,
    ): List<Double?> {
        val parsed = rows.mapNotNull { (day, v) ->
            runCatching { java.time.LocalDate.parse(day) }.getOrNull()?.let { it to v }
        }
        val first = parsed.minOfOrNull { it.first } ?: return emptyList()
        val dataLast = parsed.maxOfOrNull { it.first } ?: return emptyList()
        val targetLast = endDayExclusive
            ?.let { runCatching { java.time.LocalDate.parse(it).minusDays(1) }.getOrNull() }
            ?.takeIf { it.isAfter(dataLast) }
            ?: dataLast
        val byDay = parsed.associate { it.first to it.second }
        val out = ArrayList<Double?>()
        var d = first
        while (!d.isAfter(targetLast)) {
            out.add(byDay[d])
            d = d.plusDays(1)
        }
        return out
    }
}
