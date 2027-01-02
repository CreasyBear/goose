package com.noop.corebridge

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The route day stays fixed through a clock change. Each step advances one elapsed hour. */
public data class RRHourQuery(
    val day: LocalDate,
    val zone: ZoneId,
    val anchorEpochSec: Long,
    val hourOffset: Int,
)

public data class RRHourRead(
    val day: LocalDate,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val clockLabel: String,
)

public object TimelineAdapter {
    public fun rrHour(request: RRHourQuery): RRHourRead {
        val start = Instant.ofEpochSecond(request.anchorEpochSec)
            .plusSeconds(request.hourOffset * 3_600L).atZone(request.zone)
        val end = start.plusHours(1)
        val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        val first = if (start.offset == end.offset) clock.format(start) else clock.format(start) + " " + start.offset
        val last = if (start.offset == end.offset) clock.format(end) else clock.format(end) + " " + end.offset
        return RRHourRead(request.day, start.toEpochSecond(), end.toEpochSecond(), "$first – $last")
    }
}
