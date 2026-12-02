package com.noop.ui.goose

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.analytics.BatteryEstimator
import com.noop.ble.LiveState
import com.noop.ble.link.LinkTransitionResult
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopConnectionService
import com.noop.ble.ledger.ClockOffsetCalculator
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.RrUnitVerdict
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.core.CoreBackup
import com.noop.core.CoreDeviceData
import com.noop.ui.AppViewModel
import com.noop.ui.LogExport
import com.noop.prefs.NoopPrefs
import com.noop.ui.WhoopMergeRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

internal enum class TimeBaseTone { SETTLED, UNSETTLED, WARNING }

internal data class TimeBaseCellTones(
    val offset: TimeBaseTone,
    val rtt: TimeBaseTone,
    val rr: TimeBaseTone,
    val rrSub: String,
    val caption: String,
)

internal fun formatRrCellSubLabel(
    row: LinkLedgerRecord?,
    readoutSub: String,
    rrTone: TimeBaseTone,
): String = when (rrTone) {
    TimeBaseTone.WARNING ->
        if (readoutSub.isNotBlank()) "$readoutSub · INCONCLUSIVE" else "INCONCLUSIVE"
    TimeBaseTone.SETTLED -> {
        val unit = if (row?.rrUnitVerdict == RrUnitVerdict.TICKS_1024) "1024 TICKS" else "MS"
        if (readoutSub.isNotBlank()) "$readoutSub · $unit" else unit
    }
    TimeBaseTone.UNSETTLED -> when {
        readoutSub.isNotBlank() -> "$readoutSub · UNSETTLED"
        row?.rrWindowMs != null && row.rrWindowMs > 0L -> "${row.rrWindowMs / 1_000L} S · ACCUMULATING"
        else -> ""
    }
}

internal fun evaluateTimeBaseTones(
    row: LinkLedgerRecord?,
    readout: StrapTimeBaseReadout,
): TimeBaseCellTones {
    val offsetTone = when {
        row?.clockStatus != null && row.clockStatus != ClockOffsetReason.VALID -> TimeBaseTone.WARNING
        readout.offset.value == "INVALID" -> TimeBaseTone.WARNING
        row?.clockOffsetMs != null && readout.offset.value != "—" -> TimeBaseTone.SETTLED
        else -> TimeBaseTone.UNSETTLED
    }
    val rttTone = when {
        row?.clockStatus == ClockOffsetReason.EXCESSIVE_RTT ||
            row?.clockStatus == ClockOffsetReason.NEGATIVE_RTT -> TimeBaseTone.WARNING
        row?.clockRttMs != null && (row.clockRttMs < 0L || row.clockRttMs > ClockOffsetCalculator.DEFAULT_MAX_RTT_MS) -> TimeBaseTone.WARNING
        row?.clockRttMs != null && readout.rtt.value != "—" -> TimeBaseTone.SETTLED
        else -> TimeBaseTone.UNSETTLED
    }
    val rrTone = when {
        readout.rr.value == "—" -> TimeBaseTone.UNSETTLED
        row?.rrUnitVerdict == RrUnitVerdict.MS_1000 ||
            row?.rrUnitVerdict == RrUnitVerdict.TICKS_1024 -> TimeBaseTone.SETTLED
        row?.rrUnitVerdict == RrUnitVerdict.INCONCLUSIVE -> TimeBaseTone.WARNING
        else -> TimeBaseTone.UNSETTLED
    }
    val rrSub = formatRrCellSubLabel(row, readout.rr.sub, rrTone)
    val rrSegment = when (rrTone) {
        TimeBaseTone.SETTLED -> "300 S R-R SETTLED"
        TimeBaseTone.WARNING -> "300 S R-R INCONCLUSIVE"
        TimeBaseTone.UNSETTLED -> "R-R WINDOW ACCUMULATING"
    }
    val caption = when {
        offsetTone == TimeBaseTone.WARNING || rttTone == TimeBaseTone.WARNING -> {
            val detail = readout.offset.sub.ifBlank { "CLOCK ANOMALY" }
            if (rrTone == TimeBaseTone.WARNING) {
                "CLOCK CHECK ANOMALOUS · $detail · R-R INCONCLUSIVE"
            } else {
                "CLOCK CHECK ANOMALOUS · $detail"
            }
        }
        offsetTone == TimeBaseTone.SETTLED -> "MONOTONIC RTT LOCKED · $rrSegment"
        rrTone == TimeBaseTone.SETTLED -> "CLOCK READBACK PENDING · 300 S R-R SETTLED"
        rrTone == TimeBaseTone.WARNING -> "CLOCK READBACK PENDING · 300 S R-R INCONCLUSIVE"
        else -> "AWAITING POST-SET_CLOCK READBACK"
    }
    return TimeBaseCellTones(offset = offsetTone, rtt = rttTone, rr = rrTone, rrSub = rrSub, caption = caption)
}

internal fun historyBacklogRemainingFraction(before: Long?, after: Long?): Float? {
    if (before == null || after == null || before <= 0L) return null
    val raw = after.toDouble() / before.toDouble()
    if (!raw.isFinite()) return null
    return raw.toFloat().coerceIn(0f, 1f)
}

internal const val CONNECTION_LOG_COLLAPSED_COUNT = 5

internal fun visibleConnectionLogCount(total: Int, expanded: Boolean): Int {
    val safeTotal = total.coerceAtLeast(0)
    return if (expanded) safeTotal else minOf(safeTotal, CONNECTION_LOG_COLLAPSED_COUNT)
}


// =============================================================================
// 1. UNIFIED MG STRAP HUB — LAYER B INSTRUMENT DIAGNOSTICS
// =============================================================================

/** Low-frequency link lifecycle slice for Strap Hub root; omits 1 Hz HR/RR and battery telemetry. */
internal data class StrapHubLinkSlice(
    val connected: Boolean,
    val bonded: Boolean,
    val linkState: String,
    val encryptedBond: Boolean,
    val strapFirmware: String?,
    val pairingHint: String?,
    val backfilling: Boolean,
    val advertisingName: String?,
) {
    companion object {
        fun from(live: LiveState): StrapHubLinkSlice = StrapHubLinkSlice(
            connected = live.connected,
            bonded = live.bonded,
            linkState = live.linkState,
            encryptedBond = live.encryptedBond,
            strapFirmware = live.strapFirmware,
            pairingHint = live.pairingHint,
            backfilling = live.backfilling,
            advertisingName = live.advertisingName,
        )
    }
}

