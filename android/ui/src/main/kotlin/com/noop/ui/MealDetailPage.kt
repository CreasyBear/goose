package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.readmodel.MealDetailIntent
import com.noop.readmodel.MealDetailState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/**
 * Design B Meal Detail page (`DC-P3FBW-015`, Screen Row 22).
 *
 * Contract invariants (`DC-P3FBW-015`, `DC-P3FBW-540`):
 * - Opens grouped meal entries, nutrient channels, 14-day occurrence history (explicitly surfacing
 *   ambiguous duplicate ties without guessing), edit, add, repeat, copy, recipe, and confirmed delete.
 * - Shows restoration-unavailable state honestly when undo/restoration cannot be offered.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@Composable
public fun MealDetailPage(
    state: MealDetailState,
    send: (MealDetailIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val kcal = state.kcal
    val proteinG = state.proteinG
    val source = state.source
    val isLoading = "loading" in state.missingReasons
    val isMissing = "meal_not_found" in state.missingReasons
    val isAmbiguousHistory = "ambiguous_item_history" in state.missingReasons
    val restoreUnavailable = "restore_unavailable" in state.missingReasons
    var confirmDeleteOpen by rememberSaveable(state.mealId) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("meal_detail_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading meal",
                detail = "Reading entries and 14-day history.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isMissing) {
            FoodStateBanner(
                title = "Meal not found",
                detail = "This meal is no longer on ${formatShortDayLabel(state.dayISO)}.",
                actionLabel = "Back to Food",
                onAction = {
                    send(MealDetailIntent(PageAction.back, state.generation, state.dayISO, state.mealId, null, null, null))
                },
            )
            return@Column
        }

        // 1. Meal Headline & Energy Readout
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(
                text = formatShortDayLabel(state.dayISO),
                role = GooseType.Detail,
                color = tokens.textSecondary,
                digits = true,
            )
            GooseText(
                text = state.title.ifBlank { "Meal" },
                role = GooseType.PageTitle,
                color = tokens.textPrimary,
                lines = 2,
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
                        testTag = "meal_detail_hero_kcal",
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

        // 2. Nutrient Channels (`[kcal, protein, carbs, fat, fiber, caffeine, alcohol]`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Nutrients", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            val channelSpecs = listOf(
                Triple("Protein", proteinG ?: state.channels.getOrNull(1), "g"),
                Triple("Carbs", state.channels.getOrNull(2), "g"),
                Triple("Fat", state.channels.getOrNull(3), "g"),
                Triple("Fibre", state.channels.getOrNull(4), "g"),
                Triple("Caffeine", state.channels.getOrNull(5), "mg"),
                Triple("Alcohol", state.channels.getOrNull(6), "g"),
            )
            channelSpecs.forEachIndexed { idx, (label, value, unit) ->
                if (idx > 0) FoodDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .padding(vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GooseText(text = label, role = GooseType.RowTitle, color = tokens.textPrimary)
                    if (value != null && value.isFinite()) {
                        GooseText(
                            text = "${formatFoodInt(value)} $unit",
                            role = GooseType.Value,
                            color = tokens.textPrimary,
                        )
                    } else {
                        GooseText(text = "—", role = GooseType.Value, color = tokens.textTertiary)
                    }
                }
            }
        }

        // 3. Logged Items (`entryIds`) + Add Item Action
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodSectionHeader(
                title = "Items",
                count = state.entryIds.size,
                actionLabel = "Add food ›",
                onAction = {
                    send(MealDetailIntent(PageAction.edit, state.generation, state.dayISO, "add_item", null, null, null))
                },
            )
            state.entryIds.forEachIndexed { idx, entryId ->
                key(entryId) {
                    if (idx > 0) FoodDivider()
                    FoodNavigableRow(
                        title = if (state.entryIds.size == 1 && state.title.isNotBlank()) state.title else "Item ${idx + 1}",
                        subtitle = "Tap to edit portion, time or slot",
                        trailing = "Edit ›",
                        onClick = {
                            send(MealDetailIntent(PageAction.edit, state.generation, state.dayISO, entryId, null, null, null))
                        },
                    )
                }
            }
        }

        // 4. 14-Day Item Occurrence History (`historyIds` & `DC-P3FBW-540` ambiguity guard)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            FoodSectionHeader(
                title = "Recent occurrences",
                count = state.historyIds.size.takeIf { it > 0 },
                actionLabel = null,
                onAction = null,
            )
            when {
                isAmbiguousHistory -> {
                    GooseText(
                        text = "Select a single distinct item above to inspect its history. Duplicate items with identical names are not merged automatically.",
                        role = GooseType.Body,
                        color = tokens.textSecondary,
                    )
                }
                state.historyIds.isEmpty() -> {
                    GooseText(
                        text = "No earlier logs in the last 14 days.",
                        role = GooseType.Body,
                        color = tokens.textSecondary,
                    )
                }
                else -> {
                    state.historyIds.forEachIndexed { idx, histId ->
                        key(histId) {
                            if (idx > 0) FoodDivider()
                            FoodNavigableRow(
                                title = "Logged occurrence ${idx + 1}",
                                subtitle = histId,
                                trailing = "›",
                                onClick = {
                                    send(MealDetailIntent(PageAction.selectItem, state.generation, state.dayISO, histId, null, null, null))
                                },
                            )
                        }
                    }
                }
            }
        }

        // 5. Meal Actions (`repeat`, `copy`, `recipe`, `delete`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Actions", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            if ("repeat" in state.capabilities || state.capabilities.isEmpty()) {
                FoodNavigableRow(
                    title = "Log this meal again today",
                    subtitle = null,
                    trailing = "Repeat ›",
                    onClick = {
                        send(
                            MealDetailIntent(
                                PageAction.confirm,
                                state.generation,
                                state.dayISO,
                                state.mealId,
                                null,
                                "repeat",
                                "repeat:${state.mealId}",
                            ),
                        )
                    },
                )
                FoodDivider()
            }

            if ("copy" in state.capabilities || state.capabilities.isEmpty()) {
                FoodNavigableRow(
                    title = "Copy to another day",
                    subtitle = null,
                    trailing = "Choose day ›",
                    onClick = {
                        send(
                            MealDetailIntent(
                                PageAction.selectDay,
                                state.generation,
                                state.dayISO,
                                state.mealId,
                                null,
                                "copy",
                                "copy:${state.mealId}",
                            ),
                        )
                    },
                )
                FoodDivider()
            }

            if ("recipe" in state.capabilities) {
                FoodNavigableRow(
                    title = "Save as recipe",
                    subtitle = if (state.entryIds.size == 1) "1 item" else "${state.entryIds.size} items grouped together",
                    trailing = "Save ›",
                    enabled = source != "sample",
                    onClick = {
                        send(
                            MealDetailIntent(
                                PageAction.save,
                                state.generation,
                                state.dayISO,
                                state.mealId,
                                null,
                                "recipe",
                                "recipe:${state.mealId}",
                            ),
                        )
                    },
                )
                FoodDivider()
            }

            if (restoreUnavailable) {
                GooseText(
                    text = "Undo restoration is unavailable while the journal is locked; deletion is permanent.",
                    role = GooseType.Detail,
                    color = tokens.signalWarning,
                    modifier = Modifier.padding(vertical = GooseSpacing.S8),
                )
            }

            FoodActionPill(
                label = "Delete meal",
                primary = false,
                destructive = true,
                enabled = source != "sample",
                testTag = "meal_detail_delete_cta",
                onClick = { confirmDeleteOpen = true },
            )
        }

        if (confirmDeleteOpen) {
            FoodStateBanner(
                title = "Delete ${state.title.ifBlank { "this meal" }}?",
                detail = if (restoreUnavailable) {
                    "Restoration is currently unavailable. This meal will be removed immediately."
                } else {
                    "Removes all ${state.entryIds.size.coerceAtLeast(1)} items in this meal. You can undo for 15 minutes."
                },
                actionLabel = "Confirm delete",
                onAction = {
                    confirmDeleteOpen = false
                    send(
                        MealDetailIntent(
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
    }
}
