package com.noop.ui.sleep

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Arrangement
import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.GooseDayProvenance
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.GooseHypnogramGutter
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.GooseLogic
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.today.GooseMethodDisclosure
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.GooseSleepSummary
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.platform.LocalContext
import java.time.LocalDate
import androidx.compose.ui.Modifier
import com.noop.biohack.PkPreSleepContextSnapshot
import androidx.compose.foundation.layout.Row
import com.noop.ui.SleepChartViewMode
import com.noop.ui.SleepUiState
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import com.noop.prefs.UnitPrefs
import java.time.ZoneId
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import kotlin.math.roundToInt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.glossary.GooseSourceLabel

/** Tag on each stage row's share track. */
internal const val SLEEP_STAGE_BAR_TAG = "sleep_stage_bar"

/** Tag on the night's major instrument: the first item, about three fifths of the first screen. */
internal const val SLEEP_MAJOR_TAG = "sleep_major"

/**
 * The night page. The major is the hours asleep against the night's need, with the stages (or the vitals) under it
 * and one readout line; then the short row of figures, the stage shares, the rest of the night's numbers, how the
 * chart was made, and the links to the night's history pages.
 */
@Composable
internal fun SleepNightPage(
    selectedDate: LocalDate,
    sleepState: SleepUiState,
    matchedData: GooseSleepSnapshot?,
    wakeGroup: NightActions?,
    onEditNight: (CoreRead.Night) -> Unit,
    onAddNap: () -> Unit,
    hasUndo: Boolean,
    onUndo: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenSection: (SleepNightSection) -> Unit,
    onOpenHistory: () -> Unit,
    records: List<SleepRecord> = emptyList(),
    spo2: GooseSpo2Data.ResolvedDaySpo2 = GooseSpo2Data.ResolvedDaySpo2.Absent,
    pk: PkPreSleepContextSnapshot? = null,
    coreRevision: Long = 0L,
    initialViewMode: SleepChartViewMode = SleepChartViewMode.STAGES,
    onViewModeChanged: (SleepChartViewMode) -> Unit = {},
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
    planner: @Composable () -> Unit = {},
    /** What was on board overnight, drawn under the plot on the plot's own time axis; the host supplies it. */
    onBoard: (@Composable (activeTs: Long?) -> Unit)? = null,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val context = LocalContext.current
    val temp = remember(context) { UnitPrefs.temperature(context) }
    val scored = sleepState as? SleepUiState.Scored
    // This strap's morning read-back, on the day it woke the user: what fired, and on what evidence.
    val wakeLine = remember(selectedDate, dates, zone) {
        (context.applicationContext as? com.noop.NoopApplication)?.activeDeviceId
            ?.let { com.noop.alarm.SmartAlarmStore.from(context).readback(it) }
            ?.takeIf { java.time.Instant.ofEpochMilli(it.firedAtMs).atZone(zone).toLocalDate() == selectedDate }
            ?.line { ms -> dates.time(java.time.Instant.ofEpochMilli(ms), zone) }
            ?.let(::keepClauses)
    }
    // A night that is still settling already holds its stages; draw them rather than hide them behind the wait.
    val chartNight = (scored?.night ?: matchedData?.night.takeIf { sleepState is SleepUiState.Settling })
        ?.takeIf { it.stages.isNotEmpty() }
    val asleepMin = scored?.breakdown?.asleepMin ?: chartNight?.let { GooseSleepSummary.of(it).asleepMin }
    val nightPlot: SleepNightPlotData? = remember(chartNight, matchedData?.epochs, matchedData?.overnightHr) {
        chartNight?.let { sleepNightPlotData(it, matchedData?.epochs, matchedData?.overnightHr.orEmpty()) }
    }
    var mode by rememberSaveable(initialViewMode.name) { mutableStateOf(initialViewMode) }
    var activeTs by rememberSaveable(chartNight?.startTs, chartNight?.endTs) { mutableStateOf<Long?>(null) }
    BackHandler(enabled = activeTs != null) { activeTs = null }
    val active = remember(nightPlot, activeTs, zone, temp, dates) {
        val ts = activeTs
        if (nightPlot == null || ts == null) null else GooseSleepEpochScrubMath.readoutAtTimestamp(nightPlot.prepared, ts, zone, temp, dates)
    }
    fun step(delta: Int) {
        val p = nightPlot ?: return
        activeTs = GooseSleepEpochScrubMath.nudgeTimestamp(p.prepared, activeTs ?: p.startS, delta)
    }
    val vitals = mode == SleepChartViewMode.TRACKS
    val restLine = GooseSleepProvenanceText.lowestHrLine(nightPlot?.lowest).orEmpty()
    val asleepText = GooseLogic.formatDurationMinutes(asleepMin)
    val hasPlot = nightPlot != null
    // A3: one owner for "% of need". The headline, its context line and the Asleep cell all read the same need.
    val needMin = sleepNeedMinutes(asleepMin, scored?.day?.rest, matchedData?.sleepDebt)
    val needPct = if (asleepMin != null && needMin != null) GooseGlossary.sleepSufficiencyPercent(asleepMin.roundToInt(), needMin.roundToInt()) else null
    val inBed = (scored?.night ?: chartNight)?.let { "${dates.time(it.startTs, zone)}–\u2060${dates.time(it.endTs, zone)}" }

    GoosePageShell(
        modifier = modifier,
        showHeader = false,
        reserveBottomDock = true,
        listState = listState,
        major = {
            GooseMajorInstrument(
                modifier = Modifier.padding(top = GooseSpacing.Group).testTag(SLEEP_MAJOR_TAG),
                kicker = if (needPct != null) "Sleep vs need" else "Hours asleep",
                statusRight = sleepNightTitle(matchedData, dates),
                value = needPct?.toString() ?: if (asleepMin != null) asleepText else "—",
                unit = if (needPct != null) "%" else null,
                useMonumentOdometer = needPct != null,
                contextLine = if (needPct != null && needMin != null) {
                    "Asleep $asleepText of ${GooseLogic.formatDurationMinutes(needMin)} needed" + (inBed?.let { " · in bed $it" } ?: "")
                } else {
                    null
                },
                tabs = if (!hasPlot) null else ({
                    GooseUnderlineTabs(
                        items = listOf(SleepChartViewMode.STAGES to "Stages", SleepChartViewMode.TRACKS to "Vitals"),
                        selected = mode,
                        onSelect = { mode = it; activeTs = null; onViewModeChanged(it) },
                    )
                }),
                plot = { plotModifier ->
                    SleepNightPlotSlot(
                        plot = nightPlot,
                        vitals = vitals,
                        scored = scored,
                        matchedData = matchedData,
                        sleepState = sleepState,
                        wakeGroup = wakeGroup,
                        selectedDate = selectedDate,
                        records = records,
                        activeTs = activeTs,
                        asleepText = asleepText,
                        coreRevision = coreRevision,
                        dates = dates,
                        zone = zone,
                        temp = temp,
                        onScrub = { activeTs = it },
                        onStep = ::step,
                        onBoard = onBoard,
                        onAddNap = onAddNap,
                        modifier = plotModifier,
                    )
                },
                // The rest line is worked out here, not inside the slot: the slot only draws.
                readout = if (!hasPlot) null else ({
                    SleepNightReadout(
                        text = active?.let { GooseSleepProvenanceText.scrubLine(it, vitals) } ?: restLine,
                        records = records, active = active, zone = zone, dates = dates,
                        onStep = if (activeTs != null && !vitals) ::step else null,
                        onClear = if (activeTs != null && !vitals) ({ activeTs = null }) else null,
                    )
                }),
                source = GooseSourceLabel.sleepFooterLabel(
                    isImported = matchedData?.provenance == GooseDayProvenance.WhoopCsvImport || scored?.isTotalsOnlyCsv == true,
                    isEdited = scored?.edited == true,
                ),
            )
        },
    ) {
        item(key = "night_figures", contentType = "figures") {
            Column {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    if (hasUndo) SleepDeletedUndo(onUndo = onUndo)
                    if (sleepState is SleepUiState.Settling && chartNight != null) {
                        SleepSettlingStatus(message = sleepState.message, wakeGroup = wakeGroup)
                    }
                    // B6/A3: the morning read-back is one key and a right-aligned value, wrapping only between clauses.
                    wakeLine?.let {
                        Row(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8)) {
                            Text("Wake", style = GooseType.Body.copy(color = GooseTheme.tokens.contentSecondary))
                            Text(it, Modifier.weight(1f).padding(start = GooseSpacing.S16), style = GooseType.TabularSmall,
                                textAlign = androidx.compose.ui.text.style.TextAlign.End)
                        }
                    }
                }
                if (scored != null) SleepHeadlineFigures(selectedDate, scored, matchedData, onOpenMetric)
            }
        }
        if (scored != null) {
            item(key = "night_stages", contentType = "stages") {
                val editable = scored.night
                GooseSection(title = "Stages", trailingDoor = editable?.let { "Edit sleep ›" },
                    onTrailingClick = editable?.let { night -> { onEditNight(night) } }, showBottomRule = false) {
                    SleepStageTotals(scored, matchedData, onOpenMetric)
                }
            }
            item(key = "night_vitals", contentType = "vitals") { SleepNightVitals(scored, spo2, onOpenMetric) }
        }
        item(key = "night_links", contentType = "links") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge).padding(top = GooseSpacing.Group)) {
                val p = nightPlot
                if (p != null) GooseMethodDisclosure(GooseSleepProvenanceText.nightWorking(p.prepared, p.hrRange, p.lowest, active))
                SleepNightLinks(scored != null, matchedData, records, matchedData?.averages ?: SleepAverages(), pk,
                    zone, onOpenSection, onOpenHistory, onOpenMetric, onOpenDoseDetail, onOpenBodyLoadPk)
                planner()
                SleepAskCoach(selectedDate, sleepState, dates, onAskCoach)
            }
        }
    }
}

