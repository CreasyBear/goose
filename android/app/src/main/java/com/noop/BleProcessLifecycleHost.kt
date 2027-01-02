package com.noop

import android.app.Application
import android.content.Context
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.noop.ble.SourceCoordinator
import com.noop.ble.SourceIdentity
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopConnectionService
import com.noop.ble.WhoopModel
import com.noop.ble.companion.CompanionBackends
import com.noop.ble.companion.CompanionPresenceController
import com.noop.ble.companion.CompanionStartup
import com.noop.ble.companion.CompanionSwitch
import com.noop.ble.flushStrapLogArchiveNow
import com.noop.ble.shutdownAndAwaitActorTeardown
import com.noop.core.StrapNativeSession
import com.noop.core.runCatchingCancellable
import com.noop.data.ActiveDeviceResolution
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceRegistryDao
import com.noop.data.DeviceStatus
import com.noop.data.WhoopDatabase
import com.noop.data.WhoopRepository
import com.noop.domain.AppLanguagePrefs
import com.noop.prefs.NoopPrefs
import com.noop.push.SelfHostedPushScheduler
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.GooseSchedulerPolicy
import com.noop.stability.GooseSchedulerPolicy.Directive
import com.noop.stability.GooseSchedulerPolicy.SchedulerId
import com.noop.ui.resolveSelectedModel
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Process-scoped owner for the dedicated BLE actor thread, CDM companion controller, and multi-source client wiring. */
internal class BleProcessLifecycleHost(
    private val app: NoopApplication,
    private val startupIdentity: StartupDeviceIdentityCoordinator,
    private val activeWriters: ActiveSourceWriters,
    private val startupHost: () -> StartupIdentityHost,
    private val resolveModel: (WhoopModel?, WhoopModel?) -> WhoopModel?,
) {
    private val bleThreadLock = Any()
    private var bleThread: HandlerThread? = null

    internal fun buildCompanion(): CompanionPresenceController =
        CompanionPresenceController(
            platformSupported = CompanionBackends.isPlatformSupported(app),
            createBackend = { CompanionBackends.create(app) },
            switch = object : CompanionSwitch {
                override var enabled: Boolean
                    get() = NoopPrefs.companionPresence(app)
                    set(value) = NoopPrefs.setCompanionPresence(app, value)
            },
            onAppeared = ::onCompanionAppeared,
            log = { msg -> app.ble.externalLog(msg) },
            isAlreadyConnected = { app.isBleInitialized() && app.ble.state.value.connected },
            strapInUse = ::companionTargetAddress,
        )

    internal fun companionTargetAddress(): String? = runCatching {
        val snap = startupIdentity.snapshot()
        if (snap != null && snap.activeIsWhoop == false) return null
        CompanionBackends.normalizedAddress(
            snap?.activePeripheralId
                ?: app.ble.connectedPeripheralAddress.value
                ?: NoopPrefs.lastDevice(app)?.first,
        )
    }.getOrNull()

    private fun onCompanionAppeared(address: String, generation: Long) {
        if (!app.liveStartup.active || (app.isBleInitialized() && app.ble.state.value.connected)) return
        val model = runCatching {
            resolveModel(persistedWhoopModelOrNull(), NoopPrefs.lastDevice(app)?.second)
        }.getOrNull() ?: return
        app.ble.onCompanionAppeared(
            address,
            model,
            stillAllowed = {
                app.companion.isEnabledForGeneration(generation) &&
                    app.liveStartup.active &&
                    runCatching { NoopPrefs.backgroundConnection(app) }.getOrDefault(false) &&
                    WhoopConnectionService.isBluetoothEnabled(app) &&
                    address.trim().equals(companionTargetAddress(), ignoreCase = true)
            },
            onAttemptStarted = { runCatching { WhoopConnectionService.start(app) } },
        )
    }

    internal fun bleExecutionLooper(): Looper = synchronized(bleThreadLock) {
        val existing = bleThread
        if (existing != null && existing.isAlive) {
            existing.looper
        } else {
            HandlerThread("goose-ble-gatt").apply { start() }.also { bleThread = it }.looper
        }
    }

    internal fun bleExecutionThreadOrNull(): HandlerThread? = synchronized(bleThreadLock) { bleThread }

    internal fun finishDisposeBleExecutionOwner(timeoutMs: Long) {
        val owned = synchronized(bleThreadLock) { bleThread }
        if (owned != null) {
            check(Looper.myLooper() != owned.looper) {
                "disposeBleExecutionOwner must not run on the BLE actor thread"
            }
        }
        if (app.isBleInitialized()) {
            app.ble.assembly.shutdownAndAwaitActorTeardown(timeoutMs)
        }
        val toQuit = synchronized(bleThreadLock) {
            bleThread.also { bleThread = null }
        }
        if (toQuit != null) {
            toQuit.quitSafely()
            toQuit.join(timeoutMs)
        }
    }

    internal fun buildBleClient(): WhoopBleClient {
        val ctx = app.applicationContext
        val startupId = startupIdentity.whoopStartupDeviceId()
        return WhoopBleClient(
            ctx,
            repository = app.repository,
            deviceId = startupId,
            successfulOffloadSink = {
                val safeOn = CrashCapture.isSafeMode(ctx)
                if (GooseSchedulerPolicy.decide(SchedulerId.SELF_HOSTED_PUSH, safeOn) == Directive.SCHEDULE) {
                    SelfHostedPushScheduler.enqueueAfterSuccessfulOffload(ctx)
                }
            },
            bleLooper = app.bleExecutionLooper(),
        ).apply {
            if (startupId != app.activeDeviceId || startupIdentity.snapshot()?.activeIsWhoop == false) {
                setWhoopIsActiveDevice(false)
            }
            debugLogcat = NoopPrefs.debugLogging(ctx)
            activeWriters.attach(this, startupIdentity.initialWhoopDeviceId)
        }
    }

    internal fun buildSourceCoordinator(): SourceCoordinator =
        SourceCoordinator(
            context = app.applicationContext,
            registry = app.deviceRegistry,
            repository = app.repository,
            liveSink = { hr, rr, contact -> app.ble.publishExternalLiveHr(hr, rr, contact) },
            startWhoop = { app.ble.setWhoopIsActiveDevice(true); app.ble.connect(persistedWhoopModel()) },
            stopWhoop = {
                val stop = { app.ble.setWhoopIsActiveDevice(false); app.ble.disconnectSelectedLink() }
                val alias = startupHost().currentReconcilingSelection()?.takeIf { it.captureAlias }
                if (alias == null) stop() else alias.stopBeforePublish = stop
            },
            selectWhoopTarget = { id, pin, repoint ->
                val selection = startupHost().currentReconcilingSelection()
                if (selection == null) app.ble.selectWhoopTarget(id, pin, repoint)
                else selection.publishTarget(app.ble, id, pin, repoint)
            },
            straplog = { app.ble.externalLog(it) },
            batterySink = { pct -> app.ble.publishExternalBattery(pct) },
            linkEndedSink = { app.ble.publishExternalLinkEnded() },
            initialActiveDeviceId = app.activeDeviceId,
            captureIdentityGeneration = { startupIdentity.captureGeneration() },
            isIdentityGenerationCurrent = { gen -> startupIdentity.isGenerationCurrent(gen) },
            onSerialIdentityAdopted = { performAdoption, reconcileIfCurrent ->
                startupIdentity.applyAdoptedTransitionAndReconcile(
                    adoptOrResolve = {
                        performAdoption()?.let { adopted ->
                            StartupDeviceIdentityCoordinator.AdoptedIdentity(
                                activeDeviceId = adopted.activeDeviceId,
                                isWhoop = adopted.isWhoop,
                                peripheralId = adopted.peripheralId,
                            )
                        }
                    },
                    reconcileIfCurrent = reconcileIfCurrent,
                )
            },
        )

    private fun persistedWhoopModel(): WhoopModel = persistedWhoopModelOrNull() ?: WhoopModel.WHOOP4

    internal fun persistedWhoopModelOrNull(): WhoopModel? =
        NoopPrefs.of(app).getString("noop.selectedWhoopModel", null)
            ?.let { runCatching { WhoopModel.valueOf(it) }.getOrNull() }

    internal fun registerLifecycleCallbacks(
        appIoScope: CoroutineScope,
        startupScoringBarrier: StartupScoringReconcileBarrier,
        maintenanceForeground: MutableStateFlow<Boolean>,
        refreshScoringPendingState: () -> Boolean,
        triggerForegroundScoringRecoveryIfDirty: () -> Boolean,
    ) {
        fun resumeMaintenance() {
            if (!app.liveStartup.active) return
            if (maintenanceForeground.value &&
                runCatching { NoopPrefs.hasPendingScoringDebt(app, app.activeDeviceId) }.getOrDefault(false)
            ) {
                refreshScoringPendingState()
                app.maintenance.scoreNow()
            } else {
                app.maintenance.wake()
            }
        }
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            private var activeCount = 0
            override fun onActivityStarted(activity: android.app.Activity) {
                val enteredForeground = ++activeCount == 1
                maintenanceForeground.value = activeCount > 0
                if (enteredForeground) {
                    if (startupScoringBarrier.isFailed) startupScoringBarrier.retry(appIoScope)
                    if (startupScoringBarrier.isPending) {
                        appIoScope.launch {
                            val ok = runCatchingCancellable { startupScoringBarrier.await() }.isSuccess
                            if (ok && app.liveStartup.active) triggerForegroundScoringRecoveryIfDirty()
                        }
                    } else if (app.liveStartup.active) {
                        triggerForegroundScoringRecoveryIfDirty()
                    }
                }
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                activeCount = (activeCount - 1).coerceAtLeast(0)
                maintenanceForeground.value = activeCount > 0
            }
            override fun onActivityResumed(activity: android.app.Activity) {
                if (startupScoringBarrier.isFailed) startupScoringBarrier.retry(appIoScope)
                if (startupScoringBarrier.isPending) {
                    appIoScope.launch {
                        val ok = runCatchingCancellable { startupScoringBarrier.await() }.isSuccess
                        if (ok) resumeMaintenance()
                    }
                    return
                }
                resumeMaintenance()
            }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
        })
    }

    private var zoneSync: kotlinx.coroutines.Job? = null

    /**
     * The core keeps the phone's time zone, and the days it reads are cut by it. It refuses the new zone while a restore
     * is closing the store, so this asks again until the core says it has the zone. Each try sends the zone of that moment.
     */
    internal fun registerTimeZoneChangeReceiver(appIoScope: CoroutineScope) {
        runCatching {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: android.content.Intent?) {
                    if (intent?.action != android.content.Intent.ACTION_TIMEZONE_CHANGED) return
                    zoneSync?.cancel()
                    zoneSync = appIoScope.launch {
                        while (com.noop.core.CoreShadowHost.available &&
                            runCatching { com.noop.core.CoreShadowHost.syncTimeZone() }.getOrDefault(false).not()
                        ) kotlinx.coroutines.delay(ZONE_RETRY_MS)
                    }
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(
                app,
                receiver,
                android.content.IntentFilter(android.content.Intent.ACTION_TIMEZONE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }
}

private const val ZONE_RETRY_MS = 30_000L
