package com.noop.ble

import android.content.Context
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.CoreAnalysis
import com.noop.core.CoreFeatures
import com.noop.core.CoreRuntime
import com.noop.core.CoreShadowHost
import com.noop.core.StrapNativeSession
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Durable per-device, per-store-generation scoring-debt persistence seam (`R1-02` / `2A` / `2B`).
 * Production uses [PrefsScoringDebtStore] backed by fail-closed synchronous `SharedPreferences.Editor.commit()`;
 * unit tests can supply an in-memory store to simulate process kill, owner switches, and background refusal.
 */
internal interface ScoringDebtStore {
    fun storeGeneration(): Long = 0L
    fun lastInFlightGeneration(deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): Long =
        lastDirtyGeneration(deviceId)
    fun lastDirtyGeneration(deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): Long
    fun lastScoredGeneration(deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): Long
    fun markIntentInFlightSync(
        reason: String = "pre_commit_intent",
        deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID,
    ): Long = markDirtySync(reason, deviceId)
    fun markIntentCommittedSync(
        deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID,
        reason: String = "chunk_committed",
        intentGeneration: Long? = null,
    ): Long = lastDirtyGeneration(deviceId)
    fun reconcileInFlightOnRestartSync(): Int = 0
    fun markDirtySync(reason: String = "chunk_committed", deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): Long
    fun markScoredSync(
        scoredUpToGeneration: Long,
        deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID,
        expectedStoreGeneration: Long? = null,
    ): Boolean
    fun markDeferredSync(reason: String, deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID)
    fun pendingReason(deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): String?
    fun hasPendingDebt(deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID): Boolean =
        maxOf(lastDirtyGeneration(deviceId), lastInFlightGeneration(deviceId)) > lastScoredGeneration(deviceId)
}

internal class PrefsScoringDebtStore(context: Context) : ScoringDebtStore {
    private val appContext = context.applicationContext ?: context
    override fun storeGeneration(): Long = NoopPrefs.scoringStoreGeneration(appContext)
    override fun lastInFlightGeneration(deviceId: String): Long = NoopPrefs.lastInFlightSensorGeneration(appContext, deviceId)
    override fun lastDirtyGeneration(deviceId: String): Long = NoopPrefs.lastDirtySensorGeneration(appContext, deviceId)
    override fun lastScoredGeneration(deviceId: String): Long = NoopPrefs.lastScoredSensorGeneration(appContext, deviceId)
    override fun markIntentInFlightSync(reason: String, deviceId: String): Long =
        NoopPrefs.markSensorIntentInFlightSync(appContext, reason, deviceId)
    override fun markIntentCommittedSync(deviceId: String, reason: String, intentGeneration: Long?): Long =
        NoopPrefs.markSensorIntentCommittedSync(appContext, deviceId, reason, intentGeneration)
    override fun reconcileInFlightOnRestartSync(): Int =
        NoopPrefs.reconcileInFlightScoringIntentsSync(appContext)
    override fun markDirtySync(reason: String, deviceId: String): Long =
        NoopPrefs.markSensorGenerationDirtySync(appContext, reason, deviceId)
    override fun markScoredSync(
        scoredUpToGeneration: Long,
        deviceId: String,
        expectedStoreGeneration: Long?,
    ): Boolean = NoopPrefs.markSensorGenerationScoredSync(appContext, scoredUpToGeneration, deviceId, expectedStoreGeneration)
    override fun markDeferredSync(reason: String, deviceId: String) {
        NoopPrefs.markScoringDeferredSync(appContext, reason, deviceId)
    }
    override fun pendingReason(deviceId: String): String? = NoopPrefs.scoringPendingReason(appContext, deviceId)
    override fun hasPendingDebt(deviceId: String): Boolean = NoopPrefs.hasPendingScoringDebt(appContext, deviceId)
}

internal data class ScoringPassOutcome(
    val deviceId: String,
    val scored: Boolean,
    val scoringPending: Boolean,
    val deferredReason: String?,
    val passedBackstopFlag: Boolean,
    val lastDirtyGeneration: Long,
    val lastScoredGeneration: Long,
    val operationalTruth: StrapOperationalTruth.Scoring,
)

