package com.noop.ui.goose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Recovery / Charge deep-dive interactive panels (`2.2`):
 * - Scrubbable `14D · 30D · 90D` Charge trend backed by `CoreChargeProvenance.forRange`
 * - Synchronized `DRIVER TRENDS` (HRV, RHR, Sleep, Temp) sharing ONE crosshair and ONE HUD
 * - Live `DAY PROVENANCE` panel updating dynamically to the scrubbed/pinned day
 */

private data class RecoveryTrendsPayload(
    val key: DatasetKey,
    val range: GooseChartRange,
    val chargeSeries: GooseChartSeries,
    val days: List<LocalDate>,
    val provByDay: Map<LocalDate, ChargeProvenance>,
    val hrvValues: List<Double?>,
    val rhrValues: List<Double?>,
    val sleepValues: List<Double?>,
    val tempValues: List<Double?>,
)

private val recHudDateFmt = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US)

internal const val MIRROR_GESTURE_ID: Long = -1L

internal enum class RecoveryScrubSource { NONE, CHARGE, DRIVERS }

internal data class RecoveryScrubSync(
    val activeIdx: Int? = null,
    val source: RecoveryScrubSource = RecoveryScrubSource.NONE,
    val isPinned: Boolean = false,
    val version: Long = 0L,
)

internal fun reduceRecoveryScrubSync(
    current: RecoveryScrubSync,
    source: RecoveryScrubSource,
    nextIdx: Int?,
    isPinned: Boolean = false,
): RecoveryScrubSync {
    if (nextIdx == null) {
        if (current.activeIdx == null && current.source == RecoveryScrubSource.NONE && !current.isPinned) {
            return current
        }
        return RecoveryScrubSync(
            activeIdx = null,
            source = RecoveryScrubSource.NONE,
            isPinned = false,
            version = current.version + 1L,
        )
    }
    if (current.activeIdx == nextIdx && current.source == source && current.isPinned == isPinned) {
        return current
    }
    return RecoveryScrubSync(
        activeIdx = nextIdx,
        source = source,
        isPinned = isPinned,
        version = current.version + 1L,
    )
}

private val formatHrvValue: (Double) -> String = { "${it.roundToInt()} ms" }
private val formatIntAxis: (Double) -> String = { "${it.roundToInt()}" }
private val formatRhrValue: (Double) -> String = { String.format(Locale.US, "%.1f bpm", it) }
private val formatPctValue: (Double) -> String = { "${it.roundToInt()}%" }
private val formatSkinTempValue: (Double) -> String = { GooseMetricKey.SkinTemp.formatValue(it) }
private val formatSkinTempAxis: (Double) -> String = { GooseMetricKey.SkinTemp.formatAxisTick(it) }

internal fun isActiveOrPinnedPending(mode: ScrubMode): Boolean =
    mode is ScrubMode.Dragging ||
        mode is ScrubMode.Pinned ||
        (mode is ScrubMode.Pending && mode.previousPin != null)

internal fun isRestoredSamePin(prevMode: ScrubMode, nextMode: ScrubMode): Boolean {
    if (nextMode !is ScrubMode.Pinned) return false
    return (prevMode is ScrubMode.Vertical && prevMode.previousPin == nextMode.hit) ||
        (prevMode is ScrubMode.Pending && prevMode.previousPin == nextMode.hit)
}

internal fun shouldDismissOriginAfterSync(
    prevSync: RecoveryScrubSync,
    nextSync: RecoveryScrubSync,
    currentMode: ScrubMode,
): Boolean =
    prevSync.activeIdx != null &&
        nextSync.activeIdx == null &&
        currentMode !is ScrubMode.Idle &&
        currentMode !is ScrubMode.Pending

/**
 * Pure bidirectional scrub reducer bridging `GooseScrubbableChart` (CHARGE) and
 * `SynchronizedDriverTrendsPanel` (DRIVERS) across drag, release, pin, and same-day unpin.
 *
 * Callers filter programmatic mirror writes before invoking this reducer, so every `Pinned`
 * arriving here from the sibling chart is either a real user tap or a cancel/vertical-scroll
 * restoration (`restoredSamePin == true`).
 */
