package com.noop.ui.device

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.analytics.BatteryEstimator
import com.noop.ble.LiveState
import com.noop.ble.PuffinExperiment
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopConnectionService
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.link.LinkTransitionResult
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.OffloadAttempt
import com.noop.core.CoreBackup
import com.noop.core.CoreDailyRows
import com.noop.core.CoreDeviceData
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.GooseDayProvenance
import com.noop.ui.LogExport
import com.noop.ui.WhoopMergeRunner
import com.noop.ui.GooseLogic
import com.noop.ui.StrapCompanionReadout
import com.noop.ui.StrapDrainReadout
import com.noop.ui.StrapIdentityReadout
import com.noop.ui.StrapPacketReadout
import com.noop.ui.StrapTimeBaseReadout
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.glossary.GooseDataSourceKind
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.rememberRequestScan
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local/imported biometric history provenance used when live BLE sync has not occurred yet. */
internal data class LocalBiometricHistoryProvenance(
    val hasLocalHistory: Boolean = false,
    val isImported: Boolean = false,
    val latestDay: LocalDate? = null,
    val latestNightEndSec: Long? = null,
) {
    fun formatFallbackTimeLabel(
        dates: GooseDateFormats,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? = when {
        latestNightEndSec != null && latestNightEndSec > 0L ->
            dates.dayTime(Instant.ofEpochSecond(latestNightEndSec), zone)
        latestDay != null -> dates.dayMonth(latestDay)
        else -> null
    }
}

/** Checks off-main whether imported or demo biometric history exists in Core / Room. */
internal suspend fun readLocalBiometricHistoryProvenance(
    context: Context,
    viewModel: AppViewModel,
    recentDays: List<DailyMetric>,
    zone: ZoneId = ZoneId.systemDefault(),
): LocalBiometricHistoryProvenance = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val latestMetric = recentDays.maxByOrNull { it.day }
        ?: runCatching {
            viewModel.repo.dailyMetrics(WhoopRepository.WHOOP_SOURCE, "0000-01-01", "9999-12-31")
                .maxByOrNull { it.day }
        }.getOrNull()
    val latestNight = runCatching {
        val horizon = System.currentTimeMillis() / 1000L + 86_400L
        CoreRead.nights(0L, horizon).maxByOrNull { it.endTs }
    }.getOrNull()
    val hasAnyCoreDay = runCatching { CoreDailyRows.hasAnyDay() == true }.getOrDefault(false)
    val latestDay = latestMetric?.let { runCatching { LocalDate.parse(it.day) }.getOrNull() }
        ?: latestNight?.endTs?.takeIf { it > 0L }?.let {
            Instant.ofEpochSecond(it).atZone(zone).toLocalDate()
        }
    val isImported = when {
        latestMetric != null ->
            GooseSourceLabel.fromDaySource(latestMetric.deviceId) == GooseDataSourceKind.IMPORTED_HISTORY ||
                GooseLogic.provenanceForDailyMetric(latestMetric) == GooseDayProvenance.WhoopCsvImport
        latestNight != null ->
            GooseSourceLabel.fromDaySource(viewModel.activeStrapId) == GooseDataSourceKind.IMPORTED_HISTORY
        else -> false
    }
    LocalBiometricHistoryProvenance(
        hasLocalHistory = latestMetric != null || latestNight != null || hasAnyCoreDay,
        isImported = isImported,
        latestDay = latestDay,
        latestNightEndSec = latestNight?.endTs?.takeIf { it > 0L },
    )
}

