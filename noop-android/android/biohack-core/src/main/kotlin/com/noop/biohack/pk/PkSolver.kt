package com.noop.biohack.pk

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

enum class KaRegime {
    INSTANTANEOUS_IV,
    NORMAL_ABSORPTION,
    SINGULAR_LHOPITAL,
    FLIP_FLOP,
}

data class KaSolveResult(
    val kaPerHour: Double,
    val kePerHour: Double,
    val iterations: Int,
    val regime: KaRegime,
)

/**
 * Clean-room textbook 1-compartment pharmacokinetics solvers:
 * - Safeguarded log-ratio Newton-Bisection solver for `ka` from `(Tmax, t½)`
 * - Exact Bateman oral / SC depot systemic `A_central(t)`, `A_depot(t)`, and `A_total(t)`
 *   with L'Hôpital singular guard (`|ka - ke| < 1e-6`)
 * - Bimodal release (immediate Bateman + delayed zero-order sustained infusion)
 * - Fed-vs-fasted absorption lag resolver (conserving total AUC `D * F / ke`)
 * - Linear multi-dose superposition and threshold clearance time finder
 */
object PkSolver {

    val LN_2: Double = ln(2.0)

    /** Guard threshold below which Bateman switches to exact L'Hôpital limit (`ka -> ke`). */
    const val LHOPITAL_EPSILON: Double = 1e-6

    /** Fed-state meal proximity window: `[takenAt - 2h, takenAt + 30m]`. */
    const val FED_LOOKBACK_BEFORE_DOSE_SEC: Long = 7_200L
    const val FED_LOOKAHEAD_AFTER_DOSE_SEC: Long = 1_800L

    private const val SOLVER_TOL: Double = 1e-14
    private const val SINGULAR_ALPHA_TOL: Double = 1e-9
    private const val MAX_SOLVER_ITERATIONS: Int = 64

    fun eliminationRateKe(halfLifeHours: Double): Double {
        require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be finite and > 0" }
        return LN_2 / halfLifeHours
    }

    /**
     * Solves the exact transcendental peak-time equation `Tmax = ln(ka / ke) / (ka - ke)`
     * in log-ratio space `u = ln(ka / ke)` via safeguarded Newton-Bisection on the strictly
     * decreasing smooth function `g(u) = u / (e^u - 1) = ke * Tmax`.
     *
     * Handles all four kinetic regimes:
     * - `Tmax == 0`: instantaneous IV bolus (`ka = +Infinity`)
     * - `0 < alpha < 1`: normal absorption (`ka > ke`)
     * - `|alpha - 1| <= 1e-9`: singular limit (`ka == ke`, triggers L'Hôpital branch)
     * - `alpha > 1`: flip-flop kinetics (`0 < ka < ke`)
     */
    fun solveAbsorptionRateKa(
        timeToPeakHours: Double,
        halfLifeHours: Double,
    ): KaSolveResult {
        require(timeToPeakHours.isFinite() && timeToPeakHours >= 0.0) {
            "timeToPeakHours must be finite and >= 0"
        }
        val ke = eliminationRateKe(halfLifeHours)
        if (timeToPeakHours == 0.0) {
            return KaSolveResult(
                kaPerHour = Double.POSITIVE_INFINITY,
                kePerHour = ke,
                iterations = 0,
                regime = KaRegime.INSTANTANEOUS_IV,
            )
        }

        val alpha = ke * timeToPeakHours
        if (abs(alpha - 1.0) <= SINGULAR_ALPHA_TOL) {
            return KaSolveResult(
                kaPerHour = ke,
                kePerHour = ke,
                iterations = 0,
                regime = KaRegime.SINGULAR_LHOPITAL,
            )
        }

        val regime = if (alpha < 1.0) KaRegime.NORMAL_ABSORPTION else KaRegime.FLIP_FLOP
        var uLo: Double
        var uHi: Double
        var u: Double

        if (alpha < 1.0) {
            u = if (alpha > 0.5) {
                2.0 * (1.0 - alpha)
            } else {
                val l = -ln(alpha)
                max(1e-3, l + ln(max(1.0, l)))
            }
            uLo = 0.0
            uHi = max(50.0, 4.0 * u)
            while (evalG(uHi) > alpha && uHi < 700.0) {
                uHi *= 2.0
            }
        } else {
            u = if (alpha < 2.0) {
                -2.0 * (alpha - 1.0)
            } else {
                -alpha
            }
            uHi = 0.0
            uLo = min(-50.0, 4.0 * u)
            while (evalG(uLo) < alpha && uLo > -700.0) {
                uLo *= 2.0
            }
        }

        val residualTol = SOLVER_TOL * min(1.0, alpha)
        var iterations = 0
        for (iter in 1..MAX_SOLVER_ITERATIONS) {
            iterations = iter
            val fu = evalG(u) - alpha
            if (fu > 0.0) {
                uLo = u
            } else {
                uHi = u
            }
            if (abs(fu) < residualTol) break

            val dfu = evalGPrime(u)
            val candidate = if (dfu.isFinite() && abs(dfu) > 1e-30) {
                u - fu / dfu
            } else {
                Double.NaN
            }

            val uNext = if (candidate.isFinite() && candidate > uLo && candidate < uHi) {
                candidate
            } else {
                0.5 * (uLo + uHi)
            }

            val step = abs(uNext - u)
            u = uNext
            if (step < SOLVER_TOL) break
        }

        val ka = ke * exp(u)
        return KaSolveResult(
            kaPerHour = ka,
            kePerHour = ke,
            iterations = iterations,
            regime = regime,
        )
    }

