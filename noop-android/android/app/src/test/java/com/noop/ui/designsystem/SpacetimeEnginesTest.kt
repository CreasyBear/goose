package com.noop.ui.designsystem

import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpacetimeEnginesTest {
    @Test
    fun microEnginePreservesSignalGapsWithoutInterpolation() {
        val start = 1_763_604_000L
        val raw = mutableListOf<Pair<Double, Double>>()
        for (i in 0 until 10) raw.add((start + i).toDouble() to (1000.0 + if (i % 2 == 0) 40.0 else -40.0))
        for (i in 0 until 10) raw.add((start + 25.0 + i * 0.9) to 900.0)

        val trace = GooseSpacetimeMicroEngine.buildFromRaw("Test", "Raw", start, rawRr = raw)
        assertEquals(1, trace.gaps.size)
        assertEquals(9.0, trace.gaps[0].startOffsetSec, 1e-6)
        assertEquals(25.0, trace.gaps[0].endOffsetSec, 1e-6)

        val gapPrint = GooseSpacetimeMicroEngine.contactPrint(trace, null, 17.0)
        assertTrue(gapPrint.isNoSignalGap)
        assertNull(gapPrint.primaryHrBpm)
        assertNull(gapPrint.primaryRmssdMs)

        val okPrint = GooseSpacetimeMicroEngine.contactPrint(trace, null, 4.0)
        assertFalse(okPrint.isNoSignalGap)
        assertNotNull(okPrint.primaryHrBpm)
        assertTrue((okPrint.primaryRmssdMs ?: 0.0) > 20.0)
    }

    @Test
    fun demoPairProducesGapAndChronologicalPhaseSchedule() {
        val (primary, compare) = GooseSpacetimeMicroEngine.buildDemoPair(1_763_604_000L)
        assertTrue(primary.isDemo)
        assertTrue(primary.gaps.isNotEmpty())
        assertTrue((primary.summaryRmssdMs ?: 0.0) > (compare.summaryRmssdMs ?: 0.0))

        val sched = GooseSpacetimeMicroEngine.phaseEngineSchedule(primary, compare, 1200.0, 6.0)
        assertTrue(sched.any { it.isPrimary })
        assertTrue(sched.any { !it.isPrimary })
        assertEquals(0.0, sched.first().delaySec, 1e-6)
        for (i in 1 until sched.size) {
            assertTrue(sched[i].delaySec >= sched[i - 1].delaySec)
        }
    }
}
