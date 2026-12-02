package com.noop.ui.goose

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkFoodSyncEngine
import com.noop.biohack.PkFoodSyncResult
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.isFoodDerived
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import com.noop.ingest.FoodHealthConnect
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Explicit 5-state lifecycle for unified Food & Dose intake staging (`INV-INT-02..05`).
 *
 * `EMPTY -> STAGING -> COMMITTING -> COMMITTED -> UNDONE`
 */
enum class IntakeStagingPhase {
    EMPTY,
    STAGING,
    COMMITTING,
    COMMITTED,
    UNDONE,
}

/**
 * Single staged intake item (food/drink or supplement/dose) held strictly in memory until the
 * wearer presses the explicit primary commit CTA (`INV-INT-02`: zero DB writes while staging).
 */
sealed interface StagedIntakeItem {
    val key: String
    val label: String
    val count: Int

    data class Dose(
        override val key: String,
        val compoundSpec: PkCompoundSpec,
        override val label: String,
        val quantity: DoseQuantity,
        val route: Route = compoundSpec.defaultRoute,
        val formulation: Formulation = compoundSpec.defaultFormulation,
        val fedState: FedState = FedState.AUTO,
        val doseUnknown: Boolean = false,
        val note: String = "",
        val overrideHalfLifeHours: Double? = null,
        val scheduleId: String? = null,
        val scheduleSlotKey: String? = null,
        val sourceKind: DoseSourceKind = if (scheduleId != null) DoseSourceKind.SCHEDULE else DoseSourceKind.MANUAL,
        val isInjectableOrVial: Boolean = isInjectableOrVialCompound(compoundSpec),
        override val count: Int = 1,
    ) : StagedIntakeItem {
        init {
            require(key.isNotBlank()) { "Staged dose key must not be blank" }
            require(count >= 1) { "Staged dose count must be >= 1" }
        }

        val totalQuantity: DoseQuantity
            get() = DoseQuantity(quantity.amount * count, quantity.unit)

        fun formatChipText(): String = when {
            doseUnknown -> "$label · unrecorded"
            count > 1 -> "${count}× $label · ${totalQuantity.formatCompact()}"
            else -> "$label ${quantity.formatCompact()}"
        }
    }

    data class Food(
        override val key: String,
        override val label: String,
        val item: CoreFood.Item? = null,
        val grams: Double = 100.0,
        val portionLabel: String? = null,
        val origin: String = "search",
        val quickKcal: Double? = null,
        val quickProteinG: Double? = null,
        val quickCarbsG: Double? = null,
        val quickFatG: Double? = null,
        override val count: Int = 1,
    ) : StagedIntakeItem {
        init {
            require(key.isNotBlank()) { "Staged food key must not be blank" }
            require(count >= 1) { "Staged food count must be >= 1" }
        }

        val totalGrams: Double get() = grams * count

        fun formatChipText(): String {
            val prefix = if (count > 1) "${count}× " else ""
            val detail = when {
                quickKcal != null -> "${(quickKcal * count).roundToInt()} kcal"
                portionLabel != null && count == 1 -> portionLabel
                else -> "${totalGrams.roundToInt()} g"
            }
            return "$prefix$label · $detail"
        }
    }
}

/**
 * Returns `true` strictly for injectable or vial-reconstituted compounds so U-100 syringe math
 * never clutters oral supplements (`INV-INT-08`).
 */
internal fun isInjectableOrVialCompound(
    spec: PkCompoundSpec,
    presets: List<PkPreset> = emptyList(),
): Boolean {
    if (spec.defaultRoute == Route.SUBCUTANEOUS ||
        spec.defaultRoute == Route.INTRAMUSCULAR ||
        spec.defaultRoute == Route.IV_BOLUS
    ) {
        return true
    }
    if (spec.category == PkCompoundCategory.GLP1_INCRETIN && spec.defaultRoute != Route.ORAL) {
        return true
    }
    return presets.any { preset ->
        preset.compoundId.equals(spec.id, ignoreCase = true) &&
            preset.mode == PkPresetMode.VIAL_RECONSTITUTION
    }
}

/**
 * Pre-commit snapshot of an inventory counter mutated during an atomic intake commit so `UNDO`
 * restores `pk_inventory` to byte-identical pre-commit state (even when clamping at `0.0`).
 */
data class InventoryCommitDelta(
    val compoundId: String,
    val previousItem: PkInventoryItem,
    val decrementedAmount: Double,
)

/**
 * Result returned by [UndoableCommitReceipt.undo] / [IntakeCommitExecutor.undo].
 */
sealed interface IntakeUndoResult {
    data class Undone(
        val deletedDoseCount: Int,
        val deletedFoodCount: Int,
        val restoredInventoryCount: Int,
    ) : IntakeUndoResult

    data object AlreadyUndone : IntakeUndoResult
    data object WindowExpired : IntakeUndoResult
    data object NoRollbackBound : IntakeUndoResult
}

/**
 * Immutable commit receipt capturing every row and inventory counter mutated by one atomic
 * `IntakeStagingTray` commit (`INV-INT-04`).
 */
