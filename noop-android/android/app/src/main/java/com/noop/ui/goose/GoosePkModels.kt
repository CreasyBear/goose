package com.noop.ui.goose

import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSolver
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class GoosePkTab(val label: String) {
    BODY_LOAD_24H("24H LOAD"),
    MG_OVERLAY_30_90("30D–90D"),
    CALENDAR("CALENDAR"),
    LEDGER_SCHEDULES("LIBRARY"),
}

enum class PkOverlayWindow(val days: Int, val label: String) {
    D30(30, "30D"),
    D90(90, "90D"),
}

enum class PkBiometricMetric(val label: String, val unit: String) {
    RHR("RHR", "bpm"),
    HRV("HRV", "ms"),
    ;

    /** Honest dual-axis legend label (`RHR (bpm)` / `HRV (ms)`) — never prefixes `MG` next to `mg`. */
    val seriesLegendLabel: String get() = "$label ($unit)"
}

/**
 * Restrained Braun/Leica semantic series roles resolved via `GooseTheme.tokens` in Composables.
 */
enum class PkSeriesColorRole {
    LAB_ACTIVE,
    STRAIN,
    RECOVERY_MID,
    WARNING,
    SLEEP,
    REM,
}

data class PkReferenceLine(
    val value: Double,
    val label: String,
    val colorRole: PkSeriesColorRole,
)

data class PkDoseTick(
    val doseId: String,
    val compoundId: String,
    val xFraction: Float,
    val label: String,
    val colorRole: PkSeriesColorRole,
)

data class Pk24hTraceSeries(
    val compoundId: String,
    val compoundName: String,
    val colorRole: PkSeriesColorRole,
    val displayUnit: DoseUnit?,
    val isEthanol: Boolean,
    val isUserOverride: Boolean,
    val peakDisplayValue: Double,
    /** Pairs of `(xFraction 0..1, plotYValue)` for systemic `A_central` (or MM BAC / `% of Peak`). */
    val centralPoints: List<Pair<Float, Double>>,
    /** Optional dotted `A_total` (depot + central) trace shown only when depot exceeds 5% of total. */
    val totalPoints: List<Pair<Float, Double>> = emptyList(),
    val clearBelowEpochSec: Long? = null,
    val clearThresholdLabel: String? = null,
    val hasUnknownDose: Boolean = false,
    /** Lower bound `(xFraction, plotY)` of `[t½_low, t½_high]` / fast clearance / fast phase ribbon. */
    val lowPoints: List<Pair<Float, Double>> = emptyList(),
    /** Upper bound `(xFraction, plotY)` of `[t½_low, t½_high]` / slow clearance / slow phase ribbon. */
    val highPoints: List<Pair<Float, Double>> = emptyList(),
    /** True iff `USER_OVERRIDE` personal half-life collapsed the population range ribbon to a single trace. */
    val isRibbonCollapsed: Boolean = false,
    val isPhaseEnvelope: Boolean = false,
    val halfLifeRangeHours: ClosedFloatingPointRange<Double>? = null,
    val clearBelowLowEpochSec: Long? = null,
    val clearBelowHighEpochSec: Long? = null,
)

data class Pk24hChartModel(
    val yAxisMode: MultiCompoundYAxisMode,
    val yAxisUnitLabel: String,
    val yMax: Double,
    val yTicks: List<Double>,
    val sampleEpochs: List<Long>,
    val series: List<Pk24hTraceSeries>,
    val availableKineticCompounds: List<Pair<String, String>>,
    val referenceLines: List<PkReferenceLine>,
    val sleepBlockFraction: Pair<Float, Float>?,
    val mealTickFractions: List<Float>,
    val doseTicks: List<PkDoseTick>,
    val headerClearByLabel: String?,
    val ethanolDisclaimer: String?,
    val hasUnknownDose: Boolean,
)

data class Pk24hScrubReadout(
    val index: Int,
    val xFraction: Float,
    val epochSec: Long,
    val timeLabel: String,
    val formattedLine: String,
    val activeYByCompoundId: Map<String, Double>,
)

data class PkOverlayDaySlot(
    val index: Int,
    val dayIso: String,
    val xFraction: Float,
    val pkPeakCanonical: Double,
    val pkMeanCanonical: Double,
    val pkTroughCanonical: Double,
    val pkPctOfSteadyState: Double?,
    val biometricValue: Double?,
    val titrationStepLabel: String?,
    val contextTags: Set<String> = emptySet(),
)

data class PkForecastPlotPoint(
    val epochSec: Long,
    val dayIso: String,
    val xFraction: Float,
    val centralCanonical: Double,
    val isPlannedDoseEpoch: Boolean,
)

data class PkTitrationMarker(
    val dayIso: String,
    val xFraction: Float,
    val stepLabel: String,
    val summary: String,
)

data class PkOverlayChartModel(
    val compoundId: String,
    val compoundName: String,
    val displayUnit: DoseUnit,
    val metric: PkBiometricMetric,
    val windowDays: Int,
    val days: List<PkOverlayDaySlot>,
    val forecastPoints: List<PkForecastPlotPoint>,
    val historyEndXFraction: Float,
    val showForecastTail: Boolean,
    val forecastLabel: String,
    val biometricDomain: Pair<Double, Double>?,
    val biometricTicks: List<Double>,
    val pkMaxCanonical: Double,
    val preStartBaselineMean: Double?,
    val preStartBaselineBand: Pair<Double, Double>?,
    val preStartBaseFormatted: String,
    val current14dFormatted: String,
    val deltaFormatted: String,
    val titrationMarkers: List<PkTitrationMarker>,
    val labelReferenceNote: String?,
    val hasSteadyStateCarryoverAtStart: Boolean,
)

data class PkOverlayScrubReadout(
    val xFraction: Float,
    val dayIso: String,
    val dateLabel: String,
    val isProjected: Boolean,
    val primaryLine: String,
    val biometricYValue: Double?,
    val pkCanonicalValue: Double,
    val contextTags: Set<String> = emptySet(),
)

enum class PkHonestyCardKind {
    CREATINE_SATURATION,
    TISSUE_STORE,
    HOMEOSTATIC_INTAKE,
    ETHANOL_SATURABLE,
    PHASE_ENVELOPE,
}

data class PkHonestyCardModel(
    val compoundId: String,
    val compoundName: String,
    val kind: PkHonestyCardKind,
    val headline: String,
    val detail: String,
    val footer: String,
    val progressFraction: Float? = null,
    val colorRole: PkSeriesColorRole = PkSeriesColorRole.SLEEP,
)

enum class PkQuickPresetCategory(val label: String) {
    STIMULANTS_ALCOHOL("Stimulants & Alcohol"),
    GLP1_SCHEDULE("GLP-1 / Schedule"),
    EVENING_STACK("Evening & Stack"),
}

data class PkQuickPreset(
    val id: String,
    val label: String,
    val subtitle: String,
    val category: PkQuickPresetCategory,
    val compoundId: String,
    val quantity: DoseQuantity,
    val route: Route = Route.ORAL,
    val formulation: Formulation = Formulation.IMMEDIATE_RELEASE,
)

data class PkScheduledDoseSuggestion(
    val scheduleId: String,
    val compoundId: String,
    val compoundName: String,
    val stepIndex: Int,
    val stepLabel: String,
    val quantity: DoseQuantity,
    val route: Route,
    val formulation: Formulation,
    val intervalHours: Double,
    val dueLabel: String,
)

enum class CustomCompoundModelChoice(val label: String) {
    BATEMAN_1COMP("Bateman 1-Comp"),
    HOMEOSTATIC_NON_KINETIC("Homeostatic / Non-Kinetic"),
    TISSUE_STORE("Tissue Store"),
}

data class CustomCompoundValidationResult(
    val isValid: Boolean,
    val spec: PkCompoundSpec?,
    val error: String?,
    val solverSummary: String?,
)

private val PK_HM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val PK_DAY_SHORT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.US)

private val PK_PALETTE_ORDER = listOf(
    PkSeriesColorRole.LAB_ACTIVE,
    PkSeriesColorRole.STRAIN,
    PkSeriesColorRole.RECOVERY_MID,
    PkSeriesColorRole.REM,
    PkSeriesColorRole.WARNING,
    PkSeriesColorRole.SLEEP,
)

