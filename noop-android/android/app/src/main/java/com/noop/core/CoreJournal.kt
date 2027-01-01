package com.noop.core

import com.noop.data.StoreBindings
import org.json.JSONArray
import org.json.JSONObject

fun interface JournalReads {
    suspend fun distinctQuestions(request: DistinctQuestionsRequest): Result<DistinctQuestionsReply, CoreStoreError>
}

/**
 * The core's reads of the journal's answers. They are written by [CoreUserInputs]. Blocking; call off the main thread.
 */
object CoreJournal {
    private val stores = StoreBindings.open()
    const val NATIVE_SOURCE = "noop-journal"
    /** Bounded fallback lookback when [distinctQuestions] cannot query SQLite directly. */
    const val CATALOG_FALLBACK_WINDOW_DAYS: Long = 90L

    data class Entry(
        val day: String,
        val question: String,
        val answeredYes: Boolean,
        val notes: String? = null,
        val numericValue: Double? = null,
    )

    /** Empty identity sets need no read. A failed read lets the host use its bounded fallback. */
    suspend fun distinctQuestions(
        deviceIds: List<String>,
        reads: JournalReads = JournalReads { stores.distinctQuestions(it) },
        coreAvailable: Boolean = CoreRuntime.available,
    ): List<String>? {
        val devices = deviceIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map(::DeviceId)
        if (devices.isEmpty()) return emptyList()
        if (!coreAvailable) return null
        return runCatchingCancellable {
            reads.distinctQuestions(DistinctQuestionsRequest(devices)).getOrNull()?.value
                ?.map { it.value }?.filter { it.isNotBlank() }?.distinct()?.sorted()
        }.getOrNull()
    }

    /**
     * Reads merged journal entries across `[from, to]` (inclusive). Returns `null` when
     * SwiftCore is unavailable or reports an error so callers can fall back cleanly.
     */
    fun day(from: String, to: String = from): List<Entry>? = read("journal.day", from, to)

    /** Native answers and imported wake keys aligned to the behaviour day before merging. */
    fun impactDays(from: String, to: String): List<Entry>? = read("journal.impactDays", from, to)

    private fun read(operation: String, from: String, to: String): List<Entry>? {
        if (!CoreRuntime.available) return null
        val args = JSONObject()
            .put("day", from)
            .put("from", from)
            .put("to", to)
        val raw = CoreRuntime.call(operation, args.toString()) ?: return null
        return parseDayEntries(raw)
    }

    internal fun parseDayEntries(json: String): List<Entry>? = runCatching {
        if (json == "null" || json.contains("\"error\"")) return null
        val o = JSONObject(json)
        val arr = o.optJSONArray("entries") ?: JSONArray()
        (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            Entry(
                day = e.optString("day", ""),
                question = e.optString("question", ""),
                answeredYes = e.optBoolean("answeredYes", false),
                notes = if (e.has("notes") && !e.isNull("notes")) e.optString("notes") else null,
                numericValue = if (e.has("numericValue") && !e.isNull("numericValue")) e.getDouble("numericValue") else null,
            )
        }
    }.getOrNull()
}
