package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.noop.readmodel.MealEditIntent
import com.noop.readmodel.MealEditState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/**
 * Design B Meal Edit capture page (`DC-P3FBW-012`, Screen Row 21).
 *
 * Contract invariants (`DC-P3FBW-012`, `DC-P3FBW-090`, `DC-P3FBW-539`):
 * - Uses explicit Save and dirty-dismiss confirmation so unedited source values, occurrence
 *   identity (`state.mealId`), and portion basis are preserved.
 * - Invalid or ambiguous wall-clock edits remain editable in place with the original `mealId`.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun MealEditPage(
    state: MealEditState,
    send: (MealEditIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val kcal = state.kcal
    val source = state.source
    val isMissing = "meal_not_found" in state.missingReasons
    val isLoading = "loading" in state.missingReasons

    var gramsText by rememberSaveable(state.mealId, state.revision) { mutableStateOf("") }
    var timeText by rememberSaveable(state.mealId, state.revision) { mutableStateOf("") }
    var selectedSlot by rememberSaveable(state.mealId, state.revision) { mutableStateOf<String?>(null) }
    var askDiscard by rememberSaveable(state.mealId) { mutableStateOf(false) }
    var askDelete by rememberSaveable(state.mealId) { mutableStateOf(false) }

    val isDirty = gramsText.isNotBlank() || timeText.isNotBlank() || selectedSlot != null
    val localTimeError = timeText.isNotBlank() && !isPlausibleWallClockInput(timeText)
    val localGramsError = gramsText.isNotBlank() && (gramsText.toDoubleOrNull()?.let { it in 1.0..5_000.0 } != true)
    val hasErrors = state.fieldErrors.isNotEmpty() || localTimeError || localGramsError

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // The Journal dock still covers the bottom of this detail page. Its
            // scrolling parent already consumes the keyboard inset.
            .navigationBarsPadding()
            .padding(bottom = GooseSpacing.S40)
            .background(tokens.sheet)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("meal_edit_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading meal",
                detail = "Reading saved entry details.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isMissing) {
            FoodStateBanner(
                title = "Meal no longer available",
                detail = "This entry was removed or replaced in another session.",
                actionLabel = "Close",
                onAction = {
                    send(MealEditIntent(PageAction.back, state.generation, state.dayISO, state.mealId, null, null, null))
                },
            )
            return@Column
        }

        // Title & Dot-Matrix Kcal Figure
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(
                text = state.title.ifBlank { "Logged meal" },
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                if (kcal != null) {
                    GooseDotMatrixText(
                        text = formatFoodInt(kcal),
                        style = GooseType.HeroNight,
                        color = tokens.textPrimary,
                        unitForSemantics = "kcal",
                        testTag = "meal_edit_hero_kcal",
                    )
                    GooseText(
                        text = "kcal",
                        role = GooseType.FigureUnit,
                        color = tokens.textSecondary,
                        modifier = Modifier.padding(bottom = GooseSpacing.S4),
                    )
                } else {
                    GooseText(text = "—", role = GooseType.Value, color = tokens.textTertiary)
                }
            }
        }

        // Portion (grams) field
        MealEditFieldRow(
            label = "Portion (g)",
            placeholder = "Unchanged",
            value = gramsText,
            keyboardType = KeyboardType.Decimal,
            onValueChange = { raw ->
                gramsText = raw
                if (raw.isEmpty() || raw.toDoubleOrNull()?.let { it in 1.0..5_000.0 } == true) {
                    send(
                        MealEditIntent(
                            PageAction.edit,
                            state.generation,
                            state.dayISO,
                            state.mealId,
                            null,
                            "grams:$raw",
                            null,
                        ),
                    )
                }
            },
        )

        // Editable 24-hour Wall Time field (preserving original mealId on invalid/ambiguous input)
        MealEditFieldRow(
            label = "Logged time (HH:MM)",
            placeholder = "HH:MM (24-hour, unchanged)",
            value = timeText,
            keyboardType = KeyboardType.Text,
            onValueChange = { raw ->
                timeText = raw
                if (raw.isEmpty() || isPlausibleWallClockInput(raw)) {
                    send(
                        MealEditIntent(
                            PageAction.edit,
                            state.generation,
                            state.dayISO,
                            state.mealId,
                            null,
                            "time:$raw",
                            null,
                        ),
                    )
                }
            },
        )

        // Meal Slot Choices
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(text = "Meal slot", role = GooseType.Detail, color = tokens.textSecondary)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                for (slot in listOf("Breakfast", "Lunch", "Dinner", "Snack")) {
                    FoodChoiceChip(
                        label = slot,
                        selected = selectedSlot == slot,
                        onClick = {
                            selectedSlot = if (selectedSlot == slot) null else slot
                            send(
                                MealEditIntent(
                                    PageAction.edit,
                                    state.generation,
                                    state.dayISO,
                                    state.mealId,
                                    null,
                                    "slot:${selectedSlot.orEmpty()}",
                                    null,
                                ),
                            )
                        },
                    )
                }
            }
        }

        // Validation / Ambiguous DST Errors
        if (localGramsError) {
            GooseText(
                text = "Enter a portion between 1 g and 5,000 g.",
                role = GooseType.Detail,
                color = tokens.signalWarning,
            )
        }
        if (localTimeError) {
            GooseText(
                text = "This clock time is ambiguous or skipped on ${state.dayISO}. Adjust the time to save.",
                role = GooseType.Detail,
                color = tokens.signalWarning,
            )
        }
        state.fieldErrors.forEach { err ->
            val msg = when (err) {
                "missing_portion_nutrition" -> "This entry has no per-100 g values to scale."
                "invalid_grams" -> "Portion must be between 1 g and 5,000 g."
                "ambiguous_entry_selection" -> "Select a specific item from the meal detail page to edit."
                "invalid_time", "dst_gap", "dst_repeated_ambiguous" -> "This clock time is ambiguous or skipped on ${state.dayISO}. Adjust the time to save."
                else -> err
            }
            GooseText(text = msg, role = GooseType.Detail, color = tokens.signalWarning)
        }

        // Secondary Actions: Duplicate through Capture & Confirmed Delete
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodNavigableRow(
                title = "Duplicate in capture",
                subtitle = "Stages a copy without altering this entry",
                trailing = "›",
                onClick = {
                    send(
                        MealEditIntent(
                            PageAction.confirm,
                            state.generation,
                            state.dayISO,
                            state.mealId,
                            null,
                            "duplicate",
                            "duplicate:${state.mealId}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Remove entry",
                subtitle = null,
                trailing = "Delete",
                enabled = source != "sample",
                onClick = { askDelete = true },
            )
        }

        if (askDelete) {
            FoodStateBanner(
                title = "Remove ${state.title.ifBlank { "this entry" }}?",
                detail = "You can undo removal for 15 minutes.",
                actionLabel = "Confirm remove",
                onAction = {
                    askDelete = false
                    send(
                        MealEditIntent(
                            PageAction.delete,
                            state.generation,
                            state.dayISO,
                            state.mealId,
                            null,
                            null,
                            "delete:${state.mealId}",
                        ),
                    )
                },
            )
        }

        if (askDiscard) {
            FoodStateBanner(
                title = "Discard unsaved edits?",
                detail = "Your original logged entry stays unchanged.",
                actionLabel = "Discard changes",
                onAction = {
                    askDiscard = false
                    send(MealEditIntent(PageAction.dismiss, state.generation, state.dayISO, state.mealId, null, null, null))
                },
            )
        }

        // Explicit Cancel / Save Bar
        val draftPayload = buildString {
            append("mealId=").append(state.mealId)
            if (gramsText.isNotBlank()) append(";grams=").append(gramsText.trim())
            if (timeText.isNotBlank()) append(";time=").append(timeText.trim())
            if (selectedSlot != null) append(";slot=").append(selectedSlot)
        }

        // Give Cancel its natural width. Save fills the rest or moves to its own
        // line when the two complete labels no longer fit together.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodActionPill(
                label = "Cancel",
                primary = false,
                modifier = Modifier,
                onClick = {
                    if (isDirty) {
                        askDiscard = true
                    } else {
                        send(MealEditIntent(PageAction.cancel, state.generation, state.dayISO, state.mealId, null, null, null))
                    }
                },
            )
            FoodActionPill(
                label = "Save",
                primary = true,
                enabled = isDirty && !hasErrors && source != "sample",
                modifier = Modifier.weight(1f),
                testTag = "meal_edit_save_cta",
                onClick = {
                    send(
                        MealEditIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            state.mealId,
                            null,
                            draftPayload,
                            "edit:${state.mealId}:${state.revision}",
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun MealEditFieldRow(
    label: String,
    placeholder: String,
    value: String,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(text = label, role = GooseType.Detail, color = tokens.textSecondary)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.coreField)
                .clip(GooseShapes.Control)
                .background(tokens.coreField)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                GooseText(text = placeholder, role = GooseType.Body, color = tokens.textTertiary)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = label },
                textStyle = GooseType.RowTitle.copy(color = tokens.textPrimary),
                cursorBrush = SolidColor(tokens.textPrimary),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            )
        }
    }
}

private val WALL_CLOCK_REGEX = Regex(
    """^\s*(\d{1,2}):([0-5]\d)\s*$""",
)

internal fun isPlausibleWallClockInput(raw: String): Boolean {
    val match = WALL_CLOCK_REGEX.matchEntire(raw) ?: return false
    val hour = match.groupValues[1].toIntOrNull() ?: return false
    return hour in 0..23
}
