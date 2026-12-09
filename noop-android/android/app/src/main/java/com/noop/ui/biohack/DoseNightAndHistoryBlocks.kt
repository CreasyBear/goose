package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.pk.PkOverlapNote
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.formatDayLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun DoseDuringBlock(
    snapshot: PkDoseActivityDetailSnapshot,
    zone: ZoneId,
    onOpenWorkout: ((WorkoutRow) -> Unit)?,
) {
    val hasTelemetry = snapshot.activeWorkouts.isNotEmpty() || snapshot.activeWindowMeanHrBpm != null || snapshot.daytimeStressMean != null
    if (!hasTelemetry) return
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    var showAll by rememberSaveable(snapshot.activeWorkouts.firstOrNull()?.startEpochSec) { mutableStateOf(false) }
    val windowDoor = formatDoseWindow(snapshot.activeWindowStartEpochSec, snapshot.activeWindowEndEpochSec) { dates.time(it, zone) }
    GooseSection(
        title = "During this dose",
        trailingDoor = windowDoor,
    ) {
        (if (showAll) snapshot.activeWorkouts else snapshot.activeWorkouts.take(2)).forEach { w ->
            val timeSpan = dates.time(w.startEpochSec, zone) + "–" + dates.time(w.endEpochSec, zone)
            val open = w.record?.let { row -> onOpenWorkout?.let { action -> { action(row) } } }
            GooseRecordRow(
                title = w.sport,
                subtitle = listOfNotNull(timeSpan, w.avgHr?.let { "$it bpm" }).joinToString(" · "),
                trailingText = formatPkWorkoutBorgStrain(w.strain),
                leadingDotColor = tokens.signalStrain,
                onClick = open,
                showChevron = open != null,
            )
        }
        if (snapshot.activeWorkouts.size > 2) {
            GooseRecordRow(
                title = if (showAll) "Show fewer" else "All workouts",
                trailingText = if (showAll) null else "${snapshot.activeWorkouts.size}",
                showChevron = false,
                onClick = { showAll = !showAll },
            )
        }
        snapshot.activeWindowMeanHrBpm?.let { GooseKeyValueRow("Window avg HR", "${it.roundToInt()} bpm") }
        snapshot.activeWindowPeakHrBpm?.let { GooseKeyValueRow("Window peak HR", "${it.roundToInt()} bpm") }
        snapshot.daytimeStressMean?.let { GooseKeyValueRow("Window stress", String.format(Locale.US, "%.1f", it), showRule = false) }
    }
}