data class UndoableCommitReceipt(
    val receiptId: String,
    val dayKey: String,
    val committedAtEpochMs: Long,
    val undoWindowMs: Long = IntakeCommitExecutor.UNDO_WINDOW_MS,
    val summaryLabel: String,
    val insertedDoseIds: List<String>,
    val insertedFoodIds: List<String>,
    val derivedFoodDoseIds: List<String> = emptyList(),
    val inventoryDeltas: List<InventoryCommitDelta> = emptyList(),
    val previousOverrides: Map<String, PkCompoundOverride?> = emptyMap(),
    val foodSyncResult: PkFoodSyncResult? = null,
) {
    internal var boundRollback: (suspend (nowEpochMs: Long, enforceWindow: Boolean) -> IntakeUndoResult)? = null

    internal val expiresAtMs: Long get() = committedAtEpochMs + undoWindowMs

    internal fun remainingUndoSeconds(nowEpochMs: Long): Long {
        val remainingMs = expiresAtMs - nowEpochMs
        return if (remainingMs > 0) 1 + (remainingMs - 1) / 1_000 else 0
    }

    fun isUndoWindowOpen(nowEpochMs: Long): Boolean =
        nowEpochMs >= committedAtEpochMs && (nowEpochMs - committedAtEpochMs) <= undoWindowMs

    suspend fun undo(
        nowEpochMs: Long = System.currentTimeMillis(),
        enforceWindow: Boolean = true,
    ): IntakeUndoResult {
        val rollback = boundRollback ?: return IntakeUndoResult.NoRollbackBound
        return rollback(nowEpochMs, enforceWindow)
    }
}

/**
 * Scopes an active 5-second [UndoableCommitReceipt] strictly to [activeDayKey] (`M-3`), ensuring
 * date switches or late-completing background commits from another date never expose or trigger
 * cross-day rollback closures.
 */
internal fun resolveActiveDayUndoReceipt(
    receipt: UndoableCommitReceipt?,
    activeDayKey: String,
): UndoableCommitReceipt? = receipt?.takeIf { it.dayKey == activeDayKey }

/**
 * Stable per-entry row identity key used to isolate `SwipeToDismissBoxState` slots in
 * `MealTimelineGroup` (`M-2`).
 */
internal fun resolveMealEntryDismissKey(entry: CoreFood.Entry): String = entry.id

/**
 * Sealed 5-state machine representing the active staging tray lifecycle.
 */
sealed interface IntakeStagingState {
    val phase: IntakeStagingPhase
    val stagedItems: List<StagedIntakeItem>

    data object Empty : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.EMPTY
        override val stagedItems: List<StagedIntakeItem> = emptyList()
    }

    data class Staging(
        val items: List<StagedIntakeItem>,
        val takenAtEpochSec: Long,
        val mealSlot: String? = null,
    ) : IntakeStagingState {
        init {
            require(items.isNotEmpty()) { "Staging state requires at least one staged item" }
        }

        override val phase: IntakeStagingPhase = IntakeStagingPhase.STAGING
        override val stagedItems: List<StagedIntakeItem> = items
    }

    data class Committing(
        val items: List<StagedIntakeItem>,
        val takenAtEpochSec: Long,
        val mealSlot: String? = null,
    ) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.COMMITTING
        override val stagedItems: List<StagedIntakeItem> = items
    }

    data class Committed(
        val receipt: UndoableCommitReceipt,
    ) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.COMMITTED
        override val stagedItems: List<StagedIntakeItem> = emptyList()
    }

    data class Undone(
        val receipt: UndoableCommitReceipt,
    ) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.UNDONE
        override val stagedItems: List<StagedIntakeItem> = emptyList()
    }
}

/**
 * Pure deterministic reducer for [IntakeStagingState] (`INV-INT-02`, `INV-INT-03`).
 * Zero side effects and zero DB writes.
 */
object IntakeStagingReducer {

    const val MAX_ITEM_COUNT: Int = 20

    /**
     * Idempotent preset/item toggle (`INV-INT-03`):
     * - Absent -> stages item (`count = 1`)
     * - Already staged -> removes item (never duplicates on double/triple tap!)
     */
    fun toggleStage(
        state: IntakeStagingState,
        item: StagedIntakeItem,
        takenAtEpochSec: Long,
        mealSlot: String? = null,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Committing -> state
        is IntakeStagingState.Staging -> {
            val exists = state.items.any { it.key == item.key }
            if (exists) {
                val remaining = state.items.filterNot { it.key == item.key }
                if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
            } else {
                state.copy(items = state.items + item)
            }
        }
        IntakeStagingState.Empty,
        is IntakeStagingState.Committed,
        is IntakeStagingState.Undone,
        -> IntakeStagingState.Staging(
            items = listOf(item),
            takenAtEpochSec = takenAtEpochSec,
            mealSlot = mealSlot,
        )
    }

