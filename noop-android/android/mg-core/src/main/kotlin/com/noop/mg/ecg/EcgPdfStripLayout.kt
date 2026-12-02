package com.noop.mg.ecg

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-JVM physical geometry calculator for a clinical-scale **`25 mm/s · 10 mm/mV`**
 * 3-line Lead-I A4 Landscape PDF sheet (`:mg-core`).
 *
 * Enforces exact physical proportions with zero auto-scaling:
 * - Page size: A4 Landscape `297.0 mm × 210.0 mm` (`841.89 pt × 595.28 pt` at `72 pt/in`).
 * - Horizontal grid: `10.0 mm` (`0.40 s`) calibration gutter + `250.0 mm` (`10.0 s @ 25 mm/s`)
 *   waveform strip = `260.0 mm` (`737.01 pt`), centered with `18.5 mm` (`52.44 pt`) margins.
 * - Calibration pulse: `1.0 mV` (`10.0 mm = 28.35 pt` tall) × `0.20 s` (`5.0 mm = 14.17 pt` wide).
 * - Vertical rows: 3 continuous `10.0 s` strips (`0–10 s`, `10–20 s`, `20–30 s`), each `42.0 mm`
 *   tall (`±2.1 mV` linear range around moving-median centered baseline).
 * - Preserves `EcgHonestyContract.AMPLITUDE = "VAR (RAW)"` on raw exports while printing explicit
 *   nominal-gain & non-diagnostic disclosure on every page.
 */
object EcgPdfStripLayout {

    const val PT_PER_MM: Double = 72.0 / 25.4
    const val PAGE_WIDTH_MM: Double = 297.0
    const val PAGE_HEIGHT_MM: Double = 210.0
    const val PAGE_WIDTH_PT: Float = (PAGE_WIDTH_MM * PT_PER_MM).toFloat()   // 841.89f
    const val PAGE_HEIGHT_PT: Float = (PAGE_HEIGHT_MM * PT_PER_MM).toFloat() // 595.28f
    const val PAGE_WIDTH_PT_INT: Int = 842
    const val PAGE_HEIGHT_PT_INT: Int = 595

    const val PAPER_SPEED_MM_PER_SEC: Double = 25.0
    const val GAIN_MM_PER_MV: Double = 10.0
    const val NOMINAL_COUNTS_PER_MV: Double = 1000.0

    const val LEFT_MARGIN_MM: Double = 18.5
    const val CAL_GUTTER_MM: Double = 10.0
    const val ROW_DURATION_SEC: Double = 10.0
    const val TRACE_WIDTH_MM: Double = ROW_DURATION_SEC * PAPER_SPEED_MM_PER_SEC // 250.0 mm
    const val TOTAL_GRID_WIDTH_MM: Double = CAL_GUTTER_MM + TRACE_WIDTH_MM       // 260.0 mm

    const val HEADER_TOP_MM: Double = 12.0
    const val HEADER_BOTTOM_MM: Double = 34.0
    const val ROW_LABEL_HEIGHT_MM: Double = 6.0
    const val ROW_GRID_HEIGHT_MM: Double = 42.0 // +/- 2.1 mV at 10 mm/mV
    const val ROWS_PER_PAGE: Int = 3
    const val FOOTER_TOP_MM: Double = 190.0
    const val FOOTER_BOTTOM_MM: Double = 202.0

    const val CAL_PULSE_AMPLITUDE_MV: Double = 1.0
    const val CAL_PULSE_WIDTH_SEC: Double = 0.20 // 5.0 mm at 25 mm/s
    private const val BASELINE_WANDER_WINDOW_SEC: Double = 0.80

    const val FOOTER_DISCLOSURE: String =
        "Scale: 25 mm/s · 10 mm/mV (nominal 1000 counts/mV input-referred; unverified strap hardware gain · " +
            "raw EDF/WFDB exports preserve ADU). Descriptive single-lead waveform & R-R geometry only — " +
            "NOT a medical diagnosis; does not screen for cardiac conditions."