internal fun pkSeriesColorRoleFor(compoundId: String, index: Int): PkSeriesColorRole = when (compoundId.lowercase(Locale.US)) {
    PkCompoundCatalog.CAFFEINE.id -> PkSeriesColorRole.RECOVERY_MID
    PkCompoundCatalog.ETHANOL.id -> PkSeriesColorRole.WARNING
    PkCompoundCatalog.SEMAGLUTIDE_SC.id,
    PkCompoundCatalog.SEMAGLUTIDE_ORAL.id,
    PkCompoundCatalog.TIRZEPATIDE_SC.id,
    PkCompoundCatalog.LIRAGLUTIDE_SC.id,
    -> PkSeriesColorRole.LAB_ACTIVE
    PkCompoundCatalog.MELATONIN_IR.id,
    PkCompoundCatalog.MELATONIN_ER.id,
    -> PkSeriesColorRole.REM
    PkCompoundCatalog.L_THEANINE.id -> PkSeriesColorRole.SLEEP
    PkCompoundCatalog.NICOTINE_BUCCAL.id -> PkSeriesColorRole.STRAIN
    else -> PK_PALETTE_ORDER[index % PK_PALETTE_ORDER.size]
}

internal fun resolveCanonicalPkCompoundId(
    rawId: String?,
    catalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
): String? {
    val trimmed = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return PkCompoundCatalog.findByIdOrAlias(trimmed)?.id
        ?: DoseWikiCatalogParser.findByIdOrAlias(catalog, trimmed)?.id
        ?: trimmed
}

/**
 * Splits a merged compound catalog into Tier 1 clinical + user custom profiles vs.
 * CC0 `dose.wiki` phase-envelope reference entries so clinical and reference provenance
 * are never conflated in ledger headers or pickers.
 */
internal fun splitLedgerCompounds(
    allCompounds: List<PkCompoundSpec>,
): Pair<List<PkCompoundSpec>, List<PkCompoundSpec>> {
    val clinicalAndCustom = mutableListOf<PkCompoundSpec>()
    val doseWikiRef = mutableListOf<PkCompoundSpec>()
    for (spec in allCompounds) {
        if (spec.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0) {
            doseWikiRef.add(spec)
        } else {
            clinicalAndCustom.add(spec)
        }
    }
    return clinicalAndCustom to doseWikiRef
}

private val PICKER_NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

/**
 * Filters compounds for compact searchable pickers:
 * - When [query] is blank, returns Tier 1 clinical + user custom profiles plus any recently
 *   logged or currently selected reference compounds so the default chip bar stays lean.
 * - When [query] is non-blank, searches across all 443+ compounds by name, ID, and alias,
 *   ranking exact/prefix and Tier 1 clinical matches first and capping at [maxResults].
 */
internal fun filterCompoundsForPicker(
    allCompounds: List<PkCompoundSpec>,
    query: String,
    recentlyLoggedIds: Set<String> = emptySet(),
    selectedCompoundId: String? = null,
    maxResults: Int = 40,
): List<PkCompoundSpec> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        val recentCanonical = recentlyLoggedIds.mapNotNullTo(mutableSetOf()) {
            resolveCanonicalPkCompoundId(it, allCompounds)?.lowercase(Locale.US)
        }
        val selectedCanonical = resolveCanonicalPkCompoundId(selectedCompoundId, allCompounds)?.lowercase(Locale.US)
        return allCompounds.filter { spec ->
            val idLower = spec.id.lowercase(Locale.US)
            spec.provenance.sourceTier != PkProvenanceTier.DOSEWIKI_CC0 ||
                idLower in recentCanonical ||
                idLower == selectedCanonical
        }
    }

    val qLower = trimmed.lowercase(Locale.US)
    val qNorm = PICKER_NON_ALNUM_REGEX.replace(qLower, "_").trim('_')
    val scored = mutableListOf<Pair<Int, PkCompoundSpec>>()
    for (spec in allCompounds) {
        val nameLower = spec.name.lowercase(Locale.US)
        val idLower = spec.id.lowercase(Locale.US)
        val nameNorm = PICKER_NON_ALNUM_REGEX.replace(nameLower, "_").trim('_')
        val idNorm = PICKER_NON_ALNUM_REGEX.replace(idLower, "_").trim('_')
        val tierBias = if (spec.provenance.sourceTier != PkProvenanceTier.DOSEWIKI_CC0) 0 else 10
        val matchRank = when {
            idLower == qLower || nameLower == qLower || (qNorm.isNotEmpty() && (idNorm == qNorm || nameNorm == qNorm)) -> 0
            nameLower.startsWith(qLower) || idLower.startsWith(qLower) -> 1
            spec.aliases.any { alias ->
                val al = alias.lowercase(Locale.US)
                al == qLower || al.startsWith(qLower) ||
                    (qNorm.isNotEmpty() && PICKER_NON_ALNUM_REGEX.replace(al, "_").trim('_') == qNorm)
            } -> 2
            nameLower.contains(qLower) || idLower.contains(qLower) ||
                (qNorm.isNotEmpty() && (nameNorm.contains(qNorm) || idNorm.contains(qNorm))) -> 3
            spec.aliases.any { alias ->
                val al = alias.lowercase(Locale.US)
                al.contains(qLower) ||
                    (qNorm.isNotEmpty() && PICKER_NON_ALNUM_REGEX.replace(al, "_").trim('_').contains(qNorm))
            } -> 4
            else -> -1
        }
        if (matchRank >= 0) {
            scored.add((matchRank * 20 + tierBias) to spec)
        }
    }
    return scored
        .sortedBy { it.first }
        .take(maxResults.coerceAtLeast(1))
        .map { it.second }
}

/**
 * Family-safe canonical value formatter preserving `IU` (`ACTIVITY`), `mL` (`VOLUME`),
 * and `µg`/`mg`/`g` (`MASS`) without ever mislabeling custom non-mass kinetic compounds.
 */
internal fun formatCanonicalForUnit(canonical: Double, unit: DoseUnit): String {
    val safe = canonical.coerceAtLeast(0.0)
    return DoseQuantity(safe / unit.toCanonicalFactor, unit).formatCompact()
}

internal fun formatEpochHm(epochSec: Long, zone: ZoneId): String =
    Instant.ofEpochSecond(epochSec).atZone(zone).format(PK_HM_FMT)

internal fun formatDayShort(dayIso: String): String = try {
    LocalDate.parse(dayIso).format(PK_DAY_SHORT_FMT)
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
    return "t½ $base$range"
}

internal fun formatTmaxSummary(spec: PkCompoundSpec): String = when (val m = spec.model) {
    is KineticModel.Bateman1Comp -> "Tmax ${formatCompactHours(m.timeToPeakHours)}"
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
internal fun formatConsumerCompoundName(compoundId: String, rawName: String): String {
    if (compoundId.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) ||
        rawName.equals("Ethanol", ignoreCase = true) ||
        rawName.startsWith("Ethanol ", ignoreCase = true)
    ) {
        return "Alcohol"
    }
    return rawName.substringBefore(" (").trim().ifEmpty { rawName }
}

/**
 * Concise, unambiguous chip label disambiguating route/formulation pairs (`Sema SC` vs `Sema Oral`,
 * `Melatonin IR` vs `Melatonin ER`, `Mg Glycinate` vs `Mg Threonate`) so two selector chips never
 * share an identical truncated label.
 */
