package com.noop.ui

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.health.connect.client.HealthConnectClient
import com.noop.ProcessWriterAdmission
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.HealthConnectWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.prefs.NoopPrefs
import com.noop.core.runCatchingCancellable
import java.time.Instant
import java.time.ZoneId

/** Last Health Connect writeback outcome for the Data Sources UI (#660). [code] is a PII-safe
 *  category (see [NoopPrefs.HC_WB_OK] etc.); "" = never attempted. */
data class HcWritebackStatus(val code: String, val atMs: Long, val written: Int)

/** Observable process-wide Health Connect sync state surviving ViewModel recreation. */
data class HcSyncUiState(
    val inFlight: Boolean = false,
    val lastStatus: HealthConnectImporter.SyncStatus? = null,
    val lastError: String? = null,
    val lastCompletedAtMs: Long = 0L,
    val generation: Long = 0L,
)

/**
 * Process-scoped Health Connect sync coordinator (`R1-05` / `M1` #8-#9).
 *
 * Keeps single-flight state and last outcome at process scope so ViewModel recreation never drops
 * an in-flight sync or loses a delayed failure, serializes Day-0 and normal imports through
 * [ProcessWriterAdmission], and never advances `hcLastSync` on non-throwing failures.
 */
internal object HealthConnectSyncCoordinator {
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val _state = MutableStateFlow(HcSyncUiState())
    val state: StateFlow<HcSyncUiState> = _state.asStateFlow()

    @Volatile
    internal var sdkStatusOverride: ((Context) -> Int)? = null

    @Volatile
    internal var grantedPermissionsOverride: (suspend (Context) -> Set<String>)? = null

    @Volatile
    internal var normalImportOverride: (suspend (Context, com.noop.data.WhoopRepository, Double, Boolean) -> HealthConnectImporter.SyncOutcome)? = null

    @Volatile
    internal var day0ImportOverride: (suspend (Context, com.noop.data.WhoopRepository, Double, Set<HealthConnectImporter.ImportType>?, Boolean, Boolean, Instant, ZoneId) -> HealthConnectImporter.SyncOutcome)? = null

    internal fun resetForTest() {
        inFlight.set(false)
        _state.value = HcSyncUiState()
        sdkStatusOverride = null
        grantedPermissionsOverride = null
        normalImportOverride = null
        day0ImportOverride = null
    }

    internal fun tryBegin(): Boolean = inFlight.compareAndSet(false, true)

    internal fun finish(
        status: HealthConnectImporter.SyncStatus?,
        error: String?,
        completedAtMs: Long,
        generation: Long,
    ) {
        _state.value = HcSyncUiState(
            inFlight = false,
            lastStatus = status,
            lastError = error,
            lastCompletedAtMs = completedAtMs,
            generation = generation,
        )
        inFlight.set(false)
    }

    internal fun markStarted(generation: Long) {
        _state.value = _state.value.copy(inFlight = true, generation = generation)
    }

