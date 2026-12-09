package com.noop.ui.goose


import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.formatDayLabel
import com.noop.ui.formatShortDayLabel
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.HapticPrefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Unified Goose Layer B interactive chart engine (`GooseScrubbableChart`, `rememberGooseScrubState`,
 * `Modifier.gooseScrubGesture`).
 *
 * Guarantees:
 * - Single `awaitEachGesture` with `0.5 × touchSlop` horizontal capture, `1.25 ×` axis ratio,
 *   140ms hold-to-engage, `change.consume()` after capture, `systemGestureExclusion()`, and `+12dp` hit rect.
 * - `drawWithCache` static layer + separate draw-phase-only crosshair/halo overlay (`chartCrosshair`, `chartHaloKnockout`).
 * - Zero gradient fills under traces; strictly reads `GooseTheme.tokens` (`LocalGooseTokens`).
 * - `BackHandler(enabled = scrubState.isPinned)` clears pin before popping route.
 * - TalkBack semantics summary + Previous/Next custom actions.
 */

object GooseColorResolver {
    fun resolve(
        role: GooseChartColorRole,
        tokens: GooseTokens,
        recoveryValue: Double? = null,
    ): Color = when (role) {
        GooseChartColorRole.PRIMARY -> tokens.contentPrimary
        GooseChartColorRole.SECONDARY -> tokens.contentSecondary
        GooseChartColorRole.RECOVERY -> if (recoveryValue != null) tokens.forRecovery(recoveryValue) else tokens.signalRecoveryHigh
        GooseChartColorRole.RECOVERY_MID -> tokens.signalRecoveryMid
        GooseChartColorRole.STRAIN -> tokens.signalStrain
        GooseChartColorRole.SLEEP -> tokens.signalSleep
        GooseChartColorRole.LAB -> tokens.signalLabActive
        GooseChartColorRole.WARNING -> tokens.signalWarning
        GooseChartColorRole.DEEP -> tokens.stageDeep
        GooseChartColorRole.REM -> tokens.stageRem
        GooseChartColorRole.LIGHT -> tokens.stageLight
        GooseChartColorRole.AWAKE -> tokens.stageAwake
        GooseChartColorRole.UNSCORED -> tokens.stageUnscored
        GooseChartColorRole.NEUTRAL -> tokens.trackTrace
    }
}

@Stable
class GooseScrubStateHolder(initialKey: DatasetKey) {
    var state by mutableStateOf(ChartScrubState(initialKey))
        internal set
    var lastHapticMs by mutableLongStateOf(0L)
        internal set
    private var nextGestureId: Long = 1L

    fun nextGesture(): Long = nextGestureId++

    fun syncKey(newKey: DatasetKey, prepared: PreparedChart) {
        if (state.key != newKey) {
            state = ScrubArbiter.reduce(
                state = state,
                event = ScrubEvent.DatasetChanged(newKey),
                prepared = prepared,
                plot = PlotX(0.0, 1.0),
                slopPx = 8.0,
            ).state
        }
    }

    fun dispatch(
        event: ScrubEvent,
        prepared: PreparedChart,
        plot: PlotX,
        slopPx: Double,
        preservePinOnDragRelease: Boolean = true,
    ): ScrubReduction {
        val red = ScrubArbiter.reduce(
            state = state,
            event = event,
            prepared = prepared,
            plot = plot,
            slopPx = slopPx,
            preservePinOnDragRelease = preservePinOnDragRelease,
        )
        state = red.state
        return red
    }

    fun dismiss() {
        state = state.copy(mode = ScrubMode.Idle)
    }
}

/**
 * Saves a pinned day or bucket reading as primitives so a chart's pin survives a pushed visit, rotation and
 * process recreation. Other modes (drags, time samples) restore idle. A changed dataset key still resets the pin.
 */
internal object GooseScrubStateSaver {
    fun save(state: ChartScrubState): List<Any?> {
        val k = state.key
        val head = listOf<Any?>(k.sourceIdentity, k.metricKey, k.windowKey, k.zoneId, k.revision)
        val hit = (state.mode as? ScrubMode.Pinned)?.hit
        val pin: List<Any?> = when (hit) {
            is ChartHit.DayCell -> listOf("day", hit.day.toEpochDay(), hit.canonicalIndex, hit.state.numericValue)
            is ChartHit.BucketCell -> listOf(
                "bucket", hit.bucketIndex, hit.startDay.toEpochDay(), hit.endDay.toEpochDay(),
                hit.observedDays, hit.expectedDays, hit.mean, hit.min, hit.max,
                hit.minDay?.toEpochDay(), hit.maxDay?.toEpochDay(),
            )
            else -> emptyList()
        }
        return head + pin
    }

    fun restore(saved: List<Any?>): ChartScrubState? = runCatching {
        val key = DatasetKey(
            sourceIdentity = saved[0] as String,
            metricKey = saved[1] as String,
            windowKey = saved[2] as String,
            zoneId = saved[3] as String,
            revision = (saved[4] as Number).toLong(),
        )
        val hit: ChartHit? = when (saved.getOrNull(5)) {
            "day" -> ChartHit.DayCell(
                day = LocalDate.ofEpochDay((saved[6] as Number).toLong()),
                canonicalIndex = (saved[7] as Number).toInt(),
                state = (saved[8] as Number?)?.let { ValueState.Measured(it.toDouble()) } ?: ValueState.Missing,
            )
            "bucket" -> ChartHit.BucketCell(
                bucketIndex = (saved[6] as Number).toInt(),
                startDay = LocalDate.ofEpochDay((saved[7] as Number).toLong()),
                endDay = LocalDate.ofEpochDay((saved[8] as Number).toLong()),
                observedDays = (saved[9] as Number).toInt(),
                expectedDays = (saved[10] as Number).toInt(),
                mean = (saved[11] as Number?)?.toDouble(),
                min = (saved[12] as Number?)?.toDouble(),
                max = (saved[13] as Number?)?.toDouble(),
                minDay = (saved[14] as Number?)?.toLong()?.let(LocalDate::ofEpochDay),
                maxDay = (saved[15] as Number?)?.toLong()?.let(LocalDate::ofEpochDay),
            )
            else -> null
        }
        ChartScrubState(key, hit?.let { ScrubMode.Pinned(it) } ?: ScrubMode.Idle)
    }.getOrNull()

    val Saver: Saver<GooseScrubStateHolder, Any> = listSaver(
        save = { save(it.state) },
        restore = { saved ->
            restore(saved)?.let { restored -> GooseScrubStateHolder(restored.key).also { it.state = restored } }
        },
    )
}

/** Saves a chart anchor date as its epoch day. */
internal val GooseLocalDateStateSaver: Saver<androidx.compose.runtime.MutableState<LocalDate>, Long> = Saver(
    save = { it.value.toEpochDay() },
    restore = { mutableStateOf(LocalDate.ofEpochDay(it)) },
)

@Composable
fun rememberGooseScrubState(datasetKey: DatasetKey): GooseScrubStateHolder {
    val holder = rememberSaveable(saver = GooseScrubStateSaver.Saver) { GooseScrubStateHolder(datasetKey) }
    LaunchedEffect(datasetKey) {
        if (holder.state.key != datasetKey) {
            holder.state = ChartScrubState(datasetKey, ScrubMode.Idle)
        }
    }
    return holder
}

/**
 * Adapter bridging a list of [ChartPoint]s onto the pure [PreparedChart] contract using the single
 * shared [PlotX] rectangle.
 */
internal class PreparedPointListChart(
    private val points: List<ChartPoint>,
    private val canonicalDaily: PreparedDailySeries? = null,
) : PreparedChart {
    override val canonicalCount: Int get() = points.size

    private val isBucketed: Boolean =
        points.any { it.day != null && it.endDay != null && it.endDay != it.day }

    private fun containingBucketIndexFor(day: LocalDate, fallbackU: Double): Int {
        val byDate = points.indexOfFirst { pt ->
            val s = pt.day ?: return@indexOfFirst false
            val e = pt.endDay ?: s
            !day.isBefore(s) && !day.isAfter(e)
        }
        return if (byDate >= 0) byDate else indexForFraction(fallbackU)
    }

    private fun indexForFraction(u: Double): Int {
        val hasCalendarSpans = points.first().startFraction != null && points.first().endFraction != null
        return if (hasCalendarSpans) {
            val found = points.indexOfFirst { pt ->
                val s = pt.startFraction ?: 0.0
                val e = pt.endFraction ?: 1.0
                u >= s && (u < e || (u <= e && pt === points.last()))
            }
            if (found >= 0) found else points.indices.minByOrNull { abs(points[it].xFraction - u) } ?: 0
        } else {
            floor(u * points.size.toDouble()).toInt().coerceIn(0, points.lastIndex)
        }
    }

    override fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        if (points.isEmpty()) return ChartHit.OutsidePlot

        // Consult canonicalDaily on bucketed horizons (`P2 #5`, `C10`) so scrubbing a missing
        // calendar day inside a partially populated bucket returns Missing instead of the bucket mean,
        // while keeping `canonicalIndex` in the containing bucket's coordinate system (`0 until canonicalCount`)
        // so `SelectPrevious`/`SelectNext` step cleanly across adjacent buckets.
        val daily = canonicalDaily
        if (isBucketed && daily != null && daily.cells.isNotEmpty()) {
            val dayIdx = if (u >= 1.0) {
                daily.cells.lastIndex
            } else {
                floor(u * daily.cells.size.toDouble()).toInt().coerceIn(0, daily.cells.lastIndex)
            }
            val cell = daily.cells[dayIdx]
            val bucketIdx = containingBucketIndexFor(cell.day, u)
            if (!cell.state.isScorable) {
                return ChartHit.DayCell(
                    day = cell.day,
                    canonicalIndex = bucketIdx,
                    state = cell.state,
                )
            }
            return hitAtCanonicalIndex(bucketIdx) ?: ChartHit.OutsidePlot
        }

        val idx = indexForFraction(u)
        return hitAtCanonicalIndex(idx) ?: ChartHit.OutsidePlot
    }

    override fun hitAtCanonicalIndex(index: Int): ChartHit? {
        val pt = points.getOrNull(index) ?: return null
        val state = when {
            pt.quality == PointQuality.GAP -> ValueState.Missing
            pt.quality == PointQuality.INVALID -> ValueState.Invalid
            pt.quality == PointQuality.UNSCORED -> ValueState.Unscored
            pt.quality == PointQuality.EXCLUDED -> ValueState.Excluded(ExclusionReason.OFF_WRIST)
            pt.quality == PointQuality.MASKED -> ValueState.Excluded(ExclusionReason.ACTIVITY_MASK)
            pt.value != null && pt.value.isFinite() -> ValueState.Measured(pt.value, pt.provenanceTag ?: "measured")
            else -> ValueState.Missing
        }
        return if (pt.endDay != null && pt.day != null && pt.endDay != pt.day) {
            ChartHit.BucketCell(
                bucketIndex = index,
                startDay = pt.day,
                endDay = pt.endDay,
                observedDays = pt.observedDays,
                expectedDays = pt.expectedDays,
                mean = pt.value,
                min = pt.min,
                max = pt.max,
                minDay = pt.minDay,
                maxDay = pt.maxDay,
            )
        } else {
            ChartHit.DayCell(
                day = pt.day ?: LocalDate.ofEpochDay(index.toLong()),
                canonicalIndex = index,
                state = state,
            )
        }
    }
}

/**
 * Pure adapter-exit settlement helper (`P2 #7`, `C11`): ensures `Dragging`, `Pending`, AND
 * `Vertical` modes settle cleanly through `ScrubEvent.Cancel`, restoring any prior pin when a
 * vertical scroll yields out of the pointer loop.
 */
internal fun settleGestureExitIfNeeded(
    scrubHolder: GooseScrubStateHolder,
    key: DatasetKey,
    gestureId: Long,
    prepared: PreparedChart,
    plot: PlotX,
    slopPx: Double,
    preservePinOnDragRelease: Boolean,
) {
    val mode = scrubHolder.state.mode
    if (mode is ScrubMode.Dragging || mode is ScrubMode.Pending || mode is ScrubMode.Vertical) {
        scrubHolder.dispatch(
            event = ScrubEvent.Cancel(key, gestureId),
            prepared = prepared,
            plot = plot,
            slopPx = slopPx,
            preservePinOnDragRelease = preservePinOnDragRelease,
        )
    }
}

/**
 * The plot's left and right edge inside a chart [totalWidthPx] wide, for drawing and for the scrub's x-to-point mapping
 * alike. A secondary axis reserves a left gutter for its tick labels (the widest plus 4 dp, on a whole pixel), so they
 * never sit on the first bar; without one the plot starts at 0. [rightGutterPx] is the y-label gutter and its gap.
 */
