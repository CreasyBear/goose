package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.analytics.SleepEpochKind
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import com.noop.ui.HapticPrefs
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class SleepNadirSummary(
    val offsetHours: Double,
    val nadirTs: Long,
    val nadirBpm: Int,
    val onsetBpm: Int?,
)

internal fun computeSleepNadirSummary(
    night: CoreRead.Night,
    epochs: CoreSleepEpochs.Night?,
    hrPoints: List<CoreRead.HeartPoint>,
): SleepNadirSummary? {
    val pairs: List<Pair<Long, Double>> = buildList {
        val epochHr = epochs?.hr
        if (epochs != null && epochHr != null && epochs.n > 0) {
            val count = minOf(epochs.n, epochHr.size, epochs.kind.size)
            for (i in 0 until count) {
                val k = SleepEpochKind.fromCode(epochs.kind[i])
                val v = epochHr[i]
                if (k == SleepEpochKind.UNSCORED || k.isExcluded || v == null || !v.isFinite()) continue
                val tCenter = epochs.startTs + i.toLong() * epochs.epochS.toLong() + epochs.epochS / 2L
                add(tCenter to v)
            }
        }
        if (isEmpty()) {
            hrPoints.forEach { pt ->
                if (pt.bpm.isFinite()) add(pt.ts to pt.bpm)
            }
        }
    }.filter { (ts, bpm) ->
        ts in night.startTs..night.endTs &&
            bpm in GooseNocturnalNadirMath.MIN_VALID_HR_BPM..GooseNocturnalNadirMath.MAX_VALID_HR_BPM
    }.sortedBy { it.first }

    val offsetHours = computeNocturnalRhrNadirOffsetHours(night.startTs, night.endTs, pairs) ?: return null
    val nadirTs = (night.startTs + (offsetHours * 3_600.0).roundToLong()).coerceIn(night.startTs, night.endTs)
    val halfWin = GooseNocturnalNadirMath.WINDOW_SEC / 2L
    val nadirWindow = pairs.filter { (ts, _) -> ts in (nadirTs - halfWin)..(nadirTs + halfWin) }
    val nadirMean = if (nadirWindow.isNotEmpty()) {
        nadirWindow.map { it.second }.average()
    } else {
        pairs.minByOrNull { abs(it.first - nadirTs) }?.second ?: return null
    }
    val onsetWindow = pairs.filter { (ts, _) -> ts in night.startTs..(night.startTs + GooseNocturnalNadirMath.WINDOW_SEC) }
    val onsetBpm = when {
        onsetWindow.isNotEmpty() -> onsetWindow.map { it.second }.average().roundToInt()
        else -> pairs.firstOrNull { (ts, _) -> ts - night.startTs <= 1_800L }?.second?.roundToInt()
    }
    return SleepNadirSummary(
        offsetHours = offsetHours,
        nadirTs = nadirTs,
        nadirBpm = nadirMean.roundToInt(),
        onsetBpm = onsetBpm,
    )
}

internal fun formatSleepNadirTag(summary: SleepNadirSummary): String =
    String.format(Locale.US, "NADIR %d · +%.1fh", summary.nadirBpm, summary.offsetHours)

internal fun formatSleepNadirFooter(summary: SleepNadirSummary?): String = when {
    summary == null -> "HR OVERLAY"
    summary.onsetBpm != null -> String.format(
        Locale.US,
        "ONSET %d → NADIR %d bpm (+%.1fh)",
        summary.onsetBpm,
        summary.nadirBpm,
        summary.offsetHours,
    )
    else -> String.format(Locale.US, "NADIR %d bpm (+%.1fh)", summary.nadirBpm, summary.offsetHours)
}

/**
 * Extracted synchronized Sleep Hypnogram & 5-Track precision scrubber (`2.3`, `C05`, `C06`).
 *
 * - Shares ONE scrub state across `STAGES` and `TRACKS` modes so switching tabs keeps the pinned epoch.
 * - Uses authoritative `epochs.startTs / epochS` positioning, 30s `epochs.hr` preferred over 5m fallback.
 * - Displays `P 0.xx` posterior (`confQ / 1000.0`), `HR`, `RSA` (never HRV), `MOT`, `SKIN`, plus exact
 *   exclusion reasons (`EXCLUDED · WEAR FLAG` vs `EXCLUDED · OFF WRIST`) and `Missing` holes.
 * - `48dp` `Role.Tab` switchers + `‹ ›` 30s epoch nudge when pinned.
 */