/** Leaf telemetry slice for the CONNECTION panel; omits 1 Hz HR/RR fields. */
internal data class StrapConnectionUiSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val bonded: Boolean,
    val advertisingName: String?,
    val linkState: String,
    val batteryPctRounded: Int?,
    val charging: Boolean?,
    val packSocPctRounded: Int?,
    val batteryMv: Int?,
    val wristThisLink: Boolean?,
    val worn: Boolean,
    val historyLayoutVersion: Int?,
    val statusNote: String?,
) {
    companion object {
        fun from(live: LiveState): StrapConnectionUiSlice = StrapConnectionUiSlice(
            connected = live.connected,
            scanning = live.scanning,
            bonded = live.bonded,
            advertisingName = live.advertisingName,
            linkState = live.linkState,
            batteryPctRounded = live.batteryPct?.roundToInt(),
            charging = live.charging,
            packSocPctRounded = live.packSocPct?.roundToInt(),
            batteryMv = live.batteryMv,
            wristThisLink = live.wristThisLink,
            worn = live.worn,
            historyLayoutVersion = live.historyLayoutVersion,
            statusNote = live.statusNote,
        )
    }
}

/** Leaf sync-activity slice for the CONNECTION & SAFETY STATUS panel. */
private data class StrapSafetySyncSlice(
    val lastSyncAt: Long?,
    val lastPeekAt: Long?,
    val syncChunksThisSession: Int,
    val decodedChunksThisSession: Int,
    val lastSyncError: String?,
) {
    companion object {
        fun from(live: LiveState): StrapSafetySyncSlice = StrapSafetySyncSlice(
            lastSyncAt = live.lastSyncAt,
            lastPeekAt = live.lastPeekAt,
            syncChunksThisSession = live.syncChunksThisSession,
            decodedChunksThisSession = live.decodedChunksThisSession,
            lastSyncError = live.lastSyncError,
        )
    }
}

/** Leaf header status slice for Strap Hub subpage header. */
private data class StrapHeaderStatusSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val advertisingName: String?,
    val linkState: String,
    val statusNote: String?,
) {
    companion object {
        fun from(live: LiveState): StrapHeaderStatusSlice = StrapHeaderStatusSlice(
            connected = live.connected,
            scanning = live.scanning,
            advertisingName = live.advertisingName,
            linkState = live.linkState,
            statusNote = live.statusNote,
        )
    }
}

private data class PolledPacketSnapshot(
    val inventory: PacketInventory?,
    val polledAtMs: Long,
)

