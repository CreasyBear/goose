package com.noop

import com.noop.core.StrapNativeSession

import android.app.Application
import android.content.Context
import android.os.HandlerThread
import android.os.Looper
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import android.util.Log
import com.noop.ble.SourceCoordinator
import com.noop.ble.SourceIdentity
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopConnectionService
import com.noop.ble.WhoopModel
import com.noop.ble.flushStrapLogArchiveNow
import com.noop.ble.shutdownAndAwaitActorTeardown
import com.noop.ble.companion.CompanionBackends
import com.noop.ble.companion.CompanionPresenceController
import com.noop.ble.companion.CompanionStartup
import com.noop.ble.companion.CompanionSwitch
import com.noop.data.ActiveDeviceResolution
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceRegistryDao
import com.noop.data.withTransaction
import com.noop.data.DeviceStatus
import com.noop.data.WhoopDatabase
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppLanguagePrefs
import com.noop.ui.resolveSelectedModel
import com.noop.push.SelfHostedPushScheduler
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.GooseSchedulerPolicy
import com.noop.stability.GooseSchedulerPolicy.Directive
import com.noop.stability.GooseSchedulerPolicy.SchedulerId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Complete persisted startup device identity snapshot (W6.2 P1 #2 / P2 #8).
 *
 * Every derived field ([whoopDerivedId], [activeIsWhoop], [activePeripheralId]) is strictly bound
 * to [sourceActiveId] and tagged with a monotonic [generation], preventing stale async warm reads
 * from overwriting an intervening `setActiveDevice` / serial adoption / merge mutation.
 */
internal data class StartupDeviceIdentitySnapshot(
    val activeDeviceId: String,
    val whoopDerivedId: String?,
    val sourceActiveId: String,
    val generation: Long,
    val activeIsWhoop: Boolean? = null,
    val activePeripheralId: String? = null,
) {
    fun whoopDerivedIdFor(currentActiveId: String): String? =
        if (sourceActiveId == currentActiveId && !whoopDerivedId.isNullOrEmpty()) whoopDerivedId else null
}

/** Serialize lazy BLE attachment with identity commits so a client constructed during a switch
 * receives the committed id before it can start writing. */
internal class ActiveSourceWriters {
    private var client: WhoopBleClient? = null
    // Accessed under the frame-writer lock, including a registry retry after a cold native refusal.
    private var coldSelection: StartupDeviceIdentitySnapshot? = null

    @Synchronized fun attach(ble: WhoopBleClient, startupWhoopId: String? = null) {
        com.noop.core.StrapNativeSession.withFrameWriter { writer ->
            client = ble
            val accepted = coldSelection
            val owner = if (accepted == null) {
                writer?.id?.takeIf { it == startupWhoopId }
            } else {
                accepted.activeDeviceId.takeIf { accepted.activeIsWhoop == true }
            }
            owner?.let(ble::publishCommittedSampleIds)
        }
    }

    @Synchronized fun commit(snapshot: StartupDeviceIdentitySnapshot) {
        val ble = client
        val id = snapshot.activeDeviceId
        if (ble != null) {
            ble.commitActiveSelection(id, snapshot.activeIsWhoop)
        } else {
            com.noop.core.StrapNativeSession.followActive(id) {
                coldSelection = snapshot
                if (snapshot.activeIsWhoop == true) client?.publishCommittedSampleIds(id)
            }
        }
    }
}

internal interface StartupIdentityStorage {
    fun read(): StartupDeviceIdentitySnapshot?
    fun write(snapshot: StartupDeviceIdentitySnapshot)
}

/**
 * Pure-JVM testable startup device identity coordinator with generation-guarded async warm
 * commits and zero blocking Main-thread DB fallback (W6.2 P1 #2 / P2 #8).
 */
internal class StartupDeviceIdentityCoordinator(
    private val storage: StartupIdentityStorage,
    private val defaultDeviceId: String = WhoopBleClient.DEFAULT_DEVICE_ID,
    private val onActiveCommitted: (StartupDeviceIdentitySnapshot) -> Unit = {},
) {
    private val lock = Any()
    internal val transitionMutex = Mutex()

    // Source reconciliation and capture migration observe the same delivered address throughout a switch.
    var publishedWhoopAddress: String? = null
        private set

    suspend fun publishWhoopAddress(address: String?, deliver: (String?) -> Unit) = transitionMutex.withLock {
        deliver(address)
        publishedWhoopAddress = address
    }
    private val generation = AtomicLong(0L)
    @Volatile private var currentSnapshot: StartupDeviceIdentitySnapshot? = null

    private val _activeDeviceId = MutableStateFlow(defaultDeviceId)
    val activeDeviceIdFlow: StateFlow<String> = _activeDeviceId.asStateFlow()

    private val _ready = MutableStateFlow(false)
    val readyFlow: StateFlow<Boolean> = _ready.asStateFlow()

    private val readyDeferred = CompletableDeferred<StartupDeviceIdentitySnapshot>()

    init {
        val persisted = runCatching { storage.read() }.getOrNull()
        if (persisted != null && persisted.activeDeviceId.isNotEmpty()) {
            generation.set(persisted.generation.coerceAtLeast(1L))
            currentSnapshot = persisted
            _activeDeviceId.value = persisted.activeDeviceId
        }
    }

    // Bind the original WHOOP startup id before a warm selection can replace the snapshot.
    val initialWhoopDeviceId = whoopStartupDeviceId().takeUnless { currentSnapshot?.activeIsWhoop == false }

    val currentActiveDeviceId: String get() = _activeDeviceId.value
    fun snapshot(): StartupDeviceIdentitySnapshot? = currentSnapshot
    fun captureGeneration(): Long = generation.get()
    fun isGenerationCurrent(expectedGeneration: Long): Boolean = synchronized(lock) {
        generation.get() == expectedGeneration
    }
    suspend fun awaitAuthoritativeSnapshot(): StartupDeviceIdentitySnapshot = readyDeferred.await()

    suspend fun withHydratedSelection(action: (StartupDeviceIdentitySnapshot) -> Unit) {
        awaitAuthoritativeSnapshot()
        transitionMutex.withLock { currentSnapshot?.let(action) }
    }

    suspend fun <T> withPinMutation(action: suspend () -> T): T = transitionMutex.withLock { action() }

    /**
     * Commits an async warm read from `deviceRegistry` ONLY if no intervening authoritative
     * mutation (`setActiveDevice` / adoption / merge) bumped [generation] after [capturedGeneration].
     */
    fun commitWarmResolution(
        capturedGeneration: Long,
        resolvedActiveId: String,
        resolvedIsWhoop: Boolean,
        resolvedPeripheralId: String?,
    ): Boolean = commitWarmResolutionSnapshot(
        capturedGeneration = capturedGeneration,
        resolvedActiveId = resolvedActiveId,
        resolvedIsWhoop = resolvedIsWhoop,
        resolvedPeripheralId = resolvedPeripheralId,
    ) != null

    private fun commitWarmResolutionSnapshot(
        capturedGeneration: Long,
        resolvedActiveId: String,
        resolvedIsWhoop: Boolean,
        resolvedPeripheralId: String?,
    ): StartupDeviceIdentitySnapshot? = synchronized(lock) {
        if (generation.get() != capturedGeneration) return@synchronized null
        val effectiveActive = resolvedActiveId.ifEmpty { defaultDeviceId }
        val derivedWhoop = if (resolvedIsWhoop) effectiveActive else defaultDeviceId
        val nextGen = generation.incrementAndGet()
        val snap = StartupDeviceIdentitySnapshot(
            activeDeviceId = effectiveActive,
            whoopDerivedId = derivedWhoop,
            sourceActiveId = effectiveActive,
            generation = nextGen,
            activeIsWhoop = resolvedIsWhoop,
            activePeripheralId = resolvedPeripheralId?.takeIf { it.isNotBlank() },
        )
        currentSnapshot = snap
        runCatching { storage.write(snap) }
        onActiveCommitted(snap)
        _activeDeviceId.value = effectiveActive
        _ready.value = true
        readyDeferred.complete(snap)
        snap
    }

    /**
     * Atomically serializes warm-path snapshot commit AND source-coordinator reconciliation under
     * [transitionMutex], validating generation before committing and again inside [reconcileIfCurrent]
     * so a concurrent `setActiveDevice` or serial adoption can never be overwritten by a stale warm (W6.2 N2).
     */
    suspend fun commitWarmAndReconcile(
        capturedGeneration: Long,
        resolvedActiveId: String,
        resolvedIsWhoop: Boolean,
        resolvedPeripheralId: String?,
        onBeforeReconcile: (suspend () -> Unit)? = null,
        reconcileIfCurrent: suspend (id: String, isCurrent: () -> Boolean) -> Boolean,
    ): Boolean = transitionMutex.withLock {
        val committed = commitWarmResolutionSnapshot(
            capturedGeneration = capturedGeneration,
            resolvedActiveId = resolvedActiveId,
            resolvedIsWhoop = resolvedIsWhoop,
            resolvedPeripheralId = resolvedPeripheralId,
        ) ?: return@withLock false
        val expectedGen = committed.generation
        onBeforeReconcile?.invoke()
        val stillCurrent = { isGenerationCurrent(expectedGen) }
        if (!stillCurrent()) return@withLock false
        runCatching { reconcileIfCurrent(committed.activeDeviceId, stillCurrent) }
        true
    }

    /**
     * Serializes an authoritative active-device switch (`setActiveDevice`) across registry write,
     * source-coordinator reconciliation, and startup snapshot publication under [transitionMutex] (W6.2 N2).
     * Publishes snapshot only when [reconcile] succeeds.
     */
    suspend fun applyAuthoritativeActiveAndReconcile(
        newActiveId: String,
        beforeReconcile: suspend () -> Unit = {},
        prepareSelection: suspend () -> Boolean = { true },
        resolveMetadata: suspend () -> Pair<Boolean?, String?> = { null to null },
        afterPublication: () -> Unit = {},
        reconcile: suspend (String) -> Boolean,
    ): Boolean {
        if (newActiveId.isEmpty()) return false
        return transitionMutex.withLock {
            if (!prepareSelection()) return@withLock false
            beforeReconcile()
            if (!reconcile(newActiveId)) return@withLock false
            val (isWhoop, peripheralId) = runCatching { resolveMetadata() }.getOrDefault(null to null)
            recordAuthoritativeActive(newActiveId, isWhoop, peripheralId) ?: return@withLock false
            afterPublication()
            true
        }
    }

    internal data class AdoptedIdentity(
        val activeDeviceId: String,
        val isWhoop: Boolean? = null,
        val peripheralId: String? = null,
    )

    /**
     * Atomically serializes a registry-checked identity adoption or registry-resolution transition
     * under [transitionMutex] (W6.2 N2). [adoptOrResolve] executes while holding [transitionMutex]
     * (active-device check, `adoptSerialIdentity`, `registry.setActive`, and metadata lookup) and
     * returns the [AdoptedIdentity] to publish, or `null` if a competing active-device selection
     * already moved away. When non-null, persists the adopted startup snapshot and runs
     * [reconcileIfCurrent] before releasing [transitionMutex], eliminating any window where a
     * competing `setActiveDevice` can interleave between registry mutation and snapshot/source
     * publication.
     */
    suspend fun applyAdoptedTransitionAndReconcile(
        adoptOrResolve: suspend () -> AdoptedIdentity?,
        reconcileIfCurrent: suspend (id: String, isCurrent: () -> Boolean) -> Boolean,
    ): Boolean = transitionMutex.withLock {
        val adopted = adoptOrResolve() ?: return@withLock false
        if (adopted.activeDeviceId.isEmpty()) return@withLock false
        val snap = recordAuthoritativeActive(
            newActiveId = adopted.activeDeviceId,
            isWhoop = adopted.isWhoop,
            peripheralId = adopted.peripheralId,
        ) ?: return@withLock false
        val expectedGen = snap.generation
        val stillCurrent = { isGenerationCurrent(expectedGen) }
        if (!stillCurrent()) return@withLock false
        runCatching { reconcileIfCurrent(snap.activeDeviceId, stillCurrent) }.getOrDefault(false)
    }

    /** Verify both the row key and physical strap under the same mutex that selects and re-keys rows. */
    suspend fun adoptWhoopSerialAndReconcile(
        newId: String,
        registry: DeviceRegistry,
        expectedFromId: String?,
        originPeripheralAddress: String? = null,
        migrateVerifiedIdentity: suspend (String, String, String) -> Boolean = { _, _, _ -> true },
        interruptedAlias: (String, String) -> String? = { _, _ -> null },
        reconcileIfCurrent: suspend (id: String, isCurrent: () -> Boolean) -> Boolean,
        onFollowActive: (String) -> Unit = {},
    ): Boolean {
        val address = originPeripheralAddress?.trim()
        if (newId.isEmpty() || expectedFromId.isNullOrBlank() || address.isNullOrEmpty()) return false
        return applyAdoptedTransitionAndReconcile(
            adoptOrResolve = {
                val id = registry.activeDeviceId()
                val rows = runCatching { registry.all() }.getOrNull() ?: return@applyAdoptedTransitionAndReconcile null
                val row = rows.firstOrNull { it.id == id } ?: return@applyAdoptedTransitionAndReconcile null
                if (!SourceIdentity.isWhoop(row) || !address.equals(row.peripheralId?.trim(), ignoreCase = true)) {
                    return@applyAdoptedTransitionAndReconcile null
                }
                if (id == newId) {
                    val prior = interruptedAlias(id, address) ?: snapshot()?.takeIf {
                        it.activeDeviceId == expectedFromId && it.activeDeviceId != newId && it.activeIsWhoop == true &&
                            address.equals(it.activePeripheralId, ignoreCase = true)
                    }?.activeDeviceId ?: return@applyAdoptedTransitionAndReconcile null
                    if (expectedFromId != prior && expectedFromId != id) return@applyAdoptedTransitionAndReconcile null
                    if (!migrateVerifiedIdentity(prior, id, address)) return@applyAdoptedTransitionAndReconcile null
                    return@applyAdoptedTransitionAndReconcile AdoptedIdentity(id, true, address)
                }
                if (id != expectedFromId || !com.noop.data.WhoopSerialIdentity.mayAdopt(id)) return@applyAdoptedTransitionAndReconcile null
                if (!migrateVerifiedIdentity(id, newId, address)) return@applyAdoptedTransitionAndReconcile null
                if (!registry.adoptSerialIdentity(id, newId)) return@applyAdoptedTransitionAndReconcile null
                registry.setActive(newId)
                // adoptSerialIdentity copies the source row's peripheralId to the serial row.
                AdoptedIdentity(newId, isWhoop = true, peripheralId = row.peripheralId)
            },
            reconcileIfCurrent = { targetId, isCurrent ->
                val ok = reconcileIfCurrent(targetId, isCurrent)
                if (isCurrent()) {
                    runCatching { onFollowActive(targetId) }
                }
                ok
            },
        )
    }

    /**
     * Records an authoritative active-device change (`setActiveDevice`, serial adoption, merge).
     * Always increments [generation] so any in-flight warm read started earlier is rejected, and
     * strictly binds or invalidates [StartupDeviceIdentitySnapshot.whoopDerivedId] to [newActiveId].
     */
    fun recordAuthoritativeActive(
        newActiveId: String,
        isWhoop: Boolean? = null,
        peripheralId: String? = null,
    ): StartupDeviceIdentitySnapshot? {
        if (newActiveId.isEmpty()) return null
        return synchronized(lock) {
            val nextGen = generation.incrementAndGet()
            val resolvedIsWhoop = isWhoop ?: when {
                newActiveId == defaultDeviceId -> true
                newActiveId.startsWith("whoop-", ignoreCase = true) -> true
                else -> null
            }
            val derivedWhoop = when (resolvedIsWhoop) {
                true -> newActiveId
                false -> defaultDeviceId
                null -> null
            }
            val snap = StartupDeviceIdentitySnapshot(
                activeDeviceId = newActiveId,
                whoopDerivedId = derivedWhoop,
                sourceActiveId = if (derivedWhoop != null) newActiveId else "",
                generation = nextGen,
                activeIsWhoop = resolvedIsWhoop,
                activePeripheralId = peripheralId?.takeIf { it.isNotBlank() },
            )
            currentSnapshot = snap
            runCatching { storage.write(snap) }
            onActiveCommitted(snap)
            _activeDeviceId.value = newActiveId
            _ready.value = true
            readyDeferred.complete(snap)
            snap
        }
    }

    /**
     * Non-blocking WHOOP startup device id strictly bound to [currentActiveDeviceId].
     * Never reuses a cached WHOOP derived id whose [StartupDeviceIdentitySnapshot.sourceActiveId]
     * does not match [currentActiveDeviceId].
     */
    fun whoopStartupDeviceId(): String {
        val activeId = _activeDeviceId.value
        val bound = currentSnapshot?.whoopDerivedIdFor(activeId)
        if (bound != null) return bound
        return if (activeId == defaultDeviceId || activeId.startsWith("whoop-", ignoreCase = true)) {
            activeId
        } else {
            defaultDeviceId
        }
    }
}

/**
 * Application entry point.
 *
 * NOOP is a fully on-device WHOOP companion: it connects to the strap over BLE and persists
 * everything locally via Room. Network access is opt-in: the AI Coach and the experimental,
 * one-way self-hosted push are both disabled by default.
 *
 * The data layer ([WhoopRepository]) and the BLE client ([WhoopBleClient]) are owned **here**, at the
 * process level, rather than by the Activity-scoped AppViewModel. That is what lets a connection keep
 * streaming when the app is backgrounded or closed: [com.noop.ble.WhoopConnectionService] holds the
 * process up with a foreground notification, and both it and the UI share this one BLE client. The
 * macOS app gets the same outcome for free — its `AppModel` is an app-level `@StateObject` kept alive
 * by the menu-bar extra.
 */
open class NoopApplication : Application() {

    /** True when the base context was attached unwrapped because the user was locked (A1); see [startUnlocked]. */
    private var languageDeferred = false

    override fun attachBaseContext(base: Context) {
        // A9/A1: before the first unlock the language pref (credential-encrypted) cannot be read, and reading it
        // throws. Attach the plain base; startUnlocked applies the language once the user unlocks.
        languageDeferred = base.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == false
        super.attachBaseContext(if (languageDeferred) base else AppLanguagePrefs.wrap(base))
        // UI resource lookup is intentionally available before onCreate: data-driven presentation
        // helpers (release notes, metric catalogs) can resolve a resource without becoming
        // @Composable or retaining an Activity. The Application is process-scoped, so this does not
        // leak a screen/context; configuration changes replace its Resources in place.
        instance = this
    }

    override fun onCreate() {
        super.onCreate()
        // A9: a directBootAware receiver (the smart alarm) can start this process before the first unlock, while
        // credential-encrypted storage, which everything below reads, is unavailable. Start the app at the unlock.
        val users = getSystemService(android.os.UserManager::class.java)
        if (users != null && !users.isUserUnlocked) {
            val unlocked = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: android.content.Intent) {
                    runCatching { unregisterReceiver(this) }
                    startUnlocked()
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(this, unlocked,
                android.content.IntentFilter(android.content.Intent.ACTION_USER_UNLOCKED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            // The unlock may have landed between the check and the registration.
            if (users.isUserUnlocked) unlocked.onReceive(this, android.content.Intent(android.content.Intent.ACTION_USER_UNLOCKED))
            return
        }
        startUnlocked()
    }

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun startUnlocked() {
        if (!started.compareAndSet(false, true)) return
        if (languageDeferred) AppLanguagePrefs.applyToApplication(this)
        // Install before any app-owned startup work so even an early failure is preserved for the
        // recovery screen on the next launch, and flush buffered strap-log lines synchronously before death.
        CrashCapture.install(this) {
            if (bleDelegate.isInitialized()) bleDelegate.value.assembly.flushStrapLogArchiveNow()
        }
        com.noop.core.DoseArchive.resumeOrSetAside(this)
        val safeMode = CrashCapture.isSafeMode(this)
        val gooseMode = com.noop.ui.GooseUi.enabled(this, null)
        if (gooseMode) {
            // Silence & cancel any stray queued WorkManager jobs from retired/quarantined Forge/cloud schedulers.
            GooseSchedulerPolicy.silenceQuarantinedSchedulers(this)
        }
        if (GooseSchedulerPolicy.decide(SchedulerId.CORE_EXERCISE_MEDIA, gooseMode, safeMode) == Directive.SCHEDULE) {
            if (com.noop.core.CoreExerciseMedia.downloadId(this) > 0) com.noop.core.CoreExerciseMedia.enqueueInstall(this)
        }
        // #1008: pin the pre-change Overnight-only default for existing installs before anything
        // reads it. Idempotent; a no-op on fresh installs and on every launch after the first.
        com.noop.prefs.NoopPrefs.migrateContinuousHrvOvernightDefault(this)
        // The Coach starts off on a fresh install, as on iOS, and stays on for an install that already used it.
        com.noop.prefs.NoopPrefs.migrateCoachEnabledDefault(this)
        // Keep home widgets active ONLY if pinned (and skip optional background schedulers in Safe Mode).
        val pinnedStressWidgets = GooseSchedulerPolicy.countPinnedStressWidgets(this)
        when (GooseSchedulerPolicy.decide(SchedulerId.STRESS_WIDGET_REFRESH, gooseMode, safeMode, pinnedStressWidgets)) {
            Directive.SCHEDULE -> com.noop.widget.StressWidgetRefresh.ensureScheduled(this)
            Directive.CANCEL -> com.noop.widget.StressWidgetRefresh.cancel(this)
            Directive.SKIP -> Unit
        }
        // #2556: the stale-battery warning needs a wake that does NOT depend on the BLE link.
        if (GooseSchedulerPolicy.decide(SchedulerId.STALE_BATTERY, gooseMode, safeMode) == Directive.SCHEDULE) {
            com.noop.notif.StaleBatteryWorker.ensureScheduled(this)
        }
        // Item #24: unified daily charging-only maintenance worker (RawOutbox/LinkLedger retention, WAL checkpoint, disk check).
        if (GooseSchedulerPolicy.decide(SchedulerId.GOOSE_MAINTENANCE, gooseMode, safeMode) == Directive.SCHEDULE) {
            GooseMaintenanceWorker.ensureScheduled(this)
        }
        // R5-04: dose-due wakes are alarms, which a reboot clears; re-arm them here, after the unlock (the loop reads
        // the credential-encrypted dose store), not before.
        runCatching { com.noop.widget.DoseDueLoop.requestReconcile(this) }
        // The Body page's reminders re-arm at their clock time, as iOS refreshes them on launch.
        com.noop.notif.BodyMeasurementReminder.refresh(this)
        // Fork (DX23876), Android plan D-5: load the shared Swift core on the main thread (its main actor binds
        // there) and log its recipe; nothing reads it yet.
        com.noop.core.CoreRuntime.start(this)
        // The core's daily pass paces and spaces itself while no NOOP screen is in front, as on iOS.
        com.noop.core.CoreForeground.install(this)
        // Android without Room (docs/fork/android/CORE-ONLY-PLAN.md): the data access runs in the core's store,
        // and the core scores every day; the Kotlin engine stands down whenever the core is in this build.
        com.noop.core.CoreDb.init(this)
        // W6.2 F14: warm CoreShadow store + startup device-id cache asynchronously off Main Thread
        // so first composition does not stall on runBlocking SQLite/JNI open.
        warmStartupDeviceCacheAsync()
        com.noop.analytics.IntelligenceEngine.coreOwnsScores = { com.noop.core.CoreRuntime.available }
        com.noop.core.CoreMath.enabled = { com.noop.core.CoreRuntime.available }
        com.noop.analytics.SleepStageHealer.coreRestage = { id, start, end ->
            val experiment = com.noop.ble.PuffinExperiment.from(this)
            com.noop.core.CoreMath.restage(id, start, end, experiment.sleepStagerMethod, experiment.motionAwareWake)
        }
        ble.refreshOperationalEnvironment()
        NoopPrefs.of(this).registerOnSharedPreferenceChangeListener(strapServiceChanged)
        androidx.core.content.ContextCompat.registerReceiver(this, object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                ble.refreshOperationalEnvironment()
                maintenanceEnvironment.value++
            }
        }, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        registerWhoopSerialAdoption(appIoScope)
        appIoScope.launch {
            ble.connectedPeripheralAddress.collect {
                startupIdentity.publishWhoopAddress(it, sourceCoordinator::connectedPeripheralChanged)
            }
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: android.app.Activity) { maintenanceForeground.value = ++started > 0 }
            override fun onActivityStopped(activity: android.app.Activity) { maintenanceForeground.value = --started > 0 }
            override fun onActivityResumed(activity: android.app.Activity) { maintenance.wake() }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
        })
        maintenance.start(appIoScope, combine(maintenanceForeground, WhoopConnectionService.serviceActive,
            sourceCoordinator.activeDeviceId, maintenanceEnvironment) { foreground, service, _, _ ->
            foreground || (service && com.noop.ble.StrapResume.eligible(this))
        })
        radioObserver.register()
        com.noop.stability.ProcessExitLog.record(this)
        registerTimeZoneChangeReceiver()
        // wo-cdm (#106): strictly owner-enabled (default OFF). When OFF, lazy [companion] is never
        // constructed on cold boot and zero CompanionDeviceManager calls occur.
        CompanionStartup.reconcile(this, NoopPrefs.companionPresence(this)) { companion }
    }

    private fun registerTimeZoneChangeReceiver() {
        runCatching {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: android.content.Intent?) {
                    if (intent?.action != android.content.Intent.ACTION_TIMEZONE_CHANGED) return
                    Thread({
                        runCatching { com.noop.core.CoreShadowHost.syncTimeZone() }
                    }, "swift-core-tz-sync").start()
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                receiver,
                android.content.IntentFilter(android.content.Intent.ACTION_TIMEZONE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    /** The repository once built, so a memory trim never builds it just to clear it. */
    @Volatile private var builtRepository: WhoopRepository? = null

    /** Process-wide repository: journal and water use the shared core; remaining classic data stays in Room. */
    val repository: WhoopRepository by lazy {
        WhoopRepository.from(this).also { builtRepository = it }
    }

    /**
     * Memory pressure, or the UI went to the background: drop the read caches. Both clear under their own lock and
     * touch no storage, so this is safe before the unlock; the repository's is cleared only if it was ever built.
     * The Activity-scoped snapshot cache is trimmed by its owner, `AppViewModel`.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (trimsReadCaches(level)) {
            com.noop.core.CoreReadCache.shared.clear()
            builtRepository?.clearReadCache()
        }
    }

    /** Process-wide device registry over the same Room DB — the single source of the active device id. */
    val deviceRegistry: DeviceRegistry by lazy {
        WhoopDatabase.get(this).let { db ->
            // The first-connect pin write runs in SourceCoordinator's own coroutine after address delivery.
            val dao = db.whoopDao()
            val pins = object : DeviceRegistryDao by dao {
                override suspend fun setPeripheralId(id: String, peripheralId: String?) {
                    startupIdentity.withPinMutation {
                        if (startupIdentity.publishedWhoopAddress.equals(peripheralId, ignoreCase = true)) {
                            com.noop.core.CoreDb.exec(
                                "UPDATE pairedDevice SET peripheralId = :pin WHERE id = :id AND status = 'active' AND peripheralId IS NULL",
                                mapOf("id" to id, "pin" to peripheralId),
                            )
                        }
                    }
                }
            }
            DeviceRegistry(pins, object : DeviceRegistry.Transactor {
                override suspend fun <R> run(block: suspend () -> R): R = db.withTransaction(block)
            }, com.noop.core.CoreInputLanes(this, db), com.noop.core.CoreDeviceData)
        }
    }

    /**
     * Active device id, resolved once at startup from the registry and falling back to the legacy
     * "my-whoop" if the registry has none yet. Read with a guarded blocking call — a one-off indexed
     * `LIMIT 1` query at composition time. Any failure (e.g. an early read before migration) is swallowed
     * and falls back, so startup can never be broken by this.
     *
     * #1303: NOT a `by lazy`. Serial adoption re-points the ACTIVE device mid-process, and a lazy is
     * frozen for the life of the process — so every consumer below kept the pre-adoption id until the next
     * cold start, and the engine went on deriving days under it. Field-confirmed on a 5/MG: the registry
     * read `whoop-<serial>` while the diagnostics export, and the scoring pass, still used the old
     * address-based id, splitting the computed history across both until the phone was restarted. Adoption
     * now calls [onActiveDeviceAdopted] and the handle follows within the process.
     */
    /** Process-wide IO scope for non-blocking startup warm & reconciliation work (W6.2 P2 #8). */
    internal val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val maintenanceForeground = MutableStateFlow(false)
    private val maintenanceEnvironment = MutableStateFlow(0L)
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
        val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<WhoopBleClient.SerialOrigin, String>>()
        ble.onSerialWithOrigin = { serial, origin ->
            val id = com.noop.data.WhoopSerialIdentity.adoptedId(serial)
            val source = origin.deviceId
            if (id != null && !source.isNullOrBlank() && pending.add(origin to id)) scope.launch {
                if (onActiveDeviceAdopted(id, source, origin.peripheralAddress)) {
                    ble.logIdentity("WHOOP: adopted stable serial identity (serialPrefix=" +
                        com.noop.data.WhoopSerialIdentity.logSafe(serial) + ") - history re-pointed off the transient pairing id (#1303)")
                }
            }.invokeOnCompletion { pending.remove(origin to id) }
        }
    }

    private fun startupCachePrefs() =
        runCatching { getSharedPreferences(STARTUP_CACHE_PREFS, Context.MODE_PRIVATE) }.getOrNull()

    private fun prefsIdentityStorage(): StartupIdentityStorage = object : StartupIdentityStorage {
        override fun read(): StartupDeviceIdentitySnapshot? {
            val prefs = startupCachePrefs() ?: return null
            val active = prefs.getString(KEY_CACHED_ACTIVE_DEVICE_ID, null)?.takeIf { it.isNotEmpty() }
                ?: return null
            val whoopDerived = prefs.getString(KEY_CACHED_WHOOP_STARTUP_ID, null)?.takeIf { it.isNotEmpty() }
            val sourceActive = prefs.getString(KEY_CACHED_SOURCE_ACTIVE_ID, null).orEmpty()
            val gen = prefs.getLong(KEY_CACHED_IDENTITY_GENERATION, 0L)
            val isWhoop = if (prefs.contains(KEY_CACHED_ACTIVE_IS_WHOOP)) {
                prefs.getBoolean(KEY_CACHED_ACTIVE_IS_WHOOP, true)
            } else {
                null
            }
            val peripheral = prefs.getString(KEY_CACHED_ACTIVE_PERIPHERAL_ID, null)?.takeIf { it.isNotBlank() }
            return StartupDeviceIdentitySnapshot(
                activeDeviceId = active,
                whoopDerivedId = whoopDerived,
                sourceActiveId = sourceActive,
                generation = gen,
                activeIsWhoop = isWhoop,
                activePeripheralId = peripheral,
            )
        }

        override fun write(snapshot: StartupDeviceIdentitySnapshot) {
            startupCachePrefs()?.edit()?.apply {
                putString(KEY_CACHED_ACTIVE_DEVICE_ID, snapshot.activeDeviceId)
                if (snapshot.whoopDerivedId != null) {
                    putString(KEY_CACHED_WHOOP_STARTUP_ID, snapshot.whoopDerivedId)
                } else {
                    remove(KEY_CACHED_WHOOP_STARTUP_ID)
                }
                putString(KEY_CACHED_SOURCE_ACTIVE_ID, snapshot.sourceActiveId)
                putLong(KEY_CACHED_IDENTITY_GENERATION, snapshot.generation)
                if (snapshot.activeIsWhoop != null) {
                    putBoolean(KEY_CACHED_ACTIVE_IS_WHOOP, snapshot.activeIsWhoop)
                } else {
                    remove(KEY_CACHED_ACTIVE_IS_WHOOP)
                }
                if (snapshot.activePeripheralId != null) {
                    putString(KEY_CACHED_ACTIVE_PERIPHERAL_ID, snapshot.activePeripheralId)
                } else {
                    remove(KEY_CACHED_ACTIVE_PERIPHERAL_ID)
                }
                apply()
            }
        }
    }

    private val activeWriters = ActiveSourceWriters()

    internal val startupIdentity: StartupDeviceIdentityCoordinator by lazy {
        StartupDeviceIdentityCoordinator(prefsIdentityStorage(), onActiveCommitted = activeWriters::commit)
    }

    /** Reactive authoritative active device id (updates on async startup warm, setActiveDevice, adoption, merge). */
    val activeDeviceIdFlow: StateFlow<String> get() = startupIdentity.activeDeviceIdFlow

    /** True once the registry warm read or an authoritative active-device mutation has resolved. */
    val startupIdentityReady: StateFlow<Boolean> get() = startupIdentity.readyFlow

    /** Suspend readiness boundary for IO/coroutine callers needing the registry-verified active device id. */
    suspend fun awaitActiveDeviceId(): String = startupIdentity.awaitAuthoritativeSnapshot().activeDeviceId

    private fun warmStartupDeviceCacheAsync() {
        val capturedGen = startupIdentity.captureGeneration()
        appIoScope.launch {
            runCatching {
                val resolvedActive = deviceRegistry.activeDeviceId()
                    ?: WhoopBleClient.DEFAULT_DEVICE_ID
                val rows = runCatching { deviceRegistry.all() }.getOrNull()
                val row = rows?.firstOrNull { it.id == resolvedActive }
                val isWhoop = row == null || SourceIdentity.isWhoop(row)
                startupIdentity.commitWarmAndReconcile(
                    capturedGeneration = capturedGen,
                    resolvedActiveId = resolvedActive,
                    resolvedIsWhoop = isWhoop,
                    resolvedPeripheralId = row?.peripheralId,
                    reconcileIfCurrent = { targetId, isCurrent ->
                        sourceCoordinator.reconcileActiveDeviceIfCurrent(targetId, isCurrent)
                    },
                )
            }.onFailure {
                Log.w("NoopApplication", "async startup device cache warm failed", it)
            }
        }
    }

    private class SourceSelection(
        val id: String, val whoop: Boolean?, val pin: String?, val aliasFrom: String?, val captureAlias: Boolean,
    ) {
        var migrated = false
            private set
        var onVerifiedTarget: (() -> Unit)? = null
        var stopBeforePublish: (() -> Unit)? = null

        suspend fun promotedPinMatches(registry: DeviceRegistry): Boolean {
            val row = registry.all().firstOrNull { it.id == id } ?: return false
            return row.status == DeviceStatus.active.name && SourceIdentity.isWhoop(row) &&
                pin != null && pin.equals(row.peripheralId, ignoreCase = true)
        }

        suspend fun migrate(client: WhoopBleClient, registry: DeviceRegistry): Boolean {
            if (!captureAlias || migrated) return true
            if (!client.prepareCaptureSelection(aliasFrom, id, pin.takeIf { whoop == true })) return false
            try {
                migrated = promotedPinMatches(registry)
                return migrated
            } finally {
                if (!migrated) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    client.rollbackCaptureSelection(id)
                }
            }
        }

        fun publishTarget(client: WhoopBleClient, sourceId: String, sourcePin: String?, repoint: Boolean) {
            check(sourceId == id && whoop != false && pin.equals(sourcePin, ignoreCase = true)) {
                "WHOOP registry target changed during selection"
            }
            onVerifiedTarget?.invoke()
            stopBeforePublish?.invoke()
            client.selectWhoopTarget(id, pin, repoint)
        }
    }

    // Only the callbacks of this particular reconcile inherit its prepared registry decision.
    private val reconcilingSelection = ThreadLocal<SourceSelection>()

    private suspend fun prepareSourceSelection(id: String): SourceSelection {
        val old = activeDeviceId
        val rows = deviceRegistry.all()
        val target = rows.firstOrNull { it.id == id }
        val whoop = target?.let(SourceIdentity::isWhoop)
        val pin = target?.peripheralId
        val oldRow = rows.firstOrNull { it.id == old && SourceIdentity.isWhoop(it) }
        val oldAddress = oldRow?.peripheralId?.takeIf { it.isNotBlank() } ?: if (ble.activeDeviceIsWhoop) {
            startupIdentity.publishedWhoopAddress ?: ble.liveAliasAddress(old, id)
        } else null
        val samePeripheral = whoop == true && old != id && !pin.isNullOrBlank() && pin.equals(oldAddress, ignoreCase = true)
        return SourceSelection(id, whoop, pin, old.takeIf { samePeripheral }, samePeripheral || ble.hasCaptureAliasFor(id))
    }

    /** Verify promotion before changing a producer owner. A refused promotion can already have demoted the old row. */
    private suspend fun promoteAndReconcile(
        selection: SourceSelection, writeRegistry: Boolean, promotePinned: suspend (String, String) -> Boolean,
    ): Boolean {
        val previous = if (selection.captureAlias && writeRegistry) deviceRegistry.activeDeviceId() else null
        var committed = false
        try {
            if (writeRegistry) {
                if (selection.captureAlias) {
                    val pin = selection.pin ?: return false
                    if (!promotePinned(selection.id, pin)) return false
                } else deviceRegistry.setActive(selection.id)
            }
            if (selection.captureAlias && !selection.promotedPinMatches(deviceRegistry)) return false
            val reconciled = withContext(Dispatchers.IO + reconcilingSelection.asContextElement(selection)) {
                // The protected source API publishes synchronously on this IO worker. Finish the journal
                // handoff after its pin check and before it can publish the target or release the old GATT.
                if (selection.captureAlias) selection.onVerifiedTarget = {
                    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                    check(kotlinx.coroutines.runBlocking { selection.migrate(ble, deviceRegistry) }) { "Capture owner migration refused" }
                }
                sourceCoordinator.reconcileActiveDevice(selection.id)
            }
            // An already-reconciled target skips the callback. Verify its pin before finishing the handoff.
            committed = reconciled && (!selection.captureAlias || selection.migrated ||
                (selection.promotedPinMatches(deviceRegistry) && selection.migrate(ble, deviceRegistry)))
            return committed
        } finally {
            if (!committed && previous != null && previous != selection.id) {
                val active = deviceRegistry.activeDeviceId()
                if (active == null || active == selection.id) deviceRegistry.setActive(previous)
            }
        }
    }

    /**
     * Authoritative active-device switch serialized with [warmStartupDeviceCacheAsync] and serial
     * adoption under [StartupDeviceIdentityCoordinator]'s transition mutex (W6.2 N2).
     */
    internal suspend fun setActiveDeviceAuthoritative(
        id: String,
        writeRegistry: Boolean = true,
        promotePinned: suspend (String, String) -> Boolean = { target, pin -> com.noop.core.CoreDb.promotePinnedDevice(target, pin) },
    ): Boolean = withContext(Dispatchers.IO) {
        lateinit var selection: SourceSelection
        try {
            startupIdentity.applyAuthoritativeActiveAndReconcile(
                newActiveId = id,
                prepareSelection = {
                    selection = prepareSourceSelection(id)
                    true
                },
                resolveMetadata = { selection.whoop to selection.pin },
                reconcile = { promoteAndReconcile(selection, writeRegistry, promotePinned) },
                afterPublication = { ble.finishVerifiedAlias(id) },
            )
        } catch (e: android.database.SQLException) {
            Log.w("NoopApplication", "Registry selection failed", e)
            false
        } catch (e: com.noop.core.CoreDb.SqlException) {
            Log.w("NoopApplication", "Registry selection failed", e)
            false
        }
    }

    /**
     * Non-blocking active device id backed by [startupIdentity] (SharedPreferences-seeded at launch,
     * reconciled off Main by [warmStartupDeviceCacheAsync], and updated atomically on every
     * `setActiveDevice` / serial adoption / merge). Never blocks the Main Thread on SQLite/JNI.
     */
    val activeDeviceId: String
        get() = startupIdentity.currentActiveDeviceId

    /**
     * Atomically adopts [newId] as the active WHOOP serial identity under the shared serialized
     * transition mutex (#1303, W6.2 N2).
     *
     * Requires [expectedFromId] captured synchronously from the originating WHOOP connection at
     * serial receipt — never reads the mutable startup snapshot inside the async handler, and skips
     * adoption when [expectedFromId] is null/blank. Runs off Main on [Dispatchers.IO] and holds
     * `transitionMutex` across the active-device origin check, `deviceRegistry.adoptSerialIdentity`,
     * `deviceRegistry.setActive`, persisted startup-snapshot publication, `sourceCoordinator`
     * reconciliation, and `StrapNativeSession.followActive`.
     */
    suspend fun onActiveDeviceAdopted(
        newId: String,
        expectedFromId: String?,
        originPeripheralAddress: String? = null,
    ): Boolean {
        if (newId.isEmpty() || expectedFromId.isNullOrBlank()) return false
        return withContext(Dispatchers.IO) {
            startupIdentity.adoptWhoopSerialAndReconcile(
                newId = newId,
                registry = deviceRegistry,
                expectedFromId = expectedFromId,
                originPeripheralAddress = originPeripheralAddress,
                migrateVerifiedIdentity = ble::migrateVerifiedIdentity,
                interruptedAlias = ble::interruptedAlias,
                reconcileIfCurrent = { targetId, isCurrent ->
                    sourceCoordinator.reconcileActiveDeviceIfCurrent(targetId, isCurrent).also { ok ->
                        if (ok && isCurrent()) ble.finishVerifiedAlias(targetId)
                    }
                },
            )
        }
    }

    /**
     * Follow the registry after something re-pointed the active device behind this process's back, and
     * follow it with BOTH things that hold the id: this handle and the live source.
     */
    suspend fun adoptActiveDeviceFromRegistry() {
        withContext(Dispatchers.IO) {
            startupIdentity.applyAdoptedTransitionAndReconcile(
                adoptOrResolve = {
                    val allRows = runCatching { deviceRegistry.all() }.getOrNull()
                    val active = ActiveDeviceResolution.resolve(
                        registrySays = runCatching { deviceRegistry.activeDeviceId() }.getOrNull(),
                        inUse = activeDeviceId,
                    )
                    val activeRow = allRows?.firstOrNull { it.id == active }
                    val isWhoop = activeRow?.let { SourceIdentity.isWhoop(it) }
                    StartupDeviceIdentityCoordinator.AdoptedIdentity(
                        activeDeviceId = active,
                        isWhoop = isWhoop,
                        peripheralId = activeRow?.peripheralId,
                    )
                },
                reconcileIfCurrent = { targetId, isCurrent ->
                    val ok = sourceCoordinator.reconcileActiveDeviceIfCurrent(targetId, isCurrent)
                    if (isCurrent()) {
                        runCatching { com.noop.core.CoreShadowHost.followDevices(this@NoopApplication, targetId) }
                    }
                    ok
                },
            )
        }
    }

    /**
     * The id the BLE client should stamp WHOOP samples with at startup (#1881).
     * Strictly bound to [StartupDeviceIdentitySnapshot.sourceActiveId] with zero Main-thread blocking.
     */
    private fun whoopStartupDeviceId(): String = startupIdentity.whoopStartupDeviceId()

    /** Process-wide optional CompanionDeviceManager presence controller (`SM-21`; wo-cdm, #106).
     *  Lazy so cold boot with default-OFF preference never initializes CDM. */
    internal val companion: CompanionPresenceController by lazy {
        CompanionPresenceController(
            platformSupported = CompanionBackends.isPlatformSupported(this),
            createBackend = { CompanionBackends.create(this) },
            switch = object : CompanionSwitch {
                override var enabled: Boolean
                    get() = NoopPrefs.companionPresence(this@NoopApplication)
                    set(value) = NoopPrefs.setCompanionPresence(this@NoopApplication, value)
            },
            onAppeared = ::onCompanionAppeared,
            log = { msg -> ble.externalLog(msg) },
            isAlreadyConnected = { bleDelegate.isInitialized() && bleDelegate.value.state.value.connected },
        )
    }

    /** Authority for chooser and cold-process wake; non-blocking via the generation-guarded identity snapshot. */
    internal fun companionTargetAddress(): String? = runCatching {
        val snap = startupIdentity.snapshot()
        if (snap != null && snap.activeIsWhoop == false) return null
        CompanionBackends.normalizedAddress(
            snap?.activePeripheralId
                ?: ble.connectedPeripheralAddress.value
                ?: NoopPrefs.lastDevice(this)?.first,
        )
    }.getOrNull()

    private fun onCompanionAppeared(address: String, generation: Long) {
        if (bleDelegate.isInitialized() && bleDelegate.value.state.value.connected) return
        val model = runCatching {
            resolveSelectedModel(persistedWhoopModelOrNull(), NoopPrefs.lastDevice(this)?.second)
        }.getOrNull() ?: return
        ble.onCompanionAppeared(
            address, model,
            stillAllowed = {
                companion.isEnabledForGeneration(generation) &&
                    !CrashCapture.isSafeMode(this) &&
                    runCatching { NoopPrefs.backgroundConnection(this) }.getOrDefault(false) &&
                    WhoopConnectionService.isBluetoothEnabled(this) &&
                    address.trim().equals(companionTargetAddress(), ignoreCase = true)
            },
            onAttemptStarted = { runCatching { WhoopConnectionService.start(this) } },
        )
    }

    internal val radioObserver by lazy { com.noop.ble.RadioObserverHost(this) }

    private val bleThreadLock = Any()
    private var bleThread: HandlerThread? = null

    /** Process-scoped dedicated BLE GATT actor thread (`RC-H4 Wave 3`).
     *  Created lazily once and kept alive across [WhoopConnectionService] restarts and link
     *  replacements. Only [disposeBleExecutionOwner] quits and joins this owned thread. */
    internal open fun bleExecutionLooper(): Looper = synchronized(bleThreadLock) {
        val existing = bleThread
        if (existing != null && existing.isAlive) {
            existing.looper
        } else {
            HandlerThread("goose-ble-gatt").apply { start() }.also { bleThread = it }.looper
        }
    }

    /** Returns the process-owned [HandlerThread] if created, or null when uninitialized/overridden. */
    internal fun bleExecutionThreadOrNull(): HandlerThread? = synchronized(bleThreadLock) { bleThread }

    /**
     * Explicit owner-only disposal of the dedicated `goose-ble-gatt` actor thread (`RC-H4 Wave 3`).
     *
     * Must be called off Android Main and off the BLE actor thread so joining never deadlocks.
     * Stops accepting work, runs full actor teardown on [ble] if initialized, then quits and joins
     * the owned [HandlerThread]. A [WhoopBleClient] borrowing a test looper never quits it.
     */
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
        if (bleDelegate.isInitialized()) {
            bleDelegate.value.assembly.shutdownAndAwaitActorTeardown(timeoutMs)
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
        val startupId = whoopStartupDeviceId()
        WhoopBleClient(
            applicationContext,
            repository = repository,
            deviceId = startupId,
            successfulOffloadSink = {
                val gooseOn = com.noop.ui.GooseUi.enabled(applicationContext, null)
                val safeOn = CrashCapture.isSafeMode(applicationContext)
                if (GooseSchedulerPolicy.decide(SchedulerId.SELF_HOSTED_PUSH, gooseOn, safeOn) == Directive.SCHEDULE) {
                    SelfHostedPushScheduler.enqueueAfterSuccessfulOffload(applicationContext)
                }
            },
            bleLooper = bleExecutionLooper(),
        ).apply {
            // #1881: the same fact seeds the connect gate, closing the launch race where the radio can
            // reach the WHOOP flow before SourceCoordinator has wired up and asserted it.
            if (startupId != activeDeviceId) setWhoopIsActiveDevice(false)
            // Apply the persisted "Debug logging" preference at the composition root so the low-level
            // client never has to read the UI/prefs layer. Default OFF — see WhoopBleClient.debugLogcat.
            debugLogcat = NoopPrefs.debugLogging(applicationContext)
            activeWriters.attach(this, startupIdentity.initialWhoopDeviceId)
        }
    }

    /** Process-wide BLE client. Owns the GATT connection and outlives any single Activity/ViewModel. */
    val ble: WhoopBleClient by bleDelegate

    /**
     * Multi-source coordinator (Phase 1B): runs exactly one device's live BLE at a time, driven by the
     * registry's active device id. DORMANT whenever the active device is the WHOOP (the default and every
     * single-WHOOP install), so the existing WHOOP flow is untouched. Only when a non-WHOOP generic HR
     * strap becomes active does it pause WHOOP and run the isolated [com.noop.ble.StandardHrSource].
     *
     * Wired to the EXISTING [ble] entry points via closures — it never touches [WhoopBleClient]
     * internals. Strap live HR is pushed into the same [ble] state flow the UI observes via
     * [WhoopBleClient.publishExternalLiveHr]. [SourceCoordinator.start] reconciles once against the
     * current active id at launch (a no-op for a single-WHOOP install); the Devices screen (next task)
     * calls [SourceCoordinator.onActiveDeviceChanged] after a setActive.
     *
     * Multi-WHOOP identity adoption: AppViewModel's init collects [WhoopBleClient.connectedPeripheralAddress]
     * (distinctUntilChanged) into [SourceCoordinator.connectedPeripheralChanged] — the Kotlin analogue of
     * macOS wiring `BLEManager.connectedPeripheralUUID` into the coordinator's adoption sink. Kept beside
     * the other `ble`-flow collectors there (this Application owns no CoroutineScope of its own).
     */
    val sourceCoordinator: SourceCoordinator by lazy {
        SourceCoordinator(
            context = applicationContext,
            registry = deviceRegistry,
            repository = repository,
            liveSink = { hr, rr -> ble.publishExternalLiveHr(hr, rr) },
            // #74: reconnect on the PERSISTED family, not the WhoopModel.WHOOP4 default - otherwise a
            // 5/MG WHOOP->WHOOP switch rescans the wrong service and misses the 5/MG direct-bond fast
            // path (status=133 on an OS-bonded strap). Mirrors macOS AppModel.scan() reading the persisted
            // "selectedWhoopModel". Same-strap switches now adopt in place (no reconnect) via the
            // coordinator, so this only fires for a genuinely different WHOOP.
            // A source switch releases the selected link without recording an explicit owner disconnect.
            startWhoop = { ble.setWhoopIsActiveDevice(true); ble.connect(persistedWhoopModel()) },
            stopWhoop = {
                val stop = { ble.setWhoopIsActiveDevice(false); ble.disconnectSelectedLink() }
                val alias = reconcilingSelection.get()?.takeIf { it.captureAlias }
                if (alias == null) stop() else alias.stopBeforePublish = stop
            },
            selectWhoopTarget = { id, pin, repoint ->
                val selection = reconcilingSelection.get()
                if (selection == null) ble.selectWhoopTarget(id, pin, repoint)
                else selection.publishTarget(ble, id, pin, repoint)
            },
            // Generic-HR connect lifecycle → the SAME in-app strap log the user exports, so a
            // "connected but no data" report (issue #421) is no longer blind to the Polar/Wahoo/etc path.
            straplog = { ble.externalLog(it) },
            // A generic strap's standard battery (0x180F) → the same live battery field the WHOOP uses.
            batterySink = { pct -> ble.publishExternalBattery(pct) },
            initialActiveDeviceId = activeDeviceId,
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
    }

    /**
     * One WHOOP entry (fork): the merge of extra WHOOP entries into the one WHOOP entry. It sits here and
     * not on the Devices screen because a merge of a large history runs for minutes and leaving the screen
     * must not abort it. Decides nothing itself; the core does (`WhoopRowFold`).
     */
    val whoopMerge: com.noop.ui.WhoopMergeRunner by lazy {
        com.noop.ui.WhoopMergeRunner(
            core = com.noop.ui.WhoopMergeRunner.coreCalls,
            pinMutationMutex = startupIdentity.transitionMutex,
            // Bound first, then the live link: the strap records under the surviving id while older rows
            // are still moving.
            retarget = { sourceCoordinator.retargetActiveWhoop() },
            // A merge is a rare event, so its evidence goes into the strap log the wearer can share
            // whether or not Test Centre is on.
            log = { ble.externalLog(it) },
            onFinished = { adoptActiveDeviceFromRegistry() },
        )
    }

    /** The WHOOP family last seen advertising, persisted by [WhoopBleClient.persistSelectedModel] under
     *  "noop.selectedWhoopModel" in the shared noop_prefs store. Defaults to [WhoopModel.WHOOP4] when
     *  unset or unparseable (the historical connect() default), so a fresh install is unchanged. Used to
     *  reconnect on the right service after a WHOOP->WHOOP switch (#74). */
    private fun persistedWhoopModel(): WhoopModel = persistedWhoopModelOrNull() ?: WhoopModel.WHOOP4

    /**
     * The persisted family, or null when nothing has been recorded yet.
     *
     * Split from [persistedWhoopModel] because the default it applies, WHOOP4, is indistinguishable
     * from a genuine recorded WHOOP4, and a caller choosing between this and some other source needs to
     * know which it got. `AppViewModel` needs exactly that: a recorded family should beat the remembered
     * pair, while an install that predates this pref must keep falling back to it rather than being
     * silently reset to WHOOP4.
     */
    internal fun persistedWhoopModelOrNull(): WhoopModel? =
        NoopPrefs.of(this).getString("noop.selectedWhoopModel", null)
            ?.let { runCatching { WhoopModel.valueOf(it) }.getOrNull() }

    companion object {
        private const val STARTUP_CACHE_PREFS = "noop_startup_cache"
        private const val KEY_CACHED_ACTIVE_DEVICE_ID = "active_device_id"
        private const val KEY_CACHED_WHOOP_STARTUP_ID = "whoop_startup_id"
        private const val KEY_CACHED_SOURCE_ACTIVE_ID = "source_active_id"
        private const val KEY_CACHED_IDENTITY_GENERATION = "identity_generation"
        private const val KEY_CACHED_ACTIVE_IS_WHOOP = "active_is_whoop"
        private const val KEY_CACHED_ACTIVE_PERIPHERAL_ID = "active_peripheral_id"

        @Volatile private var instance: NoopApplication? = null

        /**
         * Which trim levels drop the read caches: the UI went to the background (`UI_HIDDEN` and every background
         * level up to `COMPLETE`), or the foreground process is running low or critical. `RUNNING_MODERATE` keeps them.
         */
        fun trimsReadCaches(level: Int): Boolean = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW

        /** Resolve app-owned UI copy from composable and non-composable presentation helpers alike. */
        fun localizedString(@StringRes id: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return if (formatArgs.isEmpty()) app.getString(id) else app.getString(id, *formatArgs)
        }

        /** Quantity-aware twin of [localizedString]: resolves a `<plurals>` for [count] under the active
         *  locale's own plural rules. Same Application-resources path, so it stays locale-aware off the
         *  composition. */
        fun localizedPlural(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return app.resources.getQuantityString(id, count, *formatArgs)
        }
    }
}
