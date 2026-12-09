package com.noop.ui.nutrition

import com.noop.biohack.BiohackStore
import com.noop.biohack.isFoodDerived
import com.noop.core.CoreFood
import com.noop.core.runCatchingCancellable
import com.noop.ui.biohack.IntakeRecoveryKind
import com.noop.ui.biohack.RecoverableIntakeFoodBackend
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.reconcileFoodDay
import com.noop.ui.biohack.undoFailure
import com.noop.ui.biohack.IntakeUndoResult
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Records the native rows and the matching dose tickets before either owner can remove them. */
internal object FoodRemoval {
    private val writes = Mutex()

    suspend fun begin(
        entries: List<CoreFood.Entry>,
        day: String,
        store: BiohackStore,
        food: RecoverableIntakeFoodBackend,
        zone: ZoneId,
        summary: String?,
        nowMs: Long?,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt = writes.withLock {
        require(entries.isNotEmpty())
        val ids = entries.map { it.id }.distinct()
        for ((ticket, payload) in store.recoveries()) {
            val prior = JSONObject(payload)
            if (prior.getString("kind") != IntakeRecoveryKind.FoodRemoval.wire || prior.getString("day") != day) continue
            val original = prior.getJSONArray("food")
            val originalIds = (0 until original.length()).map { original.getJSONObject(it).getString("id") }
            if (ids.toSet() != originalIds.toSet() || prior.getString("phase") != "removing") continue
            prior.put("at", nowMs ?: System.currentTimeMillis())
            return@withLock removeOrRecover(ticket, prior, store, food, zone, io)
        }
        val rows = JSONArray(food.snapshotEntries(ids))
        val saved = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
        check(saved.toSet() == ids.toSet()) { "The food has changed. Reopen the meal." }
        // F2: only the doses this food produced (`food:<entry id>:<compound>`), not the whole journal.
        val doseIds = ids.flatMap { id ->
            store.dosesWithExternalRefPrefix("food:$id:").filter { d ->
                d.sourceKind.isFoodDerived && d.externalRefId == "food:$id:${d.compoundId}"
            }
        }.map { it.id }
        val ticket = "food_remove_${UUID.randomUUID()}"
        val record = JSONObject()
            .put("kind", IntakeRecoveryKind.FoodRemoval.wire)
            .put("phase", "removing")
            .put("day", day)
            .put("at", nowMs ?: System.currentTimeMillis())
            .put("label", summary ?: if (entries.size == 1) "Removed ${entries.first().name}" else "Removed ${entries.size} food items")
            .put("food", rows)
            .put("doses", JSONArray(doseIds))
        store.saveRecovery(ticket, record.toString())
        removeOrRecover(ticket, record, store, food, zone, io)
    }

    private suspend fun removeOrRecover(
        ticket: String,
        record: JSONObject,
        store: BiohackStore,
        food: RecoverableIntakeFoodBackend,
        zone: ZoneId,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt {
        try {
            finishRemoval(ticket, record, store, food, zone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (discardIfUnchanged(ticket, record, store, food)) throw FoodRemovalRefused(e)
            val offer = receipt(ticket, record, store, food, zone, io, incomplete = true)
            val partial = FoodRemovalIncomplete(offer, e)
            offer.recoveryMessage = partial.message
            throw partial
        }
        return receipt(ticket, record, store, food, zone, io)
    }

    private fun discardIfUnchanged(
        ticket: String,
        row: JSONObject,
        store: BiohackStore,
        food: RecoverableIntakeFoodBackend,
    ): Boolean {
        if (row.getString("phase") != "removing") return false
        val original = row.getJSONArray("food")
        val ids = (0 until original.length()).map { original.getJSONObject(it).getString("id") }.toSet()
        val stillPresent = runCatchingCancellable {
            val live = JSONArray(food.snapshotEntries(ids.toList()))
            (0 until live.length()).map { live.getJSONObject(it).getString("id") }.toSet() == ids
        }.getOrDefault(false)
        val doses = row.getJSONArray("doses")
        if (!stillPresent || (0 until doses.length()).any { store.getDoseById(doses.getString(it)) == null }) return false
        store.deleteRecovery(ticket)
        return true
    }

    fun discardUnchangedOnReopen(ticket: String, store: BiohackStore, food: RecoverableIntakeFoodBackend): Boolean {
        if (!writes.tryLock()) return false
        return try {
            val row = store.recoveries()[ticket]?.let(::JSONObject) ?: return true
            discardIfUnchanged(ticket, row, store, food)
        } finally {
            writes.unlock()
        }
    }

    private suspend fun finishRemoval(
        ticket: String,
        record: JSONObject,
        store: BiohackStore,
        food: RecoverableIntakeFoodBackend,
        zone: ZoneId,
    ) {
        val rows = record.getJSONArray("food")
        val ids = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
        val removed = food.deleteEntries(ids)
        check(JSONArray(food.snapshotEntries(ids)).length() == 0) { "The meal is still saved." }
        val doseIds = record.getJSONArray("doses")
        for (i in 0 until doseIds.length()) {
            val id = doseIds.getString(i)
            if (!store.doseRetired(id)) check(store.deleteDoseForUndo(id, ticket)) { "The dose is still saved." }
        }
        if (removed.isNotEmpty()) food.onEntriesDeleted(removed)
        val day = record.getString("day")
        food.reconcileFoodDay(day, store, zone)
        store.saveRecovery(ticket, record.put("phase", "removed").toString())
    }

    fun receipt(
        ticket: String,
        record: JSONObject,
        store: BiohackStore,
        food: RecoverableIntakeFoodBackend,
        zone: ZoneId,
        io: CoroutineDispatcher,
        incomplete: Boolean = record.getString("phase") != "removed",
    ): UndoableCommitReceipt {
        val day = record.getString("day")
        val summary = if (incomplete) "Meal removal incomplete" else record.getString("label")
        val receipt = UndoableCommitReceipt(
            ticket, day, record.getLong("at"), summaryLabel = summary,
            insertedDoseIds = emptyList(), insertedFoodIds = emptyList(),
        )
        receipt.boundRollback = { now, enforce ->
            withContext(io) {
                writes.withLock {
                    val current = store.recoveries()[ticket]?.let(::JSONObject) ?: return@withLock IntakeUndoResult.AlreadyUndone
                    if (current.getString("phase") == "removed" && enforce && !receipt.isUndoWindowOpen(now)) {
                        return@withLock IntakeUndoResult.WindowExpired
                    }
                    try {
                        store.saveRecovery(ticket, current.put("phase", "restoring").toString())
                        val restored = food.restoreEntries(current.getJSONArray("food").toString())
                        val ids = current.getJSONArray("doses")
                        for (i in 0 until ids.length()) {
                            val id = ids.getString(i)
                            if (store.doseRetired(id)) check(store.restoreDeletedDose(id, ticket)) { "The dose could not be restored." }
                            else checkNotNull(store.getDoseById(id)) { "The dose is still missing." }
                        }
                        food.reconcileFoodDay(day, store, zone)
                        food.onEntriesWritten(restored)
                        store.deleteRecovery(ticket)
                        IntakeUndoResult.Undone(0, restored.size, 0)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.undoFailure("The meal could not be restored. Your recovery is saved.")
                    }
                }
            }
        }
        return receipt
    }
}
