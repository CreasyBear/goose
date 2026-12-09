package com.noop.ui.device

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.PuffinExperiment
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.PacketTone
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun strapPacketColor(tone: PacketTone): Color = when (tone) {
    PacketTone.VALUE -> GooseTheme.tokens.contentPrimary
    PacketTone.ZERO -> GooseTheme.tokens.contentTertiary
    PacketTone.UNKNOWN -> GooseTheme.tokens.signalWarning
}

@Composable
private fun timeBaseColor(tone: TimeBaseTone): Color = when (tone) {
    TimeBaseTone.SETTLED -> GooseTheme.tokens.contentPrimary
    TimeBaseTone.UNSETTLED -> GooseTheme.tokens.contentTertiary
    TimeBaseTone.WARNING -> GooseTheme.tokens.signalWarning
}

/**
 * Background connection and companion presence (the two switches this page owns), then the read-only state of the
 * strap gates. The gates themselves are switched in Diagnostics.
 */
@Composable
internal fun StrapSafetyStatus(viewModel: AppViewModel, hub: StrapHubState, sync: StrapSafetySyncSlice, bgServiceActive: Boolean) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val lastActivity = remember(hub.lastOffloadAttempt, sync, hub.ackEnabled) {
        GooseStrapHistory.lastSyncOrPeekRow(
            lastAttempt = hub.lastOffloadAttempt,
            lastSyncAt = sync.lastSyncAt,
            lastPeekAt = sync.lastPeekAt,
            ackEnabled = hub.ackEnabled,
            syncChunks = sync.syncChunksThisSession,
            decodedChunks = sync.decodedChunksThisSession,
        )
    }
    GooseSection(title = "Connection & safety", trailingDoor = if (hub.ackEnabled) "History ACK on" else "Peek only") {
        GooseSwitchRow(
            title = "Keep connected in background",
            subtitle = when {
                hub.backgroundConnection && bgServiceActive -> "Active · stops automatically when Bluetooth turns off"
                hub.backgroundConnection -> "On · starts on connect (stops when Bluetooth turns off)"
                else -> "Off · connects only while Goose is open"
            },
            checked = hub.backgroundConnection,
            onCheckedChange = hub.onBackgroundConnectionChange,
        )
        GooseHairlineDivider()
        GooseSwitchRow(
            title = "Companion presence",
            subtitle = hub.companionReadout.label,
            checked = hub.companionReadout.checked,
            enabled = hub.companionReadout.switchEnabled,
            onCheckedChange = { enable ->
                if (!enable) viewModel.disableCompanion() else context.findComponentActivity()?.let(viewModel::requestCompanionEnable)
            },
        )
        if (SamsungBackgroundSettings.visible()) GooseTextDoor(text = "Never sleeping apps", onClick = { SamsungBackgroundSettings.open(context) })
        GooseHairlineDivider()
        GooseKeyValueRow(key = "History ACK (23)", value = if (hub.ackEnabled) "On" else "Off · peek only", valueColor = if (hub.ackEnabled) tokens.signalWarning else tokens.contentSecondary)
        GooseKeyValueRow(key = "Strap setting writes", value = if (hub.strapWritesEnabled) "Allowed" else "Locked", valueColor = if (hub.strapWritesEnabled) tokens.signalWarning else tokens.contentSecondary)
        GooseKeyValueRow(key = "Unbonded offload", value = if (hub.unbondedOffloadEnabled) "On" else "Off", valueColor = if (hub.unbondedOffloadEnabled) tokens.signalWarning else tokens.contentTertiary)
        GooseKeyValueRow(key = "Clasp ECG", value = if (hub.ecgGateEnabled) "Allowed" else "Off", valueColor = if (hub.ecgGateEnabled) tokens.signalLabActive else tokens.contentTertiary)
        GooseKeyValueRow(key = "100 Hz IMU", value = if (hub.imuGateEnabled) "Allowed" else "Off", valueColor = if (hub.imuGateEnabled) tokens.signalLabActive else tokens.contentTertiary)
        GooseKeyValueRow(key = lastActivity.key, value = lastActivity.value, delta = lastActivity.delta, showRule = false)
        sync.lastSyncError?.let { Text("Error: $it", style = GooseType.Caption.copy(color = tokens.signalWarning)) }
    }
}