    data class PointPt(val x: Float, val y: Float)

    data class HeaderMetadata(
        val recordingTitle: String = "GOOSE · LEAD I WRIST ECG RECORDING",
        val capturedAtText: String,
        val wristLabel: String,
        val sourceLabel: String,
        val meanHrText: String,
        val meanRrText: String,
        val sdnnText: String,
        val rmssdText: String,
        val intervalsText: String? = null,
        val rhythmSummaryText: String? = null,
        val contextTags: List<String> = emptyList(),
    )

    data class RowLayout(
        val rowIndexOnPage: Int,
        val globalRowIndex: Int,
        val startSec: Double,
        val endSec: Double,
        val timeRangeLabel: String,
        val labelBaselineYPt: Float,
        val gridLeftPt: Float,
        val traceLeftPt: Float,
        val gridRightPt: Float,
        val gridTopPt: Float,
        val gridBottomPt: Float,
        val baselineYPt: Float,
        val minorVerticalXsPt: List<Float>,
        val majorVerticalXsPt: List<Float>,
        val minorHorizontalYsPt: List<Float>,
        val majorHorizontalYsPt: List<Float>,
        val calibrationPulsePts: List<PointPt>,
        val traceSegmentsPts: List<List<PointPt>>,
        val rPeakTicksXsPt: List<Float>,
        val leadOffSpansPt: List<Pair<Float, Float>>,
        val clippedSampleCount: Int,
    )

    data class PageLayout(
        val pageNumber: Int,
        val totalPages: Int,
        val pageWidthPt: Float,
        val pageHeightPt: Float,
        val headerTopPt: Float,
        val headerBottomPt: Float,
        val footerTopPt: Float,
        val leftMarginPt: Float,
        val rightMarginPt: Float,
        val header: HeaderMetadata,
        val rows: List<RowLayout>,
        val footerDisclosure: String,
    )

    fun mmToPt(mm: Double): Float = (mm * PT_PER_MM).toFloat()

