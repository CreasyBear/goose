package com.noop.ui.device

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.WhoopConnectionService
import com.noop.ble.offload.OffloadMode
import com.noop.ui.AppViewModel
import com.noop.ui.WhoopMergeRunner
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.GooseLogic
import android.content.SharedPreferences
import androidx.compose.runtime.produceState
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseSwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun strapHubSubtitle(advertisingName: String?): String = advertisingName ?: "WHOOP strap"

internal fun strapHubStatusRight(truthBadge: String?, linkLabel: String): String =
    truthBadge?.takeIf { it.isNotBlank() } ?: linkLabel

internal fun strapHubPrimaryCtaLabel(
    truthActionLabel: String?,
    connected: Boolean,
    ackEnabled: Boolean,
    btExplicitlyOff: Boolean,
): String = when {
    btExplicitlyOff -> "Turn on Bluetooth"
    truthActionLabel != null -> truthActionLabel
    connected && ackEnabled -> "Sync now"
    connected -> "Peek sync"
    else -> "Connect"
}

internal fun strapHubShowsLinkRow(statusRight: String, linkLabel: String): Boolean =
    !statusRight.equals(linkLabel, ignoreCase = true)

/**
 * The Strap Hub: the strap's battery and how recently it synced, how much history is still on the strap, then its
 * battery alerts (the forecast lives here, under them), the doors to Wrist alerts and the other devices, the
 * connection and its switches, what the strap has proved it can do, its identity and clock, the history download,
 * the packets seen and the connection log. Nothing here changes what is sent to the strap.
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun GooseStrapHubScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenWristAlerts: (() -> Unit)? = null,
    onOpenDiagnostics: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val hub = rememberStrapHubState(viewModel)
    val initialConn = remember(viewModel) { StrapConnectionUiSlice.from(viewModel.live.value) }
    val conn by remember(viewModel) {
        viewModel.live.map(StrapConnectionUiSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialConn)
    val initialSync = remember(viewModel) { StrapSafetySyncSlice.from(viewModel.live.value) }
    val sync by remember(viewModel) {
        viewModel.live.map(StrapSafetySyncSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialSync)
    val truth by viewModel.strapOperationalTruth.collectAsStateWithLifecycle()
    val bgServiceActive by WhoopConnectionService.serviceActive.collectAsStateWithLifecycle()
    var showMergeSheet by remember { mutableStateOf(false) }
    var showAllLog by rememberSaveable { mutableStateOf(false) }
    val btExplicitlyOff = remember(conn.connected, conn.scanning, conn.statusNote, bgServiceActive) {
        val adapter = runCatching { (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter }.getOrNull()
        adapter != null && !adapter.isEnabled
    }
    val linkLabel = when {
        conn.connected -> conn.linkState
        conn.scanning -> "Scanning"
        btExplicitlyOff -> "Bluetooth off"
        else -> "Disconnected"
    }
    val canDisconnect = GooseLogic.canDisconnectStrap(conn.connected, conn.scanning, conn.bonded, bgServiceActive)
    val primaryEnabled = truth.action != null || conn.connected || btExplicitlyOff
    val ackMode = hub.lastOffloadAttempt?.mode == OffloadMode.ACK
    val shownLedger = hub.ledger.take(visibleConnectionLogCount(hub.ledger.size, showAllLog))
    val statusRight = strapHubStatusRight(truthBadge = truth.badge, linkLabel = linkLabel)
    val dates = rememberGooseDateFormats()
    val syncEpoch = sync.lastSyncAt ?: sync.lastPeekAt
    val fallbackTimeLabel = remember(hub.localProvenance, dates) {
        hub.localProvenance.formatFallbackTimeLabel(dates)
    }
    val syncOrImportStatus = remember(syncEpoch, hub.localProvenance, fallbackTimeLabel) {
        GooseSourceLabel.formatSyncOrImportStatus(
            lastSyncEpochSec = syncEpoch,
            nowEpochSec = System.currentTimeMillis() / 1000L,
            isImported = hub.localProvenance.isImported,
            fallbackTimeLabel = fallbackTimeLabel,
        )
    }

    val batteryAlerts by viewModel.batteryAlertsEnabled.collectAsStateWithLifecycle()
    // B5: one derived flow over the stored pref, never a copy seeded at start.
    val forecast by remember(viewModel, context) { batteryForecastFlow(context, viewModel.batteryAlertsEnabled) }
        .collectAsStateWithLifecycle(initialValue = BatteryForecastState(batteryAlerts, false))
    val ecgReport by viewModel.ble.ecgRawDataGate.collectAsStateWithLifecycle()
    val variant by viewModel.ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    // B8: when the 119 write is refused, the report clears with no word; the refusal is in the strap log.
    val ecgNotSent by produceState<String?>(null, ecgReport, variant.isMG) {
        if (ecgReport != null || !variant.isMG) { value = null; return@produceState }
        viewModel.ble.logRevision.debounce(500).collect {
            value = withContext(Dispatchers.Default) { ecgNotSentReason(viewModel.ble.exportLogLines()) }
        }
    }

    GoosePageShell(
        title = "Strap Hub",
        subtitle = strapHubSubtitle(conn.advertisingName),
        onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = "Battery",
                statusRight = statusRight,
                value = conn.batteryPctRounded?.toString() ?: "—",
                unit = if (conn.batteryPctRounded != null) "%" else null,
                comparison = syncOrImportStatus,
                contextLine = if (conn.charging == true) "Charging" else conn.packSocPctRounded?.let { "Battery pack $it%" },
                allowIntrinsicPlotHeight = true,
                plot = { slot ->
                    Column(slot) {
                        val backlogVal = hub.historyReadout.backlog.value
                        val backlogSub = hub.historyReadout.backlog.sub.takeUnless {
                            it == "—" || (backlogVal == "—" && it.equals("Unavailable", ignoreCase = true))
                        }
                        GooseKeyValueRow(key = "History still on strap", value = backlogVal, delta = backlogSub)
                        hub.backlogFraction?.let { left ->
                            GooseProportionTrack(shares = listOf(GooseProportionShare(left, if (ackMode) tokens.signalStrain else tokens.signalWarning)))
                        }
                        val useLocalProvenance = hub.historyReadout.mode.value == "—" &&
                            syncEpoch == null &&
                            hub.localProvenance.hasLocalHistory
                        GooseKeyValueRow(
                            key = "Last download",
                            value = if (useLocalProvenance) syncOrImportStatus else hub.historyReadout.mode.value,
                            delta = if (useLocalProvenance) null else hub.historyReadout.decoded.value.takeUnless { it == "—" },
                        )
                        conn.batteryMv?.let { mv ->
                            GooseKeyValueRow(key = "Voltage", value = GooseLogic.formatVoltageMv(mv))
                        }
                        GooseKeyValueRow(
                            key = "Wrist",
                            value = when (conn.wristThisLink) {
                                true -> "On wrist"
                                false -> "Off wrist"
                                null -> if (conn.connected && conn.worn) "On wrist" else "—"
                            },
                            showRule = false,
                        )
                    }
                },
                readout = {
                    GoosePrimaryButton(
                        text = strapHubPrimaryCtaLabel(
                            truthActionLabel = truth.action?.label,
                            connected = conn.connected,
                            ackEnabled = hub.ackEnabled,
                            btExplicitlyOff = btExplicitlyOff,
                        ),
                        enabled = primaryEnabled,
                        onClick = {
                            when {
                                truth.action != null -> truth.action?.let(viewModel::performOperationalAction)
                                btExplicitlyOff -> runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                                else -> viewModel.syncNow()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                source = conn.statusNote,
            )
        },
    ) {
        // The strap keeps history it was only shown, not told to release: say so before its memory fills.
        hub.historyReadout.peekFooter?.let { footer ->
            item(key = "backlog_warning") {
                GooseStatusStrip(title = "History is read without clearing the strap", detail = footer, dotColor = tokens.signalWarning, detailMaxLines = 3)
            }
        }
        item(key = "battery") {
            GooseSection(title = "Battery", trailingDoor = conn.batteryPctRounded?.let { "$it%" }) {
                GooseSwitchRow(
                    title = "Battery alerts",
                    subtitle = "Low and full strap battery",
                    checked = batteryAlerts,
                    onCheckedChange = viewModel::setBatteryAlertsEnabled,
                )
                GooseSwitchRow(
                    title = "Battery forecast",
                    subtitle = if (forecast.enabled) "Warn when the strap has about a day left" else "Needs battery alerts on",
                    checked = forecast.checked,
                    enabled = forecast.enabled,
                    onCheckedChange = viewModel::setPredictiveBatteryAlertsEnabled,
                )
            }
        }
        if (onOpenWristAlerts != null) item(key = "alerts") {
            GooseSection(title = "Alerts") {
                GooseRecordRow(title = "Wrist alerts", subtitle = "What buzzes the strap", onClick = onOpenWristAlerts)
            }
        }
        item(key = "devices") {
            GooseSection(title = "Devices") {
                GooseRecordRow(title = "Other wearables", onClick = onOpenDevices)
                if (onOpenDiagnostics != null) GooseRecordRow(title = "Diagnostics", onClick = onOpenDiagnostics)
            }
        }
        item(key = "connection") {
            GooseSection(title = "Connection") {
                val hasExtraConn = hub.drainReadout.source.value != "—" ||
                    hub.drainReadout.live.value != "—" ||
                    hub.drainReadout.passive.value != "—" ||
                    conn.historyLayoutVersion != null
                if (strapHubShowsLinkRow(statusRight = statusRight, linkLabel = linkLabel)) {
                    GooseKeyValueRow(key = "Link", value = linkLabel, showRule = hasExtraConn)
                }
                if (hub.drainReadout.source.value != "—") {
                    GooseKeyValueRow(key = "Battery reading", value = hub.drainReadout.source.value, delta = hub.drainReadout.source.sub.takeUnless { it == "—" })
                }
                if (hub.drainReadout.live.value != "—") {
                    GooseKeyValueRow(key = "Drain while live", value = hub.drainReadout.live.value, delta = hub.drainReadout.live.sub.takeUnless { it == "—" })
                }
                if (hub.drainReadout.passive.value != "—") {
                    GooseKeyValueRow(key = "Drain while idle", value = hub.drainReadout.passive.value, delta = hub.drainReadout.passive.sub.takeUnless { it == "—" }, showRule = conn.historyLayoutVersion != null)
                }
                conn.historyLayoutVersion?.let { ver ->
                    GooseKeyValueRow(key = "Memory format", value = "v$ver", showRule = false)
                }
                GooseGhostButton(
                    text = if (canDisconnect) "Disconnect" else "Pair / devices",
                    onClick = { if (canDisconnect) viewModel.disconnect() else onOpenDevices() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        val offer = hub.mergeOffer
        val merge = hub.mergeState
        if (offer?.needed == true || merge !is WhoopMergeRunner.State.Idle) item(key = "merge") {
            GooseSection(title = "One WHOOP entry") {
                val failed = merge as? WhoopMergeRunner.State.Failed
                val backupFailed = failed?.why == WhoopMergeRunner.Failure.BACKUP
                GooseStatusStrip(
                    title = when {
                        merge is WhoopMergeRunner.State.Working -> "Combining WHOOP history (${merge.moved} rows)"
                        backupFailed -> "Safety backup failed"
                        failed != null -> "Merge interrupted"
                        else -> "Duplicate WHOOP entries detected"
                    },
                    detail = when {
                        merge is WhoopMergeRunner.State.Working -> "Safety backup verified · safe to leave this screen"
                        backupFailed -> "Nothing was changed · retry to write the backup first"
                        failed != null -> "Completed parts are kept · retry to continue"
                        else -> "${offer?.keeperName ?: "Active WHOOP"} stays connected · a verified backup is written first"
                    },
                    dotColor = if (failed != null) tokens.signalWarning else tokens.signalStrain,
                    detailMaxLines = 2,
                    actionLabel = when {
                        merge is WhoopMergeRunner.State.Working -> null
                        failed != null -> "Retry"
                        else -> "Merge"
                    },
                    onAction = { showMergeSheet = true },
                )
            }
        }
        item(key = "mg_capability_ladder") { GooseMgCapabilityLadder(viewModel) }
        item(key = "safety") { StrapSafetyStatus(viewModel, hub, sync, bgServiceActive) }
        item(key = "ecg_raw_data") {
            Column {
                StrapEcgRawDataGate(viewModel, hub)
                // A "connect first" refusal is stale once the strap is connected and bonded.
                ecgNotSent?.takeUnless { conn.connected && conn.bonded && "connect and bond" in it }?.let {
                    Text(it, Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                        style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
            }
        }
        item(key = "utilities") { StrapUtilities(viewModel, hub, onOpenDevices) }
        item(key = "identity") { StrapIdentityAndClock(hub) }
        item(key = "history") { StrapHistoryDetails(hub, ackMode) }
        item(key = "packets") {
            GooseSection(title = "Packets", trailingDoor = hub.packetReadout.trailing) {
                hub.packetReadout.rows.forEach { row ->
                    GooseKeyValueRow(
                        key = "${if (row.child) "└ " else ""}${row.type} ${row.name}".trim(),
                        value = row.count,
                        delta = row.last,
                        valueColor = strapPacketColor(row.tone),
                    )
                }
            }
        }
        item(key = "connection_log_label") {
            GooseSection(title = "Connection log", trailingDoor = "${hub.ledger.size} events", showBottomRule = false) {
                if (hub.ledger.isEmpty()) GooseEmptyState(
                    title = "No link transitions yet",
                    reason = "Connect or pair your strap to log link events",
                    actionLabel = if (hub.link.connected) "Sync" else "Connect",
                    onAction = { if (hub.link.connected) viewModel.syncNow() else hub.requestConnect() },
                )
            }
        }
        itemsIndexed(items = shownLedger, key = { _, entry -> "ledger_${entry.seq}" }, contentType = { _, _ -> "ledger" }) { _, entry ->
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow(
                    title = entry.event,
                    subtitle = listOfNotNull("${entry.from} → ${entry.to}", entry.refused).joinToString(" · "),
                    subtitleMaxLines = 3,
                    subtitleColor = tokens.signalWarning.takeIf { entry.refused != null },
                    timeText = String.format(Locale.ROOT, "#%02d", entry.seq),
                    trailingText = "Refused".takeIf { entry.refused != null },
                    trailingColor = tokens.signalWarning,
                    showChevron = false,
                )
                GooseHairlineDivider()
            }
        }
        if (hub.ledger.size > CONNECTION_LOG_COLLAPSED_COUNT) item(key = "connection_log_toggle") {
            GooseTextDoor(
                text = if (showAllLog) "Latest $CONNECTION_LOG_COLLAPSED_COUNT" else "Show all (${hub.ledger.size})",
                onClick = { showAllLog = !showAllLog },
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
        }
    }

    if (showMergeSheet) {
        WhoopMergeConfirm(
            keeperName = hub.mergeOffer?.keeperName ?: hub.link.advertisingName ?: "WHOOP strap",
            onConfirmMerge = {
                showMergeSheet = false
                hub.startMergeBackup()
            },
            onDismiss = { showMergeSheet = false },
        )
    }
}

/** The Battery forecast row: usable only under Battery alerts, and on only when both are. */
internal data class BatteryForecastState(val enabled: Boolean, val checked: Boolean)

