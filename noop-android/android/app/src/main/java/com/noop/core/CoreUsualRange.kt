package com.noop.core

import org.json.JSONObject

/**
 * The one usual range (`read.usualRange`): for the night of a day, against the nights before it. Blocking; call off the
 * main thread.
 */
object CoreUsualRange {
    sealed interface Range {
        /** The wearer's own, from [nights] nights. */
        data class Own(val low: Double, val high: Double, val nights: Int) : Range

        /** Not enough nights yet. Nothing is flagged and no range is drawn. */
        data class TooFew(val nights: Int, val needed: Int) : Range

        /** The same for everyone (blood oxygen), and to be worded so. */
        data class General(val low: Double, val high: Double) : Range
    }

    /** By the core's key: hrv, restingHr, respRate, skinTemp, spo2. */
    data class Ranges(val byKey: Map<String, Range>)

    fun forDayResult(day: String, cache: CoreReadCache = CoreReadCache.shared): ReadResult<Ranges> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.usualRange", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.usualRange", day),
            cache = cache,
            estimateBytes = { 512L },
        ) {
            val args = JSONObject().put("day", day).toString()
            CoreJniReply.decodeObject(
                op = "read.usualRange",
                call = { CoreRuntime.call("read.usualRange", args) },
            ) { o ->
                ReadResult.Ready(parseObject(o))
            }
        }
    }

    /** Null when it could not be read; see [forDayResult]. */
    fun forDay(day: String): Ranges? = forDayResult(day).valueOrNull()

    internal fun parse(json: String): Ranges? {
        if (json == "null") return null
        return parseObject(JSONObject(json))
    }

    private fun parseObject(o: JSONObject): Ranges = Ranges(
        o.keys().asSequence().mapNotNull { key ->
            val r = o.getJSONObject(key)
            val range = when (val kind = r.getString("kind")) {
                "own" -> Range.Own(r.getDouble("low"), r.getDouble("high"), r.getInt("nights"))
                "tooFew" -> Range.TooFew(r.getInt("nights"), r.getInt("needed"))
                "general" -> Range.General(r.getDouble("low"), r.getDouble("high"))
                else -> throw IllegalArgumentException("Unknown usual range kind: $kind")
            }
            key to range
        }.toMap(),
    )
}
