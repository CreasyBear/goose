package com.noop.ui.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route
import com.noop.ui.today.dueLabel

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

typealias PkWaterfallLaneKind = com.noop.ui.designsystem.PkWaterfallLaneKind
typealias PkWaterfallEventKind = com.noop.ui.designsystem.PkWaterfallEventKind
typealias PkWaterfallLaneModel = com.noop.ui.designsystem.PkWaterfallLaneModel
typealias PkWaterfallEvent = com.noop.ui.designsystem.PkWaterfallEvent
typealias PkVerticalWaterfallModel = com.noop.ui.designsystem.PkVerticalWaterfallModel
typealias PkWaterfallColumns = com.noop.ui.designsystem.PkWaterfallColumns
typealias PkWaterfallMovePreview = com.noop.ui.designsystem.PkWaterfallMovePreview
typealias PkWaterfallMoveState = com.noop.ui.designsystem.PkWaterfallMoveState
typealias PkWaterfallMoveEvent = com.noop.ui.designsystem.PkWaterfallMoveEvent
typealias PkWaterfallMoveEffect = com.noop.ui.designsystem.PkWaterfallMoveEffect
typealias PkCurveSample = com.noop.ui.designsystem.PkCurveSample
typealias PkLuminanceLaneModel = com.noop.ui.designsystem.PkLuminanceLaneModel
typealias PkLuminanceStripModel = com.noop.ui.designsystem.PkLuminanceStripModel
internal const val PK_WATERFALL_DP_PER_HOUR = com.noop.ui.designsystem.PK_WATERFALL_DP_PER_HOUR
internal const val PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP = com.noop.ui.designsystem.PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP
internal const val PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR = com.noop.ui.designsystem.PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR
internal const val PK_WATERFALL_DOSE_MAJOR_HEIGHT_DP = com.noop.ui.designsystem.PK_WATERFALL_DOSE_MAJOR_HEIGHT_DP
internal const val PK_WATERFALL_DOSE_MAJOR_MIN_DP_PER_HOUR = com.noop.ui.designsystem.PK_WATERFALL_DOSE_MAJOR_MIN_DP_PER_HOUR
internal const val PK_WATERFALL_STEP_SEC = com.noop.ui.designsystem.PK_WATERFALL_STEP_SEC
internal const val PK_WATERFALL_MAX_LANES = com.noop.ui.designsystem.PK_WATERFALL_MAX_LANES
internal const val PK_WATERFALL_MIN_LANE_WIDTH_DP = com.noop.ui.designsystem.PK_WATERFALL_MIN_LANE_WIDTH_DP
internal const val PK_WATERFALL_MAX_LANE_WIDTH_DP = com.noop.ui.designsystem.PK_WATERFALL_MAX_LANE_WIDTH_DP
internal const val PK_WATERFALL_SPINE_WIDTH_DP = com.noop.ui.designsystem.PK_WATERFALL_SPINE_WIDTH_DP
internal const val PK_WATERFALL_LANE_GAP_DP = com.noop.ui.designsystem.PK_WATERFALL_LANE_GAP_DP
internal const val PK_WATERFALL_VERTICAL_PAD_DP = com.noop.ui.designsystem.PK_WATERFALL_VERTICAL_PAD_DP
internal const val PK_WATERFALL_EVENT_MIN_GAP_DP = com.noop.ui.designsystem.PK_WATERFALL_EVENT_MIN_GAP_DP
internal const val PK_WATERFALL_DETENT_SEC = com.noop.ui.designsystem.PK_WATERFALL_DETENT_SEC
internal const val PK_WATERFALL_SCRUB_HOLD_MS = com.noop.ui.designsystem.PK_WATERFALL_SCRUB_HOLD_MS
internal const val PK_PLUME_CORE_ALPHA = com.noop.ui.designsystem.PK_PLUME_CORE_ALPHA
internal const val PK_PLUME_PENUMBRA_ALPHA = com.noop.ui.designsystem.PK_PLUME_PENUMBRA_ALPHA
internal const val PK_PLUME_OVERLAID_CORE_ALPHA = com.noop.ui.designsystem.PK_PLUME_OVERLAID_CORE_ALPHA
internal const val PK_PLUME_OVERLAID_PENUMBRA_ALPHA = com.noop.ui.designsystem.PK_PLUME_OVERLAID_PENUMBRA_ALPHA
internal const val PK_PLUME_EDGE_WIDTH_DP = com.noop.ui.designsystem.PK_PLUME_EDGE_WIDTH_DP
internal const val PK_PLUME_SCALE_HEADROOM = com.noop.ui.designsystem.PK_PLUME_SCALE_HEADROOM
internal const val PK_PLUME_LEGEND_POPULATION = com.noop.ui.designsystem.PK_PLUME_LEGEND_POPULATION
internal const val PK_PLUME_LEGEND_PERSONAL = com.noop.ui.designsystem.PK_PLUME_LEGEND_PERSONAL
internal const val PK_WATERFALL_FOOD_LOCK = com.noop.ui.designsystem.PK_WATERFALL_FOOD_LOCK
internal const val PK_WATERFALL_FUTURE_LOCK = com.noop.ui.designsystem.PK_WATERFALL_FUTURE_LOCK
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
    val isDue: Boolean = true,
)

enum class CustomCompoundModelChoice(val label: String) {
    BATEMAN_1COMP("One compartment"),
    HOMEOSTATIC_NON_KINETIC("Homeostatic / Non-Kinetic"),
    TISSUE_STORE("Tissue Store"),
}

data class CustomCompoundValidationResult(
    val isValid: Boolean,
    val spec: PkCompoundSpec?,
    val error: String?,
    val solverSummary: String?,
)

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