    /** Overflow- and cancellation-safe evaluation of `g(u) = u / (e^u - 1)`. */
    internal fun evalG(u: Double): Double {
        if (abs(u) < 1e-4) {
            val u2 = u * u
            return 1.0 - 0.5 * u + u2 / 12.0 - (u2 * u2) / 720.0
        }
        return if (u > 0.0) {
            val eNeg = exp(-u)
            (u * eNeg) / (-expm1(-u))
        } else {
            u / expm1(u)
        }
    }

    /** Overflow- and cancellation-safe derivative `g'(u) = ((e^u - 1) - u * e^u) / (e^u - 1)^2`. */
    internal fun evalGPrime(u: Double): Double {
        if (abs(u) < 1e-4) {
            val u2 = u * u
            return -0.5 + u / 6.0 - (u * u2) / 180.0
        }
        return if (u > 0.0) {
            val eNeg = exp(-u)
            val oneMinusENeg = -expm1(-u)
            (eNeg * (oneMinusENeg - u)) / (oneMinusENeg * oneMinusENeg)
        } else {
            val ePos = exp(u)
            val denom = expm1(u)
            (denom - u * ePos) / (denom * denom)
        }
    }

    /** Cancellation-free evaluation of `(1 - e^-d) / d` for `d >= 0`, exact as `d -> 0`. */
    private fun expm1OverX(d: Double): Double = if (d < 1e-4) {
        1.0 - 0.5 * d + (d * d) / 6.0 - (d * d * d) / 24.0
    } else {
        (-expm1(-d)) / d
    }

    /**
     * Exact central/systemic compartment bioavailable amount `A_central(t)`.
     * Uses the cancellation-free factored `expm1` form across the entire `(ka, ke)` plane,
     * smoothly matching the exact L'Hôpital limit `D * F * k * t_e * e^(-k * t_e)` at `ka == ke`
     * with zero seam discontinuity and full overflow/underflow safety in flip-flop regimes.
     */
    fun batemanCentral(
        doseCanonical: Double,
        bioavailability: Double,
        kaPerHour: Double,
        kePerHour: Double,
        elapsedHours: Double,
        lagHours: Double = 0.0,
    ): Double {
        if (doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0) return 0.0
        val te = elapsedHours - lagHours
        val df = doseCanonical * bioavailability
        if (kaPerHour.isInfinite()) {
            return if (te < 0.0) 0.0 else df * exp(-kePerHour * te)
        }
        if (te <= 0.0) return 0.0
        val kMin = min(kaPerHour, kePerHour)
        val d = abs(kaPerHour - kePerHour) * te
        val value = df * kaPerHour * te * exp(-kMin * te) * expm1OverX(d)
        return value.coerceAtLeast(0.0)
    }

    /** Unabsorbed bioavailable amount remaining in the GI or SC depot `A_depot(t)`. */
    fun batemanDepot(
        doseCanonical: Double,
        bioavailability: Double,
        kaPerHour: Double,
        elapsedHours: Double,
        lagHours: Double = 0.0,
    ): Double {
        if (doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0) return 0.0
        val te = elapsedHours - lagHours
        val df = doseCanonical * bioavailability
        if (kaPerHour.isInfinite()) {
            return if (te < 0.0) df else 0.0
        }
        if (te <= 0.0) return df
        return (df * exp(-kaPerHour * te)).coerceAtLeast(0.0)
    }

