package com.noop.biohack.pk

import com.noop.core.CorePk
import java.time.ZoneId

/**
 * Pure `:app` adapter over Swift `PkEngine` via `CorePk` (`pk.*`, ADR-002).
 *
 * Preserves the exact package, object name, and method signatures consumed across `:app` so zero UI or loader imports
 * change while every curve, multi-compound series, biometric overlay, and washout figure is computed by the single
 * Swift owner.
 */
object PkEngine {

    fun evaluateCurve(
        compound: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
        clearBelowThresholdCanonical: Double? =
            compound.clearanceThresholdCanonical ?: compound.bedtimeCautionCanonicalMg,
    ): PkCurveResult {
        require(stepSec > 0L) { "stepSec must be > 0" }
        return CorePk.curve(
            spec = compound,
            doses = doses,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            stepSec = stepSec,
            bodyContext = bodyContext,
            mealEpochsSec = mealEpochsSec,
            clearBelowThresholdCanonical = clearBelowThresholdCanonical ?: CorePk.NO_CLEAR_BELOW,
        )
    }

    fun evaluateMultiCompound24h(
        compoundsWithDoses: List<Pair<PkCompoundSpec, List<PkDoseInput>>>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
    ): PkMultiCompoundChartData {
        require(stepSec > 0L) { "stepSec must be > 0" }
        return CorePk.multiCompound24h(
            compoundsWithDoses = compoundsWithDoses,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            stepSec = stepSec,
            bodyContext = bodyContext,
            mealEpochsSec = mealEpochsSec,
        ).chart
    }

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