internal object ScoringDebtRecovery {
    /**
     * Executes one scoring attempt for [deviceId] while preserving restart-safe invariants (`2A`/`2B`/`2C`):
     * - Snapshots `(deviceId, storeGen, targetDirtyGen)` BEFORE reading inputs so switching to another
     *   device can NEVER settle [deviceId]'s debt and mid-pass chunks retain `BACKLOG` (`2B`).
     * - Rechecks [isForeground] at admission time: when backgrounded (`!isForeground`), ALWAYS passes
     *   `backstop = true` even if `full = true` was queued before the last activity stopped (`2C`).
     * - Advances `lastScoredSensorGeneration` ONLY for `(deviceId, storeGen)` after [runAnalysis] commits cleanly.
     * - Publishes [StrapOperationalTruth.Scoring.CURRENT] ONLY when all pending debt for [deviceId] is cleared;
     *   retains [StrapOperationalTruth.Scoring.BACKLOG] whenever a newer chunk arrived mid-pass (`2B`).
     */
    suspend fun runPass(
        store: ScoringDebtStore,
        deviceId: String = NoopPrefs.DEFAULT_SCORING_DEVICE_ID,
        full: Boolean,
        isForeground: Boolean,
        onPendingChanged: (Boolean) -> Unit = {},
        runAnalysis: suspend (backstop: Boolean, rawMutation: Boolean) -> Boolean,
    ): ScoringPassOutcome {
        val snapshotStoreGen = store.storeGeneration()
        val targetDirtyGen = store.lastDirtyGeneration(deviceId)
        val hasDebt = store.hasPendingDebt(deviceId)
        // 2C: strictly require confirmed foreground state at admission time to bypass background backstop.
        val forceForegroundAdmission = isForeground && (full || hasDebt)
        val backstop = !forceForegroundAdmission
        val rawMutation = !full || hasDebt

        val scored = try {
            runAnalysis(backstop, rawMutation)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }

        if (scored) {
            var settlementFailed = false
            val settlementCleared = if (targetDirtyGen > 0L) {
                try {
                    store.markScoredSync(targetDirtyGen, deviceId, expectedStoreGeneration = snapshotStoreGen)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // 2B: fail-closed independently of in-memory prefs state if disk commit returns false or throws.
                    settlementFailed = true
                    false
                }
            } else {
                store.storeGeneration() == snapshotStoreGen && !store.hasPendingDebt(deviceId)
            }
            val stillPending = settlementFailed || !settlementCleared || store.hasPendingDebt(deviceId)
            onPendingChanged(stillPending)
            val truth = if (stillPending) {
                StrapOperationalTruth.Scoring.BACKLOG
            } else {
                StrapOperationalTruth.Scoring.CURRENT
            }
            val reason = when {
                settlementFailed -> "scored_watermark_commit_failed"
                stillPending -> store.pendingReason(deviceId) ?: "scoring_debt_remaining"
                else -> store.pendingReason(deviceId)
            }
            return ScoringPassOutcome(
                deviceId = deviceId,
                scored = !settlementFailed,
                scoringPending = stillPending,
                deferredReason = reason,
                passedBackstopFlag = backstop,
                lastDirtyGeneration = store.lastDirtyGeneration(deviceId),
                lastScoredGeneration = store.lastScoredGeneration(deviceId),
                operationalTruth = truth,
            )
        }

        val reason = if (backstop && !isForeground) "deferred_background" else "pass_incomplete"
        if (store.hasPendingDebt(deviceId)) {
            try {
                store.markDeferredSync(reason, deviceId)
            } catch (_: Exception) {
                // Best-effort deferred reason; dirty generation remains > scored on disk.
            }
        }
        val stillPending = store.hasPendingDebt(deviceId)
        onPendingChanged(stillPending)
        return ScoringPassOutcome(
            deviceId = deviceId,
            scored = false,
            scoringPending = stillPending,
            deferredReason = if (stillPending) reason else store.pendingReason(deviceId),
            passedBackstopFlag = backstop,
            lastDirtyGeneration = store.lastDirtyGeneration(deviceId),
            lastScoredGeneration = store.lastScoredGeneration(deviceId),
            operationalTruth = StrapOperationalTruth.Scoring.BACKLOG,
        )
    }
}

/**
 * The scoring pass's order: the start-up identity first, then writer admission (see the rule on
 * [ProcessWriterAdmission.admit]). The generation is captured before the identity wait, as it was captured before
 * admission: a restore that finishes during the wait bumps it, and the pass is then refused as stale.
 */
internal suspend fun <T> admitScoringPass(
    admission: ProcessWriterAdmission,
    awaitIdentity: suspend () -> Unit,
    block: suspend () -> T,
): ProcessWriterAdmission.AdmissionResult<T> {
    val capturedGen = admission.currentGeneration()
    awaitIdentity()
    return admission.admit(kind = ProcessWriterAdmission.Kind.SCORING, expectedGeneration = capturedGen) { block() }
}

/**
 * Application-owned maintenance pass executed by `:ble-control`'s `StrapMaintenance` scheduler.
 */
