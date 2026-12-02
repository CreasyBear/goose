package com.noop.biohack.pk

import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Clean-room ethanol (alcohol) saturable elimination engine:
 * - Widmark body-water distribution (`r = 0.68` male, `0.55` female, `0.615` unspecified)
 * - Conservative Widmark zero-order clearance (`beta = 0.015 g/dL/h`)
 * - Holford (1987) Michaelis-Menten capacity-limited hepatic ADH clearance
 *   (`Vmax = 8.5 g/h/70 kg`, `Km = 0.009 g/dL`, clearance threshold `0.005 g/dL`)
 * - Non-linear chronological multi-drink state propagation (two simultaneous drinks clear
 *   sequentially, never in parallel like first-order half-life decay)
 * - Conservative `"Cleared by"` timestamp projection using `max(Widmark, Michaelis-Menten)`
 *
 * Ethanol explicitly has NO half-life (`halfLifeHours == null`).
 */
object PkEthanolModel {

    const val US_STANDARD_DRINK_GRAMS: Double = 14.0
    const val DEFAULT_ZERO_ORDER_BETA_GDL_PER_H: Double = 0.015
    const val DEFAULT_HOLFORD_VMAX_G_PER_H_AT_70KG: Double = 8.5
    const val DEFAULT_MICHAELIS_KM_GDL: Double = 0.009
    const val DEFAULT_CLEAR_THRESHOLD_GDL: Double = 0.005

    /** Population fast/slow ADH clearance multipliers (~0.010–0.020 g/dL/h around nominal 0.015). */
    const val FAST_VMAX_MULTIPLIER: Double = 1.33
    const val SLOW_VMAX_MULTIPLIER: Double = 0.67

    const val EPISTEMIC_DISCLAIMER: String =
        "Population estimate — not a sobriety or driving test."

    fun widmarkFactor(sex: String): Double = when (sex.trim().lowercase(Locale.US)) {
        "male", "m", "man" -> 0.68
        "female", "f", "woman" -> 0.55
        else -> 0.615
    }

    /** Widmark body-water distribution volume `Vd = W * r` in liters. */
    fun distributionVolumeLiters(body: PkBodyContext): Double =
        body.weightKg * widmarkFactor(body.sex)

    /** Theoretical zero-time BAC increment `Delta C0 = M_grams / (10 * W * r)` in `g/dL`. */
    fun bolusDeltaBacGdL(ethanolGrams: Double, body: PkBodyContext): Double {
        if (ethanolGrams <= 0.0) return 0.0
        val vdLiters = distributionVolumeLiters(body)
        return ethanolGrams / (10.0 * vdLiters)
    }

    /** Concentration-space maximal ADH elimination velocity `Vmax_C` in `g/dL/h`. */
    fun michaelisVmaxGdLPerHour(
        body: PkBodyContext,
        holfordVmaxGramsPerHourAt70Kg: Double = DEFAULT_HOLFORD_VMAX_G_PER_H_AT_70KG,
    ): Double {
        val vmaxMass = holfordVmaxGramsPerHourAt70Kg * (body.weightKg / 70.0)
        return vmaxMass / (10.0 * distributionVolumeLiters(body))
    }

    /** Zero-order Widmark concentration remaining after [dtHours]. */
    fun zeroOrderConcentrationAfter(
        initialBacGdL: Double,
        dtHours: Double,
        betaGdLPerHour: Double = DEFAULT_ZERO_ORDER_BETA_GDL_PER_H,
    ): Double {
        if (initialBacGdL <= 0.0) return 0.0
        if (dtHours <= 0.0) return initialBacGdL
        return (initialBacGdL - betaGdLPerHour * dtHours).coerceAtLeast(0.0)
    }

    /** Zero-order time in hours to reach `0.0 g/dL` from [initialBacGdL]. */
    fun timeToZeroOrderClearHours(
        initialBacGdL: Double,
        betaGdLPerHour: Double = DEFAULT_ZERO_ORDER_BETA_GDL_PER_H,
    ): Double {
        if (initialBacGdL <= 0.0) return 0.0
        return initialBacGdL / betaGdLPerHour
    }

