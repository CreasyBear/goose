package com.noop.ui.biohack

import com.noop.biohack.BiohackStore
import com.noop.biohack.PendingFoodWrite
import com.noop.core.runCatchingCancellable
import com.noop.ui.today.CaptureOption
import com.noop.ui.today.CaptureReversal
import com.noop.ui.nutrition.FoodEditRecovery
import com.noop.ui.nutrition.FoodRemoval
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Every kind of pending row in `pk_intake_recovery`, named once. */
internal enum class IntakeRecoveryKind(val wire: String) {
    UnresolvedFood("unresolvedFood"),
    FoodSync("foodSync"),
    RestoreDose("restoreDose"),
    CaptureOption("captureOption"),
    AcceptedDose("acceptedDose"),
    CaptureOffer("captureOffer"),
    CaptureUndo("captureUndo"),
    FoodEdit("foodEdit"),
    FoodRemoval("foodRemoval"),
    ;

    companion object {
        fun of(wire: String): IntakeRecoveryKind = entries.firstOrNull { it.wire == wire } ?: error("Unknown saved intake action")
    }
}

internal fun pendingIntakeReceipts(
    store: BiohackStore,
    food: RecoverableIntakeFoodBackend,
    now: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    io: CoroutineDispatcher,
): List<UndoableCommitReceipt> = store.recoveries().mapNotNull { (id, data) ->
    runCatchingCancellable { pendingIntakeReceipt(id, data, store, food, now, zone, io) }.getOrNull()
}

private fun pendingIntakeReceipt(
    id: String,
    data: String,
    store: BiohackStore,
    food: RecoverableIntakeFoodBackend,
    now: Long,
    zone: ZoneId,
    io: CoroutineDispatcher,
): UndoableCommitReceipt? {
    val row = JSONObject(data)
    return when (IntakeRecoveryKind.of(row.getString("kind"))) {
        IntakeRecoveryKind.UnresolvedFood -> null
        IntakeRecoveryKind.FoodSync -> {
            if (PendingFoodWrite.isActive(id)) return null
            val days = row.getJSONArray("days")
            fun reconcile() {
                for (i in 0 until days.length()) food.reconcileFoodDay(days.getString(i), store, zone)
                store.deleteRecovery(id)
            }
            if (runCatchingCancellable { reconcile() }.isSuccess) return null
            val receipt = UndoableCommitReceipt(
                id, days.getString(0), now, summaryLabel = "Meal update incomplete",
                insertedDoseIds = emptyList(), insertedFoodIds = emptyList(),
            )
            receipt.recoveryMessage = "Retry to refresh the meal and its doses."
            receipt.boundFinish = {
                withContext(io) {
                    reconcile()
                    IntakeUndoResult.Recovered(id)
                }
            }
            receipt
        }
        IntakeRecoveryKind.RestoreDose -> deletedDoseReceipt(row.getString("dose"), row.getString("day"), id, row.getLong("at")) { action ->
            withContext(io) { action(store) }
        }.also { it.recoveryMessage = "Restore the deleted dose." }
        IntakeRecoveryKind.CaptureOption -> CaptureOption.receipt(id, row, store, io)
        IntakeRecoveryKind.AcceptedDose -> AcceptedDose.restore(id, row, store, food, zone, io)
        IntakeRecoveryKind.CaptureOffer -> {
            val receipt = CaptureReversal.receipt(id, row, store, food, zone, io)
            if (receipt.isUndoWindowOpen(now) && receipt.insertedDoseIds.none(store::doseRetired)) receipt
            else {
                store.deleteRecovery(id)
                null
            }
        }
        IntakeRecoveryKind.CaptureUndo -> CaptureReversal.receipt(id, row, store, food, zone, io)
        IntakeRecoveryKind.FoodEdit -> FoodEditRecovery.reopen(id, store, food, zone, now, io)
        IntakeRecoveryKind.FoodRemoval -> {
            if (FoodRemoval.discardUnchangedOnReopen(id, store, food)) return null
            val receipt = FoodRemoval.receipt(id, row, store, food, zone, io)
            when {
                row.getString("phase") != "removed" -> receipt.also { it.recoveryMessage = "The food change needs to finish." }
                receipt.isUndoWindowOpen(now) -> receipt
                else -> {
                    store.deleteRecovery(id)
                    null
                }
            }
        }
    }
}
