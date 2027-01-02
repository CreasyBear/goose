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
import com.noop.ble.pendingSerialAlias
import com.noop.ble.shutdownAndAwaitActorTeardown
import com.noop.core.DeviceId
import com.noop.core.JournalReads
import com.noop.core.StartupSnapshot
import com.noop.core.StoreHost
import com.noop.core.StoreHostProvider
import com.noop.core.StorePort
import com.noop.core.StoreSeed
import com.noop.core.StrapNativeSession
import com.noop.core.runCatchingCancellable
import com.noop.data.ActiveDeviceResolution
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceRegistryDao
import com.noop.data.DeviceStatus
import com.noop.data.StoreBindings
import com.noop.data.WhoopRepository
import com.noop.domain.AppLanguagePrefs
import com.noop.prefs.NoopPrefs
import com.noop.push.SelfHostedPushScheduler
import com.noop.sample.SampleContext
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.GooseSchedulerPolicy
import com.noop.stability.GooseSchedulerPolicy.Directive
import com.noop.stability.GooseSchedulerPolicy.SchedulerId
import com.noop.stability.WorkManagerAccess
import com.noop.ui.resolveSelectedModel
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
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

/** Process-wide [Application] composition root delegating identity, writer admission, and BLE lifecycle hosts. */
open class NoopApplication : Application(), androidx.work.Configuration.Provider, StoreHostProvider {

    private val stores by lazy { StoreBindings.open() }
    internal val journalReads = JournalReads { request -> stores.distinctQuestions(request) }

    override fun createStoreHost(): StoreHost = object : StoreHost {
        override fun snapshot(): StartupSnapshot {
            val startup = startupIdentity.snapshot()
            val seed = startup?.takeUnless { it.activeIsWhoop == false }
                ?.whoopDerivedIdFor(startup.activeDeviceId)
            return StartupSnapshot(seed?.let(::DeviceId))
        }

        override fun open(seed: StoreSeed) =
            com.noop.core.CoreShadowHost.openStore(this@NoopApplication, seed.whoopId?.value.orEmpty())

        override suspend fun publishChanges(): Boolean = true
    }

    /**
     * Whether this process is a golden-fixture boot (Gate 1 P0-2): the `:golden_fixture` process the debug-only
     * `GoldenFixtureActivity` runs in. Read from the process name, which is fixed for the life of the process.
     */
    internal val isGoldenFixtureProcess: Boolean get() = com.noop.data.GoldenFixtureBoot.isFixtureProcess()

    /**
     * Whether this process is the sample: the app itself, on the sample person, with files and settings of its own
     * ([SampleContext]). Read from the process name, in every build. Whatever is about to send something out of the app (a
     * widget, a reminder, an alarm, the health store, a backup, the strap) asks this first and does not.
     */
    internal val isSampleProcess: Boolean
        get() = SampleContext.isSampleProcessName(com.noop.data.GoldenFixtureBoot.currentProcessName())

    /** Fails loud when a fixture process reaches for a store, a radio or a scheduler, so none is ever built quietly. */
    private fun refuseInFixtureProcess(what: String) {
        if (isGoldenFixtureProcess) throw com.noop.data.GoldenFixtureBoot.FixtureProcessRefusal(what)
    }

    /** Set when WorkManager asked this process for its configuration, i.e. when it was built here. */
    @Volatile internal var workManagerConfigured: Boolean = false
        private set

    /**
     * WorkManager starts on demand, not from `androidx.startup` (its initializer is removed in the manifest). A normal
     * launch builds it on its first `WorkManager.getInstance` (`GooseSchedulerPolicy.silenceQuarantinedSchedulers` in
     * [startUnlocked]) from [WorkManagerAccess.configuration]: the defaults, with a task executor and an initialization
     * handler that log a failure of WorkManager's own database instead of letting it end the process (a full disk).
     * A fixture process refuses, so it never builds `WorkManagerImpl` or opens WorkManager's own Room `WorkDatabase`.
     * So does the sample's: a WorkManager with a database of its own would cancel every job of the user's it finds.
     */
    open override val workManagerConfiguration: androidx.work.Configuration
        get() {
            refuseInFixtureProcess("WorkManager")
            if (isSampleProcess) throw SampleContext.Refusal("WorkManager")
            workManagerConfigured = true
            return WorkManagerAccess.configuration()
        }