internal fun reduceRecoverySyncFromMode(
    current: RecoveryScrubSync,
    origin: RecoveryScrubSource,
    mode: ScrubMode,
    wasActiveInOrigin: Boolean,
    restoredSamePin: Boolean = false,
): RecoveryScrubSync = when (mode) {
    is ScrubMode.Dragging -> {
        if (mode.gestureId == MIRROR_GESTURE_ID) {
            current
        } else {
            val idx = (mode.hit as? ChartHit.DayCell)?.canonicalIndex
            if (idx != null) {
                reduceRecoveryScrubSync(current, origin, idx, isPinned = false)
            } else if (current.source == origin) {
                reduceRecoveryScrubSync(current, RecoveryScrubSource.NONE, null, isPinned = false)
            } else {
                current
            }
        }
    }
    is ScrubMode.Pinned -> {
        val idx = (mode.hit as? ChartHit.DayCell)?.canonicalIndex
        when {
            idx == null -> current
            // Cancel / vertical-scroll / outside-plot restoration of an existing pin never toggles off
            restoredSamePin -> current
            // Real user tap on the sibling chart for the already-pinned day toggles the pin OFF
            origin != current.source && current.isPinned && current.activeIdx == idx ->
                reduceRecoveryScrubSync(current, RecoveryScrubSource.NONE, null, isPinned = false)
            else -> reduceRecoveryScrubSync(current, origin, idx, isPinned = true)
        }
    }
    ScrubMode.Idle -> {
        // Clear shared state when the owning chart releases/unpins OR when the user explicitly
        // dismisses a mirrored pin on the sibling chart (including Pinned -> Pending -> Idle).
        if (current.source == origin || (wasActiveInOrigin && current.activeIdx != null)) {
            reduceRecoveryScrubSync(current, RecoveryScrubSource.NONE, null, isPinned = false)
        } else {
            current
        }
    }
    is ScrubMode.Pending, is ScrubMode.Vertical -> current
}

