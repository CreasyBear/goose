package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SailingTelemetryEngineTest {

    @Test
    fun syntheticThreeHourSailingSessionDetectsBaseTackBurstsAndTwelvePercentCardiacDrift() {
        val startSec = 1_730_000_000L
        val durationSec = 10_800 // 3 full hours at 1 Hz
        val maxHr = 195 // Z1-Z2 is 97.5..136.5 bpm; Z4-Z5 burst threshold >= 156 bpm

        // 6 distinct 35-second anaerobic tack/gybe bursts across the 3-hour session
        val burstStarts = listOf(1200, 2600, 4400, 6100, 7900, 9500)

        val samples = (0 until durationSec).map { sec ->
            val inBurst = burstStarts.any { b -> sec in b until (b + 35) }
            val bpm = if (inBurst) {
                val peakBoost = if (burstStarts.any { sec == it + 18 }) 178.0 else 168.0
                peakBoost
            } else {
                // Hour 1 mean = 120.0 bpm, Hour 2 = 127.2 bpm, Hour 3 = 134.4 bpm (+12.0% drift)
                when {
                    sec < 3600 -> 120.0
                    sec < 7200 -> 127.2
                    else -> 134.4
                }
            }
            HrRrSample(timestampSec = startSec + sec, bpm = bpm, rrMs = 60_000.0 / bpm)
        }

        val gpxXml = """
            <gpx version="1.1">
              <trk><trkseg>
                <trkpt lat="37.8000" lon="-122.4500"><time>2026-10-25T10:00:00Z</time><speed>3.5</speed></trkpt>
                <trkpt lat="37.8200" lon="-122.4500"><time>2026-10-25T11:00:00Z</time><speed>4.2</speed></trkpt>
                <trkpt lat="37.8400" lon="-122.4200"><time>2026-10-25T12:00:00Z</time><speed>5.1</speed></trkpt>
                <trkpt lat="37.8100" lon="-122.4400"><time>2026-10-25T13:00:00Z</time><speed>4.0</speed></trkpt>
              </trkseg></trk>
            </gpx>
        """.trimIndent()
        val gpx = SailingTelemetryEngine.parseGpxTrack(gpxXml)
        assertEquals(4, gpx.size)

        val priorLoads = List(27) { 180.0 }
        val report = SailingTelemetryEngine.analyze(
            sessionId = "sail_synth_3h",
            title = "Synthetic 3h Bay Regatta",
            hrSamples = samples,
            gpxPoints = gpx,
            maxHr = maxHr,
            ambientTempC = 26.0,
            sodiumMgPerLiter = 950.0,
            priorDailyLoads = priorLoads,
        )

        assertEquals(10_799L, report.durationSec)
        assertEquals(6, report.tackBurstCount)
        assertNotNull(report.peakBurstHr)
        assertEquals(178.0, report.peakBurstHr!!, 0.1)

        // Z1-Z2 isometric base dominates the 3h session (~98% non-burst)
        assertTrue("Expected Z1-Z2 isometric base > 90%, got ${report.isometricZ1Z2BasePct}", report.isometricZ1Z2BasePct > 90.0)

        // Exact +12% cardiac drift (120.0 -> 134.4 bpm)
        assertEquals(120.0, report.firstWindowBaselineHr, 0.2)
        assertEquals(134.4, report.finalWindowBaselineHr, 0.2)
        assertEquals(12.0, report.cardiacDriftPct, 0.3)
        assertEquals(CardiacDriftSeverity.HIGH, report.driftSeverity)

        // Hydration & electrolyte debt estimates
        assertTrue(report.estimatedFluidLossLiters in 1.5..5.0)
        assertTrue(report.estimatedSodiumLossMg in 1500.0..5000.0)

        // GPX distance & speed parsed
        assertNotNull(report.distanceNm)
        assertTrue(report.distanceNm!! > 3.0)
        assertNotNull(report.maxSpeedKnots)
        assertTrue(report.maxSpeedKnots!! > 9.0)

        // ACWR computed from 7d acute vs 28d chronic
        assertNotNull(report.acwr)
        assertTrue(report.acwr!! in 0.8..1.3)
        assertEquals(AcwrBand.SWEET_SPOT, report.acwrBand)
    }
}
