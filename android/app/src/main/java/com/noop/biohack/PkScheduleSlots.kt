package com.noop.biohack

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The name of a day's slot and the instant a day is asked about. Which slot, step or cycle day a schedule is in is the
 * core's to say (`biohack.dueGroups`, read by [com.noop.data.DueReads]; `biohack.daySlots`); nothing here works it out.
 */
internal object PkScheduleSlots {
    fun dailyScheduleSlotKey(scheduleId: String, dayIso: String): String =
        "sched:$scheduleId:$dayIso"

    /**
     * The instant a day is asked about:
     * - On the present logical day (`day == logicalDay(now)`), uses the real current instant [nowEpochSec].
     * - On historical or future dates, reserves local noon (`12:00`) of [day] in [zone].
     */
    fun defaultScheduleReferenceEpochSec(
        day: LocalDate,
        zone: ZoneId,
        nowEpochSec: Long,
    ): Long {
        val todayLogical = com.noop.domain.LogicalDay.of(Instant.ofEpochSecond(nowEpochSec), zone)
        return if (day == todayLogical) nowEpochSec else day.atTime(12, 0).atZone(zone).toEpochSecond()
    }
}
