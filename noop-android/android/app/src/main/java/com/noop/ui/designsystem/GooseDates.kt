package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.platform.LocalConfiguration
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.GooseSessionClocks
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val WEEK_DAY_LABEL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM")

/**
 * The names the old screens call for a date or a time. Each asks [GooseFormatter]; a screen that is rebuilt calls it
 * itself. The words are the same on every phone: [locale] changes none of them.
 */
class GooseDateFormats(
    val locale: Locale = Locale.getDefault(),
) {
    /** The calendar date on this phone's clock. It only decides whether a date needs its year. */
    private fun today(zone: ZoneId = GooseSessionClocks.current().zone): LocalDate =
        GooseSessionClocks.current().capture(zone).civilDate

    /** `14:05` */
    fun time(time: LocalTime): String = GooseFormatter.time(minutesAfterMidnight = time.hour * 60 + time.minute)

    fun time(instant: Instant, zone: ZoneId): String = time(instant.epochSecond, zone)

    fun time(epochSeconds: Long, zone: ZoneId): String = GooseFormatter.time(epochSeconds, zone)

    /** `23:08 to 06:38` */
    fun timeRange(start: LocalTime, end: LocalTime): String =
        GooseFormatter.timeRange(start.toSecondOfDay().toLong(), end.toSecondOfDay().toLong(), ZoneOffset.UTC)

    fun timeRange(start: Instant, end: Instant, zone: ZoneId): String =
        GooseFormatter.timeRange(start.epochSecond, end.epochSecond, zone)

    /** An axis tick for a whole hour: "14". No screen calls it. */
    fun hourTick(hour: Int): String = "%02d".format(Locale.US, ((hour % 24) + 24) % 24)

    /** `06:00` */
    fun hourLabel(hour: Int): String = GooseFormatter.time(minutesAfterMidnight = hour * 60)

    /** `5 Dec` */
    fun dayMonth(date: LocalDate): String = GooseFormatter.axisDate(date)

    /** `Sat 5 Dec` */
    fun weekdayDayMonth(date: LocalDate): String = GooseFormatter.shortDate(date, today())

    /** `Saturday 5 December 2026` */
    fun longDay(date: LocalDate): String = GooseFormatter.longDate(date)

    /** `Sat 5 Dec`, with its year when that is more than six months away. */
    fun dayMonthYear(date: LocalDate): String = GooseFormatter.shortDate(date, today())

    /** `Sat 5 Dec, 14:05` */
    fun dayTime(instant: Instant, zone: ZoneId): String = GooseFormatter.dateTime(instant.epochSecond, zone, today(zone))

    /** `Sat 5 Dec, 14:05` */
    fun weekdayDayTime(instant: Instant, zone: ZoneId): String = dayTime(instant, zone)
}

/** The screen's formatter, rebuilt when the phone's locale changes. */
@Composable
fun rememberGooseDateFormats(): GooseDateFormats {
    val configuration = LocalConfiguration.current
    return remember(configuration) { GooseDateFormats(locale = configuration.locales.get(0) ?: Locale.getDefault()) }
}

internal fun com.noop.data.LocalBiometricHistoryProvenance.formatFallbackTimeLabel(
    dates: GooseDateFormats,
    zone: ZoneId = GooseSessionClocks.current().zone,
): String? = when {
    latestNightEndSec != null && latestNightEndSec > 0L ->
        dates.dayTime(Instant.ofEpochSecond(latestNightEndSec), zone)
    latestDay != null -> dates.dayMonth(latestDay)
    else -> null
}

/** Saves a chart anchor date as its epoch day. */
internal val localDateStateSaver: Saver<MutableState<LocalDate>, Long> = Saver(
    save = { it.value.toEpochDay() },
    restore = { mutableStateOf(LocalDate.ofEpochDay(it)) },
)
