package com.noop.ui.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route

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

typealias PkCurveSample = com.noop.ui.designsystem.PkCurveSample
typealias PkLuminanceLaneModel = com.noop.ui.designsystem.PkLuminanceLaneModel
typealias PkLuminanceStripModel = com.noop.ui.designsystem.PkLuminanceStripModel
internal const val PK_LUMINANCE_BIN_COUNT = com.noop.ui.designsystem.PK_LUMINANCE_BIN_COUNT

data class PkReferenceLine(
    val value: Double,
    val label: String,
)

data class PkDoseTick(
    val doseId: String,
    val compoundId: String,
    val xFraction: Float,
    val label: String,
)

data class Pk24hTraceSeries(
    val compoundId: String,
    val compoundName: String,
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
    val isDue: Boolean = true,
    /** The clock time today's dose is set for, when the interval says today has one. */
    val scheduledEpochSec: Long? = null,
    /** The core's slot this row offers: what Take sends back, vial included. */
    val slot: com.noop.biohack.PkPendingScheduleItem? = null,
)

enum class CustomCompoundModelChoice(val label: String) {
    BATEMAN_1COMP("One compartment"),
    HOMEOSTATIC_NON_KINETIC("Homeostatic / Non-Kinetic"),
}

/** The one bedtime figure for a mass compound: the central value of its summed curve first, the population range second. */
internal data class PkBedtimeFigure(val nominal: String, val range: String?) {
    val text: String get() = if (range == null) nominal else "$nominal · range $range"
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
    val isWeeklyDepot: Boolean,
)
