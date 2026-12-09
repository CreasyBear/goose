package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class DoseNightTest {
    private val perth = ZoneId.of("Australia/Perth")
    private fun at(iso: String, zone: ZoneId = perth) = LocalDateTime.parse(iso).atZone(zone).toEpochSecond()

    @Test
    fun sunday0200BelongsToTheNightEndingSunday() {
        assertEquals(LocalDate.of(2026, 11, 29), DoseNight.wakeDate(at("2026-11-29T02:00"), perth))
        assertEquals(LocalDate.of(2026, 11, 28), DoseNight.eveningDate(at("2026-11-29T02:00"), perth))
    }

    @Test
    fun eveningAndDaytimeDosesBelongToTheFollowingNight() {
        assertEquals(LocalDate.of(2026, 11, 29), DoseNight.wakeDate(at("2026-11-28T23:00"), perth))
        assertEquals(LocalDate.of(2026, 11, 30), DoseNight.wakeDate(at("2026-11-29T10:00"), perth))
        assertEquals(LocalDate.of(2026, 11, 30), DoseNight.wakeDate(at("2026-11-29T05:00"), perth))
        assertEquals(LocalDate.of(2026, 11, 29), DoseNight.wakeDate(at("2026-11-29T04:59"), perth))
    }

    @Test
    fun movingADoseAcrossMidnightKeepsTheSameNight() {
        val before = DoseNight.wakeDate(at("2026-12-06T23:55"), perth)
        val after = DoseNight.wakeDate(at("2026-12-07T00:05"), perth)
        assertEquals(LocalDate.of(2026, 12, 7), before)
        assertEquals(before, after)
    }

    @Test
    fun theSavedZoneDecidesTheNightNotTheHost() {
        val berlin = ZoneId.of("Europe/Berlin")
        val dose = at("2026-10-25T10:00", berlin)
        assertEquals(LocalDate.of(2026, 10, 26), DoseNight.wakeDate(dose, berlin))
        // The same instant read on a Los Angeles host is 01:00 on the 25th: a different night.
        assertEquals(LocalDate.of(2026, 10, 25), DoseNight.wakeDate(dose, ZoneId.of("America/Los_Angeles")))
    }
}
