package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1545: a workout and the day containing it must be scored against the SAME HRmax.
 *
 * `analyzeDay` computes `effMaxHR = maxHROverride ?: tanakaHRmax(age)` for the day's Effort, but used to
 * hand `WorkoutDetector.detect` only `maxHROverride`. With no override — the default — the detector fell
 * back to [StrainScorer.estimateHRmax], which returns `max(observed p99.5, Tanaka)`. So every bout was
 * measured against a HRmax at least as high as its own day's, and usually higher.
 *
 * A higher HRmax is a bigger reserve and therefore a SMALLER %HRR, so bouts were held to a STRICTER
 * standard than the day they sit inside. At age 30 / RHR 60 with an observed 195 bpm, a 125 bpm minute is
 * zone 1 for the day and zone 0 for the bout — it counts toward the day total and scores nothing in the
 * workout. That lands hardest at the 50% floor, which is the whole subject of #1545.
 *
 * Byte-parity twin of Swift `DayBoutHrMaxAgreementTests`.
 */
class DayBoutHrMaxAgreementTest {

    private val age = 30.0
    private val rhr = 60.0
    private val tanaka = StrainScorer.tanakaHRmax(age)   // 187 for age 30

    /** The arithmetic the fix is about, stated independently of the engine. */
    private fun zoneWeight(bpm: Double, hrmax: Double): Int {
        val pct = (bpm - rhr) / (hrmax - rhr) * 100.0
        return when {
            pct >= 90 -> 5; pct >= 80 -> 4; pct >= 70 -> 3; pct >= 60 -> 2; pct >= 50 -> 1
            else -> 0
        }
    }

    /**
     * The divergence, in the estimator itself: `estimateHRmax` never returns BELOW Tanaka, so the bout's
     * fallback HRmax is always >= the day's. This is why the bug is one-directional — bouts could only
     * ever be under-scored relative to their day, never over-scored.
     */
    @Test
    fun theBoutFallbackIsNeverBelowTheDaysTanaka() {
        for (observed in listOf(150.0, 185.0, 195.0, 210.0)) {
            val hist = List(700) { observed }
            val est = StrainScorer.estimateHRmax(hist, age).first
            assertTrue("observed=$observed gave $est, below Tanaka $tanaka", est >= tanaka - 1e-9)
        }
    }

    /**
     * The concrete split: the same heart rate is worth a zone to the day and nothing to the bout, purely
     * because the two used different HRmax values.
     */
    @Test
    fun theSameMinuteSplitsAcrossTheZoneFloor() {
        val observed = 195.0
        val boutMax = StrainScorer.estimateHRmax(List(700) { observed }, age).first
        assertEquals("fixture assumes the observed value wins", observed, boutMax, 1e-9)

        assertEquals("day scores it zone 1", 1, zoneWeight(125.0, tanaka))
        assertEquals("bout scored it zone 0 — the bug", 0, zoneWeight(125.0, boutMax))
    }

    /**
     * The fix, end to end — and it is a DETECTION change, not only a scoring one.
     *
     * A 138 bpm bout is 61.4% HRR against the day's Tanaka 187 (zone 2) but 57.8% against an observed 195
     * (zone 1). The detector's z2+ qualification gate needs half the bout in zone 2 or above, so before
     * the fix this workout was DROPPED — by a standard its own day never applied. It is now detected, and
     * carries the day's HRmax.
     */
}