internal fun computePlotHorizontalBounds(totalWidthPx: Float, secTickMaxWidthPx: Float, fourDpPx: Float, rightGutterPx: Float): PlotX {
    val left = if (secTickMaxWidthPx > 0f) ceil(secTickMaxWidthPx + fourDpPx) else 0f
    val right = (totalWidthPx - rightGutterPx).coerceAtLeast(left + 1f)
    return PlotX(left.toDouble(), right.toDouble())
}

/**
 * Which x-axis labels to draw so none sits within [minGapPx] of its neighbour. [spans] are the labels left to right,
 * each a left edge and a width in px; the result is indices into it. The first label always stays, and the last (the
 * newest date) wins over the ones just before it.
 */
internal fun nonCollidingTickIndices(spans: List<Pair<Float, Float>>, minGapPx: Float): List<Int> {
    val kept = ArrayList<Int>()
    fun clearOfLastKept(left: Float) = kept.isEmpty() || left >= spans[kept.last()].let { it.first + it.second } + minGapPx
    spans.forEachIndexed { i, (left, _) ->
        if (i == spans.lastIndex) while (kept.size > 1 && !clearOfLastKept(left)) kept.removeAt(kept.lastIndex)
        if (clearOfLastKept(left)) kept += i
    }
    return kept
}

/**
 * Single `awaitEachGesture` scrub modifier cooperating with outer `verticalScroll` (`1.1`, `C11`).
 */
@Composable
fun Modifier.gooseScrubGesture(
    datasetKey: DatasetKey,
    scrubHolder: GooseScrubStateHolder,
    prepared: PreparedChart,
    plotXProvider: () -> PlotX,
    preservePinOnDragRelease: Boolean = true,
    onSelectionChanged: (prev: ChartHit?, next: ChartHit?, isPin: Boolean) -> Unit = { _, _, _ -> },
): Modifier {
    val scope = rememberCoroutineScope()
    val viewConfig = LocalViewConfiguration.current
    val currentPrepared by rememberUpdatedState(prepared)
    val currentPlotProvider by rememberUpdatedState(plotXProvider)
    val currentOnChanged by rememberUpdatedState(onSelectionChanged)
    val currentKey by rememberUpdatedState(datasetKey)

    return this
        .systemGestureExclusion()
        .pointerInput(datasetKey) {
            val slopPx = viewConfig.touchSlop.toDouble()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val gestureId = scrubHolder.nextGesture()
                val key = currentKey
                val plot = currentPlotProvider()
                val downTime = System.currentTimeMillis()
                scrubHolder.dispatch(
                    event = ScrubEvent.Down(key, gestureId, down.position.x.toDouble(), down.position.y.toDouble(), downTime),
                    prepared = currentPrepared,
                    plot = plot,
                    slopPx = slopPx,
                    preservePinOnDragRelease = preservePinOnDragRelease,
                )

                var holdJob: Job? = scope.launch {
                    delay(ScrubArbiter.HOLD_ENGAGE_MS)
                    val prevHit = scrubHolder.state.activeHit
                    val res = scrubHolder.dispatch(
                        event = ScrubEvent.HoldTimeout(key, gestureId, System.currentTimeMillis()),
                        prepared = currentPrepared,
                        plot = currentPlotProvider(),
                        slopPx = slopPx,
                        preservePinOnDragRelease = preservePinOnDragRelease,
                    )
                    if (res.state.isDragging) {
                        currentOnChanged(prevHit, res.state.activeHit, false)
                    }
                }

                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
                        if (!change.pressed) {
                            holdJob?.cancel()
                            val prevHit = scrubHolder.state.activeHit
                            val wasPending = scrubHolder.state.mode is ScrubMode.Pending
                            val res = scrubHolder.dispatch(
                                event = ScrubEvent.Up(key, gestureId, change.position.x.toDouble(), change.position.y.toDouble()),
                                prepared = currentPrepared,
                                plot = currentPlotProvider(),
                                slopPx = slopPx,
                                preservePinOnDragRelease = preservePinOnDragRelease,
                            )
                            if (wasPending && res.state.isPinned) {
                                currentOnChanged(prevHit, res.state.activeHit, true)
                            }
                            break
                        }

                        val dx = abs(change.position.x - down.position.x)
                        val dy = abs(change.position.y - down.position.y)
                        if (dx > slopPx * ScrubArbiter.HORIZONTAL_SLOP_FACTOR || dy > slopPx * ScrubArbiter.HORIZONTAL_SLOP_FACTOR) {
                            holdJob?.cancel()
                        }

                        val prevHit = scrubHolder.state.activeHit
                        val res = scrubHolder.dispatch(
                            event = ScrubEvent.Move(
                                key = key,
                                gestureId = gestureId,
                                x = change.position.x.toDouble(),
                                y = change.position.y.toDouble(),
                                nowMs = System.currentTimeMillis(),
                            ),
                            prepared = currentPrepared,
                            plot = currentPlotProvider(),
                            slopPx = slopPx,
                            preservePinOnDragRelease = preservePinOnDragRelease,
                        )
                        if (res.consumeHorizontalChange) {
                            change.consume()
                            if (prevHit != res.state.activeHit) {
                                currentOnChanged(prevHit, res.state.activeHit, false)
                            }
                        } else if (res.state.mode is ScrubMode.Vertical) {
                            holdJob?.cancel()
                            break
                        }
                    }
                } finally {
                    holdJob?.cancel()
                    settleGestureExitIfNeeded(
                        scrubHolder = scrubHolder,
                        key = key,
                        gestureId = gestureId,
                        prepared = currentPrepared,
                        plot = currentPlotProvider(),
                        slopPx = slopPx,
                        preservePinOnDragRelease = preservePinOnDragRelease,
                    )
                }
            }
        }
}


