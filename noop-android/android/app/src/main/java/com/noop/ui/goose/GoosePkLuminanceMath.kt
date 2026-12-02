package com.noop.ui.goose

import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkSamplePoint
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val PK_LUMINANCE_BIN_COUNT = 96
internal const val PK_LUMINANCE_MAX_LANES = 3
internal const val PK_LUMINANCE_ALPHA_FLOOR = 0.06f
internal const val PK_LUMINANCE_ALPHA_SPAN = 0.86f
internal const val PK_LUMINANCE_GAMMA = 0.75
internal const val PK_LUMINANCE_PRESENCE_EPS = 0.02
internal const val PK_LUMINANCE_ALPHA_LEVELS = 16
internal const val PK_ETHANOL_REFERENCE_GDL = 0.02

internal data class PkCurveSample(val low: Double, val nominal: Double, val high: Double)

internal data class PkLaneCurveInput(
    val compoundId: String,
    val label: String,
    val colorRole: PkSeriesColorRole,
    val curve: PkCurveResult,
    val doseReference: Double?,
    val bedtimeCaution: Double?,
)

internal class PkLuminanceLane(
    val compoundId: String,
    val label: String,
    val colorRole: PkSeriesColorRole?,
    val alphas: FloatArray,
) {
    override fun equals(other: Any?): Boolean =
        other is PkLuminanceLane && compoundId == other.compoundId && label == other.label &&
            colorRole == other.colorRole && alphas.contentEquals(other.alphas)

    override fun hashCode(): Int =
        arrayOf(compoundId, label, colorRole, alphas.contentHashCode()).contentHashCode()
}

internal data class PkLuminanceStripModel(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val lanes: List<PkLuminanceLane>,
    val bedtimeFraction: Float?,
    val isBedtimeCaution: Boolean,
)

internal fun PkCurveResult.hasUnknownPkDose(): Boolean = when (this) {
    is PkCurveResult.SystemicMassCurve -> hasUnknownDose
    is PkCurveResult.EthanolBacCurve -> hasUnknownDose
    is PkCurveResult.PhaseEnvelopeCurve -> hasUnknownDose
    is PkCurveResult.SaturationTimeline -> hasUnknownDose
    is PkCurveResult.NonKinetic -> false
}

internal fun Pk24hSnapshot.pkDoseReference(spec: PkCompoundSpec): Double =
    doseInputsByCompoundId[spec.id].orEmpty().filterNot { it.doseUnknown }
        .maxOfOrNull { it.quantity.toCanonical() } ?: spec.defaultDose.toCanonical()

internal fun PkCompoundSpec.pkBedtimeCaution(curve: PkCurveResult): Double? = when (curve) {
    is PkCurveResult.SystemicMassCurve -> bedtimeCautionCanonicalMg
    is PkCurveResult.EthanolBacCurve -> (model as? KineticModel.SaturableEthanol)?.clearThresholdGdL
    else -> null
}

internal object GoosePkLuminanceMath {
    fun samplePkCurveAt(curve: PkCurveResult, epochSec: Long): PkCurveSample? = when (curve) {
        is PkCurveResult.SystemicMassCurve -> sampleMassPoints(curve.points, epochSec)
        is PkCurveResult.PhaseEnvelopeCurve -> sampleMassPoints(curve.points, epochSec)
        is PkCurveResult.EthanolBacCurve -> interpolate(curve.points, epochSec, { it.epochSec }) {
            PkCurveSample(it.mmLowGdL ?: it.michaelisMentenGdL, it.michaelisMentenGdL, it.mmHighGdL ?: it.michaelisMentenGdL)
        }
        else -> null
    }

    private fun sampleMassPoints(points: List<PkSamplePoint>, epochSec: Long) =
        interpolate(points, epochSec, { it.epochSec }) {
            PkCurveSample(it.centralLowCanonical ?: it.centralCanonical, it.centralCanonical, it.centralHighCanonical ?: it.centralCanonical)
        }

    private inline fun <T> interpolate(
        points: List<T>, epoch: Long, crossinline timestamp: (T) -> Long, values: (T) -> PkCurveSample,
    ): PkCurveSample? {
        val index = points.binarySearch { timestamp(it).compareTo(epoch) }
        if (index >= 0) return values(points[index]).ordered()
        val right = -index - 1
        if (right == 0 || right == points.size) return null
        val a = points[right - 1]
        val b = points[right]
        val weight = (epoch - timestamp(a)).toDouble() / (timestamp(b) - timestamp(a))
        val lo = values(a)
        val hi = values(b)
        return PkCurveSample(
            lo.low + (hi.low - lo.low) * weight,
            lo.nominal + (hi.nominal - lo.nominal) * weight,
            lo.high + (hi.high - lo.high) * weight,
        ).ordered()
    }

    private fun PkCurveSample.ordered(): PkCurveSample {
        val min = minOf(low, nominal, high)
        val max = maxOf(low, nominal, high)
        val middle = maxOf(minOf(low, nominal), minOf(maxOf(low, nominal), high))
        return PkCurveSample(min, middle, max)
    }