@Composable
fun GooseSleepScrubberPanel(
    night: CoreRead.Night,
    hrPoints: List<CoreRead.HeartPoint>,
    epochs: CoreSleepEpochs.Night?,
    asleepMinutes: Double?,
    coreRevision: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    modifier: Modifier = Modifier,
    initialViewMode: SleepChartViewMode = SleepChartViewMode.STAGES,
    onViewModeChanged: (SleepChartViewMode) -> Unit = {},
    onActiveTimestampChanged: ((Long?) -> Unit)? = null,
    overnightPkSnapshot: PkPreSleepContextSnapshot? = null,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)? = null,
    onOpenBodyLoadPk: ((epochDay: Long) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val haptics = LocalHapticFeedback.current
    val hapticsEnabled = remember { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    val datasetKey = remember(night.startTs, night.endTs, night.stages.size, epochs?.startTs, epochs?.n, zone.id, coreRevision) {
        DatasetKey(
            sourceIdentity = epochs?.source ?: "night",
            metricKey = "sleep_hypnogram",
            windowKey = "${night.startTs}:${night.endTs}:${night.stages.size}:${epochs?.n ?: 0}",
            zoneId = zone.id,
            revision = coreRevision,
        )
    }

    val prepared = remember(datasetKey, night, epochs, hrPoints) {
        GooseSleepEpochScrubMath.prepare(night, epochs, hrPoints)
    }
    val scrubHolder = rememberGooseScrubState(datasetKey)
    var viewMode by rememberSaveable(initialViewMode.name) { mutableStateOf(initialViewMode) }
    val tracksMode = viewMode == SleepChartViewMode.TRACKS

    LaunchedEffect(datasetKey) {
        scrubHolder.syncKey(datasetKey, prepared)
    }

    BackHandler(enabled = scrubHolder.state.isPinned) {
        scrubHolder.dismiss()
    }

    val activeHit = scrubHolder.state.activeHit
    val activeTimestampS: Long? = when (activeHit) {
        is ChartHit.IntervalCell -> activeHit.startS
        is ChartHit.Gap -> (activeHit.position as? DomainPosition.EpochOffset)?.instantS
        else -> null
    }
    LaunchedEffect(activeTimestampS) {
        onActiveTimestampChanged?.invoke(activeTimestampS)
    }
    val activeReadout = remember(prepared, activeTimestampS, zone) {
        activeTimestampS?.let { GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, it, zone) }
    }
    val activePkHudSuffix = remember(overnightPkSnapshot, activeTimestampS) {
        activeTimestampS?.let { formatOvernightPkSummaryAtEpoch(overnightPkSnapshot, it) }
    }

    val hudReadout: ScrubReadout? = activeReadout?.let { r ->
        val stageColorRole = when (r.stage) {
            HypnogramStage.WAKE -> GooseChartColorRole.AWAKE
            HypnogramStage.REM -> GooseChartColorRole.REM
            HypnogramStage.LIGHT -> GooseChartColorRole.LIGHT
            HypnogramStage.DEEP -> GooseChartColorRole.DEEP
            HypnogramStage.ASLEEP -> GooseChartColorRole.SLEEP
            HypnogramStage.UNKNOWN, null -> GooseChartColorRole.UNSCORED
        }
        val valueText = when {
            r.state == ValueState.Missing -> "—"
            r.kind == SleepEpochKind.UNSCORED || r.kind?.isExcluded == true -> "—"
            else -> r.stage?.scrubLabel ?: "—"
        }
        val mergedContext = if (!activePkHudSuffix.isNullOrBlank()) {
            if (r.hudLine2.isBlank()) activePkHudSuffix else "${r.hudLine2} · $activePkHudSuffix"
        } else {
            r.hudLine2
        }
        ScrubReadout(
            primaryLabel = r.hudLine1,
            contextLabel = mergedContext,
            valueText = valueText,
            deltaOrTag = r.exclusionTag,
            isGapOrMissing = !r.state.isScorable,
            isWarning = r.kind?.isExcluded == true,
            valueColorRole = if (r.state.isScorable) stageColorRole else null,
        )
    }

    var plotWidthPx by remember { mutableStateOf(0f) }
    val plotX = remember(plotWidthPx) {
        if (plotWidthPx > 0f) PlotX(0.0, plotWidthPx.toDouble()) else PlotX(0.0, 0.0)
    }

    fun fireSleepHaptic(prev: ChartHit?, next: ChartHit?, isPin: Boolean) {
        val prevIdx = (prev as? ChartHit.IntervalCell)?.canonicalIndex
        val nextIdx = (next as? ChartHit.IntervalCell)?.canonicalIndex
        val meaningful = GooseSleepEpochScrubMath.isMeaningfulEpochTransition(epochs, prevIdx, nextIdx)
        val kind = HapticTickPolicy.decide(
            prevIndex = prevIdx,
            nextIndex = nextIdx,
            totalCount = prepared.canonicalCount,
            isGap = next?.isGap ?: true,
            isPinEvent = isPin,
            meaningfulTransition = meaningful,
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

    val overlaySpans = remember(epochs) { GooseSleepProvenanceText.overlaySpans(epochs) }
    val nadirSummary = remember(night.startTs, night.endTs, epochs, hrPoints) {
        computeSleepNadirSummary(night, epochs, hrPoints)
    }
    val startClock = remember(night.startTs, zone) { GooseChartTimeMath.formatClockTime(night.startTs, zone) }
    val endClock = remember(night.endTs, zone) { GooseChartTimeMath.formatClockTime(night.endTs, zone) }

    GooseInstrumentPanel(
        title = if (tracksMode) "SLEEP TRACKS" else "HYPNOGRAM & OVERNIGHT HR",
        trailing = "${GooseLogic.formatDurationMinutes(asleepMinutes)} TOTAL",
        trailingColor = tokens.contentTertiary,
        modifier = modifier,
    ) {
        // 48dp minimum touch targets with Role.Tab (`2.3`, `4.4`)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SleepModeTab(label = "STAGES", active = !tracksMode) {
                viewMode = SleepChartViewMode.STAGES
                onViewModeChanged(SleepChartViewMode.STAGES)
            }
            SleepModeTab(label = "TRACKS", active = tracksMode) {
                viewMode = SleepChartViewMode.TRACKS
                onViewModeChanged(SleepChartViewMode.TRACKS)
            }
        }

        // Fixed-height top-pinned HUD (shared identically between STAGES and TRACKS)
        GooseChartHudHeader(
            kicker = if (tracksMode) "5-TRACK TELEMETRY" else "SLEEP STAGES",
            kickerColor = tokens.signalSleep,
            title = "$startClock – $endClock",
            restValue = GooseLogic.formatDurationMinutes(asleepMinutes),
            restTag = "ASLEEP",
            restLegend = if (epochs?.hr != null) "30S EPOCHS" else "5M HR",
            activeReadout = hudReadout,
            isPinned = scrubHolder.state.isPinned,
            supportsNudge = true,
            onNudgePrev = {
                val prev = scrubHolder.state.activeHit
                val res = scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), prepared, plotX, 8.0)
                fireSleepHaptic(prev, res.state.activeHit, false)
            },
            onNudgeNext = {
                val prev = scrubHolder.state.activeHit
                val res = scrubHolder.dispatch(ScrubEvent.SelectNext(datasetKey), prepared, plotX, 8.0)
                fireSleepHaptic(prev, res.state.activeHit, false)
            },
            onClearPin = { scrubHolder.dismiss() },
        )

        Spacer(Modifier.height(6.dp))

        val activeFraction: Float? = activeTimestampS?.let { ts ->
            val dur = prepared.window.durationS.coerceAtLeast(1L).toDouble()
            ((ts - prepared.window.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)
        }

        val scrubGestureMod = Modifier
            .fillMaxWidth()
            .onSizeChanged { plotWidthPx = it.width.toFloat() }
            .semantics(mergeDescendants = true) {
                contentDescription = hudReadout?.let { "${it.primaryLabel}, ${it.valueText}, ${it.contextLabel}" }
                    ?: "Sleep hypnogram from $startClock to $endClock, ${GooseLogic.formatDurationMinutes(asleepMinutes)} asleep"
                customActions = listOf(
                    CustomAccessibilityAction("Previous epoch") {
                        scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), prepared, plotX, 8.0)
                        true
                    },
                    CustomAccessibilityAction("Next epoch") {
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
                onSelectionChanged = ::fireSleepHaptic,
            )

        val density = LocalDensity.current
        Column(modifier = scrubGestureMod) {
            if (!tracksMode) {
                val stagesPlotHeight = (144f * density.fontScale.coerceIn(1f, 1.4f)).dp + 24.dp
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(stagesPlotHeight)
                        .padding(vertical = 12.dp),
                ) {
                    SleepStagesPlotCanvas(
                        prepared = prepared,
                        overlaySpans = overlaySpans,
                        nadirSummary = nadirSummary,
                        activeFraction = activeFraction,
                        activeReadout = activeReadout,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                if (overlaySpans.isNotEmpty()) {
                    val tags = buildList {
                        if (overlaySpans.any { it.kind == SleepEpochKind.UNSURE }) add("UNSURE")
                        if (overlaySpans.any { it.kind == SleepEpochKind.UNSCORED }) add("UNSCORED")
                        if (overlaySpans.any { it.kind.isExcluded }) add("EXCLUDED")
                    }
                    if (tags.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            tags.forEach { tag ->
                                Text(tag, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
                            }
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                ) {
                    SleepFiveTracksPlot(
                        prepared = prepared,
                        activeFraction = activeFraction,
                        activeEpochIndex = activeReadout?.epochIndex,
                        activeReadout = activeReadout,
                    )
                }
            }

            if (overnightPkSnapshot != null) {
                SleepDockedPkLuminanceTrack(overnightPkSnapshot, activeTimestampS)
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = startClock,
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                maxLines = 1,
            )
            Text(
                text = if (tracksMode) "5-TRACK OVERLAY" else formatSleepNadirFooter(nadirSummary),
                style = GooseType.MonoCaption.copy(
                    fontSize = 9.sp,
                    color = if (!tracksMode && nadirSummary != null) tokens.contentSecondary else tokens.contentTertiary,
                ),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp),
            )
            Text(
                text = endClock,
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                maxLines = 1,
            )
        }

        if (overnightPkSnapshot != null) {
            GooseSleepDockedPkDetails(
                snapshot = overnightPkSnapshot,
                zone = zone,
                onOpenDoseDetail = { doseId, epochDay -> onOpenDoseDetail?.invoke(doseId, epochDay) },
                onOpenBodyLoadPk = { onOpenBodyLoadPk?.invoke(overnightPkSnapshot.priorEveningDay.toEpochDay()) },
            )
        }
    }
}

@Composable
private fun SleepDockedPkLuminanceTrack(snapshot: PkPreSleepContextSnapshot, activeTimestampS: Long?) {
    val strip = remember(snapshot) {
        GoosePkLuminanceMath.buildStrip(
            GoosePkLuminanceMath.laneInputsFromPreSleep(snapshot),
            snapshot.nightStartEpochSec, snapshot.nightEndEpochSec, bedtimeEpochSec = null,
        )
    } ?: return
    Spacer(Modifier.height(4.dp))
    GoosePkLuminanceStrip(model = strip, crosshairEpochSec = activeTimestampS)
}

@Composable
private fun SleepModeTab(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 64.dp, minHeight = 48.dp)
            .semantics { selected = active }
            .goosePressable(pressedScale = 0.96f, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) tokens.contentPrimary else tokens.contentTertiary,
                ),
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .width(28.dp)
                    .height(1.dp)
                    .background(if (active) tokens.contentPrimary else Color.Transparent),
            )
        }
    }
}

