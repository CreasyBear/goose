package com.noop.analytics

import com.noop.data.HrSample
import com.noop.data.RespSample
import com.noop.data.RrInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs

/**
 * A strap that MEASURES its own respiratory rate (the Oura ring's 0x6A `breath`) supplies the night's
 * `respRateBpm` instead of NOOP's RSA-from-R-R estimate — and the personal baseline that value feeds is
 * scoped to the current device era, so a strap switch is not read as physiology. Swift twin:
 * `VendorRespRateTests`.
 */
class VendorRespRateTest {
    private val profile = UserProfile(weightKg = 75.0, heightCm = 178.0, age = 30.0, sex = "male")
    private val ring = "oura-2H3B2405003655"
    private val day = "2026-08-14"
    private val dayStart = LocalDate.parse("2026-08-14").atStartOfDay(ZoneOffset.UTC).toEpochSecond()

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun respBaselineFoldsTheCurrentDeviceEraOnly() {
        val cfg = Baselines.metricCfg["resp"]!!
        val dayKeys = ArrayList<String>()
        val values = ArrayList<Double?>()
        val sources = ArrayList<Pair<String, String>>()
        for (i in 0 until 30) {
            val d = "2026-07-%02d".format(i + 1)
            val isRing = i >= 20
            dayKeys.add(d)
            values.add(if (isRing) 14.6 else 16.1)
            sources.add(d to if (isRing) ring else "my-whoop")
        }
        val epoch = Baselines.deviceEraEpoch(sources)
        assertTrue("a brand switch must open a new era", epoch > 0.0)

        val scoped = Baselines.History.dated(values, dayKeys, epoch).fold(cfg)
        val pooled = Baselines.History.dated(values, dayKeys, 0.0).fold(cfg)
        assertEquals("the era-scoped baseline sits on the ring's own nights", 14.6, scoped.baseline, 0.05)
        assertTrue(
            "the pooled baseline is dragged up by the previous strap — the defect",
            pooled.baseline > scoped.baseline + 0.2,
        )
        assertTrue(abs(Baselines.deviation(14.6, scoped).z) < 1.0)
        assertTrue(abs(Baselines.deviation(14.6, pooled).z) > 1.0)
    }

    /** A single-brand history is untouched: every WHOOP-origin id buckets to one brand. */
    @Test
    fun aSingleBrandHistoryIsUnscoped() {
        val days = (1..30).map {
            "2026-07-%02d".format(it) to if (it % 2 == 0) "my-whoop" else "my-whoop-noop"
        }
        assertEquals(0.0, Baselines.deviceEraEpoch(days), 0.0)
    }
}