    /**
     * Exact total bioavailable body burden `A_total(t) = A_depot(t) + A_central(t)`.
     * Composed directly from non-negative `batemanDepot` and cancellation-free `batemanCentral`
     * so mass conservation `depot + central == total` holds to machine precision with zero seam step.
     */
    fun batemanTotal(
        doseCanonical: Double,
        bioavailability: Double,
        kaPerHour: Double,
        kePerHour: Double,
        elapsedHours: Double,
        lagHours: Double = 0.0,
    ): Double {
        if (doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0) return 0.0
        val te = elapsedHours - lagHours
        val df = doseCanonical * bioavailability
        if (kaPerHour.isInfinite()) {
            return if (te < 0.0) df else df * exp(-kePerHour * te)
        }
        if (te <= 0.0) return df
        val depot = (df * exp(-kaPerHour * te)).coerceAtLeast(0.0)
        val central = batemanCentral(doseCanonical, bioavailability, kaPerHour, kePerHour, elapsedHours, lagHours)
        return (depot + central).coerceAtLeast(0.0)
    }

    /**
     * Bimodal release central systemic amount: immediate Bateman fraction (`f_IR`) plus
     * delayed zero-order sustained infusion (`f_ER`) over `[erLagHours, erLagHours + erDurationHours]`.
     */
    fun bimodalCentral(
        doseCanonical: Double,
        model: KineticModel.BimodalRelease,
        elapsedHours: Double,
    ): Double {
        if (doseCanonical <= 0.0 || elapsedHours < 0.0) return 0.0
        val ke = eliminationRateKe(model.halfLifeHours)
        val irKa = solveAbsorptionRateKa(model.irTimeToPeakHours, model.halfLifeHours).kaPerHour
        val irCentral = batemanCentral(
            doseCanonical = doseCanonical * model.immediateFraction,
            bioavailability = model.bioavailability,
            kaPerHour = irKa,
            kePerHour = ke,
            elapsedHours = elapsedHours,
        )
        val erCentral = zeroOrderInfusionCentral(
            bioavailableAmount = doseCanonical * model.bioavailability * model.extendedFraction,
            kePerHour = ke,
            lagHours = model.erLagHours,
            durationHours = model.erDurationHours,
            elapsedHours = elapsedHours,
        )
        return (irCentral + erCentral).coerceAtLeast(0.0)
    }

    /**
     * Exact total bioavailable remaining for a bimodal release formulation:
     * IR depot + IR central + unreleased ER matrix + ER central.
     */
    fun bimodalTotal(
        doseCanonical: Double,
        model: KineticModel.BimodalRelease,
        elapsedHours: Double,
    ): Double {
        if (doseCanonical <= 0.0 || elapsedHours < 0.0) return 0.0
        val ke = eliminationRateKe(model.halfLifeHours)
        val irKa = solveAbsorptionRateKa(model.irTimeToPeakHours, model.halfLifeHours).kaPerHour
        val irTotal = batemanTotal(
            doseCanonical = doseCanonical * model.immediateFraction,
            bioavailability = model.bioavailability,
            kaPerHour = irKa,
            kePerHour = ke,
            elapsedHours = elapsedHours,
        )
        val erBio = doseCanonical * model.bioavailability * model.extendedFraction
        val erUnreleased = when {
            elapsedHours <= model.erLagHours -> erBio
            elapsedHours >= model.erLagHours + model.erDurationHours -> 0.0
            else -> erBio * (1.0 - (elapsedHours - model.erLagHours) / model.erDurationHours)
        }
        val erCentral = zeroOrderInfusionCentral(
            bioavailableAmount = erBio,
            kePerHour = ke,
            lagHours = model.erLagHours,
            durationHours = model.erDurationHours,
            elapsedHours = elapsedHours,
        )
        return (irTotal + erUnreleased + erCentral).coerceAtLeast(0.0)
    }

    private fun zeroOrderInfusionCentral(
        bioavailableAmount: Double,
        kePerHour: Double,
        lagHours: Double,
        durationHours: Double,
        elapsedHours: Double,
    ): Double {
        if (bioavailableAmount <= 0.0 || elapsedHours <= lagHours) return 0.0
        val r0 = bioavailableAmount / durationHours
        val endInfusion = lagHours + durationHours
        return if (elapsedHours <= endInfusion) {
            (r0 / kePerHour) * (1.0 - exp(-kePerHour * (elapsedHours - lagHours)))
        } else {
            (r0 / kePerHour) * (1.0 - exp(-kePerHour * durationHours)) * exp(-kePerHour * (elapsedHours - endInfusion))
        }
    }

    internal fun sortMealEpochs(mealEpochsSec: List<Long>): LongArray =
        if (mealEpochsSec.isEmpty()) LongArray(0) else mealEpochsSec.toLongArray().also { it.sort() }

    /**
     * Determines whether a dose was taken in the fed state given explicit [FedState] or
     * proximity to any logged meal timestamp in `[takenAt - 2h, takenAt + 30m]`.
     */
    fun isDoseFed(
        dose: PkDoseInput,
        mealEpochsSec: List<Long>,
    ): Boolean = when (dose.fedState) {
        FedState.FED -> true
        FedState.FASTED -> false
        FedState.AUTO -> mealEpochsSec.any { mealSec ->
            mealSec in (dose.takenAtEpochSec - FED_LOOKBACK_BEFORE_DOSE_SEC)..(dose.takenAtEpochSec + FED_LOOKAHEAD_AFTER_DOSE_SEC)
        }
    }