    fun buildPages(
        samples: List<Int?>,
        sampleRateHz: Int,
        rPeaksMs: List<Double> = emptyList(),
        leadOffIntervals: List<Pair<Int, Int>> = emptyList(),
        header: HeaderMetadata,
        nominalCountsPerMv: Double = NOMINAL_COUNTS_PER_MV,
    ): List<PageLayout> {
        val safeHz = sampleRateHz.coerceAtLeast(1)
        val safeCountsPerMv = if (nominalCountsPerMv.isFinite() && nominalCountsPerMv > 0.0) {
            nominalCountsPerMv
        } else {
            NOMINAL_COUNTS_PER_MV
        }

        // Mask explicit leadOffIntervals onto nullable sample array
        val effectiveSamples = ArrayList<Int?>(samples.size)
        effectiveSamples.addAll(samples)
        for ((s, e) in leadOffIntervals) {
            val lo = s.coerceAtLeast(0)
            val hi = e.coerceAtMost(effectiveSamples.size)
            for (idx in lo until hi) {
                effectiveSamples[idx] = null
            }
        }

        // Subtract 0.8s moving-median baseline wander across non-null samples
        val centeredMv = subtractBaselineWanderToMv(
            samples = effectiveSamples,
            sampleRateHz = safeHz,
            countsPerMv = safeCountsPerMv,
        )

        val totalSec = effectiveSamples.size.toDouble() / safeHz.toDouble()
        val totalRows = max(ROWS_PER_PAGE, ceil(totalSec / ROW_DURATION_SEC).toInt().coerceAtLeast(ROWS_PER_PAGE))
        val rowChunks = (0 until totalRows).chunked(ROWS_PER_PAGE)
        val totalPages = rowChunks.size.coerceAtLeast(1)

        val gridLeftPt = mmToPt(LEFT_MARGIN_MM)
        val traceLeftPt = mmToPt(LEFT_MARGIN_MM + CAL_GUTTER_MM)
        val gridRightPt = mmToPt(LEFT_MARGIN_MM + TOTAL_GRID_WIDTH_MM)

        // Precompute horizontal X grid positions (0..260 mm) once
        val minorXs = ArrayList<Float>(208)
        val majorXs = ArrayList<Float>(53)
        for (mm in 0..TOTAL_GRID_WIDTH_MM.roundToInt()) {
            val xPt = mmToPt(LEFT_MARGIN_MM + mm.toDouble())
            if (mm % 5 == 0) majorXs.add(xPt) else minorXs.add(xPt)
        }

        val sortedPeaksSec = rPeaksMs
            .filter { it.isFinite() && it >= 0.0 }
            .map { it / 1000.0 }
            .sorted()

        return rowChunks.mapIndexed { pageIdx, rowIndices ->
            val rows = rowIndices.mapIndexed { slotIdx, globalRowIdx ->
                buildRowLayout(
                    slotIdx = slotIdx,
                    globalRowIdx = globalRowIdx,
                    centeredMv = centeredMv,
                    sampleRateHz = safeHz,
                    sortedPeaksSec = sortedPeaksSec,
                    gridLeftPt = gridLeftPt,
                    traceLeftPt = traceLeftPt,
                    gridRightPt = gridRightPt,
                    minorXs = minorXs,
                    majorXs = majorXs,
                )
            }
            PageLayout(
                pageNumber = pageIdx + 1,
                totalPages = totalPages,
                pageWidthPt = PAGE_WIDTH_PT,
                pageHeightPt = PAGE_HEIGHT_PT,
                headerTopPt = mmToPt(HEADER_TOP_MM),
                headerBottomPt = mmToPt(HEADER_BOTTOM_MM),
                footerTopPt = mmToPt(FOOTER_TOP_MM),
                leftMarginPt = gridLeftPt,
                rightMarginPt = gridRightPt,
                header = header,
                rows = rows,
                footerDisclosure = FOOTER_DISCLOSURE,
            )
        }
    }

