package com.noop.stability

import com.noop.core.runCatchingCancellable
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import com.noop.CrashCapture
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.JournalDoor
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.core.CoreIntegrity
import com.noop.core.CoreRead
import com.noop.core.CoreRuntime
import com.noop.data.raw.SqliteRawOutbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Single unified daily self-healing maintenance worker for Goose (Item #24).
 *
 * Scheduled once per 24h with `Constraints(requiresCharging = true)` and
 * `ExistingPeriodicWorkPolicy.KEEP` so it introduces zero battery drain and zero extra polling.
 * Skipped automatically when Safe Mode is active.
 */
class GooseMaintenanceWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (CrashCapture.isSafeMode(applicationContext)) {
            return@withContext Result.success()
        }
        runCatchingCancellable {
            runNow(applicationContext)
        }
        // Always return success so a transient disk/lock hiccup never creates a WorkManager retry loop.
        Result.success()
    }

    companion object {
        const val WORK_NAME = "goose.dailyMaintenance"
        const val INTERVAL_HOURS = 24L

        internal fun periodicRequest(): PeriodicWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .build()
            return PeriodicWorkRequestBuilder<GooseMaintenanceWorker>(
                INTERVAL_HOURS,
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()
        }

        fun ensureScheduled(context: Context) {
            val app = context.applicationContext
            if (CrashCapture.isSafeMode(app)) return
            runCatching {
                WorkManagerAccess.orNull(app, "maintenance schedule")
                    ?.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, periodicRequest())
            }
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManagerAccess.orNull(context, "maintenance cancel")?.cancelUniqueWork(WORK_NAME)
            }
        }

        /**
         * Self-managing cold-tier compaction provider (zero user toggle): compacts complete UTC hours
         * older than 14 days (bounded to 48 hours per daily charging run, round-trip + SHA-256 verified
         * in SwiftCore before any hot delete). Automatically skipped when Safe Mode is active.
         */
        internal fun coldCompactionProviderFor(
            context: Context,
            nowMs: Long,
            runner: (olderThanDays: Int, maxHoursPerRun: Int, nowSec: Long) -> CoreIntegrity.ColdCompactionResult? = { d, h, s ->
                if (!CoreRuntime.available) null
                else {
                    CoreRead.open(context)
                    CoreIntegrity.compactColdHours(olderThanDays = d, maxHoursPerRun = h, nowSec = s)
                }
            },
        ): () -> ColdCompactionSummary? = {
            if (CrashCapture.isSafeMode(context)) {
                null
            } else {
                val res = runner(14, 48, nowMs / 1000L)
                if (res != null && res.ok) {
                    ColdCompactionSummary(
                        hoursCompacted = res.hoursCompacted,
                        hotRowsDeleted = res.hotRowsDeleted,
                        compressedBytes = res.compressedBytes,
                    )
                } else {
                    null
                }
            }
        }

        /** Execute one immediate maintenance pass on [Dispatchers.IO] (used by worker & System Health UI). */
        suspend fun runNow(context: Context, nowMs: Long = System.currentTimeMillis()): SystemHealthSnapshot =
            withContext(Dispatchers.IO) {
                val app = context.applicationContext
                SqliteRawOutbox(app).use { rawOutbox ->
                    SqliteLinkLedger(app).use { linkLedger ->
                        SqliteHistoryOffloadLedger(app).use { offloadLedger ->
                            // A scheduled pass can be the first reader after an app update.
                            // Maintain the other stores while the journal awaits its first foreground open.
                            val biohackStore = (BiohackStoreProvider.doorWithoutUpgrade(app) as? JournalDoor.Open)?.store
                            GooseMaintenanceEngine.run(
                                nowMs = nowMs,
                                rawOutbox = rawOutbox,
                                linkLedger = linkLedger,
                                biohackStore = biohackStore,
                                cacheDir = app.cacheDir,
                                filesDir = app.filesDir,
                                historyOffloadLedger = offloadLedger,
                                coldCompactionProvider = coldCompactionProviderFor(app, nowMs),
                                coreIntegrityProvider = {
                                    if (!CoreRuntime.available) null
                                    else {
                                        CoreRead.open(app)
                                        val check = CoreIntegrity.check(checkpoint = true)
                                        if (check != null) {
                                            DbMaintenanceResult(
                                                dbName = "noop-core.sqlite",
                                                quickCheckOk = check.ok,
                                                quickCheckMessage = check.integrity,
                                                walCheckpointed = check.walCheckpointed,
                                                optimized = true,
                                                sizeBytes = GooseMaintenanceEngine.measureCoreDbBytes(app.filesDir),
                                            )
                                        } else {
                                            null
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
    }
}
