package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.domain.formatDayLabel
import com.noop.ui.biohack.*
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A level or a level's threshold, given in the unit the core solves in (mg, mL or IU). It starts in [unit] and steps down
 * when it is too small for it: `0.35 mg`, `4.2 µg`. Without `est.`, because a threshold is no estimate: a caller that
 * prints a level says so beside it.
 */
internal fun formatCanonicalForUnit(canonical: Double, unit: DoseUnit): String =
    GooseFormatter.level(canonical / unit.toCanonicalFactor, unit, estimated = false).text

/** `21:07` */
internal fun formatEpochHm(epochSec: Long, zone: ZoneId): String = GooseFormatter.time(epochSec, zone)

/** `Tue 22 Dec`, or the text itself when it is not a date. */
internal fun formatDayShort(dayIso: String): String = try {
    formatDayLabel(LocalDate.parse(dayIso))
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

/** `5.5 h`, `7 days`. Some of these are the start of a window and not a half-life, so 0 is a value here: `0 min`. */
internal fun formatCompactHours(hours: Double): String =
    (if (hours == 0.0) GooseFormatter.duration(0.0) else GooseFormatter.halfLife(hours)).text

/** Formats ethanol BAC strictly to 2 decimal places (`0.04`) so it never mimics a 3-decimal breathalyzer. */
internal fun formatBac2Dec(bacGdL: Double): String {
    if (!bacGdL.isFinite() || bacGdL <= 0.0) return "0.00"
    return String.format(Locale.US, "%.2f", bacGdL.coerceAtLeast(0.0))
}

/**
 * A range of blood alcohol: `0.016 to 0.031 g/dL`, or `0.016 g/dL` when both ends read the same. With [estimated] it ends in
 * `est.`; the callers on pages not moved yet do not ask for it. The formatter has no range for blood alcohol, which has no
 * smaller unit, so the lower end's number can stand before the higher end's readout.
 */
internal fun formatBacRange2Dec(lowGdL: Double, nominalGdL: Double, highGdL: Double, estimated: Boolean = false): String {
    val low = GooseFormatter.bloodAlcohol(minOf(lowGdL, nominalGdL, highGdL), estimated)
    val high = GooseFormatter.bloodAlcohol(maxOf(lowGdL, nominalGdL, highGdL), estimated)
    return if (low == high) high.text else "${low.parts[0].number} to ${high.text}"
}

/** The range of a level, given in the unit the core solves in: `42 to 88 mg`, or `64 mg` when it has no width. The lines that hold it say `est.` */
internal fun formatRangeForUnit(
    lowCanonical: Double,
    nominalCanonical: Double,
    highCanonical: Double,
    unit: DoseUnit,
    isCollapsed: Boolean = false,
): String {
    if (isCollapsed) return formatCanonicalForUnit(nominalCanonical, unit)
    val low = minOf(lowCanonical, nominalCanonical, highCanonical)
    val high = maxOf(lowCanonical, nominalCanonical, highCanonical)
    val highText = formatCanonicalForUnit(high, unit)
    if (formatCanonicalForUnit(low, unit) == highText) return highText
    return GooseFormatter.levelRange(low / unit.toCanonicalFactor, high / unit.toCanonicalFactor, unit, estimated = false).text
}

/** What is left at bedtime: `83 mg est.`, then its range unless that says the same. */
internal fun pkBedtimeFigure(
    lowCanonical: Double,
    nominalCanonical: Double,
    highCanonical: Double,
    unit: DoseUnit,
    isCollapsed: Boolean = false,
): PkBedtimeFigure {
    val nominal = GooseFormatter.level(nominalCanonical / unit.toCanonicalFactor, unit).text
    val range = formatRangeForUnit(lowCanonical, nominalCanonical, highCanonical, unit, isCollapsed)
    return PkBedtimeFigure(nominal, range.takeIf { !isCollapsed && it != formatCanonicalForUnit(nominalCanonical, unit) })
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
        ClinicalCatalog.SEMAGLUTIDE_SC.id -> "Semaglutide"
        ClinicalCatalog.SEMAGLUTIDE_ORAL.id -> "Semaglutide oral"
        ClinicalCatalog.TIRZEPATIDE_SC.id -> "Tirzepatide"
        ClinicalCatalog.LIRAGLUTIDE_SC.id -> "Liraglutide"
        ClinicalCatalog.MELATONIN_IR.id -> "Melatonin IR"
        ClinicalCatalog.MELATONIN_ER.id -> "Melatonin ER"
        ClinicalCatalog.MAGNESIUM_GLYCINATE.id -> "Mg Glycinate"
        ClinicalCatalog.MAGNESIUM_L_THREONATE.id -> "Mg Threonate"
        ClinicalCatalog.ETHANOL.id -> "Alcohol"
        else -> formatConsumerCompoundName(compoundId, rawName)
    }

internal fun formatPkChipLabel(spec: PkCompoundSpec): String = formatPkChipLabel(spec.id, spec.name)

/**
 * A dose with its compound: `28 g Alcohol, 2× Craft IPA`, `110 mg Caffeine`, or `Caffeine, amount not recorded`.
 */
/** When a dose was taken, on the clock it was logged on: `21:00`, or `21:00 local time` when that is not the clock [here]. */
@Suppress("UNUSED_PARAMETER")
internal fun formatDoseClock(dose: DoseEvent, here: java.time.ZoneId, dates: com.noop.ui.designsystem.GooseDateFormats): String =
    GooseFormatter.doseTime(dose.takenAtEpochSec, here, dose.utcOffsetSeconds)

/** The 04:00 day a dose belongs to, where it was taken. Travel does not move a dose to another day. */
internal fun doseDay(dose: DoseEvent, here: java.time.ZoneId): java.time.LocalDate =
    com.noop.biohack.logicalDay(java.time.Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(dose.captureZoneOr(here)))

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

/** `1h 45m`, `45 min`, `3h` */
internal fun formatMealGapDuration(minutes: Long): String = GooseFormatter.duration(minutes.coerceAtLeast(0L).toDouble()).text

/**
 * Formats the active compound peak summary on `GoosePkScreen` 24H tab (H1):
 * - `PhaseEnvelope` (`dose.wiki CC0`): NEVER displays `mg`; renders `"Peak phase (100% rel.)"`.
 * - Alcohol: `Peak 0.029 g/dL est.`
 * - An amount: `Peak 120 mg est.`
 */
internal fun formatActiveCompoundPeakSummary(series: Pk24hTraceSeries): String = when {
    series.isPhaseEnvelope -> "Peak phase (${series.peakDisplayValue.roundToInt().coerceIn(0, 100)}% rel.)"
    series.isEthanol -> "Peak ${GooseFormatter.bloodAlcohol(series.peakDisplayValue).text}"
    else -> "Peak ${GooseFormatter.level(series.peakDisplayValue, series.displayUnit ?: DoseUnit.MG).text}"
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
