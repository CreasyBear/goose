package com.noop.corebridge

import java.time.LocalDate
import java.time.ZoneId

/** Calendar identity travels with every read, including sample data. */
data class TrendsQuery(val end: LocalDate, val zone: ZoneId, val days: Int, val compoundId: String?) {
    init { require(days == 21 || days == 90) }
    val first: LocalDate get() = end.minusDays(days - 1L)
}

data class ExposureQuery(val end: LocalDate, val zone: ZoneId, val days: Int, val compoundId: String) {
    init {
        require(days == 30 || days == 90)
        require(compoundId.isNotBlank())
    }
}

/** The last visible dose day may be historical. Its following wake can already be known. */
data class DoseWeekQuery(val end: LocalDate, val days: Int, val asOf: LocalDate = end) {
    init { require(days == 7 || days == 30) }
}

/** Only a confirmed morning can contribute a pulse to a comparison or a baseline. */
class WakeReading(val settled: Boolean, restingHrBpm: Double?) {
    val restingHrBpm = restingHrBpm?.takeIf { settled && it.isFinite() && it >= 0 }
}

data class DoseMorning(val day: LocalDate, val wake: LocalDate, val restingHrBpm: Double?, val pending: Boolean)

data class NightComparisonQuery(val selection: TrendsQuery, val excluded: Set<LocalDate>?, val unfinished: Set<LocalDate>)

/**
 * The app supplies the existing typed JNI ports. Reject a response for a different
 * anchor before publishing it under a new selection. Missing readings retain their slots.
 */
object TrendsAdapter {
    suspend fun <T> trends(query: TrendsQuery, endOf: (T) -> String, read: suspend () -> T?): T? =
        read()?.also { require(endOf(it) == query.end.toString()) }

    suspend fun <T> levelsAgainstMeasurements(
        query: ExposureQuery,
        identity: (T) -> ExposureQuery?,
        read: suspend () -> T?,
    ): T? = read()?.also { require(identity(it) == query) }

    fun nightsAfterDoses(query: DoseWeekQuery, byWake: Map<LocalDate, WakeReading>): List<DoseMorning> =
        List(query.days) { i ->
            val day = query.end.minusDays(query.days - 1L - i)
            val wake = day.plusDays(1)
            val morning = byWake[wake]?.takeIf { wake <= query.asOf }
            DoseMorning(day, wake, morning?.restingHrBpm, pending = morning?.settled != true)
        }

    fun nightComparisons(query: NightComparisonQuery, values: List<Double?>): List<Double?> {
        require(values.size == query.selection.days)
        return values.mapIndexed { index, value ->
            val day = query.selection.first.plusDays(index.toLong())
            value?.takeIf { it.isFinite() && query.excluded != null && day !in query.excluded && day !in query.unfinished }
        }
    }
}
