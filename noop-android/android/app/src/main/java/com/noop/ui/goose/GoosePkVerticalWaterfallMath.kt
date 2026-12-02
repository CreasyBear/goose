package com.noop.ui.goose

import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val PK_WATERFALL_DP_PER_HOUR = 28f
internal const val PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP = 560f
internal const val PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR = 12f
internal const val PK_WATERFALL_STEP_SEC = 300L
internal const val PK_WATERFALL_MAX_LANES = 4
internal const val PK_WATERFALL_MIN_LANE_WIDTH_DP = 24f
internal const val PK_WATERFALL_MAX_LANE_WIDTH_DP = 128f
internal const val PK_WATERFALL_SPINE_WIDTH_DP = 44f
internal const val PK_WATERFALL_LANE_GAP_DP = 6f
internal const val PK_WATERFALL_VERTICAL_PAD_DP = 8f
internal const val PK_WATERFALL_EVENT_MIN_GAP_DP = 32f
internal const val PK_WATERFALL_DETENT_SEC = 900L
internal const val PK_WATERFALL_SCRUB_HOLD_MS = 140L
internal const val PK_PLUME_CORE_ALPHA = 0.46f
internal const val PK_PLUME_PENUMBRA_ALPHA = 0.18f
internal const val PK_PLUME_EDGE_WIDTH_DP = 1.25f
internal const val PK_PLUME_SCALE_HEADROOM = 1.08
internal const val PK_PLUME_LEGEND_POPULATION = "Solid core: fast clearers · Soft wash: slow clearers"
internal const val PK_PLUME_LEGEND_PERSONAL = "Single edge: personal t½"
internal const val PK_WATERFALL_FOOD_LOCK = "FOOD LOG · EDIT TIME IN FOOD"
internal const val PK_WATERFALL_FUTURE_LOCK = "FUTURE · PREVIEW ONLY"

internal enum class PkWaterfallLaneKind { SYSTEMIC_MASS, ETHANOL_BAC, PHASE_ENVELOPE }
internal enum class PkWaterfallEventKind { DOSE, MEAL, BEDTIME, NOTE, NADIR, WORKOUT }

internal data class PkWaterfallLane(
    val compoundId: String,
    val compoundName: String,
    val colorRole: PkSeriesColorRole,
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
        other is PkWaterfallLane && compoundId == other.compoundId && compoundName == other.compoundName &&
            colorRole == other.colorRole && kind == other.kind && displayUnit == other.displayUnit &&
            unitLabel == other.unitLabel && scaleMax == other.scaleMax && isCollapsed == other.isCollapsed &&
            cautionValue == other.cautionValue && scaleChipLabel == other.scaleChipLabel &&
            low.contentEquals(other.low) && nominal.contentEquals(other.nominal) && high.contentEquals(other.high)

    override fun hashCode(): Int = arrayOf(
        compoundId, compoundName, colorRole, kind, displayUnit, unitLabel, scaleMax,
        low.contentHashCode(), nominal.contentHashCode(), high.contentHashCode(),
        isCollapsed, cautionValue, scaleChipLabel,
    ).contentHashCode()
}

internal data class PkWaterfallEvent(
    val id: String,
    val kind: PkWaterfallEventKind,
    val epochSec: Long,
    val endEpochSec: Long? = null,
    val title: String,
    val detail: String? = null,
    val colorRole: PkSeriesColorRole? = null,
    val isMeasured: Boolean = false,
    val doseId: String? = null,
    val isMovable: Boolean = false,
    val canCommit: Boolean = false,
    val lockLabel: String? = null,
)