internal fun formatPkChipLabel(compoundId: String, rawName: String): String =
    when (compoundId.trim().lowercase(Locale.US)) {
        PkCompoundCatalog.SEMAGLUTIDE_SC.id -> "Sema SC"
        PkCompoundCatalog.SEMAGLUTIDE_ORAL.id -> "Sema Oral"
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
 * Resolves the canonical set of compound IDs that have `>= 1` logged dose in [allDoses].
 */
internal fun resolveLoggedCompoundIds(
    allDoses: List<DoseEvent>,
    catalog: List<PkCompoundSpec>,
): Set<String> = allDoses
    .asSequence()
    .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
    .toSet()

/**
 * Selects only compounds the wearer has actually logged (`>= 1` dose) for the `30D–90D` overlay,
 * prioritizing GLP-1/incretins and long-acting regimens first so unlogged compounds never render
 * flat `0 µg` noise charts.
 */
internal fun selectLoggedOverlayCompounds(
    allCompounds: List<PkCompoundSpec>,
    allDoses: List<DoseEvent>,
): List<PkCompoundSpec> {
    if (allDoses.isEmpty()) return emptyList()
    val loggedIds = resolveLoggedCompoundIds(allDoses, allCompounds)
    if (loggedIds.isEmpty()) return emptyList()
    val loggedSpecs = allCompounds.filter { it.id in loggedIds }
    val glp1 = loggedSpecs.filter { it.category == PkCompoundCategory.GLP1_INCRETIN }
    val longActing = loggedSpecs.filter {
        it.category != PkCompoundCategory.GLP1_INCRETIN && (it.halfLifeHours ?: 0.0) > 24.0
    }
    val other = loggedSpecs.filter {
        it.category != PkCompoundCategory.GLP1_INCRETIN && (it.halfLifeHours ?: 0.0) <= 24.0
    }
    return (glp1 + longActing + other).distinctBy { it.id }
}

/**
 * Human-first consumer dose title (Rule #4):
 * - Alcohol with beverage note (e.g. `2× Craft IPA`): `"Alcohol · 2× Craft IPA (28 g)"`
 * - Alcohol without note: `"Alcohol · 28 g"`
 * - Other compounds: `"Caffeine · 110 mg"` or `"Caffeine · unrecorded"`
 */
internal fun formatConsumerDoseTitle(dose: DoseEvent, spec: PkCompoundSpec? = null): String {
    val cid = spec?.id ?: dose.compoundId
    val displayName = formatConsumerCompoundName(cid, spec?.name ?: dose.compoundName)
    val qty = if (dose.doseUnknown) {
        "unrecorded"
    } else {
        DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
    }
    val isEthanol = cid.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) ||
        spec?.model is KineticModel.SaturableEthanol
    val cleanNote = dose.note.trim()
    return if (isEthanol && cleanNote.isNotEmpty() && !cleanNote.equals(displayName, ignoreCase = true)) {
        val beverage = cleanNote.substringBefore(" ·").trim().take(36)
        if (beverage.isNotEmpty()) "$displayName · $beverage ($qty)" else "$displayName · $qty"
    } else {
        "$displayName · $qty"
    }
}

/** Human-first panel header for curve cards (clinical terms belong in expandable source footer). */
internal fun formatConsumerCurveHeader(curve: PkCurveResult): String = when (curve) {
    is PkCurveResult.EthanolBacCurve -> "Clearance estimate"
    is PkCurveResult.PhaseEnvelopeCurve -> "Duration phase window"
    is PkCurveResult.SystemicMassCurve -> "Active load curve"
    is PkCurveResult.SaturationTimeline -> "Muscle saturation"
    is PkCurveResult.NonKinetic -> "Intake record"
}

/** Source tag badge text for Line 2 of activity rows and Dose Detail subtitle. */
internal fun formatDoseSourceBadge(sourceKind: DoseSourceKind, userModified: Boolean = false): String {
    val base = sourceKind.label
    val isFood = sourceKind == DoseSourceKind.FOOD_LOG_MEASURED || sourceKind == DoseSourceKind.FOOD_LOG_ESTIMATED
    return if (isFood && userModified) "Food log · edited" else base
}

