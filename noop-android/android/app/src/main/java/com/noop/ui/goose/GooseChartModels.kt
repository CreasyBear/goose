package com.noop.ui.goose

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Pure, Compose-free chart domain, coordinate, quality, and scrub state models (`C01–C13`).
 * Zero Android, Compose, ViewModel, JNI, DB, or coroutine imports.
 */

data class PlotX(
    val leftPx: Double,
    val rightPx: Double,
) {
    val isValid: Boolean
        get() = leftPx.isFinite() && rightPx.isFinite() && rightPx > leftPx

    val widthPx: Double
        get() = if (isValid) rightPx - leftPx else 0.0

    /** Maps a pixel coordinate into `[0.0, 1.0]`, returning null if outside plot or invalid. */
    fun uForX(x: Double): Double? {
        if (!isValid || !x.isFinite()) return null
        val u = (x - leftPx) / (rightPx - leftPx)
        if (!u.isFinite() || u < 0.0 || u > 1.0) return null
        return u
    }

    /** Maps normalized domain fraction `u` in `[0.0, 1.0]` to pixel X. */
    fun xForU(u: Double): Double = leftPx + u * (rightPx - leftPx)
}

data class EpochWindow(
    val startS: Long,
    val endS: Long,
) {
    val durationS: Long
        get() = (endS - startS).coerceAtLeast(0L)

    val isValid: Boolean
        get() = endS > startS
}

data class DayWindow(
    val start: LocalDate,
    val endExclusive: LocalDate,
) {
    val dayCount: Int
        get() = ChronoUnit.DAYS.between(start, endExclusive).toInt().coerceAtLeast(0)

    val isValid: Boolean
        get() = endExclusive.isAfter(start)
}

/**
 * Atomic dataset identity carried by every prepared chart model and screen snapshot (`F12/F13`).
 * Any change in source, metric, window, zone, or data revision resets active scrub/pin state.
 */
data class DatasetKey(
    val sourceIdentity: String,
    val metricKey: String,
    val windowKey: String,
    val zoneId: String,
    val revision: Long,
)

enum class ExclusionReason(val label: String) {
    OFF_WRIST("OFF WRIST"),
    ON_WRIST_FLAG("WEAR FLAG"),
    HR_FLAG("HR FLAG"),
    RR_OVERCOUNT("R-R"),
    ACTIVITY_MASK("WORKOUT · MASKED"),
    POST_WORKOUT_MASK("POST-WORKOUT · MASKED"),
    MOTION_MASK("ACTIVITY · MASKED"),
}

enum class GapReason(val tag: String) {
    MISSING("NO DATA"),
    INVALID("NO DATA"),
    NO_NEARBY_SAMPLE("NO DATA"),
    OFF_WRIST("OFF WRIST"),
    MASKED("WORKOUT · MASKED"),
    UNSCORED("UNSCORED"),
}

sealed interface ValueState {
    data class Measured(val value: Double, val provenance: String = "measured") : ValueState
    data class Unsure(val value: Double?, val reason: String) : ValueState
    data object Unscored : ValueState
    data class Excluded(val reason: ExclusionReason) : ValueState
    data object Missing : ValueState
    data object Invalid : ValueState

    val numericValue: Double?
        get() = when (this) {
            is Measured -> value.takeIf { it.isFinite() }
            is Unsure -> value?.takeIf { it.isFinite() }
            Unscored, is Excluded, Missing, Invalid -> null
        }

    val isScorable: Boolean
        get() = this is Measured || this is Unsure
}

sealed interface DomainPosition {
    data class EpochOffset(
        val instantS: Long,
        val offsetS: Double,
        val fraction: Double,
    ) : DomainPosition

    data class DayIndex(
        val day: LocalDate,
        val index: Int,
        val fraction: Double,
    ) : DomainPosition
}

sealed interface ChartHit {
    data class IntervalCell(
        val canonicalIndex: Int,
        val startS: Long,
        val endS: Long,
        val requestedOffsetS: Double,
        val state: ValueState,
    ) : ChartHit

    data class TimeSample(
        val canonicalIndex: Int,
        val sampleS: Long,
        val requestedOffsetS: Double,
        val state: ValueState,
    ) : ChartHit

    data class DayCell(
        val day: LocalDate,
        val canonicalIndex: Int,
        val state: ValueState,
    ) : ChartHit

    data class BucketCell(
        val bucketIndex: Int,
        val startDay: LocalDate,
        val endDay: LocalDate,
        val observedDays: Int,
        val expectedDays: Int,
        val mean: Double?,
        val min: Double?,
        val max: Double?,
        val minDay: LocalDate?,
        val maxDay: LocalDate?,
    ) : ChartHit

    data class Gap(
        val position: DomainPosition,
        val reason: GapReason,
    ) : ChartHit

    data object OutsidePlot : ChartHit

    data class OutsideData(
        val position: DomainPosition,
    ) : ChartHit

