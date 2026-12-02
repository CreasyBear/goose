package com.noop.ui

import com.noop.analytics.Baselines
import com.noop.analytics.VitalBands
import com.noop.data.DailyMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class HealthVitalsLogicTest {

    @Test
    fun favorableHighHrvAndLowRhrNeverCountAsAdverseOutOfRange() {
        val hrvHist: List<Double?> = List(30) { 65.0 }
        val rhrHist: List<Double?> = List(30) { 54.0 }
        val hrvState = Baselines.foldHistory(hrvHist, Baselines.hrvCfg)
        val rhrState = Baselines.foldHistory(rhrHist, Baselines.restingHRCfg)
        assertTrue(hrvState.trusted)
        assertTrue(rhrState.trusted)

        // +2.4σ HRV and -2.4σ RHR -> FAVORABLE, outOfRangeCount == 0
        val hrvPlus24 = hrvState.baseline + 2.4 * 1.253 * hrvState.spread
        val rhrMinus24 = rhrState.baseline - 2.4 * 1.253 * rhrState.spread

        val hrvDir = classifyVitalDirection(
            VitalMetricKind.HRV, hrvPlus24, hrvHist, 40.0..120.0, Baselines.hrvCfg,
        )
        val rhrDir = classifyVitalDirection(
            VitalMetricKind.RHR, rhrMinus24, rhrHist, 40.0..60.0, Baselines.restingHRCfg,
        )
        assertEquals(VitalDirection.FAVORABLE, hrvDir)
        assertEquals(VitalDirection.FAVORABLE, rhrDir)
        assertEquals(0, countAdverseVitals(listOf(hrvDir, rhrDir)))

        // -2.4σ HRV -> ADVERSE, outOfRangeCount == 1
        val hrvMinus24 = hrvState.baseline - 2.4 * 1.253 * hrvState.spread
        val adverseHrv = classifyVitalDirection(
            VitalMetricKind.HRV, hrvMinus24, hrvHist, 40.0..120.0, Baselines.hrvCfg,
        )
        assertEquals(VitalDirection.ADVERSE, adverseHrv)
        assertEquals(1, countAdverseVitals(listOf(adverseHrv, rhrDir)))
    }

    @Test
    fun adverseRhrRespAndTwoSidedSkinTempMapToAdverse() {
        assertEquals(VitalDirection.ADVERSE, classifyVitalDirectionFromZ(VitalMetricKind.RHR, +2.4))
        assertEquals(VitalDirection.FAVORABLE, classifyVitalDirectionFromZ(VitalMetricKind.RHR, -2.4))
        assertEquals(VitalDirection.ADVERSE, classifyVitalDirectionFromZ(VitalMetricKind.RESP, +2.4))
        assertEquals(VitalDirection.IN_RANGE, classifyVitalDirectionFromZ(VitalMetricKind.RESP, -2.4))
        assertEquals(VitalDirection.ADVERSE, classifyVitalDirectionFromZ(VitalMetricKind.SKIN_TEMP, +2.4))
        assertEquals(VitalDirection.ADVERSE, classifyVitalDirectionFromZ(VitalMetricKind.SKIN_TEMP, -2.4))
        assertEquals(VitalDirection.IN_RANGE, classifyVitalDirectionFromZ(VitalMetricKind.SKIN_TEMP, +1.5))
    }

    @Test
    fun unverifiedSpo2CandidateIsNeverBandedIntoClinicalOutOfRange() {
        // Calibrated SpO2 == null, candidate == 91.0% -> must NOT become OUT_OF_RANGE / ADVERSE
        val band = spo2BandForDisplay(calibratedSpo2Pct = null)
        assertEquals(VitalBands.Band.NO_DATA, band.band)
        val dir = classifyVitalDirection(
            kind = VitalMetricKind.SPO2,
            value = 91.0,
            history = emptyList(),
            populationRange = 95.0..100.0,
            cfg = null,
            isEstimate = true,
        )
        assertEquals(VitalDirection.NO_DATA, dir)
        assertEquals(0, countAdverseVitals(listOf(dir)))

        // Calibrated SpO2 == 92.0% -> clinical ADVERSE
        val calBand = spo2BandForDisplay(calibratedSpo2Pct = 92.0)
        assertEquals(VitalBands.Band.OUT_OF_RANGE, calBand.band)
        val calDir = classifyVitalDirection(
            kind = VitalMetricKind.SPO2,
            value = 92.0,
            history = emptyList(),
            populationRange = 95.0..100.0,
            cfg = null,
            isEstimate = false,
        )
        assertEquals(VitalDirection.ADVERSE, calDir)
    }

    @Test
    fun calendarAlignedSeriesPadsBothInteriorAndTrailingWearGaps() {
        val start = LocalDate.of(2026, 1, 1)
        val days = buildList {
            for (i in 0 until 20) {
                add(DailyMetric(deviceId = "my-whoop", day = start.plusDays(i.toLong()).toString(), avgHrv = 65.0))
            }
        }
        // Querying 25 days after the last night (day 45): trailing 25-day wear gap MUST be padded with nulls
        val targetDay = start.plusDays(45).toString()
        val series = calendarAlignedVitalSeries(days, targetDay) { it.avgHrv }
        assertEquals(45, series.size)
        assertEquals(20, series.count { it != null })
        assertEquals(25, series.count { it == null })
        // Because the 25-day trailing wear gap is preserved, Baselines marks it stale (not trusted!)
        val state = Baselines.foldHistory(series, Baselines.hrvCfg)
        assertFalse("Trailing 25-day wear gap must prevent stale baseline trust", state.trusted)
    }

    @Test
    fun hrvVitalBandsFoldInLogDomainWithRejectHardOutliersFalseAndDisplayInMs() {
        // 1. Verify log-domain HRV config constants match SwiftCore Baselines.hrvLnCfg
        assertEquals(2.079, Baselines.hrvLnCfg.minVal, 1e-6)
        assertEquals(5.521, Baselines.hrvLnCfg.maxVal, 1e-6)
        assertEquals(0.08, Baselines.hrvLnCfg.floorSpread, 1e-6)

        // 2. Geometric mean back-transform (exp(mu_ln)): alternating 40 ms & 90 ms -> ~60 ms (not linear 65 ms)
        val alternating = List(30) { idx -> if (idx % 2 == 0) 40.0 else 90.0 }
        val centerMs = VitalBands.hrvBaselineCenterMs(alternating)!!
        assertTrue("exp(mu_ln) center ($centerMs) must reflect geometric mean (~60 ms), below linear 65 ms", centerMs in 57.0..63.0)

        // 3. Log-domain directional banding (+2.4σ -> FAVORABLE, -2.4σ -> ADVERSE)
        val steadyHist: List<Double?> = List(25) { 65.0 }
        val lnState = Baselines.foldHistory(steadyHist.map { it?.let(Baselines::hrvLn) }, Baselines.hrvLnCfg, rejectHardOutliers = false)
        assertTrue(lnState.trusted)
        val highHrvMs = Baselines.hrvMsFromLn(lnState.baseline + 2.4 * 1.253 * lnState.spread)
        val lowHrvMs = Baselines.hrvMsFromLn(lnState.baseline - 2.4 * 1.253 * lnState.spread)

        assertEquals(
            VitalDirection.FAVORABLE,
            classifyVitalDirection(VitalMetricKind.HRV, highHrvMs, steadyHist, 40.0..120.0, Baselines.hrvLnCfg),
        )
        assertEquals(
            VitalDirection.ADVERSE,
            classifyVitalDirection(VitalMetricKind.HRV, lowHrvMs, steadyHist, 40.0..120.0, Baselines.hrvLnCfg),
        )
        assertEquals(
            VitalBands.Band.OUT_OF_RANGE,
            VitalBands.band(lowHrvMs, steadyHist, 40.0..120.0, Baselines.hrvLnCfg, logTransform = true).band,
        )

        // 4. rejectHardOutliers = false: a sustained step shift > 5× floorSpread MUST adapt instead of being frozen out
        val shiftedHistory: List<Double?> = List(20) { 60.0 } + List(20) { 120.0 }
        val lnRejectOff = Baselines.foldHistory(
            shiftedHistory.map { it?.let(Baselines::hrvLn) },
            Baselines.hrvLnCfg,
            rejectHardOutliers = false,
        )
        val lnRejectOn = Baselines.foldHistory(
            shiftedHistory.map { it?.let(Baselines::hrvLn) },
            Baselines.hrvLnCfg,
            rejectHardOutliers = true,
        )
        assertEquals(40, lnRejectOff.nValid)
        assertTrue("rejectHardOutliers=true drops the sustained shift", lnRejectOn.nValid < 40)
        // Because VitalBands uses rejectHardOutliers=false for hrvLnCfg, 120 ms after 20 nights at 120 ms is IN_RANGE!
        val bandAfterShift = VitalBands.band(120.0, shiftedHistory, 40.0..120.0, Baselines.hrvLnCfg, logTransform = true)
        assertEquals(VitalBands.Basis.PERSONAL, bandAfterShift.basis)
        assertEquals(VitalBands.Band.IN_RANGE, bandAfterShift.band)
        assertEquals(40, bandAfterShift.nights)
    }
}
