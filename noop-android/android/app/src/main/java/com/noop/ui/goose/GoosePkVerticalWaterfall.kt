package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.noop.biohack.Pk24hSnapshot
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Stable
internal class PkWaterfallInteractionHolder {
    var move by mutableStateOf(PkWaterfallMoveState())
        private set
    var preview by mutableStateOf<PkWaterfallMovePreview?>(null)
    var scrubEpochSec by mutableStateOf<Long?>(null)
    var isScrubPinned by mutableStateOf(false)
    var dragOffsetPx by mutableFloatStateOf(0f)

    fun dispatch(event: PkWaterfallMoveEvent): PkWaterfallMoveEffect? {
        val (next, effect) = GoosePkVerticalWaterfallMath.reducePkWaterfallMove(move, event)
        if (next.armedDoseId != move.armedDoseId || next.previewEpochSec == null) preview = null
        move = next
        return effect
    }

    fun dismissScrub() {
        scrubEpochSec = null
        isScrubPinned = false
    }
}

@Composable
internal fun GoosePkVerticalWaterfall(
    model: PkVerticalWaterfallModel,
    zone: ZoneId,
    holder: PkWaterfallInteractionHolder,
    modifier: Modifier = Modifier,
    selectedCompoundIds: Set<String> = emptySet(),
    previewSource: Pk24hSnapshot? = null,
    hapticsEnabled: Boolean = false,
    pinnedEpochRequest: Long? = null,
    onPinnedEpochConsumed: (() -> Unit)? = null,
) {
    val density = LocalDensity.current.density
    var widthPx by remember { mutableIntStateOf(0) }
    val filtered = remember(model, selectedCompoundIds) {
        model.lanes.filter { selectedCompoundIds.isEmpty() || it.compoundId in selectedCompoundIds }.ifEmpty { model.lanes }
    }
    val columns = remember(widthPx, density, filtered.size) {
        GoosePkVerticalWaterfallMath.resolveColumns(widthPx / density, filtered.size)
    }
    val visible = remember(filtered, columns.visibleLanes) { filtered.take(columns.visibleLanes) }
    val readout = holder.scrubEpochSec?.let {
        val preview = holder.preview?.lane
        val live = visible.map { lane -> if (lane.compoundId == preview?.compoundId) preview else lane }
        GoosePkVerticalWaterfallMath.buildScrubReadout(model, live, it, zone)
    }
    PkWaterfallEffects(model, holder, previewSource, zone, pinnedEpochRequest, onPinnedEpochConsumed)
    Column(modifier.fillMaxWidth()) {
        PkWaterfallHud(readout ?: model.restLine, plumeLegend(model, visible, filtered.size), holder)
        model.depotLabel?.let { PkWaterfallDepotChip(it) }
        Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width }) {
            if (widthPx > 0) {
                val plot = remember(model, columns, density) { WaterfallPlot(model, columns, density) }
                PkWaterfallPlot(model, plot, visible, holder, previewSource, zone, readout, hapticsEnabled)
            } else Spacer(Modifier.height(model.heightDp.dp))
        }
    }
}