    val numericValue: Double?
        get() = when (this) {
            is IntervalCell -> state.numericValue
            is TimeSample -> state.numericValue
            is DayCell -> state.numericValue
            is BucketCell -> mean?.takeIf { it.isFinite() }
            is Gap, OutsidePlot, is OutsideData -> null
        }

    val isGap: Boolean
        get() = when (this) {
            is Gap -> true
            is IntervalCell -> !state.isScorable
            is TimeSample -> !state.isScorable
            is DayCell -> !state.isScorable
            is BucketCell -> mean == null || observedDays <= 0
            OutsidePlot, is OutsideData -> true
        }
}

sealed interface ScrubMode {
    data object Idle : ScrubMode
    data class Pinned(val hit: ChartHit) : ScrubMode
    data class Pending(
        val downX: Double,
        val downY: Double,
        val downMs: Long,
        val previousPin: ChartHit?,
        val gestureId: Long,
    ) : ScrubMode

    data class Dragging(
        val hit: ChartHit,
        val previousPin: ChartHit?,
        val startedFromPin: Boolean,
        val gestureId: Long,
    ) : ScrubMode

    data class Vertical(
        val previousPin: ChartHit?,
        val gestureId: Long,
    ) : ScrubMode
}

data class ChartScrubState(
    val key: DatasetKey,
    val mode: ScrubMode = ScrubMode.Idle,
) {
    val activeHit: ChartHit?
        get() = when (val m = mode) {
            is ScrubMode.Pinned -> m.hit
            is ScrubMode.Dragging -> m.hit
            is ScrubMode.Pending -> m.previousPin
            is ScrubMode.Vertical -> m.previousPin
            ScrubMode.Idle -> null
        }

    val isPinned: Boolean
        get() = mode is ScrubMode.Pinned

    val isDragging: Boolean
        get() = mode is ScrubMode.Dragging

    val isActive: Boolean
        get() = activeHit != null && activeHit !is ChartHit.OutsidePlot
}

/**
 * Multi-horizon chart range selector.
 * Preserves `"This week"` heading on [D7] for `scripts/check emulator-demo` selector compatibility.
 */
enum class GooseChartRange(
    val label: String,
    val heading: String,
    val days: Long,
) {
    D7("7D", "This week", 7L),
    D14("14D", "Last 14 days", 14L),
    D30("30D", "Last 30 days", 30L),
    D90("90D", "Last 90 days", 90L),
    Y1("1Y", "Last year", 365L),
    ALL("ALL", "All history", 3650L);

    fun toLegacyTrendsRange(): TrendsRange = when (this) {
        D7 -> TrendsRange.Week
        D14, D30 -> TrendsRange.Month
        D90, Y1 -> TrendsRange.SixMonths
        ALL -> TrendsRange.All
    }

    fun nextFinerRange(): GooseChartRange = when (this) {
        ALL -> Y1
        Y1 -> D90
        D90 -> D30
        D30 -> D14
        D14 -> D7
        D7 -> D7
    }

    companion object {
        fun fromWire(name: String): GooseChartRange =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) || it.label.equals(name, ignoreCase = true) }
                ?: D30
    }
}

enum class GooseChartColorRole {
    PRIMARY,
    SECONDARY,
    RECOVERY,
    STRAIN,
    SLEEP,
    LAB,
    WARNING,
    DEEP,
    REM,
    LIGHT,
    AWAKE,
    UNSCORED,
    NEUTRAL,
}

enum class ChartMarkStyle {
    BAR,
    LINE,
    LINE_WITH_DOTS,
    STEP,
    DOTS,
    SIGNED_BAR,
}

enum class PointQuality {
    SCORED,
    UNSURE,
    UNSCORED,
    EXCLUDED,
    GAP,
    WARMING_UP,
    LOW_CONFIDENCE,
    MASKED,
    IMPORTED,
    OUT_OF_RANGE,
    INVALID,
}

data class ChartPoint(
    val xKey: String,
    val xFraction: Double,
    val day: LocalDate? = null,
    val endDay: LocalDate? = null,
    val epochS: Long? = null,
    val value: Double?,
    val min: Double? = value,
    val max: Double? = value,
    val minDay: LocalDate? = day,
    val maxDay: LocalDate? = endDay ?: day,
    val observedDays: Int = if (value != null && value.isFinite()) 1 else 0,
    val expectedDays: Int = 1,
    val missingRuns: List<DayWindow> = emptyList(),
    val startFraction: Double? = null,
    val endFraction: Double? = null,
    val quality: PointQuality = if (value != null && value.isFinite()) PointQuality.SCORED else PointQuality.GAP,
    val qualityTag: String? = null,
    val deltaText: String? = null,
    val secondaryValue: Double? = null,
    val provenanceTag: String? = null,
    val isOutOfRange: Boolean = false,
) {
    val isMeasured: Boolean
        get() = value != null && value.isFinite() && quality != PointQuality.GAP &&
            quality != PointQuality.UNSCORED && quality != PointQuality.EXCLUDED &&
            quality != PointQuality.MASKED && quality != PointQuality.INVALID

    val hasInternalGap: Boolean
        get() = missingRuns.isNotEmpty() || (isMeasured && observedDays < expectedDays)
}

