package com.noop.analytics

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** The night or the morning that a time picked as a clock time belongs to. Whether the times can be stored is the core's. */
object SleepEditWindow {
    /** The latest moment before [wakeTs] that reads [minuteOfDay] on the clock: a bedtime picked as a time only. */
    fun bedBefore(wakeTs: Long, minuteOfDay: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
        val wake = Instant.ofEpochSecond(wakeTs).atZone(zone)
        val bed = wake.with(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
        return (if (bed.toEpochSecond() >= wakeTs) bed.minusDays(1) else bed).toEpochSecond()
    }

    /** The first moment after [bedTs] that reads [minuteOfDay] on the clock: a wake time picked as a time only. */
    fun wakeAfter(bedTs: Long, minuteOfDay: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
        val bed = Instant.ofEpochSecond(bedTs).atZone(zone)
        val wake = bed.with(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
        return (if (wake.toEpochSecond() <= bedTs) wake.plusDays(1) else wake).toEpochSecond()
    }
}