    /** The unlocked process started. Optional readers wait for live admission. */
    @Volatile internal var fullStartupRan: Boolean = false
        private set

    private var languageDeferred = false

    override fun attachBaseContext(base: Context) {
        // Before anything opens a file or a setting: from here on the sample's process has its own.
        val phone = if (isSampleProcess) SampleContext.open(base) else base
        languageDeferred = phone.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == false
        super.attachBaseContext(if (languageDeferred) phone else AppLanguagePrefs.wrap(phone))
        instance = this
        com.noop.ui.installGooseDesign()
    }

    override fun onCreate() {
        super.onCreate()
        // First, and in every process: whatever starts below may compose, or write to this state from another thread.
        makeProcessComposeState()
        // A golden-fixture launch starts nothing at all (Gate 1 P0-2): no Bluetooth client, no repository, no Room, no
        // WorkManager, no push catch-up. It is its own process, so the gate is here, on the process, before any of it.
        if (isGoldenFixtureProcess) {
            Log.i("NoopApplication", "golden-fixture process: start-up skipped")
            return
        }
        if (isSampleProcess) {
            startSample()
            return
        }
        val users = getSystemService(android.os.UserManager::class.java)
        if (users != null && !users.isUserUnlocked) {
            val unlocked = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: android.content.Intent) {
                    runCatching { unregisterReceiver(this) }
                    startUnlocked()
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                unlocked,
                android.content.IntentFilter(android.content.Intent.ACTION_USER_UNLOCKED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            if (users.isUserUnlocked) {
                unlocked.onReceive(this, android.content.Intent(android.content.Intent.ACTION_USER_UNLOCKED))
            }
            return
        }
        startUnlocked()
    }

    /**
     * The sample's process starts the core, and nothing else: no scheduler, no Bluetooth, no receiver, no widget, no push,
     * no crash log and no scoring loop. The page that opens it fills it ([fillSample]).
     */
    private fun startSample() {
        // A part of the app that is off here may still be asked for by a job of its own, away from the main thread. That
        // job ends; the sample does not.
        installSampleRefusalPolicy(Looper.getMainLooper().thread)
        startCore()
    }

    private fun installSampleRefusalPolicy(main: Thread) {
        val crash = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val refused = generateSequence(error) { it.cause }.take(8).any { it is SampleContext.Refusal }
            if (refused && thread !== main) {
                Log.w("NoopApplication", "a job ended in the sample: ${error.message}")
            } else {
                crash?.uncaughtException(thread, error)
            }
        }
    }

    /** Publish the identity only after the isolated stores accept the seed. A process can fill once. */
    internal data class FilledSample(val day: java.time.LocalDate, val variant: com.noop.core.SampleVariant)

    @Volatile internal var filledSample: FilledSample? = null
        private set

    internal val sampleDay: java.time.LocalDate? get() = filledSample?.day

    /**
     * Fills the sample, once in the life of its process, and answers when it is done. Every write waits behind
     * [startupScoringBarrier] until both stores are full, and none is ever let through if that fails. What the app reads as
     * it starts, such as the strap in use, is read after it.
     */
    internal fun fillSample(
        fixedClock: Boolean,
        variant: com.noop.core.SampleVariant = com.noop.core.SampleVariant.fromWire(System.getProperty("goose.sample.variant")),
    ): kotlinx.coroutines.Deferred<Unit> = startupScoringBarrier.launchOnce(
        scope = appIoScope,
        reconcile = {
            check(isSampleProcess) { "fillSample is restricted to the isolated sample process" }
            val day = com.noop.core.CoreShadowHost.fillSample(this, fixedClock, variant)
            filledSample = FilledSample(day, variant)
        },
        onReconciled = { startupHost.warmStartupDeviceCacheAsyncImpl() },
    )

