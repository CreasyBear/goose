package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.DoseEvent
import com.noop.biohack.PendingFoodWrite
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkFoodSyncEngine
import com.noop.biohack.PkFoodSyncResult
import com.noop.biohack.isFoodDerived
import com.noop.core.CoreFood
import com.noop.core.runCatchingCancellable
import com.noop.ingest.FoodHealthConnect
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseUndoSnackbar
import com.noop.ui.today.CaptureReversal
import com.noop.ui.today.CaptureSaveFailure
import com.noop.ui.designsystem.rememberUndoTouchGuard
import com.noop.ui.today.stackRecipe
import com.noop.ui.nutrition.FoodEditRecovery
import com.noop.ui.nutrition.FoodRemoval
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Pure JVM testable storage adapter over [CoreFood] and [FoodHealthConnect]. */
interface IntakeFoodBackend {
    fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry>
    fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry>
    fun deleteEntries(ids: List<String>): List<CoreFood.Entry>
    fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): CoreFood.Edit? = null
    fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? = null
    fun entriesForDay(dayKey: String): List<CoreFood.Entry>
    suspend fun onEntriesWritten(entries: List<CoreFood.Entry>) {}
    suspend fun onEntriesDeleted(entries: List<CoreFood.Entry>) {}
    suspend fun onEntryReplaced(old: CoreFood.Entry, new: CoreFood.Entry) {}
    suspend fun mirrorEdit(edit: CoreFood.Edit): CoreFood.Edit {
        onEntryReplaced(edit.previous, edit.updated)
        return edit
    }
}

interface RecoverableIntakeFoodBackend : IntakeFoodBackend {
    fun snapshotEntries(ids: List<String>): String
    fun restoreEntries(snapshot: String): List<CoreFood.Entry>
}

class CoreFoodIntakeBackend(private val context: Context) : RecoverableIntakeFoodBackend {
    override fun snapshotEntries(ids: List<String>): String = CoreFood.snapshotEntries(ids)
    override fun restoreEntries(snapshot: String): List<CoreFood.Entry> = CoreFood.restoreEntries(snapshot)
    override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> =
        CoreFood.logCart(lines, atEpochSec, mealSlot, origin = origin)
    override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> =
        CoreFood.quick(name = name, kcal = kcal, protein = proteinG, carbs = carbsG, fat = fatG, atEpoch = atEpochSec, meal = mealSlot, origin = origin)
    override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> =
        if (ids.isEmpty()) emptyList() else CoreFood.delete(ids)
    override fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): CoreFood.Edit? =
        CoreFood.edit(id = id, grams = grams, atEpoch = atEpochSec, meal = mealSlot, changeMeal = changeMeal)
    override fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? =
        CoreFood.revertEdit(expected, previous, recovering)
    override fun entriesForDay(dayKey: String): List<CoreFood.Entry> =
        checkNotNull(CoreFood.day(dayKey)) { "Could not read the saved meal." }.meals.flatMap { it.entries }
    override suspend fun onEntriesWritten(entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) FoodHealthConnect.wrote(context, entries)
    }
    override suspend fun onEntriesDeleted(entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) FoodHealthConnect.removed(context, entries)
    }
    override suspend fun onEntryReplaced(old: CoreFood.Entry, new: CoreFood.Entry) {
        FoodHealthConnect.replaced(context, old = old, new = new)
    }
    override suspend fun mirrorEdit(edit: CoreFood.Edit): CoreFood.Edit {
        onEntryReplaced(edit.previous, edit.updated)
        return CoreFood.versionAfterMirror(edit)
    }
}

internal fun IntakeFoodBackend.reconcileFoodDay(day: String, store: BiohackStore, zone: ZoneId): PkFoodSyncResult =
    PkFoodSyncEngine.reconcileDay(day, store, zone) { entriesForDay(day) }

/** Atomic transactional commit & 5-second `UNDO` rollback engine. */
object IntakeCommitExecutor {
    const val UNDO_WINDOW_MS: Long = 5_000L

