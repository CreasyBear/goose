package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** One Silverman KDE distribution series inside a calibrated [GooseCausalPlot]. */
@Immutable
data class CausalKdeSeriesSpec(
    val label: String,
    val color: Color,
    val kdePoints: List<Pair<Float, Float>>,
    val jitterSamples: List<Float>,
    val median: Float,
)

/** Statistical diagnostics shown inside the collapsible drawer ONLY when calibrated. */
@Immutable
data class CausalDiagnosticsSpec(
    val summaryLine: String,
    val confounders: String? = null,
    val windowLabel: String? = null,
    val multiplicityGuard: String? = null,
)

/** Pure immutable spec for Core-21 Instrument 7 — **GooseCausalPlot**. */
@Immutable
data class CausalPlotSpec(
    val id: String,
    val spoken: String,
    val title: String,
    val calibrated: Boolean,
    val currentN: Int,
    val requiredN: Int = 14,
    val withCount: Int,
    val withoutCount: Int,
    /** Null when nothing counted the gaps: the plot then says none. */
    val gapCount: Int? = null,
    val remainingCount: Int? = null,
    val summaryText: String? = null,
    val withSeries: CausalKdeSeriesSpec? = null,
    val withoutSeries: CausalKdeSeriesSpec? = null,
    val minX: Float = 40f,
    val maxX: Float = 82f,
    val minXLabel: String = "",
    val maxXLabel: String = "",
    val diagnostics: CausalDiagnosticsSpec? = null,
    val height: Dp = 168.dp,
) {
    /** Hard `<14/14` suppression guard: renders ZERO KDE, Δ, CI, or p-value when false. */
    val isSuppressed: Boolean get() = !calibrated || currentN < requiredN
}

/**
 * Core-21 Instrument 7 — **GooseCausalPlot**.
 * Enforces hard `<14/14` `BUILDING n/14` honest suppression (ZERO KDE, Δ, CI, or p-value when uncalibrated),
 * or renders calibrated dual-pass glowing Silverman KDE curves, raw jitter dots, median verticals,
 * and a collapsible statistical diagnostics disclosure drawer.
 */