    /**
     * Exact closed-form integrated Michaelis-Menten time in hours to decline from [initialBacGdL]
     * to [targetBacGdL]: `t = ((C0 - C_th) + Km * ln(C0 / C_th)) / Vmax_C`.
     */
    fun timeToMichaelisMentenTargetHours(
        initialBacGdL: Double,
        targetBacGdL: Double = DEFAULT_CLEAR_THRESHOLD_GDL,
        vmaxGdLPerHour: Double,
        kmGdL: Double = DEFAULT_MICHAELIS_KM_GDL,
    ): Double {
        require(targetBacGdL.isFinite() && targetBacGdL > 0.0) { "targetBacGdL must be finite and > 0" }
        require(vmaxGdLPerHour.isFinite() && vmaxGdLPerHour > 0.0) { "vmaxGdLPerHour must be finite and > 0" }
        require(kmGdL.isFinite() && kmGdL > 0.0) { "kmGdL must be finite and > 0" }
        if (initialBacGdL <= targetBacGdL) return 0.0
        return ((initialBacGdL - targetBacGdL) + kmGdL * ln(initialBacGdL / targetBacGdL)) / vmaxGdLPerHour
    }

    /**
     * Exact Michaelis-Menten concentration `C_MM(t)` after [dtHours] from [initialBacGdL],
     * solved to `< 1e-12` accuracy via monotone bisection on
     * `(C0 - C) + Km * ln(C0 / C) = Vmax_C * dt`.
     */
    fun michaelisMentenConcentrationAfter(
        initialBacGdL: Double,
        dtHours: Double,
        vmaxGdLPerHour: Double,
        kmGdL: Double = DEFAULT_MICHAELIS_KM_GDL,
    ): Double {
        if (initialBacGdL <= 0.0) return 0.0
        if (dtHours <= 0.0) return initialBacGdL
        val target = vmaxGdLPerHour * dtHours
        if (target > initialBacGdL && -(target - initialBacGdL) / kmGdL < -700.0) return 0.0
        val exponent = -target / kmGdL
        // Strict lower bound: C > max(C0 - target, C0 * exp(-target / Km)) for all (C0, Km, Vmax).
        var lo = max(initialBacGdL - target, initialBacGdL * exp(max(-700.0, exponent)))
        var hi = initialBacGdL
        repeat(80) {
            val mid = 0.5 * (lo + hi)
            if (mid <= 0.0) return 0.0
            val lhs = (initialBacGdL - mid) + kmGdL * ln(initialBacGdL / mid)
            if (lhs > target) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return 0.5 * (lo + hi)
    }

    private data class DrinkEventState(
        val epochSec: Long,
        val cZoAfter: Double,
        val cMmAfter: Double,
        val cMmFastAfter: Double,
        val cMmSlowAfter: Double,
    )

    /**
     * Evaluates a full ethanol BAC timeline over `[startEpochSec, endEpochSec]` using sequential
     * non-linear multi-drink state propagation for both Widmark zero-order and Holford
     * Michaelis-Menten kinetics, plus population fast (`1.33x Vmax`) and slow (`0.67x Vmax`)
     * Michaelis-Menten clearance envelope bounds.
     *
     * Projects `clearedByEpochSec` using conservative `max(zeroOrderClearedBy, michaelisMentenClearedBy)`.
     */
    fun evaluateTimeline(
        compoundId: String = "ethanol",
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        body: PkBodyContext = PkBodyContext(),
        model: KineticModel.SaturableEthanol = KineticModel.SaturableEthanol(),
    ): PkCurveResult.EthanolBacCurve {
        require(stepSec > 0L) { "stepSec must be > 0" }
        for (dose in doses) {
            if (!dose.doseUnknown) {
                require(dose.quantity.family == UnitFamily.MASS) {
                    "Unit family mismatch for $compoundId: expected ${UnitFamily.MASS}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
                }
            }
        }
        val hasUnknownDose = doses.any { it.doseUnknown }
        val validDoses = doses
            .filter { !it.doseUnknown && it.takenAtEpochSec <= endEpochSec && it.quantity.toCanonical() > 0.0 }
            .sortedBy { it.takenAtEpochSec }

        if (validDoses.isEmpty() || endEpochSec < startEpochSec) {
            return PkCurveResult.EthanolBacCurve(
                compoundId = compoundId,
                points = emptyList(),
                peakZeroOrderBacGdL = 0.0,
                peakMichaelisMentenBacGdL = 0.0,
                zeroOrderClearedByEpochSec = null,
                michaelisMentenClearedByEpochSec = null,
                clearedByEpochSec = null,
                disclaimer = EPISTEMIC_DISCLAIMER,
                hasUnknownDose = hasUnknownDose,
                clearedByFastEpochSec = null,
                clearedBySlowEpochSec = null,
            )
        }

        val vmaxC = michaelisVmaxGdLPerHour(body, model.holfordVmaxGramsPerHourAt70Kg)
        val vmaxFastC = vmaxC * FAST_VMAX_MULTIPLIER
        val vmaxSlowC = vmaxC * SLOW_VMAX_MULTIPLIER
        val states = mutableListOf<DrinkEventState>()
        var currentZo = 0.0
        var currentMm = 0.0
        var currentMmFast = 0.0
        var currentMmSlow = 0.0
        var prevEpoch = validDoses.first().takenAtEpochSec

        for (dose in validDoses) {
            val dtHours = (dose.takenAtEpochSec - prevEpoch) / 3600.0
            if (dtHours > 0.0) {
                currentZo = zeroOrderConcentrationAfter(currentZo, dtHours, model.zeroOrderBetaGdLPerHour)
                currentMm = michaelisMentenConcentrationAfter(currentMm, dtHours, vmaxC, model.michaelisKmGdL)
                currentMmFast = michaelisMentenConcentrationAfter(currentMmFast, dtHours, vmaxFastC, model.michaelisKmGdL)
                currentMmSlow = michaelisMentenConcentrationAfter(currentMmSlow, dtHours, vmaxSlowC, model.michaelisKmGdL)
            }
            val ethanolGrams = dose.quantity.convertTo(DoseUnit.G).amount
            val deltaC = bolusDeltaBacGdL(ethanolGrams, body)
            currentZo += deltaC
            currentMm += deltaC
            currentMmFast += deltaC
            currentMmSlow += deltaC
            prevEpoch = dose.takenAtEpochSec
            states.add(
                DrinkEventState(
                    epochSec = dose.takenAtEpochSec,
                    cZoAfter = currentZo,
                    cMmAfter = currentMm,
                    cMmFastAfter = currentMmFast,
                    cMmSlowAfter = currentMmSlow,
                ),
            )
        }

        fun sampleAt(epochSec: Long): EthanolSamplePoint {
            // Find the latest event state with state.epochSec <= epochSec.
            var idx = -1
            for (i in states.indices) {
                if (states[i].epochSec <= epochSec) idx = i else break
            }
            if (idx < 0) {
                return EthanolSamplePoint(
                    epochSec = epochSec,
                    zeroOrderGdL = 0.0,
                    michaelisMentenGdL = 0.0,
                    mmLowGdL = 0.0,
                    mmHighGdL = 0.0,
                )
            }
            val st = states[idx]
            val dtHours = (epochSec - st.epochSec) / 3600.0
            val zo = zeroOrderConcentrationAfter(st.cZoAfter, dtHours, model.zeroOrderBetaGdLPerHour)
            val mm = michaelisMentenConcentrationAfter(st.cMmAfter, dtHours, vmaxC, model.michaelisKmGdL)
            val mmFast = michaelisMentenConcentrationAfter(st.cMmFastAfter, dtHours, vmaxFastC, model.michaelisKmGdL)
            val mmSlow = michaelisMentenConcentrationAfter(st.cMmSlowAfter, dtHours, vmaxSlowC, model.michaelisKmGdL)
            return EthanolSamplePoint(
                epochSec = epochSec,
                zeroOrderGdL = zo,
                michaelisMentenGdL = mm,
                mmLowGdL = minOf(mmFast, mm, mmSlow),
                mmHighGdL = maxOf(mmFast, mm, mmSlow),
            )
        }

        val points = mutableListOf<EthanolSamplePoint>()
        var peakZo = 0.0
        var peakMm = 0.0
        var t = startEpochSec
        while (t <= endEpochSec) {
            val pt = sampleAt(t)
            if (pt.zeroOrderGdL > peakZo) peakZo = pt.zeroOrderGdL
            if (pt.michaelisMentenGdL > peakMm) peakMm = pt.michaelisMentenGdL
            points.add(pt)
            t += stepSec
        }
        if (points.lastOrNull()?.epochSec != endEpochSec) {
            val pt = sampleAt(endEpochSec)
            if (pt.zeroOrderGdL > peakZo) peakZo = pt.zeroOrderGdL
            if (pt.michaelisMentenGdL > peakMm) peakMm = pt.michaelisMentenGdL
            points.add(pt)
        }

        // Also capture exact drink-event peaks within the window even if they fall between grid samples.
        for (st in states) {
            if (st.epochSec in startEpochSec..endEpochSec) {
                if (st.cZoAfter > peakZo) peakZo = st.cZoAfter
                if (st.cMmAfter > peakMm) peakMm = st.cMmAfter
            }
        }

        val lastState = states.last()
        val zoClearHours = timeToZeroOrderClearHours(lastState.cZoAfter, model.zeroOrderBetaGdLPerHour)
        val mmClearHours = timeToMichaelisMentenTargetHours(
            initialBacGdL = lastState.cMmAfter,
            targetBacGdL = model.clearThresholdGdL,
            vmaxGdLPerHour = vmaxC,
            kmGdL = model.michaelisKmGdL,
        )
        val mmFastClearHours = timeToMichaelisMentenTargetHours(
            initialBacGdL = lastState.cMmFastAfter,
            targetBacGdL = model.clearThresholdGdL,
            vmaxGdLPerHour = vmaxFastC,
            kmGdL = model.michaelisKmGdL,
        )
        val mmSlowClearHours = timeToMichaelisMentenTargetHours(
            initialBacGdL = lastState.cMmSlowAfter,
            targetBacGdL = model.clearThresholdGdL,
            vmaxGdLPerHour = vmaxSlowC,
            kmGdL = model.michaelisKmGdL,
        )
        val zoClearedEpoch = lastState.epochSec + (zoClearHours * 3600.0).roundToLong()
        val mmClearedEpoch = lastState.epochSec + (mmClearHours * 3600.0).roundToLong()
        val mmFastClearedEpoch = lastState.epochSec + (mmFastClearHours * 3600.0).roundToLong()
        val mmSlowClearedEpoch = lastState.epochSec + (mmSlowClearHours * 3600.0).roundToLong()
        val conservativeClearedEpoch = max(zoClearedEpoch, mmClearedEpoch)

        return PkCurveResult.EthanolBacCurve(
            compoundId = compoundId,
            points = points,
            peakZeroOrderBacGdL = peakZo,
            peakMichaelisMentenBacGdL = peakMm,
            zeroOrderClearedByEpochSec = zoClearedEpoch,
            michaelisMentenClearedByEpochSec = mmClearedEpoch,
            clearedByEpochSec = conservativeClearedEpoch,
            disclaimer = EPISTEMIC_DISCLAIMER,
            hasUnknownDose = hasUnknownDose,
            clearedByFastEpochSec = mmFastClearedEpoch,
            clearedBySlowEpochSec = mmSlowClearedEpoch,
        )
    }
}
