package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.*
import com.noop.ui.designsystem.components.GooseText
import kotlin.math.roundToInt

/**
 * Core-21 Instrument 4B — **GooseBeatLoomPlot**.
 * Dense beat-to-beat R-R oscilloscope (glowing cyan trace, `>2.5s` diagonal hatch break never bridged,
 * right-edge clamped gap labels, crimson `#FF453A` playhead, synchronized `30s` `Deep/REM/Light/Awake` ribbon,
 * and first-class synchronized Yesterday `Compare sync` dual-waveform lane).
 */
@Composable
fun GooseBeatLoomPlot(
    spec: BeatLoomSpec,
    modifier: Modifier = Modifier,
    onScrubMinute: ((Float) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val latestScrub by rememberUpdatedState(onScrubMinute)
    val density = LocalDensity.current
    val axisStyle = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary)
    val ticks = spec.yTicks.map { measurer.measure(it.toString(), axisStyle, softWrap = false) }
    val comparison = spec.comparisonLane?.samples
    val limits = remember(comparison) {
        val values = comparison.orEmpty().mapNotNull { it.rrMs?.takeIf(Float::isFinite) }
        values.maxOrNull() to values.minOrNull()
    }
    val high = limits.first ?: spec.maxMs
    val low = limits.second ?: spec.minMs
    fun comparisonTick(ms: Float) = measurer.measure(((ms / 10f).toInt() * 10).toString(), axisStyle, softWrap = false)
    val compareTicks = if (comparison == null) emptyList() else listOf(comparisonTick(high), comparisonTick(low))
    val widest = (ticks + compareTicks).maxOfOrNull { it.size.width } ?: 0
    val line = measurer.measure("00:00", axisStyle, softWrap = false).size.height
    val padL = with(density) { maxOf(48.dp.toPx(), widest + 12.dp.toPx()) }
    val padR = with(density) { 12.dp.toPx() }
    val window = spec.windowMinutes.coerceAtLeast(1f)
    fun minuteAt(x: Float, width: Int) =
        ((x - padL) / (width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f) * window

    val scrubMod = if (onScrubMinute == null || spec.windowMinutes <= 0f) Modifier else Modifier
        .pointerInput(spec.id, window, padL, padR) {
            detectTapGestures { latestScrub?.invoke(minuteAt(it.x, size.width)) }
        }
        .pointerInput(spec.id, window, padL, padR) {
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                latestScrub?.invoke(minuteAt(change.position.x, size.width))
            }
        }

    // Keep the waveform height while the callout, stage strip and clock rows grow.
    val hasComp = comparison != null
    val top = with(density) { maxOf(28.dp, line.toDp() + 10.dp) }
    val stage = with(density) { maxOf(22.dp, line.toDp() + 4.dp) }
    // The original height includes 84 dp of axes and stage strip, plus 112 dp for comparison.
    val wave = (spec.height - 84.dp - (if (hasComp) 112.dp else 0.dp)).coerceAtLeast(24.dp)
    val trace: @Composable BoxWithConstraintsScope.() -> Unit = {
        val title = spec.comparisonLane?.let { comp ->
            val available = constraints.maxWidth - padL - padR - with(density) { 4.dp.toPx() }
            measurer.measure(
                comp.label, axisStyle.copy(color = comp.color, fontWeight = FontWeight.SemiBold),
                constraints = Constraints(maxWidth = available.toInt().coerceAtLeast(1)),
            )
        }
        val header = with(density) { maxOf(42.dp, ((title?.size?.height ?: 0) + line).toDp() + 14.dp) }
        val compareHeight = if (hasComp) header + 70.dp + with(density) { line.toDp() / 2 } else 0.dp
        val traceHeight = top + wave + 12.dp + stage + compareHeight
        Canvas(Modifier.fillMaxWidth().height(traceHeight)) {
            val padT = top.toPx()
            val pw = (size.width - padL - padR).coerceAtLeast(1f)
            val stageH = stage.toPx()
            val oscH = wave.toPx().coerceAtLeast(24f)
            val stageY = padT + oscH + 10.dp.toPx()
            val msSpan = (spec.maxMs - spec.minMs).takeIf { it > 0f } ?: 1f

            fun xOf(m: Float) = padL + (m.coerceIn(0f, window) / window) * pw
            fun yOf(ms: Float) = padT + oscH - ((ms - spec.minMs) / msSpan).coerceIn(0f, 1f) * oscH

            spec.yTicks.forEachIndexed { index, ms ->
                val y = yOf(ms.toFloat())
                drawLine(tokens.borderGraticuleFaint, Offset(padL, y), Offset(size.width - padR, y), 1.dp.toPx())
                val tl = ticks[index]
                drawText(tl, topLeft = Offset(padL - 8.dp.toPx() - tl.size.width, y - tl.size.height / 2f))
            }

            // Honest diagonal hatch gaps (>2.5s never bridged) on primary & stage ribbon only.
            // Comparison lane hatches strictly from its own gaps so Today's gap never hides Yesterday's live trace.
            val gaps = computeBeatLoomGaps(spec.samples, spec.gapRangesMinutes)
            val compTop = stageY + stageH + 12.dp.toPx()
            gaps.forEach { gap ->
                val gx1 = xOf(gap.start).coerceIn(padL, size.width - padR - 3.dp.toPx())
                val gx2 = xOf(gap.endInclusive).coerceAtMost(size.width - padR)
                val gw = (gx2 - gx1).coerceAtLeast(3.dp.toPx())
                drawDiagonalHatch(Offset(gx1, padT), Size(gw, oscH), tokens.hatchStrokeColor(), tokens.hatchBgColor(), 5.dp.toPx())
                drawDiagonalHatch(Offset(gx1, stageY), Size(gw, stageH), tokens.hatchStrokeColor(), tokens.hatchBgColor(), 5.dp.toPx())
            }
            spec.gapLabels.forEach { (range, lbl) ->
                val gx = (xOf(range.start) + xOf(range.endInclusive)) / 2f
                val gl = measurer.measure(lbl, GooseType.AxisTabular.copy(color = tokens.contentSecondary), softWrap = false)
                val maxTx = (size.width - padR - gl.size.width - 2.dp.toPx()).coerceAtLeast(padL)
                val tx = (gx - gl.size.width / 2f).coerceIn(padL, maxTx)
                val ty = padT + oscH - gl.size.height - 2.dp.toPx()
                drawRoundRect(tokens.coreRecess.copy(alpha = 0.94f), Offset(tx - 4.dp.toPx(), ty - 1.dp.toPx()), Size(gl.size.width + 8.dp.toPx(), gl.size.height + 2.dp.toPx()), CornerRadius(3.dp.toPx()))
                drawRoundRect(tokens.borderGraticuleFaint, Offset(tx - 4.dp.toPx(), ty - 1.dp.toPx()), Size(gl.size.width + 8.dp.toPx(), gl.size.height + 2.dp.toPx()), CornerRadius(3.dp.toPx()), style = Stroke(0.7.dp.toPx()))
                drawText(gl, topLeft = Offset(tx, ty))
            }

            // Dense beat-to-beat oscilloscope trace + vertical beat texture + glowing cyan filament
            val midY = padT + oscH * 0.5f
            breakBeatLoomSegments(spec.samples, gaps).forEach { seg ->
                val offsets = seg.mapNotNull { s -> s.rrMs?.let { Offset(xOf(s.minute), yOf(it)) } }
                if (offsets.size >= 24) {
                    offsets.forEach { pt -> drawLine(tokens.sigOxygen.copy(alpha = 0.16f), Offset(pt.x, midY), pt, 0.7.dp.toPx()) }
                }
                offsets.forEach { drawCircle(tokens.sigOxygen.copy(alpha = 0.62f), radius = 1.25.dp.toPx(), center = it) }
                if (offsets.size >= 2) {
                    drawPhosphorPath(polylinePath(offsets), tokens.sigOxygen, coreWidthPx = 1.3.dp.toPx(), haloWidthPx = 4.dp.toPx(), tightGlowWidthPx = 2.4.dp.toPx())
                }
            }

            // Synchronized 30s Deep / REM / Light / Awake stage ribbon
            spec.stages.forEach { seg ->
                val sx = xOf(seg.startMinute)
                val sw = (xOf(seg.endMinute) - sx).coerceAtLeast(1.dp.toPx())
                val stageColor = when (seg.stage) {
                    BeatLoomStage.Awake -> tokens.stageAwake.copy(alpha = 0.65f)
                    BeatLoomStage.Rem -> tokens.sigOxygen.copy(alpha = 0.58f)
                    BeatLoomStage.Light -> tokens.stageLight.copy(alpha = 0.42f)
                    BeatLoomStage.Deep -> tokens.sigSleep.copy(alpha = 0.62f)
                    BeatLoomStage.Unknown -> tokens.coreSwitchWell
                }
                drawRoundRect(stageColor, Offset(sx, stageY), Size(sw, stageH), CornerRadius(3.dp.toPx()))
                if (sw >= 34.dp.toPx() && seg.label.isNotBlank()) {
                    val sl = measurer.measure(seg.label, GooseType.AxisTabular.copy(color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold), softWrap = false)
                    if (sl.size.width + 4.dp.toPx() <= sw) {
                        drawText(sl, topLeft = Offset(sx + (sw - sl.size.width) / 2f, stageY + (stageH - sl.size.height) / 2f))
                    }
                }
            }

            // First-class synchronized Yesterday Compare-sync dual-waveform lane (dedicated callout band ABOVE waveform)
            val compHeaderH = header.toPx()
            val compPlotY0 = compTop + compHeaderH
            val compPlotH = 54.dp.toPx()
            spec.comparisonLane?.let { comp ->
                drawLine(tokens.borderGraticuleFaint, Offset(padL, compTop), Offset(size.width - padR, compTop), 1.dp.toPx())
                val cl = checkNotNull(title)
                drawText(cl, topLeft = Offset(padL + 2.dp.toPx(), compTop + 5.dp.toPx()))
                comp.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                    val sl = measurer.measure(sub, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                    val sx = (size.width - padR - sl.size.width).coerceAtLeast(padL + cl.size.width + 10.dp.toPx())
                    if (sx + sl.size.width <= size.width - padR + 1f) {
                        drawText(sl, topLeft = Offset(sx, compTop + 5.dp.toPx()))
                    }
                }
                val cPad = ((high - low) * 0.08f).coerceAtLeast(12f)
                val cMin = low - cPad
                val cMax = high + cPad
                val cSpan = (cMax - cMin).takeIf { it > 0f } ?: msSpan
                drawLine(tokens.borderGraticuleFaint, Offset(padL, compPlotY0), Offset(size.width - padR, compPlotY0), 0.7.dp.toPx())
                drawLine(tokens.borderGraticuleFaint, Offset(padL, compPlotY0 + compPlotH), Offset(size.width - padR, compPlotY0 + compPlotH), 0.7.dp.toPx())
                compareTicks.forEachIndexed { index, tl ->
                    val yy = compPlotY0 + index * compPlotH
                    drawText(tl, topLeft = Offset(padL - 8.dp.toPx() - tl.size.width, yy - tl.size.height / 2f))
                }
                val compGaps = computeBeatLoomGaps(comp.samples, comp.gapRangesMinutes)
                compGaps.forEach { gap ->
                    val gx1 = xOf(gap.start).coerceIn(padL, size.width - padR - 3.dp.toPx())
                    val gx2 = xOf(gap.endInclusive).coerceAtMost(size.width - padR)
                    drawDiagonalHatch(Offset(gx1, compPlotY0), Size((gx2 - gx1).coerceAtLeast(3.dp.toPx()), compPlotH), tokens.hatchStrokeColor(), tokens.hatchBgColor(), 5.dp.toPx())
                }
                breakBeatLoomSegments(comp.samples, compGaps).forEach { seg ->
                    val pts = seg.mapNotNull { s -> s.rrMs?.let { Offset(xOf(s.minute), compPlotY0 + compPlotH - ((it - cMin) / cSpan).coerceIn(0f, 1f) * compPlotH) } }
                    if (pts.size >= 2) {
                        val path = polylinePath(pts)
                        if (comp.showSyncGlow) {
                            drawPhosphorPath(path, comp.color.copy(alpha = 0.90f), coreWidthPx = 1.35.dp.toPx(), haloWidthPx = 3.2.dp.toPx(), tightGlowWidthPx = 2.0.dp.toPx())
                        } else {
                            drawPath(path, comp.color.copy(alpha = 0.80f), style = Stroke(1.3.dp.toPx()))
                        }
                    }
                }
                // Anchor comparison cursor readout cleanly beside the synced playhead
                comp.readout?.takeIf { it.isNotBlank() }?.let { r ->
                    val rl = measurer.measure(r, GooseType.AxisTabular.copy(color = comp.color, fontWeight = FontWeight.SemiBold), softWrap = false)
                    val rwPill = rl.size.width + 8.dp.toPx(); val rhPill = rl.size.height + 2.dp.toPx()
                    val anchorX = spec.playheadMinute?.let(::xOf) ?: (size.width - padR - rwPill - 4.dp.toPx())
                    val rightC = anchorX + 6.dp.toPx(); val leftC = anchorX - 6.dp.toPx() - rwPill
                    val rx = when {
                        rightC + rwPill <= size.width - padR -> rightC
                        leftC >= padL -> leftC
                        else -> rightC.coerceIn(padL, (size.width - padR - rwPill).coerceAtLeast(padL))
                    }
                    val ry = (compPlotY0 - rhPill - 3.dp.toPx()).coerceAtLeast(compTop + 21.dp.toPx())
                    drawRoundRect(tokens.coreRecess.copy(alpha = 0.94f), Offset(rx, ry), Size(rwPill, rhPill), CornerRadius(3.dp.toPx()))
                    drawRoundRect(comp.color.copy(alpha = 0.50f), Offset(rx, ry), Size(rwPill, rhPill), CornerRadius(3.dp.toPx()), style = Stroke(0.8.dp.toPx()))
                    drawText(rl, topLeft = Offset(rx + 4.dp.toPx(), ry + 1.dp.toPx()))
                }
            }

            // Crimson #FF453A playhead clipped cleanly to R-R trace (plus subtle sync tick in comparison lane)
            spec.playheadMinute?.let { pm ->
                val inGap = gaps.any { pm > it.start && pm < it.endInclusive }
                val nearest = if (inGap) null else spec.samples
                    .filter { it.rrMs != null && kotlin.math.abs(it.minute - pm) <= 0.6f }
                    .minByOrNull { kotlin.math.abs(it.minute - pm) }
                val px = xOf(nearest?.minute ?: pm)
                drawVerticalShaft(px, padT - 4.dp.toPx(), padT + oscH, tokens.sigCrimson, dashed = false)
                if (hasComp) drawVerticalShaft(px, compPlotY0, compPlotY0 + compPlotH, tokens.sigCrimson.copy(alpha = 0.72f), dashed = false)
                nearest?.rrMs?.let { ms ->
                    val py = yOf(ms)
                    drawCircle(tokens.coreRecess, radius = 3.8.dp.toPx(), center = Offset(px, py))
                    drawCircle(tokens.sigCrimson, radius = 3.8.dp.toPx(), center = Offset(px, py), style = Stroke(1.8.dp.toPx()))
                }
                spec.playheadLabel?.let { lbl ->
                    val pl = measurer.measure(lbl, GooseType.AxisTabular.copy(color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold), softWrap = false)
                    val pwPill = pl.size.width + 8.dp.toPx(); val phPill = pl.size.height + 2.dp.toPx()
                    val rightC = px + 6.dp.toPx(); val leftC = px - 6.dp.toPx() - pwPill
                    val tx = when {
                        rightC + pwPill <= size.width - padR -> rightC
                        leftC >= padL -> leftC
                        else -> rightC.coerceIn(padL, (size.width - padR - pwPill).coerceAtLeast(padL))
                    }
                    val ty = (padT - phPill - 4.dp.toPx()).coerceAtLeast(2.dp.toPx())
                    drawRoundRect(tokens.coreRecess.copy(alpha = 0.94f), Offset(tx, ty), Size(pwPill, phPill), CornerRadius(3.dp.toPx()))
                    drawRoundRect(tokens.sigCrimson.copy(alpha = 0.50f), Offset(tx, ty), Size(pwPill, phPill), CornerRadius(3.dp.toPx()), style = Stroke(0.8.dp.toPx()))
                    drawText(pl, topLeft = Offset(tx + 4.dp.toPx(), ty + 1.dp.toPx()))
                }
            }
        }
    }

    Core21GraphWell(
        modifier = modifier.fillMaxWidth()
            .clearAndSetSemantics { contentDescription = spec.spoken }
            .then(scrubMod),
        fullBleed = spec.fullBleed,
    ) {
        Column {
            BoxWithConstraints(content = trace)
            // Keep each clock on its minute. Only colliding labels need another row.
            Layout(
                content = {
                    spec.axisLabels.forEach { (_, clock) ->
                        GooseText(clock, GooseType.AxisTabular, color = tokens.coreInkTertiary)
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
            ) { children, constraints ->
                val width = constraints.maxWidth
                val span = width - padL - padR
                val labels = children.map { it.measure(constraints.copy(minWidth = 0)) }
                val ends = mutableListOf<Int>()
                val gap = GooseSpacing.S4.roundToPx()
                val stride = (labels.maxOfOrNull { it.height } ?: 0) + gap
                val positions = labels.mapIndexed { index, label ->
                    val tick = padL + span * (spec.axisLabels[index].first / window).coerceIn(0f, 1f)
                    val x = (tick - label.width / 2f).coerceIn(padL, maxOf(padL, width - padR - label.width)).roundToInt()
                    val row = ends.indexOfFirst { it + gap <= x }.takeIf { it >= 0 } ?: ends.size
                    if (row == ends.size) ends.add(0)
                    ends[row] = x + label.width
                    x to row * stride
                }
                layout(width, (ends.size * stride - gap).coerceAtLeast(0)) {
                    labels.forEachIndexed { index, label -> label.place(positions[index].first, positions[index].second) }
                }
            }
        }
    }
}
