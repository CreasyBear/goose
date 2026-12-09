package com.noop.analytics

import com.noop.data.SleepSession
import org.json.JSONObject

/**
 * A night as it stood before its first hand edit: its window, its stored stages and whether it was already edited.
 * Every edit is cut from this, never from the previous edit, so shortening a night and then setting the old times
 * back gives the original night again.
 */
data class SleepEditBase(val start: Long, val end: Long, val stages: String?, val edited: Boolean = false) {

    fun toJson(): String = JSONObject().put("start", start).put("end", end).put("edited", edited)
        .apply { stages?.let { put("stages", it) } }.toString()

    /** The picker works in whole minutes: a time in the same minute as the original one is the original, to the second. */
    fun snap(newStart: Long, newEnd: Long): Pair<Long, Long> =
        (if (newStart.floorDiv(60) == start.floorDiv(60)) start else newStart) to
            (if (newEnd.floorDiv(60) == end.floorDiv(60)) end else newEnd)

    fun isOriginalWindow(newStart: Long, newEnd: Long) = newStart == start && newEnd == end

    /** The stages for [newStart]..[newEnd]: the original verbatim at its own window, else [restaged] or the original clipped to it. */
    fun stagesFor(newStart: Long, newEnd: Long, restaged: String?): String? =
        if (isOriginalWindow(newStart, newEnd)) stages
        else restaged ?: SleepWindowReclip.reclipPreservingUnscored(stages, start, end, newStart, newEnd) ?: stages

    /** [row] put back to the original window and stages (still the same row key). */
    fun original(row: SleepSession): SleepSession =
        row.copy(startTsAdjusted = start.takeIf { it != row.startTs }, endTs = end, stagesJSON = stages, userEdited = edited)

    companion object {
        fun of(row: SleepSession) = SleepEditBase(row.effectiveStartTs, row.endTs, row.stagesJSON, row.userEdited)

        fun parse(json: String?): SleepEditBase? {
            if (json.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(json)
                SleepEditBase(
                    o.getLong("start"), o.getLong("end"), if (o.has("stages")) o.getString("stages") else null,
                    o.optBoolean("edited", true),
                )
            }.getOrNull()
        }
    }
}
