package com.noop.analytics

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * What the Sleep edit sheet needs to decide, in one place: the plain sentence for a window it will not save, the two
 * clock-time picks mapped onto the night they edit, and which stored rows a night is made of. Pure.
 */
object SleepEditWindow {
    const val MIN_NIGHT_SEC: Long = 300L

    /** One plain sentence saying why [start]..[end] cannot be saved, or null when it can. Checked by the sheet before Save. */
    fun refusal(start: Long, end: Long, nowTs: Long, slackSec: Long = 300L): String? = when {
        end <= start -> "Wake time has to be after bedtime."
        end - start < MIN_NIGHT_SEC -> "A night has to be at least 5 minutes long."
        end - start > SleepEditGuard.MAX_EDIT_WINDOW_SEC -> "A night can be at most 24 hours long."
        end > nowTs + slackSec -> "Wake time can't be in the future."
        else -> null
    }

    /** The same for a nap: one plain sentence for a window the Add Nap sheet will not save, or null. */
    fun napRefusal(start: Long, end: Long, nowTs: Long, slackSec: Long = 300L): String? = when {
        end - start < 600L -> "A nap has to be at least 10 minutes long."
        end - start > 6L * 3600L -> "A nap can be at most 6 hours long."
        end > nowTs + slackSec -> "A nap can't end in the future."
        else -> null
    }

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
