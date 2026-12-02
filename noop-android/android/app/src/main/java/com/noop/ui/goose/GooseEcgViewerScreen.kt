package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.ComparedStrip
import com.noop.data.mg.compareClaspReading
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.BeatInterval
import com.noop.mgcore.EcgAgreement
import com.noop.mgcore.EcgAnalysis
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.mgcore.Provenance
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private const val ECG_SCRUB_AXIS_RATIO = 1.25f
private const val ECG_SCRUB_SLOP_FACTOR = 0.5f
private const val ECG_SUCCESSIVE_DELTA_RR_RATIO = 0.20

internal fun Double.ecgNumber(decimals: Int = 1) = String.format(Locale.ROOT, "%.${decimals}f", this)

internal fun ecgInstantaneousBpm(rrMs: Double?): Int? {
    if (rrMs == null || !rrMs.isFinite() || rrMs <= 0.0) return null
    return (60_000.0 / rrMs).roundToInt()
}

internal data class EcgViewportWindow(
    val windowSize: Int,
    val maxWindowStart: Int,
    val clampedStart: Int,
    val clampedSelected: Int,
)

internal fun ecgViewportWindow(
    sampleCount: Int,
    hz: Int,
    windowSeconds: Int,
    requestedStart: Int,
    requestedSelected: Int,
): EcgViewportWindow {
    val safeCount = sampleCount.coerceAtLeast(0)
    val safeHz = hz.coerceAtLeast(1)
    val safeSec = windowSeconds.coerceAtLeast(1)
    val windowSize = (safeHz * safeSec).coerceAtMost(safeCount)
    val maxStart = (safeCount - windowSize).coerceAtLeast(0)
    val start = requestedStart.coerceIn(0, maxStart)
    val selected = if (safeCount <= 0) 0 else requestedSelected.coerceIn(0, safeCount - 1)
    return EcgViewportWindow(
        windowSize = windowSize,
        maxWindowStart = maxStart,
        clampedStart = start,
        clampedSelected = selected,
    )
}

internal fun ecgWindowStartFromFraction(
    fraction: Float,
    sampleCount: Int,
    windowSize: Int,
): Int {
    if (!fraction.isFinite() || sampleCount <= windowSize || windowSize <= 0) return 0
    val maxStart = sampleCount - windowSize
    return (fraction.coerceIn(0f, 1f) * maxStart).roundToInt().coerceIn(0, maxStart)
}

internal fun ecgWindowStartCenteredAtFraction(
    fraction: Float,
    sampleCount: Int,
    windowSize: Int,
    isRtl: Boolean = false,
): Int {
    if (!fraction.isFinite() || sampleCount <= windowSize || windowSize <= 0) return 0
    val clamped = fraction.coerceIn(0f, 1f)
    val logicalFrac = if (isRtl) 1f - clamped else clamped
    val centerSample = logicalFrac * sampleCount.toFloat()
    val rawStart = (centerSample - windowSize * 0.5f).roundToInt()
    return rawStart.coerceIn(0, sampleCount - windowSize)
}

internal data class EcgTachogramBeat(
    val xFraction: Float,
    val yFraction: Float,
    val endMs: Double,
    val rrMs: Double,
    val deltaRrStepOver20Pct: Boolean,
    val connectedToPrevious: Boolean,
)

internal data class EcgDropoutSpan(
    val startFraction: Float,
    val endFraction: Float,
)

internal data class EcgTachogramModel(
    val beats: List<EcgTachogramBeat>,
    val dropouts: List<EcgDropoutSpan>,
    val minRrMs: Double,
    val maxRrMs: Double,
    val stepOver20Count: Int,
)

/**
 * Pure R-R beat-interval tachogram normalization over the full ECG strip (`0..30s`).
 * - Normalizes beat positions across `totalDurationMs = samples.size * 1000.0 / hz`.
 * - Extracts contiguous `null` dropout runs in [samples] for gap shading.
 * - Flags `>20%` successive `ΔRR` purely descriptively on adjacent beats (never clinical classification).
 */
