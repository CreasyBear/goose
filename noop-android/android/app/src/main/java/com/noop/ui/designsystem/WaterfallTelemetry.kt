package com.noop.ui.designsystem

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.noop.ui.glossary.GooseDataSourceKind
import com.noop.ui.glossary.GooseSourceLabel
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.GapPolicy
import com.noop.ui.goose.GooseChartMath
import com.noop.ui.goose.PreparedTimedSample
import com.noop.ui.goose.PreparedTimedSeries
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.goosePressable
import com.noop.ui.goose.rememberGooseDateFormats
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Stable
internal class GooseWaterfallStateHolder {
    var move by mutableStateOf(PkWaterfallMoveState())
        private set
    var preview by mutableStateOf<PkWaterfallMovePreview?>(null)
    var scrubEpochSec by mutableStateOf<Long?>(null)
    var isScrubPinned by mutableStateOf(false)
    var dragOffsetPx by mutableFloatStateOf(0f)

    fun dispatch(event: PkWaterfallMoveEvent): PkWaterfallMoveEffect? {
        val (next, effect) = WaterfallLayoutMath.reducePkWaterfallMove(move, event)
        if (next.armedDoseId != move.armedDoseId || next.previewEpochSec == null) preview = null
        move = next
        return effect
    }

    fun dismissScrub() {
        scrubEpochSec = null
        isScrubPinned = false
    }
}

/**
 * Pure vertical time-down-the-page overlaid curve instrument: static curves cached via [drawWithCache],
 * sibling scrub crosshair and drag handle in [drawBehind], all active curves overlaid on one shared normalized
 * `[0..1]` x-axis, compound colours from [GooseCompoundColors], and `est.` suffix from [GooseSourceLabel.inlineSuffix].
 */
@Composable
internal fun GooseVerticalWaterfallChart(
    model: PkVerticalWaterfallModel,
    zone: ZoneId,
    holder: GooseWaterfallStateHolder,
    modifier: Modifier = Modifier,
    selectedCompoundIds: Set<String> = emptySet(),
    onPreviewMove: ((doseId: String, epochSec: Long) -> PkWaterfallMovePreview?)? = null,
    moveBoundsForDose: ((doseId: String) -> LongRange?)? = null,
    hapticsEnabled: Boolean = false,
    pinnedEpochRequest: Long? = null,
    onPinnedEpochConsumed: (() -> Unit)? = null,
    showModelLegend: Boolean = true,
    overlaid: Boolean = true,
    readoutBelow: Boolean = false,
    showRestLine: Boolean = true,
    onOpenDose: ((doseId: String) -> Unit)? = null,
) {
    val densityObj = LocalDensity.current
    val density = densityObj.density
    val wideCalloutGutter = densityObj.fontScale > 1.15f
    val dates = rememberGooseDateFormats()
    val textMeasurer = rememberTextMeasurer()
    var widthPx by remember { mutableIntStateOf(0) }
    val filtered = remember(model, selectedCompoundIds) {
        model.lanes.filter { selectedCompoundIds.isEmpty() || it.compoundId in selectedCompoundIds }.ifEmpty { model.lanes }
    }
    val spineWidthDp = remember(model.hourTicks, density, densityObj.fontScale, textMeasurer) {
        val tickStyle = GooseType.Caption
        val widestPx = model.hourTicks.mapNotNull { it.second }.maxOfOrNull { label ->
            textMeasurer.measure(label, style = tickStyle, maxLines = 1).size.width
        } ?: 0
        maxOf(PK_WATERFALL_SPINE_WIDTH_DP, widestPx / density + 10f)
    }
    val columns = remember(widthPx, density, filtered.size, overlaid, spineWidthDp, wideCalloutGutter) {
        if (overlaid) WaterfallLayoutMath.resolveOverlaidColumns(widthPx / density, filtered.size, spineWidthDp, wideCalloutGutter)
        else WaterfallLayoutMath.resolveColumns(widthPx / density, filtered.size, spineWidthDp, wideCalloutGutter)
    }
    val visible = remember(filtered, columns.visibleLanes) { filtered.take(columns.visibleLanes) }
    val readout = holder.scrubEpochSec?.let {
        val preview = holder.preview?.lane
        val live = visible.map { lane -> if (lane.compoundId == preview?.compoundId) preview else lane }
        WaterfallLayoutMath.buildScrubReadout(model, live, it, zone, dates::time)
    }
    WaterfallEffects(model, holder, onPreviewMove, pinnedEpochRequest, onPinnedEpochConsumed)
    Column(modifier.fillMaxWidth()) {
        val legend = remember(model, visible, filtered.size, showModelLegend) {
            if (showModelLegend) plumeLegend(model, visible, filtered.size)
            else model.measuredHr.takeIf { visible.isNotEmpty() && it.isNotEmpty() }?.let { samples ->
                "Night HR · ${samples.minOf { it.second }.roundToInt()}–${samples.maxOf { it.second }.roundToInt()} bpm"
            }
        }
        val hudLine = readout ?: model.restLine.takeIf { showRestLine }.orEmpty()
        if (!readoutBelow) WaterfallHud(hudLine, legend, holder)
        Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width }) {
            if (widthPx > 0) {
                val plot = remember(model, columns, density) { WaterfallPlot(model, columns, density) }
                WaterfallPlotHost(model, plot, visible, holder, onPreviewMove != null, moveBoundsForDose, readout, hapticsEnabled, onOpenDose)
            } else Spacer(Modifier.height(model.heightDp.dp))
        }
        if (readoutBelow) WaterfallHud(hudLine, legend, holder)
    }
}

