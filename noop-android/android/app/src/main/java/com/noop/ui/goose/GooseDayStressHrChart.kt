package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.HapticPrefs
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Unified dual-layer 24h Stress + Daytime HR chart shared by `GooseStressScreen` and `GooseDayTimelineScreen` (`2.4`).
 *
 * - DST-safe local-day bounds & instant-positioned clock ticks (`C08`/`C09`).
 * - Honest cadence-aware stress intervals (`30s_banked` vs hourly, `C07`) + gap-split HR trace.
 * - Flat 0.08 alpha under stress (zero vertical gradients).
 * - Tapping a sleep/nap/workout window pins its summary with `OPEN ›` action.
 * - Gap HUD NEVER falls back to `dayMean` or `24H MEAN` (`F02`, `C07`).
 */
@Composable
fun GooseDayStressHrChart(
    prepared: GooseDayChartMath.PreparedDayChart,
    datasetKey: DatasetKey,
    title: String,
    kicker: String,
    restValue: String,
    restTag: String,
    restLegend: String?,
    rangeStripText: String? = null,
    maxHr: Int = 190,
    plotHeight: Dp = 176.dp,
    externalPinnedWindowId: String? = null,
    onOpenSleep: (() -> Unit)? = null,
    onOpenWorkoutId: ((String) -> Unit)? = null,
    doseTicks: List<DayTimelineDoseTick> = emptyList(),
    activePkSummaryAtEpoch: ((Long) -> String?)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    val scrubHolder = rememberGooseScrubState(datasetKey)
    var pinnedWindow by remember(datasetKey) { mutableStateOf<ChartWindow?>(null) }

    LaunchedEffect(datasetKey) {
        scrubHolder.syncKey(datasetKey, prepared.hrSeries)
        pinnedWindow = null
    }
    LaunchedEffect(externalPinnedWindowId, prepared.windows) {
        if (externalPinnedWindowId != null) {
            pinnedWindow = prepared.windows.firstOrNull { it.id == externalPinnedWindowId }
        }
    }

    BackHandler(enabled = scrubHolder.state.isPinned || pinnedWindow != null) {
        scrubHolder.dismiss()
        pinnedWindow = null
    }

    val hasStress = prepared.stressIntervals != null && prepared.stressIntervals.intervals.isNotEmpty()
    val hasHr = prepared.hrSeries.validSamples.isNotEmpty()
    val leftGutterDp = if (hasHr) 34.dp else 0.dp
    val rightGutterDp = if (hasStress) 28.dp else 0.dp
    val leftGutterPx = with(density) { leftGutterDp.toPx() }
    val rightGutterPx = with(density) { rightGutterDp.toPx() }
    var totalWidthPx by remember { mutableStateOf(0f) }

    val plotX = remember(totalWidthPx, leftGutterPx, rightGutterPx) {
        val right = (totalWidthPx - rightGutterPx).coerceAtLeast(leftGutterPx + 1f)
        if (totalWidthPx > leftGutterPx + rightGutterPx) PlotX(leftGutterPx.toDouble(), right.toDouble())
        else PlotX(0.0, 0.0)
    }

    // Combined dual-layer hit adapter on the shared local-day window
    val dayPreparedChart = remember(datasetKey, prepared) {
        object : PreparedChart {
            override val canonicalCount: Int = maxOf(prepared.hrSeries.canonicalCount, prepared.stressIntervals?.canonicalCount ?: 0)
            override fun hitAtX(plot: PlotX, x: Double): ChartHit {
                val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
                val offS = u * prepared.dayWindow.durationS.toDouble()
                val hrHit = prepared.hrSeries.hitAtOffset(offS)
                if (hrHit is ChartHit.TimeSample) return hrHit
                val stressHit = prepared.stressIntervals?.let { si ->
                    val ts = prepared.dayWindow.startS + kotlin.math.round(offS).toLong()
                    si.hitAtOffset((ts - si.window.startS).toDouble())
                }
                if (stressHit is ChartHit.IntervalCell) return stressHit
                return hrHit
            }

            override fun hitAtCanonicalIndex(index: Int): ChartHit? =
                prepared.hrSeries.hitAtCanonicalIndex(index) ?: prepared.stressIntervals?.hitAtCanonicalIndex(index)
        }
    }

    val activeHit = scrubHolder.state.activeHit
    val activeOffsetS: Double? = when (activeHit) {
        is ChartHit.TimeSample -> (activeHit.sampleS - prepared.dayWindow.startS).toDouble()
        is ChartHit.IntervalCell -> (activeHit.startS - prepared.dayWindow.startS).toDouble()
        is ChartHit.Gap -> (activeHit.position as? DomainPosition.EpochOffset)?.offsetS
        else -> null
    }
    val dayReadout = remember(prepared, activeOffsetS, maxHr) {
        activeOffsetS?.let { GooseDayChartMath.readoutAtOffset(prepared, it, maxHr) }
    }

    val activeHud: ScrubReadout? = when {
        pinnedWindow != null && !scrubHolder.state.isDragging -> {
            val w = pinnedWindow!!
            ScrubReadout(
                primaryLabel = w.title,
                contextLabel = w.summary,
                valueText = GooseLogic.formatDurationMinutes(((w.endS - w.startS).coerceAtLeast(0L)) / 60.0),
                deltaOrTag = w.kind.name,
                actionLabel = w.actionLabel,
                actionWindowId = w.id,
            )
        }
        dayReadout != null -> {
            val valueText = when {
                dayReadout.isGapOnly -> "—"
                dayReadout.stressMaskReason != null && dayReadout.hrBpm == null -> "—"
                dayReadout.hrBpm != null -> "${dayReadout.hrBpm.roundToInt()} bpm"
                dayReadout.stressLevel != null -> String.format(Locale.US, "%.1f", dayReadout.stressLevel)
                else -> "—"
            }
            val deltaTag = when {
                dayReadout.isGapOnly -> "NO DATA"
                dayReadout.stressMaskReason != null -> dayReadout.stressMaskReason.label
                dayReadout.stressLevel != null && dayReadout.hrBpm != null -> String.format(Locale.US, "STRESS %.1f / 3.0", dayReadout.stressLevel)
                else -> prepared.hrGrainTag
            }
            val scrubTs = activeOffsetS?.let { prepared.dayWindow.startS + kotlin.math.round(it).toLong() }
            val pkSuffix = scrubTs?.let { activePkSummaryAtEpoch?.invoke(it) }
            val mergedContext = if (!pkSuffix.isNullOrBlank()) {
                if (dayReadout.hudLine2.isBlank()) pkSuffix else "${dayReadout.hudLine2} · $pkSuffix"
            } else {
                dayReadout.hudLine2
            }
            ScrubReadout(
                primaryLabel = dayReadout.hudLine1,
                contextLabel = mergedContext,
                valueText = valueText,
                deltaOrTag = deltaTag,
                isGapOrMissing = dayReadout.isGapOnly || (dayReadout.hrBpm == null && dayReadout.stressLevel == null),
                isWarning = dayReadout.stressMaskReason != null,
                actionLabel = dayReadout.activeWindow?.actionLabel,
                actionWindowId = dayReadout.activeWindow?.id,
            )
        }
        else -> null
    }

    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val xLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        GooseChartHudHeader(
            kicker = kicker,
            kickerColor = tokens.signalStrain,
            title = title,
            restValue = restValue,
            restTag = restTag,
            restLegend = restLegend,
            activeReadout = activeHud,
            isPinned = scrubHolder.state.isPinned || pinnedWindow != null,
            supportsNudge = false,
            onClearPin = {
                scrubHolder.dismiss()
                pinnedWindow = null
            },
            onActionClick = {
                val wid = activeHud?.actionWindowId ?: pinnedWindow?.id
                val win = prepared.windows.firstOrNull { it.id == wid }
                if (win != null) {
                    when (win.kind) {
                        ChartWindowKind.SLEEP, ChartWindowKind.NAP -> onOpenSleep?.invoke()
                        ChartWindowKind.WORKOUT -> onOpenWorkoutId?.invoke(win.id)
                        ChartWindowKind.MASKED -> Unit
                    }
                }
            },
        )
        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(plotHeight + 24.dp)
                .onSizeChanged { totalWidthPx = it.width.toFloat() }
                .semantics(mergeDescendants = true) {
                    contentDescription = activeHud?.let { "${it.primaryLabel}, ${it.valueText}, ${it.contextLabel}" }
                        ?: "$title, $restTag $restValue"
                    customActions = listOf(
                        CustomAccessibilityAction("Previous point") {
                            pinnedWindow = null
                            scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), dayPreparedChart, plotX, 8.0)
                            true
                        },
                        CustomAccessibilityAction("Next point") {
                            pinnedWindow = null
                            scrubHolder.dispatch(ScrubEvent.SelectNext(datasetKey), dayPreparedChart, plotX, 8.0)
                            true
                        },
                    )
                }
                .gooseScrubGesture(
                    datasetKey = datasetKey,
                    scrubHolder = scrubHolder,
                    prepared = dayPreparedChart,
                    plotXProvider = { plotX },
                    preservePinOnDragRelease = true,
                    onSelectionChanged = { prev, next, isPin ->
                        val tsNext = when (next) {
                            is ChartHit.TimeSample -> next.sampleS
                            is ChartHit.IntervalCell -> next.startS
                            is ChartHit.Gap -> (next.position as? DomainPosition.EpochOffset)?.instantS
                            else -> null
                        }
                        val tsPrev = when (prev) {
                            is ChartHit.TimeSample -> prev.sampleS
                            is ChartHit.IntervalCell -> prev.startS
                            else -> null
                        }
                        val nextWin = tsNext?.let { GooseDayChartMath.windowAtTimestamp(prepared.windows, it) }
                        val prevWin = tsPrev?.let { GooseDayChartMath.windowAtTimestamp(prepared.windows, it) }
                        if (isPin) {
                            pinnedWindow = nextWin
                        } else {
                            pinnedWindow = null
                        }
                        val kind = HapticTickPolicy.decide(
                            prevIndex = tsPrev?.toInt(),
                            nextIndex = tsNext?.toInt(),
                            totalCount = dayPreparedChart.canonicalCount,
                            isGap = next?.isGap ?: true,
                            isPinEvent = isPin,
                            meaningfulTransition = nextWin?.id != prevWin?.id,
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
            // Layer 1: Static cached geometry (`drawWithCache` memoized in `remember`) — zero Path/TextLayoutResult allocations per scrub frame
            DayStressHrStaticLayer(
                prepared = prepared,
                hasStress = hasStress,
                hasHr = hasHr,
                doseTicks = doseTicks,
                leftGutterPx = leftGutterPx,
                rightGutterPx = rightGutterPx,
                yLabelStyle = yLabelStyle,
                tokens = tokens,
            )

            // Layer 2: Draw-phase-only pinned window highlight + vertical crosshair + dual-series halos
            DayStressHrDynamicOverlay(
                prepared = prepared,
                hasStress = hasStress,
                pinnedWindowId = pinnedWindow?.id,
                activeOffsetS = activeOffsetS,
                dayReadout = dayReadout,
                leftGutterPx = leftGutterPx,
                rightGutterPx = rightGutterPx,
                tokens = tokens,
            )
        }

        // DST-safe instant-positioned clock ticks (`C08`, `C09`), pre-measured once in `drawWithCache`
        DayStressHrXAxisTicks(
            ticks = prepared.ticks,
            leftGutterPx = leftGutterPx,
            rightGutterPx = rightGutterPx,
            xLabelStyle = xLabelStyle,
        )

        if (rangeStripText != null) {
            GooseRangeStrip(minText = null, avgText = null, maxText = null, overrideText = rangeStripText)
        } else if (prepared.hrStats != null) {
            GooseRangeStrip(
                minText = "${prepared.hrStats.min.roundToInt()} bpm",
                avgText = "${prepared.hrStats.avg.roundToInt()} bpm",
                maxText = "${prepared.hrStats.max.roundToInt()} bpm",
            )
        }
    }
}

