package com.noop.ui.daytimeline

import androidx.compose.ui.platform.LocalContext
import com.noop.domain.ChartPoint
import com.noop.domain.ChartWindow
import com.noop.domain.ChartWindowKind
import com.noop.domain.DatasetKey
import com.noop.domain.YAxisDomain

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.CompositeMetrics
import com.noop.ui.designsystem.BiologicalRibbonSegment
import com.noop.ui.designsystem.GooseBiologicalDayRibbon
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.domain.GooseChartSeries
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHatchedGapStrip
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GoosePlotEntryMarks
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GoosePlotMarkLabels
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PlotEntryMark
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.ScrubFeel
import com.noop.ui.designsystem.Send
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.plotFraction
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberPlotPin
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.UnifiedDayProfileSessionHolder
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt

internal const val UNIFIED_PLOT_TAG = "unified_day_plot"
internal const val ON_BOARD_CHOOSER_TAG = "day_on_board_dose_chooser"

@Composable
internal fun DayClockProfile(
    prepared: PreparedUnifiedDayProfile,
    datasetKey: DatasetKey,
    title: String,
    kicker: String,
    restValue: String,
    restTag: String,
    restLegend: String?,
    initialLens: UnifiedDayLens = UnifiedDayLens.STRESS,
    externalPinnedWindowId: String? = null,
    onOpenBodyLoadPk: (() -> Unit)? = null,
    onOpenSleep: (() -> Unit)? = null,
    onOpenWorkoutId: ((String) -> Unit)? = null,
    fullScreenLandscape: Boolean = false,
    landscapeDateLabel: String? = null,
    sessionHolder: UnifiedDayProfileSessionHolder? = null,
    sessionEpochDay: Long? = null,
    onOpenDose: ((doseId: String) -> Unit)? = null,
    compact: Boolean = false,
    nowEpochSec: Long? = null,
    modifier: Modifier = Modifier,
) {
    val dates = rememberGooseDateFormats()
    val context = LocalContext.current
    // The zones of the day are the core's.
    val dayZones by androidx.compose.runtime.produceState<com.noop.core.CoreHeartZones.Zones?>(null, prepared.dayChart.date) {
        value = if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) null
        else com.noop.data.TrendsAndPhysiologyStore.readHeartZones(context, prepared.dayChart.date)
    }
    val zone = prepared.dayChart.zone
    var localLens by rememberSaveable(initialLens.name) { mutableStateOf(initialLens) }
    val activeLens = sessionHolder?.activeLens ?: localLens
    val selectLens: (UnifiedDayLens) -> Unit = { next ->
        localLens = next
        sessionHolder?.updateLens(next)
    }
    // The pinned reading's index on the 5-minute grid: kept across a pushed visit and rotation, reset by a new dataset.
    // The compact strip never pins; its finger reading lives only while the finger is down.
    val pin = rememberPlotPin(datasetKey)
    var fingerIdx by remember(datasetKey) { mutableStateOf<Int?>(null) }
    val pinnedIdx = if (compact) null else pin.value?.toInt()
    val activeIdx = if (compact) fingerIdx else pinnedIdx
    var pinnedWindow by remember(datasetKey) { mutableStateOf<ChartWindow?>(null) }
    var doseChooser by remember(datasetKey) { mutableStateOf<List<OnBoardDoseMark>>(emptyList()) }

    val openMarks: ((List<OnBoardDoseMark>) -> Unit)? = if (onOpenDose == null) null else { hits ->
        if (hits.size == 1) onOpenDose(hits.single().doseId) else if (hits.size > 1) doseChooser = hits
    }

    LaunchedEffect(externalPinnedWindowId, prepared.dayChart.windows) {
        pinnedWindow = externalPinnedWindowId?.let { id -> prepared.dayChart.windows.firstOrNull { it.id == id } }
    }
    LaunchedEffect(compact) {
        if (compact) pin.value = null
    }
    // Back clears a pin before it leaves the page.
    BackHandler(enabled = pinnedIdx != null) { pin.value = null }

    val doseClusters = remember(prepared.onBoard) { groupDoseClusters(prepared.onBoard) }
    val namedMarkers = remember(prepared, nowEpochSec, compact, dates, zone) {
        buildDayClockMarkers(prepared, nowEpochSec, compact, dates)
    }
    val series = remember(prepared, datasetKey, activeLens, compact, dates, namedMarkers, doseClusters, restValue, restTag, title, kicker) {
        buildDayClockSeries(prepared, datasetKey, activeLens, compact, dates, namedMarkers, doseClusters, title, kicker, restValue, restTag)
    }
    val colors = GooseTheme.colors
    // The full-screen landscape column does not scroll: there the heart-rate lane gives the lens lane its room.
    val plotHeight = if (compact) GoosePlotHeight.Compact.dp else dayClockHeartRateLaneHeight(fullScreenLandscape, dayClockHasLens(series))
    val pinnedEpochMs = pinnedIdx?.let { series.points.getOrNull(it)?.epochS }?.times(1000L)
    val plot = remember(series, prepared.dayChart.dayWindow, plotHeight, pinnedEpochMs, compact, colors) {
        dayClockPlotSpec(series, prepared.dayChart.dayWindow.startS, prepared.dayChart.dayWindow.endS, plotHeight, pinnedEpochMs, pins = !compact, lensInk = colors.contentPrimary.copy(alpha = 0.78f))
    }
    val entries = remember(series, doseClusters) { dayClockEntryMarks(series, doseClusters) }
    // A scrub reads the grid point under the needle: the compact strip only while the finger is down, the full chart
    // as a pin (a tap, or where a drag lifts; the accessibility Clear sends no instant and unpins).
    val sendScrub: Send = send@{ event ->
        val scrub = event.command as? Event.Command.Scrub ?: return@send
        val idx = scrub.epochMs?.let { dayClockGridIndexAt(it, plot.domain) }
        if (compact) {
            fingerIdx = idx
        } else {
            pin.value = idx?.toLong()
        }
    }

    val durS = prepared.dayChart.dayWindow.durationS.coerceAtLeast(1L).toDouble()
    val activeOffsetS = activeIdx?.let { idx -> (idx.toDouble() / (DAY_GRID_POINTS - 1).toDouble()) * durS }
    LaunchedEffect(activeOffsetS, pinnedIdx != null, sessionEpochDay) {
        if (sessionHolder != null && sessionEpochDay != null && pinnedIdx != null) {
            sessionHolder.updateScrub(sessionEpochDay, activeOffsetS, true)
        }
    }
    val scrubReadout = remember(prepared, activeOffsetS, activeLens, dayZones, dates) {
        activeOffsetS?.let { GooseUnifiedDayProfileMath.readoutAtOffset(prepared, it, activeLens, dayZones, dates) }
    }
    val nowReading = remember(prepared, nowEpochSec) { unifiedNowReading(prepared, nowEpochSec) }
    val readoutText = when {
        scrubReadout != null -> scrubReadout.formattedSummaryLine
        pinnedWindow != null -> pinnedWindow!!.summary
        else -> listOfNotNull("$restTag $restValue".trim(), nowReading).joinToString(" · ")
    }
    val activeWindow = scrubReadout?.activeWindow ?: pinnedWindow

    if (doseChooser.isNotEmpty() && onOpenDose != null) {
        DayDoseChooserDialog(
            marks = doseChooser, dates = dates, zone = zone,
            onDismiss = { doseChooser = emptyList() },
            onOpen = { id -> doseChooser = emptyList(); onOpenDose(id) },
        )
    }

    val openWindowDoor: ((ChartWindow) -> Unit) = { win ->
        when (win.kind) {
            ChartWindowKind.SLEEP, ChartWindowKind.NAP -> onOpenSleep?.invoke()
            ChartWindowKind.WORKOUT -> onOpenWorkoutId?.invoke(win.id)
            ChartWindowKind.MASKED -> Unit
        }
    }

    val plotSemantics = Modifier
        .testTag(UNIFIED_PLOT_TAG)
        .semantics {
            if (openMarks != null) {
                customActions = prepared.onBoard?.marks.orEmpty().map { m ->
                    CustomAccessibilityAction("Open ${m.label} ${m.amountText} at ${m.timeText}") {
                        openMarks(listOf(m))
                        true
                    }
                }
            }
        }

    Column(modifier = if (fullScreenLandscape) modifier.fillMaxSize() else modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = if (compact) GooseSpacing.S24 else GooseSpacing.TouchTarget),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoreText(
                text = if (fullScreenLandscape && !landscapeDateLabel.isNullOrBlank() && scrubReadout == null) {
                    "$landscapeDateLabel · $readoutText"
                } else readoutText,
                size = 12,
                color = colors.contentSecondary,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (!compact && activeWindow != null && (onOpenSleep != null || onOpenWorkoutId != null)) {
                GooseCoreActionPill(label = "Open ${activeWindow.title}", onClick = { openWindowDoor(activeWindow) })
            } else if (!compact && (pinnedIdx != null || pinnedWindow != null)) {
                GooseCoreActionPill(label = "Clear", onClick = {
                    pin.value = null
                    pinnedWindow = null
                    sessionHolder?.updateScrub(sessionEpochDay, null, isPinned = false)
                })
            }
        }

        if (!compact) {
            GooseCoreTabRow(
                items = UnifiedDayLens.entries.map { it to it.label },
                selected = activeLens,
                onSelect = selectLens,
            )
            Spacer(Modifier.height(GooseSpacing.S8))
        }

        // The plot and its dose lane: one node, the one the dose actions and tests address.
        Column(plotSemantics.fillMaxWidth()) {
            // A scrub at the screen edge stays a scrub: system edge gestures are excluded over the plot.
            GoosePlot(model = plot, twin = {}, modifier = Modifier.systemGestureExclusion(), send = sendScrub)
            if (openMarks != null && entries.isNotEmpty()) {
                GoosePlotEntryMarks(plot.domain, entries, onTap = { key ->
                    key.toIntOrNull()?.let { doseClusters.getOrNull(it) }?.let(openMarks)
                })
            }
        }

        if (namedMarkers.isNotEmpty()) {
            GoosePlotMarkLabels(plot.domain, namedMarkers)
        }

        if (!compact) {
            if (prepared.weeklyDepot != null || (onOpenBodyLoadPk != null && prepared.onBoard != null)) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText(
                        text = prepared.weeklyDepot?.label ?: GooseGlossary.ON_BOARD,
                        size = 12,
                        color = colors.contentSecondary,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenBodyLoadPk != null) {
                        GooseCoreActionPill(label = "${GooseGlossary.ON_BOARD} ›", onClick = onOpenBodyLoadPk)
                    }
                }
            }

            prepared.onBoard?.let { model ->
                DayOnBoardCallouts(
                    model = model,
                    scrubEpochSec = activeOffsetS?.let { prepared.dayChart.dayWindow.startS + round(it).toLong() },
                    dates = dates,
                    zone = zone,
                )
            }

            prepared.dayChart.hrStats?.let { stats ->
                Spacer(Modifier.height(GooseSpacing.S8))
                GooseCoreStatRow(
                    cells = listOf(
                        "Min" to "${stats.min.roundToInt()} bpm",
                        "Average" to "${stats.avg.roundToInt()} bpm",
                        "Max" to "${stats.max.roundToInt()} bpm",
                    ),
                )
            }

            if (!prepared.ethanolDisclaimer.isNullOrBlank()) {
                Spacer(Modifier.height(GooseSpacing.S8))
                CoreText(prepared.ethanolDisclaimer, size = 12, color = colors.signalWarning)
            }
            if (prepared.hasUnknownDose) {
                Spacer(Modifier.height(GooseSpacing.S4))
                CoreText("Includes unrecorded-amount event (excluded from summed mass).", size = 12, color = colors.coreMeta)
            }
        }
    }
}

