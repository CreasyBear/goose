/**
 * The "what this dose adds" preview: the wearer's current curve, the curve with the dose they are about to log, the
 * peak, the bedtime residual, the U-100 draw and what the vial has left afterwards.
 *
 * It ran seven `PkEngine.evaluateCurve` calls and the reconstitution arithmetic from `ui/today/`, which made the
 * capture sheet the second place in the app that modelled kinetics (Gate 1 P0-1). It is the domain layer's now, and
 * the sheet renders what it returns. The iOS twin is `GooseDosePreviewEngine` in `GooseAppState`.
 */
package com.noop.ui.capture

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.againstLimit
import com.noop.biohack.format.forecastAtBed
import com.noop.biohack.format.forecastPeak
import com.noop.biohack.pk.PkDosePreviewCurves
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkPresentationCurves
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.Route
import com.noop.ui.biohack.pkBedtimeFigure
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.components.GooseLevelMath
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPoint
import com.noop.ui.designsystem.components.GooseTone
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt


data class LiveDosePreviewSummary(
    val compoundId: String, val peakEpochSec: Long?, val peakLabel: String?, val bedtimeResidualMg: Double?,
    val exceedsCaffeineWiredThreshold: Boolean, val bedtimeWarningLabel: String?, val ethanolClearedByEpochSec: Long?,
    val ethanolClearedByLabel: String?, val ethanolDisclaimer: String?, val creatineCurrentPct: Double?,
    val creatineProjectedPct: Double?, val creatineDeltaPct: Double?,
    val baselineCurvePoints: List<Float> = emptyList(),
    val combinedCurvePoints: List<Float> = emptyList(),
    val bedtimeMarkerFraction: Float? = null,
    val bedtimeBaselineMg: Double? = null,
    val effectiveHalfLifeHours: Double? = null,
    /** How far past the dose [combinedCurvePoints] and [baselineCurvePoints] run. */
    val plotHorizonSec: Long = 0L,
)

/**
 * The capture sheet's live preview of a dose being typed. It stays Kotlin in this release, and `biohack.dosePreview`
 * gets no caller (finding F-2), for three reasons read off the code:
 *
 * 1. The Swift op's engine is Bateman and bimodal only (the core's own `isKinetic`), so switching would
 *    *remove* what this sheet draws for everything else: ethanol's "cleared by", creatine's before/after and the
 *    phase model's peak window.
 * 2. The op answers none of this sheet's other words either - the peak-time label, the low/high ribbon and the
 *    28 mg wired warning below.
 * 3. [compute] is called inside `rememberDoseCapturePreview`'s `remember`, so it runs on every keystroke in the
 *    amount field, and every `biohack.*` op opens the dose store behind the journal's write lock. Switching would
 *    need a debounced `produceState` as well as a decision about which numbers to keep.
 *
 * The body it models is the one resolver's (`CoreBodyContext`), so the preview and the day agree on the wearer.
 */
object LiveDosePreviewMath {
    const val CAFFEINE_WIRED_THRESHOLD_MG: Double = 28.0

    internal fun effectiveBedtimeSpec(spec: PkCompoundSpec, overrides: Map<String, PkCompoundOverride>): PkCompoundSpec {
        val ov = overrides[spec.id.lowercase(Locale.US)] ?: return spec
        if (spec.halfLifeHours == null) return spec
        return spec.withUserOverrideHalfLife(ov.overrideHalfLifeHours, ov.note.ifBlank { "Personal half-life override supplied by wearer." })
    }

