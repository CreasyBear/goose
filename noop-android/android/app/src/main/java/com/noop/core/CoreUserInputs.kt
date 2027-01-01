package com.noop.core

import com.noop.domain.JournalCatalogItem
import android.content.Context
import com.noop.NoopApplication
import com.noop.data.JournalEntry
import com.noop.data.MetricSeriesRow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.domain.loadJournalCatalogItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.nanoseconds
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Exact legacy-row transport. Once ownership is banked, Room is never replayed over this core store. */
class CoreUserInputs internal constructor(
    private val context: Context,
    private val invokeCore: (String, String) -> String?,
) {
    constructor(context: Context) : this(context, { op, args ->
        if (!CoreRuntime.available) throw IOException("Shared input core unavailable")
        CoreRuntime.call(op, args)
    })

    internal class RestartRequired : CancellationException("Restart the app to use the restored journal.")

    /** Compound operations use these unlocked mutations during one acquisition of the journal mutex. */
    internal interface JournalWriteScope {
        fun storeRestored()
        /** [CoreUserInputs.writeJournal] */
        suspend fun write(store: CoreUserInputs, rows: List<JournalEntry>): List<JournalEntry>
        /** [CoreUserInputs.deleteJournal] */
        suspend fun delete(store: CoreUserInputs, source: String, day: String, question: String): String?
    }

    private object HeldJournalWriteScope : JournalWriteScope {
        override fun storeRestored() { restartRequired = true }
        override suspend fun write(store: CoreUserInputs, rows: List<JournalEntry>) = store.writeJournalUnlocked(rows, replacesNumber = false)
        override suspend fun delete(store: CoreUserInputs, source: String, day: String, question: String) =
            store.deleteJournalUnlocked(source, day, question)
    }

    companion object {
        private val journalWrites = Mutex()
        private var restartRequired = false
        internal suspend fun <T> withJournalWriteLock(operation: suspend (JournalWriteScope) -> T): T =
            journalWrites.withLock {
                if (restartRequired) throw RestartRequired()
                operation(HeldJournalWriteScope)
            }

        /**
         * [withJournalWriteLock] whose acquisition is bounded: `null` when the lock was not acquired within [boundNanos],
         * and then [operation] never runs. Only the acquisition is bounded, never [operation]. The lock is taken inside
         * the timeout and released outside it, only when this call holds it (the `locked` flag, not the timeout's answer,
         * says so: the timeout may fire after `lock` returned). `Mutex.lock` keeps no lock when its wait is cancelled.
         * For a nullable [T], a `null` from [operation] reads the same as a timeout; the restore's [T] is not nullable.
         */
        internal suspend fun <T> withJournalWriteLockWithin(
            boundNanos: Long,
            operation: suspend (JournalWriteScope) -> T,
        ): T? {
            var locked = false
            try {
                withTimeoutOrNull(boundNanos.nanoseconds) {
                    journalWrites.lock()
                    locked = true
                }
                if (!locked) return null
                if (restartRequired) throw RestartRequired()
                return operation(HeldJournalWriteScope)
            } finally {
                if (locked) journalWrites.unlock()
            }
        }

        fun isWater(source: String, key: String) = source == "hydration" && key in listOf("hydration", "hydrationImported")

        /** Blocking adapter for existing JNI screen entry points; callers already run on IO threads. */
        fun ensure(context: Context): Boolean = runCatching {
            val app = context.applicationContext as NoopApplication
            runBlocking { app.repository.ensureSharedJournalHydration() }
        }.isSuccess
    }

    suspend fun ensure(snapshot: suspend () -> Pair<List<JournalEntry>, List<MetricSeriesRow>>) = withContext(Dispatchers.IO) {
        withJournalWriteLock {
            CoreRead.open(context)
            val status = JSONObject(call("input.ownership", JSONObject()))
            if (!status.getBoolean("owned")) {
                val (journal, hydration) = snapshot()
                change("input.adopt", JSONObject().put("journal", JSONArray(journal.map(::journalJSON)))
                    .put("hydration", JSONArray(hydration.map(::waterJSON))))
            }
        }
    }

    suspend fun journal(source: String, from: String, to: String): List<JournalEntry> = withContext(Dispatchers.IO) {
        journalRows(source, JSONArray(call("input.journalRead", JSONObject().put("source", source).put("from", from).put("to", to))))
    }

    private fun journalRows(source: String, rows: JSONArray): List<JournalEntry> = (0 until rows.length()).map { rows.getJSONObject(it) }.map {
        JournalEntry(source, it.getString("day"), it.getString("question"), it.getBoolean("answeredYes"),
            if (it.isNull("notes")) null else it.getString("notes"),
            if (it.isNull("numericValue")) null else it.getDouble("numericValue"))
    }

    internal suspend fun insertDefaultIfAbsent(source: String, day: String, item: JournalCatalogItem, value: Boolean, expectedOwner: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val args = JSONObject().put("source", source).put("day", day).put("question", item.canonical).put("answeredYes", value)
                .put("journalCatalog", journalCatalogWire(listOf(item)).toString())
            expectedOwner?.let { args.put("expectedOwner", it) }
            JSONObject(call("journal.insertIfAbsent", args)).getBoolean("inserted").also { if (it) CoreRuntime.noteDataChanged() }
        }

    /**
     * Stores answers, joined by the core to what each day has: words are added to the words that are there, and never take their
     * place. Returns the answers that stand as they were, with their number, because the new one says another. The caller says so
     * ([com.noop.biohack.format.GooseFormatter.numberStays]). Only the control of the number itself [replacesNumber].
     */
    suspend fun writeJournal(rows: List<JournalEntry>, replacesNumber: Boolean = false): List<JournalEntry> =
        withJournalWriteLock { writeJournalUnlocked(rows, replacesNumber) }

    private suspend fun writeJournalUnlocked(rows: List<JournalEntry>, replacesNumber: Boolean): List<JournalEntry> = withContext(Dispatchers.IO) {
        rows.groupBy { it.deviceId }.flatMap { (source, entries) ->
            val written = change("input.journalWrite", JSONObject().put("source", source).put("rows", JSONArray(entries.map(::journalJSON)))
                .put("replacesNumber", replacesNumber))
            written.optJSONArray("kept")?.let { journalRows(source, it) }.orEmpty()
        }
    }

    /** The id of its Undo ([CoreUndo]), or null when there was no such answer. */
    suspend fun deleteJournal(source: String, day: String, question: String): String? =
        withJournalWriteLock { it.delete(this, source, day, question) }

    private suspend fun deleteJournalUnlocked(source: String, day: String, question: String): String? = withContext(Dispatchers.IO) {
        change("input.journalDelete", JSONObject().put("source", source).put("day", day).put("question", question))
            .optString("undoId").ifEmpty { null }
    }

    suspend fun replaceJournal(source: String, from: String, to: String, rows: List<JournalEntry>): Unit = withContext(Dispatchers.IO) {
        require(rows.all { it.deviceId == source })
        withJournalWriteLock {
            change("input.journalReplace", JSONObject().put("source", source).put("from", from).put("to", to)
                .put("rows", JSONArray(rows.map(::journalJSON))))
        }
    }

    suspend fun water(key: String, from: String, to: String): List<MetricSeriesRow> = withContext(Dispatchers.IO) {
        val rows = JSONArray(call("input.waterRead", JSONObject().put("key", key).put("from", from).put("to", to)))
        (0 until rows.length()).map { rows.getJSONObject(it) }.map {
            MetricSeriesRow("hydration", it.getString("day"), it.getString("key"), it.getDouble("value"))
        }
    }

    suspend fun waterKeys(): List<String> = withContext(Dispatchers.IO) {
        val keys = JSONArray(call("input.waterKeys", JSONObject()))
        (0 until keys.length()).map { keys.getString(it) }
    }

    suspend fun waterCount(key: String): Int = withContext(Dispatchers.IO) {
        JSONObject(call("input.waterCount", JSONObject().put("key", key))).getInt("count")
    }

    suspend fun writeWater(rows: List<MetricSeriesRow>): Unit = withContext(Dispatchers.IO) {
        require(rows.all { isWater(it.deviceId, it.key) })
        change("input.waterWrite", JSONObject().put("rows", JSONArray(rows.map(::waterJSON))))
    }

    suspend fun deleteWater(key: String, day: String? = null): Unit = withContext(Dispatchers.IO) {
        change(if (day == null) "input.waterDeleteSeries" else "input.waterDelete",
            JSONObject().put("key", key).apply { if (day != null) put("day", day) })
    }

    private fun call(op: String, args: JSONObject): String {
        val json = invokeCore(op, args.toString()) ?: throw IOException("Shared input read failed")
        if (json.startsWith("{" ) && JSONObject(json).has("error")) throw IOException("Shared input operation failed: $op")
        return json
    }

    private fun change(op: String, args: JSONObject): JSONObject {
        val answer = JSONObject(call(op, args))
        if (!answer.getBoolean("ok")) throw IOException("Shared input change failed: $op")
        CoreRuntime.noteDataChanged()
        return answer
    }

    private fun journalJSON(row: JournalEntry) = JSONObject().put("deviceId", row.deviceId).put("day", row.day)
        .put("question", row.question).put("answeredYes", row.answeredYes)
        .put("notes", row.notes ?: JSONObject.NULL).put("numericValue", row.numericValue ?: JSONObject.NULL)
    private fun waterJSON(row: MetricSeriesRow) = JSONObject().put("day", row.day).put("key", row.key).put("value", row.value)
}

