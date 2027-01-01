package com.noop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.readmodel.PageAction
import com.noop.readmodel.QuickNoteIntent
import com.noop.readmodel.QuickNoteState
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.SpineShapes
import com.noop.ui.designsystem.components.GooseText
import kotlinx.coroutines.launch

/**
 * Design B Quick Note multi-domain composer & review page (`DC-P3FBW-009`, Screen Row 20,
 * render `concierge-composer.png`).
 *
 * Module invariant: strictly `:design` + `:readmodel` only.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
public fun QuickNotePage(
    state: QuickNoteState,
    send: (QuickNoteIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val draftId = state.draftId
    var noteDraft by rememberSaveable(state.dayISO, state.note) { mutableStateOf(state.note) }
    val noteFocus = remember { FocusRequester() }
    val noteBox = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val count = state.itemIds.size

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.sheet)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("quick_note_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(
                text = "What you took, ate or did",
                role = GooseType.Body,
                color = tokens.textSecondary,
            )

            // Recessed dark note input box matching `concierge-composer.png`
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(noteBox)
                    .heightIn(min = 96.dp)
                    .clip(GooseShapes.Slab)
                    .background(tokens.page)
                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Slab)
                    .padding(GooseSpacing.S16),
            ) {
                if (noteDraft.isEmpty()) {
                    GooseText(
                        text = "e.g. 120 mg caffeine and Greek yoghurt after lunch",
                        role = GooseType.RowTitle,
                        color = tokens.textTertiary,
                    )
                }
                BasicTextField(
                    value = noteDraft,
                    readOnly = !state.editable,
                    onValueChange = { updated ->
                        noteDraft = updated
                        send(
                            QuickNoteIntent(
                                PageAction.edit,
                                state.generation,
                                state.dayISO,
                                null,
                                null,
                                updated,
                                null,
                            ),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(noteFocus)
                        .semantics { contentDescription = "Quick note text" },
                    textStyle = GooseType.RowTitle.copy(color = tokens.textPrimary),
                    cursorBrush = SolidColor(tokens.textPrimary),
                )
            }
        }

        // Parsed Items (`Goose read <n>`)
        if (count > 0) {
            Column(modifier = Modifier.fillMaxWidth()) {
                FoodSectionHeader(
                    title = "Goose read",
                    count = count,
                    actionLabel = null,
                    onAction = null,
                )
                Spacer(Modifier.height(GooseSpacing.S8))

                state.itemIds.forEachIndexed { idx, itemId ->
                    val kind = state.itemKinds.getOrNull(idx) ?: "food"
                    val label = state.evidenceLabels.getOrNull(idx) ?: itemId
                    val dotColor = when (kind) {
                        "dose" -> tokens.sigCaffeine
                        "behaviour" -> tokens.sigOxygen
                        else -> tokens.signalFoodWarm
                    }
                    key(itemId) {
                        if (idx > 0) FoodDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .padding(vertical = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = GooseSpacing.S12),
                                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 7.dp)
                                        .size(8.dp)
                                        .clip(SpineShapes.Pill)
                                        .background(dotColor),
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    GooseText(text = label, role = GooseType.RowTitle, color = tokens.textPrimary)
                                    GooseText(
                                        text = kind.replaceFirstChar { it.uppercaseChar() },
                                        role = GooseType.Detail,
                                        color = tokens.textSecondary,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(GooseSpacing.TouchTarget)
                                    .clickable(enabled = state.editable, role = Role.Button) {
                                        send(
                                            QuickNoteIntent(
                                                PageAction.delete,
                                                state.generation,
                                                state.dayISO,
                                                itemId,
                                                null,
                                                draftId,
                                                null,
                                            ),
                                        )
                                    }
                                    .semantics { contentDescription = "Remove $label" },
                                contentAlignment = Alignment.Center,
                            ) {
                                GooseText(text = "×", role = GooseType.SectionTitle, color = tokens.textSecondary)
                            }
                        }
                    }
                }
            }
        } else if ("no_recognised_items" in state.missingReasons) {
            GooseText(
                text = "Nothing recognised yet. Add an amount, food name or check-in.",
                role = GooseType.Detail,
                color = tokens.textTertiary,
            )
        }

        if (state.unrecognised.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseText(text = "Unrecognised", role = GooseType.RowTitle, color = tokens.textPrimary)
                state.unrecognised.forEach { words ->
                    GooseText(text = words, role = GooseType.Body, color = tokens.textPrimary)
                }
                GooseText(
                    text = "Edit or remove these words in the note before logging.",
                    role = GooseType.Detail,
                    color = tokens.textSecondary,
                )
            }
        }

        // Secondary Voice & Photo Doors (`concierge-composer.png`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodNavigableRow(
                title = "Speak instead",
                subtitle = null,
                trailing = "›",
                onClick = {
                    send(QuickNoteIntent(PageAction.start, state.generation, state.dayISO, "voice", null, draftId, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Photo of a meal or a label",
                subtitle = null,
                trailing = "›",
                onClick = {
                    send(QuickNoteIntent(PageAction.selectItem, state.generation, state.dayISO, "photo", null, draftId, null))
                },
            )
        }

        if (count > 0) {
            GooseText(
                text = "${state.evidenceLabels.joinToString(" · ")} · Log on ${formatShortDayLabel(state.dayISO)}",
                role = GooseType.Detail,
                color = tokens.textSecondary,
            )
        }

        // Bottom Dual CTA Bar (`Change` | `Log <n> items`)
        val primaryLabel = when (count) {
            0 -> "Log note"
            1 -> "Log 1 item"
            else -> "Log $count items"
        }
        // Keep Change at its natural width. Use the whole Log label when
        // deciding whether the remaining space can hold the second pill.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodActionPill(
                label = "Change",
                primary = false,
                enabled = state.editable,
                modifier = Modifier,
                onClick = {
                    noteFocus.requestFocus()
                    keyboard?.show()
                    // Scrolling to review can leave the editor focused but offscreen.
                    // Reveal it on each Change tap, then leave scrolling to the user.
                    scope.launch { noteBox.bringIntoView() }
                },
            )
            FoodActionPill(
                label = primaryLabel,
                primary = true,
                enabled = state.canSubmit && count > 0 && noteDraft == state.note,
                modifier = Modifier.weight(1f).width(IntrinsicSize.Max),
                testTag = "quick_note_confirm_cta",
                onClick = {
                    send(
                        QuickNoteIntent(
                            PageAction.confirm,
                            state.generation,
                            state.dayISO,
                            null,
                            null,
                            draftId,
                            "confirm_note:${state.dayISO}:${draftId ?: "inline"}",
                            reviewedItemIds = state.itemIds,
                        ),
                    )
                },
            )
        }
    }
}