@Composable
private fun SleepNightPlotSlot(
    plot: SleepNightPlotData?,
    vitals: Boolean,
    scored: SleepUiState.Scored?,
    matchedData: GooseSleepSnapshot?,
    sleepState: SleepUiState,
    wakeGroup: NightActions?,
    selectedDate: LocalDate,
    records: List<SleepRecord>,
    activeTs: Long?,
    asleepText: String,
    coreRevision: Long,
    dates: GooseDateFormats,
    zone: ZoneId,
    temp: com.noop.prefs.TemperatureUnit,
    onScrub: (Long?) -> Unit,
    onStep: (Int) -> Unit,
    onBoard: (@Composable (activeTs: Long?) -> Unit)?,
    onAddNap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when {
        plot != null && vitals -> SleepVitalsPlot(plot, coreRevision, dates, zone, temp, onScrub = onScrub, modifier = modifier)
        plot != null -> Column(modifier) {
            SleepStagesPlot(
                plot,
                records,
                activeTs,
                dates,
                zone,
                asleepText,
                onScrub = onScrub,
                onStep = onStep,
                modifier = Modifier.weight(1f),
            )
            if (plot.hrRange != null) {
                val lowestBpm = plot.lowest?.nadirBpm
                val stripLabel = if (lowestBpm != null) "Overnight HR · lowest $lowestBpm bpm" else "Overnight HR"
                Text(
                    text = stripLabel,
                    modifier = Modifier.padding(start = GooseHypnogramGutter, top = GooseSpacing.S4),
                    style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary),
                )
            }
            // The dock shares the plot's time axis, so it starts where the plot does: right of the lane names.
            if (onBoard != null) Column(Modifier.padding(start = GooseHypnogramGutter)) { onBoard(activeTs) }
        }
        scored?.night != null -> Column(modifier, verticalArrangement = Arrangement.Center) {
            GooseProportionTrack(shares = sleepStageShares(scored, matchedData).map { GooseProportionShare(it.fraction, it.color) })
            Text("Only this night's totals were recorded.", style = GooseType.Caption)
        }
        else -> Column(modifier, verticalArrangement = Arrangement.Center) {
            SleepNightStatus(sleepState, wakeGroup, selectedDate, dates, onAddNap)
        }
    }
}