@Composable
fun GooseRecoveryTrendPanels(
    selectedDate: LocalDate,
    coreRevision: Long,
    onJumpToDay: (LocalDate) -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
    initialRange: GooseChartRange = GooseChartRange.D14,
    onRangeChanged: (GooseChartRange) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    var range by rememberSaveable(selectedDate.toEpochDay(), initialRange.name) { mutableStateOf(initialRange) }
    var payload by remember { mutableStateOf<RecoveryTrendsPayload?>(null) }
    var scrubSync by remember(selectedDate, range) { mutableStateOf(RecoveryScrubSync()) }

    LaunchedEffect(selectedDate, range, coreRevision) {
        payload = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val span = range.days
            val startDate = selectedDate.minusDays(span - 1L)
            val lookbackFrom = selectedDate.minusDays(span + 35L).toString()
            val fromIso = startDate.toString()
            val toIso = selectedDate.toString()

            val chargePts = CoreRead.series(CoreRead.Metric.Charge, lookbackFrom, toIso)
            val chargeHistory = chargePts.mapNotNull { pt ->
                if (!pt.value.isFinite()) return@mapNotNull null
                runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
            }.sortedBy { it.first }
            val provList = CoreChargeProvenance.forRange(fromIso, toIso).orEmpty()
            val provByDay = provList.mapNotNull { p ->
                runCatching { LocalDate.parse(p.day) }.getOrNull()?.let { it to p }
            }.toMap()

            val baseSeries = GooseMetricSeriesLoader.buildChartSeries(
                metric = GooseMetricKey.Charge,
                range = range,
                anchorDate = selectedDate,
                zone = zone,
                revision = coreRevision,
                rawPoints = chargePts,
                rawHistory = chargeHistory,
                provByDay = provByDay,
                sourceIdentity = "recovery",
            )
            val pkMarkers = runCatchingCancellable {
                val snap = PkSnapshotLoader.create(context).loadMultiWeekStepMarkers(
                    windowDays = span.toInt(),
                    endDay = selectedDate,
                    zone = zone,
                )
                mapPkStepMarkersToChartMarkers(snap.markers, baseSeries.points)
            }.getOrDefault(emptyList())
            val series = if (pkMarkers.isNotEmpty()) baseSeries.copy(markers = pkMarkers) else baseSeries

            val days = buildList {
                var d = startDate
                while (!d.isAfter(selectedDate)) {
                    add(d)
                    d = d.plusDays(1)
                }
            }
            fun seriesByDay(m: CoreRead.Metric): Map<LocalDate, Double> =
                CoreRead.series(m, fromIso, toIso).mapNotNull { pt ->
                    if (!pt.value.isFinite()) return@mapNotNull null
                    runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
                }.toMap()

            val hrvMap = seriesByDay(CoreRead.Metric.Hrv)
            val rhrMap = seriesByDay(CoreRead.Metric.RestingHr)
            val restMap = seriesByDay(CoreRead.Metric.Rest)
            val skinMap = seriesByDay(CoreRead.Metric.SkinTemp)

            RecoveryTrendsPayload(
                key = series.datasetKey,
                range = range,
                chargeSeries = series,
                days = days,
                provByDay = provByDay,
                hrvValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "hrv" }?.value ?: hrvMap[d] },
                rhrValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "rhr" }?.value ?: rhrMap[d] },
                sleepValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "rest" }?.value ?: restMap[d] },
                tempValues = days.map { d -> provByDay[d]?.terms?.firstOrNull { it.id == "skin" }?.value ?: skinMap[d] },
            )
        }
    }

    val loaded = payload?.takeIf {
        it.range == range &&
            it.key.windowKey == "${range.name}:$selectedDate" &&
            it.key.revision == coreRevision &&
            it.key.zoneId == zone.id
    }
    val chargeDatasetKey = loaded?.chargeSeries?.datasetKey ?: DatasetKey(
        sourceIdentity = "recovery",
        metricKey = GooseMetricKey.Charge.wireKey,
        windowKey = "${range.name}:$selectedDate",
        zoneId = zone.id,
        revision = coreRevision,
    )
    val chargeScrubHolder = rememberGooseScrubState(chargeDatasetKey)
    val chargePrepared = remember(loaded?.chargeSeries?.datasetKey, loaded?.chargeSeries?.points, loaded?.chargeSeries?.canonicalDaily) {
        loaded?.chargeSeries?.let { PreparedPointListChart(it.points, it.canonicalDaily) }
    }
    var prevChargeMode by remember(chargeDatasetKey) { mutableStateOf<ScrubMode>(ScrubMode.Idle) }
    var lastMirroredChargeState by remember(chargeDatasetKey) { mutableStateOf<ChartScrubState?>(null) }

    fun writeMirroredChargeState(mode: ScrubMode) {
        val mirrored = ChartScrubState(chargeDatasetKey, mode)
        lastMirroredChargeState = mirrored
        prevChargeMode = mode
        chargeScrubHolder.state = mirrored
    }

    LaunchedEffect(chargeScrubHolder.state) {
        val currentState = chargeScrubHolder.state
        if (currentState === lastMirroredChargeState) return@LaunchedEffect
        lastMirroredChargeState = null
        val mode = currentState.mode
        val wasActive = isActiveOrPinnedPending(prevChargeMode)
        val restoredSamePin = isRestoredSamePin(prevChargeMode, mode)
        prevChargeMode = mode
        val prevSync = scrubSync
        val next = reduceRecoverySyncFromMode(
            current = prevSync,
            origin = RecoveryScrubSource.CHARGE,
            mode = mode,
            wasActiveInOrigin = wasActive,
            restoredSamePin = restoredSamePin,
        )
        scrubSync = next
        if (shouldDismissOriginAfterSync(prevSync, next, mode)) {
            writeMirroredChargeState(ScrubMode.Idle)
        }
    }

    val inspectedDay = scrubSync.activeIdx?.let { loaded?.days?.getOrNull(it) } ?: selectedDate
    val inspectedProv = loaded?.provByDay?.get(inspectedDay)

    Column(modifier = modifier.fillMaxWidth()) {
        // 1. Scrubbable 14D · 30D · 90D Charge Trend
        GooseInstrumentPanel(
            title = "CHARGE TREND",
            trailing = range.label,
        ) {
            GooseRangeChips(
                ranges = listOf(GooseChartRange.D14, GooseChartRange.D30, GooseChartRange.D90),
                selected = range,
                onSelect = { next ->
                    range = next
                    onRangeChanged(next)
                },
            )
            Spacer(Modifier.height(6.dp))
            if (loaded == null || loaded.chargeSeries.points.none { it.isMeasured }) {
                Text(
                    text = "NO CHARGE HISTORY",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(vertical = 20.dp),
                )
            } else {
                GooseScrubbableChart(
                    series = loaded.chargeSeries,
                    plotHeight = 148.dp,
                    scrubHolder = chargeScrubHolder,
                    onJumpToDay = onJumpToDay,
                )
            }
        }

        // 2. Synchronized DRIVER TRENDS (HRV, RHR, Sleep, Temp) sharing ONE crosshair + ONE HUD
        if (loaded != null && loaded.days.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            SynchronizedDriverTrendsPanel(
                payload = loaded,
                scrubSync = scrubSync,
                onDriverModeChanged = { mode, wasActive, restoredSamePin ->
                    val next = reduceRecoverySyncFromMode(
                        current = scrubSync,
                        origin = RecoveryScrubSource.DRIVERS,
                        mode = mode,
                        wasActiveInOrigin = wasActive,
                        restoredSamePin = restoredSamePin,
                    )
                    if (next != scrubSync) {
                        scrubSync = next
                        when {
                            next.activeIdx == null -> writeMirroredChargeState(ScrubMode.Idle)
                            next.source == RecoveryScrubSource.DRIVERS -> {
                                val hit = chargePrepared?.hitAtCanonicalIndex(next.activeIdx)
                                if (hit != null) {
                                    val mirroredMode = if (next.isPinned) {
                                        ScrubMode.Pinned(hit)
                                    } else {
                                        ScrubMode.Dragging(
                                            hit = hit,
                                            previousPin = null,
                                            startedFromPin = false,
                                            gestureId = MIRROR_GESTURE_ID,
                                        )
                                    }
                                    writeMirroredChargeState(mirroredMode)
                                }
                            }
                        }
                    }
                },
                onClearSync = {
                    writeMirroredChargeState(ScrubMode.Idle)
                    scrubSync = reduceRecoveryScrubSync(scrubSync, RecoveryScrubSource.NONE, null, isPinned = false)
                },
                onOpenMetric = onOpenMetric,
            )
        }

        // 3. Live DAY PROVENANCE updating to scrubbed/pinned Charge day
        if (inspectedProv != null) {
            Spacer(Modifier.height(12.dp))
            DayProvenancePanel(
                day = inspectedDay,
                provenance = inspectedProv,
            )
        }
    }
}

