package com.noop.biohack.pk

import com.noop.core.CorePk
import java.time.ZoneId

/**
 * Pure `:app` adapter over Swift `PkForecast` via `CorePk` (`pk.*`, ADR-002).
 */
object PkForecast {

    const val DEFAULT_FORECAST_HORIZON_DAYS: Int = 14
    const val PROJECTED_ADHERENT_LABEL: String = "Projected if adherent"

    /**
     * Multi-compound 24h series builder (`pk.multiCompoundSeries`): exact units for <= 1 active kinetic compound,
     * non-stacked `% of own peak` (`0..100%`) for >= 2 active kinetic compounds.
     */
    fun buildMultiCompoundSeries(
        evaluated: List<Pair<PkCompoundSpec, PkCurveResult>>,
    ): PkMultiCompoundChartData = CorePk.multiCompoundSeries(evaluated)

    /**
     * Daily PK load next to daily RHR and HRV over `[windowStartDayIso, windowEndDayIso]` (`pk.biometricOverlay`).
     */
    fun evaluateBiometricOverlay(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        dailyRhrBpm: Map<String, Double>,
        dailyHrvMs: Map<String, Double>,
        windowStartDayIso: String,
        windowEndDayIso: String,
        mealEpochsSec: List<Long> = emptyList(),
        titrationMarkersByDay: Map<String, String> = emptyMap(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkBiometricOverlaySummary = CorePk.biometricOverlay(
        spec = compound,
        confirmedDoses = confirmedDoses,
        dailyRhrBpm = dailyRhrBpm,
        dailyHrvMs = dailyHrvMs,
        windowStartDayIso = windowStartDayIso,
        windowEndDayIso = windowEndDayIso,
        mealEpochsSec = mealEpochsSec,
        titrationMarkersByDay = titrationMarkersByDay,
        zone = zone,
    )
}
