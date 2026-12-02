package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.unit.dp
import com.noop.analytics.WorkoutTrim
import com.noop.ui.HapticPrefs
import java.time.ZoneId
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Zone-banded 2-layer scrubbable Workout HR Curve with HRR-60s marker/bracket, trim shading,
 * and zone-row highlight (`2.5`, `C13`).
 * - Layer 1: `remember(staticInputsOnly) { Modifier.fillMaxSize().drawWithCache { ... } }`
 * - Layer 2: draw-phase-only `Modifier.fillMaxSize().drawBehind { ... }` crosshair & halo.
 */
@Composable
fun GooseWorkoutHrChart(
    datasetKey: DatasetKey,
    samples: List<TimedDatum>,
    workoutStartTs: Long,
    workoutEndTs: Long,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    grainTag: String,
    peakHeldBpm: Int?,
    trim: WorkoutTrim.Result?,
    hrrGeometry: GooseWorkoutHrMath.HrrMarkerGeometry,
    highlightedZone: Int?,
    zone: ZoneId = ZoneId.systemDefault(),
    doseTickEpochs: List<Long> = emptyList(),
    onScrubTimestampChanged: ((Long?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    val zoneBands = remember(zoneModel) { GooseWorkoutHrMath.zoneBands(zoneModel) }
    val prepared = remember(datasetKey, samples, hrrGeometry.viewport, zoneModel.maxHr) {
        val gapPolicy = GapPolicy(
            maxJoinGapS = GooseTelemetryMath.OFF_WRIST_GAP_SEC,
            snapToleranceS = 300L,
        )
        PreparedTimedSeries.prepare(
            window = hrrGeometry.viewport,
            rawSamples = samples,
            gapPolicy = gapPolicy,
            domainPolicy = DomainPolicy(
                minPadding = 6.0,
                paddingFraction = 0.06,
                legalBounds = 40.0 to (zoneModel.maxHr * 1.15).coerceAtLeast(180.0),
            ),
        )
    }

    val domain = remember(prepared.domain, zoneBands) {
        val lo = minOf(prepared.domain?.low ?: zoneBands.first().lowBpm, zoneBands.first().lowBpm - 6.0)
        val hi = maxOf(prepared.domain?.high ?: zoneBands.last().highBpm, zoneBands[4].lowBpm + 16.0)
        YAxisDomain(lo, maxOf(lo + 20.0, hi))
    }

    val scrubHolder = rememberGooseScrubState(datasetKey)
    var inspectHrr by remember(datasetKey) { mutableStateOf(false) }

    LaunchedEffect(datasetKey) {
        scrubHolder.syncKey(datasetKey, prepared)
        inspectHrr = false
    }

    BackHandler(enabled = scrubHolder.state.isPinned || inspectHrr) {
        scrubHolder.dismiss()
        inspectHrr = false
    }

    val rightGutterPx = with(density) { 28.dp.toPx() }
    val plotGapPx = with(density) { 6.dp.toPx() }
    var totalWidthPx by remember { mutableStateOf(0f) }
    val plotX = remember(totalWidthPx, rightGutterPx, plotGapPx) {
        val right = (totalWidthPx - rightGutterPx - plotGapPx).coerceAtLeast(1f)
        if (totalWidthPx > rightGutterPx + plotGapPx) PlotX(0.0, right.toDouble()) else PlotX(0.0, 0.0)
    }

    val activeHit = scrubHolder.state.activeHit
    val activeSample = activeHit as? ChartHit.TimeSample
    val activeTimestampSec: Long? = when (activeHit) {
        is ChartHit.TimeSample -> activeHit.sampleS
        is ChartHit.Gap -> (activeHit.position as? DomainPosition.EpochOffset)?.instantS
        else -> null
    }
    LaunchedEffect(activeTimestampSec) {
        onScrubTimestampChanged?.invoke(activeTimestampSec)
    }

    val stats = remember(prepared.validSamples) {
        GooseChartMath.rangeStats(prepared.validSamples.map { it.state.numericValue })
    }

    val activeHud: ScrubReadout? = when {
        inspectHrr && !scrubHolder.state.isDragging -> ScrubReadout(
            primaryLabel = "HRR 60 S · RECOVERY",
            contextLabel = hrrGeometry.statusLabel,
            valueText = hrrGeometry.measuredDropBpm?.let { GooseLogic.formatHrr60(-it) ?: "—" } ?: "—",
            deltaOrTag = hrrGeometry.refusalTag ?: "MEASURED",
            isGapOrMissing = !hrrGeometry.isMeasured,
            isWarning = !hrrGeometry.isMeasured,
        )
        activeSample != null -> {
            val bpm = activeSample.state.numericValue
            val elapsed = GooseWorkoutHrMath.formatElapsed(activeSample.sampleS - workoutStartTs)
            val clock = GooseChartTimeMath.formatClockTime(activeSample.sampleS, zone, includeSeconds = true)
            val zoneTag = bpm?.let { GooseWorkoutHrMath.intensityTag(it, zoneModel) } ?: "—"
            ScrubReadout(
                primaryLabel = "$elapsed · $clock",
                contextLabel = "$zoneTag · $grainTag",
                valueText = bpm?.let { "${it.roundToInt()} bpm" } ?: "—",
                deltaOrTag = if (activeSample.sampleS > workoutEndTs) "POST-STOP" else null,
                isGapOrMissing = bpm == null,
            )
        }
        activeHit is ChartHit.Gap -> {
            val ts = (activeHit.position as? DomainPosition.EpochOffset)?.instantS ?: workoutStartTs
            val clock = GooseChartTimeMath.formatClockTime(ts, zone, includeSeconds = true)
            ScrubReadout(
                primaryLabel = "${GooseWorkoutHrMath.formatElapsed(ts - workoutStartTs)} · $clock",
                contextLabel = grainTag,
                valueText = "—",
                deltaOrTag = "NO DATA",
                isGapOrMissing = true,
            )
        }
        else -> null
    }

    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoLabel.copy(color = tokens.contentTertiary)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        GooseChartHudHeader(
            kicker = "HEART RATE ZONES",
            kickerColor = tokens.signalStrain,
            title = grainTag,
            restValue = stats?.avg?.let { "${it.roundToInt()} bpm" } ?: "—",
            restTag = "AVG",
            restLegend = if (hrrGeometry.isMeasured) hrrGeometry.statusLabel else hrrGeometry.refusalTag,
            activeReadout = activeHud,
            isPinned = scrubHolder.state.isPinned || inspectHrr,
            supportsNudge = true,
            onNudgePrev = {
                inspectHrr = false
                scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), prepared, plotX, 8.0)
            },
            onNudgeNext = {
                inspectHrr = false
                scrubHolder.dispatch(ScrubEvent.SelectNext(datasetKey), prepared, plotX, 8.0)
            },
            onClearPin = {
                scrubHolder.dismiss()
                inspectHrr = false
            },
        )

        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(184.dp)
                .onSizeChanged { totalWidthPx = it.width.toFloat() }
                .semantics(mergeDescendants = true) {
                    contentDescription = activeHud?.let { "${it.primaryLabel}, ${it.valueText}, ${it.contextLabel}" }
                        ?: "Workout heart rate trace, average ${stats?.avg?.roundToInt() ?: 0} bpm"
                    customActions = listOf(
                        CustomAccessibilityAction("Previous point") {
                            scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), prepared, plotX, 8.0)
                            true
                        },
                        CustomAccessibilityAction("Next point") {
                            scrubHolder.dispatch(ScrubEvent.SelectNext(datasetKey), prepared, plotX, 8.0)
                            true
                        },
                    )
                }
                .gooseScrubGesture(
                    datasetKey = datasetKey,
                    scrubHolder = scrubHolder,
                    prepared = prepared,
                    plotXProvider = { plotX },
                    preservePinOnDragRelease = true,
                    onSelectionChanged = { prev, next, isPin ->
                        inspectHrr = false
                        val prevZ = (prev as? ChartHit.TimeSample)?.state?.numericValue?.let {
                            GooseWorkoutHrMath.zoneForBpm(it, zoneModel)
                        }
                        val nextZ = (next as? ChartHit.TimeSample)?.state?.numericValue?.let {
                            GooseWorkoutHrMath.zoneForBpm(it, zoneModel)
                        }
                        val kind = HapticTickPolicy.decide(
                            prevIndex = (prev as? ChartHit.TimeSample)?.canonicalIndex,
                            nextIndex = (next as? ChartHit.TimeSample)?.canonicalIndex,
                            totalCount = prepared.canonicalCount,
                            isGap = next?.isGap ?: true,
                            isPinEvent = isPin,
                            meaningfulTransition = prevZ != nextZ,
                            nowMs = System.currentTimeMillis(),
                            lastTickMs = scrubHolder.lastHapticMs,
                            hapticsEnabled = hapticsEnabled,
                        )
                        when (kind) {
                            ChartHapticKind.TICK -> {
                                scrubHolder.lastHapticMs = System.currentTimeMillis()
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            ChartHapticKind.FIRM -> {
                                scrubHolder.lastHapticMs = System.currentTimeMillis()
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            ChartHapticKind.NONE -> Unit
                        }
                    },
                )
                .padding(vertical = 12.dp),
        ) {
            WorkoutHrStaticLayer(
                prepared = prepared,
                domain = domain,
                zoneBands = zoneBands,
                highlightedZone = highlightedZone,
                trim = trim,
                workoutEndTs = workoutEndTs,
                hrrGeometry = hrrGeometry,
                doseTickEpochs = doseTickEpochs,
                rightGutterPx = rightGutterPx,
                plotGapPx = plotGapPx,
                tokens = tokens,
                yLabelStyle = yLabelStyle,
                textMeasurer = textMeasurer,
            )
            WorkoutHrCrosshairOverlay(
                scrubHolder = scrubHolder,
                domain = domain,
                zoneModel = zoneModel,
                viewport = hrrGeometry.viewport,
                rightGutterPx = rightGutterPx,
                plotGapPx = plotGapPx,
                tokens = tokens,
            )
        }

        // HRR-60s interactive inspector strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .goosePressable(pressedScale = 0.985f, role = Role.Button) { inspectHrr = !inspectHrr }
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = hrrGeometry.statusLabel,
                style = GooseType.MonoCaption.copy(
                    color = if (hrrGeometry.isMeasured) tokens.signalRecoveryHigh else tokens.contentSecondary,
                ),
            )
            Text(
                text = if (inspectHrr) "HIDE" else "HRR ›",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
        }

        val avgText = stats?.avg?.let { "${it.roundToInt()} bpm" } ?: "—"
        val maxText = stats?.max?.let { "${it.roundToInt()} bpm" } ?: "—"
        val peakText = GooseLogic.formatPeakHeld(peakHeldBpm) ?: "—"
        GooseRangeStrip(
            minText = null,
            avgText = null,
            maxText = null,
            overrideText = "AVG $avgText · MAX $maxText · PEAK HELD $peakText",
        )
    }
}

