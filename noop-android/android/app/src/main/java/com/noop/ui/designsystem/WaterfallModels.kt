package com.noop.ui.designsystem

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

const val PK_WATERFALL_DP_PER_HOUR = 28f
const val PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP = 560f
const val PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR = 12f
const val PK_WATERFALL_DOSE_MAJOR_HEIGHT_DP = 340f
const val PK_WATERFALL_DOSE_MAJOR_MIN_DP_PER_HOUR = 6f
const val PK_WATERFALL_STEP_SEC = 300L
const val PK_WATERFALL_MAX_LANES = 4
const val PK_WATERFALL_MIN_LANE_WIDTH_DP = 24f
const val PK_WATERFALL_MAX_LANE_WIDTH_DP = 128f
const val PK_WATERFALL_SPINE_WIDTH_DP = 44f
const val PK_WATERFALL_LANE_GAP_DP = 6f
const val PK_WATERFALL_VERTICAL_PAD_DP = 8f
const val PK_WATERFALL_EVENT_MIN_GAP_DP = 32f
const val PK_WATERFALL_DETENT_SEC = 900L
const val PK_WATERFALL_SCRUB_HOLD_MS = 140L
const val PK_PLUME_CORE_ALPHA = 0.46f
const val PK_PLUME_PENUMBRA_ALPHA = 0.18f
const val PK_PLUME_OVERLAID_CORE_ALPHA = 0.12f
const val PK_PLUME_OVERLAID_PENUMBRA_ALPHA = 0.06f
const val PK_PLUME_EDGE_WIDTH_DP = 1.25f
const val PK_PLUME_SCALE_HEADROOM = 1.08
const val PK_PLUME_LEGEND_POPULATION = "Solid core: fast clearers · Soft wash: slow clearers"
const val PK_PLUME_LEGEND_PERSONAL = "Single edge: your half-life"
const val PK_WATERFALL_FOOD_LOCK = "FOOD LOG · EDIT TIME IN FOOD"
const val PK_WATERFALL_FUTURE_LOCK = "FUTURE · PREVIEW ONLY"
const val PK_LUMINANCE_BIN_COUNT = 96

enum class PkWaterfallLaneKind { SYSTEMIC_MASS, ETHANOL_BAC, PHASE_ENVELOPE }
enum class PkWaterfallEventKind { DOSE, MEAL, BEDTIME, NOTE, NADIR, WORKOUT, PEAK, LEVEL }

data class PkCurveSample(val low: Double, val nominal: Double, val high: Double)

data class PkWaterfallLaneModel(
    val compoundId: String,
    val compoundName: String,
    val kind: PkWaterfallLaneKind,
    val displayUnit: DoseUnit?,
    val unitLabel: String,
    val scaleMax: Double,
    val low: DoubleArray,
    val nominal: DoubleArray,
    val high: DoubleArray,
    val isCollapsed: Boolean,
    val cautionValue: Double?,
    val scaleChipLabel: String,
) {
    override fun equals(other: Any?): Boolean =
        other is PkWaterfallLaneModel && compoundId == other.compoundId && compoundName == other.compoundName &&
            kind == other.kind && displayUnit == other.displayUnit &&
            unitLabel == other.unitLabel && scaleMax == other.scaleMax && isCollapsed == other.isCollapsed &&
            cautionValue == other.cautionValue && scaleChipLabel == other.scaleChipLabel &&
            low.contentEquals(other.low) && nominal.contentEquals(other.nominal) && high.contentEquals(other.high)

    override fun hashCode(): Int = arrayOf(
        compoundId, compoundName, kind, displayUnit, unitLabel, scaleMax,
        low.contentHashCode(), nominal.contentHashCode(), high.contentHashCode(),
        isCollapsed, cautionValue, scaleChipLabel,
    ).contentHashCode()
}

data class PkWaterfallEvent(
    val id: String,
    val kind: PkWaterfallEventKind,
    val epochSec: Long,
    val endEpochSec: Long? = null,
    val title: String,
    val detail: String? = null,
    val isMeasured: Boolean = false,
    val doseId: String? = null,
    val isMovable: Boolean = false,
    val canCommit: Boolean = false,
    val lockLabel: String? = null,
    val compoundId: String? = null,
)

