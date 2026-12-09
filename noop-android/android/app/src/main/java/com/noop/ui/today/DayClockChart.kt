package com.noop.ui.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.noop.ui.designsystem.GooseChartMarkLane
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartWindow
import com.noop.ui.goose.ChartWindowKind
import com.noop.ui.goose.DatasetKey
import com.noop.ui.UnifiedDayProfileSessionHolder
import java.time.ZoneId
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
    maxHr: Int = 190,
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
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val zone = prepared.dayChart.zone
    val scrubHolder = rememberGooseScrubState(datasetKey)
    var localLens by rememberSaveable(initialLens.name) { mutableStateOf(initialLens) }
    val activeLens = sessionHolder?.activeLens ?: localLens
    val selectLens: (UnifiedDayLens) -> Unit = { next ->
        localLens = next
        sessionHolder?.updateLens(next)
    }
    var activeIdx by remember(datasetKey) { mutableStateOf<Int?>(null) }
    var pinnedWindow by remember(datasetKey) { mutableStateOf<ChartWindow?>(null) }
    var doseChooser by remember(datasetKey) { mutableStateOf<List<OnBoardDoseMark>>(emptyList()) }

    val openMarks: ((List<OnBoardDoseMark>) -> Unit)? = if (onOpenDose == null) null else { hits ->
        if (hits.size == 1) onOpenDose(hits.single().doseId) else if (hits.size > 1) doseChooser = hits
    }

    LaunchedEffect(externalPinnedWindowId, prepared.dayChart.windows) {
        pinnedWindow = externalPinnedWindowId?.let { id -> prepared.dayChart.windows.firstOrNull { it.id == id } }
    }
    LaunchedEffect(compact, scrubHolder.state.isPinned) {
        if (compact && scrubHolder.state.isPinned) {
            scrubHolder.dismiss()
            activeIdx = null
        }
    }

    val doseClusters = remember(prepared.onBoard) { groupDoseClusters(prepared.onBoard) }
    val namedMarkers = remember(prepared, nowEpochSec, compact, dates, zone) {
        buildDayClockMarkers(prepared, nowEpochSec, compact, dates)
    }
    val series = remember(prepared, datasetKey, activeLens, compact, dates, namedMarkers, doseClusters, restValue, restTag, title, kicker) {
        buildDayClockSeries(prepared, datasetKey, activeLens, compact, dates, namedMarkers, doseClusters, title, kicker, restValue, restTag)
    }

    val durS = prepared.dayChart.dayWindow.durationS.coerceAtLeast(1L).toDouble()
    val activeOffsetS = activeIdx?.let { idx -> (idx.toDouble() / (DAY_GRID_POINTS - 1).toDouble()) * durS }
    LaunchedEffect(activeOffsetS, scrubHolder.state.isPinned, sessionEpochDay) {
        if (sessionHolder != null && sessionEpochDay != null && scrubHolder.state.isPinned) {
            sessionHolder.updateScrub(sessionEpochDay, activeOffsetS, true)
        }
    }
    val scrubReadout = remember(prepared, activeOffsetS, activeLens, maxHr, dates) {
        activeOffsetS?.let { GooseUnifiedDayProfileMath.readoutAtOffset(prepared, it, activeLens, maxHr, dates) }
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
            Text(
                text = if (fullScreenLandscape && !landscapeDateLabel.isNullOrBlank() && scrubReadout == null) {
                    "$landscapeDateLabel · $readoutText"
                } else readoutText,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!compact && activeWindow != null && (onOpenSleep != null || onOpenWorkoutId != null)) {
                GooseTextDoor(text = "Open ${activeWindow.title}", onClick = { openWindowDoor(activeWindow) })
            } else if (!compact && (scrubHolder.state.isPinned || pinnedWindow != null)) {
                GooseTextDoor(text = "Clear", onClick = {
                    scrubHolder.dismiss()
                    activeIdx = null
                    pinnedWindow = null
                    sessionHolder?.updateScrub(sessionEpochDay, null, isPinned = false)
                })
            }
        }

        if (!compact) {
            GooseUnderlineTabs(
                items = UnifiedDayLens.entries.map { it to it.label },
                selected = activeLens,
                onSelect = selectLens,
            )
            Spacer(Modifier.height(GooseSpacing.S8))
        }

        GooseScrubbableChart(
            series = series,
            modifier = plotSemantics,
            plotHeight = if (compact) GoosePlotHeight.Compact else GoosePlotHeight.Standard,
            scrubHolder = scrubHolder,
            showReadout = false,
            showRangeStrip = false,
            onActiveIndexChanged = { idx -> activeIdx = idx },
            onEntryMarkTap = if (openMarks == null) null else { key ->
                key.toIntOrNull()?.let { doseClusters.getOrNull(it) }?.let(openMarks)
            },
        )

        if (namedMarkers.isNotEmpty()) {
            GooseChartMarkLane(markers = namedMarkers)
        }

        if (!compact) {
            if (prepared.weeklyDepot != null || (onOpenBodyLoadPk != null && prepared.onBoard != null)) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = prepared.weeklyDepot?.label ?: GooseGlossary.ON_BOARD,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenBodyLoadPk != null) {
                        GooseTextDoor(text = "${GooseGlossary.ON_BOARD} ›", onClick = onOpenBodyLoadPk)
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
                GooseStatStrip(
                    cells = listOf(
                        GooseStatCell("Min", "${stats.min.roundToInt()} bpm"),
                        GooseStatCell("Average", "${stats.avg.roundToInt()} bpm"),
                        GooseStatCell("Max", "${stats.max.roundToInt()} bpm"),
                    ),
                )
            }

            if (!prepared.ethanolDisclaimer.isNullOrBlank()) {
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(prepared.ethanolDisclaimer, style = GooseType.Caption.copy(color = tokens.signalWarning))
            }
            if (prepared.hasUnknownDose) {
                Spacer(Modifier.height(GooseSpacing.S4))
                Text("Includes unrecorded-amount event (excluded from summed mass).", style = GooseType.Caption.copy(color = tokens.contentTertiary))
            }
        }
    }
}