/**
 * The night's sleep need in minutes: the debt ledger's own figure, else the need the stored performance implies
 * (performance is time asleep as a share of need). Null when neither is known.
 */
internal fun sleepNeedMinutes(asleepMin: Double?, restPct: Double?, ledger: CoreSleepDebt.Ledger?): Double? =
    GooseGlossary.resolveSleepNeedMinutes(asleepMin, restPct, ledger?.needMin)

/** Right of the kicker: "Last night" on today's page, the day on a past one. */
private fun sleepNightTitle(matchedData: GooseSleepSnapshot?, dates: GooseDateFormats): String? = when {
    matchedData == null -> null
    matchedData.date == com.noop.ui.logicalDayNow() -> "Last night"
    else -> dates.weekdayDayMonth(matchedData.date)
}

/** The one readout line: the night's lowest heart rate at rest, the scrubbed instant otherwise, with step and clear. */
@Composable
private fun SleepNightReadout(
    text: String,
    records: List<SleepRecord>,
    active: GooseSleepEpochScrubMath.EpochTrackReadout?,
    zone: ZoneId,
    dates: GooseDateFormats,
    onStep: ((Int) -> Unit)?,
    onClear: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    // A record logged within the scrubbed minute is named on the line, after the reading.
    val nearby = active?.let { a -> records.filter { kotlin.math.abs(it.instant - a.timestampS) < 60L } }.orEmpty()
    val line = if (nearby.isEmpty()) text else "$text · ${nearby.first().title}" + if (nearby.size > 1) " +${nearby.size - 1}" else ""
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(line, Modifier.weight(1f), style = GooseType.Caption.copy(color = tokens.contentPrimary), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (onStep != null) {
            IconButton(onClick = { onStep(-1) }) { Icon(Icons.Rounded.ChevronLeft, contentDescription = "Earlier", tint = tokens.contentSecondary) }
            IconButton(onClick = { onStep(1) }) { Icon(Icons.Rounded.ChevronRight, contentDescription = "Later", tint = tokens.contentSecondary) }
        }
        if (onClear != null) IconButton(onClick = onClear) { Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = tokens.contentSecondary) }
    }
}

