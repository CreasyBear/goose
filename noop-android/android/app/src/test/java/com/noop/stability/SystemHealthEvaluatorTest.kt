package com.noop.stability

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemHealthEvaluatorTest {

    private val nowMs = 1_800_000_000_000L
    private val hourMs = 3_600_000L

    private fun healthyInput() = SystemHealthInput(
        nowMs = nowMs,
        lastHistorySyncAtSec = (nowMs - 2 * hourMs) / 1000L,
        bluetoothEnabled = true,
        hasPairedStrap = true,
        dbQuickCheckOk = true,
        combinedDbBytes = 42L * 1024L * 1024L,
        freeDiskBytes = 4_096L * 1024L * 1024L,
        backupAutoEnabled = true,
        backupFolderArmed = true,
        lastBackupMs = nowMs - 6 * hourMs,
        lastCrashPresent = false,
        safeModeActive = false,
        batteryOptimizationExempt = true,
        blePermissionsGranted = true,
        notificationsGranted = true,
        lastMaintenanceAtMs = nowMs - 4 * hourMs,
        historyAckEnabled = true,
    )

    private fun statusOf(report: SystemHealthReport, id: HealthCheckId): HealthStatus =
        report.checks.first { it.id == id }.status

    @Test
    fun `all-green healthy system reports OK across all checks`() {
        val report = SystemHealthEvaluator.evaluate(healthyInput())
        assertEquals(HealthStatus.OK, report.overall)
        report.checks.forEach { assertEquals(it.title, HealthStatus.OK, it.status) }
    }

    @Test
    fun `sync stall over 18h warns only when Bluetooth is ON and strap is paired`() {
        val staleSyncSec = (nowMs - 19 * hourMs) / 1000L

        val btOn = SystemHealthEvaluator.evaluate(
            healthyInput().copy(lastHistorySyncAtSec = staleSyncSec, bluetoothEnabled = true, hasPairedStrap = true),
        )
        assertEquals(HealthStatus.WARN, statusOf(btOn, HealthCheckId.SYNC_FRESHNESS))
        assertEquals(HealthStatus.WARN, btOn.overall)

        val btOff = SystemHealthEvaluator.evaluate(
            healthyInput().copy(lastHistorySyncAtSec = staleSyncSec, bluetoothEnabled = false, hasPairedStrap = true),
        )
        assertEquals(HealthStatus.OK, statusOf(btOff, HealthCheckId.SYNC_FRESHNESS))

        val unpaired = SystemHealthEvaluator.evaluate(
            healthyInput().copy(lastHistorySyncAtSec = null, bluetoothEnabled = true, hasPairedStrap = false),
        )
        assertEquals(HealthStatus.OK, statusOf(unpaired, HealthCheckId.SYNC_FRESHNESS))
    }

    @Test
    fun `backup freshness warns when unarmed or stale over 48h`() {
        val unarmed = SystemHealthEvaluator.evaluate(healthyInput().copy(backupFolderArmed = false))
        val backupItem = unarmed.checks.first { it.id == HealthCheckId.BACKUP_FRESHNESS }
        assertEquals(HealthStatus.WARN, backupItem.status)
        assertEquals("Not configured", backupItem.summary)
        assertEquals("Set Up Backup", backupItem.actionHint)

        val stale = SystemHealthEvaluator.evaluate(healthyInput().copy(lastBackupMs = nowMs - 49 * hourMs))
        assertEquals(HealthStatus.WARN, statusOf(stale, HealthCheckId.BACKUP_FRESHNESS))
    }

    @Test
    fun `low disk warns under 200 MB and goes CRITICAL under 50 MB`() {
        val low = SystemHealthEvaluator.evaluate(healthyInput().copy(freeDiskBytes = 150L * 1024L * 1024L))
        assertEquals(HealthStatus.WARN, statusOf(low, HealthCheckId.DB_INTEGRITY_STORAGE))

        val critical = SystemHealthEvaluator.evaluate(healthyInput().copy(freeDiskBytes = 30L * 1024L * 1024L))
        assertEquals(HealthStatus.CRITICAL, statusOf(critical, HealthCheckId.DB_INTEGRITY_STORAGE))
        assertEquals(HealthStatus.CRITICAL, critical.overall)
    }

    @Test
    fun `database quick_check failure elevates overall health to CRITICAL`() {
        val report = SystemHealthEvaluator.evaluate(healthyInput().copy(dbQuickCheckOk = false))
        assertEquals(HealthStatus.CRITICAL, statusOf(report, HealthCheckId.DB_INTEGRITY_STORAGE))
        assertEquals(HealthStatus.CRITICAL, report.overall)
    }

    @Test
    fun `restricted battery optimization surfaces OS readiness WARN`() {
        val report = SystemHealthEvaluator.evaluate(healthyInput().copy(batteryOptimizationExempt = false))
        val osItem = report.checks.first { it.id == HealthCheckId.OS_READINESS }
        assertEquals(HealthStatus.WARN, osItem.status)
        assertEquals("Enable Unrestricted", osItem.actionHint)
        assertEquals(HealthStatus.WARN, report.overall)
    }

    @Test
    fun `safe mode is CRITICAL while isolated previous crash is WARN`() {
        val crashOnly = SystemHealthEvaluator.evaluate(healthyInput().copy(lastCrashPresent = true, safeModeActive = false))
        assertEquals(HealthStatus.WARN, statusOf(crashOnly, HealthCheckId.CRASH_SAFE_MODE))

        val safeMode = SystemHealthEvaluator.evaluate(healthyInput().copy(lastCrashPresent = true, safeModeActive = true))
        assertEquals(HealthStatus.CRITICAL, statusOf(safeMode, HealthCheckId.CRASH_SAFE_MODE))
        assertEquals(HealthStatus.CRITICAL, safeMode.overall)
    }
}