/**
 * The day profile as a GoosePlot over the day window `[startS, endS]`: heart rate on its 5-minute grid (a missing
 * reading a break) with each on-board compound's share as a dashed estimate in the plot's lane, and the lens trace
 * (stress or burn) in a lane of its own under it, [GoosePlotHeight.Lens] tall, on its own scale (the old chart's snapped
 * scale) and captioned with its name, scale and unit, so it is never read in bpm. `Now` and the meals are hairlines
 * through both lanes (their labels sit in the lane under the plot). The hour ruler runs under it, the needle stands at
 * [pinnedEpochMs], a finger reads heart rate and the lens, and with [pins] a tap or a drag leaves the reading pinned.
 */
internal fun dayClockPlotSpec(
    series: GooseChartSeries,
    startS: Long,
    endS: Long,
    height: Dp,
    pinnedEpochMs: Long?,
    pins: Boolean,
    lensInk: Color,
): PlotSpec {
    val hr = series.explicitYDomain ?: YAxisDomain(40.0, 160.0)
    fun samples(points: List<ChartPoint>, source: String, unit: String) =
        points.mapNotNull { pt -> pt.epochS?.let { at -> PlotSpec.Sample(at * 1000L, pt.value?.takeIf { it.isFinite() }, source, unit) } }
    val heart = PlotSpec.Lane("hr", Signal.Neutral, samples(series.points, "hr", series.unit))
    var lowerLane: PlotSpec.LowerLane? = null
    val lens = series.secondaryLabel?.takeIf { dayClockHasLens(series) }?.let { label ->
        val raw = series.secondaryPoints.mapNotNull { pt -> pt.value?.takeIf { it.isFinite() } }
        val scale = snapSecondaryDomainToGridlines(raw, series.explicitYTicks?.size ?: 0)
        val unit = series.secondaryUnit.orEmpty()
        lowerLane = PlotSpec.LowerLane(label, scale.low..scale.high, GoosePlotHeight.Lens.dp, unit, dayClockLensCaption(label, scale, unit))
        PlotSpec.Lane("lens", Signal.Neutral, samples(series.secondaryPoints, label, unit), colorOverride = lensInk, lower = true)
    }
    val estimates = series.overlaySeries.map { ov -> PlotSpec.Lane(ov.id, Signal.Neutral, samples(ov.points, ov.id, ""), dashed = ov.dashed) }
    val readings = series.points.mapNotNull { pt -> pt.value?.takeIf { it.isFinite() } }
    val range = if (readings.isEmpty()) "" else {
        ", range ${series.valueFormatter(readings.minOrNull() ?: 0.0)} to ${series.valueFormatter(readings.maxOrNull() ?: 0.0)}"
    }
    return PlotSpec(
        mode = PlotSpec.Mode.Line,
        domain = (startS * 1000L)..(endS * 1000L),
        lanes = listOfNotNull(heart, lens) + estimates,
        cursor = pinnedEpochMs,
        spoken = "${series.title}, ${series.restSummaryTag} ${series.restSummaryValue}$range",
        id = UNIFIED_PLOT_TAG,
        values = hr.low..hr.high,
        height = height,
        markers = series.markers.map { m ->
            PlotSpec.VerticalMarker(m.instantS * 1000L, signal = if (m.isWarning) Signal.Warning else Signal.Neutral, dashed = true)
        },
        axisFormat = PlotSpec.AxisFormat.Clock24h,
        pinCursorOnRelease = pins,
        // As the old chart felt: a tick on each new 5-minute grid point with a heart rate, firm on a pin and at either
        // end; a still finger starts the scrub after 140 ms, a sideways move after half the touch slop; a tap on the
        // pinned grid point again unpins it; TalkBack steps one 5-minute grid point.
        scrubFeel = ScrubFeel(slots = DAY_GRID_POINTS, haptics = true, holdToScrub = true, tapAgainUnpins = true, slotSteps = true),
        lowerLane = lowerLane,
    )
}

