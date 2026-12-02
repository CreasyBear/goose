package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ble.SourceCoordinator
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.ui.AppViewModel
import com.noop.ui.LiveConsoleReadout
import com.noop.ui.StrapChoicePrompt
import com.noop.ui.displayName
import com.noop.ui.whoopPairedRow
import com.noop.ui.rememberRequestScan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Native Editorial Dawn / Braun-Leica paired devices manager (retires legacy `UtilityRoute.Devices`).
 * Backed strictly by [AppViewModel] registry & WHOOP BLE scan APIs with zero Forge dependencies.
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
    var showPairPanel by remember { mutableStateOf(false) }
    var pairModel by remember { mutableStateOf<WhoopModel?>(null) }
    var replaceExistingWhoop by remember { mutableStateOf(true) }

    var switchTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }
    var renameTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var archiveTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }
    var deleteDataTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }
    var forgetTarget by remember { mutableStateOf<PairedDeviceRow?>(null) }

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

    val startWhoopScan = rememberRequestScan {
        pairModel?.let { viewModel.presentWhoopScan(it) }
    }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopWhoopScan() }
    }

    val allDevices = devices.orEmpty()
    val activeList = allDevices.filter { it.status != DeviceStatus.archived.name }
    val archivedList = allDevices.filter { it.status == DeviceStatus.archived.name }
    val hasPairedWhoop = activeList.any { SourceCoordinator.isWhoop(it) && !it.peripheralId.isNullOrEmpty() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Paired Devices",
            subtitle = "STRAP REGISTRY & PAIRING",
            onBack = {
                viewModel.stopWhoopScan()
                onBack()
            },
            instrumentMode = true,
            trailing = {
                IconButton(
                    onClick = {
                        showPairPanel = !showPairPanel
                        if (!showPairPanel) {
                            viewModel.stopWhoopScan()
                            pairModel = null
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Pair WHOOP strap",
                        tint = tokens.contentPrimary,
                    )
                }
            },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            live.reconnectGuide?.let { guide ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.signalWarning, GooseShapes.Card)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "RECONNECT GUIDANCE",
                        style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    )
                    Text(
                        text = guide,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                }
            }

            if (strapQuestion != null) {
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    StrapChoicePrompt(viewModel)
                }
            }

            if (showPairPanel) {
                GooseWhoopPairingPanel(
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
                        val chosen = pairModel ?: return@GooseWhoopPairingPanel
                        viewModel.stopWhoopScan()
                        val row = whoopPairedRow(strap, chosen, System.currentTimeMillis() / 1000L)
                        viewModel.registerWhoopInBackground(
                            device = row,
                            replaces = replaceExistingWhoop || !hasPairedWhoop,
                            makeActive = true,
                        )
                        showPairPanel = false
                        pairModel = null
                        reloadDevices()
                    },
                    onClose = {
                        viewModel.stopWhoopScan()
                        showPairPanel = false
                        pairModel = null
                    },
                )
                Spacer(Modifier.height(12.dp))
            }

            GooseInstrumentPanel(
                title = "ACTIVE & PAIRED",
                trailing = if (devices == null) "LOADING" else "${activeList.size} PAIRED",
            ) {
                when {
                    devices == null -> {
                        GooseStatusStrip(
                            title = "Reading paired devices",
                            detail = "Loading local device registry",
                            dotColor = tokens.contentTertiary,
                        )
                    }
                    activeList.isEmpty() -> {
                        GooseStatusStrip(
                            title = "No strap paired",
                            detail = "Pair a WHOOP 4.0 or 5.0 / MG strap via Bluetooth",
                            dotColor = tokens.contentTertiary,
                            actionLabel = "PAIR",
                            onAction = { showPairPanel = true },
                        )
                    }
                    else -> {
                        activeList.forEachIndexed { idx, device ->
                            val isActive = device.status == DeviceStatus.active.name
                            val isLiveConnected = isActive && live.connected
                            val bondRefused = isLiveConnected && live.pairingHint != null
                            val batteryPct = if (isLiveConnected) {
                                LiveConsoleReadout.batteryPercent(
                                    activeIsWhoop = SourceCoordinator.isWhoop(device),
                                    whoopPct = live.batteryPct,
                                    ringPct = ouraBatteryPct,
                                )
                            } else {
                                null
                            }
                            GooseDeviceRow(
                                device = device,
                                isActive = isActive,
                                isLiveConnected = isLiveConnected,
                                bondRefused = bondRefused,
                                batteryPct = batteryPct,
                                pairingHint = if (isActive) live.pairingHint else null,
                                onMakeActive = { switchTarget = device },
                                onRename = {
                                    renameTarget = device
                                    renameInput = device.nickname.orEmpty()
                                },
                                onArchive = { archiveTarget = device },
                                onDeleteData = { deleteDataTarget = device },
                                onForget = { forgetTarget = device },
                            )
                            if (idx < activeList.lastIndex) {
                                GooseHairlineDivider()
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GoosePrimaryButton(
                    text = if (showPairPanel) "Hide WHOOP Scanner" else "Pair WHOOP Strap",
                    icon = Icons.Rounded.BluetoothSearching,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        showPairPanel = !showPairPanel
                        if (!showPairPanel) {
                            viewModel.stopWhoopScan()
                            pairModel = null
                        }
                    },
                )
            }

            if (archivedList.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                GooseInstrumentPanel(
                    title = "ARCHIVED DEVICES",
                    trailing = "${archivedList.size}",
                ) {
                    archivedList.forEachIndexed { idx, device ->
                        GooseArchivedDeviceRow(
                            device = device,
                            onRestoreActive = { switchTarget = device },
                            onForget = { forgetTarget = device },
                        )
                        if (idx < archivedList.lastIndex) {
                            GooseHairlineDivider()
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Column(modifier = Modifier.padding(horizontal = 20.dp)) {
                GooseSectionHeader(title = "FILE & PLATFORM IMPORTS")
                GooseHairlineRow(
                    title = "Data Sources & File Imports",
                    subtitle = "Health Connect, WHOOP CSV, Apple Health, GPX/TCX/FIT",
                    icon = Icons.Rounded.FolderOpen,
                    onClick = onOpenDataSources,
                )
                GooseHairlineDivider()
            }
            Spacer(Modifier.height(28.dp))
        }
    }

    switchTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { switchTarget = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Set active device", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Switch active streaming and attribution to ${displayName(target)}.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        switchTarget = null
                        scope.launch {
                            viewModel.setActiveDevice(target.id)
                            reloadDevices()
                        }
                    },
                ) {
                    Text("Set active", style = GooseType.TabularSmall)
                }
            },
            dismissButton = {
                TextButton(onClick = { switchTarget = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Rename device", style = GooseType.CardTitle) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    placeholder = { Text(displayName(target), style = GooseType.Caption) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = tokens.contentPrimary,
                        unfocusedTextColor = tokens.contentPrimary,
                        focusedBorderColor = tokens.contentPrimary,
                        unfocusedBorderColor = tokens.borderGridRule,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = renameInput.trim().takeIf { it.isNotEmpty() }
                        renameTarget = null
                        scope.launch {
                            viewModel.renamePairedDevice(target.id, trimmed)
                            reloadDevices()
                        }
                    },
                ) {
                    Text("Save", style = GooseType.TabularSmall)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }

    archiveTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { archiveTarget = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Archive ${displayName(target)}", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Releases the active Bluetooth link while keeping all recorded history intact.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        archiveTarget = null
                        scope.launch {
                            viewModel.archivePairedDevice(target.id)
                            reloadDevices()
                        }
                    },
                ) {
                    Text("Archive", style = GooseType.TabularSmall.copy(color = tokens.signalWarning))
                }
            },
            dismissButton = {
                TextButton(onClick = { archiveTarget = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }

    deleteDataTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteDataTarget = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Delete data for ${displayName(target)}", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Permanently deletes samples and daily metrics stored under this device ID.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteDataTarget = null
                        scope.launch {
                            viewModel.deletePairedDeviceData(target.id)
                            reloadDevices()
                        }
                    },
                ) {
                    Text("Delete data", style = GooseType.TabularSmall.copy(color = tokens.signalRecoveryLow))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteDataTarget = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }

    forgetTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { forgetTarget = null },
            containerColor = tokens.surfaceSlab,
            title = { Text("Forget ${displayName(target)}", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Removes this device entry from the registry. Historical data rows are not deleted unless cleared separately.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        forgetTarget = null
                        scope.launch {
                            viewModel.forgetPairedDevice(target.id)
                            reloadDevices()
                        }
                    },
                ) {
                    Text("Forget", style = GooseType.TabularSmall.copy(color = tokens.signalRecoveryLow))
                }
            },
            dismissButton = {
                TextButton(onClick = { forgetTarget = null }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }
}

@Composable
private fun GooseDeviceRow(
    device: PairedDeviceRow,
    isActive: Boolean,
    isLiveConnected: Boolean,
    bondRefused: Boolean,
    batteryPct: Int?,
    pairingHint: String?,
    onMakeActive: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onDeleteData: () -> Unit,
    onForget: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var menuOpen by remember { mutableStateOf(false) }

    val statusDot = when {
        bondRefused -> tokens.signalWarning
        isLiveConnected -> tokens.signalRecoveryHigh
        isActive -> tokens.signalStrain
        else -> tokens.contentTertiary
    }
    val statusText = buildList {
        when {
            bondRefused -> add("Bond refused")
            isLiveConnected -> add("Active · Live")
            isActive -> add("Active")
            else -> add("Paired")
        }
        if (batteryPct != null) add("$batteryPct%")
        device.peripheralId?.takeIf { it.isNotBlank() }?.let { add(it.takeLast(8)) }
    }.joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(GooseShapes.Pill)
                    .background(statusDot),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName(device),
                    style = GooseType.CardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "Device actions",
                        tint = tokens.contentSecondary,
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(tokens.surfaceElevated),
                ) {
                    if (!isActive) {
                        DropdownMenuItem(
                            text = { Text("Set as active", style = GooseType.Body.copy(color = tokens.contentPrimary)) },
                            leadingIcon = { Icon(Icons.Rounded.CheckCircle, null, tint = tokens.signalRecoveryHigh) },
                            onClick = { menuOpen = false; onMakeActive() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Rename", style = GooseType.Body.copy(color = tokens.contentPrimary)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null, tint = tokens.contentSecondary) },
                        onClick = { menuOpen = false; onRename() },
                    )
                    DropdownMenuItem(
                        text = { Text("Archive", style = GooseType.Body.copy(color = tokens.signalWarning)) },
                        onClick = { menuOpen = false; onArchive() },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete device data", style = GooseType.Body.copy(color = tokens.signalRecoveryLow)) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = tokens.signalRecoveryLow) },
                        onClick = { menuOpen = false; onDeleteData() },
                    )
                    DropdownMenuItem(
                        text = { Text("Forget device", style = GooseType.Body.copy(color = tokens.signalRecoveryLow)) },
                        onClick = { menuOpen = false; onForget() },
                    )
                }
            }
        }
        if (!pairingHint.isNullOrBlank()) {
            Text(
                text = pairingHint,
                style = GooseType.Caption.copy(color = tokens.signalWarning),
                modifier = Modifier.padding(start = 18.dp),
            )
        }
    }
}

