package com.noop.stability

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.noop.CrashCapture
import com.noop.ble.BackgroundHealth
import com.noop.ui.BackupSync
import com.noop.ui.BackupSyncPrefs
import com.noop.prefs.NoopPrefs
import java.util.Locale

enum class HealthStatus {
    OK,
    WARN,
    CRITICAL,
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
)

data class SystemHealthReport(
    val overall: HealthStatus,
    val checks: List<HealthCheckItem>,
    val combinedDbMb: Double,
    val freeDiskMb: Double,
    val lastMaintenanceAtMs: Long?,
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
        return SystemHealthReport(
            overall = overall,
            checks = checks,
            combinedDbMb = dbMb,
            freeDiskMb = freeMb,
            lastMaintenanceAtMs = input.lastMaintenanceAtMs,
        )
    }

    private fun evaluateSync(input: SystemHealthInput): HealthCheckItem {
        if (!input.hasPairedStrap) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.OK,
                summary = "No strap paired yet",
                detail = "Pair your WHOOP MG strap in Strap Hub when ready.",
            )
        }
        if (!input.bluetoothEnabled) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.OK,
                summary = "Bluetooth off",
                detail = "Sync freshness alerts pause while Bluetooth is disabled.",
            )
        }
        if (!input.historyAckEnabled) {
            val peekDetail = input.lastHistoryPeekAtSec?.takeIf { it > 0L }?.let { peekSec ->
                val ageMs = (input.nowMs - peekSec * 1000L).coerceAtLeast(0L)
                val hours = ageMs / 3_600_000L
                val ago = if (hours == 0L) "< 1h ago" else "${hours}h ago"
                "History acknowledgement (ACK 23) is off; last peek was $ago."
            } ?: "History acknowledgement (ACK 23) is off; Goose peeks without draining strap history."
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.OK,
                summary = "Peek only (ACK off)",
                detail = peekDetail,
            )
        }
        val peekSec = input.lastHistoryPeekAtSec ?: 0L
        if (peekSec > 0L && peekSec >= (input.lastHistorySyncAtSec ?: 0L)) {
            return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.OK,
                summary = "Last transfer was a peek",
                detail = "No later ACK-mode history sync has completed.",
            )
        }
        val lastSec = input.lastHistorySyncAtSec?.takeIf { it > 0L }
            ?: return HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.WARN,
                summary = "No history sync yet",
                detail = "Bluetooth is on and a strap is paired, but no history sync has completed.",
                actionHint = "Open Strap Hub",
            )
        val ageMs = (input.nowMs - lastSec * 1000L).coerceAtLeast(0L)
        val hours = ageMs / 3_600_000L
        return if (ageMs > SYNC_STALE_MS) {
            HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.WARN,
                summary = "Stale (${hours}h ago)",
                detail = "Last history sync was over 18 hours ago while Bluetooth is on.",
                actionHint = "Sync in Strap Hub",
            )
        } else {
            val label = if (hours == 0L) "< 1h ago" else "${hours}h ago"
            HealthCheckItem(
                id = HealthCheckId.SYNC_FRESHNESS,
                title = "Sync Freshness",
                status = HealthStatus.OK,
                summary = "Synced $label",
                detail = "Strap history sync is within the 18-hour freshness window.",
            )
        }
    }

    private fun evaluateDbAndStorage(
        input: SystemHealthInput,
        dbMb: Double,
        freeMb: Double,
    ): HealthCheckItem {
        val dbLabel = String.format(Locale.US, "%.1f MB", dbMb)
        val freeLabel = String.format(Locale.US, "%.0f MB", freeMb)
        return when {
            input.dbQuickCheckOk == false -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database & Storage",
                status = HealthStatus.CRITICAL,
                summary = "Integrity check failed",
                detail = "PRAGMA quick_check failed ($dbLabel DB · $freeLabel free). Export a local backup immediately.",
                actionHint = "Open Local Backup",
            )
            input.freeDiskBytes < CRITICAL_FREE_DISK_BYTES -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database & Storage",
                status = HealthStatus.CRITICAL,
                summary = "Critical storage ($freeLabel free)",
                detail = "Under 50 MB free ($dbLabel DB). Free phone storage to prevent write stalls.",
            )
            input.freeDiskBytes < WARN_FREE_DISK_BYTES -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database & Storage",
                status = HealthStatus.WARN,
                summary = "Low storage ($freeLabel free)",
                detail = "Under 200 MB free ($dbLabel DB). Consider clearing space on device.",
            )
            input.dbQuickCheckOk == null -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database & Storage",
                status = HealthStatus.OK,
                summary = "$dbLabel DB · $freeLabel free",
                detail = "Daily charging maintenance has not run yet; tap Run Check to verify now.",
            )
            else -> HealthCheckItem(
                id = HealthCheckId.DB_INTEGRITY_STORAGE,
                title = "Database & Storage",
                status = HealthStatus.OK,
                summary = "OK · $dbLabel DB · $freeLabel free",
                detail = "SQLite quick_check passed and free storage is above the 200 MB floor.",
            )
        }
    }

    private fun evaluateBackup(input: SystemHealthInput): HealthCheckItem {
        if (!input.backupAutoEnabled || !input.backupFolderArmed) {
            return HealthCheckItem(
                id = HealthCheckId.BACKUP_FRESHNESS,
                title = "Local Backup",
                status = HealthStatus.WARN,
                summary = "Not configured",
                detail = "Pick an offline folder in Local Backup & Export to enable daily snapshots.",
                actionHint = "Set Up Backup",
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
                title = "Local Backup",
                status = HealthStatus.WARN,
                summary = "Backup stale (> 48h)",
                detail = detail,
                actionHint = "Open Local Backup",
            )
        } else {
            val hours = ((input.nowMs - input.lastBackupMs).coerceAtLeast(0L)) / 3_600_000L
            HealthCheckItem(
                id = HealthCheckId.BACKUP_FRESHNESS,
                title = "Local Backup",
                status = HealthStatus.OK,
                summary = if (hours == 0L) "Fresh (< 1h ago)" else "Fresh (${hours}h ago)",
                detail = "Local folder backup is armed and within the 48-hour window.",
            )
        }
    }

    private fun evaluateCrashAndSafeMode(input: SystemHealthInput): HealthCheckItem = when {
        input.safeModeActive -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability & Safe Mode",
            status = HealthStatus.CRITICAL,
            summary = "Safe Mode active",
            detail = "Repeated crashes detected within 60s. Background workers paused until you exit Safe Mode.",
            actionHint = "Exit Safe Mode",
        )
        input.lastCrashPresent -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability & Safe Mode",
            status = HealthStatus.WARN,
            summary = "Crash log recorded",
            detail = "A previous crash trace is stored locally for offline inspection.",
            actionHint = "View Crash Log",
        )
        else -> HealthCheckItem(
            id = HealthCheckId.CRASH_SAFE_MODE,
            title = "Stability & Safe Mode",
            status = HealthStatus.OK,
            summary = "Normal",
            detail = "No crashes recorded; crash-loop guard is armed.",
        )
    }

    private fun evaluateOsReadiness(input: SystemHealthInput): HealthCheckItem = when {
        !input.blePermissionsGranted -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS Readiness",
            status = HealthStatus.WARN,
            summary = "BLE permissions missing",
            detail = "Grant Bluetooth permissions so Goose can connect to your strap.",
            actionHint = "Open App Settings",
        )
        !input.batteryOptimizationExempt -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS Readiness",
            status = HealthStatus.WARN,
            summary = "Battery restricted",
            detail = "Android battery optimization may stop overnight strap collection.",
            actionHint = "Enable Unrestricted",
        )
        !input.notificationsGranted -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS Readiness",
            status = HealthStatus.WARN,
            summary = "Notifications off",
            detail = "Enable notifications for the foreground strap status & smart alarm.",
            actionHint = "Open App Settings",
        )
        else -> HealthCheckItem(
            id = HealthCheckId.OS_READINESS,
            title = "OS Readiness",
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
        connected: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        lastHistoryPeekAtSec: Long? = null,
    ): SystemHealthReport {
        val app = context.applicationContext
        val snapshot = GooseMaintenanceEngine.readSnapshot(app.filesDir)
        val btAdapter = runCatching {
            (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        val btEnabled = btAdapter?.isEnabled == true
        val effectiveSyncSec = lastHistorySyncAtSec?.takeIf { it > 0L }
        val effectivePeekSec = lastHistoryPeekAtSec?.takeIf { it > 0L }
        val ackEnabled = runCatching { NoopPrefs.historyAckEnabled(app) }.getOrDefault(false)
        val hasPairedStrap = connected ||
            effectiveSyncSec != null ||
            effectivePeekSec != null ||
            !NoopPrefs.of(app).getString(NoopPrefs.KEY_LAST_DEVICE_ADDR, null).isNullOrBlank() ||
            !NoopPrefs.of(app).getString("noop.selectedWhoopModel", null).isNullOrBlank()

        val bleGranted = hasBlePermissions(app)
        val notifGranted = runCatching {
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        }.getOrDefault(true)

        val input = SystemHealthInput(
            nowMs = nowMs,
            lastHistorySyncAtSec = effectiveSyncSec,
            bluetoothEnabled = btEnabled,
            hasPairedStrap = hasPairedStrap,
            dbQuickCheckOk = snapshot?.allDbIntegrityOk,
            combinedDbBytes = GooseMaintenanceEngine.measureAllKnownDbBytes(app),
            freeDiskBytes = GooseMaintenanceEngine.availableDiskBytes(app.filesDir),
            backupAutoEnabled = runCatching { BackupSyncPrefs.autoEnabled(app) }.getOrDefault(false),
            backupFolderArmed = runCatching { BackupSyncPrefs.treeUri(app) != null }.getOrDefault(false),
            lastBackupMs = runCatching { BackupSyncPrefs.lastBackupMs(app) }.getOrDefault(0L),
            lastCrashPresent = CrashCapture.lastCrash(app) != null,
            safeModeActive = CrashCapture.isSafeMode(app),
            batteryOptimizationExempt = runCatching { BackgroundHealth.isBatteryExempt(app) }.getOrDefault(false),
            blePermissionsGranted = bleGranted,
            notificationsGranted = notifGranted,
            lastMaintenanceAtMs = snapshot?.capturedAtMs,
            historyAckEnabled = ackEnabled,
            lastHistoryPeekAtSec = effectivePeekSec,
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
