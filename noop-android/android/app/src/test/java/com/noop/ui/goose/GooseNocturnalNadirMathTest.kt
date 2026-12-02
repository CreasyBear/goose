package com.noop.ui.goose

import com.noop.analytics.SleepEpochKind
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GooseNocturnalNadirMathTest {

    private val sleepStart = 1_763_600_000L
    private val eightHoursSec = 8L * 3_600L

    @Test
    fun detectsEarlyParasympatheticNadirWithinFirstFourHours() {
        val sleepEnd = sleepStart + eightHoursSec
        // 5-minute samples across 8 hours with lowest HR centered around 2.5h post-onset
        val points = (0..(8 * 12)).map { idx ->
            val offsetSec = idx * 300L
            val hours = offsetSec / 3_600.0
            val bpm = 52.0 + 4.0 * abs(hours - 2.5)
            (sleepStart + offsetSec) to bpm
        }
        val nadirOffset = computeNocturnalRhrNadirOffsetHours(sleepStart, sleepEnd, points)
        assertNotNull(nadirOffset)
        assertTrue("Expected early nadir <= 4.0h, got $nadirOffset", nadirOffset!! <= 4.0)
        assertTrue("Expected nadir near 2.5h, got $nadirOffset", nadirOffset in 2.2..2.8)
    }

    @Test
    fun detectsDelayedDigestiveLoadNadirAtOrAfterFourAndHalfHours() {
        val sleepEnd = sleepStart + eightHoursSec
        // Late dinner keeps HR elevated early; trough occurs near 5.5h post-onset
        val points = (0..(8 * 12)).map { idx ->
            val offsetSec = idx * 300L
            val hours = offsetSec / 3_600.0
            val bpm = 51.0 + 3.5 * abs(hours - 5.5)
            (sleepStart + offsetSec) to bpm
        }
        val nadirOffset = computeNocturnalRhrNadirOffsetHours(sleepStart, sleepEnd, points)
        assertNotNull(nadirOffset)
        assertTrue("Expected delayed nadir >= 4.5h, got $nadirOffset", nadirOffset!! >= 4.5)
        assertTrue("Expected nadir near 5.5h, got $nadirOffset", nadirOffset in 5.2..5.8)
    }

    @Test
    fun returnsNullForSparseOrShortSleepCoverage() {
        val sleepEnd = sleepStart + eightHoursSec

        // Fewer than 6 samples across full sleep
        val sparse = listOf(0L, 3_600L, 7_200L, 10_800L, 14_400L).map { (sleepStart + it) to 55.0 }
        assertNull(computeNocturnalRhrNadirOffsetHours(sleepStart, sleepEnd, sparse))

        // Sleep block shorter than 2 hours
        val shortSleepEnd = sleepStart + 5_400L
        val denseShort = (0..18).map { (sleepStart + it * 300L) to 54.0 }
        assertNull(computeNocturnalRhrNadirOffsetHours(sleepStart, shortSleepEnd, denseShort))

        // Full 8h sleep block, but HR samples only cover 1 hour (< 2h coverage)
        val partialCoverage = (0..12).map { (sleepStart + it * 300L) to 53.0 }
        assertNull(computeNocturnalRhrNadirOffsetHours(sleepStart, sleepEnd, partialCoverage))
    }

    @Test
    fun handlesUnsortedSamplesAndFiltersOutOfBoundsOrInvalidHr() {
        val sleepEnd = sleepStart + eightHoursSec
        val valid = (0..(8 * 12)).map { idx ->
            val offsetSec = idx * 300L
            val hours = offsetSec / 3_600.0
            val bpm = 50.0 + 4.0 * abs(hours - 3.0)
            (sleepStart + offsetSec) to bpm
        }
        val noise = listOf(
            (sleepStart - 600L) to 38.0, // before sleep onset
            (sleepEnd + 600L) to 36.0,   // after wake
            (sleepStart + 300L) to 0.0,  // invalid 0 bpm
            (sleepStart + 600L) to Double.NaN,
            (sleepStart + 900L) to 260.0, // invalid artifact
            (sleepStart + 1_200L) to 15.0, // below valid floor
        )
        val shuffled = (valid + noise).reversed()
        val nadirOffset = computeNocturnalRhrNadirOffsetHours(sleepStart, sleepEnd, shuffled)
        assertNotNull(nadirOffset)
        assertTrue("Expected nadir near 3.0h ignoring out-of-bounds/invalid samples, got $nadirOffset", nadirOffset!! in 2.7..3.3)
    }

    @Test
    fun sleepScrubberNadirSummaryPrefers30sEpochsSkipsExcludedAndFormatsFooter() {
        val sleepEnd = sleepStart + eightHoursSec
        val night = CoreRead.Night(
            startTs = sleepStart,
            endTs = sleepEnd,
            efficiency = 92.0,
            restingHr = 48,
            hrv = 72.0,
            edited = false,
            stages = emptyList(),
        )
        // 8h at 30s epochs = 960 epochs; onset ~62 bpm, nadir ~48 bpm at +3.0h, with excluded artifact epoch at +1.0h (32 bpm)
        val n = (eightHoursSec / 30L).toInt()
        val hrList = List<Double?>(n) { i ->
            val h = (i * 30.0) / 3_600.0
            if (i in 115..125) 32.0 else 48.0 + 4.5 * abs(h - 3.0)
        }
        val kindList = List(n) { i ->
            if (i in 115..125) SleepEpochKind.EXCLUDED_OFF_WRIST.code else SleepEpochKind.SCORED.code
        }
        val epochs = CoreSleepEpochs.Night(
            startTs = sleepStart,
            endTs = sleepEnd,
            epochS = 30,
            n = n,
            source = "computed",
            method = "v2",
            engine = 2,
            state = "scored",
            sidecar = "present",
            stage = List(n) { 0 },
            kind = kindList,
            confQ = List(n) { 900 },
            motion = null,
            band = null,
            hr = hrList,
            rsa = null,
            skinC = null,
        )

        val summary = computeSleepNadirSummary(night, epochs, hrPoints = emptyList())
        assertNotNull(summary)
        assertTrue("Expected nadir near 3.0h (ignoring excluded 32 bpm), got ${summary!!.offsetHours}", summary.offsetHours in 2.7..3.3)
        assertEquals(48, summary.nadirBpm)
        assertEquals(61, summary.onsetBpm)
        assertTrue(formatSleepNadirTag(summary).startsWith("NADIR 48 · +3."))
        assertTrue(formatSleepNadirFooter(summary).startsWith("ONSET 61 → NADIR 48 bpm (+3."))

        // Sparse night returns null and falls back to HR OVERLAY footer
        assertNull(computeSleepNadirSummary(night, epochs = null, hrPoints = emptyList()))
        assertEquals("HR OVERLAY", formatSleepNadirFooter(null))
    }
}
