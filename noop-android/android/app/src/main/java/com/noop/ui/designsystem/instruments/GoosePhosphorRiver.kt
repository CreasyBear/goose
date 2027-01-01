package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.*

/**
 * Frozen: old callers only, no fixes. New screens use `GooseLevelPlot` and `GooseLane`.
 *
 * Core-21 Instrument 2 — **GoosePhosphorRiver**.
 * Dual-pass luminous phosphor PK plot over recessed obsidian glass (`#040507`) with default top-4 curve focus,
 * optional whispered omitted curves + summary chip, zero-baseline suppression, luminous `bed` & `now` crimson shafts,
 * and stacked compound river lanes mode.
 */
@Composable
fun GoosePhosphorRiver(
    spec: PhosphorRiverSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val (focusedCurves, omittedCurves) = remember(spec.curves, spec.maxFocusedCurves) {
        selectFocusedPhosphorCurves(spec.curves, spec.maxFocusedCurves)
    }
    Column(
        modifier = modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spec.spoken },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        if (spec.showLegend && spec.mode == PhosphorRiverMode.Overlay && focusedCurves.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                focusedCurves.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pair.forEach { curve ->
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(7.dp).background(curve.color, CircleShape))
                                Text(curve.label, style = GooseType.AxisTabular.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                Text(curve.readout, style = GooseType.DiagnosticsMono.copy(color = tokens.coreInkTertiary), maxLines = 1)
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        Core21GraphWell(Modifier.fillMaxWidth().height(spec.height), spec.fullBleed, spec.mode == PhosphorRiverMode.Overlay) {
            when (spec.mode) {
                PhosphorRiverMode.Overlay -> PhosphorOverlayCanvas(spec, focusedCurves, omittedCurves)
                PhosphorRiverMode.StackedLanes -> PhosphorStackedLanesCanvas(spec, focusedCurves)
            }
        }
        val footerText = spec.omittedSummary ?: if (omittedCurves.isNotEmpty()) {
            "Omitted (${omittedCurves.size}): ${omittedCurves.take(3).joinToString(" · ") { it.label }}"
        } else null
        if (!footerText.isNullOrBlank() && spec.mode == PhosphorRiverMode.Overlay) {
            val chipShape = RoundedCornerShape(GooseRadius.coreField)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(chipShape)
                    .background(tokens.coreRecess)
                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.borderGraticuleFaint, chipShape)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    footerText,
                    style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (omittedCurves.isNotEmpty() && spec.omittedSummary != null) {
                    Text(
                        "Omitted (${omittedCurves.size})",
                        style = GooseType.DiagnosticsMono.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun PhosphorOverlayCanvas(
    spec: PhosphorRiverSpec,
    focusedCurves: List<PhosphorCurveSpec>,
    omittedCurves: List<PhosphorCurveSpec>,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    Canvas(Modifier.fillMaxSize()) {
        val domainMax = spec.domainEndHour.coerceAtLeast(1f)
        val padL = 12.dp.toPx(); val padR = 12.dp.toPx()
        val padT = 34.dp.toPx(); val padB = 26.dp.toPx()
        val pw = (size.width - padL - padR).coerceAtLeast(1f)
        val ph = (size.height - padT - padB).coerceAtLeast(1f)
        val baseY = padT + ph
        fun xOf(hr: Float) = padL + (hr.coerceIn(0f, domainMax) / domainMax) * pw

        for (frac in listOf(0.25f, 0.55f, 0.85f)) {
            val y = padT + ph * frac
            drawLine(tokens.borderGraticuleFaint.copy(alpha = 0.45f), Offset(padL, y), Offset(size.width - padR, y), 1.dp.toPx())
        }

        var gapBox: Triple<Float, Float, Float>? = null
        if (spec.gapStartHour != null && spec.gapEndHour != null && spec.gapEndHour > spec.gapStartHour) {
            val gx1 = xOf(spec.gapStartHour); val gx2 = xOf(spec.gapEndHour)
            drawDiagonalHatch(Offset(gx1, padT - 4.dp.toPx()), Size((gx2 - gx1).coerceAtLeast(0f), ph + 4.dp.toPx()), tokens.hatchStrokeColor(), tokens.hatchBgColor(), 6.dp.toPx())
            if (spec.gapTag.isNotBlank() && gx2 - gx1 >= 18.dp.toPx()) gapBox = Triple(gx1, gx2, baseY)
        }

        val xBed = spec.bedHour?.let(::xOf)
        if (xBed != null) drawVerticalShaft(xBed, padT - 8.dp.toPx(), baseY, tokens.sigMelatonin, dashed = true)

        if (spec.whisperOmittedCurves) {
            omittedCurves.forEach { curve ->
                val cleaned = suppressZeroGhostBaseline(curve)
                val maxVal = cleaned.mapNotNull { it.second }.maxOrNull()?.takeIf { it > 0f } ?: return@forEach
                val ceiling = curve.peakCeilingFraction.coerceIn(0.2f, 0.96f)
                val pts = cleaned.map { (hr, v) -> xOf(hr) to v?.let { baseY - (it / maxVal).coerceIn(0f, 1f) * (ph * ceiling - 6.dp.toPx()) } }
                buildHonestSegments(pts).forEach { seg ->
                    if (seg.size >= 2) drawPath(polylinePath(seg), curve.color.copy(alpha = 0.14f), style = Stroke(1.dp.toPx()))
                }
            }
        }

        focusedCurves.forEach { curve ->
            val cleaned = suppressZeroGhostBaseline(curve)
            val maxVal = cleaned.mapNotNull { it.second }.maxOrNull()?.takeIf { it > 0f } ?: return@forEach
            val ceiling = curve.peakCeilingFraction.coerceIn(0.2f, 0.96f)
            val screenPts = cleaned.map { (hr, v) -> xOf(hr) to v?.let { baseY - (it / maxVal).coerceIn(0f, 1f) * (ph * ceiling - 6.dp.toPx()) } }
            val areaBrush = Brush.verticalGradient(0f to curve.color.copy(alpha = 0.24f), 0.7f to curve.color.copy(alpha = 0.04f), 1f to Color.Transparent, startY = padT, endY = baseY)
            buildHonestSegments(screenPts).forEach { seg ->
                if (seg.size < 2) return@forEach
                val line = polylinePath(seg)
                val area = Path().apply { addPath(line); lineTo(seg.last().x, baseY); lineTo(seg.first().x, baseY); close() }
                drawPath(area, areaBrush)
                drawPhosphorPath(line, curve.color, coreWidthPx = 1.8.dp.toPx())
                drawCircle(curve.color, radius = 3.2.dp.toPx(), center = seg.last())
                drawCircle(tokens.coreRecess, radius = 3.2.dp.toPx(), center = seg.last(), style = Stroke(1.2.dp.toPx()))
            }
        }

        val xNow = spec.nowHour?.let(::xOf)
        if (xNow != null) {
            drawVerticalShaft(xNow, padT - 7.dp.toPx(), baseY, tokens.sigCrimson, dashed = false)
            val tri = Path().apply { moveTo(xNow - 4.dp.toPx(), padT - 9.dp.toPx()); lineTo(xNow + 4.dp.toPx(), padT - 9.dp.toPx()); lineTo(xNow, padT - 2.dp.toPx()); close() }
            drawPath(tri, tokens.sigCrimson)
        }

        gapBox?.let { (gx1, gx2, _) ->
            val gl = measurer.measure(spec.gapTag, GooseType.AxisTabular.copy(color = tokens.contentSecondary), softWrap = false)
            val gw = gl.size.width + 6.dp.toPx(); val gh = gl.size.height + 2.dp.toPx()
            val minLeft = if (xNow != null && kotlin.math.abs(xNow - gx1) < 3.dp.toPx()) xNow + 3.dp.toPx() else gx1 + 2.dp.toPx()
            val tx = (gx2 - gw - 2.dp.toPx()).coerceAtLeast(minLeft).coerceAtMost((size.width - gw - 4.dp.toPx()).coerceAtLeast(4.dp.toPx()))
            drawRoundRect(tokens.coreRecess.copy(alpha = 0.90f), Offset(tx, padT + 4.dp.toPx()), Size(gw, gh), CornerRadius(3.dp.toPx()))
            drawRoundRect(tokens.borderGraticuleFaint, Offset(tx, padT + 4.dp.toPx()), Size(gw, gh), CornerRadius(3.dp.toPx()), style = Stroke(0.7.dp.toPx()))
            drawText(gl, topLeft = Offset(tx + 3.dp.toPx(), padT + 5.dp.toPx()))
        }

        val padEdge = 6.dp.toPx(); val gapBetween = 6.dp.toPx(); val badgeTop = 7.dp.toPx()
        val bl = if (xBed != null && spec.bedLabel.isNotBlank()) measurer.measure(spec.bedLabel, GooseType.AxisTabular.copy(color = tokens.sigMelatonin), softWrap = false) else null
        val nl = if (xNow != null && spec.nowLabel.isNotBlank()) measurer.measure(spec.nowLabel, GooseType.AxisTabular.copy(color = tokens.sigCrimson, fontWeight = FontWeight.Bold), softWrap = false) else null
        val bw = bl?.let { it.size.width + 10.dp.toPx() } ?: 0f; val bh = bl?.let { it.size.height + 2.dp.toPx() } ?: 0f
        val nw = nl?.let { it.size.width + 10.dp.toPx() } ?: 0f; val nh = nl?.let { it.size.height + 2.dp.toPx() } ?: 0f
        var bx = if (xBed != null && bl != null) (xBed - bw / 2f).coerceIn(padEdge, (size.width - bw - padEdge).coerceAtLeast(padEdge)) else 0f
        var nx = if (xNow != null && nl != null) (xNow - nw / 2f).coerceIn(padEdge, (size.width - nw - padEdge).coerceAtLeast(padEdge)) else 0f
        if (bl != null && nl != null && xBed != null && xNow != null) {
            if (xNow <= xBed && nx + nw + gapBetween > bx) {
                bx = (nx + nw + gapBetween).coerceAtMost((size.width - bw - padEdge).coerceAtLeast(padEdge))
                if (nx + nw + gapBetween > bx) nx = (bx - nw - gapBetween).coerceAtLeast(padEdge)
            } else if (xBed < xNow && bx + bw + gapBetween > nx) {
                bx = (nx - bw - gapBetween).coerceAtLeast(padEdge)
                if (bx + bw + gapBetween > nx) nx = (bx + bw + gapBetween).coerceAtMost((size.width - nw - padEdge).coerceAtLeast(padEdge))
            }
        }
        if (bl != null && xBed != null) {
            drawRoundRect(tokens.coreRecess.copy(alpha = 0.92f), Offset(bx, badgeTop), Size(bw, bh), CornerRadius(4.dp.toPx()))
            drawRoundRect(tokens.sigMelatonin.copy(alpha = 0.42f), Offset(bx, badgeTop), Size(bw, bh), CornerRadius(4.dp.toPx()), style = Stroke(0.8.dp.toPx()))
            drawText(bl, topLeft = Offset(bx + 5.dp.toPx(), badgeTop + 1.dp.toPx()))
        }
        if (nl != null && xNow != null) {
            drawRoundRect(tokens.coreRecess.copy(alpha = 0.94f), Offset(nx, badgeTop), Size(nw, nh), CornerRadius(4.dp.toPx()))
            drawRoundRect(tokens.sigCrimson.copy(alpha = 0.55f), Offset(nx, badgeTop), Size(nw, nh), CornerRadius(4.dp.toPx()), style = Stroke(0.8.dp.toPx()))
            drawText(nl, topLeft = Offset(nx + 5.dp.toPx(), badgeTop + 1.dp.toPx()))
        }

        val axisY = size.height - 17.dp.toPx()
        spec.axisTicks.forEach { (hr, lbl) ->
            val tx = xOf(hr)
            if (xBed != null && kotlin.math.abs(tx - xBed) < 38.dp.toPx()) return@forEach
            val l = measurer.measure(lbl, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
            drawText(l, topLeft = Offset((tx - l.size.width / 2f).coerceIn(padL, (size.width - padR - l.size.width).coerceAtLeast(padL)), axisY))
        }
        val blAxis = if (xBed != null && spec.bedAxisLabel.isNotBlank()) measurer.measure(spec.bedAxisLabel, GooseType.AxisTabular.copy(color = tokens.sigMelatonin), softWrap = false) else null
        val nlAxis = if (xNow != null && spec.nowAxisLabel.isNotBlank()) measurer.measure(spec.nowAxisLabel, GooseType.AxisTabular.copy(color = tokens.sigCrimson), softWrap = false) else null
        var bax = if (xBed != null && blAxis != null) (xBed - blAxis.size.width / 2f).coerceIn(padL, (size.width - padR - blAxis.size.width).coerceAtLeast(padL)) else 0f
        var nax = if (xNow != null && nlAxis != null) (xNow - nlAxis.size.width / 2f).coerceIn(padL, (size.width - padR - nlAxis.size.width).coerceAtLeast(padL)) else 0f
        if (blAxis != null && nlAxis != null && xBed != null && xNow != null) {
            val minGap = 12.dp.toPx()
            if (xBed <= xNow && bax + blAxis.size.width + minGap > nax) {
                val overlap = bax + blAxis.size.width + minGap - nax
                bax = (bax - overlap / 2f).coerceAtLeast(padL)
                nax = (bax + blAxis.size.width + minGap).coerceAtMost((size.width - padR - nlAxis.size.width).coerceAtLeast(padL))
            } else if (xNow < xBed && nax + nlAxis.size.width + minGap > bax) {
                val overlap = nax + nlAxis.size.width + minGap - bax
                nax = (nax - overlap / 2f).coerceAtLeast(padL)
                bax = (nax + nlAxis.size.width + minGap).coerceAtMost((size.width - padR - blAxis.size.width).coerceAtLeast(padL))
            }
        }
        blAxis?.let { drawText(it, topLeft = Offset(bax, axisY)) }
        nlAxis?.let { drawText(it, topLeft = Offset(nax, axisY)) }
    }
}

@Composable
private fun PhosphorStackedLanesCanvas(spec: PhosphorRiverSpec, curves: List<PhosphorCurveSpec>) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    Canvas(Modifier.fillMaxSize()) {
        if (curves.isEmpty()) return@Canvas
        val domainMax = spec.domainEndHour.coerceAtLeast(1f)
        val padL = 8.dp.toPx(); val padR = 8.dp.toPx()
        val pw = (size.width - padL - padR).coerceAtLeast(1f)
        val laneH = size.height / curves.size.toFloat()
        fun xOf(hr: Float) = padL + (hr.coerceIn(0f, domainMax) / domainMax) * pw
        if (spec.gapStartHour != null && spec.gapEndHour != null && spec.gapEndHour > spec.gapStartHour) {
            val gx1 = xOf(spec.gapStartHour)
            drawDiagonalHatch(Offset(gx1, 0f), Size((xOf(spec.gapEndHour) - gx1).coerceAtLeast(0f), size.height), tokens.hatchStrokeColor(), tokens.hatchBgColor(), 5.dp.toPx())
        }
        curves.forEachIndexed { idx, curve ->
            val y0 = idx * laneH; val yBase = y0 + laneH - 7.dp.toPx()
            if (idx > 0) drawLine(tokens.borderGraticuleFaint, Offset(0f, y0), Offset(size.width, y0), 1.dp.toPx())
            val cleaned = suppressZeroGhostBaseline(curve)
            val maxVal = cleaned.mapNotNull { it.second }.maxOrNull()?.takeIf { it > 0f } ?: 1f
            val usableH = (laneH - 22.dp.toPx()).coerceAtLeast(6f)
            val pts = cleaned.map { (hr, v) -> xOf(hr) to v?.let { yBase - (it / maxVal).coerceIn(0f, 1f) * usableH } }
            buildHonestSegments(pts).forEach { seg ->
                if (seg.size < 2) return@forEach
                val line = polylinePath(seg)
                val area = Path().apply { addPath(line); lineTo(seg.last().x, yBase); lineTo(seg.first().x, yBase); close() }
                drawPath(area, curve.color.copy(alpha = 0.14f))
                drawPhosphorPath(line, curve.color, coreWidthPx = 1.6.dp.toPx(), haloWidthPx = 4.dp.toPx(), tightGlowWidthPx = 2.4.dp.toPx())
                drawCircle(curve.color, radius = 2.8.dp.toPx(), center = seg.last())
            }
            val lbl = measurer.measure(curve.label, GooseType.AxisTabular.copy(color = curve.color, fontWeight = FontWeight.SemiBold), softWrap = false)
            val readX = spec.nowHour?.let { xOf(it) - 6.dp.toPx() } ?: (size.width - padR)
            val rl = measurer.measure(curve.readout, GooseType.AxisTabular.copy(color = tokens.contentSecondary), softWrap = false)
            drawText(lbl, topLeft = Offset(padL + 2.dp.toPx(), y0 + 4.dp.toPx()))
            drawText(rl, topLeft = Offset((readX - rl.size.width).coerceAtLeast(padL), y0 + 4.dp.toPx()))
        }
        spec.nowHour?.let { drawVerticalShaft(xOf(it), 0f, size.height, tokens.sigCrimson, dashed = false) }
    }
}