@Composable
internal fun DoseThatNightBlock(
    snapshot: PkDoseActivityDetailSnapshot,
    usual: PkSevenDayUsualBaseline,
    zone: ZoneId,
    onOpenSleepNight: ((Long) -> Unit)?,
    onOpenRecoveryDetail: ((Long) -> Unit)?,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)?,
    measuredSleepHrSeries: List<Pair<Long, Double>> = emptyList(),
    rhrNadirEpochSec: Long? = null,
) {
    val night = snapshot.thatNight
    val measuredWindow = night.onsetSource == DoseNightOnsetSource.MEASURED && night.sleepStartEpochSec != null && night.sleepEndEpochSec != null
    if (isDoseNightPending(night) && night.contextTags.isEmpty() && !measuredWindow) return
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val wakeDate = doseNightWakeDate(snapshot, zone)
    val wakeEpochDay = wakeDate.toEpochDay()
    val lowestHrSummary = remember(measuredSleepHrSeries, rhrNadirEpochSec, night, zone) {
        resolveNocturnalLowestHrSummary(
            measuredSleepHrSeries = measuredSleepHrSeries,
            rhrNadirEpochSec = rhrNadirEpochSec,
            night = night,
            formatTime = { epoch -> dates.time(epoch, zone) },
        )
    }

    GooseSection(title = "That night") {
        Text(formatNightEndingLabel(wakeDate), style = GooseType.Body.copy(color = tokens.contentPrimary))
        if (night.sleepStartEpochSec != null && night.sleepEndEpochSec != null && night.onsetSource == DoseNightOnsetSource.MEASURED) {
            val sleepWindow = dates.time(night.sleepStartEpochSec, zone) + "–" + dates.time(night.sleepEndEpochSec, zone)
            Text(
                "Asleep $sleepWindow",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
        Spacer(Modifier.height(GooseSpacing.S8))
        if (night.contextTags.isNotEmpty()) {
            GooseRecordRow(
                title = "Also that day",
                subtitle = night.contextTags.joinToString(" · ") { PkDayContextTag.displayLabel(it) },
                subtitleMaxLines = 3,
                showChevron = false,
            )
        }
        if (isDoseNightPending(night)) {
            Text("Night pending", style = GooseType.Caption.copy(color = tokens.contentTertiary))
            return@GooseSection
        }
        lowestHrSummary?.let { summary ->
            GooseKeyValueRow(
                key = "Overnight lowest HR",
                value = summary,
                showChevron = false,
            )
        }

        val sleepVal = buildString {
            night.asleepMinutes?.let {
                val total = it.roundToInt().coerceAtLeast(0)
                append(if (total >= 60) "${total / 60}h ${total % 60}m" else "${total}m")
            } ?: append("—")
            val dStr = night.deepMinutes?.let { "${it.roundToInt()}m" }
            val rStr = night.remMinutes?.let { "${it.roundToInt()}m" }
            if (dStr != null || rStr != null) append(" · ${dStr ?: "—"} / ${rStr ?: "—"}")
        }
        GooseKeyValueRow(
            key = "SLEEP · DEEP/REM",
            value = sleepVal,
            delta = night.sleepPerfPct?.let { "${it.roundToInt()}%" },
            showChevron = onOpenSleepNight != null,
            onClick = onOpenSleepNight?.let { open -> { open(wakeEpochDay) } },
        )
        val rhrVal = buildString {
            night.restingHrBpm?.let { append("${it.roundToInt()} bpm") } ?: append("—")
            night.rhrNadirOffsetHours?.let { append(" · +${String.format(Locale.US, "%.1f", it)}h") }
            usual.restingHrBpm?.let { append(" · usual ${it.roundToInt()}") }
        }
        GooseKeyValueRow(
            key = "Overnight RHR · lowest",
            value = rhrVal,
            showChevron = onOpenMetricHistory != null,
            onClick = onOpenMetricHistory?.let { open -> { open(GooseMetricKey.RestingHr, wakeEpochDay) } },
        )
        val hrvVal = buildString {
            night.hrvMs?.let { append("${it.roundToInt()} ms") } ?: append("—")
            usual.hrvMs?.let { append(" · usual ${it.roundToInt()}") }
        }
        GooseKeyValueRow(
            key = "OVERNIGHT HRV",
            value = hrvVal,
            showChevron = onOpenMetricHistory != null,
            onClick = onOpenMetricHistory?.let { open -> { open(GooseMetricKey.Hrv, wakeEpochDay) } },
        )
        val recVal = buildString {
            night.recoveryPct?.let { append("${it.roundToInt()}%") } ?: append("—")
            usual.recoveryPct?.let { append(" · usual ${it.roundToInt()}%") }
        }
        GooseKeyValueRow(
            key = GooseGlossary.RECOVERY,
            value = recVal,
            valueColor = night.recoveryPct?.let { tokens.forRecovery(it) } ?: tokens.contentPrimary,
            showChevron = onOpenRecoveryDetail != null,
            showRule = false,
            onClick = onOpenRecoveryDetail?.let { open -> { open(wakeEpochDay) } },
        )
    }
}

@Composable
internal fun DoseEarlierDosesBlock(
    snapshot: PkDoseActivityDetailSnapshot,
    sevenDayBaseline: PkSevenDayUsualBaseline,
    zone: ZoneId,
    onOpenDoseDetail: ((String, Long) -> Unit)?,
    onPreviousDoses: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val matches = snapshot.similarDays.take(2)
    val (cleanMatches, confoundedMatches) = remember(matches) { partitionSimilarDaysCleanFirst(matches) }

    GooseSection(title = "Earlier doses") {
        val usualLines = remember(sevenDayBaseline) { formatSevenDayUsualLines(sevenDayBaseline) }
        if (usualLines.isNotEmpty()) {
            GooseRecordRow(
                title = "7-day usual",
                subtitle = usualLines.joinToString("\n"),
                subtitleMaxLines = 3,
                showChevron = false,
            )
        }
        if (matches.isEmpty()) {
            Text(
                text = "No earlier days",
                style = GooseType.Body.copy(color = tokens.contentSecondary),
                modifier = Modifier.padding(vertical = GooseSpacing.S8),
            )
        }
        val rows = cleanMatches.map { it to false } + confoundedMatches.map { it to true }
        rows.take(1).forEach { (match, dimmed) ->
            val matchDate = try {
                LocalDate.parse(match.outcome.dayIso)
            } catch (_: Throwable) {
                Instant.ofEpochSecond(match.referenceDose.takenAtEpochSec).atZone(zone).toLocalDate()
            }
            val refHm = dates.time(match.referenceDose.takenAtEpochSec, zone)
            val label = "${formatDayLabel(matchDate)} · $refHm"
            val context = match.outcome.confounders.takeIf { it.isNotEmpty() }?.joinToString(" · ") { PkDayContextTag.displayLabel(it) }
            val gaugePos = computeBaselineDotPosition(match.outcome.deepMinutes, sevenDayBaseline.deepMinutes, halfSpan = 40.0)
                ?: computeBaselineDotPosition(match.outcome.recoveryPct, sevenDayBaseline.recoveryPct, halfSpan = 30.0)
            val dotColor = (match.outcome.recoveryPct?.let { tokens.forRecovery(it) } ?: GooseCompoundColors.forCompound(snapshot.compound.id, tokens))
                .copy(alpha = if (dimmed) 0.55f else 1f)
            GooseRecordRow(
                title = label,
                subtitle = listOfNotNull(match.referenceDose.recordedQuantity(), context?.let { "also $it" }).joinToString(" · ").ifEmpty { null },
                subtitleMaxLines = 2,
                trailingText = match.outcome.recoveryPct?.let { "${it.roundToInt()}%" } ?: "—",
                onClick = onOpenDoseDetail?.let { open -> { open(match.referenceDose.id, matchDate.toEpochDay()) } },
                showChevron = onOpenDoseDetail != null,
                belowContent = gaugePos?.let { pos ->
                    { GooseProportionTrack(shares = listOf(GooseProportionShare(0f, Color.Transparent)), marker = pos, markerColor = dotColor) }
                },
            )
            GooseStatStrip(
                listOf(
                    GooseStatCell("Deep", match.outcome.deepMinutes?.let { "${it.roundToInt()}m" } ?: "—"),
                    GooseStatCell(GooseGlossary.RESTING_HR_SHORT, match.outcome.restingHrBpm?.let { "${it.roundToInt()} bpm" } ?: "—"),
                    GooseStatCell(GooseGlossary.HRV_SHORT, match.outcome.hrvMs?.let { "${it.roundToInt()} ms" } ?: "—"),
                ),
                showTopRule = false,
            )
        }
        if (onPreviousDoses != null) {
            GooseRecordRow(
                title = "Similar earlier doses",
                trailingText = if (snapshot.similarDays.isEmpty()) "none" else "${snapshot.similarDays.size}",
                onClick = onPreviousDoses,
            )
        }
    }
}

@Composable
internal fun DoseSessionNotesBlock(
    doseTakenAtEpochSec: Long,
    notes: List<DoseSessionNote>,
    zone: ZoneId,
    onAddNote: () -> Unit,
    onTapNote: (DoseSessionNote) -> Unit,
    onDeleteNote: (String) -> Unit,
) {
    val dates = BindModelClock()
    if (notes.isEmpty()) {
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(title = "Notes · 0", trailingText = "+ Note", onClick = onAddNote)
        }
        return
    }
    GooseSection(title = "Session notes", trailingDoor = "+ Note", onTrailingClick = onAddNote) {
        val sorted = remember(notes) { notes.sortedBy { it.recordedAtEpochSec } }
        WeekEntryPage(sorted, doseTakenAtEpochSec, "Notes").forEach { note ->
            val noteHm = dates.time(note.recordedAtEpochSec, zone)
            val relLabel = formatRelativeOffsetLabel(doseTakenAtEpochSec, note.recordedAtEpochSec)
            val time = "$noteHm · $relLabel"
            val facts = listOfNotNull(note.mood?.label, note.intensity?.let { "$it/5" }, note.text.takeIf(String::isNotBlank))
            Row(verticalAlignment = Alignment.CenterVertically) {
                GooseRecordRow(
                    title = time,
                    subtitle = facts.joinToString(" · "),
                    subtitleMaxLines = 3,
                    onClick = { onTapNote(note) },
                    showChevron = false,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onDeleteNote(note.id) }) {
                    Icon(Icons.Rounded.Close, contentDescription = "Delete note", tint = GooseTheme.tokens.contentSecondary)
                }
            }
        }
    }
}