    /** Explicit `− / +` stepper on an already staged chip; stepping to `0` removes the chip. */
    fun stepItemCount(
        state: IntakeStagingState,
        key: String,
        delta: Int,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging || delta == 0) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val target = state.items[idx]
        val nextCount = target.count + delta
        if (nextCount <= 0) {
            val remaining = state.items.filterNot { it.key == key }
            return if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
        }
        val clamped = nextCount.coerceAtMost(MAX_ITEM_COUNT)
        val updated = when (target) {
            is StagedIntakeItem.Dose -> target.copy(count = clamped)
            is StagedIntakeItem.Food -> target.copy(count = clamped)
        }
        val nextItems = state.items.toMutableList().apply { set(idx, updated) }
        return state.copy(items = nextItems)
    }

    /** Updates progressive-disclosure fields on a staged dose item strictly in memory. */
    fun updateDoseItem(
        state: IntakeStagingState,
        key: String,
        transform: (StagedIntakeItem.Dose) -> StagedIntakeItem.Dose,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val current = state.items[idx] as? StagedIntakeItem.Dose ?: return state
        val nextItems = state.items.toMutableList().apply { set(idx, transform(current)) }
        return state.copy(items = nextItems)
    }

    /** Updates portion/grams/label fields on a staged food item strictly in memory. */
    fun updateFoodItem(
        state: IntakeStagingState,
        key: String,
        transform: (StagedIntakeItem.Food) -> StagedIntakeItem.Food,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val current = state.items[idx] as? StagedIntakeItem.Food ?: return state
        val nextItems = state.items.toMutableList().apply { set(idx, transform(current)) }
        return state.copy(items = nextItems)
    }

    /** Stages a batch of items atomically in memory (habits, combos, yesterday meals, stacks). */
    fun stageAll(
        state: IntakeStagingState,
        itemsToStage: List<StagedIntakeItem>,
        takenAtEpochSec: Long,
        mealSlot: String? = null,
    ): IntakeStagingState {
        if (itemsToStage.isEmpty()) return state
        return when (state) {
            is IntakeStagingState.Committing -> state
            is IntakeStagingState.Staging -> {
                val merged = LinkedHashMap<String, StagedIntakeItem>()
                for (existing in state.items) merged[existing.key] = existing
                for (incoming in itemsToStage) merged[incoming.key] = incoming
                state.copy(
                    items = merged.values.toList(),
                    mealSlot = mealSlot ?: state.mealSlot,
                )
            }
            IntakeStagingState.Empty,
            is IntakeStagingState.Committed,
            is IntakeStagingState.Undone,
            -> {
                val deduped = LinkedHashMap<String, StagedIntakeItem>()
                for (incoming in itemsToStage) deduped[incoming.key] = incoming
                IntakeStagingState.Staging(
                    items = deduped.values.toList(),
                    takenAtEpochSec = takenAtEpochSec,
                    mealSlot = mealSlot,
                )
            }
        }
    }

    fun updateTimestamp(
        state: IntakeStagingState,
        takenAtEpochSec: Long,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Staging -> state.copy(takenAtEpochSec = takenAtEpochSec)
        else -> state
    }

    fun updateMealSlot(
        state: IntakeStagingState,
        mealSlot: String?,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Staging -> state.copy(mealSlot = mealSlot)
        else -> state
    }

    fun removeItem(
        state: IntakeStagingState,
        key: String,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val remaining = state.items.filterNot { it.key == key }
        return if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
    }

    fun clear(state: IntakeStagingState): IntakeStagingState =
        if (state is IntakeStagingState.Committing) state else IntakeStagingState.Empty

    fun beginCommit(state: IntakeStagingState): IntakeStagingState = when (state) {
        is IntakeStagingState.Staging -> IntakeStagingState.Committing(
            items = state.items,
            takenAtEpochSec = state.takenAtEpochSec,
            mealSlot = state.mealSlot,
        )
        else -> state
    }

    fun markCommitted(
        state: IntakeStagingState,
        receipt: UndoableCommitReceipt,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Committing -> IntakeStagingState.Committed(receipt)
        else -> state
    }

    fun markCommitFailed(state: IntakeStagingState): IntakeStagingState = when (state) {
        is IntakeStagingState.Committing -> {
            if (state.items.isEmpty()) {
                IntakeStagingState.Empty
            } else {
                IntakeStagingState.Staging(state.items, state.takenAtEpochSec, state.mealSlot)
            }
        }
        else -> state
    }

    fun markUndone(
        state: IntakeStagingState,
        receipt: UndoableCommitReceipt,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Committed -> IntakeStagingState.Undone(receipt)
        else -> state
    }

    fun formatPrimaryCtaLabel(items: List<StagedIntakeItem>): String {
        val foodCount = items.count { it is StagedIntakeItem.Food }
        val doseCount = items.count { it is StagedIntakeItem.Dose }
        val doseText = if (doseCount == 1) "1 Dose" else "$doseCount Doses"
        return when {
            foodCount > 0 && doseCount > 0 -> "Log Meal & $doseText"
            doseCount > 0 -> "Log $doseText"
            foodCount == 1 -> "Log Meal"
            foodCount > 1 -> "Log $foodCount Food Items"
            else -> "Log Intake"
        }
    }

    fun formatCommittedSummaryLabel(items: List<StagedIntakeItem>): String {
        val foodCount = items.count { it is StagedIntakeItem.Food }
        val doseCount = items.count { it is StagedIntakeItem.Dose }
        val doseText = if (doseCount == 1) "1 Dose" else "$doseCount Doses"
        return when {
            foodCount > 0 && doseCount > 0 -> "Logged Meal & $doseText"
            doseCount > 0 -> "Logged $doseText"
            foodCount == 1 -> "Logged Meal"
            foodCount > 1 -> "Logged $foodCount Food Items"
            else -> "Logged Intake"
        }
    }
}

/**
 * Pure JVM testable storage adapter over [CoreFood] and [FoodHealthConnect].
 */
interface IntakeFoodBackend {
    fun logCart(
        lines: List<CoreFood.CartLine>,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
    ): List<CoreFood.Entry>