    /** The shared core, the same in the user's own process and in the sample's. The files are the context's. */
    private fun startCore() {
        com.noop.core.CoreRuntime.start(this)
        com.noop.core.CoreForeground.install(this)
        StorePort.attach(this)
        com.noop.core.CoreMath.enabled = { com.noop.core.CoreRuntime.available }
        // The doses that meals give are the core's. It is told where the journal is only after the journal's one door has
        // opened it. The path is this process's own, so a meal in the sample gives its dose to the sample's journal
        // ([SampleContext.getDatabasePath]).
        com.noop.core.CoreFood.journal = {
            val admission = writerAdmissionOrNull(this)
            if (!com.noop.core.CoreBiohack.available || admission?.isSampleMode == true || admission?.isStartupBarrierOpen == false) {
                null
            } else {
                val open = runCatching { com.noop.biohack.BiohackStoreProvider.openOrNull(this, "a meal") }.getOrNull() != null
                com.noop.core.CoreFood.MealJournal(com.noop.core.CoreBiohack.defaultDbPath(this).takeIf { open })
            }
        }
        // Capture can be the first Food surface opened after launch.
        ensureFoodAdapterHostBound(this)
    }

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun startUnlocked() {
        if (!started.compareAndSet(false, true)) return
        if (isGoldenFixtureProcess) return
        // Hydrate the install fence before recovery, callbacks or workers can acquire a lease.
        if (writerAdmission.currentGeneration() == Long.MAX_VALUE) {
            startupScoringBarrier.failClosed(IllegalStateException("Store generation unavailable"))
            return
        }
        fullStartupRan = true
        if (languageDeferred) AppLanguagePrefs.applyToApplication(this)
        CrashCapture.install(this) {
            if (bleDelegate.isInitialized()) bleDelegate.value.assembly.flushStrapLogArchiveNow()
        }
        // An export that the phone cut short in an earlier run is finished or undone. It needs no store, so a restore that keeps them
        // closed does not hold it up.
        appIoScope.launch { runCatching { com.noop.data.export.ExportUndoLog.settle(this@NoopApplication) } }
        if (!recoverDoseArchiveBeforeOpeningStores(this, startupScoringBarrier)) return
        GooseSchedulerPolicy.silenceQuarantinedSchedulers(this)
        crashCleared = CrashCapture.pendingCrash(this) == null
        adoptionReady = !com.noop.core.CoreRoomAdoption.pending(this)
        startCore()
        // Register lifecycle bookkeeping now so delayed admission cannot miss onStart.
        bleHost.registerLifecycleCallbacks(
            appIoScope, startupScoringBarrier, maintenanceForeground,
            ::refreshScoringPendingState, ::triggerForegroundScoringRecoveryIfDirty,
        )
        startupScoringBarrier.launchOnce(
            scope = appIoScope,
            reconcile = {
                NoopPrefs.reconcileInFlightScoringIntentsSync(this@NoopApplication)
                refreshScoringPendingState()
            },
            onReconciled = ::prepareLaunch,
        )
    }

    @Volatile internal var adoptionReady = false
        private set
    @Volatile internal var crashCleared = false
        private set
    private val warming = java.util.concurrent.atomic.AtomicBoolean()
    internal val liveStartup = LiveStartup { allowsExternalLiveAccess(this) }

    internal fun adoptionResolved(open: Boolean) {
        adoptionReady = open
        if (open) prepareLaunch()
    }

    internal fun crashAcknowledged() {
        crashCleared = CrashCapture.pendingCrash(this) == null
        prepareLaunch()
    }