@Composable
private fun WaterfallEffects(
    model: PkVerticalWaterfallModel, holder: GooseWaterfallStateHolder,
    onPreviewMove: ((doseId: String, epochSec: Long) -> PkWaterfallMovePreview?)?,
    pinnedEpochRequest: Long?, onPinnedEpochConsumed: (() -> Unit)?,
) {
    LaunchedEffect(model) {
        holder.dispatch(PkWaterfallMoveEvent.DatasetChanged)
        holder.dismissScrub()
    }
    LaunchedEffect(model, pinnedEpochRequest) {
        val epoch = pinnedEpochRequest ?: return@LaunchedEffect
        holder.scrubEpochSec = epoch.coerceIn(model.startEpochSec, model.endEpochSec)
        holder.isScrubPinned = true
        onPinnedEpochConsumed?.invoke()
    }
    val doseId = holder.move.armedDoseId
    val epoch = holder.move.previewEpochSec
    LaunchedEffect(model, doseId, epoch, onPreviewMove) {
        holder.preview = if (onPreviewMove != null && doseId != null && epoch != null) withContext(Dispatchers.Default) {
            onPreviewMove(doseId, epoch)
        } else null
    }
    BackHandler(enabled = holder.preview != null || doseId != null || holder.isScrubPinned) {
        when {
            holder.move.previewEpochSec != null -> holder.dispatch(PkWaterfallMoveEvent.Reset)
            doseId != null -> holder.dispatch(PkWaterfallMoveEvent.Disarm)
            else -> holder.dismissScrub()
        }
    }
}

private fun plumeLegend(model: PkVerticalWaterfallModel, visible: List<PkWaterfallLaneModel>, total: Int): String? {
    if (visible.isEmpty()) return null
    val est = GooseSourceLabel.inlineSuffix(GooseDataSourceKind.MODEL_ESTIMATE)
    val base = when {
        visible.all { it.isCollapsed } -> PK_PLUME_LEGEND_PERSONAL
        visible.all { it.kind == PkWaterfallLaneKind.PHASE_ENVELOPE } -> model.rangeLegend ?: "Duration phase window"
        else -> PK_PLUME_LEGEND_POPULATION
    }
    val tagged = if (est != null && !base.contains(est)) "$base · $est" else base
    return if (visible.size < total) "$tagged · showing ${visible.size} of $total" else tagged
}