    fun compute(
        spec: PkCompoundSpec, quantity: DoseQuantity, takenAtEpochSec: Long, route: Route = spec.defaultRoute,
        formulation: Formulation = spec.defaultFormulation, fedState: FedState = FedState.AUTO, doseUnknown: Boolean = false,
        overrideHalfLifeHours: Double? = null, existingDoses: List<DoseEvent> = emptyList(), plannedBedtimeEpochSec: Long? = null,
        bodyContext: PkBodyContext = PkBodyContext(), mealEpochsSec: List<Long> = emptyList(),
        overrides: Map<String, PkCompoundOverride> = emptyMap(), lookbackDoses: List<DoseEvent>? = null,
        measuredOnsetEpochSec: Long? = null, lastMealEpochSec: Long? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        dates: GooseDateFormats = GooseDateFormats(),
    ): LiveDosePreviewSummary {
        val effectiveSpec = effectiveBedtimeSpec(spec, overrides)
        val bedtimeSec = measuredOnsetEpochSec ?: plannedBedtimeEpochSec
        val mergedMeals = (mealEpochsSec + listOfNotNull(lastMealEpochSec)).distinct().sorted()
        if (doseUnknown || quantity.family != effectiveSpec.unitFamily || !quantity.amount.isFinite() || quantity.amount <= 0.0) {
            return LiveDosePreviewSummary(effectiveSpec.id, null, null, null, false, null, null, null, null, null, null, null)
        }
        val priorInputs = (lookbackDoses ?: existingDoses).mapNotNull { d ->
            val cid = resolveCanonicalPkCompoundId(d.compoundId) ?: d.compoundId
            if (!cid.equals(effectiveSpec.id, true) || (!d.doseUnknown && d.doseUnit.family != effectiveSpec.unitFamily)) return@mapNotNull null
            PkDoseInput(d.id, effectiveSpec.id, DoseQuantity(d.doseAmount.coerceAtLeast(0.0), d.doseUnit), d.takenAtEpochSec, d.route, d.formulation, d.fedState, d.doseUnknown, d.overrideHalfLifeHours)
        }
        val previewInput = PkDoseInput("preview_dose", effectiveSpec.id, quantity, takenAtEpochSec, route, formulation, fedState, false, overrideHalfLifeHours)
        val combined = priorInputs + previewInput
        // Every curve this preview needs, solved once by the engine (`PkDosePreviewCurves`). This function used to
        // run seven `PkEngine.evaluateCurve` calls itself and resample two of them (Gate 1 P0-1).
        val solved = PkDosePreviewCurves.evaluate(
            spec = effectiveSpec, priorDoses = priorInputs, proposedDose = previewInput,
            takenAtEpochSec = takenAtEpochSec, bedtimeEpochSec = bedtimeSec,
            bodyContext = bodyContext, mealEpochsSec = mergedMeals,
        )
        val curve = solved.combined

        var peakAt: Long? = null; var peakLabel: String? = null; var bedtimeResidual: Double? = null; var exceedsWired = false; var bedtimeWarn: String? = null
        var ethClearAt: Long? = null; var ethClearLabel: String? = null; var ethDisc: String? = null; var crBefore: Double? = null; var crAfter: Double? = null; var crDelta: Double? = null
        var baselinePts: List<Float> = emptyList(); var combinedPts: List<Float> = emptyList()
        var bedMarkerFrac: Float? = null; var bedBaseMg: Double? = null
        var plotHorizonSec = 0L
        val effHalfLife = overrideHalfLifeHours ?: effectiveSpec.halfLifeHours

        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val peakPt = (solved.proposedOnly ?: curve).points.maxByOrNull { it.centralCanonical }
                if (peakPt != null && peakPt.centralCanonical > 0.0) {
                    val pTs = peakPt.epochSec
                    peakAt = pTs
                    val deltaMin = ((pTs - takenAtEpochSec) / 60L).coerceAtLeast(0L)
                    val deltaTag = if (deltaMin >= 120L) "+${deltaMin / 60L}h" else "+${deltaMin}m"
                    val pTime = dates.time(pTs, zone)
                    peakLabel = "Peak $pTime ($deltaTag)"
                }
                combinedPts = solved.combinedPlotPoints
                baselinePts = solved.baselinePlotPoints
                plotHorizonSec = solved.plotHorizonSec
                if (bedtimeSec != null && bedtimeSec in takenAtEpochSec..solved.plotEndSec) {
                    bedMarkerFrac = ((bedtimeSec - takenAtEpochSec).toDouble() / solved.plotHorizonSec.coerceAtLeast(1L).toDouble()).toFloat().coerceIn(0f, 1f)
                }
                run {
                    val bedCurve = solved.bedtimeCombined
                    val bedPoint = bedCurve?.points?.firstOrNull()
                    val residualMg = bedPoint?.centralCanonical
                    bedBaseMg = solved.bedtimePriorCanonical?.takeIf { it.isFinite() }
                    if (bedtimeSec != null && bedCurve != null && bedPoint != null && residualMg != null && residualMg.isFinite()) {
                        bedtimeResidual = residualMg
                        if (effectiveSpec.id.equals(ClinicalCatalog.CAFFEINE.id, true) && residualMg > CAFFEINE_WIRED_THRESHOLD_MG) {
                            exceedsWired = true
                            val figure = pkBedtimeFigure(bedPoint.centralLowCanonical ?: residualMg, residualMg, bedPoint.centralHighCanonical ?: residualMg, bedCurve.displayUnit, bedCurve.isRibbonCollapsed)
                            val bedTime = dates.time(bedtimeSec, zone)
                            bedtimeWarn = "All caffeine at bed ($bedTime): ${figure.nominal}, over the ${CAFFEINE_WIRED_THRESHOLD_MG.roundToInt()} mg sleep threshold"
                        }
                    }
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                ethClearAt = curve.clearedByEpochSec
                ethClearLabel = ethClearAt?.let { "Cleared by ${dates.time(it, zone)}" }
                ethDisc = PkEthanolModel.EPISTEMIC_DISCLAIMER
            }
            is PkCurveResult.SaturationTimeline -> {
                crBefore = solved.saturationBeforePct ?: 0.0
                crAfter = solved.saturationAfterPct ?: curve.currentSaturationPct
                crDelta = (crAfter - crBefore).coerceAtLeast(0.0)
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pSec = curve.peakStartNominalEpochSec ?: curve.points.maxByOrNull { it.centralCanonical }?.epochSec
                if (pSec != null) {
                    peakAt = pSec
                    val pTime = dates.time(pSec, zone)
                    peakLabel = "Peak window ~$pTime"
                }
            }
            is PkCurveResult.NonKinetic -> Unit
        }
        return LiveDosePreviewSummary(
            effectiveSpec.id, peakAt, peakLabel, bedtimeResidual, exceedsWired, bedtimeWarn, ethClearAt, ethClearLabel,
            ethDisc, crBefore, crAfter, crDelta, baselinePts, combinedPts, bedMarkerFrac, bedBaseMg, effHalfLife, plotHorizonSec,
        )
    }
}

