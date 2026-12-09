package com.noop.ui.biohack

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkOverlapNote
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.GooseVerticalWaterfallChart
import com.noop.ui.designsystem.GooseWaterfallStateHolder
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldChannel
import com.noop.ui.designsystem.field.PkFieldDoseJewel
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.formatDayLabel
import com.noop.ui.today.formatCompactDecimal
import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val DOSE_MAJOR_TAG = "dose_major"

internal sealed interface DoseDetailState {
    data object Loading : DoseDetailState
    data object Empty : DoseDetailState
    data class Unavailable(val doseId: String) : DoseDetailState
    data object Failed : DoseDetailState

    data class Partial(
        val dose: DoseEvent,
        val unavailableContext: String,
        val notes: List<DoseSessionNote> = emptyList(),
    ) : DoseDetailState

    data class Content(
        val snapshot: PkDoseActivityDetailSnapshot,
        val revision: Int,
        val stale: Boolean,
        val measuredSleepHrSeries: List<Pair<Long, Double>> = emptyList(),
        val rhrNadirEpochSec: Long? = null,
        val sevenDayBaseline: PkSevenDayUsualBaseline = PkSevenDayUsualBaseline(),
        val overlapNotes: List<PkOverlapNote> = emptyList(),
        val withoutOutcomes: List<PkDayBodyOutcome> = emptyList(),
    ) : DoseDetailState
}

internal sealed interface DoseDetailEvent {
    data object Back : DoseDetailEvent
    data object Retry : DoseDetailEvent
    data object Edit : DoseDetailEvent
    data object Override : DoseDetailEvent
    data object AddNote : DoseDetailEvent
    data class PinNote(val note: DoseSessionNote) : DoseDetailEvent
    data class DeleteNote(val id: String) : DoseDetailEvent
    data object RequestDelete : DoseDetailEvent
    data object PinConsumed : DoseDetailEvent
}

@Composable
internal fun DoseDetailContent(
    state: DoseDetailState,
    zone: ZoneId,
    onEvent: (DoseDetailEvent) -> Unit,
    writeState: DoseWriteState = DoseWriteState.Ready,
    pinnedEpochRequest: Long? = null,
    onOpenWorkout: ((WorkoutRow) -> Unit)? = null,
    onOpenSleepNight: ((Long) -> Unit)? = null,
    onOpenRecoveryDetail: ((Long) -> Unit)? = null,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)? = null,
    onPreviousDoses: ((String) -> Unit)? = null,
    onOpenDoseDetail: ((String, Long) -> Unit)? = null,
    onOpenStack: ((String) -> Unit)? = null,
    onOpenTrendsOverlay: ((String) -> Unit)? = null,
) {
    val dates = BindModelClock()
    val detailKey = (state as? DoseDetailState.Content)?.snapshot?.dose?.id
        ?: (state as? DoseDetailState.Partial)?.dose?.id
        ?: (state as? DoseDetailState.Unavailable)?.doseId
        ?: "dose"
    var about by rememberSaveable(detailKey) { mutableStateOf(false) }
    BackHandler(enabled = about) { about = false }

    if (state is DoseDetailState.Content) {
        DosePage(
            state = state,
            zone = zone,
            about = about,
            setAbout = { about = it },
            onEvent = onEvent,
            writeState = writeState,
            pinnedEpochRequest = pinnedEpochRequest,
            onOpenWorkout = onOpenWorkout,
            onOpenSleepNight = onOpenSleepNight,
            onOpenRecoveryDetail = onOpenRecoveryDetail,
            onOpenMetricHistory = onOpenMetricHistory,
            onPreviousDoses = onPreviousDoses,
            onOpenDoseDetail = onOpenDoseDetail,
            onOpenStack = onOpenStack,
            onOpenTrendsOverlay = onOpenTrendsOverlay,
        )
        return
    }

    val title = when (state) {
        is DoseDetailState.Partial -> formatConsumerCompoundName(state.dose.compoundId, state.dose.compoundName)
        else -> "Dose"
    }
    GoosePageShell(
        title = title,
        onBack = { onEvent(DoseDetailEvent.Back) },
    ) {
        item(key = "dose_non_content", contentType = "status") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                DoseWriteStatus(writeState)
                when (state) {
                    DoseDetailState.Loading -> DoseDetailMessage("Loading dose activity…", loading = true)
                    DoseDetailState.Empty -> DoseDetailMessage("No doses logged.")
                    is DoseDetailState.Unavailable -> {
                        DoseDetailMessage("This dose entry is no longer available.")
                        if (onPreviousDoses != null) {
                            GooseRecordRow("Previous doses", onClick = { onPreviousDoses(state.doseId) })
                        }
                    }
                    DoseDetailState.Failed -> {
                        DoseDetailMessage("Couldn’t load dose details.")
                        GooseTextDoor("Retry", onClick = { onEvent(DoseDetailEvent.Retry) })
                    }
                    is DoseDetailState.Partial -> {
                        DoseDetailMessage(formatConsumerDoseTitle(state.dose, nonBreakingUnit = true))
                        DoseDetailMessage(dates.time(state.dose.takenAtEpochSec, zone))
                        if (state.dose.note.isNotBlank()) DoseDetailMessage(state.dose.note)
                        state.notes.forEach { note ->
                            DoseDetailMessage(listOfNotNull(note.mood?.label, note.text.takeIf { it.isNotBlank() }).joinToString(" · "))
                        }
                        if (onPreviousDoses != null) GooseRecordRow("Previous doses", onClick = { onPreviousDoses(state.dose.id) })
                        DoseDetailMessage(state.unavailableContext)
                        GooseTextDoor("Retry", onClick = { onEvent(DoseDetailEvent.Retry) })
                    }
                    is DoseDetailState.Content -> Unit
                }
            }
        }
    }
}

