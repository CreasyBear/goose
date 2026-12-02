package com.noop.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Isolated SwiftCore journal RPC wrapper (`journal.day` and `journal.write`).
 *
 * Writes and SKIP/CLEAR operations target strictly `"noop-journal"` inside SwiftCore
 * (`JournalRead.nativeSource`) so imported WHOOP CSV rows under `"my-whoop"` or any strap ID
 * are never overwritten or deleted. Blocking; call off the main thread.
 */
object CoreJournal {
    const val NATIVE_SOURCE = "noop-journal"
    val VALID_STATES: Set<String> = setOf("yes", "no", "skip", "clear")
    /** Bounded fallback lookback when [distinctQuestions] cannot query SQLite directly. */
    const val CATALOG_FALLBACK_WINDOW_DAYS: Long = 90L

    data class Entry(
        val day: String,
        val question: String,
        val answeredYes: Boolean,
        val notes: String? = null,
        val numericValue: Double? = null,
    )

    /**
     * Returns the distinct journal question strings recorded under [deviceIds] via a single
     * bounded SQLite `SELECT DISTINCT question` query instead of materialising every historical
     * row across `"0000-01-01".."9999-12-31"`. Returns `null` when SwiftCore is unavailable or
     * the query fails so callers can fall back cleanly.
     */
    suspend fun distinctQuestions(
        deviceIds: List<String>,
        queryRunner: suspend (String, Map<String, Any?>) -> List<String> = { sql, params ->
            CoreDb.queryMapped(sql, params) { row -> row.string("question") }
        },
        coreAvailable: Boolean = CoreRuntime.available,
    ): List<String>? {
        val clean = deviceIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyList()
        if (!coreAvailable) return null
        return runCatchingCancellable {
            queryRunner(
                "SELECT DISTINCT question FROM journal WHERE deviceId IN (:ids) ORDER BY question ASC",
                mapOf("ids" to clean),
            ).filter { it.isNotBlank() }.distinct()
        }.getOrNull()
    }

    /**
     * Reads merged journal entries across `[from, to]` (inclusive). Returns `null` when
     * SwiftCore is unavailable or reports an error so callers can fall back cleanly.
     */
    fun day(from: String, to: String = from): List<Entry>? {
        if (!CoreRuntime.available) return null
        val args = JSONObject()
            .put("day", from)
            .put("from", from)
            .put("to", to)
        val raw = CoreRuntime.call("journal.day", args.toString()) ?: return null
        return parseDayEntries(raw)
    }

    /**
     * Writes (`"yes"` / `"no"`) or clears (`"skip"` / `"clear"`) one native journal entry
     * under `"noop-journal"`. Bumps [CoreRuntime.dataRevision] on success.
     */
    fun write(
        day: String,
        question: String,
        state: String,
        notes: String? = null,
        numericValue: Double? = null,
    ): Boolean {
        val normState = state.trim().lowercase()
        if (day.isBlank() || question.isBlank() || normState !in VALID_STATES) return false
        if (!CoreRuntime.available) return false
        val args = buildWriteArgs(day, question, normState, notes, numericValue)
        val raw = CoreRuntime.call("journal.write", args.toString()) ?: return false
        val ok = runCatching { JSONObject(raw).optBoolean("ok", false) }.getOrDefault(false)
        if (ok) CoreRuntime.noteDataChanged()
        return ok
    }

    internal fun buildWriteArgs(
        day: String,
        question: String,
        state: String,
        notes: String? = null,
        numericValue: Double? = null,
    ): JSONObject = JSONObject()
        .put("day", day)
        .put("question", question)
        .put("state", state.trim().lowercase())
        .put("deviceId", NATIVE_SOURCE)
        .apply {
            if (notes != null) put("notes", notes)
            if (numericValue != null) put("numericValue", numericValue)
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
