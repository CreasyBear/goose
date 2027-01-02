package com.noop.ble

import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.noop.ble.clock.LinkClock
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue
import com.noop.ble.link.LinkController
import com.noop.ble.offload.HistoryController
import com.noop.core.StrapNativeSession
import com.noop.data.WhoopRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Process-scoped composition root for [WhoopBleClient] (`RC-H4 Wave 3`).
 *
 * Instantiates the 7 `:ble-*` module controllers/ports (`LinkClock`, `GattQueue`, `BudgetedScan`,
 * `LinkController`, `HistoryController`, `StrapNativeSession`, `StrapOperationalTruth`) and the
 * 16 app-owned domain adapters so [WhoopBleClient] remains a thin public facade (`<= 376` lines)
 * with zero mutable GATT handles, queues, retry counters, timer tokens, or locks.
 */
internal class WhoopClientAssembly(
    internal val context: Context,
    internal val repository: WhoopRepository,
    @Volatile internal var deviceId: String,
    internal val puffinExperiment: PuffinExperiment,
    internal val gattOpsFactory: (BluetoothGatt) -> GattOps,
    internal val successfulOffloadSink: () -> Unit,
    bleLooper: Looper,
    internal val writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
) {
    internal val isSampleMode: Boolean get() = writerAdmission?.isSampleMode == true

    /** The sync stops while a page shows the sample person. What the strap sends live is the user's own and goes on. */
    internal fun pauseForSampleMode() {
        history.sync.linkEnded()
        projection._state.update { if (it.hasPersistedSyncHold) it.copy(hasPersistedSyncHold = false) else it }
        if (history.backfilling) {
            bumpOffloadGeneration()
            if (handler.looper.thread.isAlive) {
                handler.post { exitBackfilling("sample-mode") }
            } else {
                history.backfilling = false
                projection.transferLease.endHistory()
            }
        }
    }

    internal fun resumeFromSampleMode() {
        log("Sample mode exited: strap live & backfill intake resumed")
        refreshPersistedSyncHold()
        if (handler.looper.thread.isAlive) {
            handler.post {
                if (!isSampleMode && projection._state.value.connected && link.connectHandshakeDone && !history.backfilling) {
                    beginBackfill(BackfillTrigger.FOREGROUND)
                }
            }
        }
    }
    @Volatile internal var disposed: Boolean = false
    internal val clock: LinkClock = LinkClock(SystemClock::elapsedRealtime)
    internal val handler: Handler = Handler(bleLooper)
    internal val bleDispatcher = handler.asCoroutineDispatcher("goose-ble-gatt").immediate
    internal val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val linkController: LinkController = LinkController.create(clock)
    internal val historyController: HistoryController = HistoryController.create(clock)
    internal val scanOwner: BudgetedScan = BudgetedScan.forApplication(context, bleLooper)
    internal val operations: GattQueue = GattQueue.create(
        handler = handler,
        writeOrDescriptorActive = { commands.writeInFlight || commands.cccdInFlight },
        retire = { handle, generation -> onOperationTimeout(handle, generation) },
        clock = clock,
        onOptionalReadTimeout = { handle, generation, kind -> onOptionalOperationTimeout(handle, generation, kind) },
    )

    internal val strapLog = WhoopStrapLogState(this)
    internal val probes = WhoopConfigProbesState(this)
    internal val capture = WhoopCaptureCoordinatorState(this)
    internal val projection = WhoopLiveProjectionState(this)
    internal val target = WhoopTargetSelectionState(this)
    internal val diagnostics = WhoopLinkDiagnosticsState(this)
    internal val sharing = WhoopSharingControllerState(this)
    internal val deviceCommands = WhoopDeviceCommandsState(this)
    internal val commands = WhoopCommandSenderState(this)
    internal val livePersistence = WhoopLivePersistenceState(this)
    internal val liveEffects = WhoopLiveEffectsState(this)
    internal val history = WhoopHistoryStoreState(this)
    internal val captureArchive = WhoopCaptureArchiveState(this)
    internal val link = WhoopLinkConnectionState(this)
    internal val decoder = WhoopFrameDecoderState(this)

    init {
        seedLastSyncFromActiveStrap()
        refreshPersistedSyncHold()
        // The shared core's daily pass writes into the same strap log as this client (Apple: `AppModel` wires
        // `AppAnalysisHost.diagnosticSink` to `live.append(log:)`).
        com.noop.core.CoreRuntime.passLogSink = { line -> log(line) }
        ioScope.launch { offerLeftLiveReadings() }
        PuffinExperiment.registerDeepDataOptOutListener(commands.deepDataOptOutListener)
        com.noop.prefs.NoopPrefs.registerSettingWritesOptOutListener(commands.settingWritesOptOutListener)
        runCatching {
            context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(commands.experimentPrefListener)
            com.noop.prefs.NoopPrefs.of(context)
                .registerOnSharedPreferenceChangeListener(commands.noopPrefListener)
        }
        capture.imuSession
        val initialOwner = deviceId
        val epoch = StrapNativeSession.activeSelection
        handler.post {
            if (deviceId == initialOwner &&
                StrapNativeSession.activeSelection === epoch &&
                capture.captureAlias?.old != initialOwner
            ) {
                capture.imuSession.onDeviceSelected(initialOwner)
            }
        }
    }
}
