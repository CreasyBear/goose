package com.noop.ui.instruments

import androidx.activity.compose.BackHandler
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseUnit
import com.noop.ui.CaffeineFacts
import com.noop.ui.LatestCaffeineSheet
import com.noop.ui.TimelinePage
import com.noop.ui.TimelinePageIntent
import com.noop.ui.TimelineRead
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.data.Spacetime36hSnapshotDto
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseScrollDockClearance
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseStrapStatusDot
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.fractionOf
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSyncCursor
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpacetimeScale
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.goosePressable
import com.noop.ui.designsystem.instruments.Core21GraphWell
import kotlinx.coroutines.flow.collect
import com.noop.ui.presenter.Timeline36hEvent
import com.noop.ui.presenter.Timeline36hUiModel
import com.noop.ui.today.TodayDialLogic
import com.noop.ui.today.timelineClockTicks
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Core-21 36-hour Timeline screen (`GooseRoute.Timeline36h`):
 * - Telemetry header band: date/zone + dot-matrix `NOW` clock + current HR (`Ref`) + caffeine `@ NOW`.
 * - Single synchronized 3-lane stacked chart well (`Heart rate · bpm`, `Sleep stages · Ref`, `On board`),
 *   shared dashed `Bed · — mg` cutoff shaft, crimson `NOW` line, hatched off-wrist gap column & banner.
 * - Honesty-guarded lower bento pair (`Bedtime 23:00` -> `— mg` / `Unscored @ cutoff` when night open,
 *   `Peak HR Ref` + `R-R Intervals ›`), collapsible `Bedtime Cutoff` caliper row, and `Evidence` card.
 */
