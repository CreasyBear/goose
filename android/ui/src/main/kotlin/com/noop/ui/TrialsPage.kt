package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.noop.readmodel.PageAction
import com.noop.readmodel.TrialsIntent
import com.noop.readmodel.TrialsState
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseText
import java.util.Locale

/**
 * Design B N-of-1 Trials library, setup capture, active protocol detail, and day stack renderer
 * (`DC-P3FBW-187`, Screen Row 54).
 *
 * Pure `:ui` composable consuming immutable [TrialsState] and emitting typed [TrialsIntent] actions.
 * Keeps observation source, large-amount confirmation, active-trial supersession confirmation,
 * missing nutrition/night states, and Bloodwork/Food/Doses links explicitly visible.
 */
@Composable
public fun TrialsPage(
    state: TrialsState,
    send: (TrialsIntent) -> Unit,
) {
    var showSetupPane by rememberSaveable { mutableStateOf(false) }
    TrialsContent(
        state, send, showSetupPane, { showSetupPane = it },
        modifier = Modifier.fillMaxWidth().background(GooseTheme.tokens.page)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = GooseSpacing.PageMargin)
            .padding(top = GooseSpacing.S12, bottom = GooseSpacing.S40),
        standalone = true,
    )
}

private val TrialsState.loading: Boolean get() = "loading" in missingReasons || source == "loading"
private val TrialsState.unread: Boolean get() = missingReasons.any { it == "not_read" || it == "stale" || it == "failed" }
public val TrialsState.canOpenTrialSetup: Boolean get() = !loading && !unread

// A pinned action can close and reopen setup while the lazy item is offscreen. A newly
// mounted form must ask again before replacing a trial or accepting a large amount.
@Composable
private fun rememberTrialConfirmation(standalone: Boolean, showSetupPane: Boolean) =
    if (standalone) rememberSaveable { mutableStateOf(false) }
    else remember(showSetupPane) { mutableStateOf(false) }

