package com.noop.analytics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Reshape a sleep session's stored stage breakdown to a hand-corrected [newStart]..[newEnd] window, so a
 * bed-time (onset) and/or wake-time edit updates the hypnogram and the stage footer, not just the
 * displayed "Woke" / "Bed" label. Pure + deterministic (no store, no raw signals, no I/O). Port of
 * SleepWindowReclip.swift.
 *
 * START-AWARE on BOTH ends (#0): a pure onset edit (newStart moves, newEnd unchanged) must drop the
 * stages BEFORE the corrected bed time, not leave them in place. Otherwise an imported / pre-sync night
 * keeps sleep that happened before the user got into bed while the displayed window shrank.
 *
 * Two stagesJSON formats (matching the two writers):
 *   • Segment array `[{"start":epoch,"end":epoch,"stage":"wake"|"light"|"deep"|"rem"}]` — computed
 *     nights. Clip to [newStart]..[newEnd]: drop segments wholly outside it, clip a straddling
 *     segment's start up to [newStart] and end down to [newEnd]; if the window grew at the tail,
 *     append a trailing "wake" segment (extra time in bed reads as awake).
 *   • Minute dict `{"awake":…,"light":…,"deep":…,"rem":…}` — imported nights. No timeline, so
 *     shift by the duration delta `(newEnd - newStart) - (oldEnd - sessionStart)`: trim from the
 *     tail-most stages (awake→light→rem→deep) when shortened, add to awake when lengthened.
 *
 * Returns re-encoded JSON in the SAME shape received, or null when there is nothing usable to
 * reclip (callers then keep the existing JSON).
 */
object SleepWindowReclip {

    fun reclip(stagesJSON: String?, sessionStart: Long, oldEnd: Long, newStart: Long, newEnd: Long): String? =
        reclip(stagesJSON, sessionStart, oldEnd, newStart, newEnd, uncoveredStage = "wake", fillLeadingUncovered = false)

    /** W5.3 S08 reclip: marks uncovered extended leading/trailing edges `"unscored"`, never fabricated `"wake"`. */
    fun reclipPreservingUnscored(stagesJSON: String?, sessionStart: Long, oldEnd: Long, newStart: Long, newEnd: Long): String? {
        if (newEnd <= newStart) return null
        totalsReclip(stagesJSON, (newEnd - newStart) - (oldEnd - sessionStart))?.let { return it }
        return reclip(stagesJSON, sessionStart, oldEnd, newStart, newEnd, uncoveredStage = "unscored", fillLeadingUncovered = true)
            ?: reclipSegments(JSONArray(), newStart, newEnd, uncoveredStage = "unscored")
    }

    /**
     * Totals-only nights (WHOOP CSV / Health Connect imports and the demo: `[{"stage","min"}]` or a minute dict) carry
     * no timeline, so a window edit cannot place stages. Keep every staged minute; added time is "unscored", removed
     * time comes off unscored first (undoing an extension restores the night), then awake, light, rem, deep. Without
     * this the segment clip found no timed segment and the whole night became one unscored block: no sleep left, the
     * night and its score vanished.
     * Null for any other shape (timed segments, an already-abstained dict).
     */
    private fun totalsReclip(stagesJSON: String?, deltaSeconds: Long): String? {
        val totals = linkedMapOf("awake" to 0.0, "unscored" to 0.0, "light" to 0.0, "rem" to 0.0, "deep" to 0.0, "asleep" to 0.0)
        fun add(stage: String, min: Double) {
            val key = when (stage) { "wake" -> "awake"; "unknown", "none" -> "unscored"; else -> stage }
            if (key in totals && min.isFinite() && min > 0.0) totals[key] = totals.getValue(key) + min
        }
        try {
            val trimmed = stagesJSON?.trimStart() ?: return null
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                if (arr.length() == 0) return null
                for (i in 0 until arr.length()) {
                    val seg = arr.optJSONObject(i) ?: return null
                    if (seg.has("start") || !seg.has("min")) return null
                    add(seg.optString("stage"), seg.optDouble("min", 0.0))
                }
            } else if (trimmed.startsWith("{")) {
                val dict = JSONObject(trimmed)
                if (dict.has("priorSummary")) return null
                dict.keys().forEach { add(it, dict.optDouble(it, 0.0)) }
            } else return null
        } catch (_: Exception) {
            return null
        }
        var change = deltaSeconds / 60.0
        if (change >= 0) totals["unscored"] = totals.getValue("unscored") + change
        else for (key in listOf("unscored", "awake", "light", "rem", "deep", "asleep")) {
            val cut = minOf(totals.getValue(key), -change)
            totals[key] = totals.getValue(key) - cut
            change += cut
        }
        // Written as the minute dict: the core's day rollup (StrandAnalytics minutes(fromStagesJSON:)) reads timed
        // segments and dicts, not the [{"stage","min"}] list, so a list here would still drop the day's sleep total.
        val out = JSONObject()
        totals.forEach { (stage, min) -> if (min > 0.0) out.put(stage, Math.round(min * 10) / 10.0) }
        return if (out.length() == 0) null else out.toString()
    }

    fun reclip(
        stagesJSON: String?,
        sessionStart: Long,
        oldEnd: Long,
        newStart: Long,
        newEnd: Long,
        uncoveredStage: String,
        fillLeadingUncovered: Boolean = false,
    ): String? {
        stagesJSON ?: return null
        return try {
            when {
                stagesJSON.trimStart().startsWith("[") ->
                    reclipSegments(JSONArray(stagesJSON), newStart, newEnd, uncoveredStage, fillLeadingUncovered)
                stagesJSON.trimStart().startsWith("{") -> {
                    val dict = JSONObject(stagesJSON)
                    if (uncoveredStage != "unscored") {
                        reclipMinutes(dict, (newEnd - newStart) - (oldEnd - sessionStart))
                    } else if (newStart == sessionStart && newEnd == oldEnd) {
                        stagesJSON
                    } else {
                        JSONObject().put("unscored", maxOf(0L, newEnd - newStart) / 60.0)
                            .put("priorSummary", dict.optJSONObject("priorSummary") ?: dict).toString()
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun reclipSegments(
        arr: JSONArray,
        newStart: Long,
        newEnd: Long,
        uncoveredStage: String = "wake",
        fillLeadingUncovered: Boolean = false,
    ): String? {
        val items = ArrayList<JSONObject>()
        var maxEnd = newStart
        for (i in 0 until arr.length()) {
            val seg = arr.optJSONObject(i) ?: continue
            val start = seg.optLong("start", -1)
            val end = seg.optLong("end", -1)
            val stage = seg.optString("stage", "")
            if (start < 0 || end <= start || stage.isEmpty()) continue
            if (start >= newEnd) continue
            if (end <= newStart) continue
            val clippedStart = maxOf(start, newStart)
            val clippedEnd = minOf(end, newEnd)
            items.add(JSONObject().put("start", clippedStart).put("end", clippedEnd).put("stage", stage))
            if (clippedEnd > maxEnd) maxEnd = clippedEnd
        }
        if (fillLeadingUncovered) {
            val sorted = items.sortedBy { it.getLong("start") }
            items.clear()
            var cursor = newStart
            for (item in sorted) {
                val start = maxOf(cursor, item.getLong("start"))
                val end = item.getLong("end")
                if (end <= start) continue
                if (start > cursor) items.add(JSONObject().put("start", cursor).put("end", start).put("stage", uncoveredStage))
                items.add(item.put("start", start))
                cursor = end
            }
        }
        if (newEnd > maxEnd && maxEnd >= newStart) {
            items.add(JSONObject().put("start", maxEnd).put("end", newEnd).put("stage", uncoveredStage))
        }
        if (items.isEmpty() && newEnd > newStart) {
            items.add(JSONObject().put("start", newStart).put("end", newEnd).put("stage", uncoveredStage))
        }
        if (items.isEmpty()) return null
        val out = JSONArray()
        items.forEach { out.put(it) }
        return out.toString()
    }

    private fun reclipMinutes(dict: JSONObject, deltaSeconds: Long): String? {
        var awake = dict.optDouble("awake", 0.0)
        var light = dict.optDouble("light", 0.0)
        var deep = dict.optDouble("deep", 0.0)
        var rem = dict.optDouble("rem", 0.0)
        val deltaMin = deltaSeconds / 60.0
        if (deltaMin >= 0) {
            awake += deltaMin                                     // extra time in bed = awake
        } else {
            var trim = -deltaMin
            fun cut(v: Double): Double { val c = minOf(v, maxOf(trim, 0.0)); trim -= c; return v - c }
            awake = cut(awake); light = cut(light); rem = cut(rem); deep = cut(deep)
        }
        val total = awake + light + deep + rem
        if (total <= 0.0) return null
        return JSONObject()
            .put("awake", awake).put("light", light).put("deep", deep).put("rem", rem)
            .toString()
    }
}