private data class MeasuredChartLabel(
    val layout: TextLayoutResult,
    val topLeft: Offset,
)

private data class CachedChartRect(
    val topLeft: Offset,
    val size: Size,
    val color: Color,
)

private data class CachedDoseTick(
    val x: Float,
    val color: Color,
)

@Composable
private fun DayStressHrStaticLayer(
    prepared: GooseDayChartMath.PreparedDayChart,
    hasStress: Boolean,
    hasHr: Boolean,
    doseTicks: List<DayTimelineDoseTick>,
    leftGutterPx: Float,
    rightGutterPx: Float,
    yLabelStyle: TextStyle,
    tokens: GooseTokens,
) {
    val textMeasurer = rememberTextMeasurer()
    val staticModifier = remember(
        prepared,
        hasStress,
        hasHr,
        doseTicks,
        leftGutterPx,
        rightGutterPx,
        yLabelStyle,
        tokens,
        textMeasurer,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val pLeft = leftGutterPx
                val pRight = (size.width - rightGutterPx).coerceAtLeast(pLeft + 24f)
                val plotW = (pRight - pLeft).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val dayDur = prepared.dayWindow.durationS.coerceAtLeast(1L).toDouble()

                fun xForTs(ts: Long): Float =
                    pLeft + (((ts - prepared.dayWindow.startS).toDouble() / dayDur).coerceIn(0.0, 1.0) * plotW).toFloat()

                val hairlineStroke = 0.5.dp.toPx()
                val doseStrokeW = 0.75.dp.toPx()
                val doseDotR = 2.5.dp.toPx()
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
                val traceStroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val singletonR = 2.5.dp.toPx()

                // 0. PK dose ticks
                val cachedDoseTicks = doseTicks.map { tick ->
                    CachedDoseTick(xForTs(tick.takenAtEpochSec), resolvePkSeriesColor(tick.colorRole, tokens))
                }

                // 1. Horizontal grid rules + measured stress & HR Y-axis labels
                val gridYs = FloatArray(4) { i -> topPad + plotH * (1f - i / 3f) }
                val measuredLabels = ArrayList<MeasuredChartLabel>(7)
                if (hasStress) {
                    val rightLabelX = pRight + 6.dp.toPx()
                    for (i in 0..3) {
                        val m = textMeasurer.measure("$i", style = yLabelStyle)
                        val ty = (gridYs[i] - m.size.height / 2f).coerceIn(0f, (size.height - m.size.height).coerceAtLeast(0f))
                        measuredLabels.add(MeasuredChartLabel(m, Offset(rightLabelX, ty)))
                    }
                }
                val hrDom = prepared.hrSeries.domain
                if (hasHr && hrDom != null) {
                    val hrTicks = listOf(hrDom.low, (hrDom.low + hrDom.high) * 0.5, hrDom.high)
                    hrTicks.forEach { tv ->
                        val nY = GooseChartMath.normalizedY(hrDom, tv).toFloat().coerceIn(0f, 1f)
                        val gy = topPad + plotH * (1f - nY)
                        val m = textMeasurer.measure("${tv.roundToInt()}", style = yLabelStyle)
                        val ty = (gy - m.size.height / 2f).coerceIn(0f, (size.height - m.size.height).coerceAtLeast(0f))
                        measuredLabels.add(MeasuredChartLabel(m, Offset(0f, ty)))
                    }
                }

                // 2. Sleep, Nap, and Workout bands + 1.5dp top caps
                val capH = 1.5.dp.toPx()
                val bandRects = ArrayList<CachedChartRect>(prepared.windows.size * 2)
                prepared.windows.forEach { win ->
                    val x1 = pLeft + (win.startFraction * plotW).toFloat()
                    val x2 = pLeft + (win.endFraction * plotW).toFloat()
                    if (x2 > x1) {
                        val fill = when (win.kind) {
                            ChartWindowKind.SLEEP, ChartWindowKind.NAP -> tokens.chartBandSleep
                            ChartWindowKind.WORKOUT -> tokens.chartBandActivity
                            ChartWindowKind.MASKED -> tokens.chartBandActivityMask
                        }
                        bandRects.add(CachedChartRect(Offset(x1, topPad), Size(x2 - x1, plotH), fill))
                        bandRects.add(CachedChartRect(Offset(x1, topPad), Size(x2 - x1, capH), fill.copy(alpha = 0.72f)))
                    }
                }

                // 3. Waking stress anchor rules (WAKE / BED)
                val stressAnchorXs = prepared.stressWindow?.let { sw ->
                    xForTs(sw.startS) to xForTs(sw.endS)
                }

                // 4. Off-wrist HR gap shading (`dt > maxJoinGapS`)
                val gapRects = ArrayList<CachedChartRect>(prepared.hrSeries.brokenGaps.size)
                prepared.hrSeries.brokenGaps.forEach { gap ->
                    val gx1 = xForTs(gap.startS)
                    val gx2 = xForTs(gap.endS)
                    if (gx2 > gx1) {
                        gapRects.add(CachedChartRect(Offset(gx1, topPad), Size(gx2 - gx1, plotH), tokens.chartGapOffWrist))
                    }
                }

                // 5. Masked stress intervals (exact cadence support width)
                val maskRects = ArrayList<CachedChartRect>()
                prepared.stressIntervals?.intervals?.forEach { iv ->
                    if (iv.state is ValueState.Excluded) {
                        val mx1 = xForTs(iv.startS)
                        val mx2 = xForTs(iv.endS)
                        if (mx2 > mx1) {
                            maskRects.add(CachedChartRect(Offset(mx1, topPad), Size(mx2 - mx1, plotH), tokens.chartBandActivityMask))
                        }
                    }
                }

                // 6. Stress stepped trace + flat 0.08 alpha fill paths
                val stressPairs = ArrayList<Pair<Path, Path>>(prepared.stressSegments.size)
                prepared.stressSegments.forEach { seg ->
                    if (seg.isEmpty()) return@forEach
                    val stepPath = Path()
                    val fillPath = Path()
                    seg.forEachIndexed { idx, iv ->
                        val lvl = iv.state.numericValue ?: return@forEachIndexed
                        val x1 = xForTs(iv.startS)
                        val x2 = xForTs(iv.endS)
                        val y = topPad + plotH * (1f - (lvl / 3.0).toFloat().coerceIn(0f, 1f))
                        if (idx == 0) {
                            stepPath.moveTo(x1, y)
                            fillPath.moveTo(x1, topPad + plotH)
                            fillPath.lineTo(x1, y)
                        } else {
                            stepPath.lineTo(x1, y)
                            fillPath.lineTo(x1, y)
                        }
                        stepPath.lineTo(x2, y)
                        fillPath.lineTo(x2, y)
                        if (idx == seg.lastIndex) {
                            fillPath.lineTo(x2, topPad + plotH)
                            fillPath.close()
                        }
                    }
                    stressPairs.add(fillPath to stepPath)
                }

                // 7. Contiguous HR trace paths & singleton dots (`C02`)
                val hrPaths = ArrayList<Path>()
                val hrSingletons = ArrayList<Offset>()
                val hrLineColor = if (hasStress) tokens.contentPrimary.copy(alpha = 0.88f) else tokens.signalStrain
                if (hasHr && hrDom != null) {
                    fun yHr(bpm: Double): Float =
                        topPad + plotH * (1f - GooseChartMath.normalizedY(hrDom, bpm).toFloat().coerceIn(0f, 1f))

                    prepared.hrSeries.components.forEach { comp ->
                        if (comp.size == 1) {
                            val s = comp.first()
                            val v = s.state.numericValue ?: return@forEach
                            hrSingletons.add(Offset(xForTs(s.ts), yHr(v)))
                        } else if (comp.size >= 2) {
                            val p = Path()
                            comp.forEachIndexed { idx, s ->
                                val v = s.state.numericValue ?: return@forEachIndexed
                                val x = xForTs(s.ts)
                                val y = yHr(v)
                                if (idx == 0) p.moveTo(x, y) else p.lineTo(x, y)
                            }
                            hrPaths.add(p)
                        }
                    }
                }

                val stressFillColor = tokens.signalStrain.copy(alpha = 0.08f)

                onDrawBehind {
                    cachedDoseTicks.forEach { tick ->
                        drawLine(
                            color = tick.color.copy(alpha = 0.48f),
                            start = Offset(tick.x, topPad),
                            end = Offset(tick.x, topPad + plotH),
                            strokeWidth = doseStrokeW,
                            pathEffect = dashEffect,
                        )
                        drawCircle(color = tick.color, radius = doseDotR, center = Offset(tick.x, topPad))
                    }
                    for (gy in gridYs) {
                        drawLine(tokens.borderHairline, Offset(pLeft, gy), Offset(pRight, gy), hairlineStroke)
                    }
                    measuredLabels.forEach { lbl ->
                        drawText(lbl.layout, topLeft = lbl.topLeft)
                    }
                    bandRects.forEach { r ->
                        drawRect(color = r.color, topLeft = r.topLeft, size = r.size)
                    }
                    stressAnchorXs?.let { (wx1, wx2) ->
                        drawLine(tokens.borderGridRule, Offset(wx1, topPad), Offset(wx1, topPad + plotH), hairlineStroke, pathEffect = dashEffect)
                        drawLine(tokens.borderGridRule, Offset(wx2, topPad), Offset(wx2, topPad + plotH), hairlineStroke, pathEffect = dashEffect)
                    }
                    gapRects.forEach { r ->
                        drawRect(color = r.color, topLeft = r.topLeft, size = r.size)
                    }
                    maskRects.forEach { r ->
                        drawRect(color = r.color, topLeft = r.topLeft, size = r.size)
                    }
                    stressPairs.forEach { (fillPath, stepPath) ->
                        drawPath(fillPath, color = stressFillColor)
                        drawPath(stepPath, color = tokens.signalStrain, style = traceStroke)
                    }
                    hrPaths.forEach { p ->
                        drawPath(p, color = hrLineColor, style = traceStroke)
                    }
                    hrSingletons.forEach { pt ->
                        drawCircle(tokens.contentPrimary, radius = singletonR, center = pt)
                    }
                }
            }
    }
    Spacer(modifier = staticModifier)
}

