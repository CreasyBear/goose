package com.noop.ui.device

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.ble.StrapResume
import com.noop.ble.WhoopBleClient
import com.noop.ble.control.StrapOperationalTruth.Status
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.GooseSessionClocks
import com.noop.core.StrapNativeSession
import com.noop.corebridge.DiagnosticsAdapter
import com.noop.data.ToolsAndMoreStore
import com.noop.testcentre.DisplayPerformanceMonitor
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestDomain
import com.noop.ui.AppViewModel
import com.noop.ui.DiagnosticsPage
import com.noop.ui.DiagnosticsPageIntent
import com.noop.ui.DiagnosticsRead
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseSettingsPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal class GateConfirm(val title: String, val body: String, val confirmLabel: String, val onConfirm: () -> Unit)

/** The selection token changes even for A → B → A. Never persist it or put an ID on a page. */
internal class DiagnosticsSession(private val context: Context, private val ble: WhoopBleClient) {
    private val admission = NoopApplication.writerAdmissionOrNull(context)
    private val generation = admission?.currentGeneration()
    private val selection = StrapNativeSession.activeSelection
    val device = ble.imuSession.deviceKey

    fun current() = !ecgSampleActive(context) && admission != null && !admission.isSampleMode &&
        !ble.assembly.disposed && !admission.isQuarantined && admission.isStartupBarrierOpen && admission.currentGeneration() == generation &&
        selection === StrapNativeSession.activeSelection && device == ble.imuSession.deviceKey &&
        (selection.id == null || selection.id == device)

    fun read(
        mg: Boolean = ble.whoop5VariantFlow.value.isMG,
        ecgBusy: Boolean = ble.ecgMayBeRunning,
    ): DiagnosticsAdapter.Read {
        val live = ble.state.value
        val truth = ble.strapOperationalTruth.value
        val controller = ble.imuSession
        val state = controller.state.value
        return DiagnosticsAdapter.diagnostics(DiagnosticsAdapter.Query(
            sample = admission?.isSampleMode == true,
            current = current(),
            permission = StrapResume.permitted(context) && truth != Status.REVOKED,
            connected = live.connected && ble.activeDeviceIsWhoop && when (truth) {
                Status.OTHER_DEVICE, Status.DISCONNECTED, Status.RADIO_OFF, Status.DEFERRED -> false
                else -> true
            },
            encrypted = live.encryptedBond,
            mg = mg,
            consent = ble.assembly.puffinExperiment.imuEnabled,
            historyBlocked = live.historyCaptureBlocked,
            ecgBusy = ecgBusy,
            active = state.active, pending = state.pending,
            ownsSession = controller.producerBelongsTo(device),
            rateHz = state.reading.rates.lastOrNull(),
        ))
    }
}

@Composable
internal fun rememberDiagnosticsSession(ble: WhoopBleClient): DiagnosticsSession {
    val context = LocalContext.current
    val generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration()
    // Observe identity changes without discarding a running capture on a link retry.
    val selection by ble.assembly.projection.operationalSelection.collectAsStateWithLifecycle()
    return remember(context, ble, selection, generation, ble.imuSession.deviceKey) { DiagnosticsSession(context, ble) }
}

private enum class Section(val title: String) {
    Overview("Diagnostics"), Sensors("Sensors"), System("System and logs"), Bluetooth("Advanced Bluetooth")
}

// Existing fixture entry. Live routing supplies the dedicated archive destination.
@Composable
fun DiagnosticsScreen(viewModel: AppViewModel, onBack: () -> Unit, onOpenStrapHub: () -> Unit, onOpenBackupSync: () -> Unit) =
    DiagnosticsRoute(viewModel, onBack, onOpenStrapHub, onOpenBackupSync, null)

@Composable
fun DiagnosticsRoute(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onOpenEcg: (() -> Unit)?,
) {
    if (ecgInSample()) {
        GooseSettingsPage(header = GooseHeader("Diagnostics", back = GooseAction("Back", run = onBack)),
            sections = emptyList(), card = { DiagnosticsPage(DiagnosticsRead(sample = true)) {} })
        return
    }
    val selected by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val session = rememberDiagnosticsSession(viewModel.ble)
    key(session, selected) {
        DiagnosticsHost(viewModel, session, onBack, onOpenStrapHub, onOpenBackupSync, onOpenEcg)
    }
}

