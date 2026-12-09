package com.noop.ui.today

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.biohack.PkPendingScheduleItem
import com.noop.data.WorkoutRow
import com.noop.ui.STARTER_JOURNAL_QUESTIONS
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.nutrition.FoodEnergySummaryLine
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.recovery.vitalsRangeSummary
import com.noop.ui.strain.sessionMinutes
import java.time.Instant
import java.time.ZoneId

private val DOSE_TITLE_AMOUNT = Regex("""^(.+) · (\d[\d.,]*\s?\S+)$""")

private fun itemCountWord(count: Int, noun: String): String =
    if (count == 1) "1 $noun" else "$count ${noun}s"

private sealed interface TodayActivity {
    val key: String
    val start: Long
    data class Sleep(val minutes: Double) : TodayActivity {
        override val key = "sleep"
        override val start = Long.MIN_VALUE
    }
    data class Workout(val row: WorkoutRow, override val key: String) : TodayActivity {
        override val start = row.startTs
    }
    data class Dose(val row: GoosePkActivityRowModel, val countOnDay: Int) : TodayActivity {
        override val key = "dose_${row.doseId}"
        override val start = row.takenAtEpochSec
    }
    data class Due(val item: PkPendingScheduleItem) : TodayActivity {
        override val key = "due_${item.slotKey}"
        override val start = item.scheduledEpochSec
    }
}