/** B5: the forecast row from the live Battery alerts flow and the stored forecast pref, both read as they change. */
internal fun batteryForecastFlow(context: Context, batteryAlerts: Flow<Boolean>): Flow<BatteryForecastState> =
    combine(batteryAlerts, predictiveBatteryPref(context)) { alerts, pref -> BatteryForecastState(alerts, alerts && pref) }

private fun predictiveBatteryPref(context: Context): Flow<Boolean> = callbackFlow {
    val prefs = NoopPrefs.of(context)
    fun read() = prefs.getBoolean(NoopPrefs.KEY_BATTERY_PREDICTIVE_ALERTS, true)
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == NoopPrefs.KEY_BATTERY_PREDICTIVE_ALERTS) trySend(read())
    }
    prefs.registerOnSharedPreferenceChangeListener(listener)
    trySend(read())
    awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
}.distinctUntilChanged()

/**
 * B8: why the last ECG raw-data write in this app session was not sent, in plain words, or null when the last attempt
 * went out (or there was none). Only ECG lines count: a command-gate refusal belongs to the ECG write only when the
 * ECG gate's own `writing` line is the newest config write before it, never to a Broadcast HR (#1061) write.
 */
internal fun ecgNotSentReason(lines: List<String>): String? {
    var refusal: String? = null
    for (line in lines.asReversed()) {
        if ("===== current app session" in line) return null
        if ("Broadcast HR" in line) { refusal = null; continue }
        val gate = line.substringAfter("ECG gate (#891): ", "")
        if (gate.isNotEmpty()) {
            return when {
                "ignored" in gate || gate.startsWith("the experiment is off") -> "Not sent: ${ecgRefusalWords(gate.substringBefore(" — "))}"
                gate.startsWith("writing") -> refusal?.let { "Not sent: ${ecgRefusalWords(it)}" }
                else -> null
            }
        }
        if (refusal == null) {
            for (marker in listOf("send(SET_DEVICE_CONFIG) refused by MgCommandGate at enqueue — ", "dropped SET_DEVICE_CONFIG at dispatch — ")) {
                line.substringAfter(marker, "").takeIf { it.isNotEmpty() }?.let { refusal = it.trim() }
            }
        }
    }
    return null
}

