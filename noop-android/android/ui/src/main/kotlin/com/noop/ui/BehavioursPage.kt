package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.noop.readmodel.BehaviourImpactPreviews
import com.noop.readmodel.BehaviourImpactRequest
import com.noop.readmodel.BehavioursIntent
import com.noop.readmodel.BehavioursState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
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
import kotlin.math.floor

/**
 * Design B Journal Behaviours renderer (`DC-P3FBW-181`, Screen Row 4).
 *
 * Pure `:ui` composable consuming immutable [BehavioursState] and emitting typed [BehavioursIntent]
 * actions. The host (`JournalHost` / `BehavioursBindings`) mounts the journal header, date stepper,
 * and `Doses | Food | Behaviours` segmented tabs once above this page body.
 */
@Composable
public fun BehavioursPage(
    state: BehavioursState,
    send: (BehavioursIntent) -> Unit,
) {
    BehavioursContent(
        state, send,
        Modifier.fillMaxWidth().background(GooseTheme.tokens.page)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = GooseSpacing.PageMargin)
            .padding(top = GooseSpacing.S16, bottom = GooseSpacing.DockedPageClearance),
        standalone = true,
    )
}

/** A lazy page supplies the scrolling viewport, page margins and bottom clearance. */
@Composable
public fun BehavioursContent(
    state: BehavioursState,
    send: (BehavioursIntent) -> Unit,
    modifier: Modifier = Modifier,
    standalone: Boolean = false,
    previews: BehaviourImpactPreviews? = BehaviourImpactPreviews(null, emptyMap()),
) {
    val tokens = GooseTheme.tokens
    var showAddQuestion by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    var customTitleDraft by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var customIsNumeric by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    var customUnitDraft by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var showNoteComposer by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    var noteDraft by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var editingNumericId by rememberSaveable(state.dayISO) { mutableStateOf<String?>(null) }
    var numericTextDraft by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var confirmingNumericClearId by rememberSaveable(state.dayISO) { mutableStateOf<String?>(null) }
    var selectedEffectIdx by rememberSaveable(state.dayISO) { mutableIntStateOf(0) }
    var showEffectPicker by rememberSaveable(state.dayISO) { mutableStateOf(false) }

    val sourceValue = state.source
    val nextPromptId = state.nextId
    val isLoading = "loading" in state.missingReasons || sourceValue == "loading"
    val failureReason = state.missingReasons.firstOrNull { reason ->
        reason == "unavailable" ||
            reason == "failed" ||
            reason == "stale" ||
            reason == "corrupt_catalog" ||
            reason == "restart_required" ||
            reason.startsWith("error:")
    }

    fun emit(
        action: PageAction,
        entityId: String? = null,
        selectedEpochSec: Long? = null,
        draftId: String? = null,
        operationId: String? = null,
    ) {
        send(
            BehavioursIntent(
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

    val hiddenLookup = state.hiddenIds.mapTo(HashSet()) { it.trim().lowercase(Locale.US) }
    val derivedLookup = state.derivedIds.mapTo(HashSet()) { it.trim().lowercase(Locale.US) }
    // A numeric reading of 0 or 1 still uses the numeric editor and clear action.
    val numericIds = state.missingReasons.filter { it.startsWith("numeric:") }
        .mapTo(HashSet()) { it.removePrefix("numeric:") }
    val defaultLookup = state.defaultIds.mapTo(HashSet()) { it.substringBefore('=').trim().lowercase(Locale.US) }

    val visibleIndices = state.orderedIds.indices.filter { idx ->
        val norm = state.orderedIds[idx].trim().lowercase(Locale.US)
        norm !in hiddenLookup
    }

    val remaining = (state.total - state.answered).coerceAtLeast(0)
    val dayNoteSummary = state.missingReasons
        .firstOrNull { it.startsWith("note:") }
        ?.removePrefix("note:")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    val required = BehaviourImpactRequest.NIGHTS_PER_ARM

    val activeEffectIndex = if (visibleIndices.isEmpty()) -1 else selectedEffectIdx.coerceIn(0, visibleIndices.lastIndex)
    val activeEffectId = if (activeEffectIndex >= 0) state.orderedIds[visibleIndices[activeEffectIndex]] else "Did you eat close to bedtime?"
    val activeEffectLabel = if (activeEffectIndex >= 0) {
        state.labels.getOrNull(visibleIndices[activeEffectIndex]) ?: activeEffectId
    } else {
        "Late meal"
    }

    Column(
        modifier = modifier.fillMaxWidth().testTag("journal.behaviours.page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            BehavioursStatusCard(
                title = "Loading behaviours",
                detail = "Reading catalogue and day responses for ${state.dayISO}.",
                actionLabel = null,
                onAction = {},
            )
            return@Column
        }

        if (failureReason != null) {
            val detail = when (failureReason) {
                "corrupt_catalog" -> "Saved journal catalogue could not be read. Defaults and writes are paused."
                "stale" -> "This day changed in the background. Reload to see the current answers."
                "restart_required" -> "A backup restore finished. Restart Goose before changing answers."
                else -> "Goose could not load the behaviours for ${state.dayISO}."
            }
            BehavioursStatusCard(
                title = "Behaviours unavailable",
                detail = detail,
                actionLabel = "Retry",
                onAction = { emit(PageAction.retry) },
            )
        }

        // 1. Hero Figure Block (`23-journal-behaviours.png` / `23b-journal-behaviours-empty.png`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(
                    text = "Answered today",
                    role = GooseType.Body,
                    color = tokens.textPrimary,
                )
                GooseText(
                    text = "$remaining left to answer",
                    role = GooseType.Detail,
                    color = tokens.textSecondary,
                    digits = true,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseDotMatrixText(
                        text = state.answered.toString(),
                        style = GooseType.HeroTile,
                        color = tokens.textPrimary,
                        semanticText = "${state.answered} of ${state.total} answered",
                        testTag = "journal.behaviours.answeredFigure",
                    )
                    GooseText(
                        text = "of ${state.total}",
                        role = GooseType.FigureUnit,
                        color = tokens.textSecondary,
                        modifier = Modifier.padding(bottom = GooseSpacing.S4),
                        digits = true,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    GooseText(
                        text = "Last ${BehaviourImpactRequest.HISTORY_DAYS} days",
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                    )
                    GooseText(
                        text = when (val days = previews?.answeredDays) {
                            null -> if (previews == null) "Loading…" else "History unavailable"
                            1 -> "1 day with answers"
                            else -> "$days days with answers"
                        },
                        role = GooseType.Body,
                        color = tokens.textPrimary,
                        digits = true,
                    )
                    GooseText(
                        text = "Results need $required yes, $required no",
                        role = GooseType.Detail,
                        color = tokens.textTertiary,
                    )
                }
            }
        }

        BehavioursSectionRule()

        // 2. Check-in Section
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
                    text = "Check-in",
                    role = GooseType.SectionTitle,
                    color = tokens.textPrimary,
                )
                if (state.defaultIds.isNotEmpty() && remaining > 0 && failureReason == null) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button) {
                                emit(PageAction.confirm, draftId = "apply_defaults")
                            }
                            .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseText(
                            text = "Apply defaults",
                            role = GooseType.Choice,
                            color = tokens.contentDoor,
                        )
                    }
                }
            }

            if (visibleIndices.isEmpty()) {
                GooseText(
                    text = "No manual questions active for this day.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
            } else {
                visibleIndices.forEachIndexed { pos, idx ->
                    val canonical = state.orderedIds[idx]
                    val label = state.labels.getOrNull(idx) ?: canonical
                    val answer = state.answers.getOrNull(idx)
                    val normId = canonical.trim().lowercase(Locale.US)
                    val isNumericRow = canonical in numericIds || isNumericBehaviourRow(canonical, label, answer)
                    val isNextPrompt = nextPromptId != null && nextPromptId == canonical
                    val hasDefault = normId in defaultLookup

                    key(canonical) {
                        if (pos > 0) BehavioursFaintDivider()
                        if (isNumericRow) {
                            NumericBehaviourRow(
                                canonical = canonical,
                                label = label,
                                currentValue = answer,
                                unitHint = extractNumericUnitHint(label),
                                enabled = failureReason == null,
                                isEditingInline = editingNumericId == canonical,
                                inlineText = if (editingNumericId == canonical) numericTextDraft else "",
                                confirmingClear = confirmingNumericClearId == canonical,
                                onStep = { nextVal ->
                                    confirmingNumericClearId = null
                                    editingNumericId = null
                                    if (nextVal == null) {
                                        emit(PageAction.delete, entityId = canonical, draftId = "clear:numeric")
                                    } else {
                                        emit(
                                            PageAction.save,
                                            entityId = canonical,
                                            draftId = "numeric:${formatBehaviourDecimal(nextVal)}",
                                        )
                                    }
                                },
                                onOpenInlineEdit = {
                                    confirmingNumericClearId = null
                                    editingNumericId = canonical
                                    numericTextDraft = answer?.let(::formatBehaviourDecimal).orEmpty()
                                },
                                onInlineTextChange = { numericTextDraft = it },
                                onCommitInlineEdit = {
                                    val parsed = numericTextDraft.trim().toDoubleOrNull()
                                    if (parsed != null && parsed.isFinite() && parsed >= 0.0) {
                                        editingNumericId = null
                                        emit(
                                            PageAction.save,
                                            entityId = canonical,
                                            draftId = "numeric:${formatBehaviourDecimal(parsed)}",
                                        )
                                    } else if (numericTextDraft.isBlank() && answer != null) {
                                        editingNumericId = null
                                        confirmingNumericClearId = canonical
                                    } else {
                                        editingNumericId = null
                                    }
                                },
                                onRequestClear = { confirmingNumericClearId = canonical },
                                onCancelClear = { confirmingNumericClearId = null },
                            )
                        } else {
                            BooleanBehaviourRow(
                                canonical = canonical,
                                label = label,
                                answer = answer,
                                isNext = isNextPrompt,
                                hasDefault = hasDefault,
                                enabled = failureReason == null,
                                onSelectYes = {
                                    val currentlyYes = answer != null && answer > 0.0
                                    if (currentlyYes) {
                                        emit(PageAction.delete, entityId = canonical, draftId = "clear:bool")
                                    } else {
                                        emit(PageAction.save, entityId = canonical, draftId = "bool:true")
                                    }
                                },
                                onSelectNo = {
                                    val currentlyNo = answer != null && answer <= 0.0
                                    if (currentlyNo) {
                                        emit(PageAction.delete, entityId = canonical, draftId = "clear:bool")
                                    } else {
                                        emit(PageAction.save, entityId = canonical, draftId = "bool:false")
                                    }
                                },
                            )
                        }
                    }
                }
            }

            BehavioursFaintDivider()

            // `+ Add question` quiet action + optional inline composer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .clickable(enabled = failureReason == null, role = Role.Button) {
                            showAddQuestion = !showAddQuestion
                            emit(PageAction.edit, draftId = "add_custom")
                        }
                        .padding(vertical = GooseSpacing.S8)
                        .testTag("journal.behaviours.addQuestion"),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    GooseText(
                        text = "+ Add question",
                        role = GooseType.RowTitle,
                        color = tokens.textSecondary,
                    )
                }

                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .clickable(enabled = failureReason == null, role = Role.Button) {
                            showNoteComposer = !showNoteComposer
                            emit(PageAction.openQuickNote, entityId = "dictate_checkin")
                        }
                        .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S8),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    GooseText(
                        text = "Quick note",
                        role = GooseType.Choice,
                        color = tokens.contentDoor,
                    )
                }
            }

            if (showAddQuestion) {
                AddCustomQuestionPane(
                    titleText = customTitleDraft,
                    isNumeric = customIsNumeric,
                    unitText = customUnitDraft,
                    onTitleChange = { customTitleDraft = it },
                    onToggleKind = { customIsNumeric = it },
                    onUnitChange = { customUnitDraft = it },
                    onCancel = {
                        showAddQuestion = false
                        customTitleDraft = ""
                        customUnitDraft = ""
                    },
                    onSave = {
                        val trimmed = customTitleDraft.trim()
                        if (trimmed.isNotEmpty()) {
                            val kindSpec = if (customIsNumeric) {
                                "custom:numeric:${customUnitDraft.trim()}"
                            } else {
                                "custom:bool"
                            }
                            emit(PageAction.confirm, entityId = trimmed, draftId = kindSpec)
                            showAddQuestion = false
                            customTitleDraft = ""
                            customUnitDraft = ""
                        }
                    },
                )
            }

            if (showNoteComposer) {
                QuickCheckInNotePane(
                    text = noteDraft,
                    hasExistingNote = dayNoteSummary != null,
                    onTextChange = { noteDraft = it },
                    onCancel = { showNoteComposer = false },
                    onClear = {
                        emit(PageAction.delete, entityId = "daily_note", draftId = "clear:note")
                        showNoteComposer = false
                        noteDraft = ""
                    },
                    onConfirm = {
                        val clean = noteDraft.trim()
                        if (clean.isNotEmpty()) {
                            emit(PageAction.confirm, entityId = "daily_note", draftId = "note:$clean")
                            showNoteComposer = false
                            noteDraft = ""
                        }
                    },
                )
            }
        }

        BehavioursSectionRule()

        // 3. Doses today (`Auto from Doses` read-only provenance, or empty `Not logged` matching `23b`)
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
                    text = "Doses today",
                    role = GooseType.SectionTitle,
                    color = tokens.textPrimary,
                )
                if (state.derivedIds.isNotEmpty()) {
                    GooseText(
                        text = state.derivedIds.size.toString(),
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                        digits = true,
                    )
                }
            }

            if (state.derivedIds.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .padding(vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        GooseText(
                            text = "Doses",
                            role = GooseType.RowTitle,
                            color = tokens.textPrimary,
                        )
                        GooseText(
                            text = "Not logged",
                            role = GooseType.Detail,
                            color = tokens.textSecondary,
                        )
                    }
                    GooseText(
                        text = "\u2014",
                        role = GooseType.Value,
                        color = tokens.textTertiary,
                    )
                }
            } else {
                state.derivedIds.forEachIndexed { idx, rawDerived ->
                    if (idx > 0) BehavioursFaintDivider()
                    val parts = rawDerived.split('|')
                    val derivedId = parts.firstOrNull().orEmpty()
                    val displayTitle = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                        ?: formatDerivedCompoundTitle(derivedId)
                    val subtitle = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Auto from Doses"
                    val amountText = parts.getOrNull(3)?.takeIf { it.isNotBlank() } ?: "Auto from Doses"
                    val dotColor = compoundDotColor(derivedId, idx)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Subtle)
                            .clickable(role = Role.Button) {
                                emit(PageAction.selectItem, entityId = derivedId)
                            }
                            .padding(vertical = GooseSpacing.S8),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                GooseText(
                                    text = displayTitle,
                                    role = GooseType.RowTitle,
                                    color = tokens.textPrimary,
                                )
                                GooseText(
                                    text = subtitle,
                                    role = GooseType.Detail,
                                    color = tokens.textSecondary,
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseText(
                                text = amountText,
                                role = GooseType.Value,
                                color = tokens.textPrimary,
                                digits = true,
                            )
                            GooseText(
                                text = "\u203A",
                                role = GooseType.RowTitle,
                                color = tokens.textTertiary,
                            )
                        }
                    }
                }
            }
        }

        BehavioursSectionRule()

        // 4. Effect of <selected behaviour> (`23-journal-behaviours.png` 4 biometric outcome rows)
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
                    text = effectSectionHeading(activeEffectLabel),
                    role = GooseType.SectionTitle,
                    color = tokens.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (visibleIndices.size > 1) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button) {
                                showEffectPicker = !showEffectPicker
                            }
                            .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S8),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        GooseText(
                            text = "Change \u25BE",
                            role = GooseType.Choice,
                            color = tokens.textSecondary,
                        )
                    }
                }
            }

            if (showEffectPicker && visibleIndices.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip( androidx.compose.foundation.shape.RoundedCornerShape(GooseRadius.cardCorner) )
                        .background(tokens.raised)
                        .padding(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    visibleIndices.forEachIndexed { choicePos, idx ->
                        val choiceLabel = state.labels.getOrNull(idx) ?: state.orderedIds[idx]
                        val chosen = choicePos == activeEffectIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clip(GooseShapes.Control)
                                .selectable(selected = chosen, role = Role.RadioButton) {
                                    selectedEffectIdx = choicePos
                                    showEffectPicker = false
                                }
                                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseText(
                                text = choiceLabel,
                                role = GooseType.RowTitle,
                                color = if (chosen) tokens.textPrimary else tokens.textSecondary,
                            )
                            if (chosen) {
                                GooseText(
                                    text = "Selected",
                                    role = GooseType.Detail,
                                    color = tokens.good,
                                )
                            }
                        }
                    }
                }
            }

            BehaviourImpactRequest.outcomes.forEachIndexed { idx, (title, outcomeWire) ->
                if (idx > 0) BehavioursFaintDivider()
                val impact = previews?.byQuestion?.get(activeEffectId)?.get(outcomeWire)
                val progressCount = impact?.let { minOf(it.exposed, it.comparison) }
                val progressSubtitle = when {
                    previews == null -> "Loading…"
                    impact == null || progressCount == null -> "Comparison unavailable"
                    else -> {
                        val status = if (progressCount >= required) "Open comparison" else "$progressCount of $required"
                        val interval = when {
                            impact.exposed == 0 && impact.comparison == 0 -> ""
                            impact.lagDays == 0 -> " · Same day"
                            impact.lagDays == 1 -> " · Next day"
                            else -> " · ${impact.lagDays} days later"
                        }
                        "${impact.exposed} yes, ${impact.comparison} no · $status$interval"
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Subtle)
                        .then(if (impact == null) Modifier.semantics {
                            contentDescription = "$title: $progressSubtitle"
                        } else Modifier)
                        .clickable(enabled = activeEffectIndex >= 0, role = Role.Button) {
                            emit(
                                action = PageAction.compare,
                                entityId = "$activeEffectId|$outcomeWire",
                            )
                        }
                        .padding(vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 36.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText(
                                text = title,
                                role = GooseType.RowTitle,
                                color = tokens.textPrimary,
                            )
                            GooseText(
                                text = progressSubtitle,
                                role = GooseType.Detail,
                                color = tokens.textSecondary,
                                digits = true,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseText(
                                text = "\u2014",
                                role = GooseType.Value,
                                color = tokens.textTertiary,
                            )
                            GooseText(
                                text = "\u203A",
                                role = GooseType.RowTitle,
                                color = tokens.textTertiary,
                            )
                        }
                    }
                    if (progressCount != null) GooseMeter(
                        model = MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf((progressCount.toDouble() / required).coerceIn(0.0, 1.0)),
                            domain = 0.0..1.0,
                            signal = Signal.Neutral,
                            spoken = "$title: $progressSubtitle",
                            height = GooseSpacing.TrackThin,
                        ),
                    )
                }
            }
        }

        BehavioursSectionRule()

        // 5. Related (`Day note`, `Day clock` via `PageAction.openTimeline` for `DC-P3FBW-526`, `Trials`)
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
            RelatedDoorRow(
                title = "Day note",
                valueText = dayNoteSummary ?: "None",
                testTag = "journal.behaviours.related.dayNote",
                onClick = {
                    if (noteDraft.isEmpty() && dayNoteSummary != null) {
                        noteDraft = dayNoteSummary
                    }
                    showNoteComposer = true
                    emit(PageAction.openQuickNote, entityId = "daily_note")
                },
            )
            BehavioursFaintDivider()
            RelatedDoorRow(
                title = "Day clock",
                valueText = "Open",
                testTag = "journal.behaviours.related.dayClock",
                onClick = {
                    emit(PageAction.openTimeline, entityId = "day_clock")
                },
            )
            // The Journal host supplies Trials alongside Behaviour impact.
            if (standalone) {
                BehavioursFaintDivider()
                RelatedDoorRow(
                    title = "Trials",
                    valueText = "Open",
                    testTag = "journal.behaviours.related.trials",
                    onClick = {
                        emit(PageAction.selectWindow, entityId = "trials")
                    },
                )
            }
        }
    }
}

