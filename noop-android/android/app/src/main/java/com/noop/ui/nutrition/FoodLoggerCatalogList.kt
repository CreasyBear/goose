package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.core.CoreFood
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.FoodPortionPresetResolver
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.StagedIntakeItem
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FoodLoggerCatalogList(
    controller: FoodLoggerController,
    effectiveTakenAtSec: Long,
    activeStagingState: IntakeStagingState,
    stagedItems: List<StagedIntakeItem>,
    onUpdateStaging: (IntakeStagingState) -> Unit,
    onStageFoodItem: (item: CoreFood.Item, grams: Double?, portionLabel: String?, origin: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val inspectedPlateFood = remember(stagedItems, controller.selectedPlateKey) {
        (stagedItems.firstOrNull { it.key == controller.selectedPlateKey } as? StagedIntakeItem.Food)?.takeIf { it.item != null }
    }
    val favIds = remember(controller.loaded.favourites) { controller.loaded.favourites.map { it.id }.toSet() }
    val catalogById = remember(controller.loaded) { controller.loaded.catalogById }
    val displayItems: List<Pair<CoreFood.Item, Double?>> = remember(controller.query, controller.searchResults, controller.activeTab, controller.loaded) {
        val raw = if (controller.query.isNotBlank()) {
            controller.searchResults.map { it to null }
        } else {
            when (controller.activeTab) {
                FoodFastTab.RECENTS -> controller.loaded.recents
                FoodFastTab.FREQUENT -> controller.loaded.frequent.map { it.item to it.rememberedGrams }
                FoodFastTab.FAVORITES -> controller.loaded.favourites.map { it to null }
                FoodFastTab.SAVED_MEALS -> controller.loaded.savedMeals.map { it to null }
            }
        }
        raw.distinctBy { it.first.id }
    }

    if (inspectedPlateFood != null && inspectedPlateFood.item != null) {
        Box(modifier = Modifier.fillMaxWidth().heightIn(max = GooseSpacing.SheetListMax).verticalScroll(rememberScrollState())) {
            FoodPortionControls(
                itemKey = inspectedPlateFood.key,
                foodName = inspectedPlateFood.label,
                per100g = inspectedPlateFood.item.per100g,
                servingG = inspectedPlateFood.item.servingG,
                servingLabel = inspectedPlateFood.item.servingLabel,
                lastGrams = inspectedPlateFood.grams,
                initialGrams = inspectedPlateFood.grams,
                initialPortionLabel = inspectedPlateFood.portionLabel,
                primaryActionLabel = "Update portion",
                onConfirmPortion = { nextG, nextLbl ->
                    onUpdateStaging(
                        IntakeStagingReducer.updateFoodItem(activeStagingState, inspectedPlateFood.key) {
                            it.copy(grams = nextG, portionLabel = nextLbl)
                        },
                    )
                    controller.selectedPlateKey = null
                },
                onRemove = {
                    onUpdateStaging(IntakeStagingReducer.removeItem(activeStagingState, inspectedPlateFood.key))
                    controller.selectedPlateKey = null
                },
            )
        }
    }

    LazyColumn(modifier = modifier) {
        val habit = controller.loaded.habit
        if (controller.query.isBlank() && habit != null && !controller.habitDismissed && habit.entries.isNotEmpty()) {
            item(key = "habit_suggestion", contentType = "habit") {
                GooseSection(
                    title = "Usual ${habit.kind.lowercase(Locale.US)}",
                    trailingDoor = "Stage all",
                    onTrailingClick = {
                        val batch = FoodPortionPresetResolver.stageHabitEntries(habit, catalogById)
                        onUpdateStaging(IntakeStagingReducer.stageAll(activeStagingState, batch, effectiveTakenAtSec, habit.kind))
                    },
                ) {
                    Text(habit.entries.joinToString(" · ") { it.name }, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
            }
        }

        items(
            items = displayItems,
            key = { (item, _) -> "food_row_${item.id}" },
            contentType = { "food_item" },
        ) { (item, lastGrams) ->
            val defaultG = lastGrams ?: item.servingG?.takeIf { it > 0.0 } ?: 100.0
            val kcal = ((item.per100g["energy_kcal"] ?: 0.0) * defaultG / 100.0).roundToInt()
            val protein = ((item.per100g["protein_g"] ?: 0.0) * defaultG / 100.0).roundToInt()
            val expanded = controller.expandedItemId == item.id
            val isFav = item.id in favIds
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow(
                    title = item.name,
                    subtitle = listOfNotNull(item.brand?.takeIf { it.isNotBlank() }, "${defaultG.roundToInt()} g · $kcal kcal · ${protein}g P").joinToString(" · "),
                    expanded = expanded,
                    showChevron = false,
                    onClick = { controller.expandedItemId = if (expanded) null else item.id },
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        ) {
                            IconButton(onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { CoreFood.setFavourite(item, !isFav) }
                                    controller.listRevision++
                                }
                            }) {
                                Icon(
                                    imageVector = if (isFav) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                    contentDescription = if (isFav) "Unfavorite" else "Favorite",
                                    tint = if (isFav) tokens.signalStrain else tokens.contentTertiary,
                                )
                            }
                            GooseTextDoor("+", onClick = { onStageFoodItem(item, defaultG, null, null) })
                        }
                    },
                )
                if (expanded) {
                    FoodPortionControls(
                        itemKey = item.id,
                        foodName = item.name,
                        per100g = item.per100g,
                        servingG = item.servingG,
                        servingLabel = item.servingLabel,
                        lastGrams = lastGrams,
                        initialGrams = defaultG,
                        initialPortionLabel = item.servingLabel,
                        primaryActionLabel = "Add to plate",
                        onConfirmPortion = { g, lbl -> onStageFoodItem(item, g, lbl, null) },
                    )
                }
            }
        }
    }
}