@Composable
private fun SynchronizedDriverTrendsPanel(
    payload: RecoveryTrendsPayload,
    scrubSync: RecoveryScrubSync,
    onDriverModeChanged: (ScrubMode, Boolean, Boolean) -> Unit,
    onClearSync: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val driverKey = remember(payload.key) { payload.key.copy(metricKey = "drivers_sync") }
    val scrubHolder = rememberGooseScrubState(driverKey)
    val preparedPoints = remember(driverKey, payload.days) {
        val n = payload.days.size.coerceAtLeast(1)
        payload.days.mapIndexed { idx, d ->
            ChartPoint(
                xKey = d.toString(),
                xFraction = (idx.toDouble() + 0.5) / n.toDouble(),
                day = d,
                value = payload.hrvValues.getOrNull(idx),
            )
        }
    }
    val prepared = remember(driverKey, preparedPoints) { PreparedPointListChart(preparedPoints) }

    // Hoist per-driver baseline bands & summary readouts out of scrub recompositions
    val hrvBands = remember(payload) { payload.days.map { d -> termBand(payload.provByDay[d], "hrv") } }
    val rhrBands = remember(payload) { payload.days.map { d -> termBand(payload.provByDay[d], "rhr") } }
    val sleepBands = remember(payload) { payload.days.map { d -> termBand(payload.provByDay[d], "rest") } }
    val tempBands = remember(payload) { payload.days.map { d -> termBand(payload.provByDay[d], "skin") } }
    val hrvLatestText = remember(payload) {
        payload.hrvValues.lastOrNull { it != null }?.let { "${it.roundToInt()} ms" } ?: "—"
    }
    val rhrLatestText = remember(payload) {
        payload.rhrValues.lastOrNull { it != null }?.let { "${it.roundToInt()} bpm" } ?: "—"
    }
    val sleepLatestText = remember(payload) {
        payload.sleepValues.lastOrNull { it != null }?.let { "${it.roundToInt()}%" } ?: "—"
    }
    val tempLatestText = remember(payload) {
        payload.tempValues.lastOrNull { it != null }?.let { GooseMetricKey.SkinTemp.formatValue(it) } ?: "—"
    }
    val hrvAvgRestValue = remember(payload) {
        payload.hrvValues.filterNotNull().takeIf { it.isNotEmpty() }?.let { "${it.average().roundToInt()} ms" } ?: "—"
    }

    // Observe local driver scrub state directly so drag release & same-day unpin clear both charts
    var prevDriverMode by remember(driverKey) { mutableStateOf<ScrubMode>(ScrubMode.Idle) }
    LaunchedEffect(scrubHolder.state) {
        val mode = scrubHolder.state.mode
        val wasActive = isActiveOrPinnedPending(prevDriverMode)
        val restoredSamePin = isRestoredSamePin(prevDriverMode, mode)
        prevDriverMode = mode
        onDriverModeChanged(mode, wasActive, restoredSamePin)
    }

    // Keep local scrubHolder dismissed whenever Charge owns the scrub or sync is cleared
    LaunchedEffect(scrubSync.version) {
        if (scrubSync.version > 0L && (scrubSync.activeIdx == null || scrubSync.source == RecoveryScrubSource.CHARGE)) {
            if (scrubHolder.state.mode !is ScrubMode.Idle) {
                prevDriverMode = ScrubMode.Idle
                scrubHolder.dismiss()
            }
        }
    }

    val activeIdx = scrubSync.activeIdx
    val activeDay = activeIdx?.let { payload.days.getOrNull(it) }
    val activeReadout = if (activeIdx != null && activeDay != null) {
        val hrv = payload.hrvValues.getOrNull(activeIdx)?.let { "${it.roundToInt()} ms" } ?: "—"
        val rhr = payload.rhrValues.getOrNull(activeIdx)?.let { String.format(Locale.US, "%.1f bpm", it) } ?: "—"
        val slp = payload.sleepValues.getOrNull(activeIdx)?.let { "${it.roundToInt()}%" } ?: "—"
        val tmp = payload.tempValues.getOrNull(activeIdx)?.let { GooseMetricKey.SkinTemp.formatValue(it) } ?: "—"
        ScrubReadout(
            primaryLabel = activeDay.format(recHudDateFmt).uppercase(Locale.US),
            contextLabel = "HRV $hrv · RHR $rhr · SLP $slp · TEMP $tmp",
            valueText = hrv,
            deltaOrTag = "RHR $rhr",
        )
    } else null

    val density = LocalDensity.current
    val rightGutterDp = 38.dp
    val rightGutterPx = with(density) { rightGutterDp.toPx() }
    var stripWidthPx by remember { mutableStateOf(0f) }
    val plotX = remember(stripWidthPx, rightGutterPx) {
        val right = (stripWidthPx - rightGutterPx).coerceAtLeast(1f)
        if (stripWidthPx > rightGutterPx) PlotX(0.0, right.toDouble()) else PlotX(0.0, 0.0)
    }

    GooseInstrumentPanel(
        title = "DRIVER TRENDS",
        trailing = payload.range.label,
    ) {
        GooseChartHudHeader(
            kicker = "SYNCHRONIZED DRIVERS",
            kickerColor = tokens.contentSecondary,
            title = "HRV · RHR · Sleep · Temp",
            restValue = hrvAvgRestValue,
            restTag = "HRV AVG",
            restLegend = "Personal baseline bands",
            activeReadout = activeReadout,
            isPinned = scrubSync.activeIdx != null && scrubSync.isPinned,
            supportsNudge = false,
            onClearPin = {
                prevDriverMode = ScrubMode.Idle
                scrubHolder.dismiss()
                onClearSync()
            },
        )
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { stripWidthPx = it.width.toFloat() }
                .gooseScrubGesture(
                    datasetKey = driverKey,
                    scrubHolder = scrubHolder,
                    prepared = prepared,
                    plotXProvider = { plotX },
                    preservePinOnDragRelease = false,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DriverCompactStrip(
                label = "HRV",
                values = payload.hrvValues,
                bands = hrvBands,
                activeIdx = activeIdx,
                traceColor = tokens.contentPrimary,
                latestText = hrvLatestText,
                valueFormatter = formatHrvValue,
                axisFormatter = formatIntAxis,
                rightGutterDp = rightGutterDp,
                onClickLabel = { onOpenMetric(GooseMetricKey.Hrv) },
            )
            DriverCompactStrip(
                label = "RHR",
                values = payload.rhrValues,
                bands = rhrBands,
                activeIdx = activeIdx,
                traceColor = tokens.signalStrain,
                latestText = rhrLatestText,
                valueFormatter = formatRhrValue,
                axisFormatter = formatIntAxis,
                rightGutterDp = rightGutterDp,
                onClickLabel = { onOpenMetric(GooseMetricKey.RestingHr) },
            )
            DriverCompactStrip(
                label = "SLEEP",
                values = payload.sleepValues,
                bands = sleepBands,
                activeIdx = activeIdx,
                traceColor = tokens.signalSleep,
                latestText = sleepLatestText,
                valueFormatter = formatPctValue,
                axisFormatter = formatPctValue,
                rightGutterDp = rightGutterDp,
                onClickLabel = { onOpenMetric(GooseMetricKey.SleepMinutes) },
            )
            DriverCompactStrip(
                label = "SKIN TEMP",
                values = payload.tempValues,
                bands = tempBands,
                activeIdx = activeIdx,
                traceColor = tokens.trackTrace,
                latestText = tempLatestText,
                valueFormatter = formatSkinTempValue,
                axisFormatter = formatSkinTempAxis,
                rightGutterDp = rightGutterDp,
                onClickLabel = { onOpenMetric(GooseMetricKey.SkinTemp) },
            )
        }
    }
}

