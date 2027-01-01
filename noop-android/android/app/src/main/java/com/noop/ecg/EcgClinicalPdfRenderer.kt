package com.noop.ecg

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.core.content.FileProvider
import com.noop.core.CoreEcg
import com.noop.mg.ecg.EcgPdfStripLayout
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.EcgAnalysis
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Clinical-scale **`25 mm/s · 10 mm/mV`** A4 Landscape (`842 × 595 pt`) Lead-I ECG PDF renderer
 * and `FileProvider` Share Sheet helper.
 *
 * Lives in `com.noop.ecg` (outside dark-mode Goose UI tokens) so physical warm-rose millimeter
 * paper (`#F7E3E0` `1 mm` minor rules, `#E8B4AE` `5 mm` major rules) and crisp charcoal `#141416`
 * waveform ink render faithfully onto white print sheets without violating `GoosePrimitives`.
 */
object EcgClinicalPdfRenderer {

    // Physical print-sheet ink constants (white clinical paper)
    private const val PAPER_BG_ARGB: Int = 0xFFFFFFFF.toInt()
    private const val MINOR_GRID_ARGB: Int = 0xFFF7E3E0.toInt()
    private const val MAJOR_GRID_ARGB: Int = 0xFFE8B4AE.toInt()
    private const val TRACE_INK_ARGB: Int = 0xFF141416.toInt()
    private const val MUTED_INK_ARGB: Int = 0xFF52525B.toInt()
    private const val RULE_INK_ARGB: Int = 0xFFD4D4D8.toInt()
    private const val RPEAK_TICK_ARGB: Int = 0xFF0F766E.toInt()
    private const val LEAD_OFF_WASH_ARGB: Int = 0x26D97706

