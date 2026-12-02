package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ui.HapticPrefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt

private const val UNIFIED_SCRUB_HOLD_MS = 140L
private const val UNIFIED_SCRUB_SLOP_FACTOR = 0.5f
private const val UNIFIED_SCRUB_AXIS_RATIO = 1.25f

@Stable
internal class UnifiedDayProfileScrubHolder {
    var activeOffsetS by mutableStateOf<Double?>(null)
    var isPinned by mutableStateOf(false)
    var isDragging by mutableStateOf(false)
    var lastHapticBucket by mutableLongStateOf(-1L)

    fun select(offsetS: Double, pin: Boolean) {
        activeOffsetS = offsetS
        isPinned = pin
        isDragging = !pin
    }

    fun dismiss() {
        activeOffsetS = null
        isPinned = false
        isDragging = false
        lastHapticBucket = -1L
    }
}

/**
 * Braun/Leica unified 24-hour logic-analyzer instrument shared by `GooseDayTimelineScreen` and
 * `GoosePkScreen` Tab 1:
 * - Upper Aperture (`164dp`): Measured HR (`Left`) + 1-tap right-axis lens (`STRESS` / `BURN`),
 *   with `SLEEP`/`NAP`/`WORKOUT`/`OFF_WRIST` spans and nocturnal RHR Nadir hollow ring.
 * - `4dp` hairline seam (zero duplicate X-ticks between apertures).
 * - Lower Docked Sub-Aperture (`26dp`, collapsing to `0dp` when unlogged):
 *   `6dp` weekly GLP-1 depot crown + `8dp` PK luminance strip + `10dp` proportional meal energy stems, separated by two `1dp` gaps.
 * - Shared `16dp` DST-safe bottom clock strip on ONE exact `PlotX(34.dp, width - 34.dp)` and ONE continuous
 *   `1dp` Bone crosshair (`drawWithCache` static layer + draw-phase-only `drawBehind` dynamic overlay, zero gradients).
 */