internal suspend fun maintainSelectedStrap(noopApp: NoopApplication, deviceId: String, full: Boolean): Boolean {
    if (!CoreRuntime.available) {
        if (NoopPrefs.hasPendingScoringDebt(noopApp.applicationContext, deviceId)) {
            try {
                NoopPrefs.markScoringDeferredSync(noopApp.applicationContext, "core_unavailable", deviceId)
            } catch (_: Exception) {
                // Dirty generation remains > scored.
            }
            noopApp.refreshScoringPendingState()
        }
        return false
    }
    val admission = admitScoringPass(
        admission = noopApp.writerAdmission,
        awaitIdentity = { noopApp.awaitActiveDeviceId() },
    ) {
        val appContext = noopApp.applicationContext
        val repository = noopApp.repository
        if (noopApp.activeDeviceId != deviceId) return@admitScoringPass false
        val epoch = StrapNativeSession.activeSelection
        fun currentOwner() = noopApp.activeDeviceId == deviceId && epoch === StrapNativeSession.activeSelection
        val ble = noopApp.ble
        val profileStore = ProfileStore.from(appContext)
        val boot = com.noop.core.runCatchingCancellable {
            android.provider.Settings.Global.getInt(appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
        }.getOrNull()?.takeIf { it >= 0 } ?: run {
            NoopPrefs.setTsHealPending(appContext, true)
            return@admitScoringPass false
        }
        if (NoopPrefs.tsHealDue(appContext, boot)) {
            NoopPrefs.setTsHealPending(appContext, false)
            try {
                val purged = repository.healImplausibleTimestamps()
                if (purged > 0) ble.externalLog("Heal #547: purged $purged rows with implausible timestamps")
                NoopPrefs.noteTsHeal(appContext, purged, boot)
            } catch (failure: Exception) {
                NoopPrefs.setTsHealPending(appContext, true)
                throw failure
            }
        }
        if (!currentOwner() || NoopPrefs.tsHealPending(appContext)) return@admitScoringPass false
        CoreShadowHost.ensureStarted(appContext, deviceId, followActive = false)
        if (!CoreShadowHost.flushAndAwaitQueuedEvents() || !currentOwner()) return@admitScoringPass false

        val debtStore = PrefsScoringDebtStore(appContext)
        val outcome = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceId,
            full = full,
            isForeground = noopApp.isInForeground,
            onPendingChanged = { noopApp.refreshScoringPendingState() },
        ) { backstop, rawMutation ->
            val committed = withContext(Dispatchers.IO) {
                val experiment = PuffinExperiment.from(appContext)
                CoreAnalysis.analyzeAndWait(
                    deviceId,
                    profileStore,
                    effortBanister = NoopPrefs.banisterEffort(appContext),
                    sleepStagerV2 = experiment.experimentalSleepV2,
                    motionAwareWake = experiment.motionAwareWake,
                    deepHrvWindow = UnitPrefs.hrvWindow(appContext) == HrvWindow.DEEP_SLEEP,
                    dayCycleMode = NoopPrefs.dayCycleMode(appContext).persistedValue,
                    healthspan = CoreFeatures.healthspan(appContext),
                    rhythmAge = CoreFeatures.rhythmAge(appContext),
                    extras = CoreAnalysis.extras(
                        appContext,
                        profileStore,
                        rawMutation = rawMutation,
                        backstop = backstop,
                        spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(appContext),
                    ),
                )
            }
            committed && currentOwner()
        }
        if (!currentOwner()) return@admitScoringPass false
        // 2B: publish CURRENT only when all pending debt for [deviceId] is durably cleared;
        // retain BACKLOG and return false (retryable) on failed watermark commit, in-flight intent, or mid-pass chunk.
        ble.noteScore(deviceId, outcome.operationalTruth)
        if (!outcome.scored || outcome.scoringPending) return@admitScoringPass false
        NoopPrefs.of(appContext).edit().putLong("score.lastPassAt", System.currentTimeMillis() / 1000).apply()
        true
    }
    return when (admission) {
        is ProcessWriterAdmission.AdmissionResult.Executed -> admission.value
        is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode -> {
            if (NoopPrefs.hasPendingScoringDebt(noopApp.applicationContext, deviceId)) {
                try {
                    NoopPrefs.markScoringDeferredSync(noopApp.applicationContext, "sample_mode", deviceId)
                } catch (_: Exception) {
                    // Dirty generation remains > scored.
                }
                noopApp.refreshScoringPendingState()
            }
            false
        }
        is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration,
        is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry,
        -> false
    }
}