    /**
     * Launches a single-flight Health Connect coroutine on [scope], guaranteeing [inFlight] is
     * released even if [scope] is already cancelled or cancels before [block] enters its `try`.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun launchSingleFlight(
        scope: kotlinx.coroutines.CoroutineScope,
        generation: Long,
        fallbackCompletedAtMs: () -> Long,
        block: suspend () -> Triple<HealthConnectImporter.SyncStatus?, String?, Long>,
    ): kotlinx.coroutines.Job? {
        if (!tryBegin()) return null
        var launched = false
        return try {
            markStarted(generation)
            // Enter the cleanup path even when cancellation wins the dispatch race.
            val job = scope.launch(start = CoroutineStart.ATOMIC) {
                var finalStatus: HealthConnectImporter.SyncStatus? = HealthConnectImporter.SyncStatus.FAILED
                var finalError: String? = null
                var completedAtMs = 0L
                try {
                    completedAtMs = fallbackCompletedAtMs()
                    coroutineContext.ensureActive()
                    val (status, err, doneAt) = block()
                    finalStatus = status
                    finalError = err
                    completedAtMs = doneAt
                } catch (e: Exception) {
                    if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                    finalStatus = HealthConnectImporter.SyncStatus.FAILED
                    finalError = e.message ?: e::class.java.simpleName
                } finally {
                    finish(
                        status = finalStatus,
                        error = finalError,
                        completedAtMs = completedAtMs,
                        generation = generation,
                    )
                }
            }
            launched = true
            job
        } finally {
            if (!launched) {
                finish(
                    status = HealthConnectImporter.SyncStatus.FAILED,
                    error = "Health Connect sync cancelled before dispatch.",
                    completedAtMs = fallbackCompletedAtMs(),
                    generation = generation,
                )
            }
        }
    }
}

/**
 * T2.4 gate: maintenance ticks only invoke `HealthConnectWriter.write` when `CoreReaderState.dataRevision`
 * actually moved since the last successful writeback (or when running on the non-core fallback path where
 * `CoreReaderState.coreAvailable` is false and `dataRevision` does not advance).
 */
internal fun shouldRunMaintenanceHcWriteback(
    currentRevision: Long,
    lastWrittenRevision: Long,
    coreAvailable: Boolean = true,
): Boolean = !coreAvailable || currentRevision != lastWrittenRevision

/**
 * Only advance `lastHcWritebackRevision` when `HealthConnectWriter.write(...)` actually succeeded
 * (`result?.ok == true`); failed writebacks (`PERMISSION_DENIED`, `REMOTE_ERROR`, or thrown errors)
 * preserve [lastWrittenRevision] so subsequent maintenance ticks retry cleanly.
 */
internal fun nextHcWritebackRevision(
    currentRevision: Long,
    lastWrittenRevision: Long,
    result: com.noop.ingest.WritebackResult?,
): Long = if (result?.ok == true) currentRevision else lastWrittenRevision

internal fun AppViewModel.observeHealthConnectWriteback() {
    viewModelScope.launch {
        noopApp.maintenance.completed.collect { pass ->
            if (pass > 0 && _hcWriteback.value && !noopApp.writerAdmission.isSampleMode) {
                val rev = com.noop.core.CoreReaderState.dataRevision.value
                val coreAvailable = com.noop.core.CoreReaderState.coreAvailable
                if (shouldRunMaintenanceHcWriteback(rev, lastHcWritebackRevision.get(), coreAvailable)) {
                    val gen = noopApp.writerAdmission.currentGeneration()
                    val admitted = withContext(Dispatchers.IO) {
                        noopApp.writerAdmission.admit(
                            kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
                            expectedGeneration = gen,
                        ) {
                            runCatchingCancellable {
                                HealthConnectWriter.write(appContext, repo, deviceId)
                            }.getOrNull()
                        }
                    }
                    if (admitted is ProcessWriterAdmission.AdmissionResult.Executed &&
                        noopApp.writerAdmission.isGenerationCurrent(gen) &&
                        !noopApp.writerAdmission.isSampleMode
                    ) {
                        lastHcWritebackRevision.set(
                            nextHcWritebackRevision(rev, lastHcWritebackRevision.get(), admitted.value),
                        )
                        refreshHcWritebackStatus()
                    }
                }
            }
        }
    }
}

// Mirror external general Health Connect KEY_HC_WRITEBACK writes into _hcWriteback live.
// Note (`DC-P3FBW-178`): general biometric write-back (`KEY_HC_WRITEBACK`) is strictly distinct
// from meal-specific nutrition write-back (`FoodHealthConnect.PREF_WRITE` / `FoodSettingsProjection.writeBack`).
internal fun AppViewModel.createHcWritebackListener(): android.content.SharedPreferences.OnSharedPreferenceChangeListener =
    android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == NoopPrefs.KEY_HC_WRITEBACK) {
            val next = NoopPrefs.hcWriteback(appContext)
            if (_hcWriteback.value != next) {
                _hcWriteback.value = next
                lastHcWritebackRevision.set(Long.MIN_VALUE)
            }
        }
    }

