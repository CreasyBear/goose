package com.noop.data

import android.content.Context
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class NamedWeekRange private constructor(val monday: LocalDate, val zone: ZoneId) {
    companion object {
        fun containing(date: LocalDate, zone: ZoneId) = NamedWeekRange(date.with(DayOfWeek.MONDAY), zone)
    }
    val startSec = monday.atStartOfDay(zone).toEpochSecond()
    val endExclusiveSec = monday.plusWeeks(1).atStartOfDay(zone).toEpochSecond()
    val historyStart = monday.minusWeeks(8)
}

internal data class NamedWeekSources(val effort: List<CoreRead.Point>, val doses: List<DoseEvent>?, val nights: List<CoreRead.Night>)

internal suspend fun readNamedWeekSources(
    context: Context,
    range: NamedWeekRange,
    today: LocalDate,
    substances: Boolean,
): NamedWeekSources = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val zone = range.zone
    val historyStart = range.historyStart
    val end = minOf(range.monday.plusDays(6), today)
    val effort = CoreRead.series(CoreRead.Metric.Effort, historyStart.toString(), end.toString())
    val startSec = historyStart.atStartOfDay(zone).toEpochSecond()
    val doses = runCatchingCancellable {
        BiohackStoreProvider.get(context).dosesForWindow(startSec, end.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1)
    }.getOrNull()
    // Include the night crossing either Monday; membership follows its wake date.
    val nights = if (substances) CoreRead.nights(
        historyStart.minusDays(1).atStartOfDay(zone).toEpochSecond(),
        minOf(end.plusDays(2), today.plusDays(1)).atStartOfDay(zone).toEpochSecond() - 1,
    ) else emptyList()
    NamedWeekSources(effort, doses, nights)
}

internal suspend fun readWeekLevels(context: Context, start: Long, end: Long, monday: LocalDate, zone: ZoneId): PkActiveWindowSnapshot? =
    withContext(Dispatchers.IO) {
        runCatchingCancellable {
            PkSnapshotLoader.create(context).loadActiveAtWindow(start, end, monday, zone, stepSec = 900L)
        }.getOrNull()
    }