internal fun buildEcgTachogramModel(
    intervals: List<BeatInterval>,
    samples: List<Int?>,
    hz: Int,
): EcgTachogramModel {
    val safeHz = hz.coerceAtLeast(1)
    val totalSamples = samples.size.coerceAtLeast(1)
    val totalDurationMs = (totalSamples.toDouble() * 1000.0) / safeHz.toDouble()

    // Extract contiguous dropout spans from raw sample nulls
    val dropouts = ArrayList<EcgDropoutSpan>()
    var runStart = -1
    for (i in samples.indices) {
        if (samples[i] == null) {
            if (runStart < 0) runStart = i
        } else if (runStart >= 0) {
            dropouts.add(
                EcgDropoutSpan(
                    startFraction = (runStart.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                    endFraction = (i.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                ),
            )
            runStart = -1
        }
    }
    if (runStart >= 0) {
        dropouts.add(
            EcgDropoutSpan(
                startFraction = (runStart.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f),
                endFraction = 1f,
            ),
        )
    }

    val validIntervals = intervals
        .filter { it.endMs.isFinite() && it.ms.isFinite() && it.endMs >= 0.0 && it.ms > 0.0 }
        .sortedBy { it.endMs }
    if (validIntervals.isEmpty()) {
        return EcgTachogramModel(
            beats = emptyList(),
            dropouts = dropouts,
            minRrMs = 400.0,
            maxRrMs = 1200.0,
            stepOver20Count = 0,
        )
    }

    val rawMin = validIntervals.minOf { it.ms }
    val rawMax = validIntervals.maxOf { it.ms }
    val minRr = max(250.0, rawMin - 50.0)
    val maxRr = max(minRr + 200.0, rawMax + 50.0)
    val span = (maxRr - minRr).coerceAtLeast(1.0)

    var stepCount = 0
    val beats = ArrayList<EcgTachogramBeat>(validIntervals.size)
    for (i in validIntervals.indices) {
        val cur = validIntervals[i]
        val prev = if (i > 0) validIntervals[i - 1] else null
        val curStartMs = cur.endMs - cur.ms
        val isAdjacent = prev != null && abs(curStartMs - prev.endMs) <= 25.0
        val stepOver20 = isAdjacent && prev != null && prev.ms > 0.0 &&
            (abs(cur.ms - prev.ms) / prev.ms) > ECG_SUCCESSIVE_DELTA_RR_RATIO
        if (stepOver20) stepCount++
        val xFrac = (cur.endMs / totalDurationMs).toFloat().coerceIn(0f, 1f)
        val yFrac = ((cur.ms - minRr) / span).toFloat().coerceIn(0f, 1f)
        beats.add(
            EcgTachogramBeat(
                xFraction = xFrac,
                yFraction = yFrac,
                endMs = cur.endMs,
                rrMs = cur.ms,
                deltaRrStepOver20Pct = stepOver20,
                connectedToPrevious = isAdjacent,
            ),
        )
    }

    return EcgTachogramModel(
        beats = beats,
        dropouts = dropouts,
        minRrMs = minRr,
        maxRrMs = maxRr,
        stepOver20Count = stepCount,
    )
}

internal fun computeTimelineWindowSpanPx(
    startFrac: Float,
    endFrac: Float,
    trackWidthPx: Float,
    isRtl: Boolean,
): Pair<Float, Float> {
    if (!trackWidthPx.isFinite() || trackWidthPx <= 0f) return 0f to 0f
    val safeStart = if (startFrac.isFinite()) startFrac.coerceIn(0f, 1f) else 0f
    val safeEnd = if (endFrac.isFinite()) endFrac.coerceIn(0f, 1f) else 0f
    val lo = minOf(safeStart, safeEnd)
    val hi = maxOf(safeStart, safeEnd)
    return if (!isRtl) {
        (lo * trackWidthPx).coerceIn(0f, trackWidthPx) to (hi * trackWidthPx).coerceIn(0f, trackWidthPx)
    } else {
        ((1f - hi) * trackWidthPx).coerceIn(0f, trackWidthPx) to ((1f - lo) * trackWidthPx).coerceIn(0f, trackWidthPx)
    }
}

internal fun ecgVisiblePeakFractions(
    peaksMs: List<Double>,
    windowStartSample: Int,
    windowSizeSamples: Int,
    hz: Int,
): List<Float> {
    if (peaksMs.isEmpty() || hz <= 0 || windowSizeSamples <= 1) return emptyList()
    val startMs = windowStartSample * 1000.0 / hz
    val spanMs = (windowSizeSamples - 1) * 1000.0 / hz
    if (spanMs <= 0.0) return emptyList()
    val endMs = startMs + spanMs
    val out = ArrayList<Float>()
    for (p in peaksMs) {
        if (p.isFinite() && p >= startMs && p <= endMs) {
            out.add(((p - startMs) / spanMs).toFloat().coerceIn(0f, 1f))
        }
    }
    return out
}

@Composable
internal fun GooseProvenanceChip(provenance: Provenance) {
    GooseProvenanceChip(label = provenance.name)
}

@Composable
internal fun GooseProvenanceChip(label: String) {
    Text(
        text = label,
        modifier = Modifier
            .border(1.dp, GooseTheme.tokens.borderGridRule, RoundedCornerShape(3.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp),
        style = GooseType.MonoCaption,
        color = GooseTheme.tokens.contentSecondary,
    )
}

internal data class EcgSampleRun(
    val startSample: Int,
    val endSample: Int,
)

internal fun computeEcgAmplitudeBounds(samples: List<Int?>): Pair<Int, Int> {
    var minV = Int.MAX_VALUE
    var maxV = Int.MIN_VALUE
    var found = false
    for (i in samples.indices) {
        val v = samples[i] ?: continue
        if (v < minV) minV = v
        if (v > maxV) maxV = v
        found = true
    }
    return if (found) minV to maxV else 0 to 1
}

internal fun mapEcgSampleYFraction(sample: Int, bounds: Pair<Int, Int>): Float {
    val lo = bounds.first.toFloat()
    val span = (bounds.second.toFloat() - lo).coerceAtLeast(1f)
    return 0.94f - 0.88f * ((sample.toFloat() - lo) / span)
}

internal fun partitionEcgSampleRuns(
    samples: List<Int?>,
    maxChunkSamples: Int = 400,
): Pair<List<EcgSampleRun>, List<Int>> {
    if (samples.isEmpty()) return emptyList<EcgSampleRun>() to emptyList()
    val chunkCap = maxChunkSamples.coerceAtLeast(2)
    val runs = ArrayList<EcgSampleRun>()
    val isolatedIndices = ArrayList<Int>()
    var runStart = -1
    var runCount = 0

    fun flushRun(lastIdx: Int) {
        if (runStart >= 0 && runCount >= 2) {
            var segStart = runStart
            while (segStart < lastIdx) {
                val segEnd = minOf(lastIdx, segStart + chunkCap - 1)
                if (segEnd > segStart) {
                    runs.add(EcgSampleRun(segStart, segEnd))
                }
                segStart = segEnd
            }
        }
        runStart = -1
        runCount = 0
    }

    for (i in samples.indices) {
        val v = samples[i]
        if (v == null) {
            flushRun(i - 1)
        } else {
            if (runStart < 0) {
                runStart = i
                runCount = 1
            } else {
                runCount++
            }
            val prevNull = i == 0 || samples[i - 1] == null
            val nextNull = i == samples.lastIndex || samples[i + 1] == null
            if (prevNull && nextNull) isolatedIndices.add(i)
        }
    }
    flushRun(samples.lastIndex)
    return runs to isolatedIndices
}

private class CachedEcgSegment(
    val path: Path,
    val startSample: Int,
    val endSample: Int,
)

@Composable
internal fun GooseRawTrace(
    samples: List<Int?>,
    modifier: Modifier,
    cursor: Int? = null,
    peakFractions: List<Float> = emptyList(),
    boundsOverride: Pair<Int, Int>? = null,
    windowSizeSamples: Int = samples.size,
    windowStartProvider: (() -> Int)? = null,
    cursorProvider: (() -> Int?)? = null,
    peaksMs: List<Double> = emptyList(),
    sampleRateHz: Int = 100,
) {
    val tokens = GooseTheme.tokens
    val ink = tokens.contentPrimary
    val majorRule = tokens.borderGridRule
    val minorRule = tokens.borderHairline
    val baselineRule = tokens.contentSecondary.copy(alpha = 0.42f)
    val peakColor = tokens.signalLabActive
    val crosshairColor = tokens.chartCrosshair
    val haloColor = tokens.chartHaloKnockout

    val bounds = boundsOverride ?: remember(samples) { computeEcgAmplitudeBounds(samples) }
    val winLen = windowSizeSamples.coerceIn(1, samples.size.coerceAtLeast(1))
    val maxStart = (samples.size - winLen).coerceAtLeast(0)
    val hasPeaks = peaksMs.isNotEmpty() || peakFractions.isNotEmpty()
    val safeHz = sampleRateHz.coerceAtLeast(1)

    // Layer 1: Static graticule, zero-baseline hairline, R-peak top ticks, and chunked gap-aware ECG trace.
    // Keyed strictly on static strip inputs so 60-120fps tachogram pan & cursor scrub NEVER invalidate drawWithCache.
    val plotModifier = remember(
        samples,
        bounds,
        winLen,
        peakFractions,
        peaksMs,
        safeHz,
        hasPeaks,
        ink,
        majorRule,
        minorRule,
        baselineRule,
        peakColor,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val topPad = if (hasPeaks) 10.dp.toPx() else 4.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(1f)
                val lo = bounds.first.toFloat()
                val hi = bounds.second.toFloat()
                val denom = (winLen - 1).coerceAtLeast(1)
                val stepPx = w / denom.toFloat()

                fun yForSample(v: Int): Float = topPad + plotH * mapEcgSampleYFraction(v, bounds)

                val (sampleRuns, isolatedIndices) = partitionEcgSampleRuns(samples, maxChunkSamples = winLen)
                val segments = ArrayList<CachedEcgSegment>(sampleRuns.size)
                for (run in sampleRuns) {
                    val p = Path()
                    for (idx in run.startSample..run.endSample) {
                        val v = samples[idx] ?: continue
                        val x = idx * stepPx
                        val y = yForSample(v)
                        if (idx == run.startSample) p.moveTo(x, y) else p.lineTo(x, y)
                    }
                    segments.add(CachedEcgSegment(p, run.startSample, run.endSample))
                }
                val isolatedDots = ArrayList<Pair<Int, Offset>>(isolatedIndices.size)
                for (idx in isolatedIndices) {
                    val v = samples[idx] ?: continue
                    isolatedDots.add(idx to Offset(idx * stepPx, yForSample(v)))
                }

                val peakSamplePositions = if (peaksMs.isNotEmpty()) {
                    FloatArray(peaksMs.size) { idx ->
                        val p = peaksMs[idx]
                        if (p.isFinite()) ((p * safeHz.toDouble()) / 1000.0).toFloat() else Float.NaN
                    }
                } else {
                    FloatArray(peakFractions.size) { idx ->
                        peakFractions[idx].coerceIn(0f, 1f) * denom.toFloat()
                    }
                }

                val zeroY = if (0f in lo..hi) yForSample(0) else null
                val minorStroke = 0.5.dp.toPx()
                val majorStroke = 0.75.dp.toPx()
                val traceStroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotRadius = 1.5.dp.toPx()
                val tickTop = 1.5.dp.toPx()
                val tickLen = 5.5.dp.toPx()
                val tickWidth = 1.5.dp.toPx()
                val baselineDash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))

                onDrawBehind {
                    // Minor ECG graticule subdivisions (16 x 8)
                    for (i in 1 until 16) {
                        if (i % 2 != 0) {
                            val x = w * i / 16f
                            drawLine(minorRule, Offset(x, 0f), Offset(x, h), minorStroke)
                        }
                    }
                    for (i in 1 until 8) {
                        if (i % 2 != 0) {
                            val y = h * i / 8f
                            drawLine(minorRule, Offset(0f, y), Offset(w, y), minorStroke)
                        }
                    }
                    // Major ECG graticule rules (8 x 4)
                    for (i in 0..8) {
                        val x = w * i / 8f
                        drawLine(majorRule, Offset(x, 0f), Offset(x, h), majorStroke)
                    }
                    for (i in 0..4) {
                        val y = h * i / 4f
                        drawLine(majorRule, Offset(0f, y), Offset(w, y), majorStroke)
                    }
                    // Zero-baseline hairline
                    if (zeroY != null) {
                        drawLine(
                            color = baselineRule,
                            start = Offset(0f, zeroY),
                            end = Offset(w, zeroY),
                            strokeWidth = majorStroke,
                            pathEffect = baselineDash,
                        )
                    }

                    val curStart = windowStartProvider?.invoke()?.coerceIn(0, maxStart) ?: 0
                    val curEnd = curStart + winLen - 1
                    val shiftX = curStart * stepPx

                    clipRect(0f, 0f, w, h) {
                        withTransform({ translate(left = -shiftX) }) {
                            // Detected R-peak tick markers inside active viewport
                            for (pos in peakSamplePositions) {
                                if (pos.isFinite() && pos >= curStart.toFloat() && pos <= curEnd.toFloat()) {
                                    val px = pos * stepPx
                                    drawLine(peakColor, Offset(px, tickTop), Offset(px, tickTop + tickLen), tickWidth)
                                }
                            }
                            // Only draw cached waveform chunks intersecting [curStart, curEnd]
                            for (seg in segments) {
                                if (seg.endSample >= curStart && seg.startSample <= curEnd) {
                                    drawPath(path = seg.path, color = ink, style = traceStroke)
                                }
                            }
                            for ((sampleIdx, pt) in isolatedDots) {
                                if (sampleIdx in curStart..curEnd) {
                                    drawCircle(ink, dotRadius, pt)
                                }
                            }
                        }
                    }
                }
            }
    }

    Box(modifier = modifier) {
        Spacer(modifier = plotModifier)
        // Layer 2: Moving active cursor hairline + knockout-halo dot (draw-phase only)
        if (samples.isNotEmpty() && (cursorProvider != null || cursor != null)) {
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val curStart = windowStartProvider?.invoke()?.coerceIn(0, maxStart) ?: 0
                        val rawGlobal = cursorProvider?.invoke() ?: cursor?.let { curStart + it } ?: return@drawBehind
                        val globalIdx = rawGlobal.coerceIn(0, samples.lastIndex)
                        val localIdx = (globalIdx - curStart).coerceIn(0, winLen - 1)
                        val denom = (winLen - 1).coerceAtLeast(1)
                        val x = localIdx * size.width / denom
                        val topPad = if (hasPeaks) 10.dp.toPx() else 4.dp.toPx()
                        val botPad = 4.dp.toPx()
                        val plotH = (size.height - topPad - botPad).coerceAtLeast(1f)
                        drawLine(crosshairColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                        samples.getOrNull(globalIdx)?.let { v ->
                            val y = topPad + plotH * mapEcgSampleYFraction(v, bounds)
                            val center = Offset(x, y)
                            drawCircle(haloColor, 5.dp.toPx(), center)
                            drawCircle(ink, 3.dp.toPx(), center)
                        }
                    },
            )
        }
    }
}

