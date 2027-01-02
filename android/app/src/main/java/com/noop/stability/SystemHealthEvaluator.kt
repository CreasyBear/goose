package com.noop.stability

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.noop.CrashCapture
import com.noop.CrashLog
import com.noop.ble.BackgroundHealth
import com.noop.data.BackupSync
import com.noop.data.BackupSyncPrefs
import com.noop.prefs.NoopPrefs
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.tellStrapCost
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.domain.GooseLogic

enum class HealthStatus {
    OK,
    WARN,
    CRITICAL,
}

/**
 * Separates strap contact/sampling health from durable offline history drain freshness (`R1-02` / `P0-2`).
 * History acknowledgement stays opt-in by default; PEEK-only mode is reported honestly instead of `OK`.
 */
enum class DrainFreshnessStatus {
    NOT_APPLICABLE,
    DRAINING_FRESH,
    PEEK_ONLY,
    NOT_DRAINING,
    STALE,
}

enum class HealthCheckId {
    SYNC_FRESHNESS,
    DB_INTEGRITY_STORAGE,
    BACKUP_FRESHNESS,
    CRASH_SAFE_MODE,
    OS_READINESS,
}

data class HealthCheckItem(
    val id: HealthCheckId,
    val title: String,
    val status: HealthStatus,
    val summary: String,
    val detail: String,
    val actionHint: String? = null,
    val drainFreshness: DrainFreshnessStatus? = null,
)

data class SystemHealthInput(
    val nowMs: Long,
    val lastHistorySyncAtSec: Long?,
    val bluetoothEnabled: Boolean,
    val hasPairedStrap: Boolean,
    val dbQuickCheckOk: Boolean?,
    val combinedDbBytes: Long,
    val freeDiskBytes: Long,
    val backupAutoEnabled: Boolean,
    val backupFolderArmed: Boolean,
    val lastBackupMs: Long,
    val lastCrashPresent: Boolean,
    val safeModeActive: Boolean,
    val batteryOptimizationExempt: Boolean,
    val blePermissionsGranted: Boolean,
    val notificationsGranted: Boolean,
    val lastMaintenanceAtMs: Long? = null,
    val historyAckEnabled: Boolean = false,
    val lastHistoryPeekAtSec: Long? = null,
    val scoringPending: Boolean = false,
    val scoringPendingReason: String? = null,
    val linkStatus: com.noop.ble.control.StrapOperationalTruth.Status? = null,
)

data class SystemHealthReport(
    val overall: HealthStatus,
    val checks: List<HealthCheckItem>,
    val combinedDbMb: Double,
    val freeDiskMb: Double,
    val lastMaintenanceAtMs: Long?,
    val drainFreshness: DrainFreshnessStatus = DrainFreshnessStatus.NOT_APPLICABLE,
    val contactHealth: HealthStatus = HealthStatus.OK,
    val scoringPending: Boolean = false,
)

/**
 * Pure, deterministic evaluator for Goose's System Health card (Item #24, Part 4).
 */
object SystemHealthEvaluator {
    const val SYNC_STALE_MS: Long = 18L * 3_600_000L
    const val BACKUP_STALE_MS: Long = 48L * 3_600_000L
    const val WARN_FREE_DISK_BYTES: Long = GooseMaintenanceEngine.MIN_FREE_DISK_BYTES
    const val CRITICAL_FREE_DISK_BYTES: Long = GooseMaintenanceEngine.CRITICAL_FREE_DISK_BYTES

    private const val BYTES_PER_MB = 1024.0 * 1024.0

    fun evaluate(input: SystemHealthInput): SystemHealthReport {
        val dbMb = input.combinedDbBytes.coerceAtLeast(0L) / BYTES_PER_MB
        val freeMb = input.freeDiskBytes.coerceAtLeast(0L) / BYTES_PER_MB

        val syncCheck = evaluateSync(input)
        val dbCheck = evaluateDbAndStorage(input, dbMb, freeMb)
        val backupCheck = evaluateBackup(input)
        val crashCheck = evaluateCrashAndSafeMode(input)
        val osCheck = evaluateOsReadiness(input)

        val checks = listOf(syncCheck, dbCheck, backupCheck, crashCheck, osCheck)
        val overall = checks.maxOfOrNull { it.status } ?: HealthStatus.OK
        val contactHealth = evaluateContactHealth(input)
        return SystemHealthReport(
            overall = overall,
            checks = checks,
            combinedDbMb = dbMb,
            freeDiskMb = freeMb,
            lastMaintenanceAtMs = input.lastMaintenanceAtMs,
            drainFreshness = syncCheck.drainFreshness ?: DrainFreshnessStatus.NOT_APPLICABLE,
            contactHealth = contactHealth,
            scoringPending = input.scoringPending,
        )
    }