@Composable
private fun DiagnosticsHost(
    viewModel: AppViewModel,
    session: DiagnosticsSession,
    onBack: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onOpenEcg: (() -> Unit)?,
) {
    val context = LocalContext.current
    val ble = viewModel.ble
    val live by viewModel.live.collectAsStateWithLifecycle()
    val chrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val motion by ble.imuSession.state.collectAsStateWithLifecycle()
    val centre = remember(context) { TestCentre.from(context) }
    var section by rememberSaveable { mutableStateOf(Section.Overview) }
    var showMotion by remember { mutableStateOf(false) }
    var pending by remember(live.connected, live.encryptedBond, section) { mutableStateOf<GateConfirm?>(null) }
    val back: () -> Unit = { if (section == Section.Overview) onBack() else section = Section.Overview }
    BackHandler(enabled = section != Section.Overview, onBack = back)
    val confirm: (GateConfirm) -> Unit = { gate ->
        val link = ble.assembly.history.connectGeneration
        pending = GateConfirm(gate.title, gate.body, gate.confirmLabel) {
            if (session.current() && link == ble.assembly.history.connectGeneration) gate.onConfirm()
        }
    }

    var monitor by remember { mutableStateOf(centre.active(TestDomain.DISPLAY)) }
    if (monitor && session.current()) {
        DisposableEffect(session) {
            DisplayPerformanceMonitor.dataVolumeProvider = {
                withContext(Dispatchers.IO) {
                    if (!session.current()) return@withContext null
                    ToolsAndMoreStore.readDataVolumeSnapshot(viewModel.repoHandle, session.device)
                        .takeIf { session.current() }
                }
            }
            DisplayPerformanceMonitor.start(context) { line ->
                if (session.current()) ble.externalLog(line, TestDomain.DISPLAY)
            }
            onDispose {
                DisplayPerformanceMonitor.stop()
                DisplayPerformanceMonitor.dataVolumeProvider = null
            }
        }
        LaunchedEffect(session) { DisplayPerformanceMonitor.emitDataVolume() }
    }

    key(section) {
        GooseSettingsPage(header = GooseHeader(title = section.title, back = GooseAction("Back", run = back)),
            sections = emptyList(), card = {
                Column {
                    when (section) {
                        Section.Overview -> DiagnosticsPage(DiagnosticsRead(
                            sample = false, link = chrome.state(sample = false).text,
                            battery = live.batteryPct?.takeIf { live.connected && !live.batteryIsOld && it in 0.0..100.0 }
                                ?.let { "${it.roundToInt()}%" },
                            bond = if (live.connected && live.encryptedBond) "Encrypted" else null,
                            synced = chrome.syncAtForStatus?.takeIf { it > 0 }?.let { at ->
                                val clock = GooseSessionClocks.current()
                                GooseFormatter.synced(at, clock.nowSec(), clock.zone)
                            },
                            archive = onOpenEcg != null && session.read().archive,
                            note = when {
                                motion.pending -> "Stop pending"
                                motion.active -> "Recording"
                                else -> "Off"
                            },
                        )) { intent ->
                            when (intent) {
                                DiagnosticsPageIntent.Strap -> onOpenStrapHub()
                                DiagnosticsPageIntent.Archive -> if (session.read().archive) onOpenEcg?.invoke()
                                DiagnosticsPageIntent.Motion -> showMotion = true
                                DiagnosticsPageIntent.Bluetooth -> section = Section.Bluetooth
                                DiagnosticsPageIntent.Sensors -> section = Section.Sensors
                                DiagnosticsPageIntent.System -> section = Section.System
                            }
                        }
                        Section.Sensors -> SensorTools(viewModel, session)
                        Section.Bluetooth -> BluetoothControls(viewModel, session, confirm)
                        Section.System -> {
                            SystemHealthRow(viewModel, onOpenStrapHub, onOpenBackupSync)
                            DiagnosticReports(viewModel, centre, session, confirm) { monitor = it }
                            PacketLogs(viewModel, session)
                        }
                    }
                }
            })
    }
    if (showMotion) MotionRoute(ble) { showMotion = false }
    pending?.let { gate ->
        GooseConfirmModal(title = gate.title, message = gate.body, confirmLabel = gate.confirmLabel,
            onConfirm = {
                if (pending === gate) {
                    pending = null
                    gate.onConfirm()
                }
            }, onDismiss = { pending = null })
    }
}
