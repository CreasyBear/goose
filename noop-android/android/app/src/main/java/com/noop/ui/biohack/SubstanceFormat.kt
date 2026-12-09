package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.ui.biohack.*
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Family-safe canonical value formatter preserving `IU` (`ACTIVITY`), `mL` (`VOLUME`),
 * and `µg`/`mg`/`g` (`MASS`) without ever mislabeling custom non-mass kinetic compounds.
 */
internal fun formatCanonicalForUnit(canonical: Double, unit: DoseUnit): String {
    val safe = canonical.coerceAtLeast(0.0)
    return DoseQuantity(safe / unit.toCanonicalFactor, unit).formatCompact()
}

/**
 * Formats an estimated overlay concentration/load at glossary CI resolution via
 * [com.noop.ui.glossary.GooseGlossary.formatRoundedEstimate], keeping ASCII spacing
 * around [unit] for readout compatibility.
 */
internal fun formatOverlayGlossaryValue(canonical: Double, unit: DoseUnit): String {
    val displayAmount = canonical.coerceAtLeast(0.0) / unit.toCanonicalFactor
    val rounded = com.noop.ui.glossary.GooseGlossary.formatRoundedEstimate(displayAmount, unit.symbol)
    return rounded.removeSuffix(" est.").replace('\u00A0', ' ')
}

internal fun formatEpochHm(epochSec: Long, zone: ZoneId): String =
    ModelClock.formats.time(epochSec, zone)

internal fun formatDayShort(dayIso: String): String = try {
    ModelClock.formats.dayMonth(LocalDate.parse(dayIso))
} catch (_: Exception) {
    dayIso
}

internal fun formatHalfLifeSummary(spec: PkCompoundSpec): String {
    if (spec.model is KineticModel.PhaseEnvelope) return "Phase window"
    val hl = spec.halfLifeHours ?: return "Non-kinetic"
    val base = formatCompactHours(hl)
    val range = spec.provenance.halfLifeRangeHours?.let {
        " [${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}]"
    }.orEmpty()
    return "Half-life $base$range"
}

internal fun formatPeakTimingSummary(spec: PkCompoundSpec): String = when (val m = spec.model) {
    is KineticModel.Bateman1Comp -> "Peaks after ${formatCompactHours(m.timeToPeakHours)}"
    is KineticModel.BimodalRelease -> "Plateau ${formatCompactHours(m.erLagHours)}–${formatCompactHours(m.erLagHours + m.erDurationHours)}"
    is KineticModel.SaturableEthanol -> "Saturable ADH"
    is KineticModel.TissueSaturation -> "Saturation ${m.maintenanceDaysToSaturation}d"
    is KineticModel.HomeostaticIntake -> m.absorptionWindowHours?.let {
        "Window ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}"
    } ?: "Homeostatic"
    is KineticModel.TissueStore -> "Tissue ${m.steadyStateWeeks.first}–${m.steadyStateWeeks.last}w"
    is KineticModel.PhaseEnvelope -> "Total ${formatCompactHours(m.totalMinMin / 60.0)}–${formatCompactHours(m.totalMaxMin / 60.0)}"
}

internal fun formatCompactHours(hours: Double): String {
    if (!hours.isFinite() || hours < 0.0) return "—"
    return when {
        hours >= 24.0 && abs(hours % 24.0) < 0.01 -> "${(hours / 24.0).roundToInt()}d (${hours.roundToInt()}h)"
        hours >= 10.0 -> "${String.format(Locale.US, "%.0f", hours)}h"
        abs(hours - hours.roundToInt()) < 0.05 -> "${hours.roundToInt()}h"
        else -> "${String.format(Locale.US, "%.2f", hours).trimEnd('0').trimEnd('.')}h"
    }
}

/** Formats ethanol BAC strictly to 2 decimal places (`0.04`) so it never mimics a 3-decimal breathalyzer. */
internal fun formatBac2Dec(bacGdL: Double): String {
    if (!bacGdL.isFinite() || bacGdL <= 0.0) return "0.00"
    return String.format(Locale.US, "%.2f", bacGdL.coerceAtLeast(0.0))
}

/** Formats ethanol BAC population range to 2 decimal places (`0.04–0.05 g/dL` or `0.04 g/dL`). */
internal fun formatBacRange2Dec(lowGdL: Double, nominalGdL: Double, highGdL: Double): String {
    val lo = formatBac2Dec(minOf(lowGdL, nominalGdL, highGdL))
    val hi = formatBac2Dec(maxOf(lowGdL, nominalGdL, highGdL))
    return if (lo == hi) "$lo g/dL" else "$lo–$hi g/dL"
}