data class PkVerticalWaterfallModel(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val dpPerHour: Float,
    val sampleEpochs: LongArray,
    val lanes: List<PkWaterfallLaneModel>,
    val events: List<PkWaterfallEvent>,
    val hourTicks: List<Pair<Long, String?>>,
    val bedtimeEpochSec: Long?,
    val sleepEndEpochSec: Long?,
    val bedtimeIsMeasured: Boolean,
    val nowEpochSec: Long?,
    val depotLabel: String?,
    val restLine: String,
    val measuredHr: List<Pair<Long, Double>> = emptyList(),
    val provenanceSummary: String = "",
    val provenanceCitation: String = "",
    val disclaimer: String? = null,
    val rangeLegend: String? = null,
) {
    val heightDp: Float get() = (endEpochSec - startEpochSec) / 3600f * dpPerHour + 2 * PK_WATERFALL_VERTICAL_PAD_DP
    val isEmpty: Boolean get() = lanes.isEmpty() && events.none { it.kind == PkWaterfallEventKind.DOSE }
}

data class PkWaterfallColumns(
    val spineW: Float, val fieldLeft: Float, val laneW: Float,
    val visibleLanes: Int, val gutterLeft: Float, val gutterW: Float,
    val overlaid: Boolean = false,
)

data class PkWaterfallMovePreview(
    val lane: PkWaterfallLaneModel, val originalEpochSec: Long, val previewEpochSec: Long,
    val bedtimeBefore: PkCurveSample?, val bedtimeAfter: PkCurveSample?,
    val summary: String, val canCommit: Boolean, val blockLabel: String?,
)

data class PkWaterfallMoveState(
    val armedDoseId: String? = null, val originalEpochSec: Long? = null,
    val previewEpochSec: Long? = null, val isDragging: Boolean = false,
)

sealed interface PkWaterfallMoveEvent {
    data class Arm(val doseId: String, val originalEpochSec: Long) : PkWaterfallMoveEvent
    data object Disarm : PkWaterfallMoveEvent
    data class DragTo(val rawEpochSec: Long, val bounds: LongRange) : PkWaterfallMoveEvent
    data object Release : PkWaterfallMoveEvent
    data object Reset : PkWaterfallMoveEvent
    data class ConfirmSave(val nowEpochSec: Long, val canCommit: Boolean) : PkWaterfallMoveEvent
    data object DatasetChanged : PkWaterfallMoveEvent
}

sealed interface PkWaterfallMoveEffect {
    data object HapticDetent : PkWaterfallMoveEffect
    data class CommitDoseTime(val doseId: String, val newEpochSec: Long) : PkWaterfallMoveEffect
}

class PkLuminanceLaneModel(
    val compoundId: String,
    val label: String,
    val alphas: FloatArray,
) {
    override fun equals(other: Any?): Boolean =
        other is PkLuminanceLaneModel && compoundId == other.compoundId && label == other.label &&
            alphas.contentEquals(other.alphas)

    override fun hashCode(): Int =
        arrayOf(compoundId, label, alphas.contentHashCode()).contentHashCode()
}

data class PkLuminanceStripModel(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val lanes: List<PkLuminanceLaneModel>,
    val bedtimeFraction: Float?,
    val isBedtimeCaution: Boolean,
)

internal object WaterfallLayoutMath {
    fun pkPlumeDrawsSolidEdge(isCollapsed: Boolean): Boolean = isCollapsed

    fun resolveColumns(
        totalWidthDp: Float,
        laneCount: Int,
        spineWidthDp: Float = PK_WATERFALL_SPINE_WIDTH_DP,
        wideCalloutGutter: Boolean = false,
    ): PkWaterfallColumns {
        val spine = spineWidthDp
        val baseShare = when {
            laneCount <= 2 -> 0.40f
            laneCount == 3 -> 0.46f
            else -> 0.52f
        }
        val share = if (wideCalloutGutter) minOf(baseShare, 0.40f) else baseShare
        val field = (totalWidthDp - spine).coerceAtLeast(0f) * share
        val gap = PK_WATERFALL_LANE_GAP_DP
        val fit = ((field + gap) / (PK_WATERFALL_MIN_LANE_WIDTH_DP + gap)).toInt()
        val visible = minOf(laneCount, PK_WATERFALL_MAX_LANES, fit.coerceAtLeast(1))
        val laneW = if (visible == 0) 0f else
            ((field - (visible - 1) * gap) / visible).coerceAtMost(PK_WATERFALL_MAX_LANE_WIDTH_DP)
        return PkWaterfallColumns(spine, spine, laneW, visible, spine + field, (totalWidthDp - spine - field).coerceAtLeast(0f))
    }

