package com.noop.analytics

import com.noop.data.BatteryProvenance
import com.noop.data.BatterySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryModeSlopeTest {

    private val ratedMg = BatteryEstimator.ratedLifeHoursWhoop5 // 288.0 h

    @Test
    fun twoModeSyntheticSeriesMatchBatteryEstimatorVerbatim() {
        // Series A (LIVE_STREAMING): 80% -> 72% over 4h = exact 2.0 pp/h
        val livePairs = listOf(
            0L to 80.0,
            3_600L to 78.0,
            7_200L to 76.0,
            10_800L to 74.0,
            14_400L to 72.0,
        )
        // Series B (PASSIVE_BANKING): 72% -> 66% over 6h = exact 1.0 pp/h
        val passivePairs = listOf(
            18_000L to 72.0,
            25_200L to 70.0,
            32_400L to 68.0,
            39_600L to 66.0,
        )

        val combined = livePairs.map { ModeSoc(it.first, it.second, AcquisitionMode.LIVE_STREAMING) } +
            passivePairs.map { ModeSoc(it.first, it.second, AcquisitionMode.PASSIVE_BANKING) }

        val byMode = BatteryModeSlope.perMode(combined, ratedMg)
        assertEquals(setOf(AcquisitionMode.LIVE_STREAMING, AcquisitionMode.PASSIVE_BANKING), byMode.keys)

        val liveRes = byMode[AcquisitionMode.LIVE_STREAMING]!!
        assertEquals(BatteryEstimator.estimate(livePairs, ratedMg), liveRes.estimate)
        assertEquals(2.0, liveRes.measuredRatePctPerHour!!, 1e-9)
        assertEquals(5, liveRes.samples)
        assertEquals(4.0, liveRes.spanHours, 1e-9)

        val passiveRes = byMode[AcquisitionMode.PASSIVE_BANKING]!!
        assertEquals(BatteryEstimator.estimate(passivePairs, ratedMg), passiveRes.estimate)
        assertEquals(1.0, passiveRes.measuredRatePctPerHour!!, 1e-9)
        assertEquals(4, passiveRes.samples)
        assertEquals(6.0, passiveRes.spanHours, 1e-9)
    }

    @Test
    fun uncappedSlowPassiveDrainReportsExact016NotCapped02315() {
        // 25% -> 9% over 100 h = exact 0.16 pp/h.
        // BatteryEstimator.estimate caps remainingHours at 288 * 1.5 * 0.09 = 38.88 h (which would invert to 0.23148 pp/h!).
        val slowPassive = listOf(
            ModeSoc(0L, 25.0, AcquisitionMode.PASSIVE_BANKING),
            ModeSoc(50L * 3_600L, 17.0, AcquisitionMode.PASSIVE_BANKING),
            ModeSoc(100L * 3_600L, 9.0, AcquisitionMode.PASSIVE_BANKING),
        )
        val res = BatteryModeSlope.perMode(slowPassive, ratedMg)[AcquisitionMode.PASSIVE_BANKING]!!
        assertEquals(BatteryEstimator.Source.MEASURED, res.estimate.source)
        assertEquals(0.16, res.measuredRatePctPerHour!!, 1e-9)
        // Confirm the cap WAS active on remainingHours so we truly bypassed the cap cleanly
        val cappedInverse = res.estimate.currentSoc / res.estimate.remainingHours
        assertEquals(100.0 / (1.5 * ratedMg), cappedInverse, 1e-6)
    }

    @Test
    fun interleavedRunsAreNeverMergedAcrossModeGapsAndUnknownIsExcluded() {
        // Run 1 LIVE (short: 1h, sub-threshold) -> PASSIVE (6h, 1.0 pp/h) -> Run 2 LIVE (1h, sub-threshold) -> UNKNOWN (10h)
        // If Run 1 and Run 2 LIVE were illegally merged across PASSIVE, their span would look like 8h -> MEASURED!
        val samples = listOf(
            ModeSoc(0L, 90.0, AcquisitionMode.LIVE_STREAMING),
            ModeSoc(3_600L, 88.0, AcquisitionMode.LIVE_STREAMING),
            ModeSoc(7_200L, 86.0, AcquisitionMode.PASSIVE_BANKING),
            ModeSoc(28_800L, 80.0, AcquisitionMode.PASSIVE_BANKING),
            ModeSoc(32_400L, 78.0, AcquisitionMode.LIVE_STREAMING),
            ModeSoc(36_000L, 76.0, AcquisitionMode.LIVE_STREAMING),
            ModeSoc(40_000L, 75.0, AcquisitionMode.UNKNOWN),
            ModeSoc(76_000L, 65.0, AcquisitionMode.UNKNOWN),
        )
        val byMode = BatteryModeSlope.perMode(samples, ratedMg)
        assertFalse("UNKNOWN must never appear in perMode output", byMode.containsKey(AcquisitionMode.UNKNOWN))

        val liveRes = byMode[AcquisitionMode.LIVE_STREAMING]!!
        assertEquals(BatteryEstimator.Source.RATED, liveRes.estimate.source)
        assertNull("Sub-threshold RATED run must report measuredRatePctPerHour == null", liveRes.measuredRatePctPerHour)
        assertEquals(2, liveRes.samples)
        assertEquals(1.0, liveRes.spanHours, 1e-9)

        val passiveRes = byMode[AcquisitionMode.PASSIVE_BANKING]!!
        assertEquals(BatteryEstimator.Source.MEASURED, passiveRes.estimate.source)
        assertEquals(1.0, passiveRes.measuredRatePctPerHour!!, 1e-9)
    }

    @Test
    fun mixedSourceJitterIsIsolatedBySelectCanonicalSource() {
        // 4 EVENT rows dropping smoothly 84.4 -> 80.4 over 4h (1.0 pp/h) interleaved with 2 std_2a19 rows
        // that jump +1.1 pp above EVENT (which would falsely trip chargeStepPct = 1.0 if mixed!).
        val readings = listOf(
            BatterySample("mg", 0L, soc = 84.4, source = BatteryProvenance.EVENT, normalizedPct = 84.4),
            BatterySample("mg", 60L, soc = 86.0, source = BatteryProvenance.STD_2A19, normalizedPct = 86.0),
            BatterySample("mg", 3_600L, soc = 83.4, source = BatteryProvenance.EVENT, normalizedPct = 83.4),
            BatterySample("mg", 7_200L, soc = 82.4, source = BatteryProvenance.EVENT, normalizedPct = 82.4),
            BatterySample("mg", 7_260L, soc = 84.0, source = BatteryProvenance.STD_2A19, normalizedPct = 84.0),
            BatterySample("mg", 14_400L, soc = 80.4, source = BatteryProvenance.EVENT, normalizedPct = 80.4),
        )
        val canonical = BatteryModeSlope.selectCanonicalSource(readings)
        assertEquals(4, canonical.size)
        assertEquals(List(4) { BatteryProvenance.EVENT }, canonical.map { it.source })

        val rate = BatteryEstimator.measuredRatePctPerHour(canonical.map { it.ts to it.normalizedPct!! })
        assertNotNull(rate)
        assertEquals(1.0, rate!!, 1e-9)
    }

    @Test
    fun modeAtBoundariesRespectLedgerStartAndLinkIntervals() {
        val liveLinks = listOf(100_000L..200_000L, 400_000L..500_000L)
        val ledgerStart = 100_000L

        // Before ledger start -> UNKNOWN
        assertEquals(AcquisitionMode.UNKNOWN, BatteryModeSlope.modeAt(99L, liveLinks, ledgerStart))
        // No ledger at all -> UNKNOWN
        assertEquals(AcquisitionMode.UNKNOWN, BatteryModeSlope.modeAt(150L, liveLinks, null))
        // Exact link boundaries inclusive -> LIVE_STREAMING
        assertEquals(AcquisitionMode.LIVE_STREAMING, BatteryModeSlope.modeAt(100L, liveLinks, ledgerStart))
        assertEquals(AcquisitionMode.LIVE_STREAMING, BatteryModeSlope.modeAt(150L, liveLinks, ledgerStart))
        assertEquals(AcquisitionMode.LIVE_STREAMING, BatteryModeSlope.modeAt(200L, liveLinks, ledgerStart))
        // Between links -> PASSIVE_BANKING
        assertEquals(AcquisitionMode.PASSIVE_BANKING, BatteryModeSlope.modeAt(201L, liveLinks, ledgerStart))
        assertEquals(AcquisitionMode.PASSIVE_BANKING, BatteryModeSlope.modeAt(399L, liveLinks, ledgerStart))
        // After last closed link -> PASSIVE_BANKING
        assertEquals(AcquisitionMode.PASSIVE_BANKING, BatteryModeSlope.modeAt(501L, liveLinks, ledgerStart))
        // Non-whoop5 link interval -> UNKNOWN
        val whoop4Links = listOf(250_000L..300_000L)
        assertEquals(AcquisitionMode.UNKNOWN, BatteryModeSlope.modeAt(275L, liveLinks, ledgerStart, whoop4Links))
    }

    @Test
    fun fittedModeSlopeDoesNotCrossEarlierPartialTopUp() {
        val mode = AcquisitionMode.LIVE_STREAMING
        val hours = listOf(0L to 90.0, 1L to 95.0, 3L to 79.0, 4L to 83.0, 6L to 77.0, 7L to 82.0)
        val byMode = BatteryModeSlope.perMode(hours.map { (hour, pct) -> ModeSoc(hour * 3600L, pct, mode) }, ratedMg)
        val result = checkNotNull(byMode[mode])
        assertEquals(3.0, checkNotNull(result.measuredRatePctPerHour), 1e-9)
        assertEquals(2.0, result.spanHours, 1e-9)
    }
}