@Composable
private fun GooseArchivedDeviceRow(
    device: PairedDeviceRow,
    onRestoreActive: () -> Unit,
    onForget: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName(device),
                style = GooseType.Body.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Archived",
                style = GooseType.MonoCaption,
            )
        }
        TextButton(onClick = onRestoreActive) {
            Text("Restore", style = GooseType.TabularSmall)
        }
        TextButton(onClick = onForget) {
            Text("Forget", style = GooseType.TabularSmall.copy(color = tokens.signalRecoveryLow))
        }
    }
}

@Composable
private fun GooseWhoopPairingPanel(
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
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "WHOOP BLUETOOTH SCAN",
        trailing = "CLOSE",
        onTrailingClick = onClose,
    ) {
        if (selectedModel == null) {
            Text(
                text = "Select strap generation to scan nearby WHOOP hardware.",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GoosePrimaryButton(
                    text = "WHOOP 5.0 / MG",
                    icon = Icons.Rounded.Watch,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectModel(WhoopModel.WHOOP5_MG) },
                )
                GooseGhostButton(
                    text = "WHOOP 4.0",
                    icon = Icons.Rounded.Watch,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectModel(WhoopModel.WHOOP4) },
                )
            }
        } else {
            Text(
                text = if (selectedModel == WhoopModel.WHOOP4) {
                    "Put WHOOP 4.0 into pairing mode (double-tap sensor side until blue LED pulses)."
                } else {
                    "Keep WHOOP 5.0 / MG awake and close to this phone."
                },
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            if (hasPairedWhoop) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Replace existing WHOOP entry", style = GooseType.TabularSmall)
                        Text(
                            text = if (replaceExistingWhoop) "Keeps your history under one WHOOP entry"
                            else "Adds a separate device entry",
                            style = GooseType.Caption,
                        )
                    }
                    Switch(
                        checked = replaceExistingWhoop,
                        onCheckedChange = onReplaceChanged,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = tokens.contentOnActionPrimary,
                            checkedTrackColor = tokens.surfaceActionPrimary,
                            uncheckedThumbColor = tokens.contentSecondary,
                            uncheckedTrackColor = tokens.surfaceElevated,
                            uncheckedBorderColor = tokens.borderGridRule,
                        ),
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (scanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = tokens.contentPrimary,
                    )
                }
                Text(
                    text = if (scanning) "Scanning for nearby WHOOP straps…" else "Scan paused",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(
                    text = "Rescan",
                    icon = Icons.Rounded.Refresh,
                    onClick = onRescan,
                )
            }

            val sorted = discovered.sortedByDescending { it.rssi }
            if (sorted.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                GooseHairlineDivider()
                sorted.forEachIndexed { idx, strap ->
                    val bars = whoopSignalBars(strap.rssi)
                    GooseHairlineRow(
                        title = strap.name?.takeIf { it.isNotBlank() } ?: "WHOOP",
                        subtitle = "${strap.address} · ${strap.rssi} dBm ($bars/4 signal)",
                        icon = Icons.Rounded.Watch,
                        trailingText = "PAIR",
                        onClick = { onPickStrap(strap) },
                    )
                    if (idx < sorted.lastIndex) {
                        GooseHairlineDivider()
                    }
                }
            }
        }
    }
}

private fun whoopSignalBars(rssi: Int): Int = when {
    rssi >= -55 -> 4
    rssi >= -65 -> 3
    rssi >= -75 -> 2
    else -> 1
}