    private fun prepareLaunch() {
        if (!startupScoringBarrier.isReady || !adoptionReady || !crashCleared ||
            !warming.compareAndSet(false, true)) return
        startupHost.warmStartupDeviceCacheAsyncImpl()
        // Cold background launches have no Activity to ask the journal. The foreground
        // gate also calls startLiveIfAllowed after late consent, retry or recovery.
        appIoScope.launch {
            awaitActiveDeviceId()
            if (!NoopPrefs.consentAccepted(NoopPrefs.of(this@NoopApplication), com.noop.ui.device.Terms.CURRENT_VERSION) ||
                CrashCapture.isSafeMode(this@NoopApplication) || writerAdmission.isQuarantined) return@launch
            // A daily backup can be the only reason this process exists. The foreground
            // gate owns the copy and upgrade of a journal from an older Goose.
            if (!com.noop.data.GooseStoreGateway.decideJournal(this@NoopApplication, deferUpgrade = true)) return@launch
            if (NoopPrefs.onboardingCompleted(NoopPrefs.of(this@NoopApplication))) {
                withContext(Dispatchers.Main) { startLiveIfAllowed() }
            }
        }
    }

    internal fun startLiveIfAllowed() {
        if (!liveStartup.begin()) return
        val safeMode = CrashCapture.isSafeMode(this)
        runCatching { com.noop.alarm.SmartAlarmScheduler.followSettings(this, com.noop.alarm.SmartAlarmStore.from(this)) }
            .onFailure { Log.w("NoopApplication", "the phone's alarm could not be compared with its settings", it) }
        NoopPrefs.migrateContinuousHrvOvernightDefault(this)
        val pinnedStressWidgets = GooseSchedulerPolicy.countPinnedStressWidgets(this)
        when (GooseSchedulerPolicy.decide(SchedulerId.STRESS_WIDGET_REFRESH, safeMode, pinnedStressWidgets)) {
            Directive.SCHEDULE -> com.noop.widget.StressWidgetRefresh.ensureScheduled(this)
            Directive.CANCEL -> com.noop.widget.StressWidgetRefresh.cancel(this)
            Directive.SKIP -> Unit
        }
        if (GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, safeMode) == Directive.SCHEDULE) {
            com.noop.notif.StaleBatteryWorker.ensureScheduled(this)
        }
        if (GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, safeMode) == Directive.SCHEDULE) {
            GooseMaintenanceWorker.ensureScheduled(this)
        }
        com.noop.notif.BodyMeasurementReminder.refresh(this)
        if (!safeMode && workManagerConfigured) {
            appIoScope.launch {
                kotlinx.coroutines.delay(4_000L)
                val followUp = GooseSchedulerPolicy.reconcilePeriodicJobs(this@NoopApplication, safeMode)
                if (followUp) {
                    kotlinx.coroutines.delay(4_000L)
                    GooseSchedulerPolicy.reconcilePeriodicJobs(this@NoopApplication, safeMode)
                }
            }
        }
        val interrupted = ble.assembly.pendingSerialAlias()
        if (interrupted == null) sourceCoordinator.start() else appIoScope.launch {
            if (!allowsExternalLiveAccess(this@NoopApplication)) return@launch
            startupHost.onActiveDeviceAdoptedImpl(
                interrupted.new, interrupted.old, interrupted.address, recoveryOnly = true,
            )
            // A different active device still needs its ordinary launch reconciliation.
            if (allowsExternalLiveAccess(this@NoopApplication)) sourceCoordinator.start()
        }
        ble.refreshOperationalEnvironment()
        NoopPrefs.of(this).registerOnSharedPreferenceChangeListener(strapServiceChanged)
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: android.content.Intent) {
                    ble.refreshOperationalEnvironment()
                    maintenanceEnvironment.value++
                }
            },
            android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        registerWhoopSerialAdoption(appIoScope)
        appIoScope.launch {
            ble.connectedPeripheralAddress.collect {
                startupIdentity.publishWhoopAddress(it, sourceCoordinator::connectedPeripheralChanged)
            }
        }
        appIoScope.launch {
            if (!allowsExternalLiveAccess(this@NoopApplication)) return@launch
            runCatchingCancellable { com.noop.widget.DoseDueLoop.recoverPending(this@NoopApplication) }
            if (allowsExternalLiveAccess(this@NoopApplication)) com.noop.widget.DoseDueLoop.requestReconcile(this@NoopApplication)
        }
        maintenance.start(
            appIoScope,
            combine(
                maintenanceForeground,
                WhoopConnectionService.serviceActive,
                sourceCoordinator.activeDeviceId,
                maintenanceEnvironment,
            ) { foreground, service, _, _ ->
                foreground || (service && com.noop.ble.StrapResume.eligible(this@NoopApplication))
            },
        )
        if (refreshScoringPendingState()) {
            if (maintenanceForeground.value) maintenance.scoreNow() else maintenance.wake()
        }
        radioObserver.register()
        com.noop.stability.ProcessExitLog.record(this)
        bleHost.registerTimeZoneChangeReceiver(appIoScope)
        CompanionStartup.reconcile(this, NoopPrefs.companionPresence(this)) { companion }
        appIoScope.launch { runCatching { SampleContext.deleteLeftOver(this@NoopApplication) } }
    }

    @Volatile private var builtRepository: WhoopRepository? = null
    val repository: WhoopRepository by lazy {
        refuseInFixtureProcess("the repository or Room")
        WhoopRepository.from(this).also { builtRepository = it }
    }
    internal fun isRepositoryBuilt(): Boolean = builtRepository != null

    override fun onTerminate() {
        appIoScope.cancel()
        StorePort.detach(this)
        super.onTerminate()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (trimsReadCaches(level)) {
            com.noop.core.CoreReadCache.shared.clear()
            builtRepository?.clearReadCache()
        }
    }

    val deviceRegistry: DeviceRegistry by lazy {
        refuseInFixtureProcess("the device registry (Room)")
        startupHost.buildDeviceRegistry()
    }

    internal val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val maintenanceForeground = MutableStateFlow(false)
    private val maintenanceEnvironment = MutableStateFlow(0L)
    private val _scoringPending = MutableStateFlow(false)
    val scoringPending: StateFlow<Boolean> = _scoringPending.asStateFlow()
    internal val startupScoringBarrier = StartupScoringReconcileBarrier()

    val writerAdmission: ProcessWriterAdmission by lazy {
        val marker = if (isSampleProcess || isGoldenFixtureProcess) null else WriterGenerationFile(noBackupFilesDir)
        val generation = runCatching { marker?.read() ?: 1L }.getOrNull()
        ProcessWriterAdmission(
            // A failed read must leave the restart surface reachable, without admitting
            // a stale action or silently resetting a damaged marker to the first install.
            initialGeneration = generation ?: Long.MAX_VALUE,
            persistGeneration = { marker?.store(it) },
            startupBarrier = startupScoringBarrier::await,
            // The core's store replaced in this process (CoreStoreLatch) refuses every admitted writer as a quarantine does:
            // a refused history chunk is aborted before its sinks and is never acknowledged, so the strap sends it again.
            isRecoveryQuarantined = {
                generation == null || com.noop.core.DoseArchive.isRecoveryQuarantined(this) ||
                    com.noop.core.CoreStoreFile.latch.refusesWrites
            },
            onSampleModeChanged = { sampleActive ->
                if (bleDelegate.isInitialized()) {
                    if (sampleActive) bleDelegate.value.assembly.pauseForSampleMode()
                    else if (liveStartup.active) bleDelegate.value.assembly.resumeFromSampleMode()
                }
            },
        )
    }

    internal val isInForeground: Boolean get() = maintenanceForeground.value

    internal fun refreshScoringPendingState(): Boolean {
        val pending = runCatching { NoopPrefs.hasPendingScoringDebt(this, activeDeviceId) }.getOrDefault(false)
        _scoringPending.value = pending
        return pending
    }

    /**
     * An edit is saved but the days it changes were not scored again (a restore was closing the store, or the pass
     * failed). The debt stands on the disk, so the next scoring pass pays it, also after a restart.
     */
    internal fun oweScoring(reason: String) {
        runCatching { NoopPrefs.markSensorGenerationDirtySync(this, reason, activeDeviceId) }
        triggerForegroundScoringRecoveryIfDirty()
    }

    internal fun triggerForegroundScoringRecoveryIfDirty(): Boolean {
        val pending = refreshScoringPendingState()
        if (pending && liveStartup.active) {
            if (maintenanceForeground.value) maintenance.scoreNow() else maintenance.wake()
        }
        return pending
    }

    private val strapServiceChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "strap.resume.deferred") ble.refreshOperationalEnvironment()
        when (key) {
            NoopPrefs.KEY_BACKGROUND_CONNECTION, NoopPrefs.KEY_LAST_DEVICE_MODEL, "strap.resume.ownerStopped",
            "strap.resume.deferred", NoopPrefs.KEY_LAST_DEVICE_ADDR -> maintenanceEnvironment.value++
        }
    }

    internal val maintenance by lazy {
        com.noop.ble.control.StrapControl.createMaintenance({ activeDeviceId }) { owner, full ->
            com.noop.ble.maintainSelectedStrap(this, owner, full)
        }
    }

    internal fun registerWhoopSerialAdoption(scope: CoroutineScope) {
        val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<com.noop.ble.SerialOrigin, String>>()
        ble.onSerialWithOrigin = { serial, origin ->
            val id = com.noop.data.WhoopSerialIdentity.adoptedId(serial)
            val source = origin.deviceId
            if (id != null && !source.isNullOrBlank() && pending.add(origin to id)) scope.launch {
                if (onActiveDeviceAdopted(id, source, origin.peripheralAddress)) {
                    ble.logIdentity(
                        "WHOOP: adopted stable serial identity (serialPrefix=" +
                            com.noop.data.WhoopSerialIdentity.logSafe(serial) +
                            ") - history re-pointed off the transient pairing id (#1303)",
                    )
                }
            }.invokeOnCompletion { pending.remove(origin to id) }
        }
    }

    private val activeWriters = ActiveSourceWriters()

    internal val startupIdentity: StartupDeviceIdentityCoordinator by lazy {
        StartupDeviceIdentityCoordinator(
            storage = StartupIdentityHost.prefsIdentityStorage(this),
            writer = writerAdmission,
            onActiveCommitted = activeWriters::commit,
        )
    }

    private val startupHost: StartupIdentityHost by lazy {
        StartupIdentityHost(
            app = this,
            startupIdentity = startupIdentity,
            activeWriters = activeWriters,
            appIoScope = appIoScope,
        )
    }

    private val bleHost: BleProcessLifecycleHost by lazy {
        BleProcessLifecycleHost(
            app = this,
            startupIdentity = startupIdentity,
            activeWriters = activeWriters,
            startupHost = { startupHost },
            resolveModel = ::resolveSelectedModel,
        )
    }

    val activeDeviceIdFlow: StateFlow<String> get() = startupIdentity.activeDeviceIdFlow
    val startupIdentityReady: StateFlow<Boolean> get() = startupIdentity.readyFlow
    suspend fun awaitActiveDeviceId(): String = startupIdentity.awaitAuthoritativeSnapshot().activeDeviceId
    val activeDeviceId: String get() = startupIdentity.currentActiveDeviceId

    internal suspend fun setActiveDeviceAuthoritative(
        id: String,
        writeRegistry: Boolean = true,
        promotePinned: suspend (String, String) -> Boolean = { target, pin ->
            val request = com.noop.core.PromotePinnedDeviceRequest(
                com.noop.core.DeviceId(target), com.noop.core.PeripheralId(pin),
                com.noop.core.EpochSeconds(com.noop.domain.GooseSessionClocks.current().nowSec()),
            )
            when (val reply = stores.port.promotePinnedDevice(request)) {
                is com.noop.core.Result.Ok -> reply.value.promoted && reply.value.activeDeviceId?.value.equals(target, true)
                is com.noop.core.Result.Err -> false
            }
        },
    ): Boolean = startupHost.setActiveDeviceAuthoritative(id, writeRegistry, promotePinned)

    internal suspend fun retireDevice(id: String, mutate: suspend () -> Unit) =
        startupHost.retireDevice(id, mutate)

    suspend fun onActiveDeviceAdopted(
        newId: String,
        expectedFromId: String?,
        originPeripheralAddress: String? = null,
    ): Boolean = startupHost.onActiveDeviceAdoptedImpl(newId, expectedFromId, originPeripheralAddress)

    suspend fun adoptActiveDeviceFromRegistry() = startupHost.adoptActiveDeviceFromRegistryImpl()

    internal fun assertOffMainThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Operation must not run on the Android Main thread"
        }
    }

    internal val companion: CompanionPresenceController by lazy { bleHost.buildCompanion() }
    internal fun companionTargetAddress(): String? = bleHost.companionTargetAddress()
    internal val radioObserver by lazy { com.noop.ble.RadioObserverHost(this) }

    private val bleThreadLock = Any()
    private var bleThread: HandlerThread? = null

    internal open fun bleExecutionLooper(): Looper = synchronized(bleThreadLock) {
        val existing = bleThread
        if (existing != null && existing.isAlive) {
            existing.looper
        } else {
            HandlerThread("goose-ble-gatt").apply { start() }.also { bleThread = it }.looper
        }
    }

    internal fun bleExecutionThreadOrNull(): HandlerThread? = synchronized(bleThreadLock) { bleThread }

    internal fun disposeBleExecutionOwner(timeoutMs: Long = 2_000L) {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "disposeBleExecutionOwner must not run on the Android Main thread"
        }
        val owned = synchronized(bleThreadLock) { bleThread }
        if (owned != null) {
            check(Looper.myLooper() != owned.looper) {
                "disposeBleExecutionOwner must not run on the BLE actor thread"
            }
        }
        if (isBleInitialized()) {
            ble.assembly.shutdownAndAwaitActorTeardown(timeoutMs)
        }
        val toQuit = synchronized(bleThreadLock) {
            bleThread.also { bleThread = null }
        }
        if (toQuit != null) {
            toQuit.quitSafely()
            toQuit.join(timeoutMs)
        }
    }

    private val bleDelegate = lazy {
        refuseInFixtureProcess("Bluetooth")
        bleHost.buildBleClient()
    }
    val ble: WhoopBleClient by bleDelegate
    internal fun isBleInitialized(): Boolean = bleDelegate.isInitialized()

    val sourceCoordinator: SourceCoordinator by lazy { bleHost.buildSourceCoordinator() }

    val whoopMerge: com.noop.ui.WhoopMergeRunner by lazy {
        com.noop.ui.WhoopMergeRunner(
            core = com.noop.ui.WhoopMergeRunner.coreCalls,
            pinMutationMutex = startupIdentity.transitionMutex,
            retarget = { sourceCoordinator.retargetActiveWhoop() },
            log = { ble.externalLog(it) },
            onFinished = { adoptActiveDeviceFromRegistry() },
        )
    }

    internal fun persistedWhoopModelOrNull(): WhoopModel? = bleHost.persistedWhoopModelOrNull()

    companion object {
        internal fun recoverDoseArchiveBeforeOpeningStores(
            context: Context,
            barrier: StartupScoringReconcileBarrier,
            resume: (Context) -> Boolean = { com.noop.core.DoseArchive.resumeOrSetAside(it) },
        ): Boolean {
            if (resume(context) && !com.noop.core.DoseArchive.isRecoveryQuarantined(context)) return true
            com.noop.core.DoseArchive.markRecoveryQuarantined()
            barrier.failClosed(
                IllegalStateException("Restore recovery failed; stores remain quarantined until explicit reconciliation succeeds."),
            )
            return false
        }

        @Volatile private var instance: NoopApplication? = null
        internal fun instanceOrNull(): NoopApplication? = instance
        internal fun writerAdmissionOrNull(context: Context): ProcessWriterAdmission? =
            (context.applicationContext as? NoopApplication)?.writerAdmission

        fun trimsReadCaches(level: Int): Boolean = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW

        fun localizedString(@StringRes id: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return if (formatArgs.isEmpty()) app.getString(id) else app.getString(id, *formatArgs)
        }

        fun localizedPlural(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return app.resources.getQuantityString(id, count, *formatArgs)
        }
    }
}
