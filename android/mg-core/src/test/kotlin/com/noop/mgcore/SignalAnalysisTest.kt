package com.noop.mgcore

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class SignalAnalysisTest {
    private fun pulse(hz: Int, gap: Boolean = false): EcgBuffer = EcgBuffer(hz, "fixture", List(hz * 8) { i ->
        val t = i.toDouble() / hz
        if (gap && t in 2.8..3.2) null else if (t < .5) 0 else (9000 * exp(-((t - 0.003 - t.roundToInt()) / .024).pow(2))).roundToInt()
    })

    @Test fun interpolatesSubsampleApexAtBothRates() {
        for (hz in listOf(100, 250)) {
            val a = EcgSignalAnalysis.analyze(pulse(hz))
            assertEquals(7, a.peaks.size)
            assertEquals(1003.0, a.peaks.first(), 0.6)
            assertTrue(a.intervals.all { abs(it.ms - 1000) < 1 })
            assertTrue(a.template.max() > 8000)
        }
    }

    @Test fun missingSecondCannotProduceIntervalOrTemplateAcrossGap() {
        val a = EcgSignalAnalysis.analyze(pulse(100, true))
        assertEquals(6, a.peaks.size)
        assertTrue(a.intervals.none { it.ms > 1001 })
    }

    @Test fun aliasFractionDetectsFoldedMains() {
        val sine = EcgBuffer(100, "R17", List(300) { (500*sin(2*PI*60*it/100)).roundToInt() })
        assertTrue(EcgSignalAnalysis.analyze(sine).mainsFraction!! > .95)
        assertNull(EcgSignalAnalysis.analyze(EcgBuffer(100, "R17", List(100) { 0 })).mainsFraction)
    }

    @Test fun exportPreservesGapsAndCounts() {
        val buffer = EcgBuffer(100, "R17 filtered", listOf(3, null, -7))
        val csv = EcgExportFormatter.csv(buffer)
        assertTrue(csv.contains("0.010,"))
        assertTrue(csv.contains("VAR (RAW)"))
        assertTrue(EcgExportFormatter.header("strip", buffer).contains("R17 filtered"))
        assertFalse(csv.contains("mV"))
    }
}
