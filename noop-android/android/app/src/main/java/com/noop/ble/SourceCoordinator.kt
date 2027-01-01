package com.noop.ble

import com.noop.core.StoreUnavailable
import com.noop.core.CoreLiveStore
import com.noop.core.runCatchingCancellable
import android.content.Context
import android.util.Log
import com.noop.data.DeviceRegistry
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.data.StreamBatch
import com.noop.data.WhoopRepository
import com.noop.protocol.StandardHrContact
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs exactly ONE device's live BLE at a time, driven by [DeviceRegistry]'s active device id.
 *
 * Faithful Kotlin twin of Strand/BLE/SourceCoordinator.swift.
 *
 * WHOOP-FIRST, ZERO REGRESSION
 * ----------------------------
 * This coordinator is a deliberate NO-OP whenever the active device is the WHOOP (id "my-whoop", any
 * `brand == "WHOOP"` row, OR an unknown id). That is the default state and EVERY state where no generic
 * strap is paired: WHOOP is active, the coordinator does nothing, and the existing WHOOP flow
 * ([WhoopBleClient.connect] via [AppViewModel.connect]) runs exactly as it does today. It only ever
 * *acts* when the active device is a NON-WHOOP generic HR strap:
 *
 *   • switching TO a generic strap → [stopWhoop] (WHOOP's existing disconnect), then start the isolated
 *     [StandardHrSource] for that strap's deviceId.
 *   • switching BACK to WHOOP     → stop the [StandardHrSource], then [startWhoop] (WHOOP's existing scan
 *     entry) — but only if we had actually been on a strap, so a plain launch with WHOOP active does NOT
 *     re-trigger a redundant WHOOP scan.
 *
 * It never imports or references [WhoopBleClient] internals: the WHOOP start/stop are injected closures
 * from the composition root, so the two BLE flows stay fully decoupled (mirrors [StandardHrSource]'s
 * isolation). Live HR from a strap is pushed through [liveSink]; the app wires that to the SAME live
 * state the UI observes (e.g. `ble::publishExternalLiveHr`).
 *
 * On Android the registry exposes the active id as a one-shot suspend read (not a published flow like
 * Swift's `@Published activeDeviceId`), so the app calls [onActiveDeviceChanged] after any registry
 * mutation that can change the active device (the Devices screen's setActive — the next task), and
 * [start] reconciles once against the current active id at launch (a no-op for a single-WHOOP install).
 */
class SourceCoordinator(
    /** Android [Context] for the strap source's own scanner/GATT. Non-null in production (set at the
     *  composition root); nullable ONLY so the registry-driven paths (e.g. identity adoption) are
     *  exercisable on the plain JVM without Android — required at the single strap-path use site. */
    private val context: Context?,
    private val registry: DeviceRegistry,
    /** The store the strap source persists into. Non-null in production; nullable for the same JVM-test
     *  reason as [context] — required at the single strap-path use site, untouched by the WHOOP/adoption
     *  paths. */
    private val repository: WhoopRepository?,
    /** Push a strap's live HR/R-R into whatever the UI observes (e.g. `ble::publishExternalLiveHr`). */
    private val liveSink: (hr: Int, rr: List<Int>, contact: StandardHrContact?) -> Unit,
    /** Re-trigger WHOOP's EXISTING scan/connect entry point (e.g. `AppViewModel.connect`). */
    private val startWhoop: () -> Unit,
    /** Pause WHOOP via its EXISTING teardown (e.g. `AppViewModel.disconnect` → `ble.disconnect`). */
    private val stopWhoop: () -> Unit,
    /** Publish the selected row's id and address together, including whether to re-point sample writes. */
    private val selectWhoopTarget: (String, String?, Boolean) -> Unit = { _, _, _ -> },
    /** Background scope for the suspend registry reads + persist. SupervisorJob keeps one failure from
     *  cancelling the others; IO keeps DB work off the main thread. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Diagnostic sink for the multi-WHOOP identity-adoption "different strap connected" notice — the
     *  Android analogue of Swift's `live.append(log:)`. Defaults to logcat; tests inject a capturing
     *  closure to assert the wording. Inert on the single-WHOOP path (the message only fires on a
     *  registered-but-mismatched strap). */
    private val log: (String) -> Unit = { Log.i("SourceCoordinator", it) },
    /** Diagnostic sink for the ISOLATED generic-HR source's connect lifecycle. Wired at the composition
     *  root to [WhoopBleClient.externalLog] so generic-HR lines land in the SAME in-app strap log the user
     *  exports (issue #421 — the Polar/Wahoo/Coospo/Garmin-HRM path was previously invisible). Passed into
     *  [StandardHrSource] as its `log`; kept SEPARATE from [log] above (which defaults to logcat and only
     *  carries the multi-WHOOP adoption notice). Default no-op keeps existing call sites compiling. */
    private val straplog: (String) -> Unit = {},
    /** Push a strap's battery percent into the live state (e.g. `ble::publishExternalBattery`), so a
     *  generic strap / FTMS machine surfaces its charge where the WHOOP strap battery does. Default no-op
     *  keeps existing call sites + JVM tests compiling unchanged. */
    /** The battery of a strap that is no WHOOP. Null: another device is active, and it has not said its level yet. */
    private val batterySink: (Int?) -> Unit = {},
    /** The link of the active device that is no WHOOP has ended (`ble::publishExternalLinkEnded`). */
    private val linkEndedSink: () -> Unit = {},
    /** Push the latest instantaneous speed/cadence/power from a connected standard fitness sensor
     *  (RSC/CSC/CPS), read ADDITIVELY alongside HR by [StandardHrSource], into the live state the in-workout
     *  UI observes (wired at the composition root to `ble::publishExternalSensorMetrics`). PURE ADDITIVE — it
     *  never touches HR/R-R/persistence/scoring, only the additive sensor readout. Forwarded only on the
     *  generic-HR strap path (a footpod / bike sensor / power meter rides StandardHrSource). Default no-op
     *  keeps existing call sites + JVM tests compiling unchanged. */
    private val sensorSink: (StandardHrSource.SensorMetrics) -> Unit = {},
    /** Initial registry id for process composition. Nullable keeps plain JVM harnesses honest until their
     * first successful reconcile; production injects its already-resolved startup id. */
    initialActiveDeviceId: String? = null,
    /** Capture / validate process startup-identity generation for launch-time [start] reconciliation (W6.2 N2). */
    private val captureIdentityGeneration: () -> Long = { 0L },
    private val isIdentityGenerationCurrent: (Long) -> Boolean = { true },
    /**
     * Authoritative serial-adoption transition seam. Production wires this to
     * [com.noop.NoopApplication]'s startup identity coordinator so the active-device check,
     * `adoptSerialIdentity`, `registry.setActive`, metadata read, persisted startup snapshot, and
     * live reconciliation execute atomically inside the shared `transitionMutex`.
     */
    private val onSerialIdentityAdopted: (suspend (
        performAdoption: suspend () -> AdoptedSerialIdentity?,
        reconcileIfCurrent: suspend (id: String, isCurrent: () -> Boolean) -> Boolean,
    ) -> Boolean)? = null,
    /**
     * Optional non-WHOOP source factory override for plain-JVM tests exercising real ring/strap
     * reconciliation without an Android [Context]. Null in production (delegates to [makeSource]).
     */
    private val sourceFactory: ((id: String, row: PairedDeviceRow?) -> LiveHrSource)? = null,
) {

    data class AdoptedSerialIdentity(
        val activeDeviceId: String,
        val isWhoop: Boolean?,
        val peripheralId: String?,
    )

    /** The single success-only active-id publication for UI and internal identity-adoption consumers. */
    private val _activeDeviceId = MutableStateFlow(initialActiveDeviceId)
    val activeDeviceId: StateFlow<String?> = _activeDeviceId.asStateFlow()

    /** Latest instantaneous speed/cadence/power from the active standard fitness sensor (RSC/CSC/CPS),
     *  read ADDITIVELY alongside HR by [StandardHrSource]. The in-workout UI observes this to surface the
     *  values beside heart rate. PURE ADDITIVE — fed only by the generic-HR strap path; reset to empty when
     *  no strap source is live, so a stale readout can't outlive the link. Never carries HR / scoring. */
    private val _sensorMetrics = MutableStateFlow(StandardHrSource.SensorMetrics())
    val sensorMetrics: StateFlow<StandardHrSource.SensorMetrics> = _sensorMetrics.asStateFlow()

    /** The single non-WHOOP source currently live — a generic HR strap, FTMS machine, or Huami band — held
     *  behind the [LiveHrSource] interface. null while WHOOP is active or nothing else is paired.
     *  Exactly one non-WHOOP source is ever live at a time, and the coordinator only ever connects /
     *  scans / stops it. Built by [makeSource]; each source owns its OWN scanner/GATT and never touches the
     *  WHOOP BLE client, so the WHOOP path cannot regress. */
    private var activeSource: LiveHrSource? = null
    private var activeWrites: CompletableJob? = null
    private val writeJobs = mutableMapOf<String, MutableSet<Job>>()
    /** Keeps what a source handed over until the store has it, also after the source was stopped. */
    private val readings = SourceReadings(
        insert = { batch ->
            CoreLiveStore.store(batch, context?.let { com.noop.NoopApplication.writerAdmissionOrNull(it) }).also { rows ->
                repository?.storedByCore(StreamBatch(), batch.deviceId, rows.new)
            }
        },
        log = straplog,
        waiting = context?.let { app ->
            com.noop.core.LiveWaiting(java.io.File(app.filesDir, "live-waiting-plain"), scope, straplog,
                heldFiles = { com.noop.testcentre.ImuSessionFileStore(app).heldFiles("live-waiting-plain") })
        },
    )

    internal suspend fun deletingReadings(ids: Set<String>, erasure: com.noop.core.LiveWaiting.Erasure, delete: suspend () -> Unit) =
        readings.deleting(ids, erasure, delete)

    /** Offers what an earlier start of the app left of a strap that is no WHOOP, until the core has all of it. */
    private suspend fun offerLeftReadings() {
        var again = LEFT_AGAIN_MS
        while (!readings.offerLeft { op, args -> storeLeft(op, args) }) {
            delay(again)
            again = (again * 2).coerceAtMost(LEFT_AGAIN_MAX_MS)
        }
    }

    private suspend fun storeLeft(op: String, args: org.json.JSONObject): Boolean = runCatchingCancellable {
        val rows = CoreLiveStore.storeLeft(op, args, context?.let { com.noop.NoopApplication.writerAdmissionOrNull(it) })
        repository?.storedByCore(StreamBatch(), args.getString("deviceId"), rows.new)
    }.onFailure { straplog("Readings of an earlier start: the store refused them, ${it.javaClass.simpleName}; they are offered again") }
        .isSuccess

    init { scope.launch { offerLeftReadings() } }

    /** The deviceId the active non-WHOOP source ([activeSource]) runs for. */
    private var activeStrapId: String? = null
    /** The WHOOP registry id we last pointed the connection at, so a WHOOP→WHOOP switch is detected and a
     *  repeat activation of the SAME WHOOP is a no-op. null until the first WHOOP activation. (MW-3) */
    private var activeWhoopId: String? = null
    /** True once we've transitioned onto a generic strap. While false (the default / WHOOP-active state)
     *  switching to WHOOP is a pure no-op — we never issue a redundant WHOOP (re)scan. */
    private var onStrap = false
    /** The last active id we reconciled, so a repeated [onActiveDeviceChanged] for the same id is a no-op
     *  (mirrors Swift's `removeDuplicates()` on the published active id). */
    private var lastSeenId: String? = null
    private var idle = false
    /** The address of the strap the WHOOP link is CURRENTLY connected to, learned from
     *  [connectedPeripheralChanged]. Lets a WHOOP→WHOOP make-active adopt IN PLACE when the newly-activated
     *  row is the same physical strap (#74 keep): a stop/start churn there would drop the live link and
     *  reconnect through the scan path. Cleared on disconnect (null address). */
    private var connectedWhoopAddress: String? = null

    /** The strap whose connect bookkeeping found no store: adopted after the next reconcile that succeeds. */
    @Volatile private var missedAdoption: String? = null

    /** Serializes [reconcile] so two device switches — or [start] racing [onActiveDeviceChanged] — can't
     *  interleave on the multi-threaded [scope] (Dispatchers.IO is a pool) and leak a half-torn-down live
     *  source. The Swift twin gets this free from `@MainActor`; on Android we serialize the state machine
     *  explicitly. The persist launches stay OUTSIDE this lock (they touch no coordinator state). (ryanbr, #1031) */
    private val reconcileLock = Mutex()

    /**
     * Reconcile against the registry at launch. No active row means no live source.
     *
     * A read that fails (the core's store did not open) is logged and the launch reconcile is skipped: [scope]
     * has no handler, so a throw here would end the process at every launch while the store stays shut. Nothing
     * is lost by skipping: the start-up identity's warm read retries until the store answers and then reconciles
     * this coordinator under the same generation guard (`StartupIdentityHost.warmStartupDeviceCacheOnce`).
     */
    fun start() {
        scope.launch {
            val capturedGen = captureIdentityGeneration()
            val id = runCatchingCancellable { registry.activeDeviceId() }.getOrElse { failure ->
                logSkipped(
                    "SourceCoordinator: launch read failed (${failure.javaClass.simpleName}); " +
                        "the start-up identity reconciles once the store answers",
                    failure,
                )
                return@launch
            }
            reconcileActiveDeviceIfCurrent(id) { isIdentityGenerationCurrent(capturedGen) }
        }
    }

    /**
     * Called by the app after a registry mutation that can change the active device (Devices-screen
     * setActive). Resolves the device for [id] and reconciles which live source runs. Idempotent: a
     * repeated call for the same id is dropped (the `removeDuplicates()` equivalent).
     */
    fun onActiveDeviceChanged(id: String) {
        scope.launch { reconcileActiveDevice(id) }
    }

    /**
     * Await the serialized source switch and report its completed outcome. Callers which publish active
     * source state must use this API so they never advertise an id whose activation later failed.
     * Null stops streaming; selecting the same source twice is idempotent.
     */
    suspend fun reconcileActiveDevice(id: String?): Boolean =
        reconcileActiveDeviceIfCurrent(id) { true }

    /**
     * Generation-guarded reconciliation (W6.2 N2): checks [isCurrent] inside [reconcileLock] BEFORE
     * touching any coordinator state so a stale warm/startup reconcile can never overwrite a newer
     * authoritative `setActiveDevice` or serial adoption.
     */
    suspend fun reconcileActiveDeviceIfCurrent(
        id: String?,
        isCurrent: () -> Boolean,
    ): Boolean = reconcileLock.withLock {
        if (!isCurrent()) return@withLock false
        reconcile(id).also { success ->
            if (success) {
                _activeDeviceId.value = id
                adoptMissedConnect(isCurrent)
            }
        }
    }

    /**
     * A strap that connected while the store could not open was not adopted ([connectedPeripheralChanged] found no
     * store), and its link may stay up long after the store opens. The reconcile that follows the open (the start-up
     * identity's, once its read succeeds) adopts it now instead of at the next connect. Launched, not run here: the
     * caller may hold the identity's transition lock, which the pin write takes. Under the same guard: a newer
     * authoritative change skips it, and its own reconcile adopts the strap. Nothing happens when no connect was missed,
     * so an ordinary reconcile does exactly what it did.
     */
    private fun adoptMissedConnect(isCurrent: () -> Boolean) {
        val address = missedAdoption ?: return
        scope.launch {
            if (!isCurrent() || missedAdoption != address || connectedWhoopAddress != address) return@launch
            runCatchingCancellable { adoptConnectedStrap(address) }
                .onSuccess { if (missedAdoption == address) missedAdoption = null }
                .onFailure { failure ->
                    logSkipped(
                        "SourceCoordinator: adopting the connected strap failed (${failure.javaClass.simpleName}); " +
                            "the next connect adopts it",
                        failure,
                    )
                }
        }
    }

    /** Retired sources flush on stop; wait before deleting history they could otherwise write back. A store that
     *  refuses those readings refuses the change of the device as well, so this fails rather than waits for ever. */
    internal suspend fun awaitStoppedWrites(id: String) {
        val writes = synchronized(writeJobs) { writeJobs[id]?.toList().orEmpty() }
        checkNotNull(withTimeoutOrNull(STOPPED_WRITES_WAIT_MS) { writes.joinAll() }) {
            "The last readings of this device are not stored yet"
        }
    }

    private fun persistenceScope(id: String): CoroutineScope {
        val job = SupervisorJob(scope.coroutineContext[Job])
        synchronized(writeJobs) { writeJobs.getOrPut(id) { mutableSetOf() }.add(job) }
        job.invokeOnCompletion {
            synchronized(writeJobs) {
                val jobs = writeJobs.getValue(id)
                jobs.remove(job)
                if (jobs.isEmpty()) writeJobs.remove(id)
            }
        }
        activeWrites = job
        return CoroutineScope(scope.coroutineContext + job)
    }

    /**
     * The ACTIVE WHOOP row now names another strap under the same id, so no active-device change fires and
     * [reconcile] would short-circuit on [lastSeenId]: drop the link, re-point at the address the row holds
     * now and reconnect. Twin of Swift `SourceCoordinator.retargetActiveWhoop`.
     *
     * Raised by the one-WHOOP paths: the merge after `bind` (so the strap records under the surviving id
     * while older rows still move) and a pairing whose strap took over the WHOOP entry. A no-op while a
     * generic strap, a machine or a ring is the live source — that source owns the link, not the WHOOP.
     * Serialized with the ordinary switch through [reconcileLock], so a re-target and a device switch can
     * never interleave their stop/start pairs.
     */
    suspend fun retargetActiveWhoop() {
        reconcileLock.withLock {
            if (onStrap) return@withLock
            val id = registry.activeDeviceId() ?: return@withLock
            val devices = registry.all()
            if (!isWhoop(id, devices)) return@withLock
            stopWhoop()
            // `repointSamples` even for the canonical id, which [pointWhoop] otherwise leaves alone: this
            // path runs because the active row changed strap, and after a merge the id the client was
            // pointed at is a row that no longer exists. Swift's `pointWhoop` re-points unconditionally.
            pointWhoop(id, devices.firstOrNull { it.id == id }?.peripheralId, repointSamples = true)
            startWhoop()
            // The published id and the registry's active row must not be able to disagree: a merge moved
            // the active row onto the canonical id without an active-device change, and every screen that
            // reads [activeDeviceId] would otherwise keep a deleted id.
            lastSeenId = id
            _activeDeviceId.value = id
        }
    }

    /** Stamp the row belonging to the strap that just DISCONNECTED, resolved by the identity it adopted
     *  rather than by whatever is active now. On a multi-WHOOP install those are not the same row: make
     *  another strap active while this one is live, and stamping "the active row" would record a sighting of
     *  a strap that was never connected — the same mis-mapping the peripheralId guard below exists to
     *  prevent. An address no row has adopted stamps nothing.
     *
     *  Matched the way the connect path below matches — `ignoreCase` — and NOT through
     *  [DeviceRegistry.deviceForPeripheralId], whose `WHERE peripheralId = ?` is case-SENSITIVE in SQLite.
     *  A stored address differing only in case is the same strap to the guard below, so resolving it more
     *  strictly here would adopt on connect and then silently stamp nothing on disconnect — the same
     *  quiet staleness this whole change exists to remove. The Swift twin keeps its exact lookup because
     *  its connect path compares exactly too; each side matches ITS OWN adopt rule. (#1527) */
    private suspend fun touchLastSeenForStrap(address: String) {
        val row = registry.all().firstOrNull { it.peripheralId.equals(address, ignoreCase = true) } ?: return
        registry.touchLastSeen(row.id)
    }

    /**
     * The BLE engine connected to a WHOOP strap at [address] (null on disconnect). Persist that stable
     * identity onto the CURRENTLY ACTIVE device when it's a WHOOP and hasn't adopted one yet — so the
     * legacy "my-whoop" learns its strap's address on first connect, and a freshly-paired WHOOP confirms
     * its identity. Faithful twin of macOS `SourceCoordinator.connectedPeripheralChanged(to:)` (the sink
     * fed by `BLEManager.connectedPeripheralUUID`), INCLUDING the different-strap guard.
     *
     * Guards (so this never corrupts the registry):
     *   • null address (a disconnect/never-connected republish) → ignore.
     *   • the active device is NOT a WHOOP (a generic strap is active) → ignore; this connection isn't ours.
     *   • the active WHOOP already has a DIFFERENT non-null peripheralId → a different strap connected; LOG
     *     it and do NOT clobber the stored identity (would mis-map another strap's samples onto this row).
     *   • it already matches → nothing to write.
     */
    fun connectedPeripheralChanged(address: String?) {
        // Track the live strap's address for the WHOOP->WHOOP adopt-in-place skip (#74). A null address is a
        // disconnect/never-connected republish: clear it so a later make-active can't wrongly match a stale
        // link, then fall through to the existing ignore.
        val previouslyConnectedTo = connectedWhoopAddress
        connectedWhoopAddress = address
        // Each edge replaces a connect that was missed: a disconnect ends it, a connect runs its own bookkeeping.
        missedAdoption = null
        if (address == null) {
            // Disconnect edge. The strap was in hand right up to this instant, so stamp it NOW rather than
            // leaving the connect-time value: after a ten-hour overnight session that would have the card
            // reading "Last seen 10 h ago" the moment the link dropped. Only when we were actually
            // connected — a null republish with no prior link is not a sighting. (#1527)
            if (previouslyConnectedTo != null) {
                scope.launch {
                    runCatchingCancellable { touchLastSeenForStrap(previouslyConnectedTo) }
                        .onFailure { logSkipped("SourceCoordinator: last seen failed", it) }
                }
            }
            return
        }
        // Contained like the disconnect branch above: [scope] has no handler, and this runs in any process where the
        // strap links (the background service included). With no store the registry reads throw; nothing is adopted
        // or stamped now, and the reconcile that follows the store's open adopts the strap ([adoptMissedConnect]).
        scope.launch {
            runCatchingCancellable { adoptConnectedStrap(address) }.onFailure { failure ->
                if (failure.storeError() == com.noop.core.CoreStoreError.Unavailable && connectedWhoopAddress == address) missedAdoption = address
                logSkipped(
                    "SourceCoordinator: connect bookkeeping failed (${failure.javaClass.simpleName}); " +
                        "the strap is adopted once the store answers, or at the next connect",
                    failure,
                )
            }
        }
    }

    /**
     * A launch read or connect that was skipped. "No store" ([StoreUnavailable]) is expected while the core's store
     * opens and goes to [log] only. Anything else is a real error: these two catches stay (a lasting error must not end
     * the process at every launch), but it is said louder, at warning level in logcat and in the strap log the person
     * can share, as [reconcile] does.
     */
    private fun logSkipped(line: String, failure: Throwable) {
        log(line)
        if (failure.storeError() == com.noop.core.CoreStoreError.Unavailable) return
        val detail = "${failure.javaClass.simpleName}: ${failure.message}"
        // On the plain JVM `Log` is a stub that throws: the strap log below still carries the line.
        runCatching { Log.w("SourceCoordinator", "$line ($detail)", failure) }
        straplog("HR-strap: $line ($detail). Please share this log so we can fix it.")
    }

    // This edge binds a peripheral only. Serial adoption is a separate startup identity transaction.
    private fun Throwable.storeError(): com.noop.core.CoreStoreError? = when (this) {
        is StoreUnavailable -> com.noop.core.CoreStoreError.Unavailable
        is com.noop.core.StoreFailure -> reason
        else -> null
    }

    /** The connect edge's registry work for [connectedPeripheralChanged]: adopt, stamp, or refuse a different strap. */
    private suspend fun adoptConnectedStrap(address: String) {
        val activeId = registry.activeDeviceId() ?: return
        val devices = registry.all()
        val row = devices.firstOrNull { it.id == activeId }
        if (!isWhoop(activeId, devices) || row == null) return

        val existing = row.peripheralId
        when {
            existing == null -> {
                // First connect for this WHOOP row → adopt the strap's stable identity (its address).
                registry.setPeripheralId(activeId, address)
                registry.touchLastSeen(activeId)
            }
            existing.equals(address, ignoreCase = true) -> {
                // Already adopted this exact strap → only the sighting is new. (#1527)
                registry.touchLastSeen(activeId)
            }
            else ->
                // A DIFFERENT strap connected under this WHOOP row. Never silently overwrite — that would
                // mis-map another physical strap's samples onto this device. Log and leave the stored id.
                log(
                    "Multi-WHOOP: active device $activeId is registered to strap $existing but " +
                        "$address connected — not overwriting.",
                )
        }
    }

    private suspend fun reconcile(id: String?): Boolean {
        if (id == lastSeenId && (id != null || idle)) return true
        // CONTAIN every device-switch failure here. reconcile is the single entry point for both
        // start() (launch, against the PERSISTED active id) and onActiveDeviceChanged(), and it runs
        // inside a bare `scope.launch {}` — a SupervisorJob does NOT stop an uncaught throw from
        // killing the process, so before this guard a throw while activating a generic strap crashed
        // the app, and because the active id is persisted it crash-LOOPED on every launch (#421
        // regression: making a Polar H10 active bricked the app). A strap switch must never crash the
        // app. We log the exception into the EXPORTABLE strap log too, so the next shared log reveals
        // the exact underlying throw, and reset lastSeenId so the user can retry after switching away.
        return try {
            if (id == null) {
                if (onStrap) tearDownNonWhoopSource() else stopWhoop()
                activeStrapId = null
                activeWhoopId = null
                connectedWhoopAddress = null
                onStrap = false
            } else {
                val devices = registry.all()
                if (isWhoop(id, devices)) switchToWhoop(id, devices) else switchToStrap(id, devices)
            }
            idle = id == null
            lastSeenId = id
            true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (activeSource == null) {
                activeWrites?.complete()
                activeWrites = null
            }
            lastSeenId = null
            log("SourceCoordinator: device switch to '$id' failed: ${t.javaClass.simpleName}: ${t.message}")
            straplog("HR-strap: activating this device failed (${t.javaClass.simpleName}: ${t.message}) - " +
                "staying on the previous source. Please share this log so we can fix it.")
            false
        }
    }

    /**
     * Active device is a WHOOP ([id]). Three churn-guarded sub-cases, mirroring macOS
     * `SourceCoordinator.switchToWhoop`:
     *   • Already streaming this exact WHOOP with no strap in between → pure no-op (the dormant default;
     *     the single-WHOOP launch lands here and touches nothing but the initial preferred-address).
     *   • Coming back from a generic strap → stop that source, point WHOOP at this id, resume its scan.
     *   • A DIFFERENT WHOOP → drop the current link, re-point (preferred address + deviceId), reconnect.
     */
    private fun switchToWhoop(id: String, devices: List<PairedDeviceRow>) {
        // Already streaming this exact WHOOP with no strap in between → nothing to do.
        if (!onStrap && activeWhoopId == id) return

        val peripheralId = devices.firstOrNull { it.id == id }?.peripheralId

        when {
            idle -> {
                pointWhoop(id, peripheralId, repointSamples = true)
                startWhoop()
            }
            onStrap -> {
                // Coming back from a generic strap / FTMS machine: tear that source down first, then resume.
                tearDownNonWhoopSource()
                activeStrapId = null
                onStrap = false
                pointWhoop(id, peripheralId)
                startWhoop()
            }
            activeWhoopId == null -> {
                // First WHOOP activation of the session (the normal launch path). Set the targeting so the
                // existing WHOOP flow — kicked off elsewhere on launch — uses it. For the seeded "my-whoop"
                // (peripheralId null, id "my-whoop") this clears the address pin with NO
                // setActiveDeviceId / NO scan / NO disconnect: byte-for-byte today's behaviour.
                pointWhoop(id, peripheralId)
            }
            peripheralId != null && peripheralId.equals(connectedWhoopAddress, ignoreCase = true) -> {
                // WHOOP → the SAME physical strap (make-active on the row we're already connected to, e.g. the
                // pick-same-strap Add flow): adopt IN PLACE. A stop/start churn here would drop the #74-kept
                // live link and force a scan reconnect (wrong-family default + OS-bond status=133). Just
                // re-point the targeting so samples land under this id; the connection is untouched.
                pointWhoop(id, peripheralId)
            }
            else -> {
                // WHOOP → a DIFFERENT WHOOP: drop the current link, re-point, and reconnect.
                stopWhoop()
                pointWhoop(id, peripheralId)
                startWhoop()
            }
        }
    }

    /**
     * Apply the WHOOP targeting for the now-active WHOOP [id]. Always sets the preferred address (null for
     * the legacy "my-whoop" → connect to any WHOOP, unchanged). Re-points the sample deviceId ONLY for a
     * non-legacy WHOOP — the seeded "my-whoop" keeps the bootstrap-set id, so the single-WHOOP path never
     * calls setActiveDeviceId. Records [activeWhoopId] for future change detection. Mirrors macOS
     * `pointWhoop`.
     */
    private fun pointWhoop(id: String, peripheralId: String?,
                           repointSamples: Boolean = id != WhoopBleClient.DEFAULT_DEVICE_ID) {
        selectWhoopTarget(id, peripheralId, repointSamples)
        activeWhoopId = id
    }

    /**
     * Active device is a generic strap. Pause WHOOP (once, on the WHOOP→strap edge) and run the isolated
     * [StandardHrSource] for this strap's deviceId. Re-running for the SAME id is a no-op.
     */
    private fun switchToStrap(id: String, devices: List<PairedDeviceRow>) {
        if (activeStrapId == id) return   // already streaming this source → no churn
        if (!onStrap && !idle) stopWhoop()
        tearDownNonWhoopSource()          // source→source: stop the previous source first
        batterySink(null)                 // its level is not the next one's, whether that one says a level or not

        val row = devices.firstOrNull { it.id == id }
        val address = row?.peripheralId

        // Build the isolated source for this device's registered kind (the ONE place that maps a kind to a
        // concrete driver), then bring it up. Adding a brand adds ONE arm in [makeSource] plus a conforming
        // source; nothing else in the coordinator changes.
        val source = sourceFactory?.invoke(id, row) ?: makeSource(id, row, persistenceScope(id))
        // CONNECT to the active strap's known BLE address, don't just scan. A bare scan discovers + lists
        // the strap but never connects — so a Polar H10 etc. showed up as "found" yet never streamed
        // (#421). connect(address) connects directly via getRemoteDevice; a bare scan is the fallback only
        // when the registry row has no address.
        if (!address.isNullOrEmpty()) source.connect(address) else source.scan()
        activeSource = source
        activeStrapId = id
        onStrap = true
    }

    /**
     * Build the isolated [LiveHrSource] for a device from its registered `sourceKind` — the ONE place that
     * maps a kind to a concrete driver. An FTMS gym machine runs the FtmsSource; an EXPERIMENTAL Huami
     * device (Amazfit / Zepp / Mi Band) runs the HuamiHrSource; an EXPERIMENTAL Oura ring runs the
     * OuraLiveSource; everything else is a generic HR strap on StandardHrSource. Adding a brand adds ONE arm
     * here (plus a conforming source); nothing else in the coordinator changes. Returns the source WITHOUT
     * connecting — the caller ([switchToStrap]) does the connect-by-address-else-scan bring-up. Mirrors
     * macOS `SourceCoordinator.makeSource(for:)`.
     */
    private fun makeSource(id: String, row: PairedDeviceRow?, writes: CoroutineScope): LiveHrSource {
        // Non-null in production (set at the composition root); only the JVM-test paths that never reach a
        // strap switch leave it null. Fail loudly rather than silently no-op if that invariant breaks.
        val ctx = requireNotNull(context) { "SourceCoordinator.context is required to run a strap source" }
        return when (row?.sourceKind) {
            SourceKind.ftms.name -> FtmsSource(
                context = ctx,
                liveSink = { hr -> liveSink(hr, emptyList(), null) },  // machine HR → the existing live recorder
                onBattery = batterySink,                          // machine battery → the same live state
                onLinkEnded = linkEndedSink,
                log = straplog,
            )
            SourceKind.huami.name -> HuamiHrSource(
                context = ctx,
                deviceId = id,
                liveSink = { hr, contact -> liveSink(hr, emptyList(), contact) },   // Huami HR → the existing live recorder
                persist = { batch -> writes.launch { readings.store(batch) } },
                log = straplog,
                onBattery = batterySink,
                keep = readings::keep,
                onLinkEnded = linkEndedSink,
            )
            else -> StandardHrSource(
                context = ctx,
                deviceId = id,
                liveSink = liveSink,
                persist = { batch, done -> writes.launch { done(readings.store(batch)) } },
                log = straplog,   // generic-HR lifecycle → the SAME exported strap log (issue #421)
                onBattery = batterySink,  // strap battery → the same live state the WHOOP strap battery uses
                sensorSink = { metrics ->
                    // Additive speed/cadence/power → the coordinator's own flow the in-workout UI observes,
                    // AND the optionally-injected sink (default no-op). Never HR / R-R / scoring.
                    _sensorMetrics.value = metrics
                    sensorSink(metrics)
                },
                // The per-sample host-received readout belongs to the modes that exist for it; without one,
                // the log carries the summary instead (twin of BLEManager's wiring).
                hostReceivedDetail = {
                    val tc = com.noop.testcentre.TestCentre.from(ctx)
                    tc.active(com.noop.testcentre.TestDomain.HRV) ||
                        tc.active(com.noop.testcentre.TestDomain.CONNECTION)
                },
                keep = readings::keep,
                onLinkEnded = linkEndedSink,
            )
        }
    }

    /** Stop the live non-WHOOP source (standard strap, FTMS machine, or Huami device) and drop
     *  the reference. Idempotent — exactly one source is ever live. */
    private fun tearDownNonWhoopSource() {
        val ended = activeSource
        ended?.stop()
        activeSource = null
        if (ended != null) linkEndedSink()
        activeWrites?.complete()
        activeWrites = null
        _sensorMetrics.value = StandardHrSource.SensorMetrics()
    }

    companion object {
        private const val STOPPED_WRITES_WAIT_MS = 15_000L

        /**
         * Classify a device id as WHOOP vs a generic strap. WHOOP if the id is the canonical "my-whoop",
         * the registry row's `brand` is "WHOOP" (case-insensitive), OR the id is unknown — unknown ids
         * default to WHOOP so the coordinator stays dormant rather than ever stealing the WHOOP's BLE.
         * Mirrors Swift `SourceCoordinator.isWhoop`.
         */
        fun isWhoop(id: String, devices: List<PairedDeviceRow>): Boolean {
            if (id == WhoopBleClient.DEFAULT_DEVICE_ID) return true
            val device = devices.firstOrNull { it.id == id } ?: return true
            return isWhoop(device)
        }

        /**
         * A device is WHOOP when its id is "my-whoop" or its brand is "WHOOP" (the seeded row's brand).
         *
         * #1881 gave the BLE client the same question to answer, so the rule now lives in ONE place
         * ([SourceIdentity]) and this delegates. Two spellings of "is this a WHOOP" that could disagree is
         * precisely how a strap's samples end up filed under a ring.
         */
        fun isWhoop(device: PairedDeviceRow): Boolean = SourceIdentity.isWhoop(device)
    }
}