    suspend fun commit(
        items: List<StagedIntakeItem>,
        takenAtEpochSec: Long,
        dayKey: String,
        mealSlot: String?,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = ZoneId.systemDefault(),
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        namedStack: String? = null,
        replay: Boolean = false,
    ): UndoableCommitReceipt {
        require(items.isNotEmpty()) { "Cannot commit an empty staging tray" }

        val receipt = withContext(ioDispatcher) {
            val doseItems = items.filterIsInstance<StagedIntakeItem.Dose>()
            val alreadySaved = HashSet<String>()
            val written = if (replay) foodBackend.entriesForDay(dayKey).filter { it.loggedAt == takenAtEpochSec }.map { it.name }.toSet() else emptySet()
            val foodItems = items.filterIsInstance<StagedIntakeItem.Food>().filterNot { f ->
                (f.item?.name ?: f.label) in written && alreadySaved.add(f.key)
            }

            val preOverridesByKey = LinkedHashMap<String, PkCompoundOverride?>()
            for (d in doseItems) {
                val key = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                if (d.overrideHalfLifeHours != null && !preOverridesByKey.containsKey(key)) {
                    preOverridesByKey[key] = biohackStore.getCompoundOverride(key)
                }
            }

            val offset = zone.rules.getOffset(Instant.ofEpochSecond(takenAtEpochSec)).totalSeconds
            val named = namedStack?.takeIf { doseItems.isNotEmpty() && doseItems.all { it.scheduleId == null } }
                ?.let { stackRecipe(it, doseItems) }
            val groups = doseItems.filter { it.scheduleId == null && (named != null || it.stackRecipe != null) }
                .groupBy { requireNotNull(named ?: it.stackRecipe) }
            val groupedIds = groups.values.flatten().mapTo(HashSet()) { it.occurrenceId }
            val accepted = (items.singleOrNull() as? StagedIntakeItem.Dose)?.takeIf { it.scheduleId == null && groups.isEmpty() }?.let {
                AcceptedDose.begin(it, takenAtEpochSec, mealSlot, dayKey, nowEpochMs ?: System.currentTimeMillis(), biohackStore, offset)
            }

            accepted?.savedOffer()?.let { saved ->
                val dose = doseItems.single()
                biohackStore.logDose(buildDoseEventFromStaged(dose, takenAtEpochSec, accepted.utcOffsetSeconds))
                return@withContext CaptureReversal.receipt("rcpt_${dose.occurrenceId}", saved, biohackStore, foodBackend, zone, ioDispatcher)
            }
            val captureOffset = if (accepted == null) offset else accepted.utcOffsetSeconds
            val appliedOverrides = LinkedHashMap<String, PkCompoundOverride?>()
            val insertedDoseIds = mutableListOf<String>()
            val insertedDoseCompoundKeys = LinkedHashSet<String>()
            val insertedFoodEntries = mutableListOf<CoreFood.Entry>()

            val pendingFood = if (foodItems.isEmpty()) null else PendingFoodWrite.begin(biohackStore, listOf(dayKey))
            try {
                for ((recipe, members) in groups) {
                    val events = members.map { buildDoseEventFromStaged(it, takenAtEpochSec, captureOffset) }
                    if (biohackStore.logDoseStack(recipe, events)) {
                        events.mapTo(insertedDoseIds) { it.id }
                        events.mapTo(insertedDoseCompoundKeys) { BiohackStoreValidation.normalizeCompoundKey(it.compoundId) }
                    } else {
                        events.mapTo(alreadySaved) { it.id }
                    }
                }
                for (d in doseItems) {
                    if (d.occurrenceId in alreadySaved) continue
                    val compoundKey = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                    if (d.scheduleId != null && d.scheduleSlotKey != null) {
                        val event = buildDoseEventFromStaged(d, takenAtEpochSec, captureOffset)
                        if (biohackStore.confirmScheduledDose(d.scheduleId, d.scheduleSlotKey, event)) {
                            insertedDoseIds += event.id
                            insertedDoseCompoundKeys += compoundKey
                        }
                    } else if (d.occurrenceId !in groupedIds) {
                        val event = buildDoseEventFromStaged(d, takenAtEpochSec, captureOffset)
                        biohackStore.logDose(event)
                        insertedDoseIds += event.id
                        insertedDoseCompoundKeys += compoundKey
                    }
                    val overrideHours = d.overrideHalfLifeHours
                    if (overrideHours != null && overrideHours.isFinite() && overrideHours > 0.0) {
                        val updated = PkCompoundOverride(d.compoundSpec.id, overrideHours, d.note.trim().ifBlank { "Personal override" }, takenAtEpochSec)
                        if (accepted == null) biohackStore.upsertCompoundOverride(updated) else {
                            preOverridesByKey[compoundKey] = accepted.previousOverride
                            biohackStore.restoreCompoundOverride(compoundKey, accepted.previousOverride, updated)
                        }
                        appliedOverrides[compoundKey] = updated
                    }
                }

                val stockCount = insertedDoseCompoundKeys.count { biohackStore.getInventory(it) != null }
                val cartFoods = foodItems.filter { it.item != null }
                val quickFoods = foodItems.filter { it.item == null && it.quickKcal != null }

                if (cartFoods.isNotEmpty()) {
                    val lines = cartFoods.map { food ->
                        CoreFood.CartLine(food.item!!, food.totalGrams, if (food.count == 1) food.portionLabel else null, food.origin)
                    }
                    val fallbackOrigin = lines.mapNotNull { it.origin }.distinct().singleOrNull() ?: "search"
                    insertedFoodEntries += foodBackend.logCart(lines, takenAtEpochSec, mealSlot, fallbackOrigin)
                }
                for (qf in quickFoods) {
                    val factor = qf.count.toDouble()
                    insertedFoodEntries += foodBackend.logQuick(
                        qf.label, (qf.quickKcal ?: 0.0) * factor, qf.quickProteinG?.let { it * factor },
                        qf.quickCarbsG?.let { it * factor }, qf.quickFatG?.let { it * factor }, takenAtEpochSec, mealSlot, qf.origin,
                    )
                }
                if (insertedFoodEntries.isNotEmpty()) foodBackend.onEntriesWritten(insertedFoodEntries)

                var syncResult: PkFoodSyncResult? = null
                var derivedDoseIds: List<String> = emptyList()
                if (insertedFoodEntries.isNotEmpty()) {
                    val localDate = LocalDate.parse(dayKey)
                    val dayStart = localDate.atStartOfDay(zone).toEpochSecond()
                    val dayEnd = localDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
                    val beforeIds = biohackStore.dosesForWindow(dayStart, dayEnd).map { it.id }.toSet()
                    syncResult = foodBackend.reconcileFoodDay(dayKey, biohackStore, zone)
                    derivedDoseIds = biohackStore.dosesForWindow(dayStart, dayEnd).filter { it.id !in beforeIds && it.sourceKind.isFoodDerived }.map { it.id }
                }

                val wholeStack = groups.entries.singleOrNull()?.takeIf { it.value.size == items.size }
                val committedAtMs = nowEpochMs ?: System.currentTimeMillis()
                UndoableCommitReceipt(
                    receiptId = when {
                        wholeStack != null -> "rcpt_stack_${wholeStack.value.first().occurrenceId}"
                        items.size == 1 && insertedDoseIds.size == 1 -> "rcpt_${insertedDoseIds.single()}"
                        else -> "rcpt_${UUID.randomUUID()}"
                    },
                    dayKey = dayKey,
                    committedAtEpochMs = committedAtMs,
                    undoWindowMs = if (alreadySaved.size == items.size) 0 else UNDO_WINDOW_MS,
                    summaryLabel = when {
                        alreadySaved.size == items.size -> "Already logged"
                        wholeStack != null -> wholeStack.key.name
                        else -> IntakeStagingReducer.formatCommittedSummaryLabel(items)
                    },
                    insertedDoseIds = insertedDoseIds,
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    derivedFoodDoseIds = derivedDoseIds,
                    stockCount = stockCount,
                    previousOverrides = preOverridesByKey.filterKeys(appliedOverrides::containsKey),
                    appliedOverrides = appliedOverrides,
                    foodSyncResult = syncResult,
                ).also { offer ->
                    accepted?.offer(offer, biohackStore)
                    pendingFood?.let(biohackStore::deleteRecovery)
                }
            } catch (t: Throwable) {
                if (accepted != null || (insertedDoseIds.isEmpty() && insertedFoodEntries.isEmpty() && appliedOverrides.isEmpty())) throw t
                val partial = UndoableCommitReceipt(
                    receiptId = pendingFood ?: "rcpt_${UUID.randomUUID()}",
                    dayKey = dayKey,
                    committedAtEpochMs = nowEpochMs ?: System.currentTimeMillis(),
                    summaryLabel = "Intake partly saved",
                    insertedDoseIds = insertedDoseIds.toList(),
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    previousOverrides = preOverridesByKey.filterKeys(appliedOverrides::containsKey),
                    appliedOverrides = appliedOverrides,
                )
                CaptureReversal.bind(partial, biohackStore, foodBackend, zone, ioDispatcher)
                withContext(NonCancellable) { partial.undo(enforceWindow = false) }
                if (t is CancellationException) throw t
                throw CaptureSaveFailure(partial, t)
            } finally {
                pendingFood?.let(PendingFoodWrite::release)
            }
        }

        CaptureReversal.bind(receipt, biohackStore, foodBackend, zone, ioDispatcher)
        return receipt
    }