internal fun AppViewModel.readHcWritebackStatus() = HcWritebackStatus(
    code = NoopPrefs.hcWritebackStatus(appContext),
    atMs = NoopPrefs.hcWritebackAt(appContext),
    written = NoopPrefs.hcWritebackWritten(appContext),
)

// --- Health Connect periodic auto-sync & writeback (backing state declared above the first init block) ---
/** Re-read the persisted writeback outcome (a background BLE-path write updates prefs, not this VM). */
internal fun AppViewModel.refreshHcWritebackStatusImpl() { _hcWritebackStatus.value = readHcWritebackStatus() }

/** Flip auto-sync. Persists and, on enable, kicks an immediate import; thereafter it catches up on
 *  app open via [syncHealthConnectIfStale]. Suppressed in Sample mode. */
internal fun AppViewModel.setHcAutoSyncImpl(enabled: Boolean) {
    if (noopApp.writerAdmission.isSampleMode) return
    _hcAutoSync.value = enabled
    NoopPrefs.setHcAutoSync(appContext, enabled)
    if (enabled) syncHealthConnectIfStale(force = true)
}

/** Canonical Bucket 1 Health Connect sync cadence (12 h); keeps in-memory state aligned with NoopPrefs. */
internal fun AppViewModel.setHcSyncHoursImpl(@Suppress("UNUSED_PARAMETER") hours: Int) {
    if (noopApp.writerAdmission.isSampleMode) return
    _hcSyncHours.value = NoopPrefs.CANONICAL_HC_SYNC_HOURS
    NoopPrefs.setHcSyncHours(appContext, NoopPrefs.CANONICAL_HC_SYNC_HOURS)
}

/** Flip Health Connect writeback (computed metrics → HC). Persists; the UI requests the write
 *  permissions and kicks the first write via [writebackHealthConnectNow]. While on, every 15-min
 *  recompute re-writes (idempotent — clientRecordId upserts). Default OFF. Suppressed in Sample mode. */
internal fun AppViewModel.setHcWritebackImpl(enabled: Boolean) {
    if (noopApp.writerAdmission.isSampleMode) return
    _hcWriteback.value = enabled
    NoopPrefs.setHcWriteback(appContext, enabled)
    lastHcWritebackRevision.set(Long.MIN_VALUE)
}

/** One immediate writeback (permissions assumed granted — the UI gates on that). */
internal fun AppViewModel.writebackHealthConnectNowImpl(everything: Boolean) {
    if (noopApp.writerAdmission.isSampleMode) return
    viewModelScope.launch {
        val rev = com.noop.core.CoreReaderState.dataRevision.value
        val gen = noopApp.writerAdmission.currentGeneration()
        val admitted = withContext(Dispatchers.IO) {
            noopApp.writerAdmission.admit(
                kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
                expectedGeneration = gen,
            ) {
                runCatchingCancellable {
                    HealthConnectWriter.write(appContext, repo, deviceId, everything = everything)
                }.getOrNull()
            }
        }
        if (admitted is ProcessWriterAdmission.AdmissionResult.Executed &&
            noopApp.writerAdmission.isGenerationCurrent(gen) &&
            !noopApp.writerAdmission.isSampleMode
        ) {
            lastHcWritebackRevision.set(
                nextHcWritebackRevision(rev, lastHcWritebackRevision.get(), admitted.value),
            )
            refreshHcWritebackStatus()   // #660: surface the just-recorded outcome in Data Sources
        }
    }
}

/**
 * Explicit bounded 30-day Day-0 Health Connect hydration (`R1-05` / `M1` #8).
 *
 * Serialized through [ProcessWriterAdmission.Kind.DAY0_HC_IMPORT] and [HealthConnectSyncCoordinator],
 * never mutates `hcLastSync` or Changes tokens, and keeps full-history sync completely separate.
 */
