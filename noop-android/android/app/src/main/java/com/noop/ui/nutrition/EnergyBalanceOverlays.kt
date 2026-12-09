package com.noop.ui.nutrition

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.data.readFoodHistoryDays
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.DoseWriteOwner
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeUndoHost
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.today.FoodEditorWriteStatus
import com.noop.ui.today.FoodPortionPresetResolver
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FoodMealDrilldownView(
    snap: FoodEnergySnapshot,
    frame: FoodFrame,
    zone: ZoneId,
    swipingOutIds: Set<String>,
    onPushFrame: (FoodFrame) -> Unit,
    onEditEntry: (CoreFood.Entry) -> Unit,
    onAddIntoMeal: (CoreFood.Meal) -> Unit,
    onDeleteEntry: (CoreFood.Entry) -> Unit,
    onCopyMealToDay: (CoreFood.Meal, String, String) -> Unit,
    onSaveMealAsRecipe: (CoreFood.Meal) -> Unit,
    onDeleteMeal: (CoreFood.Meal) -> Unit,
) {
    val context = LocalContext.current
    val mealKey = frame.meal ?: return
    val meal = snap.foodDay?.meals?.let { findFoodMeal(it, mealKey) }
    val kind = meal?.kind ?: mealKey.substringBefore('@')
    // F1: food history changes only through a food write, so a strap sync (coreRevision) does not rescan 120 days.
    val foodRevision by CoreFood.writeRevisions.collectAsStateWithLifecycle()
    var historyDays by remember(snap.todayKey, foodRevision) { mutableStateOf<List<CoreFood.Day>?>(null) }
    LaunchedEffect(snap.todayKey, foodRevision) {
        historyDays = readFoodHistoryDays(context, snap.todayKey, FOOD_HISTORY_DAYS)
    }

    if (frame.item != null) {
        val itemOccs = remember(historyDays, frame.item) { historyDays?.let { everyItemOccurrence(it, foodFrameItemKey(frame.item)) } }
        val entry = meal?.entries?.let { foodFrameEntry(it, frame.item) }
        GoosePageShell(showHeader = false, listState = rememberLazyListState()) {
            item(key = "item_history", contentType = "history") {
                FoodItemHistoryContent(
                    name = entry?.name ?: "Item",
                    occurrences = itemOccs,
                    currentEntryId = entry?.id,
                    today = snap.todayKey,
                    zone = zone,
                    onOpen = { occ -> onPushFrame(FoodFrame(occ.day, foodMealKey(occ.meal))) },
                )
            }
        }
        return
    }

    val everyKind = remember(historyDays, kind) { historyDays?.let { everyMealOfKind(it, kind) } }
    GoosePageShell(
        showHeader = false,
        listState = rememberLazyListState(),
        major = {
            FoodMealMajor(kind, meal, snap.dayKey, everyKind, snap.todayKey, zone) { occ ->
                onPushFrame(FoodFrame(occ.day, foodMealKey(occ.meal)))
            }
        },
    ) {
        if (meal != null) {
            item(key = "meal_items", contentType = "items") {
                GooseSection(title = "Items · ${meal.entries.size}", trailingDoor = "+ Add", onTrailingClick = { onAddIntoMeal(meal) }) {
                    meal.entries.filter { it.id !in swipingOutIds }.forEach { entry ->
                        key(entry.id) {
                            val currentEntry by rememberUpdatedState(entry)
                            val gramsLbl = currentEntry.grams?.takeIf { it > 0.0 }?.let { "${GooseFoodEnergyModels.formatGramsCompact(it)} g" } ?: currentEntry.portionLabel
                            GooseRecordRow(
                                title = currentEntry.name,
                                subtitle = gramsLbl,
                                trailingText = "${formatFoodKcal(currentEntry.totals["energy_kcal"] ?: 0.0)} kcal",
                                onClick = { onEditEntry(currentEntry) },
                                onTrailingClick = { onPushFrame(FoodFrame(snap.dayKey, mealKey, foodFrameItem(currentEntry))) },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                GooseTextDoor("History", onClick = { onPushFrame(FoodFrame(snap.dayKey, mealKey, foodFrameItem(currentEntry))) })
                                GooseTextDoor("Remove", onClick = { onDeleteEntry(currentEntry) })
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseTextDoor("Copy to tomorrow", onClick = { onCopyMealToDay(meal, GooseFoodEnergyModels.nextDayKey(snap.dayKey), "tomorrow") })
                        GooseTextDoor("Save recipe", onClick = { onSaveMealAsRecipe(meal) })
                        GooseTextDoor("Delete meal", onClick = { onDeleteMeal(meal) })
                    }
                }
            }
        }
        item(key = "meal_history", contentType = "history") {
            GooseSection(title = "EVERY ${mealKindName(kind).uppercase(Locale.US)}") {
                FoodMealHistoryList(everyKind, mealKey, snap.dayKey, snap.todayKey, zone, mealKindName(kind)) { occ ->
                    onPushFrame(FoodFrame(occ.day, foodMealKey(occ.meal)))
                }
            }
        }
    }
}

@Composable
internal fun FoodUndoOverlay(receipt: UndoableCommitReceipt, onClear: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var undoing by remember(receipt.receiptId) { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
        IntakeUndoHost(
            receipt = receipt,
            undoInFlight = undoing,
            onUndo = {
                if (undoing) return@IntakeUndoHost
                undoing = true
                scope.launch {
                    val res = runCatchingCancellable { receipt.undo() }.getOrNull()
                    if (res is IntakeUndoResult.Undone) CoreReaderState.noteDataChanged()
                    undoing = false
                    if (res !is IntakeUndoResult.Failed) onClear()
                }
            },
            onExpired = onClear,
        )
    }
}

@Composable
internal fun FoodEnergyModalOverlays(
    context: Context,
    zone: ZoneId,
    editingEntry: CoreFood.Entry?,
    recipeSourceMeal: CoreFood.Meal?,
    weighInOpen: Boolean,
    latestWeightKg: Double,
    foodSettingsOpen: Boolean,
    onDismissEdit: () -> Unit,
    onDismissRecipe: () -> Unit,
    onDismissWeighIn: () -> Unit,
    onDismissSettings: () -> Unit,
    onEmitUndoReceipt: (UndoableCommitReceipt) -> Unit,
    onMutateAsync: (String?, suspend () -> Boolean) -> Unit,
    onLogWeight: suspend (Double) -> Boolean = { false },
) {
    val scope = rememberCoroutineScope()
    var weighInError by remember { mutableStateOf<String?>(null) }
    var weighInBusy by remember { mutableStateOf(false) }

    editingEntry?.let { entry ->
        val writer = remember(entry.id) { DoseWriteOwner() }
        val state by writer.state.collectAsStateWithLifecycle()
        fun change(block: suspend () -> UndoableCommitReceipt?) {
            scope.launch {
                lateinit var receipt: UndoableCommitReceipt
                writer.submit({
                    receipt = withContext(Dispatchers.IO) {
                        CoreRead.open(context)
                        checkNotNull(block()) { "The meal change could not be saved. Your original meal was kept." }
                    }
                }) {
                    onDismissEdit()
                    onEmitUndoReceipt(receipt)
                }
            }
        }
        LoggedFoodEditor(
            entry = entry,
            zone = zone,
            onDismiss = { if (state != DoseWriteState.Pending) onDismissEdit() },
            onSave = { newGrams, newAtEpochSec, newMealSlot ->
                change {
                    IntakeCommitExecutor.commitEditFoodEntry(
                        entry = entry, newGrams = newGrams, newAtEpochSec = newAtEpochSec,
                        newMealSlot = newMealSlot, changeMeal = newMealSlot != entry.meal,
                        biohackStore = BiohackStoreProvider.get(context),
                        foodBackend = CoreFoodIntakeBackend(context.applicationContext), zone = zone,
                    )
                }
            },
            onDuplicate = { grams, atEpochSec, mealSlot ->
                change {
                    val item = FoodPortionPresetResolver.reconstructItemFromEntryOrNull(entry)
                    val staged = if (item != null && grams != null && grams > 0.0) {
                        StagedIntakeItem.Food("food:dup:${entry.id}", entry.name, item, grams, entry.portionLabel, entry.origin.ifBlank { "copy" })
                    } else {
                        StagedIntakeItem.Food(
                            key = "food:dup_quick:${entry.id}", label = entry.name, origin = entry.origin.ifBlank { "quick" },
                            quickKcal = (entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(1.0),
                            quickProteinG = entry.totals["protein_g"], quickCarbsG = entry.totals["carbs_g"], quickFatG = entry.totals["fat_g"],
                        )
                    }
                    val targetDay = Instant.ofEpochSecond(atEpochSec).atZone(zone).toLocalDate().toString()
                    IntakeCommitExecutor.commit(
                        listOf(staged), atEpochSec, targetDay, mealSlot,
                        BiohackStoreProvider.get(context), CoreFoodIntakeBackend(context.applicationContext), zone,
                    )
                }
            },
            onDelete = {
                change {
                    IntakeCommitExecutor.commitDeleteFoodEntries(
                        listOf(entry), entry.day, BiohackStoreProvider.get(context),
                        CoreFoodIntakeBackend(context.applicationContext), zone,
                    )
                }
            },
        )
        FoodEditorWriteStatus(state, writer::dismissFailure)
    }

    recipeSourceMeal?.let { meal ->
        var recipeName by rememberSaveable { mutableStateOf("") }
        var servingsText by rememberSaveable { mutableStateOf("1") }
        GooseConfirmDialog(
            onDismissRequest = onDismissRecipe,
            title = { Text("Save meal as recipe", style = GooseType.CardTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(value = recipeName, onValueChange = { recipeName = it }, placeholder = "Recipe name", modifier = Modifier.fillMaxWidth())
                    GooseTextField(value = servingsText, onValueChange = { servingsText = it }, placeholder = "Servings", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                GooseTextDoor("Save", onClick = {
                    val name = recipeName.trim()
                    val srv = servingsText.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
                    val ids = meal.entries.map { it.id }
                    if (name.isNotEmpty() && ids.isNotEmpty()) {
                        onDismissRecipe()
                        onMutateAsync("Saved recipe $name") { CoreFood.makeRecipe(name, ids, srv) != null }
                    }
                })
            },
            dismissButton = { GooseTextDoor("Cancel", onClick = onDismissRecipe) },
        )
    }

    if (weighInOpen) {
        var kgText by rememberSaveable(latestWeightKg) { mutableStateOf(String.format(Locale.US, "%.1f", latestWeightKg)) }
        GooseConfirmDialog(
            onDismissRequest = { onDismissWeighIn(); weighInError = null },
            title = { Text("Log weigh-in", style = GooseType.CardTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(value = kgText, onValueChange = { kgText = it }, placeholder = "Weight (kg)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                    weighInError?.let { Text(it, style = GooseType.Caption.copy(color = GooseTheme.tokens.signalWarning)) }
                }
            },
            confirmButton = {
                if (!weighInBusy) {
                    GooseTextDoor("Save", onClick = {
                        val kg = kgText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 20.0 } ?: return@GooseTextDoor
                        weighInBusy = true
                        scope.launch {
                            try {
                                if (onLogWeight(kg)) { onDismissWeighIn(); weighInError = null }
                                else weighInError = "The weight was not saved. Retry when ready."
                            } finally { weighInBusy = false }
                        }
                    })
                }
            },
            dismissButton = { GooseTextDoor("Cancel", onClick = { onDismissWeighIn(); weighInError = null }) },
        )
    }

    if (foodSettingsOpen) {
        FoodSettingsSheet(onDismiss = onDismissSettings, onMutated = { CoreReaderState.noteDataChanged() })
    }
}