/** Formats a population mass/activity/volume range (`42–88 mg` or `64 mg` when collapsed/equal). */
internal fun formatRangeForUnit(
    lowCanonical: Double,
    nominalCanonical: Double,
    highCanonical: Double,
    unit: DoseUnit,
    isCollapsed: Boolean = false,
): String {
    if (isCollapsed) return formatCanonicalForUnit(nominalCanonical, unit)
    val loCanon = minOf(lowCanonical, nominalCanonical, highCanonical).coerceAtLeast(0.0)
    val hiCanon = maxOf(lowCanonical, nominalCanonical, highCanonical).coerceAtLeast(0.0)
    val displayUnit = resolvePreferredDisplayUnit(unit, hiCanon)
    val factor = displayUnit.toCanonicalFactor
    val loVal = formatTrimmedPlotNumber(loCanon / factor)
    val hiVal = formatTrimmedPlotNumber(hiCanon / factor)
    return if (loVal == hiVal) "$loVal ${displayUnit.symbol}" else "$loVal–$hiVal ${displayUnit.symbol}"
}

internal fun pkBedtimeFigure(
    lowCanonical: Double,
    nominalCanonical: Double,
    highCanonical: Double,
    unit: DoseUnit,
    isCollapsed: Boolean = false,
): PkBedtimeFigure {
    val hiCanon = maxOf(lowCanonical, nominalCanonical, highCanonical).coerceAtLeast(0.0)
    val displayUnit = resolvePreferredDisplayUnit(unit, hiCanon)
    val factor = displayUnit.toCanonicalFactor
    val nominal = com.noop.ui.glossary.GooseGlossary.formatRoundedEstimate(nominalCanonical / factor, displayUnit.symbol)
    val nominalPlain = "${formatTrimmedPlotNumber(nominalCanonical / factor)} ${displayUnit.symbol}"
    val range = formatRangeForUnit(lowCanonical, nominalCanonical, highCanonical, unit, isCollapsed)
    return PkBedtimeFigure(nominal, range.takeIf { !isCollapsed && it != nominalPlain })
}

internal fun formatTrimmedPlotNumber(value: Double): String {
    if (!value.isFinite() || value <= 0.0) return "0"
    val rounded = when {
        value >= 20.0 -> String.format(Locale.US, "%.0f", value)
        value >= 1.0 -> String.format(Locale.US, "%.1f", value)
        else -> String.format(Locale.US, "%.2f", value)
    }
    return if (rounded.contains('.')) rounded.trimEnd('0').trimEnd('.') else rounded
}

/**
 * Human-first consumer compound name: displays `"Alcohol"` for Ethanol instead of clinical `"Ethanol"`,
 * stripping parenthetical qualifiers for calm row titles.
 */
internal fun formatConsumerCompoundName(compoundId: String, rawName: String): String =
    com.noop.ui.glossary.GooseGlossary.formatCompoundName(compoundId, rawName)

/**
 * Concise, unambiguous chip label disambiguating route/formulation pairs (`Sema SC` vs `Sema Oral`,
 * `Melatonin IR` vs `Melatonin ER`, `Mg Glycinate` vs `Mg Threonate`) so two selector chips never
 * share an identical truncated label.
 */
internal fun formatPkChipLabel(compoundId: String, rawName: String): String =
    when (compoundId.trim().lowercase(Locale.US)) {
        PkCompoundCatalog.SEMAGLUTIDE_SC.id -> "Semaglutide"
        PkCompoundCatalog.SEMAGLUTIDE_ORAL.id -> "Semaglutide oral"
        PkCompoundCatalog.TIRZEPATIDE_SC.id -> "Tirzepatide"
        PkCompoundCatalog.LIRAGLUTIDE_SC.id -> "Liraglutide"
        PkCompoundCatalog.MELATONIN_IR.id -> "Melatonin IR"
        PkCompoundCatalog.MELATONIN_ER.id -> "Melatonin ER"
        PkCompoundCatalog.MAGNESIUM_GLYCINATE.id -> "Mg Glycinate"
        PkCompoundCatalog.MAGNESIUM_L_THREONATE.id -> "Mg Threonate"
        PkCompoundCatalog.ETHANOL.id -> "Alcohol"
        else -> formatConsumerCompoundName(compoundId, rawName)
    }

internal fun formatPkChipLabel(spec: PkCompoundSpec): String = formatPkChipLabel(spec.id, spec.name)

/**
 * Human-first consumer dose title (Rule #4):
 * - Alcohol with beverage note (e.g. `2× Craft IPA`): `"Alcohol · 2× Craft IPA (28 g)"`
 * - Alcohol without note: `"Alcohol · 28 g"`
 * - Other compounds: `"Caffeine · 110 mg"` or `"Caffeine · unrecorded"`
 */
internal fun formatConsumerDoseTitle(dose: DoseEvent, spec: PkCompoundSpec? = null, nonBreakingUnit: Boolean = false): String =
    com.noop.ui.glossary.GooseGlossary.formatDoseTitle(dose, spec, nonBreakingUnit = nonBreakingUnit)