/** Whether the day profile draws a lens lane: a lens is named and has at least one finite reading. */
internal fun dayClockHasLens(series: GooseChartSeries): Boolean =
    series.secondaryLabel != null && series.secondaryPoints.any { it.value?.isFinite() == true }

/**
 * The full chart's heart-rate lane height. In the full-screen landscape Day timeline (a column that does not scroll)
 * a lens lane takes its room from the heart-rate lane, its gap, caption strip and lane together, so the chart keeps the
 * total height it had without one and the dose and label lanes under it stay on screen. Elsewhere it is
 * [GoosePlotHeight.Standard] and the lens lane adds to the chart's height.
 */
internal fun dayClockHeartRateLaneHeight(landscape: Boolean, hasLens: Boolean): Dp =
    if (landscape && hasLens) GoosePlotHeight.Standard.dp - dayClockLensLaneRoom else GoosePlotHeight.Standard.dp

/** What a lens lane adds under the heart-rate lane: the lane gap, its caption strip and the lane (6 + 16 + 48 = 70 dp). */
internal val dayClockLensLaneRoom: Dp
    get() = CompositeMetrics.LaneGap + CompositeMetrics.LaneHeader + GoosePlotHeight.Lens.dp

/** The lens lane's caption: its name, then its scale with its unit (`Burn · 0–15 kcal/m`, `Stress · 0–120`). */
internal fun dayClockLensCaption(label: String, scale: YAxisDomain, unit: String): String =
    "$label · ${scale.low.roundToInt()}–${scale.high.roundToInt()}${if (unit.isBlank()) "" else " $unit"}"

