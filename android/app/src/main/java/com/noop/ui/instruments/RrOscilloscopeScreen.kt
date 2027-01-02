package com.noop.ui.instruments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.noop.ui.RRControls
import com.noop.ui.RRControlsIntent
import com.noop.ui.RRTransportRead
import com.noop.ui.RRPage
import com.noop.ui.RRPageIntent
import com.noop.ui.RRWindowLabel
import com.noop.analytics.spacetime.RrTrace
import com.noop.analytics.spacetime.formatRrGapMmSs
import com.noop.analytics.spacetime.isRrOffsetInUnmeasuredGap
import com.noop.analytics.spacetime.rrInstantBpmFromMs
import com.noop.data.RrWindowSnapshotDto
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.formatSpacetimeClockHms
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseRrTransportRuler
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseScrollDockClearance
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSyncCursor
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.instruments.GooseBeatLoomPlot
import com.noop.ui.designsystem.rrStageWord
import com.noop.ui.presenter.RrOscilloscopeEvent
import com.noop.ui.presenter.RrOscilloscopeUiModel
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

/**
 * Core-21 1-hour R-R Beat Oscilloscope screen (`GooseRoute.RrOscilloscope`):
 * - Teal-washed hero `GooseBeatLoomPlot` with dot-matrix R-R readout, dense beat waveform, right-edge gap hatch,
 *   30s stage ribbon, and synchronized `Yesterday` dual-waveform comparison lane.
 * - Compact 2×3 summary card (`Mean R-R`, `RMSSD`, `HR range`, `Deep / REM beats`, amber `Gaps > 2.5 s`,
 *   `Coverage`), single-row `Play R-R` + `Haptic + Piezo` + `Compare On` transport bar, and audit caption.
 */