/** §9 A14: the gate's codes and log phrases as words a person reads; never the code itself. */
internal fun ecgRefusalWords(reason: String): String = when {
    "connect and bond" in reason || "encrypted-bond" in reason -> "connect and bond the strap first"
    "experiment is off" in reason -> "ECG raw data is off in Experimental settings"
    "WHOOP 5/MG strap" in reason || "wrong-family" in reason -> "this needs a WHOOP 5/MG strap"
    "attested" in reason || "mg-attestation" in reason -> "the strap has not identified itself as an MG"
    "already being verified" in reason -> "another strap setting is still being checked"
    "baseline-snapshot" in reason -> "the strap's current settings have not been saved yet, so nothing could be undone"
    "consent-not-armed" in reason -> "turn on Strap setting writes in Diagnostics"
    "device-swapped" in reason || "family-changed" in reason || "stale-link" in reason -> "the strap connection changed before it went out"
    else -> "the strap's safety checks refused it"
}

/** Combining duplicate strap entries writes a verified backup first; cancelling the backup changes nothing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhoopMergeConfirm(keeperName: String, onConfirmMerge: () -> Unit, onDismiss: () -> Unit) {
    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = "Combine duplicate WHOOP entries",
        subtitle = "Keep $keeperName connected",
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16)) {
            Text(
                "A verified safety backup is written before any row moves. If the backup fails or is cancelled, nothing is changed.",
                style = GooseType.Body,
            )
            GoosePrimaryButton(text = "Back up & merge", onClick = onConfirmMerge, modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S16))
            GooseGhostButton(text = "Cancel", onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S8))
        }
    }
}