@Composable
private fun PkWaterfallEffects(
    model: PkVerticalWaterfallModel, holder: PkWaterfallInteractionHolder, source: Pk24hSnapshot?,
    zone: ZoneId, pinnedEpochRequest: Long?, onPinnedEpochConsumed: (() -> Unit)?,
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
    LaunchedEffect(model, doseId, epoch) {
        holder.preview = if (source != null && doseId != null && epoch != null) withContext(Dispatchers.Default) {
            GoosePkVerticalWaterfallMath.previewMovedDose(model, source, doseId, epoch, zone, Instant.now().epochSecond)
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

private fun plumeLegend(model: PkVerticalWaterfallModel, visible: List<PkWaterfallLane>, total: Int): String? {
    if (visible.isEmpty()) return null
    val legend = when {
        visible.all { it.isCollapsed } -> PK_PLUME_LEGEND_PERSONAL
        visible.all { it.kind == PkWaterfallLaneKind.PHASE_ENVELOPE } -> model.rangeLegend ?: "DURATION PHASE WINDOW (CC0)"
        else -> PK_PLUME_LEGEND_POPULATION
    }
    return if (visible.size < total) "$legend · SHOWING ${visible.size} OF $total" else legend
}

@Composable
private fun PkWaterfallHud(line: String, legend: String?, holder: PkWaterfallInteractionHolder) {
    val tokens = GooseTheme.tokens
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(line, style = GooseType.MonoLabel, color = tokens.contentPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (legend != null) Text(legend, style = GooseType.MonoCaption, color = tokens.contentTertiary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (holder.isScrubPinned) PkWaterfallAction("CLEAR", true, holder::dismissScrub)
    }
}

@Composable
internal fun PkWaterfallDepotChip(label: String) {
    val tokens = GooseTheme.tokens
    Text("$label · WEEKLY DEPOT", Modifier.clip(GooseShapes.Control).background(tokens.surfaceElevated)
        .padding(horizontal = 8.dp, vertical = 4.dp), color = tokens.signalLabActive, style = GooseType.MonoCaption)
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
    fun laneX(index: Int) = fieldLeft + index * (laneWidth + PK_WATERFALL_LANE_GAP_DP * density)
    fun y(epoch: Long) = pad + (epoch - model.startEpochSec) * pxPerSecond
    fun epoch(y: Float) = (model.startEpochSec + ((y - pad) / pxPerSecond).roundToLong())
        .coerceIn(model.startEpochSec, model.endEpochSec)
}

@Composable
private fun PkWaterfallPlot(
    model: PkVerticalWaterfallModel, plot: WaterfallPlot, visible: List<PkWaterfallLane>,
    holder: PkWaterfallInteractionHolder, source: Pk24hSnapshot?, zone: ZoneId,
    readout: String?, hapticsEnabled: Boolean,
) {
    val tokens = GooseTheme.tokens
    val rowGapPx = with(LocalDensity.current) { maxOf(PK_WATERFALL_EVENT_MIN_GAP_DP.dp.toPx(), 2 * GooseType.MonoCaption.lineHeight.toPx() + 2.dp.toPx()) }
    val rowBottomPx = (plot.height - rowGapPx).coerceAtLeast(0f)
    val preview = holder.preview
    val hiddenLaneId = preview?.lane?.compoundId
    val armedId = holder.move.armedDoseId
    val armed = remember(model, armedId) { model.events.firstOrNull { armedId != null && it.doseId == armedId } }
    val offsets = remember(model, plot, rowGapPx) {
        GoosePkVerticalWaterfallMath.relaxEventOffsets(
            model.events.map { plot.y(it.epochSec) - 10f * plot.density }.toFloatArray(), rowGapPx, 0f, rowBottomPx,
        )
    }
    val armedIndex = remember(model, armed) { if (armed == null) -1 else model.events.indexOf(armed) }
    val armedDose = remember(source, armedId) { source?.todayDoses?.firstOrNull { it.id == armedId } }
    val bounds = remember(model, armedDose, zone) { armedDose?.let { GoosePkVerticalWaterfallMath.resolveMoveBounds(model, it, zone) } }
    Box(Modifier.fillMaxWidth().height(model.heightDp.dp).clip(GooseShapes.Control)) {
        PkWaterfallStaticLayer(model, plot, visible, hiddenLaneId, offsets, tokens)
        if (preview != null) {
            val index = visible.indexOfFirst { it.compoundId == hiddenLaneId }
            if (index >= 0) PkWaterfallPreviewLayer(preview, index, plot, tokens)
        }
        PkWaterfallScrubLayer(plot, holder, armed, readout ?: model.restLine, tokens)
        model.events.forEachIndexed { index, event ->
            val isArmed = index == armedIndex
            PkWaterfallEventRow(event, isArmed, source != null, holder, if (isArmed) bounds else null,
                Modifier.offset {
                    val displaced = if (isArmed) currentMoveY(plot, holder, event.epochSec) - plot.y(event.epochSec) else 0f
                    IntOffset(plot.gutter.roundToInt(), (offsets[index] + displaced).coerceIn(0f, rowBottomPx).roundToInt())
                }.width((plot.gutterWidth / plot.density).dp))
        }
        if (armed != null && bounds != null && !bounds.isEmpty()) {
            PkWaterfallHandle(armed, plot, holder, bounds, hapticsEnabled)
        }
    }
}

@Composable
private fun PkWaterfallStaticLayer(
    model: PkVerticalWaterfallModel, plot: WaterfallPlot, visible: List<PkWaterfallLane>, hiddenLaneId: String?,
    offsets: FloatArray, tokens: GooseTokens,
) {
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = remember(tokens.contentTertiary) { GooseType.MonoCaption.copy(color = tokens.contentTertiary) }
    Spacer(remember(model, plot, visible, hiddenLaneId, offsets, tokens, textMeasurer, labelStyle) {
        Modifier.fillMaxSize().drawWithCache {
            val cache = buildPkWaterfallStaticCache(model, plot, visible, hiddenLaneId, offsets, tokens, textMeasurer, labelStyle)
            onDrawBehind { drawPkWaterfallStatic(cache) }
        }
    })
}

@Composable
private fun PkWaterfallPreviewLayer(preview: PkWaterfallMovePreview, index: Int, plot: WaterfallPlot, tokens: GooseTokens) {
    Spacer(remember(preview.lane, preview.originalEpochSec, plot, index, tokens) {
        Modifier.fillMaxSize().drawWithCache {
            val plume = buildPlume(preview.lane, index, plot, tokens)
            val y = plot.y(preview.originalEpochSec)
            val ghost = PlotLine(tokens.contentTertiary, Offset(plot.laneX(index), y),
                Offset(plot.laneX(index) + plot.laneWidth, y), 0.5.dp.toPx())
            onDrawBehind {
                drawPlume(plume)
                drawPlotLine(ghost)
            }
        }
    })
}

private data class PlotLine(val color: Color, val start: Offset, val end: Offset, val width: Float)
private data class PlotLabel(val layout: TextLayoutResult, val origin: Offset)
private data class WaterfallPlume(val color: Color, val core: Path, val penumbra: Path?, val contour: Path?, val edge: Stroke, val caution: PlotLine?)
private data class PkWaterfallStaticCache(
    val washes: List<PkLuminanceRect>, val grid: List<PlotLine>, val plumes: List<WaterfallPlume>,
    val foreground: List<PlotLine>, val labels: List<PlotLabel>,
)

private fun buildPkWaterfallStaticCache(
    model: PkVerticalWaterfallModel, plot: WaterfallPlot, visible: List<PkWaterfallLane>, hiddenLaneId: String?,
    offsets: FloatArray, tokens: GooseTokens, textMeasurer: TextMeasurer, labelStyle: TextStyle,
): PkWaterfallStaticCache {
    val hairline = 0.5f * plot.density
    val labels = mutableListOf<PlotLabel>()
    val grid = buildList {
        for ((epoch, label) in model.hourTicks) {
            if (label == null) continue
            val y = plot.y(epoch)
            add(PlotLine(tokens.borderHairline, Offset(plot.fieldLeft, y), Offset(plot.gutter, y), hairline))
            val layout = textMeasurer.measure(label, labelStyle)
            labels.add(PlotLabel(layout, Offset(0f, (y - layout.size.height / 2f).coerceAtLeast(0f))))
        }
        for (index in visible.indices) {
            val x = plot.laneX(index)
            add(PlotLine(tokens.borderHairline, Offset(x, plot.pad), Offset(x, plot.height - plot.pad), hairline))
        }
    }
    val plumes = visible.mapIndexedNotNull { index, lane ->
        if (lane.compoundId == hiddenLaneId) null else buildPlume(lane, index, plot, tokens)
    }
    val foreground = buildList {
        val width = plot.gutter + plot.gutterWidth
        model.bedtimeEpochSec?.let { add(fullRule(plot.y(it), tokens.signalSleep, width, plot.density)) }
        model.nowEpochSec?.let {
            val y = plot.y(it)
            val ink = tokens.contentPrimary.copy(alpha = 0.72f)
            val layout = textMeasurer.measure("NOW", GooseType.MonoLabel.copy(color = ink))
            add(fullRule(y, ink, width, plot.density))
            labels.add(PlotLabel(layout, Offset(0f, (y - layout.size.height).coerceAtLeast(0f))))
        }
        model.events.forEachIndexed { index, event ->
            val y = plot.y(event.epochSec)
            val rowY = offsets[index] + 10f * plot.density
            if (abs(rowY - y) > 2f * plot.density)
                add(PlotLine(tokens.borderGridRule, Offset(plot.gutter, y), Offset(plot.gutter + 8f * plot.density, rowY), hairline))
        }
    }
    return PkWaterfallStaticCache(buildWashes(model, plot, tokens), grid, plumes, foreground, labels)
}

private fun buildWashes(model: PkVerticalWaterfallModel, plot: WaterfallPlot, tokens: GooseTokens): List<PkLuminanceRect> =
    buildList {
        model.bedtimeEpochSec?.let { sleep ->
            val end = minOf(model.sleepEndEpochSec ?: model.endEpochSec, model.endEpochSec)
            val y = plot.y(sleep)
            val height = (plot.y(end) - y).coerceAtLeast(0f)
            add(PkLuminanceRect(tokens.chartBandSleep, Offset(0f, y), Size(plot.spine, height)))
            add(PkLuminanceRect(tokens.chartBandSleep, Offset(plot.gutter, y), Size(plot.gutterWidth, height)))
        }
        for (event in model.events) {
            val end = event.endEpochSec ?: continue
            val y = plot.y(event.epochSec)
            val height = (plot.y(minOf(end, model.endEpochSec)) - y).coerceAtLeast(0f)
            when (event.kind) {
                PkWaterfallEventKind.WORKOUT -> add(PkLuminanceRect(tokens.chartBandActivity, Offset(0f, y), Size(plot.spine, height)))
                PkWaterfallEventKind.DOSE -> add(PkLuminanceRect(tokens.contentTertiary,
                    Offset(plot.spine - 3f * plot.density, y), Size(2f * plot.density, height)))
                else -> Unit
            }
        }
    }

private fun buildPlume(lane: PkWaterfallLane, index: Int, plot: WaterfallPlot, tokens: GooseTokens): WaterfallPlume {
    val x = plot.laneX(index)
    val color = resolvePkSeriesColor(lane.colorRole, tokens)
    val solid = GoosePkVerticalWaterfallMath.pkPlumeDrawsSolidEdge(lane.isCollapsed)
    val core = plumePath(if (solid) lane.nominal else lane.low, lane.scaleMax, x, plot, closed = true)
    val penumbra = if (solid) null else plumePath(lane.high, lane.scaleMax, x, plot, closed = true)
    val contour = if (solid) plumePath(lane.nominal, lane.scaleMax, x, plot, closed = false) else null
    val caution = lane.cautionValue?.takeIf { it < lane.scaleMax }?.let {
        val cx = x + (it / lane.scaleMax).toFloat() * plot.laneWidth
        val ink = if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) tokens.signalWarning else tokens.signalRecoveryMid
        PlotLine(ink.copy(alpha = 0.55f), Offset(cx, plot.pad), Offset(cx, plot.height - plot.pad), 0.5f * plot.density)
    }
    return WaterfallPlume(color, core, penumbra, contour, Stroke(PK_PLUME_EDGE_WIDTH_DP * plot.density), caution)
}

private fun plumePath(values: DoubleArray, scale: Double, x: Float, plot: WaterfallPlot, closed: Boolean): Path =
    Path().apply {
        val epochs = plot.model.sampleEpochs
        if (closed) moveTo(x, plot.y(epochs.first()))
        for (index in values.indices) {
            val px = x + (values[index] / scale).toFloat().coerceIn(0f, 1f) * plot.laneWidth
            val y = plot.y(epochs[index])
            if (index == 0 && !closed) moveTo(px, y) else lineTo(px, y)
        }
        if (closed) {
            lineTo(x, plot.y(epochs.last()))
            close()
        }
    }

private fun fullRule(y: Float, color: Color, width: Float, stroke: Float) = PlotLine(color, Offset(0f, y), Offset(width, y), stroke)

private fun DrawScope.drawPlotLine(line: PlotLine) = drawLine(line.color, line.start, line.end, line.width)

private fun DrawScope.drawPlume(plume: WaterfallPlume) {
    plume.penumbra?.let { drawPath(it, plume.color.copy(alpha = PK_PLUME_PENUMBRA_ALPHA)) }
    drawPath(plume.core, plume.color.copy(alpha = PK_PLUME_CORE_ALPHA))
    plume.contour?.let { drawPath(it, plume.color.copy(alpha = 0.95f), style = plume.edge) }
    plume.caution?.let { drawPlotLine(it) }
}

private fun DrawScope.drawPkWaterfallStatic(cache: PkWaterfallStaticCache) {
    for (wash in cache.washes) drawRect(wash.color, wash.topLeft, wash.size)
    for (line in cache.grid) drawPlotLine(line)
    for (plume in cache.plumes) drawPlume(plume)
    for (line in cache.foreground) drawPlotLine(line)
    for (label in cache.labels) drawText(label.layout, topLeft = label.origin)
}

@Composable
private fun PkWaterfallScrubLayer(
    plot: WaterfallPlot, holder: PkWaterfallInteractionHolder, armed: PkWaterfallEvent?, description: String, tokens: GooseTokens,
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
    val size = Size(16.dp.toPx(), 22.dp.toPx())
    val radius = CornerRadius(4.dp.toPx())
    drawRoundRect(tokens.surfaceElevated, origin, size, radius)
    drawRoundRect(tokens.borderDockActive, origin, size, radius, style = rim)
    for (i in -1..1) {
        val lineY = y + i * 3.dp.toPx()
        drawLine(tokens.contentPrimary, Offset(x - 4.dp.toPx(), lineY), Offset(x + 4.dp.toPx(), lineY), 0.5.dp.toPx())
    }
}

private fun currentMoveY(plot: WaterfallPlot, holder: PkWaterfallInteractionHolder, originalEpoch: Long): Float =
    if (holder.move.isDragging) plot.y(originalEpoch) + holder.dragOffsetPx
    else plot.y(holder.move.previewEpochSec ?: originalEpoch)

private fun Modifier.waterfallScrubGesture(plot: WaterfallPlot, holder: PkWaterfallInteractionHolder): Modifier =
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
                if (!change.pressed) {
                    holder.isScrubPinned = true
                    break
                }
            }
        }
    }

