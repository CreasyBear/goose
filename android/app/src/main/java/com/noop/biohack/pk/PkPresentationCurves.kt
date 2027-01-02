package com.noop.biohack.pk

import com.noop.core.CorePk

/**
 * Presentation-layer pure `:app` adapters delegating directly to Swift `CorePk` (`pk.*`, ADR-002).
 *
 * Keeps exact package and names so no file under `com/noop/ui/` changes an import.
 */
object PkPresentationCurves {

    /** How far back a window must look so a depot compound never cold-starts: `max(45 d, 6 · t-half)`. */
    fun recommendedLookbackSec(maxHalfLifeHours: Double): Long =
        PkSteadyState.recommendedLookbackSec(maxHalfLifeHours)

    /** One compound's curve over a window, evaluated by Swift `PkEngine.evaluateCurve` (`pk.curve`). */
    fun curve(
        compound: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 300L,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
    ): PkCurveResult = PkEngine.evaluateCurve(
        compound = compound,
        doses = doses,
        startEpochSec = startEpochSec,
        endEpochSec = endEpochSec,
        stepSec = stepSec,
        bodyContext = bodyContext,
        mealEpochsSec = mealEpochsSec,
    )

    /** The compound's level in canonical units at one instant; `null` where it has no systemic-mass curve. */
    fun levelAt(
        compound: PkCompoundSpec,
        doses: List<PkDoseInput>,
        epochSec: Long,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
    ): Double? {
        val result = CorePk.projectCurve(
            window = epochSec..epochSec,
            spec = compound,
            doses = doses,
            startEpochSec = epochSec,
            endEpochSec = epochSec,
            stepSec = 60L,
            bodyContext = bodyContext,
            mealEpochsSec = mealEpochsSec,
            clearBelowThresholdCanonical = CorePk.NO_CLEAR_BELOW,
        )
        if (result.window == null) return null
        return (result.curve as? PkCurveResult.SystemicMassCurve)?.points?.firstOrNull()?.centralCanonical
            ?.takeIf { it.isFinite() }
    }
}

/** The steady-state projection a Substances overlay draws (`pk.steadyState`). */
object PkSteadyStateView {
    fun evaluate(
        doseCanonical: Double,
        bioavailability: Double,
        halfLifeHours: Double,
        timeToPeakHours: Double,
        intervalHours: Double,
        currentCentralCanonical: Double? = null,
    ): SteadyStateSummary = PkSteadyState.evaluateSteadyState(
        doseCanonical = doseCanonical,
        bioavailability = bioavailability,
        halfLifeHours = halfLifeHours,
        timeToPeakHours = timeToPeakHours,
        intervalHours = intervalHours,
        currentCentralCanonical = currentCentralCanonical,
    )
}

/** The N-of-1 protocol advice the Lab screen shows (`pk.trialProtocolAdvice`). */
object PkTrialProtocolAdvice {
    fun advise(
        compoundId: String,
        customSpec: PkCompoundSpec?,
        overrideHalfLifeHours: Double?,
        defaultWashoutDays: Int,
    ): PkTrialAdvice = CorePk.trialProtocolAdvice(
        compoundId = compoundId,
        customSpec = customSpec,
        overrideHalfLifeHours = overrideHalfLifeHours,
        defaultWashoutDays = defaultWashoutDays,
    )
}

/**
 * Caffeine on board at an instant, from the doses of the 72 hours before it (`pk.caffeineOnBoard`).
 */
object PkCaffeineOnBoard {
    /** `CAFFEINE_LOOKBACK_SEC`: how far back a dose still shows up in the number. */
    const val LOOKBACK_SEC: Long = 72L * 3_600L

    /**
     * The caffeine the wearer's own settings resolve to, out of the compounds a snapshot already resolved (their
     * half-life override applied). The catalog entry only where the snapshot has none.
     */
    fun specIn(resolved: List<PkCompoundSpec>): PkCompoundSpec =
        resolved.firstOrNull { it.id == ClinicalCatalog.CAFFEINE.id } ?: ClinicalCatalog.CAFFEINE

    fun atEpochMg(
        doses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        evalEpochSec: Long,
        spec: PkCompoundSpec,
    ): Double = CorePk.caffeineOnBoardMg(
        spec = spec,
        doses = doses.distinctBy { it.id },
        mealEpochsSec = mealEpochsSec,
        atEpochSec = evalEpochSec,
    ).coerceAtLeast(0.0)
}
