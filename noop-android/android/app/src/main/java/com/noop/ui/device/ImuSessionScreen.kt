package com.noop.ui.device

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.data.mg.ImuArchive
import com.noop.data.mg.ImuEntry
import com.noop.mgcore.ImuReading
import com.noop.mgcore.ImuSafety
import com.noop.mgcore.ImuStage
import com.noop.mgcore.Manoeuvre
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun formatImuElapsed(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    return "%d:%02d:%02d".format(Locale.ROOT, safe / 3600L, (safe / 60L) % 60L, safe % 60L)
}

internal fun clampImuRateFraction(rateHz: Int, ceilingHz: Int = ImuReading.CEILING_HZ): Float {
    if (ceilingHz <= 0) return 0f
    return (rateHz.coerceIn(0, ceilingHz).toFloat() / ceilingHz.toFloat()).coerceIn(0f, 1f)
}

internal fun formatImuAutoStopLabel(minutes: Int): String =
    if (minutes < 60) "${minutes}m" else "${minutes / 60}h"

/** One status line while an IMU session records (or still has to stop), else the clasp ECG's; a tap opens the session. */
@Composable
internal fun GooseActiveCaptureStatus(ble: WhoopBleClient) {
    val tokens = GooseTheme.tokens
    val model by ble.imuSession.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    if (model.active || model.pending) {
        GooseStatusStrip(
            title = if (model.pending) "IMU stop pending" else "IMU · ${formatImuElapsed(model.elapsed)}",
            dotColor = if (model.pending) tokens.signalWarning else tokens.signalLabActive,
            actionLabel = "Open",
            onAction = { open = true },
        )
    } else {
        GooseEcgLiveStatus(ble)
    }
    if (open) GooseImuSessionScreen(ble) { open = false }
}