/**
 * The model's evenly spaced points as (ms after the dose, level), over exactly the span they were solved for. Nothing
 * comes before the dose, because the model was not asked about it.
 */
internal fun dosePreviewSamples(points: List<Float>, horizonSec: Long): List<Pair<Long, Double>> =
    if (points.size < 2 || horizonSec <= 0L) emptyList()
    else points.mapIndexed { i, value -> horizonSec * 1_000L * i / (points.size - 1) to value.toDouble() }

/**
 * What the forecast of the Log sheet draws: the level without the dose on the form and with it, in the unit the compound is dosed
 * in. The twin of `QuickLogForecast` on the iPhone. The levels are the engine's.
 */
@Immutable
internal class DoseForecast private constructor(
    val measure: GooseLevelMeasure,
    val without: List<GooseLevelPoint>,
    val with: List<GooseLevelPoint>,
    /** Only for a compound whose half-life has a range, and never with the wearer's own half-life (DOSES-114). */
    val low: List<GooseLevelPoint>?,
    val high: List<GooseLevelPoint>?,
    val start: Long,
    val end: Long,
    /** Null for a compound that is taken by the week, and for a dose taken after it. */
    val bed: Long?,
    val byDay: Boolean,
    /** The moment the line speaks of: bedtime, or the highest level. */
    private val told: Long,
) {
    /** The level at bed with this dose. Null when bed is over, or on another day. */
    val atBed: GooseReadout? get() = bed?.let { GooseLevelMath.level(with, it) }?.let(measure::readout)

    /**
     * What may be left at bed, by the compound's own figures: the higher limit once it is passed, else the lower one. Over the higher one
     * it is low, over the lower one middle, and under it no tone. Null for a compound that has none.
     */
    fun limitOf(spec: PkCompoundSpec): Pair<String, GooseTone>? {
        val left = bed?.let { GooseLevelMath.level(with, it) } ?: return null
        if (measure !is GooseLevelMeasure.Dose) return null
        val limits = listOfNotNull(spec.bedtimeHighRiskCanonicalMg, spec.bedtimeCautionCanonicalMg)
        val passed = limits.firstOrNull { left >= it / measure.unit.toCanonicalFactor } ?: limits.lastOrNull() ?: return null
        val isAbove = left >= passed / measure.unit.toCanonicalFactor
        val tone = if (!isAbove) GooseTone.None else if (passed == spec.bedtimeHighRiskCanonicalMg) GooseTone.Low else GooseTone.Middle
        return GooseFormatter.againstLimit(GooseFormatter.amount(passed, DoseUnit.MG), isAbove) to tone
    }

    /** The plot with its top line and its times: lower for days than for hours, and lowest under a stack, which needs the room. */
    fun height(inStack: Boolean): Dp = if (inStack) 96.dp else if (byDay) 100.dp else 136.dp

    /**
     * `Range at bed 106 to 190 mg est. This dose adds 95 mg est.`, or for a compound taken by the week `Peak 0.38 mg est. on Mon 28
     * Dec, range 0.36 to 0.4 mg est.`
     */
    fun line(zone: ZoneId, today: LocalDate): String? {
        val level = GooseLevelMath.level(with, told) ?: return null
        val added = measure.readout(maxOf(0.0, level - (GooseLevelMath.level(without, told) ?: 0.0)))
        val lowest = low?.let { GooseLevelMath.level(it, told) }
        val highest = high?.let { GooseLevelMath.level(it, told) }
        val range = if (lowest != null && highest != null && measure is GooseLevelMeasure.Dose) GooseFormatter.levelRange(lowest, highest, measure.unit) else null
        if (bed != null) return GooseFormatter.forecastAtBed(range, added)
        if (!byDay) return GooseFormatter.forecastAtBed(null, added)
        return GooseFormatter.forecastPeak(measure.readout(level), Instant.ofEpochSecond(told).atZone(zone).toLocalDate(), today, range, added)
    }

    companion object {
        /** A compound this slow is seen over days, and bedtime says nothing about it. */
        private const val SLOW_HOURS = 48.0
        private const val HOUR = 3_600L
        private const val DAY = 86_400L

        /** Whether the engine draws a level of it. */
        fun isDrawn(spec: PkCompoundSpec): Boolean = when (spec.model) {
            is KineticModel.Bateman1Comp, is KineticModel.BimodalRelease, is KineticModel.SaturableEthanol, is KineticModel.PhaseEnvelope -> true
            is KineticModel.TissueSaturation, is KineticModel.HomeostaticIntake, is KineticModel.TissueStore -> false
        }

        /** Null when the compound has no curve. [existing] are the doses of it that were logged, those of the same save among them. */
        fun of(
            spec: PkCompoundSpec, existing: List<PkDoseInput>, dose: PkDoseInput, meals: List<Long>, bed: Long?, body: PkBodyContext,
        ): DoseForecast? {
            val isSlow = (spec.halfLifeHours ?: 0.0) >= SLOW_HOURS
            val taken = dose.takenAtEpochSec
            val first = if (isSlow) taken - 7 * DAY else taken - 6 * HOUR
            val last = if (isSlow) taken + 14 * DAY else minOf(taken + 24 * HOUR, maxOf(taken + 12 * HOUR, (bed ?: taken) + 4 * HOUR))
            fun curve(doses: List<PkDoseInput>): PkCurveResult? = runCatching {
                PkPresentationCurves.curve(spec, doses, first, last, if (isSlow) 4 * HOUR else 600L, body, meals)
            }.getOrNull()
            val before = curve(existing) ?: return null
            val after = curve(existing + dose) ?: return null
            val unit = spec.defaultDose.unit
            val without: List<GooseLevelPoint>
            val with: List<GooseLevelPoint>
            var low: List<GooseLevelPoint>? = null
            var high: List<GooseLevelPoint>? = null
            val measure: GooseLevelMeasure
            when {
                before is PkCurveResult.SystemicMassCurve && after is PkCurveResult.SystemicMassCurve -> {
                    fun points(of: PkCurveResult.SystemicMassCurve, level: (PkSamplePoint) -> Double?) =
                        of.points.map { GooseLevelPoint(it.epochSec, level(it)?.div(unit.toCanonicalFactor)) }
                    measure = GooseLevelMeasure.Dose(unit)
                    without = points(before) { it.centralCanonical }
                    with = points(after) { it.centralCanonical }
                    if (!after.isRibbonCollapsed) {
                        low = points(after) { it.centralLowCanonical }
                        high = points(after) { it.centralHighCanonical }
                    }
                }
                before is PkCurveResult.EthanolBacCurve && after is PkCurveResult.EthanolBacCurve -> {
                    measure = GooseLevelMeasure.BloodAlcohol
                    without = before.points.map { GooseLevelPoint(it.epochSec, it.michaelisMentenGdL) }
                    with = after.points.map { GooseLevelPoint(it.epochSec, it.michaelisMentenGdL) }
                }
                else -> return null
            }
            val inPlot = bed?.takeIf { !isSlow && it in taken..last }
            val peak = with.filter { it.at >= taken }.maxByOrNull { it.level ?: 0.0 }?.at
            return DoseForecast(measure, without, with, low, high, first, last, inPlot, isSlow, inPlot ?: peak ?: taken)
        }
    }
}