/** Formats relative note offset from dose timestamp (e.g. `+30m`, `+3h 10m`, `-15m`). */
internal fun formatRelativeOffsetLabel(takenAtEpochSec: Long, noteEpochSec: Long): String {
    val diffMin = ((noteEpochSec - takenAtEpochSec) / 60L).toInt()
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

/**
 * Builds the pure JVM 24-hour oscilloscope chart model from [snapshot].
 *
 * Enforces Owner Design Choice #4:
 * - 1 active/selected kinetic compound -> `EXACT_SINGLE_COMPOUND` (`mg` / `µg` / `g` / `g/dL`).
 * - 2+ active/selected kinetic compounds -> non-stacked `NORMALIZED_PCT_OF_PEAK` (`0..100%`).
 */
internal data class PkActiveKineticEntry(
    val spec: PkCompoundSpec,
    val curve: PkCurveResult,
    val colorRole: PkSeriesColorRole,
    val isWeeklyDepot: Boolean,
)

internal fun resolveActiveKineticPkEntries(snapshot: Pk24hSnapshot): List<PkActiveKineticEntry> {
    val specsById = snapshot.allCompounds.associateBy { it.id }

    val allKineticEntries = mutableListOf<PkActiveKineticEntry>()
    var colorIdx = 0
    for ((cid, result) in snapshot.curvesByCompoundId) {
        val spec = specsById[cid] ?: continue
        val isActive = when (result) {
            is PkCurveResult.SystemicMassCurve -> result.peakCanonical > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.EthanolBacCurve -> result.peakMichaelisMentenBacGdL > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.PhaseEnvelopeCurve -> result.peakIntensity > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.SaturationTimeline,
            is PkCurveResult.NonKinetic,
            -> false
        }
        if (isActive) {
            allKineticEntries.add(PkActiveKineticEntry(spec, result, pkSeriesColorRoleFor(spec.id, colorIdx++),
                GooseUnifiedDayProfileMath.isWeeklyDepotSpec(spec)))
        }
    }
    return allKineticEntries
}

internal fun buildPk24hChartModel(
    snapshot: Pk24hSnapshot,
    selectedCompoundIds: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault(),
): Pk24hChartModel {
    val spanSec = (snapshot.windowEndEpochSec - snapshot.windowStartEpochSec).coerceAtLeast(1L).toDouble()
    fun xFrac(epochSec: Long): Float =
        ((epochSec - snapshot.windowStartEpochSec).toDouble() / spanSec).toFloat().coerceIn(0f, 1f)

    val allKineticEntries = resolveActiveKineticPkEntries(snapshot)

    val availableCompounds = allKineticEntries.map {
        it.spec.id to formatConsumerCompoundName(it.spec.id, it.spec.name)
    }
    val filteredEntries = if (selectedCompoundIds.isEmpty()) {
        allKineticEntries
    } else {
        allKineticEntries.filter { it.spec.id in selectedCompoundIds }.ifEmpty { allKineticEntries }
    }

    val yAxisMode = if (filteredEntries.size <= 1) {
        MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND
    } else {
        MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK
    }

    val sampleEpochs = when (val firstRes = filteredEntries.firstOrNull()?.curve) {
        is PkCurveResult.SystemicMassCurve -> firstRes.points.map { it.epochSec }
        is PkCurveResult.EthanolBacCurve -> firstRes.points.map { it.epochSec }
        is PkCurveResult.PhaseEnvelopeCurve -> firstRes.points.map { it.epochSec }
        else -> emptyList()
    }

    val traceSeries = mutableListOf<Pk24hTraceSeries>()
    val referenceLines = mutableListOf<PkReferenceLine>()
    var yAxisUnitLabel = "mg"
    var rawMaxY = 0.0
    var headerClearBy: String? = null
    var ethanolDisclaimer: String? = null
    var hasUnknown = false

    for (entry in filteredEntries) {
        val spec = entry.spec
        when (val res = entry.curve) {
            is PkCurveResult.SystemicMassCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                val displayUnit = resolvePreferredDisplayUnit(res.displayUnit, res.peakCanonical)
                val factor = displayUnit.toCanonicalFactor
                val peakDisplay = res.peakCanonical / factor

                val centralPts: List<Pair<Float, Double>>
                val lowPts: List<Pair<Float, Double>>
                val highPts: List<Pair<Float, Double>>
                val totalPts: List<Pair<Float, Double>>
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) {
                    yAxisUnitLabel = displayUnit.symbol
                    centralPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.centralCanonical / factor) }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralLowCanonical ?: pt.centralCanonical) / factor)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralHighCanonical ?: pt.centralCanonical) / factor)
                    }
                    val hasMeaningfulDepot = res.points.any { pt ->
                        pt.totalCanonical > 1e-6 && (pt.depotCanonical / pt.totalCanonical) > 0.05
                    }
                    totalPts = if (hasMeaningfulDepot) {
                        res.points.map { pt -> xFrac(pt.epochSec) to (pt.totalCanonical / factor) }
                    } else {
                        emptyList()
                    }
                    val seriesTop = maxOf(
                        centralPts.maxOfOrNull { it.second } ?: 0.0,
                        highPts.maxOfOrNull { it.second } ?: 0.0,
                        totalPts.maxOfOrNull { it.second } ?: 0.0,
                    )
                    if (seriesTop > rawMaxY) rawMaxY = seriesTop

                    spec.bedtimeCautionCanonicalMg?.let { cautionMg ->
                        val v = cautionMg / factor
                        referenceLines.add(
                            PkReferenceLine(
                                value = v,
                                label = formatCanonicalForUnit(cautionMg, displayUnit),
                                colorRole = PkSeriesColorRole.RECOVERY_MID,
                            ),
                        )
                        if (v * 1.15 > rawMaxY) rawMaxY = v * 1.15
                    }
                    spec.bedtimeHighRiskCanonicalMg?.let { highMg ->
                        val v = highMg / factor
                        if (rawMaxY >= v * 0.8) {
                            referenceLines.add(
                                PkReferenceLine(
                                    value = v,
                                    label = formatCanonicalForUnit(highMg, displayUnit),
                                    colorRole = PkSeriesColorRole.WARNING,
                                ),
                            )
                            if (v * 1.05 > rawMaxY) rawMaxY = v * 1.05
                        }
                    }
                } else {
                    yAxisUnitLabel = "% peak"
                    val peakScale = res.peakCanonical.coerceAtLeast(1e-9)
                    centralPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralCanonical / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.centralLowCanonical ?: pt.centralCanonical) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.centralHighCanonical ?: pt.centralCanonical) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    totalPts = emptyList()
                    rawMaxY = 100.0
                }

                val thresholdLabel = (spec.clearanceThresholdCanonical ?: spec.bedtimeCautionCanonicalMg)?.let { th ->
                    "<${formatCanonicalForUnit(th, displayUnit)}"
                }
                val clearTs = res.clearBelowThresholdEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && clearTs != null) {
                    val hm = formatEpochHm(clearTs, zone)
                    headerClearBy = if (thresholdLabel != null) "Clear $thresholdLabel by $hm" else "Clear by $hm"
                }

                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        colorRole = entry.colorRole,
                        displayUnit = displayUnit,
                        isEthanol = false,
                        isUserOverride = res.provenanceTier == PkProvenanceTier.USER_OVERRIDE || spec.isUserOverride,
                        peakDisplayValue = peakDisplay,
                        centralPoints = centralPts,
                        totalPoints = totalPts,
                        clearBelowEpochSec = clearTs,
                        clearThresholdLabel = thresholdLabel,
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = res.isRibbonCollapsed,
                        isPhaseEnvelope = false,
                        halfLifeRangeHours = res.halfLifeRangeHoursUsed,
                        clearBelowLowEpochSec = res.clearBelowLowEpochSec,
                        clearBelowHighEpochSec = res.clearBelowHighEpochSec,
                    ),
                )
            }
            is PkCurveResult.EthanolBacCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                ethanolDisclaimer = res.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER }
                val peakBac = res.peakMichaelisMentenBacGdL
                val centralPts: List<Pair<Float, Double>>
                val lowPts: List<Pair<Float, Double>>
                val highPts: List<Pair<Float, Double>>
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) {
                    yAxisUnitLabel = "g/dL"
                    val clearThresh = (spec.model as? KineticModel.SaturableEthanol)?.clearThresholdGdL
                        ?: PkEthanolModel.DEFAULT_CLEAR_THRESHOLD_GDL
                    referenceLines.add(
                        PkReferenceLine(
                            value = clearThresh,
                            label = "${formatBac2Dec(clearThresh)} g/dL",
                            colorRole = PkSeriesColorRole.WARNING,
                        ),
                    )
                    centralPts = res.points.map { pt -> xFrac(pt.epochSec) to pt.michaelisMentenGdL }
                    lowPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.mmLowGdL ?: pt.michaelisMentenGdL) }
                    highPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.mmHighGdL ?: pt.michaelisMentenGdL) }
                    val maxEthY = maxOf(
                        peakBac,
                        highPts.maxOfOrNull { it.second } ?: 0.0,
                        clearThresh * 2.0,
                    )
                    if (maxEthY > rawMaxY) rawMaxY = maxEthY
                } else {
                    yAxisUnitLabel = "% peak"
                    rawMaxY = 100.0
                    val peakScale = peakBac.coerceAtLeast(1e-9)
                    centralPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.michaelisMentenGdL / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.mmLowGdL ?: pt.michaelisMentenGdL) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.mmHighGdL ?: pt.michaelisMentenGdL) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                }
                val clearTs = res.clearedByEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && clearTs != null) {
                    headerClearBy = "Cleared by ${formatEpochHm(clearTs, zone)}"
                }
                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = formatConsumerCompoundName(spec.id, spec.name),
                        colorRole = entry.colorRole,
                        displayUnit = null,
                        isEthanol = true,
                        isUserOverride = false,
                        peakDisplayValue = peakBac,
                        centralPoints = centralPts,
                        clearBelowEpochSec = clearTs,
                        clearThresholdLabel = "0.01 g/dL",
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = false,
                        isPhaseEnvelope = false,
                        clearBelowLowEpochSec = res.clearedByFastEpochSec,
                        clearBelowHighEpochSec = res.clearedBySlowEpochSec,
                    ),
                )
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                yAxisUnitLabel = if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) "% intensity" else "% peak"
                rawMaxY = 100.0
                val centralPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to (pt.centralCanonical * 100.0).coerceIn(0.0, 100.0)
                }
                val lowPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to ((pt.centralLowCanonical ?: pt.centralCanonical) * 100.0).coerceIn(0.0, 100.0)
                }
                val highPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to ((pt.centralHighCanonical ?: pt.centralCanonical) * 100.0).coerceIn(0.0, 100.0)
                }
                val endTs = res.offsetEndNominalEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && endTs != null) {
                    headerClearBy = "Phase ends ~${formatEpochHm(endTs, zone)}"
                }
                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        colorRole = entry.colorRole,
                        displayUnit = null,
                        isEthanol = false,
                        isUserOverride = false,
                        peakDisplayValue = (res.peakIntensity * 100.0).coerceIn(0.0, 100.0),
                        centralPoints = centralPts,
                        clearBelowEpochSec = endTs,
                        clearThresholdLabel = "Phase window",
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = false,
                        isPhaseEnvelope = true,
                        clearBelowLowEpochSec = res.offsetEndFastEpochSec,
                        clearBelowHighEpochSec = res.offsetEndSlowEpochSec,
                    ),
                )
            }
            is PkCurveResult.SaturationTimeline,
            is PkCurveResult.NonKinetic,
            -> Unit
        }
    }

    val isPercentAxis = yAxisMode == MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK || yAxisUnitLabel == "% intensity"
    val yMax = if (isPercentAxis) {
        100.0
    } else {
        if (rawMaxY > 0.0) rawMaxY * 1.12 else 100.0
    }
    val yTicks = if (isPercentAxis) {
        listOf(0.0, 50.0, 100.0)
    } else {
        buildNiceLinearTicks(yMax, steps = 3)
    }

    val sleepBlock = snapshot.nocturnalNadir.let { n ->
        val s = n.sleepStartEpochSec
        val e = n.sleepEndEpochSec
        if (s != null && e != null && e > s && e >= snapshot.windowStartEpochSec && s <= snapshot.windowEndEpochSec) {
            val f1 = xFrac(s.coerceIn(snapshot.windowStartEpochSec, snapshot.windowEndEpochSec))
            val f2 = xFrac(e.coerceIn(snapshot.windowStartEpochSec, snapshot.windowEndEpochSec))
            if (f2 > f1 + 0.005f) f1 to f2 else null
        } else null
    }

    val mealTicks = snapshot.mealEpochsSec
        .filter { it in snapshot.windowStartEpochSec..snapshot.windowEndEpochSec }
        .map { xFrac(it) }

    val activeIds = filteredEntries.map { it.spec.id }.toSet()
    val colorById = filteredEntries.associate { it.spec.id to it.colorRole }
    val doseTicks = snapshot.todayDoses
        .mapNotNull { ev ->
            val resolvedId = PkCompoundCatalog.findByIdOrAlias(ev.compoundId)?.id
                ?: DoseWikiCatalogParser.findByIdOrAlias(snapshot.allCompounds, ev.compoundId)?.id
                ?: ev.compoundId
            if (activeIds.isNotEmpty() && resolvedId !in activeIds) return@mapNotNull null
            val qty = if (ev.doseUnknown) "unrecorded" else DoseQuantity(ev.doseAmount, ev.doseUnit).formatCompact()
            PkDoseTick(
                doseId = ev.id,
                compoundId = resolvedId,
                xFraction = xFrac(ev.takenAtEpochSec),
                label = "${ev.compoundName} $qty",
                colorRole = colorById[resolvedId] ?: PkSeriesColorRole.LAB_ACTIVE,
            )
        }

    return Pk24hChartModel(
        yAxisMode = yAxisMode,
        yAxisUnitLabel = yAxisUnitLabel,
        yMax = yMax,
        yTicks = yTicks,
        sampleEpochs = sampleEpochs,
        series = traceSeries,
        availableKineticCompounds = availableCompounds,
        referenceLines = referenceLines,
        sleepBlockFraction = sleepBlock,
        mealTickFractions = mealTicks,
        doseTicks = doseTicks,
        headerClearByLabel = headerClearBy,
        ethanolDisclaimer = ethanolDisclaimer,
        hasUnknownDose = hasUnknown,
    )
}

