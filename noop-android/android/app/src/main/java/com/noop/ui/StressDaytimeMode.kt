package com.noop.ui

import java.time.LocalDate
import java.time.ZoneId

internal typealias StressLocalDayWindow = com.noop.domain.StressLocalDayWindow

internal fun stressLocalDayWindow(day: LocalDate, zone: ZoneId): StressLocalDayWindow =
    com.noop.domain.stressLocalDayWindow(day, zone)

internal fun stressLocalDayWindowContaining(epochSecond: Long, zone: ZoneId): StressLocalDayWindow =
    com.noop.domain.stressLocalDayWindowContaining(epochSecond, zone)