internal fun resolveDriverStripHeaderValue(
    values: List<Double?>,
    activeIdx: Int?,
    latestText: String,
    valueFormatter: (Double) -> String,
): Pair<String, Boolean> {
    if (activeIdx != null && activeIdx in values.indices) {
        val activeVal = values[activeIdx]?.takeIf { it.isFinite() }
        return (activeVal?.let(valueFormatter) ?: "—") to true
    }
    return latestText to false
}

private fun termBand(prov: ChargeProvenance?, termId: String): Pair<Double, Double>? {
    val b = prov?.terms?.firstOrNull { it.id == termId }?.baseline ?: return null
    if (!b.meanDisplay.isFinite() || !b.sigmaDisplayPlus.isFinite() || b.nightsUsed <= 0) return null
    return (b.meanDisplay - b.sigmaDisplayPlus) to (b.meanDisplay + b.sigmaDisplayPlus)
}

@Composable
private fun DriverCompactStrip(
    label: String,
    values: List<Double?>,
    bands: List<Pair<Double, Double>?>,
    activeIdx: Int?,
    traceColor: Color,
    latestText: String,
    valueFormatter: (Double) -> String,
    axisFormatter: (Double) -> String,
    rightGutterDp: Dp = 38.dp,
    onClickLabel: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val axisLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 8.5.sp, color = tokens.contentTertiary)
    }
    val allNums = remember(values, bands) {
        buildList {
            values.forEach { v -> if (v != null && v.isFinite()) add(v) }
            bands.forEach { b -> if (b != null) { add(b.first); add(b.second) } }
        }
    }
    val domain = remember(allNums) { GooseChartMath.yDomain(allNums, DomainPolicy(minPadding = 1.0, paddingFraction = 0.12)) }
    val staticPlotModifier = remember(
        values,
        bands,
        domain,
        traceColor,
        tokens,
        rightGutterDp,
        axisFormatter,
        textMeasurer,
        axisLabelStyle,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val rightGutter = rightGutterDp.toPx()
                val plotW = (w - rightGutter).coerceAtLeast(16f)
                val topPad = 4.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(8f)
                val n = values.size.coerceAtLeast(1)
                val tickLen = 3.dp.toPx()
                val labelX = plotW + tickLen + 3.dp.toPx()
                val traceStroke = Stroke(
                    width = 1.4.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val bandPaths = ArrayList<Path>()
                val segPaths = ArrayList<Path>()
                val maxMeasured = domain?.let { textMeasurer.measure(axisFormatter(it.high), style = axisLabelStyle) }
                val minMeasured = domain?.let { textMeasurer.measure(axisFormatter(it.low), style = axisLabelStyle) }

                if (domain != null) {
                    fun xAt(i: Int): Float = ((i.toDouble() + 0.5) / n.toDouble() * plotW).toFloat()
                    fun yAt(v: Double): Float = topPad + plotH * (1f - GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f))

                    var bandPath: Path? = null
                    val lows = ArrayList<Offset>()
                    fun flushBand() {
                        val bp = bandPath ?: return
                        if (lows.size >= 2) {
                            for (k in lows.lastIndex downTo 0) bp.lineTo(lows[k].x, lows[k].y)
                            bp.close()
                            bandPaths.add(bp)
                        }
                        bandPath = null
                        lows.clear()
                    }
                    bands.forEachIndexed { idx, b ->
                        if (b != null) {
                            val x = xAt(idx)
                            if (bandPath == null) bandPath = Path().apply { moveTo(x, yAt(b.second)) }
                            else bandPath!!.lineTo(x, yAt(b.second))
                            lows.add(Offset(x, yAt(b.first)))
                        } else {
                            flushBand()
                        }
                    }
                    flushBand()

                    var segPath: Path? = null
                    var segCount = 0
                    fun flushSeg() {
                        if (segPath != null && segCount >= 2) {
                            segPaths.add(segPath!!)
                        }
                        segPath = null
                        segCount = 0
                    }
                    values.forEachIndexed { idx, v ->
                        if (v != null && v.isFinite()) {
                            val x = xAt(idx)
                            val y = yAt(v)
                            if (segPath == null) {
                                segPath = Path().apply { moveTo(x, y) }
                                segCount = 1
                            } else {
                                segPath!!.lineTo(x, y)
                                segCount++
                            }
                        } else {
                            flushSeg()
                        }
                    }
                    flushSeg()
                }

                onDrawBehind {
                    drawLine(tokens.borderHairline, Offset(0f, topPad + plotH), Offset(plotW, topPad + plotH), 0.5.dp.toPx())
                    if (domain != null) {
                        drawLine(tokens.borderGridRule, Offset(plotW, topPad), Offset(plotW + tickLen, topPad), 0.75.dp.toPx())
                        drawLine(tokens.borderGridRule, Offset(plotW, topPad + plotH), Offset(plotW + tickLen, topPad + plotH), 0.75.dp.toPx())
                        maxMeasured?.let {
                            drawText(it, topLeft = Offset(labelX, (topPad - it.size.height * 0.35f).coerceAtLeast(0f)))
                        }
                        minMeasured?.let {
                            drawText(it, topLeft = Offset(labelX, (topPad + plotH - it.size.height * 0.75f).coerceAtMost((h - it.size.height).coerceAtLeast(0f))))
                        }
                        bandPaths.forEach { bp -> drawPath(bp, color = tokens.surfaceSlabWash) }
                        segPaths.forEach { sp -> drawPath(sp, color = traceColor, style = traceStroke) }
                    }
                }
            }
    }
    val (headerValueText, isScrubbing) = remember(values, activeIdx, latestText, valueFormatter) {
        resolveDriverStripHeaderValue(values, activeIdx, latestText, valueFormatter)
    }
    val headerValueColor = when {
        !isScrubbing -> tokens.contentPrimary
        headerValueText == "—" -> tokens.contentTertiary
        else -> traceColor
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .goosePressable(pressedScale = 0.985f, onClick = onClickLabel),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$label ›",
                style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentSecondary),
            )
            Text(
                text = headerValueText,
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = headerValueColor),
            )
        }
        Spacer(Modifier.height(3.dp))
        Box(modifier = Modifier.fillMaxWidth().height(56.dp)) {
            // Static layer: memoized Modifier identity preserves drawWithCache across every scrub frame
            Spacer(modifier = staticPlotModifier)
            // Interactive overlay: reads ONLY activeIdx, zero path/list allocations during scrub
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val idx = activeIdx ?: return@drawBehind
                        if (domain == null || idx !in values.indices) return@drawBehind
                        val w = size.width
                        val h = size.height
                        val plotW = (w - rightGutterDp.toPx()).coerceAtLeast(16f)
                        val topPad = 4.dp.toPx()
                        val botPad = 4.dp.toPx()
                        val plotH = (h - topPad - botPad).coerceAtLeast(8f)
                        val n = values.size.coerceAtLeast(1)
                        val sx = floor(((idx.toDouble() + 0.5) / n.toDouble() * plotW).toFloat()) + 0.5f
                        drawLine(tokens.chartCrosshair, Offset(sx, 0f), Offset(sx, h), 1.dp.toPx())
                        values[idx]?.takeIf { it.isFinite() }?.let { v ->
                            val sy = topPad + plotH * (1f - GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f))
                            drawCircle(tokens.chartHaloKnockout, radius = 4.5.dp.toPx(), center = Offset(sx, sy))
                            drawCircle(traceColor, radius = 2.75.dp.toPx(), center = Offset(sx, sy))
                        }
                    },
            )
        }
    }
}