/** What the plot holds when there is no night to draw: loading, settling, or no sleep. */
@Composable
private fun SleepNightStatus(
    sleepState: SleepUiState,
    wakeGroup: NightActions?,
    selectedDate: LocalDate,
    dates: GooseDateFormats,
    onAddNap: () -> Unit,
) {
    when (sleepState) {
        SleepUiState.Loading -> Unit
        is SleepUiState.Settling -> SleepSettlingStatus(message = sleepState.message, wakeGroup = wakeGroup)
        is SleepUiState.Unworn -> GooseEmptyState(
            title = "No overnight sleep",
            reason = "The strap was not worn overnight, or no sleep was recorded for ${dates.weekdayDayMonth(selectedDate)}.",
            actionLabel = "Add nap",
            onAction = onAddNap,
        )
        is SleepUiState.Scored -> GooseEmptyState(title = "No night chart", reason = "Only this night's totals were recorded.")
    }
}

/** The short row under the major: time asleep, time in bed, efficiency and the sleep debt; then need and the 7-day change. */
@Composable
private fun SleepHeadlineFigures(
    selectedDate: LocalDate,
    sleepState: SleepUiState.Scored,
    matchedData: GooseSleepSnapshot?,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    val day = sleepState.day
    val b = sleepState.breakdown
    val ledger = matchedData?.sleepDebt
    val rest7d by produceState<Double?>(null, selectedDate) { value = GooseBaselines.sevenDayBaseline(CoreRead.Metric.Rest, selectedDate) }
    fun open(key: GooseMetricKey): () -> Unit = { onOpenMetric(key, GooseChartRange.D30) }
    GooseStatStrip(listOfNotNull(
        GooseStatCell(GooseGlossary.SLEEP_ASLEEP, GooseLogic.formatDurationMinutes(b.asleepMin),
            sub = sleepStripSufficiencySub(b.asleepMin, day?.rest, ledger), onClick = open(GooseMetricKey.SleepMinutes)),
        GooseStatCell(GooseGlossary.SLEEP_IN_BED, GooseLogic.formatDurationMinutes(b.inBedMin)),
        GooseStatCell(GooseGlossary.SLEEP_EFFICIENCY, GooseLogic.formatPercent(b.efficiencyPct), onClick = open(GooseMetricKey.SleepEfficiency)),
        // The ledger's balance is negative when sleep is owed; the cell never prints a signed number.
        ledger?.let {
            val owedMin = if (it.onTarget || it.balanceMin >= 0.0) 0 else (-it.balanceMin).roundToInt()
            GooseStatCell(
                GooseGlossary.SLEEP_DEBT,
                if (owedMin <= 0) "On target" else GooseLogic.formatDurationMinutes(owedMin.toDouble()),
                onClick = open(GooseMetricKey.SleepDebt),
            )
        },
    ))
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        // The morning after: the ledger's need this night was measured against, through the same resolver as the headline.
        ledger?.let { sleepNeedMinutes(b.asleepMin, day?.rest, it) }?.let { GooseKeyValueRow(key = "Need last night", value = GooseLogic.formatDurationMinutes(it)) }
        GooseGlossary.formatVsSevenDay(GooseLogic.formatSignedDelta(day?.rest, rest7d, 0, "%"))?.let { GooseKeyValueRow(key = "Sleep performance", value = it) }
    }
}