    internal fun isDoseFedSorted(
        dose: PkDoseInput,
        sortedMealEpochsSec: LongArray,
    ): Boolean = when (dose.fedState) {
        FedState.FED -> true
        FedState.FASTED -> false
        FedState.AUTO -> if (sortedMealEpochsSec.isEmpty()) {
            false
        } else {
            val lo = dose.takenAtEpochSec - FED_LOOKBACK_BEFORE_DOSE_SEC
            val hi = dose.takenAtEpochSec + FED_LOOKAHEAD_AFTER_DOSE_SEC
            val idx = sortedMealEpochsSec.binarySearch(lo)
            val insert = if (idx >= 0) idx else -idx - 1
            insert < sortedMealEpochsSec.size && sortedMealEpochsSec[insert] <= hi
        }
    }

    internal data class ResolvedDoseKinetics(
        val dose: PkDoseInput,
        val doseCanonical: Double,
        val halfLifeHours: Double,
        val kePerHour: Double,
        val kaPerHour: Double,
        val bioavailability: Double,
        val lagHours: Double,
        val bimodal: KineticModel.BimodalRelease?,
    )

    internal fun resolveDoseKinetics(
        compound: PkCompoundSpec,
        dose: PkDoseInput,
        mealEpochsSec: List<Long>,
        forcedHalfLifeHours: Double? = null,
    ): ResolvedDoseKinetics? = resolveDoseKineticsWithPredicate(
        compound = compound,
        dose = dose,
        forcedHalfLifeHours = forcedHalfLifeHours,
        isFed = { isDoseFed(dose, mealEpochsSec) },
    )

    internal fun resolveDoseKinetics(
        compound: PkCompoundSpec,
        dose: PkDoseInput,
        sortedMealEpochsSec: LongArray,
        forcedHalfLifeHours: Double? = null,
    ): ResolvedDoseKinetics? = resolveDoseKineticsWithPredicate(
        compound = compound,
        dose = dose,
        forcedHalfLifeHours = forcedHalfLifeHours,
        isFed = { isDoseFedSorted(dose, sortedMealEpochsSec) },
    )

    private inline fun resolveDoseKineticsWithPredicate(
        compound: PkCompoundSpec,
        dose: PkDoseInput,
        forcedHalfLifeHours: Double?,
        isFed: () -> Boolean,
    ): ResolvedDoseKinetics? {
        if (forcedHalfLifeHours != null) {
            require(forcedHalfLifeHours.isFinite() && forcedHalfLifeHours > 0.0) {
                "forcedHalfLifeHours must be finite and > 0"
            }
        }
        if (dose.doseUnknown) return null
        require(dose.quantity.family == compound.unitFamily) {
            "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
        }
        val canonical = dose.quantity.toCanonical()
        if (canonical <= 0.0) return null

        return when (val m = compound.model) {
            is KineticModel.Bateman1Comp -> {
                val effectiveHalfLife = forcedHalfLifeHours ?: dose.overrideHalfLifeHours ?: m.halfLifeHours
                val fedActive = m.fedEffect != null && isFed()
                val effectiveTmax = if (dose.route == Route.IV_BOLUS) {
                    0.0
                } else if (fedActive) {
                    m.timeToPeakHours * m.fedEffect!!.tmaxMultiplier
                } else {
                    m.timeToPeakHours
                }
                val lagHours = if (dose.route == Route.IV_BOLUS || !fedActive) 0.0 else m.fedEffect!!.lagHours
                val solved = solveAbsorptionRateKa(effectiveTmax, effectiveHalfLife)
                ResolvedDoseKinetics(
                    dose = dose,
                    doseCanonical = canonical,
                    halfLifeHours = effectiveHalfLife,
                    kePerHour = solved.kePerHour,
                    kaPerHour = solved.kaPerHour,
                    bioavailability = m.bioavailability,
                    lagHours = lagHours,
                    bimodal = null,
                )
            }
            is KineticModel.BimodalRelease -> {
                val effectiveHalfLife = forcedHalfLifeHours ?: dose.overrideHalfLifeHours ?: m.halfLifeHours
                val effectiveModel = if (effectiveHalfLife == m.halfLifeHours) m else m.copy(halfLifeHours = effectiveHalfLife)
                val ke = eliminationRateKe(effectiveHalfLife)
                val ka = solveAbsorptionRateKa(effectiveModel.irTimeToPeakHours, effectiveHalfLife).kaPerHour
                ResolvedDoseKinetics(
                    dose = dose,
                    doseCanonical = canonical,
                    halfLifeHours = effectiveHalfLife,
                    kePerHour = ke,
                    kaPerHour = ka,
                    bioavailability = effectiveModel.bioavailability,
                    lagHours = 0.0,
                    bimodal = effectiveModel,
                )
            }
            else -> null
        }
    }