/** One time-ordered list: last night's sleep, workouts, logged doses and stacks, and doses still due today. */
internal fun LazyListScope.renderTodayDayActivities(
    isToday: Boolean,
    dayWorkouts: List<WorkoutRow>,
    todayPkActivities: List<GoosePkActivityRowModel>,
    pendingSchedules: List<PkPendingScheduleItem>,
    sleepMinutes: Double? = null,
    snapshotReady: Boolean = true,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenSleep: () -> Unit = {},
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenDose: (String) -> Unit,
    onConfirmScheduleItem: (PkPendingScheduleItem) -> Unit,
    onConfirmScheduleStack: (List<PkPendingScheduleItem>) -> Unit,
    onOpenStack: (String) -> Unit = {},
    onOpenDue: () -> Unit = {},
    onSkipScheduleItem: (PkPendingScheduleItem) -> Unit = {},
    loggedSlots: Set<String> = emptySet(),
) {
    val due = if (isToday) pendingSchedules.distinctBy { it.slotKey } else emptyList()
    if (sleepMinutes == null && dayWorkouts.isEmpty() && todayPkActivities.isEmpty() && due.isEmpty()) {
        if (!snapshotReady) return
        item(key = "empty_workouts", contentType = "empty_state") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                GooseEmptyState(
                    title = "No activities logged",
                    reason = null,
                    actionLabel = if (isToday) "START" else "Log",
                    onAction = if (isToday) onStartActivity else onAddPastActivity,
                )
                GooseHairlineDivider()
            }
        }
        return
    }
    val occurrences = mutableMapOf<String, Int>()
    val workouts = dayWorkouts.map { row ->
        val identity = "workout_${row.deviceId}_${row.source}_${row.sport}_${row.startTs}_${row.endTs}"
        val occurrence = occurrences.getOrDefault(identity, 0)
        occurrences[identity] = occurrence + 1
        TodayActivity.Workout(row, "${identity}_$occurrence")
    }
    val doses = todayPkActivities.sortedBy { it.doseId }.groupBy { it.stack?.id ?: it.doseId }
        .values.map { rows -> TodayActivity.Dose(rows.first(), rows.size) }
    val entries = listOfNotNull<TodayActivity>(sleepMinutes?.let { TodayActivity.Sleep(it) }) +
        (workouts + doses + due.map { TodayActivity.Due(it) }).sortedBy { it.start }

    items(entries, key = { it.key }, contentType = { "activity_row" }) { entry ->
        val dates = rememberGooseDateFormats()
        val zone = remember { ZoneId.systemDefault() }
        val nowEpochSec = remember(entry.key) { Instant.now().epochSecond }
        val tokens = GooseTheme.tokens
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            when (entry) {
                is TodayActivity.Sleep -> GooseRecordRow(
                    leadingDotColor = tokens.signalSleep,
                    title = "Overnight sleep",
                    trailingText = GooseLogic.formatDurationMinutes(entry.minutes),
                    onClick = onOpenSleep,
                )
                is TodayActivity.Workout -> {
                    val w = entry.row
                    val manual = GooseSourceLabel.workoutManualNoHrNote(w.avgHr != null || w.maxHr != null, w.strain)
                    val sub = listOfNotNull("${dates.time(w.startTs, zone)} – ${dates.time(w.endTs, zone)}", manual).joinToString(" · ")
                    GooseRecordRow(
                        leadingDotColor = tokens.signalStrain,
                        title = w.sport,
                        subtitle = sub,
                        subtitleMaxLines = 2,
                        trailingText = w.strain?.let { GooseLogic.formatStrain(it) } ?: GooseLogic.formatDurationMinutes(w.sessionMinutes()),
                        onClick = { onOpenWorkout(w) },
                    )
                }
                is TodayActivity.Dose -> {
                    val stack = entry.row.stack
                    val split = DOSE_TITLE_AMOUNT.matchEntire(entry.row.title)
                    val amount = split?.groupValues?.get(2)
                    val nameAndNote = (stack?.recipe?.name ?: split?.groupValues?.get(1) ?: entry.row.title).split(" · ", limit = 2)
                    GooseRecordRow(
                        title = nameAndNote[0],
                        subtitleMaxLines = 2,
                        subtitle = listOfNotNull(
                            nameAndNote.getOrNull(1),
                            dates.time(entry.start, zone) + (stack?.let { " · " + itemCountWord(it.memberIds.size, "member") } ?: ""),
                        ).joinToString(" · "),
                        leadingDotColor = GooseCompoundColors.forCompound(entry.row.compoundId, tokens),
                        trailingText = if (stack != null) itemCountWord(entry.countOnDay, "item") else amount ?: entry.row.anchoredTrailingValue,
                        onClick = { stack?.let { onOpenStack(it.id) } ?: onOpenDose(entry.row.doseId) },
                    )
                }
                is TodayActivity.Due -> if (entry.item.slotKey in loggedSlots) {
                    GooseRecordRow(
                        leadingDotColor = GooseCompoundColors.forCompound(entry.item.compoundId, tokens),
                        title = dueLabel(entry.item),
                        subtitle = dates.time(Instant.now().epochSecond, zone),
                        showChevron = false,
                    )
                } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        GooseRecordRow(
                            leadingDotColor = GooseCompoundColors.forCompound(entry.item.compoundId, tokens),
                            title = dueLabel(entry.item),
                            subtitle = formatTodayDueStatus(entry.item, nowEpochSec, dates.time(entry.start, zone), capitalize = true),
                            showChevron = false,
                            onClick = onOpenDue,
                        )
                    }
                    GooseTextDoor("Skip", { onSkipScheduleItem(entry.item) })
                    GooseTextDoor("Log", { onConfirmScheduleItem(entry.item) })
                }
            }
            GooseHairlineDivider()
        }
    }
    val stillDue = due.filter { it.slotKey !in loggedSlots }
    if (stillDue.size > 1) {
        item(key = "due_log_all", contentType = "hairline_row") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { GooseRecordRow(title = "All ${stillDue.size} due today", showChevron = false) }
                    GooseTextDoor("Log", { onConfirmScheduleStack(stillDue) })
                }
                GooseHairlineDivider()
            }
        }
    }
}

internal fun formatTodayHealthMonitorRow(
    model: GooseDeviationRadarMath.DeviationRadarUiModel,
): Pair<String, String> {
    val subtitle = vitalsRangeSummary(model)
    val inRangeCount = (model.measuredCount - model.shiftedCount).coerceAtLeast(0)
    val trailing = if (model.measuredCount == 0) "—" else "$inRangeCount/${model.measuredCount}"
    return subtitle to trailing
}

