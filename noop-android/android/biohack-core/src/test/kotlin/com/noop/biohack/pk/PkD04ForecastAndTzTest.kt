package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

class PkD04ForecastAndTzTest {

    @Test
    fun evaluateSuperpositionSeriesThrowsOnUnsortedEpochsIncludingEmptyDoses() {
        assertThrows(IllegalArgumentException::class.java) {
            PkSolver.evaluateSuperpositionSeries(
                resolvedDoses = emptyList(),
                sortedEvalEpochsSec = longArrayOf(2_000L, 1_000L),
            )
        }

        val doseEpoch = 1_760_000_000L
        val dose = PkDoseInput(
            id = "caf_sort",
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = doseEpoch,
        )
        val resolved = PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, dose, longArrayOf())!!

        assertThrows(IllegalArgumentException::class.java) {
            PkSolver.evaluateSuperpositionSeries(
                resolvedDoses = listOf(resolved),
                sortedEvalEpochsSec = longArrayOf(doseEpoch, doseEpoch + 3_600L, doseEpoch + 1_800L),
            )
        }

        val (central, _) = PkSolver.evaluateSuperpositionSeries(
            resolvedDoses = listOf(resolved),
            sortedEvalEpochsSec = longArrayOf(doseEpoch, doseEpoch, doseEpoch + 2_700L),
        )
        assertEquals(3, central.size)
        assertEquals(central[0], central[1], 1e-12)
        assertTrue(central[2] > central[0])
    }

    @Test
    fun evaluateBiometricOverlayUsesDstSafeLocalTzTrapezoidWeightsForNewYorkAndLondon() {
        fun assertDstDayMatchesExactTrapezoid(
            zone: ZoneId,
            day: LocalDate,
            expectedDurationSec: Long,
        ) {
            val dayStart = day.atStartOfDay(zone).toEpochSecond()
            val dayEnd = day.plusDays(1).atStartOfDay(zone).toEpochSecond()
            assertEquals(expectedDurationSec, dayEnd - dayStart)

            val prevDayDoseEpoch = day.minusDays(1).atTime(20, 0).atZone(zone).toEpochSecond()
            val middayDoseEpoch = day.atTime(8, 0).atZone(zone).toEpochSecond()
            val doses = listOf(
                PkDoseInput("d_prev", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(100.0, DoseUnit.MG), prevDayDoseEpoch),
                PkDoseInput("d_cur", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(120.0, DoseUnit.MG), middayDoseEpoch),
            )

            val overlay = PkForecast.evaluateBiometricOverlay(
                compound = PkCompoundCatalog.CAFFEINE,
                confirmedDoses = doses,
                dailyRhrBpm = emptyMap(),
                dailyHrvMs = emptyMap(),
                windowStartDayIso = day.toString(),
                windowEndDayIso = day.toString(),
                zone = zone,
            )
            assertEquals(1, overlay.days.size)
            val point = overlay.days.single()

            val gridList = mutableListOf(dayStart)
            var t = dayStart + 4L * 3_600L
            while (t < dayEnd) {
                gridList.add(t)
                t += 4L * 3_600L
            }
            gridList.add(dayEnd)
            val grid = gridList.toLongArray()
            for (i in 1 until grid.size) {
                assertTrue("Sample timestamps must remain strictly increasing across DST folds", grid[i] > grid[i - 1])
            }

            val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, it, longArrayOf()) }
            val central = PkSolver.evaluateSuperpositionSeries(resolved, grid).first
            var area = 0.0
            for (k in 0 until central.lastIndex) {
                area += 0.5 * (central[k] + central[k + 1]) * (grid[k + 1] - grid[k]).toDouble()
            }
            val expectedMean = area / expectedDurationSec.toDouble()
            assertEquals(expectedMean, point.pkMeanCanonical, 1e-9)

            // Must NOT equal a naive 86,400s denominator on a 23h or 25h DST day.
            val wrongFixedDayMean = area / 86_400.0
            assertTrue(abs(expectedMean - wrongFixedDayMean) > 1e-3)
        }

        val ny = ZoneId.of("America/New_York")
        assertDstDayMatchesExactTrapezoid(ny, LocalDate.of(2026, 3, 8), 82_800L)
        assertDstDayMatchesExactTrapezoid(ny, LocalDate.of(2026, 11, 1), 90_000L)

        val london = ZoneId.of("Europe/London")
        assertDstDayMatchesExactTrapezoid(london, LocalDate.of(2026, 3, 29), 82_800L)
        assertDstDayMatchesExactTrapezoid(london, LocalDate.of(2026, 10, 25), 90_000L)
    }

    @Test
    fun evaluateBiometricOverlayAnchorsFirstDoseAndStepMarkersToLocalTzNotUtc() {
        val london = ZoneId.of("Europe/London")
        // June in BST (+01:00): 23:30 UTC on Jun 14 is 00:30 local on Jun 15.
        val dose1Epoch = Instant.parse("2026-06-14T23:30:00Z").epochSecond
        val dose2Epoch = Instant.parse("2026-06-21T23:30:00Z").epochSecond
        val doses = listOf(
            PkDoseInput("s1", PkCompoundCatalog.SEMAGLUTIDE_SC.id, DoseQuantity(0.25, DoseUnit.MG), dose1Epoch),
            PkDoseInput("s2", PkCompoundCatalog.SEMAGLUTIDE_SC.id, DoseQuantity(0.50, DoseUnit.MG), dose2Epoch),
        )
        val rhr = mapOf(
            "2026-06-14" to 52.0, // Pre-start day in Europe/London (would be on/after start in UTC)
            "2026-06-15" to 56.0,
            "2026-06-22" to 58.0,
        )
        val overlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.SEMAGLUTIDE_SC,
            confirmedDoses = doses,
            dailyRhrBpm = rhr,
            dailyHrvMs = emptyMap(),
            windowStartDayIso = "2026-06-14",
            windowEndDayIso = "2026-06-23",
            zone = london,
        )

        assertEquals(52.0, overlay.preStartBaselineRhrBpm!!, 1e-6)
        assertNull(overlay.days.first { it.dayIso == "2026-06-21" }.titrationStepLabel)
        assertEquals("250 µg → 500 µg", overlay.days.first { it.dayIso == "2026-06-22" }.titrationStepLabel)
    }

    @Test
    fun evaluateBiometricOverlayRejectsUnscheduledAcuteFluctuationsFromAutoStepMarkers() {
        val utc = ZoneOffset.UTC
        val d1 = LocalDate.of(2026, 10, 1)
        val d2 = LocalDate.of(2026, 10, 2)
        val d3 = LocalDate.of(2026, 10, 3)

        // Unscheduled short-half-life acute compound (Caffeine, t1/2=5.5h <= 24h, scheduleId=null): never emits step markers.
        val unscheduledAcuteOverlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.CAFFEINE,
            confirmedDoses = listOf(
                PkDoseInput("c1", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(100.0, DoseUnit.MG), d1.atTime(8, 0).toEpochSecond(utc), scheduleId = null),
                PkDoseInput("c2", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(200.0, DoseUnit.MG), d2.atTime(8, 0).toEpochSecond(utc), scheduleId = null),
                PkDoseInput("c3", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(50.0, DoseUnit.MG), d3.atTime(8, 0).toEpochSecond(utc), scheduleId = null),
            ),
            dailyRhrBpm = emptyMap(),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = d1.toString(),
            windowEndDayIso = d3.toString(),
            zone = utc,
        )
        assertTrue(
            "Unscheduled acute fluctuations must never populate titrationStepLabel",
            unscheduledAcuteOverlay.days.all { it.titrationStepLabel == null },
        )

        // Scheduled doses emit automatic step-up labels cleanly.
        val scheduledOverlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.CAFFEINE,
            confirmedDoses = listOf(
                PkDoseInput("cs1", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(100.0, DoseUnit.MG), d1.atTime(8, 0).toEpochSecond(utc), scheduleId = "sched_caf"),
                PkDoseInput("cs2", PkCompoundCatalog.CAFFEINE.id, DoseQuantity(200.0, DoseUnit.MG), d2.atTime(8, 0).toEpochSecond(utc), scheduleId = "sched_caf"),
            ),
            dailyRhrBpm = emptyMap(),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = d1.toString(),
            windowEndDayIso = d2.toString(),
            zone = utc,
        )
        assertEquals("100 mg → 200 mg", scheduledOverlay.days.first { it.dayIso == d2.toString() }.titrationStepLabel)
    }

    @Test
    fun westwardTimezoneShiftUsesCaptureOffsetForOverlayStepAndDoseDayAttribution() {
        val utc = ZoneOffset.UTC
        val deviceWestwardMinus8 = ZoneOffset.ofHours(-8)
        val d1 = LocalDate.of(2026, 10, 10)
        val d2 = LocalDate.of(2026, 10, 17)

        // Doses taken at 06:00 AM in capture zone UTC+0 (`22:00` previous evening in UTC-8 device zone).
        val ev1 = com.noop.biohack.DoseEvent(
            id = "tz_w1",
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            compoundName = PkCompoundCatalog.SEMAGLUTIDE_SC.name,
            doseMg = 0.25,
            takenAtEpochSec = d1.atTime(6, 0).toEpochSecond(utc),
            halfLifeHours = 165.0,
            doseAmount = 0.25,
            doseUnit = DoseUnit.MG,
            utcOffsetSeconds = 0,
        ).toPkDoseInput()
        val ev2 = com.noop.biohack.DoseEvent(
            id = "tz_w2",
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            compoundName = PkCompoundCatalog.SEMAGLUTIDE_SC.name,
            doseMg = 0.50,
            takenAtEpochSec = d2.atTime(6, 0).toEpochSecond(utc),
            halfLifeHours = 165.0,
            doseAmount = 0.50,
            doseUnit = DoseUnit.MG,
            utcOffsetSeconds = 0,
        ).toPkDoseInput()

        assertEquals(0, ev1.utcOffsetSeconds)
        assertEquals(utc, ev1.captureZoneOr(deviceWestwardMinus8))

        val overlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.SEMAGLUTIDE_SC,
            confirmedDoses = listOf(ev1, ev2),
            dailyRhrBpm = mapOf(d1.minusDays(1).toString() to 58.0, d2.toString() to 61.0),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = d1.minusDays(2).toString(),
            windowEndDayIso = d2.toString(),
            zone = deviceWestwardMinus8,
        )

        // Step-up marker & firstDoseDay pre-start attribution stay anchored on capture local day (UTC+0), not shifted to UTC-8 previous day.
        assertNull(overlay.days.first { it.dayIso == d2.minusDays(1).toString() }.titrationStepLabel)
        assertEquals("250 µg → 500 µg", overlay.days.first { it.dayIso == d2.toString() }.titrationStepLabel)
        assertEquals(58.0, overlay.preStartBaselineRhrBpm!!, 1e-6)
        assertEquals(0.0, overlay.days.first { it.dayIso == d1.minusDays(2).toString() }.pkPeakCanonical, 1e-6)
    }
}