    private fun buildRowLayout(
        slotIdx: Int,
        globalRowIdx: Int,
        centeredMv: Array<Double?>,
        sampleRateHz: Int,
        sortedPeaksSec: List<Double>,
        gridLeftPt: Float,
        traceLeftPt: Float,
        gridRightPt: Float,
        minorXs: List<Float>,
        majorXs: List<Float>,
    ): RowLayout {
        val blockTopMm = HEADER_BOTTOM_MM + slotIdx * (ROW_LABEL_HEIGHT_MM + ROW_GRID_HEIGHT_MM)
        val gridTopMm = blockTopMm + ROW_LABEL_HEIGHT_MM
        val gridBottomMm = gridTopMm + ROW_GRID_HEIGHT_MM
        val baselineMm = gridTopMm + ROW_GRID_HEIGHT_MM * 0.5

        val gridTopPt = mmToPt(gridTopMm)
        val gridBottomPt = mmToPt(gridBottomMm)
        val baselineYPt = mmToPt(baselineMm)
        val labelBaselineYPt = mmToPt(gridTopMm - 1.6)

        val minorYs = ArrayList<Float>(34)
        val majorYs = ArrayList<Float>(9)
        for (mm in 0..ROW_GRID_HEIGHT_MM.roundToInt()) {
            val yPt = mmToPt(gridTopMm + mm.toDouble())
            if (mm % 5 == 0) majorYs.add(yPt) else minorYs.add(yPt)
        }

        // Standard 1.0 mV (10.0 mm) x 0.20 s (5.0 mm) square calibration pulse inside 10.0 mm gutter
        val calLeadMm = LEFT_MARGIN_MM + 2.5
        val calTrailMm = calLeadMm + CAL_PULSE_WIDTH_SEC * PAPER_SPEED_MM_PER_SEC // +5.0 mm
        val calTopMm = baselineMm - CAL_PULSE_AMPLITUDE_MV * GAIN_MM_PER_MV        // -10.0 mm
        val calPulsePts = listOf(
            PointPt(mmToPt(LEFT_MARGIN_MM + 0.8), baselineYPt),
            PointPt(mmToPt(calLeadMm), baselineYPt),
            PointPt(mmToPt(calLeadMm), mmToPt(calTopMm)),
            PointPt(mmToPt(calTrailMm), mmToPt(calTopMm)),
            PointPt(mmToPt(calTrailMm), baselineYPt),
            PointPt(mmToPt(LEFT_MARGIN_MM + CAL_GUTTER_MM - 0.8), baselineYPt),
        )

        val startSec = globalRowIdx * ROW_DURATION_SEC
        val endSec = startSec + ROW_DURATION_SEC
        val rowStartSample = (startSec * sampleRateHz).roundToInt()
        val rowSamplesCount = (ROW_DURATION_SEC * sampleRateHz).roundToInt()
        val rowEndSampleExclusive = rowStartSample + rowSamplesCount

        val segments = ArrayList<List<PointPt>>()
        var curSeg: ArrayList<PointPt>? = null
        val leadOffSpans = ArrayList<Pair<Float, Float>>()
        var dropoutStartSample = -1
        var clippedCount = 0

        for (sIdx in rowStartSample until rowEndSampleExclusive) {
            val mv = if (sIdx in centeredMv.indices) centeredMv[sIdx] else null
            val tInRowSec = (sIdx - rowStartSample).toDouble() / sampleRateHz.toDouble()
            val xPt = mmToPt(LEFT_MARGIN_MM + CAL_GUTTER_MM + tInRowSec * PAPER_SPEED_MM_PER_SEC)

            if (mv == null || !mv.isFinite()) {
                val seg = curSeg
                if (seg != null && seg.isNotEmpty()) {
                    segments.add(seg)
                    curSeg = null
                }
                if (sIdx < centeredMv.size && dropoutStartSample < 0) {
                    dropoutStartSample = sIdx
                }
            } else {
                if (dropoutStartSample >= 0) {
                    val x0 = mmToPt(
                        LEFT_MARGIN_MM + CAL_GUTTER_MM +
                            ((dropoutStartSample - rowStartSample).toDouble() / sampleRateHz.toDouble()) * PAPER_SPEED_MM_PER_SEC,
                    )
                    if (xPt > x0) leadOffSpans.add(x0 to xPt)
                    dropoutStartSample = -1
                }
                val rawY = mmToPt(baselineMm - mv * GAIN_MM_PER_MV)
                if (rawY < gridTopPt || rawY > gridBottomPt) clippedCount++
                val clampedY = rawY.coerceIn(gridTopPt, gridBottomPt)
                var target = curSeg
                if (target == null) {
                    target = ArrayList()
                    curSeg = target
                }
                target.add(PointPt(xPt, clampedY))
            }
        }
        val tailSeg = curSeg
        if (tailSeg != null && tailSeg.isNotEmpty()) {
            segments.add(tailSeg)
        }
        if (dropoutStartSample >= 0) {
            val endKnownSample = min(rowEndSampleExclusive, centeredMv.size)
            if (endKnownSample > dropoutStartSample) {
                val x0 = mmToPt(
                    LEFT_MARGIN_MM + CAL_GUTTER_MM +
                        ((dropoutStartSample - rowStartSample).toDouble() / sampleRateHz.toDouble()) * PAPER_SPEED_MM_PER_SEC,
                )
                val x1 = mmToPt(
                    LEFT_MARGIN_MM + CAL_GUTTER_MM +
                        ((endKnownSample - rowStartSample).toDouble() / sampleRateHz.toDouble()) * PAPER_SPEED_MM_PER_SEC,
                )
                if (x1 > x0) leadOffSpans.add(x0 to x1)
            }
        }

        val rTicks = sortedPeaksSec
            .filter { it >= startSec && it < endSec }
            .map { pSec ->
                mmToPt(LEFT_MARGIN_MM + CAL_GUTTER_MM + (pSec - startSec) * PAPER_SPEED_MM_PER_SEC)
            }

        return RowLayout(
            rowIndexOnPage = slotIdx,
            globalRowIndex = globalRowIdx,
            startSec = startSec,
            endSec = endSec,
            timeRangeLabel = "${formatOneDecimal(startSec)} – ${formatOneDecimal(endSec)} s",
            labelBaselineYPt = labelBaselineYPt,
            gridLeftPt = gridLeftPt,
            traceLeftPt = traceLeftPt,
            gridRightPt = gridRightPt,
            gridTopPt = gridTopPt,
            gridBottomPt = gridBottomPt,
            baselineYPt = baselineYPt,
            minorVerticalXsPt = minorXs,
            majorVerticalXsPt = majorXs,
            minorHorizontalYsPt = minorYs,
            majorHorizontalYsPt = majorYs,
            calibrationPulsePts = calPulsePts,
            traceSegmentsPts = segments,
            rPeakTicksXsPt = rTicks,
            leadOffSpansPt = leadOffSpans,
            clippedSampleCount = clippedCount,
        )
    }

