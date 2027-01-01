package com.noop.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), Android parity plan 2.3: AgeLess from the shared core (`CoreAgeLess` in NoopCore). Every number,
 * pace class, status line and bar position comes resolved from the shared snapshot and engine. Blocking; call off
 * the main thread.
 */
object CoreAgeLess {
    /**
     * [gapNights] and [gapMissing] say why there is no week yet: nights of sleep in the age window and the core
     * measures (`HealthspanWindow.coreComponents` order) with no day at all; null and empty when no pass stored a gap.
     * [missing] is what the wearer has to enter before there is an age: `birthDate`, `sex`, or both.
     */
    data class Output(val weeks: List<Week>, val today: String, val gapNights: Int? = null,
                      val gapMissing: List<String> = emptyList(), val missing: List<String> = emptyList())
    data class Week(
        val day: String, val provisional: Boolean, val coveredDays: Int, val age: Double, val actualAge: Double,
        val delta: Double, val pace: Double?, val paceClass: String?, val projectedAge: Double?, val narrative: String,
        val helper: String?, val lever: String?, val levers: List<Lever>, val leversYears: Double?, val domains: List<Domain>,
    )
    data class Lever(val component: String, val current: Double, val next: Double, val years: Double)
    data class Domain(val domain: String, val years: Double, val measures: List<Measure>)
    data class Measure(
        val component: String, val value: Double?, val years: Double?, val position: Double?,
        val targetPosition: Double?, val trendRising: Boolean?, val trendBetter: Boolean?, val target: Double? = null,
        /** The days of the half year that [value] rests on; for strength its sessions, for VO₂max its readings. */
        val count: Int? = null,
    )

    /** `HealthspanWindow.coreComponents`: bit i of the stored gap mask names entry i. */
    private val CORE_COMPONENTS = listOf("sleepDuration", "sleepConsistency", "dailySteps", "restingHR")

    fun snapshot(context: Context): Output? {
        if (!CoreRuntime.available) return null
        CoreUserInputs.ensure(context)
        val body = CoreWearerBody.read() ?: return null
        val json = CoreRuntime.call("ageless.snapshot", JSONObject().put("age", body.ageYears ?: 0).put("sex", body.sex.orEmpty()).toString())
            ?: return null
        return parse(json)
    }

    internal fun parse(json: String): Output? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.has("error")) return null
        val mask = o.dbl("gapMissingMask")?.toInt() ?: 0
        val missing = o.optJSONArray("missing")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        return Output(o.optJSONArray("weeks").objects().map(::week), o.optString("today"), o.int("gapNights"),
                      CORE_COMPONENTS.filterIndexed { i, _ -> mask and (1 shl i) != 0 }, missing)
    }

    private fun week(w: JSONObject) = Week(
        day = w.getString("day"), provisional = w.optBoolean("provisional"), coveredDays = w.optInt("coveredDays"),
        age = w.getDouble("age"), actualAge = w.getDouble("actualAge"), delta = w.getDouble("delta"),
        pace = w.dbl("pace"), paceClass = w.str("paceClass"), projectedAge = w.dbl("projectedAge"),
        narrative = w.optString("narrative"), helper = w.str("helper"), lever = w.str("lever"),
        levers = w.optJSONArray("levers").objects().map {
            Lever(it.getString("component"), it.getDouble("current"), it.getDouble("next"), it.getDouble("years"))
        },
        leversYears = w.dbl("leversYears"),
        domains = w.optJSONArray("domains").objects().map { d ->
            Domain(d.getString("domain"), d.getDouble("years"), d.optJSONArray("measures").objects().map {
                Measure(it.getString("component"), it.dbl("value"), it.dbl("years"), it.dbl("position"),
                        it.dbl("targetPosition"), it.bool("trendRising"), it.bool("trendBetter"), it.dbl("target"), it.int("count"))
            })
        },
    )

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
    private fun JSONObject.dbl(k: String): Double? = if (has(k) && !isNull(k)) getDouble(k) else null
    private fun JSONObject.int(k: String): Int? = if (has(k) && !isNull(k)) getInt(k) else null
    private fun JSONObject.str(k: String): String? = if (has(k) && !isNull(k)) getString(k) else null
    private fun JSONObject.bool(k: String): Boolean? = if (has(k) && !isNull(k)) getBoolean(k) else null
}