private fun scrubActions(model: PkVerticalWaterfallModel, holder: PkWaterfallInteractionHolder) = buildList {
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

@Composable
private fun PkWaterfallEventRow(
    event: PkWaterfallEvent, armed: Boolean, interactive: Boolean, holder: PkWaterfallInteractionHolder,
    bounds: LongRange?, modifier: Modifier,
) {
    val tokens = GooseTheme.tokens
    val ink = event.colorRole?.let { resolvePkSeriesColor(it, tokens) } ?: tokens.contentSecondary
    val action = if (interactive && event.isMovable) Modifier.goosePressable(role = Role.Button) {
        holder.dispatch(PkWaterfallMoveEvent.Arm(requireNotNull(event.doseId), event.epochSec))
    } else Modifier
    val emphasis = if (armed) Modifier.background(tokens.surfaceElevated, GooseShapes.Control)
        .border(0.5.dp, tokens.borderDockActive, GooseShapes.Control) else Modifier
    Row(modifier.heightIn(min = 28.dp).then(emphasis).then(action).semantics {
        if (bounds != null) customActions = moveActions(event, holder, bounds)
    }.padding(start = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(4.dp).background(ink, CircleShape))
        Column {
            Text(event.title, color = if (event.isMeasured) tokens.contentPrimary else ink, style = GooseType.MonoCaption,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val detail = if (armed) event.lockLabel ?: event.detail else event.detail
            if (!detail.isNullOrBlank()) Text(detail, color = tokens.contentTertiary, style = GooseType.MonoCaption,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun moveActions(event: PkWaterfallEvent, holder: PkWaterfallInteractionHolder, bounds: LongRange): List<CustomAccessibilityAction> {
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
private fun PkWaterfallHandle(
    event: PkWaterfallEvent, plot: WaterfallPlot, holder: PkWaterfallInteractionHolder,
    bounds: LongRange, hapticsEnabled: Boolean,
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
            val raw = plot.epoch(origin + holder.dragOffsetPx)
            val effect = holder.dispatch(PkWaterfallMoveEvent.DragTo(raw, bounds))
            if (effect == PkWaterfallMoveEffect.HapticDetent && hapticsEnabled)
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        },
        onDragStarted = {
            holder.dismissScrub()
            holder.dragOffsetPx = plot.y(holder.move.previewEpochSec ?: event.epochSec) - origin
        },
        onDragStopped = {
            holder.dispatch(PkWaterfallMoveEvent.Release)
            holder.dragOffsetPx = 0f
        },
    ))
}

@Composable
internal fun PkWaterfallMoveConfirmBar(preview: PkWaterfallMovePreview, onReset: () -> Unit, onSave: () -> Unit) {
    val tokens = GooseTheme.tokens
    Row(Modifier.fillMaxWidth().background(tokens.surfaceElevated).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(preview.summary, style = GooseType.MonoCaption, color = tokens.contentPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            preview.blockLabel?.let {
                Text(it, style = GooseType.MonoCaption, color = tokens.contentTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        PkWaterfallAction("RESET", true, onReset)
        PkWaterfallAction("SAVE TIME", preview.canCommit, onSave)
    }
}

@Composable
private fun PkWaterfallAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    val tokens = GooseTheme.tokens
    Box(Modifier.heightIn(min = 44.dp).goosePressable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        Text(label, style = GooseType.MonoLabel, color = if (enabled) tokens.contentPrimary else tokens.contentTertiary, maxLines = 1)
    }
}

@Composable
internal fun PkWaterfallProvenanceFooter(
    summary: String,
    citation: String,
    disclaimer: String?,
    isEthanol: Boolean,
) {
    val tokens = GooseTheme.tokens
    var expanded by remember(summary, citation) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (summary.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .goosePressable(pressedScale = 0.99f, role = Role.Button) { expanded = !expanded }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = summary,
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    maxLines = if (expanded) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (citation.isNotBlank()) {
                    Text(
                        text = if (expanded) "HIDE" else "SOURCE",
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
        if (expanded && citation.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = citation,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
        if (!disclaimer.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = disclaimer,
                style = GooseType.MonoCaption.copy(
                    color = if (isEthanol) tokens.signalWarning else tokens.contentSecondary,
                ),
            )
        }
    }
}