    /** Evaluates linear superposition `(A_central, A_total)` at [evalEpochSec]. */
    internal fun evaluateSuperpositionAt(
        resolvedDoses: List<ResolvedDoseKinetics>,
        evalEpochSec: Long,
    ): Pair<Double, Double> {
        var sumCentral = 0.0
        var sumTotal = 0.0
        for (rd in resolvedDoses) {
            if (evalEpochSec < rd.dose.takenAtEpochSec) continue
            val elapsedHours = (evalEpochSec - rd.dose.takenAtEpochSec) / 3600.0
            if (rd.bimodal != null) {
                sumCentral += bimodalCentral(rd.doseCanonical, rd.bimodal, elapsedHours)
                sumTotal += bimodalTotal(rd.doseCanonical, rd.bimodal, elapsedHours)
            } else {
                sumCentral += batemanCentral(
                    doseCanonical = rd.doseCanonical,
                    bioavailability = rd.bioavailability,
                    kaPerHour = rd.kaPerHour,
                    kePerHour = rd.kePerHour,
                    elapsedHours = elapsedHours,
                    lagHours = rd.lagHours,
                )
                sumTotal += batemanTotal(
                    doseCanonical = rd.doseCanonical,
                    bioavailability = rd.bioavailability,
                    kaPerHour = rd.kaPerHour,
                    kePerHour = rd.kePerHour,
                    elapsedHours = elapsedHours,
                    lagHours = rd.lagHours,
                )
            }
        }
        return sumCentral to sumTotal
    }

    private data class RateKey(val kaBits: Long, val keBits: Long)

    private class TailBucket(
        val ka: Double,
        val ke: Double,
        var depot: Double = 0.0,
        var central: Double = 0.0,
    ) {
        fun advance(dtHours: Double) {
            if (dtHours <= 0.0) return
            if (ka.isInfinite()) {
                central = (central * exp(-ke * dtHours)).coerceAtLeast(0.0)
                depot = 0.0
            } else {
                val kMin = min(ka, ke)
                val d = abs(ka - ke) * dtHours
                val transfer = depot * ka * dtHours * exp(-kMin * dtHours) * expm1OverX(d)
                central = (central * exp(-ke * dtHours) + transfer).coerceAtLeast(0.0)
                depot = (depot * exp(-ka * dtHours)).coerceAtLeast(0.0)
            }
        }
    }

    private class ScheduledDoseEntry(
        val rd: ResolvedDoseKinetics,
        val startSec: Long,
        val tailSec: Long,
    )

    private fun foldDoseIntoTailBucket(
        rd: ResolvedDoseKinetics,
        evalEpochSec: Long,
        bucketsMap: HashMap<RateKey, TailBucket>,
        bucketsList: ArrayList<TailBucket>,
    ) {
        val elapsedHours = (evalEpochSec - rd.dose.takenAtEpochSec) / 3600.0
        val addDepot: Double
        val addCentral: Double
        if (rd.bimodal != null) {
            addDepot = batemanDepot(
                doseCanonical = rd.doseCanonical * rd.bimodal.immediateFraction,
                bioavailability = rd.bimodal.bioavailability,
                kaPerHour = rd.kaPerHour,
                elapsedHours = elapsedHours,
            )
            addCentral = bimodalCentral(rd.doseCanonical, rd.bimodal, elapsedHours)
        } else {
            addDepot = batemanDepot(
                doseCanonical = rd.doseCanonical,
                bioavailability = rd.bioavailability,
                kaPerHour = rd.kaPerHour,
                elapsedHours = elapsedHours,
                lagHours = rd.lagHours,
            )
            addCentral = batemanCentral(
                doseCanonical = rd.doseCanonical,
                bioavailability = rd.bioavailability,
                kaPerHour = rd.kaPerHour,
                kePerHour = rd.kePerHour,
                elapsedHours = elapsedHours,
                lagHours = rd.lagHours,
            )
        }
        val key = RateKey(rd.kaPerHour.toRawBits(), rd.kePerHour.toRawBits())
        val bucket = bucketsMap.getOrPut(key) {
            TailBucket(rd.kaPerHour, rd.kePerHour).also { bucketsList.add(it) }
        }
        bucket.depot += addDepot
        bucket.central += addCentral
    }

