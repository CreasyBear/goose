package com.noop.data

import com.noop.core.CoreRead
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal fun CoreRead.Night.wakeDate(zone: ZoneId): LocalDate =
    if (dayIso.isNotBlank()) LocalDate.parse(dayIso) else Instant.ofEpochSecond(endTs).atZone(zone).toLocalDate()

internal fun readWakeDateNights(
    day: LocalDate,
    zone: ZoneId,
    read: (fromSec: Long, toSec: Long) -> List<CoreRead.Night> = CoreRead::nights,
): List<CoreRead.Night> =
    read(day.minusDays(1).atStartOfDay(zone).toEpochSecond(),
        day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1).filter { it.wakeDate(zone) == day }

/** The night a route opened: exact times first, then the one overlapping them (an edit moves times); never another night. */
internal fun List<CoreRead.Night>.routeNight(interval: com.noop.domain.EpochWindow?): CoreRead.Night? =
    if (interval == null) maxByOrNull { it.endTs - it.startTs } else
        firstOrNull { it.startTs == interval.startS && it.endTs == interval.endS }
            ?: firstOrNull { it.startTs < interval.endS && it.endTs > interval.startS }
