package com.noop.ingest

import android.content.Context
import android.net.Uri
import com.noop.core.CoreImport
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository

/** A WHOOP CSV export, zipped or one file of it. The core reads and stores it (Swift `WhoopExportImporter`, `WhoopImporter`). */
object WhoopCsvImporter {
    private const val WHOOP_DEVICE = "my-whoop"
    private const val SOURCE_LABEL = "WHOOP"

    @Suppress("UNUSED_PARAMETER")
    suspend fun importZip(context: Context, uri: Uri, repo: WhoopRepository, deviceId: String = WHOOP_DEVICE): ImportSummary =
        CoreImport.importFile(context, uri, CoreImport.Kind.WHOOP, deviceId, SOURCE_LABEL)
}