private data class ViewerStrip(
    val buffer: EcgBuffer,
    val analysis: EcgAnalysis,
    val comparison: ComparedStrip?,
    val dualLens: EcgDualLensUiModel,
)

@Composable
internal fun GooseEcgViewerScreen(
    reading: CoreEcg.Reading,
    archive: ClaspEcgArchive,
    onBack: () -> Unit,
    contextTags: List<String> = emptyList(),
) {
    val tokens = GooseTheme.tokens
    val viewConfig = LocalViewConfiguration.current
    val revision by archive.deletions.collectAsStateWithLifecycle()
    var strip by remember(reading.id, revision) { mutableStateOf<ViewerStrip?>(null) }
    var loaded by remember(reading.id, revision) { mutableStateOf(false) }
    var selected by remember(reading.id) { mutableIntStateOf(0) }
    var windowStart by remember(reading.id) { mutableIntStateOf(0) }
    LaunchedEffect(reading.id, revision) {
        strip = archive.withReading(reading.id) {
            val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, it.samples)
            val analysis = EcgSignalAnalysis.analyze(buffer)
            val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(it.samples, 100, analysis.peaks)
            val parsed = CoreEcgAnalysisParser.parse(it, 100, analysis, poincare)
            val dualLens = buildEcgDualLensUiModel(parsed, poincare, analysis.mainsFraction, 100)
            val comparison = compareClaspReading(reading.id, analysis, it.samples.size / 100.0, archive.index)
            ViewerStrip(buffer, analysis, comparison, dualLens)
        }
        loaded = true
    }

    Column(Modifier.fillMaxSize().background(tokens.surfaceInstrument)) {
        GooseSubpageHeader(
            title = EcgHonestyContract.CHANNEL,
            subtitle = if (strip == null) "" else EcgHonestyContract.result(reading.resultCode),
            onBack = onBack,
        )
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            val s = strip
            if (s == null) {
                Text(
                    text = if (loaded) "Strip unavailable" else "Opening strip",
                    modifier = Modifier.padding(16.dp),
                    style = GooseType.Caption,
                )
            } else {
                val samples = s.buffer.samples
                val stripBounds = remember(samples) { computeEcgAmplitudeBounds(samples) }
                val viewport = ecgViewportWindow(
                    sampleCount = samples.size,
                    hz = s.buffer.hz,
                    windowSeconds = 4,
                    requestedStart = windowStart,
                    requestedSelected = selected,
                )
                val viewportState = rememberUpdatedState(viewport)
                val tachogramModel = remember(s.analysis.intervals, samples, s.buffer.hz) {
                    buildEcgTachogramModel(s.analysis.intervals, samples, s.buffer.hz)
                }
                val ms = viewport.clampedSelected * 1000.0 / s.buffer.hz
                val rr = s.analysis.intervals.firstOrNull { ms > it.endMs - it.ms && ms <= it.endMs }
                val bpm = ecgInstantaneousBpm(rr?.ms)

                GooseInstrumentPanel("Waveform", "${s.buffer.hz} Hz") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GooseProvenanceChip(Provenance.HW)
                        Text(
                            text = "${s.analysis.peaks.size} R-PEAKS · ${(samples.size.toDouble() / s.buffer.hz).ecgNumber(1)} S",
                            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    // 3-cell mono readout strip above the waveform
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .clip(RoundedCornerShape(6.dp))
                            .background(tokens.surfaceSlab)
                            .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp)),
                    ) {
                        ViewerReadoutCell(
                            label = "TIME S",
                            value = "${(ms / 1000.0).ecgNumber(2)} s",
                            sub = "Sample #${viewport.clampedSelected}",
                            modifier = Modifier.weight(1f),
                        )
                        Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                        ViewerReadoutCell(
                            label = "AMPLITUDE",
                            value = samples.getOrNull(viewport.clampedSelected)?.toString() ?: "—",
                            sub = "counts · ${EcgHonestyContract.AMPLITUDE}",
                            modifier = Modifier.weight(1f),
                        )
                        Box(Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderHairline))
                        ViewerReadoutCell(
                            label = "R–R MS",
                            value = rr?.ms?.let { "${it.ecgNumber()} ms" } ?: "—",
                            sub = bpm?.let { "$it bpm" } ?: "—",
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    // Framed oscilloscope well
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(168.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(tokens.surfaceInstrument)
                            .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp)),
                    ) {
                        GooseRawTrace(
                            samples = samples,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(samples.size, viewport.windowSize) {
                                    if (samples.isEmpty() || viewport.windowSize <= 0 || size.width <= 0) return@pointerInput
                                    val slop = viewConfig.touchSlop
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        fun updateSelection(x: Float) {
                                            val activeVp = viewportState.value
                                            val lastInWin = (activeVp.windowSize - 1).coerceAtLeast(0)
                                            val frac = (x / size.width.toFloat()).coerceIn(0f, 1f)
                                            selected = (activeVp.clampedStart + (frac * lastInWin).roundToInt())
                                                .coerceIn(0, samples.lastIndex)
                                        }
                                        var engaged = false
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Main)
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                                ?: event.changes.firstOrNull()
                                                ?: break
                                            if (!change.pressed) {
                                                val dx = abs(change.position.x - down.position.x)
                                                val dy = abs(change.position.y - down.position.y)
                                                if (engaged || (dx < slop && dy < slop)) {
                                                    updateSelection(change.position.x)
                                                }
                                                break
                                            }
                                            val dx = abs(change.position.x - down.position.x)
                                            val dy = abs(change.position.y - down.position.y)
                                            if (!engaged) {
                                                if (dy > slop * ECG_SCRUB_SLOP_FACTOR && dy > dx * ECG_SCRUB_AXIS_RATIO) {
                                                    break
                                                }
                                                if (dx > slop * ECG_SCRUB_SLOP_FACTOR && dx >= dy * ECG_SCRUB_AXIS_RATIO) {
                                                    engaged = true
                                                }
                                            }
                                            if (engaged) {
                                                change.consume()
                                                updateSelection(change.position.x)
                                            }
                                        }
                                    }
                                },
                            boundsOverride = stripBounds,
                            windowSizeSamples = viewport.windowSize,
                            windowStartProvider = { viewportState.value.clampedStart },
                            cursorProvider = { viewportState.value.clampedSelected },
                            peaksMs = s.analysis.peaks,
                            sampleRateHz = s.buffer.hz,
                        )
                    }

                    if (viewport.windowSize < samples.size) {
                        Spacer(Modifier.height(10.dp))
                        GooseEcgTachogramScrubber(
                            model = tachogramModel,
                            windowStart = viewport.clampedStart,
                            windowSize = viewport.windowSize,
                            totalSamples = samples.size,
                            hz = s.buffer.hz,
                            onWindowStartChange = { nextStart ->
                                val offset = (selected - windowStart).coerceIn(0, (viewport.windowSize - 1).coerceAtLeast(0))
                                windowStart = nextStart
                                selected = (nextStart + offset).coerceIn(0, (samples.size - 1).coerceAtLeast(0))
                            },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                GooseEcgDualLensPanel(model = s.dualLens)

                Spacer(Modifier.height(10.dp))

                GooseInstrumentPanel(EcgAgreement.LABEL, "OPTICAL × ECG") {
                    GooseProvenanceChip(Provenance.EXP)
                    Spacer(Modifier.height(8.dp))
                    val a = s.comparison
                    Text(
                        text = "Unmatched beats  ${a?.reading?.unmatchedRate?.let { (it * 100).ecgNumber() + "%" } ?: "—"}",
                        style = GooseType.MonoValue,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (a == null) "Agreement unavailable" else "Matched ${a.reading.matched} · optical time bins 1 s",
                        style = GooseType.MonoCaption,
                    )
                    Spacer(Modifier.height(4.dp))
                    val pool = a?.pool
                    Text(
                        text = if (pool?.standardErrorMs != null) {
                            "RMSSD difference  ${pool.meanDifferenceMs!!.ecgNumber()} ± ${pool.standardErrorMs!!.ecgNumber()} ms (SE, n=${pool.n})"
                        } else {
                            "Paired readings  ${pool?.n ?: 0} / 10"
                        },
                        style = GooseType.Caption,
                    )
                }

                Spacer(Modifier.height(10.dp))
                GooseEcgExportActions(reading.id, archive, contextTags = contextTags)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ViewerReadoutCell(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(fontSize = 13.sp, color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = sub,
            style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GooseEcgTachogramScrubber(
    model: EcgTachogramModel,
    windowStart: Int,
    windowSize: Int,
    totalSamples: Int,
    hz: Int,
    onWindowStartChange: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val viewConfig = LocalViewConfiguration.current
    val layoutDir = LocalLayoutDirection.current
    val isRtl = layoutDir == LayoutDirection.Rtl
    val safeHz = hz.coerceAtLeast(1)
    val latestOnWindowStartChange by rememberUpdatedState(onWindowStartChange)

    // Layer 1: Static 30s R-R beat-interval tachogram, dropout gap shading & descriptive >20% ΔRR ticks.
    // Memoized strictly on static inputs only so viewport scrub updates NEVER invalidate drawWithCache.
    val tachogramStaticModifier = remember(model, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val topPad = 7.dp.toPx()
                val botPad = 5.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(1f)
                val midY = topPad + plotH * 0.5f
                val hairline = 0.5.dp.toPx()
                val beatStroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotR = 1.75.dp.toPx()
                val stepDotR = 2.25.dp.toPx()
                val tickTop = 1.dp.toPx()
                val tickBot = 5.dp.toPx()
                val tickW = 1.5.dp.toPx()

                val dropoutRects = model.dropouts.mapNotNull { d ->
                    val x1 = d.startFraction * w
                    val x2 = d.endFraction * w
                    if (x2 > x1) x1 to max(x2 - x1, 2.dp.toPx()) else null
                }

                val paths = ArrayList<Path>()
                var curPath: Path? = null
                var curCount = 0
                val beatPts = ArrayList<Pair<Offset, Boolean>>(model.beats.size)
                for (b in model.beats) {
                    val x = b.xFraction * w
                    val y = topPad + plotH * (1f - b.yFraction)
                    beatPts.add(Offset(x, y) to b.deltaRrStepOver20Pct)
                    if (!b.connectedToPrevious || curPath == null) {
                        if (curPath != null && curCount >= 2) paths.add(curPath)
                        curPath = Path().apply { moveTo(x, y) }
                        curCount = 1
                    } else {
                        curPath.lineTo(x, y)
                        curCount++
                    }
                }
                if (curPath != null && curCount >= 2) paths.add(curPath)

                onDrawBehind {
                    drawLine(tokens.borderHairline, Offset(0f, midY), Offset(w, midY), hairline)
                    for ((dx, dw) in dropoutRects) {
                        drawRect(tokens.chartGapOffWrist, Offset(dx, 0f), Size(dw, h))
                    }
                    for (p in paths) {
                        drawPath(p, color = tokens.signalLabActive.copy(alpha = 0.72f), style = beatStroke)
                    }
                    for ((pt, over20) in beatPts) {
                        if (over20) {
                            drawLine(tokens.signalWarning, Offset(pt.x, tickTop), Offset(pt.x, tickBot), tickW)
                            drawCircle(tokens.signalWarning, radius = stepDotR, center = pt)
                        } else {
                            drawCircle(tokens.contentSecondary, radius = dotR, center = pt)
                        }
                    }
                }
            }
    }

    val winStartSec = windowStart.toDouble() / safeHz
    val winEndSec = (windowStart + windowSize).toDouble() / safeHz
    val totalSec = totalSamples.toDouble() / safeHz

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "R–R TACHOGRAM · ${model.beats.size} INTERVALS",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
            if (model.stepOver20Count > 0) {
                Text(
                    text = "${model.stepOver20Count} ΔRR >20%",
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics {
                    contentDescription = "30 second R-R tachogram window ${winStartSec.ecgNumber(1)} to ${winEndSec.ecgNumber(1)} seconds"
                }
                .pointerInput(totalSamples, windowSize, isRtl) {
                    if (totalSamples <= windowSize || size.width <= 0) return@pointerInput
                    val slop = viewConfig.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        fun jumpTo(x: Float) {
                            val frac = (x / size.width.toFloat()).coerceIn(0f, 1f)
                            latestOnWindowStartChange(
                                ecgWindowStartCenteredAtFraction(frac, totalSamples, windowSize, isRtl),
                            )
                        }
                        var engaged = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) {
                                val dx = abs(change.position.x - down.position.x)
                                val dy = abs(change.position.y - down.position.y)
                                if (engaged || (dx < slop && dy < slop)) {
                                    jumpTo(change.position.x)
                                }
                                break
                            }
                            val dx = abs(change.position.x - down.position.x)
                            val dy = abs(change.position.y - down.position.y)
                            if (!engaged) {
                                if (dy > slop * ECG_SCRUB_SLOP_FACTOR && dy > dx * ECG_SCRUB_AXIS_RATIO) {
                                    break
                                }
                                if (dx > slop * ECG_SCRUB_SLOP_FACTOR && dx >= dy * ECG_SCRUB_AXIS_RATIO) {
                                    engaged = true
                                }
                            }
                            if (engaged) {
                                change.consume()
                                jumpTo(change.position.x)
                            }
                        }
                    }
                }
                .padding(vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control),
            ) {
                Spacer(modifier = tachogramStaticModifier)
                // Layer 2: Moving 4s viewport frame (draw-phase only)
                Spacer(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (totalSamples <= windowSize || size.width <= 0f) return@drawBehind
                            val startFrac = (windowStart.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f)
                            val endFrac = ((windowStart + windowSize).toFloat() / totalSamples.toFloat()).coerceIn(startFrac, 1f)
                            val (left, right) = computeTimelineWindowSpanPx(
                                startFrac = startFrac,
                                endFrac = endFrac,
                                trackWidthPx = size.width,
                                isRtl = layoutDirection == LayoutDirection.Rtl,
                            )
                            val minW = 18.dp.toPx()
                            val rawW = (right - left).coerceAtLeast(minW)
                            val clampedLeft = left.coerceIn(0f, (size.width - rawW).coerceAtLeast(0f))
                            val radius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                            drawRoundRect(
                                color = tokens.surfaceElevated.copy(alpha = 0.28f),
                                topLeft = Offset(clampedLeft, 1.dp.toPx()),
                                size = Size(rawW, (size.height - 2.dp.toPx()).coerceAtLeast(1f)),
                                cornerRadius = radius,
                            )
                            drawRoundRect(
                                color = tokens.contentPrimary.copy(alpha = 0.85f),
                                topLeft = Offset(clampedLeft, 1.dp.toPx()),
                                size = Size(rawW, (size.height - 2.dp.toPx()).coerceAtLeast(1f)),
                                cornerRadius = radius,
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        },
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("0.0 s", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
            Text(
                text = "${winStartSec.ecgNumber(1)}–${winEndSec.ecgNumber(1)} s",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
            Text(
                text = "${totalSec.ecgNumber(1)} s",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}