internal suspend fun com.noop.NoopApplication.syncHealthConnectDay0Impl(
    selectedTypes: Set<HealthConnectImporter.ImportType>? = null,
    includeNutrition: Boolean = false,
    includeHeight: Boolean = false,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): HealthConnectImporter.SyncOutcome {
    if (writerAdmission.isSampleMode) {
        val reason = "Health Connect Day-0 sync suppressed in Sample mode."
        return HealthConnectImporter.SyncOutcome(
            status = HealthConnectImporter.SyncStatus.FAILED,
            summary = com.noop.data.ImportSummary.failure(HealthConnectImporter.SOURCE, reason),
            failureReason = reason,
        )
    }
    if (!HealthConnectSyncCoordinator.tryBegin()) {
        val reason = "A Health Connect sync is already in progress."
        return HealthConnectImporter.SyncOutcome(
            status = HealthConnectImporter.SyncStatus.FAILED,
            summary = com.noop.data.ImportSummary.failure(HealthConnectImporter.SOURCE, reason),
            failureReason = reason,
        )
    }
    val submittedGen = writerAdmission.currentGeneration()
    HealthConnectSyncCoordinator.markStarted(submittedGen)
    var finalStatus: HealthConnectImporter.SyncStatus? = HealthConnectImporter.SyncStatus.FAILED
    var finalError: String? = null
    return try {
        withContext(Dispatchers.IO) {
            try {
                val outcome = HealthConnectSyncCoordinator.day0ImportOverride?.let { runner ->
                    when (val admitted = writerAdmission.admit(
                        kind = ProcessWriterAdmission.Kind.DAY0_HC_IMPORT,
                        expectedGeneration = submittedGen,
                    ) {
                        runner(applicationContext, repository, com.noop.core.CoreWearerBody.heightCm(), selectedTypes, includeNutrition, includeHeight, now, zone)
                    }) {
                        is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
                        else -> {
                            val reason = "Health Connect Day-0 sync rejected by writer admission."
                            HealthConnectImporter.SyncOutcome(
                                status = HealthConnectImporter.SyncStatus.FAILED,
                                summary = com.noop.data.ImportSummary.failure(HealthConnectImporter.SOURCE, reason),
                                failureReason = reason,
                            )
                        }
                    }
                } ?: HealthConnectImporter.importBoundedDay0(
                    context = applicationContext,
                    repo = repository,
                    heightCm = com.noop.core.CoreWearerBody.heightCm(),
                    selectedTypes = selectedTypes,
                    includeNutrition = includeNutrition,
                    includeHeight = includeHeight,
                    now = now,
                    zone = zone,
                    writerAdmission = writerAdmission,
                    expectedGeneration = submittedGen,
                )
                finalStatus = outcome.status
                finalError = outcome.failureReason
                outcome
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                val reason = e.message ?: e::class.java.simpleName
                finalStatus = HealthConnectImporter.SyncStatus.FAILED
                finalError = reason
                HealthConnectImporter.SyncOutcome(
                    status = HealthConnectImporter.SyncStatus.FAILED,
                    summary = com.noop.data.ImportSummary.failure(HealthConnectImporter.SOURCE, reason),
                    failureReason = reason,
                )
            }
        }
    } finally {
        HealthConnectSyncCoordinator.finish(
            status = finalStatus,
            error = finalError,
            completedAtMs = HealthConnectSyncCoordinator.state.value.lastCompletedAtMs,
            generation = submittedGen,
        )
    }
}

/**
 * Foreground catch-up import: when auto-sync is on and the last sync is older than the chosen
 * interval (or [force]), pull from Health Connect now. Serialized through [ProcessWriterAdmission]
 * and [HealthConnectSyncCoordinator]; non-throwing failure return values NEVER advance `hcLastSync`.
 */
internal fun AppViewModel.syncHealthConnectIfStaleImpl(force: Boolean) {
    syncHealthConnectIfStaleJobImpl(force)
}