/** The 5-minute grid index a reading at [epochMs] belongs to: the grid point whose column it falls in, as before. */
internal fun dayClockGridIndexAt(epochMs: Long, domain: LongRange): Int =
    floor(plotFraction(epochMs, domain) * DAY_GRID_POINTS).toInt().coerceIn(0, DAY_GRID_POINTS - 1)

/** Each dose cluster's mark at its first dose's instant, keyed as the cluster it opens. */
internal fun dayClockEntryMarks(series: GooseChartSeries, clusters: List<List<OnBoardDoseMark>>): List<PlotEntryMark> =
    series.entryMarks.mapNotNull { mark ->
        val first = mark.tapKey.toIntOrNull()?.let { clusters.getOrNull(it) }?.firstOrNull() ?: return@mapNotNull null
        PlotEntryMark(first.epochSec * 1000L, mark.tapKey, mark.description, mark.entryIds)
    }

/** Snaps the lens trace's scale to clean round steps matching the heart-rate gridline interval count (`A14`). */
private fun snapSecondaryDomainToGridlines(values: List<Double>, primaryTickCount: Int): YAxisDomain {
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

@Composable
private fun DayOnBoardCallouts(
    model: OnBoardModel,
    scrubEpochSec: Long?,
    dates: GooseDateFormats,
    zone: ZoneId,
) {
    var expanded by rememberSaveable(model.windowStartEpochSec, model.windowEndEpochSec) { mutableStateOf(false) }
    val readout = remember(model, scrubEpochSec) { scrubEpochSec?.let { GooseDayOnBoardMath.readoutAt(model, it) } }
    val series = remember(model) { model.series.sortedBy { it.label } }
    Column(Modifier.fillMaxWidth()) {
        if (readout != null) {
            if (readout.isEmpty()) {
                GooseCoreNavRow(title = GooseGlossary.ON_BOARD, valueText = "None")
            }
            val rows = GooseDayOnBoardMath.callouts(readout, expanded)
            rows.shown.forEach { r ->
                GooseCoreNavRow(
                    title = r.label,
                    leadingDotColor = GooseCompoundColors.forCompound(r.compoundId),
                    valueText = r.amountText + if (r.estimated) " est." else "",
                )
            }
            rows.more?.let { GooseCoreNavRow(title = it, onClick = { expanded = true }) }
        } else {
            val rows = GooseDayOnBoardMath.callouts(series, expanded)
            rows.shown.forEach { s ->
                val peakAt = dates.time(s.peakEpochSec, zone)
                val clearDelta = s.clearedByEpochSec?.let { "Clear by ${dates.time(it, zone)}" }
                GooseCoreNavRow(
                    title = s.label,
                    subtitle = clearDelta,
                    leadingDotColor = GooseCompoundColors.forCompound(s.compoundId),
                    valueText = "Peak ${s.peakAmountText} est. $peakAt",
                )
            }
            rows.more?.let { GooseCoreNavRow(title = it, onClick = { expanded = true }) }
        }
    }
}

@Composable
private fun DayDoseChooserDialog(
    marks: List<OnBoardDoseMark>,
    dates: GooseDateFormats,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onOpen: (doseId: String) -> Unit,
) {
    val colors = GooseTheme.colors
    GooseCustomModal(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().testTag(ON_BOARD_CHOOSER_TAG)) {
            CoreText("Open which dose?", size = 17, color = colors.contentPrimary, weight = FontWeight.SemiBold)
            Spacer(Modifier.height(GooseSpacing.S8))
            marks.forEach { m ->
                GooseCoreNavRow(
                    title = m.label,
                    leadingDotColor = GooseCompoundColors.forCompound(m.compoundId),
                    valueText = "${m.amountText} · ${m.timeText}",
                    onClick = { onOpen(m.doseId) },
                )
            }
            Spacer(Modifier.height(GooseSpacing.S8))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GooseCoreActionPill(label = "Close", onClick = onDismiss)
            }
        }
    }
}