@Composable
internal fun RrOscilloscopeScreen(
    model: RrOscilloscopeUiModel,
    onEvent: (RrOscilloscopeEvent) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
    initialTransportExpanded: Boolean = false,
) {
    var transportExpanded by rememberSaveable(initialTransportExpanded) { mutableStateOf(initialTransportExpanded) }
    BackHandler {
        if (transportExpanded) transportExpanded = false else onEvent(RrOscilloscopeEvent.Back)
    }
    val syncCursor = remember(model.windowStartEpochSec) { PlotSyncCursor() }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    LaunchedEffect(model.isPlaying, landscape) {
        if (model.isPlaying) {
            transportExpanded = false
            // Back and the trace belong to the same playback view. Jumping past the
            // header left its navigation target outside the viewport during playback.
            listState.scrollToItem(0)
        }
    }
    val traceForScrub = model.intervalsModel?.trace
    LaunchedEffect(syncCursor, traceForScrub) {
        snapshotFlow { syncCursor.cursorEpochMs }.collectLatest { ms ->
            val offsetSec = ms?.let { epochMs ->
                val t = traceForScrub ?: return@let null
                ((epochMs / 1000.0) - t.windowStartSec.toDouble()).coerceIn(0.0, t.windowDurationSec)
            }
            onEvent(RrOscilloscopeEvent.SetScrubOffset(offsetSec))
        }
    }

    val stepper: @Composable () -> Unit = {
        val date = java.time.Instant.ofEpochSecond(model.windowStartEpochSec).atZone(model.zone).toLocalDate()
        RRPage(RRWindowLabel(com.noop.ui.today.TodayDialLogic.dateLabel(date) + " · " + model.windowClockLabel,
            model.canStepForward)) { intent ->
            onEvent(RrOscilloscopeEvent.StepHour(if (intent == RRPageIntent.Earlier) -1 else 1))
        }
    }
    val transport: @Composable () -> Unit = {
        RRControls(RRTransportRead(model.isPlaying, model.unavailable, model.playbackOutput.label,
            model.compareTrace?.title?.takeIf { model.canCompare }, model.compareEnabled && model.canCompare)) { intent ->
            when (intent) {
                RRControlsIntent.PlayPause -> onEvent(RrOscilloscopeEvent.TogglePlayPause)
                RRControlsIntent.Output -> onEvent(RrOscilloscopeEvent.CyclePlaybackOutput)
                RRControlsIntent.Compare -> onEvent(RrOscilloscopeEvent.ToggleCompare)
                RRControlsIntent.Transport -> {
                    onEvent(RrOscilloscopeEvent.StopPlayback)
                    transportExpanded = true
                }
            }
        }
    }

    val showTransport = transportExpanded && model.intervalsModel != null
    Box(modifier.fillMaxSize().testTag("rr_oscilloscope_screen")) {
        GooseScreen(
            mode = ScreenMode.Instrument,
            listState = listState,
            modifier = Modifier.fillMaxSize().then(if (showTransport) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
        item(key = "rr_top_bar", contentType = "top_bar") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                val configuration = LocalConfiguration.current
                val separateNight = configuration.screenWidthDp < 350 * LocalDensity.current.fontScale
                val night: @Composable () -> Unit = {
                    GoosePill(
                        PillSpec(
                            kind = PillSpec.Kind.Chip,
                            actions = listOf(Action("rr_night_breakdown", "\u263E Night breakdown")),
                            singleLine = true,
                        ),
                        modifier = Modifier.testTag("rr_night_breakdown_pill"),
                    ) { onEvent(RrOscilloscopeEvent.OpenSleepNight) }
                }
                GooseBar(
                    mode = BarMode.Top(back = Action("back", "Back")),
                    title = Core14Type.Title("R-R", "Intervals", 22, maxLines = 1, softWrap = false),
                    leading = {},
                    trailing = { if (!separateNight) night() },
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) {
                        onEvent(RrOscilloscopeEvent.Back)
                    }
                }
                if (separateNight) Row(Modifier.align(Alignment.End)) { night() }
            }
        }

        if (model.isLoading || model.intervalsModel == null) {
            item(key = "rr_loading", contentType = "loading") {
                Box(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
                    GooseState(StateSpec(StateSpec.Kind.Loading, "Reading beat intervals")) {}
                }
            }
        } else {
            item(key = "rr_hero", contentType = "hero") {
                if (landscape) {
                    Row(Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1.5f)) { RrOscilloscopeHero(model, syncCursor) }
                        Column(Modifier.weight(1f)) {
                            stepper()
                            transport()
                        }
                    }
                } else {
                    stepper()
                    RrOscilloscopeHero(model, syncCursor)
                    transport()
                }
            }

            model.facts?.takeIf { it.rawBeatCount > 0 }?.let { facts ->
                item(key = "rr_facts", contentType = "facts") {
                    RrAutonomicSummary(facts = facts)
                }
            }

            item(key = "rr_audit_footer", contentType = "footer") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    val footerProvenance = model.unavailable ?: model.provenanceLine
                    if (footerProvenance.isNotBlank()) {
                        CoreText(
                            footerProvenance,
                            size = 11,
                            color = GooseTheme.tokens.coreInkTertiary,
                            mono = true,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().testTag("rr_provenance"),
                        )
                    }
                    if (model.truncationNotice != null) {
                        CoreText(
                            model.truncationNotice,
                            size = 11,
                            color = GooseTheme.tokens.sigCaffeine,
                            mono = true,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().testTag("rr_truncation_notice"),
                        )
                    }
                }
            }

            item(key = "rr_bottom_clearance", contentType = "spacer") {
                Spacer(Modifier.navigationBarsPadding().height(GooseScrollDockClearance))
            }
        }
    }

        if (showTransport) {
            RrTransportSheetOverlay(
                model = model,
                onDismiss = { transportExpanded = false },
                onEvent = onEvent,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RrTransportSheetOverlay(
    model: RrOscilloscopeUiModel,
    onDismiss: () -> Unit,
    onEvent: (RrOscilloscopeEvent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val compareAvailable = model.canCompare
    val trace = model.intervalsModel?.trace
    val traceDurSec = trace?.windowDurationSec?.roundToInt()?.toLong() ?: 3_600L
    val viewportStartSec = model.windowStartEpochSec
    val viewportEndSec = model.windowStartEpochSec + traceDurSec
    val gapSec = model.facts?.totalGapSec
        ?: trace?.let { RrTrace.unmeasuredRanges(it).sumOf { g -> (g.endOffsetSec - g.startOffsetSec).coerceAtLeast(0.0) } }
        ?: 0.0
    val lastBeatOffsetSec = trace?.beats?.maxOfOrNull { it.offsetSec }?.toLong() ?: traceDurSec
    val cutoffEpochSec = (viewportStartSec + lastBeatOffsetSec).coerceIn(viewportStartSec, viewportEndSec)
    val cutoffFraction = ((cutoffEpochSec - viewportStartSec).toFloat() / traceDurSec.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
    val tailSec = (viewportEndSec - cutoffEpochSec).coerceAtLeast(0L)
    val gapBadgeText = when {
        model.unavailable != null -> "—"
        gapSec > 0.0 -> formatRrGapMmSs(gapSec) + " gap"
        else -> "No gap"
    }
    val tzLabel = remember(model.zone, viewportStartSec) {
        java.time.format.DateTimeFormatter.ofPattern("z").withZone(model.zone).format(java.time.Instant.ofEpochSecond(viewportStartSec))
    }
    val vpStartLabel = remember(viewportStartSec, model.zone) { formatSpacetimeClockHm(viewportStartSec, model.zone) }
    val vpMidLabel = remember(viewportStartSec, viewportEndSec, model.zone) {
        formatSpacetimeClockHm((viewportStartSec + viewportEndSec) / 2L, model.zone)
    }
    val cutoffLabel = remember(cutoffEpochSec, model.zone) { formatSpacetimeClockHm(cutoffEpochSec, model.zone) }
    val vpEndLabel = remember(viewportEndSec, model.zone) { formatSpacetimeClockHm(viewportEndSec, model.zone) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        // Keep dismissal behind the pane. A clickable ancestor would merge the sheet's pane title.
        Spacer(
            Modifier.matchParentSize()
                .background(tokens.surfaceVoid.copy(alpha = 0.68f))
                .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
        )
        Box(Modifier.padding(horizontal = GooseSpacing.S8)) {
            GoosePeekingSheetDeck(
                eyebrow = "TRANSPORT & SIGNAL",
                title = Core14Type.Title("R-R Transport", "& Signal", sizeSp = 22),
                wash = Wash.Active(Signal.Oxygen),
                onDismiss = onDismiss,
                modifier = Modifier.testTag("rr_transport_sheet_deck"),
                footer = { RrTransportFooter(model, onDismiss, onEvent) },
            ) {
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    model.unavailable?.let { CoreText(it, size = 14, color = tokens.contentPrimary) }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        CoreText(
                            "Viewport \u00B7 $tzLabel $vpStartLabel\u2013$vpEndLabel",
                            role = GooseType.AxisTabular,
                            modifier = Modifier.align(Alignment.CenterVertically).padding(end = GooseSpacing.S8),
                            color = tokens.contentPrimary,
                            weight = FontWeight.SemiBold,
                        )
                        if (model.unavailable == null) GooseBadgeTag(
                            text = gapBadgeText,
                            textColor = tokens.sigCaffeine,
                            fillColor = tokens.sigCaffeine.copy(alpha = 0.14f),
                            rimColor = tokens.sigCaffeine.copy(alpha = 0.45f),
                            mono = true,
                        )
                    }
                    if (model.unavailable == null) Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                        GooseRrTransportRuler(
                            vpStartLabel = vpStartLabel,
                            vpMidLabel = vpMidLabel,
                            vpEndLabel = vpEndLabel,
                            cutoffFraction = cutoffFraction,
                            modifier = Modifier.padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                        )
                    }
                    if (model.unavailable == null) GooseRow(RowSpec(RowSpec.Mode.Compact, "Last capture", accessory = RowSpec.Accessory.Value("$cutoffLabel $tzLabel")), {}, {}) {}
                    if (model.unavailable == null && tailSec >= 60L) {
                        GooseRow(
                            RowSpec(
                                RowSpec.Mode.Compact,
                                "No beats after",
                                subtitle = "$cutoffLabel\u2013$vpEndLabel",
                                accessory = RowSpec.Accessory.Value(formatRrGapMmSs(tailSec.toDouble())),
                            ),
                            {},
                            {},
                        ) {}
                    }
                    GooseRow(RowSpec(RowSpec.Mode.Compact, "Measured beats", accessory = RowSpec.Accessory.Value(model.intervalsModel?.trace?.beats?.size?.let { "%,d".format(it) } ?: "\u2014")), {}, {}) {}
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        GoosePill(
                            PillSpec(PillSpec.Kind.Chip, listOf(Action("rr_sheet_out", model.playbackOutput.label)), dot = Signal.Oxygen, singleLine = true),
                        ) { onEvent(RrOscilloscopeEvent.CyclePlaybackOutput) }
                        GoosePill(
                            PillSpec(
                                PillSpec.Kind.Chip,
                                listOf(Action("rr_sheet_cmp", if (model.unavailable != null) "Compare" else if (!compareAvailable) "No prior night" else if (model.compareEnabled) "Compare: Prior" else "Compare: Off", enabled = compareAvailable)),
                                dot = if (model.compareEnabled && compareAvailable) Signal.Recovery else Signal.Neutral,
                                singleLine = true,
                            ),
                        ) { onEvent(RrOscilloscopeEvent.ToggleCompare) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RrTransportFooter(
    model: RrOscilloscopeUiModel,
    onDismiss: () -> Unit,
    onEvent: (RrOscilloscopeEvent) -> Unit,
) {
    val available = model.unavailable == null
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            GooseButton(
                "‹ −1h", GooseButtonKind.Secondary,
                Modifier.semantics { contentDescription = "Previous hour" },
            ) { onEvent(RrOscilloscopeEvent.StepHour(-1)) }
            GooseButton(
                when {
                    !available -> "Unavailable"
                    model.isPlaying -> "Stop R-R"
                    else -> "Play R-R"
                },
                GooseButtonKind.Main,
                enabled = available,
            ) {
                if (available) {
                    onDismiss()
                    onEvent(RrOscilloscopeEvent.TogglePlayPause)
                }
            }
            GooseButton(
                "+1h ›", GooseButtonKind.Secondary,
                Modifier.semantics { contentDescription = "Next hour" },
                enabled = model.canStepForward,
            ) { onEvent(RrOscilloscopeEvent.StepHour(1)) }
        },
    ) { (previous, playback, next), constraints ->
        // Keep the hour buttons together. Use the actual labels, including the button padding and font scale.
        val width = constraints.maxWidth
        val gap = GooseSpacing.S8.roundToPx()
        val step = maxOf(previous.maxIntrinsicWidth(Constraints.Infinity), next.maxIntrinsicWidth(Constraints.Infinity))
        val stacked = 2 * (step + gap) + playback.maxIntrinsicWidth(Constraints.Infinity) > width
        val stepWidth = if (stacked) (width - gap).coerceAtLeast(0) / 2 else step
        val back = previous.measure(Constraints.fixedWidth(stepWidth))
        val forward = next.measure(Constraints.fixedWidth(stepWidth))
        val play = playback.measure(Constraints.fixedWidth(if (stacked) width else width - 2 * (stepWidth + gap)))
        val rowHeight = maxOf(back.height, forward.height)
        val height = if (stacked) rowHeight + gap + play.height else maxOf(rowHeight, play.height)
        layout(width, height) {
            back.placeRelative(0, 0)
            forward.placeRelative(width - stepWidth, 0)
            if (stacked) play.placeRelative(0, rowHeight + gap) else play.placeRelative(stepWidth + gap, 0)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RrOscilloscopeHero(
    model: RrOscilloscopeUiModel,
    syncCursor: PlotSyncCursor,
) {
    val intervals = model.intervalsModel ?: return
    val trace = intervals.trace
    val tokens = GooseTheme.tokens
    val compact = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    var lazyRrWindow by remember(intervals) {
        mutableStateOf<RrWindowSnapshotDto?>(null)
    }
    LaunchedEffect(intervals) {
        lazyRrWindow = RrOscilloscopeCore21.fetchLazy(intervals)
    }
    val defaultAnchorOffsetSec = remember(trace.beats) {
        (trace.beats.maxByOrNull { it.rrMs } ?: trace.beats.lastOrNull())?.offsetSec
    }
    val playheadOffsetSec = model.playbackOffsetSec ?: syncCursor.cursorEpochMs?.let { epochMs ->
        ((epochMs / 1000.0) - trace.windowStartSec.toDouble()).coerceIn(0.0, trace.windowDurationSec)
    } ?: defaultAnchorOffsetSec
    val beatLoomSpec = remember(intervals, lazyRrWindow, model.compareTrace, model.compareEnabled, playheadOffsetSec, model.zone, tokens, compact) {
        RrOscilloscopeCore21.beatLoomSpec(
            intervals = intervals,
            snapshot = lazyRrWindow,
            compareBeats = if (model.compareEnabled) model.compareTrace?.beats else null,
            compareLabel = model.compareTrace?.title ?: "Yesterday",
            playheadOffsetSec = playheadOffsetSec,
            zone = model.zone,
            tokens = tokens,
        ).copy(height = when {
            model.compareEnabled && model.canCompare -> if (compact) 268.dp else 352.dp
            compact -> 168.dp
            else -> 224.dp
        })
    }

    // Single-source gap duration shared across header pill, plot gap badge, summary card, and provenance footer.
    val maxGapLabel = remember(model.facts, trace) {
        val gapSec = model.facts?.totalGapSec
            ?: RrTrace.unmeasuredRanges(trace).sumOf { (it.endOffsetSec - it.startOffsetSec).coerceAtLeast(0.0) }
        if (trace.beats.isNotEmpty() && gapSec >= 60.0) "${formatRrGapMmSs(gapSec)} gap in 1h view" else null
    }

    val dayLabel = com.noop.ui.today.TodayDialLogic.dateLabel(
        java.time.Instant.ofEpochSecond(trace.windowStartSec).atZone(model.zone).toLocalDate())
    val playbackMs = model.playbackOffsetSec?.let { trace.windowStartSec * 1000L + (it * 1000).toLong() }
    val readout by remember(trace, model.compareTrace, model.compareEnabled, model.zone, dayLabel, playbackMs, syncCursor) {
        derivedStateOf {
            val epochMs = playbackMs ?: syncCursor.cursorEpochMs
            if (trace.beats.isEmpty()) {
                RrCursorSummary("—", "", "Not measured", "", "", inGap = false)
            } else if (epochMs == null) {
                val anchorBeat = trace.beats.maxByOrNull { it.rrMs } ?: trace.beats.lastOrNull()
                val rrMs = anchorBeat?.rrMs?.roundToInt()
                val bpm = anchorBeat?.rrMs?.let(::rrInstantBpmFromMs)
                val stage = anchorBeat?.let { b ->
                    trace.epochs.firstOrNull { b.offsetSec in it.offsetSec..(it.offsetSec + it.durationSec) }?.stage
                }?.let(::rrStageWord)
                val anchorClock = anchorBeat?.let { b ->
                    formatSpacetimeClockHms(trace.windowStartSec + b.offsetSec.toLong(), model.zone)
                } ?: "\u2014"
                RrCursorSummary(
                    primaryMs = rrMs?.let { "%,d".format(it) } ?: "\u2014",
                    unit = if (rrMs != null) "ms" else "",
                    leftSub = "$dayLabel \u00B7 ${"%,d".format(trace.beats.size)} beats",
                    rightClock = anchorClock,
                    rightMeta = listOfNotNull(bpm?.let { "$it bpm" }, stage).joinToString(" \u00B7 ").ifEmpty { "\u2014" },
                    inGap = trace.beats.isEmpty(),
                )
            } else {
                val offsetSec = ((epochMs / 1000.0) - trace.windowStartSec.toDouble()).coerceIn(0.0, trace.windowDurationSec)
                val inGap = isRrOffsetInUnmeasuredGap(trace, offsetSec)
                if (inGap) {
                    val gapClock = formatSpacetimeClockHms(trace.windowStartSec + offsetSec.toLong(), model.zone)
                    RrCursorSummary("\u2014", "", "No signal", gapClock, "Dropout > 2.5 s", inGap = true)
                } else {
                    val idx = RrTrace.nearestBeatIndex(trace.beats, offsetSec)
                    val beat = trace.beats.getOrNull(idx)
                    val rrMs = beat?.rrMs?.roundToInt()
                    val bpm = beat?.rrMs?.let(::rrInstantBpmFromMs)
                    val stage = trace.epochs.firstOrNull { offsetSec in it.offsetSec..(it.offsetSec + it.durationSec) }?.stage?.let(::rrStageWord)
                    val beatClock = formatSpacetimeClockHms(trace.windowStartSec + (beat?.offsetSec ?: offsetSec).toLong(), model.zone)
                    RrCursorSummary(
                        primaryMs = rrMs?.let { "%,d".format(it) } ?: "\u2014",
                        unit = if (rrMs != null) "ms" else "",
                        leftSub = "$dayLabel \u00B7 ${"%,d".format(trace.beats.size)} beats",
                        rightClock = beatClock,
                        rightMeta = listOfNotNull(bpm?.let { "$it bpm" }, stage).joinToString(" \u00B7 "),
                        inGap = false,
                    )
                }
            }
        }
    }

    GooseSurface(
        tier = Tier.Instrument,
        wash = Wash.Hero(Signal.Oxygen),
        cornerMark = false,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Column(
                Modifier.fillMaxWidth().testTag("rr_readout_v2"),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                // The date and beat count must not take space from the seconds of the running clock.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseDotMatrixText(
                            text = readout.primaryMs,
                            style = GooseType.HeroTile,
                            color = if (readout.inGap) tokens.sigCaffeine else tokens.contentPrimary,
                            semanticText = "${readout.primaryMs} ${readout.unit}".trim(),
                            modifier = Modifier.testTag("rr_readout_value_v2"),
                        )
                        if (readout.unit.isNotEmpty()) {
                            CoreText(readout.unit, size = 14, color = tokens.coreMeta, mono = true, modifier = Modifier.padding(bottom = 4.dp))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (model.pulseActive) {
                            com.noop.ui.designsystem.GooseDot(tokens.sigMint, size = GooseSpacing.S8)
                        }
                        CoreText(readout.rightClock, size = 15, weight = FontWeight.SemiBold, color = tokens.contentPrimary, mono = true)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    CoreText(
                        readout.leftSub,
                        size = 12,
                        color = if (readout.inGap) tokens.sigCaffeine else tokens.coreMeta,
                        mono = true,
                        modifier = Modifier.weight(1f).then(if (readout.inGap) Modifier.testTag("rr_no_signal_v2") else Modifier),
                    )
                    CoreText(readout.rightMeta, size = 12, color = tokens.coreMeta, mono = true)
                }
                val skipping = model.skippingGapSec?.takeIf { model.isPlaying }?.roundToInt()
                if (skipping != null) {
                    val duration = listOfNotNull(
                        "${skipping / 60} min".takeIf { skipping >= 60 },
                        "${skipping % 60} sec".takeIf { skipping % 60 != 0 },
                    ).joinToString(" ")
                    CoreText(
                        "Skipping $duration gap",
                        role = GooseType.AxisTabular,
                        color = tokens.sigCaffeine,
                        modifier = Modifier.align(Alignment.End).padding(vertical = GooseSpacing.S4)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else if (maxGapLabel != null) {
                    GooseBadgeTag(
                        text = maxGapLabel,
                        modifier = Modifier.align(Alignment.End),
                        textColor = tokens.sigCaffeine,
                        fillColor = tokens.sigCaffeine.copy(alpha = 0.14f),
                        rimColor = tokens.sigCaffeine.copy(alpha = 0.45f),
                        mono = true,
                    )
                }
            }

            CoreText(model.unavailable ?: "R-R intervals · ms", size = 13, color = tokens.contentPrimary,
                weight = FontWeight.SemiBold, modifier = Modifier.testTag("rr_trace_label"))
            GooseBeatLoomPlot(
                spec = beatLoomSpec,
                modifier = Modifier.fillMaxWidth().testTag("rr_plot_v2"),
                onScrubMinute = { minute ->
                    syncCursor.cursorEpochMs = (trace.windowStartSec * 1_000L) + (minute * 60_000f).toLong()
                },
            )

            Spacer(Modifier.fillMaxWidth().height(1.dp).background(tokens.borderGraticuleFaint))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                CoreText("Sleep stages", size = 11, color = tokens.coreInkTertiary, mono = true,
                    modifier = Modifier.padding(end = GooseSpacing.S8))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    StageLegendDot(tokens.sigSleep, "Deep")
                    StageLegendDot(tokens.sigOxygen.copy(alpha = 0.58f), "REM")
                    StageLegendDot(tokens.stageLight.copy(alpha = 0.42f), "Light")
                }
            }
        }
    }
}

@Composable
private fun StageLegendDot(color: Color, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        com.noop.ui.designsystem.GooseDot(color, size = GooseSpacing.S8)
        CoreText(label, size = 11, color = GooseTheme.tokens.coreMeta, mono = true)
    }
}

private data class RrCursorSummary(
    val primaryMs: String,
    val unit: String,
    val leftSub: String,
    val rightClock: String,
    val rightMeta: String,
    val inGap: Boolean,
)

@Composable
private fun RrAutonomicSummary(facts: com.noop.analytics.spacetime.RrAutonomicFacts) {
    val tokens = GooseTheme.tokens
    val hasGaps = !facts.gapsOverThresholdText.startsWith("0")
    Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
        GooseSurface(Tier.Slab, Wash.None, false, Modifier.testTag("rr_facts_bento_v2")) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    RrSummaryItem("Mean R-R", facts.meanRrText, tokens.contentPrimary, Modifier.weight(1f))
                    RrSummaryItem(if (facts.hasRmssdComparison) "RMSSD vs prior" else "RMSSD",
                        facts.rmssdVsPriorText, tokens.contentPrimary, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    RrSummaryItem("HR range", facts.hrRangeText, tokens.contentPrimary, Modifier.weight(1f))
                    RrSummaryItem("Deep / REM beats", facts.deepRemBeatsText, tokens.contentPrimary, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    RrSummaryItem(
                        "Gaps > 2.5 s",
                        facts.gapsOverThresholdText,
                        if (hasGaps) tokens.sigCaffeine else tokens.contentPrimary,
                        Modifier.weight(1f),
                    )
                    RrSummaryItem("Coverage", facts.coverageText, tokens.contentPrimary, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun RrSummaryItem(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText(label, size = 11, color = GooseTheme.tokens.coreInkTertiary, mono = true)
        CoreText(value, size = 16, weight = FontWeight.SemiBold, color = valueColor, mono = true)
    }
}