    private val CAPTURE_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.US)
    private val FILE_TS_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    fun buildHeaderMetadata(
        detail: CoreEcg.Detail,
        parsedAnalysis: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis,
        poincare: EcgPoincareAnalysis.PoincareResult,
        contextTags: List<String> = emptyList(),
        sampleRateHz: Int = 100,
        zoneId: ZoneId = com.noop.domain.GooseSessionClocks.current().zone,
    ): EcgPdfStripLayout.HeaderMetadata = EcgPdfStripLayout.HeaderMetadata(
        recordingTitle = "GOOSE · LEAD I WRIST ECG RECORDING",
        capturedAtText = Instant.ofEpochSecond(detail.reading.startTs).atZone(zoneId).format(CAPTURE_TIME_FMT),
        wristLabel = when (detail.reading.wrist.trim().lowercase(Locale.US)) {
            "left" -> "LEFT WRIST"
            "right" -> "RIGHT WRIST"
            else -> "WRIST UNSPECIFIED"
        },
        sourceLabel = "WHOOP MG · R17 ${sampleRateHz} Hz · ${EcgHonestyContract.result(detail.reading.resultCode)}",
        meanHrText = if (parsedAnalysis.meanHrBpm > 0.0) "${parsedAnalysis.meanHrBpm.roundToInt()} bpm" else "—",
        meanRrText = if (poincare.meanNnMs > 0.0) "${poincare.meanNnMs.roundToInt()} ms" else "—",
        sdnnText = (parsedAnalysis.sdnnMs ?: poincare.sdnnMs.takeIf { poincare.rrIntervalsMs.size >= 2 })
            ?.let { "${it.roundToInt()} ms" } ?: "—",
        rmssdText = (parsedAnalysis.rmssdMs ?: poincare.rmssdMs.takeIf { poincare.rrIntervalsMs.size >= 2 })
            ?.let { "${it.roundToInt()} ms" } ?: "—",
        intervalsText = formatIntervalsLine(parsedAnalysis),
        rhythmSummaryText = poincare.summary.detail,
        contextTags = contextTags,
    )

    private fun formatIntervalsLine(parsed: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis): String? {
        val parts = ArrayList<String>(3)
        parsed.prMs?.let { parts.add("PR ${it.roundToInt()} ms") }
        parsed.qrsMs?.let { parts.add("QRS ${it.roundToInt()} ms") }
        parsed.qtcFridericiaMs?.let { parts.add("QTcF ${it.roundToInt()} ms") }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun renderToStream(
        out: OutputStream,
        detail: CoreEcg.Detail,
        parsedAnalysis: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis? = null,
        poincare: EcgPoincareAnalysis.PoincareResult? = null,
        signalAnalysis: EcgAnalysis? = null,
        contextTags: List<String> = emptyList(),
        sampleRateHz: Int = 100,
    ) {
        val safeHz = sampleRateHz.coerceAtLeast(1)
        val sig = signalAnalysis ?: EcgSignalAnalysis.analyze(
            EcgBuffer(safeHz, EcgHonestyContract.R17_RATE, detail.samples),
        )
        val effPoincare = poincare ?: EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(
            samples = detail.samples,
            sampleRateHz = safeHz,
            peaksMs = sig.peaks,
        )
        val effParsed = parsedAnalysis ?: CoreEcgAnalysisParser.parse(
            detail = detail,
            sampleRateHz = safeHz,
            fallbackSignal = sig,
            fallbackPoincare = effPoincare,
        )
        val header = buildHeaderMetadata(
            detail = detail,
            parsedAnalysis = effParsed,
            poincare = effPoincare,
            contextTags = contextTags,
            sampleRateHz = safeHz,
        )
        val pages = EcgPdfStripLayout.buildPages(
            samples = detail.samples,
            sampleRateHz = safeHz,
            rPeaksMs = sig.peaks,
            header = header,
        )

        val doc = PdfDocument()
        renderPagesLifecycle(
            pages = pages,
            startPage = { pageLayout ->
                val pageInfo = PdfDocument.PageInfo.Builder(
                    EcgPdfStripLayout.PAGE_WIDTH_PT_INT,
                    EcgPdfStripLayout.PAGE_HEIGHT_PT_INT,
                    pageLayout.pageNumber,
                ).create()
                doc.startPage(pageInfo)
            },
            drawPage = { page, pageLayout -> drawPage(page.canvas, pageLayout) },
            finishPage = { page -> doc.finishPage(page) },
            writeOut = { doc.writeTo(out) },
            closeDocument = { doc.close() },
        )
    }

    internal inline fun <P> renderPagesLifecycle(
        pages: List<EcgPdfStripLayout.PageLayout>,
        startPage: (EcgPdfStripLayout.PageLayout) -> P,
        drawPage: (P, EcgPdfStripLayout.PageLayout) -> Unit,
        finishPage: (P) -> Unit,
        writeOut: () -> Unit,
        closeDocument: () -> Unit,
    ) {
        try {
            for (pageLayout in pages) {
                val page = startPage(pageLayout)
                try {
                    drawPage(page, pageLayout)
                } finally {
                    finishPage(page)
                }
            }
            writeOut()
        } finally {
            closeDocument()
        }
    }

    internal fun reportPdfFilename(
        startTs: Long,
        readingId: String,
        zoneId: ZoneId = com.noop.domain.GooseSessionClocks.current().zone,
    ): String {
        val safeTs = Instant.ofEpochSecond(startTs)
            .atZone(zoneId)
            .format(FILE_TS_FMT)
        val cleanPrefix = readingId.filter { it.isLetterOrDigit() }.take(6)
        val hashSuffix = String.format(Locale.ROOT, "%04x", readingId.hashCode() and 0xFFFF)
        val idTag = if (cleanPrefix.isNotEmpty()) "$cleanPrefix-$hashSuffix" else hashSuffix
        return "goose-ecg-$safeTs-$idTag.pdf"
    }

    /** Writes the calibrated PDF into `cacheDir/reports/goose-ecg-<timestamp>-<id>.pdf` for FileProvider sharing. */
    fun writeCacheReportPdf(
        cacheDir: File,
        detail: CoreEcg.Detail,
        parsedAnalysis: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis? = null,
        poincare: EcgPoincareAnalysis.PoincareResult? = null,
        contextTags: List<String> = emptyList(),
        sampleRateHz: Int = 100,
    ): File {
        val reportsDir = File(cacheDir, "reports")
        if (!reportsDir.isDirectory) {
            reportsDir.mkdirs()
        }
        val pdfFile = File(reportsDir, reportPdfFilename(detail.reading.startTs, detail.reading.id))
        pdfFile.outputStream().use { stream ->
            renderToStream(
                out = stream,
                detail = detail,
                parsedAnalysis = parsedAnalysis,
                poincare = poincare,
                contextTags = contextTags,
                sampleRateHz = sampleRateHz,
            )
        }
        pruneCachedReportPdfs(reportsDir, keepFile = pdfFile, maxFiles = 8)
        return pdfFile
    }

    internal fun pruneCachedReportPdfs(
        reportsDir: File,
        keepFile: File? = null,
        maxFiles: Int = 8,
    ) {
        val existing = reportsDir.listFiles { f ->
            f.isFile && f.name.startsWith("goose-ecg-") && f.name.endsWith(".pdf")
        } ?: return
        if (existing.size <= maxFiles) return
        val sortedNewestFirst = existing.sortedByDescending { it.lastModified() }
        for (idx in maxFiles until sortedNewestFirst.size) {
            val candidate = sortedNewestFirst[idx]
            if (keepFile == null || candidate.absolutePath != keepFile.absolutePath) {
                candidate.delete()
            }
        }
    }

    internal fun buildShareChooserIntentForUri(
        uri: Uri,
        isActivityContext: Boolean,
    ): Intent {
        val sharedClip = ClipData.newRawUri("Lead I ECG PDF", uri)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = sharedClip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Share Lead I ECG Strip").apply {
            clipData = sharedClip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!isActivityContext) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /** Builds the FileProvider ACTION_SEND chooser Intent for an already-rendered PDF file. */
    fun buildShareChooserIntent(context: Context, pdfFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            pdfFile,
        )
        return buildShareChooserIntentForUri(
            uri = uri,
            isActivityContext = context is Activity,
        )
    }

    /** Writes the PDF to `cacheDir/reports/` and opens Android's system Share Sheet via `FileProvider`. */
    fun shareClinicalPdf(
        context: Context,
        detail: CoreEcg.Detail,
        parsedAnalysis: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis? = null,
        poincare: EcgPoincareAnalysis.PoincareResult? = null,
        contextTags: List<String> = emptyList(),
        sampleRateHz: Int = 100,
    ) {
        val pdfFile = writeCacheReportPdf(
            cacheDir = context.cacheDir,
            detail = detail,
            parsedAnalysis = parsedAnalysis,
            poincare = poincare,
            contextTags = contextTags,
            sampleRateHz = sampleRateHz,
        )
        context.startActivity(buildShareChooserIntent(context, pdfFile))
    }

    private fun drawPage(canvas: Canvas, page: EcgPdfStripLayout.PageLayout) {
        val bgPaint = Paint().apply {
            color = PAPER_BG_ARGB
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, page.pageWidthPt, page.pageHeightPt, bgPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TRACE_INK_ARGB
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED_INK_ARGB
            textSize = 8.2f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
        val metricValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TRACE_INK_ARGB
            textSize = 8.8f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RULE_INK_ARGB
            strokeWidth = 0.6f
        }

        // Header block (12..34 mm)
        val leftX = page.leftMarginPt
        val rightX = page.rightMarginPt
        val h = page.header
        val yTitle = page.headerTopPt + 10f
        canvas.drawText(h.recordingTitle, leftX, yTitle, titlePaint)
        val pageStamp = if (page.totalPages > 1) {
            "${h.capturedAtText} · PAGE ${page.pageNumber}/${page.totalPages}"
        } else {
            h.capturedAtText
        }
        val stampW = metaPaint.measureText(pageStamp)
        canvas.drawText(pageStamp, rightX - stampW, yTitle, metaPaint)

        val ySub = yTitle + 13f
        val subLine = buildString {
            append("${h.wristLabel}   ·   ${h.sourceLabel}")
            if (h.contextTags.isNotEmpty()) {
                append("   ·   ")
                append(h.contextTags.joinToString(" · "))
            }
        }
        canvas.drawText(subLine, leftX, ySub, metaPaint)

        val yStats = ySub + 14f
        val intervalsLine = h.intervalsText
        val statsLine = buildString {
            append("MEAN HR ${h.meanHrText}    MEAN R-R ${h.meanRrText}    SDNN ${h.sdnnText}    RMSSD ${h.rmssdText}")
            if (!intervalsLine.isNullOrBlank()) {
                append("    ·    ")
                append(intervalsLine)
            }
        }
        canvas.drawText(statsLine, leftX, yStats, metricValuePaint)

        val rhythmSummary = h.rhythmSummaryText
        if (!rhythmSummary.isNullOrBlank()) {
            val sumW = metaPaint.measureText(rhythmSummary)
            if (leftX + metricValuePaint.measureText(statsLine) + 20f < rightX - sumW) {
                canvas.drawText(rhythmSummary, rightX - sumW, yStats, metaPaint)
            }
        }
        canvas.drawLine(leftX, page.headerBottomPt - 2f, rightX, page.headerBottomPt - 2f, rulePaint)

        // Grid, calibration pulse, R-peak ticks, lead-off spans, and Lead-I trace
        val minorGridPaint = Paint().apply {
            color = MINOR_GRID_ARGB
            strokeWidth = 0.35f
            style = Paint.Style.STROKE
        }
        val majorGridPaint = Paint().apply {
            color = MAJOR_GRID_ARGB
            strokeWidth = 0.70f
            style = Paint.Style.STROKE
        }
        val gutterRulePaint = Paint().apply {
            color = MAJOR_GRID_ARGB
            strokeWidth = 0.65f
            pathEffect = DashPathEffect(floatArrayOf(2.5f, 2.5f), 0f)
        }
        val leadOffPaint = Paint().apply {
            color = LEAD_OFF_WASH_ARGB
            style = Paint.Style.FILL
        }
        val rTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RPEAK_TICK_ARGB
            strokeWidth = 1.0f
        }
        val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TRACE_INK_ARGB
            strokeWidth = 0.95f
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val rowLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED_INK_ARGB
            textSize = 7.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        for (row in page.rows) {
            canvas.drawText("1 mV", row.gridLeftPt + 2f, row.labelBaselineYPt, rowLabelPaint)
            canvas.drawText("LEAD I · ${row.timeRangeLabel}", row.traceLeftPt, row.labelBaselineYPt, rowLabelPaint)

            // 1 mm minor grid lines
            for (x in row.minorVerticalXsPt) {
                canvas.drawLine(x, row.gridTopPt, x, row.gridBottomPt, minorGridPaint)
            }
            for (y in row.minorHorizontalYsPt) {
                canvas.drawLine(row.gridLeftPt, y, row.gridRightPt, y, minorGridPaint)
            }
            // 5 mm major grid lines
            for (x in row.majorVerticalXsPt) {
                canvas.drawLine(x, row.gridTopPt, x, row.gridBottomPt, majorGridPaint)
            }
            for (y in row.majorHorizontalYsPt) {
                canvas.drawLine(row.gridLeftPt, y, row.gridRightPt, y, majorGridPaint)
            }
            // Separator rule between 1 mV cal gutter and t=0 trace start
            canvas.drawLine(row.traceLeftPt, row.gridTopPt, row.traceLeftPt, row.gridBottomPt, gutterRulePaint)

            // Lead-off / dropout spans
            for ((x0, x1) in row.leadOffSpansPt) {
                canvas.drawRect(x0, row.gridTopPt, x1, row.gridBottomPt, leadOffPaint)
            }

            // R-peak top markers
            for (rx in row.rPeakTicksXsPt) {
                canvas.drawLine(rx, row.gridTopPt + 1f, rx, row.gridTopPt + 6f, rTickPaint)
            }

            // 1.0 mV x 0.20 s square calibration pulse
            if (row.calibrationPulsePts.size >= 2) {
                val calPath = Path()
                calPath.moveTo(row.calibrationPulsePts[0].x, row.calibrationPulsePts[0].y)
                for (i in 1 until row.calibrationPulsePts.size) {
                    calPath.lineTo(row.calibrationPulsePts[i].x, row.calibrationPulsePts[i].y)
                }
                canvas.drawPath(calPath, tracePaint)
            }

            // Continuous gap-aware Lead-I waveform segments (strict 10 mm/mV, 25 mm/s)
            for (seg in row.traceSegmentsPts) {
                if (seg.isEmpty()) continue
                if (seg.size == 1) {
                    canvas.drawCircle(seg[0].x, seg[0].y, 0.8f, tracePaint)
                } else {
                    val path = Path()
                    path.moveTo(seg[0].x, seg[0].y)
                    for (i in 1 until seg.size) {
                        path.lineTo(seg[i].x, seg[i].y)
                    }
                    canvas.drawPath(path, tracePaint)
                }
            }
        }

        // Footer honesty & calibration disclosure (190..202 mm)
        canvas.drawLine(leftX, page.footerTopPt - 4f, rightX, page.footerTopPt - 4f, rulePaint)
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED_INK_ARGB
            textSize = 6.9f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val maxWidthPt = rightX - leftX
        val wrappedLines = wrapTextToWidth(page.footerDisclosure, footerPaint, maxWidthPt)
        var fy = page.footerTopPt + 6f
        for (line in wrappedLines) {
            canvas.drawText(line, leftX, fy, footerPaint)
            fy += 9.2f
        }
    }

    private fun wrapTextToWidth(text: String, paint: Paint, maxWidthPt: Float): List<String> {
        val words = text.split(" ")
        val lines = ArrayList<String>(2)
        val cur = StringBuilder()
        for (w in words) {
            val candidate = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(candidate) <= maxWidthPt || cur.isEmpty()) {
                cur.clear()
                cur.append(candidate)
            } else {
                lines.add(cur.toString())
                cur.clear()
                cur.append(w)
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())
        return lines
    }
}
