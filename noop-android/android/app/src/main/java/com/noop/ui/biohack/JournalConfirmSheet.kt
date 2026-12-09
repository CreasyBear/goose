package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.MealTimingClass
import com.noop.biohack.ParsedCheckInDraft
import com.noop.biohack.Pharmacokinetics
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal fun buildDraftCaffeinePreviewEvents(
    caffeineDoses: List<CaffeineDoseProposal>,
    zone: ZoneId,
): List<DoseEvent> = caffeineDoses.mapIndexed { idx, d ->
    DoseEvent(
        id = "preview_caf_$idx",
        compoundId = Pharmacokinetics.CAFFEINE.id,
        compoundName = d.label,
        doseMg = d.totalMg,
        takenAtEpochSec = d.inferredEpochSec,
        halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(d.inferredEpochSec, zone),
    )
}

private val YES_NO = listOf(true to "Yes", false to "No")

/** Reviews what the check-in sentence parsed to: flip or remove each answer, drop the caffeine or meal entry, save. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseJournalConfirmSheet(
    draft: ParsedCheckInDraft,
    activeDate: LocalDate,
    existingTodayDoses: List<DoseEvent>,
    plannedBedtimeSec: Long,
    zone: ZoneId,
    catalogCanonicals: List<String>,
    saving: Boolean = false,
    saveError: String? = null,
    refineError: String? = null,
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSave: (ConfirmedCheckInPayload) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var editableProposals by remember(draft) {
        mutableStateOf(draft.journalProposals.map { EditableJournalProposal(it, it.answeredYes) })
    }
    var includeCaffeineDoses by remember(draft) { mutableStateOf(draft.caffeineDoses.isNotEmpty()) }
    var includeMealTiming by remember(draft) { mutableStateOf(draft.mealTiming != null) }
    var saveDailyNote by remember(draft) { mutableStateOf(draft.rawSentence.isNotBlank()) }
    var refiningWithCoach by remember(draft) { mutableStateOf(false) }

    val confirmedPayload = remember(editableProposals, draft, includeCaffeineDoses, includeMealTiming, saveDailyNote) {
        resolveConfirmedCheckInPayload(
            editableProposals = editableProposals,
            draftCaffeineDoses = draft.caffeineDoses,
            includeCaffeineDoses = includeCaffeineDoses,
            draftMealTiming = draft.mealTiming,
            includeMealTiming = includeMealTiming,
            saveDailyNote = saveDailyNote,
        )
    }
    val activeProposals = remember(editableProposals) { editableProposals.withIndex().filterNot { it.value.removed } }
    val caffeineDoses = confirmedPayload.caffeineDoses
    val mealTiming = confirmedPayload.mealTiming
    val draftCaffeineEvents = remember(caffeineDoses, zone) {
        buildDraftCaffeinePreviewEvents(caffeineDoses, zone)
    }
    // The snapshot's own path with the draft doses added, so the preview and the saved line agree.
    val previewRead = if (draftCaffeineEvents.isEmpty()) null
    else rememberCaffeineAtBedtime(activeDate, zone, draftCaffeineEvents, existingTodayDoses, null, plannedBedtimeSec)
    val caffeinePreview = (previewRead as? CaffeineRead.Ready)?.assessment
    val mealPreview = remember(mealTiming, plannedBedtimeSec) {
        mealTiming?.let { Pharmacokinetics.classifyMealTiming(it.inferredEpochSec, plannedBedtimeSec) }
    }
    fun edit(index: Int, change: (EditableJournalProposal) -> EditableJournalProposal) {
        editableProposals = editableProposals.toMutableList().also { it[index] = change(it[index]) }
    }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = "Confirm check-in",
        subtitle = if (activeProposals.size == 1) "1 behaviour" else "${activeProposals.size} behaviours",
    ) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16)) {
            if (activeProposals.isEmpty()) {
                item(key = "confirm_empty") {
                    Text("Nothing structured was detected. Save it as a daily note or edit your check-in.", style = GooseType.Body)
                }
            }
            items(activeProposals, key = { it.value.proposal.canonical }) { (idx, row) ->
                val meta = listOfNotNull(
                    row.proposal.numericValue?.takeIf { row.answeredYes }?.let(::formatProposalNumeric),
                    row.proposal.noteSnippet?.takeIf { it.isNotBlank() },
                    "From Coach".takeIf { row.proposal.origin == JournalProposalOrigin.COACH },
                )
                GooseRecordRow(
                    title = row.proposal.displayName,
                    subtitle = meta.joinToString(" · ").ifEmpty { null },
                    showChevron = false,
                    belowContent = {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            GooseUnderlineTabs(
                                items = YES_NO,
                                selected = row.answeredYes,
                                onSelect = { yes -> edit(idx) { it.copy(answeredYes = yes) } },
                                modifier = Modifier.weight(1f),
                            )
                            GooseTextDoor(text = "Remove", onClick = { edit(idx) { it.copy(removed = true) } })
                        }
                    },
                )
            }
            if (caffeinePreview != null || mealPreview != null) {
                item(key = "confirm_estimate") {
                    Text("At bedtime", Modifier.padding(top = GooseSpacing.S16), style = GooseType.Overline)
                    if (caffeinePreview != null && caffeineDoses.isNotEmpty()) {
                        GooseKeyValueRow(
                            key = "Caffeine " + formatMilligrams(caffeineDoses.sumOf { it.totalMg }) + " at " +
                                dates.time(caffeineDoses.first().inferredEpochSec, zone),
                            value = formatMilligrams(caffeinePreview.residualMgAtBedtime) + " left",
                            delta = caffeinePreview.riskTier.label,
                            valueColor = when (caffeinePreview.riskTier) {
                                CaffeineRiskTier.LOW -> tokens.signalRecoveryHigh
                                CaffeineRiskTier.MODERATE -> tokens.signalRecoveryMid
                                CaffeineRiskTier.HIGH -> tokens.signalRecoveryLow
                            },
                        )
                        GooseTextDoor(text = "Don’t log caffeine", onClick = { includeCaffeineDoses = false })
                    }
                    if (mealPreview != null && mealTiming != null) {
                        GooseKeyValueRow(
                            key = "Last meal at " + dates.time(mealTiming.inferredEpochSec, zone),
                            value = String.format(Locale.US, "%.1f h before bed", mealPreview.lastMealToBedtimeHours.coerceAtLeast(0.0)),
                            delta = mealPreview.classification.label,
                            valueColor = when (mealPreview.classification) {
                                MealTimingClass.OPTIMAL_FASTED -> tokens.signalRecoveryHigh
                                MealTimingClass.BORDERLINE -> tokens.signalRecoveryMid
                                MealTimingClass.LATE_MEAL -> tokens.signalWarning
                            },
                        )
                        GooseTextDoor(text = "Don’t log meal timing", onClick = { includeMealTiming = false })
                    }
                }
            }
            item(key = "confirm_footer") {
                Column(Modifier.fillMaxWidth()) {
                    if (draft.rawSentence.isNotBlank()) {
                        GooseSwitchRow(
                            title = "Save as daily note",
                            subtitle = draft.rawSentence.trim(),
                            checked = saveDailyNote,
                            onCheckedChange = { saveDailyNote = it },
                        )
                    }
                    if (onRefineWithCoach != null && draft.rawSentence.isNotBlank()) {
                        GooseGhostButton(
                            text = if (refiningWithCoach) "Refining with Coach…" else "Refine with Coach",
                            enabled = !refiningWithCoach && !saving,
                            onClick = {
                                refiningWithCoach = true
                                onRefineWithCoach(draft.rawSentence, catalogCanonicals) { refined ->
                                    editableProposals = mergeRefinedProposals(editableProposals, refined)
                                    refiningWithCoach = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S8),
                        )
                    }
                    listOfNotNull(refineError, saveError).filter { it.isNotBlank() }.forEach {
                        Text(it, Modifier.padding(top = GooseSpacing.S8), style = GooseType.Caption.copy(color = tokens.signalWarning))
                    }
                    Spacer(Modifier.height(GooseSpacing.S16))
                    GoosePrimaryButton(
                        text = if (saving) "Saving…" else "Save check-in",
                        enabled = !saving && confirmedPayload.hasAnythingToSave(draft.rawSentence),
                        onClick = { onSave(confirmedPayload) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