@Composable
private fun DayStressHrDynamicOverlay(
    prepared: GooseDayChartMath.PreparedDayChart,
    hasStress: Boolean,
    pinnedWindowId: String?,
    activeOffsetS: Double?,
    dayReadout: GooseDayChartMath.DayScrubReadout?,
    leftGutterPx: Float,
    rightGutterPx: Float,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                if (pinnedWindowId == null && activeOffsetS == null) return@drawBehind
                val pLeft = leftGutterPx
                val pRight = (size.width - rightGutterPx).coerceAtLeast(pLeft + 24f)
                val plotW = (pRight - pLeft).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val dayDur = prepared.dayWindow.durationS.coerceAtLeast(1L).toDouble()

                if (pinnedWindowId != null) {
                    val win = prepared.windows.firstOrNull { it.id == pinnedWindowId }
                    if (win != null) {
                        val x1 = pLeft + (win.startFraction * plotW).toFloat()
                        val x2 = pLeft + (win.endFraction * plotW).toFloat()
                        if (x2 > x1) {
                            val baseFill = when (win.kind) {
                                ChartWindowKind.SLEEP, ChartWindowKind.NAP -> tokens.chartBandSleep
                                ChartWindowKind.WORKOUT -> tokens.chartBandActivity
                                ChartWindowKind.MASKED -> tokens.chartBandActivityMask
                            }
                            drawRect(
                                color = baseFill.copy(alpha = (baseFill.alpha * 0.8f).coerceAtMost(0.24f)),
                                topLeft = Offset(x1, topPad),
                                size = Size(x2 - x1, plotH),
                            )
                        }
                    }
                }

                val offS = activeOffsetS ?: return@drawBehind
                val ts = prepared.dayWindow.startS + kotlin.math.round(offS).toLong()
                val xRaw = pLeft + (((ts - prepared.dayWindow.startS).toDouble() / dayDur).coerceIn(0.0, 1.0) * plotW).toFloat()
                val sx = floor(xRaw) + 0.5f
                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, topPad + plotH), 1.dp.toPx())

                val hrDom = prepared.hrSeries.domain
                if (dayReadout?.hrBpm != null && hrDom != null) {
                    val sy = topPad + plotH * (1f - GooseChartMath.normalizedY(hrDom, dayReadout.hrBpm).toFloat().coerceIn(0f, 1f))
                    drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                    drawCircle(if (hasStress) tokens.contentPrimary else tokens.signalStrain, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
                }
                if (dayReadout?.stressLevel != null) {
                    val sy = topPad + plotH * (1f - (dayReadout.stressLevel / 3.0).toFloat().coerceIn(0f, 1f))
                    drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                    drawCircle(tokens.signalStrain, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
                }
            },
    )
}

