package com.noop.ui.goose


import com.noop.ui.device.GooseStrapHistory
import com.noop.ble.Backfiller
import com.noop.ble.WhoopBleClient
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.OffloadSummary
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthEvaluator
import com.noop.stability.SystemHealthInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guarantees that across every peek-mode surface (summary text, Strap Hub LAST PEEK row,
 * empty/stale/future banners, and System Health), a peek session NEVER displays "History synced"
 * or "Synced...".
 */
class PeekNeverSaysHistorySyncedTest {

    @Test
    fun allPeekSurfacesAvoidSyncedCopy() {
        val nowSec = 1_760_005_000L
        val peekAttempt = OffloadAttempt(
            id = 1L,
            deviceKey = "dev_peek",
            sessionSeq = 1,
            trigger = "manual",
            family = "whoop5",
            mode = OffloadMode.PEEK,
            startedAtMs = (nowSec - 120L) * 1000L,
            endedAtMs = (nowSec - 60L) * 1000L,
            end = OffloadEnd.STRAP_ENDED,
            backlogPagesBefore = 80L,
            backlogPagesAfter = 80L,
            estMinBefore = 12L,
            estMinAfter = 12L,
            recordsDecoded = 50,
            chunks = 1,
            acksSent = 0,
            summary = OffloadSummary.formatPeek(50, 80L, 12L, 80L, 12L),
        )

        val row = GooseStrapHistory.lastSyncOrPeekRow(
            lastAttempt = peekAttempt,
            lastSyncAt = null,
            lastPeekAt = nowSec - 60L,
            ackEnabled = false,
            syncChunks = 0,
            decodedChunks = 1,
            nowSec = nowSec,
        )
        assertEquals("LAST PEEK", row.key)
        assertTrue(row.value.startsWith("Peeked"))

        val readout = GooseStrapHistory.readout(peekAttempt, null)
        val banners = listOfNotNull(
            Backfiller.staleRecordBanner(nowSec - 10L * 86_400L, nowSec, ackMode = false),
            Backfiller.noFlashCursorBanner(ackMode = false),
            Backfiller.noSensorRecordsBanner(ackMode = false),
            WhoopBleClient.futureDatedStrapBanner(nowSec + 10L * 86_400L, nowSec, ackMode = false),
            readout.peekFooter,
            row.key,
            row.value,
        )
        for (text in banners) {
            assertFalse("Peek copy must never say 'History synced': $text", text.contains("History synced", ignoreCase = true))
            assertFalse("Peek copy must never say 'Synced': $text", text.contains("Synced", ignoreCase = true))
        }

        // SystemHealthEvaluator with ACK off reports OK "Peek only (ACK off)", never stale or "Synced".
        val report = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                nowMs = nowSec * 1000L,
                lastHistorySyncAtSec = null,
                bluetoothEnabled = true,
                hasPairedStrap = true,
                dbQuickCheckOk = true,
                combinedDbBytes = 10L * 1024L * 1024L,
                freeDiskBytes = 1024L * 1024L * 1024L,
                backupAutoEnabled = true,
                backupFolderArmed = true,
                lastBackupMs = (nowSec - 3600L) * 1000L,
                lastCrashPresent = false,
                safeModeActive = false,
                batteryOptimizationExempt = true,
                blePermissionsGranted = true,
                notificationsGranted = true,
                historyAckEnabled = false,
                lastHistoryPeekAtSec = nowSec - 60L,
            ),
        )
        val syncItem = report.checks.first { it.id == HealthCheckId.SYNC_FRESHNESS }
        assertEquals(HealthStatus.OK, syncItem.status)
        assertEquals("Peek only (ACK off)", syncItem.summary)
        assertFalse(syncItem.summary.contains("Synced", ignoreCase = true))
        assertFalse(syncItem.detail.contains("History synced", ignoreCase = true))
    }

    @Test
    fun laterPeekTakesPrecedenceWithoutErasingTheHistoricalSyncFact() {
        val live = com.noop.ble.LiveState(lastSyncAt = 100L, lastPeekAt = 200L)
        assertEquals(100L, live.lastSyncAt)
        assertTrue(live.peekIsLatest)
        assertEquals(null, live.syncAtForStatus)
        val laterAck = live.copy(lastSyncAt = 300L)
        assertFalse(laterAck.peekIsLatest)
        assertEquals(300L, laterAck.syncAtForStatus)
    }
}
