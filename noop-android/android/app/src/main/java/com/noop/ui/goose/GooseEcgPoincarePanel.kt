package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.Provenance
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class EcgViewerLens(val label: String) {
    POINCARE("R-R Geometry"),
    MEDIAN_BEAT("Median Beat"),
}

@Immutable
internal data class FiducialMarkerUi(
    val label: String,
    val xFraction: Float,
    val offsetMsText: String,
)

@Immutable
internal data class EcgDualLensUiModel(
    val poincare: EcgPoincareAnalysis.PoincareResult,
    val sd1Text: String,
    val sd2Text: String,
    val ratioText: String,
    val sdnnText: String,
    val rmssdText: String,
    val stabilityHeadline: String,
    val stabilityDetail: String,
    val templateSamplesMv: List<Float>,
    val rPeakFraction: Float?,
    val fiducialMarkers: List<FiducialMarkerUi>,
    val beatsSummaryText: String,
    val prText: String,
    val qrsText: String,
    val qtcText: String,
    val aliasPowerText: String,
    val fromSwiftCore: Boolean,
)

internal fun buildEcgDualLensUiModel(
    parsed: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis,
    poincare: EcgPoincareAnalysis.PoincareResult,
    mainsFraction: Double?,
    sampleRateHz: Int = 100,
): EcgDualLensUiModel {
    val hasCleanPairs = poincare.rrIntervalsMs.size >= 2
    val sd1Str = if (hasCleanPairs) String.format(Locale.US, "%.1f ms", poincare.sd1Ms) else "—"
    val sd2Str = if (hasCleanPairs) String.format(Locale.US, "%.1f ms", poincare.sd2Ms) else "—"
    val ratioStr = if (hasCleanPairs && poincare.sd2Ms > 1e-6) {
        String.format(Locale.US, "%.2f", poincare.sd1Sd2Ratio)
    } else "—"
    val sdnnVal = parsed.sdnnMs ?: poincare.sdnnMs.takeIf { hasCleanPairs }
    val rmssdVal = parsed.rmssdMs ?: poincare.rmssdMs.takeIf { hasCleanPairs }

    val tpl = parsed.templateMv.toList()
    val denom = (tpl.size - 1).coerceAtLeast(1).toFloat()
    val safeHz = sampleRateHz.coerceAtLeast(1).toDouble()
    val rFrac = if (tpl.size >= 2) (parsed.templateRIndex.coerceIn(0, tpl.lastIndex) / denom) else null

    fun markerFor(tag: String, offsetMs: Double?): FiducialMarkerUi? {
        if (offsetMs == null || !offsetMs.isFinite() || tpl.size < 2) return null
        val samplePos = parsed.templateRIndex.toDouble() + (offsetMs / 1000.0) * safeHz
        if (samplePos < 0.0 || samplePos > tpl.lastIndex.toDouble()) return null
        val frac = (samplePos.toFloat() / denom).coerceIn(0f, 1f)
        val sign = if (offsetMs >= 0.0) "+" else "−"
        return FiducialMarkerUi(
            label = tag,
            xFraction = frac,
            offsetMsText = "$sign${kotlin.math.abs(offsetMs.roundToInt())} ms",
        )
    }

    val markers = listOfNotNull(
        markerFor("P", parsed.fiducialsMs.pOnsetMs),
        markerFor("Q", parsed.fiducialsMs.qOnsetMs),
        markerFor("J", parsed.fiducialsMs.jPointMs),
        markerFor("T", parsed.fiducialsMs.tEndMs),
    )

    val beatsSummary = when {
        parsed.beatsAveraged > 0 && parsed.beatsDetected > 0 ->
            "${parsed.beatsAveraged} of ${parsed.beatsDetected} beats"
        parsed.beatsAveraged > 0 -> "${parsed.beatsAveraged} beats"
        else -> "0 beats"
    }

    return EcgDualLensUiModel(
        poincare = poincare,
        sd1Text = sd1Str,
        sd2Text = sd2Str,
        ratioText = ratioStr,
        sdnnText = sdnnVal?.let { "${it.roundToInt()} ms" } ?: "—",
        rmssdText = rmssdVal?.let { "${it.roundToInt()} ms" } ?: "—",
        stabilityHeadline = poincare.summary.headline,
        stabilityDetail = poincare.summary.detail,
        templateSamplesMv = tpl,
        rPeakFraction = rFrac,
        fiducialMarkers = markers,
        beatsSummaryText = beatsSummary,
        prText = parsed.prMs?.let { "${it.roundToInt()} ms" } ?: "—",
        qrsText = parsed.qrsMs?.let { "${it.roundToInt()} ms" } ?: "—",
        qtcText = parsed.qtcFridericiaMs?.let { "${it.roundToInt()} ms" } ?: "—",
        aliasPowerText = mainsFraction?.let { String.format(Locale.US, "%.1f%%", it * 100.0) } ?: "—",
        fromSwiftCore = parsed.fromSwiftCore,
    )
}

