package com.noop.ingest

import android.content.Context
import android.net.Uri
import com.noop.core.CoreImport
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository

/** An export that the user downloaded from Oura, Fitbit or Garmin. The core reads and stores it (Swift `WearableExportImporter`). */
object WearableExportImporter {
    enum class Brand(val sourceId: String, val label: String) {
        OURA("oura-import", "Oura"),
        FITBIT("fitbit-import", "Fitbit"),
        GARMIN("garmin-import", "Garmin"),
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun importExport(context: Context, uri: Uri, repo: WhoopRepository): ImportSummary =
        CoreImport.importFile(context, uri, CoreImport.Kind.WEARABLE, "", "Wearable export")
}