@Composable
private fun WaterfallHud(line: String, legend: String?, holder: GooseWaterfallStateHolder) {
    if (line.isBlank() && legend == null && !holder.isScrubPinned) return
    val tokens = GooseTheme.tokens
    Row(Modifier.fillMaxWidth().heightIn(min = if (legend != null) 44.dp else 28.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(line, style = GooseType.Caption, color = tokens.contentPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (legend != null) Text(legend, style = GooseType.Caption, color = tokens.contentTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (holder.isScrubPinned) GooseTextDoor(text = "Clear", onClick = holder::dismissScrub)
    }
}

private class WaterfallPlot(val model: PkVerticalWaterfallModel, val columns: PkWaterfallColumns, val density: Float) {
    val pad = PK_WATERFALL_VERTICAL_PAD_DP * density
    val height = model.heightDp * density
    val spine = columns.spineW * density
    val fieldLeft = columns.fieldLeft * density
    val gutter = columns.gutterLeft * density
    val gutterWidth = columns.gutterW * density
    val laneWidth = columns.laneW * density
    val pxPerSecond = model.dpPerHour * density / 3600f
    fun laneX(index: Int) = if (columns.overlaid) fieldLeft else fieldLeft + index * (laneWidth + PK_WATERFALL_LANE_GAP_DP * density)
    fun y(epoch: Long) = pad + (epoch - model.startEpochSec) * pxPerSecond
    fun epoch(y: Float) = (model.startEpochSec + ((y - pad) / pxPerSecond).roundToLong()).coerceIn(model.startEpochSec, model.endEpochSec)
}

@Composable
private fun WaterfallPlotHost(
    model: PkVerticalWaterfallModel, plot: WaterfallPlot, visible: List<PkWaterfallLaneModel>,
    holder: GooseWaterfallStateHolder, interactive: Boolean, moveBoundsForDose: ((String) -> LongRange?)?,
    readout: String?, hapticsEnabled: Boolean, onOpenDose: ((String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val densityObj = LocalDensity.current
    val fontScale = densityObj.fontScale
    val textMeasurer = rememberTextMeasurer()
    val topPadPx = with(densityObj) { 4.dp.toPx() }
    val rowGapBufferPx = with(densityObj) { 4.dp.toPx() }
    val textMaxWidthPx = (plot.gutterWidth - 19f * plot.density).roundToInt().coerceAtLeast(1)
    val captionStyle = GooseType.Caption

    val formattedTitles = remember(model.events, textMaxWidthPx, fontScale, textMeasurer) {
        model.events.map { ev ->
            formatWaterfallCalloutTitle(ev.title, textMaxWidthPx, captionStyle, textMeasurer)
        }
    }

    fun measureEventHeight(evIdx: Int, dense: Boolean, isArmed: Boolean): Float {
        val ev = model.events[evIdx]
        val displayTitle = formattedTitles[evIdx]
        val preserveDetail = isArmed || ev.kind == PkWaterfallEventKind.BEDTIME
        val detailText = if (isArmed) ev.lockLabel ?: ev.detail else if (dense && !preserveDetail) null else ev.detail
        val titleH = textMeasurer.measure(
            text = displayTitle,
            style = captionStyle,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = textMaxWidthPx),
        ).size.height
        val detailH = if (detailText.isNullOrBlank()) {
            0
        } else {
            (2f * plot.density).roundToInt() + textMeasurer.measure(
                text = detailText,
                style = captionStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = textMaxWidthPx),
            ).size.height
        }
        val minRowPx = (if (dense && !isArmed) 20f else 28f) * plot.density
        return maxOf(minRowPx, (titleH + detailH).toFloat()) + rowGapBufferPx
    }

    val preview = holder.preview
    val hiddenLaneId = preview?.lane?.compoundId
    val armedId = holder.move.armedDoseId
    val roomyAllHeights = remember(model.events, armedId, plot, fontScale, textMeasurer, formattedTitles) {
        FloatArray(model.events.size) { idx ->
            val ev = model.events[idx]
            measureEventHeight(idx, dense = false, isArmed = armedId != null && ev.doseId == armedId)
        }
    }
    val wideCalloutLayout = fontScale > 1.15f
    val expandedPlotH = remember(plot.height, roomyAllHeights, topPadPx, wideCalloutLayout) {
        if (wideCalloutLayout) {
            minOf(maxOf(plot.height, roomyAllHeights.sum() + 2f * topPadPx), plot.height * 1.6f)
        } else {
            plot.height
        }
    }
    val availablePlotH = (expandedPlotH - 2f * topPadPx).coerceAtLeast(1f)
    val denseMode = roomyAllHeights.sum() > availablePlotH
    val shownIndices = remember(model.events, denseMode, armedId, availablePlotH, plot, fontScale, textMeasurer, formattedTitles) {
        if (!denseMode) {
            model.events.indices.toList()
        } else {
            fun priority(ev: PkWaterfallEvent): Int = when {
                armedId != null && ev.doseId == armedId -> 0
                ev.kind == PkWaterfallEventKind.BEDTIME -> 1
                ev.kind == PkWaterfallEventKind.DOSE -> 2
                ev.kind == PkWaterfallEventKind.NADIR || ev.kind == PkWaterfallEventKind.WORKOUT || ev.kind == PkWaterfallEventKind.NOTE -> 3
                ev.kind == PkWaterfallEventKind.MEAL -> 4
                else -> 5
            }
            val orderedByPriority = model.events.indices
                .sortedWith(compareBy<Int> { priority(model.events[it]) }.thenBy { it })
            val keep = HashSet<Int>()
            var accH = 0f
            for (idx in orderedByPriority) {
                val ev = model.events[idx]
                val isBedtime = ev.kind == PkWaterfallEventKind.BEDTIME
                val h = measureEventHeight(idx, dense = true, isArmed = armedId != null && ev.doseId == armedId)
                if (keep.isEmpty() || isBedtime || accH + h <= availablePlotH) {
                    keep.add(idx)
                    accH += h
                }
            }
            model.events.indices.filter { it in keep }
        }
    }
    val shownEvents = remember(model.events, shownIndices) { shownIndices.map { model.events[it] } }
    val armed = remember(shownEvents, armedId) { shownEvents.firstOrNull { armedId != null && it.doseId == armedId } }
    val itemHeights = remember(shownIndices, armedId, denseMode, plot, fontScale, textMeasurer, formattedTitles) {
        FloatArray(shownIndices.size) { i ->
            val idx = shownIndices[i]
            val ev = model.events[idx]
            measureEventHeight(idx, dense = denseMode, isArmed = armedId != null && ev.doseId == armedId)
        }
    }
    val finalPlotH = remember(expandedPlotH, itemHeights, topPadPx, wideCalloutLayout) {
        if (wideCalloutLayout) maxOf(expandedPlotH, itemHeights.sum() + 2f * topPadPx) else expandedPlotH
    }
    val offsets = remember(shownEvents, plot, itemHeights, topPadPx, finalPlotH) {
        val initial = shownEvents.map { ev ->
            plot.y(ev.epochSec) + if (ev.kind == PkWaterfallEventKind.BEDTIME) 4f * plot.density else -10f * plot.density
        }.toFloatArray()
        WaterfallLayoutMath.relaxEventOffsetsWithHeights(initial, itemHeights, topPadPx, finalPlotH)
    }
    val armedIndex = remember(shownEvents, armed) { if (armed == null) -1 else shownEvents.indexOf(armed) }
    val bounds = remember(model, armedId, moveBoundsForDose) { armedId?.let { moveBoundsForDose?.invoke(it) } }
    Box(Modifier.fillMaxWidth().height((finalPlotH / plot.density).dp).clip(GooseShapes.Control).testTag("pk_waterfall")) {
        WaterfallStaticLayer(model, shownEvents, plot, visible, hiddenLaneId, offsets, tokens)
        if (preview != null) {
            val index = visible.indexOfFirst { it.compoundId == hiddenLaneId }
            if (index >= 0) WaterfallPreviewLayer(preview, index, plot, tokens)
        }
        WaterfallScrubLayer(plot, holder, armed, readout ?: model.restLine, tokens)
        shownIndices.forEachIndexed { index, modelIdx ->
            val event = model.events[modelIdx]
            val displayTitle = formattedTitles[modelIdx]
            val isArmed = index == armedIndex
            WaterfallEventNode(event, displayTitle, isArmed, denseMode, interactive, holder, if (isArmed) bounds else null, onOpenDose,
                Modifier.offset {
                    val displaced = if (isArmed) currentMoveY(plot, holder, event.epochSec) - plot.y(event.epochSec) else 0f
                    val itemBottomPx = (finalPlotH - itemHeights[index] - topPadPx).coerceAtLeast(topPadPx)
                    IntOffset(plot.gutter.roundToInt(), (offsets[index] + displaced).coerceIn(topPadPx, itemBottomPx).roundToInt())
                }.width((plot.gutterWidth / plot.density).dp))
        }
        if (armed != null && bounds != null && !bounds.isEmpty()) {
            WaterfallDragHandle(armed, plot, holder, bounds, hapticsEnabled)
        }
    }
}

@Composable
private fun WaterfallStaticLayer(
    model: PkVerticalWaterfallModel, shownEvents: List<PkWaterfallEvent>, plot: WaterfallPlot, visible: List<PkWaterfallLaneModel>, hiddenLaneId: String?,
    offsets: FloatArray, tokens: GooseTokens,
) {
    val textMeasurer = rememberTextMeasurer()
    // The tick style the spine width is measured in, so the widest label keeps its clearance from the axis line.
    val labelStyle = remember(tokens.contentTertiary) { GooseType.Caption.copy(color = tokens.contentTertiary) }
    Spacer(remember(model, shownEvents, plot, visible, hiddenLaneId, offsets, tokens, textMeasurer, labelStyle) {
        val strategy = if (plot.height <= 4096f) CompositingStrategy.Offscreen else CompositingStrategy.Auto
        Modifier
            .fillMaxSize()
            .graphicsLayer { compositingStrategy = strategy }
            .drawWithCache {
                val cache = buildWaterfallStaticCache(model, shownEvents, plot, visible, hiddenLaneId, offsets, tokens, textMeasurer, labelStyle)
                onDrawBehind { drawWaterfallStatic(cache) }
            }
    })
}

@Composable
private fun WaterfallPreviewLayer(preview: PkWaterfallMovePreview, index: Int, plot: WaterfallPlot, tokens: GooseTokens) {
    Spacer(remember(preview.lane, preview.originalEpochSec, plot, index, tokens) {
        Modifier.fillMaxSize().drawWithCache {
            val plume = buildPlume(preview.lane, index, plot, tokens)
            val y = plot.y(preview.originalEpochSec)
            val ghost = PlotLine(tokens.contentTertiary, Offset(plot.laneX(index), y), Offset(plot.laneX(index) + plot.laneWidth, y), 0.5.dp.toPx())
            onDrawBehind {
                drawPlume(plume)
                drawPlotLine(ghost)
            }
        }
    })
}

private data class PlotLine(val color: Color, val start: Offset, val end: Offset, val width: Float)
private data class PlotLabel(val layout: TextLayoutResult, val origin: Offset)
private data class WaterfallPlume(
    val color: Color, val core: Path, val penumbra: Path?, val contour: Path?, val edge: Stroke, val caution: PlotLine?,
    val coreAlpha: Float = PK_PLUME_CORE_ALPHA, val penumbraAlpha: Float = PK_PLUME_PENUMBRA_ALPHA,
)
private data class WaterfallStaticCache(
    val washes: List<PkLuminanceRect>, val grid: List<PlotLine>, val plumes: List<WaterfallPlume>,
    val foreground: List<PlotLine>, val labels: List<PlotLabel>, val heartRate: MeasuredHrTrace?, val heartRateInk: Color,
)

private fun buildWaterfallStaticCache(
    model: PkVerticalWaterfallModel, shownEvents: List<PkWaterfallEvent>, plot: WaterfallPlot, visible: List<PkWaterfallLaneModel>, hiddenLaneId: String?,
    offsets: FloatArray, tokens: GooseTokens, textMeasurer: TextMeasurer, labelStyle: TextStyle,
): WaterfallStaticCache {
    val hairline = 0.5f * plot.density
    val labels = mutableListOf<PlotLabel>()
    val nowY = model.nowEpochSec?.let { plot.y(it) }
    val grid = buildList {
        for ((epoch, label) in model.hourTicks) {
            if (label == null) continue
            val y = plot.y(epoch)
            add(PlotLine(tokens.borderHairline, Offset(plot.fieldLeft, y), Offset(plot.gutter, y), hairline))
            val layout = textMeasurer.measure(label, labelStyle)
            if (nowY != null && abs(y - nowY) < 1.5f * layout.size.height) continue
            val clampedY = (y - layout.size.height / 2f).coerceIn(0f, (plot.height - layout.size.height).coerceAtLeast(0f))
            labels.add(PlotLabel(layout, Offset(0f, clampedY)))
        }
        for (index in if (plot.columns.overlaid) visible.indices.take(1) else visible.indices.toList()) {
            val x = plot.laneX(index)
            add(PlotLine(tokens.borderHairline, Offset(x, plot.pad), Offset(x, plot.height - plot.pad), hairline))
        }
    }
    val plumes = visible.mapIndexedNotNull { index, lane -> if (lane.compoundId == hiddenLaneId) null else buildPlume(lane, index, plot, tokens) }
    val foreground = buildList {
        // The NOW and bedtime rules stop at the callout column: packed callouts leave no free row to dodge into.
        val width = plot.gutter
        model.bedtimeEpochSec?.let { add(PlotLine(tokens.signalSleep, Offset(0f, plot.y(it)), Offset(width, plot.y(it)), plot.density)) }
        model.nowEpochSec?.let {
            val y = plot.y(it)
            val ink = tokens.contentPrimary.copy(alpha = 0.72f)
            val layout = textMeasurer.measure("NOW", GooseType.Caption.copy(color = ink))
            add(PlotLine(ink, Offset(0f, y), Offset(width, y), plot.density))
            labels.add(PlotLabel(layout, Offset(0f, (y - layout.size.height).coerceAtLeast(0f))))
        }
        shownEvents.forEachIndexed { index, event ->
            val y = plot.y(event.epochSec)
            val rowY = offsets[index] + 10f * plot.density
            if (abs(rowY - y) > 2f * plot.density) add(PlotLine(tokens.borderGridRule, Offset(plot.gutter, y), Offset(plot.gutter + 8f * plot.density, rowY), hairline))
        }
    }
    val heartRate = if (model.measuredHr.isEmpty()) null else {
        val prepared = PreparedTimedSeries.prepare(EpochWindow(model.startEpochSec, model.endEpochSec),
            model.measuredHr.map { (ts, bpm) -> TimedDatum(ts, bpm) },
            GapPolicy(maxJoinGapS = GooseTelemetryMath.OFF_WRIST_GAP_SEC, snapToleranceS = 300L),
            DomainPolicy(minPadding = 5.0, paddingFraction = 0.1, legalBounds = 30.0 to 220.0))
        prepared.domain?.let { domain ->
            measuredHrTrace(prepared) { ts, bpm ->
                Offset(plot.fieldLeft + (plot.gutter - plot.fieldLeft) * GooseChartMath.normalizedY(domain, bpm).toFloat().coerceIn(0f, 1f), plot.y(ts))
            }
        }
    }
    return WaterfallStaticCache(buildWashes(model, plot, tokens), grid, plumes, foreground, labels, heartRate, tokens.contentPrimary)
}

private fun buildWashes(model: PkVerticalWaterfallModel, plot: WaterfallPlot, tokens: GooseTokens): List<PkLuminanceRect> = buildList {
    model.bedtimeEpochSec?.let { sleep ->
        val end = minOf(model.sleepEndEpochSec ?: model.endEpochSec, model.endEpochSec)
        val y = plot.y(sleep)
        val h = (plot.y(end) - y).coerceAtLeast(0f)
        add(PkLuminanceRect(tokens.chartBandSleep, Offset(0f, y), Size(plot.spine, h)))
        if (!plot.columns.overlaid) add(PkLuminanceRect(tokens.chartBandSleep, Offset(plot.gutter, y), Size(plot.gutterWidth, h)))
    }
    for (event in model.events) {
        val end = event.endEpochSec ?: continue
        val y = plot.y(event.epochSec)
        val h = (plot.y(minOf(end, model.endEpochSec)) - y).coerceAtLeast(0f)
        when (event.kind) {
            PkWaterfallEventKind.WORKOUT -> add(PkLuminanceRect(tokens.chartBandActivity, Offset(0f, y), Size(plot.spine, h)))
            PkWaterfallEventKind.DOSE -> add(PkLuminanceRect(tokens.contentTertiary, Offset(plot.spine - 3f * plot.density, y), Size(2f * plot.density, h)))
            else -> Unit
        }
    }
}

private fun buildPlume(lane: PkWaterfallLaneModel, index: Int, plot: WaterfallPlot, tokens: GooseTokens): WaterfallPlume {
    val x = plot.laneX(index)
    val color = GooseCompoundColors.forCompound(lane.compoundId, tokens)
    val solid = WaterfallLayoutMath.pkPlumeDrawsSolidEdge(lane.isCollapsed)
    val wide = lane.nominal.isNotEmpty() && lane.nominal.sorted()[lane.nominal.size / 2] / lane.scaleMax > 1.0 / 3.0
    // Drawn shapes only: an instantaneous onset (ethanol) eases in; scrub readouts keep reading the lane itself.
    val nominal = easeVisualOnsets(lane.nominal, PK_WATERFALL_STEP_SEC)
    val low = easeVisualOnsets(lane.low, PK_WATERFALL_STEP_SEC)
    val high = easeVisualOnsets(lane.high, PK_WATERFALL_STEP_SEC)
    val core = if (wide) bandPath(low, high, lane.scaleMax, x, plot)
        else plumePath(if (solid) nominal else low, lane.scaleMax, x, plot, closed = true)
    val penumbra = if (solid || wide) null else plumePath(high, lane.scaleMax, x, plot, closed = true)
    val overlaid = plot.columns.overlaid
    val contour = if (solid || overlaid || wide) plumePath(nominal, lane.scaleMax, x, plot, closed = false) else null
    val caution = if (overlaid) null else lane.cautionValue?.takeIf { it < lane.scaleMax }?.let {
        val cx = x + (it / lane.scaleMax).toFloat() * plot.laneWidth
        val ink = if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) tokens.signalWarning else tokens.signalRecoveryMid
        PlotLine(ink.copy(alpha = 0.55f), Offset(cx, plot.pad), Offset(cx, plot.height - plot.pad), 0.5f * plot.density)
    }
    return if (overlaid) WaterfallPlume(color, core, penumbra, contour, Stroke(PK_PLUME_EDGE_WIDTH_DP * plot.density), caution,
        PK_PLUME_OVERLAID_CORE_ALPHA, PK_PLUME_OVERLAID_PENUMBRA_ALPHA)
    else WaterfallPlume(color, core, penumbra, contour, Stroke(PK_PLUME_EDGE_WIDTH_DP * plot.density), caution)
}

private fun lanePoints(values: DoubleArray, scale: Double, x: Float, plot: WaterfallPlot): List<Offset> {
    val epochs = plot.model.sampleEpochs
    return values.indices.map { i -> Offset(x + (values[i] / scale).toFloat().coerceIn(0f, 1f) * plot.laneWidth, plot.y(epochs[i])) }
}

/** The lane's own rectangle: smooth outlines stay inside it. */
private fun laneBounds(x: Float, plot: WaterfallPlot) = Rect(x, 0f, x + plot.laneWidth, plot.height)

private fun bandPath(low: DoubleArray, high: DoubleArray, scale: Double, x: Float, plot: WaterfallPlot): Path = Path().apply {
    val lowPts = lanePoints(low, scale, x, plot)
    val highPts = lanePoints(high, scale, x, plot).asReversed()
    if (lowPts.isEmpty()) return@apply
    val bounds = laneBounds(x, plot)
    moveTo(lowPts[0].x, lowPts[0].y)
    smoothThrough(lowPts, bounds)
    lineTo(highPts[0].x, highPts[0].y)
    smoothThrough(highPts, bounds)
    close()
}

private fun plumePath(values: DoubleArray, scale: Double, x: Float, plot: WaterfallPlot, closed: Boolean): Path = Path().apply {
    val pts = lanePoints(values, scale, x, plot)
    if (pts.isEmpty()) return@apply
    if (closed) {
        moveTo(x, pts[0].y)
        lineTo(pts[0].x, pts[0].y)
    } else {
        moveTo(pts[0].x, pts[0].y)
    }
    smoothThrough(pts, laneBounds(x, plot))
    if (closed) { lineTo(x, pts.last().y); close() }
}

private fun DrawScope.drawPlotLine(line: PlotLine) = drawLine(line.color, line.start, line.end, line.width)

private fun DrawScope.drawPlume(plume: WaterfallPlume) {
    plume.penumbra?.let { drawPath(it, plume.color.copy(alpha = plume.penumbraAlpha)) }
    drawPath(plume.core, plume.color.copy(alpha = plume.coreAlpha))
    plume.contour?.let { drawPath(it, plume.color.copy(alpha = 0.95f), style = plume.edge) }
    plume.caution?.let { drawPlotLine(it) }
}

private fun DrawScope.drawWaterfallStatic(cache: WaterfallStaticCache) {
    for (wash in cache.washes) drawRect(wash.color, wash.topLeft, wash.size)
    for (line in cache.grid) drawPlotLine(line)
    for (plume in cache.plumes) drawPlume(plume)
    cache.heartRate?.let { drawMeasuredHrTrace(it, cache.heartRateInk) }
    for (line in cache.foreground) drawPlotLine(line)
    for (label in cache.labels) drawText(label.layout, topLeft = label.origin)
}

@Composable
private fun WaterfallScrubLayer(
    plot: WaterfallPlot, holder: GooseWaterfallStateHolder, armed: PkWaterfallEvent?, description: String, tokens: GooseTokens,
) {
    val rim = remember(plot.density) { Stroke(0.5f * plot.density) }
    Spacer(Modifier.fillMaxSize().semantics {
        contentDescription = description
        customActions = scrubActions(plot.model, holder)
    }.waterfallScrubGesture(plot, holder).drawBehind {
        holder.scrubEpochSec?.let {
            val y = floor(plot.y(it)) + 0.5f
            drawLine(tokens.chartCrosshair, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        if (armed != null) drawWaterfallHandle(plot.spine, currentMoveY(plot, holder, armed.epochSec), tokens, rim)
    })
}

private fun DrawScope.drawWaterfallHandle(x: Float, y: Float, tokens: GooseTokens, rim: Stroke) {
    val origin = Offset(x - 8.dp.toPx(), y - 11.dp.toPx())
    val sz = Size(16.dp.toPx(), 22.dp.toPx())
    val radius = CornerRadius(4.dp.toPx())
    drawRoundRect(tokens.surfaceElevated, origin, sz, radius)
    drawRoundRect(tokens.borderDockActive, origin, sz, radius, style = rim)
    for (i in -1..1) {
        val lineY = y + i * 3.dp.toPx()
        drawLine(tokens.contentPrimary, Offset(x - 4.dp.toPx(), lineY), Offset(x + 4.dp.toPx(), lineY), 0.5.dp.toPx())
    }
}

private fun currentMoveY(plot: WaterfallPlot, holder: GooseWaterfallStateHolder, originalEpoch: Long): Float =
    if (holder.move.isDragging) plot.y(originalEpoch) + holder.dragOffsetPx else plot.y(holder.move.previewEpochSec ?: originalEpoch)

private fun Modifier.waterfallScrubGesture(plot: WaterfallPlot, holder: GooseWaterfallStateHolder): Modifier =
    pointerInput(holder, plot) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val slop = viewConfiguration.touchSlop * 0.5f
            val preHold = withTimeoutOrNull(PK_WATERFALL_SCRUB_HOLD_MS) {
                var change = down
                while (change.pressed && !change.isConsumed && (change.position - down.position).getDistance() <= slop) {
                    change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull down
                }
                change
            }
            if (preHold != null) {
                if (!preHold.pressed && !preHold.isConsumed && (preHold.position - down.position).getDistance() <= slop) {
                    holder.scrubEpochSec = plot.epoch(preHold.position.y)
                    holder.isScrubPinned = true
                    preHold.consume()
                }
                return@awaitEachGesture
            }
            holder.scrubEpochSec = plot.epoch(down.position.y)
            holder.isScrubPinned = false
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                holder.scrubEpochSec = plot.epoch(change.position.y)
                change.consume()
                if (!change.pressed) { holder.isScrubPinned = true; break }
            }
        }
    }

private fun scrubActions(model: PkVerticalWaterfallModel, holder: GooseWaterfallStateHolder) = buildList {
    fun step(delta: Long): Boolean {
        val epoch = holder.scrubEpochSec ?: model.startEpochSec
        holder.scrubEpochSec = (epoch + delta).coerceIn(model.startEpochSec, model.endEpochSec)
        holder.isScrubPinned = true
        return true
    }
    add(CustomAccessibilityAction("Previous sample") { step(-PK_WATERFALL_DETENT_SEC) })
    add(CustomAccessibilityAction("Next sample") { step(PK_WATERFALL_DETENT_SEC) })
    if (holder.isScrubPinned) add(CustomAccessibilityAction("Clear selection") { holder.dismissScrub(); true })
}

private val CALLOUT_AMPM_REGEX = Regex("""(\d)\s+(AM|PM)\b""")
private val CALLOUT_UNIT_REGEX = Regex("""(\d)\s+(mg|mcg|µg|g|IU|mL|ml|dL|g/dL|bpm|%)""")
private val CALLOUT_LEADING_TIME_REGEX = Regex("""^(\d{1,2}:\d{2}(?:\s*(?:AM|PM))?|\d{1,2}\s*(?:AM|PM))\s+(.+)$""")

private fun formatWaterfallCalloutTitle(
    raw: String,
    maxWidthPx: Int,
    style: TextStyle,
    textMeasurer: TextMeasurer,
): String {
    if (raw.isBlank() || maxWidthPx <= 1) return raw
    val single = textMeasurer.measure(
        text = raw,
        style = style,
        maxLines = 1,
        softWrap = false,
        constraints = Constraints(maxWidth = maxWidthPx),
    )
    if (!single.hasVisualOverflow) return raw

    val protected = raw
        .replace(CALLOUT_AMPM_REGEX, "$1\u00A0$2")
        .replace(CALLOUT_UNIT_REGEX, "$1\u00A0$2")
    val match = CALLOUT_LEADING_TIME_REGEX.matchEntire(protected) ?: return protected
    val timePart = match.groupValues[1]
    val restPart = match.groupValues[2]
    val twoLine = "$timePart\n$restPart"
    val measured = textMeasurer.measure(
        text = twoLine,
        style = style,
        maxLines = 2,
        constraints = Constraints(maxWidth = maxWidthPx),
    )
    return if (!measured.hasVisualOverflow) twoLine else protected
}

@Composable
private fun WaterfallEventNode(
    event: PkWaterfallEvent, displayTitle: String, armed: Boolean, denseMode: Boolean, interactive: Boolean, holder: GooseWaterfallStateHolder,
    bounds: LongRange?, onOpenDose: ((String) -> Unit)?, modifier: Modifier,
) {
    val tokens = GooseTheme.tokens
    val ink = when {
        event.compoundId != null -> GooseCompoundColors.forCompound(event.compoundId, tokens)
        event.kind == PkWaterfallEventKind.DOSE -> GooseCompoundColors.forCompound(event.id.removePrefix("dose-"), tokens)
        event.kind == PkWaterfallEventKind.BEDTIME -> tokens.signalSleep
        else -> tokens.contentSecondary
    }
    fun arm() { holder.dispatch(PkWaterfallMoveEvent.Arm(requireNotNull(event.doseId), event.epochSec)) }
    val doseId = event.doseId.takeIf { event.kind == PkWaterfallEventKind.DOSE }
    val action = when {
        onOpenDose != null && doseId != null -> Modifier.pointerInput(doseId, interactive && event.isMovable) {
            detectTapGestures(onTap = { onOpenDose(doseId) }, onLongPress = if (interactive && event.isMovable) ({ arm() }) else null)
        }.semantics(mergeDescendants = true) { role = Role.Button }
        interactive && event.isMovable -> Modifier.goosePressable(role = Role.Button) { arm() }
        else -> Modifier
    }
    val emphasis = if (armed) Modifier.background(tokens.surfaceElevated, GooseShapes.Control).border(0.5.dp, tokens.borderDockActive, GooseShapes.Control) else Modifier
    val minRowHeight = if (denseMode) 20.dp else 28.dp
    val preserveDetail = armed || event.kind == PkWaterfallEventKind.BEDTIME
    val detail = if (armed) event.lockLabel ?: event.detail else if (denseMode && !preserveDetail) null else event.detail
    Row(modifier.heightIn(min = minRowHeight).then(emphasis).then(action).semantics {
        if (bounds != null) customActions = moveActions(event, holder, bounds)
    }.padding(start = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(4.dp).background(ink, CircleShape))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(displayTitle, color = if (event.isMeasured) tokens.contentPrimary else ink, style = GooseType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) Text(detail, color = tokens.contentTertiary, style = GooseType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun moveActions(event: PkWaterfallEvent, holder: GooseWaterfallStateHolder, bounds: LongRange): List<CustomAccessibilityAction> {
    fun step(delta: Long): Boolean {
        val epoch = holder.move.previewEpochSec ?: event.epochSec
        holder.dispatch(PkWaterfallMoveEvent.DragTo(epoch + delta, bounds))
        holder.dispatch(PkWaterfallMoveEvent.Release)
        return true
    }
    return listOf(
        CustomAccessibilityAction("Move 15 minutes earlier") { step(-PK_WATERFALL_DETENT_SEC) },
        CustomAccessibilityAction("Move 15 minutes later") { step(PK_WATERFALL_DETENT_SEC) },
        CustomAccessibilityAction("Reset time") { holder.dispatch(PkWaterfallMoveEvent.Reset); true },
    )
}

@Composable
private fun WaterfallDragHandle(
    event: PkWaterfallEvent, plot: WaterfallPlot, holder: GooseWaterfallStateHolder, bounds: LongRange, hapticsEnabled: Boolean,
) {
    val haptics = LocalHapticFeedback.current
    val origin = plot.y(event.epochSec)
    val targetHalf = 22f * plot.density
    Box(Modifier.offset {
        val y = (currentMoveY(plot, holder, event.epochSec) - targetHalf).coerceIn(0f, plot.height - 2 * targetHalf)
        IntOffset((plot.spine - targetHalf).roundToInt(), y.roundToInt())
    }.size(44.dp).draggable(
        orientation = Orientation.Vertical,
        state = rememberDraggableState { delta ->
            holder.dragOffsetPx = (holder.dragOffsetPx + delta).coerceIn(plot.y(bounds.first) - origin, plot.y(bounds.last) - origin)
            val effect = holder.dispatch(PkWaterfallMoveEvent.DragTo(plot.epoch(origin + holder.dragOffsetPx), bounds))
            if (effect == PkWaterfallMoveEffect.HapticDetent && hapticsEnabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        },
        onDragStarted = { holder.dismissScrub(); holder.dragOffsetPx = plot.y(holder.move.previewEpochSec ?: event.epochSec) - origin },
        onDragStopped = { holder.dispatch(PkWaterfallMoveEvent.Release); holder.dragOffsetPx = 0f },
    ))
}

internal const val PK_LUMINANCE_STRIP_HEIGHT_DP = 8f
internal data class PkLuminanceRect(val color: Color, val topLeft: Offset, val size: Size)
internal class PkLuminanceStripCache(val rectangles: List<PkLuminanceRect>)

internal fun buildPkLuminanceStripCache(
    model: PkLuminanceStripModel, tokens: GooseTokens, left: Float, top: Float, width: Float, height: Float, laneGapPx: Float, gateWidthPx: Float,
): PkLuminanceStripCache {
    val laneHeight = (height - laneGapPx * (model.lanes.size - 1)) / model.lanes.size
    val binWidth = width / PK_LUMINANCE_BIN_COUNT
    return PkLuminanceStripCache(buildList {
        for ((index, lane) in model.lanes.withIndex()) {
            val y = top + index * (laneHeight + laneGapPx)
            add(PkLuminanceRect(tokens.trackSubtle, Offset(left, y), Size(width, laneHeight)))
            val color = if (lane.compoundId != "aggregate") GooseCompoundColors.forCompound(lane.compoundId, tokens) else tokens.contentSecondary
            var start = 0
            while (start < lane.alphas.size) {
                val alpha = lane.alphas[start]
                var end = start + 1
                while (end < lane.alphas.size && lane.alphas[end] == alpha) end++
                if (alpha > 0f) add(PkLuminanceRect(color.copy(alpha = alpha), Offset(left + start * binWidth, y), Size((end - start) * binWidth, laneHeight)))
                start = end
            }
        }
        model.bedtimeFraction?.let { fraction ->
            val color = if (model.isBedtimeCaution) tokens.signalWarning else tokens.contentTertiary
            val x = (width * fraction - gateWidthPx / 2).coerceIn(0f, (width - gateWidthPx).coerceAtLeast(0f))
            add(PkLuminanceRect(color, Offset(left + x, top), Size(minOf(width, gateWidthPx), height)))
        }
    })
}

internal fun DrawScope.drawPkLuminanceStrip(cache: PkLuminanceStripCache) {
    for (rect in cache.rectangles) drawRect(rect.color, rect.topLeft, rect.size)
}

@Composable
internal fun GooseOnBoardLuminanceStrip(model: PkLuminanceStripModel, modifier: Modifier = Modifier, crosshairEpochSec: Long? = null) {
    val tokens = GooseTheme.tokens
    val description = remember(model) { "Estimated active level: " + model.lanes.joinToString { it.label } }
    Box(modifier.fillMaxWidth().height(PK_LUMINANCE_STRIP_HEIGHT_DP.dp).semantics { contentDescription = description }) {
        Spacer(remember(model, tokens) {
            Modifier.fillMaxSize().drawWithCache {
                val cache = buildPkLuminanceStripCache(model, tokens, 0f, 0f, size.width, size.height, 1.dp.toPx(), 1.5.dp.toPx())
                onDrawBehind { drawPkLuminanceStrip(cache) }
            }
        })
        Spacer(Modifier.fillMaxSize().drawBehind {
            val epoch = crosshairEpochSec ?: return@drawBehind
            if (epoch !in model.windowStartEpochSec..model.windowEndEpochSec) return@drawBehind
            val fraction = (epoch - model.windowStartEpochSec).toFloat() / (model.windowEndEpochSec - model.windowStartEpochSec)
            val x = floor(size.width * fraction) + 0.5f
            drawLine(tokens.chartCrosshair, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        })
    }
}

internal data class MeasuredHrTrace(val paths: List<Path>, val singletons: List<Offset>)

internal fun measuredHrTrace(prepared: PreparedTimedSeries, project: (Long, Double) -> Offset): MeasuredHrTrace {
    fun point(sample: PreparedTimedSample): Offset? = sample.state.numericValue?.let { project(sample.ts, it) }
    val paths = prepared.lineComponents.map { component ->
        Path().apply {
            var started = false
            for (sample in component) {
                val point = point(sample) ?: continue
                if (!started) { moveTo(point.x, point.y); started = true } else lineTo(point.x, point.y)
            }
        }
    }
    return MeasuredHrTrace(paths, prepared.singletonNodes.mapNotNull(::point))
}

internal fun DrawScope.drawMeasuredHrTrace(trace: MeasuredHrTrace, lineColor: Color, dotColor: Color = lineColor) {
    val stroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    for (path in trace.paths) drawPath(path, lineColor, style = stroke)
    for (dot in trace.singletons) drawCircle(dotColor, 2.5.dp.toPx(), dot)
}