    /**
     * Subtracts slow baseline wander via a `0.8 s` centered moving median (downsampled at 50 ms
     * stride for O(N) speed on 30 s strips) and scales counts by `countsPerMv` (`1000.0` nominal).
     */
    internal fun subtractBaselineWanderToMv(
        samples: List<Int?>,
        sampleRateHz: Int,
        countsPerMv: Double,
    ): Array<Double?> {
        if (samples.isEmpty()) return emptyArray()
        val n = samples.size
        val halfWin = max(2, ((BASELINE_WANDER_WINDOW_SEC * sampleRateHz) * 0.5).roundToInt())
        val stride = max(1, sampleRateHz / 20) // ~50 ms anchor spacing
        val anchorCount = (n + stride - 1) / stride + 1
        val anchorMedians = DoubleArray(anchorCount)
        val scratch = DoubleArray(halfWin * 2 + 1)

        var globalFallback = 0.0
        val allObserved = samples.filterNotNull()
        if (allObserved.isNotEmpty()) {
            val sortedObs = IntArray(allObserved.size) { allObserved[it] }.also { it.sort() }
            globalFallback = sortedObs[sortedObs.size / 2].toDouble()
        }

        var lastValidMedian = globalFallback
        for (a in 0 until anchorCount) {
            val center = (a * stride).coerceAtMost(n - 1)
            val lo = max(0, center - halfWin)
            val hi = min(n - 1, center + halfWin)
            var count = 0
            for (k in lo..hi) {
                val v = samples[k]
                if (v != null && count < scratch.size) {
                    scratch[count++] = v.toDouble()
                }
            }
            if (count > 0) {
                scratch.sort(0, count)
                val mid = count / 2
                lastValidMedian = if (count % 2 == 1) scratch[mid] else 0.5 * (scratch[mid - 1] + scratch[mid])
            }
            anchorMedians[a] = lastValidMedian
        }

        return Array(n) { idx ->
            val raw = samples[idx] ?: return@Array null
            val a0 = (idx / stride).coerceIn(0, anchorCount - 1)
            val a1 = (a0 + 1).coerceIn(0, anchorCount - 1)
            val frac = if (a0 == a1) 0.0 else (idx - a0 * stride).toDouble() / stride.toDouble()
            val baseline = anchorMedians[a0] + frac * (anchorMedians[a1] - anchorMedians[a0])
            (raw.toDouble() - baseline) / countsPerMv
        }
    }

    private fun formatOneDecimal(v: Double): String {
        val tenths = (v * 10.0).roundToInt()
        val whole = floor(tenths / 10.0).toInt()
        val rem = kotlin.math.abs(tenths % 10)
        return "$whole.$rem"
    }
}
