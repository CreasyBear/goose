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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.nanoseconds

data class ProcessSampleDose(
    val id: String,
    val compoundId: String,
    val label: String,
    val amountMg: Double,
    val takenAtEpochSec: Long,
    val doseAmount: Double = amountMg,
    val doseUnitWire: String = "mg",
    val routeWire: String = "oral",
    val formulationWire: String = "immediate_release",
    val fedStateWire: String = "auto",
    val halfLifeHours: Double? = null,
    val overrideHalfLifeHours: Double? = null,
    val doseUnknown: Boolean = false,
    val note: String = "",
    val scheduleId: String? = null,
    val scheduleSlotKey: String? = null,
)

/** Process-wide ephemeral Sample food record owned atomically by [ProcessWriterAdmission]. */
data class ProcessSampleFood(
    val id: String,
    val name: String,
    val grams: Double,
    val kcal: Double,
    val proteinG: Double,
    val carbsG: Double,
    val fatG: Double,
    val loggedAtEpochSec: Long,
    val mealSlot: String? = null,
)

/** Process-wide ephemeral Sample session state coupled atomically to [ProcessWriterAdmission]. */
data class ProcessSampleSession(
    val active: Boolean = false,
    val sessionGeneration: Long = 0L,
    val selectedDate: java.time.LocalDate = com.noop.domain.GooseSessionClocks.current().capture().logicalDay,
    val themeVariant: String = DEFAULT_THEME,
    val loggedDoses: List<ProcessSampleDose> = emptyList(),
    val removedDoseIds: Set<String> = emptySet(),
    val loggedFoods: List<ProcessSampleFood> = emptyList(),
    val removedFoodIds: Set<String> = emptySet(),
    val dismissedScheduleSlots: Set<String> = emptySet(),
    val twinStateJson: Map<String, String> = emptyMap(),
    val mutationRevision: Long = 0L,
    val resumeCount: Int = 0,
) {
    companion object {
        const val DEFAULT_THEME = "nordic_slate"
    }
}

/** The marker belongs to the install, never to the archive being imported. */
internal class WriterGenerationFile(directory: java.io.File) {
    private val file = android.util.AtomicFile(java.io.File(directory, "goose.writer-generation"))

