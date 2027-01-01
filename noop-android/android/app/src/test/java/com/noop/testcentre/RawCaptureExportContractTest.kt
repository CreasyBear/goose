package com.noop.testcentre

import android.app.Application
import android.content.Context
import com.noop.mgcore.ImuHeaderCorrupt
import com.noop.mgcore.ImuPayload
import com.noop.protocol.Whoop5RawImu
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class RawCaptureExportContractTest {

    private fun syntheticImuFrame(
        baseTs: Long,
        ax0: Int = 4096,
        ay1: Int = -2048,
        az2: Int = 1024,
        gx3: Int = 328,
        gy99: Int = -328,
        gz50: Int = 512,
    ): ByteArray {
        val f = ByteArray(Whoop5RawImu.bufferLength)
        f[8] = 0x2F.toByte()
        fun putU16(o: Int, v: Int) {
            f[o] = (v and 0xFF).toByte()
            f[o + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun putI16(o: Int, v: Int) = putU16(o, if (v < 0) v + 65_536 else v)
        fun putU32(o: Int, v: Long) {
            f[o] = (v and 0xFFL).toByte()
            f[o + 1] = ((v shr 8) and 0xFFL).toByte()
            f[o + 2] = ((v shr 16) and 0xFFL).toByte()
            f[o + 3] = ((v shr 24) and 0xFFL).toByte()
        }
        putU16(24, Whoop5RawImu.sampleCount)
        putU16(630, Whoop5RawImu.sampleCount)
        putU32(15, baseTs)
        putI16(28 + 2 * 0, ax0)
        putI16(228 + 2 * 1, ay1)
        putI16(428 + 2 * 2, az2)
        putI16(640 + 2 * 3, gx3)
        putI16(840 + 2 * 99, gy99)
        putI16(1040 + 2 * 50, gz50)
        return f
    }

    @Test fun halfHourBucketsAreStableUtcEpochBuckets() {
        assertEquals(0, ImuSessionFileStore.bucketStart(1_799))
        assertEquals(1_800, ImuSessionFileStore.bucketStart(1_800))
        assertEquals(1_800, ImuSessionFileStore.bucketStart(3_599))
        assertEquals("19700101T003000Z", ImuSessionFileStore.utcName(1_800))
    }

    private fun cleanupScratchSession(store: ImuSessionFileStore, ctx: Context, sessionId: String) {
        File(ctx.noBackupFilesDir, "imu-device-erasure.json").delete()
        store.remove(sessionId)
        File(ctx.filesDir, "raw-imu-sessions/$sessionId").deleteRecursively()
    }

    @Test fun imuStoreWritesCanonicalImusWithoutCopies() {
        val ctx = RuntimeEnvironment.getApplication()
        val sessionId = "imu-canonical-s1"
        val deviceId = "whoop-5mg-imu"
        val store = ImuSessionFileStore(ctx)
        cleanupScratchSession(store, ctx, sessionId)

        try {
            // Save one deterministic small IMU session across two seconds in the 1800..3599 UTC half-hour bucket.
            store.start(sessionId, deviceId, fromMs = 1_800_000L)
            assertEquals(1, store.append(deviceId, syntheticImuFrame(baseTs = 1_801L, ax0 = 4096, gy99 = -328), receivedAtMs = 1_801_050L))
            assertEquals(1, store.append(deviceId, syntheticImuFrame(baseTs = 1_802L, ax0 = 2048, gy99 = 164), receivedAtMs = 1_802_050L))
            store.complete(sessionId, toMs = 1_805_000L)

            // Reopen through a fresh canonical file store instance and inspect on-disk segment files + exported axes/timestamps.
            val reopened = ImuSessionFileStore(ctx)
            val sessionDir = File(ctx.filesDir, "raw-imu-sessions/$sessionId")
            val imusFiles = sessionDir.listFiles { f -> f.isFile && f.extension == "imus" }.orEmpty()
            assertEquals("Expected exactly one canonical .imus file for the session bucket", 1, imusFiles.size)

            val exported = reopened.exportSegments(sessionId, from = 1_800L, to = 1_805L)
            assertEquals(1, exported.size)
            val seg = exported.single()
            assertEquals("imu-19700101T003000Z.imus", seg.name)
            assertEquals(1_801L, seg.startTs)
            assertEquals(1_802L, seg.endTs)
            assertEquals(200, seg.sampleCount)

            val decodedRecords = ImuPayload.legacyRecords(imusFiles.single())
            assertEquals(listOf(1_801L, 1_802L), decodedRecords.map { it.ts })
            assertEquals(4096.toShort(), decodedRecords[0].columns[0])
            assertEquals((-2048).toShort(), decodedRecords[0].columns[101])
            assertEquals(1024.toShort(), decodedRecords[0].columns[202])
            assertEquals(328.toShort(), decodedRecords[0].columns[303])
            assertEquals((-328).toShort(), decodedRecords[0].columns[499])
            assertEquals(512.toShort(), decodedRecords[0].columns[550])
            assertEquals(2048.toShort(), decodedRecords[1].columns[0])
            assertEquals(164.toShort(), decodedRecords[1].columns[499])

            // Negative control: retry registering and re-appending the same session ID and frames.
            // No duplicate file or duplicate sample is created, and original axis values remain exact.
            reopened.register(sessionId, deviceId, fromMs = 1_800_000L, toMs = 1_805_000L)
            assertEquals(0, reopened.append(deviceId, syntheticImuFrame(baseTs = 1_801L, ax0 = 9999, gy99 = 9999), receivedAtMs = 1_801_999L))
            val retryFiles = sessionDir.listFiles { f -> f.isFile && f.extension == "imus" }.orEmpty()
            assertEquals(1, retryFiles.size)
            val retryRecords = ImuPayload.legacyRecords(retryFiles.single())
            assertEquals(listOf(1_801L, 1_802L), retryRecords.map { it.ts })
            assertEquals("Retry must preserve original axis value without duplicate overwrite", 4096.toShort(), retryRecords[0].columns[0])

            // Confirmed erasure removes routing, segment files, session directory, and erasure receipt.
            val offer = checkNotNull(reopened.prepareErasure(setOf(deviceId)))
            val confirmed = reopened.confirmErasure(offer)
            reopened.resolveErasure(confirmed)
            assertFalse("Confirmed erasure must delete session directory", sessionDir.exists())
            assertTrue(reopened.exportSegments(sessionId, from = 1_800L, to = 1_805L).isEmpty())
            assertNull(reopened.cleanup())
        } finally {
            cleanupScratchSession(store, ctx, sessionId)
        }
    }

    @Test fun liveCoverageUsesTimestampIndexInsteadOfDecodingPayloads() {
        val ctx = RuntimeEnvironment.getApplication()
        val sessionId = "imu-index-vs-payload"
        val deviceId = "whoop-5mg-index"
        val store = ImuSessionFileStore(ctx)
        cleanupScratchSession(store, ctx, sessionId)

        try {
            // Seed a valid session with indexed timestamps [3_601, 3_604], flushing its .imus segment to disk.
            store.start(sessionId, deviceId, fromMs = 3_600_000L)
            assertEquals(1, store.append(deviceId, syntheticImuFrame(baseTs = 3_601L), receivedAtMs = 3_601_000L))
            assertEquals(1, store.append(deviceId, syntheticImuFrame(baseTs = 3_604L), receivedAtMs = 3_604_000L))
            store.complete(sessionId, toMs = 3_610_000L)

            // Replace the on-disk .imus payload with unreadable corrupt header+payload bytes while the index remains live.
            val segmentFile = File(ctx.filesDir, "raw-imu-sessions/$sessionId/imu-19700101T010000Z.imus")
            assertTrue(segmentFile.isFile)
            segmentFile.writeBytes(ByteArray(64) { 0x7F })

            // Positive: live coverage summary reads the timestamp index without invoking the payload decoder.
            val summary = store.stats(sessionId, from = 3_600L, to = 3_610L)
            assertEquals(2, summary.coveredSeconds)
            assertEquals(3_601L, summary.firstTs)
            assertEquals(64L, summary.bytes)

            // Negative control: opening raw samples on the corrupted segment fails explicitly on header verification
            // and yields zero decoded export segments, proving the summary path and payload-decode path are separate.
            assertThrows(ImuHeaderCorrupt::class.java) {
                ImuPayload.scan(segmentFile, recoverTail = false)
            }
            assertTrue(store.exportSegments(sessionId, from = 3_600L, to = 3_610L).isEmpty())
        } finally {
            cleanupScratchSession(store, ctx, sessionId)
        }
    }
}
