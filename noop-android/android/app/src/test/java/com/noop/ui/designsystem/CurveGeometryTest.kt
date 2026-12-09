package com.noop.ui.designsystem

import androidx.compose.ui.geometry.Offset
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.PkFieldChannel
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.labelOverlapsCurves
import com.noop.ui.designsystem.field.resolveNonCollidingPeakLeft
import com.noop.ui.today.TodayTimeStreamEngine
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class CurveGeometryTest {

    @Test
    fun catmullRomPassesThroughItsSamplesAndItsSlopeMatchesTheCurve() {
        val p = floatArrayOf(0.1f, 0.4f, 0.9f, 0.7f)
        assertEquals(p[1], catmullRom(p[0], p[1], p[2], p[3], 0f), 1e-6f)
        assertEquals(p[2], catmullRom(p[0], p[1], p[2], p[3], 1f), 1e-6f)
        // The analytic slope is the derivative of the value (checked by central difference across the segment).
        for (t in listOf(0.1f, 0.35f, 0.6f, 0.9f)) {
            val h = 1e-3f
            val numeric = (catmullRom(p[0], p[1], p[2], p[3], t + h) - catmullRom(p[0], p[1], p[2], p[3], t - h)) / (2 * h)
            assertEquals(numeric, catmullRomSlope(p[0], p[1], p[2], p[3], t), 1e-2f)
        }
        // Dense evaluation between samples is continuous: no step anywhere inside the segment.
        var prev = catmullRom(p[0], p[1], p[2], p[3], 0f)
        for (k in 1..1000) {
            val v = catmullRom(p[0], p[1], p[2], p[3], k / 1000f)
            assertTrue("jump at $k", abs(v - prev) < 0.002f)
            prev = v
        }
    }

    @Test
    fun perpendicularDistanceKeepsASteepLineAsWideAsAFlatOne() {
        // On a flat curve the vertical offset is the distance.
        assertEquals(3f, perpendicularCurveDistance(3f, 0f), 1e-6f)
        // On a 45° rise a pixel 3 px above the curve is only 3/sqrt(2) px from it.
        assertEquals(3f / sqrt(2f), perpendicularCurveDistance(-3f, 1f), 1e-5f)
        // On a near-vertical upstroke a vertical-only measure would read 20 px and pinch the line to nothing.
        assertTrue(perpendicularCurveDistance(20f, 40f) < 0.6f)
    }

    @Test
    fun anInstantaneousOnsetEasesInWhileSmoothCurvesAndTheRawArrayAreUntouched() {
        val step = 300L
        val raw = DoubleArray(24) { i -> if (i < 6) 0.0 else 0.06 - (i - 6) * 0.0012 }
        val shown = easeVisualOnsets(raw, step)
        // Raw stays the model's truth (the stored curve and every printed number read it).
        assertEquals(0.06, raw[6], 0.0)
        // Before the dose nothing changes; the onset rises over the ease window instead of one right-angle step.
        for (i in 0 until 6) assertEquals(0.0, shown[i], 0.0)
        val window = (PK_VISUAL_ONSET_EASE_SEC / step).toInt()
        for (i in 6 until 6 + window) {
            assertTrue("eased sample $i below raw", shown[i] < raw[i])
            if (i > 6) assertTrue("eased onset rises at $i", shown[i] > shown[i - 1])
        }
        assertTrue("first eased step is a small share of the jump", shown[6] < raw[6] * 0.3)
        for (i in 6 + window until raw.size) assertEquals(raw[i], shown[i], 0.0)

        // A first-order absorption curve (caffeine) has no instantaneous onset and is drawn exactly as modelled.
        val smooth = DoubleArray(40) { i -> 100.0 * (Math.exp(-0.05 * i) - Math.exp(-0.6 * i)) }
        assertArrayEquals(smooth, easeVisualOnsets(smooth, step), 0.0)
    }

    @Test
    fun fineRowsRecoverSamplesFarBeyondEightBitPrecision() {
        val values = FloatArray(FIELD_SAMPLE_COUNT) { i -> 1.5f * i / (FIELD_SAMPLE_COUNT - 1) }
        val series = PkFieldSeries(
            windowStartEpochSec = 0L,
            windowEndEpochSec = 86_400L,
            sampleEpochsSec = LongArray(FIELD_SAMPLE_COUNT) { it * 169L },
            channels = listOf(
                PkFieldChannel(
                    compoundId = "c", label = "C", color = Color.White, causticPhase = 0f, weight = 1f,
                    peakInHistoryCanonical = 1.0, displayUnitLabel = "mg", samples = values,
                    ghostSamples = FloatArray(FIELD_SAMPLE_COUNT), rawCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
                    rawGhostCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
                ),
            ),
        )
        val coarse = series.encodePixels()
        val fine = series.encodeFinePixels()
        assertEquals(FIELD_SAMPLE_COUNT * 2, fine.size)
        var worstCoarse = 0f
        var worstFine = 0f
        for (x in 0 until FIELD_SAMPLE_COUNT) {
            val c = (coarse[x] ushr 16) and 0xFF
            val f = (fine[x] ushr 16) and 0xFF
            // The shader's decode: (coarse * 255 + fine - 0.5) / 170 with both bytes read as 0..1.
            val decoded = (c + f / 255f - 0.5f) / 170f
            worstCoarse = maxOf(worstCoarse, abs(c / 170f - values[x]))
            worstFine = maxOf(worstFine, abs(decoded - values[x]))
        }
        assertTrue("8-bit alone terraces by ~1/340: $worstCoarse", worstCoarse > 1e-3f)
        assertTrue("coarse + fine is ~16-bit: $worstFine", worstFine < 2e-5f)
    }

    @Test
    fun thePeakLabelMovesOffACurveThatRunsThroughIt() {
        // A clearance curve that starts at its peak in the top-left corner and decays to the right.
        val curve = List(200) { i -> Offset(i * 3f, 20f + i * 1.2f) }
        val labelTop = 12f
        val labelH = 20f
        val labelW = 90f
        fun overlaps(left: Float) = labelOverlapsCurves(left, labelTop, labelW, labelH, listOf(curve), clearancePx = 4f)
        assertTrue("the default spot sits on the curve", overlaps(8f))
        val left = resolveNonCollidingPeakLeft(
            defaultLeft = 8f, peakWidth = labelW, plotWidth = 600f, rightReservedWidth = 60f,
            ruleXs = emptyList(), clearancePx = 28f, overlapsCurve = ::overlaps,
        )
        assertFalse("the label must not strike through the curve (left=$left)", overlaps(left))
        // With no curve in the way the label keeps its default spot.
        assertEquals(8f, resolveNonCollidingPeakLeft(8f, labelW, 600f, 60f, emptyList(), 28f) { false }, 0f)
        // A steep segment that jumps across the label between two samples still counts.
        assertTrue(labelOverlapsCurves(100f, 50f, 40f, 10f, listOf(listOf(Offset(120f, 0f), Offset(121f, 200f))), 0f))
    }

    @Test
    fun whatIfTrackMapsBothWaysAcrossEightToEight() {
        val windowStart = 1_765_065_600L // 00:00 local window start (any start works: the mapping is relative)
        val eight = windowStart + 8 * 3_600L
        val twenty = windowStart + 20 * 3_600L
        assertEquals(eight, TodayTimeStreamEngine.trackFractionToGhostEpochSec(0f, windowStart))
        assertEquals(twenty, TodayTimeStreamEngine.trackFractionToGhostEpochSec(1f, windowStart))
        assertEquals(windowStart + 14 * 3_600L, TodayTimeStreamEngine.trackFractionToGhostEpochSec(0.5f, windowStart))
        assertEquals(0.5f, TodayTimeStreamEngine.ghostToTrackFraction(windowStart + 14 * 3_600L, windowStart), 1e-4f)
        // Out-of-range drags clamp to the track's ends.
        assertEquals(twenty, TodayTimeStreamEngine.trackFractionToGhostEpochSec(1.7f, windowStart))
        assertEquals(0f, TodayTimeStreamEngine.ghostToTrackFraction(windowStart, windowStart), 1e-4f)
    }
}
