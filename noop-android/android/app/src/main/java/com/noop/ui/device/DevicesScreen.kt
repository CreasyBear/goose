package com.noop.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.ble.SourceCoordinator
import com.noop.ui.AppViewModel
import com.noop.ui.LiveConsoleReadout
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.displayName
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.rememberRequestScan
import com.noop.ui.whoopPairedRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A device action that asks first. */
private class DeviceConfirm(val title: String, val body: String, val confirmLabel: String, val run: suspend () -> Unit)

/**
 * Paired devices: the active strap's battery and sync recency, every paired and archived device with its actions
 * (set active, rename, archive, delete its data, forget), pairing a new WHOOP strap, and the door to data sources.
 */
@Composable
fun GooseDevicesScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDataSources: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val ouraBatteryPct by viewModel.ouraBatteryPct.collectAsStateWithLifecycle()
    val strapQuestion by viewModel.strapChoice.collectAsStateWithLifecycle()
    val discoveredWhoops by viewModel.discoveredWhoops.collectAsStateWithLifecycle()
    var devices by remember { mutableStateOf<List<PairedDeviceRow>?>(null) }
    var showPairing by remember { mutableStateOf(false) }
    var pairModel by remember { mutableStateOf<WhoopModel?>(null) }
    var replaceExistingWhoop by remember { mutableStateOf(true) }
    var confirm by remember { mutableStateOf<DeviceConfirm?>(null) }
    var renameTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }
    var renameInput by remember { mutableStateOf("") }

    fun reloadDevices() {
        scope.launch {
            devices = try {
                viewModel.pairedDevices()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                devices.orEmpty()
            }
        }
    }
    LaunchedEffect(Unit) { reloadDevices() }
    val startWhoopScan = rememberRequestScan { pairModel?.let { viewModel.presentWhoopScan(it) } }
    DisposableEffect(Unit) { onDispose { viewModel.stopWhoopScan() } }
    fun closePairing() {
        viewModel.stopWhoopScan()
        showPairing = false
        pairModel = null
    }
    fun ask(title: String, body: String, label: String, run: suspend () -> Unit) {
        confirm = DeviceConfirm(title, body, label, run)
    }

    val allDevices = devices.orEmpty()
    val activeList = allDevices.filter { it.status != DeviceStatus.archived.name }
    val archivedList = allDevices.filter { it.status == DeviceStatus.archived.name }
    val hasPairedWhoop = activeList.any { SourceCoordinator.isWhoop(it) && !it.peripheralId.isNullOrEmpty() }
    val activeDevice = activeList.firstOrNull { it.status == DeviceStatus.active.name }
    fun batteryOf(device: PairedDeviceRow): Int? = if (device.status == DeviceStatus.active.name && live.connected) {
        LiveConsoleReadout.batteryPercent(activeIsWhoop = SourceCoordinator.isWhoop(device), whoopPct = live.batteryPct, ringPct = ouraBatteryPct)
    } else null

    GoosePageShell(
        title = "Paired devices",
        subtitle = if (devices == null) "Loading" else "${activeList.size} paired",
        onBack = {
            viewModel.stopWhoopScan()
            onBack()
        },
        major = {
            GooseMajorInstrument(
                kicker = activeDevice?.let { displayName(it) } ?: "No active device",
                statusRight = when {
                    activeDevice == null -> null
                    live.connected && live.pairingHint != null -> "Bond refused"
                    live.connected -> "Live"
                    else -> "Not connected"
                },
                value = activeDevice?.let { batteryOf(it) }?.toString() ?: "—",
                unit = "%",
                comparison = GooseSourceLabel.formatSyncRecency(live.lastSyncAt ?: live.lastPeekAt, System.currentTimeMillis() / 1000L, null),
                contextLine = live.pairingHint,
                plot = { slot ->
                    Column(slot) {
                        live.reconnectGuide?.let { guide ->
                            GooseStatusStrip(title = "Reconnect guidance", detail = guide, dotColor = tokens.signalWarning, detailMaxLines = 4)
                        }
                        if (strapQuestion != null) StrapChoicePrompt(viewModel)
                        if (devices != null && activeList.isEmpty()) {
                            GooseStatusStrip(title = "No strap paired", detail = "Pair a WHOOP 4.0 or 5.0 / MG strap over Bluetooth", detailMaxLines = 2)
                        }
                    }
                },
                readout = {
                    GoosePrimaryButton(
                        text = if (showPairing) "Hide WHOOP scanner" else "Pair WHOOP strap",
                        onClick = { if (showPairing) closePairing() else showPairing = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
            )
        },
    ) {
        if (showPairing) item(key = "pairing") {
            WhoopPairing(
                selectedModel = pairModel,
                scanning = live.scanning,
                hasPairedWhoop = hasPairedWhoop,
                replaceExistingWhoop = replaceExistingWhoop,
                discovered = discoveredWhoops,
                onSelectModel = { chosen ->
                    pairModel = chosen
                    startWhoopScan()
                },
                onReplaceChanged = { replaceExistingWhoop = it },
                onRescan = startWhoopScan,
                onPickStrap = { strap ->
                    val chosen = pairModel ?: return@WhoopPairing
                    viewModel.stopWhoopScan()
                    viewModel.registerWhoopInBackground(
                        device = whoopPairedRow(strap, chosen, System.currentTimeMillis() / 1000L),
                        replaces = replaceExistingWhoop || !hasPairedWhoop,
                        makeActive = true,
                    )
                    showPairing = false
                    pairModel = null
                    reloadDevices()
                },
                onClose = ::closePairing,
            )
        }
        item(key = "paired") {
            GooseSection(title = "Active & paired", trailingDoor = if (devices == null) "Loading" else "${activeList.size}") {
                if (devices == null) GooseStatusStrip(title = "Reading paired devices", detail = "Loading the local device registry")
                activeList.forEachIndexed { idx, device ->
                    if (idx > 0) GooseHairlineDivider()
                    val isActive = device.status == DeviceStatus.active.name
                    val isLive = isActive && live.connected
                    val bondRefused = isLive && live.pairingHint != null
                    var open by rememberSaveable(device.id) { mutableStateOf(false) }
                    GooseRecordRow(
                        title = displayName(device),
                        subtitle = listOfNotNull(
                            when {
                                bondRefused -> "Bond refused"
                                isLive -> "Active · Live"
                                isActive -> "Active"
                                else -> "Paired"
                            },
                            batteryOf(device)?.let { "$it%" },
                            device.peripheralId?.takeIf { it.isNotBlank() }?.takeLast(8),
                        ).joinToString(" · "),
                        subtitleColor = tokens.signalWarning.takeIf { bondRefused },
                        leadingDotColor = when {
                            bondRefused -> tokens.signalWarning
                            isLive -> tokens.signalRecoveryHigh
                            isActive -> tokens.signalStrain
                            else -> tokens.contentTertiary
                        },
                        expanded = open,
                        onClick = { open = !open },
                    )
                    if (isActive && !live.pairingHint.isNullOrBlank()) Text(live.pairingHint!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
                    if (open) {
                        val name = displayName(device)
                        if (!isActive) GooseTextDoor(text = "Set as active", onClick = {
                            ask("Set active device", "Switch active streaming and attribution to $name.", "Set active") { viewModel.setActiveDevice(device.id) }
                        })
                        GooseTextDoor(text = "Rename", onClick = {
                            renameTarget = device
                            renameInput = device.nickname.orEmpty()
                        })
                        GooseTextDoor(text = "Archive", onClick = {
                            ask("Archive $name", "Releases the active Bluetooth link while keeping all recorded history intact.", "Archive") { viewModel.archivePairedDevice(device.id) }
                        })
                        GooseTextDoor(text = "Delete device data", onClick = {
                            ask("Delete data for $name", "Permanently deletes samples and daily metrics stored under this device ID.", "Delete data") { viewModel.deletePairedDeviceData(device.id) }
                        })
                        GooseTextDoor(text = "Forget device", onClick = {
                            ask("Forget $name", "Removes this device entry from the registry. Historical data rows are not deleted unless cleared separately.", "Forget") { viewModel.forgetPairedDevice(device.id) }
                        })
                    }
                }
            }
        }
        if (archivedList.isNotEmpty()) item(key = "archived") {
            GooseSection(title = "Archived devices", trailingDoor = "${archivedList.size}") {
                archivedList.forEachIndexed { idx, device ->
                    if (idx > 0) GooseHairlineDivider()
                    val name = displayName(device)
                    GooseRecordRow(title = name, subtitle = "Archived", showChevron = false)
                    GooseTextDoor(text = "Restore", onClick = {
                        ask("Set active device", "Switch active streaming and attribution to $name.", "Set active") { viewModel.setActiveDevice(device.id) }
                    })
                    GooseTextDoor(text = "Forget", onClick = {
                        ask("Forget $name", "Removes this device entry from the registry. Historical data rows are not deleted unless cleared separately.", "Forget") { viewModel.forgetPairedDevice(device.id) }
                    })
                }
            }
        }
        item(key = "imports") {
            GooseSection(title = "Files & platforms", showBottomRule = false) {
                GooseRecordRow(
                    title = "Data sources & file imports",
                    subtitle = "Health Connect, your WHOOP export, Apple Health, GPX / TCX / FIT",
                    subtitleMaxLines = 2,
                    onClick = onOpenDataSources,
                )
            }
        }
    }

    confirm?.let { c ->
        GooseConfirmDialog(
            onDismissRequest = { confirm = null },
            title = { Text(c.title) },
            text = { Text(c.body, style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor(text = c.confirmLabel, onClick = {
                    confirm = null
                    scope.launch {
                        c.run()
                        reloadDevices()
                    }
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { confirm = null }) },
        )
    }
    renameTarget?.let { target ->
        GooseConfirmDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename device") },
            text = { GooseTextField(value = renameInput, onValueChange = { renameInput = it }, placeholder = displayName(target)) },
            confirmButton = {
                GooseTextDoor(text = "Save", onClick = {
                    val trimmed = renameInput.trim().takeIf { it.isNotEmpty() }
                    renameTarget = null
                    scope.launch {
                        viewModel.renamePairedDevice(target.id, trimmed)
                        reloadDevices()
                    }
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { renameTarget = null }) },
        )
    }
}

/** Pick the strap generation, scan, then pair one of the straps found (strongest signal first). */
@Composable
private fun WhoopPairing(
    selectedModel: WhoopModel?,
    scanning: Boolean,
    hasPairedWhoop: Boolean,
    replaceExistingWhoop: Boolean,
    discovered: List<WhoopBleClient.DiscoveredWhoop>,
    onSelectModel: (WhoopModel) -> Unit,
    onReplaceChanged: (Boolean) -> Unit,
    onRescan: () -> Unit,
    onPickStrap: (WhoopBleClient.DiscoveredWhoop) -> Unit,
    onClose: () -> Unit,
) {
    GooseSection(title = "WHOOP Bluetooth scan", trailingDoor = "Close", onTrailingClick = onClose) {
        if (selectedModel == null) {
            Text("Select the strap generation to scan for nearby WHOOP hardware.", style = GooseType.Body)
            GoosePrimaryButton(text = "WHOOP 5.0 / MG", onClick = { onSelectModel(WhoopModel.WHOOP5_MG) }, modifier = Modifier.fillMaxWidth())
            GooseGhostButton(text = "WHOOP 4.0", onClick = { onSelectModel(WhoopModel.WHOOP4) }, modifier = Modifier.fillMaxWidth())
            return@GooseSection
        }
        Text(
            if (selectedModel == WhoopModel.WHOOP4) "Put WHOOP 4.0 into pairing mode (double-tap the sensor side until the blue LED pulses)."
            else "Keep WHOOP 5.0 / MG awake and close to this phone.",
            style = GooseType.Body,
        )
        if (hasPairedWhoop) {
            GooseSwitchRow(
                title = "Replace existing WHOOP entry",
                subtitle = if (replaceExistingWhoop) "Keeps your history under one WHOOP entry" else "Adds a separate device entry",
                checked = replaceExistingWhoop,
                onCheckedChange = onReplaceChanged,
            )
        }
        GooseKeyValueRow(key = if (scanning) "Scanning for nearby WHOOP straps…" else "Scan paused", value = "Rescan", onClick = onRescan)
        discovered.sortedByDescending { it.rssi }.forEach { strap ->
            val bars = when {
                strap.rssi >= -55 -> 4
                strap.rssi >= -65 -> 3
                strap.rssi >= -75 -> 2
                else -> 1
            }
            GooseRecordRow(
                title = strap.name?.takeIf { it.isNotBlank() } ?: "WHOOP",
                subtitle = "${strap.address} · ${strap.rssi} dBm ($bars/4 signal)",
                trailingText = "Pair",
                showChevron = false,
                onClick = { onPickStrap(strap) },
            )
            GooseHairlineDivider()
        }
    }
}
