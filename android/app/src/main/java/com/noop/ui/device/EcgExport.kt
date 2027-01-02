package com.noop.ui.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreEcg
import com.noop.data.export.ChosenDocument
import com.noop.data.export.exportFailed
import com.noop.data.mg.ClaspEcgArchive
import com.noop.ecg.EcgClinicalPdfRenderer
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgExportFormatter
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.vitals.EcgExporter
import com.noop.vitals.MgEcgPipeline
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment

internal enum class StripFormat(val label: String, val mime: String, val ext: String) {
    PDF("PDF", "application/pdf", "pdf"),
    EDF("EDF+", "application/octet-stream", "edf"),
    WFDB("WFDB", "application/zip", "zip"),
    CSV("CSV", "text/csv", "csv"),
}

internal class LocalCreateDocument(mime: String) : ActivityResultContracts.CreateDocument(mime) {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal fun stripFilename(ext: String, date: Date = Date()): String =
    "goose_clasp_ecg_" + String.format(Locale.ROOT, "%tY%<tm%<td_%<tH%<tM", date) + "." + ext

/** Writes the strip to the document the user chose. It is drawn whole before that document is opened ([ChosenDocument]). */
internal fun exportLocalStrip(
    uri: Uri?,
    isLocal: (Uri) -> Boolean,
    document: (Uri) -> ChosenDocument,
    render: (OutputStream) -> Unit,
): String? {
    if (uri == null) return null
    if (!isLocal(uri)) return "Choose device storage to export"
    return document(uri).write { out ->
        ByteArrayOutputStream().also(render).writeTo(out)
        "Exported"
    }
}

internal suspend fun <R> runWithDetachedEcgDetail(
    archive: ClaspEcgArchive,
    id: String,
    render: suspend (CoreEcg.Detail) -> R,
): R? {
    val detail = archive.withReading(id) { it } ?: return null
    return render(detail)
}

internal fun writeWfdb(stream: OutputStream, buffer: EcgBuffer) {
    ZipOutputStream(stream).use { zip ->
        zip.putNextEntry(ZipEntry("clasp.hea"))
        zip.write(EcgExportFormatter.wfdbHeader("clasp", buffer).toByteArray())
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("clasp.dat"))
        for (sample in buffer.samples) {
            val v = sample ?: Int.MIN_VALUE
            repeat(4) { zip.write(v ushr (it * 8)) }
        }
        zip.closeEntry()
    }
}

/** A sample the strap never sent goes out as "not measured" ([EcgExporter.exportEdf]), never as a zero. */
internal fun writeEdf(stream: OutputStream, buffer: EcgBuffer, startEpochMs: Long) {
    val rawCounts = DoubleArray(buffer.samples.size) { idx -> buffer.samples[idx]?.toDouble() ?: Double.NaN }
    val edfBytes = EcgExporter.exportEdfFromRawCounts(
        rawCounts = rawCounts,
        sampleRateHz = buffer.hz.toDouble(),
        startEpochMs = startEpochMs,
        countsPerMv = null,
        rateProvenance = MgEcgPipeline.RateProvenance.EMPIRICALLY_MEASURED,
    )
    stream.write(edfBytes)
}


/** Share the 25 mm/s PDF, or save the strip to device storage as PDF, EDF+, WFDB or CSV. */
@Composable
internal fun GooseEcgExportActions(
    id: String,
    archive: ClaspEcgArchive,
    contextTags: List<String> = emptyList(),
) {
    if (ecgInSample()) {
        CoreText("Export is unavailable in Sample.", size = 14, color = GooseTheme.colors.contentSecondary)
        return
    }
    val colors = GooseTheme.colors
    val context = LocalContext.current
    val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
    val generation = remember(id, admission) { admission?.currentGeneration() }
    fun canExport(): Boolean = !ecgSampleActive(context) && admission != null &&
        generation != null && admission.isGenerationCurrent(generation)
    val scope = rememberCoroutineScope()
    var status by remember(id) { mutableStateOf<String?>(null) }
    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText("Export", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        GooseCoreActionPill(
            label = "Share 25 mm/s PDF",
            solid = true,
            onClick = {
                if (canExport()) scope.launch {
                    status = try {
                        val pdfFile = withContext(Dispatchers.IO) {
                            runWithDetachedEcgDetail(archive, id) { detail ->
                                if (!canExport()) return@runWithDetachedEcgDetail null
                                EcgClinicalPdfRenderer.writeCacheReportPdf(cacheDir = context.cacheDir, detail = detail, contextTags = contextTags, sampleRateHz = 100)
                            }
                        }
                        if (pdfFile == null || !canExport()) {
                            "Strip unavailable"
                        } else {
                            context.startActivity(EcgClinicalPdfRenderer.buildShareChooserIntent(context, pdfFile))
                            "Ready to share"
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        "Share failed"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        StripFormat.entries.forEach { format ->
            val picker = rememberLauncherForActivityResult(remember(format) { LocalCreateDocument(format.mime) }) { uri ->
                if (uri != null && canExport()) scope.launch {
                    status = try {
                        withContext(Dispatchers.IO) {
                            runWithDetachedEcgDetail(archive, id) { detail ->
                                if (!canExport()) return@runWithDetachedEcgDetail null
                                val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, detail.samples)
                                exportLocalStrip(
                                    uri = uri,
                                    isLocal = { isLocalAcquisitionDocument(context, it) },
                                    document = {
                                        if (!canExport()) throw SecurityException("Source changed")
                                        ChosenDocument(context, it)
                                    },
                                ) { out ->
                                    when (format) {
                                        StripFormat.CSV -> out.write(EcgExportFormatter.csv(buffer).toByteArray())
                                        StripFormat.WFDB -> writeWfdb(out, buffer)
                                        StripFormat.EDF -> writeEdf(out, buffer, detail.reading.startTs * 1000L)
                                        StripFormat.PDF -> EcgClinicalPdfRenderer.renderToStream(out = out, detail = detail, contextTags = contextTags, sampleRateHz = buffer.hz)
                                    }
                                }
                            } ?: "Strip unavailable"
                        }
                    } catch (e: IOException) {
                        exportFailed("Export failed", e)
                    } catch (_: SecurityException) {
                        "Document access expired"
                    }
                }
            }
            GooseCoreNavRow(title = format.label, subtitle = "Save to device storage", onClick = { if (canExport()) picker.launch(stripFilename(format.ext)) })
        }
        status?.let {
            CoreText(
                text = it,
                size = 12,
                color = if (it == "Exported" || it == "Ready to share") colors.signalLabActive else colors.contentSecondary,
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            )
        }
    }}
}