internal fun LazyListScope.renderTodayLogsAndChecks(
    matchedSnapshot: GooseTodaySnapshot?,
    foodEnergyLine: FoodEnergySummaryLine,
    vitalsModel: GooseDeviationRadarMath.DeviationRadarUiModel,
    stressValText: String,
    onOpenJournal: () -> Unit,
    onOpenFoodEnergy: () -> Unit,
    onOpenHealthMonitor: () -> Unit,
    onOpenStress: () -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    onOpenTimeline: (() -> Unit)? = null,
) {
    item(key = "logs_header", contentType = "section_header") {
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            Spacer(Modifier.height(GooseSpacing.S4))
            GooseSectionLabel(
                title = "Logs and checks",
                trailing = if (onOpenTimeline != null) "Day clock ›" else null,
                onTrailingClick = onOpenTimeline,
            )
            Spacer(Modifier.height(GooseSpacing.S4))
        }
    }
    item(key = "row_journal", contentType = "hairline_row") {
        val tokens = GooseTheme.tokens
        val totalCatalog = STARTER_JOURNAL_QUESTIONS.size
        val logged = matchedSnapshot?.journalCount ?: 0
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(
                title = "Daily Journal",
                subtitle = if (matchedSnapshot == null) null else if (logged > 0) "$logged of $totalCatalog logged" else "Behavior check-in",
                trailingText = if (matchedSnapshot == null) "—" else "$logged/$totalCatalog",
                trailingColor = if (matchedSnapshot == null || logged > 0) tokens.contentSecondary else tokens.contentPrimary,
                onClick = onOpenJournal,
            )
            GooseHairlineDivider()
        }
    }
    item(key = "row_food", contentType = "hairline_row") {
        val tokens = GooseTheme.tokens
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(
                title = "Food & Energy", subtitle = foodEnergyLine.subtitle,
                trailingText = if (matchedSnapshot == null) "—" else foodEnergyLine.trailing,
                trailingColor = if (matchedSnapshot != null && foodEnergyLine.emphasizeTrailing) tokens.contentPrimary else tokens.contentSecondary,
                onClick = onOpenFoodEnergy,
            )
            GooseHairlineDivider()
        }
    }
    item(key = "row_health", contentType = "hairline_row") {
        val tokens = GooseTheme.tokens
        val (subtitle, trailing) = formatTodayHealthMonitorRow(vitalsModel)
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(
                title = "Health Monitor",
                subtitle = subtitle,
                trailingText = trailing,
                trailingColor = if (vitalsModel.shiftedCount > 0 || vitalsModel.feverFlagged) tokens.signalWarning else tokens.contentSecondary,
                onClick = onOpenHealthMonitor,
            )
            GooseHairlineDivider()
        }
    }
    item(key = "row_stress", contentType = "hairline_row") {
        val tokens = GooseTheme.tokens
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(
                title = GooseGlossary.DAYTIME_STRESS,
                subtitle = if (matchedSnapshot != null && matchedSnapshot.daytimeStressMean == null) "Not enough awake heart rate yet" else "Average while awake",
                trailingText = stressValText, trailingColor = tokens.contentSecondary,
                onClick = onOpenStress,
            )
            GooseHairlineDivider()
        }
    }
    val pkSummary = buildTodayPkSummaryRow(matchedSnapshot?.todayPkActivities.orEmpty(), matchedSnapshot?.activeCarryoverSummary)
    if (pkSummary != null) {
        item(key = "pk_body_load_summary", contentType = "hairline_row") {
            val tokens = GooseTheme.tokens
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow(
                    leadingDotColor = tokens.signalLabActive, title = pkSummary.title, subtitle = pkSummary.subtitle,
                    trailingText = pkSummary.trailingText, trailingColor = tokens.contentSecondary, onClick = onOpenBodyLoadPk,
                )
                GooseHairlineDivider()
            }
        }
    }
    item(key = "nav_spacer", contentType = "spacer") { Spacer(Modifier.navigationBarsPadding()) }
}