    fun read(): Long {
        val saved = try {
            file.readFully().decodeToString().toLongOrNull()
        } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            null
        }
        if (saved != null && saved > 0 && saved < Long.MAX_VALUE) return saved
        // A wipe can leave old RemoteViews on the launcher. Never reuse their initial
        // generation. Stay within the exact integer range of JSON number consumers.
        val fresh = kotlin.random.Random.nextLong(2L, 1L shl 52)
        store(fresh)
        return fresh
    }

    fun store(value: Long) {
        val stream = file.startWrite()
        try {
            stream.write(value.toString().encodeToByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
        check(file.readFully().decodeToString() == value.toString())
    }
}

class ProcessWriterAdmission(
    private val startupBarrier: (suspend () -> Unit)? = null,
    private val isRecoveryQuarantined: () -> Boolean = { false },
    initialGeneration: Long = 1L,
    private val persistGeneration: (Long) -> Unit = {},
    private val onSampleModeChanged: ((Boolean) -> Unit)? = null,
) {
    enum class Kind {
        DAY0_HC_IMPORT,
        NORMAL_IMPORT,
        RESTORE,
        SCORING,
        LIVE_MUTATION,
        /** What the strap sends live. It is the user's recording and goes on while a page shows the sample person. */
        STRAP_READING,
    }

    private fun refusedBySample(kind: Kind) = _sessionMode.value == SessionMode.EPHEMERAL_SAMPLE && kind != Kind.STRAP_READING

    enum class SessionMode {
        LIVE,
        EPHEMERAL_SAMPLE,
    }

    /** Explicit capability token proving the caller already owns this admission lock at [generation]. */
    class Lease internal constructor(
        internal val admission: ProcessWriterAdmission,
        val kind: Kind,
        val generation: Long,
    )

    private class ActiveAdmissionLease(
        val lease: Lease,
    ) : CoroutineContext.Element {
        override val key: CoroutineContext.Key<ActiveAdmissionLease> = Key
        companion object Key : CoroutineContext.Key<ActiveAdmissionLease>
    }

    sealed interface AdmissionResult<out T> {
        data class Executed<T>(val value: T, val generation: Long) : AdmissionResult<T>
        data class RejectedSampleMode(val kind: Kind, val generation: Long) : AdmissionResult<Nothing>
        data class RejectedStaleGeneration(
            val kind: Kind,
            val expectedGeneration: Long,
            val actualGeneration: Long,
        ) : AdmissionResult<Nothing>
        data class RejectedNestedReentry(
            val outerKind: Kind,
            val requestedKind: Kind,
            val generation: Long,
        ) : AdmissionResult<Nothing>
    }

    /** Authenticated token granting exclusive `SCOPED_RESTORE_EXCLUSIVE` admission under closed barrier/latch. */
    data class ScopedRestoreToken(
        val token: String,
        val operationId: String,
        val expectedGeneration: Long,
        val nextGeneration: Long,
    )

    private val admissionMutex = Mutex()
    private val generationCounter = AtomicLong(initialGeneration.also { require(it > 0) })
    private val _generationFailure = MutableStateFlow(initialGeneration == Long.MAX_VALUE)
    internal val generationFailure = _generationFailure.asStateFlow()
    private val journalRevisionCounter = AtomicLong(0L)
    private val foodRevisionCounter = AtomicLong(0L)
    private val activeScopedRestore = java.util.concurrent.atomic.AtomicReference<ScopedRestoreToken?>(null)
    private val startupBarrierReleased = java.util.concurrent.atomic.AtomicBoolean(true)
    private val sampleStateLock = Any()
    private val sampleEntryCounter = AtomicLong(0L)
    private val _sessionMode = MutableStateFlow(SessionMode.LIVE)
    val sessionMode: StateFlow<SessionMode> = _sessionMode.asStateFlow()

    private val _sampleSession = MutableStateFlow(ProcessSampleSession())
    val sampleSession: StateFlow<ProcessSampleSession> = _sampleSession.asStateFlow()

    private val _activeWriter = MutableStateFlow<Kind?>(null)
    val activeWriter: StateFlow<Kind?> = _activeWriter.asStateFlow()

    @Volatile
    private var currentHeldLease: Lease? = null
    private val blockingThreadLease = ThreadLocal<Lease?>()

    val isSampleMode: Boolean get() = _sessionMode.value == SessionMode.EPHEMERAL_SAMPLE
    val isQuarantined: Boolean get() = currentGeneration() == Long.MAX_VALUE || isRecoveryQuarantined()
    /** True while ordinary callers are allowed past the startup barrier. */
    val isStartupBarrierOpen: Boolean get() = startupBarrierReleased.get()
    /** Lifecycle fence token: advances ONLY on live↔sample switch, restore, wipe, or cutover — STABLE across commits/undo. */
    fun currentGeneration(): Long = generationCounter.get()
    fun isGenerationCurrent(expected: Long): Boolean = generationCounter.get() == expected
    /** Monotonic SQLite mutation revision mirrored from Swift `PRAGMA application_id`. */
    fun currentJournalRevision(): Long = journalRevisionCounter.get()
    fun recordJournalRevision(revision: Long) {
        journalRevisionCounter.updateAndGet { prev -> if (revision > prev) revision else prev }
    }
    /** Monotonic food-store mutation counter used by mixed PhaseLock (`LAST_CAF`, `DINNER`) 4-tuple fences. */
    fun currentFoodRevision(): Long = foodRevisionCounter.get()
    fun noteFoodWriteCommitted(): Long = foodRevisionCounter.incrementAndGet()

    /** Advances [currentGeneration] ONLY for restore, wipe, source switch, or cutover (never ordinary commits/undo). */
    @Synchronized
    fun publishStoreGeneration(nextGeneration: Long): Long {
        // A scoped import may confirm the generation its outer RESTORE already reserved.
        if (currentHeldLease?.kind == Kind.RESTORE &&
            currentScopedRestoreToken()?.nextGeneration == nextGeneration) return currentGeneration()
        return advanceGeneration(nextGeneration)
    }

    /** Keep a stable restart token, while ordinary writer admission stays quarantined. */
    internal fun invalidateGeneration() {
        generationCounter.set(Long.MAX_VALUE)
        _generationFailure.value = true
    }

    @Synchronized
    internal fun advanceGeneration(minimum: Long = 0L): Long {
        val next = maxOf(minimum, Math.incrementExact(currentGeneration()))
        try {
            persistGeneration(next)
        } catch (failure: Throwable) {
            // A failed read-back can mean the new fence reached disk. Neither generation
            // can safely admit old offers until a fresh process hydrates the marker.
            invalidateGeneration()
            throw failure
        }
        generationCounter.set(next)
        return next
    }

    /** Marks the startup barrier closed while pre-recovery inspects pending cutover/restore markers. */
    fun closeStartupBarrier() {
        startupBarrierReleased.set(false)
    }

    /** Opens the startup barrier once pre-recovery has completed cleanly (or verified no pending work). */
    fun openStartupBarrier() {
        startupBarrierReleased.set(true)
    }

    /**
     * Begins an exclusive `SCOPED_RESTORE_EXCLUSIVE` operation returning an authenticated [ScopedRestoreToken].
     * Refuses if another scoped restore is already active.
     */
    fun beginScopedRestore(operationId: String, expectedGeneration: Long = currentGeneration()): ScopedRestoreToken {
        require(operationId.isNotBlank()) { "operationId must not be blank" }
        val token = ScopedRestoreToken(
            token = java.util.UUID.randomUUID().toString(),
            operationId = operationId,
            expectedGeneration = expectedGeneration,
            nextGeneration = expectedGeneration + 1L,
        )
        check(activeScopedRestore.compareAndSet(null, token)) {
            "A scoped restore operation is already active."
        }
        return token
    }

    fun endScopedRestore(token: ScopedRestoreToken) {
        activeScopedRestore.compareAndSet(token, null)
    }

    fun verifyScopedRestoreToken(token: String, operationId: String): Boolean {
        val current = activeScopedRestore.get() ?: return false
        return current.token == token && current.operationId == operationId
    }

    fun currentScopedRestoreToken(): ScopedRestoreToken? = activeScopedRestore.get()

    /**
     * Bridges an already-held [Lease] across synchronous blocking code (e.g. `BackupSync` ->
     * `DataBackup.exportTo` -> `CoreBackup.export`) on the current thread so nested compatible
     * writes reuse the outer lease without deadlocking [admissionMutex].
     */
    internal fun <T> withBlockingLease(lease: Lease, block: () -> T): T {
        val previous = blockingThreadLease.get()
        blockingThreadLease.set(lease)
        return try {
            block()
        } finally {
            if (previous == null) blockingThreadLease.remove() else blockingThreadLease.set(previous)
        }
    }

    internal fun currentThreadLeaseOrNull(): Lease? =
        blockingThreadLease.get()?.takeIf { it.admission === this && it === currentHeldLease }

    internal fun hasActiveAdmissionLease(context: CoroutineContext): Boolean =
        context[ActiveAdmissionLease]?.lease?.admission === this || currentThreadLeaseOrNull() != null

    /**
     * Admits and executes [block] under the process-wide writer mutex only when in [SessionMode.LIVE]
     * and [expectedGeneration] (if supplied) still matches [currentGeneration].
     *
     * Rejects unleased nested re-entry immediately without blocking (preventing mutex self-deadlock).
     * When [kind] is [Kind.RESTORE], monotonically bumps [currentGeneration] under the lock so any
     * queued writer carrying a pre-restore generation is invalidated.
     *
     * Lock order: start-up barrier, then writer admission, then the journal write lock, then the store latch. A body
     * that holds writer admission or the journal write lock may suspend only on the next lock in that order or on a
     * dispatch to an IO thread. It never waits on a deferred, a flow's first value or a channel.
     * (Whatever such a body would wait for is awaited before admission instead: see `admitScoringPass`.)
     * `BackupSync.syncLock` (a blocking lock) sits between writer admission and the journal write lock: every holder
     * takes writer admission before it, or runs where no admission exists.
     * Leaf locks under this order, taken inside admission: `DoseDueSlots.lock` and
     * `FoodEditRecovery.writes`. No holder of one waits for writer admission or the journal write lock (their bodies make
     * blocking store and core calls, Health Connect calls and Glance updates only), so none can close a cycle.
     */
    suspend fun <T> admit(
        kind: Kind,
        expectedGeneration: Long? = null,
        lease: Lease? = null,
        block: suspend () -> T,
    ): AdmissionResult<T> = admitWithLease(kind, expectedGeneration, lease) { block() }

    private fun isLeaseCompatible(outerKind: Kind, requestedKind: Kind): Boolean {
        // 2D + #10a: RESTORE is a top-level generation-bumping boundary; only an ALREADY-HELD
        // RESTORE lease (handed explicitly from BackupSync.restoreFrom -> CoreBackup.restore)
        // may delegate into a nested RESTORE body without escalating from a lower writer kind.
        if (requestedKind == Kind.RESTORE) return outerKind == Kind.RESTORE
        return when (outerKind) {
            requestedKind -> true
            Kind.SCORING -> requestedKind == Kind.LIVE_MUTATION
            Kind.RESTORE -> true
            else -> false
        }
    }

    /** Lease-passing variant for helpers that explicitly delegate compatible nested work inside an active lease. */
    suspend fun <T> admitWithLease(
        kind: Kind,
        expectedGeneration: Long? = null,
        lease: Lease? = null,
        block: suspend (Lease) -> T,
    ): AdmissionResult<T> {
        admitNestedOrNull(kind, expectedGeneration, lease, block)?.let { return it }
        if (!passStartupBarrier()) return barrierRejection(kind, expectedGeneration)
        return admissionMutex.withLock { runAdmitted(kind, expectedGeneration, block) }
    }

    /**
     * [admitWithLease] whose acquisition is bounded: the start-up barrier and [admissionMutex] together must be passed
     * within [boundNanos], or this answers `null` and [block] never runs. Only the acquisition is bounded, never the
     * body. A nested call under a held [lease] acquires nothing, so it is never refused for time. A failed barrier is
     * refused as [admitWithLease] refuses it.
     *
     * The lock is taken inside [withTimeoutOrNull] and released outside it, only when this call holds it: the timeout
     * may fire after [Mutex.lock] returned, so whether the lock is held is read from the `locked` flag, never from the
     * timeout's answer. [Mutex.lock] keeps no lock when its wait is cancelled (its prompt-cancellation guarantee).
     */
    suspend fun <T> admitWithin(
        kind: Kind,
        lease: Lease?,
        boundNanos: Long,
        expectedGeneration: Long? = null,
        block: suspend (Lease) -> T,
    ): AdmissionResult<T>? {
        admitNestedOrNull(kind, expectedGeneration, lease, block)?.let { return it }
        if (boundNanos <= 0L) return null
        var barrierPassed = true
        var locked = false
        try {
            withTimeoutOrNull(boundNanos.nanoseconds) {
                if (!passStartupBarrier()) {
                    barrierPassed = false
                    return@withTimeoutOrNull
                }
                admissionMutex.lock()
                locked = true
            }
            if (!locked) return if (barrierPassed) null else barrierRejection(kind, expectedGeneration)
            return runAdmitted(kind, expectedGeneration, block)
        } finally {
            if (locked) admissionMutex.unlock()
        }
    }

    /** The answer to a call made inside an admission this one already holds; `null` when the call must acquire. */
    private suspend fun <T> admitNestedOrNull(
        kind: Kind,
        expectedGeneration: Long?,
        lease: Lease?,
        block: suspend (Lease) -> T,
    ): AdmissionResult<T>? {
        val held = currentHeldLease
        if (lease != null && lease.admission === this && lease === held && isLeaseCompatible(lease.kind, kind)) {
            val currentGen = generationCounter.get()
            if (refusedBySample(kind)) {
                return AdmissionResult.RejectedSampleMode(kind, currentGen)
            }
            if (isQuarantined) {
                return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration ?: currentGen, -1L)
            }
            if (expectedGeneration != null && currentGen != expectedGeneration) {
                return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration, currentGen)
            }
            return AdmissionResult.Executed(block(lease), currentGen)
        }
        val currentActive = coroutineContext[ActiveAdmissionLease]
        if (currentActive != null && currentActive.lease.admission === this) {
            if (lease == null || lease !== currentActive.lease || !isLeaseCompatible(currentActive.lease.kind, kind)) {
                return AdmissionResult.RejectedNestedReentry(
                    outerKind = currentActive.lease.kind,
                    requestedKind = kind,
                    generation = currentActive.lease.generation,
                )
            }
            val currentGen = generationCounter.get()
            if (refusedBySample(kind)) {
                return AdmissionResult.RejectedSampleMode(kind, currentGen)
            }
            if (isQuarantined) {
                return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration ?: currentGen, -1L)
            }
            if (expectedGeneration != null && currentGen != expectedGeneration) {
                return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration, currentGen)
            }
            return AdmissionResult.Executed(block(lease), currentGen)
        }
        return null
    }

    /** False when the start-up barrier failed; a cancellation (a timeout included) is rethrown. */
    private suspend fun passStartupBarrier(): Boolean {
        val barrier = startupBarrier ?: return true
        return com.noop.core.runCatchingCancellable { barrier.invoke() }.isSuccess
    }

    private fun barrierRejection(kind: Kind, expectedGeneration: Long?): AdmissionResult<Nothing> {
        val gen = generationCounter.get()
        return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration ?: gen, -1L)
    }

    /** The admitted body; the caller holds [admissionMutex] for the whole call. */
    private suspend fun <T> runAdmitted(
        kind: Kind,
        expectedGeneration: Long?,
        block: suspend (Lease) -> T,
    ): AdmissionResult<T> {
        val gen = generationCounter.get()
        if (refusedBySample(kind)) {
            return AdmissionResult.RejectedSampleMode(kind, gen)
        }
        if (isQuarantined) {
            return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration ?: gen, -1L)
        }
        if (expectedGeneration != null && gen != expectedGeneration) {
            return AdmissionResult.RejectedStaleGeneration(kind, expectedGeneration, gen)
        }
        val activeGen = if (kind == Kind.RESTORE) advanceGeneration() else gen
        val activeLease = Lease(this, kind, activeGen)
        currentHeldLease = activeLease
        _activeWriter.value = kind
        try {
            val value = withContext(ActiveAdmissionLease(activeLease)) {
                block(activeLease)
            }
            return AdmissionResult.Executed(value, activeGen)
        } finally {
            currentHeldLease = null
            _activeWriter.value = null
        }
    }

    /**
     * Drains any in-flight live writer, bumps session generation, and enters ephemeral Sample mode
     * while atomically publishing a fresh process-wide [ProcessSampleSession] under [NonCancellable].
     * Immediately refuses nested calls from inside an active writer lease before touching [admissionMutex] (`2D`).
     */
    suspend fun enterSampleMode(initialDate: java.time.LocalDate = com.noop.domain.GooseSessionClocks.current().capture().logicalDay): Long {
        val active = coroutineContext[ActiveAdmissionLease]
        if (active != null && active.lease.admission === this) {
            throw IllegalStateException("Cannot enter Sample mode while holding active ${active.lease.kind} writer lease")
        }
        startupBarrier?.invoke()
        val gen = admissionMutex.withLock {
            withContext(kotlinx.coroutines.NonCancellable) {
                synchronized(sampleStateLock) {
                    val next = advanceGeneration()
                    sampleEntryCounter.set(0L)
                    _sampleSession.value = ProcessSampleSession(
                        active = true,
                        sessionGeneration = next,
                        selectedDate = initialDate,
                        themeVariant = ProcessSampleSession.DEFAULT_THEME,
                        loggedDoses = emptyList(),
                        resumeCount = 0,
                    )
                    _sessionMode.value = SessionMode.EPHEMERAL_SAMPLE
                    next
                }
            }
        }
        onSampleModeChanged?.invoke(true)
        return gen
    }

    /**
     * Bumps session generation, clears the process-wide [ProcessSampleSession], and returns to
     * [SessionMode.LIVE] atomically under [NonCancellable].
     * Immediately refuses nested calls from inside an active writer lease before touching [admissionMutex] (`2D`).
     */
    suspend fun exitSampleMode(): Long {
        val active = coroutineContext[ActiveAdmissionLease]
        if (active != null && active.lease.admission === this) {
            throw IllegalStateException("Cannot exit Sample mode while holding active ${active.lease.kind} writer lease")
        }
        startupBarrier?.invoke()
        val gen = admissionMutex.withLock {
            withContext(kotlinx.coroutines.NonCancellable) {
                synchronized(sampleStateLock) {
                    val wasActive = _sessionMode.value == SessionMode.EPHEMERAL_SAMPLE || _sampleSession.value.active
                    val next = if (wasActive) advanceGeneration() else currentGeneration()
                    sampleEntryCounter.set(0L)
                    _sampleSession.value = ProcessSampleSession(active = false, sessionGeneration = 0L)
                    _sessionMode.value = SessionMode.LIVE
                    next
                }
            }
        }
        onSampleModeChanged?.invoke(false)
        return gen
    }

    internal data class IntakeSession(val generation: Long, val sample: Boolean)

    internal fun intakeSession(): IntakeSession = synchronized(sampleStateLock) {
        IntakeSession(currentGeneration(), isSampleMode)
    }

    internal enum class SampleUndo { Removed, AlreadyUndone, Changed }

    /** IDs restart on every sample visit. Keep the owning generation and exact rows in the receipt. */
    internal inner class SampleIntake(
        private val generation: Long,
        private val doses: List<ProcessSampleDose>,
        private val foods: List<ProcessSampleFood>,
    ) {
        val doseIds = doses.map { it.id }
        val foodIds = foods.map { it.id }
        private var undone = false

        fun undo(): SampleUndo = synchronized(sampleStateLock) {
            if (undone) return SampleUndo.AlreadyUndone
            val session = _sampleSession.value
            if (!isGenerationCurrent(generation) || !session.active || session.sessionGeneration != generation ||
                !session.loggedDoses.containsAll(doses) || !session.loggedFoods.containsAll(foods)
            ) return SampleUndo.Changed
            undone = true
            _sampleSession.value = session.copy(
                loggedDoses = session.loggedDoses - doses.toSet(),
                loggedFoods = session.loggedFoods - foods.toSet(),
                mutationRevision = session.mutationRevision + 1,
            )
            SampleUndo.Removed
        }
    }

    /** Validate the complete tray before assigning IDs or publishing either kind of entry. */
    internal fun appendSampleIntake(
        expectedGeneration: Long, doses: List<ProcessSampleDose>, foods: List<ProcessSampleFood>,
    ): SampleIntake? = synchronized(sampleStateLock) {
        val session = _sampleSession.value
        if (!isGenerationCurrent(expectedGeneration) || !isSampleMode ||
            !session.active || session.sessionGeneration != expectedGeneration
        ) return null
        if (doses.isEmpty() && foods.isEmpty()) return null
        if (doses.any { !it.doseAmount.isFinite() || !it.amountMg.isFinite() || (!it.doseUnknown && it.doseAmount <= 0) }) return null
        if (foods.any { row ->
                listOf(row.grams, row.kcal, row.proteinG, row.carbsG, row.fatG).any { !it.isFinite() || it < 0 }
            }) return null
        val loggedDoses = doses.map { it.copy(id = "sample-${sampleEntryCounter.incrementAndGet()}") }
        val loggedFoods = foods.map { it.copy(id = "sample-food-${sampleEntryCounter.incrementAndGet()}") }
        _sampleSession.value = session.copy(
            loggedDoses = session.loggedDoses + loggedDoses,
            loggedFoods = session.loggedFoods + loggedFoods,
            mutationRevision = session.mutationRevision + 1,
        )
        SampleIntake(expectedGeneration, loggedDoses, loggedFoods)
    }

    /** Pure in-memory Sample dose log coupled atomically to [sessionMode]. */
    internal fun logSampleDose(
        compoundId: String,
        label: String,
        amountMg: Double,
        takenAtEpochSec: Long,
        doseAmount: Double = amountMg,
        doseUnitWire: String = "mg",
        routeWire: String = "oral",
        formulationWire: String = "immediate_release",
        fedStateWire: String = "auto",
        halfLifeHours: Double? = null,
        overrideHalfLifeHours: Double? = null,
        doseUnknown: Boolean = false,
        note: String = "",
        scheduleId: String? = null,
        scheduleSlotKey: String? = null,
    ): ProcessSampleDose? = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return null
        val entry = ProcessSampleDose(
            id = "sample-${sampleEntryCounter.incrementAndGet()}",
            compoundId = compoundId,
            label = label,
            amountMg = amountMg,
            takenAtEpochSec = takenAtEpochSec,
            doseAmount = doseAmount,
            doseUnitWire = doseUnitWire,
            routeWire = routeWire,
            formulationWire = formulationWire,
            fedStateWire = fedStateWire,
            halfLifeHours = halfLifeHours,
            overrideHalfLifeHours = overrideHalfLifeHours,
            doseUnknown = doseUnknown,
            note = note,
            scheduleId = scheduleId,
            scheduleSlotKey = scheduleSlotKey,
        )
        _sampleSession.value = _sampleSession.value.let { session ->
            session.copy(
                loggedDoses = session.loggedDoses + entry,
                mutationRevision = session.mutationRevision + 1L,
            )
        }
        entry
    }

    /** Pure in-memory upsert/edit of a Sample dose (seeded or session-logged). */
    internal fun upsertSampleDose(dose: ProcessSampleDose): ProcessSampleDose? = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || dose.id.isBlank()) return null
        val session = _sampleSession.value
        val existingIdx = session.loggedDoses.indexOfFirst { it.id == dose.id }
        val nextLogged = if (existingIdx >= 0) {
            session.loggedDoses.toMutableList().apply { set(existingIdx, dose) }
        } else {
            session.loggedDoses + dose
        }
        val nextRemoved = if (existingIdx >= 0) session.removedDoseIds else session.removedDoseIds + dose.id
        _sampleSession.value = session.copy(
            loggedDoses = nextLogged,
            removedDoseIds = nextRemoved,
            mutationRevision = session.mutationRevision + 1L,
        )
        dose
    }

    /** Pure in-memory undo of the most recent Sample dose. */
    internal fun undoLastSampleDose(): ProcessSampleDose? = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return null
        val current = _sampleSession.value.loggedDoses
        if (current.isEmpty()) return null
        val removed = current.last()
        _sampleSession.value = _sampleSession.value.let { session ->
            session.copy(
                loggedDoses = current.dropLast(1),
                mutationRevision = session.mutationRevision + 1L,
            )
        }
        removed
    }

    /** Pure in-memory removal of a seeded Sample dose ID (`GooseDemoLedger.removedDoseIds` parity). */
    internal fun removeSampleDose(doseId: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || doseId.isBlank()) return false
        val session = _sampleSession.value
        val nextLogged = session.loggedDoses.filterNot { it.id == doseId }
        val nextRemoved = if (nextLogged.size == session.loggedDoses.size) session.removedDoseIds + doseId else session.removedDoseIds
        _sampleSession.value = session.copy(
            loggedDoses = nextLogged,
            removedDoseIds = nextRemoved,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    /** Pure in-memory restore of removed/undone Sample doses. */
    internal fun restoreSampleDoses(
        doses: List<ProcessSampleDose> = emptyList(),
        unremoveIds: Set<String> = emptySet(),
    ): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return false
        val session = _sampleSession.value
        val existingIds = session.loggedDoses.mapTo(HashSet()) { it.id }
        val toAdd = doses.filter { it.id !in existingIds }
        _sampleSession.value = session.copy(
            loggedDoses = session.loggedDoses + toAdd,
            removedDoseIds = session.removedDoseIds - unremoveIds,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    /** Pure in-memory Sample food log coupled atomically to [sessionMode]. */
    internal fun logSampleFood(
        name: String,
        grams: Double,
        kcal: Double,
        proteinG: Double,
        carbsG: Double,
        fatG: Double,
        loggedAtEpochSec: Long,
        mealSlot: String? = null,
    ): ProcessSampleFood? = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return null
        val entry = ProcessSampleFood(
            id = "sample-food-${sampleEntryCounter.incrementAndGet()}",
            name = name,
            grams = grams,
            kcal = kcal,
            proteinG = proteinG,
            carbsG = carbsG,
            fatG = fatG,
            loggedAtEpochSec = loggedAtEpochSec,
            mealSlot = mealSlot,
        )
        _sampleSession.value = _sampleSession.value.let { session ->
            session.copy(
                loggedFoods = session.loggedFoods + entry,
                mutationRevision = session.mutationRevision + 1L,
            )
        }
        entry
    }

    /** Pure in-memory removal of a Sample food ID (either session-logged or seeded fixture entry). */
    internal fun removeSampleFood(foodId: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || foodId.isBlank()) return false
        val session = _sampleSession.value
        val nextLogged = session.loggedFoods.filterNot { it.id == foodId }
        val nextRemoved = if (nextLogged.size == session.loggedFoods.size) session.removedFoodIds + foodId else session.removedFoodIds
        _sampleSession.value = session.copy(
            loggedFoods = nextLogged,
            removedFoodIds = nextRemoved,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    /** Pure in-memory restore of removed/undone Sample food entries. */
    internal fun restoreSampleFoods(
        foods: List<ProcessSampleFood> = emptyList(),
        unremoveIds: Set<String> = emptySet(),
    ): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return false
        val session = _sampleSession.value
        val existingIds = session.loggedFoods.mapTo(HashSet()) { it.id }
        val toAdd = foods.filter { it.id !in existingIds }
        _sampleSession.value = session.copy(
            loggedFoods = session.loggedFoods + toAdd,
            removedFoodIds = session.removedFoodIds - unremoveIds,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    /** Pure in-memory skip/unskip of Sample schedule slots (`P1-R2-2`). */
    internal fun dismissSampleScheduleSlot(slotKey: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || slotKey.isBlank()) return false
        val session = _sampleSession.value
        _sampleSession.value = session.copy(
            dismissedScheduleSlots = session.dismissedScheduleSlots + slotKey,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    internal fun restoreSampleScheduleSlot(slotKey: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || slotKey.isBlank()) return false
        val session = _sampleSession.value
        _sampleSession.value = session.copy(
            dismissedScheduleSlots = session.dismissedScheduleSlots - slotKey,
            mutationRevision = session.mutationRevision + 1L,
        )
        true
    }

    /** Pure in-memory Sample twin/pond state storage (`LIVE-P0-POND-SQLITE`). */
    internal fun readSampleTwinStateJson(key: String): String? = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return null
        _sampleSession.value.twinStateJson[key]
    }

    internal fun writeSampleTwinStateJson(key: String, payloadJson: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || key.isBlank()) return false
        val session = _sampleSession.value
        _sampleSession.value = session.copy(
            twinStateJson = session.twinStateJson + (key to payloadJson),
        )
        true
    }

    /** Pure in-memory Sample theme toggle. */
    internal fun setSampleThemeVariant(variant: String): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active || variant.isBlank()) {
            return false
        }
        _sampleSession.value = _sampleSession.value.copy(themeVariant = variant)
        true
    }

    /** Pure in-memory Sample lifecycle resume tick. */
    internal fun recordSampleLifecycleResume(): Boolean = synchronized(sampleStateLock) {
        if (_sessionMode.value != SessionMode.EPHEMERAL_SAMPLE || !_sampleSession.value.active) return false
        _sampleSession.value = _sampleSession.value.copy(resumeCount = _sampleSession.value.resumeCount + 1)
        true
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