@Composable
private fun BooleanBehaviourRow(
    canonical: String,
    label: String,
    answer: Double?,
    isNext: Boolean,
    hasDefault: Boolean,
    enabled: Boolean,
    onSelectYes: () -> Unit,
    onSelectNo: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val answeredYes = answer?.let { it > 0.0 }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .padding(vertical = GooseSpacing.S4),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(
                text = label,
                role = GooseType.RowTitle,
                color = tokens.textPrimary,
            )
            if (hasDefault && answer == null) {
                GooseText(
                    text = "Has recurring default",
                    role = GooseType.Detail,
                    color = tokens.textTertiary,
                )
            } else if (isNext && answer == null) {
                GooseText(
                    text = "Next unanswered",
                    role = GooseType.Detail,
                    color = tokens.textTertiary,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnswerChoicePill(
                text = "Yes",
                selected = answeredYes == true,
                enabled = enabled,
                spoken = "$label: Yes${if (answeredYes == true) ", selected. Tap again to clear" else ""}",
                testTag = "journal.behaviours.yes.$canonical",
                onClick = onSelectYes,
            )
            AnswerChoicePill(
                text = "No",
                selected = answeredYes == false,
                enabled = enabled,
                spoken = "$label: No${if (answeredYes == false) ", selected. Tap again to clear" else ""}",
                testTag = "journal.behaviours.no.$canonical",
                onClick = onSelectNo,
            )
        }
    }
}