    fun resolvePkLaneReferenceScale(peakHighInWindow: Double, doseReference: Double?, curve: PkCurveResult): Double =
        maxOf(1e-9, peakHighInWindow, when (curve) {
            is PkCurveResult.EthanolBacCurve -> PK_ETHANOL_REFERENCE_GDL
            is PkCurveResult.PhaseEnvelopeCurve -> 1.0
            else -> doseReference ?: peakHighInWindow
        })

    fun alphaForNormalized(n: Double): Float {
        if (n < PK_LUMINANCE_PRESENCE_EPS) return 0f
        val steps = PK_LUMINANCE_ALPHA_LEVELS - 1
        val level = (n.coerceIn(0.0, 1.0).pow(PK_LUMINANCE_GAMMA) * steps).roundToInt()
        return PK_LUMINANCE_ALPHA_FLOOR + PK_LUMINANCE_ALPHA_SPAN * (level.toFloat() / steps)
    }

    fun laneInputsFrom24h(snapshot: Pk24hSnapshot): List<PkLaneCurveInput> =
        resolveActiveKineticPkEntries(snapshot).filterNot { it.isWeeklyDepot }.map { (spec, curve, role) ->
            PkLaneCurveInput(spec.id, formatConsumerCompoundName(spec.id, spec.name), role, curve,
                snapshot.pkDoseReference(spec), spec.pkBedtimeCaution(curve))
        }

    fun laneInputsFromPreSleep(snapshot: PkPreSleepContextSnapshot): List<PkLaneCurveInput> =
        snapshot.activeCompounds.filter { it.isKinetic && !it.isLongActingWeekly }.mapIndexed { index, item ->
            PkLaneCurveInput(
                item.compoundId, formatConsumerCompoundName(item.compoundId, item.compoundName),
                if (item.isEthanol) PkSeriesColorRole.WARNING else pkSeriesColorRoleFor(item.compoundId, index),
                item.curve,
                if (item.curve is PkCurveResult.SystemicMassCurve)
                    DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).toCanonical() else null,
                null,
            )
        }

    fun buildStrip(
        inputs: List<PkLaneCurveInput>, windowStartEpochSec: Long, windowEndEpochSec: Long, bedtimeEpochSec: Long?,
    ): PkLuminanceStripModel? {
        val span = windowEndEpochSec - windowStartEpochSec
        if (span <= 0) return null
        val lanes = inputs.map { input ->
            val samples = List(PK_LUMINANCE_BIN_COUNT) { i ->
                samplePkCurveAt(input.curve, windowStartEpochSec + ((i + 0.5) * span / PK_LUMINANCE_BIN_COUNT).toLong())
            }
            val peak = maxOf(samples.maxOf { it?.high ?: 0.0 },
                samplePkCurveAt(input.curve, windowStartEpochSec)?.high ?: 0.0,
                samplePkCurveAt(input.curve, windowEndEpochSec)?.high ?: 0.0,
                peakWithin(input.curve, windowStartEpochSec, windowEndEpochSec))
            val reference = resolvePkLaneReferenceScale(peak, input.doseReference, input.curve)
            PkLuminanceLane(input.compoundId, input.label, input.colorRole,
                FloatArray(PK_LUMINANCE_BIN_COUNT) { alphaForNormalized((samples[it]?.nominal ?: 0.0) / reference) })
        }
        val capped = if (lanes.size > PK_LUMINANCE_MAX_LANES) {
            val folded = lanes.drop(2)
            lanes.take(2) + PkLuminanceLane("aggregate", "+${folded.size} more", null,
                FloatArray(PK_LUMINANCE_BIN_COUNT) { i -> folded.maxOf { it.alphas[i] } })
        } else lanes
        val present = capped.filter { lane -> lane.alphas.any { it > 0f } }
        if (present.isEmpty()) return null
        val bedtime = bedtimeEpochSec?.takeIf { it > windowStartEpochSec && it < windowEndEpochSec }
        return PkLuminanceStripModel(windowStartEpochSec, windowEndEpochSec, present,
            bedtime?.let { (it - windowStartEpochSec).toFloat() / span },
            bedtime != null && inputs.any { input ->
                val caution = input.bedtimeCaution
                val high = samplePkCurveAt(input.curve, bedtime)?.high
                caution != null && high != null && high >= caution
            })
    }

    private fun peakWithin(curve: PkCurveResult, start: Long, end: Long): Double = when (curve) {
        is PkCurveResult.SystemicMassCurve -> massPeak(curve.points, start, end)
        is PkCurveResult.PhaseEnvelopeCurve -> massPeak(curve.points, start, end)
        is PkCurveResult.EthanolBacCurve -> curve.points.asSequence().filter { it.epochSec in start..end }
            .maxOfOrNull { maxOf(it.michaelisMentenGdL, it.mmLowGdL ?: 0.0, it.mmHighGdL ?: 0.0) } ?: 0.0
        else -> 0.0
    }

    private fun massPeak(points: List<PkSamplePoint>, start: Long, end: Long): Double =
        points.asSequence().filter { it.epochSec in start..end }
            .maxOfOrNull { maxOf(it.centralCanonical, it.centralLowCanonical ?: 0.0, it.centralHighCanonical ?: 0.0) } ?: 0.0
}
