package com.noop.biohack

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Marks the interval between a native Food mutation and its journal reconciliation, including process death. */
internal object PendingFoodWrite {
    const val PREFIX = "food_sync_"
    private val active = ConcurrentHashMap.newKeySet<String>()

    fun begin(store: BiohackStore, days: List<String>, source: String? = null): String {
        val id = PREFIX + UUID.randomUUID()
        val row = JSONObject().put("kind", "foodSync").put("days", JSONArray(days.distinct())).put("source", source)
        active.add(id)
        try {
            store.saveRecovery(id, row.toString())
        } catch (e: Exception) {
            active.remove(id)
            throw e
        }
        return id
    }

    fun release(id: String) { active.remove(id) }

    suspend fun <T> track(store: BiohackStore, days: List<String>, source: String? = null, write: suspend () -> T): T {
        val id = begin(store, days, source)
        try {
            return write().also { store.deleteRecovery(id) }
        } finally {
            release(id)
        }
    }

    fun isActive(id: String): Boolean = id in active

    // An interrupted edit can move a meal across days. Reconcile the destination before pruning the old day.
    fun acknowledgeReconciledDay(store: BiohackStore, id: String, payload: String, day: String) {
        if (isActive(id)) return
        val row = JSONObject(payload)
        if (row.getString("kind") != "foodSync") return
        val days = row.getJSONArray("days")
        if (days.getString(0) != day || store.recoveries()[id] != payload) return
        if (days.length() == 1) store.deleteRecovery(id) else {
            days.remove(0)
            store.saveRecovery(id, row.toString())
        }
    }

    fun blocksExport(record: JSONObject): Boolean = when (record.optString("kind")) {
        "foodSync" -> true
        // An explicit false acknowledges a refused write or a subsequent authoritative reconciliation.
        // Older interrupted attempts have no acknowledgement until the day is read on reopen.
        "foodEdit" -> record.optBoolean("undoing") && record.opt("reverted") != false
        "foodRemoval" -> record.optString("phase") != "removed"
        "captureUndo" -> (record.optJSONArray("food")?.length() ?: 0) > 0
        else -> false
    }
}
