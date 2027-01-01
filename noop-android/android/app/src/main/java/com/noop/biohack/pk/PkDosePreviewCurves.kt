package com.noop.biohack.pk

import com.noop.core.CorePk

/**
 * Pure `:app` adapter for the capture sheet's live preview curves (`DosePreviewModels.compute`), delegating all
 * kinetic evaluation to Swift `CorePk` through [PkPresentationCurves].
 */
object PkDosePreviewCurves {
    /** How many points the live plot draws. */
    const val PLOT_POINTS: Int = 48

    data class Result(
        /** The wearer's existing doses plus the one being logged. */
        val combined: PkCurveResult,
        /** The dose being logged on its own, for the peak marker. */
        val proposedOnly: PkCurveResult.SystemicMassCurve?,
        /** The combined curve resampled to [PLOT_POINTS] + 1 points over the plot window. */
        val combinedPlotPoints: List<Float>,
        /** The existing doses alone, resampled the same way; empty when there are none. */
        val baselinePlotPoints: List<Float>,
        /** The combined curve exactly at bedtime, when bedtime is known and the compound is a mass. */
        val bedtimeCombined: PkCurveResult.SystemicMassCurve?,
        /** The existing doses alone at bedtime, in canonical units. */
        val bedtimePriorCanonical: Double?,
        val saturationBeforePct: Double?,
        val saturationAfterPct: Double?,
        val plotHorizonSec: Long,
        val plotEndSec: Long,
    )

    fun evaluate(
        spec: PkCompoundSpec,
        priorDoses: List<PkDoseInput>,
        proposedDose: PkDoseInput,
        takenAtEpochSec: Long,
        bedtimeEpochSec: Long?,
        bodyContext: PkBodyContext,
        mealEpochsSec: List<Long>,
    ): Result {
        val combinedDoses = priorDoses + proposedDose
        val horizonHours = if ((spec.halfLifeHours ?: 0.0) >= 24.0) 72L else 24L
        val endSec = maxOf(
            takenAtEpochSec + horizonHours * 3_600L,
            bedtimeEpochSec ?: (takenAtEpochSec + 16L * 3_600L),
        )
        val stepSec = if (horizonHours > 24L) 900L else 300L
        val bedOffsetSec = bedtimeEpochSec?.takeIf { it >= takenAtEpochSec }?.let { it - takenAtEpochSec }
            ?: (8L * 3_600L)
        val plotHorizonSec = (bedOffsetSec + 4L * 3_600L).coerceIn(12L * 3_600L, 24L * 3_600L)
        val plotEndSec = takenAtEpochSec + plotHorizonSec

        val projection = CorePk.projectCurve(
            spec,
            combinedDoses,
            takenAtEpochSec,
            endSec,
            stepSec,
            bodyContext,
            mealEpochsSec,
            plotEndEpochSec = plotEndSec,
        )
        val combined = projection.curve

        var proposedOnly: PkCurveResult.SystemicMassCurve? = null
        var combinedPlot: List<Float> = emptyList()
        var baselinePlot: List<Float> = emptyList()
        var bedtimeCombined: PkCurveResult.SystemicMassCurve? = null
        var bedtimePrior: Double? = null
        var saturationBefore: Double? = null
        var saturationAfter: Double? = null

        when (combined) {
            is PkCurveResult.SystemicMassCurve -> {
                proposedOnly = PkPresentationCurves.curve(
                    spec,
                    listOf(proposedDose),
                    takenAtEpochSec,
                    endSec,
                    stepSec,
                    bodyContext,
                    mealEpochsSec,
                ) as? PkCurveResult.SystemicMassCurve
                combinedPlot = projection.plot
                if (priorDoses.isNotEmpty()) {
                    val prior = CorePk.projectCurve(
                        spec,
                        priorDoses,
                        takenAtEpochSec,
                        plotEndSec,
                        stepSec,
                        bodyContext,
                        mealEpochsSec,
                        plotEndEpochSec = plotEndSec,
                    )
                    baselinePlot = prior.plot
                }
                if (bedtimeEpochSec != null && bedtimeEpochSec >= takenAtEpochSec && spec.unitFamily == UnitFamily.MASS) {
                    bedtimeCombined = PkPresentationCurves.curve(
                        spec,
                        combinedDoses,
                        bedtimeEpochSec,
                        bedtimeEpochSec,
                        60L,
                        bodyContext,
                        mealEpochsSec,
                    ) as? PkCurveResult.SystemicMassCurve
                    if (priorDoses.isNotEmpty()) {
                        bedtimePrior = PkPresentationCurves.levelAt(
                            spec,
                            priorDoses,
                            bedtimeEpochSec,
                            bodyContext,
                            mealEpochsSec,
                        )
                    }
                }
            }
            is PkCurveResult.SaturationTimeline -> {
                val startWin = (priorDoses.minOfOrNull { it.takenAtEpochSec } ?: takenAtEpochSec) - 28L * 86_400L
                val before = PkPresentationCurves.curve(
                    spec,
                    priorDoses,
                    startWin,
                    takenAtEpochSec,
                    bodyContext = bodyContext,
                ) as? PkCurveResult.SaturationTimeline
                val after = PkPresentationCurves.curve(
                    spec,
                    combinedDoses,
                    startWin,
                    takenAtEpochSec + 86_400L,
                    bodyContext = bodyContext,
                ) as? PkCurveResult.SaturationTimeline
                saturationBefore = before?.currentSaturationPct ?: 0.0
                saturationAfter = after?.currentSaturationPct ?: combined.currentSaturationPct
            }
            else -> Unit
        }
        return Result(
            combined = combined,
            proposedOnly = proposedOnly,
            combinedPlotPoints = combinedPlot,
            baselinePlotPoints = baselinePlot,
            bedtimeCombined = bedtimeCombined,
            bedtimePriorCanonical = bedtimePrior,
            saturationBeforePct = saturationBefore,
            saturationAfterPct = saturationAfter,
            plotHorizonSec = plotHorizonSec,
            plotEndSec = plotEndSec,
        )
    }
}