internal fun resolvePreferredDisplayUnit(defaultUnit: DoseUnit, peakCanonical: Double): DoseUnit {
    if (defaultUnit.family != UnitFamily.MASS) return defaultUnit
    return when {
        defaultUnit == DoseUnit.MCG || (peakCanonical > 0.0 && peakCanonical < 1.0) -> DoseUnit.MCG
        defaultUnit == DoseUnit.G && peakCanonical >= 1_000.0 -> DoseUnit.G
        else -> DoseUnit.MG
    }
}

/** Pure hit math mapping normalized plot fraction `[0, 1]` to canonical sample index. */
internal fun resolve24hScrubIndex(xFraction: Float, sampleCount: Int): Int {
    if (sampleCount <= 1) return 0
    return (xFraction.coerceIn(0f, 1f) * (sampleCount - 1).toFloat()).roundToInt().coerceIn(0, sampleCount - 1)
}

/**
 * Formats the live monospace cursor readout at [index]:
 * - Single systemic: `"14:45 · 173 mg active · 3 mg depot · Clear <50 mg by 00:44"`
 * - Single ethanol: `"20:30 · 0.038 g/dL est. · Cleared by 23:00"`
 * - Multi-compound: `"14:45 · Caffeine 86% · L-Theanine 42%"`
 */
internal fun build24hScrubReadout(
    model: Pk24hChartModel,
    snapshot: Pk24hSnapshot,
    index: Int,
    zone: ZoneId = ZoneId.systemDefault(),
): Pk24hScrubReadout? {
    if (model.sampleEpochs.isEmpty() || model.series.isEmpty()) return null
    val clamped = index.coerceIn(0, model.sampleEpochs.lastIndex)
    val epochSec = model.sampleEpochs[clamped]
    val timeLabel = formatEpochHm(epochSec, zone)
    val xFrac = model.series.first().centralPoints.getOrNull(clamped)?.first
        ?: (clamped.toFloat() / model.sampleEpochs.lastIndex.coerceAtLeast(1).toFloat())

    val activeY = linkedMapOf<String, Double>()
    for (s in model.series) {
        val y = s.centralPoints.getOrNull(clamped)?.second ?: continue
        activeY[s.compoundId] = y
    }

    val line = if (model.yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && model.series.size == 1) {
        val single = model.series.first()
        when (val curve = snapshot.curvesByCompoundId[single.compoundId]) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val unit = single.displayUnit ?: curve.displayUnit
                val activeStr = formatCanonicalForUnit(pt?.centralCanonical ?: 0.0, unit)
                val depotCanonical = pt?.depotCanonical ?: 0.0
                val showDepot = depotCanonical >= 0.005 * (pt?.totalCanonical ?: 0.0) && depotCanonical > 1e-4
                val parts = mutableListOf(timeLabel, "$activeStr active")
                if (!curve.isRibbonCollapsed && pt?.centralLowCanonical != null && pt.centralHighCanonical != null) {
                    val rangeStr = formatRangeForUnit(
                        lowCanonical = pt.centralLowCanonical!!,
                        nominalCanonical = pt.centralCanonical,
                        highCanonical = pt.centralHighCanonical!!,
                        unit = unit,
                        isCollapsed = false,
                    )
                    if (rangeStr != activeStr) {
                        parts.add("pop. $rangeStr")
                    }
                }
                if (showDepot) {
                    val depotStr = formatCanonicalForUnit(depotCanonical, unit)
                    parts.add("$depotStr depot")
                }
                single.clearBelowEpochSec?.let { clearTs ->
                    val hm = formatEpochHm(clearTs, zone)
                    val th = single.clearThresholdLabel
                    parts.add(if (th != null) "Clear $th by $hm" else "Clear by $hm")
                }
                parts.joinToString(" · ")
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val nom = pt?.michaelisMentenGdL ?: 0.0
                val lo = pt?.mmLowGdL ?: nom
                val hi = pt?.mmHighGdL ?: nom
                val parts = mutableListOf(
                    timeLabel,
                    "${formatBacRange2Dec(lo, nom, hi)} est.",
                )
                curve.clearedByEpochSec?.let { clearTs ->
                    parts.add("Cleared by ${formatEpochHm(clearTs, zone)}")
                }
                parts.joinToString(" · ")
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val pct = ((pt?.centralCanonical ?: 0.0) * 100.0).roundToInt().coerceIn(0, 100)
                val parts = mutableListOf(timeLabel, "$pct% rel. intensity")
                curve.offsetEndNominalEpochSec?.let { endTs ->
                    parts.add("Ends ~${formatEpochHm(endTs, zone)}")
                }
                parts.joinToString(" · ")
            }
            else -> timeLabel
        }
    } else {
        val segs = model.series.take(3).map { s ->
            val pct = (s.centralPoints.getOrNull(clamped)?.second ?: 0.0).roundToInt()
            val shortName = s.compoundName.substringBefore(" (")
            "$shortName $pct%"
        }
        (listOf(timeLabel) + segs).joinToString(" · ")
    }

    return Pk24hScrubReadout(
        index = clamped,
        xFraction = xFrac,
        epochSec = epochSec,
        timeLabel = timeLabel,
        formattedLine = line,
        activeYByCompoundId = activeY,
    )
}

/**
 * Builds the 30d/90d longitudinal accumulation + nocturnal RHR/HRV overlay model from [snapshot].
 * Clearly separates confirmed historical doses (`x <= historyEndXFraction`) from optional
 * 14-day dashed future forecast tail (`"Projected if adherent"`).
 */
