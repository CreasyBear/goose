package com.noop.ui.device

import androidx.compose.runtime.Immutable
import com.noop.core.EditorPort
import com.noop.ui.designsystem.components.GooseChartAxis
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDayLineStretches
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

@Immutable
internal data class StrapCharge(val at: Long, val level: Double)

/** A single snapshot for the figure, its caption and the plot. The forecast belongs to StrandAnalytics. */
@Immutable
internal class StrapBattery private constructor(
    val readAt: Long,
    val level: Double,
    val estimate: Estimate?,
    val charged: Charged?,
    val line: Line,
) {
    data class Charged(val at: Long, val from: Double?)
    data class Estimate(val remainingHours: Double, val measured: Boolean)

    @Immutable
    class Line(val series: GooseDayLineSeries, val start: Long, val end: Long, val longestSilence: Long, val now: Long) {
        private val stretches =
            GooseDayLineStretches(series, emptyList(), longestSilence, GooseChartAxis.Clock(start, end, ZoneOffset.UTC), now)

        fun value(moment: Long): Double? = stretches.value(moment)
    }

    companion object {
        /** Blocking host read. Failed or unavailable core answers never produce a local forecast. */
        fun of(charges: List<StrapCharge>, ratedHours: Double, now: Long, isCharging: Boolean): StrapBattery? {
            val samples = JSONArray()
            return try {
                for (sample in charges) if (sample.level.isFinite()) {
                    samples.put(JSONObject().put("at", sample.at).put("level", sample.level))
                }
                val args = JSONObject().put("samples", samples).put("ratedHours", ratedHours)
                    .put("now", now).put("isCharging", isCharging)
                val json = JSONObject(EditorPort.batteryTimeline(args.toString()).getOrNull() ?: return null)
                if (json.optBoolean("missing")) return null
                val readings = json.points("readings")
                val last = readings.lastOrNull() ?: return null
                val tail = json.points("tail")
                val series = GooseDayLineSeries(
                    name = null, readings = readings + tail, colour = GooseColorRole.TextPrimary,
                    estimatedFrom = last.at.takeIf { tail.isNotEmpty() },
                )
                StrapBattery(
                    last.at, last.value ?: return null,
                    if (json.has("hours")) Estimate(json.getDouble("hours"), json.getBoolean("measured")) else null,
                    json.optJSONObject("peak")?.let { Charged(it.getLong("at"), json.optJSONObject("trough")?.getDouble("level")) },
                    Line(series, json.getLong("start"), json.getLong("end"), json.getLong("longestSilence"), now),
                )
            } catch (_: JSONException) {
                null
            }
        }

        private fun JSONObject.points(key: String): List<GooseDayLineReading> {
            val points = getJSONArray(key)
            return List(points.length()) { index ->
                val point = points.getJSONObject(index)
                GooseDayLineReading(point.getLong("at"), point.getDouble("level"))
            }
        }
    }
}
