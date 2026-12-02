package com.noop.mg.ecg

import com.noop.mgcore.EcgHonestyContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class EcgCardiacJournalTest {

    @Test
    fun poincareSteadyClusterComputesExactSd1Sd2AndNeutralCopy() {
        // Steady ~60 bpm (1000 ms +/- 6 ms smooth sinusoid) across 30 beats at 100 Hz
        val hz = 100.0
        val rrList = List(29) { i -> 1000.0 + 6.0 * sin(2.0 * PI * i / 8.0) }
        val peaks = ArrayList<Double>(30)
        var accSamples = 50.0
        peaks.add(accSamples)
        for (rr in rrList) {
            accSamples += rr * hz / 1000.0
            peaks.add(accSamples)
        }

        val res = EcgPoincareAnalysis.analyze(peakIndices = peaks, sampleRateHz = hz)
        assertEquals(29, res.rrIntervalsMs.size)
        assertEquals(28, res.pairs.size)
        assertTrue(res.pairs.all { it.kind == EcgPoincareAnalysis.PairKind.NORMAL })
        assertEquals(0, res.ectopicOrPausePairCount)
        assertEquals(EcgPoincareAnalysis.RhythmStabilitySummary.TIGHT_CLUSTER, res.summary)

        // Verify exact mathematical identity: SD1 = RMSSD / sqrt(2), SD2 = sqrt(max(0, 2*SDNN^2 - SD1^2))
        assertEquals(res.rmssdMs / sqrt(2.0), res.sd1Ms, 1e-6)
        val expectedSd2 = sqrt((2.0 * res.sdnnMs * res.sdnnMs - res.sd1Ms * res.sd1Ms).coerceAtLeast(0.0))
        assertEquals(expectedSd2, res.sd2Ms, 1e-6)
        assertTrue(res.meanNnMs in 995.0..1005.0)
        assertTrue(res.minHrBpm in 59.0..61.0)
        assertTrue(res.maxHrBpm in 59.0..61.0)

        // Honesty guard: zero clinical diagnostic labels in all enum copy
        val banned = Regex("""\b(AFib|atrial\s+fibrillation|arrhythmia|REGULAR_SINUS_LIKE)\b""", RegexOption.IGNORE_CASE)
        for (entry in EcgPoincareAnalysis.RhythmStabilitySummary.entries) {
            assertFalse("Banned diagnostic word in ${entry.name}", banned.containsMatchIn(entry.headline))
            assertFalse("Banned diagnostic word in ${entry.name}", banned.containsMatchIn(entry.detail))
        }
    }

    @Test
    fun poincareTagsPrematureCoupletCompensatoryPauseAndLeadOffArtifacts() {
        val hz = 100.0
        // 24 steady beats at 1000 ms, with a premature beat (650 ms) + compensatory pause (1350 ms) at beat 10
        val rrMs = MutableList(24) { 1000.0 }
        rrMs[10] = 650.0
        rrMs[11] = 1350.0

        val peaks = ArrayList<Double>(rrMs.size + 1)
        var cur = 100.0
        peaks.add(cur)
        for (r in rrMs) {
            cur += r * hz / 1000.0
            peaks.add(cur)
        }

        // Inject a lead-off span overlapping interval 18 (samples peaks[18]..peaks[19])
        val leadOffStart = (peaks[18] + 20.0).roundToInt()
        val leadOffEnd = (peaks[18] + 60.0).roundToInt()
        val res = EcgPoincareAnalysis.analyze(
            peakIndices = peaks,
            sampleRateHz = hz,
            leadOffIntervals = listOf(leadOffStart to leadOffEnd),
        )

        assertTrue(res.pairs.any { it.kind == EcgPoincareAnalysis.PairKind.PREMATURE_COUPLET })
        assertTrue(res.pairs.any { it.kind == EcgPoincareAnalysis.PairKind.COMPENSATORY_PAUSE })
        assertTrue(res.pairs.any { it.kind == EcgPoincareAnalysis.PairKind.ARTIFACT })
        assertEquals(EcgPoincareAnalysis.RhythmStabilitySummary.ISOLATED_ECTOPY_PAUSE, res.summary)

        // Clean NN metrics must exclude both the artifact interval and the 650/1350 couplet so steady baseline stays tight
        assertTrue("Clean SDNN should stay near 0 rather than inflated by ectopic couplet, got ${res.sdnnMs}", res.sdnnMs < 5.0)
        assertTrue("Clean RMSSD should stay near 0 rather than inflated by ectopic couplet, got ${res.rmssdMs}", res.rmssdMs < 5.0)
    }

    @Test
    fun poincareDetectsRespiratoryDispersionBroadScatterAndLowCoverage() {
        val hz = 100.0
        // 1. Fewer than 8 clean beat pairs -> LOW_SIGNAL_COVERAGE
        val shortPeaks = (0..6).map { it * 100.0 }
        val lowCov = EcgPoincareAnalysis.analyze(shortPeaks, hz)
        assertEquals(EcgPoincareAnalysis.RhythmStabilitySummary.LOW_SIGNAL_COVERAGE, lowCov.summary)

        // 2. Smooth respiratory modulation (880..1080 ms over slow 8-beat breath cycle) -> RESPIRATORY_DISPERSION
        val respRr = List(28) { i -> 980.0 + 85.0 * sin(2.0 * PI * i / 9.0) }
        val respPeaks = runningPeaksFromRr(respRr, hz)
        val resp = EcgPoincareAnalysis.analyze(respPeaks, hz)
        assertEquals(EcgPoincareAnalysis.RhythmStabilitySummary.RESPIRATORY_DISPERSION, resp.summary)
        assertTrue(resp.sd2Ms > resp.sd1Ms)

        // 3. Choppy high-dispersion scatter -> BROAD_SCATTER
        val choppyRr = listOf(
            620.0, 1080.0, 710.0, 1190.0, 660.0, 1040.0, 740.0, 1150.0,
            630.0, 1110.0, 690.0, 1060.0, 640.0, 1170.0, 720.0, 1090.0,
        )
        val choppy = EcgPoincareAnalysis.analyze(runningPeaksFromRr(choppyRr, hz), hz)
        assertEquals(EcgPoincareAnalysis.RhythmStabilitySummary.BROAD_SCATTER, choppy.summary)
        assertTrue(choppy.turningPointRate >= 0.90)
    }

    @Test
    fun stripComparisonAlignsMedianBeatTemplatesAndComputesSignedDeltas() {
        // Synthetic PQRST template at 100 Hz (67 samples, R-peak at index 24) vs shifted 250 Hz version
        fun synthTemplate(hz: Int, rOffsetSec: Double, scale: Double, invertT: Boolean = false): Pair<List<Double>, Int> {
            val totalSamples = (0.70 * hz).roundToInt() + 1
            val rIdx = (rOffsetSec * hz).roundToInt()
            val list = List(totalSamples) { i ->
                val dt = (i - rIdx).toDouble() / hz
                val pWave = 120.0 * exp(-0.5 * ((dt + 0.14) / 0.018) * ((dt + 0.14) / 0.018))
                val qrs = 1100.0 * exp(-0.5 * (dt / 0.014) * (dt / 0.014)) -
                    180.0 * exp(-0.5 * ((dt + 0.03) / 0.010) * ((dt + 0.03) / 0.010))
                val tSign = if (invertT) -1.0 else 1.0
                val tWave = tSign * 280.0 * exp(-0.5 * ((dt - 0.22) / 0.038) * ((dt - 0.22) / 0.038))
                (pWave + qrs + tWave) * scale + 45.0 // DC offset to verify zero-mean alignment
            }
            return list to rIdx
        }

        val (baseTpl, baseR) = synthTemplate(hz = 100, rOffsetSec = 0.24, scale = 1.0)
        val (candSameShape, candR) = synthTemplate(hz = 250, rOffsetSec = 0.28, scale = 1.25)
        val (candDiffT, diffR) = synthTemplate(hz = 100, rOffsetSec = 0.25, scale = 1.0, invertT = true)

        val baseSnap = EcgStripComparison.StripSnapshot(
            id = "base",
            label = "Morning Baseline",
            sampleRateHz = 100,
            samples = List(3000) { i -> (i % 100) * 5 },
            meanHrBpm = 58.0,
            meanRrMs = 1034.0,
            rmssdMs = 62.0,
            sdnnMs = 58.0,
            sd1Ms = 43.8,
            qrsMs = 88.0,
            qtcMs = 402.0,
            templateCountsOrMv = baseTpl,
            templateRIndex = baseR,
        )
        val candSnap = EcgStripComparison.StripSnapshot(
            id = "cand",
            label = "Post-Session",
            sampleRateHz = 250,
            samples = List(7500) { i -> (i % 250) * 2 },
            meanHrBpm = 72.0,
            meanRrMs = 833.0,
            rmssdMs = 44.0,
            sdnnMs = 41.0,
            sd1Ms = 31.1,
            qrsMs = 86.0,
            qtcMs = 415.0,
            templateCountsOrMv = candSameShape,
            templateRIndex = candR,
        )

        val cmp = EcgStripComparison.compare(baseSnap, candSnap)
        assertEquals(14.0, cmp.hrDeltaBpm!!, 1e-6)
        assertEquals(-201.0, cmp.meanRrDeltaMs!!, 1e-6)
        assertEquals(-18.0, cmp.rmssdDeltaMs!!, 1e-6)
        assertEquals(-17.0, cmp.sdnnDeltaMs!!, 1e-6)
        assertEquals(-2.0, cmp.qrsDeltaMs!!, 1e-6)
        assertEquals(13.0, cmp.qtcDeltaMs!!, 1e-6)
        assertEquals(71, cmp.alignedBaselineTemplate.size)
        assertEquals(71, cmp.alignedCandidateTemplate.size)
        assertEquals(25, cmp.rPeakAlignedIndex)
        assertTrue("Identical morphology across sample rates must yield r > 0.98, got ${cmp.templateCorrelationR}", cmp.templateCorrelationR!! > 0.98)
        assertEquals(1000, cmp.baselinePreview10s.size)
        assertEquals(1000, cmp.candidatePreview10s.size)
        assertTrue(cmp.summaryTakeaway.contains("+14 bpm"))
        assertTrue(cmp.summaryTakeaway.contains("r ="))

        val cmpInverted = EcgStripComparison.compare(
            baseSnap,
            candSnap.copy(sampleRateHz = 100, templateCountsOrMv = candDiffT, templateRIndex = diffR),
        )
        assertTrue("Inverted T-wave must reduce morphology correlation r", cmpInverted.templateCorrelationR!! < cmp.templateCorrelationR!! - 0.05)
    }

    @Test
    fun pdfStripLayoutEnforcesExact25MmPerSec10MmPerMvCalPulseAndHonestyContract() {
        // 30 seconds at 100 Hz with known +1000 count (nominal +1.0 mV) R-peaks every 1.0 s and a 0.5 s dropout
        val hz = 100
        val samples = MutableList<Int?>(3000) { i ->
            if (i in 1200 until 1250) {
                null
            } else if (i % 100 == 50) {
                1000 // +1.0 mV nominal spike above zero baseline
            } else {
                0
            }
        }
        val peaksMs = (0 until 30).filter { it != 12 }.map { it * 1000.0 + 500.0 }

        val pages = EcgPdfStripLayout.buildPages(
            samples = samples,
            sampleRateHz = hz,
            rPeaksMs = peaksMs,
            header = EcgPdfStripLayout.HeaderMetadata(
                recordingTitle = "GOOSE · LEAD I WRIST ECG RECORDING",
                capturedAtText = "2026-11-24 07:30 UTC",
                wristLabel = "LEFT WRIST",
                sourceLabel = "WHOOP MG · R17 100 Hz",
                meanHrText = "60 bpm",
                meanRrText = "1000 ms",
                sdnnText = "42 ms",
                rmssdText = "38 ms",
                intervalsText = "PR 156 ms · QRS 88 ms · QTcF 404 ms",
                contextTags = listOf("Morning Baseline"),
            ),
        )

        assertEquals(1, pages.size)
        val page = pages.single()
        // A4 Landscape: 297.0 x 210.0 mm -> 841.89 x 595.28 pt
        assertEquals(841.89f, page.pageWidthPt, 0.05f)
        assertEquals(595.28f, page.pageHeightPt, 0.05f)
        assertEquals(3, page.rows.size)

        val ptPerMm = (72.0 / 25.4).toFloat()
        val row0 = page.rows[0]
        assertEquals("0.0 – 10.0 s", row0.timeRangeLabel)
        // Exact 260 mm total grid width (10 mm cal gutter + 250 mm for 10 s @ 25 mm/s)
        assertEquals(260f * ptPerMm, row0.gridRightPt - row0.gridLeftPt, 0.05f)
        assertEquals(250f * ptPerMm, row0.gridRightPt - row0.traceLeftPt, 0.05f)
        assertEquals(42f * ptPerMm, row0.gridBottomPt - row0.gridTopPt, 0.05f)

        // Calibration pulse: 1.0 mV = 10.0 mm tall, 0.20 s = 5.0 mm wide
        val calMinY = row0.calibrationPulsePts.minOf { it.y }
        val calMaxY = row0.calibrationPulsePts.maxOf { it.y }
        assertEquals(10f * ptPerMm, calMaxY - calMinY, 0.05f)
        val calTopPts = row0.calibrationPulsePts.filter { abs(it.y - calMinY) < 0.02f }
        assertEquals(2, calTopPts.size)
        assertEquals(5f * ptPerMm, calTopPts[1].x - calTopPts[0].x, 0.05f)

        // +1000 counts above 0 median baseline = +1.0 mV = 10.0 mm upward deflection (NO auto-scaling!)
        val traceMinY = row0.traceSegmentsPts.flatten().minOf { it.y }
        assertEquals(row0.baselineYPt - 10f * ptPerMm, traceMinY, 0.25f)

        // Row 1 (10.0 - 20.0 s) contains the 12.0..12.5 s dropout -> split trace segments + hatched lead-off span
        val row1 = page.rows[1]
        assertEquals("10.0 – 20.0 s", row1.timeRangeLabel)
        assertTrue("Dropout in row 1 must split polyline into >= 2 segments", row1.traceSegmentsPts.size >= 2)
        assertNotNull(row1.leadOffSpansPt.firstOrNull())

        // Honesty contract preserved: AMPLITUDE remains VAR (RAW) and PDF footer states nominal gain + non-diagnostic
        assertEquals("VAR (RAW)", EcgHonestyContract.AMPLITUDE)
        assertTrue(page.footerDisclosure.contains("25 mm/s · 10 mm/mV"))
        assertTrue(page.footerDisclosure.contains("nominal 1000 counts/mV"))
        assertTrue(page.footerDisclosure.contains("NOT a medical diagnosis"))
    }

    private fun runningPeaksFromRr(rrMs: List<Double>, hz: Double): List<Double> {
        val out = ArrayList<Double>(rrMs.size + 1)
        var cur = 50.0
        out.add(cur)
        for (r in rrMs) {
            cur += r * hz / 1000.0
            out.add(cur)
        }
        return out
    }
}