internal fun buildPkOverlayChartModel(
    snapshot: PkOverlaySnapshot,
    metric: PkBiometricMetric,
    showForecast: Boolean,
    dayContextTagsByIso: Map<String, Set<String>> = emptyMap(),
): PkOverlayChartModel {
    val overlayDays = snapshot.overlay.days
    val forecastTail = if (showForecast) snapshot.forecastTail else null
    val hasForecast = forecastTail != null && forecastTail.points.size >= 2
    val forecastDaysCount = if (hasForecast && forecastTail != null) {
        max(1, ((forecastTail.endEpochSec - forecastTail.startEpochSec) / 86_400L).toInt())
    } else {
        0
    }

    val historySpan = max(1, overlayDays.size - 1)
    val totalSpan = (historySpan + forecastDaysCount).coerceAtLeast(1).toFloat()
    val historyEndX = if (hasForecast) (historySpan.toFloat() / totalSpan).coerceIn(0.4f, 0.92f) else 1f

    val ssPeak = (snapshot.compound.model as? KineticModel.Bateman1Comp)?.let { m ->
        val interval = m.typicalIntervalHours ?: return@let null
        val latestDose = snapshot.confirmedDoses
            .filter { !it.doseUnknown && it.doseAmount > 0.0 }
            .maxByOrNull { it.takenAtEpochSec }
            ?: return@let null
        com.noop.biohack.pk.PkSteadyState.evaluateSteadyState(
            doseCanonical = latestDose.toPkDoseInput().quantity.toCanonical(),
            bioavailability = m.bioavailability,
            halfLifeHours = m.halfLifeHours,
            timeToPeakHours = m.timeToPeakHours,
            intervalHours = interval,
        ).steadyStatePeakCanonical
    }

    val daySlots = overlayDays.mapIndexed { idx, pt ->
        val xFrac = if (overlayDays.size <= 1) {
            0f
        } else {
            (idx.toFloat() / (overlayDays.size - 1).toFloat()) * historyEndX
        }
        val bio = when (metric) {
            PkBiometricMetric.RHR -> pt.restingHrBpm
            PkBiometricMetric.HRV -> pt.hrvMs
        }
        val pctSs = if (ssPeak != null && ssPeak > 1e-6) {
            ((pt.pkPeakCanonical / ssPeak) * 100.0).coerceIn(0.0, 150.0)
        } else {
            null
        }
        PkOverlayDaySlot(
            index = idx,
            dayIso = pt.dayIso,
            xFraction = xFrac,
            pkPeakCanonical = pt.pkPeakCanonical,
            pkMeanCanonical = pt.pkMeanCanonical,
            pkTroughCanonical = pt.pkTroughCanonical,
            pkPctOfSteadyState = pctSs,
            biometricValue = bio,
            titrationStepLabel = pt.titrationStepLabel,
            contextTags = dayContextTagsByIso[pt.dayIso].orEmpty(),
        )
    }

    val forecastPlotPoints = if (hasForecast && forecastTail != null) {
        val fSpan = (forecastTail.endEpochSec - forecastTail.startEpochSec).coerceAtLeast(1L).toDouble()
        val plannedSet = forecastTail.plannedDoseEpochsSec.toSet()
        forecastTail.points.map { pt ->
            val rel = ((pt.epochSec - forecastTail.startEpochSec).toDouble() / fSpan).toFloat().coerceIn(0f, 1f)
            val x = historyEndX + rel * (1f - historyEndX)
            val dayIso = Instant.ofEpochSecond(pt.epochSec).atZone(ZoneOffset.UTC).toLocalDate().toString()
            val nearPlanned = plannedSet.any { abs(it - pt.epochSec) <= 3_600L }
            PkForecastPlotPoint(
                epochSec = pt.epochSec,
                dayIso = dayIso,
                xFraction = x,
                centralCanonical = pt.centralCanonical,
                isPlannedDoseEpoch = nearPlanned,
            )
        }
    } else {
        emptyList()
    }

    val preBase = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.preStartBaselineRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.preStartBaselineHrvMs
    }
    val cur14d = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.recent14dMeanRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.recent14dMeanHrvMs
    }
    val delta = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.deltaRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.deltaHrvMs
    }

    val measuredBioValues = daySlots.mapNotNull { it.biometricValue?.takeIf { v -> v.isFinite() } }
    val bioDomain = if (measuredBioValues.isNotEmpty()) {
        val minV = measuredBioValues.minOrNull()!!
        val maxV = measuredBioValues.maxOrNull()!!
        val pad = max(if (metric == PkBiometricMetric.RHR) 2.5 else 6.0, (maxV - minV) * 0.18)
        (minV - pad).coerceAtLeast(0.0) to (maxV + pad)
    } else {
        null
    }
    val bioTicks = bioDomain?.let { (lo, hi) ->
        listOf(lo, (lo + hi) * 0.5, hi)
    }.orEmpty()

    val baselineBand = preBase?.let { base ->
        val halfBand = if (metric == PkBiometricMetric.RHR) 1.5 else 5.0
        (base - halfBand).coerceAtLeast(0.0) to (base + halfBand)
    }

    val pkMax = maxOf(
        daySlots.maxOfOrNull { it.pkPeakCanonical } ?: 0.0,
        forecastPlotPoints.maxOfOrNull { it.centralCanonical } ?: 0.0,
        1e-6,
    ) * 1.12

    val markers = daySlots.mapIndexedNotNull { idx, slot ->
        val step = slot.titrationStepLabel ?: return@mapIndexedNotNull null
        val weekNum = (idx / 7) + 1
        val deltaNote = delta?.let { d ->
            val sign = if (d >= 0.0) "+" else ""
            " · ${metric.label} $sign${String.format(Locale.US, "%.1f", d)} ${metric.unit} vs base"
        }.orEmpty()
        PkTitrationMarker(
            dayIso = slot.dayIso,
            xFraction = slot.xFraction,
            stepLabel = step,
            summary = "W$weekNum · $step$deltaNote",
        )
    }

    val labelRefNote = when (snapshot.compound.category) {
        PkCompoundCategory.GLP1_INCRETIN -> "FDA label trial mean: +1–4 bpm RHR · Reference telemetry only"
        else -> snapshot.compound.qualitativeNotes.takeIf { it.isNotBlank() }?.substringBefore(".")
    }

    val displayUnit = resolvePreferredDisplayUnit(snapshot.compound.defaultDose.unit, pkMax)
    val leftEdgePeak = daySlots.firstOrNull()?.pkPeakCanonical ?: 0.0
    val leftEdgeTrough = daySlots.firstOrNull()?.pkTroughCanonical ?: 0.0

    return PkOverlayChartModel(
        compoundId = snapshot.compound.id,
        compoundName = snapshot.compound.name,
        displayUnit = displayUnit,
        metric = metric,
        windowDays = snapshot.windowDays,
        days = daySlots,
        forecastPoints = forecastPlotPoints,
        historyEndXFraction = historyEndX,
        showForecastTail = hasForecast,
        forecastLabel = forecastTail?.label ?: PkForecast.PROJECTED_ADHERENT_LABEL,
        biometricDomain = bioDomain,
        biometricTicks = bioTicks,
        pkMaxCanonical = pkMax,
        preStartBaselineMean = preBase,
        preStartBaselineBand = baselineBand,
        preStartBaseFormatted = formatBiometricStat(preBase, metric.unit),
        current14dFormatted = formatBiometricStat(cur14d, metric.unit),
        deltaFormatted = formatBiometricDelta(delta, metric.unit),
        titrationMarkers = markers,
        labelReferenceNote = labelRefNote,
        hasSteadyStateCarryoverAtStart = leftEdgeTrough > 1e-4 || leftEdgePeak > 1e-4,
    )
}

private fun formatBiometricStat(value: Double?, unit: String): String {
    if (value == null || !value.isFinite()) return "—"
    return "${String.format(Locale.US, "%.1f", value)} $unit"
}

private fun formatBiometricDelta(delta: Double?, unit: String): String {
    if (delta == null || !delta.isFinite()) return "—"
    val sign = if (delta >= 0.0) "+" else ""
    return "$sign${String.format(Locale.US, "%.1f", delta)} $unit"
}

/** Resolves synchronized scrub readout across historical days and optional 14-day dashed forecast tail. */
internal fun buildOverlayScrubReadout(
    model: PkOverlayChartModel,
    xFraction: Float,
): PkOverlayScrubReadout? {
    val clampedX = xFraction.coerceIn(0f, 1f)
    if (model.showForecastTail && clampedX > model.historyEndXFraction && model.forecastPoints.isNotEmpty()) {
        val nearest = model.forecastPoints.minByOrNull { abs(it.xFraction - clampedX) } ?: return null
        val loadStr = formatCanonicalForUnit(nearest.centralCanonical, model.displayUnit)
        return PkOverlayScrubReadout(
            xFraction = nearest.xFraction,
            dayIso = nearest.dayIso,
            dateLabel = formatDayShort(nearest.dayIso),
            isProjected = true,
            primaryLine = "${model.forecastLabel} · $loadStr est.",
            biometricYValue = null,
            pkCanonicalValue = nearest.centralCanonical,
        )
    }

    if (model.days.isEmpty()) return null
    val nearest = model.days.minByOrNull { abs(it.xFraction - clampedX) } ?: return null
    val bioStr = nearest.biometricValue?.let { v ->
        val deltaPart = model.preStartBaselineMean?.let { base ->
            val d = v - base
            val sign = if (d >= 0.0) "+" else ""
            " ($sign${String.format(Locale.US, "%.1f", d)} vs base)"
        }.orEmpty()
        "${model.metric.label} ${String.format(Locale.US, "%.0f", v)} ${model.metric.unit}$deltaPart"
    } ?: "${model.metric.label} —"

    val pkPart = nearest.pkPctOfSteadyState?.let { pct ->
        "${pct.roundToInt()}% SS"
    } ?: "${formatCanonicalForUnit(nearest.pkPeakCanonical, model.displayUnit)} peak"

    val stepPart = nearest.titrationStepLabel?.let { " · $it" }.orEmpty()

    val tagPart = if (nearest.contextTags.isNotEmpty()) {
        " · " + nearest.contextTags.take(2).joinToString(" · ") { PkDayContextTag.displayLabel(it) }
    } else {
        ""
    }

    return PkOverlayScrubReadout(
        xFraction = nearest.xFraction,
        dayIso = nearest.dayIso,
        dateLabel = formatDayShort(nearest.dayIso),
        isProjected = false,
        primaryLine = "$bioStr · $pkPart$stepPart$tagPart",
        biometricYValue = nearest.biometricValue,
        pkCanonicalValue = nearest.pkPeakCanonical,
        contextTags = nearest.contextTags,
    )
}

