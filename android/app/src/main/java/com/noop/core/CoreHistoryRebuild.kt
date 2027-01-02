package com.noop.core

import org.json.JSONObject
import java.time.LocalDate

/**
 * Whether the core is working stored scores out again after a change of its rules (`read.historyRebuild`). Blocking;
 * call off the main thread.
 */
object CoreHistoryRebuild {
    /** [doneFrom] is the oldest day worked out again already; null while none is. */
    data class Rebuild(val daysDone: Int, val daysTotal: Int, val doneFrom: String?, val fraction: Double? = null) {
        /** An older day still waits: "being worked out again" is true of it, and "none" is not. */
        fun waits(day: LocalDate): Boolean = doneFrom == null || day.toString() < doneFrom
    }

    fun readResult(): ReadResult<Rebuild> =
        CoreJniReply.decodeObject(
            op = "read.historyRebuild",
            call = { CoreRuntime.call("read.historyRebuild", "{}") },
        ) { o ->
            val parsed = parseObject(o)
            if (parsed == null) ReadResult.Missing else ReadResult.Ready(parsed)
        }

    /** Null when every stored score is of this build, and when it could not be read; see [readResult]. */
    fun read(): Rebuild? = readResult().valueOrNull()

    internal fun parse(json: String): Rebuild? {
        if (json == "null") return null
        return parseObject(JSONObject(json))
    }

    private fun parseObject(o: JSONObject): Rebuild? {
        if (o.getString("state") == "none") return null
        return Rebuild(
            o.getInt("daysDone"), o.getInt("daysTotal"),
            if (o.isNull("doneFrom")) null else o.getString("doneFrom"),
            if (o.isNull("fraction")) null else o.getDouble("fraction"),
        )
    }
}