private data class CachedZoneBandDraw(
    val color: Color,
    val fillAlpha: Float,
    val yTop: Float,
    val yBot: Float,
    val label: TextLayoutResult,
    val labelPos: Offset,
)

@Composable
private fun WorkoutHrStaticLayer(
    prepared: PreparedTimedSeries,
    domain: YAxisDomain,
    zoneBands: List<GooseWorkoutHrMath.ZoneBand>,
    highlightedZone: Int?,
    trim: WorkoutTrim.Result?,
    workoutEndTs: Long,
    hrrGeometry: GooseWorkoutHrMath.HrrMarkerGeometry,
    doseTickEpochs: List<Long>,
    rightGutterPx: Float,
    plotGapPx: Float,
    tokens: GooseTokens,
    yLabelStyle: TextStyle,
    textMeasurer: TextMeasurer,
) {
    val staticModifier = remember(
        prepared,
        domain,
        zoneBands,
        highlightedZone,
        trim,
        workoutEndTs,
        hrrGeometry,
        doseTickEpochs,
        rightGutterPx,
        plotGapPx,
        tokens,
        yLabelStyle,
        textMeasurer,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val plotW = (size.width - rightGutterPx - plotGapPx).coerceAtLeast(24f)
                val axisX = plotW + plotGapPx
                val topPad = 8.dp.toPx()
                val botPad = 14.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val dur = hrrGeometry.viewport.durationS.coerceAtLeast(1L).toDouble()

                fun xForTs(ts: Long): Float =
                    (((ts - hrrGeometry.viewport.startS).toDouble() / dur).coerceIn(0.0, 1.0) * plotW).toFloat()

                fun yForBpm(bpm: Double): Float =
                    topPad + plotH * (1f - GooseChartMath.normalizedY(domain, bpm).toFloat().coerceIn(0f, 1f))

                val bandDraws = zoneBands.mapIndexedNotNull { idx, band ->
                    val yTop = yForBpm(minOf(band.highBpm, domain.high))
                    val yBot = yForBpm(maxOf(band.lowBpm, domain.low))
                    if (yBot <= yTop) return@mapIndexedNotNull null
                    val zColor = tokens.zoneColors.getOrElse(idx) { tokens.signalStrain }
                    val alpha = when {
                        highlightedZone == null -> 0.10f
                        highlightedZone == band.zone -> 0.24f
                        else -> 0.04f
                    }
                    val lbl = textMeasurer.measure("Z${band.zone}", style = yLabelStyle.copy(color = zColor))
                    val ly = ((yTop + yBot) * 0.5f - lbl.size.height / 2f).coerceIn(0f, (size.height - lbl.size.height).coerceAtLeast(0f))
                    CachedZoneBandDraw(zColor, alpha, yTop, yBot, lbl, Offset(axisX, ly))
                }

                val doseXs = doseTickEpochs.map(::xForTs)
                val doseDash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
                val ruleDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                val gapSpans = prepared.brokenGaps.mapNotNull { g ->
                    val x1 = xForTs(g.startS)
                    val x2 = xForTs(g.endS)
                    if (x2 > x1) x1 to (x2 - x1) else null
                }

                val tracePaths = ArrayList<Path>()
                val singletonDots = ArrayList<Offset>()
                prepared.components.forEach { comp ->
                    if (comp.size == 1) {
                        val s = comp.first()
                        val v = s.state.numericValue ?: return@forEach
                        singletonDots.add(Offset(xForTs(s.ts), yForBpm(v)))
                    } else if (comp.size >= 2) {
                        val p = Path()
                        var started = false
                        for (s in comp) {
                            val v = s.state.numericValue ?: continue
                            val x = xForTs(s.ts)
                            val y = yForBpm(v)
                            if (!started) {
                                p.moveTo(x, y)
                                started = true
                            } else {
                                p.lineTo(x, y)
                            }
                        }
                        if (started) tracePaths.add(p)
                    }
                }

                val endX = xForTs(hrrGeometry.cessationTs)
                val endLbl = textMeasurer.measure("END", style = yLabelStyle.copy(color = tokens.contentSecondary))
                val endLblPos = Offset(
                    x = (endX - endLbl.size.width / 2f).coerceIn(0f, (plotW - endLbl.size.width).coerceAtLeast(0f)),
                    y = topPad + plotH + 2.dp.toPx(),
                )
                val p60X = if (hrrGeometry.isMeasured) xForTs(hrrGeometry.post60Ts) else null
                val hrrLine = if (hrrGeometry.isMeasured && p60X != null && hrrGeometry.endHrBpm != null && hrrGeometry.post60HrBpm != null) {
                    Offset(endX, yForBpm(hrrGeometry.endHrBpm)) to Offset(p60X, yForBpm(hrrGeometry.post60HrBpm))
                } else null

                val trimBounds = if (trim != null && trim.trimmed) {
                    Triple(xForTs(trim.start), xForTs(trim.end), xForTs(workoutEndTs))
                } else null

                val halfDp = 0.5.dp.toPx()
                val point75Dp = 0.75.dp.toPx()
                val onePoint5Dp = 1.5.dp.toPx()
                val dotR = 2.5.dp.toPx()
                val doseDotR = 2.75.dp.toPx()
                val hrrDotR = 3.dp.toPx()
                val traceStroke = Stroke(onePoint5Dp, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val lineColor = tokens.contentPrimary.copy(alpha = if (highlightedZone != null) 0.55f else 1f)
                val doseTickColor = tokens.signalRecoveryMid.copy(alpha = 0.55f)
                val trimFill = tokens.surfaceInstrument.copy(alpha = 0.55f)
                val trimBarY = topPad + plotH + 4.dp.toPx()

                onDrawBehind {
                    for (tx in doseXs) {
                        drawLine(doseTickColor, Offset(tx, topPad), Offset(tx, topPad + plotH), point75Dp, pathEffect = doseDash)
                        drawCircle(tokens.signalRecoveryMid, radius = doseDotR, center = Offset(tx, topPad))
                    }
                    for (b in bandDraws) {
                        drawRect(b.color.copy(alpha = b.fillAlpha), Offset(0f, b.yTop), Size(plotW, b.yBot - b.yTop))
                        drawLine(b.color.copy(alpha = 0.35f), Offset(0f, b.yTop), Offset(plotW, b.yTop), halfDp)
                        drawText(b.label, topLeft = b.labelPos)
                    }
                    if (trimBounds != null) {
                        val (a1, a2, wEnd) = trimBounds
                        if (a1 > 0f) drawRect(trimFill, Offset(0f, topPad), Size(a1, plotH))
                        if (wEnd > a2) drawRect(trimFill, Offset(a2, topPad), Size(wEnd - a2, plotH))
                        drawLine(tokens.contentSecondary, Offset(a1, trimBarY), Offset(a2, trimBarY), onePoint5Dp)
                    }
                    for ((gx, gw) in gapSpans) {
                        drawRect(tokens.chartGapOffWrist, Offset(gx, topPad), Size(gw, plotH))
                    }
                    for (p in tracePaths) {
                        drawPath(p, color = lineColor, style = traceStroke)
                    }
                    for (pt in singletonDots) {
                        drawCircle(tokens.contentPrimary, radius = dotR, center = pt)
                    }
                    drawLine(tokens.contentSecondary, Offset(endX, topPad), Offset(endX, topPad + plotH), point75Dp, pathEffect = ruleDash)
                    drawText(endLbl, topLeft = endLblPos)
                    if (p60X != null) {
                        drawLine(tokens.signalRecoveryHigh.copy(alpha = 0.85f), Offset(p60X, topPad), Offset(p60X, topPad + plotH), point75Dp, pathEffect = ruleDash)
                    }
                    if (hrrLine != null) {
                        drawLine(tokens.signalRecoveryHigh, hrrLine.first, hrrLine.second, onePoint5Dp)
                        drawCircle(tokens.signalRecoveryHigh, radius = hrrDotR, center = hrrLine.first)
                        drawCircle(tokens.signalRecoveryHigh, radius = hrrDotR, center = hrrLine.second)
                    }
                }
            }
    }
    Spacer(modifier = staticModifier)
}