internal data class PkVerticalWaterfallModel(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val dpPerHour: Float,
    val sampleEpochs: LongArray,
    val lanes: List<PkWaterfallLane>,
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

internal data class PkWaterfallColumns(
    val spineW: Float, val fieldLeft: Float, val laneW: Float,
    val visibleLanes: Int, val gutterLeft: Float, val gutterW: Float,
)

internal data class PkWaterfallMovePreview(
    val lane: PkWaterfallLane, val originalEpochSec: Long, val previewEpochSec: Long,
    val bedtimeBefore: PkCurveSample?, val bedtimeAfter: PkCurveSample?,
    val summary: String, val canCommit: Boolean, val blockLabel: String?,
)

internal data class PkWaterfallMoveState(
    val armedDoseId: String? = null, val originalEpochSec: Long? = null,
    val previewEpochSec: Long? = null, val isDragging: Boolean = false,
)

internal sealed interface PkWaterfallMoveEvent {
    data class Arm(val doseId: String, val originalEpochSec: Long) : PkWaterfallMoveEvent
    data object Disarm : PkWaterfallMoveEvent
    data class DragTo(val rawEpochSec: Long, val bounds: LongRange) : PkWaterfallMoveEvent
    data object Release : PkWaterfallMoveEvent
    data object Reset : PkWaterfallMoveEvent
    data class ConfirmSave(val nowEpochSec: Long, val canCommit: Boolean) : PkWaterfallMoveEvent
    data object DatasetChanged : PkWaterfallMoveEvent
}

internal sealed interface PkWaterfallMoveEffect {
    data object HapticDetent : PkWaterfallMoveEffect
    data class CommitDoseTime(val doseId: String, val newEpochSec: Long) : PkWaterfallMoveEffect
}

internal object GoosePkVerticalWaterfallMath {
    fun pkPlumeDrawsSolidEdge(isCollapsed: Boolean): Boolean = isCollapsed

    fun resolveDayHorizon(
        day: LocalDate, zone: ZoneId, todayDoseEpochs: List<Long>, bedtimeEpochSec: Long?,
    ): Pair<Long, Long> {
        val midnight = day.atStartOfDay(zone)
        val standardStart = day.atTime(6, 0).atZone(zone)
        val nextDay = day.plusDays(1)
        val standardEnd = nextDay.atTime(2, 0).atZone(zone)
        val early = todayDoseEpochs.minOrNull()?.takeIf { it < standardStart.plusMinutes(30).toEpochSecond() }
        val start = early?.let { maxOf(midnight, atZone(it, zone).minusHours(1).truncatedTo(ChronoUnit.HOURS)) }
            ?: standardStart
        val late = maxOf(
            bedtimeEpochSec?.let { atZone(it, zone).plusHours(3) } ?: standardEnd,
            todayDoseEpochs.maxOrNull()?.let { atZone(it, zone).plusHours(2) } ?: standardEnd,
        )
        val end = minOf(nextDay.atTime(6, 0).atZone(zone), maxOf(standardEnd, ceilHour(late)))
        return start.toEpochSecond() to end.toEpochSecond()
    }

    fun resolveDetailHorizon(snapshot: PkDoseActivityDetailSnapshot): Pair<Long, Long> {
        val last = maxOf(snapshot.activeWindowEndEpochSec, snapshot.thatNight.sleepEndEpochSec ?: 0,
            snapshot.dose.takenAtEpochSec + 12 * 3600)
        return snapshot.windowStartEpochSec to minOf(snapshot.windowEndEpochSec, ceilHour(atZone(last + 3600, ZoneOffset.UTC)).toEpochSecond())
    }

    fun resolveDetailDpPerHour(spanHours: Float): Float =
        (PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP / spanHours)
            .coerceIn(PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR, PK_WATERFALL_DP_PER_HOUR)

    fun resolveColumns(totalWidthDp: Float, laneCount: Int): PkWaterfallColumns {
        val spine = PK_WATERFALL_SPINE_WIDTH_DP
        val field = (totalWidthDp - spine).coerceAtLeast(0f) * when {
            laneCount <= 2 -> 0.40f
            laneCount == 3 -> 0.46f
            else -> 0.52f
        }
        val gap = PK_WATERFALL_LANE_GAP_DP
        val fit = ((field + gap) / (PK_WATERFALL_MIN_LANE_WIDTH_DP + gap)).toInt()
        val visible = minOf(laneCount, PK_WATERFALL_MAX_LANES, fit.coerceAtLeast(1))
        val laneW = if (visible == 0) 0f else
            ((field - (visible - 1) * gap) / visible).coerceAtMost(PK_WATERFALL_MAX_LANE_WIDTH_DP)
        return PkWaterfallColumns(spine, spine, laneW, visible, spine + field, (totalWidthDp - spine - field).coerceAtLeast(0f))
    }

    fun buildLane(
        spec: PkCompoundSpec, colorRole: PkSeriesColorRole, curve: PkCurveResult,
        start: Long, end: Long, doseReference: Double?,
    ): PkWaterfallLane? {
        val kind = when (curve) {
            is PkCurveResult.SystemicMassCurve -> PkWaterfallLaneKind.SYSTEMIC_MASS
            is PkCurveResult.EthanolBacCurve -> PkWaterfallLaneKind.ETHANOL_BAC
            is PkCurveResult.PhaseEnvelopeCurve -> PkWaterfallLaneKind.PHASE_ENVELOPE
            else -> return null
        }
        val samples = sampleGrid(start, end).map { GoosePkLuminanceMath.samplePkCurveAt(curve, it) ?: PkCurveSample(0.0, 0.0, 0.0) }
        val peak = samples.maxOf { it.high }
        if (peak <= 0.0) return null
        val unit = (curve as? PkCurveResult.SystemicMassCurve)?.let { resolvePreferredDisplayUnit(it.displayUnit, peak) }
        val phase = kind == PkWaterfallLaneKind.PHASE_ENVELOPE
        val factor = unit?.toCanonicalFactor ?: if (phase) 0.01 else 1.0
        val scale = if (phase) 100.0 else maxOf(peak * PK_PLUME_SCALE_HEADROOM,
            GoosePkLuminanceMath.resolvePkLaneReferenceScale(peak, doseReference, curve)) / factor
        val label = unit?.symbol ?: if (phase) "% phase" else "g/dL"
        return PkWaterfallLane(spec.id, formatConsumerCompoundName(spec.id, spec.name), colorRole, kind, unit, label, scale,
            DoubleArray(samples.size) { samples[it].low / factor },
            DoubleArray(samples.size) { samples[it].nominal / factor },
            DoubleArray(samples.size) { samples[it].high / factor },
            (curve as? PkCurveResult.SystemicMassCurve)?.isRibbonCollapsed == true,
            spec.pkBedtimeCaution(curve)?.div(factor), scaleLabel(scale, label))
    }

    fun buildDayModel(snapshot: Pk24hSnapshot, zone: ZoneId, nowEpochSec: Long): PkVerticalWaterfallModel {
        val sleep = snapshot.nocturnalNadir
        val measured = sleep.sleepStartEpochSec != null
        val bedtime = sleep.sleepStartEpochSec ?: snapshot.plannedBedtimeEpochSec
        val (start, end) = resolveDayHorizon(snapshot.day, zone, snapshot.todayDoses.map { it.takenAtEpochSec }, bedtime)
        val lanes = resolveActiveKineticPkEntries(snapshot).filterNot { it.isWeeklyDepot }.mapNotNull { (spec, _, role) ->
            val curve = evaluateDayCurve(snapshot, spec, snapshot.doseInputsByCompoundId[spec.id].orEmpty(), start, end)
            buildLane(spec, role, curve, start, end, snapshot.pkDoseReference(spec))
        }
        val ethanol = snapshot.curvesByCompoundId.values.filterIsInstance<PkCurveResult.EthanolBacCurve>().firstOrNull()
        val model = PkVerticalWaterfallModel(start, end, PK_WATERFALL_DP_PER_HOUR, sampleGrid(start, end), lanes,
            dayEvents(snapshot, lanes) + mealEvents(snapshot.mealEpochsSec, start, end), hourTicks(start, end, zone),
            bedtime?.takeIf { it in start..end }, sleep.sleepEndEpochSec, measured, nowEpochSec.takeIf { it in start..end },
            GooseUnifiedDayProfileMath.extractWeeklyDepotCrown(snapshot)?.label, "24H ACTIVE LOAD",
            disclaimer = ethanol?.disclaimer?.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER })
        val withBedtime = model.copy(events = (model.events + listOfNotNull(bedtimeEvent(model, zone))).sortedBy { it.epochSec })
        return withBedtime.copy(restLine = bedtimeResidualLine(withBedtime, lanes, zone) ?: model.restLine)
    }

    fun buildDoseDetailModel(
        snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId,
        measuredSleepHr: List<Pair<Long, Double>>, rhrNadirEpochSec: Long?,
    ): PkVerticalWaterfallModel {
        val (start, end) = resolveDetailHorizon(snapshot)
        val spec = snapshot.compound
        val lane = buildLane(spec, pkSeriesColorRoleFor(spec.id, 0), snapshot.curve, start, end,
            snapshot.dose.doseAmount.takeUnless { snapshot.dose.doseUnknown }?.let { it * snapshot.dose.doseUnit.toCanonicalFactor })
        val night = snapshot.thatNight
        val hr = measuredSleepHr.filter { (ts, bpm) -> ts in start..end && bpm in 30.0..220.0 }.sortedBy { it.first }
        val target = rhrNadirEpochSec ?: night.sleepStartEpochSec?.let { s ->
            night.rhrNadirOffsetHours?.takeIf { it > 0 }?.let { s + (it * 3600).toLong() }
        }
        val nadir = if (target != null && target in start..end) hr.minByOrNull { abs(it.first - target) } else hr.minByOrNull { it.second }
        val copy = detailCopy(snapshot, zone)
        val model = PkVerticalWaterfallModel(start, end, resolveDetailDpPerHour((end - start) / 3600f),
            sampleGrid(start, end), listOfNotNull(lane).filterNot { snapshot.isLongActingWeekly },
            detailEvents(snapshot, start, end, lane?.colorRole), hourTicks(start, end, zone),
            night.sleepStartEpochSec?.takeIf { it in start..end }, night.sleepEndEpochSec, true, null, null,
            copy.restLine, hr, detailProvenance(spec), spec.provenance.citation, copy.disclaimer, copy.rangeLegend)
        return model.copy(events = (model.events + listOfNotNull(
            bedtimeEvent(model, zone)?.let { event ->
                event.copy(detail = lane?.let { laneClause(it, laneSample(model, it, event.epochSec)) })
            },
            nadir?.let { (ts, bpm) -> PkWaterfallEvent("nadir", PkWaterfallEventKind.NADIR, ts,
                title = "RHR NADIR ${bpm.roundToInt()} bpm", isMeasured = true) },
        )).sortedBy { it.epochSec })
    }

    fun relaxEventOffsets(trueY: FloatArray, minGap: Float, top: Float, bottom: Float): FloatArray {
        if (trueY.isEmpty()) return trueY
        val gap = if (trueY.size == 1) minGap else minOf(minGap, (bottom - top) / (trueY.size - 1))
        val y = trueY.copyOf()
        y[0] = maxOf(top, y[0])
        for (i in 1..y.lastIndex) y[i] = maxOf(y[i], y[i - 1] + gap)
        if (y.last() > bottom) {
            y[y.lastIndex] = bottom
            for (i in y.lastIndex - 1 downTo 0) y[i] = minOf(y[i], y[i + 1] - gap).coerceAtLeast(top)
        }
        return y
    }

    fun snapToDetent(epochSec: Long): Long =
        Math.floorDiv(epochSec + PK_WATERFALL_DETENT_SEC / 2, PK_WATERFALL_DETENT_SEC) * PK_WATERFALL_DETENT_SEC

    fun resolveMoveBounds(model: PkVerticalWaterfallModel, dose: DoseEvent, zone: ZoneId): LongRange {
        val day = atZone(dose.takenAtEpochSec, zone).toLocalDate()
        return maxOf(model.startEpochSec, day.atStartOfDay(zone).toEpochSecond())..
            minOf(model.endEpochSec - 3600, day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1)
    }

    fun buildScrubReadout(model: PkVerticalWaterfallModel, visibleLanes: List<PkWaterfallLane>, epochSec: Long, zone: ZoneId): String =
        buildList {
            add(formatEpochHm(epochSec, zone))
            for (lane in visibleLanes) add(laneClause(lane, laneSample(model, lane, epochSec)))
            model.measuredHr.minByOrNull { abs(it.first - epochSec) }
                ?.takeIf { abs(it.first - epochSec) <= 600 }?.let { add("HR ${it.second.roundToInt()} bpm") }
        }.joinToString(" · ")

    fun bedtimeResidualLine(model: PkVerticalWaterfallModel, lanes: List<PkWaterfallLane>, zone: ZoneId): String? {
        val bedtime = model.bedtimeEpochSec ?: return null
        val clauses = bedtimeClauses(model, lanes, bedtime)
        if (clauses.isEmpty()) return null
        val prefix = if (model.bedtimeIsMeasured) "Sleep" else "Bedtime"
        return "$prefix ${formatEpochHm(bedtime, zone)}: $clauses"
    }

    fun previewMovedDose(
        base: PkVerticalWaterfallModel, snapshot: Pk24hSnapshot, doseId: String,
        newEpochSec: Long, zone: ZoneId, nowEpochSec: Long,
    ): PkWaterfallMovePreview? {
        val event = base.events.firstOrNull { it.doseId == doseId && it.isMovable } ?: return null
        val dose = snapshot.todayDoses.first { it.id == doseId }
        val spec = snapshot.allCompounds.first { it.id.equals(dose.compoundId, ignoreCase = true) }
        val baseLane = base.lanes.first { it.compoundId == spec.id }
        val bounds = resolveMoveBounds(base, dose, zone)
        val epoch = newEpochSec.coerceIn(bounds)
        val inputs = snapshot.doseInputsByCompoundId.getValue(spec.id)
        val curve = evaluateDayCurve(snapshot, spec,
            inputs.map { if (it.id == doseId) it.copy(takenAtEpochSec = epoch) else it }, base.startEpochSec, base.endEpochSec)
        var lane = buildLane(spec, baseLane.colorRole, curve, base.startEpochSec, base.endEpochSec, snapshot.pkDoseReference(spec))
            ?: return null
        val conversion = (baseLane.displayUnit?.toCanonicalFactor ?: 1.0) / (lane.displayUnit?.toCanonicalFactor ?: 1.0)
        val scale = maxOf(baseLane.scaleMax * conversion, lane.scaleMax)
        lane = lane.copy(scaleMax = scale, scaleChipLabel = scaleLabel(scale, lane.unitLabel))
        val before = base.bedtimeEpochSec?.let { laneSample(base, baseLane, it) }
            ?.let { PkCurveSample(it.low * conversion, it.nominal * conversion, it.high * conversion) }
        val after = base.bedtimeEpochSec?.let { laneSample(base, lane, it) }
        val summary = buildString {
            append("${lane.compoundName} ${formatEpochHm(dose.takenAtEpochSec, zone)} → ${formatEpochHm(epoch, zone)}")
            if (before != null && after != null) append(" · Bedtime ${laneValue(lane, after)} (${deltaLabel(lane, after.high - before.high)})")
        }
        val block = if (epoch > nowEpochSec) PK_WATERFALL_FUTURE_LOCK else event.lockLabel
        return PkWaterfallMovePreview(lane, dose.takenAtEpochSec, epoch, before, after, summary,
            event.canCommit && epoch <= nowEpochSec && epoch != dose.takenAtEpochSec, block)
    }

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

    private fun atZone(epoch: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochSecond(epoch).atZone(zone)

    private fun ceilHour(time: ZonedDateTime): ZonedDateTime {
        val floor = time.truncatedTo(ChronoUnit.HOURS)
        return if (floor == time) floor else floor.plusHours(1)
    }

    private fun sampleGrid(start: Long, end: Long): LongArray {
        val span = end - start
        val last = (span + PK_WATERFALL_STEP_SEC - 1) / PK_WATERFALL_STEP_SEC
        return LongArray(last.toInt() + 1) { minOf(end, start + it * PK_WATERFALL_STEP_SEC) }
    }

    private fun hourTicks(start: Long, end: Long, zone: ZoneId): List<Pair<Long, String?>> =
        generateSequence(ceilHour(atZone(start, zone))) { it.plusHours(1) }
            .takeWhile { it.toEpochSecond() <= end }.map {
                val epoch = it.toEpochSecond()
                epoch to if (it.hour % 2 == 0) formatEpochHm(epoch, zone) else null
            }.toList()

    private fun scaleLabel(scale: Double, label: String): String = when (label) {
        "% phase" -> "≤100%"
        "g/dL" -> "≤${formatPlotYTick(scale, label)}"
        else -> "≤${formatPlotYTick(scale, label)} $label"
    }

    private fun evaluateDayCurve(snapshot: Pk24hSnapshot, spec: PkCompoundSpec, inputs: List<PkDoseInput>, start: Long, end: Long) =
        PkEngine.evaluateCurve(spec, inputs, start, end, PK_WATERFALL_STEP_SEC, snapshot.bodyContext, snapshot.mealEpochsSec)

    private fun mealEvents(times: List<Long>, start: Long, end: Long): List<PkWaterfallEvent> =
        times.filter { it in start..end }.map { PkWaterfallEvent("meal-$it", PkWaterfallEventKind.MEAL, it, title = "Meal") }

    private fun dayEvents(snapshot: Pk24hSnapshot, lanes: List<PkWaterfallLane>): List<PkWaterfallEvent> =
        snapshot.todayDoses.map { dose ->
            val spec = snapshot.allCompounds.firstOrNull { it.id.equals(dose.compoundId, ignoreCase = true) }
            val curve = snapshot.curvesByCompoundId[spec?.id]
            val lane = lanes.firstOrNull { it.compoundId == spec?.id }
            val movable = lane != null && !dose.doseUnknown && snapshot.doseInputsByCompoundId[spec?.id].orEmpty().any { it.id == dose.id }
            val canCommit = movable && (dose.sourceKind == DoseSourceKind.MANUAL || dose.sourceKind == DoseSourceKind.SCHEDULE)
            doseEvent(dose, spec, lane?.colorRole, curve).copy(
                isMovable = movable, canCommit = canCommit, lockLabel = PK_WATERFALL_FOOD_LOCK.takeIf { movable && !canCommit },
            )
        }

    private fun doseEvent(dose: DoseEvent, spec: PkCompoundSpec?, role: PkSeriesColorRole?, curve: PkCurveResult?): PkWaterfallEvent {
        val end = (curve as? PkCurveResult.NonKinetic)?.absorptionWindowHours?.endInclusive
            ?.let { dose.takenAtEpochSec + (it * 3600).toLong() }
        val detail = when {
            dose.doseUnknown -> "amount unrecorded"
            curve is PkCurveResult.NonKinetic || curve is PkCurveResult.SaturationTimeline -> "intake · no curve"
            else -> null
        }
        return PkWaterfallEvent("dose-${dose.id}", PkWaterfallEventKind.DOSE, dose.takenAtEpochSec,
            end, formatConsumerDoseTitle(dose, spec), detail, role, doseId = dose.id)
    }

    private fun detailEvents(snapshot: PkDoseActivityDetailSnapshot, start: Long, end: Long, role: PkSeriesColorRole?) = buildList {
        add(doseEvent(snapshot.dose, snapshot.compound, role, snapshot.curve))
        addAll(mealEvents(snapshot.mealEpochsSec, start, end))
        for (note in snapshot.sessionNotes.filter { it.recordedAtEpochSec in start..end }) {
            val detail = listOfNotNull(note.mood?.label, note.intensity?.let { "$it/5" }, note.text.takeIf { it.isNotBlank() })
                .joinToString(" · ")
            add(PkWaterfallEvent("note-${note.id}", PkWaterfallEventKind.NOTE, note.recordedAtEpochSec,
                title = formatRelativeOffsetLabel(snapshot.dose.takenAtEpochSec, note.recordedAtEpochSec), detail = detail))
        }
        for (workout in snapshot.activeWorkouts.filter { it.endEpochSec >= start && it.startEpochSec <= end }) {
            add(PkWaterfallEvent("workout-${workout.startEpochSec}", PkWaterfallEventKind.WORKOUT,
                maxOf(start, workout.startEpochSec), minOf(end, workout.endEpochSec), workout.sport))
        }
    }

    private fun bedtimeEvent(model: PkVerticalWaterfallModel, zone: ZoneId): PkWaterfallEvent? {
        val epoch = model.bedtimeEpochSec ?: return null
        val hm = formatEpochHm(epoch, zone)
        return PkWaterfallEvent("bedtime", PkWaterfallEventKind.BEDTIME, epoch,
            title = if (model.bedtimeIsMeasured) "SLEEP $hm" else "BEDTIME $hm · PLANNED",
            detail = bedtimeClauses(model, model.lanes, epoch).ifEmpty { null },
            colorRole = PkSeriesColorRole.SLEEP, isMeasured = model.bedtimeIsMeasured)
    }

    private fun bedtimeClauses(model: PkVerticalWaterfallModel, lanes: List<PkWaterfallLane>, epoch: Long): String =
        lanes.filter { it.cautionValue != null }.take(2).joinToString(" · ") { laneClause(it, laneSample(model, it, epoch)) }

    private fun laneSample(model: PkVerticalWaterfallModel, lane: PkWaterfallLane, epoch: Long): PkCurveSample {
        val epochs = model.sampleEpochs
        val ts = epoch.coerceIn(model.startEpochSec, model.endEpochSec)
        val left = ((ts - model.startEpochSec) / PK_WATERFALL_STEP_SEC).toInt()
        val right = minOf(left + 1, epochs.lastIndex)
        val fraction = if (right == left) 0.0 else (ts - epochs[left]).toDouble() / (epochs[right] - epochs[left])
        fun value(array: DoubleArray) = array[left] + fraction * (array[right] - array[left])
        return PkCurveSample(value(lane.low), value(lane.nominal), value(lane.high))
    }

    private fun laneClause(lane: PkWaterfallLane, sample: PkCurveSample) = "${lane.compoundName} ${laneValue(lane, sample)}"

    private fun laneValue(lane: PkWaterfallLane, sample: PkCurveSample): String = when (lane.kind) {
        PkWaterfallLaneKind.SYSTEMIC_MASS -> {
            val unit = requireNotNull(lane.displayUnit)
            val factor = unit.toCanonicalFactor
            val range = formatRangeForUnit(sample.low * factor, sample.nominal * factor, sample.high * factor, unit, lane.isCollapsed)
            if (lane.isCollapsed) "$range (personal t½)" else "$range est."
        }
        PkWaterfallLaneKind.ETHANOL_BAC -> "${formatBacRange2Dec(sample.low, sample.nominal, sample.high)} est."
        PkWaterfallLaneKind.PHASE_ENVELOPE -> "${sample.low.roundToInt()}–${sample.high.roundToInt()}% rel. phase"
    }

    private fun deltaLabel(lane: PkWaterfallLane, delta: Double): String {
        val ethanol = lane.kind == PkWaterfallLaneKind.ETHANOL_BAC
        val threshold = if (ethanol) 0.005 else 0.5 / (lane.displayUnit?.toCanonicalFactor ?: 1.0)
        if (abs(delta) < threshold) return "no change"
        val amount = if (ethanol) formatBac2Dec(abs(delta)) else formatTrimmedPlotNumber(abs(delta))
        return "${if (delta >= 0) "+" else "−"}$amount ${lane.unitLabel}"
    }

    private data class DetailCopy(val restLine: String, val rangeLegend: String, val disclaimer: String?)

    private fun detailCopy(snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId): DetailCopy =
        when (val curve = snapshot.curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val range = if (curve.isRibbonCollapsed) "PERSONAL t½ OVERRIDE" else curve.halfLifeRangeHoursUsed?.let {
                    "POP. RANGE [t½ ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}]"
                } ?: "POP. EST."
                val rest = buildString {
                    curve.points.maxByOrNull { it.centralCanonical }?.let { append("Peak ~${formatEpochHm(it.epochSec, zone)}") }
                    val n = snapshot.thatNight
                    val lo = n.estimatedAtSleepOnsetLow
                    val nom = n.estimatedAtSleepOnsetNominal
                    val hi = n.estimatedAtSleepOnsetHigh
                    val bed = n.sleepStartEpochSec
                    if (lo != null && nom != null && hi != null && bed != null) {
                        val factor = curve.displayUnit.toCanonicalFactor
                        val bedRange = formatRangeForUnit(lo * factor, nom * factor, hi * factor, curve.displayUnit, curve.isRibbonCollapsed)
                        append(" · Bedtime ${formatEpochHm(bed, zone)}: $bedRange")
                    }
                    if (isEmpty()) append(formatConsumerCompoundName(snapshot.compound.id, snapshot.compound.name))
                }
                DetailCopy(rest, range, snapshot.disclaimer)
            }
            is PkCurveResult.EthanolBacCurve -> {
                val fast = curve.clearedByFastEpochSec
                val slow = curve.clearedBySlowEpochSec ?: curve.clearedByEpochSec
                val rest = if (fast != null && slow != null) "Cleared ~${formatEpochHm(fast, zone)}–${formatEpochHm(slow, zone)}"
                    else "Peak ~${formatBac2Dec(curve.peakMichaelisMentenBacGdL)} g/dL est."
                DetailCopy(rest, "POP. CLEARANCE BAND", curve.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER })
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val rest = buildList {
                    curve.peakStartNominalEpochSec?.let { add("Peak ~${formatEpochHm(it, zone)}") }
                    val fast = curve.offsetEndFastEpochSec
                    val slow = curve.offsetEndSlowEpochSec
                    if (fast != null && slow != null) add("Ends ${formatEpochHm(fast, zone)}–${formatEpochHm(slow, zone)}")
                }.joinToString(" · ").ifEmpty { "Relative duration envelope (0–100%)" }
                DetailCopy(rest, "DURATION PHASE WINDOW (CC0)", curve.disclaimer.ifBlank { PkCurveResult.PHASE_ENVELOPE_DISCLAIMER })
            }
            else -> DetailCopy("Tracked without plasma decay curve", "NON-KINETIC", snapshot.disclaimer)
        }

    private fun detailProvenance(spec: PkCompoundSpec): String = when {
        spec.isUserOverride -> "Personal t½ override · ${spec.halfLifeHours?.let(::formatCompactHours) ?: ""}"
        spec.model is KineticModel.PhaseEnvelope -> "dose.wiki CC0 · Duration phase window (not blood concentration)"
        spec.model is KineticModel.SaturableEthanol -> "Population clearance model (not a blood measurement)"
        else -> {
            val rangeTxt = spec.provenance.halfLifeRangeHours?.let {
                "Population t½ ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}"
            } ?: "Population estimate"
            "${spec.provenance.sourceTier.label} · $rangeTxt (not a blood measurement)"
        }
    }
}
