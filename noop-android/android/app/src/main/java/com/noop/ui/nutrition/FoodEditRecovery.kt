package com.noop.ui.nutrition

import com.noop.biohack.BiohackStore
import com.noop.core.CoreFood
import com.noop.core.runCatchingCancellable
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeRecoveryKind
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.reconcileFoodDay
import com.noop.ui.biohack.IntakeUndoResult
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object FoodEditRecovery {
    private val writes = Mutex()

    suspend fun <T> writing(block: suspend () -> T): T = writes.withLock { block() }

    fun offer(
        edit: CoreFood.Edit,
        store: BiohackStore,
        food: IntakeFoodBackend,
        zone: ZoneId,
        at: Long,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt {
        val id = "food_edit_${UUID.randomUUID()}"
        val row = JSONObject()
            .put("kind", IntakeRecoveryKind.FoodEdit.wire)
            .put("source", edit.updated.id)
            .put("at", at)
            .put("day", edit.updated.day)
            .put("previousDay", edit.previous.day)
            .put("name", edit.updated.name)
            .put("expected", edit.updatedVersion)
            .put("previous", edit.previousVersion)
            .put("undoing", false)
        val prior = store.recoveries().filter { (key, data) ->
            key.startsWith("food_edit_") && JSONObject(data).optString("source") == edit.updated.id
        }
        store.saveRecovery(id, row.toString())
        prior.keys.forEach(store::deleteRecovery)
        return receipt(id, row, store, food, zone, io)
    }

    private fun reconcile(row: JSONObject, store: BiohackStore, food: IntakeFoodBackend, zone: ZoneId) {
        val currentDay = row.getString("day")
        val previousDay = row.getString("previousDay")
        food.reconcileFoodDay(previousDay, store, zone)
        if (currentDay != previousDay) food.reconcileFoodDay(currentDay, store, zone)
    }

    fun settleLegacyUndos(store: BiohackStore, days: Set<String>) {
        for ((id, payload) in store.recoveries()) {
            if (!id.startsWith("food_edit_")) continue
            val row = JSONObject(payload)
            if (row.has("source") || !row.getBoolean("undoing")) continue
            if (row.getString("day") in days && row.getString("previousDay") in days) settleUndo(id, row, store)
        }
    }

    private fun settleUndo(id: String, row: JSONObject, store: BiohackStore): Boolean {
        if (row.optBoolean("reverted")) {
            store.deleteRecovery(id)
            return true
        }
        if (!row.has("reverted")) store.saveRecovery(id, row.put("reverted", false).toString())
        return false
    }

    fun reopen(
        id: String,
        store: BiohackStore,
        food: IntakeFoodBackend,
        zone: ZoneId,
        now: Long,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt? {
        if (!writes.tryLock()) return null
        try {
            val row = store.recoveries()[id]?.let(::JSONObject) ?: return null
            val offer = receipt(id, row, store, food, zone, io)
            if (!row.getBoolean("undoing")) {
                if (offer.isUndoWindowOpen(now)) return offer
                store.deleteRecovery(id)
                return null
            }
            if (runCatchingCancellable { reconcile(row, store, food, zone) }.isSuccess) {
                if (settleUndo(id, row, store)) return null
            }
            return offer
        } finally {
            writes.unlock()
        }
    }

    fun receipt(
        id: String,
        row: JSONObject,
        store: BiohackStore,
        food: IntakeFoodBackend,
        zone: ZoneId,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt {
        val receipt = UndoableCommitReceipt(
            id, row.getString("day"), row.getLong("at"),
            summaryLabel = "Updated ${row.getString("name")}",
            insertedDoseIds = emptyList(), insertedFoodIds = emptyList(),
        )
        if (row.getBoolean("undoing")) receipt.recoveryMessage = "Undo is incomplete. Retry to restore the meal."
        receipt.releaseExpiredOffer = {
            withContext(io) {
                writes.withLock {
                    val current = store.recoveries()[id]?.let(::JSONObject)
                    if (current != null && !current.getBoolean("undoing")) store.deleteRecovery(id)
                }
            }
        }
        receipt.boundRollback = { now, enforce ->
            withContext(io) {
                writes.withLock {
                    val saved = store.recoveries()[id]?.let(::JSONObject) ?: return@withLock IntakeUndoResult.AlreadyUndone
                    val recovering = saved.getBoolean("undoing")
                    if (!recovering && enforce && !receipt.isUndoWindowOpen(now)) {
                        store.deleteRecovery(id)
                        return@withLock IntakeUndoResult.WindowExpired
                    }
                    if (!saved.optBoolean("reverted")) {
                        val unacknowledged = recovering && !saved.has("reverted")
                        saved.remove("reverted")
                        store.saveRecovery(id, saved.put("undoing", true).toString())
                        val result = try {
                            food.revertEdit(saved.getString("expected"), saved.getString("previous"), recovering)
                        } catch (newer: CoreFood.SupersededEdit) {
                            reconcile(saved, store, food, zone)
                            store.deleteRecovery(id)
                            return@withLock IntakeUndoResult.Failed(newer.message!!)
                        }
                        if (result == null) {
                            if (unacknowledged) reconcile(saved, store, food, zone)
                            store.saveRecovery(id, saved.put("reverted", false).toString())
                            return@withLock IntakeUndoResult.Failed("Undo could not restore the meal. Your edit is still saved.")
                        }
                        store.saveRecovery(id, saved.put("reverted", true).toString())
                        if (result.changed) food.onEntryReplaced(result.replaced, result.restored)
                    }
                    reconcile(saved, store, food, zone)
                    store.deleteRecovery(id)
                    IntakeUndoResult.Undone(0, 1, 0)
                }
            }
        }
        return receipt
    }
}
