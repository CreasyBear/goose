package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.readmodel.FoodSettingsIntent
import com.noop.readmodel.FoodSettingsState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/**
 * Design B Food Settings page (`DC-P3FBW-125`, Screen Row 27, render `food-settings.png`).
 *
 * Contract invariants (`DC-P3FBW-125`, `DC-P3FBW-164`, `DC-P3FBW-545`):
 * - Independent grouped settings (`Targets`, `Finding food`, `Bringing food in`, `Pinned nutrients`)
 *   with truthful source, 04:00 biological day boundary, offline pack counts, and country order.
 * - Device permission prompts and CSV document pickers remain strictly in the `:app` host.
 * - Sample Mode and revoked-consent states disable dependent mutations cleanly.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun FoodSettingsPage(
    state: FoodSettingsState,
    send: (FoodSettingsIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val source = state.source
    val isSample = source == "sample" || "sample_read_only" in state.missingReasons
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" }
    val totalOfflineFoods = state.packCounts.sum()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("food_settings_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading food settings",
                detail = "Reading offline food packs and preferences.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Could not load food settings",
                detail = "Try reading settings again.",
                actionLabel = "Try again",
                onAction = {
                    send(FoodSettingsIntent(PageAction.retry, state.generation, state.dayISO, null, null, null, null))
                },
            )
            return@Column
        }

        if (isSample) {
            GooseText(
                text = "Sample Mode: preferences and imports are read-only so your personal store is never modified.",
                role = GooseType.Detail,
                color = tokens.textSecondary,
            )
        }

        // 1. Targets (`food-settings.png`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Targets", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodNavigableRow(
                title = "Diet plan",
                subtitle = "A target for each day · 04:00 day boundary",
                trailing = "Open ›",
                onClick = {
                    send(FoodSettingsIntent(PageAction.selectItem, state.generation, state.dayISO, "diet_plan", null, null, null))
                },
            )
            FoodDivider()
            FoodToggleRow(
                title = "Metric units (g, kg)",
                subtitle = "Use grams for portions and kilograms for body weight",
                checked = state.metric,
                enabled = !isSample,
                onToggle = { next ->
                    send(
                        FoodSettingsIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            "metric",
                            null,
                            "metric=$next",
                            "setting:metric:${state.revision}",
                        ),
                    )
                },
            )
        }

        // 2. Finding Food (`food-settings.png` — strictly offline by default until consent granted)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Finding food", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodToggleRow(
                title = "Online nutrition consent",
                subtitle = "Required before any barcode or query leaves this phone",
                checked = state.consent,
                enabled = !isSample,
                onToggle = { next ->
                    val action = if (next) PageAction.confirm else PageAction.revoke
                    send(
                        FoodSettingsIntent(
                            action,
                            state.generation,
                            state.dayISO,
                            "consent",
                            null,
                            "consent=$next",
                            "setting:consent:${state.revision}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodToggleRow(
                title = "Look up unknown barcodes online",
                subtitle = "Sends the barcode to Open Food Facts",
                checked = state.online,
                enabled = !isSample && state.consent,
                onToggle = { next ->
                    send(
                        FoodSettingsIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            "online",
                            null,
                            "online=$next",
                            "setting:online:${state.revision}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodToggleRow(
                title = "Estimate missing micronutrients",
                subtitle = "Borrows missing nutrient rows from the closest local reference food",
                checked = state.estimates,
                enabled = !isSample && state.consent,
                onToggle = { next ->
                    send(
                        FoodSettingsIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            "estimates",
                            null,
                            "estimates=$next",
                            "setting:estimates:${state.revision}",
                        ),
                    )
                },
            )
            FoodDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .padding(vertical = GooseSpacing.S8),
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
                        text = "Foods on this phone",
                        role = GooseType.RowTitle,
                        color = tokens.textPrimary,
                    )
                    val packSummary = if (state.countries.isNotEmpty()) {
                        "Searched without a network · ${state.countries.joinToString(", ")}"
                    } else {
                        "Searched without a network"
                    }
                    GooseText(text = packSummary, role = GooseType.Body, color = tokens.textTertiary)
                }
                GooseText(
                    text = formatFoodInt(totalOfflineFoods.toDouble()),
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                    digits = true,
                )
            }
        }

        // 3. Bringing Food In (`food-settings.png` — adapted natively for Health Connect)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodSectionHeader(title = "Bringing food in", count = null, actionLabel = null, onAction = null)
            Spacer(Modifier.height(GooseSpacing.S8))

            FoodNavigableRow(
                title = "Import a nutrition file",
                subtitle = "Shows what is in it, then asks",
                trailing = "›",
                enabled = !isSample,
                onClick = {
                    send(
                        FoodSettingsIntent(
                            PageAction.selectItem,
                            state.generation,
                            state.dayISO,
                            "import_csv",
                            null,
                            null,
                            "import_csv:${state.dayISO}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodToggleRow(
                title = "Health Connect meal write-back",
                subtitle = if ("health_connect_permission_missing" in state.missingReasons) {
                    "Permission required in Data sources"
                } else {
                    "Mirrors logged meals to Health Connect on this device"
                },
                checked = state.writeBack,
                enabled = !isSample,
                onToggle = { next ->
                    val action = if (next && "health_connect_permission_missing" in state.missingReasons) {
                        PageAction.requestPermission
                    } else {
                        PageAction.save
                    }
                    send(
                        FoodSettingsIntent(
                            action,
                            state.generation,
                            state.dayISO,
                            "writeBack",
                            null,
                            "writeBack=$next",
                            "setting:writeBack:${state.revision}",
                        ),
                    )
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Data sources",
                subtitle = "Manage Health Connect nutrition permissions",
                trailing = if (state.writeBack) "On ›" else "Off ›",
                enabled = !isSample,
                onClick = {
                    send(FoodSettingsIntent(PageAction.selectItem, state.generation, state.dayISO, "data_sources", null, null, null))
                },
            )
        }

        // 4. Pinned Nutrients
        if (state.pinnedNutrients.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                FoodSectionHeader(
                    title = "Pinned nutrients",
                    count = state.pinnedNutrients.size,
                    actionLabel = null,
                    onAction = null,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    state.pinnedNutrients.forEach { nutrient ->
                        key(nutrient) {
                            FoodChoiceChip(
                                label = nutrient.replace('_', ' '),
                                selected = true,
                                enabled = !isSample,
                                onClick = {
                                    val remaining = state.pinnedNutrients.filterNot { it == nutrient }
                                    send(
                                        FoodSettingsIntent(
                                            PageAction.save,
                                            state.generation,
                                            state.dayISO,
                                            "pinnedNutrients",
                                            null,
                                            "pinnedNutrients=${remaining.joinToString(",")}",
                                            "setting:pinned:${state.revision}",
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