@Composable
private fun DosePage(
    state: DoseDetailState.Content,
    zone: ZoneId,
    about: Boolean,
    setAbout: (Boolean) -> Unit,
    onEvent: (DoseDetailEvent) -> Unit,
    writeState: DoseWriteState,
    pinnedEpochRequest: Long?,
    onOpenWorkout: ((WorkoutRow) -> Unit)?,
    onOpenSleepNight: ((Long) -> Unit)?,
    onOpenRecoveryDetail: ((Long) -> Unit)?,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)?,
    onPreviousDoses: ((String) -> Unit)?,
    onOpenDoseDetail: ((String, Long) -> Unit)?,
    onOpenStack: ((String) -> Unit)?,
    onOpenTrendsOverlay: ((String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val detail = state.snapshot
    val waterfall = remember(detail, zone, state.measuredSleepHrSeries, state.rhrNadirEpochSec) {
        GoosePkVerticalWaterfallMath.buildDoseDetailModel(
            detail, zone, state.measuredSleepHrSeries, state.rhrNadirEpochSec,
            targetHeightDp = 212f, // the Substances viewport, so the last callout stays inside the major's plot slot
            minDpPerHour = 5f,
        )
    }
    val holder = remember(detail.dose.id) { GooseWaterfallStateHolder() }
    var heroPinnedEpoch by rememberSaveable(detail.dose.id) { mutableStateOf<Long?>(null) }
    val listState = rememberLazyListState()
    var week by rememberSaveable(detail.dose.id) { mutableStateOf(false) }

    LaunchedEffect(pinnedEpochRequest) {
        if (pinnedEpochRequest != null) {
            setAbout(false)
            week = false
            heroPinnedEpoch = pinnedEpochRequest
        }
    }
    LaunchedEffect(heroPinnedEpoch, about) { listState.scrollToItem(0) }
    val doseDay = Instant.ofEpochSecond(detail.dose.takenAtEpochSec).atZone(zone).toLocalDate()
    val clearanceFieldSeries = remember(detail, tokens) { buildSevenDayClearanceFieldSeries(detail, tokens) }
    val clearanceNowEpoch = remember(detail.dose.id) { Instant.now().epochSecond }
    val clearanceSummaryLine = remember(detail, clearanceFieldSeries, clearanceNowEpoch) {
        formatSevenDayClearanceSummary(detail, clearanceFieldSeries, clearanceNowEpoch)
    }

    GoosePageShell(
        title = if (about) "About this compound" else formatConsumerCompoundName(detail.compound.id, detail.dose.compoundName),
        subtitle = if (about) formatConsumerCompoundName(detail.compound.id, detail.dose.compoundName) else formatDayLabel(doseDay),
        onBack = { if (about) setAbout(false) else onEvent(DoseDetailEvent.Back) },
        listState = listState,
        trailing = if (about) null else ({
            IconButton(onClick = { onEvent(DoseDetailEvent.Edit) }) {
                Icon(Icons.Rounded.Edit, contentDescription = "Edit dose", tint = tokens.contentSecondary)
            }
        }),
        major = if (about) null else ({
            DoseHeroMajor(
                snapshot = detail,
                waterfall = waterfall,
                holder = holder,
                zone = zone,
                clearanceFieldSeries = clearanceFieldSeries,
                clearanceSummaryLine = clearanceSummaryLine,
                clearanceNowEpoch = clearanceNowEpoch,
                pinnedEpochRequest = heroPinnedEpoch,
                week = week,
                onWeek = { week = it },
                onPinnedEpochConsumed = {
                    heroPinnedEpoch = null
                    onEvent(DoseDetailEvent.PinConsumed)
                },
            )
        }),
    ) {
        item(key = "dose_status", contentType = "status") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                DoseWriteStatus(writeState)
                if (state.stale) DoseDetailMessage("Showing the last loaded dose.")
            }
        }
        if (about) {
            item(key = "dose_about_${detail.compound.id}", contentType = "dose_about") {
                DoseAboutCompoundBlock(detail, waterfall)
            }
            return@GoosePageShell
        }

        if (clearanceFieldSeries != null) {
            item(key = "dose_clearance_${detail.dose.id}", contentType = "dose_clearance") {
                val dates = BindModelClock()
                val focus = remember(clearanceFieldSeries.windowStartEpochSec) { mutableStateOf(FieldFocusState()) }
                val spanSec = (clearanceFieldSeries.windowEndEpochSec - clearanceFieldSeries.windowStartEpochSec).coerceAtLeast(1L).toFloat()
                val nowFraction = clearanceNowEpoch
                    .takeIf { it in clearanceFieldSeries.windowStartEpochSec..clearanceFieldSeries.windowEndEpochSec }
                    ?.let { ((it - clearanceFieldSeries.windowStartEpochSec) / spanSec).coerceIn(0f, 1f) }
                    ?: -1f
                val clearanceTitle = formatClearanceSectionTitle(detail)

                GooseSection(title = clearanceTitle) {
                    ClearanceFieldAxesCaption(
                        snapshot = detail,
                        series = clearanceFieldSeries,
                        zone = zone,
                        dates = dates,
                        yScale = formatClearanceYAxisScale(detail, clearanceFieldSeries),
                    ) {
                        SpectralField(
                            series = clearanceFieldSeries,
                            focus = focus,
                            nowFraction = nowFraction,
                            bedtimeFraction = -1f,
                            showTimeTicks = false,
                            modifier = Modifier.fillMaxWidth().height(GoosePlotHeight.Compact.dp),
                            onFocusChange = { focus.value = it },
                        )
                    }
                    if (clearanceSummaryLine != null) {
                        Spacer(Modifier.height(GooseSpacing.S8))
                        Text(
                            text = clearanceSummaryLine,
                            style = GooseType.Caption,
                            color = tokens.contentSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        detail.dose.stack?.let { stack ->
            if (onOpenStack != null) item(key = "logged_stack", contentType = "stack") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    GooseRecordRow(title = stack.recipe.name, subtitle = "Logged together", trailingText = "v${stack.version}", onClick = { onOpenStack(stack.id) })
                }
            }
        }
        item(key = "dose_during_${detail.dose.id}", contentType = "dose_during") {
            DoseDuringBlock(snapshot = detail, zone = zone, onOpenWorkout = onOpenWorkout)
        }
        item(key = "dose_night_${detail.dose.id}", contentType = "dose_night") {
            DoseThatNightBlock(
                snapshot = detail,
                usual = state.sevenDayBaseline,
                zone = zone,
                onOpenSleepNight = onOpenSleepNight,
                onOpenRecoveryDetail = onOpenRecoveryDetail,
                onOpenMetricHistory = onOpenMetricHistory,
                measuredSleepHrSeries = state.measuredSleepHrSeries,
                rhrNadirEpochSec = state.rhrNadirEpochSec,
            )
        }
        item(key = "dose_impact_${detail.dose.id}", contentType = "dose_impact") {
            DoseOvernightImpactBlock(detail, state.sevenDayBaseline, state.withoutOutcomes)
        }
        val otherOverlaps = state.overlapNotes.filter { n -> n.compoundIds.any { !it.equals(detail.compound.id, true) } }
        if (otherOverlaps.isNotEmpty()) item(key = "dose_overlap_${detail.dose.id}", contentType = "dose_overlap") {
            DoseOnBoardBlock(
                notes = otherOverlaps,
                zone = zone,
                thisCompoundId = detail.compound.id,
                doseWindowStartSec = detail.activeWindowStartEpochSec,
                doseWindowEndSec = detail.activeWindowEndEpochSec,
            )
        }
        item(key = "dose_similar_${detail.dose.id}", contentType = "dose_similar") {
            DoseEarlierDosesBlock(detail, state.sevenDayBaseline, zone, onOpenDoseDetail, onPreviousDoses?.let { open -> { open(detail.dose.id) } })
        }
        item(key = "dose_notes_${detail.dose.id}", contentType = "dose_notes") {
            DoseSessionNotesBlock(
                doseTakenAtEpochSec = detail.dose.takenAtEpochSec,
                notes = detail.sessionNotes,
                zone = zone,
                onAddNote = { onEvent(DoseDetailEvent.AddNote) },
                onTapNote = { onEvent(DoseDetailEvent.PinNote(it)) },
                onDeleteNote = { onEvent(DoseDetailEvent.DeleteNote(it)) },
            )
        }
        item(key = "dose_taken_${detail.dose.id}", contentType = "dose_taken") {
            DoseTakenBlock(snapshot = detail)
        }
        if (detail.dose.journalQuantity == null) item(key = "dose_about_door", contentType = "navigation") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow("About this compound", trailingText = formatHalfLifeSummary(detail.compound), onClick = { setAbout(true) })
            }
        }
        item(key = "dose_footer_${detail.dose.id}", contentType = "dose_footer") {
            DoseFooterActions(
                canSetPersonalOverride = detail.dose.journalQuantity == null && detail.compound.halfLifeHours != null && !detail.isLongActingWeekly,
                isPersonalOverride = detail.compound.isUserOverride,
                showTrendsButton = detail.isLongActingWeekly && onOpenTrendsOverlay != null,
                onSetPersonalOverride = { onEvent(DoseDetailEvent.Override) },
                onOpenTrendsOverlay = { onOpenTrendsOverlay?.invoke(detail.compound.id) },
                onDelete = { onEvent(DoseDetailEvent.RequestDelete) },
            )
        }
    }
}