internal fun sleepHeaderSufficiency(asleepMin: Double?, restPct: Double?, ledger: CoreSleepDebt.Ledger?): String? {
    val need = sleepNeedMinutes(asleepMin, restPct, ledger)
    return if (asleepMin != null && need != null) GooseGlossary.formatSleepSufficiency(asleepMin.roundToInt(), need.roundToInt()) else null
}

/** Joins each ` · ` clause's words with no-break spaces, so a line can wrap only between clauses. */
internal fun keepClauses(line: String): String = line.split(" · ").joinToString(" · ") { it.replace(' ', NB) }

internal fun sleepStripSufficiencySub(asleepMin: Double?, restPct: Double?, ledger: CoreSleepDebt.Ledger?): String? {
    val need = sleepNeedMinutes(asleepMin, restPct, ledger)
    return if (asleepMin != null && need != null) GooseGlossary.formatSleepSufficiencyOfNeed(asleepMin.roundToInt(), need.roundToInt()) else null
}

/** The stages' reconciled minutes in page order. */
@Composable
private fun sleepStageShares(sleepState: SleepUiState.Scored, matchedData: GooseSleepSnapshot?): List<SleepStageShare> {
    val tokens = GooseTheme.tokens
    val b = sleepState.breakdown
    val shown = remember(sleepState.night, b.awakeMin, sleepState.unknownMinutes, matchedData?.sleepProvenance) {
        GooseSleepProvenanceText.reconcileDisplayedStageTotals(sleepState.night, b.awakeMin, sleepState.unknownMinutes, matchedData?.sleepProvenance)
    }
    val total = (b.deepMin + b.remMin + b.lightMin + shown.awakeMin + shown.unknownMin).coerceAtLeast(1.0)
    fun share(name: String, minutes: Double, color: Color, key: GooseMetricKey?) = SleepStageShare(name, (minutes / total).toFloat(), color, minutes, key)
    return listOfNotNull(
        share(GooseGlossary.STAGE_DEEP, b.deepMin, tokens.stageDeep, GooseMetricKey.DeepMinutes),
        share(GooseGlossary.STAGE_REM, b.remMin, tokens.stageRem, GooseMetricKey.RemMinutes),
        share(GooseGlossary.STAGE_LIGHT, b.lightMin, tokens.stageLight, GooseMetricKey.LightMinutes),
        share(GooseGlossary.STAGE_AWAKE, shown.awakeMin, tokens.stageAwake, null),
        share("Unscored", shown.unknownMin, tokens.stageUnknown, null).takeIf { shown.unknownMin.roundToInt() > 0 },
    )
}

