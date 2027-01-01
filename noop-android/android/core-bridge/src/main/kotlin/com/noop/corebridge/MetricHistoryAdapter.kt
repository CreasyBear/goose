package com.noop.corebridge

import com.noop.core.CoreRuntime
import com.noop.readmodel.MetricId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A window is inclusive of its anchor. Never infer its bounds from the first or last reading. */
data class MetricHistoryQuery(
    val metric: MetricId,
    val unit: String,
    val source: String,
    val through: LocalDate,
    val zone: ZoneId,
    val days: Int,
) {
    init {
        require(days in 1..3650 && source.isNotBlank())
        require(metric != MetricId.Stress || unit == "/3")
    }
    val start: LocalDate = through.minusDays(days - 1L)
}

data class MetricReading(
    val day: LocalDate,
    val value: Double,
    val source: String,
    val open: Boolean = false,
    val alsoFrom: String? = null,
    val device: String? = null,
    val beingWorkedOut: Boolean = false,
)

data class MetricHistoryRead(
    val query: MetricHistoryQuery,
    val slots: List<Slot>,
    val highest: LocalDate?,
    val lowest: LocalDate?,
    val changeFromWeek: Double?,
) {
    data class Slot(val day: LocalDate, val reading: MetricReading?, val recovery: Double?, val dose: Boolean)
}

/** Joins already admitted Core reads. No store handles, UI catalog or platform clock cross this boundary. */
object MetricHistoryAdapter {
    /** The older CoreRead.Point decoder drops spo2Source. Read the checked Swift
     * series once, with its winning source, before any platform fallback joins. */
    suspend fun oxygen(start: LocalDate, through: LocalDate): List<MetricReading> = withContext(Dispatchers.IO) {
        check(CoreRuntime.available)
        val rows = JSONArray(checkNotNull(CoreRuntime.readSeries("spo2", start.toString(), through.toString())))
        List(rows.length()) { index ->
            val point = rows.getJSONObject(index)
            MetricReading(
                day = LocalDate.parse(point.getString("day")),
                value = point.getDouble("value"),
                source = point.getString("spo2Source"),
                open = point.optBoolean("isOpen"),
                beingWorkedOut = point.optBoolean("isBeingWorkedOut"),
            )
        }
    }

    fun daytimeStress(value: Double?): Double? = value?.takeIf { it in 0.0..3.0 }

    suspend fun stressSeries(
        start: LocalDate,
        through: LocalDate,
        today: LocalDate,
        readMean: suspend (LocalDate) -> Double?,
    ): List<MetricReading> = buildList {
        var date = start
        while (date <= through && date <= today) {
            currentCoroutineContext().ensureActive()
            daytimeStress(readMean(date))?.let { add(MetricReading(date, it, "stress.day", date == today)) }
            date = date.plusDays(1)
        }
    }

    fun metricHistory(
        query: MetricHistoryQuery,
        points: List<MetricReading>,
        recovery: Map<LocalDate, Double>,
        doses: Set<LocalDate>,
        weekBefore: Double?,
    ): MetricHistoryRead {
        val series = points.asSequence().filter { it.day in query.start..query.through }
            .filter { it.value.isFinite() && (query.metric != MetricId.Stress || daytimeStress(it.value) != null) }
            .associateBy { it.day }
        val slots = List(query.days) { index ->
            val day = query.start.plusDays(index.toLong())
            MetricHistoryRead.Slot(day, series[day], recovery[day]?.takeIf(Double::isFinite), day in doses)
        }
        val measured = slots.mapNotNull { it.reading }
        val change = series[query.through]?.let { point ->
            weekBefore?.takeIf(Double::isFinite)?.let { point.value - it }
        }
        return MetricHistoryRead(query, slots, measured.maxByOrNull { it.value }?.day,
            measured.minByOrNull { it.value }?.day, change)
    }
}