    /**
     * Evaluates linear superposition `(centralArray, totalArray)` across a non-decreasing
     * sequence of timestamps [sortedEvalEpochsSec] in `O(M + N log N)` time via exact 2D
     * `(ka, ke)` ODE state propagation once each dose exits its lag / ER infusion window.
     */
    internal fun evaluateSuperpositionSeries(
        resolvedDoses: List<ResolvedDoseKinetics>,
        sortedEvalEpochsSec: LongArray,
    ): Pair<DoubleArray, DoubleArray> {
        val m = sortedEvalEpochsSec.size
        for (i in 1 until m) {
            require(sortedEvalEpochsSec[i] >= sortedEvalEpochsSec[i - 1]) {
                "timestamps must be sorted non-decreasing at index $i"
            }
        }
        val centralOut = DoubleArray(m)
        val totalOut = DoubleArray(m)
        if (m == 0 || resolvedDoses.isEmpty()) return centralOut to totalOut

        val entries = ArrayList<ScheduledDoseEntry>(resolvedDoses.size)
        for (rd in resolvedDoses) {
            val startSec = rd.dose.takenAtEpochSec
            val tailSec = if (rd.bimodal != null) {
                val endH = max(0.0, rd.bimodal.erLagHours + rd.bimodal.erDurationHours)
                if (endH <= 0.0) startSec else startSec + kotlin.math.ceil(endH * 3600.0).toLong().coerceAtLeast(0L) + 1L
            } else {
                if (rd.lagHours <= 0.0) startSec else startSec + kotlin.math.ceil(rd.lagHours * 3600.0).toLong().coerceAtLeast(0L) + 1L
            }
            entries.add(ScheduledDoseEntry(rd, startSec, tailSec))
        }
        entries.sortBy { it.startSec }

        val bucketsMap = HashMap<RateKey, TailBucket>(4)
        val bucketsList = ArrayList<TailBucket>(4)
        val transientActive = ArrayList<ScheduledDoseEntry>(8)
        var pStart = 0
        val n = entries.size
        var prevT = sortedEvalEpochsSec[0]

        for (i in 0 until m) {
            val t = sortedEvalEpochsSec[i]
            if (i > 0 && t > prevT) {
                val dtHours = (t - prevT) / 3600.0
                for (bIdx in 0 until bucketsList.size) {
                    bucketsList[bIdx].advance(dtHours)
                }
            }
            prevT = t

            var k = 0
            while (k < transientActive.size) {
                val entry = transientActive[k]
                if (entry.tailSec <= t) {
                    foldDoseIntoTailBucket(entry.rd, t, bucketsMap, bucketsList)
                    transientActive.removeAt(k)
                } else {
                    k++
                }
            }

            while (pStart < n && entries[pStart].startSec <= t) {
                val entry = entries[pStart]
                if (entry.tailSec <= t) {
                    foldDoseIntoTailBucket(entry.rd, t, bucketsMap, bucketsList)
                } else {
                    transientActive.add(entry)
                }
                pStart++
            }

            var sumCentral = 0.0
            var sumTotal = 0.0
            for (bIdx in 0 until bucketsList.size) {
                val b = bucketsList[bIdx]
                sumCentral += b.central
                sumTotal += b.depot + b.central
            }
            for (tIdx in 0 until transientActive.size) {
                val rd = transientActive[tIdx].rd
                val elapsedHours = (t - rd.dose.takenAtEpochSec) / 3600.0
                if (rd.bimodal != null) {
                    sumCentral += bimodalCentral(rd.doseCanonical, rd.bimodal, elapsedHours)
                    sumTotal += bimodalTotal(rd.doseCanonical, rd.bimodal, elapsedHours)
                } else {
                    sumCentral += batemanCentral(
                        doseCanonical = rd.doseCanonical,
                        bioavailability = rd.bioavailability,
                        kaPerHour = rd.kaPerHour,
                        kePerHour = rd.kePerHour,
                        elapsedHours = elapsedHours,
                        lagHours = rd.lagHours,
                    )
                    sumTotal += batemanTotal(
                        doseCanonical = rd.doseCanonical,
                        bioavailability = rd.bioavailability,
                        kaPerHour = rd.kaPerHour,
                        kePerHour = rd.kePerHour,
                        elapsedHours = elapsedHours,
                        lagHours = rd.lagHours,
                    )
                }
            }
            centralOut[i] = sumCentral
            totalOut[i] = sumTotal
        }
        return centralOut to totalOut
    }

    private fun doseTmaxHours(rd: ResolvedDoseKinetics): Double {
        if (rd.kaPerHour.isInfinite()) return 0.0
        val u = ln(rd.kaPerHour / rd.kePerHour)
        return evalG(u) / rd.kePerHour
    }