/** A lazy page supplies the scrolling viewport, page margins and bottom clearance. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun TrialsContent(
    state: TrialsState,
    send: (TrialsIntent) -> Unit,
    showSetupPane: Boolean,
    onSetupChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    standalone: Boolean = false,
) {
    val tokens = GooseTheme.tokens

    var compoundDraft by rememberSaveable { mutableStateOf("") }
    var doseMgDraft by rememberSaveable { mutableStateOf("") }
    var activeDaysDraft by rememberSaveable { mutableStateOf("14") }
    var washoutDaysDraft by rememberSaveable { mutableStateOf("7") }
    var activeDaysEdited by rememberSaveable { mutableStateOf(false) }
    var washoutDaysEdited by rememberSaveable { mutableStateOf(false) }
    var selectedEndpoint by rememberSaveable { mutableStateOf("HRV_MS") }
    var awaitingLargeDoseConfirm by rememberTrialConfirmation(standalone, showSetupPane)
    var awaitingSupersedeConfirm by rememberTrialConfirmation(standalone, showSetupPane)
    var dayNoteDraft by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var showDayNoteField by rememberSaveable(state.dayISO) { mutableStateOf(false) }

    fun emit(
        action: PageAction,
        entityId: String? = null,
        selectedEpochSec: Long? = null,
        draftId: String? = null,
        operationId: String? = null,
    ) {
        send(
            TrialsIntent(
                action = action,
                generation = state.generation,
                dayISO = state.dayISO,
                entityId = entityId,
                selectedEpochSec = selectedEpochSec,
                draftId = draftId,
                operationId = operationId,
            ),
        )
    }

    val nightUnmeasured = "night_unmeasured" in state.missingReasons
    val foodUnread = "food_unread" in state.missingReasons
    val exclusionsUnread = "exclusions_unread" in state.missingReasons

    data class IndexedTrial(val id: String, val phase: String, val headline: String)
    val allEntries = state.trialIds.indices.map { i ->
        IndexedTrial(
            id = state.trialIds[i],
            phase = state.phases.getOrNull(i).orEmpty(),
            headline = state.protocolIds.getOrNull(i) ?: state.trialIds[i],
        )
    }

    val runningTrials = allEntries.filter { isRunningTrialPhase(it.phase) }
    val startingLaterTrials = allEntries.filter { isStartingLaterPhase(it.phase) }
    val finishedTrials = allEntries.filter { !isRunningTrialPhase(it.phase) && !isStartingLaterPhase(it.phase) }
    val activeTrial = runningTrials.firstOrNull()

    Column(
        modifier = modifier.fillMaxWidth().testTag("biohack.trials.page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        // The standalone page owns its controls. In the app both live in the pinned library header.
        if (standalone) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button) { emit(PageAction.back) }
                            .semantics { contentDescription = "Back" }
                            .padding(end = GooseSpacing.S8, top = GooseSpacing.S8, bottom = GooseSpacing.S8),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        GooseText("\u2039", GooseType.PageTitle, color = tokens.textPrimary)
                    }
                    GooseText(
                        text = "Trials",
                        role = GooseType.PageTitle,
                        color = tokens.textPrimary,
                        lines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .clickable(enabled = state.canOpenTrialSetup, role = Role.Button) {
                            onSetupChange(!showSetupPane)
                            awaitingLargeDoseConfirm = false
                            awaitingSupersedeConfirm = false
                            emit(PageAction.edit, draftId = "new_trial")
                        }
                        .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8)
                        .testTag("biohack.trials.newTrial"),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    GooseText(
                        text = "+ New trial",
                        role = GooseType.Choice,
                        color = tokens.textSecondary,
                    )
                }
            }
        }

        if (state.loading) {
            TrialsStatusCard(
                title = "Loading trials",
                detail = "Reading active protocol, observations, and evidence ledger.",
                retryLabel = null,
                onRetry = {},
            )
            return@Column
        }

        if (state.unread) {
            val detail = if ("stale" in state.missingReasons) {
                "Trial state changed in another session. Reload before editing."
            } else {
                "Goose could not read the trials journal for ${state.dayISO}."
            }
            TrialsStatusCard(
                title = "Trials unavailable",
                detail = detail,
                retryLabel = "Retry",
                onRetry = { emit(PageAction.retry) },
            )
            return@Column
        }

        // Optional inline Trial Setup Capture Sheet (`DC-P3FBW-269`: duration + large-amount + supersession confirmation)
        if (showSetupPane) {
            TrialSetupCaptureCard(
                compound = compoundDraft,
                doseMgText = doseMgDraft,
                activeDaysText = activeDaysDraft,
                washoutDaysText = washoutDaysDraft,
                endpoint = selectedEndpoint,
                existingActiveHeadline = activeTrial?.headline,
                awaitingLargeConfirm = awaitingLargeDoseConfirm,
                awaitingSupersedeConfirm = awaitingSupersedeConfirm,
                onCompoundChange = { next ->
                    compoundDraft = next
                    val (suggestedActive, suggestedWashout) = suggestProtocolWindowDays(next)
                    if (!activeDaysEdited) activeDaysDraft = suggestedActive.toString()
                    if (!washoutDaysEdited) washoutDaysDraft = suggestedWashout.toString()
                    awaitingLargeDoseConfirm = false
                },
                onDoseChange = {
                    doseMgDraft = it
                    awaitingLargeDoseConfirm = false
                },
                onActiveDaysChange = {
                    activeDaysDraft = it
                    activeDaysEdited = true
                },
                onWashoutDaysChange = {
                    washoutDaysDraft = it
                    washoutDaysEdited = true
                },
                onSelectEndpoint = { selectedEndpoint = it },
                onCancel = {
                    onSetupChange(false)
                    awaitingLargeDoseConfirm = false
                    awaitingSupersedeConfirm = false
                },
                onRequestFreeze = {
                    val doseVal = trialDose(doseMgDraft) ?: return@TrialSetupCaptureCard
                    val needsLargeCheck = isUnusuallyLargeTrialDose(compoundDraft, doseVal)
                    if (needsLargeCheck && !awaitingLargeDoseConfirm) {
                        awaitingLargeDoseConfirm = true
                        return@TrialSetupCaptureCard
                    }
                    if (activeTrial != null && !awaitingSupersedeConfirm) {
                        awaitingSupersedeConfirm = true
                        return@TrialSetupCaptureCard
                    }
                    val draftSpec = buildString {
                        append("freeze:")
                        append(compoundDraft.trim())
                        append("|dose=").append(doseVal)
                        append("|active=").append(activeDaysDraft.trim().ifEmpty { "14" })
                        append("|washout=").append(washoutDaysDraft.trim().ifEmpty { "7" })
                        append("|metric=").append(selectedEndpoint)
                        if (activeTrial != null) append("|supersede=").append(activeTrial.id)
                    }
                    emit(
                        action = PageAction.confirm,
                        entityId = activeTrial?.id,
                        draftId = draftSpec,
                    )
                    onSetupChange(false)
                    awaitingLargeDoseConfirm = false
                    awaitingSupersedeConfirm = false
                },
            )
        }

        // 2. Running Section (`biohack-lab.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseText(
                text = "Running",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )

            if (activeTrial == null) {
                GooseText(
                    text = "None now. One trial runs at a time, so that each night answers one question.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
            } else {
                val progress = state.phaseProgress?.takeIf { it.trialId == activeTrial.id }
                val latestNightReading = state.followingNight
                val previousPhase = "night_in_other_phase" in state.missingReasons
                val doseTaken = "washout_dose_taken" in state.missingReasons
                val washout = activeTrial.phase == "WASHOUT"
                val audit = activeTrial.phase == "VERDICT_AUDIT"
                val canAdvance = !exclusionsUnread && (audit || progress?.ready == true)
                val phaseLabel = humanTrialPhaseLabel(activeTrial.phase)
                val phaseSummary = when {
                    progress == null -> phaseLabel
                    progress.required == 0 -> "$phaseLabel · No washout days required"
                    else -> {
                        val unit = if (washout) "consecutive days without a dose" else "days recorded"
                        "$phaseLabel · ${progress.recorded} of ${progress.required} $unit"
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(GooseRadius.cardCorner))
                        .background(tokens.raised)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner))
                        .padding(GooseSpacing.S16)
                        .testTag("biohack.trials.activeCard"),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText(activeTrial.headline, GooseType.RowTitle, color = tokens.textPrimary)
                            GooseText(
                                text = phaseSummary,
                                role = GooseType.Detail,
                                color = tokens.textSecondary,
                                digits = true,
                            )
                        }
                        GooseText(
                            text = activeTrial.id,
                            role = GooseType.Detail,
                            color = tokens.textTertiary,
                            digits = true,
                        )
                    }

                    if (progress != null && progress.required > 0) GooseMeter(
                        model = MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf((progress.recorded.toDouble() / progress.required).coerceIn(0.0, 1.0)),
                            domain = 0.0..1.0,
                            signal = Signal.Oxygen,
                            spoken = "${activeTrial.headline}: $phaseSummary",
                            height = GooseSpacing.TrackThin,
                        ),
                    )

                    // Next-night observation source & missingness (`DC-P3FBW-187`)
                    TrialsFaintDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText("Following night observation", GooseType.RowTitle, color = tokens.textPrimary)
                            val obsDetail = when {
                                previousPhase -> "This night is already recorded in another phase."
                                doseTaken -> "A dose was recorded on ${state.dayISO}."
                                nightUnmeasured -> "No reading is available for the following night."
                                latestNightReading != null -> String.format(Locale.US, "Measured from strap night: %.1f", latestNightReading)
                                else -> "Awaiting next-morning strap reading"
                            }
                            GooseText(obsDetail, GooseType.Detail, color = tokens.textSecondary, digits = true)
                        }
                        if (!previousPhase && !nightUnmeasured && latestNightReading != null) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = GooseSpacing.TouchTarget)
                                    .clip(GooseShapes.Control)
                                    .background(tokens.sheet)
                                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                                    .clickable(role = Role.Button) {
                                        emit(
                                            action = PageAction.save,
                                            entityId = activeTrial.id,
                                            draftId = "record_observation:${state.dayISO}",
                                        )
                                    }
                                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                                contentAlignment = Alignment.Center,
                            ) {
                                GooseText("Record night", GooseType.Choice, color = tokens.textPrimary)
                            }
                        }
                    }

                    progress?.unansweredDoseDay?.let { date ->
                        GooseText("Did you take the trial dose on $date?", GooseType.RowTitle, color = tokens.textPrimary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            for ((answer, label) in listOf("taken" to "Taken", "missed" to "No dose")) {
                                GooseText(
                                    label, GooseType.Button,
                                    modifier = Modifier.heightIn(min = GooseSpacing.TouchTarget)
                                        .testTag("trials.$answer.$date")
                                        .clip(GooseShapes.Control).background(tokens.sheet)
                                        .clickable(role = Role.Button) {
                                            emit(PageAction.save, entityId = activeTrial.id, draftId = "active_$answer:$date")
                                        }
                                        .semantics { contentDescription = "$label on $date" }
                                        .padding(GooseSpacing.S12),
                                )
                            }
                        }
                    }

                    if (washout && progress != null && progress.required > 0 && latestNightReading != null &&
                        !previousPhase && !doseTaken) {
                        GooseText(
                            "Log no dose on ${state.dayISO}", GooseType.Button,
                            modifier = Modifier.fillMaxWidth().clip(GooseShapes.Control).background(tokens.sheet)
                                .clickable(role = Role.Button) {
                                    emit(PageAction.save, entityId = activeTrial.id, draftId = "record_clean")
                                }.padding(GooseSpacing.S12),
                        )
                    }

                    // Day Stack: Confounders, Nutrition status, and Note dictation (`DC-P3FBW-274, 525`)
                    TrialsFaintDivider()
                    GooseText(
                        text = "Day stack (${state.dayISO})",
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                        digits = true,
                    )

                    val confounderChoices = listOf(
                        "ALCOHOL" to "Alcohol",
                        "LATE_MEAL" to "Late meal",
                        "ILLNESS" to "Sick / illness",
                        "FEVER" to "Fever",
                        "TRAVEL" to "Travel",
                        "EXTREME_STRAIN" to "High strain",
                    )
                    val activeConfounderSet = state.confounders.mapTo(HashSet()) { it.uppercase(Locale.US) }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        confounderChoices.forEach { (code, label) ->
                            val tagged = code in activeConfounderSet
                            Box(
                                modifier = Modifier
                                    .heightIn(min = GooseSpacing.TouchTarget)
                                    .clip(GooseShapes.Control)
                                    .background(if (tagged) tokens.surfaceActionPrimary else tokens.sheet)
                                    .border(
                                        GooseSpacing.SurfaceHairlineWidth,
                                        if (tagged) tokens.surfaceActionPrimary else tokens.line,
                                        GooseShapes.Control,
                                    )
                                    .toggleable(value = tagged, role = Role.Switch) {
                                        emit(
                                            action = PageAction.edit,
                                            entityId = activeTrial.id,
                                            draftId = "toggle_confounder:$code",
                                        )
                                    }
                                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                                contentAlignment = Alignment.Center,
                            ) {
                                GooseText(
                                    text = label,
                                    role = GooseType.Choice,
                                    color = if (tagged) tokens.contentOnActionPrimary else tokens.textPrimary,
                                )
                            }
                        }
                    }

                    // Nutrition day status row (`DC-P3FBW-524, 525`: unread vs logged/empty)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Subtle)
                            .clickable(role = Role.Button) {
                                emit(PageAction.openMealDetail, entityId = "food_day")
                            }
                            .padding(vertical = GooseSpacing.S4),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            GooseText("Food & meal timing", GooseType.RowTitle, color = tokens.textPrimary)
                            GooseText(
                                text = if (foodUnread) "Food day unread \u2014 open Food to inspect" else "View ${state.dayISO} Food log",
                                role = GooseType.Detail,
                                color = if (foodUnread) tokens.middle else tokens.textSecondary,
                                digits = true,
                            )
                        }
                        GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
                    }

                    if (exclusionsUnread) {
                        GooseText(
                            text = "Rest and sick day exclusions are not loaded yet. Verdict audit waits until exclusions load.",
                            role = GooseType.Detail,
                            color = tokens.middle,
                        )
                    }

                    // Trial note / dictation + Phase advance
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clip(GooseShapes.Control)
                                .background(tokens.sheet)
                                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                                .clickable(role = Role.Button) {
                                    showDayNoteField = !showDayNoteField
                                    emit(PageAction.openQuickNote, entityId = activeTrial.id)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            GooseText("Add day note", GooseType.Button, color = tokens.textPrimary)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clip(GooseShapes.Control)
                                .background(if (canAdvance) tokens.surfaceActionPrimary else tokens.sheet)
                                .clickable(enabled = canAdvance, role = Role.Button) {
                                    emit(
                                        action = PageAction.confirm,
                                        entityId = activeTrial.id,
                                        draftId = "advance_phase",
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            GooseText(if (audit) "Finalize verdict" else "Advance phase", GooseType.Button,
                                color = if (canAdvance) tokens.contentOnActionPrimary else tokens.textSecondary)
                        }
                    }

                    if (showDayNoteField) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(GooseShapes.Control)
                                .background(tokens.sheet)
                                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicTextField(
                                value = dayNoteDraft,
                                onValueChange = { dayNoteDraft = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { contentDescription = "Trial day note" },
                                textStyle = GooseType.Body.copy(color = tokens.textPrimary),
                                cursorBrush = SolidColor(tokens.textPrimary),
                            )
                            Box(
                                modifier = Modifier
                                    .heightIn(min = GooseSpacing.TouchTarget)
                                    .clip(GooseShapes.Control)
                                    .background(tokens.surfaceActionPrimary)
                                    .clickable(enabled = dayNoteDraft.isNotBlank(), role = Role.Button) {
                                        emit(
                                            action = PageAction.save,
                                            entityId = activeTrial.id,
                                            draftId = "trial_note:${dayNoteDraft.trim()}",
                                        )
                                        dayNoteDraft = ""
                                        showDayNoteField = false
                                    }
                                    .padding(horizontal = GooseSpacing.S12),
                                contentAlignment = Alignment.Center,
                            ) {
                                GooseText("Save", GooseType.Choice, color = tokens.contentOnActionPrimary)
                            }
                        }
                    }
                }
            }
        }

        TrialsSectionRule()

        // 3. Starting later Section (`biohack-lab.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(
                    text = "Starting later",
                    role = GooseType.SectionTitle,
                    color = tokens.textPrimary,
                )
                if (startingLaterTrials.isNotEmpty()) {
                    GooseText(
                        text = startingLaterTrials.size.toString(),
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                        digits = true,
                    )
                }
            }

            if (startingLaterTrials.isEmpty()) {
                GooseText(
                    text = "No scheduled trials queued.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
            } else {
                startingLaterTrials.forEachIndexed { idx, item ->
                    if (idx > 0) TrialsFaintDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Subtle)
                            .clickable(role = Role.Button) {
                                emit(PageAction.selectItem, entityId = item.id)
                            }
                            .padding(vertical = GooseSpacing.S8),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText(item.headline, GooseType.RowTitle, color = tokens.textPrimary)
                            GooseText("Tap to review or begin baseline", GooseType.Detail, color = tokens.textSecondary)
                        }
                        GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
                    }
                }
            }
        }

        TrialsSectionRule()

        // 4. Finished Section (`biohack-lab.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(
                    text = "Finished",
                    role = GooseType.SectionTitle,
                    color = tokens.textPrimary,
                )
                if (finishedTrials.isNotEmpty()) {
                    GooseText(
                        text = finishedTrials.size.toString(),
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                        digits = true,
                    )
                }
            }

            if (finishedTrials.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    GooseText("No finished trials", GooseType.RowTitle, color = tokens.textPrimary)
                    GooseText(
                        "Each one is kept here with its result, also when it found no difference.",
                        GooseType.Body,
                        color = tokens.textSecondary,
                    )
                }
            } else {
                finishedTrials.forEachIndexed { idx, item ->
                    if (idx > 0) TrialsFaintDivider()
                    val outcome = state.outcomes[item.id]
                    val summaryLine = buildFinishedSummaryLine(item.phase, outcome?.delta, outcome?.lower, outcome?.upper)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Subtle)
                            .clickable(role = Role.Button) {
                                emit(PageAction.selectItem, entityId = item.id)
                            }
                            .padding(vertical = GooseSpacing.S8),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText(item.headline, GooseType.RowTitle, color = tokens.textPrimary)
                            GooseText(summaryLine, GooseType.Detail, color = tokens.textSecondary, digits = true)
                            if (item.phase == "CONFOUNDED") {
                                outcome?.rationale?.let { GooseText(it, GooseType.Body, color = tokens.textSecondary) }
                            }
                        }
                        GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
                    }
                }
            }
        }

        TrialsSectionRule()

        // 5. Related (`Programs`, `Bloodwork`, `Food`, `Doses`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(
                text = "Related",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            Spacer(Modifier.height(GooseSpacing.S4))
            TrialsRelatedRow(
                title = "Programs",
                valueText = "Open",
                onClick = { emit(PageAction.selectWindow, entityId = "programs") },
            )
            TrialsFaintDivider()
            TrialsRelatedRow(
                title = "Bloodwork",
                valueText = "Open",
                onClick = { emit(PageAction.selectWindow, entityId = "bloodwork") },
            )
            TrialsFaintDivider()
            TrialsRelatedRow(
                title = "Food",
                valueText = if (foodUnread) "Unread" else state.dayISO,
                onClick = { emit(PageAction.openMealDetail, entityId = "food_day") },
            )
            TrialsFaintDivider()
            TrialsRelatedRow(
                title = "Doses",
                valueText = state.dayISO,
                onClick = { emit(PageAction.selectWindow, entityId = "doses") },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrialSetupCaptureCard(
    compound: String,
    doseMgText: String,
    activeDaysText: String,
    washoutDaysText: String,
    endpoint: String,
    existingActiveHeadline: String?,
    awaitingLargeConfirm: Boolean,
    awaitingSupersedeConfirm: Boolean,
    onCompoundChange: (String) -> Unit,
    onDoseChange: (String) -> Unit,
    onActiveDaysChange: (String) -> Unit,
    onWashoutDaysChange: (String) -> Unit,
    onSelectEndpoint: (String) -> Unit,
    onCancel: () -> Unit,
    onRequestFreeze: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner))
            .padding(GooseSpacing.S16)
            .testTag("biohack.trials.setupCard"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText("Freeze a trial protocol", GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(
            "Once frozen, active days, washout days, and outcome cannot drift mid-trial.",
            GooseType.Detail,
            color = tokens.textSecondary,
        )

        SetupTextFieldRow(
            label = "Compound or behaviour",
            value = compound,
            placeholder = "e.g. Melatonin or Late meal cutoff",
            keyboardType = KeyboardType.Text,
            onValueChange = onCompoundChange,
        )
        SetupTextFieldRow(
            label = "Dose (mg, optional)",
            value = doseMgText,
            placeholder = "0.0 for behavioural protocol",
            keyboardType = KeyboardType.Decimal,
            onValueChange = onDoseChange,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            Box(Modifier.weight(1f)) {
                SetupTextFieldRow(
                    label = "Active days",
                    value = activeDaysText,
                    placeholder = "14",
                    keyboardType = KeyboardType.Number,
                    onValueChange = onActiveDaysChange,
                )
            }
            Box(Modifier.weight(1f)) {
                SetupTextFieldRow(
                    label = "Washout days",
                    value = washoutDaysText,
                    placeholder = "7",
                    keyboardType = KeyboardType.Number,
                    onValueChange = onWashoutDaysChange,
                )
            }
        }

        GooseText("Primary outcome", GooseType.Detail, color = tokens.textSecondary)
        val endpoints = listOf(
            "HRV_MS" to "HRV",
            "RHR_BPM" to "Resting HR",
            "DEEP_SLEEP_MIN" to "Deep sleep",
            "RECOVERY_PCT" to "Recovery",
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            endpoints.forEach { (code, label) ->
                val chosen = endpoint == code
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .background(if (chosen) tokens.surfaceActionPrimary else tokens.sheet)
                        .selectable(selected = chosen, role = Role.RadioButton) { onSelectEndpoint(code) }
                        .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(
                        label,
                        GooseType.Choice,
                        color = if (chosen) tokens.contentOnActionPrimary else tokens.textPrimary,
                    )
                }
            }
        }

        if (awaitingLargeConfirm) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.sheet)
                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.middle, GooseShapes.Control)
                    .padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText("Check this dose amount", GooseType.RowTitle, color = tokens.middle)
                GooseText(
                    "$doseMgText mg is above the usual range for ${compound.trim()}. Confirm again to freeze anyway.",
                    GooseType.Detail,
                    color = tokens.textSecondary,
                    digits = true,
                )
            }
        }

        if (awaitingSupersedeConfirm && existingActiveHeadline != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.sheet)
                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.middle, GooseShapes.Control)
                    .padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText("Replace running trial?", GooseType.RowTitle, color = tokens.middle)
                GooseText(
                    "Starting this trial marks $existingActiveHeadline inconclusive so only one trial runs at a time.",
                    GooseType.Detail,
                    color = tokens.textSecondary,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.sheet)
                    .clickable(role = Role.Button, onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) {
                GooseText("Cancel", GooseType.Button, color = tokens.textPrimary)
            }
            val commitLabel = when {
                awaitingSupersedeConfirm -> "Replace & freeze"
                awaitingLargeConfirm -> "Confirm dose & freeze"
                else -> "Freeze protocol"
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .clickable(
                        enabled = compound.isNotBlank() && '|' !in compound && trialDose(doseMgText) != null &&
                            (activeDaysText.trim().ifEmpty { "14" }.toIntOrNull() ?: -1) >= 3 &&
                            (washoutDaysText.trim().ifEmpty { "7" }.toIntOrNull() ?: -1) >= 0,
                        role = Role.Button,
                        onClick = onRequestFreeze,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                GooseText(commitLabel, GooseType.Button, color = tokens.contentOnActionPrimary)
            }
        }
    }
}

@Composable
private fun SetupTextFieldRow(
    label: String,
    value: String,
    placeholder: String,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(label, GooseType.Detail, color = tokens.textSecondary)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .clip(GooseShapes.Control)
                .background(tokens.sheet)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S12),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                GooseText(placeholder, GooseType.Body, color = tokens.textTertiary)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = label },
                textStyle = GooseType.Body.copy(color = tokens.textPrimary),
                cursorBrush = SolidColor(tokens.textPrimary),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            )
        }
    }
}

@Composable
private fun TrialsRelatedRow(
    title: String,
    valueText: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .clip(GooseShapes.Subtle)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
        Row(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(valueText, GooseType.Body, color = tokens.textSecondary, digits = true)
            GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
        }
    }
}

@Composable
private fun TrialsStatusCard(
    title: String,
    detail: String,
    retryLabel: String?,
    onRetry: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .padding(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(detail, GooseType.Body, color = tokens.textSecondary)
        if (retryLabel != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .clickable(role = Role.Button, onClick = onRetry),
                contentAlignment = Alignment.Center,
            ) {
                GooseText(retryLabel, GooseType.Button, color = tokens.contentOnActionPrimary)
            }
        }
    }
}

@Composable
private fun TrialsSectionRule() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.line),
    )
}

@Composable
private fun TrialsFaintDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.faintLine),
    )
}

private fun isRunningTrialPhase(phase: String): Boolean {
    val upper = phase.trim().uppercase(Locale.US)
    return upper == "BASELINE_GATE" ||
        upper == "ACTIVE_STACK" ||
        upper == "WASHOUT" ||
        upper == "VERDICT_AUDIT" ||
        upper == "RUNNING"
}

private fun isStartingLaterPhase(phase: String): Boolean {
    val upper = phase.trim().uppercase(Locale.US)
    return upper == "HYPOTHESIS" ||
        upper == "PROPOSED" ||
        upper == "SCHEDULED" ||
        upper == "STARTING_LATER"
}

private fun humanTrialPhaseLabel(phase: String): String = when (phase.trim().uppercase(Locale.US)) {
    "HYPOTHESIS" -> "Phase 1 of 5 \u00B7 Frozen hypothesis"
    "BASELINE_GATE" -> "Phase 2 of 5 \u00B7 Baseline gate"
    "ACTIVE_STACK" -> "Phase 3 of 5 \u00B7 Active stack"
    "WASHOUT" -> "Phase 4 of 5 \u00B7 Washout"
    "VERDICT_AUDIT" -> "Phase 5 of 5 \u00B7 Verdict audit"
    else -> phase
}

private fun buildFinishedSummaryLine(
    verdictCode: String,
    delta: Double?,
    lower: Double?,
    upper: Double?,
): String {
    val verdictWord = when (verdictCode.trim().uppercase(Locale.US)) {
        "CONFOUNDED" -> return "No reliable conclusion"
        "NEGATIVE" -> "Did not support the hypothesis"
        "CONFIRMED", "KEEP" -> "Difference confirmed"
        "REFUTED", "DROP" -> "No clear difference"
        "INCONCLUSIVE", "EXTEND" -> "Inconclusive / superseded"
        else -> verdictCode
    }
    return if (delta != null && lower != null && upper != null) {
        String.format(Locale.US, "%s \u00B7 %+.1f (95%% CI %+.1f to %+.1f)", verdictWord, delta, lower, upper)
    } else if (delta != null) {
        String.format(Locale.US, "%s \u00B7 %+.1f", verdictWord, delta)
    } else {
        verdictWord
    }
}

private fun suggestProtocolWindowDays(compoundInput: String): Pair<Int, Int> {
    val lower = compoundInput.trim().lowercase(Locale.US)
    return when {
        lower.contains("semaglutide") -> 31 to 37
        lower.contains("tirzepatide") -> 22 to 26
        lower.contains("creatine") -> 28 to 30
        lower.contains("caffeine") -> 14 to 2
        lower.contains("melatonin") || lower.contains("theanine") -> 14 to 1
        else -> 14 to 7
    }
}

private fun trialDose(text: String): Double? =
    if (text.isBlank()) 0.0 else text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

private fun isUnusuallyLargeTrialDose(compoundInput: String, doseMg: Double): Boolean {
    if (doseMg <= 0.0) return false
    val lower = compoundInput.trim().lowercase(Locale.US)
    return when {
        lower.contains("melatonin") -> doseMg > 10.0
        lower.contains("semaglutide") -> doseMg >= 20.0
        lower.contains("tirzepatide") -> doseMg > 25.0
        lower.contains("caffeine") -> doseMg > 600.0
        else -> doseMg > 5_000.0
    }
}