@Composable
internal fun DoseOnBoardBlock(
    notes: List<PkOverlapNote>,
    zone: ZoneId,
    thisCompoundId: String,
    doseWindowStartSec: Long? = null,
    doseWindowEndSec: Long? = null,
) {
    val dates = BindModelClock()
    var open by rememberSaveable { mutableStateOf(false) }
    val shown = if (open) notes else notes.take(1)
    GooseSection(title = "Also on board") {
        shown.forEach { note ->
            val rawStart = note.overlapStartEpochSec
            val rawEnd = note.overlapEndEpochSec
            val (effStart, effEnd) = if (
                doseWindowStartSec != null && doseWindowEndSec != null &&
                doseWindowEndSec > doseWindowStartSec &&
                rawEnd > doseWindowStartSec && rawStart < doseWindowEndSec
            ) {
                maxOf(rawStart, doseWindowStartSec) to minOf(rawEnd, doseWindowEndSec)
            } else {
                rawStart to rawEnd
            }
            val overlapWindow = dates.time(effStart, zone) + "–" + dates.time(effEnd, zone)
            GooseRecordRow(
                title = note.compoundIds.filterNot { it.equals(thisCompoundId, true) }.joinToString(" + ") { id ->
                    PkCompoundCatalog.findByIdOrAlias(id)?.let { formatConsumerCompoundName(it.id, it.name) } ?: id
                },
                trailingText = overlapWindow,
                showChevron = false,
            )
        }
        if (notes.size > 1 && !open) {
            GooseRecordRow(title = "${notes.size - 1} more", showChevron = false, onClick = { open = true })
        }
    }
}