@Composable
private fun AnswerChoicePill(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    spoken: String,
    testTag: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val background = if (selected) tokens.surfaceActionPrimary else tokens.raised
    val ink = if (selected) tokens.contentOnActionPrimary else tokens.textPrimary
    Box(
        modifier = Modifier
            .widthIn(min = 56.dp)
            .heightIn(min = GooseSpacing.TouchTarget)
            .clip(GooseShapes.Control)
            .background(background)
            .border(
                width = GooseSpacing.SurfaceHairlineWidth,
                color = if (selected) tokens.surfaceActionPrimary else tokens.line,
                shape = GooseShapes.Control,
            )
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics { contentDescription = spoken }
            .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        GooseText(
            text = text,
            role = GooseType.Choice,
            color = ink,
        )
    }
}

@Composable
private fun NumericBehaviourRow(
    canonical: String,
    label: String,
    currentValue: Double?,
    unitHint: String?,
    enabled: Boolean,
    isEditingInline: Boolean,
    inlineText: String,
    confirmingClear: Boolean,
    onStep: (Double?) -> Unit,
    onOpenInlineEdit: () -> Unit,
    onInlineTextChange: (String) -> Unit,
    onCommitInlineEdit: () -> Unit,
    onRequestClear: () -> Unit,
    onCancelClear: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val formattedValue = currentValue?.let { value ->
        val num = formatBehaviourDecimal(value)
        if (!unitHint.isNullOrBlank()) "$num $unitHint" else num
    } ?: "\u2014"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(
                text = label,
                role = GooseType.RowTitle,
                color = tokens.textPrimary,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = GooseSpacing.S12),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepperButton(
                    symbol = "\u2212",
                    spoken = "Decrease $label",
                    enabled = enabled && currentValue != null,
                    onClick = {
                        val existing = currentValue ?: return@StepperButton
                        val next = existing - 1.0
                        if (next <= 0.0) onRequestClear() else onStep(next)
                    },
                )
                Box(
                    modifier = Modifier
                        .widthIn(min = 52.dp)
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .clickable(enabled = enabled, role = Role.Button, onClick = onOpenInlineEdit)
                        .padding(horizontal = GooseSpacing.S8),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(
                        text = formattedValue,
                        role = GooseType.Value,
                        color = if (currentValue != null) tokens.textPrimary else tokens.textTertiary,
                        digits = true,
                    )
                }
                StepperButton(
                    symbol = "+",
                    spoken = "Increase $label",
                    enabled = enabled,
                    onClick = {
                        val next = (currentValue ?: 0.0) + 1.0
                        onStep(next)
                    },
                )
            }
        }

        if (isEditingInline) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.raised)
                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = inlineText,
                    onValueChange = onInlineTextChange,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "$label numeric value" },
                    textStyle = GooseType.Value.copy(color = tokens.textPrimary),
                    cursorBrush = SolidColor(tokens.textPrimary),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                if (currentValue != null) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button, onClick = onRequestClear)
                            .padding(horizontal = GooseSpacing.S8),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseText("Clear", GooseType.Choice, color = tokens.low)
                    }
                }
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceActionPrimary)
                        .clickable(role = Role.Button, onClick = onCommitInlineEdit)
                        .padding(horizontal = GooseSpacing.S12),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText("Save", GooseType.Choice, color = tokens.contentOnActionPrimary)
                }
            }
        }

        if (confirmingClear) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.raised)
                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(
                    text = "Clear recorded value for $label?",
                    role = GooseType.Detail,
                    color = tokens.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button, onClick = onCancelClear)
                            .padding(horizontal = GooseSpacing.S8),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseText("Keep", GooseType.Choice, color = tokens.textPrimary)
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .clickable(role = Role.Button) { onStep(null) }
                            .padding(horizontal = GooseSpacing.S8),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseText("Clear", GooseType.Choice, color = tokens.low)
                    }
                }
            }
        }
    }
}