    fun logQuick(
        name: String,
        kcal: Double,
        proteinG: Double?,
        carbsG: Double?,
        fatG: Double?,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
    ): List<CoreFood.Entry>

    fun deleteEntries(ids: List<String>): List<CoreFood.Entry>

    fun editEntry(
        id: String,
        grams: Double?,
        atEpochSec: Long?,
        mealSlot: String?,
        changeMeal: Boolean,
    ): Pair<CoreFood.Entry, CoreFood.Entry>? = null

    fun entriesForDay(dayKey: String): List<CoreFood.Entry>

    suspend fun onEntriesWritten(entries: List<CoreFood.Entry>) {}

    suspend fun onEntriesDeleted(entries: List<CoreFood.Entry>) {}

    suspend fun onEntryReplaced(old: CoreFood.Entry, new: CoreFood.Entry) {}
}

/**
 * Production Android [IntakeFoodBackend] backed by [CoreFood] and [FoodHealthConnect].
 */
class CoreFoodIntakeBackend(
    private val context: Context,
) : IntakeFoodBackend {
    override fun logCart(
        lines: List<CoreFood.CartLine>,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
    ): List<CoreFood.Entry> = CoreFood.logCart(lines, atEpochSec, mealSlot, origin = origin)

    override fun logQuick(
        name: String,
        kcal: Double,
        proteinG: Double?,
        carbsG: Double?,
        fatG: Double?,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
    ): List<CoreFood.Entry> = CoreFood.quick(
        name = name,
        kcal = kcal,
        protein = proteinG,
        carbs = carbsG,
        fat = fatG,
        atEpoch = atEpochSec,
        meal = mealSlot,
        origin = origin,
    )

    override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> =
        if (ids.isEmpty()) emptyList() else CoreFood.delete(ids)

    override fun editEntry(
        id: String,
        grams: Double?,
        atEpochSec: Long?,
        mealSlot: String?,
        changeMeal: Boolean,
    ): Pair<CoreFood.Entry, CoreFood.Entry>? =
        CoreFood.edit(id = id, grams = grams, atEpoch = atEpochSec, meal = mealSlot, changeMeal = changeMeal)

    override fun entriesForDay(dayKey: String): List<CoreFood.Entry> =
        CoreFood.day(dayKey)?.meals?.flatMap { it.entries }.orEmpty()

    override suspend fun onEntriesWritten(entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) {
            FoodHealthConnect.wrote(context, entries)
        }
    }

    override suspend fun onEntriesDeleted(entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) {
            FoodHealthConnect.removed(context, entries)
        }
    }

    override suspend fun onEntryReplaced(old: CoreFood.Entry, new: CoreFood.Entry) {
        FoodHealthConnect.replaced(context, old = old, new = new)
    }
}