@Composable
private fun DayOnBoardCallouts(
    model: OnBoardModel,
    scrubEpochSec: Long?,
    dates: GooseDateFormats,
    zone: ZoneId,
) {
    val tokens = GooseTheme.tokens
    val readout = remember(model, scrubEpochSec) { scrubEpochSec?.let { GooseDayOnBoardMath.readoutAt(model, it) } }
    Column(Modifier.fillMaxWidth()) {
        if (readout != null) {
            if (readout.isEmpty()) {
                GooseKeyValueRow(key = GooseGlossary.ON_BOARD, value = "None", valueColor = tokens.contentSecondary, showRule = false)
            }
            readout.forEach { r ->
                GooseKeyValueRow(
                    key = r.label,
                    value = r.amountText + if (r.estimated) " est." else "",
                    valueColor = GooseCompoundColors.forCompound(r.compoundId, tokens),
                    showRule = false,
                )
            }
        } else {
            model.series.sortedBy { it.label }.forEach { s ->
                val peakAt = dates.time(s.peakEpochSec, zone)
                val clearDelta = s.clearedByEpochSec?.let { "Clear by ${dates.time(it, zone)}" }
                GooseKeyValueRow(
                    key = s.label,
                    value = "Peak ${s.peakAmountText} est. $peakAt",
                    delta = clearDelta,
                    deltaColor = tokens.contentTertiary,
                    valueColor = GooseCompoundColors.forCompound(s.compoundId, tokens),
                    showRule = false,
                )
            }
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
    val tokens = GooseTheme.tokens
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(ON_BOARD_CHOOSER_TAG),
        title = { Text("Open which dose?", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
        text = {
            Column {
                marks.forEach { m ->
                    GooseRecordRow(
                        title = m.label,
                        leadingDotColor = GooseCompoundColors.forCompound(m.compoundId, tokens),
                        trailingText = "${m.amountText} · ${m.timeText}",
                        showChevron = false,
                        onClick = { onOpen(m.doseId) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close", color = tokens.contentTertiary) } },
    )
}