/**
 * Builds honest Non-Kinetic, Tissue Saturation, and Saturable Ethanol cards from evaluated curves.
 * Never fabricates exponential plasma half-lives for Creatine, Vitamin D3, Omega-3, Magnesium, or Electrolytes.
 */
internal fun buildPkHonestyCards(
    allCompounds: List<PkCompoundSpec>,
    curvesByCompoundId: Map<String, PkCurveResult>,
    todayDoses: List<DoseEvent>,
    linkedBiomarkersByCompoundId: Map<String, BiomarkerReading> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(),
    loggedCompoundIds: Set<String>? = null,
): List<PkHonestyCardModel> {
    val specsById = allCompounds.associateBy { it.id }
    val normalizedLogged = loggedCompoundIds?.map { it.lowercase(Locale.US) }?.toSet()
    val cards = mutableListOf<PkHonestyCardModel>()

    for ((cid, result) in curvesByCompoundId) {
        val spec = specsById[cid] ?: continue
        val hasLoggedDose = normalizedLogged == null || spec.id.lowercase(Locale.US) in normalizedLogged
        when (result) {
            is PkCurveResult.SaturationTimeline -> {
                if (!hasLoggedDose || result.currentSaturationPct <= 0.0) continue
                val pct = result.currentSaturationPct.roundToInt().coerceIn(0, 100)
                val maintenanceDays = (spec.model as? KineticModel.TissueSaturation)?.maintenanceDaysToSaturation ?: 28
                val estDay = ((result.currentSaturationPct / 100.0) * maintenanceDays).roundToInt().coerceIn(0, maintenanceDays)
                cards.add(
                    PkHonestyCardModel(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        kind = PkHonestyCardKind.CREATINE_SATURATION,
                        headline = "$pct% muscle saturation · Day $estDay/$maintenanceDays",
                        detail = "Intramuscular phosphocreatine saturation model (never acute plasma decay).",
                        footer = "Washout ~${result.estimatedWashoutDays}d · No plasma half-life curve",
                        progressFraction = (result.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f),
                        colorRole = PkSeriesColorRole.LAB_ACTIVE,
                    ),
                )
            }
            is PkCurveResult.NonKinetic -> {
                if (!hasLoggedDose) continue
                val matchingToday = todayDoses.filter { d ->
                    val resolved = PkCompoundCatalog.findByIdOrAlias(d.compoundId)?.id
                        ?: DoseWikiCatalogParser.findByIdOrAlias(allCompounds, d.compoundId)?.id
                        ?: d.compoundId
                    resolved.equals(spec.id, ignoreCase = true)
                }
                val isTissueStore = spec.model is KineticModel.TissueStore
                val marker = linkedBiomarkersByCompoundId[spec.id]
                val todaySum = matchingToday
                    .filter { !it.doseUnknown && it.doseUnit.family == spec.unitFamily }
                    .sumOf { it.toPkDoseInput().quantity.toCanonical() }
                val todayLabel = if (todaySum > 0.0) {
                    val qty = DoseQuantity(todaySum / spec.defaultDose.unit.toCanonicalFactor, spec.defaultDose.unit)
                    "Logged today: ${qty.formatCompact()}"
                } else {
                    "Tracked by daily intake cadence"
                }

                if (isTissueStore) {
                    val biomarkerLine = if (marker != null) {
                        "Latest ${marker.displayName}: ${String.format(Locale.US, "%.0f", marker.value)} ${marker.unit} (${marker.date})"
                    } else {
                        "Linked to BiomarkerVault (${result.linkedBiomarkerKey ?: spec.name})"
                    }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.TISSUE_STORE,
                            headline = "Tissue-stored · $biomarkerLine",
                            detail = result.reason,
                            footer = "$todayLabel · No acute plasma half-life",
                            colorRole = PkSeriesColorRole.SLEEP,
                        ),
                    )
                } else {
                    val windowNote = result.absorptionWindowHours?.let {
                        "${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)} GI absorption window"
                    } ?: "Renally clamped intake"
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.HOMEOSTATIC_INTAKE,
                            headline = "$todayLabel · $windowNote",
                            detail = result.reason,
                            footer = "Homeostatic balance · No acute plasma half-life",
                            colorRole = PkSeriesColorRole.SLEEP,
                        ),
                    )
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                if (result.peakBacGdL > 0.0 || result.hasUnknownDose) {
                    val clearText = result.clearedByEpochSec?.let {
                        "Cleared by ${formatEpochHm(it, zone)}"
                    } ?: "Below 0.01 g/dL"
                    val disclaimer = result.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = formatConsumerCompoundName(spec.id, spec.name),
                            kind = PkHonestyCardKind.ETHANOL_SATURABLE,
                            headline = "$clearText · Clearance estimate",
                            detail = disclaimer,
                            footer = "Population clearance model · No half-life",
                            colorRole = PkSeriesColorRole.WARNING,
                        ),
                    )
                }
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                if (result.peakIntensity > 0.0 || result.hasUnknownDose) {
                    val rangeLabel = if (result.offsetEndFastEpochSec != null && result.offsetEndSlowEpochSec != null) {
                        "Window ends ${formatEpochHm(result.offsetEndFastEpochSec!!, zone)}–${formatEpochHm(result.offsetEndSlowEpochSec!!, zone)}"
                    } else {
                        "Duration phase window"
                    }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.PHASE_ENVELOPE,
                            headline = rangeLabel,
                            detail = result.disclaimer.ifBlank { PkCurveResult.PHASE_ENVELOPE_DISCLAIMER },
                            footer = "Subjective phase envelope (CC0) · No plasma half-life",
                            colorRole = PkSeriesColorRole.SLEEP,
                        ),
                    )
                }
            }
            is PkCurveResult.SystemicMassCurve -> Unit
        }
    }

    return cards
}

