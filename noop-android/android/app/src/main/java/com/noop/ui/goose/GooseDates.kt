package com.noop.ui.goose

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The one date and time formatter. Clock times follow the phone's 12 / 24 hour setting; the order of day and month
 * follows the phone's locale. Every screen formats through this (obtain it with [rememberGooseDateFormats]) so a
 * person reads one clock all day and the substance day lines up with the sleep it overlays.
 *
 * Pure: the 12 / 24 hour choice and the locale are inputs, so the same inputs always give the same text.
 */
class GooseDateFormats(
    val is24Hour: Boolean,
    val locale: Locale = Locale.getDefault(),
) {
    private val clock12: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm\u00A0a", locale)
    private val clock24: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", locale)

    private val monthFirst: Boolean = run {
        val pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            FormatStyle.MEDIUM, null, IsoChronology.INSTANCE, locale,
        )
        val m = pattern.indexOf('M')
        val d = pattern.indexOf('d')
        // Default to US month-first ("MMM d" / "EEE, MMM d") unless the locale explicitly places day before month.
        m < 0 || d < 0 || m < d
    }

    private fun pattern(dayFirst: String, monthFirst: String): DateTimeFormatter =
        DateTimeFormatter.ofPattern(if (this.monthFirst) monthFirst else dayFirst, locale)

    private val dayMonthFmt = pattern("d MMM", "MMM d")
    private val weekdayDayMonthFmt = pattern("EEE d MMM", "EEE, MMM d")
    private val longDayFmt = pattern("EEEE d MMMM", "EEEE, MMMM d")
    private val dayMonthYearFmt = pattern("d MMM yyyy", "MMM d, yyyy")

    /** "14:05" or "2:05 PM". */
    fun time(time: LocalTime): String = (if (is24Hour) clock24 else clock12).format(time)

    fun time(instant: Instant, zone: ZoneId): String = time(instant.atZone(zone).toLocalTime())

    fun time(epochSeconds: Long, zone: ZoneId): String = time(Instant.ofEpochSecond(epochSeconds), zone)

    /** "23:08 – 06:38" or "11:08 PM – 6:38 AM". */
    fun timeRange(start: LocalTime, end: LocalTime): String = "${time(start)} – ${time(end)}"

    fun timeRange(start: Instant, end: Instant, zone: ZoneId): String =
        "${time(start, zone)} – ${time(end, zone)}"

    /** An axis tick for a whole hour: "14" or "2p" (12 h marks 12 as noon "12p" and midnight "12a"). */
    fun hourTick(hour: Int): String {
        val h = ((hour % 24) + 24) % 24
        if (is24Hour) return "%02d".format(Locale.US, h)
        val twelve = if (h % 12 == 0) 12 else h % 12
        return "$twelve${if (h < 12) "a" else "p"}"
    }

    /** A whole-hour axis label: "06:00" / "12:00" / "18:00" / "23:00" in 24h, or "6 AM" / "12 PM" / "6 PM" / "11 PM" in 12h. */
    fun hourLabel(hour: Int): String {
        val h = ((hour % 24) + 24) % 24
        if (is24Hour) return "%02d:00".format(Locale.US, h)
        val twelve = if (h % 12 == 0) 12 else h % 12
        return "$twelve ${if (h < 12) "AM" else "PM"}"
    }

    /** "5 Dec" or "Dec 5". */
    fun dayMonth(date: LocalDate): String = dayMonthFmt.format(date)

    /** "5 Dec – 12 Dec" or "Dec 5 – Dec 12". */
    fun dateRange(start: LocalDate, end: LocalDate): String = "${dayMonth(start)} – ${dayMonth(end)}"

    /** "Sat 5 Dec" or "Sat, Dec 5". */
    fun weekdayDayMonth(date: LocalDate): String = weekdayDayMonthFmt.format(date)

    /** "Saturday 5 December" or "Saturday, December 5". */
    fun longDay(date: LocalDate): String = longDayFmt.format(date)

    /** "5 Dec 2026" or "Dec 5, 2026". */
    fun dayMonthYear(date: LocalDate): String = dayMonthYearFmt.format(date)

    /** "5 Dec · 14:05" or "Dec 5 · 2:05 PM". */
    fun dayTime(instant: Instant, zone: ZoneId): String {
        val local = instant.atZone(zone)
        return "${dayMonth(local.toLocalDate())} · ${time(local.toLocalTime())}"
    }

    /** "Sat 5 Dec · 14:05" or "Sat, Dec 5 · 2:05 PM". */
    fun weekdayDayTime(instant: Instant, zone: ZoneId): String {
        val local = instant.atZone(zone)
        return "${weekdayDayMonth(local.toLocalDate())} · ${time(local.toLocalTime())}"
    }
}

/**
 * The phone's formatter, rebuilt when the system 12 / 24 hour setting or locale changes (a configuration change).
 */
@Composable
fun rememberGooseDateFormats(): GooseDateFormats {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(configuration) {
        GooseDateFormats(
            is24Hour = DateFormat.is24HourFormat(context),
            locale = configuration.locales.get(0) ?: Locale.getDefault(),
        )
    }
}
