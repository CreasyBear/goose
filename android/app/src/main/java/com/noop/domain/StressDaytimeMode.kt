package com.noop.domain

import com.noop.biohack.BiologicalDayWindow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The bounds of one day, from 04:00 to 04:00, in a specific device time zone. The core scores the same hours (`GooseDay`). */
internal data class StressLocalDayWindow(
    val day: LocalDate,
    val fromEpochSecond: Long,
    val toEpochSecondInclusive: Long,
    val offsetSeconds: Int,
) {
    val durationSeconds: Long get() = toEpochSecondInclusive - fromEpochSecond + 1L
}

internal fun stressLocalDayWindow(day: LocalDate, zone: ZoneId): StressLocalDayWindow {
    val window = BiologicalDayWindow.of(day, zone)
    return StressLocalDayWindow(
        day = day,
        fromEpochSecond = window.startEpochSec,
        toEpochSecondInclusive = window.endEpochSec - 1L,
        offsetSeconds = zone.rules.getOffset(Instant.ofEpochSecond(window.startEpochSec)).totalSeconds,
    )
}

internal fun stressLocalDayWindowContaining(epochSecond: Long, zone: ZoneId): StressLocalDayWindow =
    stressLocalDayWindow(LogicalDay.of(Instant.ofEpochSecond(epochSecond), zone), zone)