@Composable
private fun StepperButton(
    symbol: String,
    spoken: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .size(GooseSpacing.TouchTarget)
            .clip(GooseShapes.Control)
            .background(tokens.raised)
            .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = spoken },
        contentAlignment = Alignment.Center,
    ) {
        GooseText(
            text = symbol,
            role = GooseType.RowTitle,
            color = if (enabled) tokens.textPrimary else tokens.textTertiary,
        )
    }
}

@Composable
private fun AddCustomQuestionPane(
    titleText: String,
    isNumeric: Boolean,
    unitText: String,
    onTitleChange: (String) -> Unit,
    onToggleKind: (Boolean) -> Unit,
    onUnitChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .padding(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText("New check-in question", GooseType.RowTitle, color = tokens.textPrimary)
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            GooseText("Question or label", GooseType.Detail, color = tokens.textSecondary)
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
                if (titleText.isEmpty()) {
                    GooseText("e.g. Breathwork or Cold plunge", GooseType.Body, color = tokens.textTertiary)
                }
                BasicTextField(
                    value = titleText,
                    onValueChange = onTitleChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Question or label" },
                    textStyle = GooseType.Body.copy(color = tokens.textPrimary),
                    cursorBrush = SolidColor(tokens.textPrimary),
                    singleLine = true,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            AnswerChoicePill(
                text = "Yes / No",
                selected = !isNumeric,
                enabled = true,
                spoken = "Answer type Yes or No",
                testTag = "journal.behaviours.customKind.bool",
                onClick = { onToggleKind(false) },
            )
            AnswerChoicePill(
                text = "Number",
                selected = isNumeric,
                enabled = true,
                spoken = "Answer type Number",
                testTag = "journal.behaviours.customKind.numeric",
                onClick = { onToggleKind(true) },
            )
        }
        if (isNumeric) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseText("Unit (optional)", GooseType.Detail, color = tokens.textSecondary)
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
                    if (unitText.isEmpty()) {
                        GooseText("min, mg, sessions", GooseType.Body, color = tokens.textTertiary)
                    }
                    BasicTextField(
                        value = unitText,
                        onValueChange = onUnitChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Unit" },
                        textStyle = GooseType.Body.copy(color = tokens.textPrimary),
                        cursorBrush = SolidColor(tokens.textPrimary),
                        singleLine = true,
                    )
                }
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
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .clickable(enabled = titleText.isNotBlank(), role = Role.Button, onClick = onSave),
                contentAlignment = Alignment.Center,
            ) {
                GooseText("Add question", GooseType.Button, color = tokens.contentOnActionPrimary)
            }
        }
    }
}

