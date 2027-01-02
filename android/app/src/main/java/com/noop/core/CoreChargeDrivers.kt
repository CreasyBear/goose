package com.noop.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Day-scoped Recovery / Charge driver breakdown from SwiftCore (`charge.drivers` RPC).
 *
 * Returns canonical drivers computed by `RecoveryScorer.chargeDrivers` with `ln-RMSSD`
 * baselines already back-transformed to human `ms` (`exp(mu_ln)`), confidence tier,
 * baseline night count, and fever flag. Blocking; call off the main thread.
 */
object CoreChargeDrivers {
    data class Driver(
        val label: String,
        val deltaPoints: Int,
        val valueText: String,
        val baselineText: String,
        val verdict: String,
    )

    data class Output(
        val confidence: String,
        val baselineNights: Int,
        val feverFlagged: Boolean,
        val skinTempDev: Double?,
        val drivers: List<Driver>,
    )

    fun forDayResult(day: String): ReadResult<Output> {
        val args = JSONObject().put("day", day).toString()
        return CoreJniReply.decodeObject(
            op = "charge.drivers",
            call = { CoreRuntime.call("charge.drivers", args) },
        ) { o ->
            ReadResult.Ready(parseObject(o))
        }
    }

    fun forDay(day: String): Output? = forDayResult(day).valueOrNull()

    internal fun parse(json: String): Output? = runCatching {
        if (json == "null") return null
        parseObject(JSONObject(json))
    }.getOrNull()

    private fun parseObject(o: JSONObject): Output {
        val driversArr = o.optJSONArray("drivers") ?: JSONArray()
        val drivers = (0 until driversArr.length()).map { i ->
            val d = driversArr.getJSONObject(i)
            Driver(
                label = d.optString("label", ""),
                deltaPoints = d.optInt("deltaPoints", 0),
                valueText = d.optString("valueText", ""),
                baselineText = d.optString("baselineText", ""),
                verdict = d.optString("verdict", ""),
            )
        }
        val skinTempDev = if (o.has("skinTempDev") && !o.isNull("skinTempDev")) {
            o.getDouble("skinTempDev")
        } else null
        return Output(
            confidence = o.optString("confidence", "calibrating"),
            baselineNights = o.optInt("baselineNights", 0),
            feverFlagged = o.optBoolean("feverFlagged", false),
            skinTempDev = skinTempDev,
            drivers = drivers,
        )
    }
}
