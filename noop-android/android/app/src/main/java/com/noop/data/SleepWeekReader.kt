package com.noop.data

import android.content.Context
import com.noop.core.CoreRead
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

internal fun CoreRead.Night.wakeDate(zone: ZoneId): LocalDate =
    Instant.ofEpochSecond(endTs).atZone(zone).toLocalDate()

internal fun readWakeDateNights(day: LocalDate, zone: ZoneId): List<CoreRead.Night> =
    CoreRead.nights(day.minusDays(1).atStartOfDay(zone).toEpochSecond(),
        day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1).filter { it.wakeDate(zone) == day }

/** The night a route opened: exact times first, then the one overlapping them (an edit moves times); never another night. */
internal fun List<CoreRead.Night>.routeNight(interval: com.noop.ui.goose.EpochWindow?): CoreRead.Night? =
    if (interval == null) maxByOrNull { it.endTs - it.startTs } else
        firstOrNull { it.startTs == interval.startS && it.endTs == interval.endS }
            ?: firstOrNull { it.startTs < interval.endS && it.endTs > interval.startS }

/** Wake date of the night the interval now belongs to when it is no longer on [day] (an edit moved its end across midnight). */
internal fun movedNightDate(interval: com.noop.ui.goose.EpochWindow, day: LocalDate, zone: ZoneId): LocalDate? =
    CoreRead.nights(interval.startS, interval.endS).firstOrNull {
        it.startTs < interval.endS && it.endTs > interval.startS && it.wakeDate(zone) != day
    }?.wakeDate(zone)

internal data class SleepWeekRecords(
    val nights: List<CoreRead.Night>,
    val duration: List<CoreRead.Point>,
    val performance: List<CoreRead.Point>,
    val needMinutes: Map<String, Double>,
)

internal fun sleepWeekRecords(context: Context, range: NamedWeekRange, today: LocalDate,
    readNeed: suspend (String, String) -> Map<String, Double>,
) = flow {
    CoreRead.open(context)
    val last = minOf(range.monday.plusDays(6), today)
    val nights = CoreRead.nights(range.monday.minusDays(1).atStartOfDay(range.zone).toEpochSecond(),
        last.plusDays(1).atStartOfDay(range.zone).toEpochSecond() - 1)
        .filter { it.wakeDate(range.zone) in range.monday..last }.sortedByDescending { it.endTs }
    val from = range.historyStart.toString()
    emit(SleepWeekRecords(nights, CoreRead.series(CoreRead.Metric.SleepMinutes, from, last.toString()),
        CoreRead.series(CoreRead.Metric.Rest, from, last.toString()), readNeed(range.monday.toString(), last.toString())))
}.flowOn(Dispatchers.IO)


internal data class LoggedNightRecords(val doses: List<com.noop.biohack.DoseEvent>, val meals: List<com.noop.core.CoreFood.Meal>)

internal fun loggedNightRecords(context: Context, start: Long, end: Long, zone: ZoneId) = flow {
    val first = Instant.ofEpochSecond(start).atZone(zone).toLocalDate()
    val last = Instant.ofEpochSecond(end).atZone(zone).toLocalDate()
    val meals = com.noop.core.runCatchingCancellable {
        generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }
            .flatMap { com.noop.core.CoreFood.day(it.toString())?.meals.orEmpty().asSequence() }.toList()
    }.getOrNull().orEmpty()
    val doses = com.noop.core.runCatchingCancellable {
        com.noop.biohack.BiohackStoreProvider.get(context).dosesForWindow(start, end)
    }.getOrNull().orEmpty()
    emit(LoggedNightRecords(doses, meals))
}.flowOn(Dispatchers.IO)