    private fun evaluateContactHealth(input: SystemHealthInput): HealthStatus {
        if (!input.hasPairedStrap || !input.bluetoothEnabled) return HealthStatus.OK
        val freshestContactSec = maxOf(
            input.lastHistorySyncAtSec ?: 0L,
            input.lastHistoryPeekAtSec ?: 0L,
        )
        if (freshestContactSec <= 0L) return HealthStatus.WARN
        val ageMs = (input.nowMs - freshestContactSec * 1000L).coerceAtLeast(0L)
        return if (ageMs > SYNC_STALE_MS) HealthStatus.WARN else HealthStatus.OK
    }

    private fun evaluateSync(input: SystemHealthInput): HealthCheckItem {
        val drain = evaluateDrain(input)
        val status = input.linkStatus?.takeIf { input.hasPairedStrap } ?: return drain
        return drain.copy(detail = status.reason + " " + drain.detail)
    }

    private fun evaluateDrain(input: SystemHealthInput): HealthCheckItem {
        if (!input.hasPairedStrap) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.OK,
                summary = "No strap paired yet",
                detail = "Pair your strap in Strap hub when ready.",
                drainFreshness = DrainFreshnessStatus.NOT_APPLICABLE,
            )
        }
        if (!input.bluetoothEnabled) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.OK,
                summary = "Bluetooth off",
                detail = "Sync freshness alerts pause while Bluetooth is disabled.",
                drainFreshness = DrainFreshnessStatus.NOT_APPLICABLE,
            )
        }
        if (!input.historyAckEnabled) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.WARN,
                summary = "Peek only (not draining)",
                detail = GooseFormatter.tellStrapCost(on = false),
                // The choice stands there, and only while it is offered.
                actionHint = "Open Strap hub".takeIf { NoopPrefs.historyAckOffered },
                drainFreshness = DrainFreshnessStatus.PEEK_ONLY,
            )
        }
        val peekSec = input.lastHistoryPeekAtSec ?: 0L
        if (peekSec > 0L && peekSec >= (input.lastHistorySyncAtSec ?: 0L)) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.WARN,
                summary = "Last transfer was a peek (not draining)",
                detail = "No later acknowledged history drain has completed since the last peek.",
                actionHint = "Open Strap hub",
                drainFreshness = DrainFreshnessStatus.NOT_DRAINING,
            )
        }
        val lastSec = input.lastHistorySyncAtSec?.takeIf { it > 0L }
            ?: return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.WARN,
                summary = "No history sync yet",
                detail = "Bluetooth is on and a strap is paired, but no history sync has completed.",
                actionHint = "Open Strap hub",
                drainFreshness = DrainFreshnessStatus.NOT_DRAINING,
            )
        val ageMs = (input.nowMs - lastSec * 1000L).coerceAtLeast(0L)
        val hours = ageMs / 3_600_000L
        return if (ageMs > SYNC_STALE_MS) {
            HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.WARN,
                summary = "Stale (${hours}h ago)",
                detail = "Last history sync was over 18 hours ago while Bluetooth is on.",
                actionHint = "Sync in Strap hub",
                drainFreshness = DrainFreshnessStatus.STALE,
            )
        } else if (input.scoringPending) {
            val label = if (hours == 0L) "< 1h ago" else "${hours}h ago"
            val reason = input.scoringPendingReason?.let { " ($it)" }.orEmpty()
            HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.WARN,
                summary = "Synced $label, scoring pending",
                detail = "History drained $label, but scoring is still pending$reason and will catch up in foreground.",
                actionHint = "Open Strap hub",
                drainFreshness = DrainFreshnessStatus.DRAINING_FRESH,
            )
        } else {
            val label = if (hours == 0L) "< 1h ago" else "${hours}h ago"
            HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync freshness",
                status = HealthStatus.OK,
                summary = "Synced $label",
                detail = "Strap history sync is within the 18-hour freshness window.",
                drainFreshness = DrainFreshnessStatus.DRAINING_FRESH,
            )
        }
    }

    private fun evaluateDbAndStorage(
        input: SystemHealthInput,
        dbMb: Double,
        freeMb: Double,
    ): HealthCheckItem {
        val dbLabel = GooseLogic.formatStorageMb(dbMb)
        val freeLabel = GooseLogic.formatStorageMb(freeMb)
        return when {
            input.dbQuickCheckOk == false -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database and storage",
                status = HealthStatus.CRITICAL,
                summary = "Integrity check failed",
                detail = "PRAGMA quick_check failed (${GooseLogic.formatDbStorageSummary(dbMb, freeMb)}). Export a local backup immediately.",
                actionHint = "Open local backup",
            )
            input.freeDiskBytes < CRITICAL_FREE_DISK_BYTES -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database and storage",
                status = HealthStatus.CRITICAL,
                summary = "Critical storage ($freeLabel free)",
                detail = "Under 50 MB free ($dbLabel DB). Free phone storage to prevent write stalls.",
            )
            input.freeDiskBytes < WARN_FREE_DISK_BYTES -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database and storage",
                status = HealthStatus.WARN,
                summary = "Low storage ($freeLabel free)",
                detail = "Under 200 MB free ($dbLabel DB). Consider clearing space on device.",
            )
            input.dbQuickCheckOk == null -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database and storage",
                status = HealthStatus.OK,
                summary = GooseLogic.formatDbStorageSummary(dbMb, freeMb),
                detail = "Daily charging maintenance has not run yet; tap Run check to verify now.",
            )
            else -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database and storage",
                status = HealthStatus.OK,
                summary = GooseLogic.formatDbStorageSummary(dbMb, freeMb),
                detail = "SQLite quick_check passed and free storage is above the 200 MB floor.",
            )
        }
    }

    private fun evaluateBackup(input: SystemHealthInput): HealthCheckItem {
        // The sample is in no backup, so none is missing and nothing asks for one.
        if (inSample()) {
            return HealthCheckItem(HealthCheckId.BACKUP_FRESHNESS, "Local backup", HealthStatus.OK, NOT_IN_SAMPLE, NOT_IN_SAMPLE)
        }
        if (!input.backupAutoEnabled || !input.backupFolderArmed) {
            return HealthCheckItem(
                id = HealthCheckId.BACKUP_FRESHNESS,
                title = "Local backup",
                status = HealthStatus.WARN,
                summary = "Not configured",
                detail = "Pick an offline folder in Local backup to enable daily snapshots.",
                actionHint = "Set up backup",
            )
        }
        val stale = BackupSync.isBackupStale(
            lastBackupMs = input.lastBackupMs,
            nowMs = input.nowMs,
            thresholdMs = BACKUP_STALE_MS,
        )
        return if (stale) {
            val detail = if (input.lastBackupMs <= 0L) {
                "Auto-backup is armed, but no snapshot has completed yet."
            } else {
                val hours = ((input.nowMs - input.lastBackupMs).coerceAtLeast(0L)) / 3_600_000L
                "Last local folder snapshot was ${hours}h ago (> 48h threshold)."
            }
            HealthCheckItem(
                id = HealthCheckId.BACKUP_FRESHNESS,
                title = "Local backup",
                status = HealthStatus.WARN,
                summary = "Backup stale (> 48h)",
                detail = detail,
                actionHint = "Open local backup",
            )
        } else {
            val hours = ((input.nowMs - input.lastBackupMs).coerceAtLeast(0L)) / 3_600_000L
            HealthCheckItem(
                id = HealthCheckId.BACKUP_FRESHNESS,
                title = "Local backup",
                status = HealthStatus.OK,
                summary = if (hours == 0L) "Fresh (< 1h ago)" else "Fresh (${hours}h ago)",
                detail = "Local folder backup is armed and within the 48-hour window.",
            )
        }
    }

    private fun evaluateCrashAndSafeMode(input: SystemHealthInput): HealthCheckItem = when {
        input.safeModeActive -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability and safe mode",
            status = HealthStatus.CRITICAL,
            summary = "Safe mode active",
            detail = "Repeated crashes detected within 60s. Background workers paused until you exit safe mode.",
            actionHint = "Exit safe mode",
        )
        input.lastCrashPresent -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability and safe mode",
            status = HealthStatus.WARN,
            summary = "Crash log recorded",
            detail = "A previous crash trace is stored locally for offline inspection.",
            actionHint = "View crash log",
        )
        else -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability and safe mode",
            status = HealthStatus.OK,
            summary = "Normal",
            detail = "No crashes recorded; crash-loop guard is armed.",
        )
    }

    private fun evaluateOsReadiness(input: SystemHealthInput): HealthCheckItem = when {
        !input.blePermissionsGranted -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS readiness",
            status = HealthStatus.WARN,
            summary = "BLE permissions missing",
            detail = "Grant Bluetooth permissions so Goose can connect to your strap.",
            actionHint = "Open app settings",
        )
        !input.batteryOptimizationExempt -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS readiness",
            status = HealthStatus.WARN,
            summary = "Battery restricted",
            detail = "Android battery optimization may stop overnight strap collection.",
            actionHint = "Enable unrestricted",
        )
        !input.notificationsGranted -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS readiness",
            status = HealthStatus.WARN,
            summary = "Notifications off",
            detail = "Enable notifications for the foreground strap status & smart alarm.",
            actionHint = "Open app settings",
        )
        else -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS readiness",
            status = HealthStatus.OK,
            summary = "Ready",
            detail = "Battery optimization unrestricted; BLE and notification permissions granted.",
        )
    }
}

