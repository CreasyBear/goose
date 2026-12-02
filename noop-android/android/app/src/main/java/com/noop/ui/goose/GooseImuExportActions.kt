package com.noop.ui.goose

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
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
import com.noop.data.mg.ImuArchive
import com.noop.data.mg.ImuEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The message for a failed export. A partial document the provider would not remove is named beside the
 * cause, because it stays visible in the wearer's folder. No export receipt exists on this path.
 */
internal fun imuExportFailure(cause: Exception, removePartial: () -> Boolean): String {
    val removed = try {
        removePartial()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }
    val reason = cause.message ?: "Export failed"
    return if (removed) reason else "$reason · the partial export file could not be removed"
}

@Composable
internal fun GooseImuExportActions(entry: ImuEntry, archive: ImuArchive, refreshed: () -> Unit) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember(entry.id) { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(LocalCreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    if (!isLocalAcquisitionDocument(context, uri)) throw IOException("Choose device storage")
                    val destination = SafExportPublicationDestination(context, uri)
                    try {
                        archive.export(entry.id, destination) { context.contentResolver.openInputStream(uri) }
                    } catch (e: Exception) {
                        throw IOException(
                            imuExportFailure(e) { DocumentsContract.deleteDocument(context.contentResolver, uri) },
                            e,
                        )
                    }
                }
                message = "Export verified"
                refreshed()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = e.message ?: "Export failed"
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GooseGhostButton(
            text = "Export",
            onClick = {
                val name = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
                    .withZone(ZoneOffset.UTC)
                    .format(Instant.ofEpochMilli(entry.started))
                picker.launch("goose_imu_$name.zip")
            },
            modifier = Modifier.heightIn(min = 48.dp),
        )
        message?.let {
            Text(
                text = it,
                style = GooseType.MonoCaption.copy(
                    color = if (it == "Export verified") tokens.signalLabActive else tokens.contentSecondary,
                ),
            )
        }
    }
}
