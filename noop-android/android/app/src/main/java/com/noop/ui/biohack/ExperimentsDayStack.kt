package com.noop.ui.biohack

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.ConfounderType
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.ResolvedMealTiming
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.ui.CoachVoiceInput
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.PkStackBundleResolver
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CONFOUNDER_SWITCHES = listOf(ConfounderType.ALCOHOL, ConfounderType.LATE_MEAL, ConfounderType.EXTREME_STRAIN, ConfounderType.FEVER)

/**
 * Today's stack and timing: one tap logs a stack compound (with Undo), then last meal to bedtime, sodium, the
 * confounder switches and a free note.
 */
@Composable
internal fun ExperimentDayStack(
    selectedDate: LocalDate,
    zone: ZoneId,
    state: LabScreenState,
    resolvedMealTiming: ResolvedMealTiming?,
    plannedBedtimeSec: Long,
    onMutateMetabolic: ((MetabolicDayLog) -> MetabolicDayLog) -> Unit,
    onToggleConfounder: (ConfounderType) -> Unit,
    onDataChanged: () -> Unit,
    onOpenSubstances: (() -> Unit)?,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val dayKey = selectedDate.toString()
    val activeCompound = state.activeTrial?.protocol?.compound
    val displayStack = remember(state.stack, activeCompound) {
        if (activeCompound.isNullOrBlank()) state.stack else state.stack.filterNot { it.name.equals(activeCompound, ignoreCase = true) }
    }
    val allSpecs = remember(context, state.customCompounds) {
        resolveAllLabCompoundSpecs(PkCatalogRegistry.loadAll(context), state.customCompounds)
    }
    var undoReceipt by remember(dayKey) { mutableStateOf<UndoableCommitReceipt?>(null) }

    fun logStackCompound(item: StackCompound, spec: PkCompoundSpec) {
        val takenAt = resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
        val staged = StagedIntakeItem.Dose(
            key = "dose:lab:${spec.id}",
            compoundSpec = spec,
            label = formatPkChipLabel(spec),
            quantity = PkStackBundleResolver.resolveStackQuantity(item, spec),
            note = item.timingLabel,
        )
        scope.launch {
            val receipt = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    IntakeCommitExecutor.commit(
                        items = listOf(staged),
                        takenAtEpochSec = takenAt,
                        dayKey = dayKey,
                        mealSlot = null,
                        biohackStore = BiohackStoreProvider.get(context),
                        foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                        zone = zone,
                    )
                }.getOrNull()
            } ?: return@launch
            if (receipt.dayKey == dayKey) undoReceipt = receipt
            CoreReaderState.noteDataChanged()
            onDataChanged()
        }
    }

    GooseSection(title = "Today’s stack", trailingDoor = if (state.todayDoses.size == 1) "1 dose" else "${state.todayDoses.size} doses") {
        displayStack.forEach { item ->
            val spec = remember(item, allSpecs) { PkStackBundleResolver.resolveSpecForStackCompound(item, allSpecs) }
            val takenCount = state.todayDoses.count {
                it.compoundId.equals(item.id, ignoreCase = true) || it.compoundId.equals(spec.id, ignoreCase = true)
            }
            GooseRecordRow(
                title = item.name,
                subtitle = when (takenCount) {
                    0 -> item.timingLabel.ifBlank { null }
                    1 -> "Logged today"
                    else -> "Logged $takenCount times today"
                },
                leadingDotColor = if (takenCount > 0) tokens.signalLabActive else tokens.trackSubtle,
                trailingText = "Log",
                trailingColor = tokens.contentDoor,
                showChevron = false,
                onClick = { logStackCompound(item, spec) },
            )
        }
        resolveActiveDayUndoReceipt(undoReceipt, dayKey)?.let { active ->
            var undoing by remember(active.receiptId) { mutableStateOf(false) }
            IntakeUndoHost(
                receipt = active,
                undoInFlight = undoing,
                onUndo = {
                    if (undoing) return@IntakeUndoHost
                    undoing = true
                    scope.launch {
                        val res = runCatchingCancellable { active.undo() }.getOrNull()
                        if (res is IntakeUndoResult.Undone) {
                            CoreReaderState.noteDataChanged()
                            onDataChanged()
                        }
                        undoing = false
                        if (res !is IntakeUndoResult.Failed) undoReceipt = null
                    }
                },
                onExpired = { undoReceipt = null },
                modifier = Modifier.padding(top = GooseSpacing.S8),
            )
        }

        val meal = resolvedMealTiming?.assessment
        GooseKeyValueRow(
            key = "Last meal to bedtime",
            value = meal?.let { String.format(Locale.US, "%.1f h", it.lastMealToBedtimeHours.coerceAtLeast(0.0)) } ?: "Not logged",
            delta = meal?.classification?.label,
            valueColor = when (meal?.classification) {
                MealTimingClass.OPTIMAL_FASTED -> tokens.signalRecoveryHigh
                MealTimingClass.BORDERLINE -> tokens.signalRecoveryMid
                MealTimingClass.LATE_MEAL -> tokens.signalWarning
                null -> tokens.contentSecondary
            },
            showRule = false,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            if (state.metabolicLog?.lastMealEpochSec != null && state.nutritionSummary.latestMealEpochSec != null) {
                GooseTextDoor(text = "Use food log", onClick = { onMutateMetabolic { it.copy(lastMealEpochSec = null) } })
            }
            GooseTextDoor(text = "7 PM", onClick = {
                val at = selectedDate.atTime(19, 0).atZone(zone).toEpochSecond()
                onMutateMetabolic { log -> log.copy(lastMealEpochSec = at, bedtimeEpochSec = log.bedtimeEpochSec ?: plannedBedtimeSec) }
            })
            GooseTextDoor(text = "Now", onClick = {
                val now = resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
                onMutateMetabolic { log ->
                    val bed = log.bedtimeEpochSec ?: plannedBedtimeSec
                    val late = Pharmacokinetics.classifyMealTiming(now, bed).countsAsConfounder
                    log.copy(
                        lastMealEpochSec = now,
                        bedtimeEpochSec = bed,
                        confounders = if (late) log.confounders + ConfounderType.LATE_MEAL else log.confounders,
                    )
                }
            })
        }
        GooseKeyValueRow(
            key = "Sodium",
            value = "${"%.0f".format(state.metabolicLog?.electrolytesMg ?: 0.0)} mg",
            showRule = false,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            GooseTextDoor(text = "Add 500 mg", onClick = { onMutateMetabolic { it.copy(electrolytesMg = it.electrolytesMg + 500.0) } })
            GooseTextDoor(text = "Add 1,000 mg", onClick = { onMutateMetabolic { it.copy(electrolytesMg = it.electrolytesMg + 1000.0) } })
        }
        val flagged = state.metabolicLog?.confounders.orEmpty()
        CONFOUNDER_SWITCHES.forEach { confounder ->
            GooseSwitchRow(
                title = confounder.label,
                subtitle = null,
                checked = confounder in flagged,
                onCheckedChange = { onToggleConfounder(confounder) },
            )
        }
        ExperimentDayNote(
            dayKey = dayKey,
            persistedNote = state.metabolicLog?.notes.orEmpty(),
            onSaveNote = { next -> onMutateMetabolic { it.copy(notes = next.trim()) } },
        )
        if (onOpenSubstances != null) {
            GooseRecordRow(
                title = "Substances",
                subtitle = "What is on board today, the longer view and your cabinet",
                onClick = onOpenSubstances,
            )
        }
    }
}

