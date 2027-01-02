package com.noop.core

import android.content.Context
import com.noop.prefs.ProfileStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), Android parity plan 2.3: the Energy detail from the shared core (`CoreEnergyDetail`): the last 30
 * days, one day's burn-rate curve with its sessions and split, and a comparison curve. Blocking; call off the main
 * thread.
 */
object CoreEnergyDetail {
    data class Summary(
        val day: String, val total: Double?, val active: Double?, val basal: Double?, val bmr24h: Double?,
        val projectedLow: Double?, val projectedHigh: Double?, val projected: Double? = null, val source: String, val sourceLabel: String,
        val confidence: String, val confidenceLabel: String, val compactLine: String?,
    )
    /** [start] is in unix seconds. The core counts it from the beginning of the day, 04:00, which it names (`dayStartTs`). */
    data class Point(val start: Double, val duration: Double, val kcalPerMinute: Double)
    data class Band(val start: Double, val end: Double, val sport: String)
    data class Detail(
        val today: String, val day: String, val summaries: List<Summary>, val selected: Summary?, val points: List<Point>,
        val bands: List<Band>, val trainingKcal: Double?, val movementKcal: Double?, val comparison: String,
        val comparisonPoints: List<Point>, val comparisonCaption: String?, val comparisonUnavailable: String?,
        /** Eaten per day of the window (`NutritionReads.nutritionByDay`), and a usual day's burn (`EnergyUsualDay`). */
        val intake: Map<String, Double> = emptyMap(), val usualTotal: Double? = null,
    )

    data class DailyBurn(val day: String, val total: Double?, val active: Double?)

    fun burns(context: Context, from: String, to: String, dismissedWorkouts: List<String>): List<DailyBurn> {
        if (!CoreRuntime.available) return emptyList()
        CoreUserInputs.ensure(context)
        val body = CoreWearerBody.read() ?: return emptyList()
        val args = JSONObject().withGoalProfile(body, ProfileStore.from(context)).withGoalHostSettings(context)
            .put("lastSync", goalLastSync(context)).put("dismissedWorkouts", JSONArray(dismissedWorkouts))
            .put("from", from).put("to", to)
        val json = CoreRuntime.call("energy.burns", args.toString()) ?: return emptyList()
        val rows = JSONObject(json).optJSONArray("burns") ?: return emptyList()
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            DailyBurn(row.getString("day"), CoreMath.optDouble(row, "total"), CoreMath.optDouble(row, "active"))
        }
    }

    fun read(context: Context, day: String?, comparison: String, dismissedWorkouts: List<String>): Detail? {
        if (!CoreRuntime.available) return null
        CoreUserInputs.ensure(context)
        val body = CoreWearerBody.read() ?: return null
        val args = JSONObject().withGoalProfile(body, ProfileStore.from(context)).withGoalHostSettings(context)
            .put("lastSync", goalLastSync(context)).put("dismissedWorkouts", JSONArray(dismissedWorkouts))
            .put("day", day ?: "").put("comparison", comparison)
        return parse(CoreRuntime.call("energy.detail", args.toString()) ?: return null)
    }

    internal fun parse(json: String): Detail? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!o.has("summaries")) return null
        fun JSONObject.dbl(k: String) = if (has(k) && !isNull(k)) getDouble(k) else null
        fun JSONObject.str(k: String) = if (has(k) && !isNull(k)) getString(k) else null
        fun JSONArray?.objects() = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
        fun summary(s: JSONObject) = Summary(
            s.getString("day"), s.dbl("total"), s.dbl("active"), s.dbl("basal"), s.dbl("bmr24h"), s.dbl("projectedLow"),
            s.dbl("projectedHigh"), s.dbl("projected"), s.optString("source"), s.optString("sourceLabel"), s.optString("confidence"),
            s.optString("confidenceLabel"), s.str("compactLine"))
        val dayStart = o.dbl("dayStartTs") ?: 0.0
        fun points(a: JSONArray?) = a.objects().map { Point(dayStart + it.getDouble("start"), it.getDouble("duration"), it.getDouble("kcalPerMinute")) }
        return Detail(
            today = o.getString("today"), day = o.getString("day"), summaries = o.optJSONArray("summaries").objects().map(::summary),
            selected = o.optJSONObject("selected")?.let(::summary), points = points(o.optJSONArray("points")),
            bands = o.optJSONArray("bands").objects().map { Band(dayStart + it.getDouble("start"), dayStart + it.getDouble("end"), it.optString("sport")) },
            trainingKcal = o.dbl("trainingKcal"), movementKcal = o.dbl("movementKcal"), comparison = o.optString("comparison"),
            comparisonPoints = points(o.optJSONArray("comparisonPoints")), comparisonCaption = o.str("comparisonCaption"),
            comparisonUnavailable = o.str("comparisonUnavailable"),
            intake = o.optJSONObject("intake")?.let { m -> m.keys().asSequence().associateWith { m.getDouble(it) } }.orEmpty(),
            usualTotal = o.dbl("usualTotal"),
        )
    }
}