    private fun doseLastPeakOffsetSec(rd: ResolvedDoseKinetics): Double = if (rd.bimodal != null) {
        max(rd.bimodal.irTimeToPeakHours, rd.bimodal.erLagHours + rd.bimodal.erDurationHours) * 3600.0
    } else {
        (rd.lagHours + doseTmaxHours(rd)) * 3600.0
    }

    private fun isDoseRisingOnInterval(rd: ResolvedDoseKinetics, bLo: Double, bHi: Double): Boolean {
        val t0 = rd.dose.takenAtEpochSec.toDouble()
        if (rd.bimodal != null) {
            val irEnd = t0 + rd.bimodal.irTimeToPeakHours * 3600.0
            val erStart = t0 + rd.bimodal.erLagHours * 3600.0
            val erEnd = erStart + rd.bimodal.erDurationHours * 3600.0
            val irRising = bLo < irEnd - 1e-6 && bHi > t0 + 1e-6
            val erRising = bLo < erEnd - 1e-6 && bHi > erStart + 1e-6
            return irRising || erRising
        }
        if (rd.kaPerHour.isInfinite()) return false
        val onset = t0 + rd.lagHours * 3600.0
        val peak = onset + doseTmaxHours(rd) * 3600.0
        return bLo < peak - 1e-6 && bHi > onset + 1e-6
    }

    private fun evaluateCentralAtSec(
        resolvedDoses: List<ResolvedDoseKinetics>,
        evalEpochSec: Double,
    ): Double {
        var sumCentral = 0.0
        for (rd in resolvedDoses) {
            val elapsedSec = evalEpochSec - rd.dose.takenAtEpochSec.toDouble()
            if (elapsedSec < 0.0) continue
            val elapsedHours = elapsedSec / 3600.0
            sumCentral += if (rd.bimodal != null) {
                bimodalCentral(rd.doseCanonical, rd.bimodal, elapsedHours)
            } else {
                batemanCentral(
                    doseCanonical = rd.doseCanonical,
                    bioavailability = rd.bioavailability,
                    kaPerHour = rd.kaPerHour,
                    kePerHour = rd.kePerHour,
                    elapsedHours = elapsedHours,
                    lagHours = rd.lagHours,
                )
            }
        }
        return sumCentral
    }