    fun resolveOverlaidColumns(
        totalWidthDp: Float,
        laneCount: Int,
        spineWidthDp: Float = PK_WATERFALL_SPINE_WIDTH_DP,
        wideCalloutGutter: Boolean = false,
    ): PkWaterfallColumns {
        val spine = spineWidthDp
        val share = if (wideCalloutGutter) 0.40f else 0.52f
        val field = (totalWidthDp - spine).coerceAtLeast(0f) * share
        return PkWaterfallColumns(spine, spine, field, laneCount, spine + field, (totalWidthDp - spine - field).coerceAtLeast(0f), overlaid = true)
    }

    fun relaxEventOffsets(trueY: FloatArray, minGap: Float, top: Float, bottom: Float): FloatArray {
        if (trueY.isEmpty()) return trueY
        val safeBottom = maxOf(top, bottom)
        val gap = if (trueY.size == 1) minGap else minOf(minGap, (safeBottom - top) / (trueY.size - 1))
        val y = trueY.copyOf()
        y[0] = maxOf(top, y[0])
        for (i in 1..y.lastIndex) y[i] = maxOf(y[i], y[i - 1] + gap)
        if (y.last() > safeBottom) {
            y[y.lastIndex] = safeBottom
            for (i in y.lastIndex - 1 downTo 0) y[i] = minOf(y[i], y[i + 1] - gap).coerceAtLeast(top)
        }
        return y
    }

    fun relaxEventOffsetsWithHeights(trueY: FloatArray, itemHeights: FloatArray, top: Float, plotHeight: Float): FloatArray {
        if (trueY.isEmpty()) return trueY
        val available = (plotHeight - 2f * top).coerceAtLeast(0f)
        val lastHeight = itemHeights.last().coerceAtMost(available)
        val safeBottom = (plotHeight - top - lastHeight).coerceAtLeast(top)
        val prefixSum = (0 until trueY.lastIndex).fold(0f) { acc, i -> acc + itemHeights[i] }
        val scale = if (prefixSum <= 0f) 1f else minOf(1f, (safeBottom - top) / prefixSum)
        val y = trueY.copyOf()
        y[0] = maxOf(top, y[0])
        for (i in 1..y.lastIndex) {
            y[i] = maxOf(y[i], y[i - 1] + itemHeights[i - 1] * scale)
        }
        if (y.last() > safeBottom) {
            y[y.lastIndex] = safeBottom
            for (i in y.lastIndex - 1 downTo 0) {
                y[i] = minOf(y[i], y[i + 1] - itemHeights[i] * scale).coerceAtLeast(top)
            }
        }
        return y
    }

    fun snapToDetent(epochSec: Long): Long =
        Math.floorDiv(epochSec + PK_WATERFALL_DETENT_SEC / 2, PK_WATERFALL_DETENT_SEC) * PK_WATERFALL_DETENT_SEC

    fun reducePkWaterfallMove(
        state: PkWaterfallMoveState, event: PkWaterfallMoveEvent,
    ): Pair<PkWaterfallMoveState, PkWaterfallMoveEffect?> = when (event) {
        is PkWaterfallMoveEvent.Arm -> (if (state.armedDoseId == event.doseId) PkWaterfallMoveState()
            else PkWaterfallMoveState(event.doseId, event.originalEpochSec)) to null
        PkWaterfallMoveEvent.Disarm, PkWaterfallMoveEvent.DatasetChanged -> PkWaterfallMoveState() to null
        PkWaterfallMoveEvent.Release -> state.copy(isDragging = false) to null
        PkWaterfallMoveEvent.Reset -> state.copy(previewEpochSec = null, isDragging = false) to null
        is PkWaterfallMoveEvent.DragTo -> {
            if (state.armedDoseId == null || event.bounds.isEmpty()) state to null
            else {
                val epoch = snapToDetent(event.rawEpochSec).coerceIn(event.bounds).takeUnless { it == state.originalEpochSec }
                state.copy(previewEpochSec = epoch, isDragging = true) to
                    PkWaterfallMoveEffect.HapticDetent.takeIf { epoch != state.previewEpochSec }
            }
        }
        is PkWaterfallMoveEvent.ConfirmSave -> {
            val id = state.armedDoseId
            val epoch = state.previewEpochSec
            if (id != null && epoch != null && epoch != state.originalEpochSec && epoch <= event.nowEpochSec && event.canCommit)
                PkWaterfallMoveState() to PkWaterfallMoveEffect.CommitDoseTime(id, epoch)
            else state to null
        }
    }