@Composable
private fun WorkoutHrCrosshairOverlay(
    scrubHolder: GooseScrubStateHolder,
    domain: YAxisDomain,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    viewport: EpochWindow,
    rightGutterPx: Float,
    plotGapPx: Float,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val hit = scrubHolder.state.activeHit ?: return@drawBehind
                val offsetS: Double = when (hit) {
                    is ChartHit.TimeSample -> (hit.sampleS - viewport.startS).toDouble()
                    is ChartHit.Gap -> (hit.position as? DomainPosition.EpochOffset)?.offsetS ?: return@drawBehind
                    else -> return@drawBehind
                }
                val plotW = (size.width - rightGutterPx - plotGapPx).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 14.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val dur = viewport.durationS.coerceAtLeast(1L).toDouble()
                val ts = viewport.startS + round(offsetS).toLong()
                val x = (((ts - viewport.startS).toDouble() / dur).coerceIn(0.0, 1.0) * plotW).toFloat()
                val sx = floor(x) + 0.5f
                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, topPad + plotH), 1.dp.toPx())
                val bpm = (hit as? ChartHit.TimeSample)?.state?.numericValue ?: return@drawBehind
                val sy = topPad + plotH * (1f - GooseChartMath.normalizedY(domain, bpm).toFloat().coerceIn(0f, 1f))
                val z = GooseWorkoutHrMath.zoneForBpm(bpm, zoneModel)
                val dotColor = if (z != null) tokens.zoneColors.getOrElse(z - 1) { tokens.contentPrimary } else tokens.contentPrimary
                drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                drawCircle(dotColor, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
            },
    )
}
