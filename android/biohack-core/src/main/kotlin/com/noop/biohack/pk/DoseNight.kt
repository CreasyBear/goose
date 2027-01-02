package com.noop.biohack.pk

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The one rule for which night a dose belongs to. A night is named by its local wake date:
 * a dose taken before [POST_MIDNIGHT_END_HOUR] belongs to the night it falls in (ending that
 * morning); any later dose belongs to the night that follows it (ending the next morning).
 * Day D's wearable summary holds the night ending on the morning of D, so the wake date is
 * also the summary day, the Sleep/Recovery/RHR/HRV destination day and the "usual" anchor.
 */
object DoseNight {
    const val POST_MIDNIGHT_END_HOUR: Int = 5

    fun isPostMidnightPreSleep(takenAtEpochSec: Long, zone: ZoneId): Boolean =
        Instant.ofEpochSecond(takenAtEpochSec).atZone(zone).hour < POST_MIDNIGHT_END_HOUR

    fun wakeDate(takenAtEpochSec: Long, zone: ZoneId): LocalDate {
        val doseDate = Instant.ofEpochSecond(takenAtEpochSec).atZone(zone).toLocalDate()
        return if (isPostMidnightPreSleep(takenAtEpochSec, zone)) doseDate else doseDate.plusDays(1)
    }

    /** The calendar evening the night starts on (the day before its wake date). */
    fun eveningDate(takenAtEpochSec: Long, zone: ZoneId): LocalDate =
        wakeDate(takenAtEpochSec, zone).minusDays(1)
}

/** The day a dose is of: 04:00 to 04:00 on the dose's own clock (Swift `DoseDueSlots.logicalDay` and `logicalDayWindow`). */
object DoseDay {
    private const val ROLLOVER_HOUR = 4

    fun of(takenAtEpochSec: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochSecond(takenAtEpochSec).atZone(zone).toLocalDateTime().minusHours(ROLLOVER_HOUR.toLong()).toLocalDate()

    fun startSec(day: LocalDate, zone: ZoneId): Long = day.atTime(ROLLOVER_HOUR, 0).atZone(zone).toEpochSecond()
}

/** Where the "sleep onset" instant on a dose's night came from. Only [MEASURED] is a measured onset. */
enum class DoseNightOnsetSource { MEASURED, LOGGED_BEDTIME, PLANNED }