@Composable
internal fun Timeline36hScreen(
    model: Timeline36hUiModel,
    onEvent: (Timeline36hEvent) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
    initialCutoffExpanded: Boolean = false,
    initialSelectedEpochSec: Long? = null,
    onOpenRrHour: ((Long?) -> Unit)? = null,
    onOpenBehaviours: (() -> Unit)? = null,
) {
    BackHandler { onEvent(Timeline36hEvent.Back) }
    val normalizedModel = remember(model) { normalizeTimelineTo36h(model) }
    var localCutoffExpanded by rememberSaveable(initialCutoffExpanded) { mutableStateOf(initialCutoffExpanded) }
    val cutoffExpanded = normalizedModel.cutoffDrawerExpanded || (initialCutoffExpanded && localCutoffExpanded)
    var showCaffeine by rememberSaveable(model.selectedDate) { mutableStateOf(false) }
    var savedMs by rememberSaveable(model.selectedDate, initialSelectedEpochSec) {
        mutableStateOf(initialSelectedEpochSec?.times(1_000L))
    }
    val syncCursor = remember(model.selectedDate, initialSelectedEpochSec) { PlotSyncCursor(savedMs) }
    LaunchedEffect(syncCursor) {
        androidx.compose.runtime.snapshotFlow { syncCursor.cursorEpochMs }.collect { savedMs = it }
    }
    val dispatchEvent: (Timeline36hEvent) -> Unit = { ev ->
        if (initialCutoffExpanded && ev == Timeline36hEvent.ToggleCutoffDrawer) {
            localCutoffExpanded = !localCutoffExpanded
        }
        if (ev == Timeline36hEvent.OpenRrOscilloscope && onOpenRrHour != null) {
            val seam = normalizedModel.model
            val start = if (seam == null) null else syncCursor.cursorEpochMs?.let { ms ->
                val anchor = seam.windowStartEpochSec + (seam.nowFraction * seam.windowDurationSec).toLong()
                if (ms / 1_000L > anchor) null else java.time.Instant.ofEpochMilli(ms).atZone(seam.zone)
                    .truncatedTo(java.time.temporal.ChronoUnit.HOURS).toEpochSecond()
            }
            onOpenRrHour(start)
        } else onEvent(ev)
    }
    val facts = model.caffeine
    val zone = normalizedModel.model?.zone
    val latest = if (zone == null) null else facts?.latestEpochSec?.let { formatSpacetimeClockHm(it, zone) }
    if (showCaffeine && zone != null) {
        Dialog(
            onDismissRequest = { showCaffeine = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { showCaffeine = false } })
                LatestCaffeineSheet(CaffeineFacts(
                    latest = latest ?: "Unavailable",
                    bedtime = formatSpacetimeClockHm(model.defaultCutoffEpochSec, zone),
                    doseMg = facts?.doseMg?.let { GooseFormatter.amount(it, DoseUnit.MG).text } ?: "Not recorded",
                    thresholdMg = facts?.thresholdMg?.let { GooseFormatter.amount(it, DoseUnit.MG).text } ?: "—",
                    atBedMg = facts?.atBedMg?.let { GooseFormatter.level(it, DoseUnit.MG).text } ?: "Unknown",
                    halfLifeHours = facts?.halfLifeHours?.let { it.toString() + " h" } ?: "Unknown",
                    passed = facts?.passed == true,
                )) { showCaffeine = false }
            }
        }
    }
    val tokens = GooseTheme.tokens
    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
        modifier = modifier.testTag("timeline_36h_screen"),
    ) {
        item(key = "timeline_top_bar", contentType = "top_bar") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                GooseBar(
                    mode = BarMode.Top(back = Action("back", "Back")),
                    title = Core14Type.Title("36h", "Timeline", 24, maxLines = 1, softWrap = false),
                    leading = {},
                    trailing = {
                        if (!normalizedModel.strapChrome.connected && !normalizedModel.strapChrome.scanning && !normalizedModel.strapChrome.backfilling) {
                            GoosePill(
                                PillSpec(
                                    kind = PillSpec.Kind.Chip,
                                    actions = listOf(Action("strap_status", "Strap")),
                                    dot = Signal.Neutral,
                                    singleLine = true,
                                ),
                                modifier = Modifier.testTag("timeline_strap_pill"),
                            ) { onEvent(Timeline36hEvent.OpenStrapHub) }
                        } else {
                            GooseStrapStatusDot(
                                chrome = normalizedModel.strapChrome,
                                onClick = { onEvent(Timeline36hEvent.OpenStrapHub) },
                                provenanceNote = normalizedModel.provenanceNote,
                            )
                        }
                    },
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) {
                        onEvent(Timeline36hEvent.Back)
                    }
                }
            }
        }

        if (normalizedModel.isLoading || normalizedModel.model == null) {
            item(key = "timeline_loading", contentType = "loading") {
                Box(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
                    GooseState(StateSpec(StateSpec.Kind.Loading, "Reading the 36-hour timeline")) {}
                }
            }
        } else {
            val seam = normalizedModel.model
            item(key = "timeline_scale", contentType = "scale") {
                TimelinePage(TimelineRead(latest ?: "—", onOpenBehaviours != null)) { intent ->
                    when (intent) {
                        TimelinePageIntent.Hour -> dispatchEvent(Timeline36hEvent.OpenRrOscilloscope)
                        TimelinePageIntent.Timeline -> Unit
                        TimelinePageIntent.ShortTrend -> dispatchEvent(Timeline36hEvent.SelectScale(SpacetimeScale.D21))
                        TimelinePageIntent.LongTrend -> dispatchEvent(Timeline36hEvent.SelectScale(SpacetimeScale.D90))
                        TimelinePageIntent.LatestCaffeine -> showCaffeine = true
                        TimelinePageIntent.Behaviours -> onOpenBehaviours?.invoke()
                    }
                }
            }
            item(key = "timeline_telemetry_band", contentType = "telemetry") {
                TimelineTelemetryBand(model = normalizedModel, seam = seam, syncCursor = syncCursor)
            }

            item(key = "timeline_hero", contentType = "hero") {
                Timeline36hStackedHero(
                    model = normalizedModel,
                    seam = seam,
                    syncCursor = syncCursor,
                )
            }

            item(key = "timeline_bento_pair", contentType = "bento") {
                TimelineLowerBentos(model = normalizedModel, seam = seam, onEvent = dispatchEvent)
            }

            item(key = "timeline_cutoff_drawer", contentType = "cutoff") {
                TimelineCutoffControl(model = normalizedModel, expanded = cutoffExpanded, onEvent = dispatchEvent)
            }

            item(key = "timeline_evidence", contentType = "evidence") {
                TimelineEvidenceGroup(model = normalizedModel, seam = seam, onEvent = dispatchEvent)
            }

            if (cutoffExpanded && seam.events.isNotEmpty()) {
                item(key = "timeline_events_header", contentType = "section_header") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                        Spacer(Modifier.height(GooseSpacing.S8))
                        CoreText("Logged events", size = 12, color = tokens.contentSecondary, mono = true)
                    }
                }
                items(seam.events, key = { it.id }, contentType = { "timeline_event" }) { ev ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                        GooseRow(
                            RowSpec(
                                mode = RowSpec.Mode.Standard,
                                title = ev.title,
                                subtitle = ev.detail.ifBlank { null },
                                timestamp = ev.timeLabel,
                            ),
                            leading = {},
                            trailing = {},
                        ) {}
                    }
                }
            }
            item(key = "timeline_bottom_clearance", contentType = "spacer") {
                Spacer(Modifier.navigationBarsPadding().height(GooseScrollDockClearance))
            }
        }
    }
}

