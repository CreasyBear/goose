package com.noop.core

import com.noop.analytics.DaytimeStress
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), Android parity plan 1.3: today's daytime stress from the shared core (`CoreStress` in NoopCore),
 * which reads the core's union store and scores it as Apple's `StressDayCurve` does (`DaytimeStressDay`). The answer
 * maps onto [DaytimeStress.Result], which the Stress screen and the widget draw. Every hour of the day is in it; one
 * without a level says why. Null when the day could not be read. Blocking; call off the main thread.
 */
object CoreStress {
    data class Day(
        val result: DaytimeStress.Result,
        val usesPersonalBaseline: Boolean,
        val windowStartTs: Long? = null,
        val windowEndTs: Long? = null,
        val windowSource: String = "fallback",
        val densityMode: String = "1hz",
        /** Measured minutes in each band; null when nothing was measured, which is not 0. */
        val minutes: Minutes? = null,
        /** Why the day has no figure, in the core's word; `StressStateReducer.reasonWords` says it in ours. */
        val missingReason: String? = null,
        /** Why there is no mean although hours are scored: "too_few_hours". The hours still show. */
        val dayMeanMissing: String? = null,
        /** The hours that were scored, and how many the mean of a day needs. */
        val hoursScored: Int = 0,
        val hoursNeeded: Int = 0,
    )

    /** The three add up to [total]. A level from [mediumFrom] on is medium and from [highFrom] on is high, of 0 to 3. */
    data class Minutes(val low: Int, val medium: Int, val high: Int, val total: Int, val mediumFrom: Double, val highFrom: Double)

    fun day(personalBaseline: Boolean): Day? = day(day = null, personalBaseline = personalBaseline)

    fun day(day: String?, personalBaseline: Boolean): Day? {
        if (!CoreRuntime.available) return null
        val args = JSONObject().put("personal", personalBaseline)
        if (!day.isNullOrBlank()) args.put("day", day)
        return CoreRuntime.call("stress.day", args.toString())?.let(::parse)
    }

    /** Today's union heart-rate fingerprint so far, or null when the core cannot tell. */
    fun fingerprint(): String? {
        if (!CoreRuntime.available) return null
        val json = CoreRuntime.call("stress.fingerprint", "{}") ?: return null
        return runCatching { JSONObject(json).getString("fingerprint") }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    internal fun parse(json: String): Day? {
        if (json == "null") return null
        val o = JSONObject(json)
        if (!o.isNull("error")) return null
        fun hours(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { hour(a.getJSONObject(it)) }
        val hours = hours(o.optJSONArray("hours"))
        return Day(
            result = DaytimeStress.Result(
                hours = hours, sustainedHigh = o.optBoolean("sustainedHigh"), sustainedRun = o.optInt("sustainedRun"),
                dayMean = o.dbl("dayMean"), peak = o.optJSONObject("peak")?.let(::hour),
                activityMaskedHours = o.optInt("activityMaskedHours"), highStressMinutes = o.optInt("highStressMinutes"),
                hrOnlyFallback = o.optBoolean("hrOnlyFallback"),
                timeline = o.optJSONArray("timeline")?.let { hours(it) } ?: hours,
            ),
            usesPersonalBaseline = o.optBoolean("usesPersonalBaseline"),
            windowStartTs = o.lng("windowStartTs"),
            windowEndTs = o.lng("windowEndTs"),
            windowSource = o.optString("windowSource", "fallback").ifBlank { "fallback" },
            densityMode = o.optString("densityMode", "1hz").ifBlank { "1hz" },
            minutes = o.optJSONObject("minutes")?.let {
                Minutes(it.getInt("low"), it.getInt("medium"), it.getInt("high"), it.getInt("total"),
                    it.getDouble("mediumFrom"), it.getDouble("highFrom"))
            },
            missingReason = o.optString("missingReason").takeIf { !o.isNull("missingReason") && it.isNotEmpty() },
            dayMeanMissing = o.optString("dayMeanMissing").takeIf { !o.isNull("dayMeanMissing") && it.isNotEmpty() },
            hoursScored = o.optInt("hoursScored"),
            hoursNeeded = o.optInt("hoursNeeded"),
        )
    }

    private fun hour(h: JSONObject) = DaytimeStress.HourPoint(
        hour = h.getInt("hour"), startTs = h.getLong("startTs"), level = h.dbl("level"), meanHr = h.dbl("meanHR"),
        rmssd = h.dbl("rmssd"), maskedForActivity = h.optBoolean("masked"),
        maskReason = if (h.has("maskReason") && !h.isNull("maskReason")) {
            h.optString("maskReason").takeIf { it.isNotEmpty() }
        } else null,
    )

    private fun JSONObject.dbl(key: String): Double? = if (has(key) && !isNull(key)) getDouble(key) else null
    private fun JSONObject.lng(key: String): Long? = if (has(key) && !isNull(key)) getLong(key) else null
}