@Composable
internal fun GooseUnifiedDayProfileChart(
    prepared: PreparedUnifiedDayProfile,
    datasetKey: DatasetKey,
    title: String,
    kicker: String,
    restValue: String,
    restTag: String,
    restLegend: String?,
    initialLens: UnifiedDayLens = UnifiedDayLens.STRESS,
    maxHr: Int = 190,
    externalPinnedWindowId: String? = null,
    onOpenBodyLoadPk: (() -> Unit)? = null,
    onOpenSleep: (() -> Unit)? = null,
    onOpenWorkoutId: ((String) -> Unit)? = null,
    fullScreenLandscape: Boolean = false,
    landscapeDateLabel: String? = null,
    sessionHolder: UnifiedDayProfileSessionHolder? = null,
    sessionEpochDay: Long? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val scrubHolder = remember { UnifiedDayProfileScrubHolder() }
    var localLens by rememberSaveable(initialLens.name) { mutableStateOf(initialLens) }
    val activeLens = sessionHolder?.activeLens ?: localLens
    val selectLens: (UnifiedDayLens) -> Unit = { next ->
        localLens = next
        sessionHolder?.updateLens(next)
    }
    var pinnedWindow by remember(datasetKey) { mutableStateOf<ChartWindow?>(null) }

    LaunchedEffect(datasetKey, sessionEpochDay) {
        val savedPin = if (sessionHolder != null && sessionEpochDay != null) {
            sessionHolder.pinnedOffsetForDay(sessionEpochDay)
        } else {
            null
        }
        if (savedPin != null) {
            scrubHolder.select(savedPin, pin = true)
            val ts = prepared.dayChart.dayWindow.startS + round(savedPin).toLong()
            pinnedWindow = GooseDayChartMath.windowAtTimestamp(prepared.dayChart.windows, ts)
        } else {
            scrubHolder.dismiss()
            pinnedWindow = null
        }
    }
    LaunchedEffect(scrubHolder.activeOffsetS, scrubHolder.isPinned, sessionEpochDay) {
        if (sessionHolder != null && sessionEpochDay != null && !scrubHolder.isDragging) {
            sessionHolder.updateScrub(sessionEpochDay, scrubHolder.activeOffsetS, scrubHolder.isPinned)
        }
    }
    LaunchedEffect(externalPinnedWindowId, prepared.dayChart.windows) {
        if (externalPinnedWindowId != null) {
            pinnedWindow = prepared.dayChart.windows.firstOrNull { it.id == externalPinnedWindowId }
        }
    }

    val clearSelection: () -> Unit = {
        scrubHolder.dismiss()
        pinnedWindow = null
        sessionHolder?.updateScrub(sessionEpochDay, null, isPinned = false)
    }

    BackHandler(enabled = scrubHolder.isPinned || pinnedWindow != null) {
        clearSelection()
    }

    val activeOffsetS = scrubHolder.activeOffsetS
    val scrubReadout = remember(prepared, activeOffsetS, activeLens, maxHr) {
        activeOffsetS?.let { GooseUnifiedDayProfileMath.readoutAtOffset(prepared, it, activeLens, maxHr) }
    }
    val activeHud = remember(scrubReadout, pinnedWindow, scrubHolder.isDragging) {
        buildUnifiedHudReadout(scrubReadout, pinnedWindow, scrubHolder.isDragging)
    }

    val leftGutterPx = with(density) { UNIFIED_LEFT_GUTTER_DP.dp.toPx() }
    val rightGutterPx = with(density) { UNIFIED_RIGHT_GUTTER_DP.dp.toPx() }
    val xLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(color = tokens.contentTertiary)
    }

    if (fullScreenLandscape) {
        Column(modifier = modifier.fillMaxSize()) {
            LandscapeCornerHudRow(
                dateLabel = landscapeDateLabel ?: datasetKey.windowKey,
                activeLens = activeLens,
                onSelectLens = selectLens,
                activeHud = activeHud,
                isPinned = scrubHolder.isPinned || pinnedWindow != null,
                onClearPin = clearSelection,
            )
            UnifiedPlotSurface(
                prepared = prepared,
                activeLens = activeLens,
                scrubHolder = scrubHolder,
                scrubReadout = scrubReadout,
                pinnedWindow = pinnedWindow,
                onUpdatePinnedWindow = { pinnedWindow = it },
                leftGutterPx = leftGutterPx,
                rightGutterPx = rightGutterPx,
                restDescription = "$title, $restTag $restValue",
                fullScreenLandscape = true,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            UnifiedClockAxisStrip(
                ticks = prepared.dayChart.ticks,
                leftGutterPx = leftGutterPx,
                rightGutterPx = rightGutterPx,
                xLabelStyle = xLabelStyle,
            )
        }
        return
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
            isPinned = scrubHolder.isPinned || pinnedWindow != null,
            supportsNudge = false,
            onClearPin = clearSelection,
            onActionClick = {
                val wid = activeHud?.actionWindowId ?: pinnedWindow?.id
                val win = prepared.dayChart.windows.firstOrNull { it.id == wid }
                if (win != null) {
                    when (win.kind) {
                        ChartWindowKind.SLEEP, ChartWindowKind.NAP -> onOpenSleep?.invoke()
                        ChartWindowKind.WORKOUT -> onOpenWorkoutId?.invoke(win.id)
                        ChartWindowKind.MASKED -> Unit
                    }
                }
            },
        )

        Spacer(Modifier.height(8.dp))
        UnifiedLensSelectorRow(
            activeLens = activeLens,
            onSelectLens = selectLens,
        )

        Spacer(Modifier.height(8.dp))

        UnifiedPlotSurface(
            prepared = prepared,
            activeLens = activeLens,
            scrubHolder = scrubHolder,
            scrubReadout = scrubReadout,
            pinnedWindow = pinnedWindow,
            onUpdatePinnedWindow = { pinnedWindow = it },
            leftGutterPx = leftGutterPx,
            rightGutterPx = rightGutterPx,
            restDescription = "$title, $restTag $restValue",
        )

        UnifiedClockAxisStrip(
            ticks = prepared.dayChart.ticks,
            leftGutterPx = leftGutterPx,
            rightGutterPx = rightGutterPx,
            xLabelStyle = xLabelStyle,
        )

        UnifiedPkLegendRow(prepared.pkStrip, prepared.weeklyDepot, onOpenBodyLoadPk)

        val stats = prepared.dayChart.hrStats
        if (stats != null) {
            GooseRangeStrip(
                minText = "${stats.min.roundToInt()} bpm",
                avgText = "${stats.avg.roundToInt()} bpm",
                maxText = "${stats.max.roundToInt()} bpm",
            )
        }

        val ethDisclaimer = prepared.ethanolDisclaimer
        if (!ethDisclaimer.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = ethDisclaimer,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
        if (prepared.hasUnknownDose) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Includes unrecorded-amount event (excluded from summed mass).",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

private fun buildUnifiedHudReadout(
    readout: UnifiedDayScrubReadout?,
    pinnedWindow: ChartWindow?,
    isDragging: Boolean,
): ScrubReadout? = when {
    pinnedWindow != null && !isDragging -> ScrubReadout(
        primaryLabel = pinnedWindow.title,
        contextLabel = pinnedWindow.summary,
        valueText = GooseLogic.formatDurationMinutes(((pinnedWindow.endS - pinnedWindow.startS).coerceAtLeast(0L)) / 60.0),
        deltaOrTag = pinnedWindow.kind.name,
        actionLabel = pinnedWindow.actionLabel,
        actionWindowId = pinnedWindow.id,
    )
    readout != null -> ScrubReadout(
        primaryLabel = readout.hudPrimaryLabel,
        contextLabel = readout.hudContextLabel,
        valueText = readout.hudValueText,
        deltaOrTag = readout.hudDeltaTag,
        isGapOrMissing = readout.isGapOnly,
        isWarning = readout.stressMaskReason != null || readout.nearbyMeal?.isPreBedLate == true,
        actionLabel = readout.activeWindow?.actionLabel,
        actionWindowId = readout.activeWindow?.id,
    )
    else -> null
}

@Composable
private fun UnifiedLensSelectorRow(
    activeLens: UnifiedDayLens,
    onSelectLens: (UnifiedDayLens) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnifiedDayLens.entries.forEach { lens ->
            val isSelected = lens == activeLens
            val borderColor = if (isSelected) tokens.borderDockActive else tokens.borderHairline
            val bgColor = if (isSelected) tokens.surfaceElevated else tokens.surfaceSlab
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(GooseShapes.Control)
                    .background(bgColor)
                    .border(0.5.dp, borderColor, GooseShapes.Control)
                    .semantics { selected = isSelected }
                    .goosePressable(pressedScale = 0.96f, role = Role.Tab) { onSelectLens(lens) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = lens.label,
                    style = GooseType.MonoLabel.copy(
                        color = if (isSelected) tokens.contentPrimary else tokens.contentSecondary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun UnifiedPkLegendRow(
    strip: PkLuminanceStripModel?,
    depot: UnifiedWeeklyDepotCrown?,
    onOpenBodyLoadPk: (() -> Unit)?,
) {
    if (strip == null && depot == null) return
    val tokens = GooseTheme.tokens
    val action = if (onOpenBodyLoadPk != null) Modifier
        .goosePressable(role = Role.Button, onClick = onOpenBodyLoadPk)
        .semantics { contentDescription = "Open 24 hour body load" } else Modifier
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp).then(action),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (lane in strip?.lanes.orEmpty()) {
            val color = lane.colorRole?.let { resolvePkSeriesColor(it, tokens) } ?: tokens.contentSecondary
            Box(Modifier.size(6.dp).clip(CircleShape).background(color))
            Text(lane.label, Modifier.weight(1f, fill = false), style = GooseType.MonoCaption,
                color = tokens.contentSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (depot != null) Text(depot.label, Modifier.weight(1f, fill = false), style = GooseType.MonoCaption,
            color = tokens.signalLabActive, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("POP. EST.", style = GooseType.MonoCaption, color = tokens.contentTertiary, maxLines = 1)
        if (onOpenBodyLoadPk != null) Text("24H LOAD ›", style = GooseType.MonoLabel,
            color = tokens.contentSecondary, maxLines = 1)
    }
}

@Composable
private fun LandscapeCornerHudRow(
    dateLabel: String,
    activeLens: UnifiedDayLens,
    onSelectLens: (UnifiedDayLens) -> Unit,
    activeHud: ScrubReadout?,
    isPinned: Boolean,
    onClearPin: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LandscapeDateAndLensPill(
            dateLabel = dateLabel,
            activeLens = activeLens,
            onSelectLens = onSelectLens,
        )
        if (activeHud != null) {
            Spacer(Modifier.width(8.dp))
            LandscapeScrubReadoutPill(
                readout = activeHud,
                isPinned = isPinned,
                onClearPin = onClearPin,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

@Composable
private fun LandscapeDateAndLensPill(
    dateLabel: String,
    activeLens: UnifiedDayLens,
    onSelectLens: (UnifiedDayLens) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceDock)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Pill)
            .padding(start = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = dateLabel,
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .width(0.5.dp)
                .height(12.dp)
                .background(tokens.borderHairline),
        )
        UnifiedDayLens.entries.forEach { lens ->
            val selected = lens == activeLens
            Box(
                modifier = Modifier
                    .height(22.dp)
                    .clip(GooseShapes.Pill)
                    .background(if (selected) tokens.surfaceDockActive else Color.Transparent)
                    .semantics { this.selected = selected }
                    .goosePressable(pressedScale = 0.95f, role = Role.Tab) { onSelectLens(lens) }
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = lens.label,
                    style = GooseType.MonoLabel.copy(
                        color = if (selected) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LandscapeScrubReadoutPill(
    readout: ScrubReadout,
    isPinned: Boolean,
    onClearPin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val valColor = when {
        readout.isGapOrMissing -> tokens.contentTertiary
        readout.isWarning -> tokens.signalWarning
        else -> tokens.contentPrimary
    }
    Row(
        modifier = modifier
            .height(28.dp)
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceDock)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Pill)
            .padding(start = 10.dp, end = if (isPinned) 4.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = readout.primaryLabel,
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            maxLines = 1,
        )
        Text(
            text = readout.valueText,
            style = GooseType.MonoValue.copy(color = valColor),
            maxLines = 1,
        )
        if (readout.contextLabel.isNotBlank()) {
            Text(
                text = readout.contextLabel,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp),
            )
        }
        if (isPinned) {
            Box(
                modifier = Modifier
                    .height(22.dp)
                    .clip(GooseShapes.Pill)
                    .background(tokens.surfaceElevated)
                    .semantics { contentDescription = "Clear selection" }
                    .goosePressable(pressedScale = 0.92f, role = Role.Button, onClick = onClearPin)
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "×",
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun UnifiedPlotSurface(
    prepared: PreparedUnifiedDayProfile,
    activeLens: UnifiedDayLens,
    scrubHolder: UnifiedDayProfileScrubHolder,
    scrubReadout: UnifiedDayScrubReadout?,
    pinnedWindow: ChartWindow?,
    onUpdatePinnedWindow: (ChartWindow?) -> Unit,
    leftGutterPx: Float,
    rightGutterPx: Float,
    restDescription: String,
    fullScreenLandscape: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val haptics = LocalHapticFeedback.current
    val viewConfig = LocalViewConfiguration.current
    val scope = rememberCoroutineScope()
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    var totalWidthPx by remember { mutableFloatStateOf(0f) }
    val plotX = remember(totalWidthPx, leftGutterPx, rightGutterPx) {
        GooseUnifiedDayProfileMath.computePlotX(totalWidthPx, leftGutterPx, rightGutterPx)
    }
    val currentPlotX by rememberUpdatedState(plotX)
    val currentPrepared by rememberUpdatedState(prepared)
    val currentOnUpdatePinned by rememberUpdatedState(onUpdatePinnedWindow)

    fun fireHaptic(offsetS: Double, firm: Boolean) {
        if (!hapticsEnabled) return
        val bucket = (offsetS / 900.0).toLong()
        if (!firm && bucket == scrubHolder.lastHapticBucket) return
        scrubHolder.lastHapticBucket = bucket
        haptics.performHapticFeedback(
            if (firm) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove,
        )
    }

    fun offsetForPointerX(x: Float): Double {
        val px = currentPlotX
        val dur = currentPrepared.dayChart.dayWindow.durationS.coerceAtLeast(1L).toDouble()
        val u = if (px.isValid) ((x.toDouble() - px.leftPx) / px.widthPx).coerceIn(0.0, 1.0) else 0.0
        return u * dur
    }

    val sizingModifier = if (fullScreenLandscape) {
        modifier.fillMaxSize()
    } else {
        modifier
            .fillMaxWidth()
            .height(prepared.totalCanvasHeightDp.dp + 16.dp)
    }
    val innerPadModifier = if (fullScreenLandscape) {
        Modifier.padding(vertical = 2.dp)
    } else {
        Modifier.padding(vertical = 8.dp)
    }

    Box(
        modifier = sizingModifier
            .onSizeChanged { totalWidthPx = it.width.toFloat() }
            .semantics(mergeDescendants = true) {
                contentDescription = scrubReadout?.formattedSummaryLine ?: restDescription
                customActions = buildUnifiedA11yActions(prepared, scrubHolder)
            }
            .systemGestureExclusion()
            .pointerInput(scrubHolder) {
                val slop = viewConfig.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var engaged = false
                    val holdJob: Job = scope.launch {
                        delay(UNIFIED_SCRUB_HOLD_MS)
                        engaged = true
                        val off = offsetForPointerX(down.position.x)
                        currentOnUpdatePinned(null)
                        scrubHolder.select(off, pin = false)
                        fireHaptic(off, firm = true)
                    }
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) {
                                holdJob.cancel()
                                val tapDx = abs(change.position.x - down.position.x)
                                val tapDy = abs(change.position.y - down.position.y)
                                if (engaged || (tapDx < slop && tapDy < slop)) {
                                    val off = offsetForPointerX(change.position.x)
                                    val ts = currentPrepared.dayChart.dayWindow.startS + round(off).toLong()
                                    val win = GooseDayChartMath.windowAtTimestamp(currentPrepared.dayChart.windows, ts)
                                    currentOnUpdatePinned(if (!engaged) win else null)
                                    scrubHolder.select(off, pin = true)
                                    fireHaptic(off, firm = !engaged)
                                }
                                break
                            }
                            val dx = abs(change.position.x - down.position.x)
                            val dy = abs(change.position.y - down.position.y)
                            if (!engaged) {
                                if (dy > slop * UNIFIED_SCRUB_SLOP_FACTOR && dy > dx * UNIFIED_SCRUB_AXIS_RATIO) {
                                    holdJob.cancel()
                                    break
                                }
                                if (dx > slop * UNIFIED_SCRUB_SLOP_FACTOR && dx >= dy * UNIFIED_SCRUB_AXIS_RATIO) {
                                    holdJob.cancel()
                                    engaged = true
                                    currentOnUpdatePinned(null)
                                }
                            }
                            if (engaged) {
                                change.consume()
                                val off = offsetForPointerX(change.position.x)
                                scrubHolder.select(off, pin = false)
                                fireHaptic(off, firm = false)
                            }
                        }
                    } finally {
                        holdJob.cancel()
                    }
                }
            }
            .then(innerPadModifier),
    ) {
        UnifiedStaticPlotLayer(
            prepared = prepared,
            activeLens = activeLens,
            leftGutterPx = leftGutterPx,
            rightGutterPx = rightGutterPx,
            fullScreenLandscape = fullScreenLandscape,
            tokens = tokens,
        )
        UnifiedDynamicCrosshairLayer(
            prepared = prepared,
            activeLens = activeLens,
            scrubHolder = scrubHolder,
            scrubReadout = scrubReadout,
            pinnedWindowId = pinnedWindow?.id,
            leftGutterPx = leftGutterPx,
            rightGutterPx = rightGutterPx,
            fullScreenLandscape = fullScreenLandscape,
            tokens = tokens,
        )
    }
}

private fun buildUnifiedA11yActions(
    prepared: PreparedUnifiedDayProfile,
    scrubHolder: UnifiedDayProfileScrubHolder,
): List<CustomAccessibilityAction> = buildList {
    val dur = prepared.dayChart.dayWindow.durationS.coerceAtLeast(1L).toDouble()
    val step = 1_800.0
    add(
        CustomAccessibilityAction("Previous sample") {
            val next = ((scrubHolder.activeOffsetS ?: (dur * 0.5)) - step).coerceIn(0.0, dur)
            scrubHolder.select(next, pin = true)
            true
        },
    )
    add(
        CustomAccessibilityAction("Next sample") {
            val next = ((scrubHolder.activeOffsetS ?: (dur * 0.5)) + step).coerceIn(0.0, dur)
            scrubHolder.select(next, pin = true)
            true
        },
    )
    if (scrubHolder.isPinned) {
        add(
            CustomAccessibilityAction("Clear selection") {
                scrubHolder.dismiss()
                true
            },
        )
    }
}

private data class UnifiedLabelDraw(
    val layout: TextLayoutResult,
    val topLeft: Offset,
)

private data class UnifiedRectDraw(
    val topLeft: Offset,
    val size: Size,
    val color: Color,
)

private data class UnifiedStemDraw(
    val x: Float,
    val topY: Float,
    val bottomY: Float,
    val color: Color,
)

private data class UnifiedPlotLayout(
    val pLeft: Float,
    val pRight: Float,
    val plotW: Float,
    val upperTop: Float,
    val upperBottom: Float,
    val upperH: Float,
    val seamY: Float,
    val lowerTop: Float,
    val lowerBottom: Float,
)

private fun computeUnifiedPlotLayout(
    size: Size,
    leftGutterPx: Float,
    rightGutterPx: Float,
    dims: UnifiedVerticalDimensions,
    hasLowerRail: Boolean,
    fullScreenLandscape: Boolean,
): UnifiedPlotLayout {
    val pLeft = leftGutterPx
    val pRight = (size.width - rightGutterPx).coerceAtLeast(pLeft + 24f)
    val plotW = (pRight - pLeft).coerceAtLeast(24f)
    val upperTop = dims.topPadPx
    val rawUpperBottom = if (fullScreenLandscape) upperTop + dims.upperHeightPx else dims.upperHeightPx
    val upperBottom = rawUpperBottom.coerceAtLeast(upperTop + 24f)
    val upperH = (upperBottom - upperTop).coerceAtLeast(24f)
    val seamY = upperBottom + dims.seamHeightPx * 0.5f
    val lowerTop = upperBottom + dims.seamHeightPx
    val lowerBottom = if (hasLowerRail) {
        if (fullScreenLandscape) (lowerTop + dims.lowerHeightPx).coerceAtMost(size.height) else size.height
    } else {
        upperBottom
    }
    return UnifiedPlotLayout(pLeft, pRight, plotW, upperTop, upperBottom, upperH, seamY, lowerTop, lowerBottom)
}

@Composable
private fun UnifiedStaticPlotLayer(
    prepared: PreparedUnifiedDayProfile,
    activeLens: UnifiedDayLens,
    leftGutterPx: Float,
    rightGutterPx: Float,
    fullScreenLandscape: Boolean,
    tokens: GooseTokens,
) {
    val textMeasurer = rememberTextMeasurer()
    val axisLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(color = tokens.contentTertiary)
    }
    val staticPlotModifier = remember(
        prepared,
        activeLens,
        leftGutterPx,
        rightGutterPx,
        fullScreenLandscape,
        axisLabelStyle,
        tokens,
        textMeasurer,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val dims = GooseUnifiedDayProfileMath.computeVerticalDimensions(
                    availableHeightPx = size.height,
                    density = density,
                    hasLowerRail = prepared.hasLowerRail,
                    fullScreenLandscape = fullScreenLandscape,
                )
                val lay = computeUnifiedPlotLayout(
                    size = size,
                    leftGutterPx = leftGutterPx,
                    rightGutterPx = rightGutterPx,
                    dims = dims,
                    hasLowerRail = prepared.hasLowerRail,
                    fullScreenLandscape = fullScreenLandscape,
                )
                val upperCache = buildUpperCache(
                    prepared = prepared,
                    activeLens = activeLens,
                    lay = lay,
                    axisStyle = axisLabelStyle,
                    textMeasurer = textMeasurer,
                    tokens = tokens,
                    capHPx = 1.5.dp.toPx(),
                    rightPadPx = 4.dp.toPx(),
                    totalHeight = size.height,
                )
                val lowerCache = if (prepared.hasLowerRail) {
                    buildLowerCache(
                        prepared = prepared,
                        lay = lay,
                        crownHeightPx = dims.crownHeightPx,
                        pkStripHeightPx = dims.pkStripHeightPx,
                        rowGapPx = dims.rowGapPx,
                        gateWidthPx = 1.5.dp.toPx(),
                        mealStripHeightPx = dims.mealStripHeightPx,
                        tokens = tokens,
                    )
                } else null

                val hairlineW = 0.5.dp.toPx()
                val traceW = 1.5.dp.toPx()
                val stemW = 2.dp.toPx()
                val traceStroke = Stroke(width = traceW, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val nadirRingStroke = Stroke(width = 1.5.dp.toPx())
                val singletonR = 2.5.dp.toPx()
                val nadirOuterR = 4.5.dp.toPx()
                val nadirInnerR = 3.dp.toPx()

                onDrawBehind {
                    drawUpperStatic(
                        lay = lay,
                        cache = upperCache,
                        tokens = tokens,
                        hairlineW = hairlineW,
                        traceStroke = traceStroke,
                        nadirRingStroke = nadirRingStroke,
                        singletonR = singletonR,
                        nadirOuterR = nadirOuterR,
                        nadirInnerR = nadirInnerR,
                    )
                    if (lowerCache != null) {
                        drawLowerStatic(
                            lay = lay,
                            cache = lowerCache,
                            tokens = tokens,
                            hairlineW = hairlineW,
                            stemW = stemW,
                        )
                    }
                }
            }
    }
    Spacer(modifier = staticPlotModifier)
}

private data class UpperStaticCache(
    val gridYs: FloatArray,
    val labels: List<UnifiedLabelDraw>,
    val bands: List<UnifiedRectDraw>,
    val gaps: List<UnifiedRectDraw>,
    val masks: List<UnifiedRectDraw>,
    val stressPairs: List<Pair<Path, Path>>,
    val burnFill: Path?,
    val burnLine: Path?,
    val hrPaths: List<Path>,
    val hrSingletons: List<Offset>,
    val hrColor: Color,
    val nadirCenter: Offset?,
)

private data class LowerStaticCache(
    val crownRect: UnifiedRectDraw?,
    val crownCenterY: Float,
    val pkStrip: PkLuminanceStripCache?,
    val mealStems: List<UnifiedStemDraw>,
    val mealBaselineY: Float,
)

private fun buildUpperCache(
    prepared: PreparedUnifiedDayProfile,
    activeLens: UnifiedDayLens,
    lay: UnifiedPlotLayout,
    axisStyle: TextStyle,
    textMeasurer: TextMeasurer,
    tokens: GooseTokens,
    capHPx: Float,
    rightPadPx: Float,
    totalHeight: Float,
): UpperStaticCache {
    val dc = prepared.dayChart
    val dayDur = dc.dayWindow.durationS.coerceAtLeast(1L).toDouble()
    fun xForTs(ts: Long): Float =
        lay.pLeft + (((ts - dc.dayWindow.startS).toDouble() / dayDur).coerceIn(0.0, 1.0) * lay.plotW).toFloat()
    fun xForFrac(f: Float): Float = lay.pLeft + f.coerceIn(0f, 1f) * lay.plotW

    val gridYs = FloatArray(4) { i -> lay.upperTop + lay.upperH * (1f - i / 3f) }
    val labels = ArrayList<UnifiedLabelDraw>(8)

    val hrDom = dc.hrSeries.domain
    if (hrDom != null && dc.hrSeries.validSamples.isNotEmpty()) {
        listOf(hrDom.low, (hrDom.low + hrDom.high) * 0.5, hrDom.high).forEach { tv ->
            val gy = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(hrDom, tv).toFloat().coerceIn(0f, 1f))
            val m = textMeasurer.measure("${tv.roundToInt()}", style = axisStyle)
            val ty = (gy - m.size.height * 0.5f).coerceIn(0f, (totalHeight - m.size.height).coerceAtLeast(0f))
            labels.add(UnifiedLabelDraw(m, Offset(0f, ty)))
        }
    }

    val rightLabelX = lay.pRight + rightPadPx
    when (activeLens) {
        UnifiedDayLens.STRESS -> {
            if (dc.stressIntervals != null && dc.stressIntervals.intervals.isNotEmpty()) {
                for (i in 0..3) {
                    val m = textMeasurer.measure("$i", style = axisStyle)
                    val ty = (gridYs[i] - m.size.height * 0.5f).coerceIn(0f, (totalHeight - m.size.height).coerceAtLeast(0f))
                    labels.add(UnifiedLabelDraw(m, Offset(rightLabelX, ty)))
                }
            }
        }
        UnifiedDayLens.BURN -> {
            val burn = prepared.burnSeries
            if (burn != null) {
                burn.yTicks.forEach { tv ->
                    val gy = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(burn.domain, tv).toFloat().coerceIn(0f, 1f))
                    val m = textMeasurer.measure(String.format(Locale.US, "%.1f", tv), style = axisStyle)
                    val ty = (gy - m.size.height * 0.5f).coerceIn(0f, (totalHeight - m.size.height).coerceAtLeast(0f))
                    labels.add(UnifiedLabelDraw(m, Offset(rightLabelX, ty)))
                }
            }
        }
    }

    val bands = ArrayList<UnifiedRectDraw>(dc.windows.size * 2)
    dc.windows.forEach { win ->
        val x1 = xForFrac(win.startFraction.toFloat())
        val x2 = xForFrac(win.endFraction.toFloat())
        if (x2 > x1) {
            val fill = when (win.kind) {
                ChartWindowKind.SLEEP, ChartWindowKind.NAP -> tokens.chartBandSleep
                ChartWindowKind.WORKOUT -> tokens.chartBandActivity
                ChartWindowKind.MASKED -> tokens.chartBandActivityMask
            }
            bands.add(UnifiedRectDraw(Offset(x1, lay.upperTop), Size(x2 - x1, lay.upperH), fill))
            bands.add(UnifiedRectDraw(Offset(x1, lay.upperTop), Size(x2 - x1, capHPx), fill.copy(alpha = 0.72f)))
        }
    }

    val gaps = dc.hrSeries.brokenGaps.mapNotNull { gap ->
        val gx1 = xForTs(gap.startS)
        val gx2 = xForTs(gap.endS)
        if (gx2 > gx1) UnifiedRectDraw(Offset(gx1, lay.upperTop), Size(gx2 - gx1, lay.upperH), tokens.chartGapOffWrist)
        else null
    }

    val masks = if (activeLens == UnifiedDayLens.STRESS) {
        dc.stressIntervals?.intervals.orEmpty().mapNotNull { iv ->
            if (iv.state is ValueState.Excluded) {
                val mx1 = xForTs(iv.startS)
                val mx2 = xForTs(iv.endS)
                if (mx2 > mx1) UnifiedRectDraw(Offset(mx1, lay.upperTop), Size(mx2 - mx1, lay.upperH), tokens.chartBandActivityMask)
                else null
            } else null
        }
    } else emptyList()

    val stressPairs = if (activeLens == UnifiedDayLens.STRESS) {
        buildStressStepPaths(dc.stressSegments, lay, ::xForTs)
    } else emptyList()

    val (burnFill, burnLine) = if (activeLens == UnifiedDayLens.BURN && prepared.burnSeries != null) {
        buildBurnPaths(prepared.burnSeries, lay)
    } else (null to null)

    val (hrPaths, hrSingletons) = buildHrPaths(dc.hrSeries, lay, ::xForTs)
    val hrColor = tokens.contentPrimary.copy(alpha = 0.90f)
    val nadirCenter = prepared.nadirPoint?.let { np ->
        if (hrDom != null) {
            val ny = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(hrDom, np.bpm).toFloat().coerceIn(0f, 1f))
            Offset(xForFrac(np.xFraction), ny)
        } else null
    }

    return UpperStaticCache(
        gridYs = gridYs,
        labels = labels,
        bands = bands,
        gaps = gaps,
        masks = masks,
        stressPairs = stressPairs,
        burnFill = burnFill,
        burnLine = burnLine,
        hrPaths = hrPaths,
        hrSingletons = hrSingletons,
        hrColor = hrColor,
        nadirCenter = nadirCenter,
    )
}

private fun buildStressStepPaths(
    segments: List<List<PreparedInterval>>,
    lay: UnifiedPlotLayout,
    xForTs: (Long) -> Float,
): List<Pair<Path, Path>> = segments.mapNotNull { seg ->
    if (seg.isEmpty()) return@mapNotNull null
    val stepPath = Path()
    val fillPath = Path()
    seg.forEachIndexed { idx, iv ->
        val lvl = iv.state.numericValue ?: return@forEachIndexed
        val x1 = xForTs(iv.startS)
        val x2 = xForTs(iv.endS)
        val y = lay.upperTop + lay.upperH * (1f - (lvl / 3.0).toFloat().coerceIn(0f, 1f))
        if (idx == 0) {
            stepPath.moveTo(x1, y)
            fillPath.moveTo(x1, lay.upperBottom)
            fillPath.lineTo(x1, y)
        } else {
            stepPath.lineTo(x1, y)
            fillPath.lineTo(x1, y)
        }
        stepPath.lineTo(x2, y)
        fillPath.lineTo(x2, y)
        if (idx == seg.lastIndex) {
            fillPath.lineTo(x2, lay.upperBottom)
            fillPath.close()
        }
    }
    fillPath to stepPath
}

private fun buildBurnPaths(
    burn: UnifiedBurnSeries,
    lay: UnifiedPlotLayout,
): Pair<Path?, Path?> {
    if (burn.points.size < 2) return null to null
    val line = Path()
    val fill = Path()
    burn.points.forEachIndexed { idx, (xf, rate) ->
        val px = lay.pLeft + xf.coerceIn(0f, 1f) * lay.plotW
        val py = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(burn.domain, rate).toFloat().coerceIn(0f, 1f))
        if (idx == 0) {
            line.moveTo(px, py)
            fill.moveTo(px, lay.upperBottom)
            fill.lineTo(px, py)
        } else {
            line.lineTo(px, py)
            fill.lineTo(px, py)
        }
        if (idx == burn.points.lastIndex) {
            fill.lineTo(px, lay.upperBottom)
            fill.close()
        }
    }
    return fill to line
}

private fun buildHrPaths(
    hrSeries: PreparedTimedSeries,
    lay: UnifiedPlotLayout,
    xForTs: (Long) -> Float,
): Pair<List<Path>, List<Offset>> {
    val hrDom = hrSeries.domain ?: return emptyList<Path>() to emptyList()
    val paths = ArrayList<Path>()
    val singletons = ArrayList<Offset>()
    fun yHr(bpm: Double): Float =
        lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(hrDom, bpm).toFloat().coerceIn(0f, 1f))
    hrSeries.components.forEach { comp ->
        if (comp.size == 1) {
            val s = comp.first()
            val v = s.state.numericValue ?: return@forEach
            singletons.add(Offset(xForTs(s.ts), yHr(v)))
        } else if (comp.size >= 2) {
            val p = Path()
            comp.forEachIndexed { idx, s ->
                val v = s.state.numericValue ?: return@forEachIndexed
                val x = xForTs(s.ts)
                val y = yHr(v)
                if (idx == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            paths.add(p)
        }
    }
    return paths to singletons
}

private fun buildLowerCache(
    prepared: PreparedUnifiedDayProfile,
    lay: UnifiedPlotLayout,
    crownHeightPx: Float,
    pkStripHeightPx: Float,
    rowGapPx: Float,
    gateWidthPx: Float,
    mealStripHeightPx: Float,
    tokens: GooseTokens,
): LowerStaticCache {
    val crownTop = lay.lowerTop
    val crownRect = prepared.weeklyDepot?.let { depot ->
        val c = resolvePkSeriesColor(depot.colorRole, tokens)
        UnifiedRectDraw(Offset(lay.pLeft, crownTop), Size(lay.plotW, crownHeightPx), c.copy(alpha = 0.22f))
    }
    val crownCenterY = crownTop + crownHeightPx * 0.5f
    val stripTop = crownTop + crownHeightPx + rowGapPx
    val pkStrip = prepared.pkStrip?.let {
        buildPkLuminanceStripCache(it, tokens, lay.pLeft, stripTop, lay.plotW, pkStripHeightPx, rowGapPx, gateWidthPx)
    }
    val mealBaselineY = (stripTop + pkStripHeightPx + rowGapPx + mealStripHeightPx).coerceAtMost(lay.lowerBottom)
    val mealStems = prepared.meals.map { meal ->
        val mx = lay.pLeft + meal.xFraction * lay.plotW
        val stemH = (meal.heightFraction * (mealStripHeightPx - 2f)).coerceAtLeast(3f)
        val color = if (meal.isPreBedLate) tokens.signalWarning else tokens.contentSecondary
        UnifiedStemDraw(mx, mealBaselineY - stemH, mealBaselineY, color)
    }

    return LowerStaticCache(
        crownRect = crownRect,
        crownCenterY = crownCenterY,
        pkStrip = pkStrip,
        mealStems = mealStems,
        mealBaselineY = mealBaselineY,
    )
}

private fun DrawScope.drawUpperStatic(
    lay: UnifiedPlotLayout,
    cache: UpperStaticCache,
    tokens: GooseTokens,
    hairlineW: Float,
    traceStroke: Stroke,
    nadirRingStroke: Stroke,
    singletonR: Float,
    nadirOuterR: Float,
    nadirInnerR: Float,
) {
    for (gy in cache.gridYs) {
        drawLine(tokens.borderHairline, Offset(lay.pLeft, gy), Offset(lay.pRight, gy), hairlineW)
    }
    cache.labels.forEach { drawText(it.layout, topLeft = it.topLeft) }
    cache.bands.forEach { drawRect(it.color, it.topLeft, it.size) }
    cache.gaps.forEach { drawRect(it.color, it.topLeft, it.size) }
    cache.masks.forEach { drawRect(it.color, it.topLeft, it.size) }

    val stressFillColor = tokens.signalStrain.copy(alpha = 0.08f)
    cache.stressPairs.forEach { (fill, step) ->
        drawPath(fill, color = stressFillColor)
        drawPath(step, color = tokens.signalStrain, style = traceStroke)
    }
    if (cache.burnFill != null && cache.burnLine != null) {
        drawPath(cache.burnFill, color = tokens.signalRecoveryMid.copy(alpha = 0.08f))
        drawPath(cache.burnLine, color = tokens.signalRecoveryMid, style = traceStroke)
    }
    cache.hrPaths.forEach { drawPath(it, color = cache.hrColor, style = traceStroke) }
    cache.hrSingletons.forEach { drawCircle(cache.hrColor, radius = singletonR, center = it) }

    cache.nadirCenter?.let { center ->
        drawCircle(tokens.chartHaloKnockout, radius = nadirOuterR, center = center)
        drawCircle(tokens.signalRecoveryHigh, radius = nadirInnerR, center = center, style = nadirRingStroke)
    }
}

private fun DrawScope.drawLowerStatic(
    lay: UnifiedPlotLayout,
    cache: LowerStaticCache,
    tokens: GooseTokens,
    hairlineW: Float,
    stemW: Float,
) {
    // 4dp hairline seam between Upper Physiological Stage and Lower Exposure/Intake Rail
    drawLine(tokens.borderHairline, Offset(lay.pLeft, lay.seamY), Offset(lay.pRight, lay.seamY), hairlineW)

    cache.crownRect?.let { r ->
        drawRect(r.color, r.topLeft, r.size)
        drawLine(
            color = tokens.signalLabActive.copy(alpha = 0.78f),
            start = Offset(lay.pLeft, cache.crownCenterY),
            end = Offset(lay.pRight, cache.crownCenterY),
            strokeWidth = hairlineW * 2f,
        )
    }
    cache.pkStrip?.let { drawPkLuminanceStrip(it) }
    drawLine(tokens.borderHairline, Offset(lay.pLeft, cache.mealBaselineY), Offset(lay.pRight, cache.mealBaselineY), hairlineW)
    cache.mealStems.forEach { s ->
        drawLine(s.color, Offset(s.x, s.topY), Offset(s.x, s.bottomY), strokeWidth = stemW, cap = StrokeCap.Round)
    }
}

@Composable
private fun UnifiedDynamicCrosshairLayer(
    prepared: PreparedUnifiedDayProfile,
    activeLens: UnifiedDayLens,
    scrubHolder: UnifiedDayProfileScrubHolder,
    scrubReadout: UnifiedDayScrubReadout?,
    pinnedWindowId: String?,
    leftGutterPx: Float,
    rightGutterPx: Float,
    fullScreenLandscape: Boolean,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val activeOff = scrubHolder.activeOffsetS
                if (pinnedWindowId == null && activeOff == null) return@drawBehind
                val dims = GooseUnifiedDayProfileMath.computeVerticalDimensions(
                    availableHeightPx = size.height,
                    density = density,
                    hasLowerRail = prepared.hasLowerRail,
                    fullScreenLandscape = fullScreenLandscape,
                )
                val lay = computeUnifiedPlotLayout(
                    size = size,
                    leftGutterPx = leftGutterPx,
                    rightGutterPx = rightGutterPx,
                    dims = dims,
                    hasLowerRail = prepared.hasLowerRail,
                    fullScreenLandscape = fullScreenLandscape,
                )
                if (pinnedWindowId != null) {
                    val win = prepared.dayChart.windows.firstOrNull { it.id == pinnedWindowId }
                    if (win != null) {
                        val x1 = lay.pLeft + (win.startFraction * lay.plotW).toFloat()
                        val x2 = lay.pLeft + (win.endFraction * lay.plotW).toFloat()
                        if (x2 > x1) {
                            val base = when (win.kind) {
                                ChartWindowKind.SLEEP, ChartWindowKind.NAP -> tokens.chartBandSleep
                                ChartWindowKind.WORKOUT -> tokens.chartBandActivity
                                ChartWindowKind.MASKED -> tokens.chartBandActivityMask
                            }
                            drawRect(
                                color = base.copy(alpha = (base.alpha * 0.8f).coerceAtMost(0.24f)),
                                topLeft = Offset(x1, lay.upperTop),
                                size = Size(x2 - x1, lay.upperH),
                            )
                        }
                    }
                }
                val off = activeOff ?: return@drawBehind
                val dur = prepared.dayChart.dayWindow.durationS.coerceAtLeast(1L).toDouble()
                val xRaw = lay.pLeft + ((off / dur).coerceIn(0.0, 1.0) * lay.plotW).toFloat()
                val sx = floor(xRaw) + 0.5f

                // ONE continuous 1dp Bone crosshair spanning upper + seam + lower apertures
                drawLine(tokens.chartCrosshair, Offset(sx, lay.upperTop), Offset(sx, lay.lowerBottom), 1.dp.toPx())

                val r = scrubReadout ?: return@drawBehind
                val hrDom = prepared.dayChart.hrSeries.domain
                if (r.hrBpm != null && hrDom != null) {
                    val sy = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(hrDom, r.hrBpm).toFloat().coerceIn(0f, 1f))
                    drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                    drawCircle(tokens.contentPrimary, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
                }
                when (activeLens) {
                    UnifiedDayLens.STRESS -> if (r.stressLevel != null) {
                        val sy = lay.upperTop + lay.upperH * (1f - (r.stressLevel / 3.0).toFloat().coerceIn(0f, 1f))
                        drawCircle(tokens.chartHaloKnockout, radius = 5.dp.toPx(), center = Offset(sx, sy))
                        drawCircle(tokens.signalStrain, radius = 3.dp.toPx(), center = Offset(sx, sy))
                    }
                    UnifiedDayLens.BURN -> {
                        val burn = prepared.burnSeries
                        if (burn != null && r.burnKcalPerMin != null) {
                            val sy = lay.upperTop + lay.upperH * (1f - GooseChartMath.normalizedY(burn.domain, r.burnKcalPerMin).toFloat().coerceIn(0f, 1f))
                            drawCircle(tokens.chartHaloKnockout, radius = 5.dp.toPx(), center = Offset(sx, sy))
                            drawCircle(tokens.signalRecoveryMid, radius = 3.dp.toPx(), center = Offset(sx, sy))
                        }
                    }
                }
            },
    )
}

@Composable
private fun UnifiedClockAxisStrip(
    ticks: List<TimeTick>,
    leftGutterPx: Float,
    rightGutterPx: Float,
    xLabelStyle: TextStyle,
) {
    val textMeasurer = rememberTextMeasurer()
    val axisModifier = remember(ticks, leftGutterPx, rightGutterPx, xLabelStyle, textMeasurer) {
        Modifier
            .fillMaxWidth()
            .height(UNIFIED_CLOCK_STRIP_HEIGHT_DP.dp)
            .drawWithCache {
                val pLeft = leftGutterPx
                val pRight = (size.width - rightGutterPx).coerceAtLeast(pLeft + 24f)
                val plotW = (pRight - pLeft).coerceAtLeast(24f)
                val labels = ticks.map { tick ->
                    val m = textMeasurer.measure(tick.label, style = xLabelStyle)
                    val rawX = pLeft + (tick.fraction.toFloat() * plotW) - m.size.width * 0.5f
                    val clamped = rawX.coerceIn(pLeft, (pRight - m.size.width).coerceAtLeast(pLeft))
                    UnifiedLabelDraw(m, Offset(clamped, 0f))
                }
                onDrawBehind {
                    labels.forEach { drawText(it.layout, topLeft = it.topLeft) }
                }
            }
    }
    Spacer(modifier = axisModifier)
}