/** What is known of [body], with the maximum heart rate the core works out for [profile]. What is missing is left out. */
internal fun JSONObject.withGoalProfile(body: WearerBody, profile: ProfileStore): JSONObject = put("sex", body.sex.orEmpty())
    .put("energyProfile", JSONObject().apply {
        body.weightKg?.let { put("weightKg", it) }
        body.heightCm?.let { put("heightCm", it) }
        body.ageYears?.let { put("age", it) }
        profile.refreshHrMax()?.bpm?.takeIf { it > 0 }?.let { put("maxHR", it) }
    })

internal fun JSONObject.withGoalHostSettings(context: Context): JSONObject =
    put("hydrationEnabled", NoopPrefs.hydrationTracking(context))
        .put("formulaLog", CoreEnergyPlan.formulaLog(context))
        .put("journalCatalog", journalCatalogWire(loadJournalCatalogItems(context)).toString())

internal fun goalLastSync(context: Context): Long {
    val app = context.applicationContext as? NoopApplication ?: return 0L
    val rows = runCatching { runBlocking { app.deviceRegistry.all() } }.getOrNull() ?: return 0L
    val active = rows.firstOrNull { it.id == app.activeDeviceId } ?: return 0L
    return NoopPrefs.lastSyncAtFor(context, active.peripheralId)
}

internal fun journalCatalogWire(items: List<JournalCatalogItem>): JSONArray = JSONArray(items.map { item ->
    val kind = if (item.kind.isNumeric) {
        JSONObject().put("numeric", JSONObject().apply { item.kind.unitLabel?.let { put("unitLabel", it) } })
    } else JSONObject().put("bool", JSONObject())
    JSONObject().put("canonical", item.canonical).put("kind", kind).put("group", item.group.name.lowercase())
        .put("sortIndex", item.sortIndex).put("hidden", item.hidden).put("custom", item.custom)
        .put("aliases", JSONArray(item.aliases))
        .apply { item.displayName?.let { put("displayName", it) } }
})
