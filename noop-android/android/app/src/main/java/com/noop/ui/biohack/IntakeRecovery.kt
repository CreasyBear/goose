package com.noop.ui.biohack

import com.noop.biohack.BiohackStore
import com.noop.core.runCatchingCancellable
import com.noop.ui.capture.CaptureOption
import com.noop.ui.capture.CaptureReversal
import com.noop.ui.nutrition.FoodEditRecovery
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
        // The core's own rows about meals: `biohack.mealDoses` finishes them at start and answers the removals.
        IntakeRecoveryKind.FoodSync, IntakeRecoveryKind.FoodRemoval -> null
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
        IntakeRecoveryKind.FoodEdit -> FoodEditRecovery.reopen(id, store, food, now, io)
    }
}