@Composable
private fun QuickCheckInNotePane(
    text: String,
    hasExistingNote: Boolean,
    onTextChange: (String) -> Unit,
    onCancel: () -> Unit,
    onClear: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .padding(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText("Day note & check-in sentence", GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(
            "Type or dictate a sentence to review proposals or save a day note.",
            GooseType.Detail,
            color = tokens.textSecondary,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clip(GooseShapes.Control)
                .background(tokens.sheet)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(GooseSpacing.S12),
            contentAlignment = Alignment.TopStart,
        ) {
            if (text.isEmpty()) {
                GooseText("e.g. 2 coffees before noon, sauna 20m", GooseType.Body, color = tokens.textTertiary)
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Day note text" },
                textStyle = GooseType.Body.copy(color = tokens.textPrimary),
                cursorBrush = SolidColor(tokens.textPrimary),
            )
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
            if (hasExistingNote) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .background(tokens.sheet)
                        .clickable(role = Role.Button, onClick = onClear),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText("Clear note", GooseType.Button, color = tokens.low)
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .clickable(enabled = text.isNotBlank(), role = Role.Button, onClick = onConfirm),
                contentAlignment = Alignment.Center,
            ) {
                GooseText("Review & save", GooseType.Button, color = tokens.contentOnActionPrimary)
            }
        }
    }
}