/**
 * Atomic transactional commit & 5-second `UNDO` rollback engine (`INV-INT-04`, `INV-INT-05`).
 *
 * Guarantees:
 * - Every DB/CoreFood/PK-sync call runs strictly on [Dispatchers.IO].
 * - Pre-commit `pk_inventory` and `pk_compound_overrides` snapshots are captured before mutation
 *   so `undo()` restores byte-identical pre-commit state (including clamped `0.0` inventory edge cases).
 * - Every food commit eagerly runs [PkFoodSyncEngine.reconcileDay] before returning.
 * - Undo removes food entries then reconciles orphans so `pk_food_suppressions` stays untouched.
 */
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
    ): UndoableCommitReceipt {
        require(items.isNotEmpty()) { "Cannot commit an empty staging tray" }

        val receipt = withContext(ioDispatcher) {
            val doseItems = items.filterIsInstance<StagedIntakeItem.Dose>()
            val foodItems = items.filterIsInstance<StagedIntakeItem.Food>()

            // 1. Snapshot affected inventory & personal overrides before any write.
            val preInventoryByKey = LinkedHashMap<String, PkInventoryItem>()
            val preOverridesByKey = LinkedHashMap<String, PkCompoundOverride?>()
            for (d in doseItems) {
                val key = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                if (!preInventoryByKey.containsKey(key)) {
                    biohackStore.getInventory(key)?.let { preInventoryByKey[key] = it }
                }
                if (d.overrideHalfLifeHours != null && !preOverridesByKey.containsKey(key)) {
                    preOverridesByKey[key] = biohackStore.getCompoundOverride(key)
                }
            }

            val insertedDoseIds = mutableListOf<String>()
            val insertedDoseCompoundKeys = LinkedHashSet<String>()
            val mutatedOverrideKeys = LinkedHashSet<String>()
            val insertedFoodEntries = mutableListOf<CoreFood.Entry>()

            try {
                // 2. Insert staged doses (manual or confirmed schedule slot) + optional t½ overrides.
                for (d in doseItems) {
                    val compoundKey = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                    val event = buildDoseEventFromStaged(d, takenAtEpochSec)
                    if (d.scheduleId != null && d.scheduleSlotKey != null) {
                        val inserted = biohackStore.confirmScheduledDose(
                            scheduleId = d.scheduleId,
                            slotKey = d.scheduleSlotKey,
                            doseEvent = event,
                        )
                        if (inserted) {
                            insertedDoseIds += event.id
                            insertedDoseCompoundKeys += compoundKey
                        }
                    } else {
                        biohackStore.logDose(event)
                        insertedDoseIds += event.id
                        insertedDoseCompoundKeys += compoundKey
                    }
                    val overrideHours = d.overrideHalfLifeHours
                    if (overrideHours != null && overrideHours.isFinite() && overrideHours > 0.0) {
                        biohackStore.upsertCompoundOverride(
                            PkCompoundOverride(
                                compoundId = d.compoundSpec.id,
                                overrideHalfLifeHours = overrideHours,
                                note = d.note.trim().ifBlank { "Personal override" },
                                updatedAtEpochSec = takenAtEpochSec,
                            ),
                        )
                        mutatedOverrideKeys += compoundKey
                    }
                }

                // 3. Record exact pre-commit inventory snapshots for EVERY inserted dose compound,
                //    even when pre-commit remainingAmount == 0.0 (delta == 0.0), so undo() never
                //    lets BiohackStore.deleteDose fabricate phantom +doseAmount inventory (INV-INT-04).
                val inventoryDeltas = preInventoryByKey.mapNotNull { (key, prev) ->
                    if (key !in insertedDoseCompoundKeys) return@mapNotNull null
                    val after = biohackStore.getInventory(key)
                    val delta = (prev.remainingAmount - (after?.remainingAmount ?: prev.remainingAmount))
                        .coerceAtLeast(0.0)
                    InventoryCommitDelta(
                        compoundId = key,
                        previousItem = prev,
                        decrementedAmount = delta,
                    )
                }

                // 4. Insert staged food items + eagerly reconcile Food -> PK on Dispatchers.IO (INV-INT-05).
                val cartFoods = foodItems.filter { it.item != null }
                val quickFoods = foodItems.filter { it.item == null && it.quickKcal != null }

                if (cartFoods.isNotEmpty()) {
                    val lines = cartFoods.map { food ->
                        CoreFood.CartLine(
                            item = food.item!!,
                            grams = food.totalGrams,
                            portionLabel = if (food.count == 1) food.portionLabel else null,
                            origin = food.origin,
                        )
                    }
                    val fallbackOrigin = lines.mapNotNull { it.origin }.distinct().singleOrNull() ?: "search"
                    insertedFoodEntries += foodBackend.logCart(lines, takenAtEpochSec, mealSlot, fallbackOrigin)
                }

                for (qf in quickFoods) {
                    val factor = qf.count.toDouble()
                    insertedFoodEntries += foodBackend.logQuick(
                        name = qf.label,
                        kcal = (qf.quickKcal ?: 0.0) * factor,
                        proteinG = qf.quickProteinG?.let { it * factor },
                        carbsG = qf.quickCarbsG?.let { it * factor },
                        fatG = qf.quickFatG?.let { it * factor },
                        atEpochSec = takenAtEpochSec,
                        mealSlot = mealSlot,
                        origin = qf.origin,
                    )
                }

                if (insertedFoodEntries.isNotEmpty()) {
                    foodBackend.onEntriesWritten(insertedFoodEntries)
                }

                var syncResult: PkFoodSyncResult? = null
                var derivedDoseIds: List<String> = emptyList()
                if (insertedFoodEntries.isNotEmpty()) {
                    val localDate = LocalDate.parse(dayKey)
                    val dayStart = localDate.atStartOfDay(zone).toEpochSecond()
                    val dayEnd = localDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
                    val beforeIds = biohackStore.dosesForWindow(dayStart, dayEnd).map { it.id }.toSet()
                    val dayEntries = foodBackend.entriesForDay(dayKey)
                    syncResult = PkFoodSyncEngine.reconcileDay(
                        dayKey = dayKey,
                        entries = dayEntries,
                        store = biohackStore,
                        zone = zone,
                    )
                    val afterDoses = biohackStore.dosesForWindow(dayStart, dayEnd)
                    derivedDoseIds = afterDoses
                        .filter { it.id !in beforeIds && it.sourceKind.isFoodDerived }
                        .map { it.id }
                }

                val committedAtMs = nowEpochMs ?: System.currentTimeMillis()
                UndoableCommitReceipt(
                    receiptId = "rcpt_${UUID.randomUUID().toString().take(8)}",
                    dayKey = dayKey,
                    committedAtEpochMs = committedAtMs,
                    undoWindowMs = UNDO_WINDOW_MS,
                    summaryLabel = IntakeStagingReducer.formatCommittedSummaryLabel(items),
                    insertedDoseIds = insertedDoseIds,
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    derivedFoodDoseIds = derivedDoseIds,
                    inventoryDeltas = inventoryDeltas,
                    previousOverrides = preOverridesByKey,
                    foodSyncResult = syncResult,
                )
            } catch (t: Throwable) {
                rollbackPartialCommitLocked(
                    dayKey = dayKey,
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    insertedDoseIds = insertedDoseIds,
                    insertedDoseCompoundKeys = insertedDoseCompoundKeys,
                    mutatedOverrideKeys = mutatedOverrideKeys,
                    preInventoryByKey = preInventoryByKey,
                    preOverridesByKey = preOverridesByKey,
                    biohackStore = biohackStore,
                    foodBackend = foodBackend,
                    zone = zone,
                )
                throw t
            }
        }

        val undoneFlag = AtomicBoolean(false)
        receipt.boundRollback = { undoNowMs, enforceWindow ->
            if (!undoneFlag.compareAndSet(false, true)) {
                IntakeUndoResult.AlreadyUndone
            } else {
                val result = undo(
                    receipt = receipt,
                    biohackStore = biohackStore,
                    foodBackend = foodBackend,
                    zone = zone,
                    nowEpochMs = undoNowMs,
                    enforceWindow = enforceWindow,
                    ioDispatcher = ioDispatcher,
                )
                if (result !is IntakeUndoResult.Undone) {
                    undoneFlag.set(false)
                }
                result
            }
        }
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
    ): IntakeUndoResult {
        if (enforceWindow && !receipt.isUndoWindowOpen(nowEpochMs)) {
            return IntakeUndoResult.WindowExpired
        }
        return withContext(ioDispatcher) {
            // 1. Delete inserted food entries first.
            val removedFoods = if (receipt.insertedFoodIds.isNotEmpty()) {
                foodBackend.deleteEntries(receipt.insertedFoodIds)
            } else {
                emptyList()
            }
            if (removedFoods.isNotEmpty()) {
                foodBackend.onEntriesDeleted(removedFoods)
            }

            // 2. Delete inserted manual/scheduled doses.
            var deletedDoses = 0
            for (doseId in receipt.insertedDoseIds) {
                if (biohackStore.deleteDose(doseId)) {
                    deletedDoses++
                }
            }

            // 3. Reconcile day so derived food doses are cleanly orphan-deleted WITHOUT writing
            //    suppression tombstones into `pk_food_suppressions`.
            if (receipt.insertedFoodIds.isNotEmpty() || receipt.derivedFoodDoseIds.isNotEmpty()) {
                val remainingEntries = foodBackend.entriesForDay(receipt.dayKey)
                PkFoodSyncEngine.reconcileDay(
                    dayKey = receipt.dayKey,
                    entries = remainingEntries,
                    store = biohackStore,
                    zone = zone,
                )
            }

            // 4. Restore personal half-life overrides to exact pre-commit state.
            for ((compoundId, previousOverride) in receipt.previousOverrides) {
                if (previousOverride == null) {
                    biohackStore.deleteCompoundOverride(compoundId)
                } else {
                    biohackStore.upsertCompoundOverride(previousOverride)
                }
            }

            // 5. Restore pk_inventory counters to byte-identical pre-commit state.
            for (delta in receipt.inventoryDeltas) {
                biohackStore.upsertInventory(delta.previousItem)
            }

            IntakeUndoResult.Undone(
                deletedDoseCount = deletedDoses,
                deletedFoodCount = removedFoods.size,
                restoredInventoryCount = receipt.inventoryDeltas.size,
            )
        }
    }

    suspend fun commitDeleteFoodEntries(
        entriesToDelete: List<CoreFood.Entry>,
        dayKey: String,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = ZoneId.systemDefault(),
        summaryLabel: String? = null,
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UndoableCommitReceipt {
        require(entriesToDelete.isNotEmpty()) { "Cannot delete an empty food entry list" }
        val snapshotted = entriesToDelete.toList()
        val receipt = withContext(ioDispatcher) {
            val removed = foodBackend.deleteEntries(snapshotted.map { it.id })
            if (removed.isNotEmpty()) {
                foodBackend.onEntriesDeleted(removed)
            }
            val remaining = foodBackend.entriesForDay(dayKey)
            val syncResult = PkFoodSyncEngine.reconcileDay(
                dayKey = dayKey,
                entries = remaining,
                store = biohackStore,
                zone = zone,
            )
            val committedAtMs = nowEpochMs ?: System.currentTimeMillis()
            val resolvedSummary = summaryLabel ?: if (snapshotted.size == 1) {
                "Removed ${snapshotted.first().name}"
            } else {
                "Removed ${snapshotted.size} food items"
            }
            UndoableCommitReceipt(
                receiptId = "rcpt_del_${UUID.randomUUID().toString().take(8)}",
                dayKey = dayKey,
                committedAtEpochMs = committedAtMs,
                undoWindowMs = UNDO_WINDOW_MS,
                summaryLabel = resolvedSummary,
                insertedDoseIds = emptyList(),
                insertedFoodIds = emptyList(),
                foodSyncResult = syncResult,
            )
        }

        val undoneFlag = AtomicBoolean(false)
        receipt.boundRollback = { undoNowMs, enforceWindow ->
            if (enforceWindow && !receipt.isUndoWindowOpen(undoNowMs)) {
                IntakeUndoResult.WindowExpired
            } else if (!undoneFlag.compareAndSet(false, true)) {
                IntakeUndoResult.AlreadyUndone
            } else {
                withContext(ioDispatcher) {
                    val restored = mutableListOf<CoreFood.Entry>()
                    for (entry in snapshotted) {
                        val item = FoodPortionPresetResolver.reconstructItemFromEntryOrNull(entry)
                        val grams = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
                        if (item != null && grams != null) {
                            val origin = entry.origin.ifBlank { "search" }
                            restored += foodBackend.logCart(
                                lines = listOf(
                                    CoreFood.CartLine(
                                        item = item,
                                        grams = grams,
                                        portionLabel = entry.portionLabel,
                                        origin = origin,
                                    ),
                                ),
                                atEpochSec = entry.loggedAt,
                                mealSlot = entry.meal,
                                origin = origin,
                            )
                        } else {
                            restored += foodBackend.logQuick(
                                name = entry.name,
                                kcal = (entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(0.0),
                                proteinG = entry.totals["protein_g"],
                                carbsG = entry.totals["carbs_g"],
                                fatG = entry.totals["fat_g"],
                                atEpochSec = entry.loggedAt,
                                mealSlot = entry.meal,
                                origin = entry.origin.ifBlank { "quick" },
                            )
                        }
                    }
                    if (restored.isNotEmpty()) {
                        foodBackend.onEntriesWritten(restored)
                    }
                    PkFoodSyncEngine.reconcileDay(
                        dayKey = dayKey,
                        entries = foodBackend.entriesForDay(dayKey),
                        store = biohackStore,
                        zone = zone,
                    )
                    IntakeUndoResult.Undone(
                        deletedDoseCount = 0,
                        deletedFoodCount = restored.size,
                        restoredInventoryCount = 0,
                    )
                }
            }
        }
        return receipt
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
    ): UndoableCommitReceipt? {
        val pair = withContext(ioDispatcher) {
            val edited = foodBackend.editEntry(
                id = entry.id,
                grams = newGrams,
                atEpochSec = newAtEpochSec,
                mealSlot = newMealSlot,
                changeMeal = changeMeal,
            ) ?: return@withContext null
            val (updated, previous) = edited
            foodBackend.onEntryReplaced(old = previous, new = updated)
            val sync = PkFoodSyncEngine.reconcileDay(
                dayKey = updated.day,
                entries = foodBackend.entriesForDay(updated.day),
                store = biohackStore,
                zone = zone,
            )
            if (previous.day != updated.day) {
                PkFoodSyncEngine.reconcileDay(
                    dayKey = previous.day,
                    entries = foodBackend.entriesForDay(previous.day),
                    store = biohackStore,
                    zone = zone,
                )
            }
            Triple(updated, previous, sync)
        } ?: return null

        val (updated, previous, syncResult) = pair
        val committedAtMs = nowEpochMs ?: System.currentTimeMillis()
        val receipt = UndoableCommitReceipt(
            receiptId = "rcpt_edit_${UUID.randomUUID().toString().take(8)}",
            dayKey = updated.day,
            committedAtEpochMs = committedAtMs,
            undoWindowMs = UNDO_WINDOW_MS,
            summaryLabel = "Updated ${updated.name}",
            insertedDoseIds = emptyList(),
            insertedFoodIds = emptyList(),
            foodSyncResult = syncResult,
        )
        val undoneFlag = AtomicBoolean(false)
        receipt.boundRollback = { undoNowMs, enforceWindow ->
            if (enforceWindow && !receipt.isUndoWindowOpen(undoNowMs)) {
                IntakeUndoResult.WindowExpired
            } else if (!undoneFlag.compareAndSet(false, true)) {
                IntakeUndoResult.AlreadyUndone
            } else {
                withContext(ioDispatcher) {
                    val reverted = foodBackend.editEntry(
                        id = updated.id,
                        grams = previous.grams,
                        atEpochSec = previous.loggedAt,
                        mealSlot = previous.meal,
                        changeMeal = true,
                    )
                    if (reverted != null) {
                        foodBackend.onEntryReplaced(old = reverted.second, new = reverted.first)
                    }
                    PkFoodSyncEngine.reconcileDay(
                        dayKey = previous.day,
                        entries = foodBackend.entriesForDay(previous.day),
                        store = biohackStore,
                        zone = zone,
                    )
                    if (previous.day != updated.day) {
                        PkFoodSyncEngine.reconcileDay(
                            dayKey = updated.day,
                            entries = foodBackend.entriesForDay(updated.day),
                            store = biohackStore,
                            zone = zone,
                        )
                    }
                    IntakeUndoResult.Undone(
                        deletedDoseCount = 0,
                        deletedFoodCount = if (reverted != null) 1 else 0,
                        restoredInventoryCount = 0,
                    )
                }
            }
        }
        return receipt
    }

    private fun rollbackPartialCommitLocked(
        dayKey: String,
        insertedFoodIds: List<String>,
        insertedDoseIds: List<String>,
        insertedDoseCompoundKeys: Set<String>,
        mutatedOverrideKeys: Set<String>,
        preInventoryByKey: Map<String, PkInventoryItem>,
        preOverridesByKey: Map<String, PkCompoundOverride?>,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId,
    ) {
        if (insertedFoodIds.isNotEmpty()) {
            try {
                foodBackend.deleteEntries(insertedFoodIds)
            } catch (_: Exception) {
                // Best-effort compensating rollback; original exception is rethrown by caller.
            }
        }
        for (doseId in insertedDoseIds) {
            try {
                biohackStore.deleteDose(doseId)
            } catch (_: Exception) {
                // Best-effort compensating rollback.
            }
        }
        if (insertedFoodIds.isNotEmpty()) {
            try {
                PkFoodSyncEngine.reconcileDay(dayKey, foodBackend.entriesForDay(dayKey), biohackStore, zone)
            } catch (_: Exception) {
                // Best-effort compensating rollback.
            }
        }
        for (key in mutatedOverrideKeys) {
            try {
                val prev = preOverridesByKey[key]
                if (prev == null) biohackStore.deleteCompoundOverride(key) else biohackStore.upsertCompoundOverride(prev)
            } catch (_: Exception) {
                // Best-effort compensating rollback.
            }
        }
        for (key in insertedDoseCompoundKeys) {
            preInventoryByKey[key]?.let { prev ->
                try {
                    biohackStore.upsertInventory(prev)
                } catch (_: Exception) {
                    // Best-effort compensating rollback.
                }
            }
        }
    }

    private fun buildDoseEventFromStaged(
        staged: StagedIntakeItem.Dose,
        takenAtEpochSec: Long,
    ): DoseEvent = createDoseEventForSpec(
        id = "dose_${UUID.randomUUID().toString().take(8)}",
        spec = staged.compoundSpec,
        quantity = staged.totalQuantity,
        takenAtEpochSec = takenAtEpochSec,
        route = staged.route,
        formulation = staged.formulation,
        fedState = staged.fedState,
        scheduleId = staged.scheduleId,
        doseUnknown = staged.doseUnknown,
        note = staged.note,
        overrideHalfLifeHours = staged.overrideHalfLifeHours,
    ).copy(
        sourceKind = staged.sourceKind,
        externalRefId = staged.scheduleSlotKey,
    )
}

/**
 * Shared bottom staging tray (`INV-INT-02`, `INV-INT-03`) rendered inside [GooseIntakeCaptureSheet].
 * Displays staged chips with explicit `− / +` steppers, `More ▾` disclosure affordance on doses,
 * and the sole explicit commit CTA (`"Log 1 Dose"`, `"Log Meal & 2 Doses"`).
 */
@Composable
internal fun IntakeStagingTray(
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
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        IntakeStagingTrayHeader(
            itemCount = items.size,
            enabled = !isCommitting,
            onClear = onClear,
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items = items, key = { it.key }) { item ->
                IntakeStagedChip(
                    item = item,
                    inspected = item.key == inspectedDoseKey,
                    enabled = !isCommitting,
                    onDecrement = { onStepCount(item.key, -1) },
                    onIncrement = { onStepCount(item.key, +1) },
                    onToggleInspect = if (item is StagedIntakeItem.Dose) {
                        { onToggleInspectDose(item.key) }
                    } else {
                        null
                    },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        GoosePrimaryButton(
            text = if (isCommitting) "Logging..." else ctaLabel,
            enabled = !isCommitting,
            onClick = onCommit,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun IntakeStagingTrayHeader(
    itemCount: Int,
    enabled: Boolean,
    onClear: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "STAGED ($itemCount)",
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
        )
        Text(
            text = "CLEAR",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            modifier = Modifier.goosePressable(
                enabled = enabled,
                pressedScale = 0.96f,
                role = Role.Button,
                onClick = onClear,
            ),
        )
    }
}

@Composable
private fun IntakeStagedChip(
    item: StagedIntakeItem,
    inspected: Boolean,
    enabled: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    onToggleInspect: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val text = when (item) {
        is StagedIntakeItem.Dose -> item.formatChipText()
        is StagedIntakeItem.Food -> item.formatChipText()
    }
    Row(
        modifier = Modifier
            .clip(GooseShapes.Control)
            .background(tokens.surfaceInstrument)
            .border(
                width = if (inspected) 1.dp else 0.5.dp,
                color = if (inspected) tokens.contentPrimary else tokens.borderHairline,
                shape = GooseShapes.Control,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = text,
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IntakeChipStepperButton("−", enabled = enabled, onClick = onDecrement)
        IntakeChipStepperButton("+", enabled = enabled, onClick = onIncrement)
        if (onToggleInspect != null) {
            Text(
                text = if (inspected) "Less ▴" else "More ▾",
                style = GooseType.MonoCaption.copy(
                    color = if (inspected) tokens.contentPrimary else tokens.signalLabActive,
                ),
                modifier = Modifier.goosePressable(
                    enabled = enabled,
                    pressedScale = 0.96f,
                    role = Role.Button,
                    onClick = onToggleInspect,
                ),
            )
        }
    }
}

@Composable
private fun IntakeChipStepperButton(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 24.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
            .goosePressable(enabled = enabled, pressedScale = 0.94f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
        )
    }
}

/**
 * Calm obsidian 5-second `UNDO` snackbar surface (`INV-INT-04`).
 * Automatically expires after [UndoableCommitReceipt.undoWindowMs] (`5_000 ms`) when not tapped.
 */
@Composable
internal fun IntakeUndoSnackbar(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    var nowMs by remember(receipt.receiptId) {
        mutableLongStateOf(System.currentTimeMillis())
    }

    LaunchedEffect(receipt.receiptId, undoInFlight) {
        if (undoInFlight) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            val remainingMs = receipt.expiresAtMs - nowMs
            if (remainingMs <= 0) break
            delay((remainingMs - 1) % 1_000 + 1)
        }
        onExpired()
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceDock)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = receipt.summaryLabel,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = String.format(Locale.US, "Undo available for %ds", receipt.remainingUndoSeconds(nowMs)),
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .heightIn(min = 36.dp)
                .clip(GooseShapes.Control)
                .background(tokens.surfaceActionPrimary)
                .goosePressable(
                    enabled = !undoInFlight,
                    pressedScale = 0.96f,
                    role = Role.Button,
                    onClick = onUndo,
                )
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (undoInFlight) "UNDOING" else "UNDO",
                style = GooseType.MonoLabel.copy(color = tokens.contentOnActionPrimary),
            )
        }
    }
}