@Composable
fun GooseScrubbableChart(
    series: GooseChartSeries,
    modifier: Modifier = Modifier,
    plotHeight: Dp = 148.dp,
    scrubHolder: GooseScrubStateHolder = rememberGooseScrubState(series.datasetKey),
    /** Draws the fixed readout line under the plot (see [showReadout]). Kept for call-site compatibility. */
    showHeader: Boolean = true,
    showRangeStrip: Boolean = true,
    expandToFillParent: Boolean = false,
    onJumpToDay: ((LocalDate) -> Unit)? = null,
    onZoomBucket: ((LocalDate) -> Unit)? = null,
    onActiveIndexChanged: ((Int?) -> Unit)? = null,
    customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)? = null,
    onEntryMarkTap: ((String) -> Unit)? = null,
    /** The one fixed readout line under the plot: rest line when idle, the scrubbed instant otherwise. */
    showReadout: Boolean = showHeader,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    val prepared = remember(series.datasetKey, series.points, series.canonicalDaily) {
        PreparedPointListChart(series.points, series.canonicalDaily)
    }
    LaunchedEffect(series.datasetKey) {
        scrubHolder.syncKey(series.datasetKey, prepared)
    }

    // Back clears pin before popping route (`1.5`)
    BackHandler(enabled = scrubHolder.state.isPinned) {
        scrubHolder.dismiss()
        onActiveIndexChanged?.invoke(null)
    }

    val activeHit = scrubHolder.state.activeHit
    val activeIdx: Int? = when (activeHit) {
        is ChartHit.DayCell -> if (series.isBucketedAggregate) null else activeHit.canonicalIndex
        is ChartHit.BucketCell -> activeHit.bucketIndex
        else -> null
    }
    LaunchedEffect(activeIdx) {
        onActiveIndexChanged?.invoke(activeIdx)
    }

    val activePoint = activeIdx?.let { series.points.getOrNull(it) }
    val activeReadout: ScrubReadout? = when {
        activeIdx != null && activePoint != null -> {
            customReadoutFor?.invoke(activeIdx, activePoint) ?: buildDefaultReadout(series, activePoint)
        }
        activeHit is ChartHit.DayCell && series.isBucketedAggregate -> {
            buildDailyHitReadout(series, activeHit)
        }
        else -> null
    }

    val domain = remember(series.datasetKey, series.explicitYDomain, series.points, series.overlaySeries, series.markStyle) {
        series.explicitYDomain ?: GooseChartMath.yDomain(
            series.points.flatMap { if (series.markStyle == ChartMarkStyle.RANGE_BAR) listOfNotNull(it.value, it.min, it.max) else listOfNotNull(it.value) } + series.overlaySeries.flatMap { ov -> ov.points.mapNotNull { it.value } },
            series.domainPolicy,
        )
    }
    val yTicks = remember(domain, series.explicitYTicks) {
        series.explicitYTicks ?: domain?.let { GooseChartMath.niceTicks(it, maxTicks = 4) }.orEmpty()
    }
    val stats = remember(series.datasetKey, series.windowStats, series.points) {
        series.windowStats ?: GooseChartMath.windowStatsFromPoints(series.points)
    }
    // Hoisted out of drawWithCache so scrub frames never rescan/resort daily cells or line runs (H2)
    val bucketEnvelopes = remember(series.datasetKey, series.points, series.canonicalDaily, series.isBucketedAggregate) {
        computeAllBucketWhiskerEnvelopes(
            points = series.points,
            canonicalDaily = series.canonicalDaily,
            isBucketedAggregate = series.isBucketedAggregate,
        )
    }
    val lineSegmentIndexRuns = remember(series.datasetKey, series.points, series.markStyle) {
        if (series.markStyle == ChartMarkStyle.LINE || series.markStyle == ChartMarkStyle.LINE_WITH_DOTS || series.markStyle == ChartMarkStyle.AREA) {
            GooseChartMath.lineSegmentIndices(series.points)
        } else {
            emptyList()
        }
    }
    val secDomain = remember(series.datasetKey, series.secondaryPoints, series.secondaryLabel, domain, yTicks) {
        if (series.secondaryLabel == "Active" && series.datasetKey.metricKey == "caloriesBurned") {
            domain
        } else if (series.secondaryPoints.isNotEmpty()) {
            val rawVals = series.secondaryPoints.mapNotNull { it.value?.takeIf(Double::isFinite) }
            if (rawVals.isEmpty()) null else snapSecondaryDomainToGridlines(rawVals, yTicks.size)
        } else null
    }

    // Snap secondary-axis ticks onto the exact normalized heights of primary gridlines (`A14`), never floating between rules.
    val secTicks = remember(secDomain, domain, yTicks, series.secondaryLabel, series.secondaryUnit) {
        if (secDomain != null && secDomain != domain && domain != null && series.secondaryLabel != null) {
            val gridPositions = if (yTicks.size >= 2) {
                yTicks.map { GooseChartMath.normalizedY(domain, it).coerceIn(0.0, 1.0) }.distinct()
            } else {
                listOf(0.0, 0.5, 1.0)
            }
            gridPositions.map { nY ->
                val secVal = secDomain.low + nY * (secDomain.high - secDomain.low)
                secVal to "${secVal.roundToInt()} ${series.secondaryUnit.orEmpty()}".trim()
            }
        } else emptyList()
    }
    val secTickMaxWidthPx = remember(secTicks, textMeasurer) {
        secTicks.maxOfOrNull { textMeasurer.measure(it.second, style = GooseType.Caption).size.width }?.toFloat() ?: 0f
    }

    val rightGutterPx = with(density) { 34.dp.toPx() }
    val plotGapPx = with(density) { 8.dp.toPx() }
    var canvasWidthPx by remember { mutableStateOf(0f) }
    val plotBounds = remember(canvasWidthPx, secTickMaxWidthPx, rightGutterPx, plotGapPx) {
        computePlotHorizontalBounds(canvasWidthPx, secTickMaxWidthPx, with(density) { 4.dp.toPx() }, rightGutterPx + plotGapPx)
    }
    val currentPlotX = if (canvasWidthPx > 0f) plotBounds else PlotX(0.0, 0.0)
    // Every layer that draws in plot coordinates starts after the gutter, so none of them repeats the arithmetic.
    val secGutter = with(density) { plotBounds.leftPx.toFloat().toDp() }

    val primaryColor = GooseColorResolver.resolve(series.colorRole, tokens)
    val zoneFillAlpha = ChartZoneBands.fillAlpha(LocalGoosePureOled.current)
    val yLabelStyle = remember(tokens) { GooseType.Caption.copy(color = tokens.contentTertiary) }
    val xLabelStyle = remember(tokens) { GooseType.Caption.copy(color = tokens.contentTertiary) }

    val summaryA11y = remember(series.title, series.restSummaryValue, stats) {
        val rangeDesc = if (stats != null) {
            ", range ${series.valueFormatter(stats.min)} to ${series.valueFormatter(stats.max)}"
        } else ""
        "${series.title}, ${series.restSummaryTag} ${series.restSummaryValue}$rangeDesc"
    }

    fun fireHaptic(prev: ChartHit?, next: ChartHit?, isPin: Boolean) {
        val prevI = (prev as? ChartHit.DayCell)?.canonicalIndex ?: (prev as? ChartHit.BucketCell)?.bucketIndex
        val nextI = (next as? ChartHit.DayCell)?.canonicalIndex ?: (next as? ChartHit.BucketCell)?.bucketIndex
        val kind = HapticTickPolicy.decide(
            prevIndex = prevI,
            nextIndex = nextI,
            totalCount = series.points.size,
            isGap = next?.isGap ?: true,
            isPinEvent = isPin,
            meaningfulTransition = true,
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
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Extended +12dp top/bottom gesture hit box (`1.1`, `4.4`)
        val plotBoxSizing = if (expandToFillParent) {
            Modifier.weight(1f).heightIn(min = 96.dp)
        } else {
            Modifier.height(plotHeight + 24.dp)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(plotBoxSizing)
                .onSizeChanged { canvasWidthPx = it.width.toFloat() }
                .semantics(mergeDescendants = true) {
                    contentDescription = activeReadout?.let {
                        "${it.primaryLabel}, ${it.valueText}, ${it.deltaOrTag.orEmpty()}"
                    } ?: summaryA11y
                    customActions = buildList {
                        add(
                            CustomAccessibilityAction("Previous point") {
                                scrubHolder.dispatch(ScrubEvent.SelectPrevious(series.datasetKey), prepared, currentPlotX, 8.0)
                                true
                            },
                        )
                        add(
                            CustomAccessibilityAction("Next point") {
                                scrubHolder.dispatch(ScrubEvent.SelectNext(series.datasetKey), prepared, currentPlotX, 8.0)
                                true
                            },
                        )
                        if (scrubHolder.state.isPinned) {
                            add(
                                CustomAccessibilityAction("Clear selection") {
                                    scrubHolder.dismiss()
                                    true
                                },
                            )
                        }
                    }
                }
                .gooseScrubGesture(
                    datasetKey = series.datasetKey,
                    scrubHolder = scrubHolder,
                    prepared = prepared,
                    plotXProvider = { currentPlotX },
                    preservePinOnDragRelease = true,
                    onSelectionChanged = ::fireHaptic,
                )
                .padding(vertical = 12.dp),
        ) {
            // Layer 1: Explicitly memoized static plot modifier (`===` identity across scrub recompositions)
            val staticPlotModifier = remember(
                series,
                domain,
                yTicks,
                bucketEnvelopes,
                lineSegmentIndexRuns,
                secDomain,
                secTicks,
                secGutter,
                primaryColor,
                tokens,
                yLabelStyle,
                textMeasurer,
                scrubHolder,
                zoneFillAlpha,
            ) {
                Modifier
                    .fillMaxSize()
                    .padding(start = secGutter)
                    .drawWithCache {
                        val rightGutter = 34.dp.toPx()
                        val plotGap = 8.dp.toPx()
                        val axisStartX = (size.width - rightGutter).coerceAtLeast(32f)
                        val plotW = (axisStartX - plotGap).coerceAtLeast(24f)
                        val topPad = 6.dp.toPx()
                        val botPad = 6.dp.toPx()
                        val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                        val dom = domain

                        val halfDp = 0.5.dp.toPx()
                        val point75Dp = 0.75.dp.toPx()
                        val point9Dp = 0.9.dp.toPx()
                        val oneDp = 1.dp.toPx()
                        val onePoint25Dp = 1.25.dp.toPx()
                        val onePoint5Dp = 1.5.dp.toPx()
                        val twoDp = 2.dp.toPx()
                        val twoPoint5Dp = 2.5.dp.toPx()
                        val twoPoint75Dp = 2.75.dp.toPx()
                        val threeDp = 3.dp.toPx()
                        val barCorner = CornerRadius(twoDp, twoDp)
                        val iqrCorner = CornerRadius(onePoint5Dp, onePoint5Dp)

                        val dashGrid = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 6.dp.toPx()))
                        val dashRule = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
                        val strokeBandOutline = Stroke(width = halfDp)
                        val strokeFallbackDash = Stroke(width = point75Dp, pathEffect = dashRule)
                        val strokeBarIqr = Stroke(width = 0.6.dp.toPx())
                        val strokeLineIqr = Stroke(width = halfDp)
                        val strokeLowConf = Stroke(width = onePoint25Dp)
                        val strokeLineMain = Stroke(width = onePoint5Dp, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        val strokeHollowDot = Stroke(width = onePoint25Dp)
                        val strokeOverlayDashed = Stroke(width = onePoint5Dp, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dashRule)
                        val strokeSecLine = Stroke(width = onePoint25Dp, cap = StrokeCap.Round, join = StrokeJoin.Round)

                        val zoneSpans = if (dom != null) ChartZoneBands.spans(series.zoneBands, dom) else emptyList()

                        fun yFor(v: Double): Float {
                            if (dom == null || !v.isFinite()) return topPad + plotH
                            val nY = GooseChartMath.normalizedY(dom, v).toFloat().coerceIn(0f, 1f)
                            return topPad + plotH * (1f - nY)
                        }

                        // Pre-measure Y-axis tick labels once per cache key (never in draw phase)
                        val yTickLayouts = if (dom != null) {
                            yTicks.map { tv ->
                                val gy = yFor(tv)
                                val measured = textMeasurer.measure(series.yFormatter(tv), style = yLabelStyle)
                                Triple(
                                    gy,
                                    measured,
                                    Offset(
                                        x = axisStartX + twoDp,
                                        y = (gy - measured.size.height / 2f).coerceIn(0f, (size.height - measured.size.height).coerceAtLeast(0f)),
                                    ),
                                )
                            }
                        } else emptyList()

                        // The second scale's tick labels sit in the gutter left of the plot (negative x in this frame).
                        val secTickLayouts = if (secDomain != null) {
                            val secLabelStyle = yLabelStyle.copy(color = tokens.contentPrimary.copy(alpha = 0.78f))
                            secTicks.map { (tv, text) ->
                                val gy = topPad + plotH * (1f - GooseChartMath.normalizedY(secDomain, tv).toFloat().coerceIn(0f, 1f))
                                val measured = textMeasurer.measure(text, style = secLabelStyle)
                                Pair(
                                    measured,
                                    Offset(
                                        -secGutter.toPx(),
                                        (gy - measured.size.height / 2f).coerceIn(0f, (size.height - measured.size.height).coerceAtLeast(0f)),
                                    ),
                                )
                            }
                        } else emptyList()

                        // Optional value above each bar when standalone (suppressed when overlaid lines or rules exist, `A14`)
                        val hasOverlaidTracesOrRules = series.secondaryPoints.isNotEmpty() ||
                            series.overlaySeries.isNotEmpty() ||
                            series.markers.isNotEmpty()
                        val barValueLayouts = if (series.showBarValues && !hasOverlaidTracesOrRules && series.points.size <= 12) {
                            series.points.map { pt ->
                                pt.value?.takeIf { pt.isMeasured }?.let {
                                    textMeasurer.measure(series.valueFormatter(it), style = yLabelStyle)
                                }
                            }
                        } else emptyList()

                        // Pre-build per-point band fill, personal outline, and dashed fallback paths once
                        val perPointFillPaths = ArrayList<Path>()
                        val perPointOutlinePaths = ArrayList<Path>()
                        var fallbackDashedPath: Path? = null
                        if (dom != null && series.baselineBand == null &&
                            series.perPointBands.size == series.points.size && series.points.isNotEmpty()
                        ) {
                            val slotW = plotW / series.points.size.toFloat()
                            val uppers = ArrayList<Offset>()
                            val lowers = ArrayList<Offset>()
                            val bandPoints = ArrayList<ChartPoint>()
                            fun flushBand() {
                                if (uppers.size >= 2) {
                                    val bp = Path().apply {
                                        moveTo(uppers.first().x, uppers.first().y)
                                        for (i in 1 until uppers.size) lineTo(uppers[i].x, uppers[i].y)
                                        for (i in lowers.lastIndex downTo 0) lineTo(lowers[i].x, lowers[i].y)
                                        close()
                                    }
                                    perPointFillPaths.add(bp)
                                    if (series.perPointBandsArePersonal) {
                                        val topLine = Path().apply {
                                            moveTo(uppers.first().x, uppers.first().y)
                                            for (i in 1 until uppers.size) lineTo(uppers[i].x, uppers[i].y)
                                        }
                                        val botLine = Path().apply {
                                            moveTo(lowers.first().x, lowers.first().y)
                                            for (i in 1 until lowers.size) lineTo(lowers[i].x, lowers[i].y)
                                        }
                                        perPointOutlinePaths.add(topLine)
                                        perPointOutlinePaths.add(botLine)
                                    }
                                } else if (uppers.size == 1) {
                                    val singlePt = bandPoints[0]
                                    val xL = if (singlePt.startFraction != null) {
                                        (singlePt.startFraction * plotW).toFloat().coerceIn(0f, plotW)
                                    } else {
                                        (uppers[0].x - slotW * 0.5f).coerceAtLeast(0f)
                                    }
                                    val xR = if (singlePt.endFraction != null) {
                                        (singlePt.endFraction * plotW).toFloat().coerceIn(0f, plotW)
                                    } else {
                                        (uppers[0].x + slotW * 0.5f).coerceAtMost(plotW)
                                    }
                                    val yT = uppers[0].y
                                    val yB = lowers[0].y
                                    if (yB > yT && xR > xL) {
                                        val rectPath = Path().apply {
                                            moveTo(xL, yT)
                                            lineTo(xR, yT)
                                            lineTo(xR, yB)
                                            lineTo(xL, yB)
                                            close()
                                        }
                                        perPointFillPaths.add(rectPath)
                                        if (series.perPointBandsArePersonal) {
                                            val edgePath = Path().apply {
                                                moveTo(xL, yT)
                                                lineTo(xR, yT)
                                                moveTo(xL, yB)
                                                lineTo(xR, yB)
                                            }
                                            perPointOutlinePaths.add(edgePath)
                                        }
                                    }
                                }
                                uppers.clear()
                                lowers.clear()
                                bandPoints.clear()
                            }
                            series.points.forEachIndexed { idx, pt ->
                                val b = series.perPointBands[idx]
                                if (b != null) {
                                    val px = (pt.xFraction * plotW).toFloat()
                                    uppers.add(Offset(px, yFor(b.second)))
                                    lowers.add(Offset(px, yFor(b.first)))
                                    bandPoints.add(pt)
                                } else {
                                    flushBand()
                                }
                            }
                            flushBand()

                            // Dashed population fallback ONLY across days where that day's prior baseline is untrusted
                            val fallback = series.fallbackDashedBand
                            if (fallback != null) {
                                val yTop = yFor(fallback.high)
                                val yBot = yFor(fallback.low)
                                if (yBot > yTop) {
                                    val fbPath = Path()
                                    var hasSegment = false
                                    var runStartIdx: Int? = null
                                    fun flushFallback(endIdx: Int) {
                                        val sIdx = runStartIdx ?: return
                                        val pStart = series.points[sIdx]
                                        val pEnd = series.points[endIdx]
                                        val x1 = ((pStart.startFraction ?: (sIdx.toDouble() / series.points.size)) * plotW).toFloat().coerceIn(0f, plotW)
                                        val x2 = ((pEnd.endFraction ?: ((endIdx + 1).toDouble() / series.points.size)) * plotW).toFloat().coerceIn(0f, plotW)
                                        if (x2 > x1) {
                                            fbPath.moveTo(x1, yTop)
                                            fbPath.lineTo(x2, yTop)
                                            fbPath.moveTo(x1, yBot)
                                            fbPath.lineTo(x2, yBot)
                                            hasSegment = true
                                        }
                                        runStartIdx = null
                                    }
                                    for (idx in series.points.indices) {
                                        if (series.perPointBands[idx] == null) {
                                            if (runStartIdx == null) runStartIdx = idx
                                        } else if (runStartIdx != null) {
                                            flushFallback(idx - 1)
                                        }
                                    }
                                    if (runStartIdx != null) flushFallback(series.points.lastIndex)
                                    if (hasSegment) fallbackDashedPath = fbPath
                                }
                            }
                        }

                        // Precompute line path segments for LINE / LINE_WITH_DOTS (gap-aware across missing runs, `C10`)
                        val lineSegments = ArrayList<Path>()
                        val connectedIndices = HashSet<Int>()
                        if (dom != null && lineSegmentIndexRuns.isNotEmpty()) {
                            for (seg in lineSegmentIndexRuns) {
                                if (seg.size >= 2) {
                                    val p = Path()
                                    seg.forEachIndexed { pos, idx ->
                                        val pt = series.points[idx]
                                        val px = (pt.xFraction * plotW).toFloat()
                                        val py = yFor(pt.value!!)
                                        if (pos == 0) p.moveTo(px, py) else p.lineTo(px, py)
                                        connectedIndices.add(idx)
                                    }
                                    lineSegments.add(p)
                                }
                            }
                        }

                        // Precompute secondary overlay path (e.g. Charge + HRV)
                        val secSegments = ArrayList<Path>()
                        if (secDomain != null) {
                            var curPath: Path? = null
                            var curCount = 0
                            series.secondaryPoints.forEach { pt ->
                                val v = pt.value
                                if (v != null && v.isFinite()) {
                                    val px = (pt.xFraction * plotW).toFloat()
                                    val py = topPad + plotH * (1f - GooseChartMath.normalizedY(secDomain, v).toFloat().coerceIn(0f, 1f))
                                    val p = curPath
                                    if (p == null) {
                                        curPath = Path().apply { moveTo(px, py) }
                                        curCount = 1
                                    } else {
                                        p.lineTo(px, py)
                                        curCount++
                                    }
                                } else {
                                    if (curPath != null && curCount >= 2) secSegments.add(curPath!!)
                                    curPath = null
                                    curCount = 0
                                }
                            }
                            if (curPath != null && curCount >= 2) secSegments.add(curPath!!)
                        }

                        // AREA fills: each connected run closed down to the x axis (cached with the line paths)
                        val areaPaths = ArrayList<Path>()
                        if (dom != null && series.markStyle == ChartMarkStyle.AREA) {
                            for (seg in lineSegmentIndexRuns) {
                                if (seg.size < 2) continue
                                val ap = Path()
                                seg.forEachIndexed { pos, idx ->
                                    val pt = series.points[idx]
                                    val px = (pt.xFraction * plotW).toFloat()
                                    if (pos == 0) ap.moveTo(px, topPad + plotH)
                                    ap.lineTo(px, yFor(pt.value!!))
                                }
                                ap.lineTo((series.points[seg.last()].xFraction * plotW).toFloat(), topPad + plotH)
                                ap.close()
                                areaPaths.add(ap)
                            }
                        }

                        // Overlaid series on the primary axes (Substances week: every compound on one plot)
                        val overlayPaths = ArrayList<Pair<Path, ChartOverlaySeries>>()
                        val overlayLoneDots = ArrayList<Pair<Offset, ChartOverlaySeries>>()
                        if (dom != null) {
                            for (ov in series.overlaySeries) {
                                for (seg in GooseChartMath.lineSegmentIndices(ov.points)) {
                                    if (seg.size >= 2) {
                                        val op = Path()
                                        seg.forEachIndexed { pos, idx ->
                                            val pt = ov.points[idx]
                                            val px = (pt.xFraction * plotW).toFloat()
                                            val py = yFor(pt.value!!)
                                            if (pos == 0) op.moveTo(px, py) else op.lineTo(px, py)
                                        }
                                        overlayPaths.add(op to ov)
                                    } else if (seg.size == 1) {
                                        val pt = ov.points[seg[0]]
                                        overlayLoneDots.add(Offset((pt.xFraction * plotW).toFloat(), yFor(pt.value!!)) to ov)
                                    }
                                }
                            }
                        }

                        val slotW = if (series.points.isNotEmpty()) plotW / series.points.size.toFloat() else plotW
                        val barW = (slotW * 0.48f).coerceIn(twoPoint5Dp, 11.dp.toPx())
                        val barCapHalf = (barW * 0.55f).coerceIn(2.25.dp.toPx(), 4.5.dp.toPx())
                        val barIqrW = (barW * 1.15f).coerceIn(3.5.dp.toPx(), 11.dp.toPx())
                        val barMedHalf = (barW * 0.62f).coerceIn(twoPoint5Dp, 5.5.dp.toPx())
                        val zeroY = if (series.markStyle == ChartMarkStyle.SIGNED_BAR) yFor(0.0) else (topPad + plotH)
                        val whiskerW = (slotW * 0.40f).coerceIn(threeDp, 7.dp.toPx())
                        val lineCapHalf = (whiskerW * 0.45f).coerceIn(1.75.dp.toPx(), 3.5.dp.toPx())
                        val lineMedHalf = (whiskerW * 0.62f).coerceIn(2.25.dp.toPx(), 4.5.dp.toPx())
                        val targetY = if (dom != null && series.targetLineValue != null) yFor(series.targetLineValue) else null
                        val bandFillColor = if (series.perPointBandsArePersonal) tokens.chartBandOptimal else tokens.surfaceSlabWash
                        val markerPillCorner = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                        val markerDraws = if (series.markers.isNotEmpty()) {
                            prepareChartMarkerDrawSpecs(
                                markers = series.markers,
                                plotW = plotW,
                                topPad = topPad,
                                padH = 5.dp.toPx(),
                                padV = 2.dp.toPx(),
                                minGapPx = 4.dp.toPx(),
                                tokens = tokens,
                                textMeasurer = textMeasurer,
                            )
                        } else emptyList()
                        val longitudinalDraw = series.longitudinalOverlay?.let { ov ->
                            prepareLongitudinalOverlayDraw(
                                overlay = ov,
                                plotW = plotW,
                                topPad = topPad,
                                plotH = plotH,
                                oneDp = oneDp,
                                onePoint5Dp = onePoint5Dp,
                                threeDp = threeDp,
                                tokens = tokens,
                            )
                        }

                        onDrawBehind {
                            val drawActiveHit = scrubHolder.state.activeHit
                            val drawActiveIdx: Int? = when (drawActiveHit) {
                                is ChartHit.DayCell -> if (series.isBucketedAggregate) null else drawActiveHit.canonicalIndex
                                is ChartHit.BucketCell -> drawActiveHit.bucketIndex
                                else -> null
                            }

                            // 0. Heart-rate zone tints, each with a 0.5 dp rule on its boundaries, behind the grid and everything else.
                            for ((zone, top, bottom) in zoneSpans) {
                                val color = tokens.zoneColors.getOrElse(zone - 1) { tokens.contentTertiary }
                                val yTop = topPad + plotH * top.toFloat()
                                val yBot = topPad + plotH * bottom.toFloat()
                                drawRect(color.copy(alpha = zoneFillAlpha), Offset(0f, yTop), Size(plotW, yBot - yTop))
                                drawLine(color.copy(alpha = ChartZoneBands.RULE_ALPHA), Offset(0f, yTop), Offset(plotW, yTop), halfDp)
                                drawLine(color.copy(alpha = ChartZoneBands.RULE_ALPHA), Offset(0f, yBot), Offset(plotW, yBot), halfDp)
                            }

                            // 1. Horizontal grid rules + pre-measured right-gutter Y labels
                            for (idx in yTickLayouts.indices) {
                                val (gy, measured, labelPos) = yTickLayouts[idx]
                                drawLine(
                                    color = tokens.borderHairline,
                                    start = Offset(0f, gy),
                                    end = Offset(plotW, gy),
                                    strokeWidth = halfDp,
                                    pathEffect = if (idx == 0) null else dashGrid,
                                )
                                drawText(
                                    textLayoutResult = measured,
                                    topLeft = labelPos,
                                )
                            }

                            // 2. Baseline / Personal normal band (cached paths, zero per-frame allocations)
                            if (dom != null) {
                                val band = series.baselineBand
                                if (band != null) {
                                    val yTop = yFor(band.high)
                                    val yBot = yFor(band.low)
                                    if (yBot > yTop) {
                                        if (band.isDashedOutline) {
                                            drawLine(tokens.borderGridRule, Offset(0f, yTop), Offset(plotW, yTop), point75Dp, pathEffect = dashRule)
                                            drawLine(tokens.borderGridRule, Offset(0f, yBot), Offset(plotW, yBot), point75Dp, pathEffect = dashRule)
                                        } else {
                                            drawRect(
                                                color = if (band.isPersonalRange) tokens.chartBandOptimal else tokens.surfaceSlabWash,
                                                topLeft = Offset(0f, yTop),
                                                size = Size(plotW, yBot - yTop),
                                            )
                                            if (band.isPersonalRange) {
                                                drawLine(tokens.borderGridRule, Offset(0f, yTop), Offset(plotW, yTop), halfDp)
                                                drawLine(tokens.borderGridRule, Offset(0f, yBot), Offset(plotW, yBot), halfDp)
                                            }
                                        }
                                    }
                                } else {
                                    for (i in perPointFillPaths.indices) {
                                        drawPath(perPointFillPaths[i], color = bandFillColor)
                                    }
                                    for (i in perPointOutlinePaths.indices) {
                                        drawPath(perPointOutlinePaths[i], color = tokens.borderGridRule, style = strokeBandOutline)
                                    }
                                    val fb = fallbackDashedPath
                                    if (fb != null) {
                                        drawPath(fb, color = tokens.borderGridRule, style = strokeFallbackDash)
                                    }
                                }
                            }

                            // 3. Target line (e.g. 8h sleep target or 0.0 zero rule)
                            if (targetY != null) {
                                drawLine(
                                    color = primaryColor.copy(alpha = 0.65f),
                                    start = Offset(0f, targetY),
                                    end = Offset(plotW, targetY),
                                    strokeWidth = point75Dp,
                                    pathEffect = dashRule,
                                )
                            }

                            // 3b. Longitudinal PK / Regimen exposure overlay (Layer 1 behind primary trace, zero vertical gradients)
                            if (longitudinalDraw != null) {
                                drawLongitudinalOverlay(
                                    spec = longitudinalDraw,
                                    topPad = topPad,
                                    plotH = plotH,
                                    oneDp = oneDp,
                                    tokens = tokens,
                                )
                            }

                            // 4. Series marks (zero gradients, zero draw-phase allocations!)
                            if (dom != null && series.points.isNotEmpty()) {
                                when (series.markStyle) {
                                    ChartMarkStyle.BAR, ChartMarkStyle.SIGNED_BAR -> {
                                        for (idx in series.points.indices) {
                                            val pt = series.points[idx]
                                            val cx = (pt.xFraction * plotW).toFloat()
                                            val isDim = (drawActiveIdx != null && drawActiveIdx != idx) ||
                                                (drawActiveIdx == null && drawActiveHit is ChartHit.DayCell && series.isBucketedAggregate)
                                            if (pt.isMeasured && pt.value != null) {
                                                val baseColor = when {
                                                    series.colorRole == GooseChartColorRole.RECOVERY -> tokens.forRecovery(pt.value)
                                                    series.markStyle == ChartMarkStyle.SIGNED_BAR && pt.value < 0.0 -> tokens.signalWarning
                                                    else -> primaryColor
                                                }
                                                val alpha = if (isDim) 0.42f else 1f
                                                val topY = yFor(pt.value)
                                                val rectTop = minOf(topY, zeroY)
                                                val rectH = abs(zeroY - topY).coerceAtLeast(twoDp)

                                                // Min-Max + IQR + Median-cap whiskers on bucketed series (`6M` / `1Y` / `ALL`)
                                                val env = bucketEnvelopes.getOrNull(idx)
                                                if (env != null) {
                                                    val wTop = yFor(env.max)
                                                    val wBot = yFor(env.min)
                                                    val wColor = baseColor.copy(alpha = alpha * 0.58f)
                                                    drawLine(wColor, Offset(cx, wTop), Offset(cx, wBot), oneDp)
                                                    drawLine(wColor, Offset(cx - barCapHalf, wTop), Offset(cx + barCapHalf, wTop), oneDp)
                                                    drawLine(wColor, Offset(cx - barCapHalf, wBot), Offset(cx + barCapHalf, wBot), oneDp)

                                                    if (env.q1 != null && env.q3 != null && env.q3 > env.q1 + 1e-6) {
                                                        val iqrTop = yFor(env.q3)
                                                        val iqrBot = yFor(env.q1)
                                                        val iqrH = (iqrBot - iqrTop).coerceAtLeast(onePoint5Dp)
                                                        drawRoundRect(
                                                            color = baseColor.copy(alpha = alpha * 0.24f),
                                                            topLeft = Offset(cx - barIqrW / 2f, iqrTop),
                                                            size = Size(barIqrW, iqrH),
                                                            cornerRadius = iqrCorner,
                                                        )
                                                        drawRoundRect(
                                                            color = baseColor.copy(alpha = alpha * 0.52f),
                                                            topLeft = Offset(cx - barIqrW / 2f, iqrTop),
                                                            size = Size(barIqrW, iqrH),
                                                            cornerRadius = iqrCorner,
                                                            style = strokeBarIqr,
                                                        )
                                                    }
                                                }

                                                if (pt.quality == PointQuality.LOW_CONFIDENCE) {
                                                    drawRoundRect(
                                                        color = baseColor.copy(alpha = alpha),
                                                        topLeft = Offset(cx - barW / 2f, rectTop),
                                                        size = Size(barW, rectH),
                                                        cornerRadius = barCorner,
                                                        style = strokeLowConf,
                                                    )
                                                } else {
                                                    drawRoundRect(
                                                        color = baseColor.copy(alpha = alpha),
                                                        topLeft = Offset(cx - barW / 2f, rectTop),
                                                        size = Size(barW, rectH),
                                                        cornerRadius = barCorner,
                                                    )
                                                }

                                                barValueLayouts.getOrNull(idx)?.let { tl ->
                                                    drawText(
                                                        textLayoutResult = tl,
                                                        topLeft = Offset(cx - tl.size.width / 2f, (rectTop - tl.size.height - twoDp).coerceAtLeast(0f)),
                                                    )
                                                }

                                                // Sharp median cap across the bucket body ONLY when real median exists (never fabricated from mean)
                                                val barMedian = env?.median
                                                if (barMedian != null) {
                                                    val medY = yFor(barMedian)
                                                    drawLine(
                                                        color = tokens.contentPrimary.copy(alpha = alpha * 0.88f),
                                                        start = Offset(cx - barMedHalf, medY),
                                                        end = Offset(cx + barMedHalf, medY),
                                                        strokeWidth = onePoint5Dp,
                                                        cap = StrokeCap.Round,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    ChartMarkStyle.LINE, ChartMarkStyle.LINE_WITH_DOTS, ChartMarkStyle.STEP, ChartMarkStyle.AREA -> {
                                        for (i in areaPaths.indices) {
                                            drawPath(areaPaths[i], color = primaryColor.copy(alpha = 0.18f))
                                        }
                                        // Bucketed min-max whiskers + IQR slab + median cap behind line trace (`6M`/`1Y`/`ALL`)
                                        if (bucketEnvelopes.isNotEmpty()) {
                                            for (idx in series.points.indices) {
                                                val env = bucketEnvelopes.getOrNull(idx) ?: continue
                                                val pt = series.points[idx]
                                                val cx = (pt.xFraction * plotW).toFloat()
                                                val isActiveSlot = drawActiveIdx == idx
                                                val isDim = (drawActiveIdx != null && drawActiveIdx != idx) ||
                                                    (drawActiveIdx == null && drawActiveHit is ChartHit.DayCell && series.isBucketedAggregate)
                                                val wAlpha = when {
                                                    isActiveSlot -> 0.92f
                                                    isDim -> 0.34f
                                                    else -> 0.56f
                                                }
                                                val baseColor = if (pt.isOutOfRange) tokens.signalWarning else primaryColor
                                                val wTop = yFor(env.max)
                                                val wBot = yFor(env.min)
                                                drawLine(baseColor.copy(alpha = wAlpha * 0.72f), Offset(cx, wTop), Offset(cx, wBot), point9Dp)
                                                drawLine(baseColor.copy(alpha = wAlpha * 0.72f), Offset(cx - lineCapHalf, wTop), Offset(cx + lineCapHalf, wTop), point9Dp)
                                                drawLine(baseColor.copy(alpha = wAlpha * 0.72f), Offset(cx - lineCapHalf, wBot), Offset(cx + lineCapHalf, wBot), point9Dp)

                                                if (env.q1 != null && env.q3 != null && env.q3 > env.q1 + 1e-6) {
                                                    val iqrTop = yFor(env.q3)
                                                    val iqrBot = yFor(env.q1)
                                                    val iqrH = (iqrBot - iqrTop).coerceAtLeast(onePoint5Dp)
                                                    drawRoundRect(
                                                        color = baseColor.copy(alpha = wAlpha * 0.24f),
                                                        topLeft = Offset(cx - whiskerW / 2f, iqrTop),
                                                        size = Size(whiskerW, iqrH),
                                                        cornerRadius = iqrCorner,
                                                    )
                                                    drawRoundRect(
                                                        color = baseColor.copy(alpha = wAlpha * 0.48f),
                                                        topLeft = Offset(cx - whiskerW / 2f, iqrTop),
                                                        size = Size(whiskerW, iqrH),
                                                        cornerRadius = iqrCorner,
                                                        style = strokeLineIqr,
                                                    )
                                                }

                                                val lineMedian = env.median
                                                if (lineMedian != null) {
                                                    val medY = yFor(lineMedian)
                                                    drawLine(
                                                        color = tokens.contentPrimary.copy(alpha = wAlpha * 0.85f),
                                                        start = Offset(cx - lineMedHalf, medY),
                                                        end = Offset(cx + lineMedHalf, medY),
                                                        strokeWidth = onePoint25Dp,
                                                        cap = StrokeCap.Round,
                                                    )
                                                }
                                            }
                                        }

                                        for (i in lineSegments.indices) {
                                            drawPath(
                                                path = lineSegments[i],
                                                color = primaryColor,
                                                style = strokeLineMain,
                                            )
                                        }
                                        val drawAllDots = series.markStyle == ChartMarkStyle.LINE_WITH_DOTS
                                        for (idx in series.points.indices) {
                                            val pt = series.points[idx]
                                            if (!pt.isMeasured || pt.value == null) continue
                                            val isSingleton = idx !in connectedIndices
                                            if (drawAllDots || isSingleton || pt.isOutOfRange || pt.quality == PointQuality.WARMING_UP || pt.quality == PointQuality.IMPORTED) {
                                                val cx = (pt.xFraction * plotW).toFloat()
                                                val cy = yFor(pt.value)
                                                val dotColor = if (pt.isOutOfRange) tokens.signalWarning else primaryColor
                                                val hollow = pt.quality == PointQuality.WARMING_UP || pt.quality == PointQuality.IMPORTED || pt.quality == PointQuality.LOW_CONFIDENCE
                                                if (hollow) {
                                                    drawCircle(tokens.surfaceInstrument, radius = twoPoint75Dp, center = Offset(cx, cy))
                                                    drawCircle(dotColor, radius = twoPoint75Dp, center = Offset(cx, cy), style = strokeHollowDot)
                                                } else {
                                                    drawCircle(dotColor, radius = twoPoint5Dp, center = Offset(cx, cy))
                                                }
                                            }
                                            // Out-of-range 2dp x-axis ticks (`2.7`)
                                            if (pt.isOutOfRange) {
                                                val cx = (pt.xFraction * plotW).toFloat()
                                                drawLine(
                                                    color = tokens.signalWarning,
                                                    start = Offset(cx, topPad + plotH),
                                                    end = Offset(cx, topPad + plotH + threeDp),
                                                    strokeWidth = twoDp,
                                                )
                                            }
                                        }
                                    }
                                    ChartMarkStyle.RANGE_BAR -> {
                                        for (idx in series.points.indices) {
                                            val pt = series.points[idx]
                                            val v = pt.value
                                            if (!pt.isMeasured || v == null) continue
                                            val cx = (pt.xFraction * plotW).toFloat()
                                            val hi = yFor(pt.max ?: v)
                                            val lo = yFor(pt.min ?: v)
                                            val isDim = drawActiveIdx != null && drawActiveIdx != idx
                                            val a = if (isDim) 0.42f else 1f
                                            drawRoundRect(
                                                color = primaryColor.copy(alpha = a * 0.45f),
                                                topLeft = Offset(cx - barW / 2f, minOf(hi, lo)),
                                                size = Size(barW, abs(lo - hi).coerceAtLeast(twoDp)),
                                                cornerRadius = barCorner,
                                            )
                                            val vy = yFor(v)
                                            drawLine(primaryColor.copy(alpha = a), Offset(cx - barW / 2f, vy), Offset(cx + barW / 2f, vy), onePoint5Dp, cap = StrokeCap.Round)
                                        }
                                    }
                                    ChartMarkStyle.DOTS -> {
                                        for (idx in series.points.indices) {
                                            val pt = series.points[idx]
                                            if (!pt.isMeasured || pt.value == null) continue
                                            val cx = (pt.xFraction * plotW).toFloat()
                                            val cy = yFor(pt.value)
                                            drawCircle(primaryColor, radius = threeDp, center = Offset(cx, cy))
                                        }
                                    }
                                }
                            }

                            for ((measured, pos) in secTickLayouts) drawText(textLayoutResult = measured, topLeft = pos)

                            // 5. Secondary overlay trace (e.g. HRV over Charge)
                            for (i in secSegments.indices) {
                                drawPath(
                                    path = secSegments[i],
                                    color = tokens.contentPrimary.copy(alpha = 0.78f),
                                    style = strokeSecLine,
                                )
                            }

                            // 5b. Overlaid series on the shared axes (cached paths)
                            for (i in overlayPaths.indices) {
                                val (op, ov) = overlayPaths[i]
                                drawPath(
                                    path = op,
                                    color = GooseColorResolver.resolve(ov.colorRole, tokens),
                                    style = if (ov.dashed) strokeOverlayDashed else strokeLineMain,
                                )
                            }
                            for (i in overlayLoneDots.indices) {
                                val (c, ov) = overlayLoneDots[i]
                                drawCircle(GooseColorResolver.resolve(ov.colorRole, tokens), radius = twoPoint5Dp, center = c)
                            }

                            // 6. Multi-week dose-step / protocol markers (`series.markers`, Layer 1 cached)
                            if (markerDraws.isNotEmpty()) {
                                drawChartMarkers(
                                    markers = markerDraws,
                                    topPad = topPad,
                                    plotH = plotH,
                                    tokens = tokens,
                                    oneDp = oneDp,
                                    halfDp = halfDp,
                                    dashRule = dashRule,
                                    pillCorner = markerPillCorner,
                                    drawLabels = false,
                                )
                            }
                        }
                    }
            }
            Box(modifier = staticPlotModifier)

            // Layer 2: Explicitly memoized draw-phase-only crosshair & halo (`===` identity across scrub recompositions)
            val scrubOverlayModifier = remember(
                series,
                domain,
                secDomain,
                secGutter,
                primaryColor,
                tokens,
                scrubHolder,
            ) {
                Modifier
                    .fillMaxSize()
                    .padding(start = secGutter)
                    .drawWithCache {
                        val rightGutter = 34.dp.toPx()
                        val plotGap = 8.dp.toPx()
                        val plotW = (size.width - rightGutter - plotGap).coerceAtLeast(24f)
                        val topPad = 6.dp.toPx()
                        val botPad = 6.dp.toPx()
                        val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                        val minWidthPx = 6.dp.toPx()
                        val hGuideDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                        val oneDp = 1.dp.toPx()
                        val point75Dp = 0.75.dp.toPx()
                        val fourDp = 4.dp.toPx()
                        val fiveDp = 5.dp.toPx()
                        val fiveHalfDp = 5.5.dp.toPx()
                        val threeQuarterDp = 3.25.dp.toPx()
                        val threeDp = 3.dp.toPx()
                        val twoQuarterDp = 2.25.dp.toPx()
                        val isBarSeries = series.markStyle == ChartMarkStyle.BAR || series.markStyle == ChartMarkStyle.SIGNED_BAR
                        val dom = domain

                        onDrawBehind {
                            val drawHit = scrubHolder.state.activeHit
                            val drawIdx: Int? = when (drawHit) {
                                is ChartHit.DayCell -> if (series.isBucketedAggregate) null else drawHit.canonicalIndex
                                is ChartHit.BucketCell -> drawHit.bucketIndex
                                else -> null
                            }
                            val pt = drawIdx?.let { series.points.getOrNull(it) }
                            val activeXFraction: Double = when {
                                pt != null -> pt.xFraction
                                drawHit is ChartHit.DayCell && series.isBucketedAggregate &&
                                    series.canonicalDaily != null && series.canonicalDaily.cells.isNotEmpty() -> {
                                    val dayIdx = ChronoUnit.DAYS
                                        .between(series.canonicalDaily.window.start, drawHit.day)
                                        .toInt()
                                        .coerceIn(0, series.canonicalDaily.cells.lastIndex)
                                    ((dayIdx.toDouble() + 0.5) / series.canonicalDaily.cells.size.toDouble())
                                        .coerceIn(0.0, 1.0)
                                }
                                else -> return@onDrawBehind
                            }
                            val sx = floor((activeXFraction * plotW).toFloat()) + 0.5f

                            // Subtle vertical column highlight behind the active day/bucket slot
                            computeActiveSlotBoundsPx(
                                pt = pt,
                                activeHit = drawHit,
                                series = series,
                                plotW = plotW,
                                minWidthPx = minWidthPx,
                            )?.let { (colL, colR) ->
                                drawRect(
                                    color = tokens.surfaceSlabWash,
                                    topLeft = Offset(colL, topPad),
                                    size = Size((colR - colL).coerceAtLeast(1f), plotH),
                                )
                            }

                            // Pixel-snapped 1dp vertical crosshair
                            drawLine(
                                color = tokens.chartCrosshair,
                                start = Offset(sx, topPad),
                                end = Offset(sx, topPad + plotH),
                                strokeWidth = oneDp,
                            )

                            // Crisp dashed horizontal guide line from active point to Y-axis tick + active halo/cap
                            if (pt != null && dom != null && pt.isMeasured && pt.value != null) {
                                val nY = GooseChartMath.normalizedY(dom, pt.value).toFloat().coerceIn(0f, 1f)
                                val sy = topPad + plotH * (1f - nY)
                                val sySnap = floor(sy) + 0.5f
                                drawLine(
                                    color = tokens.chartCrosshair.copy(alpha = 0.65f),
                                    start = Offset(sx, sySnap),
                                    end = Offset(plotW + fourDp, sySnap),
                                    strokeWidth = point75Dp,
                                    pathEffect = hGuideDash,
                                )
                                // Calibrated axis tick notch pointing at right-gutter Y labels
                                drawLine(
                                    color = tokens.contentPrimary.copy(alpha = 0.80f),
                                    start = Offset(plotW + oneDp, sySnap),
                                    end = Offset(plotW + fourDp, sySnap),
                                    strokeWidth = oneDp,
                                )

                                if (!isBarSeries) {
                                    val dotColor = if (pt.isOutOfRange) tokens.signalWarning else primaryColor
                                    drawCircle(color = tokens.chartHaloKnockout, radius = fiveHalfDp, center = Offset(sx, sy))
                                    drawCircle(color = dotColor, radius = threeQuarterDp, center = Offset(sx, sy))
                                } else {
                                    val dotColor = when {
                                        series.colorRole == GooseChartColorRole.RECOVERY -> tokens.forRecovery(pt.value)
                                        series.markStyle == ChartMarkStyle.SIGNED_BAR && pt.value < 0.0 -> tokens.signalWarning
                                        else -> primaryColor
                                    }
                                    drawCircle(color = tokens.chartHaloKnockout, radius = fourDp, center = Offset(sx, sy))
                                    drawCircle(color = dotColor, radius = twoQuarterDp, center = Offset(sx, sy))
                                }
                            }

                            // Secondary series active halo
                            val secVal = pt?.secondaryValue
                            if (secVal != null && secVal.isFinite() && secDomain != null) {
                                val nY = GooseChartMath.normalizedY(secDomain, secVal).toFloat().coerceIn(0f, 1f)
                                val sy = topPad + plotH * (1f - nY)
                                drawCircle(color = tokens.chartHaloKnockout, radius = fiveDp, center = Offset(sx, sy))
                                drawCircle(color = tokens.contentPrimary, radius = threeDp, center = Offset(sx, sy))
                            }

                            // Longitudinal PK depot active halo
                            val depotPt = series.longitudinalOverlay?.nearestDepotPoint(activeXFraction.toFloat())
                            if (depotPt != null) {
                                val depotY = topPad + plotH * (1f - depotPt.peakNorm.coerceIn(0f, 1f))
                                drawCircle(color = tokens.chartHaloKnockout, radius = fiveDp, center = Offset(sx, depotY))
                                drawCircle(color = tokens.signalLabActive, radius = threeDp, center = Offset(sx, depotY))
                            }
                        }
                    }
            }
            Spacer(modifier = scrubOverlayModifier)
        }

        // Positioned X-axis ticks (cached text measurements & stable modifier identity across scrub recompositions)
        if (series.xTicks.isNotEmpty()) {
            val xTicksModifier = remember(series.xTicks, xLabelStyle, textMeasurer, secGutter) {
                Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .padding(start = secGutter)
                    .drawWithCache {
                        val rightGutter = 34.dp.toPx()
                        val plotGap = 8.dp.toPx()
                        val plotW = (size.width - rightGutter - plotGap).coerceAtLeast(24f)
                        val placed = series.xTicks.sortedBy { it.fraction }.map { tick ->
                            val measured = textMeasurer.measure(tick.label, style = xLabelStyle)
                            val rawX = (tick.fraction * plotW).toFloat() - measured.size.width / 2f
                            val clampedX = rawX.coerceIn(0f, (plotW - measured.size.width).coerceAtLeast(0f))
                            measured to Offset(clampedX, 0f)
                        }
                        // Labels closer than 8 dp read as one run, so some are dropped on a narrow plot or at a large
                        // font scale.
                        val tickLayouts = nonCollidingTickIndices(
                            placed.map { (measured, at) -> at.x to measured.size.width.toFloat() }, GooseSpacing.S8.toPx(),
                        ).map { placed[it] }
                        onDrawBehind {
                            for (i in tickLayouts.indices) {
                                val (measured, pos) = tickLayouts[i]
                                drawText(measured, topLeft = pos)
                            }
                        }
                    }
            }
            Spacer(modifier = xTicksModifier)
        }

        if (series.markers.any { it.label.isNotBlank() }) {
            GooseChartMarkLane(markers = series.markers, leftInset = secGutter)
        }

        // Entry marks (logged doses) are a lane UNDER the plot on the same x-range as the points: fraction of plotW
        // from the left edge. Nothing is drawn over the data.
        if (series.entryMarks.isNotEmpty() && onEntryMarkTap != null && currentPlotX.isValid) {
            ChartEntryMarkLayer(
                marks = series.entryMarks,
                plotWidthPx = currentPlotX.widthPx.toFloat(),
                onTap = onEntryMarkTap,
                modifier = Modifier.padding(start = secGutter),
            )
        }

        if (showReadout) {
            Spacer(Modifier.height(GooseSpacing.S8))
            GooseChartHudHeader(
                kicker = series.kicker,
                kickerColor = if (series.colorRole == GooseChartColorRole.RECOVERY) {
                    tokens.forRecovery(stats?.avg)
                } else primaryColor,
                title = series.title,
                restValue = series.restSummaryValue,
                restTag = series.restSummaryTag,
                restLegend = chartReadoutLegend(series),
                activeReadout = activeReadout,
                isPinned = scrubHolder.state.isPinned,
                supportsNudge = series.supportsNudge || (series.isBucketedAggregate && series.points.size >= 2),
                onNudgePrev = {
                    val prev = scrubHolder.state.activeHit
                    val res = scrubHolder.dispatch(ScrubEvent.SelectPrevious(series.datasetKey), prepared, currentPlotX, 8.0)
                    fireHaptic(prev, res.state.activeHit, false)
                },
                onNudgeNext = {
                    val prev = scrubHolder.state.activeHit
                    val res = scrubHolder.dispatch(ScrubEvent.SelectNext(series.datasetKey), prepared, currentPlotX, 8.0)
                    fireHaptic(prev, res.state.activeHit, false)
                },
                onClearPin = { scrubHolder.dismiss() },
                onActionClick = {
                    val targetDay = activeReadout?.actionDay
                    if (targetDay != null) {
                        if (series.isBucketedAggregate && activeHit is ChartHit.BucketCell && onZoomBucket != null) {
                            scrubHolder.dismiss()
                            onZoomBucket(targetDay)
                        } else if (onJumpToDay != null) {
                            // Keep the pin: Back from the dated Day visit returns to this reading.
                            onJumpToDay(targetDay)
                        }
                    }
                },
            )
        }


        if (showRangeStrip) {
            GooseRangeStrip(
                minText = stats?.let { series.valueFormatter(it.min) },
                avgText = stats?.let { series.valueFormatter(it.avg) },
                maxText = stats?.let { series.valueFormatter(it.max) },
                overrideText = series.rangeStripLabel,
            )
        }
    }
}

/** Snaps secondary axis bounds to clean round steps matching the primary gridline interval count (`A14`). */
internal fun snapSecondaryDomainToGridlines(values: List<Double>, primaryTickCount: Int): YAxisDomain {
    val rawMin = values.min()
    val rawMax = values.max()
    val rawSpan = (rawMax - rawMin).coerceAtLeast(10.0)
    val pad = (rawSpan * 0.12).coerceAtLeast(5.0)
    val intervals = (primaryTickCount - 1).coerceIn(2, 4)
    val targetMin = if (rawMin >= 0.0) (rawMin - pad).coerceAtLeast(0.0) else rawMin - pad
    val targetMax = rawMax + pad
    val rawStep = ((targetMax - targetMin) / intervals).coerceAtLeast(5.0)
    val niceStep = when {
        rawStep <= 5.0 -> 5.0
        rawStep <= 10.0 -> 10.0
        rawStep <= 15.0 -> 15.0
        rawStep <= 20.0 -> 20.0
        rawStep <= 25.0 -> 25.0
        rawStep <= 50.0 -> 50.0
        else -> kotlin.math.ceil(rawStep / 25.0) * 25.0
    }
    val lo = kotlin.math.floor(targetMin / niceStep) * niceStep
    val stepsNeeded = kotlin.math.ceil((targetMax - lo) / (intervals * niceStep)).coerceAtLeast(1.0)
    val hi = lo + intervals * niceStep * stepsNeeded
    return YAxisDomain(lo, hi)
}

internal const val MAJOR_CHART_READOUT_TAG = "goose_major_chart_readout"

/** Live scrub or rest legend readout rendered inside `GooseMajorInstrument`'s `readout` slot (`A5`). */
@Composable
fun GooseMajorChartReadout(
    series: GooseChartSeries,
    scrubHolder: GooseScrubStateHolder,
    modifier: Modifier = Modifier,
    onJumpToDay: ((LocalDate) -> Unit)? = null,
    onZoomBucket: ((LocalDate) -> Unit)? = null,
    customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val haptics = LocalHapticFeedback.current
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }
    val prepared = remember(series.datasetKey, series.points, series.canonicalDaily) {
        PreparedPointListChart(series.points, series.canonicalDaily)
    }
    val stats = remember(series.datasetKey, series.windowStats, series.points) {
        series.windowStats ?: GooseChartMath.windowStatsFromPoints(series.points)
    }
    val primaryColor = GooseColorResolver.resolve(series.colorRole, tokens)
    val activeHit = scrubHolder.state.activeHit
    val activeIdx: Int? = when (activeHit) {
        is ChartHit.DayCell -> if (series.isBucketedAggregate) null else activeHit.canonicalIndex
        is ChartHit.BucketCell -> activeHit.bucketIndex
        else -> null
    }
    val activePoint = activeIdx?.let { series.points.getOrNull(it) }
    val activeReadout: ScrubReadout? = when {
        activeIdx != null && activePoint != null -> {
            customReadoutFor?.invoke(activeIdx, activePoint) ?: buildDefaultReadout(series, activePoint)
        }
        activeHit is ChartHit.DayCell && series.isBucketedAggregate -> {
            buildDailyHitReadout(series, activeHit)
        }
        else -> null
    }
    fun fireNudgeHaptic(prev: ChartHit?, next: ChartHit?) {
        if (prev != next && hapticsEnabled) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    Box(modifier.fillMaxWidth().testTag(MAJOR_CHART_READOUT_TAG)) {
        GooseChartHudHeader(
            kicker = series.kicker,
            kickerColor = if (series.colorRole == GooseChartColorRole.RECOVERY) {
                tokens.forRecovery(stats?.avg)
            } else primaryColor,
            title = series.title,
            restValue = series.restSummaryValue,
            restTag = series.restSummaryTag,
            restLegend = chartReadoutLegend(series),
            activeReadout = activeReadout,
            isPinned = scrubHolder.state.isPinned,
            supportsNudge = series.supportsNudge || (series.isBucketedAggregate && series.points.size >= 2),
            onNudgePrev = {
                val prev = scrubHolder.state.activeHit
                val res = scrubHolder.dispatch(ScrubEvent.SelectPrevious(series.datasetKey), prepared, PlotX(0.0, 0.0), 8.0)
                fireNudgeHaptic(prev, res.state.activeHit)
            },
            onNudgeNext = {
                val prev = scrubHolder.state.activeHit
                val res = scrubHolder.dispatch(ScrubEvent.SelectNext(series.datasetKey), prepared, PlotX(0.0, 0.0), 8.0)
                fireNudgeHaptic(prev, res.state.activeHit)
            },
            onClearPin = { scrubHolder.dismiss() },
            onActionClick = {
                val targetDay = activeReadout?.actionDay
                if (targetDay != null) {
                    if (series.isBucketedAggregate && activeHit is ChartHit.BucketCell && onZoomBucket != null) {
                        scrubHolder.dismiss()
                        onZoomBucket(targetDay)
                    } else if (onJumpToDay != null) {
                        onJumpToDay(targetDay)
                    }
                }
            },
        )
    }
}

private fun buildDailyHitReadout(
    series: GooseChartSeries,
    hit: ChartHit.DayCell,
): ScrubReadout {
    val isGap = !hit.state.isScorable
    val valueText = hit.numericValue?.let { series.valueFormatter(it) } ?: "—"
    val tag = when (val st = hit.state) {
        ValueState.Missing, ValueState.Invalid -> "No data"
        ValueState.Unscored -> "UNSCORED"
        is ValueState.Excluded -> st.reason.label
        else -> null
    }
    return ScrubReadout(
        primaryLabel = formatDayLabel(hit.day, today = null).uppercase(Locale.US),
        contextLabel = series.kicker,
        valueText = valueText,
        deltaOrTag = tag,
        isGapOrMissing = isGap,
        isWarning = false,
        actionLabel = if (series.supportsDayJump) "OPEN DAY ›" else null,
        actionDay = hit.day,
    )
}

internal fun buildDefaultReadout(
    series: GooseChartSeries,
    pt: ChartPoint,
): ScrubReadout {
    val primaryLabel = when {
        series.isBucketedAggregate && pt.day != null && pt.endDay != null -> {
            val s = formatShortDayLabel(pt.day).uppercase(Locale.US)
            val e = formatShortDayLabel(pt.endDay).uppercase(Locale.US)
            "$s – $e · ${pt.observedDays} OF ${pt.expectedDays} ${series.coverageUnit}"
        }
        pt.day != null -> formatDayLabel(pt.day, today = null).uppercase(Locale.US)
        else -> pt.xKey.uppercase(Locale.US)
    }

    val contextLabel = buildString {
        append(series.kicker)
        if (pt.secondaryValue != null && series.secondaryLabel != null) {
            append(" · ${series.secondaryLabel} ${pt.secondaryValue.roundToInt()} ${series.secondaryUnit.orEmpty()}".trimEnd())
        }
    }

    val isGap = !pt.isMeasured || pt.value == null
    val valueText = if (isGap) "—" else series.valueFormatter(pt.value!!)
    val deltaOrTag = when {
        isGap -> pt.qualityTag ?: "No data"
        pt.qualityTag != null && pt.quality != PointQuality.SCORED -> pt.qualityTag
        series.isBucketedAggregate && pt.min != null && pt.max != null ->
            "${series.valueFormatter(pt.min)}–${series.valueFormatter(pt.max)}"
        else -> pt.deltaText ?: pt.qualityTag
    }

    val actionLabel = when {
        !series.supportsDayJump -> null
        series.isBucketedAggregate && pt.endDay != null -> "ZOOM ›"
        pt.day != null -> "OPEN DAY ›"
        else -> null
    }

    return ScrubReadout(
        primaryLabel = primaryLabel,
        contextLabel = contextLabel,
        valueText = valueText,
        deltaOrTag = deltaOrTag,
        isGapOrMissing = isGap,
        isWarning = pt.isOutOfRange,
        valueColorRole = if (series.colorRole == GooseChartColorRole.RECOVERY && !isGap) {
            GooseChartColorRole.RECOVERY
        } else null,
        actionLabel = actionLabel,
        actionDay = pt.endDay ?: pt.day,
    )
}

/**
 * Pure bucket distribution envelope (`min`, optional real `q1`/`median`/`q3`, `max`) derived
 * strictly from observed daily cells inside a bucketed aggregate (`6M`, `1Y`, `ALL` 900d).
 * [median] is strictly `null` when fewer than 2 real daily observations are available (never
 * fabricated from the bucket mean).
 */
internal data class BucketWhiskerEnvelope(
    val min: Double,
    val q1: Double?,
    val median: Double?,
    val q3: Double?,
    val max: Double,
    val sampleCount: Int,
)

/**
 * Single-pass linear-indexed computation of [BucketWhiskerEnvelope] across all bucket points
 * so `6M`/`1Y`/`ALL` (900d) charts never rescan `canonicalDaily.cells` per bucket or per drag frame.
 */
internal fun computeAllBucketWhiskerEnvelopes(
    points: List<ChartPoint>,
    canonicalDaily: PreparedDailySeries?,
    isBucketedAggregate: Boolean,
): List<BucketWhiskerEnvelope?> {
    if (!isBucketedAggregate && points.none { it.min != null && it.max != null && it.max > it.min + 1e-6 }) {
        return emptyList()
    }
    // Pre-extract scorable daily cells once in chronological order
    val dailySorted: List<Pair<LocalDate, Double>> = canonicalDaily?.cells
        ?.mapNotNull { cell ->
            cell.state.numericValue?.takeIf { it.isFinite() }?.let { cell.day to it }
        }
        ?.sortedBy { it.first }
        .orEmpty()

    // Pre-group daily values into bucket indices in a single linear scan using sorted dates
    val perBucketValues: Array<MutableList<Double>?> = arrayOfNulls(points.size)
    if (dailySorted.isNotEmpty() && points.isNotEmpty()) {
        // Index buckets that have calendar spans in start-day order for O(N + B) two-pointer scan
        val indexedBuckets = points.mapIndexedNotNull { idx, pt ->
            val s = pt.day
            val e = pt.endDay
            if (pt.isMeasured && s != null && e != null && !e.isBefore(s)) Triple(idx, s, e) else null
        }.sortedBy { it.second }

        var cellCursor = 0
        for ((bucketIdx, startDay, endDay) in indexedBuckets) {
            while (cellCursor < dailySorted.size && dailySorted[cellCursor].first.isBefore(startDay)) {
                cellCursor++
            }
            var scan = cellCursor
            while (scan < dailySorted.size && !dailySorted[scan].first.isAfter(endDay)) {
                val list = perBucketValues[bucketIdx] ?: ArrayList<Double>().also { perBucketValues[bucketIdx] = it }
                list.add(dailySorted[scan].second)
                scan++
            }
        }
    }

    return points.mapIndexed { idx, pt ->
        buildBucketWhiskerEnvelopeFromObserved(pt, perBucketValues[idx].orEmpty())
    }
}

internal fun computeBucketWhiskerEnvelope(
    pt: ChartPoint,
    canonicalDaily: PreparedDailySeries?,
): BucketWhiskerEnvelope? {
    if (!pt.isMeasured) return null
    val startDay = pt.day
    val endDay = pt.endDay
    val observed = if (canonicalDaily != null && startDay != null && endDay != null && !endDay.isBefore(startDay)) {
        canonicalDaily.cells.mapNotNull { cell ->
            if (!cell.day.isBefore(startDay) && !cell.day.isAfter(endDay)) {
                cell.state.numericValue?.takeIf { it.isFinite() }
            } else {
                null
            }
        }
    } else {
        emptyList()
    }
    return buildBucketWhiskerEnvelopeFromObserved(pt, observed)
}

private fun buildBucketWhiskerEnvelopeFromObserved(
    pt: ChartPoint,
    rawObserved: List<Double>,
): BucketWhiskerEnvelope? {
    if (!pt.isMeasured) return null
    val value = pt.value?.takeIf { it.isFinite() } ?: return null
    val minV = pt.min?.takeIf { it.isFinite() } ?: return null
    val maxV = pt.max?.takeIf { it.isFinite() } ?: return null
    if (maxV <= minV + 1e-6) return null

    val observed = if (rawObserved.size >= 2) rawObserved.sorted() else rawObserved

    if (observed.size >= 4) {
        return BucketWhiskerEnvelope(
            min = minOf(minV, observed.first()),
            q1 = percentileLinear(observed, 0.25),
            median = percentileLinear(observed, 0.50),
            q3 = percentileLinear(observed, 0.75),
            max = maxOf(maxV, observed.last()),
            sampleCount = observed.size,
        )
    }
    if (observed.size >= 2) {
        return BucketWhiskerEnvelope(
            min = minOf(minV, observed.first()),
            q1 = null,
            median = percentileLinear(observed, 0.50),
            q3 = null,
            max = maxOf(maxV, observed.last()),
            sampleCount = observed.size,
        )
    }
    // Fewer than 2 real daily samples: keep real min/max whisker but NEVER fabricate median from bucket mean
    return BucketWhiskerEnvelope(
        min = minV,
        q1 = null,
        median = null,
        q3 = null,
        max = maxV,
        sampleCount = if (value.isFinite()) pt.observedDays.coerceAtLeast(1) else 0,
    )
}

internal fun percentileLinear(sorted: List<Double>, p: Double): Double {
    if (sorted.size == 1) return sorted[0]
    val pos = p.coerceIn(0.0, 1.0) * (sorted.size - 1).toDouble()
    val lo = floor(pos).toInt().coerceIn(0, sorted.lastIndex)
    val hi = (lo + 1).coerceAtMost(sorted.lastIndex)
    val frac = pos - lo.toDouble()
    return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
}

/**
 * Pure pixel-space column bounds `[leftPx, rightPx]` for the active inspection wash behind the
 * selected day or bucket slot, clamped cleanly inside `[0f, plotW]`.
 */
internal fun computeActiveSlotBoundsPx(
    pt: ChartPoint?,
    activeHit: ChartHit?,
    series: GooseChartSeries,
    plotW: Float,
    minWidthPx: Float,
): Pair<Float, Float>? {
    if (plotW <= 0f) return null
    val rawRange: Pair<Float, Float> = when {
        pt != null && pt.startFraction != null && pt.endFraction != null -> {
            (pt.startFraction.toFloat() * plotW) to (pt.endFraction.toFloat() * plotW)
        }
        pt != null && series.points.isNotEmpty() -> {
            val half = (plotW / series.points.size.toFloat()) * 0.5f
            val cx = (pt.xFraction * plotW).toFloat()
            (cx - half) to (cx + half)
        }
        activeHit is ChartHit.DayCell && series.isBucketedAggregate &&
            series.canonicalDaily != null && series.canonicalDaily.cells.isNotEmpty() -> {
            val count = series.canonicalDaily.cells.size.toDouble()
            val dayIdx = ChronoUnit.DAYS
                .between(series.canonicalDaily.window.start, activeHit.day)
                .toInt()
                .coerceIn(0, series.canonicalDaily.cells.lastIndex)
            ((dayIdx.toDouble() / count).toFloat() * plotW) to (((dayIdx + 1).toDouble() / count).toFloat() * plotW)
        }
        else -> return null
    }
    var left = rawRange.first.coerceIn(0f, plotW)
    var right = rawRange.second.coerceIn(0f, plotW)
    if (right < left) {
        val tmp = left; left = right; right = tmp
    }
    val targetW = minWidthPx.coerceAtMost(plotW)
    if (right - left < targetW) {
        val mid = (left + right) * 0.5f
        left = (mid - targetW * 0.5f).coerceIn(0f, (plotW - targetW).coerceAtLeast(0f))
        right = (left + targetW).coerceAtMost(plotW)
    }
    return left to right
}

/** Pure JVM layout result for one vertical `ChartMarker` hairline and optional non-overlapping top mono pill. */
internal data class ChartMarkerPillLayout(
    val markerIndex: Int,
    val hairlineX: Float,
    val pillLeft: Float,
    val pillWidth: Float,
    val showPill: Boolean,
)

/**
 * Pure greedy non-overlapping horizontal layout for `GooseChartSeries.markers` pills.
 * - Filters out non-finite fractions or non-positive `plotW`.
 * - Clamps hairlines and pills strictly within `[0f, plotW]`.
 * - Suppresses colliding pill labels (`< minGapPx`) while preserving every vertical hairline.
 */
internal fun computeChartMarkerPillLayouts(
    markers: List<ChartMarker>,
    plotW: Float,
    pillWidths: List<Float>,
    minGapPx: Float,
): List<ChartMarkerPillLayout> {
    if (markers.isEmpty() || !plotW.isFinite() || plotW <= 0f) return emptyList()
    val safeGap = minGapPx.coerceAtLeast(0f)
    val ordered = markers.mapIndexedNotNull { idx, marker ->
        if (!marker.fraction.isFinite()) return@mapIndexedNotNull null
        val hx = (marker.fraction.coerceIn(0.0, 1.0) * plotW.toDouble()).toFloat()
        idx to hx
    }.sortedBy { it.second }

    val out = ArrayList<ChartMarkerPillLayout>(ordered.size)
    var lastPillRight = Float.NEGATIVE_INFINITY
    for ((idx, hx) in ordered) {
        val marker = markers[idx]
        val w = pillWidths.getOrElse(idx) { 0f }.takeIf { it.isFinite() && it > 0f } ?: 0f
        if (marker.label.isBlank() || w <= 0f || w > plotW) {
            out.add(ChartMarkerPillLayout(idx, hx, 0f, 0f, showPill = false))
            continue
        }
        val pillLeft = (hx - w * 0.5f).coerceIn(0f, (plotW - w).coerceAtLeast(0f))
        val fits = lastPillRight == Float.NEGATIVE_INFINITY || pillLeft >= lastPillRight + safeGap
        if (fits) {
            lastPillRight = pillLeft + w
            out.add(ChartMarkerPillLayout(idx, hx, pillLeft, w, showPill = true))
        } else {
            out.add(ChartMarkerPillLayout(idx, hx, pillLeft, w, showPill = false))
        }
    }
    return out
}

private data class PreparedChartMarkerDraw(
    val hairlineX: Float,
    val color: Color,
    val pillTopLeft: Offset?,
    val pillSize: Size?,
    val textLayout: TextLayoutResult?,
    val textTopLeft: Offset?,
)

private fun prepareChartMarkerDrawSpecs(
    markers: List<ChartMarker>,
    plotW: Float,
    topPad: Float,
    padH: Float,
    padV: Float,
    minGapPx: Float,
    tokens: GooseTokens,
    textMeasurer: TextMeasurer,
): List<PreparedChartMarkerDraw> {
    if (markers.isEmpty() || plotW <= 0f) return emptyList()
    val measured = markers.map { m ->
        val color = if (m.isWarning) tokens.signalWarning else tokens.contentSecondary
        if (m.label.isBlank()) {
            null
        } else {
            textMeasurer.measure(m.label, style = GooseType.Caption.copy(color = color))
        }
    }
    val pillWidths = measured.map { tl -> if (tl != null) tl.size.width + padH * 2f else 0f }
    val layouts = computeChartMarkerPillLayouts(markers, plotW, pillWidths, minGapPx)
    return layouts.map { lay ->
        val m = markers[lay.markerIndex]
        val color = if (m.isWarning) tokens.signalWarning else tokens.contentSecondary
        val tl = if (lay.showPill) measured[lay.markerIndex] else null
        if (tl != null) {
            val pillH = tl.size.height + padV * 2f
            PreparedChartMarkerDraw(
                hairlineX = lay.hairlineX,
                color = color,
                pillTopLeft = Offset(lay.pillLeft, topPad),
                pillSize = Size(lay.pillWidth, pillH),
                textLayout = tl,
                textTopLeft = Offset(lay.pillLeft + padH, topPad + padV),
            )
        } else {
            PreparedChartMarkerDraw(
                hairlineX = lay.hairlineX,
                color = color,
                pillTopLeft = null,
                pillSize = null,
                textLayout = null,
                textTopLeft = null,
            )
        }
    }
}

private fun DrawScope.drawChartMarkers(
    markers: List<PreparedChartMarkerDraw>,
    topPad: Float,
    plotH: Float,
    tokens: GooseTokens,
    oneDp: Float,
    halfDp: Float,
    dashRule: PathEffect,
    pillCorner: CornerRadius,
    /** Draws each label as plain text at the top of the plot. Never boxed: a tag does not sit on the data. */
    drawLabels: Boolean = true,
) {
    for (i in markers.indices) {
        val m = markers[i]
        drawLine(
            color = m.color.copy(alpha = 0.65f),
            start = Offset(m.hairlineX, topPad),
            end = Offset(m.hairlineX, topPad + plotH),
            strokeWidth = oneDp,
            pathEffect = dashRule,
        )
        val pPos = m.pillTopLeft
        val pSize = m.pillSize
        val tl = m.textLayout
        val tPos = m.textTopLeft
        if (drawLabels && pPos != null && pSize != null && tl != null && tPos != null) {
            drawText(textLayoutResult = tl, topLeft = tPos)
        }
    }
}

/** Applies the shared chart's event markers to an interval plot with a full-width time axis. */
@Composable
internal fun chartMarkerOverlay(markers: List<ChartMarker>): Modifier {
    if (markers.isEmpty()) return Modifier
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    return remember(markers, tokens, measurer) {
        Modifier.drawWithCache {
            val specs = prepareChartMarkerDrawSpecs(markers, size.width, 0f, 5.dp.toPx(), 2.dp.toPx(),
                4.dp.toPx(), tokens, measurer)
            val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
            onDrawWithContent {
                drawContent()
                drawChartMarkers(specs, 0f, size.height, tokens, 1.dp.toPx(), 0.5.dp.toPx(), dash, CornerRadius.Zero)
            }
        }
    }
}

private data class PreparedRegimenSpanRect(
    val leftX: Float,
    val width: Float,
    val color: Color,
)

private data class PreparedLongitudinalOverlayDraw(
    val color: Color,
    val depotBandPath: Path?,
    val peakRailPath: Path?,
    val troughRailPath: Path?,
    val forecastPath: Path?,
    val seamX: Float?,
    val boundStroke: Stroke,
    val forecastStroke: Stroke,
    val spanRects: List<PreparedRegimenSpanRect>,
    val spanHeightPx: Float,
)

private fun prepareLongitudinalOverlayDraw(
    overlay: LongitudinalExposureOverlay,
    plotW: Float,
    topPad: Float,
    plotH: Float,
    oneDp: Float,
    onePoint5Dp: Float,
    threeDp: Float,
    tokens: GooseTokens,
): PreparedLongitudinalOverlayDraw? {
    if (plotW <= 0f || plotH <= 0f) return null
    val baseColor = GooseColorResolver.resolve(overlay.colorRole, tokens)
    fun yForNorm(norm: Float): Float = topPad + plotH * (1f - norm.coerceIn(0f, 1f))

    var depotBandPath: Path? = null
    var peakRailPath: Path? = null
    var troughRailPath: Path? = null
    val pts = overlay.depotPoints
    if (pts.size >= 2) {
        depotBandPath = Path().apply {
            pts.forEachIndexed { idx, p ->
                val px = p.xFraction.coerceIn(0f, 1f) * plotW
                val py = yForNorm(maxOf(p.troughNorm, p.peakNorm))
                if (idx == 0) moveTo(px, py) else lineTo(px, py)
            }
            for (idx in pts.lastIndex downTo 0) {
                val p = pts[idx]
                val px = p.xFraction.coerceIn(0f, 1f) * plotW
                val py = yForNorm(minOf(p.troughNorm, p.peakNorm))
                lineTo(px, py)
            }
            close()
        }
        peakRailPath = Path().apply {
            pts.forEachIndexed { idx, p ->
                val px = p.xFraction.coerceIn(0f, 1f) * plotW
                val py = yForNorm(maxOf(p.troughNorm, p.peakNorm))
                if (idx == 0) moveTo(px, py) else lineTo(px, py)
            }
        }
        troughRailPath = Path().apply {
            pts.forEachIndexed { idx, p ->
                val px = p.xFraction.coerceIn(0f, 1f) * plotW
                val py = yForNorm(minOf(p.troughNorm, p.peakNorm))
                if (idx == 0) moveTo(px, py) else lineTo(px, py)
            }
        }
    }

    val forecastPath = if (overlay.forecastPoints.size >= 2) {
        Path().apply {
            overlay.forecastPoints.forEachIndexed { idx, fp ->
                val px = fp.xFraction.coerceIn(0f, 1f) * plotW
                val py = yForNorm(fp.centralNorm)
                if (idx == 0) moveTo(px, py) else lineTo(px, py)
            }
        }
    } else null

    val seamX = if (overlay.showForecastSeam) {
        overlay.historyEndXFraction.coerceIn(0.05f, 0.98f) * plotW
    } else null

    val spanRects = overlay.regimenSpans.mapNotNull { span ->
        val x1 = span.startFraction.coerceIn(0f, 1f) * plotW
        val x2 = span.endFraction.coerceIn(0f, 1f) * plotW
        if (x2 > x1 + 0.5f) {
            PreparedRegimenSpanRect(x1, x2 - x1, GooseColorResolver.resolve(span.colorRole, tokens))
        } else null
    }

    if (depotBandPath == null && forecastPath == null && spanRects.isEmpty()) return null

    val dashBound = PathEffect.dashPathEffect(floatArrayOf(threeDp, threeDp))
    val dashForecast = PathEffect.dashPathEffect(floatArrayOf(threeDp * 1.6f, threeDp * 1.3f))
    return PreparedLongitudinalOverlayDraw(
        color = baseColor,
        depotBandPath = depotBandPath,
        peakRailPath = peakRailPath,
        troughRailPath = troughRailPath,
        forecastPath = forecastPath,
        seamX = seamX,
        boundStroke = Stroke(width = oneDp, pathEffect = dashBound, cap = StrokeCap.Round, join = StrokeJoin.Round),
        forecastStroke = Stroke(width = onePoint5Dp, pathEffect = dashForecast, cap = StrokeCap.Round),
        spanRects = spanRects,
        spanHeightPx = threeDp * 2f,
    )
}

private fun DrawScope.drawLongitudinalOverlay(
    spec: PreparedLongitudinalOverlayDraw,
    topPad: Float,
    plotH: Float,
    oneDp: Float,
    tokens: GooseTokens,
) {
    val spanY = topPad + plotH - spec.spanHeightPx
    for (i in spec.spanRects.indices) {
        val sr = spec.spanRects[i]
        drawRect(
            color = sr.color.copy(alpha = 0.14f),
            topLeft = Offset(sr.leftX, spanY),
            size = Size(sr.width, spec.spanHeightPx),
        )
        drawLine(
            color = sr.color.copy(alpha = 0.55f),
            start = Offset(sr.leftX, spanY),
            end = Offset(sr.leftX + sr.width, spanY),
            strokeWidth = oneDp,
        )
    }

    val sx = spec.seamX
    if (sx != null) {
        drawLine(
            color = tokens.borderGridRule,
            start = Offset(sx, topPad),
            end = Offset(sx, topPad + plotH),
            strokeWidth = oneDp,
        )
    }

    spec.depotBandPath?.let { drawPath(path = it, color = spec.color.copy(alpha = 0.16f)) }
    spec.peakRailPath?.let { drawPath(path = it, color = spec.color.copy(alpha = 0.50f), style = spec.boundStroke) }
    spec.troughRailPath?.let { drawPath(path = it, color = spec.color.copy(alpha = 0.50f), style = spec.boundStroke) }
    spec.forecastPath?.let { drawPath(path = it, color = spec.color.copy(alpha = 0.72f), style = spec.forecastStroke) }
}

/** The resting legend line: the series legend plus every marker label, so no label is lost when the lane cannot fit it. */
internal fun chartReadoutLegend(series: GooseChartSeries): String? {
    val labels = series.markers.map { it.label.trim() }.filter { it.isNotEmpty() }.distinct()
    val marks = if (labels.isEmpty()) null else labels.joinToString(" · ")
    return listOfNotNull(series.restLegendText?.takeIf { it.isNotBlank() }, marks).joinToString(" · ").ifBlank { null }
}

/**
 * The marks lane under the plot: each marker's label as plain text at its x position, in the marker's colour.
 * Labels that would touch are left out of the lane and stay in the readout's legend line ([chartReadoutLegend]).
 * [rightInset] is the plot's right gutter plus gap (a full-width plot passes zero).
 */
@Composable
internal fun GooseChartMarkLane(markers: List<ChartMarker>, rightInset: Dp = 42.dp, leftInset: Dp = 0.dp) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val style = remember(tokens) { GooseType.Caption.copy(color = tokens.contentSecondary) }
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(24.dp)
            .padding(start = leftInset)
            .drawWithCache {
                val plotW = (size.width - rightInset.toPx()).coerceAtLeast(24f)
                val measured = markers.map { m ->
                    if (m.label.isBlank()) null else measurer.measure(m.label, style = style)
                }
                val layouts = computeChartMarkerPillLayouts(
                    markers = markers,
                    plotW = plotW,
                    pillWidths = measured.map { it?.size?.width?.toFloat() ?: 0f },
                    minGapPx = 8.dp.toPx(),
                )
                onDrawBehind {
                    for (lay in layouts) {
                        val m = markers[lay.markerIndex]
                        val color = if (m.isWarning) tokens.signalWarning else tokens.contentSecondary
                        val tl = measured[lay.markerIndex]
                        if (lay.showPill && tl != null) {
                            drawText(tl, color = color, topLeft = Offset(lay.pillLeft, 6.dp.toPx()))
                        }
                    }
                }
            },
    )
}

/** Dots on a chart's plot for [ChartEntryMark]s, each a 48x48 dp accessible tap target (`A12`). */
@Composable
private fun ChartEntryMarkLayer(
    marks: List<ChartEntryMark>,
    plotWidthPx: Float,
    onTap: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    Box(modifier.fillMaxWidth().height(48.dp)) {
        for (mark in marks) {
            val xPx = (mark.fraction.coerceIn(0.0, 1.0) * plotWidthPx).toInt()
            val halfTargetPx = with(density) { 24.dp.roundToPx() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(xPx - halfTargetPx, 0) }
                    .size(48.dp)
                    .semantics { contentDescription = mark.description }
                    .goosePressable(pressedScale = 0.9f, role = Role.Button) { onTap(mark.tapKey) },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Column(
                    modifier = Modifier.padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    for (id in mark.entryIds.distinct().take(3)) {
                        Box(
                            Modifier.size(6.dp).clip(CircleShape)
                                .background(GooseCompoundColors.forCompound(id, tokens)),
                        )
                    }
                }
            }
        }
    }
}