/** Curated 1-tap quick-log presets grouped cleanly by category. */
internal val PK_QUICK_PRESETS: List<PkQuickPreset> = listOf(
    PkQuickPreset(
        id = "preset_espresso",
        label = "Espresso",
        subtitle = "65 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(65.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_double_shot",
        label = "Double Shot",
        subtitle = "130 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(130.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_matcha",
        label = "Matcha",
        subtitle = "70 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(70.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_us_drink",
        label = "US Standard Drink",
        subtitle = "14 g ethanol",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.ETHANOL.id,
        quantity = DoseQuantity(14.0, DoseUnit.G),
    ),
    PkQuickPreset(
        id = "preset_nicotine_pouch",
        label = "Nicotine Pouch",
        subtitle = "4 mg buccal",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.NICOTINE_BUCCAL.id,
        quantity = DoseQuantity(4.0, DoseUnit.MG),
        route = Route.BUCCAL,
    ),
    PkQuickPreset(
        id = "preset_l_theanine",
        label = "L-Theanine",
        subtitle = "200 mg oral",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.L_THEANINE.id,
        quantity = DoseQuantity(200.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_melatonin_ir",
        label = "Melatonin IR",
        subtitle = "300 µg (0.3 mg)",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MELATONIN_IR.id,
        quantity = DoseQuantity(300.0, DoseUnit.MCG),
    ),
    PkQuickPreset(
        id = "preset_melatonin_er",
        label = "Melatonin ER",
        subtitle = "2 mg bimodal",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MELATONIN_ER.id,
        quantity = DoseQuantity(2.0, DoseUnit.MG),
        formulation = Formulation.EXTENDED_BIMODAL,
    ),
    PkQuickPreset(
        id = "preset_mg_glycinate",
        label = "Mg Bisglycinate",
        subtitle = "200 mg elemental",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MAGNESIUM_GLYCINATE.id,
        quantity = DoseQuantity(200.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_creatine",
        label = "Creatine",
        subtitle = "5 g monohydrate",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
        quantity = DoseQuantity(5.0, DoseUnit.G),
    ),
    PkQuickPreset(
        id = "preset_electrolytes",
        label = "Electrolytes",
        subtitle = "500 mg Na+",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.ELECTROLYTES_SODIUM.id,
        quantity = DoseQuantity(500.0, DoseUnit.MG),
    ),
)

/**
 * Resolves the current active titration step for a 1-tap `"Log Scheduled Dose"` prompt.
 * Never mutates dose history automatically — strictly returns a suggestion for explicit confirmation.
 */
internal fun resolveNextScheduledDose(
    schedule: DoseSchedule,
    compoundName: String,
    confirmedDoses: List<DoseEvent>,
    nowEpochSec: Long,
): PkScheduledDoseSuggestion? {
    if (!schedule.active || schedule.steps.isEmpty()) return null
    val orderedSteps = schedule.steps.sortedBy { it.stepIndex }
    val elapsedDays = ((nowEpochSec - schedule.startEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
    var cumulativeDays = 0
    var activeStep = orderedSteps.last()
    for (step in orderedSteps) {
        cumulativeDays += step.durationDays
        if (elapsedDays < cumulativeDays) {
            activeStep = step
            break
        }
    }

    val intervalSec = (activeStep.intervalHours * 3_600.0).roundToLong().coerceAtLeast(3_600L)
    val lastLogged = confirmedDoses
        .filter { d ->
            d.scheduleId == schedule.id ||
                d.compoundId.equals(schedule.compoundId, ignoreCase = true)
        }
        .maxOfOrNull { it.takenAtEpochSec }

    val dueLabel = when {
        lastLogged == null -> "Step ${activeStep.stepIndex + 1} · Ready to confirm"
        nowEpochSec - lastLogged >= intervalSec -> "Due now · Step ${activeStep.stepIndex + 1}"
        else -> {
            val remainingH = ((intervalSec - (nowEpochSec - lastLogged)) / 3_600.0).coerceAtLeast(0.0)
            if (remainingH >= 24.0) {
                "Next in ${ceil(remainingH / 24.0).toInt()}d · Step ${activeStep.stepIndex + 1}"
            } else {
                "Next in ${ceil(remainingH).toInt()}h · Step ${activeStep.stepIndex + 1}"
            }
        }
    }

    return PkScheduledDoseSuggestion(
        scheduleId = schedule.id,
        compoundId = schedule.compoundId,
        compoundName = compoundName,
        stepIndex = activeStep.stepIndex,
        stepLabel = activeStep.label.ifBlank { activeStep.doseQuantity.formatCompact() },
        quantity = activeStep.doseQuantity,
        route = schedule.route,
        formulation = schedule.formulation,
        intervalHours = activeStep.intervalHours,
        dueLabel = dueLabel,
    )
}

/** Valid units allowed within a compound's [UnitFamily] (structurally preventing IU/mg/mL mixing). */
internal fun allowedUnitsForFamily(family: UnitFamily): List<DoseUnit> = when (family) {
    UnitFamily.MASS -> listOf(DoseUnit.MCG, DoseUnit.MG, DoseUnit.G)
    UnitFamily.VOLUME -> listOf(DoseUnit.ML)
    UnitFamily.ACTIVITY -> listOf(DoseUnit.IU)
}

/**
 * Validates and builds a `USER_CUSTOM` [PkCompoundSpec] with live safeguarded Newton-Bisection
 * convergence verification when [modelChoice] is [CustomCompoundModelChoice.BATEMAN_1COMP].
 */
internal fun validateCustomCompoundDraft(
    name: String,
    unitFamily: UnitFamily,
    defaultUnit: DoseUnit,
    defaultAmountText: String,
    modelChoice: CustomCompoundModelChoice,
    tmaxHoursText: String,
    halfLifeHoursText: String,
    bioavailabilityText: String,
    linkedBiomarkerKey: String = "",
): CustomCompoundValidationResult {
    val cleanName = name.trim()
    if (cleanName.isEmpty()) {
        return CustomCompoundValidationResult(false, null, "Compound name required.", null)
    }
    if (defaultUnit.family != unitFamily) {
        return CustomCompoundValidationResult(
            false,
            null,
            "Unit ${defaultUnit.symbol} does not match family $unitFamily.",
            null,
        )
    }
    val defaultAmt = defaultAmountText.trim().toDoubleOrNull()
    if (defaultAmt == null || !defaultAmt.isFinite() || defaultAmt <= 0.0) {
        return CustomCompoundValidationResult(false, null, "Default dose must be > 0.", null)
    }
    val idSlug = "custom_" + cleanName.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifEmpty { "compound" }

    val model: KineticModel
    var solverSummary: String? = null
    when (modelChoice) {
        CustomCompoundModelChoice.BATEMAN_1COMP -> {
            val tmax = tmaxHoursText.trim().toDoubleOrNull()
            val halfLife = halfLifeHoursText.trim().toDoubleOrNull()
            val bio = bioavailabilityText.trim().toDoubleOrNull() ?: 1.0
            if (tmax == null || !tmax.isFinite() || tmax < 0.0 || tmax > 168.0) {
                return CustomCompoundValidationResult(false, null, "Tmax must be in 0..168 hours.", null)
            }
            if (halfLife == null || !halfLife.isFinite() || halfLife <= 0.05 || halfLife > 1000.0) {
                return CustomCompoundValidationResult(false, null, "Half-life must be in 0.05..1000 hours.", null)
            }
            if (!bio.isFinite() || bio <= 0.0 || bio > 1.0) {
                return CustomCompoundValidationResult(false, null, "Bioavailability F must be in (0, 1].", null)
            }
            val solved = try {
                PkSolver.solveAbsorptionRateKa(tmax, halfLife)
            } catch (e: Exception) {
                return CustomCompoundValidationResult(false, null, e.message ?: "Solver failed.", null)
            }
            solverSummary = "ka ${String.format(Locale.US, "%.3f", solved.kaPerHour)}/h · ke ${String.format(Locale.US, "%.4f", solved.kePerHour)}/h (${solved.iterations} iter)"
            model = KineticModel.Bateman1Comp(
                halfLifeHours = halfLife,
                timeToPeakHours = tmax,
                bioavailability = bio,
            )
        }
        CustomCompoundModelChoice.HOMEOSTATIC_NON_KINETIC -> {
            model = KineticModel.HomeostaticIntake()
            solverSummary = "Non-kinetic intake tracking (no plasma decay curve)"
        }
        CustomCompoundModelChoice.TISSUE_STORE -> {
            val key = linkedBiomarkerKey.trim().ifEmpty { cleanName }
            model = KineticModel.TissueStore(
                linkedBiomarkerKey = key,
                steadyStateWeeks = 4..12,
                washoutDays = 30,
            )
            solverSummary = "Tissue-stored tracking linked to $key"
        }
    }

    val spec = PkCompoundSpec(
        id = idSlug,
        name = cleanName,
        category = PkCompoundCategory.CUSTOM,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = unitFamily,
        defaultDose = DoseQuantity(defaultAmt, defaultUnit),
        model = model,
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.USER_CUSTOM,
            citation = "User-defined custom compound profile",
        ),
        qualitativeNotes = "Custom profile supplied by wearer.",
    )
    return CustomCompoundValidationResult(true, spec, null, solverSummary)
}

/** Helper to construct a v2-compatible [DoseEvent] preserving canonical `doseMg` for Mac Bridge parity. */
internal fun createDoseEventForSpec(
    id: String,
    spec: PkCompoundSpec,
    quantity: DoseQuantity,
    takenAtEpochSec: Long,
    route: Route = spec.defaultRoute,
    formulation: Formulation = spec.defaultFormulation,
    fedState: FedState = FedState.AUTO,
    scheduleId: String? = null,
    doseUnknown: Boolean = false,
    note: String = "",
    overrideHalfLifeHours: Double? = null,
): DoseEvent {
    val safeQuantity = if (doseUnknown) DoseQuantity(0.0, spec.defaultDose.unit) else quantity
    val canonicalMg = if (safeQuantity.family == UnitFamily.MASS) safeQuantity.toCanonical() else 0.0
    return DoseEvent(
        id = id,
        compoundId = spec.id,
        compoundName = spec.name,
        doseMg = canonicalMg,
        takenAtEpochSec = takenAtEpochSec,
        halfLifeHours = overrideHalfLifeHours ?: spec.halfLifeHours ?: 0.0,
        doseAmount = safeQuantity.amount,
        doseUnit = safeQuantity.unit,
        route = route,
        formulation = formulation,
        fedState = fedState,
        scheduleId = scheduleId,
        doseUnknown = doseUnknown,
        note = note.trim(),
        overrideHalfLifeHours = overrideHalfLifeHours,
    )
}