/** One sleep stage ribbon span across the 04:00–04:00 biological day (`[0f, 1f]`). */
internal enum class DaySleepRibbonStage { Awake, Rem, Light, Deep }

internal data class DaySleepRibbonSeg(
    val startFraction: Float,
    val endFraction: Float,
    val stage: DaySleepRibbonStage,
)

/**
 * Pure production view model for the biological-day (`04:00–04:00`) Day Clock overview:
 * measured HR and compound exposure curves stop strictly at [measuredCutoffMs] before the
 * hatched off-wrist gap (`measuredCutoffMs` to `bioEndMs`).
 */
internal data class BiologicalDayTrackData(
    val selectedDate: LocalDate,
    val zone: ZoneId,
    val bioStartMs: Long,
    val bioEndMs: Long,
    val measuredCutoffMs: Long,
    val gapEndMs: Long = measuredCutoffMs,
    val hrSamples: List<PlotSpec.Sample>,
    val averageHrBpm: Int?,
    val sleepHrBpm: Int?,
    val dayHrBpm: Int?,
    val peakHrBpm: Int?,
    val primaryCompoundLabel: String,
    val primaryExposureSamples: List<PlotSpec.Sample>,
    val primaryCompoundId: String? = null,
    val secondaryExposureLabel: String? = null,
    val secondaryExposureSamples: List<PlotSpec.Sample> = emptyList(),
    val secondaryCompoundId: String? = null,
    val sleepSegments: List<DaySleepRibbonSeg> = emptyList(),
    val sleepSummaryLabel: String = "Sleep: —",
    val mealHourOffsets: List<Float> = emptyList(),
    val mealsSummaryLabel: String = "Meals: —",
)