@Composable
fun GooseStrapHubScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDevices: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens
    val link by remember(viewModel) {
        viewModel.live.map(StrapHubLinkSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = StrapHubLinkSlice.from(viewModel.live.value))
    val bgServiceActive by WhoopConnectionService.serviceActive.collectAsStateWithLifecycle()
    var backgroundConnection by remember { mutableStateOf(NoopPrefs.backgroundConnection(context)) }
    val companionStatus by viewModel.companionStatus.collectAsStateWithLifecycle()
    val activeWhoopPeripheralId by viewModel.activeWhoopPeripheralId.collectAsStateWithLifecycle()
    val activeIsWhoop by viewModel.activeIsWhoop.collectAsStateWithLifecycle()

    val puffinPrefs = remember(context) { PuffinExperiment.from(context) }
    var gatePrefsRev by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val puffinSp = context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val noopSp = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> gatePrefsRev++ }
        puffinSp.registerOnSharedPreferenceChangeListener(listener)
        noopSp.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            puffinSp.unregisterOnSharedPreferenceChangeListener(listener)
            noopSp.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    val ackEnabled = remember(gatePrefsRev, link.connected) { NoopPrefs.historyAckEnabled(context) }
    val strapWritesEnabled = remember(gatePrefsRev, link.connected) { NoopPrefs.strapSettingWritesEnabled(context) }
    val unbondedOffloadEnabled = remember(gatePrefsRev, link.connected) { puffinPrefs.unbondedOffload }
    val ecgGateEnabled = remember(gatePrefsRev, link.connected) { puffinPrefs.ecgEnabled }
    val imuGateEnabled = remember(gatePrefsRev, link.connected) { puffinPrefs.imuEnabled }
    val mergeState by viewModel.whoopMerge.collectAsStateWithLifecycle()
    var mergeOffer by remember { mutableStateOf<CoreDeviceData.MergeOffer?>(null) }
    var showMergeSheet by remember { mutableStateOf(false) }
    var showAllLog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(mergeState) {
        if (mergeState !is WhoopMergeRunner.State.Working) {
            mergeOffer = runCatching { viewModel.whoopMergeOffer() }.getOrNull()
        }
    }

    val mergeBackupPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val backup = object : WhoopMergeRunner.Backup {
            override fun write(name: String): String? {
                val res = context.contentResolver.openOutputStream(uri)?.use { out ->
                    CoreBackup.export(context, out)
                } ?: return null
                return if (res == CoreBackup.Result.Done) name else null
            }
        }
        viewModel.startWhoopMerge(backup)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var ledger by remember { mutableStateOf<List<LinkTransitionResult>>(emptyList()) }
    val identityRevision by viewModel.ble.linkIdentityRevision.collectAsStateWithLifecycle()
    LaunchedEffect(link.linkState, link.connected, link.bonded, identityRevision, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val latest = withContext(Dispatchers.IO) {
                    runCatching { viewModel.ble.linkLedger().asReversed() }.getOrDefault(emptyList())
                }
                if (latest != ledger) ledger = latest
                delay(PACKETS_POLL_MS)
            }
        }
    }

    // Identity is read from the link ledger off the main thread, and again whenever the link moves or
    // learns something (a firmware, a pairing result), so a refusal or a disconnect shows without leaving
    // the screen. Disconnected, it is the last persisted link.
    var identity by remember { mutableStateOf<WhoopBleClient.LinkIdentitySnapshot?>(null) }
    val selectedStrapId by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val selectedStrap = selectedStrapId ?: viewModel.activeStrapId
    var savedPacketSnap by remember(selectedStrap, link.connected) {
        mutableStateOf(PolledPacketSnapshot(null, 0L))
    }
    LaunchedEffect(identityRevision, link.linkState, link.connected, link.encryptedBond, link.strapFirmware, link.pairingHint) {
        identity = withContext(Dispatchers.IO) { viewModel.ble.linkIdentitySnapshot() }
    }
    LaunchedEffect(selectedStrap, link.connected, link.linkState) {
        if (!link.connected) {
            savedPacketSnap = withContext(Dispatchers.IO) {
                val address = viewModel.pairedDevices().firstOrNull { it.id == selectedStrap }?.peripheralId
                PolledPacketSnapshot(
                    inventory = viewModel.ble.selectedStrapLastLink(address)?.packetInventory,
                    polledAtMs = System.currentTimeMillis(),
                )
            }
        }
    }
    val connectedAddress by viewModel.ble.connectedPeripheralAddress.collectAsStateWithLifecycle()
    val livePacketSnap by key(connectedAddress, link.connected, lifecycleOwner) {
        produceState(PolledPacketSnapshot(null, 0L)) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (link.connected) {
                    val inv = withContext(Dispatchers.IO) {
                        viewModel.ble.activeLinkLedgerSnapshot()?.packetInventory
                    }
                    val nowMs = System.currentTimeMillis()
                    if (inv != value.inventory || value.polledAtMs == 0L) {
                        value = PolledPacketSnapshot(inv, nowMs)
                    }
                    delay(PACKETS_POLL_MS)
                }
            }
        }
    }
    val activePacketSnap = if (link.connected) livePacketSnap else savedPacketSnap
    val packetReadout = remember(activePacketSnap) {
        GooseLogic.strapPacketReadout(
            inventory = activePacketSnap.inventory,
            hasLink = activePacketSnap.inventory != null,
            nowMs = activePacketSnap.polledAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }
    val identityReadout = remember(identity, link.connected, link.strapFirmware) {
        GooseLogic.strapIdentityReadout(
            row = identity?.row,
            capability = identity?.capability,
            live = LiveState(connected = link.connected, strapFirmware = link.strapFirmware),
            firmwareChange = identity?.firmwareChange,
        )
    }
    val timeBaseReadout = remember(identity?.row) {
        GooseLogic.strapTimeBaseReadout(identity?.row)
    }
    val timeBaseTones = remember(identity?.row, timeBaseReadout) {
        evaluateTimeBaseTones(identity?.row, timeBaseReadout)
    }
    val hasCompanionTarget = remember(selectedStrap, activeWhoopPeripheralId, activeIsWhoop, connectedAddress, link.connected) {
        viewModel.hasCompanionTarget()
    }
    val companionReadout = remember(companionStatus, hasCompanionTarget) {
        GooseLogic.strapCompanionReadout(
            status = companionStatus,
            hasStrap = hasCompanionTarget,
        )
    }

    val historyOffloadRevision by viewModel.ble.historyOffloadRevision.collectAsStateWithLifecycle()
    var lastOffloadAttempt by remember(selectedStrap) { mutableStateOf<OffloadAttempt?>(null) }
    var historyServedLatch by remember(selectedStrap) { mutableStateOf<HistoryServedLatchState?>(null) }
    LaunchedEffect(selectedStrap, historyOffloadRevision, link.connected, link.backfilling) {
        val (attempt, latch) = withContext(Dispatchers.IO) {
            val reader = viewModel.ble.historyOffloadLedgerReader()
            val addr = runCatching { viewModel.pairedDevices().firstOrNull { it.id == selectedStrap }?.peripheralId }
                .getOrNull()?.takeIf { it.isNotBlank() }
            val key = addr?.let(LinkDeviceKey::of)
            if (key == null) null to null else runCatching {
                reader.latestAttemptForDevice(key) to reader.historyServedLatch(key)
            }.getOrElse { null to null }
        }
        lastOffloadAttempt = attempt
        historyServedLatch = latch
    }
    val historyReadout = remember(lastOffloadAttempt, historyServedLatch) {
        GooseStrapHistory.readout(lastOffloadAttempt, historyServedLatch)
    }
    val backlogFraction = remember(lastOffloadAttempt) {
        historyBacklogRemainingFraction(
            before = lastOffloadAttempt?.backlogPagesBefore,
            after = lastOffloadAttempt?.backlogPagesAfter,
        )
    }

    val batteryRevision by viewModel.repo.batteryRevision.collectAsStateWithLifecycle()
    val coreRevision by com.noop.core.CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var drainReadout by remember(selectedStrap) {
        mutableStateOf(GooseLogic.strapDrainReadout(emptyList(), emptyList(), BatteryEstimator.ratedLifeHoursWhoop5, 0))
    }
    LaunchedEffect(selectedStrap, link.linkState, identityRevision, batteryRevision, coreRevision, lifecycleOwner) {
        // Swift can commit without changing the gauge or Kotlin's revision. Refresh local rows only.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                drainReadout = withContext(Dispatchers.IO) {
                    val nowMs = System.currentTimeMillis()
                    val nowSec = nowMs / 1000L
                    val readings = runCatching {
                        viewModel.repo.batteryReadings(selectedStrap, nowSec - 14L * 86_400L, nowSec, limit = 10_000)
                    }.getOrDefault(emptyList())
                    val key = runCatching { viewModel.pairedDevices().firstOrNull { it.id == selectedStrap }?.peripheralId }
                        .getOrNull()?.takeIf { it.isNotBlank() }?.let(LinkDeviceKey::of)
                    val (links, otherLinks) = if (key == null) {
                        emptyList<LinkLedgerRecord>() to emptyList()
                    } else {
                        viewModel.ble.recentLinkLedgerRecords().partition { it.deviceKey == key }
                    }
                    val rated = if (links.any { it.hardwareFamily == "whoop5" }) {
                        BatteryEstimator.ratedLifeHoursWhoop5
                    } else {
                        BatteryEstimator.ratedLifeHoursWhoop4
                    }
                    GooseLogic.strapDrainReadout(readings, links, rated, nowMs, otherLinks)
                }
                delay(30_000L)
            }
        }
    }

    val shownLedger = remember(ledger, showAllLog) {
        val visibleCount = visibleConnectionLogCount(ledger.size, showAllLog)
        ledger.take(visibleCount)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        StrapHubHeader(
            viewModel = viewModel,
            bgServiceActive = bgServiceActive,
            onBack = onBack,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                // MG Capability Ladder
                item(key = "mg_capability_ladder", contentType = "panel") {
                    GooseMgCapabilityLadder(viewModel)
                }

                // Connection & Hardware Telemetry Grid (isolated leaf BLE collector)
                item(key = "connection_panel", contentType = "panel") {
                    StrapConnectionPanel(
                        viewModel = viewModel,
                        bgServiceActive = bgServiceActive,
                        ackEnabled = ackEnabled,
                        drainReadout = drainReadout,
                        onOpenDevices = onOpenDevices,
                    )
                    Spacer(Modifier.height(10.dp))
                }

                // Native SM-06 Duplicate WHOOP Entry Merge Gate (backup-first verified .noopbak)
                val activeOffer = mergeOffer
                if (activeOffer?.needed == true || mergeState !is WhoopMergeRunner.State.Idle) {
                    item(key = "merge_panel", contentType = "panel") {
                        val mergeStatus = mergeState
                        GooseInstrumentPanel(
                            title = "ONE WHOOP ENTRY",
                            trailing = when (mergeStatus) {
                                is WhoopMergeRunner.State.Working -> "${mergeStatus.moved} MOVED"
                                is WhoopMergeRunner.State.Failed -> "STOPPED"
                                WhoopMergeRunner.State.Idle -> "MERGE READY"
                            },
                            trailingColor = when (mergeStatus) {
                                is WhoopMergeRunner.State.Failed -> tokens.signalWarning
                                is WhoopMergeRunner.State.Working -> tokens.signalStrain
                                WhoopMergeRunner.State.Idle -> tokens.contentPrimary
                            },
                        ) {
                            val (title, detail, actionLabel) = when (mergeStatus) {
                                is WhoopMergeRunner.State.Working -> Triple(
                                    "Combining WHOOP history (${mergeStatus.moved} rows)",
                                    "Safety backup verified · safe to leave this screen",
                                    null,
                                )
                                is WhoopMergeRunner.State.Failed -> Triple(
                                    if (mergeStatus.why == WhoopMergeRunner.Failure.BACKUP) "Safety backup failed"
                                    else "Merge interrupted",
                                    if (mergeStatus.why == WhoopMergeRunner.Failure.BACKUP) "0 rows mutated · retry to write .noopbak first"
                                    else "Completed chunks preserved · retry to continue",
                                    "RETRY",
                                )
                                WhoopMergeRunner.State.Idle -> Triple(
                                    "Duplicate WHOOP entries detected",
                                    "${activeOffer?.keeperName ?: "Active WHOOP"} stays connected · verified .noopbak written first",
                                    "MERGE",
                                )
                            }
                            GooseStatusStrip(
                                title = title,
                                detail = detail,
                                dotColor = if (mergeStatus is WhoopMergeRunner.State.Failed) tokens.signalWarning else tokens.signalStrain,
                                actionLabel = actionLabel,
                                onAction = if (actionLabel != null) { { showMergeSheet = true } } else null,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                }

                // Protocol & Safety Gates (leaf sync-activity collector)
                item(key = "safety_status_panel", contentType = "panel") {
                    StrapSafetyStatusPanel(
                        viewModel = viewModel,
                        backgroundConnection = backgroundConnection,
                        onBackgroundConnectionChange = { enabled ->
                            backgroundConnection = enabled
                            viewModel.setBackgroundConnection(enabled)
                        },
                        bgServiceActive = bgServiceActive,
                        companionReadout = companionReadout,
                        ackEnabled = ackEnabled,
                        strapWritesEnabled = strapWritesEnabled,
                        unbondedOffloadEnabled = unbondedOffloadEnabled,
                        ecgGateEnabled = ecgGateEnabled,
                        imuGateEnabled = imuGateEnabled,
                        lastOffloadAttempt = lastOffloadAttempt,
                    )
                    Spacer(Modifier.height(10.dp))
                }

                // Secondary Hardware Utilities (leaf connected/bonded collector)
                item(key = "hardware_utilities", contentType = "utilities") {
                    StrapHardwareUtilitiesSection(
                        viewModel = viewModel,
                        onOpenDevices = onOpenDevices,
                        onShareStrapLog = {
                            scope.launch { LogExport.shareStrapLog(context, viewModel.ble.exportLogText()) }
                        },
                        onShareLinkLedger = {
                            scope.launch { LogExport.shareLinkLedger(context) { viewModel.ble.exportLinkLedgerJson() } }
                        },
                    )
                    Spacer(Modifier.height(10.dp))
                }

                // Identity: what the strap attested, and what this firmware has shown
                item(key = "identity_panel", contentType = "panel") {
                    GooseInstrumentPanel(
                        title = "IDENTITY",
                        trailing = identityReadout.lastSeen,
                    ) {
                        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
                            HardwareGridCell("MODEL", identityReadout.model.value, identityReadout.model.sub, Modifier.weight(1f))
                            HardwareGridCell("HARDWARE", identityReadout.hardware.value, identityReadout.hardware.sub, Modifier.weight(1f))
                            HardwareGridCell("FIRMWARE", identityReadout.firmware.value, identityReadout.firmware.sub, Modifier.weight(1f))
                        }
                        GooseHairlineDivider()
                        StrapGridRow(dividerFractions = ONE_THIRD_DIVIDER, dividerColor = tokens.borderHairline) {
                            HardwareGridCell("SERIAL", identityReadout.serial.value, identityReadout.serial.sub, Modifier.weight(1f))
                            HardwareGridCell("PAIRING", identityReadout.pairing.value, identityReadout.pairing.sub, Modifier.weight(2f))
                        }
                        GooseHairlineDivider()
                        identityReadout.notes.forEach { note ->
                            Spacer(Modifier.height(8.dp))
                            Text(note, style = GooseType.MonoCaption.copy(color = GooseColors.Muted))
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Time base: post-SET_CLOCK offset/RTT and empirical 300 s R-R ratio (#95, #96)
                item(key = "time_base_panel", contentType = "panel") {
                    GooseInstrumentPanel(
                        title = "TIME BASE",
                        trailing = identityReadout.lastSeen,
                    ) {
                        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
                            HardwareGridCell(
                                label = "CLOCK OFFSET",
                                value = timeBaseReadout.offset.value,
                                sub = timeBaseReadout.offset.sub,
                                valueColor = timeBaseToneColor(timeBaseTones.offset, tokens),
                                subColor = if (timeBaseTones.offset == TimeBaseTone.WARNING) tokens.signalWarning else tokens.contentTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            HardwareGridCell(
                                label = "RTT",
                                value = timeBaseReadout.rtt.value,
                                sub = timeBaseReadout.rtt.sub,
                                valueColor = timeBaseToneColor(timeBaseTones.rtt, tokens),
                                subColor = if (timeBaseTones.rtt == TimeBaseTone.WARNING) tokens.signalWarning else tokens.contentTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            HardwareGridCell(
                                label = "R-R RATIO",
                                value = timeBaseReadout.rr.value,
                                sub = timeBaseTones.rrSub,
                                valueColor = timeBaseToneColor(timeBaseTones.rr, tokens),
                                subColor = if (timeBaseTones.rr == TimeBaseTone.WARNING) tokens.signalWarning else tokens.contentTertiary,
                                subMaxLines = Int.MAX_VALUE,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        GooseHairlineDivider()
                        Spacer(Modifier.height(8.dp))
                        val tbStatusDot = when {
                            timeBaseTones.offset == TimeBaseTone.WARNING ||
                                timeBaseTones.rtt == TimeBaseTone.WARNING ||
                                timeBaseTones.rr == TimeBaseTone.WARNING -> tokens.signalWarning
                            timeBaseTones.offset == TimeBaseTone.SETTLED &&
                                timeBaseTones.rr == TimeBaseTone.SETTLED -> tokens.signalLabActive
                            timeBaseTones.offset == TimeBaseTone.SETTLED -> tokens.contentSecondary
                            else -> tokens.contentTertiary
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Box(modifier = Modifier.size(5.dp).clip(CircleShape).background(tbStatusDot))
                            Text(
                                text = timeBaseTones.caption,
                                style = GooseType.MonoCaption.copy(
                                    color = if (tbStatusDot == tokens.signalWarning) tokens.signalWarning else tokens.contentSecondary,
                                ),
                                maxLines = Int.MAX_VALUE,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // History: Peek Mode vs Opt-In ACK 23 offload readout (W3.3 #64)
                item(key = "history_panel", contentType = "panel") {
                    GooseInstrumentPanel(
                        title = "HISTORY",
                        trailing = historyReadout.trailing,
                        trailingColor = if (lastOffloadAttempt?.mode == OffloadMode.ACK) {
                            tokens.signalWarning
                        } else {
                            tokens.contentSecondary
                        },
                    ) {
                        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
                            HardwareGridCell("MODE", historyReadout.mode.value, historyReadout.mode.sub, modifier = Modifier.weight(1f))
                            HardwareGridCell("DECODED", historyReadout.decoded.value, historyReadout.decoded.sub, modifier = Modifier.weight(1f))
                            HardwareGridCell(
                                label = "BACKLOG",
                                value = historyReadout.backlog.value,
                                sub = historyReadout.backlog.sub,
                                modifier = Modifier.weight(1f),
                                extra = backlogFraction?.let { frac ->
                                    {
                                        Spacer(Modifier.height(6.dp))
                                        GooseMicroTickBar(
                                            fraction = frac,
                                            accent = if (lastOffloadAttempt?.mode == OffloadMode.ACK) tokens.signalStrain else tokens.contentSecondary,
                                            segments = 10,
                                            height = 6.dp,
                                        )
                                    }
                                },
                            )
                        }
                        GooseHairlineDivider()
                        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
                            HardwareGridCell("SERVED", historyReadout.served.value, historyReadout.served.sub, modifier = Modifier.weight(1f))
                            HardwareGridCell("TRIM", historyReadout.trim.value, historyReadout.trim.sub, modifier = Modifier.weight(1f))
                            HardwareGridCell("END", historyReadout.end.value, historyReadout.end.sub, modifier = Modifier.weight(1f))
                        }
                        historyReadout.peekFooter?.let { footer ->
                            Spacer(Modifier.height(10.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(tokens.surfaceInstrument)
                                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = "PEEK RESTRAINT · ACK 23 OFF",
                                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = footer,
                                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Packets: virtualized rows inside LazyColumn
                item(key = "packets_header", contentType = "panel_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        GooseGridRule()
                        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "PACKETS",
                                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = packetReadout.trailing,
                                    style = GooseType.MonoLabel.copy(
                                        color = packetToneColor(packetReadout.trailingTone, value = tokens.contentSecondary),
                                    ),
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                                    .background(tokens.surfaceSlabWash)
                                    .padding(horizontal = 4.dp),
                            ) {
                                PacketRow(PACKET_TABLE_HEADER, header = true)
                            }
                            GooseHairlineDivider()
                        }
                    }
                }
                itemsIndexed(
                    items = packetReadout.rows,
                    key = { idx, row -> "pkt_${row.type}_${row.name}_$idx" },
                    contentType = { _, _ -> "packet_row" },
                ) { i, row ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument)
                            .padding(horizontal = 16.dp),
                    ) {
                        PacketRow(row)
                        if (i + 1 < packetReadout.rows.size) {
                            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(tokens.borderHairline))
                        }
                    }
                }
                item(key = "packets_footer", contentType = "panel_footer") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        Spacer(Modifier.height(14.dp))
                        GooseGridRule()
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Connection Log: virtualized rows inside LazyColumn
                item(key = "connection_log_header", contentType = "panel_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        GooseGridRule()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "CONNECTION LOG",
                                style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                maxLines = 1,
                            )
                            Text(
                                text = "${ledger.size} EVENTS",
                                style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (ledger.isEmpty()) {
                    item(key = "connection_log_empty", contentType = "empty") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument)
                                .padding(horizontal = 16.dp),
                        ) {
                            GooseEmptyState(
                                title = "No link transitions yet",
                                reason = "Connect or pair your strap to log link events",
                                actionLabel = if (link.connected) "SYNC" else "CONNECT",
                                onAction = { if (link.connected) viewModel.syncNow() else viewModel.connect() },
                            )
                        }
                    }
                } else {
                    itemsIndexed(
                        items = shownLedger,
                        key = { _, entry -> "ledger_${entry.seq}" },
                        contentType = { _, _ -> "ledger_row" },
                    ) { idx, entry ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument)
                                .padding(horizontal = 16.dp),
                        ) {
                            ConnectionLogRow(
                                seq = entry.seq,
                                event = entry.event,
                                from = entry.from,
                                to = entry.to,
                                refused = entry.refused,
                            )
                            if (idx < shownLedger.lastIndex) GooseHairlineDivider()
                        }
                    }
                    if (ledger.size > CONNECTION_LOG_COLLAPSED_COUNT) {
                        item(key = "connection_log_toggle", contentType = "toggle_button") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(horizontal = 16.dp),
                            ) {
                                GooseHairlineDivider()
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .goosePressable(pressedScale = 0.985f) { showAllLog = !showAllLog },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (showAllLog) "LATEST $CONNECTION_LOG_COLLAPSED_COUNT" else "SHOW ALL (${ledger.size})",
                                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "connection_log_footer", contentType = "panel_footer") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        Spacer(Modifier.height(14.dp))
                        GooseGridRule()
                    }
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    if (showMergeSheet) {
        GooseWhoopMergeSheet(
            keeperName = mergeOffer?.keeperName ?: link.advertisingName ?: "WHOOP strap",
            onConfirmMerge = {
                showMergeSheet = false
                mergeBackupPicker.launch(viewModel.whoopMergeBackupName())
            },
            onDismiss = { showMergeSheet = false },
        )
    }
}

private val THIRD_DIVIDERS: FloatArray = floatArrayOf(1f / 3f, 2f / 3f)
private val ONE_THIRD_DIVIDER: FloatArray = floatArrayOf(1f / 3f)
private val PACKET_TABLE_HEADER = StrapPacketRow("TYPE", "STREAM", "COUNT", "LAST", PacketTone.ZERO)

@Composable
private fun StrapGridRow(
    dividerFractions: FloatArray,
    dividerColor: Color,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val stroke = 0.5.dp.toPx()
                for (frac in dividerFractions) {
                    val x = size.width * frac
                    drawLine(
                        color = dividerColor,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = stroke,
                    )
                }
            },
        content = content,
    )
}

@Composable
private fun StrapHubHeader(
    viewModel: AppViewModel,
    bgServiceActive: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val status by remember(viewModel) {
        viewModel.live.map(StrapHeaderStatusSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = StrapHeaderStatusSlice.from(viewModel.live.value))
    val btExplicitlyOff = remember(status.connected, status.scanning, status.statusNote, bgServiceActive) {
        val adapter = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        adapter != null && !adapter.isEnabled
    }
    val headerLinkLabel = when {
        status.connected -> status.linkState.uppercase()
        status.scanning -> "SCANNING"
        btExplicitlyOff -> "BLUETOOTH OFF"
        else -> "DISCONNECTED"
    }
    GooseSubpageHeader(
        title = "Strap Hub",
        subtitle = "${status.advertisingName ?: "WHOOP strap"} · $headerLinkLabel",
        onBack = onBack,
        instrumentMode = true,
    )
}

@Composable
private fun StrapConnectionPanel(
    viewModel: AppViewModel,
    bgServiceActive: Boolean,
    ackEnabled: Boolean,
    drainReadout: StrapDrainReadout,
    onOpenDevices: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val conn by remember(viewModel) {
        viewModel.live.map(StrapConnectionUiSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = StrapConnectionUiSlice.from(viewModel.live.value))
    val truth by viewModel.strapOperationalTruth.collectAsStateWithLifecycle()
    val stateColor = if (truth == com.noop.ble.control.StrapOperationalTruth.Status.READY)
        tokens.signalRecoveryHigh else tokens.signalWarning
    val stateLabel = truth.badge
    val btExplicitlyOff = remember(conn.connected, conn.scanning, conn.statusNote, bgServiceActive) {
        val adapter = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        adapter != null && !adapter.isEnabled
    }
    val canDisconnect = GooseLogic.canDisconnectStrap(
        connected = conn.connected,
        scanning = conn.scanning,
        bonded = conn.bonded,
        backgroundServiceActive = bgServiceActive,
    )
    GooseInstrumentPanel(
        title = "CONNECTION",
        trailing = stateLabel,
        trailingColor = stateColor,
    ) {
        if (conn.connected || conn.scanning) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(stateColor))
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(conn.advertisingName ?: "WHOOP strap", style = GooseType.CardTitle)
                    Text("Link: ${conn.linkState}", style = GooseType.MonoCaption)
                }
            }
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider()
        }

        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
            HardwareGridCell(
                label = "BATTERY",
                value = conn.batteryPctRounded?.let { "${it}%" } ?: "—",
                sub = if (conn.charging == true) "Charging" else conn.packSocPctRounded?.let { "Pack ${it}%" } ?: "Strap",
                modifier = Modifier.weight(1f),
            )
            HardwareGridCell(
                label = "VOLTAGE",
                value = GooseLogic.formatVoltageMv(conn.batteryMv),
                sub = "Pack",
                modifier = Modifier.weight(1f),
            )
            HardwareGridCell(
                label = "WRIST",
                value = when (conn.wristThisLink) {
                    true -> "On wrist"
                    false -> "Off wrist"
                    null -> if (conn.connected && conn.worn) "On wrist" else "Unknown"
                },
                sub = conn.historyLayoutVersion?.let { "Layout v$it" } ?: "BLE GATT",
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider()
        StrapGridRow(dividerFractions = THIRD_DIVIDERS, dividerColor = tokens.borderHairline) {
            HardwareGridCell(
                label = "SOURCE",
                value = drainReadout.source.value,
                sub = drainReadout.source.sub,
                modifier = Modifier.weight(1f),
            )
            HardwareGridCell(
                label = "LIVE %/HR",
                value = drainReadout.live.value,
                sub = drainReadout.live.sub,
                modifier = Modifier.weight(1f),
            )
            HardwareGridCell(
                label = "PASSIVE %/HR",
                value = drainReadout.passive.value,
                sub = drainReadout.passive.sub,
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider()

        Text(truth.reason, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
        conn.statusNote?.let { note ->
            Spacer(Modifier.height(10.dp))
            Text(note, style = GooseType.MonoCaption.copy(color = GooseColors.Muted))
        }

        Spacer(Modifier.height(14.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val primaryEnabled = truth.action != null || conn.connected
            val primaryFg = if (primaryEnabled) tokens.contentPrimary else tokens.contentTertiary
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.surfaceElevated)
                    .border(1.dp, tokens.borderHairline, RoundedCornerShape(10.dp))
                    .goosePressable(enabled = primaryEnabled, pressedScale = 0.97f) {
                        truth.action?.let(viewModel::performOperationalAction) ?: viewModel.syncNow()
                    }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = if (conn.connected) Icons.Rounded.Sync else Icons.Rounded.Bluetooth,
                    contentDescription = null,
                    tint = primaryFg,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = truth.action?.label ?: when {
                        conn.connected && ackEnabled -> "Sync Now"
                        conn.connected -> "Peek Sync"
                        btExplicitlyOff -> "Bluetooth Off"
                        else -> "Connect"
                    },
                    style = GooseType.TabularSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = primaryFg,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            GooseGhostButton(
                text = if (canDisconnect) "Disconnect" else "Pair / Devices",
                onClick = { if (canDisconnect) viewModel.disconnect() else onOpenDevices() },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            )
        }
    }
}

@Composable
private fun StrapSafetyStatusPanel(
    viewModel: AppViewModel,
    backgroundConnection: Boolean,
    onBackgroundConnectionChange: (Boolean) -> Unit,
    bgServiceActive: Boolean,
    companionReadout: StrapCompanionReadout,
    ackEnabled: Boolean,
    strapWritesEnabled: Boolean,
    unbondedOffloadEnabled: Boolean,
    ecgGateEnabled: Boolean,
    imuGateEnabled: Boolean,
    lastOffloadAttempt: OffloadAttempt?,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val syncSlice by remember(viewModel) {
        viewModel.live.map(StrapSafetySyncSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = StrapSafetySyncSlice.from(viewModel.live.value))
    val lastActivityRow = remember(lastOffloadAttempt, syncSlice, ackEnabled) {
        GooseStrapHistory.lastSyncOrPeekRow(
            lastAttempt = lastOffloadAttempt,
            lastSyncAt = syncSlice.lastSyncAt,
            lastPeekAt = syncSlice.lastPeekAt,
            ackEnabled = ackEnabled,
            syncChunks = syncSlice.syncChunksThisSession,
            decodedChunks = syncSlice.decodedChunksThisSession,
        )
    }

    // Protocol & Safety Gates (Background Connection + Companion Presence + read-only safety status;
    // all 4 fail-closed BLE safety gates are controlled solely in Hardware & Engineering Lab)
    GooseInstrumentPanel(
        title = "CONNECTION & SAFETY STATUS",
        trailing = if (ackEnabled) "ACK 23 ON" else "PEEK ONLY",
        trailingColor = if (ackEnabled) tokens.signalWarning else tokens.contentSecondary,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Keep Connected in Background", style = GooseType.CardTitle)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        backgroundConnection && bgServiceActive -> "Active · stops automatically when Bluetooth turns off"
                        backgroundConnection -> "Enabled · promotes on connect (stops on Bluetooth off)"
                        else -> "OFF · connects only while Goose is open"
                    },
                    style = GooseType.MonoCaption,
                )
            }
            Switch(
                checked = backgroundConnection,
                onCheckedChange = onBackgroundConnectionChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = tokens.signalLabActive,
                    checkedTrackColor = tokens.signalLabActive.copy(alpha = 0.28f),
                    checkedBorderColor = tokens.signalLabActive.copy(alpha = 0.65f),
                    uncheckedThumbColor = tokens.contentSecondary,
                    uncheckedTrackColor = tokens.surfaceElevated,
                    uncheckedBorderColor = tokens.borderGridRule,
                ),
            )
        }

        Spacer(Modifier.height(12.dp))
        GooseHairlineDivider()
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Companion Presence", style = GooseType.CardTitle)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = companionReadout.label,
                    style = GooseType.MonoCaption.copy(color = companionToneColor(companionReadout.tone)),
                )
            }
            Switch(
                modifier = Modifier.semantics { contentDescription = "Companion Presence" },
                checked = companionReadout.checked,
                enabled = companionReadout.switchEnabled,
                onCheckedChange = { enable ->
                    if (!enable) {
                        viewModel.disableCompanion()
                    } else {
                        context.findComponentActivity()?.let(viewModel::requestCompanionEnable)
                    }
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = tokens.signalLabActive,
                    checkedTrackColor = tokens.signalLabActive.copy(alpha = 0.28f),
                    checkedBorderColor = tokens.signalLabActive.copy(alpha = 0.65f),
                    uncheckedThumbColor = tokens.contentSecondary,
                    uncheckedTrackColor = tokens.surfaceElevated,
                    uncheckedBorderColor = tokens.borderGridRule,
                ),
            )
        }

        if (SamsungBackgroundSettings.visible()) {
            TextButton(onClick = { SamsungBackgroundSettings.open(context) }) {
                Text("Never sleeping apps", color = tokens.contentPrimary)
            }
        }

        Spacer(Modifier.height(12.dp))
        GooseHairlineDivider()
        GooseInstrumentKvRow(
            key = "HISTORY ACK (23)",
            value = if (ackEnabled) "ON · ACK 23" else "OFF · PEEK ONLY",
            valueColor = if (ackEnabled) tokens.signalWarning else tokens.contentSecondary,
            showRule = true,
        )
        GooseInstrumentKvRow(
            key = "STRAP SETTING WRITES",
            value = if (strapWritesEnabled) "ARMED" else "LOCKED (OFF)",
            valueColor = if (strapWritesEnabled) tokens.signalWarning else tokens.contentSecondary,
            showRule = true,
        )
        GooseInstrumentKvRow(
            key = "UNBONDED OFFLOAD",
            value = if (unbondedOffloadEnabled) "ON" else "OFF",
            valueColor = if (unbondedOffloadEnabled) tokens.signalWarning else tokens.contentTertiary,
            showRule = true,
        )
        GooseInstrumentKvRow(
            key = "CLASP ECG",
            value = if (ecgGateEnabled) "ARMED" else "OFF",
            valueColor = if (ecgGateEnabled) tokens.signalLabActive else tokens.contentTertiary,
            showRule = true,
        )
        GooseInstrumentKvRow(
            key = "100 HZ IMU",
            value = if (imuGateEnabled) "ARMED" else "OFF",
            valueColor = if (imuGateEnabled) tokens.signalLabActive else tokens.contentTertiary,
            showRule = true,
        )
        GooseInstrumentKvRow(
            key = lastActivityRow.key,
            value = lastActivityRow.value,
            delta = lastActivityRow.delta,
            showRule = false,
        )
        if (syncSlice.lastSyncError != null) {
            Text(
                text = "ERROR: ${syncSlice.lastSyncError}",
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
    }
}

@Composable
private fun StrapHardwareUtilitiesSection(
    viewModel: AppViewModel,
    onOpenDevices: () -> Unit,
    onShareStrapLog: () -> Unit,
    onShareLinkLedger: () -> Unit,
) {
    val linkFlags by remember(viewModel) {
        viewModel.live.map { it.connected to it.bonded }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.live.value.let { it.connected to it.bonded })
    val (connected, bonded) = linkFlags
    // Secondary Hardware Utilities (bare monochrome icons; offline-only rows dimmed when disconnected)
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        GooseSectionHeader(title = "HARDWARE UTILITIES")
        GooseHairlineRow(
            icon = Icons.Rounded.BatteryChargingFull,
            iconTint = GooseColors.Muted,
            title = "Refresh Battery Reading",
            subtitle = "Query strap battery level & voltage",
            onClick = if (connected) { { viewModel.getBattery() } } else null,
            modifier = Modifier.graphicsLayer { alpha = if (connected) 1f else 0.42f },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.NotificationsActive,
            iconTint = GooseColors.Muted,
            title = "Test Strap Haptic Buzz",
            subtitle = "Trigger strap vibration motor",
            onClick = if (connected && bonded) { { viewModel.buzzStrapOnce() } } else null,
            modifier = Modifier.graphicsLayer { alpha = if (connected && bonded) 1f else 0.42f },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Download,
            iconTint = GooseColors.Muted,
            title = "Export BLE Strap Log",
            subtitle = "Export local diagnostics log",
            onClick = onShareStrapLog,
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Download,
            iconTint = GooseColors.Muted,
            title = "Export Link Ledger",
            onClick = onShareLinkLedger,
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Bluetooth,
            iconTint = GooseColors.Muted,
            title = "Manage Paired Devices",
            subtitle = "Pair, switch active strap, or inspect registry",
            onClick = onOpenDevices,
        )
        GooseHairlineDivider()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseWhoopMergeSheet(
    keeperName: String,
    onConfirmMerge: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        ) {
            Text("COMBINE DUPLICATE WHOOP ENTRIES", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Spacer(Modifier.height(6.dp))
            Text("Keep $keeperName connected", style = GooseType.CardTitle)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "A verified .noopbak safety backup is written before any row moves. If backup creation fails or is cancelled, zero rows are modified.",
                style = GooseType.Body.copy(color = tokens.contentSecondary),
            )
            Spacer(Modifier.height(18.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = "Back Up & Merge",
                    onClick = onConfirmMerge,
                    modifier = Modifier.weight(1.3f),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun HardwareGridCell(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
    valueColor: Color = GooseTheme.tokens.contentPrimary,
    subColor: Color = GooseTheme.tokens.contentTertiary,
    subMaxLines: Int = 1,
    extra: (@Composable () -> Unit)? = null,
) {
    Column(modifier = modifier.padding(vertical = 10.dp, horizontal = 8.dp)) {
        Box(modifier = Modifier.height(14.dp), contentAlignment = Alignment.BottomStart) {
            Text(label, style = GooseType.MonoLabel.copy(color = GooseTheme.tokens.contentTertiary), maxLines = 1)
        }
        Spacer(Modifier.height(4.dp))
        Box(modifier = Modifier.height(22.dp), contentAlignment = Alignment.BottomStart) {
            Text(
                text = value,
                style = GooseType.CardTitle.copy(color = valueColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(2.dp))
        Box(modifier = Modifier.heightIn(min = 15.dp), contentAlignment = Alignment.BottomStart) {
            Text(
                text = sub,
                style = GooseType.MonoCaption.copy(color = subColor),
                maxLines = subMaxLines,
                overflow = if (subMaxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        }
        extra?.invoke()
    }
}


private const val PACKETS_POLL_MS = 2_000L

private fun timeBaseToneColor(tone: TimeBaseTone, tokens: GooseTokens): Color = when (tone) {
    TimeBaseTone.SETTLED -> tokens.contentPrimary
    TimeBaseTone.UNSETTLED -> tokens.contentTertiary
    TimeBaseTone.WARNING -> tokens.signalWarning
}

private fun packetToneColor(tone: PacketTone, value: Color): Color = when (tone) {
    PacketTone.VALUE -> value
    PacketTone.ZERO -> GooseColors.Tertiary
    PacketTone.UNKNOWN -> GooseColors.Warning
}

private fun companionToneColor(tone: CompanionTone): Color = when (tone) {
    CompanionTone.QUIET -> GooseColors.Muted
    CompanionTone.DIM -> GooseColors.Tertiary
    CompanionTone.PENDING -> GooseColors.Muted
    CompanionTone.HELD -> GooseColors.Bone
    CompanionTone.LIVE -> GooseColors.LabActive
    CompanionTone.WARN -> GooseColors.Warning
}

private fun Context.findComponentActivity(): ComponentActivity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is ComponentActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** One PACKETS line: type, stream name, count, last receipt. Tabular figures, so counts tick in place. */
@Composable
private fun PacketRow(row: StrapPacketRow, header: Boolean = false) {
    val tokens = GooseTheme.tokens
    val strong = if (header) tokens.contentTertiary else when (row.tone) {
        PacketTone.VALUE -> tokens.contentPrimary
        PacketTone.ZERO -> tokens.contentTertiary
        PacketTone.UNKNOWN -> tokens.signalWarning
    }
    val soft = if (header) tokens.contentTertiary else when (row.tone) {
        PacketTone.VALUE -> tokens.contentSecondary
        PacketTone.ZERO -> tokens.contentTertiary
        PacketTone.UNKNOWN -> tokens.signalWarning
    }
    val time = if (row.tone == PacketTone.ZERO || header) tokens.contentTertiary else tokens.contentSecondary
    val figure = if (header) GooseType.MonoLabel else GooseType.MonoValue
    val caption = if (header) GooseType.MonoLabel else GooseType.MonoCaption
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 28.dp)
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.width(44.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (row.child && !header) {
                Text(
                    text = "└",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
                Spacer(Modifier.width(2.dp))
            }
            Text(
                text = row.type,
                style = figure.copy(color = if (row.child) soft else strong),
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = row.name,
            style = caption.copy(color = soft),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = row.count,
            style = figure.copy(color = strong),
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = row.last,
            style = caption.copy(color = time),
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(74.dp),
        )
    }
}

@Composable
private fun ConnectionLogRow(
    seq: Int,
    event: String,
    from: String,
    to: String,
    refused: String?,
) {
    val tokens = GooseTheme.tokens
    val isRefused = refused != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = String.format(Locale.ROOT, "#%02d", seq),
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                modifier = Modifier.width(34.dp),
                maxLines = 1,
            )
            Text(
                text = event,
                style = GooseType.MonoCaption.copy(
                    color = if (isRefused) tokens.signalWarning else tokens.contentPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isRefused) {
                Text(
                    text = "REFUSED",
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    modifier = Modifier
                        .clip(RoundedCornerShape(3.dp))
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.signalWarning.copy(alpha = 0.65f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    maxLines = 1,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 42.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$from → $to",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (refused != null) {
            Text(
                text = refused,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                modifier = Modifier.padding(start = 42.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