@Composable
private fun RelatedDoorRow(
    title: String,
    valueText: String,
    testTag: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GooseSpacing.TouchTarget)
            .clip(GooseShapes.Subtle)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = GooseSpacing.S8)
            .testTag(testTag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseText(
            text = title,
            role = GooseType.RowTitle,
            color = tokens.textPrimary,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(
                text = valueText,
                role = GooseType.Body,
                color = tokens.textSecondary,
            )
            GooseText(
                text = "\u203A",
                role = GooseType.RowTitle,
                color = tokens.textTertiary,
            )
        }
    }
}

@Composable
private fun BehavioursStatusCard(
    title: String,
    detail: String,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .padding(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(detail, GooseType.Body, color = tokens.textSecondary)
        if (actionLabel != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .clickable(role = Role.Button, onClick = onAction),
                contentAlignment = Alignment.Center,
            ) {
                GooseText(actionLabel, GooseType.Button, color = tokens.contentOnActionPrimary)
            }
        }
    }
}

@Composable
private fun BehavioursSectionRule() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.line),
    )
}

@Composable
private fun BehavioursFaintDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.faintLine),
    )
}

private fun isNumericBehaviourRow(canonical: String, label: String, answer: Double?): Boolean {
    if (answer != null && answer != 0.0 && answer != 1.0) return true
    val lower = "$canonical $label".lowercase(Locale.US)
    return lower.contains("breathwork") ||
        lower.contains("(mg)") ||
        lower.contains("(min)") ||
        lower.contains("(g)") ||
        lower.contains("(units)")
}