@Composable
private fun TimelineTelemetryBand(
    model: Timeline36hUiModel,
    seam: SpacetimeSeamModel,
    syncCursor: PlotSyncCursor,
) {
    val tokens = GooseTheme.tokens
    val tzShort = remember(seam.zone) {
        seam.zone.getDisplayName(TextStyle.SHORT, Locale.US)
    }
    val dateLabel = remember(model.selectedDate, tzShort) {
        "${TodayDialLogic.dateLabel(model.selectedDate)} \u00B7 $tzShort"
    }
    val readout by remember(seam, syncCursor) {
        derivedStateOf {
            val epochMs = syncCursor.cursorEpochMs
            val frac = if (epochMs != null) {
                (((epochMs / 1_000L) - seam.windowStartEpochSec).toDouble() / seam.windowDurationSec.coerceAtLeast(1L))
                    .toFloat().coerceIn(0f, 1f)
            } else {
                seam.nowFraction.coerceIn(0f, 1f)
            }
            val clock = if (epochMs != null) formatSpacetimeClockHm(epochMs / 1_000L, seam.zone) else seam.nowClockLabel
            val hr = seam.heartBuckets?.at(epochMs?.div(1_000L))?.roundToInt()
            val caf = seam.pkTrajectories.firstOrNull { it.id.contains("caffeine", ignoreCase = true) }
            val cafText = caf?.let { traj ->
                val v = traj.sampleRaw(frac)
                if (v.isFinite() && v > 0.0) "${traj.shortName} ${TodayDialLogic.number(v, 1)} ${traj.unit} @ $clock" to traj.color else null
            }
            Triple(clock, hr, cafText)
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        CoreText(dateLabel, size = 12, color = tokens.coreMeta, mono = true)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            GooseDotMatrixText(
                text = readout.first,
                style = GooseType.HeroTile,
                color = tokens.contentPrimary,
                semanticText = "Time ${readout.first}",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
                CoreText(
                    readout.second?.let { "$it bpm" } ?: "\u2014 bpm",
                    size = 19,
                    weight = FontWeight.SemiBold,
                    color = tokens.contentPrimary,
                    mono = true,
                )
                CoreText("Ref", size = 12, color = tokens.coreInkTertiary, mono = true, modifier = Modifier.padding(bottom = GooseSpacing.S4))
            }
        }
        CoreText(
            readout.third?.first ?: "\u2014 mg @ ${readout.first}",
            size = 12,
            color = readout.third?.second ?: tokens.sigCaffeine,
            mono = true,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Timeline36hStackedHero(
    model: Timeline36hUiModel,
    seam: SpacetimeSeamModel,
    syncCursor: PlotSyncCursor,
) {
    val tokens = GooseTheme.tokens
    var lazySpacetime by remember(seam) {
        mutableStateOf<Spacetime36hSnapshotDto?>(null)
    }
    LaunchedEffect(seam) {
        lazySpacetime = Timeline36hCore21.fetchLazy(seam)
    }
    val gapWindow = remember(seam, lazySpacetime) {
        val nowEpoch = seam.windowStartEpochSec + (seam.nowFraction.toDouble() * seam.windowDurationSec).roundToLong()
        val span = seam.windowDurationSec.coerceAtLeast(1L).toDouble()
        lazySpacetime?.gaps.orEmpty()
            .map { it.startEpochSec to minOf(it.endEpochSec, nowEpoch) }
            .filter { (start, end) -> end - start >= 900L }
            .maxByOrNull { (start, end) -> end - start }
            ?.let { (start, end) ->
                val mins = ((end - start) / 60L).toInt()
                GapWindowInfo(
                    ((start - seam.windowStartEpochSec) / span).toFloat().coerceIn(0f, 1f),
                    ((end - seam.windowStartEpochSec) / span).toFloat().coerceIn(0f, 1f),
                    mins,
                    "${formatSpacetimeClockHm(start, seam.zone)}\u2013${formatSpacetimeClockHm(end, seam.zone)}",
                )
            }
    }
    val bedLabel = "Bed " + formatSpacetimeClockHm(model.defaultCutoffEpochSec, seam.zone)

    GooseSurface(
        tier = Tier.Instrument,
        wash = Wash.Hero(Signal.Neutral),
        cornerMark = false,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            val timelineSegs = remember(seam.sleepSegments) {
                seam.sleepSegments.mapNotNull { seg ->
                    val tier = Timeline36hCore21.stageLevel(seg.stage) ?: return@mapNotNull null
                    com.noop.ui.designsystem.Timeline36hSleepSeg(seg.startFraction, seg.endFraction, tier)
                }
            }
            val hrRuns = remember(seam.hrSamples, model.hrGapFraction) {
                com.noop.ui.designsystem.splitHrRunsAtGaps(seam.hrSamples, model.hrGapFraction)
            }
            val pkTracks = remember(seam.pkTrajectories) {
                seam.pkTrajectories.map {
                    com.noop.ui.designsystem.Timeline36hPkTrack("${it.shortName} \u00B7 ${it.unit}", it.color, it.normalizedSamples)
                }
            }
            val bedFrac = seam.fractionOf(model.defaultCutoffEpochSec)
            val gapMins = gapWindow?.minutes ?: 0
            com.noop.ui.designsystem.GooseTimeline36hPlot(
                hrRuns = hrRuns,
                sleepSegments = timelineSegs,
                pkTracks = pkTracks,
                nowFraction = seam.nowFraction,
                nowClockLabel = seam.nowClockLabel,
                bedFraction = bedFrac,
                bedClockLabel = formatSpacetimeClockHm(model.defaultCutoffEpochSec, seam.zone),
                bedBadgeLabel = bedLabel,
                gapStartFraction = gapWindow?.startFraction,
                gapEndFraction = gapWindow?.endFraction,
                gapMinutes = gapMins,
                axisTicks = seam.axisTicks,
                scrubFraction = syncCursor.cursorEpochMs?.let { ms ->
                    (((ms / 1_000L) - seam.windowStartEpochSec).toDouble() / seam.windowDurationSec.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)
                },
                onScrubFraction = { frac ->
                    syncCursor.cursorEpochMs = frac?.let { f ->
                        (seam.windowStartEpochSec + (f.coerceIn(0f, 1f).toDouble() * seam.windowDurationSec).roundToLong()) * 1_000L
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("timeline_36h_phosphor"),
            )

            if (pkTracks.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    pkTracks.forEach { track ->
                        GooseText(track.label, role = GooseType.AxisTabular, color = track.color)
                    }
                }
            }

            // Bottom hatched unmeasured gap banner inside hero card
            if (gapWindow != null) {
                TimelineGapStrip(gapWindow.interval, gapWindow.minutes)
            }
        }
    }
}

@Composable
internal fun TimelineGapStrip(interval: String, minutes: Int) {
    com.noop.ui.designsystem.GooseHatchedGapStrip(
        leftText = "//// $interval",
        rightText = "${minutes}m without heart rate",
    )
}

@Composable
private fun TimelineLowerBentos(
    model: Timeline36hUiModel,
    seam: SpacetimeSeamModel,
    onEvent: (Timeline36hEvent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val cutoffClock = formatSpacetimeClockHm(model.defaultCutoffEpochSec, seam.zone)
    val atBed = model.caffeine?.atBedMg ?: model.bedtimeCaffeineMg.takeIf {
        model.caffeine == null && model.cutoffEpochSec == model.defaultCutoffEpochSec && it > 0 && model.cutoffSlice?.amount != null
    }
    val isUnscored = atBed == null
    val peakHr = remember(seam.hrSamples) {
        seam.hrSamples.map { it.second }.filter { it.isFinite() && it > 0f }.maxOrNull()?.roundToInt()
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
        GooseBentoPair(
            first = {
                GooseSurface(Tier.Slab, Wash.None, false) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 96.dp)
                            .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button) { onEvent(Timeline36hEvent.ToggleCutoffDrawer) }
                            .padding(GooseSpacing.S12),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CoreText("Bedtime $cutoffClock", size = 12, color = tokens.sigCaffeine, mono = true)
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseNumeral(
                                if (isUnscored) "\u2014" else "${TodayDialLogic.atBedMilligrams(atBed ?: 0.0)}",
                                null,
                                Core14Type.Focal(26),
                                if (isUnscored) "Unscored at cutoff" else "${TodayDialLogic.atBedMilligrams(atBed ?: 0.0)} mg",
                            )
                            CoreText("mg", size = 13, color = tokens.coreMeta, mono = true, modifier = Modifier.padding(bottom = 4.dp))
                        }
                        CoreText(if (isUnscored) "Unscored @ cutoff" else "Caffeine est.", size = 12, color = tokens.coreInkTertiary, mono = true)
                    }
                }
            },
            second = {
                GooseSurface(Tier.Slab, Wash.None, false) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 96.dp)
                            .testTag("spacetime_scale_1h")
                            .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button) { onEvent(Timeline36hEvent.OpenRrOscilloscope) }
                            .padding(GooseSpacing.S12),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CoreText("Peak HR Ref", size = 12, color = tokens.coreMeta, mono = true)
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseNumeral(
                                peakHr?.toString() ?: "\u2014",
                                null,
                                Core14Type.Focal(26),
                                peakHr?.let { "$it bpm peak heart rate" } ?: "Peak heart rate unavailable",
                            )
                            CoreText("bpm", size = 13, color = tokens.coreMeta, mono = true, modifier = Modifier.padding(bottom = 4.dp))
                        }
                        CoreText("R-R Intervals \u203A", size = 12, color = tokens.sigOxygen, weight = FontWeight.SemiBold)
                    }
                }
            },
        )
    }
}