/** A free note for the day, typed or dictated on the phone; dictation saves itself when it ends. */
@Composable
private fun ExperimentDayNote(dayKey: String, persistedNote: String, onSaveNote: (String) -> Unit) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var draft by remember(dayKey, persistedNote) { mutableStateOf(persistedNote) }
    var dictationBase by remember(dayKey, persistedNote) { mutableStateOf(persistedNote) }
    var isRecording by remember { mutableStateOf(false) }
    var voiceStatus by remember { mutableStateOf<String?>(null) }
    val latestDictationBase by rememberUpdatedState(dictationBase)
    val latestPersistedNote by rememberUpdatedState(persistedNote)
    val latestOnSave by rememberUpdatedState(onSaveNote)
    val voiceInput = remember(context) {
        CoachVoiceInput(
            context = context,
            onPartial = { partial -> if (partial.isNotBlank()) draft = mergeVoiceDictationNote(latestDictationBase, partial) },
            onFinal = { finalText ->
                isRecording = false
                val merged = mergeVoiceDictationNote(latestDictationBase, finalText)
                draft = merged
                if (merged.trim() != latestPersistedNote.trim()) latestOnSave(merged)
            },
            onError = { err ->
                isRecording = false
                voiceStatus = err
            },
        )
    }
    DisposableEffect(voiceInput) { onDispose { voiceInput.destroy() } }
    val voiceAvailable = remember(voiceInput) { runCatching { voiceInput.isAvailable() }.getOrDefault(false) }
    fun startDictation() {
        voiceStatus = null
        dictationBase = draft
        voiceInput.start()
        isRecording = voiceInput.recording()
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startDictation() else voiceStatus = "Microphone permission required"
    }
    GooseTextField(
        value = draft,
        onValueChange = { draft = it },
        modifier = Modifier.padding(top = GooseSpacing.S8),
        label = "Note",
        placeholder = "Dose timing, travel, meal notes",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        if (!isRecording && draft.trim() != persistedNote.trim()) GooseTextDoor(text = "Save note", onClick = { onSaveNote(draft) })
        if (voiceAvailable) {
            GooseTextDoor(
                text = if (isRecording) "Stop dictation" else "Dictate",
                onClick = {
                    voiceStatus = null
                    when {
                        isRecording -> {
                            voiceInput.stop()
                            isRecording = false
                        }
                        voiceInput.isPermissionGranted() -> startDictation()
                        else -> permLauncher.launch(voiceInput.requiredPermission)
                    }
                },
            )
        }
    }
    voiceStatus?.takeIf { it.isNotBlank() }?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
}