    fun laneSample(model: PkVerticalWaterfallModel, lane: PkWaterfallLaneModel, epoch: Long): PkCurveSample {
        val epochs = model.sampleEpochs
        val ts = epoch.coerceIn(model.startEpochSec, model.endEpochSec)
        val left = ((ts - model.startEpochSec) / PK_WATERFALL_STEP_SEC).toInt().coerceIn(0, epochs.lastIndex)
        val right = minOf(left + 1, epochs.lastIndex)
        val fraction = if (right == left) 0.0 else (ts - epochs[left]).toDouble() / (epochs[right] - epochs[left])
        fun value(array: DoubleArray) = array[left] + fraction * (array[right] - array[left])
        return PkCurveSample(value(lane.low), value(lane.nominal), value(lane.high))
    }

    fun buildScrubReadout(
        model: PkVerticalWaterfallModel,
        visibleLanes: List<PkWaterfallLaneModel>,
        epochSec: Long,
        zone: ZoneId,
        timeFormatter: (Long, ZoneId) -> String,
    ): String = buildList {
        add(timeFormatter(epochSec, zone))
        for (lane in visibleLanes) {
            val sampleVal = formatLaneSampleValue(lane, laneSample(model, lane, epochSec))
            add("${lane.compoundName} $sampleVal")
        }
        model.measuredHr.minByOrNull { abs(it.first - epochSec) }
            ?.takeIf { abs(it.first - epochSec) <= 600 }?.let { add("HR ${it.second.roundToInt()} bpm") }
    }.joinToString(" · ")

    private fun formatLaneSampleValue(lane: PkWaterfallLaneModel, sample: PkCurveSample): String = when (lane.kind) {
        PkWaterfallLaneKind.SYSTEMIC_MASS -> {
            val unit = requireNotNull(lane.displayUnit)
            val factor = unit.toCanonicalFactor
            val range = formatMassRange(sample.low * factor, sample.nominal * factor, sample.high * factor, unit, lane.isCollapsed)
            if (lane.isCollapsed) "$range (your half-life)" else "$range est."
        }
        PkWaterfallLaneKind.ETHANOL_BAC -> {
            val lo = String.format(Locale.US, "%.2f", minOf(sample.low, sample.nominal, sample.high).coerceAtLeast(0.0))
            val hi = String.format(Locale.US, "%.2f", maxOf(sample.low, sample.nominal, sample.high).coerceAtLeast(0.0))
            "${if (lo == hi) "$lo g/dL" else "$lo–$hi g/dL"} est."
        }
        PkWaterfallLaneKind.PHASE_ENVELOPE -> "${sample.low.roundToInt()}–${sample.high.roundToInt()}% rel. phase"
    }

    private fun formatMassRange(lowCanon: Double, nomCanon: Double, highCanon: Double, unit: DoseUnit, collapsed: Boolean): String {
        if (collapsed) return DoseQuantity(nomCanon.coerceAtLeast(0.0) / unit.toCanonicalFactor, unit).formatCompact()
        val lo = minOf(lowCanon, nomCanon, highCanon).coerceAtLeast(0.0)
        val hi = maxOf(lowCanon, nomCanon, highCanon).coerceAtLeast(0.0)
        val dispUnit = when (unit) {
            DoseUnit.MG -> if (hi > 0.0 && hi < 0.5) DoseUnit.MCG else DoseUnit.MG
            DoseUnit.MCG -> if (hi >= 1.5) DoseUnit.MG else DoseUnit.MCG
            else -> unit
        }
        val f = dispUnit.toCanonicalFactor
        fun num(v: Double): String {
            if (!v.isFinite() || v <= 0.0) return "0"
            val r = when {
                v >= 20.0 -> String.format(Locale.US, "%.0f", v)
                v >= 1.0 -> String.format(Locale.US, "%.1f", v)
                else -> String.format(Locale.US, "%.2f", v)
            }
            return if (r.contains('.')) r.trimEnd('0').trimEnd('.') else r
        }
        val a = num(lo / f)
        val b = num(hi / f)
        return if (a == b) "$a ${dispUnit.symbol}" else "$a–$b ${dispUnit.symbol}"
    }
}
