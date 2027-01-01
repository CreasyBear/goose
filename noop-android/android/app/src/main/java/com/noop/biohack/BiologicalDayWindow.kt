package com.noop.biohack

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToLong

/**
 * The window a day stream is drawn over: local `04:00` on [day] to local `04:00` the next morning.
 *
 * It is the Kotlin reading of Swift's `TodaySnapshot.streamWindowStartEpochSec`/`streamWindowEndEpochSec`. The end is
 * carried, not derived, because a spring-forward day is 23 h long and a fall-back day 25 h. Today used to run
 * midnight to midnight here, which threw Swift's `04:00` answer away and left a `02:15` dose off its own dial (Gate 1
 * P0-5). Every position a screen draws comes from the functions below, so no screen does window arithmetic itself.
 */
internal data class BiologicalDayWindow(
    val day: LocalDate,
    val startEpochSec: Long,
    val endEpochSec: Long,
) {
    init {
        require(endEpochSec > startEpochSec) { "a biological day spans forwards: $day" }
    }

    val spanSec: Long get() = endEpochSec - startEpochSec

    operator fun contains(epochSec: Long): Boolean = epochSec in startEpochSec..endEpochSec

    /** Where [epochSec] sits across the window, held to its edges. */
    fun fractionOf(epochSec: Long): Float =
        ((epochSec - startEpochSec).toDouble() / spanSec.toDouble()).toFloat().coerceIn(0f, 1f)

    /** Where [epochSec] sits in the window, or `-1` (no rule drawn) when it falls outside it. */
    fun fractionOrHidden(epochSec: Long): Float = if (epochSec in this) fractionOf(epochSec) else -1f

    fun epochAt(fraction: Float): Long =
        startEpochSec + (fraction.coerceIn(0f, 1f).toDouble() * spanSec.toDouble()).roundToLong()

    /**
     * The instant a clock reading names inside this day, for a 24 h dial scrubbed to [secondOfDay]: a time before
     * `04:00` is on the next calendar date, because the biological day opened the previous morning.
     */
    fun epochOfClock(secondOfDay: Int, zone: ZoneId): Long {
        val time = LocalTime.ofSecondOfDay(secondOfDay.coerceIn(0, 86_399).toLong())
        return captureInstantSec(day, time, zone).coerceIn(startEpochSec, endEpochSec)
    }

    /**
     * [epochSec], a bedtime that was logged or planned, when it is one of this day: from its local 16:00 through its `04:00` close (a
     * 12:30 AM bed-by included). Else null, and the day has none. The core honours the same ones (Swift's `TodaySnapshot.bedtime`), so
     * no figure of the phone is for a bedtime that the core puts aside.
     */
    fun bedtimeOfDay(epochSec: Long?, zone: ZoneId): Long? =
        epochSec?.takeIf { it in at(day, EVENING_OPENS_HOUR, zone)..endEpochSec }

    /** The bedtime the stream marks: a logged or planned one ([bedtimeOfDay]), else [assumedBedtime]. */
    fun resolveBedtime(plannedEpochSec: Long?, zone: ZoneId): Long = bedtimeOfDay(plannedEpochSec, zone) ?: assumedBedtime(day, zone)

    companion object {
        private const val EVENING_OPENS_HOUR = 16
        private const val DEFAULT_BEDTIME_HOUR = 23

        private fun at(day: LocalDate, hour: Int, zone: ZoneId): Long = day.atTime(LocalTime.of(hour, 0)).atZone(zone).toEpochSecond()

        /**
         * The local 23:00 that a sum is worked out at when nobody logged or planned a bedtime. It is an instant for a sum and no more:
         * it is not stored, not sent as a plan, and decides nothing that is stored.
         */
        fun assumedBedtime(day: LocalDate, zone: ZoneId): Long = at(day, DEFAULT_BEDTIME_HOUR, zone)

        fun of(day: LocalDate, zone: ZoneId): BiologicalDayWindow {
            return BiologicalDayWindow(
                day,
                com.noop.domain.LogicalDay.start(day, zone),
                com.noop.domain.LogicalDay.start(day.plusDays(1), zone),
            )
        }
    }
}