/**
 * Production Day Clock biological-day (`04:00–04:00`) overview screen (`S01-day-timeline`).
 * Shared directly by `GooseDayTimelineScreen` and `S24V03Secondary11RenderTest` (zero test-only UI).
 */
@Composable
internal fun DayClockBiologicalOverview(
    data: BiologicalDayTrackData,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val startDateLabel = remember(data.selectedDate, dates) { dates.dayMonth(data.selectedDate) }
    val endDateLabel = remember(data.selectedDate, dates) { dates.dayMonth(data.selectedDate.plusDays(1)) }
    val cutoffLabel = remember(data.measuredCutoffMs, data.zone) { formatSpacetimeClockHm(data.measuredCutoffMs / 1_000L, data.zone) }
    val endClockLabel = remember(data.gapEndMs, data.zone) { formatSpacetimeClockHm(data.gapEndMs / 1_000L, data.zone) }
    val gapMinutes = remember(data.measuredCutoffMs, data.gapEndMs) {
        ((data.gapEndMs - data.measuredCutoffMs).coerceAtLeast(0L) / 60_000L).toInt()
    }
    val hasGap = gapMinutes >= 15
    val gapRanges = remember(data.measuredCutoffMs, data.gapEndMs, hasGap) {
        if (hasGap) listOf(data.measuredCutoffMs..data.gapEndMs) else emptyList()
    }
    val hrDomain = remember(data.hrSamples) {
        val vals = data.hrSamples.mapNotNull { it.value?.takeIf(Double::isFinite) }
        val lo = vals.minOrNull()?.let { kotlin.math.floor((it - 6.0) / 5.0) * 5.0 }?.coerceAtLeast(35.0) ?: 42.0
        val hi = vals.maxOrNull()?.let { kotlin.math.ceil((it + 6.0) / 5.0) * 5.0 }?.coerceAtLeast(lo + 40.0) ?: 165.0
        lo..hi
    }
    val hrMid = ((hrDomain.start + hrDomain.endInclusive) * 0.5).roundToInt()
    val cutoffFraction = remember(data.bioStartMs, data.bioEndMs, data.measuredCutoffMs) {
        val span = (data.bioEndMs - data.bioStartMs).coerceAtLeast(1L).toFloat()
        ((data.measuredCutoffMs - data.bioStartMs).toFloat() / span).coerceIn(0f, 1f)
    }

    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = rememberLazyListState(),
        modifier = modifier,
    ) {
        if (showHeader) {
            item(key = "bio_day_bar") {
                GooseBar(
                    mode = BarMode.Top(back = Action("day_clock_back", "Back")),
                    title = Core14Type.Title("Day", "Clock", 24, maxLines = 1, softWrap = false),
                    leading = {},
                    trailing = {
                        GooseBadgeTag(
                            text = "$startDateLabel \u00B7 04\u201304",
                            textColor = tokens.sigOxygen,
                            mono = true,
                        )
                    },
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                }
            }
        }
        item(key = "bio_day_cards") {
            Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                DayClockBiologicalView(
                    data = data,
                    endDateLabel = endDateLabel,
                    cutoffLabel = cutoffLabel,
                    endClockLabel = endClockLabel,
                    gapMinutes = gapMinutes,
                    hasGap = hasGap,
                    gapRanges = gapRanges,
                    hrDomain = hrDomain,
                    hrMid = hrMid,
                    cutoffFraction = cutoffFraction,
                    startDateLabel = startDateLabel,
                )
            }
        }
    }
}

