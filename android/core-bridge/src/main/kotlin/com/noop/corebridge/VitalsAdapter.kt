package com.noop.corebridge

import com.noop.core.CoreRuntime
import org.json.JSONObject

/** Narrow native boundary. No store open, profile write or device operation. */
object VitalsAdapter {
    data class SampleEstimate(val age: Double, val actualAge: Int, val pace: Double, val measures: Map<String, Double?>)
    data class Snapshot(val wire: String, val example: SampleEstimate?)

    fun ageSnapshot(ageYears: Int?, sex: String?, source: Source, day: String): Snapshot? {
        if (!source.canRead) return null
        val args = JSONObject().put("age", ageYears ?: 0).put("sex", sex.orEmpty())
            .put("sample", source.sample).put("day", day)
        val wire = CoreRuntime.call("ageless.snapshot", args.toString()) ?: return null
        val input = if (source.sample) JSONObject(wire).optJSONObject("sampleEstimate") else null
        val example = input?.takeIf { it.getString("day") == day }?.let {
            val measures = it.getJSONArray("measures")
            SampleEstimate(it.getDouble("age"), it.getInt("actualAge"), it.getDouble("pace"),
                (0 until measures.length()).associate { index ->
                    val item = measures.getJSONObject(index)
                    item.getString("component") to if (item.isNull("value")) null else item.getDouble("value")
                })
        }
        return Snapshot(wire, example)
    }

    fun stress(value: Double?): Double? = value?.takeIf { it in 0.0..3.0 }

    fun stressBaseline(sample: Boolean, livePreference: () -> Boolean): Boolean = !sample && livePreference()

    /** The two sample paths have different storage. Only the dedicated process has its own native reader. */
    enum class Source(val sample: Boolean, val canRead: Boolean, val canUseHardware: Boolean) {
        Live(false, true, true),
        Sample(true, true, false),
        Sandbox(true, false, false),
        Unavailable(false, false, false),
    }
}