/**
 * Dual-lens cardiac geometry instrument panel (`Poincaré SD1/SD2` · `Annotated Median PQRST Beat`).
 * Isolated in its own leaf file so `GooseEcgViewerScreen` stays well below the 200-local ART budget.
 */
@Composable
internal fun GooseEcgDualLensPanel(
    model: EcgDualLensUiModel,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    var activeLensName by rememberSaveable { mutableStateOf(EcgViewerLens.POINCARE.name) }
    val activeLens = remember(activeLensName) {
        EcgViewerLens.entries.firstOrNull { it.name == activeLensName } ?: EcgViewerLens.POINCARE
    }

    val trailingText = if (activeLens == EcgViewerLens.POINCARE) {
        "${model.poincare.cleanBeatPairCount} PAIRS"
    } else {
        model.beatsSummaryText.uppercase(Locale.US)
    }

    GooseInstrumentPanel(
        title = "CARDIAC GEOMETRY & MORPHOLOGY",
        trailing = trailingText,
        trailingColor = tokens.contentTertiary,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EcgViewerLens.entries.forEach { lens ->
                val isSelected = lens == activeLens
                val bg = if (isSelected) tokens.surfaceDockActive else tokens.surfaceSlab
                val border = if (isSelected) tokens.borderDockActive else tokens.borderGridRule
                val textColor = if (isSelected) tokens.contentPrimary else tokens.contentSecondary
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(GooseShapes.Control)
                        .background(bg)
                        .border(0.5.dp, border, GooseShapes.Control)
                        .goosePressable(pressedScale = 0.97f, role = Role.Tab) {
                            activeLensName = lens.name
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = lens.label,
                        style = GooseType.TabularSmall.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = textColor,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        when (activeLens) {
            EcgViewerLens.POINCARE -> EcgPoincareLensBody(model = model)
            EcgViewerLens.MEDIAN_BEAT -> EcgMedianBeatLensBody(model = model)
        }
    }
}

@Composable
private fun EcgPoincareLensBody(model: EcgDualLensUiModel) {
    val tokens = GooseTheme.tokens
    val p = model.poincare

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseProvenanceChip(Provenance.HW)
        Text(
            text = "RR[n] × RR[n+1] · 300–1500 MS",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
    }

    Spacer(Modifier.height(10.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Square 300..1500 ms Poincaré scatter + SD1xSD2 covariance ellipse
        val scatterModifier = remember(p, tokens) {
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val minAxisMs = 300f
                    val maxAxisMs = 1500f
                    val spanMs = maxAxisMs - minAxisMs
                    val pad = 10.dp.toPx()
                    val plotW = (size.width - pad * 2f).coerceAtLeast(1f)
                    val plotH = (size.height - pad * 2f).coerceAtLeast(1f)

                    fun mapX(rrMs: Double): Float =
                        pad + ((rrMs.toFloat() - minAxisMs) / spanMs).coerceIn(0f, 1f) * plotW

                    fun mapY(rrMs: Double): Float =
                        pad + (1f - ((rrMs.toFloat() - minAxisMs) / spanMs).coerceIn(0f, 1f)) * plotH

                    val gridTicksMs = listOf(600.0, 900.0, 1200.0)
                    val gridXs = gridTicksMs.map(::mapX)
                    val gridYs = gridTicksMs.map(::mapY)

                    // Build 45-degree rotated SD1 x SD2 covariance ellipse in ms coordinates
                    val ellipsePath = if (p.rrIntervalsMs.size >= 3 && p.meanNnMs in 300.0..1500.0 &&
                        (p.sd1Ms > 1.0 || p.sd2Ms > 1.0)
                    ) {
                        val path = Path()
                        val steps = 48
                        val invSqrt2 = 0.70710678
                        val aSd2 = p.sd2Ms.coerceAtLeast(4.0)
                        val bSd1 = p.sd1Ms.coerceAtLeast(4.0)
                        for (k in 0..steps) {
                            val theta = 2.0 * PI * k.toDouble() / steps.toDouble()
                            val uIdent = aSd2 * cos(theta)
                            val vPerp = bSd1 * sin(theta)
                            val rrX = p.meanNnMs + (uIdent - vPerp) * invSqrt2
                            val rrY = p.meanNnMs + (uIdent + vPerp) * invSqrt2
                            val px = mapX(rrX)
                            val py = mapY(rrY)
                            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                        }
                        path.close()
                        path
                    } else null

                    val normalPts = ArrayList<Offset>()
                    val stepPts = ArrayList<Offset>()
                    for (pair in p.pairs) {
                        if (pair.kind == EcgPoincareAnalysis.PairKind.ARTIFACT) continue
                        val pt = Offset(mapX(pair.rrNMs), mapY(pair.rrNextMs))
                        if (pair.kind == EcgPoincareAnalysis.PairKind.NORMAL) {
                            normalPts.add(pt)
                        } else {
                            stepPts.add(pt)
                        }
                    }

                    val dashIdentity = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                    val hairline = 0.5.dp.toPx()
                    val ellipseStroke = Stroke(width = 1.dp.toPx())
                    val normalRadius = 2.6.dp.toPx()
                    val stepRadius = 3.4.dp.toPx()

                    onDrawBehind {
                        for (gx in gridXs) {
                            drawLine(tokens.borderHairline, Offset(gx, pad), Offset(gx, size.height - pad), hairline)
                        }
                        for (gy in gridYs) {
                            drawLine(tokens.borderHairline, Offset(pad, gy), Offset(size.width - pad, gy), hairline)
                        }
                        // 45-degree identity line (RR[n] == RR[n+1])
                        drawLine(
                            color = tokens.contentTertiary.copy(alpha = 0.65f),
                            start = Offset(pad, size.height - pad),
                            end = Offset(size.width - pad, pad),
                            strokeWidth = 0.85.dp.toPx(),
                            pathEffect = dashIdentity,
                        )
                        if (ellipsePath != null) {
                            drawPath(ellipsePath, color = tokens.chartBandOptimal)
                            drawPath(ellipsePath, color = tokens.signalLabActive.copy(alpha = 0.65f), style = ellipseStroke)
                        }
                        for (pt in normalPts) {
                            drawCircle(tokens.signalRecoveryHigh, normalRadius, pt)
                        }
                        for (pt in stepPts) {
                            drawCircle(tokens.chartHaloKnockout, stepRadius + 1.2.dp.toPx(), pt)
                            drawCircle(tokens.signalWarning, stepRadius, pt)
                        }
                    }
                }
        }

        Box(
            modifier = Modifier
                .widthIn(min = 148.dp, max = 176.dp)
                .weight(0.52f)
                .aspectRatio(1f)
                .clip(GooseShapes.Card)
                .background(tokens.surfaceSlab)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .semantics { contentDescription = "Poincare plot: ${model.stabilityDetail}" },
        ) {
            Spacer(modifier = scatterModifier)
        }

        Column(
            modifier = Modifier.weight(0.48f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PoincareMetricStatRow("SD1 (SHORT)", model.sd1Text)
            PoincareMetricStatRow("SD2 (LONG)", model.sd2Text)
            PoincareMetricStatRow("SD1 / SD2", model.ratioText)
            PoincareMetricStatRow("SDNN · RMSSD", "${model.sdnnText} · ${model.rmssdText}")
            if (p.ectopicOrPausePairCount > 0) {
                Text(
                    text = ">20% ΔR-R pairs: ${p.ectopicOrPausePairCount}",
                    style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    maxLines = 1,
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    GooseHairlineDivider(color = tokens.borderHairline)
    Spacer(Modifier.height(8.dp))
    Text(
        text = model.stabilityDetail,
        style = GooseType.Caption.copy(color = tokens.contentSecondary),
    )
}

@Composable
private fun PoincareMetricStatRow(label: String, value: String) {
    val tokens = GooseTheme.tokens
    Column {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EcgMedianBeatLensBody(model: EcgDualLensUiModel) {
    val tokens = GooseTheme.tokens

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseProvenanceChip(if (model.fromSwiftCore) Provenance.HW else Provenance.CAND)
        Text(
            text = if (model.fiducialMarkers.isNotEmpty()) "PEARSON R ≥ 0.80 · DELINEATED" else "MEDIAN TEMPLATE",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
    }

    Spacer(Modifier.height(10.dp))

    if (model.templateSamplesMv.size >= 2) {
        val templateModifier = remember(model.templateSamplesMv, model.fiducialMarkers, model.rPeakFraction, tokens) {
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val topPad = 14.dp.toPx()
                    val botPad = 8.dp.toPx()
                    val plotH = (h - topPad - botPad).coerceAtLeast(1f)
                    val vals = model.templateSamplesMv
                    val lo = vals.minOrNull() ?: -0.5f
                    val hi = vals.maxOrNull() ?: 1.0f
                    val span = (hi - lo).coerceAtLeast(0.05f)
                    val denom = (vals.size - 1).coerceAtLeast(1)

                    fun yFor(v: Float): Float = topPad + plotH * (0.92f - 0.84f * ((v - lo) / span))

                    val tracePath = Path()
                    vals.forEachIndexed { idx, v ->
                        val x = idx * w / denom
                        val y = yFor(v)
                        if (idx == 0) tracePath.moveTo(x, y) else tracePath.lineTo(x, y)
                    }

                    val zeroY = if (0f in lo..hi) yFor(0f) else topPad + plotH * 0.5f
                    val fidXs = model.fiducialMarkers.map { it.xFraction * w }
                    val rPeakX = model.rPeakFraction?.let { it * w }
                    val dashFid = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
                    val traceStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val hairline = 0.6.dp.toPx()

                    onDrawBehind {
                        drawLine(
                            color = tokens.borderHairline,
                            start = Offset(0f, zeroY),
                            end = Offset(w, zeroY),
                            strokeWidth = hairline,
                        )
                        if (rPeakX != null) {
                            drawLine(
                                color = tokens.borderGridRule,
                                start = Offset(rPeakX, 0f),
                                end = Offset(rPeakX, h),
                                strokeWidth = hairline,
                            )
                        }
                        for (fx in fidXs) {
                            drawLine(
                                color = tokens.signalLabActive.copy(alpha = 0.72f),
                                start = Offset(fx, 4.dp.toPx()),
                                end = Offset(fx, h - 4.dp.toPx()),
                                strokeWidth = 0.85.dp.toPx(),
                                pathEffect = dashFid,
                            )
                        }
                        drawPath(path = tracePath, color = tokens.contentPrimary, style = traceStroke)
                    }
                }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
                .clip(GooseShapes.Card)
                .background(tokens.surfaceSlab)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card),
        ) {
            Spacer(modifier = templateModifier)
            if (model.fiducialMarkers.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    model.fiducialMarkers.forEach { m ->
                        Text(
                            text = "${m.label} ${m.offsetMsText}",
                            style = GooseType.MonoCaption.copy(color = tokens.signalLabActive),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    } else {
        Text(
            text = "No complete beats for median template",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    }

    Spacer(Modifier.height(10.dp))

    // PR / QRS / QTcF interval pills
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        MedianIntervalCell("PR", model.prText, Modifier.weight(1f))
        MedianIntervalCell("QRS", model.qrsText, Modifier.weight(1f))
        MedianIntervalCell("QTcF", model.qtcText, Modifier.weight(1f))
        MedianIntervalCell("40 HZ ALIAS", model.aliasPowerText, Modifier.weight(1f))
    }
}

@Composable
private fun MedianIntervalCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
