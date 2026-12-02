package com.noop.core

import android.content.Context
import com.noop.prefs.NoopPrefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), activity detection (decision 2026-10-31): the suggestions, the one resolver and the answer table
 * from the shared core (`activity.list`, `activity.answer`, `activity.undo`), so Today, the inbox and the
 * notifications on Android read the same state as on Apple. Blocking; call off the main thread.
 */
object CoreActivity {
    const val KEY_WALKS = "noop.activityDetection.walks"
    const val KEY_LEVEL = "noop.activityDetection.level"
    const val KEY_NOTIFY = "noop.activityDetection.notifications"

    data class Item(
        val id: String, val track: String, val start: Long, val end: Long, val avgBpm: Int?, val load: Double,
        val kinds: List<String>, val state: String, val asks: Boolean,
    ) {
        val minutes: Long get() = (end - start) / 60
        val likelyKind: String get() = kinds.firstOrNull() ?: "other"
    }

    data class Result(val toAsk: List<Item>, val inbox: List<Item>, val labels: Map<String, String>) {
        fun findItem(id: String) = inbox.find { it.id == id } ?: toAsk.find { it.id == id }
        fun label(key: String) = labels[key].orEmpty()
    }

    fun enabled(context: Context) = NoopPrefs.autoDetectWorkouts(context)

    /** Refreshes the recent days (with `maxHR`) and returns what to ask and the inbox rows. */
    fun list(context: Context, maxHR: Int?, dismissed: List<String>, snoozed: Set<String>): Result? {
        if (!CoreRuntime.available || !enabled(context)) return null
        val p = NoopPrefs.of(context)
        val args = JSONObject()
            .put("walks", p.getBoolean(KEY_WALKS, true))
            .put("level", p.getString(KEY_LEVEL, "balanced"))
            .put("dismissed", JSONArray(dismissed))
            .put("snoozed", JSONArray(snoozed.toList()))
            .apply { if (maxHR != null) put("maxHR", maxHR) }
        return CoreRuntime.call("activity.list", args.toString())?.let(::parse)
    }

    internal class WorkoutKeyConflict : Exception()

    /** `answer` is everyday or housework, or sport/walk with the session as saved (`sport`, `start`, `end`). */
    fun answer(item: Item, answer: String, origin: String, sport: String? = null, start: Long? = null,
               end: Long? = null, shownAt: Long? = null): Boolean {
        if (!CoreRuntime.available) return false
        val args = JSONObject().put("id", item.id).put("answer", answer).put("origin", origin)
            .apply {
                sport?.let { put("sport", it) }
                start?.let { put("start", it) }
                end?.let { put("end", it) }
                shownAt?.let { put("shownAt", it) }
            }
        return confirmationResult(CoreRuntime.call("activity.answer", args.toString().asciiJsonForJni()))
    }

    internal fun confirmationResult(reply: String?): Boolean {
        if (reply != null && StrictJsonObject.parse(reply)?.optString("error") == "workoutKeyConflict") throw WorkoutKeyConflict()
        return acknowledged(reply)
    }

    fun undo(item: Item): Boolean = CoreRuntime.available && acknowledged(CoreRuntime.call(
        "activity.undo",
        JSONObject().put("track", item.track).put("start", item.start).put("end", item.end).toString(),
    ))

    private fun acknowledged(raw: String?): Boolean = raw != null &&
        StrictJsonObject.parse(raw)?.opt("ok") == true

    /** The stored sport a kind is saved as, the spelling the rest of the app already reads. */
    fun sportToken(kind: String) = when (kind) {
        "walk" -> "Walking"
        "run" -> "Running"
        "cycle" -> "Cycling"
        "strength" -> "Strength Training"
        else -> "Workout"
    }

    internal fun parse(json: String): Result? = runCatching {
        val o = StrictJsonObject.parse(json) ?: return null
        if (o.has("error")) return null
        fun items(key: String): List<Item> {
            val a = o.getJSONArray(key)
            return (0 until a.length()).map { i ->
                val row = a.getJSONObject(i)
                val kinds = row.getJSONArray("kinds")
                Item(
                    id = row.get("id") as String, track = row.get("track") as String,
                    start = row.get("start") as Long, end = row.get("end") as Long,
                    avgBpm = row.opt("avgBpm")?.let { Math.toIntExact(it as Long) },
                    load = requireNotNull(StrictJsonObject.finiteDouble(row.get("load"))),
                    kinds = (0 until kinds.length()).map { kinds.get(it) as String },
                    state = row.get("state") as String, asks = row.get("asks") as Boolean,
                )
            }
        }
        val labels = o.getJSONObject("labels")
        Result(items("toAsk"), items("inbox"), labels.keys().asSequence().associateWith { labels.get(it) as String })
    }.getOrNull()
}