/** Everything the Strap Hub reads, polled and collected in one place so the page below only lays it out. */
internal class StrapHubState(
    val link: StrapHubLinkSlice,
    val bgServiceActive: Boolean,
    val backgroundConnection: Boolean,
    val onBackgroundConnectionChange: (Boolean) -> Unit,
    val ackEnabled: Boolean,
    val strapWritesEnabled: Boolean,
    val unbondedOffloadEnabled: Boolean,
    val ecgGateEnabled: Boolean,
    val imuGateEnabled: Boolean,
    val mergeState: WhoopMergeRunner.State,
    val mergeOffer: CoreDeviceData.MergeOffer?,
    val startMergeBackup: () -> Unit,
    val ledger: List<LinkTransitionResult>,
    val packetReadout: StrapPacketReadout,
    val identityReadout: StrapIdentityReadout,
    val timeBaseReadout: StrapTimeBaseReadout,
    val timeBaseTones: TimeBaseCellTones,
    val companionReadout: StrapCompanionReadout,
    val lastOffloadAttempt: OffloadAttempt?,
    val historyReadout: StrapHistoryReadout,
    val backlogFraction: Float?,
    val drainReadout: StrapDrainReadout,
    val memoryHeadroom: StrapMemoryHeadroom?,
    val clockOffsetChange: Pair<String, String>?,
    val localProvenance: LocalBiometricHistoryProvenance,
    val requestConnect: () -> Unit,
    val shareStrapLog: () -> Unit,
    val shareLinkLedger: () -> Unit,
)

@Composable
internal fun rememberStrapHubState(viewModel: AppViewModel): StrapHubState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestConnect = rememberRequestScan { viewModel.connect() }
    val initialLink = remember(viewModel) { StrapHubLinkSlice.from(viewModel.live.value) }
    val link by remember(viewModel) {
        viewModel.live.map(StrapHubLinkSlice::from).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialLink)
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
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val syncAt by remember(viewModel) {
        viewModel.live.map { it.lastSyncAt ?: it.lastPeekAt }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    var localProvenance by remember(selectedStrap) { mutableStateOf(LocalBiometricHistoryProvenance()) }
    LaunchedEffect(selectedStrap, syncAt, coreRevision, recentDays) {
        localProvenance = if (syncAt != null && syncAt!! > 0L) {
            LocalBiometricHistoryProvenance()
        } else {
            readLocalBiometricHistoryProvenance(context, viewModel, recentDays)
        }
    }
    var clockOffsetChange by remember(selectedStrap) { mutableStateOf<Pair<String, String>?>(null) }
    var drainReadout by remember(selectedStrap) {
        mutableStateOf(GooseLogic.strapDrainReadout(emptyList(), emptyList(), BatteryEstimator.ratedLifeHoursWhoop5, 0))
    }
    LaunchedEffect(selectedStrap, link.linkState, identityRevision, batteryRevision, coreRevision, lifecycleOwner) {
        // Swift can commit without changing the gauge or Kotlin's revision. Refresh local rows only.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val (drain, offsetChange) = withContext(Dispatchers.IO) {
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
                    GooseLogic.strapDrainReadout(readings, links, rated, nowMs, otherLinks) to strapClockOffsetChange(links)
                }
                drainReadout = drain
                clockOffsetChange = offsetChange
                delay(30_000L)
            }
        }
    }

    return StrapHubState(
        link = link, bgServiceActive = bgServiceActive, backgroundConnection = backgroundConnection,
        onBackgroundConnectionChange = { enabled ->
            backgroundConnection = enabled
            viewModel.setBackgroundConnection(enabled)
        },
        ackEnabled = ackEnabled, strapWritesEnabled = strapWritesEnabled, unbondedOffloadEnabled = unbondedOffloadEnabled,
        ecgGateEnabled = ecgGateEnabled, imuGateEnabled = imuGateEnabled, mergeState = mergeState, mergeOffer = mergeOffer,
        startMergeBackup = { mergeBackupPicker.launch(viewModel.whoopMergeBackupName()) },
        ledger = ledger, packetReadout = packetReadout, identityReadout = identityReadout, timeBaseReadout = timeBaseReadout,
        timeBaseTones = timeBaseTones, companionReadout = companionReadout, lastOffloadAttempt = lastOffloadAttempt,
        historyReadout = historyReadout, backlogFraction = backlogFraction, drainReadout = drainReadout,
        memoryHeadroom = remember(lastOffloadAttempt) { strapMemoryHeadroom(lastOffloadAttempt) },
        clockOffsetChange = clockOffsetChange,
        localProvenance = localProvenance,
        requestConnect = requestConnect,
        shareStrapLog = { scope.launch { LogExport.shareStrapLog(context, viewModel.ble.exportLogText()) } },
        shareLinkLedger = { scope.launch { LogExport.shareLinkLedger(context) { viewModel.ble.exportLinkLedgerJson() } } },
    )
}
