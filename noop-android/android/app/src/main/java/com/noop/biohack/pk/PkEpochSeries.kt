package com.noop.biohack.pk

import com.noop.core.CorePk

/**
 * Pure `:app` adapter over Swift `GoosePkSampling.levels` and `GoosePkSampling.historyPeak` (`pk.levels`, ADR-002).
 */
object PkEpochSeries {

    /** The level of [spec] at each of [epochsSec] (ascending), in the compound's display unit. */
    fun levels(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
        mealEpochsSec: List<Long>,
        bodyContext: PkBodyContext? = null,
    ): DoubleArray {
        if (doses.isEmpty() || epochsSec.isEmpty()) return DoubleArray(epochsSec.size)
        for (i in 1 until epochsSec.size) {
            require(epochsSec[i] >= epochsSec[i - 1]) { "epochsSec must be sorted ascending" }
        }
        return CorePk.levels(
            spec = spec,
            doses = doses,
            epochsSec = epochsSec,
            mealEpochsSec = mealEpochsSec,
            bodyContext = bodyContext,
        ).central
    }

    /** The compound's peak over `[startEpochSec, endEpochSec]`, in its display unit. */
    fun historyPeak(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        mealEpochsSec: List<Long>,
        bodyContext: PkBodyContext? = null,
    ): Double {
        if (doses.isEmpty() || endEpochSec < startEpochSec) return 0.0
        return CorePk.levels(
            spec = spec,
            doses = doses,
            epochsSec = LongArray(0),
            mealEpochsSec = mealEpochsSec,
            historyStartEpochSec = startEpochSec,
            historyEndEpochSec = endEpochSec,
            bodyContext = bodyContext,
        ).historyPeak ?: 0.0
    }
}
