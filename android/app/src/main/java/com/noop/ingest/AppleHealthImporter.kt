package com.noop.ingest

import android.content.Context
import android.net.Uri
import com.noop.core.CoreImport
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository

/**
 * Thin Android facade over Swift [CoreImport] (`StrandImport/AppleHealthImporter.swift`).
 */
object AppleHealthImporter {

    const val SOURCE_LABEL = "Apple Health"
    const val DEFAULT_DEVICE_ID = "apple-health"

    @Suppress("UNUSED_PARAMETER")
    suspend fun importExport(
        context: Context,
        uri: Uri,
        repo: WhoopRepository,
        deviceId: String = DEFAULT_DEVICE_ID,
    ): ImportSummary =
        CoreImport.importFile(context, uri, CoreImport.Kind.APPLE_HEALTH, deviceId, SOURCE_LABEL)
}