/** Battery refresh, the haptic test, the two log exports and the door to paired devices. */
@Composable
internal fun StrapUtilities(viewModel: AppViewModel, hub: StrapHubState, onOpenDevices: () -> Unit) {
    val initialFlags = remember(viewModel) { viewModel.live.value.let { it.connected to it.bonded } }
    val linkFlags by remember(viewModel) {
        viewModel.live.map { it.connected to it.bonded }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialFlags)
    val (connected, bonded) = linkFlags
    GooseSection(title = "Hardware utilities") {
        GooseRecordRow(
            title = "Refresh battery reading", subtitle = "Ask the strap for its battery level and voltage",
            showChevron = false, onClick = if (connected) ({ viewModel.getBattery() }) else null,
        )
        GooseHairlineDivider()
        GooseRecordRow(
            title = "Test strap haptic buzz", subtitle = "Runs the strap's vibration motor once",
            showChevron = false, onClick = if (connected && bonded) ({ viewModel.buzzStrapOnce() }) else null,
        )
        GooseHairlineDivider()
        GooseRecordRow(title = "Export strap log", subtitle = "Share the local diagnostics log", showChevron = false, onClick = hub.shareStrapLog)
        GooseHairlineDivider()
        GooseRecordRow(title = "Export link ledger", showChevron = false, onClick = hub.shareLinkLedger)
        GooseHairlineDivider()
        GooseRecordRow(title = "Manage paired devices", subtitle = "Pair, switch the active strap, or inspect the registry", onClick = onOpenDevices)
    }
}