/**
 * IMU sessions: consent (off until turned on), the auto-stop limit, Record / Stop, the live arrival rate against the
 * 100 Hz target, movement figures, manoeuvre markers while recording, and the recorded sessions with export, prune
 * and delete.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseImuSessionScreen(ble: WhoopBleClient, dismiss: () -> Unit) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.IMU_CAPTURE)
    val controller = ble.imuSession
    val state by controller.state.collectAsStateWithLifecycle()
    val changes by controller.changes.collectAsStateWithLifecycle()
    val live by ble.state.collectAsStateWithLifecycle()
    val reserved by ble.capturePriority.reserved.collectAsStateWithLifecycle()
    val backgroundRetry by ble.backgroundHistoryReconnect.collectAsStateWithLifecycle(initialValue = false)
    val reconnectAction = live.captureReconnectAction(reserved, backgroundRetry)
    DisposableEffect(ble) { onDispose { ble.cancelCaptureReplacement(CaptureScreen.IMU) } }
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val prefs = remember(context) { PuffinExperiment.from(context) }
    var consent by remember { mutableStateOf(prefs.imuEnabled) }
    var minutes by rememberSaveable { mutableIntStateOf(30) }
    var entries by remember { mutableStateOf(emptyList<ImuEntry>()) }
    var revision by remember { mutableIntStateOf(0) }
    var delete by remember { mutableStateOf<ImuEntry?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    LaunchedEffect(changes, revision, live.connected, controller.deviceKey) {
        try {
            entries = controller.entries()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            message = "Archive unavailable"
        }
    }

    GooseModalSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = "IMU sessions",
        subtitle = "6-axis motion at 100 Hz, measured by the strap",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseStatusStrip(
                title = when {
                    state.pending -> "Stop pending"
                    state.active -> "Recording"
                    else -> "Standby"
                },
                detail = if (state.pending) "Waiting for the strap to confirm it stopped" else null,
                dotColor = when {
                    state.pending -> tokens.signalWarning
                    state.active -> tokens.signalLabActive
                    else -> tokens.contentTertiary
                },
                detailMaxLines = 2,
            )
            Text(
                text = formatImuElapsed(state.elapsed),
                style = GooseType.Headline.copy(color = if (state.pending) tokens.signalWarning else tokens.contentPrimary),
            )
            val hz = state.reading.rates.lastOrNull()
            GooseStatStrip(
                cells = listOf(
                    GooseStatCell(
                        "Rate", hz?.let { "$it Hz" } ?: "—",
                        valueColor = when {
                            hz == null -> tokens.contentTertiary
                            state.active && hz >= 80 -> tokens.signalLabActive
                            state.active -> tokens.signalWarning
                            else -> null
                        },
                    ),
                    GooseStatCell("Received", "${state.received}"),
                    GooseStatCell("Dropped", "${state.dropped}", valueColor = tokens.signalWarning.takeIf { state.dropped > 0 }),
                ),
            )
            GooseLiveWaveform(
                samples = state.reading.rates.map { it.toFloat() },
                color = tokens.signalLabActive,
                capacity = 30,
                range = 0f..ImuReading.CEILING_HZ.toFloat(),
            )
            Text("Arrival rate over 30 s · 0–${ImuReading.CEILING_HZ} Hz · target 100 Hz", style = GooseType.Caption)
            GooseStatStrip(
                cells = listOf(
                    GooseStatCell("Movement", state.reading.enmoMg?.let { "%.0f mg".format(Locale.ROOT, it) } ?: "—"),
                    GooseStatCell("Cadence", state.reading.cadencePerMin?.let { "%.0f /min".format(Locale.ROOT, it) } ?: "—"),
                ),
                showTopRule = false,
            )
            GooseSwitchRow(
                title = "Allow IMU capture",
                subtitle = if (consent) "On · records 6-axis motion at 100 Hz" else "Off · turn on to record",
                checked = consent,
                onCheckedChange = {
                    consent = it
                    prefs.imuEnabled = it
                    if (!it && state.active) controller.stop("Opted out")
                },
            )
            GooseSectionLabel(title = "Auto-stop after")
            GooseUnderlineTabs(
                items = ImuSafety.minutes.map { it to formatImuAutoStopLabel(it) },
                selected = minutes,
                // The limit is fixed once a session is recording or stopping.
                onSelect = { if (!state.active && !state.pending) minutes = it },
            )
            // A history transfer holds the link: offer a clean reconnect that puts the capture first.
            if (reconnectAction != CaptureReconnect.HIDDEN) {
                GooseStatusStrip(
                    title = "History transfer holds the strap link",
                    detail = if (reconnectAction == CaptureReconnect.PENDING) "Reconnect pending, waiting for a clean link" else "Reconnect to put the IMU capture first",
                    dotColor = tokens.signalWarning,
                    detailMaxLines = 2,
                )
                GooseGhostButton(
                    text = "Reconnect for capture",
                    onClick = { ble.reconnectForCapture(CaptureScreen.IMU) },
                    enabled = reconnectAction == CaptureReconnect.AVAILABLE,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            GoosePrimaryButton(
                text = "Record",
                onClick = { controller.start(minutes) },
                enabled = consent && !live.historyCaptureBlocked && live.encryptedBond && variant.isMG && !state.active && !state.pending,
                modifier = Modifier.fillMaxWidth(),
            )
            GooseGhostButton(text = "Stop", onClick = { controller.stop() }, enabled = state.active || state.pending, modifier = Modifier.fillMaxWidth())
            GooseGhostButton(text = "Return", onClick = dismiss, modifier = Modifier.fillMaxWidth())
            if (state.active) {
                GooseSectionLabel(title = "Manoeuvre markers")
                Manoeuvre.entries.forEach { kind ->
                    GooseGhostButton(text = kind.name, onClick = { controller.marker(kind) }, modifier = Modifier.fillMaxWidth())
                }
            }
            state.note?.let { Text(text = it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }

            val archived = remember(entries) { entries.filter { it.stage != ImuStage.OPEN } }
            GooseSectionLabel(title = "Recorded sessions", trailing = "${archived.size}")
            if (archived.isEmpty()) {
                GooseStatusStrip(title = "No sealed sessions", detail = "Completed IMU recordings appear here for verified export", detailMaxLines = 2)
            }
            archived.forEach { e ->
                key(e.id) {
                    val stage = listOfNotNull(e.stage.name.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }, "Partial".takeIf { e.partial })
                    GooseRecordRow(
                        title = dates.dayTime(Instant.ofEpochMilli(e.started), ZoneId.systemDefault()),
                        subtitle = listOfNotNull(
                            if (e.digest == null) "No sealed payload" else "SHA-256 ${e.digest.take(12)} · ${e.frames} s · ${e.dropped} dropped",
                            e.fault?.let { "Recovery: $it" },
                        ).joinToString(" · "),
                        subtitleMaxLines = 3,
                        subtitleColor = tokens.signalWarning.takeIf { e.fault != null || e.stage == ImuStage.CORRUPT },
                        trailingText = stage.joinToString(" · "),
                        trailingColor = when {
                            e.partial || e.stage == ImuStage.CORRUPT -> tokens.signalWarning
                            e.stage == ImuStage.EXPORTED -> tokens.signalLabActive
                            else -> tokens.contentSecondary
                        },
                        showChevron = false,
                    )
                    if (e.stage == ImuStage.SEALED || e.stage == ImuStage.EXPORTED) GooseImuExportActions(e, controller.archive) { revision++ }
                    if (e.stage == ImuStage.EXPORTED) {
                        GooseTextDoor(text = "Prune", onClick = {
                            scope.launch {
                                try {
                                    controller.archive.prune(e.id)
                                    revision++
                                } catch (ex: Exception) {
                                    if (ex is CancellationException) throw ex
                                    message = "Prune failed"
                                }
                            }
                        })
                    }
                    GooseTextDoor(text = "Delete", onClick = { delete = e })
                    GooseHairlineDivider()
                }
            }
            message?.let { Text(text = it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
        }
    }

    delete?.let { e ->
        GooseConfirmDialog(
            onDismissRequest = { delete = null },
            title = { Text("Delete this session?") },
            text = { Text("The local recording and its archive entry will be removed.") },
            confirmButton = {
                GooseTextDoor(text = "Delete", onClick = {
                    delete = null
                    scope.launch {
                        try {
                            controller.archive.delete(e.id)
                            revision++
                        } catch (ex: Exception) {
                            if (ex is CancellationException) throw ex
                            message = "Delete failed"
                        }
                    }
                })
            },
            dismissButton = { GooseTextDoor(text = "Keep", onClick = { delete = null }) },
        )
    }
}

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

/** Export one sealed session to a zip on device storage; the archive verifies the copy before it counts as exported. */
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
                        throw IOException(imuExportFailure(e) { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }, e)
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
    GooseTextDoor(text = "Export", onClick = {
        val name = String.format(Locale.ROOT, "%tY%<tm%<td_%<tH%<tM%<tS", Instant.ofEpochMilli(entry.started).atZone(ZoneOffset.UTC))
        picker.launch("goose_imu_$name.zip")
    })
    message?.let {
        Text(text = it, style = GooseType.Caption.copy(color = if (it == "Export verified") tokens.signalLabActive else tokens.contentSecondary))
    }
}