/**
 * Off-main-thread Android collector feeding [SystemHealthEvaluator] without duplicating any
 * existing check logic (`BackgroundHealth`, `BackupSyncPrefs`, `CrashCapture`, `GooseMaintenanceEngine`).
 */
object SystemHealthProbe {
    fun collect(
        context: Context,
        lastHistorySyncAtSec: Long?,
        /** By the list of devices, like every page that says "paired". */
        paired: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        lastHistoryPeekAtSec: Long? = null,
        /** What a run of the maintenance just returned. Without it, what the last one wrote down. */
        snapshot: SystemHealthSnapshot? = null,
    ): SystemHealthReport {
        val app = context.applicationContext
        val maintenance = snapshot ?: GooseMaintenanceEngine.readSnapshot(app.filesDir)
        val btAdapter = runCatching {
            (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        val btEnabled = btAdapter?.isEnabled == true
        val effectiveSyncSec = lastHistorySyncAtSec?.takeIf { it > 0L }
        val effectivePeekSec = lastHistoryPeekAtSec?.takeIf { it > 0L }
        val ackEnabled = runCatching { NoopPrefs.historyAckEnabled(app) }.getOrDefault(false)
        val bleGranted = hasBlePermissions(app)
        val notifGranted = runCatching {
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        }.getOrDefault(true)

        val input = SystemHealthInput(
            nowMs = nowMs,
            lastHistorySyncAtSec = effectiveSyncSec,
            bluetoothEnabled = btEnabled,
            linkStatus = (app as? com.noop.NoopApplication)
                ?.takeIf { it.isBleInitialized() && !com.noop.sample.inSample() }
                ?.ble?.strapOperationalTruth?.value,
            hasPairedStrap = paired,
            dbQuickCheckOk = maintenance?.allDbIntegrityOk,
            combinedDbBytes = GooseMaintenanceEngine.measureAllKnownDbBytes(app),
            freeDiskBytes = GooseMaintenanceEngine.availableDiskBytes(app.filesDir),
            backupAutoEnabled = runCatching { BackupSyncPrefs.autoEnabled(app) }.getOrDefault(false),
            backupFolderArmed = runCatching { BackupSyncPrefs.treeUri(app) != null }.getOrDefault(false),
            lastBackupMs = runCatching { BackupSyncPrefs.lastBackupMs(app) }.getOrDefault(0L),
            // One that cannot be read is a crash too.
            lastCrashPresent = CrashCapture.read(app) != CrashLog.None,
            safeModeActive = CrashCapture.isSafeMode(app),
            batteryOptimizationExempt = runCatching { BackgroundHealth.isBatteryExempt(app) }.getOrDefault(false),
            blePermissionsGranted = bleGranted,
            notificationsGranted = notifGranted,
            lastMaintenanceAtMs = maintenance?.capturedAtMs,
            historyAckEnabled = ackEnabled,
            lastHistoryPeekAtSec = effectivePeekSec,
            scoringPending = runCatching {
                val activeDevice = (app as? com.noop.NoopApplication)?.activeDeviceId ?: NoopPrefs.DEFAULT_SCORING_DEVICE_ID
                NoopPrefs.hasPendingScoringDebt(app, activeDevice)
            }.getOrDefault(false),
            scoringPendingReason = runCatching {
                val activeDevice = (app as? com.noop.NoopApplication)?.activeDeviceId ?: NoopPrefs.DEFAULT_SCORING_DEVICE_ID
                NoopPrefs.scoringPendingReason(app, activeDevice)
            }.getOrNull(),
        )
        return SystemHealthEvaluator.evaluate(input)
    }

    private fun hasBlePermissions(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }.getOrDefault(false)
}