internal fun AppViewModel.syncHealthConnectIfStaleJobImpl(force: Boolean): kotlinx.coroutines.Job? {
    if (noopApp.writerAdmission.isSampleMode) return null
    val intervalMs = NoopPrefs.CANONICAL_HC_SYNC_HOURS.toLong() * 60 * 60 * 1000
    val last = _hcLastSync.value
    val now = System.currentTimeMillis()
    if (!force && last != 0L && now - last < intervalMs) return null
    val submittedGen = noopApp.writerAdmission.currentGeneration()
    return HealthConnectSyncCoordinator.launchSingleFlight(
        scope = noopApp.appIoScope,
        generation = submittedGen,
        fallbackCompletedAtMs = { NoopPrefs.hcLastSync(appContext) },
    ) {
        var completedAtMs = NoopPrefs.hcLastSync(appContext)
        val outcome = run {
            val sdkStatus = (HealthConnectSyncCoordinator.sdkStatusOverride ?: HealthConnectImporter::sdkStatus)(appContext)
            if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
                noopApp.writerAdmission.admit(
                    kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
                    expectedGeneration = submittedGen,
                ) {
                    if (_hcAutoSync.value) {
                        _hcAutoSync.value = false
                        NoopPrefs.setHcAutoSync(appContext, false)
                    }
                }
                return@run null
            }
            val granted = runCatchingCancellable {
                HealthConnectSyncCoordinator.grantedPermissionsOverride?.invoke(appContext)
                    ?: HealthConnectImporter.client(appContext).permissionController.getGrantedPermissions()
            }.getOrDefault(emptySet())
            // Bucket 1 auto-inference: auto-ON iff user granted Health Connect read permissions;
            // auto-OFF when zero grants exist (local OS IPC only, zero network).
            val hasGrants = HealthConnectImporter.anySelectedGranted(
                HealthConnectImporter.selectedTypes(appContext),
                granted,
            )
            if (!hasGrants) {
                noopApp.writerAdmission.admit(
                    kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
                    expectedGeneration = submittedGen,
                ) {
                    if (_hcAutoSync.value) {
                        _hcAutoSync.value = false
                        NoopPrefs.setHcAutoSync(appContext, false)
                    }
                }
                return@run null
            }
            when (val admitted = noopApp.writerAdmission.admitWithLease(
                kind = ProcessWriterAdmission.Kind.NORMAL_IMPORT,
                expectedGeneration = submittedGen,
            ) { lease ->
                if (!_hcAutoSync.value) {
                    _hcAutoSync.value = true
                    NoopPrefs.setHcAutoSync(appContext, true)
                }
                if (HealthConnectImporter.ImportType.WEIGHT.permission in granted &&
                    !profileStore.manualWeightOverride
                ) {
                    profileStore.useHealthConnectWeight = true
                }
                val result = try {
                    HealthConnectSyncCoordinator.normalImportOverride?.invoke(
                        appContext,
                        repo,
                        com.noop.core.CoreWearerBody.heightCm(),
                        last != 0L,
                    ) ?: HealthConnectImporter.importWithOutcome(
                        context = appContext,
                        repo = repo,
                        heightCm = com.noop.core.CoreWearerBody.heightCm(),
                        incremental = last != 0L,
                        writerAdmission = noopApp.writerAdmission,
                        expectedGeneration = submittedGen,
                        lease = lease,
                    )
                } finally {
                    com.noop.ingest.ImportProgress.end(appContext)
                }
                // Stamp hcLastSync INSIDE the same ProcessWriterAdmission lease so a Sample
                // mode flip or restore cannot land between import completion and pref stamp!
                if (result.succeeded) {
                    val t = System.currentTimeMillis()
                    NoopPrefs.setHcLastSync(appContext, t)
                    _hcLastSync.value = t
                    completedAtMs = t
                }
                result
            }) {
                is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
                else -> HealthConnectImporter.SyncOutcome(
                    status = HealthConnectImporter.SyncStatus.FAILED,
                    summary = com.noop.data.ImportSummary.failure(
                        HealthConnectImporter.SOURCE,
                        "Health Connect import rejected by writer admission.",
                    ),
                    failureReason = "Health Connect import rejected by writer admission.",
                )
            }
        }
        Triple(
            outcome?.status ?: HealthConnectImporter.SyncStatus.FAILED,
            outcome?.failureReason,
            completedAtMs,
        )
    }
}
