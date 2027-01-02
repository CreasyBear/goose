package com.noop.analytics

import com.noop.core.DayKey
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object DayTimeCodec {
    val respPlausibleRangeBpm = 8.0..25.0

    /** [offsetSec] is seconds east of UTC at [ts]. */
    fun dayString(ts: Long, offsetSec: Long = 0): String = DayKey.formatUtcEpochSec(ts + offsetSec)

    /** UTC midnight for the day key, or zero for an invalid key. */
    fun dayStartUtcSeconds(day: String): Long = DayKey.parseOrNull(day)?.toEpochDay()?.times(86_400L) ?: 0L

    /** Match the Swift stage wire format, including sorted keys. */
    fun encodeStages(stages: List<StageSegment>): String = buildString {
        append('[')
        for ((i, stage) in stages.withIndex()) {
            if (i > 0) append(',')
            append("{\"end\":").append(stage.end)
            append(",\"stage\":").append(JSONObject.quote(stage.stage))
            append(",\"start\":").append(stage.start).append('}')
        }
        append(']')
    }

    /** Minute dictionaries from imports are totals, not a segment timeline. */
    fun decodeStages(json: String?): List<StageSegment> {
        if (json == null) return emptyList()
        return try {
            val rows = JSONArray(json)
            buildList(rows.length()) {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    if (!row.has("start") || !row.has("end")) continue
                    val stage = row.optString("stage", "")
                    if (stage.isNotEmpty()) add(StageSegment(row.getLong("start"), row.getLong("end"), stage))
                }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }
}