    private fun bisectDownwardCrossing(
        doses: List<ResolvedDoseKinetics>,
        loInit: Double,
        hiInit: Double,
        thresholdCanonical: Double,
    ): Long {
        var lo = loInit
        var hi = hiInit
        repeat(64) {
            val mid = 0.5 * (lo + hi)
            if (evaluateCentralAtSec(doses, mid) > thresholdCanonical) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return hi.roundToLong()
    }

    private fun goldenSectionMax(
        doses: List<ResolvedDoseKinetics>,
        aInit: Double,
        bInit: Double,
    ): Pair<Double, Double> {
        val invPhi = 0.6180339887498949
        val invPhi2 = 0.3819660112501051
        var a = aInit
        var b = bInit
        var c = a + invPhi2 * (b - a)
        var d = a + invPhi * (b - a)
        var fc = evaluateCentralAtSec(doses, c)
        var fd = evaluateCentralAtSec(doses, d)
        repeat(40) {
            if (fc < fd) {
                a = c
                c = d
                fc = fd
                d = a + invPhi * (b - a)
                fd = evaluateCentralAtSec(doses, d)
            } else {
                b = d
                d = c
                fd = fc
                c = a + invPhi2 * (b - a)
                fc = evaluateCentralAtSec(doses, c)
            }
        }
        val tMax = 0.5 * (a + b)
        return tMax to evaluateCentralAtSec(doses, tMax)
    }

    /**
     * Finds the final timestamp `>= referenceEpochSec` where superposed `A_central(t)` crosses
     * downward below [thresholdCanonical] and remains `<= thresholdCanonical` thereafter.
     *
     * Handles mixed fed/fasted absorption lags, large-then-small multi-dose sequences, bimodal
     * release, and transient superposed peaks occurring earlier than an individual dose's `Tmax`.
     * Returns `null` if no doses exist or if `A_central(t) <= thresholdCanonical` for all `t >= referenceEpochSec`.
     */
    internal fun findClearBelowEpochSec(
        resolvedDoses: List<ResolvedDoseKinetics>,
        thresholdCanonical: Double,
        referenceEpochSec: Long,
    ): Long? {
        if (resolvedDoses.isEmpty() || !thresholdCanonical.isFinite() || thresholdCanonical <= 0.0) return null
        val refSec = referenceEpochSec.toDouble()
        val maxHalfLife = resolvedDoses.maxOf { it.halfLifeHours }
        val lastPeakSec = max(
            refSec,
            resolvedDoses.maxOf { rd -> rd.dose.takenAtEpochSec.toDouble() + doseLastPeakOffsetSec(rd) },
        )

        // 1. After lastPeakSec every dose is in its strictly decreasing elimination tail.
        if (evaluateCentralAtSec(resolvedDoses, lastPeakSec) > thresholdCanonical) {
            var lo = lastPeakSec
            var hi = lo + max(3600.0, maxHalfLife * 3600.0)
            val maxHorizon = lo + max(7.0 * 86_400.0, 60.0 * maxHalfLife * 3600.0)
            while (evaluateCentralAtSec(resolvedDoses, hi) > thresholdCanonical && hi < maxHorizon) {
                lo = hi
                hi += (hi - lastPeakSec).coerceAtLeast(3600.0)
            }
            if (evaluateCentralAtSec(resolvedDoses, hi) > thresholdCanonical) return null
            return bisectDownwardCrossing(resolvedDoses, lo, hi, thresholdCanonical)
        }

        // 2. A_central(t) <= threshold for all t >= lastPeakSec.
        //    Partition [refSec, lastPeakSec] by all kinetic breakpoints and scan right-to-left
        //    to locate the latest downward crossing.
        val rawBreakpoints = mutableListOf(refSec, lastPeakSec)
        for (rd in resolvedDoses) {
            val t0 = rd.dose.takenAtEpochSec.toDouble()
            rawBreakpoints.add(t0)
            if (rd.bimodal != null) {
                rawBreakpoints.add(t0 + rd.bimodal.irTimeToPeakHours * 3600.0)
                rawBreakpoints.add(t0 + rd.bimodal.erLagHours * 3600.0)
                rawBreakpoints.add(t0 + (rd.bimodal.erLagHours + rd.bimodal.erDurationHours) * 3600.0)
            } else {
                if (rd.lagHours > 0.0) {
                    rawBreakpoints.add(t0 + rd.lagHours * 3600.0)
                }
                val peakOffset = doseLastPeakOffsetSec(rd)
                if (peakOffset > 0.0) {
                    rawBreakpoints.add(t0 + peakOffset)
                }
            }
        }
        val breakpoints = rawBreakpoints
            .asSequence()
            .filter { it >= refSec && it <= lastPeakSec }
            .distinct()
            .sorted()
            .toList()

        for (k in (breakpoints.size - 2) downTo 0) {
            val bLo = breakpoints[k]
            val bHi = breakpoints[k + 1]
            if (bHi <= bLo) continue
            // No dose starts strictly inside (bLo, bHi), so this active set is continuous on [bLo, bHi].
            val intervalDoses = resolvedDoses.filter { it.dose.takenAtEpochSec.toDouble() <= bLo }
            if (intervalDoses.isEmpty()) continue

            if (!intervalDoses.any { isDoseRisingOnInterval(it, bLo, bHi) }) {
                if (evaluateCentralAtSec(intervalDoses, bLo) > thresholdCanonical) {
                    return bisectDownwardCrossing(intervalDoses, bLo, bHi, thresholdCanonical)
                }
                continue
            }

            val samples = 64
            val dt = (bHi - bLo) / samples
            val ts = DoubleArray(samples + 1) { j -> if (j == samples) bHi else bLo + j * dt }
            val vals = DoubleArray(samples + 1) { j -> evaluateCentralAtSec(intervalDoses, ts[j]) }

            for (j in (samples - 1) downTo 0) {
                if (vals[j] > thresholdCanonical) {
                    if (vals[j + 1] > thresholdCanonical) return bHi.roundToLong()
                    return bisectDownwardCrossing(intervalDoses, ts[j], ts[j + 1], thresholdCanonical)
                }
            }

            // Catch any narrow interior superposed peak that rises above threshold between grid samples.
            if (vals[samples] >= vals[samples - 1]) {
                val (tPeak, vPeak) = goldenSectionMax(intervalDoses, ts[samples - 1], ts[samples])
                if (vPeak > thresholdCanonical) {
                    return bisectDownwardCrossing(intervalDoses, tPeak, ts[samples], thresholdCanonical)
                }
            }
            for (j in (samples - 1) downTo 1) {
                if (vals[j] >= vals[j - 1] && vals[j] >= vals[j + 1]) {
                    val (tPeak, vPeak) = goldenSectionMax(intervalDoses, ts[j - 1], ts[j + 1])
                    if (vPeak > thresholdCanonical) {
                        return bisectDownwardCrossing(intervalDoses, tPeak, ts[j + 1], thresholdCanonical)
                    }
                }
            }
            val (tPeak0, vPeak0) = goldenSectionMax(intervalDoses, ts[0], ts[1])
            if (vPeak0 > thresholdCanonical) {
                return bisectDownwardCrossing(intervalDoses, tPeak0, ts[1], thresholdCanonical)
            }
        }

        return null
    }
}
