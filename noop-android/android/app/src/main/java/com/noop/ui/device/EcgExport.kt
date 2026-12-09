package com.noop.ui.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive
import com.noop.ecg.EcgClinicalPdfRenderer
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgExportFormatter
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.vitals.EcgExporter
import com.noop.vitals.MgEcgPipeline
import java.io.File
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

internal fun exportLocalStrip(
    uri: Uri?,
    directory: File,
    isLocal: (Uri) -> Boolean,
    open: (Uri) -> OutputStream?,
    delete: (Uri) -> Unit,
    render: (OutputStream) -> Unit,
): String? {
    if (uri == null) return null
    if (!isLocal(uri)) return "Choose device storage to export"
    var staged: File? = null
    try {
        staged = File.createTempFile("clasp-", ".tmp", directory)
        staged.outputStream().use(render)
        staged.inputStream().use { input ->
            (open(uri) ?: throw IOException("Document unavailable")).use { input.copyTo(it) }
        }
        return "Exported"
    } catch (e: Exception) {
        if (e !is IOException && e !is SecurityException) throw e
        try {
            delete(uri)
        } catch (cleanup: Exception) {
            if (cleanup is CancellationException) throw cleanup
            e.addSuppressed(cleanup)
        }
        throw e
    } finally {
        staged?.delete()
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

internal fun writeEdf(stream: OutputStream, buffer: EcgBuffer, startEpochMs: Long) {
    val rawCounts = DoubleArray(buffer.samples.size) { idx -> (buffer.samples[idx] ?: 0).toDouble() }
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
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(id) { mutableStateOf<String?>(null) }
    GooseSection(title = "Export", showBottomRule = false) {
        GoosePrimaryButton(
            text = "Share 25 mm/s PDF",
            onClick = {
                scope.launch {
                    status = try {
                        val pdfFile = withContext(Dispatchers.IO) {
                            runWithDetachedEcgDetail(archive, id) { detail ->
                                EcgClinicalPdfRenderer.writeCacheReportPdf(cacheDir = context.cacheDir, detail = detail, contextTags = contextTags, sampleRateHz = 100)
                            }
                        }
                        if (pdfFile == null) {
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
            modifier = Modifier.fillMaxWidth(),
        )
        StripFormat.entries.forEach { format ->
            val picker = rememberLauncherForActivityResult(remember(format) { LocalCreateDocument(format.mime) }) { uri ->
                if (uri != null) scope.launch {
                    status = try {
                        withContext(Dispatchers.IO) {
                            runWithDetachedEcgDetail(archive, id) { detail ->
                                val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, detail.samples)
                                exportLocalStrip(
                                    uri = uri,
                                    directory = context.cacheDir,
                                    isLocal = { isLocalAcquisitionDocument(context, it) },
                                    open = { context.contentResolver.openOutputStream(it, "wt") },
                                    delete = { DocumentsContract.deleteDocument(context.contentResolver, it) },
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
                    } catch (_: IOException) {
                        "Export failed"
                    } catch (_: SecurityException) {
                        "Document access expired"
                    }
                }
            }
            GooseRecordRow(title = format.label, subtitle = "Save to device storage", showChevron = false, onClick = { picker.launch(stripFilename(format.ext)) })
            GooseHairlineDivider()
        }
        status?.let {
            Text(
                text = it,
                style = GooseType.Caption.copy(color = if (it == "Exported" || it == "Ready to share") tokens.signalLabActive else tokens.contentSecondary),
            )
        }
    }
}
