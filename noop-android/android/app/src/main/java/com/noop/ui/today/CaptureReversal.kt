package com.noop.ui.today

import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStore
import com.noop.biohack.PkCompoundOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeRecoveryKind
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.RecoverableIntakeFoodBackend
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.deleteDose
import com.noop.ui.biohack.reconcileFoodDay
import com.noop.ui.biohack.undoFailure

internal object CaptureReversal {
    private val actions = Mutex()

    fun bind(receipt: UndoableCommitReceipt, store: BiohackStore, food: IntakeFoodBackend, zone: ZoneId, io: CoroutineDispatcher) {
        var completed = false
        receipt.boundRollback = { now, enforce ->
            actions.withLock {
                if (completed) IntakeUndoResult.AlreadyUndone else {
                    val outcome = reverse(receipt, store, food, zone, now, enforce, io)
                    if (outcome is IntakeUndoResult.Undone) completed = true
                    outcome
                }
            }
        }
    }

    internal fun encode(receipt: UndoableCommitReceipt): JSONObject = JSONObject()
        .put("kind", IntakeRecoveryKind.CaptureUndo.wire).put("day", receipt.dayKey).put("at", receipt.committedAtEpochMs)
        .put("label", receipt.summaryLabel).put("doses", JSONArray(receipt.insertedDoseIds))
        .put("food", JSONArray(receipt.insertedFoodIds)).put("stockCount", receipt.stockCount)
        .put("before", overrides(receipt.previousOverrides)).put("applied", overrides(receipt.appliedOverrides))

    private fun overrides(values: Map<String, PkCompoundOverride?>) = JSONObject().apply {
        values.forEach { (id, value) -> put(id, value?.let { JSONObject(BiohackJsonCodec.encodeCompoundOverride(it)) } ?: JSONObject.NULL) }
    }

    private fun decodeOverrides(values: JSONObject) = values.keys().asSequence().associateWith { key ->
        values.optJSONObject(key)?.let { BiohackJsonCodec.decodeCompoundOverride(it.toString()) }
    }

    private fun ids(row: JSONObject, key: String) = row.getJSONArray(key).let { a -> (0 until a.length()).map(a::getString) }

    fun receipt(id: String, row: JSONObject, store: BiohackStore, food: IntakeFoodBackend, zone: ZoneId, io: CoroutineDispatcher) =
        UndoableCommitReceipt(id, row.getString("day"), row.getLong("at"), summaryLabel = row.getString("label"),
            insertedDoseIds = ids(row, "doses"), insertedFoodIds = ids(row, "food"),
            previousOverrides = decodeOverrides(row.getJSONObject("before")),
            appliedOverrides = decodeOverrides(row.getJSONObject("applied")),
            stockCount = row.optInt("stockCount")).also {
            if (row.getString("kind") == IntakeRecoveryKind.CaptureUndo.wire) it.recoveryMessage = "Undo needs to finish."
            bind(it, store, food, zone, io)
        }

    private fun hasSavedFood(food: IntakeFoodBackend, ids: List<String>, day: String): Boolean =
        if (food is RecoverableIntakeFoodBackend) JSONArray(food.snapshotEntries(ids)).length() != 0
        else food.entriesForDay(day).any { it.id in ids }

    suspend fun reverse(
        receipt: UndoableCommitReceipt, store: BiohackStore, food: IntakeFoodBackend, zone: ZoneId,
        now: Long, enforce: Boolean, io: CoroutineDispatcher,
    ): IntakeUndoResult = withContext(io) {
        val ticket = receipt.receiptId
        val existing = store.recoveries()[ticket]?.let(::JSONObject)?.takeIf { it.getString("kind") == IntakeRecoveryKind.CaptureUndo.wire }
        if (existing == null && enforce && !receipt.isUndoWindowOpen(now)) return@withContext IntakeUndoResult.WindowExpired
        val row = existing ?: encode(receipt).also { store.saveRecovery(ticket, it.toString()) }
        try {
            val foods = ids(row, "food")
            val doses = ids(row, "doses")
            if (foods.isNotEmpty() && !row.optBoolean("foodRemoved")) {
                val removed = food.deleteEntries(foods)
                check(!hasSavedFood(food, foods, receipt.dayKey)) { "Food is still saved. Retry Undo." }
                if (removed.isNotEmpty()) food.onEntriesDeleted(removed)
                store.saveRecovery(ticket, row.put("foodRemoved", true).toString())
            }
            for (id in doses.asReversed()) {
                if (!store.doseRetired(id)) {
                    check(store.deleteDose(id)) { "The dose is still saved. Retry Undo." }
                }
                check(store.getDoseById(id) == null && store.doseRetired(id)) { "The dose is still saved. Retry Undo." }
            }
            if (foods.isNotEmpty()) {
                // These exact native IDs were confirmed removed. An empty day alone cannot establish a deletion.
                synchronized(com.noop.core.CoreFood) {
                    check(!hasSavedFood(food, foods, receipt.dayKey)) { "The meal was changed again. Its doses were kept." }
                    store.deleteOrphanFoodDoses(Long.MIN_VALUE, Long.MAX_VALUE, emptySet(), removedFoodIds = foods.toSet())
                }
                food.reconcileFoodDay(receipt.dayKey, store, zone)
            }
            val before = row.getJSONObject("before")
            val applied = row.getJSONObject("applied")
            for (key in before.keys()) {
                val expected = applied.optJSONObject(key)?.let { BiohackJsonCodec.decodeCompoundOverride(it.toString()) }
                val previous = before.optJSONObject(key)?.let { BiohackJsonCodec.decodeCompoundOverride(it.toString()) }
                store.restoreCompoundOverride(key, expected, previous)
            }
            store.deleteRecovery(ticket)
            IntakeUndoResult.Undone(doses.size, foods.size, row.getInt("stockCount"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.undoFailure("Undo could not finish. Your recovery is saved.")
        }
    }
}