/** What the strap said it is, and how well its clock agrees with the phone's. */
@Composable
internal fun StrapIdentityAndClock(hub: StrapHubState) {
    val tokens = GooseTheme.tokens
    val id = hub.identityReadout
    GooseSection(title = "Identity", trailingDoor = id.lastSeen) {
        GooseKeyValueRow(key = "Model", value = id.model.value, delta = id.model.sub.ifBlank { null })
        GooseKeyValueRow(key = "Hardware", value = id.hardware.value, delta = id.hardware.sub.ifBlank { null })
        GooseKeyValueRow(key = "Firmware", value = id.firmware.value, delta = id.firmware.sub.ifBlank { null })
        GooseKeyValueRow(key = "Serial", value = id.serial.value, delta = id.serial.sub.ifBlank { null })
        GooseKeyValueRow(key = "Pairing", value = id.pairing.value, delta = id.pairing.sub.ifBlank { null }, showRule = id.notes.isNotEmpty())
        id.notes.forEach { Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
    }
    val time = hub.timeBaseReadout
    val tones = hub.timeBaseTones
    val anyWarning = tones.offset == TimeBaseTone.WARNING || tones.rtt == TimeBaseTone.WARNING || tones.rr == TimeBaseTone.WARNING
    GooseSection(title = "Time base", trailingDoor = id.lastSeen) {
        GooseKeyValueRow(key = "Clock offset", value = time.offset.value, delta = time.offset.sub.ifBlank { null }, valueColor = timeBaseColor(tones.offset))
        GooseKeyValueRow(key = "Round trip", value = time.rtt.value, delta = time.rtt.sub.ifBlank { null }, valueColor = timeBaseColor(tones.rtt))
        hub.clockOffsetChange?.let { (change, span) ->
            GooseKeyValueRow(key = "Offset change", value = change, delta = "since the previous connect, $span")
        }
        GooseKeyValueRow(key = "R-R ratio", value = time.rr.value, valueColor = timeBaseColor(tones.rr), showRule = false)
        Text(tones.rrSub, style = GooseType.Caption.copy(color = if (tones.rr == TimeBaseTone.WARNING) tokens.signalWarning else tokens.contentTertiary))
        Text(tones.caption, style = GooseType.Caption.copy(color = if (anyWarning) tokens.signalWarning else tokens.contentSecondary))
    }
}

/** The last history download: whether it only read (peek) or also cleared the strap (ACK), and what came back. */
@Composable
internal fun StrapHistoryDetails(hub: StrapHubState, ackMode: Boolean) {
    val tokens = GooseTheme.tokens
    val h = hub.historyReadout
    GooseSection(title = "History", trailingDoor = h.trailing) {
        GooseKeyValueRow(key = "Mode", value = h.mode.value, delta = h.mode.sub.ifBlank { null }, valueColor = if (ackMode) tokens.signalWarning else tokens.contentPrimary)
        GooseKeyValueRow(key = "Decoded", value = h.decoded.value, delta = h.decoded.sub.ifBlank { null })
        GooseKeyValueRow(key = "Backlog", value = h.backlog.value, delta = h.backlog.sub.ifBlank { null })
        hub.memoryHeadroom?.let { m ->
            GooseKeyValueRow(
                key = "Strap memory",
                value = "${(m.usedFraction * 100).toInt()}% used",
                delta = "${m.usedPages} of ${m.capacityPages} pages",
                valueColor = if (m.nearWrap) tokens.signalWarning else tokens.contentPrimary,
            )
        }
        GooseKeyValueRow(key = "Served", value = h.served.value, delta = h.served.sub.ifBlank { null })
        GooseKeyValueRow(key = "Trim", value = h.trim.value, delta = h.trim.sub.ifBlank { null })
        GooseKeyValueRow(key = "End", value = h.end.value, delta = h.end.sub.ifBlank { null }, showRule = false)
        if (hub.memoryHeadroom?.nearWrap == true && !hub.ackEnabled) {
            Text(
                "The strap's memory is nearly full. Goose reads history without clearing it, so sync soon; " +
                    "what the strap does when it wraps is not yet known.",
                style = GooseType.Caption.copy(color = tokens.signalWarning),
            )
        }
    }
}

/**
 * #205: the one-time ECG raw-data write (119), confirmed by the owner and verified only by the 121 read-back. It still
 * needs strap setting writes allowed in Diagnostics; that switch, 120 and the HR broadcast key stay where they are.
 */
@Composable
internal fun StrapEcgRawDataGate(viewModel: AppViewModel, hub: StrapHubState) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val ble = viewModel.ble
    val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
    val report by ble.ecgRawDataGate.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    val ready = hub.link.bonded && variant.isMG && hub.strapWritesEnabled
    GooseSection(title = "Clasp ECG raw data", trailingDoor = report?.verdict?.label) {
        GooseRecordRow(
            title = "Turn on ECG raw data (119)",
            subtitle = when {
                !variant.isMG -> "Only a WHOOP MG has ECG electrodes"
                !hub.strapWritesEnabled -> "Needs strap setting writes allowed in Diagnostics"
                !hub.link.bonded -> "Connect and bond the strap first"
                else -> "One write, then a 121 read-back shows what the strap stored"
            },
            showChevron = false,
            onClick = if (ready) ({ confirming = true }) else null,
        )
        report?.let { Text(it.summary, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
    }
    if (confirming) {
        GooseConfirmDialog(
            onDismissRequest = { confirming = false },
            confirmButton = {
                GooseTextDoor(text = "Write", onClick = {
                    confirming = false
                    PuffinExperiment.from(context).ecgRawData = true
                    ble.setEcgRawDataGate(true)
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { confirming = false }) },
            title = { Text("Write ECG raw data to the strap?", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
            text = {
                Text(
                    "Goose sends one SET_DEVICE_CONFIG_VALUE (119) setting the MG's ECG raw-data flag, then reads it " +
                        "back with 121. It is stored on the strap until you turn it off in Diagnostics. Nothing is " +
                        "sent again on its own. Not a medical device.",
                    style = GooseType.Body,
                )
            },
        )
    }
}