@Composable
private fun TimelineCutoffControl(
    model: Timeline36hUiModel,
    expanded: Boolean,
    onEvent: (Timeline36hEvent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val zone = model.model?.zone ?: java.time.ZoneOffset.UTC
    val cutoffClock = formatSpacetimeClockHm(model.cutoffEpochSec, zone)
    val modified = abs(model.cutoffEpochSec - model.defaultCutoffEpochSec) >= 60L
    val isUnscored = model.bedtimeCaffeineMg <= 0.0 || model.cutoffSlice?.amount == null
    val projectionLabel = if (isUnscored) "\u2014 mg" else "${TodayDialLogic.atBedMilligrams(model.bedtimeCaffeineMg)} mg"

    Column(
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        GooseSurface(Tier.Slab, Wash.None, false) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button) { onEvent(Timeline36hEvent.ToggleCutoffDrawer) }
                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S12),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                    CoreText("Level preview", size = 14, weight = FontWeight.SemiBold, color = tokens.contentPrimary)
                    CoreText("$cutoffClock \u00B7 $projectionLabel", size = 13, color = tokens.sigMelatonin, mono = true)
                }
                CoreText(
                    if (expanded) "Hide \u2304" else "Cutoff \u2303",
                    size = 12,
                    color = tokens.coreMeta,
                    mono = true,
                )
            }
        }

        if (expanded && model.cutoffRule != null) {
            GooseSurface(Tier.Elevated, Wash.Active(Signal.Melatonin), false) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText("BEDTIME CUTOFF CALIPER", role = GooseType.DiagnosticsMono, color = tokens.sigMelatonin)
                            CoreText("At cutoff: $projectionLabel", size = 13, color = tokens.contentPrimary, mono = true)
                        }
                        if (modified) {
                            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("reset_cutoff", "Reset")))) {
                                onEvent(Timeline36hEvent.ResetCutoff)
                            }
                        }
                    }
                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                        val rule = model.cutoffRule
                        val displayRule = if (
                            rule.unit.isNullOrBlank() &&
                            rule.min >= 1_000_000_000L &&
                            rule.step >= 60L &&
                            rule.step % 60L == 0L
                        ) {
                            rule.copy(quantum = 1.0 / 60.0, unit = "min")
                        } else {
                            rule
                        }
                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S8)) {
                            GooseScale(displayRule) { ev ->
                                val adj = ev.command as? Event.Command.Adjust
                                if (adj != null) onEvent(Timeline36hEvent.SetCutoffEpochSec(adj.quantum))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineEvidenceGroup(
    model: Timeline36hUiModel,
    seam: SpacetimeSeamModel,
    onEvent: (Timeline36hEvent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val hrRange = remember(seam.hrSamples) {
        val v = seam.hrSamples.map { it.second }.filter { it.isFinite() && it > 0f }
        if (v.isEmpty()) "\u2014" else "${v.min().roundToInt()}\u2013${v.max().roundToInt()} bpm"
    }
    val coverageSubtitle = model.evidence.firstOrNull()?.let { "${it.source} \u00B7 $hrRange \u00B7 ${it.coverage}" }
        ?: "Strap \u00B7 $hrRange"

    Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
        GooseSurface(Tier.Slab, Wash.None, false) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CoreText("Evidence", size = 15, weight = FontWeight.SemiBold, color = tokens.contentPrimary)
                    CoreText("source \u00B7 window", size = 11, color = tokens.coreInkTertiary, mono = true)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button) { onEvent(Timeline36hEvent.OpenRrOscilloscope) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText("Heart rate & HRV history", size = 14, color = tokens.contentPrimary, weight = FontWeight.Medium)
                        CoreText(coverageSubtitle, size = 12, color = tokens.coreInkTertiary, mono = true)
                    }
                    CoreText("\u203A", size = 16, color = tokens.coreInkTertiary)
                }
                Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.borderGraticuleFaint))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .goosePressable(pressedScale = GooseMotion.PRESS_SCALE, role = Role.Button) {
                            onEvent(Timeline36hEvent.SelectScale(SpacetimeScale.D90))
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText("Open Trends window", size = 14, color = tokens.contentPrimary, weight = FontWeight.Medium)
                        CoreText("90d synchronized lanes", size = 12, color = tokens.coreInkTertiary, mono = true)
                    }
                    CoreText("Trends \u203A", size = 13, color = tokens.sigOxygen, weight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private data class GapWindowInfo(
    val startFraction: Float,
    val endFraction: Float,
    val minutes: Int,
    val interval: String,
)

/**
 * Ensures `Timeline36hScreen` (including `S09-timeline-cutoff-drawer` when `initialCutoffExpanded = true`)
 * always renders a true 36-hour biological axis (`16:00, 00:00, 08:00, 16:00, 23:00, 04:00`) rather than a
 * compressed 25.5h window. Existing 36h seams pass through untouched.
 */
private fun normalizeTimelineTo36h(model: Timeline36hUiModel): Timeline36hUiModel {
    val seam = model.model ?: return model
    val targetDurSec = 36L * 3_600L
    if (seam.windowDurationSec >= 35L * 3_600L) return model
    val oldStart = seam.windowStartEpochSec.toDouble()
    val oldDur = seam.windowDurationSec.coerceAtLeast(1L).toDouble()
    val winEnd = oldStart + oldDur
    val winStart = winEnd - targetDurSec.toDouble()
    fun mapFrac(oldFrac: Float): Float {
        val epoch = oldStart + oldFrac.toDouble() * oldDur
        return ((epoch - winStart) / targetDurSec.toDouble()).toFloat().coerceIn(0f, 1f)
    }
    val resampledHr = seam.hrSamples
        .map { (f, bpm) -> mapFrac(f) to bpm }
        .filter { it.first in 0f..1f }
        .sortedBy { it.first }
    val resampledSleep = seam.sleepSegments
        .map { seg -> seg.copy(startFraction = mapFrac(seg.startFraction), endFraction = mapFrac(seg.endFraction)) }
        .filter { it.endFraction > it.startFraction }
    val resampledPk = seam.pkTrajectories.map { traj ->
        val n = traj.normalizedSamples.size
        val norm = FloatArray(n) { i ->
            val f36 = i.toDouble() / (n - 1).coerceAtLeast(1).toDouble()
            val epoch = winStart + f36 * targetDurSec.toDouble()
            val oldF = ((epoch - oldStart) / oldDur).toFloat()
            if (oldF < 0f) 0f else traj.sampleNormalized(oldF.coerceIn(0f, 1f))
        }
        val raw = DoubleArray(n) { i ->
            val f36 = i.toDouble() / (n - 1).coerceAtLeast(1).toDouble()
            val epoch = winStart + f36 * targetDurSec.toDouble()
            val oldF = ((epoch - oldStart) / oldDur).toFloat()
            if (oldF < 0f) 0.0 else traj.sampleRaw(oldF.coerceIn(0f, 1f))
        }
        traj.copy(normalizedSamples = norm, rawAmounts = raw)
    }
    val winStartLong = winStart.toLong()
    val seam36 = seam.copy(
        windowStartEpochSec = winStartLong,
        windowDurationSec = targetDurSec,
        nowFraction = mapFrac(seam.nowFraction),
        defaultBedtimeFraction = mapFrac(seam.defaultBedtimeFraction),
        hrSamples = resampledHr,
        sleepSegments = resampledSleep,
        pkTrajectories = resampledPk,
        events = seam.events.map { it.copy(xFraction = mapFrac(it.xFraction)) },
        axisTicks = timelineClockTicks(winStartLong, winStartLong + targetDurSec, seam.zone),
    )
    return model.copy(model = seam36)
}
