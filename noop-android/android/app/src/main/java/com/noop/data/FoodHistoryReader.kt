package com.noop.data

import android.content.Context
import com.noop.NoopApplication
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseSessionClocks
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_FOOD_RANGE_DAYS: Int = 180

/**
 * Single bounded range port for food history and week windows (`DC-P3FBW-165`).
 *
 * Contract invariants:
 * - Bounded to at most [MAX_FOOD_RANGE_DAYS] dates per read so multi-day scans never evict
 *   [com.noop.core.CoreReadCache.shared].
 * - Dates strictly after [today] and dates whose native read fails stay `null` (missing, never
 *   synthesized as `0.0` logged kcal).
 */
internal suspend fun readFoodDayRange(
    context: Context,
    orderedDates: List<LocalDate>,
    today: LocalDate = GooseSessionClocks.current().capture().logicalDay,
    bypassSharedCache: Boolean = false,
): Map<String, CoreFood.Day?> = withContext(Dispatchers.IO) {
    if (orderedDates.isEmpty()) return@withContext emptyMap()
    if (NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true) {
        return@withContext orderedDates.take(MAX_FOOD_RANGE_DAYS).associate { date ->
            DayKey.format(date) to null
        }
    }
    CoreRead.open(context)
    orderedDates.take(MAX_FOOD_RANGE_DAYS).associate { date ->
        val key = DayKey.format(date)
        val dayValue = if (date.isAfter(today)) {
            null
        } else {
            runCatchingCancellable {
                if (bypassSharedCache) CoreFood.dayUncached(key) else CoreFood.day(key)
            }.getOrNull()
        }
        key to dayValue
    }
}

/**
 * The [days] civil days ending [todayKey] (today included), newest first; future or unreadable
 * days stay missing and are omitted from the returned history list.
 */
internal suspend fun readFoodHistoryDays(
    context: Context,
    todayKey: String,
    days: Long,
): List<CoreFood.Day> {
    val today = DayKey.parseOrNull(todayKey) ?: return emptyList()
    val bounded = days.coerceIn(0L, MAX_FOOD_RANGE_DAYS.toLong())
    val dates = (0L until bounded).map { back -> today.minusDays(back) }
    return readFoodDayRange(
        context = context,
        orderedDates = dates,
        today = today,
        bypassSharedCache = true,
    ).values.filterNotNull()
}

/**
 * Seven food days for either a calendar Monday..Sunday week (`calendarWeek = true`) or a rolling
 * 7-day window ending on [anchorOrMonday] (`calendarWeek = false`), keeping future and unreadable
 * dates `null` (`DC-P3FBW-165`, `DC-P3FBW-166`).
 */
internal suspend fun readFoodWeekDays(
    context: Context,
    anchorOrMonday: LocalDate,
    today: LocalDate = GooseSessionClocks.current().capture().logicalDay,
    calendarWeek: Boolean = true,
): Map<String, CoreFood.Day?> {
    val ordered = if (calendarWeek) {
        (0L..6L).map { offset -> anchorOrMonday.plusDays(offset) }
    } else {
        (6L downTo 0L).map { back -> anchorOrMonday.minusDays(back) }
    }
    return readFoodDayRange(
        context = context,
        orderedDates = ordered,
        today = today,
        bypassSharedCache = false,
    )
}
