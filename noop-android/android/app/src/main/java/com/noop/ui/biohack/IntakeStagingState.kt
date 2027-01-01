package com.noop.ui.biohack

import com.noop.biohack.JournalQuantity
import com.noop.biohack.StackRecipe
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.data.JournalFoodItem
import com.noop.readmodel.IntakeUndoOutcome
import com.noop.readmodel.JournalFailureReason
import java.util.UUID
import kotlin.math.roundToInt

internal sealed interface DoseWriteState {
    data object Ready : DoseWriteState
    data object Pending : DoseWriteState
    data class Failed(
        val reason: String,
        val canDeleteJournalOnly: Boolean = false,
        val kind: JournalFailureKind = JournalFailureKind.Rejected,
    ) : DoseWriteState
}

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
        val occurrenceId: String = "dose_${UUID.randomUUID()}",
        val journalQuantity: JournalQuantity? = null,
        val enteredName: String? = null,
        val stackRecipe: StackRecipe? = null,
        val injectionSite: String? = null,
        val injectionSiteSource: String? = null,
        val lotId: String? = null,
        val presetId: String? = null,
        val programId: String? = null,
        val scheduleStepIndex: Int? = null,
    ) : StagedIntakeItem {
        init {
            require(key.isNotBlank()) { "Staged dose key must not be blank" }
            require(count >= 1) { "Staged dose count must be >= 1" }
        }
        val totalQuantity: DoseQuantity get() = DoseQuantity(quantity.amount * count, quantity.unit)
        fun formatChipText(): String = when {
            journalQuantity != null -> "$label ${journalQuantity.times(count)}"
            doseUnknown -> "$label · unrecorded"
            count > 1 -> "${count}× $label · ${GooseFormatter.amount(totalQuantity.amount, totalQuantity.unit).text}"
            else -> "$label ${GooseFormatter.amount(quantity.amount, quantity.unit).text}"
        }
    }

    data class Food(
        override val key: String,
        override val label: String,
        val item: JournalFoodItem? = null,
        val grams: Double? = if (item?.portionTotals != null) null else 100.0,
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
        val totalGrams: Double? get() = grams?.times(count)
        fun formatChipText(): String {
            val prefix = if (count > 1) "${count}× " else ""
            val weight = totalGrams
            val detail = when {
                quickKcal != null -> "${(quickKcal * count).roundToInt()} kcal"
                weight == null -> if (count == 1) "1 portion, weight not recorded" else "weight not recorded"
                portionLabel != null && count == 1 -> portionLabel
                else -> "${weight.roundToInt()} g"
            }
            return "$prefix$label · $detail"
        }
    }
}

sealed interface IntakeUndoResult {
    data class Undone(val deletedDoseCount: Int, val deletedFoodCount: Int, val restoredInventoryCount: Int) : IntakeUndoResult
    data class Recovered(val doseId: String) : IntakeUndoResult
    /** [isChangedSince]: nothing went, because one of the records was changed since. The same Undo is refused every time then. */
    data class Failed(
        val message: String, val kind: JournalFailureKind = JournalFailureKind.Rejected, val isChangedSince: Boolean = false,
    ) : IntakeUndoResult
    data object AlreadyUndone : IntakeUndoResult
    data object WindowExpired : IntakeUndoResult
    data object NoRollbackBound : IntakeUndoResult
}

internal fun IntakeUndoResult.outcome(): IntakeUndoOutcome = when (this) {
    is IntakeUndoResult.Undone -> IntakeUndoOutcome.Undone(deletedDoseCount, deletedFoodCount, restoredInventoryCount)
    is IntakeUndoResult.Recovered -> IntakeUndoOutcome.Recovered(doseId)
    is IntakeUndoResult.Failed -> IntakeUndoOutcome.Failed(message, when (kind) {
        JournalFailureKind.Busy -> JournalFailureReason.Busy
        JournalFailureKind.Storage -> JournalFailureReason.Storage
        JournalFailureKind.Rejected -> JournalFailureReason.Rejected
    }, isChangedSince)
    IntakeUndoResult.AlreadyUndone -> IntakeUndoOutcome.AlreadyUndone
    IntakeUndoResult.WindowExpired -> IntakeUndoOutcome.WindowExpired
    IntakeUndoResult.NoRollbackBound -> IntakeUndoOutcome.NoRollbackBound
}

internal fun IntakeUndoOutcome.hostResult(): IntakeUndoResult = when (this) {
    is IntakeUndoOutcome.Undone -> IntakeUndoResult.Undone(deletedDoseCount, deletedFoodCount, restoredInventoryCount)
    is IntakeUndoOutcome.Recovered -> IntakeUndoResult.Recovered(doseId)
    is IntakeUndoOutcome.Failed -> IntakeUndoResult.Failed(message, when (kind) {
        JournalFailureReason.Busy -> JournalFailureKind.Busy
        JournalFailureReason.Storage -> JournalFailureKind.Storage
        JournalFailureReason.Rejected -> JournalFailureKind.Rejected
    }, isChangedSince)
    IntakeUndoOutcome.AlreadyUndone -> IntakeUndoResult.AlreadyUndone
    IntakeUndoOutcome.WindowExpired -> IntakeUndoResult.WindowExpired
    IntakeUndoOutcome.NoRollbackBound -> IntakeUndoResult.NoRollbackBound
}

sealed interface IntakeStagingState {
    val stagedAtEpochSec: Long?
        get() = when (this) {
            is Staging -> takenAtEpochSec
            is Committing -> takenAtEpochSec
            else -> null
        }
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
        val replay: Boolean = false,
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
        val replay: Boolean = false,
    ) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.COMMITTING
        override val stagedItems: List<StagedIntakeItem> = items
    }

    data class Committed(val receipt: UndoableCommitReceipt) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.COMMITTED
        override val stagedItems: List<StagedIntakeItem> = emptyList()
    }

    data class Undone(val receipt: UndoableCommitReceipt) : IntakeStagingState {
        override val phase: IntakeStagingPhase = IntakeStagingPhase.UNDONE
        override val stagedItems: List<StagedIntakeItem> = emptyList()
    }
}
