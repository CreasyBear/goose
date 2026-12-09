package com.noop.data

import android.content.Context
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The [days] civil days ending [todayKey] (today included), newest first; days that fail to read are skipped.
 * F1: read past [com.noop.core.CoreReadCache.shared], so a 120-day scan does not push out what Today, Sleep and
 * Trends cached. The caller keys it on [CoreFood.writeRevision].
 */
internal suspend fun readFoodHistoryDays(context: Context, todayKey: String, days: Long): List<CoreFood.Day> =
    withContext(Dispatchers.IO) {
        CoreRead.open(context)
        val today = DayKey.parseOrNull(todayKey) ?: return@withContext emptyList()
        (0L until days).mapNotNull { back ->
            runCatchingCancellable { CoreFood.dayUncached(DayKey.format(today.minusDays(back))) }.getOrNull()
        }
    }

/** The seven food days from [monday], keyed by day; a day that fails to read comes back null (not logged). */
internal suspend fun readFoodWeekDays(context: Context, monday: java.time.LocalDate): Map<String, CoreFood.Day?> =
    withContext(Dispatchers.IO) {
        CoreRead.open(context)
        (0L..6L).associate { offset ->
            val key = DayKey.format(monday.plusDays(offset))
            key to runCatchingCancellable { CoreFood.day(key) }.getOrNull()
        }
    }