private fun extractNumericUnitHint(label: String): String? {
    val open = label.lastIndexOf('(')
    val close = label.lastIndexOf(')')
    if (open >= 0 && close > open + 1) {
        return label.substring(open + 1, close).trim().takeIf { it.length <= 10 }
    }
    return null
}

private fun formatBehaviourDecimal(value: Double): String {
    if (!value.isFinite()) return "0"
    return if (value == floor(value)) value.toLong().toString()
    else String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
}

private fun formatDerivedCompoundTitle(id: String): String = when (id.trim().lowercase(Locale.US)) {
    "caffeine" -> "Caffeine"
    "alcohol", "ethanol" -> "Alcohol"
    "magnesium" -> "Magnesium"
    "melatonin" -> "Melatonin"
    "nicotine" -> "Nicotine"
    "glp1" -> "GLP-1"
    else -> id.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.US) }
}

@Composable
private fun compoundDotColor(id: String, index: Int): Color {
    val tokens = GooseTheme.tokens
    val lower = id.trim().lowercase(Locale.US)
    return when {
        lower.contains("caffeine") -> tokens.core21.sigCaffeine
        lower.contains("sema") || lower.contains("glp") || lower.contains("tirz") -> tokens.core21.sigSema
        lower.contains("melatonin") -> tokens.core21.sigMelatonin
        index % 2 == 0 -> tokens.core21.sigOxygen
        else -> tokens.core21.sigMint
    }
}

private fun effectSectionHeading(label: String): String {
    val clean = label.trim().trimEnd('?')
    if (clean.isEmpty()) return "Effect on recovery"
    val lower = clean.lowercase(Locale.US)
    return when {
        lower == "late meal" || lower.startsWith("late meal") -> "Effect of a late meal"
        lower.startsWith("did you ") -> "Effect of ${clean.substring(8)}"
        else -> "Effect of ${clean.replaceFirstChar { it.lowercase(Locale.US) }}"
    }
}