data class ChartBand(
    val low: Double,
    val high: Double,
    val label: String,
    val isPersonalRange: Boolean = false,
    val isDashedOutline: Boolean = false,
)

enum class ChartWindowKind {
    SLEEP,
    NAP,
    WORKOUT,
    MASKED,
}

data class ChartWindow(
    val id: String,
    val startFraction: Double,
    val endFraction: Double,
    val startS: Long,
    val endS: Long,
    val kind: ChartWindowKind,
    val title: String,
    val summary: String,
    val actionLabel: String? = null,
)

data class ChartMarker(
    val fraction: Double,
    val instantS: Long,
    val label: String,
    val value: Double? = null,
    val secondaryFraction: Double? = null,
    val secondaryValue: Double? = null,
    val detailText: String? = null,
    val isWarning: Boolean = false,
)

data class ScrubReadout(
    val primaryLabel: String,
    val contextLabel: String,
    val valueText: String,
    val deltaOrTag: String? = null,
    val isGapOrMissing: Boolean = false,
    val isWarning: Boolean = false,
    val valueColorRole: GooseChartColorRole? = null,
    val actionLabel: String? = null,
    val actionDay: LocalDate? = null,
    val actionWindowId: String? = null,
)

data class PositionedXTick(
    val fraction: Double,
    val label: String,
    val instantS: Long? = null,
)

/**
 * One daily `[troughNorm, peakNorm]` slot of a hollow-core multi-week PK depot band (`[0f, 1f]`).
 * Never draws a razor-sharp intraday sawtooth or vertical gradient.
 */
data class LongitudinalDepotPoint(
    val xFraction: Float,
    val troughNorm: Float,
    val peakNorm: Float,
    val dayIso: String? = null,
    val peakDisplayText: String? = null,
    val pctSteadyState: Int? = null,
)

/** Optional dashed `+14D` adherent forecast point appended past `historyEndXFraction`. */
data class LongitudinalForecastPoint(
    val xFraction: Float,
    val centralNorm: Float,
    val dayIso: String,
    val displayText: String,
)

/** Contiguous multi-day phase span for non-kinetic or saturation supplements (e.g. Creatine, Vitamin D). */
data class RegimenPhaseSpan(
    val startFraction: Float,
    val endFraction: Float,
    val label: String,
    val colorRole: GooseChartColorRole = GooseChartColorRole.LAB,
)

/**
 * Composable multi-week exposure overlay rendered in Layer 1 (`drawWithCache`) behind ANY
 * primary metric trace on [GooseScrubbableChart] across `14D / 30D / 90D`.
 */
data class LongitudinalExposureOverlay(
    val compoundId: String,
    val compoundName: String,
    val unitLabel: String,
    val depotPoints: List<LongitudinalDepotPoint> = emptyList(),
    val forecastPoints: List<LongitudinalForecastPoint> = emptyList(),
    val historyEndXFraction: Float = 1f,
    val showForecastSeam: Boolean = false,
    val regimenSpans: List<RegimenPhaseSpan> = emptyList(),
    val colorRole: GooseChartColorRole = GooseChartColorRole.LAB,
    val legendLabel: String = "",
)

data class GooseChartSeries(
    val datasetKey: DatasetKey,
    val kicker: String,
    val title: String,
    val unit: String,
    val markStyle: ChartMarkStyle,
    val colorRole: GooseChartColorRole,
    val points: List<ChartPoint>,
    val secondaryPoints: List<ChartPoint> = emptyList(),
    val secondaryLabel: String? = null,
    val secondaryUnit: String? = null,
    val baselineBand: ChartBand? = null,
    val perPointBands: List<Pair<Double, Double>?> = emptyList(),
    val perPointBandsArePersonal: Boolean = false,
    val fallbackDashedBand: ChartBand? = null,
    val targetLineValue: Double? = null,
    val targetLineLabel: String? = null,
    val windows: List<ChartWindow> = emptyList(),
    val markers: List<ChartMarker> = emptyList(),
    val xTicks: List<PositionedXTick> = emptyList(),
    val longitudinalOverlay: LongitudinalExposureOverlay? = null,
    val domainPolicy: DomainPolicy = DomainPolicy(minPadding = 1.0, paddingFraction = 0.08),
    val explicitYDomain: YAxisDomain? = null,
    val explicitYTicks: List<Double>? = null,
    val windowStats: GooseChartMath.RangeStats? = null,
    val canonicalDaily: PreparedDailySeries? = null,
    val yFormatter: (Double) -> String = { String.format(java.util.Locale.US, "%.0f", it) },
    val valueFormatter: (Double) -> String = { String.format(java.util.Locale.US, "%.0f", it) },
    val restSummaryValue: String = "—",
    val restSummaryTag: String = "AVG",
    val restLegendText: String? = null,
    val rangeStripLabel: String? = null,
    val supportsDayJump: Boolean = true,
    val supportsNudge: Boolean = false,
    val isBucketedAggregate: Boolean = false,
)