@Composable
private fun DayStressHrXAxisTicks(
    ticks: List<TimeTick>,
    leftGutterPx: Float,
    rightGutterPx: Float,
    xLabelStyle: TextStyle,
) {
    val textMeasurer = rememberTextMeasurer()
    val axisModifier = remember(ticks, leftGutterPx, rightGutterPx, xLabelStyle, textMeasurer) {
        Modifier
            .fillMaxWidth()
            .height(16.dp)
            .drawWithCache {
                val pLeft = leftGutterPx
                val pRight = (size.width - rightGutterPx).coerceAtLeast(pLeft + 24f)
                val plotW = (pRight - pLeft).coerceAtLeast(24f)
                val labels = ticks.map { tick ->
                    val m = textMeasurer.measure(tick.label, style = xLabelStyle)
                    val rawX = pLeft + (tick.fraction.toFloat() * plotW) - m.size.width / 2f
                    val clamped = rawX.coerceIn(pLeft, (pRight - m.size.width).coerceAtLeast(pLeft))
                    MeasuredChartLabel(m, Offset(clamped, 0f))
                }
                onDrawBehind {
                    labels.forEach { lbl ->
                        drawText(lbl.layout, topLeft = lbl.topLeft)
                    }
                }
            }
    }
    Spacer(modifier = axisModifier)
}