@Composable
internal fun DoseFooterActions(
    canSetPersonalOverride: Boolean,
    isPersonalOverride: Boolean,
    showTrendsButton: Boolean,
    onSetPersonalOverride: () -> Unit,
    onOpenTrendsOverlay: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        if (showTrendsButton) {
            GooseGhostButton(text = "View 30d–90d Trend", onClick = onOpenTrendsOverlay, modifier = Modifier.weight(1f))
        } else if (canSetPersonalOverride) {
            GooseGhostButton(
                text = if (isPersonalOverride) "Edit personal half-life" else "Set personal half-life",
                onClick = onSetPersonalOverride,
                modifier = Modifier.weight(1f),
            )
        }
        GooseGhostButton(
            text = "Delete",
            onClick = onDelete,
            modifier = Modifier.weight(if (showTrendsButton || canSetPersonalOverride) 0.7f else 1f),
        )
    }
}

/**
 * Formats overnight lowest HR and lowest-RHR clock timing from [measuredSleepHrSeries] / [rhrNadirEpochSec],
 * mirroring workout HR summaries in [DoseDuringBlock].
 */
internal fun resolveNocturnalLowestHrSummary(
    measuredSleepHrSeries: List<Pair<Long, Double>>,
    rhrNadirEpochSec: Long?,
    night: PkDoseNightContext,
    formatTime: (Long) -> String,
): String? {
    val validHr = measuredSleepHrSeries.filter { it.second.isFinite() && it.second > 0.0 }
    val lowestPoint = validHr.minByOrNull { it.second }
    val lowestEpoch = rhrNadirEpochSec
        ?: night.rhrNadirOffsetHours?.takeIf { it.isFinite() && it > 0.0 }?.let { hrs ->
            night.sleepStartEpochSec?.plus((hrs * 3_600.0).toLong())
        }
        ?: lowestPoint?.first
    if (lowestPoint == null && lowestEpoch == null) return null

    val bpmText = lowestPoint?.let { "${it.second.roundToInt()} bpm" }
        ?: night.restingHrBpm?.takeIf { it.isFinite() }?.let { "${it.roundToInt()} bpm" }
    val timeText = lowestEpoch?.let(formatTime)
    val avgText = validHr.takeIf { it.size >= 2 }?.let { pts ->
        "avg ${pts.map { it.second }.average().roundToInt()}"
    }
    return listOfNotNull(bpmText, timeText, avgText).joinToString(" · ").ifEmpty { null }
}