/** Human-first panel header for curve cards (clinical terms belong in expandable source footer). */
internal fun formatConsumerCurveHeader(curve: PkCurveResult): String = when (curve) {
    is PkCurveResult.EthanolBacCurve -> "Dose taken"
    is PkCurveResult.PhaseEnvelopeCurve -> "Duration phase window"
    is PkCurveResult.SystemicMassCurve -> "Dose taken"
    is PkCurveResult.SaturationTimeline -> "Muscle saturation"
    is PkCurveResult.NonKinetic -> "This dose and its night"
}

/** Source tag badge text for Line 2 of activity rows and Dose Detail subtitle, strictly routed through [GooseSourceLabel]. */
internal fun formatDoseSourceBadge(sourceKind: DoseSourceKind, userModified: Boolean = false): String =
    com.noop.ui.glossary.GooseSourceLabel.doseDetailSourceLabel(sourceKind, userModified)

/** Formats relative note offset from dose timestamp (e.g. `+30m`, `+3h 10m`, `-15m`). */
internal fun formatRelativeOffsetLabel(takenAtEpochSec: Long, noteEpochSec: Long): String {
    val diffMin = (Math.floorDiv(noteEpochSec, 60L) - Math.floorDiv(takenAtEpochSec, 60L)).toInt()
    val sign = if (diffMin < 0) "-" else "+"
    val absMin = abs(diffMin)
    val h = absMin / 60
    val m = absMin % 60
    return when {
        h == 0 -> "$sign${m}m"
        m == 0 -> "$sign${h}h"
        else -> "$sign${h}h ${m}m"
    }
}

/** Formats duration in minutes cleanly (`1h 45m`, `45m`, `3h`). */
internal fun formatMealGapDuration(minutes: Long): String {
    val safe = minutes.coerceAtLeast(0L)
    val h = safe / 60L
    val m = safe % 60L
    return when {
        h == 0L -> "${m}m"
        m == 0L -> "${h}h"
        else -> "${h}h ${m}m"
    }
}

/**
 * Formats the active compound peak summary on `GoosePkScreen` 24H tab (H1):
 * - `PhaseEnvelope` (`dose.wiki CC0`): NEVER displays `mg`; renders `"Peak phase (100% rel.)"`.
 * - `Ethanol`: 2-decimal `"0.04 g/dL peak"`.
 * - Systemic: `"120 mg peak"`.
 */
internal fun formatActiveCompoundPeakSummary(series: Pk24hTraceSeries): String = when {
    series.isPhaseEnvelope -> "Peak phase (${series.peakDisplayValue.roundToInt().coerceIn(0, 100)}% rel.)"
    series.isEthanol -> "${formatBac2Dec(series.peakDisplayValue)} g/dL peak"
    else -> {
        val unitLbl = series.displayUnit?.symbol ?: "mg"
        "${formatPlotYTick(series.peakDisplayValue, unitLbl)} $unitLbl peak"
    }
}

/**
 * Formats the 24H rest-state single-series header line without double-percent (`100% %`) on PhaseEnvelope (L2).
 */
internal fun format24hRestPeakLine(series: Pk24hTraceSeries, yAxisUnitLabel: String): String = when {
    series.isPhaseEnvelope ->
        "${series.compoundName} · ${series.peakDisplayValue.roundToInt().coerceIn(0, 100)}% peak intensity"
    series.isEthanol ->
        "${series.compoundName} · ${formatBac2Dec(series.peakDisplayValue)} g/dL peak"
    else -> {
        val peakTxt = "${formatPlotYTick(series.peakDisplayValue, yAxisUnitLabel)} $yAxisUnitLabel peak"
        val overrideTag = if (series.isUserOverride) " · Personal override" else ""
        "${series.compoundName} · $peakTxt$overrideTag"
    }
}

internal fun formatPlotYTick(value: Double, unitLabel: String): String {
    if (!value.isFinite()) return "—"
    return when {
        unitLabel == "% peak" || unitLabel == "% intensity" || unitLabel == "% of peak" -> "${value.roundToInt()}%"
        unitLabel == "g/dL" -> "${formatBac2Dec(value)} g/dL"
        value >= 100.0 -> String.format(Locale.US, "%.0f", value)
        value >= 10.0 -> String.format(Locale.US, "%.0f", value)
        value >= 1.0 -> String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
        value > 0.0 -> String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        else -> "0"
    }
}

internal fun buildNiceLinearTicks(yMax: Double, steps: Int = 3): List<Double> {
    if (!yMax.isFinite() || yMax <= 0.0) return listOf(0.0)
    val safeSteps = steps.coerceAtLeast(1)
    return (0..safeSteps).map { idx -> (yMax * idx.toDouble()) / safeSteps.toDouble() }
}