/** A button of the ruler moves by about a fifth of the amount, on a round number: 25 at 120, 50 at 250, 0.05 at 0.25. A tick is a fifth of that. */
internal fun rulerStep(amount: Double): Double {
    if (!amount.isFinite() || amount <= 0.0) return 1.0
    val tens = 10.0.pow(floor(log10(amount) + 1e-9))
    val first = amount / tens
    val step = if (first < 2.5 - 1e-9) tens / 4 else if (first < 5 - 1e-9) tens / 2 else tens
    // As the decimal it is written with, so that every tick is a round number too.
    return exactAmountText(step).toDoubleOrNull() ?: step
}

/** What the preview says when it has no curve to draw. */
internal fun noCurveWords(preview: LiveDosePreviewSummary, hasAmount: Boolean): String = when {
    !hasAmount -> "No curve without an amount"
    preview.ethanolClearedByLabel != null -> "Estimate · ${preview.ethanolClearedByLabel}"
    preview.peakLabel != null -> "Estimate · ${preview.peakLabel}"
    else -> "No curve for this compound"
}

/**
 * An amount that will be stored, as text for the amount field. Parsing the text gives the same amount back, so 0.125
 * stays 0.125. Only binary noise from a unit conversion (0.30000000000000004) is dropped.
 */
internal fun exactAmountText(value: Double): String {
    if (!value.isFinite()) return ""
    return java.math.BigDecimal.valueOf(value).round(java.math.MathContext(12)).stripTrailingZeros().toPlainString()
}

/** A number with at most [maxDecimals] places and no trailing zeros. Pure formatting, no locale of the device's. */
internal fun formatCompactDecimal(value: Double, maxDecimals: Int = 2): String {
    if (!value.isFinite()) return "0"
    val formatted = String.format(java.util.Locale.US, "%.${maxDecimals.coerceIn(0, 4)}f", value)
    return if (formatted.contains('.')) formatted.trimEnd('0').trimEnd('.') else formatted
}