@Composable
private fun SleepStagesPlotCanvas(
    prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
    overlaySpans: List<GooseSleepProvenanceText.OverlaySpan>,
    nadirSummary: SleepNadirSummary?,
    activeFraction: Float?,
    activeReadout: GooseSleepEpochScrubMath.EpochTrackReadout?,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val span = prepared.window.durationS.coerceAtLeast(1L).toDouble()
    val hrCalibration = remember(prepared, overlaySpans) {
        GooseSleepProvenanceText.overnightHrCalibration(prepared, overlaySpans)
    }
    val fallbackHrSegments = remember(prepared.fallbackHrPoints, overlaySpans) {
        GooseSleepProvenanceText.maskedFallbackHrSegments(prepared.fallbackHrPoints, overlaySpans)
    }
    val activeHrAnchor = remember(prepared, activeReadout, overlaySpans) {
        GooseSleepProvenanceText.activeHrCurveAnchor(prepared, activeReadout, overlaySpans)
    }
    // Cap axis micro-label scale inside the fixed-lane canvas so 1.3x–2.0x font scales stay legible without clipping
    val clampedScale = density.fontScale.coerceIn(1f, 1.35f) / density.fontScale.coerceAtLeast(1f)
    val axisFontSize = (8.5f * clampedScale).sp
    val axisLineHeight = (10f * clampedScale).sp
    val laneLabelStyle = remember(axisFontSize, axisLineHeight, tokens.contentTertiary) {
        GooseType.MonoLabel.copy(
            fontSize = axisFontSize,
            lineHeight = axisLineHeight,
            letterSpacing = 0.6.sp,
            color = tokens.contentTertiary,
        )
    }
    val hrTickStyle = remember(axisFontSize, axisLineHeight, tokens.contentTertiary) {
        GooseType.MonoCaption.copy(
            fontSize = axisFontSize,
            lineHeight = axisLineHeight,
            color = tokens.contentTertiary,
        )
    }

    Box(modifier = modifier) {
        // Layer 1: Static cached geometry (`drawWithCache` memoized in `remember`) — zero Path rebuilds during scrub (`H3`)
        SleepStagesStaticLayer(
            prepared = prepared,
            overlaySpans = overlaySpans,
            hrCalibration = hrCalibration,
            fallbackHrSegments = fallbackHrSegments,
            nadirSummary = nadirSummary,
            laneLabelStyle = laneLabelStyle,
            hrTickStyle = hrTickStyle,
            tokens = tokens,
        )

        // Layer 2: Draw-phase-only scrub crosshair + HR anchor marker (`M1`, zero Path allocations)
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val frac = activeFraction ?: return@drawBehind
                    val sx = floor(frac * size.width) + 0.5f
                    drawLine(tokens.chartCrosshair, Offset(sx, 0f), Offset(sx, size.height), 1.dp.toPx())

                    val dom = hrCalibration?.domain
                    if (dom != null && activeHrAnchor != null) {
                        val hx = (((activeHrAnchor.timestampS - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                        val hy = size.height * (1f - GooseChartMath.normalizedY(dom, activeHrAnchor.bpm).toFloat().coerceIn(0f, 1f))
                        drawCircle(
                            color = tokens.chartHaloKnockout,
                            radius = 5.5.dp.toPx(),
                            center = Offset(hx, hy),
                        )
                        drawCircle(
                            color = tokens.contentPrimary,
                            radius = 3.5.dp.toPx(),
                            center = Offset(hx, hy),
                            style = Stroke(width = 1.6.dp.toPx()),
                        )
                    }
                },
        )
    }
}

private data class HrCalDrawSpec(
    val measured: androidx.compose.ui.text.TextLayoutResult,
    val labelTopY: Float,
    val labelLeftX: Float,
)

private data class NadirDrawSpec(
    val center: Offset,
    val tag: HrCalDrawSpec?,
)

@Composable
private fun SleepStagesStaticLayer(
    prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
    overlaySpans: List<GooseSleepProvenanceText.OverlaySpan>,
    hrCalibration: GooseSleepProvenanceText.OvernightHrCalibration?,
    fallbackHrSegments: List<List<CoreRead.HeartPoint>>,
    nadirSummary: SleepNadirSummary?,
    laneLabelStyle: androidx.compose.ui.text.TextStyle,
    hrTickStyle: androidx.compose.ui.text.TextStyle,
    tokens: GooseTokens,
) {
    val textMeasurer = rememberTextMeasurer()
    val epochs = prepared.epochs
    val span = prepared.window.durationS.coerceAtLeast(1L).toDouble()
    val nadirTagStyle = remember(hrTickStyle, tokens.signalRecoveryHigh) {
        hrTickStyle.copy(color = tokens.signalRecoveryHigh)
    }
    val staticDrawModifier = remember(
        prepared,
        overlaySpans,
        hrCalibration,
        fallbackHrSegments,
        nadirSummary,
        laneLabelStyle,
        hrTickStyle,
        nadirTagStyle,
        tokens,
        textMeasurer,
    ) {
        Modifier.fillMaxSize().drawWithCache {
            val hasUnknown = prepared.stages.any { resolveHypnogramStage(it.stage) == HypnogramStage.UNKNOWN } ||
                overlaySpans.any { it.kind == SleepEpochKind.UNSCORED || it.kind.isExcluded }
            val laneCount = if (hasUnknown) 5 else 4
            val laneH = size.height / laneCount.toFloat()
            val barInset = 4.dp.toPx()

            // Prebuild HR polyline paths & singleton dots strictly inside `drawWithCache` (`H3`)
            val hrPaths = ArrayList<Path>()
            val hrSingletons = ArrayList<Offset>()
            val dom = hrCalibration?.domain
            val epochHr = epochs?.hr
            if (dom != null && epochs != null && epochHr != null && epochs.n > 0) {
                var segPath: Path? = null
                var segCount = 0
                var singlePt: Offset? = null
                fun flush() {
                    if (segPath != null && segCount >= 2) {
                        hrPaths.add(segPath!!)
                    } else if (segCount == 1 && singlePt != null) {
                        hrSingletons.add(singlePt!!)
                    }
                    segPath = null
                    segCount = 0
                    singlePt = null
                }
                val count = minOf(epochs.n, epochHr.size, epochs.kind.size)
                for (i in 0 until count) {
                    val k = SleepEpochKind.fromCode(epochs.kind[i])
                    val v = epochHr[i]
                    if (k == SleepEpochKind.UNSCORED || k.isExcluded || v == null || !v.isFinite()) {
                        flush()
                        continue
                    }
                    val tCenter = epochs.startTs + i.toLong() * epochs.epochS.toLong() + epochs.epochS / 2L
                    val x = (((tCenter - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val y = size.height * (1f - GooseChartMath.normalizedY(dom, v).toFloat().coerceIn(0f, 1f))
                    if (segPath == null) {
                        segPath = Path().apply { moveTo(x, y) }
                        segCount = 1
                        singlePt = Offset(x, y)
                    } else {
                        segPath!!.lineTo(x, y)
                        segCount++
                        singlePt = null
                    }
                }
                flush()
            } else if (dom != null && fallbackHrSegments.isNotEmpty()) {
                fallbackHrSegments.forEach { seg ->
                    if (seg.size == 1) {
                        val pt = seg.first()
                        val x = (((pt.ts - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                        val y = size.height * (1f - GooseChartMath.normalizedY(dom, pt.bpm).toFloat().coerceIn(0f, 1f))
                        hrSingletons.add(Offset(x, y))
                    } else if (seg.size >= 2) {
                        val p = Path()
                        seg.forEachIndexed { idx, pt ->
                            val x = (((pt.ts - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                            val y = size.height * (1f - GooseChartMath.normalizedY(dom, pt.bpm).toFloat().coerceIn(0f, 1f))
                            if (idx == 0) p.moveTo(x, y) else p.lineTo(x, y)
                        }
                        hrPaths.add(p)
                    }
                }
            }

            // Pre-measure left lane labels and right HR calibration ticks once per size/data change
            val laneLabels = if (hasUnknown) listOf("WK", "REM", "LT", "DP", "UN") else listOf("WK", "REM", "LT", "DP")
            val measuredLaneLabels = laneLabels.map { code -> textMeasurer.measure(code, style = laneLabelStyle) }
            val padX = 2.5.dp.toPx()
            val padY = 1.dp.toPx()
            val laneLeftTx = 2.dp.toPx()
            val maxLeftLabelRightEdge = measuredLaneLabels.maxOfOrNull { m ->
                (laneLeftTx - padX).coerceAtLeast(0f) + m.size.width + padX * 2f
            } ?: 0f

            // M3: Separate true-Y tick marks (`hrCalTickYs`) from non-overlapping label pills (`hrCalSpecs`)
            // so BOTH upper & lower HR calibration ticks stay visible at exact BPM Y even when labels collide.
            val hrCalTickYs = ArrayList<Float>(2)
            val hrCalSpecs = ArrayList<HrCalDrawSpec>(2)
            if (hrCalibration != null && dom != null) {
                val maxRound = hrCalibration.maxBpm.roundToInt()
                val minRound = hrCalibration.minBpm.roundToInt()
                val rightInset = 5.dp.toPx()
                val minGapY = 2.dp.toPx()

                val rawMaxCenterY = size.height * (1f - GooseChartMath.normalizedY(dom, hrCalibration.maxBpm).toFloat().coerceIn(0f, 1f))
                hrCalTickYs.add(rawMaxCenterY.coerceIn(0.5f, (size.height - 0.5f).coerceAtLeast(0.5f)))
                val rawMinCenterY = if (hrCalibration.maxBpm > hrCalibration.minBpm) {
                    val y = size.height * (1f - GooseChartMath.normalizedY(dom, hrCalibration.minBpm).toFloat().coerceIn(0f, 1f))
                    hrCalTickYs.add(y.coerceIn(0.5f, (size.height - 0.5f).coerceAtLeast(0.5f)))
                    y
                } else null

                val maxMeasured = textMeasurer.measure("$maxRound bpm", style = hrTickStyle)
                val maxTx = (size.width - rightInset - maxMeasured.size.width).coerceAtLeast(0f)
                if (maxTx - padX > maxLeftLabelRightEdge + 6.dp.toPx()) {
                    val maxH = maxMeasured.size.height.toFloat()
                    val maxTop = (rawMaxCenterY - maxH * 0.5f).coerceIn(0f, (size.height - maxH).coerceAtLeast(0f))
                    hrCalSpecs.add(HrCalDrawSpec(maxMeasured, maxTop, maxTx))

                    if (maxRound != minRound && rawMinCenterY != null) {
                        val minMeasured = textMeasurer.measure("$minRound bpm", style = hrTickStyle)
                        val minTx = (size.width - rightInset - minMeasured.size.width).coerceAtLeast(0f)
                        if (minTx - padX > maxLeftLabelRightEdge + 6.dp.toPx()) {
                            val minH = minMeasured.size.height.toFloat()
                            val minTop = (rawMinCenterY - minH * 0.5f).coerceIn(0f, (size.height - minH).coerceAtLeast(0f))
                            if (minTop >= maxTop + maxH + minGapY) {
                                hrCalSpecs.add(HrCalDrawSpec(minMeasured, minTop, minTx))
                            }
                        }
                    }
                }
            }

            // Pre-compute nocturnal RHR nadir ring + tag (keeping >= 24dp horizontal margin from right y-axis)
            val nadirSpec: NadirDrawSpec? = if (nadirSummary != null && dom != null && (hrPaths.isNotEmpty() || hrSingletons.isNotEmpty())) {
                val nx = (((nadirSummary.nadirTs - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                val ny = size.height * (1f - GooseChartMath.normalizedY(dom, nadirSummary.nadirBpm.toDouble()).toFloat().coerceIn(0f, 1f))
                val measuredTag = textMeasurer.measure(formatSleepNadirTag(nadirSummary), style = nadirTagStyle)
                val rightAxisBoundary = (hrCalSpecs.minOfOrNull { it.labelLeftX - padX } ?: size.width) - 24.dp.toPx()
                val leftSafeX = maxLeftLabelRightEdge + 6.dp.toPx() + padX
                val maxTagLeftX = rightAxisBoundary - measuredTag.size.width - padX
                val tagSpec = if (maxTagLeftX >= leftSafeX) {
                    val tagLeft = (nx - measuredTag.size.width * 0.5f).coerceIn(leftSafeX, maxTagLeftX)
                    val ringClearance = 8.dp.toPx()
                    val aboveTop = ny - ringClearance - measuredTag.size.height
                    val belowTop = ny + ringClearance
                    val tagTop = if (aboveTop >= padY) {
                        aboveTop
                    } else {
                        belowTop.coerceIn(padY, (size.height - measuredTag.size.height - padY).coerceAtLeast(padY))
                    }
                    HrCalDrawSpec(measuredTag, tagTop, tagLeft)
                } else null
                NadirDrawSpec(center = Offset(nx, ny), tag = tagSpec)
            } else null

            onDrawBehind {
                for (i in 1 until laneCount) {
                    drawLine(
                        color = tokens.borderHairline,
                        start = Offset(0f, laneH * i),
                        end = Offset(size.width, laneH * i),
                        strokeWidth = 0.5.dp.toPx(),
                    )
                }

                // Subtle vertical transition connectors strictly between contiguous scored stages (`C05` gap-honest)
                for (i in 1 until prepared.stages.size) {
                    val prev = prepared.stages[i - 1]
                    val cur = prepared.stages[i]
                    if (abs(cur.start - prev.end) > 1L) continue
                    val prevStage = resolveHypnogramStage(prev.stage)
                    val curStage = resolveHypnogramStage(cur.stage)
                    if (prevStage == HypnogramStage.UNKNOWN || curStage == HypnogramStage.UNKNOWN) continue
                    if (prevStage.lane == curStage.lane) continue
                    val tx = (((cur.start - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val y1 = prevStage.lane * laneH + laneH * 0.5f
                    val y2 = curStage.lane * laneH + laneH * 0.5f
                    drawLine(
                        color = tokens.borderGridRule.copy(alpha = 0.72f),
                        start = Offset(tx, y1),
                        end = Offset(tx, y2),
                        strokeWidth = 0.75.dp.toPx(),
                    )
                }

                // Exact temporal-support stage rectangles (never expanded into adjacent holes, `C05`)
                prepared.stages.forEach { st ->
                    val resolved = resolveHypnogramStage(st.stage)
                    val color = when (resolved) {
                        HypnogramStage.WAKE -> tokens.stageAwake
                        HypnogramStage.REM -> tokens.stageRem
                        HypnogramStage.LIGHT -> tokens.stageLight
                        HypnogramStage.ASLEEP -> tokens.stageAsleep
                        HypnogramStage.DEEP -> tokens.stageDeep
                        HypnogramStage.UNKNOWN -> tokens.stageUnscored
                    }
                    val x1 = (((st.start - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val x2 = (((st.end - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val w = (x2 - x1).coerceAtLeast(0f)
                    if (w <= 0f) return@forEach
                    val y = resolved.lane * laneH + barInset
                    val h = (laneH - barInset * 2f).coerceAtLeast(3.dp.toPx())

                    if (resolved == HypnogramStage.UNKNOWN) {
                        drawRoundRect(color.copy(alpha = 0.26f), Offset(x1, y), Size(w, h), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                        clipRect(x1, y, x1 + w, y + h) {
                            val step = 5.dp.toPx()
                            var hx = x1 - h
                            while (hx < x1 + w + h) {
                                drawLine(color.copy(alpha = 0.85f), Offset(hx, y + h), Offset(hx + h, y), 1.dp.toPx())
                                hx += step
                            }
                        }
                    } else {
                        drawRoundRect(color.copy(alpha = 0.85f), Offset(x1, y), Size(w, h), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                    }
                }

                // Overlays positioned strictly from authoritative epoch origin (`C06`)
                overlaySpans.forEach { ov ->
                    val x1 = (((ov.startTs - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val x2 = (((ov.endTs - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val w = (x2 - x1).coerceAtLeast(0f)
                    if (w <= 0f) return@forEach
                    when {
                        ov.kind == SleepEpochKind.UNSURE -> {
                            for (stage in prepared.stages) {
                                val lo = maxOf(ov.startTs, stage.start)
                                val hi = minOf(ov.endTs, stage.end)
                                if (hi <= lo) continue
                                val left = (((lo - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                                val right = (((hi - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                                val y = resolveHypnogramStage(stage.stage).lane * laneH + barInset
                                val dash = 2.dp.toPx()
                                var x = left
                                while (x < right) {
                                    drawLine(tokens.stageUnsureRule, Offset(x, y), Offset(minOf(x + dash, right), y), 1.dp.toPx())
                                    x += 2f * dash
                                }
                            }
                        }
                        ov.kind == SleepEpochKind.UNSCORED -> {
                            val y = 4 * laneH + barInset
                            val h = (laneH - barInset * 2f).coerceAtLeast(3.dp.toPx())
                            drawRoundRect(tokens.stageUnscored.copy(alpha = 0.26f), Offset(x1, y), Size(w, h), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                            clipRect(x1, y, x1 + w, y + h) {
                                val step = 5.dp.toPx()
                                var hx = x1 - h
                                while (hx < x1 + w + h) {
                                    drawLine(tokens.stageUnscored.copy(alpha = 0.85f), Offset(hx, y + h), Offset(hx + h, y), 1.dp.toPx())
                                    hx += step
                                }
                            }
                        }
                        ov.kind.isExcluded -> {
                            val y = 4 * laneH + barInset
                            val h = (laneH - barInset * 2f).coerceAtLeast(3.dp.toPx())
                            drawRoundRect(tokens.stageUnscored.copy(alpha = 0.26f), Offset(x1, y), Size(w, h), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                            clipRect(x1, y, x1 + w, y + h) {
                                val step = 5.dp.toPx()
                                var vx = x1
                                while (vx < x1 + w) {
                                    drawLine(tokens.stageUnscored.copy(alpha = 0.85f), Offset(vx, y), Offset(vx, y + h), 1.dp.toPx())
                                    vx += step
                                }
                            }
                        }
                    }
                }

                // Cached HR paths & singleton points
                val hrStroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                hrPaths.forEach { path ->
                    drawPath(path, tokens.contentPrimary.copy(alpha = 0.85f), style = hrStroke)
                }
                hrSingletons.forEach { pt ->
                    drawCircle(tokens.contentPrimary.copy(alpha = 0.85f), radius = 2.dp.toPx(), center = pt)
                }

                // Nocturnal RHR nadir hollow 3.5dp ring + pre-measured tag
                nadirSpec?.let { nadir ->
                    drawCircle(
                        color = tokens.chartHaloKnockout,
                        radius = 5.dp.toPx(),
                        center = nadir.center,
                    )
                    drawCircle(
                        color = tokens.signalRecoveryHigh,
                        radius = 3.5.dp.toPx(),
                        center = nadir.center,
                        style = Stroke(width = 1.6.dp.toPx()),
                    )
                    nadir.tag?.let { spec ->
                        drawRoundRect(
                            color = tokens.surfaceInstrument.copy(alpha = 0.84f),
                            topLeft = Offset((spec.labelLeftX - padX).coerceAtLeast(0f), (spec.labelTopY - padY).coerceAtLeast(0f)),
                            size = Size(spec.measured.size.width + padX * 2f, spec.measured.size.height + padY * 2f),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                        )
                        drawText(spec.measured, topLeft = Offset(spec.labelLeftX, spec.labelTopY))
                    }
                }

                // Ultra-quiet 8.5sp left-aligned lane labels (`WK`, `REM`, `LT`, `DP`, `UN`)
                measuredLaneLabels.forEachIndexed { laneIdx, measured ->
                    val ty = (laneIdx * laneH + (laneH - measured.size.height) * 0.5f)
                        .coerceIn(0f, (size.height - measured.size.height).coerceAtLeast(0f))
                    drawRoundRect(
                        color = tokens.surfaceInstrument.copy(alpha = 0.78f),
                        topLeft = Offset((laneLeftTx - padX).coerceAtLeast(0f), (ty - padY).coerceAtLeast(0f)),
                        size = Size(measured.size.width + padX * 2f, measured.size.height + padY * 2f),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                    drawText(measured, topLeft = Offset(laneLeftTx, ty))
                }

                // Right-aligned overnight HR calibration ticks strictly at true calibrated BPM Y (`M3`)
                val tickLen = 3.dp.toPx()
                hrCalTickYs.forEach { tickY ->
                    drawLine(
                        color = tokens.borderGridRule,
                        start = Offset(size.width - tickLen, tickY),
                        end = Offset(size.width, tickY),
                        strokeWidth = 0.75.dp.toPx(),
                    )
                }
                hrCalSpecs.forEach { spec ->
                    drawRoundRect(
                        color = tokens.surfaceInstrument.copy(alpha = 0.80f),
                        topLeft = Offset((spec.labelLeftX - padX).coerceAtLeast(0f), (spec.labelTopY - padY).coerceAtLeast(0f)),
                        size = Size(spec.measured.size.width + padX * 2f, spec.measured.size.height + padY * 2f),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                    drawText(spec.measured, topLeft = Offset(spec.labelLeftX, spec.labelTopY))
                }
            }
        }
    }

    Spacer(modifier = staticDrawModifier)
}

@Composable
private fun SleepFiveTracksPlot(
    prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
    activeFraction: Float?,
    activeEpochIndex: Int?,
    activeReadout: GooseSleepEpochScrubMath.EpochTrackReadout?,
) {
    val tokens = GooseTheme.tokens
    val epochs = prepared.epochs
    val span = prepared.window.durationS.coerceAtLeast(1L).toDouble()

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Slim 20dp stage ribbon above all 5 lanes (`2.3`)
            Canvas(modifier = Modifier.fillMaxWidth().height(20.dp)) {
                prepared.stages.forEach { st ->
                    val resolved = resolveHypnogramStage(st.stage)
                    val color = when (resolved) {
                        HypnogramStage.WAKE -> tokens.stageAwake
                        HypnogramStage.REM -> tokens.stageRem
                        HypnogramStage.LIGHT -> tokens.stageLight
                        HypnogramStage.ASLEEP -> tokens.stageAsleep
                        HypnogramStage.DEEP -> tokens.stageDeep
                        HypnogramStage.UNKNOWN -> tokens.stageUnscored
                    }
                    val x1 = (((st.start - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val x2 = (((st.end - prepared.window.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    if (x2 > x1) {
                        drawRect(color.copy(alpha = 0.80f), Offset(x1, 2.dp.toPx()), Size(x2 - x1, size.height - 4.dp.toPx()))
                    }
                }
            }

            if (epochs == null || epochs.n <= 0) {
                Text("NO EPOCH TRACKS", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
            } else {
                SleepEpochLane(
                    label = "HR · bpm",
                    laneKind = GooseSleepProvenanceText.SleepTrackLaneKind.HR,
                    outerWindow = prepared.window,
                    epochs = epochs,
                    values = epochs.hr,
                    strokeColor = tokens.contentPrimary,
                    isBars = false,
                    activeEpochIndex = activeEpochIndex,
                    activeState = activeReadout?.hrState,
                )
                SleepEpochLane(
                    label = "MOTION · g",
                    laneKind = GooseSleepProvenanceText.SleepTrackLaneKind.MOTION,
                    outerWindow = prepared.window,
                    epochs = epochs,
                    values = epochs.motion,
                    strokeColor = tokens.contentTertiary,
                    isBars = true,
                    activeEpochIndex = activeEpochIndex,
                    activeState = activeReadout?.motionState,
                )
                SleepEpochLane(
                    label = "RSA · reg",
                    laneKind = GooseSleepProvenanceText.SleepTrackLaneKind.RSA,
                    outerWindow = prepared.window,
                    epochs = epochs,
                    values = epochs.rsa,
                    strokeColor = tokens.trackTrace,
                    isBars = false,
                    activeEpochIndex = activeEpochIndex,
                    activeState = activeReadout?.rsaState,
                )
                SleepEpochLane(
                    label = "SKIN TEMP · °C",
                    laneKind = GooseSleepProvenanceText.SleepTrackLaneKind.SKIN_TEMP,
                    outerWindow = prepared.window,
                    epochs = epochs,
                    values = epochs.skinC,
                    strokeColor = tokens.trackTrace,
                    isBars = false,
                    activeEpochIndex = activeEpochIndex,
                    activeState = activeReadout?.skinCState,
                )
                SleepBandEpochLane(
                    outerWindow = prepared.window,
                    epochs = epochs,
                    activeBandState = activeReadout?.bandState,
                )
            }
        }

        // Unified vertical crosshair drawn across all 5 lanes + stage ribbon
        if (activeFraction != null) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val sx = floor(activeFraction * size.width) + 0.5f
                drawLine(tokens.chartCrosshair, Offset(sx, 0f), Offset(sx, size.height), 1.dp.toPx())
            }
        }
    }
}

@Composable
private fun SleepEpochLane(
    label: String,
    laneKind: GooseSleepProvenanceText.SleepTrackLaneKind,
    outerWindow: EpochWindow,
    epochs: CoreSleepEpochs.Night,
    values: List<Double?>?,
    strokeColor: Color,
    isBars: Boolean,
    activeEpochIndex: Int?,
    activeState: ValueState?,
) {
    val tokens = GooseTheme.tokens
    val span = outerWindow.durationS.coerceAtLeast(1L).toDouble()
    val domain = remember(values) {
        val finite = values?.filterNotNull()?.filter { it.isFinite() }.orEmpty()
        GooseChartMath.yDomain(finite, DomainPolicy(minPadding = 0.05, paddingFraction = 0.1))
    }
    val readoutText = remember(laneKind, activeState, epochs, values) {
        GooseSleepProvenanceText.trackLaneReadout(laneKind, activeState, epochs, values)
    }
    val readoutColor = when {
        activeState is ValueState.Excluded -> tokens.signalWarning
        activeState != null && activeState.isScorable && activeState.numericValue != null -> tokens.contentPrimary
        activeState != null -> tokens.contentSecondary
        else -> tokens.contentTertiary
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Label + right-aligned live scrubbed value or rest min–max stacked cleanly above the plot (`M3`)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(fontSize = 9.sp, lineHeight = 11.sp, color = tokens.contentTertiary),
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = readoutText,
                style = GooseType.MonoCaption.copy(
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    fontWeight = if (activeState != null) FontWeight.Medium else FontWeight.Normal,
                    color = readoutColor,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(2.dp))
        Box(modifier = Modifier.fillMaxWidth().height(20.dp)) {
            // Static cached track geometry (`H3` — zero Path rebuilds during scrubbing)
            SleepEpochStaticTrackLayer(
                outerWindow = outerWindow,
                epochs = epochs,
                values = values,
                domain = domain,
                strokeColor = strokeColor,
                isBars = isBars,
                tokens = tokens,
            )
            // Draw-phase-only active value halo + dot overlay
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        if (values == null || domain == null) return@drawBehind
                        val idx = activeEpochIndex ?: return@drawBehind
                        val count = minOf(epochs.n, values.size, epochs.kind.size)
                        if (idx !in 0 until count) return@drawBehind
                        val k = SleepEpochKind.fromCode(epochs.kind[idx])
                        val v = values[idx]
                        if (k.isExcluded || k == SleepEpochKind.UNSCORED || v == null || !v.isFinite()) return@drawBehind
                        val t0 = epochs.startTs + idx.toLong() * epochs.epochS.toLong()
                        val t1 = minOf(epochs.startTs + (idx + 1L) * epochs.epochS.toLong(), epochs.endTs)
                        val x1 = (((t0 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                        val x2 = (((t1 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                        val cx = (x1 + x2) * 0.5f
                        val nY = GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f)
                        val cy = size.height - nY * (size.height - 2.dp.toPx()) - 1.dp.toPx()
                        drawCircle(tokens.chartHaloKnockout, radius = 3.5.dp.toPx(), center = Offset(cx, cy))
                        drawCircle(tokens.contentPrimary, radius = 2.dp.toPx(), center = Offset(cx, cy))
                    },
            )
        }
    }
}

@Composable
private fun SleepEpochStaticTrackLayer(
    outerWindow: EpochWindow,
    epochs: CoreSleepEpochs.Night,
    values: List<Double?>?,
    domain: YAxisDomain?,
    strokeColor: Color,
    isBars: Boolean,
    tokens: GooseTokens,
) {
    val span = outerWindow.durationS.coerceAtLeast(1L).toDouble()
    val staticDrawModifier = remember(outerWindow, epochs, values, domain, strokeColor, isBars, tokens) {
        Modifier.fillMaxSize().drawWithCache {
            val linePaths = ArrayList<Path>()
            if (!isBars && values != null && domain != null) {
                val count = minOf(epochs.n, values.size, epochs.kind.size)
                var segPath: Path? = null
                var segCount = 0
                fun flush() {
                    if (segPath != null && segCount >= 2) {
                        linePaths.add(segPath!!)
                    }
                    segPath = null
                    segCount = 0
                }
                for (i in 0 until count) {
                    val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
                    val t1 = minOf(epochs.startTs + (i + 1L) * epochs.epochS.toLong(), epochs.endTs)
                    val x1 = (((t0 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val x2 = (((t1 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val k = SleepEpochKind.fromCode(epochs.kind[i])
                    val masked = k == SleepEpochKind.UNSCORED || k.isExcluded
                    val v = values[i]
                    if (masked || v == null || !v.isFinite()) {
                        flush()
                    } else {
                        val cx = (x1 + x2) * 0.5f
                        val nY = GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f)
                        val y = size.height - nY * (size.height - 2.dp.toPx()) - 1.dp.toPx()
                        if (segPath == null) {
                            segPath = Path().apply { moveTo(cx, y) }
                            segCount = 1
                        } else {
                            segPath!!.lineTo(cx, y)
                            segCount++
                        }
                    }
                }
                flush()
            }

            onDrawBehind {
                drawLine(tokens.borderHairline, Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx())
                if (values == null || domain == null) return@onDrawBehind
                val count = minOf(epochs.n, values.size, epochs.kind.size)

                fun x1For(i: Int): Float {
                    val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
                    return (((t0 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                }
                fun x2For(i: Int): Float {
                    val t1 = minOf(epochs.startTs + (i + 1L) * epochs.epochS.toLong(), epochs.endTs)
                    return (((t1 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                }

                if (isBars) {
                    for (i in 0 until count) {
                        val x1 = x1For(i)
                        val x2 = x2For(i)
                        if (x2 <= x1) continue
                        val k = SleepEpochKind.fromCode(epochs.kind[i])
                        if (k == SleepEpochKind.UNSCORED || k.isExcluded) {
                            drawRect(tokens.stageUnscored.copy(alpha = 0.22f), Offset(x1, 0f), Size(x2 - x1, size.height))
                        } else {
                            val v = values[i]
                            if (v != null && v.isFinite()) {
                                val cx = (x1 + x2) * 0.5f
                                val nY = GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f)
                                val y = size.height - nY * (size.height - 2.dp.toPx()) - 1.dp.toPx()
                                drawLine(strokeColor, Offset(cx, size.height), Offset(cx, y), 1.dp.toPx())
                            }
                        }
                    }
                } else {
                    for (i in 0 until count) {
                        val k = SleepEpochKind.fromCode(epochs.kind[i])
                        if (k == SleepEpochKind.UNSCORED || k.isExcluded) {
                            val x1 = x1For(i)
                            val x2 = x2For(i)
                            if (x2 > x1) {
                                drawRect(tokens.stageUnscored.copy(alpha = 0.22f), Offset(x1, 0f), Size(x2 - x1, size.height))
                            }
                        }
                    }
                    val laneStroke = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round)
                    linePaths.forEach { path ->
                        drawPath(path, strokeColor, style = laneStroke)
                    }
                }
            }
        }
    }

    Spacer(modifier = staticDrawModifier)
}

@Composable
private fun SleepBandEpochLane(
    outerWindow: EpochWindow,
    epochs: CoreSleepEpochs.Night,
    activeBandState: ValueState?,
) {
    val tokens = GooseTheme.tokens
    val liveReadout = remember(activeBandState) {
        GooseSleepProvenanceText.bandLaneReadout(activeBandState)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "BAND",
                style = GooseType.MonoLabel.copy(fontSize = 9.sp, lineHeight = 11.sp, color = tokens.contentTertiary),
                maxLines = 1,
            )
            Spacer(Modifier.width(8.dp))
            if (liveReadout != null) {
                val liveColor = when (liveReadout) {
                    "ASLEEP" -> tokens.signalSleep
                    "WAKE", "STILL", "UP" -> tokens.contentPrimary
                    "EXCLUDED" -> tokens.signalWarning
                    else -> tokens.contentSecondary
                }
                Text(
                    text = liveReadout,
                    style = GooseType.MonoCaption.copy(
                        fontSize = 9.sp,
                        lineHeight = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = liveColor,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 7.dp, height = 4.dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(tokens.signalSleep.copy(alpha = 0.70f)),
                        )
                        Text(
                            text = "ASLEEP",
                            style = GooseType.MonoCaption.copy(fontSize = 8.5.sp, lineHeight = 10.sp, color = tokens.contentTertiary),
                            maxLines = 1,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 7.dp, height = 4.dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(tokens.trackSubtle)
                                .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(1.dp)),
                        )
                        Text(
                            text = "WAKE · STILL · UP",
                            style = GooseType.MonoCaption.copy(fontSize = 8.5.sp, lineHeight = 10.sp, color = tokens.contentTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        SleepBandStaticTrackLayer(
            outerWindow = outerWindow,
            epochs = epochs,
            tokens = tokens,
        )
    }
}

@Composable
private fun SleepBandStaticTrackLayer(
    outerWindow: EpochWindow,
    epochs: CoreSleepEpochs.Night,
    tokens: GooseTokens,
) {
    val span = outerWindow.durationS.coerceAtLeast(1L).toDouble()
    val band = epochs.band
    val staticDrawModifier = remember(outerWindow, epochs, tokens) {
        Modifier.fillMaxWidth().height(16.dp).drawWithCache {
            onDrawBehind {
                drawLine(tokens.borderHairline, Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx())
                if (band == null) return@onDrawBehind
                val count = minOf(epochs.n, band.size, epochs.kind.size)
                for (i in 0 until count) {
                    val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
                    val t1 = minOf(t0 + epochs.epochS.toLong(), epochs.endTs)
                    val x1 = (((t0 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    val x2 = (((t1 - outerWindow.startS).toDouble() / span).coerceIn(0.0, 1.0) * size.width).toFloat()
                    if (x2 <= x1) continue
                    val k = SleepEpochKind.fromCode(epochs.kind[i])
                    if (k == SleepEpochKind.UNSCORED || k.isExcluded) {
                        drawRect(tokens.stageUnscored.copy(alpha = 0.22f), Offset(x1, 0f), Size(x2 - x1, size.height))
                    } else {
                        val code = band[i] ?: continue
                        val c = if (code == 2) tokens.signalSleep.copy(alpha = 0.55f) else tokens.trackSubtle
                        drawRect(c, Offset(x1, 2.dp.toPx()), Size(x2 - x1, (size.height - 4.dp.toPx()).coerceAtLeast(2.dp.toPx())))
                    }
                }
            }
        }
    }

    Spacer(modifier = staticDrawModifier)
}
