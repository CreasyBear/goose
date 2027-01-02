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
import com.noop.ble.CaptureAlias
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopClientAssembly
import com.noop.ble.finishSerialCapture
import com.noop.ble.pendingSerialAlias
import com.noop.ble.resolveSerialCapture
import com.noop.ble.stageCaptureAlias
import com.noop.ble.WhoopConnectionService
import com.noop.ble.WhoopModel
import com.noop.ble.companion.CompanionBackends
import com.noop.ble.companion.CompanionPresenceController
import com.noop.ble.companion.CompanionStartup
import com.noop.ble.companion.CompanionSwitch
import com.noop.ble.flushStrapLogArchiveNow
import com.noop.ble.letGoOf
import com.noop.ble.shutdownAndAwaitActorTeardown
import com.noop.core.BindActivePinIfEmptyRequest
import com.noop.core.DeviceId
import com.noop.core.PeripheralId
import com.noop.core.StorePort
import com.noop.core.StrapNativeSession
import com.noop.core.requireStore
import com.noop.core.runCatchingCancellable
import com.noop.data.ActiveDeviceResolution
import com.noop.data.DeviceRegistry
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
    private val writer: ProcessWriterAdmission? = null,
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
    val warmFinished: Boolean get() = _ready.value || writer?.generationFailure?.value == true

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

    /**
     * The generation a warm read commits against, or `null` once the identity is ready. Read under [lock], where every
     * commit sets ready: a retry that gets `null` reads nothing, so it can never overwrite an authoritative change that
     * finished while it waited.
     */
    fun captureGenerationUnlessReady(): Long? = synchronized(lock) { if (_ready.value) null else generation.get() }
    fun isGenerationCurrent(expectedGeneration: Long): Boolean = synchronized(lock) {
        generation.get() == expectedGeneration
    }
    suspend fun awaitAuthoritativeSnapshot(): StartupDeviceIdentitySnapshot = readyDeferred.await()

    suspend fun withHydratedSelection(action: (StartupDeviceIdentitySnapshot) -> Unit) {
        awaitAuthoritativeSnapshot()
        transitionMutex.withLock { currentSnapshot?.let(action) }
    }

    suspend fun <T> withPinMutation(action: suspend () -> T): T = transitionMutex.withLock { action() }

    // Always take the transition mutex first. Pin changes, registry resolution and
    // retirement share it. Never hold writer admission while waiting for the warm
    // read or draining stopped writers. The launch barrier runs before warming.
    internal suspend fun publishUnderAdmission(change: suspend () -> Boolean): Boolean {
        val owner = writer ?: return change()
        val result = owner.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, owner.currentGeneration()) {
            if (!owner.isStartupBarrierOpen || owner.currentScopedRestoreToken() != null) false
            else change()
        }
        return result is ProcessWriterAdmission.AdmissionResult.Executed && result.value
    }

    private fun fenceChange(id: String) {
        val previous = currentSnapshot ?: return
        if (previous.activeDeviceId != id) writer?.advanceGeneration()
    }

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
        val nextGen = generation.get() + 1
        val snap = StartupDeviceIdentitySnapshot(
            activeDeviceId = effectiveActive,
            whoopDerivedId = derivedWhoop,
            sourceActiveId = effectiveActive,
            generation = nextGen,
            activeIsWhoop = resolvedIsWhoop,
            activePeripheralId = resolvedPeripheralId?.takeIf { it.isNotBlank() },
        )
        save(snap)
        publish(snap)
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
        publishUnderAdmission {
            if (generation.get() != capturedGeneration) return@publishUnderAdmission false
            fenceChange(resolvedActiveId.ifEmpty { defaultDeviceId })
            val committed = commitWarmResolutionSnapshot(
                capturedGeneration = capturedGeneration,
                resolvedActiveId = resolvedActiveId,
                resolvedIsWhoop = resolvedIsWhoop,
                resolvedPeripheralId = resolvedPeripheralId,
            ) ?: return@publishUnderAdmission false
            val expectedGen = committed.generation
            onBeforeReconcile?.invoke()
            val stillCurrent = { isGenerationCurrent(expectedGen) }
            if (!stillCurrent()) return@publishUnderAdmission false
            runCatchingCancellable { reconcileIfCurrent(committed.activeDeviceId, stillCurrent) }
            true
        }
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
            publishUnderAdmission {
                fenceChange(newActiveId)
                beforeReconcile()
                val (isWhoop, peripheralId) = runCatchingCancellable { resolveMetadata() }.getOrDefault(null to null)
                val next = nextSelection(newActiveId, isWhoop, peripheralId)
                // The registry and BLE coordinator publish during reconcile. Finish
                // both fallible disk writes first and restore the old hint on refusal.
                val previous = currentSnapshot
                save(next)
                var selected = false
                try {
                    selected = reconcile(newActiveId)
                    if (!selected) return@publishUnderAdmission false
                    publish(next)
                } finally {
                    if (!selected && previous != null) save(previous)
                }
                afterPublication()
                true
            }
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
        publishUnderAdmission {
            val originalFence = writer?.currentGeneration()
            val adopted = adoptOrResolve() ?: return@publishUnderAdmission false
            if (adopted.activeDeviceId.isEmpty()) return@publishUnderAdmission false
            if (writer?.currentGeneration() == originalFence) fenceChange(adopted.activeDeviceId)
            val snap = recordAuthoritativeActive(
                newActiveId = adopted.activeDeviceId,
                isWhoop = adopted.isWhoop,
                peripheralId = adopted.peripheralId,
            ) ?: return@publishUnderAdmission false
            val expectedGen = snap.generation
            val stillCurrent = { isGenerationCurrent(expectedGen) }
            if (!stillCurrent()) return@publishUnderAdmission false
            runCatchingCancellable { reconcileIfCurrent(snap.activeDeviceId, stillCurrent) }.getOrDefault(false)
        }
    }

    /** Verify both the row key and physical strap under the same mutex that selects and re-keys rows. */
    suspend fun adoptWhoopSerialAndReconcile(
        newId: String,
        registry: DeviceRegistry,
        expectedFromId: String?,
        originPeripheralAddress: String? = null,
        client: WhoopClientAssembly? = null,
        recoveryOnly: Boolean = false,
        reconcileIfCurrent: suspend (id: String, isCurrent: () -> Boolean) -> Boolean,
        onFollowActive: (String) -> Unit = {},
    ): Boolean {
        val address = originPeripheralAddress?.trim()
        if (newId.isEmpty() || expectedFromId.isNullOrBlank() || address.isNullOrEmpty()) return false
        var publishing: CaptureAlias? = null
        return applyAdoptedTransitionAndReconcile(
            adoptOrResolve = {
                val pending = client?.pendingSerialAlias()
                if (pending != null && client != null) {
                    if (pending.new != newId || !pending.address.equals(address, ignoreCase = true) ||
                        (expectedFromId != pending.old && expectedFromId != pending.new)) return@applyAdoptedTransitionAndReconcile null
                    // Recovery is read-only at the registry. Never retry a possibly committed merge.
                    if (!client.resolveSerialCapture(pending, registry)) return@applyAdoptedTransitionAndReconcile null
                    publishing = pending
                    return@applyAdoptedTransitionAndReconcile AdoptedIdentity(newId, true, address)
                }
                if (recoveryOnly || client?.capture?.captureAlias != null) return@applyAdoptedTransitionAndReconcile null
                val id = registry.activeDeviceId()
                val rows = runCatchingCancellable { registry.all() }.getOrNull() ?: return@applyAdoptedTransitionAndReconcile null
                val row = rows.firstOrNull { it.id == id } ?: return@applyAdoptedTransitionAndReconcile null
                if (!SourceIdentity.isWhoop(row) || !address.equals(row.peripheralId?.trim(), ignoreCase = true)) {
                    return@applyAdoptedTransitionAndReconcile null
                }
                if (id == newId) {
                    val prior = snapshot()?.takeIf {
                        it.activeDeviceId == expectedFromId && it.activeDeviceId != newId && it.activeIsWhoop == true &&
                            address.equals(it.activePeripheralId, ignoreCase = true)
                    }?.activeDeviceId ?: return@applyAdoptedTransitionAndReconcile null
                    if (prior !in registry.idsOf(id)) return@applyAdoptedTransitionAndReconcile null
                    if (client != null) {
                        val alias = CaptureAlias(prior, id, address.uppercase(java.util.Locale.ROOT))
                        if (!client.stageCaptureAlias(alias, row.addedAt) ||
                            !client.resolveSerialCapture(alias, registry)) return@applyAdoptedTransitionAndReconcile null
                        publishing = alias
                    }
                    return@applyAdoptedTransitionAndReconcile AdoptedIdentity(id, true, address)
                }
                if (id != expectedFromId || !com.noop.data.WhoopSerialIdentity.mayAdopt(id)) return@applyAdoptedTransitionAndReconcile null
                fenceChange(newId)
                val alias = CaptureAlias(id, newId, address.uppercase(java.util.Locale.ROOT))
                if (client != null && !client.stageCaptureAlias(alias, row.addedAt)) return@applyAdoptedTransitionAndReconcile null
                val accepted = runCatchingCancellable { registry.adoptSerialIdentity(id, newId) }.getOrDefault(false)
                if (accepted) registry.setActive(newId)
                if (client != null) {
                    if (!client.resolveSerialCapture(alias, registry, accepted)) return@applyAdoptedTransitionAndReconcile null
                    publishing = alias
                } else if (!accepted) return@applyAdoptedTransitionAndReconcile null
                // adoptSerialIdentity copies the source row's peripheralId to the serial row.
                AdoptedIdentity(newId, isWhoop = true, peripheralId = row.peripheralId)
            },
            reconcileIfCurrent = { targetId, isCurrent ->
                val ok = reconcileIfCurrent(targetId, isCurrent)
                if (isCurrent()) {
                    runCatchingCancellable { onFollowActive(targetId) }
                }
                ok && isCurrent() && (publishing?.let { client?.finishSerialCapture(it) == true } ?: true)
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
            val snap = nextSelection(newActiveId, isWhoop, peripheralId)
            save(snap)
            publish(snap)
        }
    }

    private fun nextSelection(
        newActiveId: String, isWhoop: Boolean?, peripheralId: String?,
    ): StartupDeviceIdentitySnapshot {
        val nextGen = generation.get() + 1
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
        return StartupDeviceIdentitySnapshot(
            activeDeviceId = newActiveId,
            whoopDerivedId = derivedWhoop,
            sourceActiveId = if (derivedWhoop != null) newActiveId else "",
            generation = nextGen,
            activeIsWhoop = resolvedIsWhoop,
            activePeripheralId = peripheralId?.takeIf { it.isNotBlank() },
        )
    }

    private fun save(snap: StartupDeviceIdentitySnapshot) {
        try {
            storage.write(snap)
        } catch (failure: Throwable) {
            writer?.invalidateGeneration()
            throw failure
        }
    }

    private fun publish(snap: StartupDeviceIdentitySnapshot): StartupDeviceIdentitySnapshot = synchronized(lock) {
        generation.set(snap.generation)
        currentSnapshot = snap
        onActiveCommitted(snap)
        _activeDeviceId.value = snap.activeDeviceId
        _ready.value = true
        readyDeferred.complete(snap)
        snap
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
 * Process-wide writer admission coordinator (`R1-02` / `2D` / `R1-05` / `R2-04`).
 *
 * Serializes mutating operations (Day-0 Health Connect hydration, normal imports, backup restores,
 * scoring passes, and live mutations) under a single process [Mutex] while enforcing:
 * - Strict ephemeral Sample-mode isolation (refuses all live writers while in Sample mode).
 * - Monotonic generation invalidation on BOTH Sample transitions AND [Kind.RESTORE] (so queued
 *   writers captured before a restore are rejected rather than racing the restored store).
 * - Non-deadlocking nested re-entry protection via coroutine-scoped [Lease] / [ActiveAdmissionLease]:
 *   nested calls without an explicit matching [Lease] fail immediately with [AdmissionResult.RejectedNestedReentry]
 *   instead of hanging on [admissionMutex].
 */
/**
 * Ordering barrier (`R1a` Round 3 caveat / `R1-05`) that runs orphaned in-flight scoring-debt
 * reconciliation off the Android Main thread on the application IO scope and ensures maintenance
 * and writer-admitted ingest never run before startup orphan reconciliation completes.
 */
internal class StartupScoringReconcileBarrier {
    enum class State {
        IDLE,
        RUNNING,
        READY,
        FAILED,
    }

    private val lock = Any()
    private var state: State = State.IDLE
    private var failure: Throwable? = null
    private var barrier: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var lastReconcile: (() -> Unit)? = null
    private var lastOnReconciled: (() -> Unit)? = null

    val currentState: State
        get() = synchronized(lock) { state }

    val isReady: Boolean
        get() = synchronized(lock) { state == State.READY }

    val isFailed: Boolean
        get() = synchronized(lock) { state == State.FAILED }

    val lastFailure: Throwable?
        get() = synchronized(lock) { failure }

    val isPending: Boolean
        get() = synchronized(lock) { state == State.RUNNING || state == State.FAILED }

    fun launchOnce(
        scope: CoroutineScope,
        reconcile: () -> Unit,
        onReconciled: () -> Unit = {},
    ): kotlinx.coroutines.Deferred<Unit> {
        val deferred = synchronized(lock) {
            barrier?.let { return it }
            lastReconcile = reconcile
            lastOnReconciled = onReconciled
            state = State.RUNNING
            failure = null
            kotlinx.coroutines.CompletableDeferred<Unit>().also { barrier = it }
        }
        runOnScope(scope, deferred, reconcile, onReconciled)
        return deferred
    }

    /**
     * Retries a failed startup reconciliation barrier. While [state] is [State.FAILED], [await]
     * keeps throwing and writers remain blocked until a retry succeeds and transitions to [State.READY].
     */
    fun retry(
        scope: CoroutineScope,
        reconcile: (() -> Unit)? = null,
        onReconciled: (() -> Unit)? = null,
    ): kotlinx.coroutines.Deferred<Unit> {
        val effReconcile: () -> Unit
        val effOnReconciled: () -> Unit
        val deferred = synchronized(lock) {
            when (state) {
                State.READY -> return barrier ?: kotlinx.coroutines.CompletableDeferred(Unit)
                State.RUNNING -> return barrier ?: kotlinx.coroutines.CompletableDeferred(Unit)
                State.IDLE, State.FAILED -> {
                    effReconcile = reconcile ?: lastReconcile ?: { }
                    effOnReconciled = onReconciled ?: lastOnReconciled ?: { }
                    lastReconcile = effReconcile
                    lastOnReconciled = effOnReconciled
                    state = State.RUNNING
                    failure = null
                    kotlinx.coroutines.CompletableDeferred<Unit>().also { barrier = it }
                }
            }
        }
        runOnScope(scope, deferred, effReconcile, effOnReconciled)
        return deferred
    }

    private fun runOnScope(
        scope: CoroutineScope,
        deferred: kotlinx.coroutines.CompletableDeferred<Unit>,
        reconcile: () -> Unit,
        onReconciled: () -> Unit,
    ) {
        scope.launch {
            val outcome = com.noop.core.runCatchingCancellable { reconcile() }
            if (outcome.isSuccess) {
                synchronized(lock) {
                    state = State.READY
                    failure = null
                }
                deferred.complete(Unit)
                onReconciled()
            } else {
                val err = outcome.exceptionOrNull()
                    ?: IllegalStateException("Startup scoring orphan reconciliation failed.")
                synchronized(lock) {
                    state = State.FAILED
                    failure = err
                }
                deferred.completeExceptionally(err)
            }
        }
    }

    /** Latches the startup barrier closed in FAILED state (e.g. when restore recovery quarantine fails). */
    fun failClosed(cause: Throwable) {
        val d = synchronized(lock) {
            state = State.FAILED
            failure = cause
            val existing = barrier
            if (existing != null && !existing.isCompleted) {
                existing
            } else {
                kotlinx.coroutines.CompletableDeferred<Unit>().also { barrier = it }
            }
        }
        d.completeExceptionally(cause)
    }

    suspend fun await() {
        val active = synchronized(lock) { barrier } ?: return
        active.await()
    }
}

/**
 * Runs [attempt] until [isReady] is true after it. A throw is a failed attempt: the first failure and every tenth are
 * passed to [logFailure] with the attempt number. Between attempts it waits [firstDelayMs], then twice as long each time
 * up to [doublingCapMs], then [steadyDelayMs] each time (250, 500, 1,000, 2,000, 4,000, 8,000 ms, then every 30 s), so an
 * attempt that always fails does not spin. A [kotlin.coroutines.cancellation.CancellationException] ends the loop and is
 * rethrown. Returns the number of attempts made.
 */
internal suspend fun retryStartupWarmUntilReady(
    isReady: () -> Boolean,
    attempt: suspend (attemptNumber: Int) -> Unit,
    logFailure: (attemptNumber: Int, failure: Throwable) -> Unit,
    firstDelayMs: Long = 250L,
    doublingCapMs: Long = 8_000L,
    steadyDelayMs: Long = 30_000L,
): Int {
    var attemptNumber = 0
    var failures = 0
    var nextDelayMs = firstDelayMs
    while (true) {
        attemptNumber += 1
        try {
            attempt(attemptNumber)
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            failures += 1
            if (failures == 1 || failures % 10 == 0) logFailure(attemptNumber, failure)
        }
        if (isReady()) return attemptNumber
        kotlinx.coroutines.delay(nextDelayMs)
        nextDelayMs = if (nextDelayMs >= doublingCapMs) steadyDelayMs else (nextDelayMs * 2).coerceAtMost(doublingCapMs)
    }
}

/**
 * The start-up warm read's attempts ([retryStartupWarmUntilReady]). Attempt 1 commits against [firstCapturedGen]. A
 * retry takes [StartupDeviceIdentityCoordinator.captureGenerationUnlessReady]: when an authoritative change made the
 * identity ready during the wait, the retry reads nothing and commits nothing, and the loop ends on the ready flag.
 * Inside one attempt the generation is captured before the registry read and checked again under the coordinator's
 * lock when the read commits, so a change that lands during the read makes the commit stale.
 *
 * [beforeRetry] runs just before each retry's read (never before attempt 1, never for a retry that reads nothing),
 * outside the coordinator's lock: the app uses it to let the core's store be opened again then, whatever the cooldown
 * after a failed open (`CoreStoreAvailability.allowAttemptNow`).
 */
internal suspend fun warmStartupIdentityUntilReady(
    identity: StartupDeviceIdentityCoordinator,
    firstCapturedGen: Long,
    readAndCommit: suspend (capturedGen: Long) -> Unit,
    beforeRetry: () -> Unit = {},
    logFailure: (attemptNumber: Int, failure: Throwable) -> Unit,
): Int = retryStartupWarmUntilReady(
    isReady = { identity.warmFinished },
    attempt = { attemptNumber ->
        val capturedGen = if (attemptNumber == 1) firstCapturedGen else identity.captureGenerationUnlessReady()
        if (capturedGen != null) {
            if (attemptNumber > 1) beforeRetry()
            readAndCommit(capturedGen)
        }
    },
    logFailure = logFailure,
)

/** Process-wide ephemeral Sample dose record owned atomically by [ProcessWriterAdmission]. */

/** App-owned host for startup cache prefs, warm registry resolution, and serialized active-device transitions. */
internal class StartupIdentityHost(
    private val app: NoopApplication,
    private val startupIdentity: StartupDeviceIdentityCoordinator,
    private val activeWriters: ActiveSourceWriters,
    private val appIoScope: CoroutineScope,
) {


    /**
     * Reads the active device from the registry and commits it as the start-up identity, again until the identity is
     * ready ([retryStartupWarmUntilReady]): only this read or an authoritative change completes it, and the scoring pass
     * and the connection service wait for it.
     */
    private fun warmStartupDeviceCacheAsync() {
        // The first attempt's generation is captured here, before the launch, as the single attempt always was; a retry
        // captures a fresh one just before its own read, and only while the identity is not ready.
        val firstCapturedGen = startupIdentity.captureGeneration()
        appIoScope.launch {
            warmStartupIdentityUntilReady(
                identity = startupIdentity,
                firstCapturedGen = firstCapturedGen,
                readAndCommit = { capturedGen -> warmStartupDeviceCacheOnce(capturedGen) },
                // A retry re-opens the core's store if it did not open: these retries are the opens a failed store gets.
                beforeRetry = { com.noop.core.CoreStoreAvailability.process.allowAttemptNow() },
                logFailure = { attemptNumber, failure ->
                    Log.w("NoopApplication", "async startup device cache warm failed (attempt $attemptNumber)", failure)
                },
            )
        }
    }

    private suspend fun warmStartupDeviceCacheOnce(capturedGen: Long) {
        val resolvedActive = app.deviceRegistry.activeDeviceId()
        val rows = com.noop.core.runCatchingCancellable { app.deviceRegistry.all() }.getOrNull()
        val row = rows?.firstOrNull { it.id == resolvedActive }
        val isWhoop = resolvedActive != null && (row == null || SourceIdentity.isWhoop(row))
        startupIdentity.commitWarmAndReconcile(
            capturedGeneration = capturedGen,
            resolvedActiveId = resolvedActive ?: WhoopBleClient.DEFAULT_DEVICE_ID,
            resolvedIsWhoop = isWhoop,
            resolvedPeripheralId = row?.peripheralId,
            // Resolving identity must not construct a radio client. Live startup
            // reconciles the registry only after consent and both stores answer.
            reconcileIfCurrent = { _, isCurrent -> isCurrent() },
        )
    }

    internal class SourceSelection(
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
        val old = app.activeDeviceId
        val rows = app.deviceRegistry.all()
        val target = rows.firstOrNull { it.id == id }
        val whoop = target?.let(SourceIdentity::isWhoop)
        val pin = target?.peripheralId
        val oldRow = rows.firstOrNull { it.id == old && SourceIdentity.isWhoop(it) }
        val oldAddress = oldRow?.peripheralId?.takeIf { it.isNotBlank() } ?: if (app.ble.activeDeviceIsWhoop) {
            startupIdentity.publishedWhoopAddress ?: app.ble.liveAliasAddress(old, id)
        } else null
        val samePeripheral = whoop == true && old != id && !pin.isNullOrBlank() && pin.equals(oldAddress, ignoreCase = true)
        return SourceSelection(id, whoop, pin, old.takeIf { samePeripheral }, samePeripheral || app.ble.hasCaptureAliasFor(id))
    }

    /** Verify promotion before changing a producer owner. Restore the previous selection if reconciliation fails. */
    private suspend fun promoteAndReconcile(
        selection: SourceSelection, writeRegistry: Boolean, promotePinned: suspend (String, String) -> Boolean,
    ): Boolean {
        // A switch that fails leaves the old source running, so the list goes back to it as well.
        val previous = if (writeRegistry) app.deviceRegistry.activeDeviceId() else null
        var committed = false
        try {
            if (writeRegistry) {
                if (selection.captureAlias) {
                    val pin = selection.pin ?: return false
                    if (!promotePinned(selection.id, pin)) return false
                } else app.deviceRegistry.setActive(selection.id)
            }
            if (selection.captureAlias && !selection.promotedPinMatches(app.deviceRegistry)) return false
            val reconciled = withContext(Dispatchers.IO + reconcilingSelection.asContextElement(selection)) {
                // The protected source API publishes synchronously on this IO worker. Finish the journal
                // handoff after its pin check and before it can publish the target or release the old GATT.
                if (selection.captureAlias) selection.onVerifiedTarget = {
                    app.assertOffMainThread()
                    check(kotlinx.coroutines.runBlocking { selection.migrate(app.ble, app.deviceRegistry) }) { "Capture owner migration refused" }
                }
                app.sourceCoordinator.reconcileActiveDevice(selection.id)
            }
            // An already-reconciled target skips the callback. Verify its pin before finishing the handoff.
            committed = reconciled && (!selection.captureAlias || selection.migrated ||
                (selection.promotedPinMatches(app.deviceRegistry) && selection.migrate(app.ble, app.deviceRegistry)))
            return committed
        } finally {
            if (!committed && previous != null && previous != selection.id) {
                val active = app.deviceRegistry.activeDeviceId()
                if (active == null || active == selection.id) app.deviceRegistry.setActive(previous)
            }
        }
    }

    /**
     * Authoritative active-device switch serialized with [warmStartupDeviceCacheAsync] and serial
     * adoption under [StartupDeviceIdentityCoordinator]'s transition mutex (W6.2 N2).
     */
    internal suspend fun setActiveDeviceAuthoritative(
        id: String,
        writeRegistry: Boolean,
        promotePinned: suspend (String, String) -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        lateinit var selection: SourceSelection
        try {
            startupIdentity.applyAuthoritativeActiveAndReconcile(
                newActiveId = id,
                prepareSelection = {
                    val pending = app.ble.assembly.pendingSerialAlias()
                    if (pending != null && (id == pending.old || id == pending.new)) return@applyAuthoritativeActiveAndReconcile false
                    selection = prepareSourceSelection(id)
                    true
                },
                resolveMetadata = { selection.whoop to selection.pin },
                reconcile = { promoteAndReconcile(selection, writeRegistry, promotePinned) },
                afterPublication = { app.ble.finishVerifiedAlias(id) },
            )
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            Log.w("NoopApplication", "Could not save the source selection", e)
            false
        } catch (e: IllegalStateException) {
            if (!app.writerAdmission.generationFailure.value) throw e
            Log.w("NoopApplication", "Source selection needs a restart", e)
            false
        } catch (e: android.database.SQLException) {
            Log.w("NoopApplication", "Registry selection failed", e)
            false
        } catch (e: com.noop.core.StoreFailure) {
            Log.w("NoopApplication", "Registry selection failed", e)
            false
        }
    }

    internal suspend fun retireDevice(id: String, mutate: suspend () -> Unit) = withContext(Dispatchers.IO) {
        startupIdentity.withPinMutation {
            withContext(kotlinx.coroutines.NonCancellable) {
                val chosen = app.deviceRegistry.activeDeviceId()
                val active = chosen == id || app.sourceCoordinator.activeDeviceId.value == id
                val rows = app.deviceRegistry.all()
                val row = rows.firstOrNull { it.id == id }
                val whoop = row?.let(SourceIdentity::isWhoop) == true
                var wasOnLink = false
                // The strap on the link was another one than the chosen one. That one is looked for again, where its address is known:
                // without one, the first WHOOP that is near would be taken for it, and that is the one that just went.
                suspend fun lookForChosen() {
                    if (wasOnLink && !active && !rows.firstOrNull { it.id == chosen }?.peripheralId.isNullOrBlank()) {
                        app.sourceCoordinator.retargetActiveWhoop()
                    }
                }
                if (active) {
                    check(startupIdentity.publishUnderAdmission {
                        app.writerAdmission.advanceGeneration()
                        if (!app.sourceCoordinator.reconcileActiveDevice(null)) return@publishUnderAdmission false
                        // Retain the logical history fallback without selecting it as a live WHOOP.
                        startupIdentity.recordAuthoritativeActive(WhoopBleClient.DEFAULT_DEVICE_ID, isWhoop = false) != null
                    }) { "Could not stop the active source" }
                }
                try {
                    app.sourceCoordinator.awaitStoppedWrites(id)
                    if (whoop) wasOnLink = app.ble.assembly.letGoOf(id, row?.peripheralId)
                    mutate()
                } catch (e: Exception) {
                    lookForChosen()
                    if (active && row?.status == DeviceStatus.active.name) {
                        startupIdentity.publishUnderAdmission {
                            app.writerAdmission.advanceGeneration()
                            if (!app.sourceCoordinator.reconcileActiveDevice(id)) return@publishUnderAdmission false
                            startupIdentity.recordAuthoritativeActive(id, whoop, row.peripheralId)
                            com.noop.core.CoreShadowHost.followDevices(app, id)
                            true
                        }
                    }
                    throw e
                }
                if (active && whoop) {
                    app.ble.releaseStrap()
                    app.companion.disable()
                }
                com.noop.core.CoreShadowHost.followDevices(app, null)
                lookForChosen()
            }
        }
    }

    // Expose prepareSourceSelection / promoteAndReconcile / reconcilingSelection cleanly via NoopApplication delegates
    internal fun currentReconcilingSelection(): SourceSelection? = reconcilingSelection.get()

    internal fun warmStartupDeviceCacheAsyncImpl() = warmStartupDeviceCacheAsync()

    internal suspend fun onActiveDeviceAdoptedImpl(
        newId: String,
        expectedFromId: String?,
        originPeripheralAddress: String? = null,
        recoveryOnly: Boolean = false,
    ): Boolean {
        if (newId.isEmpty() || expectedFromId.isNullOrBlank()) return false
        return withContext(Dispatchers.IO) {
            runCatchingCancellable {
                startupIdentity.adoptWhoopSerialAndReconcile(
                    newId = newId,
                    registry = app.deviceRegistry,
                    expectedFromId = expectedFromId,
                    originPeripheralAddress = originPeripheralAddress,
                    client = app.ble.assembly,
                    recoveryOnly = recoveryOnly,
                    reconcileIfCurrent = { targetId, current ->
                        app.sourceCoordinator.reconcileActiveDeviceIfCurrent(targetId, current)
                    },
                )
            }.getOrElse {
                Log.w("NoopApplication", "Serial handoff could not be verified (${it.javaClass.simpleName})")
                false
            }
        }
    }

    internal suspend fun adoptActiveDeviceFromRegistryImpl() {
        withContext(Dispatchers.IO) {
            startupIdentity.applyAdoptedTransitionAndReconcile(
                adoptOrResolve = {
                    val allRows = runCatchingCancellable { app.deviceRegistry.all() }.getOrNull()
                    val active = ActiveDeviceResolution.resolve(
                        registrySays = runCatchingCancellable { app.deviceRegistry.activeDeviceId() }.getOrNull(),
                        inUse = app.activeDeviceId,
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
                    val ok = app.sourceCoordinator.reconcileActiveDeviceIfCurrent(targetId, isCurrent)
                    if (isCurrent()) {
                        runCatchingCancellable { com.noop.core.CoreShadowHost.followDevices(app, targetId) }
                    }
                    ok
                },
            )
        }
    }

    internal fun buildDeviceRegistry(): DeviceRegistry =
        WhoopDatabase.get(app).let { db ->
            DeviceRegistry(
                db = db,
                lanes = com.noop.core.CoreInputLanes(app, db),
                bindPin = { id, peripheralId ->
                    startupIdentity.withPinMutation<Unit> {
                        if (peripheralId != null &&
                            startupIdentity.publishedWhoopAddress.equals(peripheralId, ignoreCase = true)
                        ) {
                            StorePort.bindActivePinIfEmpty(BindActivePinIfEmptyRequest(
                                id = DeviceId(id), pin = PeripheralId(peripheralId),
                            )).requireStore()
                        }
                    }
                },
            )
        }

    companion object {
        private fun startupCachePrefs(context: Context) =
            runCatching { context.getSharedPreferences(STARTUP_CACHE_PREFS, Context.MODE_PRIVATE) }.getOrNull()

        internal fun prefsIdentityStorage(context: Context): StartupIdentityStorage = object : StartupIdentityStorage {
            override fun read(): StartupDeviceIdentitySnapshot? {
                val prefs = startupCachePrefs(context) ?: return null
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
                checkNotNull(startupCachePrefs(context)).edit().apply {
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
                    check(commit()) { "Startup identity was not saved" }
                }
            }
        }

        private const val STARTUP_CACHE_PREFS = "noop_startup_cache"
        private const val KEY_CACHED_ACTIVE_DEVICE_ID = "active_device_id"
        private const val KEY_CACHED_WHOOP_STARTUP_ID = "whoop_startup_id"
        private const val KEY_CACHED_SOURCE_ACTIVE_ID = "source_active_id"
        private const val KEY_CACHED_IDENTITY_GENERATION = "identity_generation"
        private const val KEY_CACHED_ACTIVE_IS_WHOOP = "active_is_whoop"
        private const val KEY_CACHED_ACTIVE_PERIPHERAL_ID = "active_peripheral_id"
    }
}