@Composable
fun GooseCausalPlot(
    spec: CausalPlotSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    var expanded by remember(spec.id) { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        if (spec.isSuppressed) {
            CausalBuildingCard(spec)
        } else {
            CausalCalibratedCard(spec)
            spec.diagnostics?.let { diag ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(GooseRadius.coreField))
                        .background(tokens.coreField)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.borderGraticuleFaint, RoundedCornerShape(GooseRadius.coreField)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { expanded = !expanded }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (expanded) "▾ Diagnostics" else "▸ Diagnostics",
                            style = GooseType.AxisTabular.copy(color = tokens.contentSecondary, fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                        )
                        Text(
                            diag.summaryLine,
                            modifier = Modifier.weight(1f),
                            style = GooseType.DiagnosticsMono.copy(color = tokens.coreInkTertiary),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        )
                    }
                    if (expanded) {
                        Column(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            diag.confounders?.let { Text("Confounders · $it", style = GooseType.Caption.copy(color = tokens.coreMeta)) }
                            diag.windowLabel?.let { Text("Window · $it", style = GooseType.Caption.copy(color = tokens.coreMeta)) }
                            diag.multiplicityGuard?.let { Text("Multiplicity · $it", style = GooseType.Caption.copy(color = tokens.coreMeta)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CausalBuildingCard(spec: CausalPlotSpec) {
    val tokens = GooseTheme.tokens
    val req = spec.requiredN.coerceAtLeast(1)
    val cur = spec.currentN.coerceIn(0, req)
    val remaining = (req - cur).coerceAtLeast(0)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(spec.height)
            .clip(RoundedCornerShape(GooseRadius.coreField))
            .background(tokens.coreRecess)
            .drawBehind {
                drawRoundRect(
                    color = tokens.sigMelatonin.copy(alpha = 0.34f),
                    cornerRadius = CornerRadius(GooseRadius.coreField.toPx()),
                    style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
                )
            }
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .semantics {
                contentDescription = "${spec.title} Calibration $cur of $req. Effect estimate suppressed until $req nights."
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        Text("Calibration · $cur / $req", style = GooseType.AxisTabular.copy(color = tokens.sigMelatonin, fontWeight = FontWeight.Bold))
        Text("$remaining more ${if (remaining == 1) "night" else "nights"} to unlock estimate", style = GooseType.Caption.copy(color = tokens.coreInkTertiary), textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (i in 0 until req) {
                Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(3.dp)).background(if (i < cur) tokens.sigMelatonin else tokens.coreInkTertiary.copy(alpha = 0.18f)))
            }
        }
        val gaps = spec.gapCount?.let { " · $it gaps" }.orEmpty()
        val countsText = when {
            spec.withoutCount == 0 && spec.remainingCount != null -> "${spec.withCount} logged · ${spec.remainingCount} remaining$gaps"
            spec.withoutCount == 0 -> "${spec.withCount} logged$gaps"
            else -> "${spec.withCount} with · ${spec.withoutCount} without$gaps"
        }
        Text(countsText, style = GooseType.DiagnosticsMono.copy(color = tokens.contentSecondary))
        Text("Effect estimate suppressed until $req nights", style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), textAlign = TextAlign.Center)
    }
}

@Composable
private fun CausalCalibratedCard(spec: CausalPlotSpec) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    Core21GraphWell(
        modifier = Modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padL = 14.dp.toPx()
            val padR = 14.dp.toPx()
            val padT = 26.dp.toPx()
            val padB = 44.dp.toPx()
            val pw = (size.width - padL - padR).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(1f)
            val xSpan = (spec.maxX - spec.minX).takeIf { it > 0f } ?: 1f

            val seriesList = listOfNotNull(
                spec.withoutSeries?.let { it to (size.height - 33.dp.toPx()) },
                spec.withSeries?.let { it to (size.height - 23.dp.toPx()) },
            )
            val maxDensity = seriesList.flatMap { (s, _) -> s.kdePoints.map { it.second } }.maxOrNull()?.takeIf { it > 0f }?.times(1.15f) ?: 1f
            fun xOf(v: Float) = padL + ((v - spec.minX) / xSpan).coerceIn(0f, 1f) * pw
            fun yOf(d: Float) = padT + ph - (d / maxDensity).coerceIn(0f, 1f) * ph

            // Color-coded legend header: WITH (blue/periwinkle) vs WITHOUT (mint green) + delta
            var lx = padL
            val ly = 7.dp.toPx()
            val dotCy = ly + 6.5.dp.toPx()
            val withColor = spec.withSeries?.color ?: tokens.sigCaffeine
            val withoutColor = spec.withoutSeries?.color ?: tokens.sigMint
            drawCircle(withColor, radius = 3.2.dp.toPx(), center = Offset(lx + 3.2.dp.toPx(), dotCy))
            lx += 9.dp.toPx()
            val wl = measurer.measure("WITH (${spec.withCount})", GooseType.AxisTabular.copy(color = withColor, fontWeight = FontWeight.Bold), softWrap = false)
            drawText(wl, topLeft = Offset(lx, ly))
            lx += wl.size.width + 12.dp.toPx()
            drawCircle(withoutColor, radius = 3.2.dp.toPx(), center = Offset(lx + 3.2.dp.toPx(), dotCy))
            lx += 9.dp.toPx()
            val wol = measurer.measure("WITHOUT (${spec.withoutCount})", GooseType.AxisTabular.copy(color = withoutColor, fontWeight = FontWeight.Bold), softWrap = false)
            drawText(wol, topLeft = Offset(lx, ly))
            spec.summaryText?.substringAfter("Δ", "")?.takeIf { it.isNotBlank() }?.let { delta ->
                val dl = measurer.measure("Δ$delta", GooseType.AxisTabular.copy(color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold), softWrap = false)
                drawText(dl, topLeft = Offset((size.width - padR - dl.size.width).coerceAtLeast(lx + wol.size.width + 8.dp.toPx()), ly))
            }

            val dash = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
            seriesList.forEach { (series, jitterY) ->
                if (series.kdePoints.size >= 2) {
                    val pts = series.kdePoints.map { (x, d) -> Offset(xOf(x), yOf(d)) }
                    val line = polylinePath(pts)
                    val area = Path().apply { addPath(line); lineTo(pts.last().x, padT + ph); lineTo(pts.first().x, padT + ph); close() }
                    drawPath(area, series.color.copy(alpha = 0.16f))
                    drawPhosphorPath(line, series.color, coreWidthPx = 1.8.dp.toPx(), haloWidthPx = 4.5.dp.toPx(), tightGlowWidthPx = 2.6.dp.toPx())
                }
                val medX = xOf(series.median)
                drawLine(series.color, Offset(medX, padT + 4.dp.toPx()), Offset(medX, padT + ph), 1.1.dp.toPx(), pathEffect = dash)
                series.jitterSamples.forEachIndexed { i, v ->
                    val jy = jitterY + ((i % 3) - 1) * 1.4.dp.toPx()
                    drawCircle(series.color.copy(alpha = 0.72f), radius = 1.45.dp.toPx(), center = Offset(xOf(v), jy))
                }
            }

            val axisY = size.height - 14.dp.toPx()
            if (spec.minXLabel.isNotBlank()) {
                drawText(measurer.measure(spec.minXLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false), topLeft = Offset(padL, axisY))
            }
            if (spec.maxXLabel.isNotBlank()) {
                val ml = measurer.measure(spec.maxXLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(ml, topLeft = Offset((size.width - padR - ml.size.width).coerceAtLeast(padL), axisY))
            }
        }
    }
}