internal data class SleepStageShare(val name: String, val fraction: Float, val color: Color, val minutes: Double, val key: GooseMetricKey?)

/**
 * The stages as rows: dot, name, share and time, and the share on a track. Deep, REM and Light open their history;
 * Awake has no page of its own (its share is part of Efficiency) and Unscored is a remainder, so neither is a door.
 */
@Composable
private fun SleepStageTotals(sleepState: SleepUiState.Scored, matchedData: GooseSleepSnapshot?,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    sleepStageShares(sleepState, matchedData).forEach { stage ->
        GooseRecordRow(title = stage.name, leadingDotColor = stage.color,
            trailingText = "${(stage.fraction * 100).roundToInt()}% · ${GooseLogic.formatDurationMinutes(stage.minutes)}",
            showChevron = stage.key != null,
            onClick = stage.key?.let { { onOpenMetric(it, GooseChartRange.D30) } },
            belowContent = { GooseProportionTrack(Modifier.testTag(SLEEP_STAGE_BAR_TAG), shares = listOf(GooseProportionShare(stage.fraction, stage.color))) })
    }
}

/** The rest of the night's numbers; each cell with a history opens it. Restorative is deep plus REM. */
@Composable
private fun SleepNightVitals(
    sleepState: SleepUiState.Scored,
    spo2: GooseSpo2Data.ResolvedDaySpo2,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    val day = sleepState.day
    val night = sleepState.night
    val b = sleepState.breakdown
    val restorativeMin = b.deepMin + b.remMin
    val restorativePct = if ((b.asleepMin ?: 0.0) > 0.0) (restorativeMin / b.asleepMin!!) * 100.0 else null
    // Where a reading came from is not said; only the age of a carried-over one is.
    val spo2Age = when (spo2) {
        is GooseSpo2Data.ResolvedDaySpo2.HealthConnect -> spo2.ageDays.takeIf { it > 0 }?.let { "${it}d ago" }
        is GooseSpo2Data.ResolvedDaySpo2.WhoopCsv -> spo2.ageDays.takeIf { it > 0 }?.let { "${it}d ago" }
        else -> null
    }
    fun open(key: GooseMetricKey): () -> Unit = { onOpenMetric(key, GooseChartRange.D30) }
    GooseStatStrip(listOf(
        GooseStatCell("Restorative", GooseLogic.formatDurationMinutes(restorativeMin.takeIf { it > 0.0 }),
            sub = restorativePct?.let { "${it.roundToInt()}% of sleep" }),
        GooseStatCell(GooseGlossary.HRV_SHORT, GooseLogic.formatHrvMs(night?.hrv ?: day?.hrv), onClick = open(GooseMetricKey.Hrv)),
        GooseStatCell(GooseGlossary.RESTING_HR_SHORT, GooseLogic.formatBpm(night?.restingHr ?: day?.restingHr), onClick = open(GooseMetricKey.RestingHr)),
        GooseStatCell(GooseGlossary.SPO2_SHORT, spo2.formattedValue(decimals = 1), sub = spo2Age, onClick = open(GooseMetricKey.SpO2)),
    ))
}
