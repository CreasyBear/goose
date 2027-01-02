package com.noop.biohack.pk

import com.noop.core.CorePk

/**
 * Pure `:app` adapter over Swift `PkSteadyState` via `CorePk` (`pk.*`, ADR-002).
 */
object PkSteadyState {

    /** Minimum lookback padding (45 days) for 30d/90d accumulation charts. */
    const val MIN_LOOKBACK_DAYS: Double = 45.0

    /** Default washout residual threshold (3% of `D * F` remaining in total body). */
    const val DEFAULT_WASHOUT_THRESHOLD_FRACTION: Double = 0.03

    /**
     * Recommended historical lookback padding in seconds (`max(45 days, 6 * maxHalfLifeHours)`),
     * computed by Swift `PkSteadyState.recommendedLookbackSec` (`pk.recommendedLookback`).
     */
    fun recommendedLookbackSec(maxHalfLifeHours: Double): Long {
        require(maxHalfLifeHours.isFinite() && maxHalfLifeHours >= 0.0) {
            "maxHalfLifeHours must be finite and >= 0"
        }
        return CorePk.recommendedLookbackSec(maxHalfLifeHours)
    }

    /** Analytical steady-state metrics for fixed dose `D` repeated every [intervalHours] (`pk.steadyState`). */
    fun evaluateSteadyState(
        doseCanonical: Double,
        bioavailability: Double,
        halfLifeHours: Double,
        timeToPeakHours: Double,
        intervalHours: Double,
        currentCentralCanonical: Double? = null,
    ): SteadyStateSummary {
        require(doseCanonical.isFinite() && doseCanonical > 0.0) { "doseCanonical must be finite and > 0" }
        require(bioavailability.isFinite() && bioavailability > 0.0 && bioavailability <= 1.0) {
            "bioavailability must be finite and in (0, 1]"
        }
        require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be finite and > 0" }
        require(timeToPeakHours.isFinite() && timeToPeakHours >= 0.0) { "timeToPeakHours must be finite and >= 0" }
        require(intervalHours.isFinite() && intervalHours > 0.0) { "intervalHours must be finite and > 0" }
        return CorePk.steadyState(
            doseCanonical = doseCanonical,
            bioavailability = bioavailability,
            halfLifeHours = halfLifeHours,
            timeToPeakHours = timeToPeakHours,
            intervalHours = intervalHours,
            currentCentralCanonical = currentCentralCanonical,
        )
    }

    /** PK-grounded N-of-1 washout and steady-state ramp guidance (`pk.trialProtocolAdvice`). */
    fun adviseTrialProtocol(
        compoundId: String,
        customSpec: PkCompoundSpec? = null,
        overrideHalfLifeHours: Double? = null,
        defaultWashoutDays: Int = 7,
    ): PkTrialAdvice = CorePk.trialProtocolAdvice(
        compoundId = compoundId,
        customSpec = customSpec,
        overrideHalfLifeHours = overrideHalfLifeHours,
        defaultWashoutDays = defaultWashoutDays,
    )
}