    suspend fun undo(
        receipt: UndoableCommitReceipt,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = ZoneId.systemDefault(),
        nowEpochMs: Long = System.currentTimeMillis(),
        enforceWindow: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): IntakeUndoResult = CaptureReversal.reverse(receipt, biohackStore, foodBackend, zone, nowEpochMs, enforceWindow, ioDispatcher)

    suspend fun commitDeleteFoodEntries(
        entriesToDelete: List<CoreFood.Entry>,
        dayKey: String,
        biohackStore: BiohackStore,
        foodBackend: RecoverableIntakeFoodBackend,
        zone: ZoneId = ZoneId.systemDefault(),
        summaryLabel: String? = null,
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UndoableCommitReceipt = withContext(ioDispatcher) {
        FoodRemoval.begin(entriesToDelete, dayKey, biohackStore, foodBackend, zone, summaryLabel, nowEpochMs, ioDispatcher)
    }

    suspend fun commitEditFoodEntry(
        entry: CoreFood.Entry,
        newGrams: Double?,
        newAtEpochSec: Long?,
        newMealSlot: String?,
        changeMeal: Boolean,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = ZoneId.systemDefault(),
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UndoableCommitReceipt? = withContext(ioDispatcher) {
        val targetDay = newAtEpochSec?.let { Instant.ofEpochSecond(it).atZone(zone).toLocalDate().toString() } ?: entry.day
        FoodEditRecovery.writing {
            PendingFoodWrite.track(biohackStore, listOf(targetDay, entry.day), entry.id) {
                val edit = foodBackend.editEntry(entry.id, newGrams, newAtEpochSec, newMealSlot, changeMeal) ?: return@track null
                val mirrored = foodBackend.mirrorEdit(edit)
                val receipt = FoodEditRecovery.offer(mirrored, biohackStore, foodBackend, zone, nowEpochMs ?: System.currentTimeMillis(), ioDispatcher)
                foodBackend.reconcileFoodDay(edit.updated.day, biohackStore, zone)
                if (edit.previous.day != edit.updated.day) foodBackend.reconcileFoodDay(edit.previous.day, store = biohackStore, zone = zone)
                FoodEditRecovery.settleLegacyUndos(biohackStore, setOf(edit.updated.day, edit.previous.day))
                receipt
            }
        }
    }

    private fun buildDoseEventFromStaged(staged: StagedIntakeItem.Dose, takenAtEpochSec: Long, utcOffsetSeconds: Int?): DoseEvent =
        createDoseEventForSpec(
            id = staged.occurrenceId, spec = staged.compoundSpec, quantity = staged.totalQuantity,
            takenAtEpochSec = takenAtEpochSec, route = staged.route, formulation = staged.formulation,
            fedState = staged.fedState, scheduleId = staged.scheduleId, doseUnknown = staged.doseUnknown,
            note = staged.note, overrideHalfLifeHours = staged.overrideHalfLifeHours,
        ).copy(
            utcOffsetSeconds = utcOffsetSeconds,
            compoundName = staged.enteredName ?: staged.compoundSpec.name,
            journalQuantity = staged.journalQuantity?.times(staged.count),
            sourceKind = staged.sourceKind,
            externalRefId = staged.scheduleSlotKey,
        )
}

@Composable
internal fun IntakeStagingHost(
    state: IntakeStagingState,
    inspectedDoseKey: String?,
    onStepCount: (key: String, delta: Int) -> Unit,
    onToggleInspectDose: (key: String) -> Unit,
    onClear: () -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = state.stagedItems
    if (items.isEmpty()) return
    val tokens = GooseTheme.tokens
    val isCommitting = state is IntakeStagingState.Committing
    val ctaLabel = remember(items) { IntakeStagingReducer.formatPrimaryCtaLabel(items) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceElevated, GooseShapes.Control)
            .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12),
    ) {
        GooseSectionLabel(title = "Stack · ${items.size}", trailing = "Clear", onTrailingClick = if (!isCommitting) onClear else null)
        Spacer(Modifier.height(GooseSpacing.S8))
        items.forEach { item ->
            key(item.key) {
                val inspected = item.key == inspectedDoseKey
                val label = when (item) {
                    is StagedIntakeItem.Dose -> item.formatChipText()
                    is StagedIntakeItem.Food -> item.formatChipText()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseStepperRow(
                        title = label,
                        subtitle = null,
                        valueText = "${item.count}×",
                        onDecrement = { onStepCount(item.key, -1) },
                        onIncrement = { onStepCount(item.key, +1) },
                        canDecrement = !isCommitting,
                        canIncrement = !isCommitting,
                        modifier = Modifier.weight(1f),
                    )
                    if (item is StagedIntakeItem.Dose && item.journalQuantity == null) {
                        GooseTextDoor(if (inspected) "Less" else "Details", if (isCommitting) null else ({ onToggleInspectDose(item.key) }))
                    }
                }
                GooseHairlineDivider()
            }
        }
        Spacer(Modifier.height(GooseSpacing.S12))
        GoosePrimaryButton(
            text = if (isCommitting) "Logging..." else ctaLabel,
            enabled = !isCommitting,
            onClick = onCommit,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun IntakeUndoHost(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val guard = rememberUndoTouchGuard(receipt.receiptId)
    LaunchedEffect(receipt.receiptId, undoInFlight, receipt.recoveryMessage) {
        if (undoInFlight || receipt.recoveryMessage != null) return@LaunchedEffect
        while (true) {
            val remainingMs = receipt.expiresAtMs - System.currentTimeMillis()
            if (remainingMs <= 0) break
            delay((remainingMs - 1) % 1_000 + 1)
        }
        runCatchingCancellable { receipt.releaseExpiredOffer?.invoke() }
        onExpired()
    }
    GooseUndoSnackbar(
        message = listOfNotNull(receipt.summaryLabel, receipt.secondaryFailure, receipt.recoveryMessage).joinToString(" · "),
        onUndo = { if (!undoInFlight) guard.claim(onUndo) },
        modifier = modifier.then(guard.position),
        undoLabel = if (undoInFlight) "UNDOING" else if (receipt.recoveryMessage != null) "RETRY" else "UNDO",
    )
}