@Composable
private fun DoseHeroMajor(
    snapshot: PkDoseActivityDetailSnapshot,
    waterfall: PkVerticalWaterfallModel,
    holder: GooseWaterfallStateHolder,
    zone: ZoneId,
    clearanceFieldSeries: PkFieldSeries?,
    clearanceSummaryLine: String?,
    clearanceNowEpoch: Long,
    pinnedEpochRequest: Long?,
    week: Boolean,
    onWeek: (Boolean) -> Unit,
    onPinnedEpochConsumed: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val dose = snapshot.dose
    val takenTimeText = dates.time(dose.takenAtEpochSec, zone)
    val weekSeries = remember(snapshot, zone, dates) { buildWeekSeries(snapshot, zone, dates.locale) }
    val weekFieldFocus = remember(dose.id) { mutableStateOf(FieldFocusState()) }
    val onset = formatSleepOnsetParts(snapshot, zone)
    val sourceLabel = if (snapshot.curve is PkCurveResult.NonKinetic) null else GooseSourceLabel.pkFooterLabel(snapshot.compound.provenance.sourceTier.name)
    val allOf = formatConsumerCompoundName(snapshot.compound.id, snapshot.compound.name).lowercase(dates.locale)
        .takeIf { onset != null && snapshot.curve is PkCurveResult.SystemicMassCurve }

    val hasWeekTab = (clearanceFieldSeries != null) || (weekSeries != null)

    GooseMajorInstrument(
        kicker = formatConsumerCurveHeader(snapshot.curve),
        value = dose.recordedQuantity() ?: "—",
        comparison = "Taken $takenTimeText",
        tabs = if (hasWeekTab) {
            { GooseUnderlineTabs(listOf(false to "That night", true to "Week"), week, onWeek) }
        } else null,
        plot = { plotModifier ->
            Column(plotModifier) {
                val fieldSeries: PkFieldSeries? = clearanceFieldSeries
                val fallbackWeekSeries: com.noop.ui.goose.GooseChartSeries? = weekSeries
                if (week && fieldSeries != null) {
                    val spanSec = (fieldSeries.windowEndEpochSec - fieldSeries.windowStartEpochSec)
                        .coerceAtLeast(1L).toFloat()
                    val nowFraction = clearanceNowEpoch
                        .takeIf { it in fieldSeries.windowStartEpochSec..fieldSeries.windowEndEpochSec }
                        ?.let { ((it - fieldSeries.windowStartEpochSec) / spanSec).coerceIn(0f, 1f) }
                        ?: -1f
                    ClearanceFieldAxesCaption(
                        snapshot = snapshot,
                        series = fieldSeries,
                        zone = zone,
                        dates = dates,
                        yScale = formatClearanceYAxisScale(snapshot, fieldSeries),
                    ) {
                        SpectralField(
                            series = fieldSeries,
                            focus = weekFieldFocus,
                            nowFraction = nowFraction,
                            bedtimeFraction = -1f,
                            showTimeTicks = false,
                            modifier = Modifier.fillMaxWidth().height(GoosePlotHeight.Compact.dp),
                            onFocusChange = { weekFieldFocus.value = it },
                        )
                    }
                    if (clearanceSummaryLine != null) {
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Text(
                            text = clearanceSummaryLine,
                            style = GooseType.Caption,
                            color = tokens.contentSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else if (week && fallbackWeekSeries != null) {
                    GooseScrubbableChart(series = fallbackWeekSeries, plotHeight = GoosePlotHeight.Standard, showRangeStrip = false)
                } else {
                    GooseVerticalWaterfallChart(
                        model = waterfall,
                        zone = zone,
                        holder = holder,
                        pinnedEpochRequest = pinnedEpochRequest,
                        onPinnedEpochConsumed = onPinnedEpochConsumed,
                        showModelLegend = false,
                        showRestLine = onset == null,
                    )
                }
                if (snapshot.curve is PkCurveResult.SaturationTimeline && !dose.doseUnknown) {
                    val curve = snapshot.curve
                    GooseKeyValueRow("Estimated saturation", "${curve.currentSaturationPct.roundToInt()}%", delta = "~${curve.estimatedWashoutDays}d washout", showRule = false)
                    GooseProportionTrack(shares = listOf(GooseProportionShare((curve.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f), tokens.signalLabActive)))
                }
            }
        },
        readout = onset?.let {
            {
                val rawOnsetKey = formatOnsetRowKey(snapshot.thatNight)
                val scopedOnsetKey = if (allOf != null) {
                    "All $allOf ${rawOnsetKey.replaceFirstChar { ch -> ch.lowercase(dates.locale) }}"
                } else {
                    rawOnsetKey
                }
                GooseKeyValueRow(
                    key = scopedOnsetKey,
                    keyMaxLines = 2,
                    value = it.first,
                    delta = it.second,
                    valueColor = if (snapshot.curve is PkCurveResult.EthanolBacCurve) tokens.signalWarning else tokens.contentPrimary,
                    showRule = false,
                )
            }
        },
        source = sourceLabel,
        modifier = Modifier.testTag(DOSE_MAJOR_TAG),
    )
}

private const val MIN_CLEARANCE_HOURS: Long = 8L
private const val MAX_CLEARANCE_HOURS: Long = 168L

/**
 * Chooses kinetic clearance window in hours from compound elimination (`EthanolBacCurve` clearance
 * or `ceil(5 * halfLifeHours)`), adding a readable margin and rounding cleanly so short-acting
 * compounds stay tight while weekly depots still fill up to 7 days (`168h`).
 */
internal fun resolveClearanceHorizonHours(snapshot: PkDoseActivityDetailSnapshot): Long {
    val curve = snapshot.curve
    if (curve is PkCurveResult.EthanolBacCurve) {
        val takenAt = snapshot.dose.takenAtEpochSec
        val clearedEpoch = curve.clearedBySlowEpochSec
            ?: curve.clearedByEpochSec
            ?: curve.zeroOrderClearedByEpochSec
            ?: curve.michaelisMentenClearedByEpochSec
            ?: curve.points.lastOrNull { maxOf(it.zeroOrderGdL, it.michaelisMentenGdL) > 0.0 }?.epochSec
        val rawHours = clearedEpoch
            ?.let { ((it - takenAt).coerceAtLeast(3_600L) + 3_599L) / 3_600L }
            ?: 10L
        return stepClearanceHours(rawHours + 2L).coerceIn(MIN_CLEARANCE_HOURS, MAX_CLEARANCE_HOURS)
    }
    val hl = (snapshot.dose.overrideHalfLifeHours ?: snapshot.compound.halfLifeHours)
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?: return MAX_CLEARANCE_HOURS
    val rawFiveHalfLives = ceil(5.0 * hl).toLong()
    val withMargin = if (rawFiveHalfLives < 24L) rawFiveHalfLives + 2L else rawFiveHalfLives
    return stepClearanceHours(withMargin).coerceIn(MIN_CLEARANCE_HOURS, MAX_CLEARANCE_HOURS)
}

private fun stepClearanceHours(hours: Long): Long = when {
    hours < 24L -> ((hours + 3L) / 4L) * 4L
    else -> ((hours + 11L) / 12L) * 12L
}

internal fun formatClearanceSectionTitle(snapshot: PkDoseActivityDetailSnapshot): String {
    val hours = resolveClearanceHorizonHours(snapshot)
    return when {
        hours >= MAX_CLEARANCE_HOURS -> "7-day clearance"
        hours >= 48L && hours % 24L == 0L -> "${hours / 24L}-day clearance"
        else -> "${hours}h clearance"
    }
}

internal fun formatClearanceYAxisScale(
    snapshot: PkDoseActivityDetailSnapshot,
    series: PkFieldSeries,
): String {
    val channel = series.channels.firstOrNull() ?: return ""
    val peakCanon = channel.rawCanonicalSamples.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    return when (val curve = snapshot.curve) {
        is PkCurveResult.EthanolBacCurve ->
            if (peakCanon > 0.0) "0 – ${formatBac2Dec(peakCanon)} g/dL" else "g/dL"
        is PkCurveResult.SystemicMassCurve -> {
            if (peakCanon <= 0.0) return channel.displayUnitLabel
            val dispUnit = resolvePreferredDisplayUnit(curve.displayUnit, peakCanon)
            val inUnit = peakCanon / dispUnit.toCanonicalFactor
            val peakLabel = formatCompactDecimal(inUnit, 1)
            "0 – $peakLabel ${dispUnit.symbol}"
        }
        else -> channel.displayUnitLabel
    }
}

@Composable
private fun ClearanceFieldAxesCaption(
    snapshot: PkDoseActivityDetailSnapshot,
    series: PkFieldSeries,
    zone: ZoneId,
    dates: GooseDateFormats,
    yScale: String,
    field: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val start = series.windowStartEpochSec
    val end = series.windowEndEpochSec
    val mid = start + (end - start) / 2L
    val horizonHours = resolveClearanceHorizonHours(snapshot)
    fun tickLabel(epochSec: Long): String = if (horizonHours > 48L) {
        dates.dayMonth(Instant.ofEpochSecond(epochSec).atZone(zone).toLocalDate())
    } else {
        dates.time(epochSec, zone)
    }

    if (yScale.isNotBlank()) {
        Text(
            text = yScale,
            style = GooseType.Coordinate,
            color = tokens.contentTertiary,
            maxLines = 1,
        )
        Spacer(Modifier.height(GooseSpacing.S4))
    }
    field()
    Spacer(Modifier.height(GooseSpacing.S4))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = tickLabel(start), style = GooseType.Coordinate, color = tokens.contentTertiary, maxLines = 1)
        Text(text = tickLabel(mid), style = GooseType.Coordinate, color = tokens.contentTertiary, maxLines = 1)
        Text(text = tickLabel(end), style = GooseType.Coordinate, color = tokens.contentTertiary, maxLines = 1)
    }
}

/**
 * Evaluates the half-life-tailored kinetic clearance curve over `[takenAt, takenAt + horizon]` via
 * [PkFieldBuilder.buildDayWindowSeries] using [GooseCompoundColors.forCompound].
 */
internal fun buildSevenDayClearanceFieldSeries(
    snapshot: PkDoseActivityDetailSnapshot,
    tokens: GooseTokens,
): PkFieldSeries? {
    if (snapshot.curve !is PkCurveResult.SystemicMassCurve && snapshot.curve !is PkCurveResult.EthanolBacCurve) {
        return null
    }
    if (snapshot.dose.doseUnknown) return null

    val takenAt = snapshot.dose.takenAtEpochSec
    val horizonSec = resolveClearanceHorizonHours(snapshot) * 3_600L
    val windowEnd = takenAt + horizonSec
    val dayCount = ((horizonSec + 86_399L) / 86_400L).toInt().coerceAtLeast(1)
    val input = snapshot.dose.toPkDoseInput()
    val dayChannels = (0 until dayCount).map { dayOffset ->
        val daySeries = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = takenAt + dayOffset * 86_400L,
            doses = listOf(input),
            mealEpochsSec = snapshot.mealEpochsSec,
            historyDoses = listOf(input),
            tokens = tokens,
        )
        daySeries.channels.firstOrNull { it.compoundId == snapshot.compound.id }
            ?: daySeries.channels.firstOrNull()
    }
    val anchor = dayChannels.firstOrNull { it != null } ?: return null

    val sampleEpochsSec = LongArray(FIELD_SAMPLE_COUNT) { idx ->
        takenAt + (idx.toLong() * horizonSec) / (FIELD_SAMPLE_COUNT - 1)
    }
    val normSamples = FloatArray(FIELD_SAMPLE_COUNT)
    val rawSamples = DoubleArray(FIELD_SAMPLE_COUNT)
    for (i in 0 until FIELD_SAMPLE_COUNT) {
        val epoch = sampleEpochsSec[i]
        val elapsed = (epoch - takenAt).coerceIn(0L, horizonSec)
        val dayIdx = ((elapsed / 86_400L).toInt()).coerceIn(0, dayCount - 1)
        val ch = dayChannels[dayIdx] ?: continue
        val dayStart = takenAt + dayIdx * 86_400L
        val pos = ((epoch - dayStart).toDouble() / 86_400.0).coerceIn(0.0, 1.0) * (FIELD_SAMPLE_COUNT - 1)
        val lo = pos.toInt().coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val hi = (lo + 1).coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val frac = (pos - lo).toFloat()
        normSamples[i] = ch.samples[lo] + frac * (ch.samples[hi] - ch.samples[lo])
        rawSamples[i] = ch.rawCanonicalSamples[lo] + frac * (ch.rawCanonicalSamples[hi] - ch.rawCanonicalSamples[lo])
    }

    val compoundColor = GooseCompoundColors.forCompound(snapshot.compound.id, tokens)
    val channel = PkFieldChannel(
        compoundId = snapshot.compound.id,
        label = anchor.label,
        color = compoundColor,
        causticPhase = anchor.causticPhase,
        weight = 1.0f,
        peakInHistoryCanonical = anchor.peakInHistoryCanonical,
        displayUnitLabel = anchor.displayUnitLabel,
        samples = normSamples,
        ghostSamples = FloatArray(FIELD_SAMPLE_COUNT),
        rawCanonicalSamples = rawSamples,
        rawGhostCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
    )

    val milestones = buildList {
        add(
            PkFieldMilestone(
                id = "dose_${snapshot.dose.id}",
                kind = PkMilestoneKind.DOSE,
                epochSec = takenAt,
                xFraction = 0f,
                label = anchor.label,
                detail = snapshot.dose.recordedQuantity(),
                color = compoundColor,
            ),
        )
        snapshot.thatNight.sleepStartEpochSec?.takeIf { it in takenAt..windowEnd }?.let { sleepSec ->
            add(
                PkFieldMilestone(
                    id = "bedtime_$sleepSec",
                    kind = PkMilestoneKind.BEDTIME,
                    epochSec = sleepSec,
                    xFraction = ((sleepSec - takenAt).toFloat() / horizonSec.toFloat()).coerceIn(0f, 1f),
                    label = "Sleep onset",
                    color = tokens.lineBedtime,
                ),
            )
        }
    }
    val jewels = listOf(
        PkFieldDoseJewel(
            id = "jewel_${snapshot.dose.id}",
            compoundId = snapshot.compound.id,
            epochSec = takenAt,
            xFraction = 0f,
            yNormalized = normSamples[0].coerceIn(0f, 1f),
            label = snapshot.dose.recordedQuantity() ?: anchor.label,
            color = compoundColor,
        ),
    )

    return PkFieldSeries(
        windowStartEpochSec = takenAt,
        windowEndEpochSec = windowEnd,
        sampleEpochsSec = sampleEpochsSec,
        channels = listOf(channel),
        milestones = milestones,
        jewels = jewels,
        ambientColor = compoundColor,
    )
}