@Composable
private fun DayProvenancePanel(
    day: LocalDate,
    provenance: ChargeProvenance,
) {
    val tokens = GooseTheme.tokens
    val versionTag = GooseChargeProvenanceText.versionTag(provenance) ?: "PROVENANCE"
    val lowCauses = remember(provenance) { GooseChargeProvenanceText.lowConfidenceCauseLines(provenance) }
    val shadowRows = remember(provenance) { GooseChargeProvenanceText.shadowStripRows(provenance) }
    val scoredTerms = remember(provenance) { provenance.terms.filter { it.effectiveWeight != null } }

    GooseInstrumentPanel(
        title = "DAY PROVENANCE · $day",
        trailing = versionTag,
        trailingColor = tokens.contentSecondary,
    ) {
        GooseInstrumentKvRow(
            key = "CONFIDENCE",
            value = provenance.confidence.uppercase(Locale.US),
            delta = provenance.compositeZ?.let { "Z ${GooseChargeProvenanceText.signedDecimal(it, 2)}" },
        )
        if (lowCauses.isNotEmpty()) {
            GooseInstrumentKvRow(
                key = "LOW CAUSES",
                value = lowCauses.joinToString(" · "),
                valueColor = tokens.signalWarning,
            )
        }
        scoredTerms.forEachIndexed { idx, term ->
            val zStr = term.rawZ?.let { GooseChargeProvenanceText.signedDecimal(it, 2) } ?: "—"
            val wStr = term.effectiveWeight?.let { String.format(Locale.US, "w %.2f", it) } ?: ""
            val sensStr = term.sensitivity?.let { s ->
                val p = s.plus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
                val m = s.minus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
                "±1σ $p/$m"
            }
            GooseInstrumentKvRow(
                key = term.id.uppercase(Locale.US),
                value = "Z $zStr · $wStr".trim(),
                delta = sensStr,
                showRule = idx < scoredTerms.lastIndex || shadowRows.isNotEmpty(),
            )
        }
        shadowRows.forEachIndexed { idx, row ->
            GooseInstrumentKvRow(
                key = "${row.label} (SHADOW)",
                value = row.status,
                delta = row.sigmaText,
                deltaColor = tokens.contentSecondary,
                showRule = idx < shadowRows.lastIndex,
            )
        }
    }
}