@Composable
private fun DayClockYAxisTicks(
    labels: List<String>,
    topInset: Dp,
    plotHeight: Dp,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Layout(
        modifier = modifier,
        content = {
            labels.forEach { text ->
                CoreText(text, role = GooseType.DiagnosticsMono, color = color, maxLines = 1)
            }
        },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val width = placeables.maxOfOrNull { it.width } ?: 0
        val topPx = topInset.toPx()
        val heightPx = plotHeight.toPx()
        val totalHeight = (topPx + heightPx + (placeables.lastOrNull()?.height ?: 0) * 0.5f).roundToInt()
        layout(width, totalHeight) {
            val lastIdx = (placeables.size - 1).coerceAtLeast(1)
            placeables.forEachIndexed { idx, p ->
                val centerY = topPx + heightPx * (idx.toFloat() / lastIdx.toFloat())
                val y = (centerY - p.height * 0.5f).roundToInt().coerceAtLeast(0)
                p.placeRelative(width - p.width, y)
            }
        }
    }
}

@Composable
internal fun DayClockBiologicalView(
    data: BiologicalDayTrackData,
    endDateLabel: String,
    cutoffLabel: String,
    endClockLabel: String,
    gapMinutes: Int,
    hasGap: Boolean,
    gapRanges: List<LongRange>,
    hrDomain: ClosedFloatingPointRange<Double>,
    hrMid: Int,
    cutoffFraction: Float,
    startDateLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseSurface(Tier.Instrument, Wash.Hero(Signal.Oxygen), false, Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText("AVERAGE HR \u00B7 BIOLOGICAL DAY", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                        GooseNumeral(
                            value = data.averageHrBpm?.toString() ?: "\u2014",
                            unit = if (data.averageHrBpm != null) "bpm" else null,
                            type = Core14Type.Focal(34),
                            spoken = data.averageHrBpm?.let { "$it bpm average" } ?: "Average heart rate unavailable",
                        )
                    }
                    CoreText("04:00 \u2192 $endDateLabel \u00B7 $endClockLabel", role = GooseType.AxisTabular, color = tokens.coreMeta, maxLines = 1)
                }
                Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                    val hrRailDp = if (hasGap) CompositeMetrics.PillRail else 0.dp
                    val hrPlotHeight = 128.dp
                    Row(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S4),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        DayClockYAxisTicks(
                            labels = listOf(
                                hrDomain.endInclusive.roundToInt().toString(),
                                hrMid.toString(),
                                hrDomain.start.roundToInt().toString(),
                            ),
                            topInset = hrRailDp,
                            plotHeight = hrPlotHeight,
                            color = tokens.coreInkTertiary,
                        )
                        Box(Modifier.weight(1f)) {
                            val markers = if (hasGap) {
                                listOf(PlotSpec.VerticalMarker(data.measuredCutoffMs, cutoffLabel, Signal.Danger, dashed = false, pillAtTop = true))
                            } else emptyList()
                            GoosePlot(
                                PlotSpec(
                                    id = "day_hr_bio",
                                    mode = PlotSpec.Mode.Line,
                                    domain = data.bioStartMs..data.bioEndMs,
                                    lanes = listOf(PlotSpec.Lane("hr", Signal.Oxygen, data.hrSamples, endpoint = true)),
                                    gaps = gapRanges,
                                    markers = markers,
                                    cursor = null,
                                    spoken = "Biological day heart rate 04:00 to 04:00",
                                    values = hrDomain,
                                    height = hrPlotHeight,
                                    axisLabels = true,
                                    axisFormat = PlotSpec.AxisFormat.Clock24h,
                                ),
                                {},
                            ) {}
                        }
                    }
                }
                GooseCoreStatRow(
                    listOf(
                        "Sleep HR" to (data.sleepHrBpm?.let { "$it bpm" } ?: "\u2014"),
                        "Day HR" to (data.dayHrBpm?.let { "$it bpm" } ?: "\u2014"),
                        "Peak" to (data.peakHrBpm?.let { "$it bpm" } ?: "\u2014"),
                    ),
                )
            }
        }
        val primaryInk = data.primaryCompoundId?.let { GooseCompoundColors.forCompound(it) } ?: tokens.contentSecondary
        val secondaryInk = data.secondaryCompoundId?.let { GooseCompoundColors.forCompound(it) } ?: tokens.contentSecondary
        GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CoreText(data.primaryCompoundLabel, role = GooseType.DiagnosticsMono, color = primaryInk, maxLines = 1)
                    data.secondaryExposureLabel?.let { lbl ->
                        CoreText(lbl, role = GooseType.AxisTabular, color = secondaryInk, maxLines = 1)
                    }
                }
                Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                    val specRailDp = if (hasGap) CompositeMetrics.PillRail else 0.dp
                    val specPlotHeight = 112.dp
                    Row(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S4),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        DayClockYAxisTicks(
                            labels = listOf("100%", "50%", "0%"),
                            topInset = specRailDp,
                            plotHeight = specPlotHeight,
                            color = tokens.coreInkTertiary,
                        )
                        Box(Modifier.weight(1f)) {
                            val lanes = buildList {
                                add(PlotSpec.Lane("primary_exposure", Signal.Neutral, data.primaryExposureSamples, endpoint = true, colorOverride = primaryInk))
                                if (data.secondaryExposureSamples.isNotEmpty()) {
                                    add(PlotSpec.Lane("secondary_exposure", Signal.Neutral, data.secondaryExposureSamples, dashed = true, colorOverride = secondaryInk))
                                }
                            }
                            val markers = if (hasGap) {
                                listOf(PlotSpec.VerticalMarker(data.measuredCutoffMs, cutoffLabel, Signal.Danger, dashed = false, pillAtTop = true))
                            } else emptyList()
                            GoosePlot(
                                PlotSpec(
                                    id = "day_spec_bio",
                                    mode = PlotSpec.Mode.Line,
                                    domain = data.bioStartMs..data.bioEndMs,
                                    lanes = lanes,
                                    gaps = gapRanges,
                                    markers = markers,
                                    cursor = null,
                                    spoken = "${data.primaryCompoundLabel} across biological day",
                                    values = 0.0..1.0,
                                    height = specPlotHeight,
                                    axisLabels = true,
                                    axisFormat = PlotSpec.AxisFormat.Clock24h,
                                ),
                                {},
                            ) {}
                        }
                    }
                }
            }
        }
        GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CoreText("SLEEP STAGES & MEALS", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                    CoreText("$startDateLabel 04:00\u2013$endDateLabel $endClockLabel", role = GooseType.AxisTabular, color = tokens.coreMeta, maxLines = 1)
                }
                Core21GraphWell(Modifier.fillMaxWidth().padding(GooseSpacing.S8), recessed = true) {
                    val ribbonSegments = data.sleepSegments.map { seg ->
                        val col = when (seg.stage) {
                            DaySleepRibbonStage.Awake -> tokens.stageAwake
                            DaySleepRibbonStage.Rem -> tokens.sigOxygen
                            DaySleepRibbonStage.Light -> tokens.sigSleep
                            DaySleepRibbonStage.Deep -> tokens.stageDeep
                        }
                        BiologicalRibbonSegment(seg.startFraction, seg.endFraction, col)
                    }
                    val gapEndFraction = remember(data.bioStartMs, data.bioEndMs, data.gapEndMs) {
                        val span = (data.bioEndMs - data.bioStartMs).coerceAtLeast(1L).toFloat()
                        ((data.gapEndMs - data.bioStartMs).toFloat() / span).coerceIn(cutoffFraction, 1f)
                    }
                    GooseBiologicalDayRibbon(
                        sleepSegments = ribbonSegments,
                        mealHourOffsets = data.mealHourOffsets,
                        cutoffFraction = cutoffFraction,
                        hasGap = hasGap,
                        gapEndFraction = gapEndFraction,
                    )
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(data.sleepSummaryLabel, role = GooseType.AxisTabular, color = tokens.sigSleep, maxLines = 1)
                    CoreText(data.mealsSummaryLabel, role = GooseType.AxisTabular, color = tokens.sigCaffeine, maxLines = 1)
                }
                if (hasGap) {
                    GooseHatchedGapStrip(leftText = "//// $cutoffLabel\u2013$endClockLabel", rightText = "${gapMinutes}m without heart rate")
                }
            }
        }
    }
}