/**
 * Formats an honest scope-labeled clearance summary without silently clamping `nowEpochSec`:
 * - Before [PkFieldSeries.windowStartEpochSec]: `"Scheduled · not taken yet"`
 * - Past [PkFieldSeries.windowEndEpochSec] or negligible residual: `"This dose cleared"`
 * - Active in window: `"This dose now: ≈ X mg est. · half-life ≈ Y"`
 */
internal fun formatSevenDayClearanceSummary(
    snapshot: PkDoseActivityDetailSnapshot,
    series: PkFieldSeries?,
    nowEpochSec: Long,
): String? {
    if (series == null || snapshot.dose.doseUnknown) return null
    val channel = series.channels.firstOrNull() ?: return null
    val hl = snapshot.dose.overrideHalfLifeHours ?: snapshot.compound.halfLifeHours
    val halfLifePart = hl?.takeIf { it.isFinite() && it > 0.0 }?.let { "half-life ≈ ${formatCompactHours(it)}" }

    if (nowEpochSec < series.windowStartEpochSec) {
        return listOfNotNull("Scheduled · not taken yet", halfLifePart).joinToString(" · ")
    }
    if (nowEpochSec > series.windowEndEpochSec) {
        return listOfNotNull("This dose cleared", halfLifePart).joinToString(" · ")
    }

    val span = (series.windowEndEpochSec - series.windowStartEpochSec).coerceAtLeast(1L).toDouble()
    val fIdx = ((nowEpochSec - series.windowStartEpochSec) / span).coerceIn(0.0, 1.0) * (FIELD_SAMPLE_COUNT - 1)
    val lo = fIdx.toInt().coerceIn(0, FIELD_SAMPLE_COUNT - 1)
    val hi = (lo + 1).coerceIn(0, FIELD_SAMPLE_COUNT - 1)
    val frac = fIdx - lo
    val rawNow = channel.rawCanonicalSamples[lo] + frac * (channel.rawCanonicalSamples[hi] - channel.rawCanonicalSamples[lo])

    val onBoardText = when (val curve = snapshot.curve) {
        is PkCurveResult.EthanolBacCurve -> {
            if (rawNow < 0.005) "This dose cleared (< 0.01 g/dL)"
            else "This dose now: ≈ ${formatBac2Dec(rawNow)} g/dL est."
        }
        is PkCurveResult.SystemicMassCurve -> {
            val dispUnit = resolvePreferredDisplayUnit(curve.displayUnit, rawNow.coerceAtLeast(0.0))
            val inUnit = rawNow.coerceAtLeast(0.0) / dispUnit.toCanonicalFactor
            if (inUnit < 0.1) {
                "This dose cleared (< 0.1 ${dispUnit.symbol})"
            } else {
                val rounded = GooseGlossary.formatRoundedEstimate(inUnit, dispUnit.symbol)
                val cleaned = rounded.removePrefix("≈").removeSuffix(" est.").trim()
                "This dose now: ≈ $cleaned est."
            }
        }
        else -> return null
    }
    return listOfNotNull(onBoardText, halfLifePart).joinToString(" · ")
}

@Composable
internal fun DoseDetailMessage(text: String, loading: Boolean = false) {
    val tokens = GooseTheme.tokens
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
        Text(
            text = text,
            style = if (loading) GooseType.Caption.copy(color = tokens.contentTertiary) else GooseType.Body.copy(color = tokens.contentSecondary),
        )
    }
}
