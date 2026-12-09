package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.noop.biohack.DoseEvent
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.gooseMajorHeight
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.today.PkStackBundleResolver
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Composable
internal fun DoseStackAndCabinetBody(
    controller: DoseLoggerController,
    selectedDate: LocalDate,
    dayKey: String,
    zone: ZoneId,
    effectiveTakenAtEpochSec: Long,
    showTopChrome: Boolean,
    editingDose: DoseEvent?,
    activeStaging: IntakeStagingState,
    isSharedTray: Boolean,
    onUpdateStaging: (IntakeStagingState) -> Unit,
    onTakenAtChange: (Long) -> Unit,
    onCommitItems: (List<StagedIntakeItem>, Long) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAnalytics: (() -> Unit)? = null,
) {
    val ld = controller.loaded
    val stagedKeys = remember(activeStaging.stagedItems) { activeStaging.stagedItems.map { it.key }.toSet() }
    val stacking = editingDose == null && activeStaging.stagedItems.isNotEmpty()
    fun addOrLog(items: List<StagedIntakeItem.Dose>) {
        if (stacking) onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, items, effectiveTakenAtEpochSec))
        else onCommitItems(items, effectiveTakenAtEpochSec)
    }
    val searching = controller.searchQuery.isNotBlank()
    val bundles = remember(ld.stackItems, ld.savedPresets, ld.todayDoses, ld.allCompounds, ld.lastDoseMemory) {
        PkStackBundleResolver.resolveBundles(ld.stackItems, ld.savedPresets, ld.todayDoses, ld.allCompounds, ld.lastDoseMemory)
    }
    val majorHeight = gooseMajorHeight()

    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier = modifier.imePadding(),
        contentPadding = PaddingValues(
            start = GooseSpacing.PageEdge,
            top = GooseSpacing.S8,
            end = GooseSpacing.PageEdge,
            bottom = GooseSpacing.S24 + navBottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
    ) {
        if (editingDose == null) {
            item(key = "compound_search_picker") {
                DoseCompoundSearchAndCabinetBlock(
                    controller = controller,
                    stagedKeys = stagedKeys,
                    onSelectSpec = { spec ->
                        val name = controller.searchQuery.trim()
                        controller.applyCompoundSelection(spec, ld.lastDoseMemory)
                        controller.selectedAlias = name.takeIf(spec::matchesDoseAlias)
                    },
                    onLogCabinet = { option -> addOrLog(listOf(option.stagedDose.copy(occurrenceId = "dose_${UUID.randomUUID()}"))) },
                    minHeight = majorHeight,
                    dayKey = dayKey,
                    onLogDue = { addOrLog(listOf(it)) },
                )
            }
        }

        val journalName = if (editingDose == null) controller.journalName else editingDose.compoundName.takeIf { editingDose.journalQuantity != null }
        if (journalName != null) item(key = "journal_dose") {
            if (showTopChrome || editingDose != null) DoseDateTimeFields(effectiveTakenAtEpochSec, zone, editingDose != null, onTakenAtChange)
            JournalDoseFields(
                name = journalName,
                initial = editingDose?.journalQuantity,
                action = if (editingDose != null) "Save dose changes" else if (stacking) "Add $journalName" else "Log $journalName",
                enabled = !controller.submitting,
            ) { quantity ->
                if (editingDose != null) onSaveEditedDose(editingDose.copy(journalQuantity = quantity, takenAtEpochSec = effectiveTakenAtEpochSec))
                else addOrLog(listOf(stagedJournalDose(journalName, quantity, controller.immediateOccurrenceId)))
            }
            if (editingDose != null) GooseGhostButton(text = "Delete logged dose", onClick = { onDeleteEditedDose(editingDose.id) })
        } else item(key = "dose_stepper_card") {
            DoseStepperBlock(
                controller = controller,
                selectedDate = selectedDate,
                zone = zone,
                effectiveTakenAtEpochSec = effectiveTakenAtEpochSec,
                showTimeStrip = showTopChrome || editingDose != null,
                editingDose = editingDose,
                isSharedTray = stacking,
                onTakenAtChange = onTakenAtChange,
                onStageToTray = { stagedDose -> onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, listOf(stagedDose), effectiveTakenAtEpochSec)) },
                onLogSingleImmediate = { stagedDose -> onCommitItems(listOf(stagedDose), effectiveTakenAtEpochSec) },
                onSaveEditedDose = onSaveEditedDose,
                onDeleteEditedDose = onDeleteEditedDose,
            )
        }

        if (editingDose == null && !searching) {
            if (bundles.isNotEmpty()) item(key = "stacks") {
                Column(Modifier.fillMaxWidth()) {
                    GooseSectionLabel("Stacks")
                    bundles.forEach { bundle ->
                        key(bundle.title) {
                            DoseStackBundle(
                                bundle = bundle,
                                unchecked = controller.uncheckedStackItemKeys,
                                submitting = controller.submitting,
                                onUncheckedChange = { controller.uncheckedStackItemKeys = it },
                                onLog = { items -> if (stacking) onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, items, effectiveTakenAtEpochSec)) else onCommitItems(items, effectiveTakenAtEpochSec) },
                                onStage = { items -> onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, items, effectiveTakenAtEpochSec)) },
                            )
                        }
                    }
                }
            }
            item(key = "dose_more") {
                Column(Modifier.fillMaxWidth()) {
                    if (onOpenAnalytics != null) {
                        GooseRecordRow(title = GooseGlossary.ON_BOARD, subtitle = "What is on board now and at bedtime", onClick = onOpenAnalytics)
                    }
                    GooseRecordRow(title = "Set up", subtitle = "Schedule, new compound, supply, half-life", onClick = { controller.mode = GooseDoseLoggerMode.SCHEDULE })
                }
            }
        }
    }
}
