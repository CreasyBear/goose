package com.noop.analytics

import com.noop.data.DailyMetric
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Kotlin counterpart of
 * Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RD1LogDomainTests.swift (Wave 0 · RD1, PR #456).
 *
 * Readiness scores HRV in ln(RMSSD) to limit the influence of the long upper tail. The baseline
 * shown in milliseconds is the exponential of the recency-weighted, Winsorized log center.
 */
class RD1LogDomainTest {

    private fun d(i: Int, hrv: Double?, rhr: Int?): DailyMetric = DailyMetric(
        deviceId = "test",
        day = "2024-03-%02d".format(i),
        restingHr = rhr,
        avgHrv = hrv,
        strain = 10.0,
    )

    @Test
    fun hrvBaselineIsGeometricNotArithmetic() {
        // 20 nights at 42 ms + 8 big-recovery nights at 85 ms: arithmetic mean ≈ 54, geometric ≈ 51.
        val days = mutableListOf<DailyMetric>()
        for (i in 1..20) days.add(d(i, hrv = 42.0, rhr = if (i % 2 == 0) 53 else 51))
        for (i in 21..28) days.add(d(i, hrv = 85.0, rhr = if (i % 2 == 0) 53 else 51))
        days.add(d(29, hrv = 50.0, rhr = 52))   // today: a typical night

        val hrv = ReadinessEngine.evaluate(days).signals.first { it.key == "hrv" }
        // After 20 identical nights the log center is ln(42) and its spread is at the 0.08 floor.
        // Eight 85 ms nights, with the center steps Winsorized and spread innovations capped at
        // three robust sigmas, lift that center to 47.719 ms when converted back from ln(ms).
        val evidence = hrv.evidence as ReadinessEngine.Evidence.MetricVsBaseline
        assertEquals(50.0, evidence.value, 0.0)
        assertEquals(47.719, evidence.baseline, 0.001)
        assertEquals(ReadinessEngine.MetricUnit.MS, evidence.unit)
        assertEquals(ReadinessEngine.Flag.NEUTRAL, hrv.flag)
    }
}
