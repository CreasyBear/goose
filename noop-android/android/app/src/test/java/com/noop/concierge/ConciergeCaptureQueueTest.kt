package com.noop.concierge

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.noop.food.FoodPhotoEncoder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.math.max

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ConciergeCaptureQueueTest {

    private lateinit var tempDir: File
    private lateinit var savedProxySelector: ProxySelector
    private val networkCalls = mutableListOf<URI>()

    @Before
    fun setUp() {
        tempDir = File(ctx().cacheDir, "concierge_queue_test_${System.nanoTime()}").apply { mkdirs() }
        savedProxySelector = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<java.net.Proxy> {
                networkCalls += uri
                return listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))
            }

            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        networkCalls.clear()
    }

    @After
    fun tearDown() {
        ProxySelector.setDefault(savedProxySelector)
        tempDir.deleteRecursively()
    }

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun enqueuePersistsAtomicallyAcrossProcessRestartAndMakesZeroNetworkCalls() {
        val now = 1_700_000_000_000L
        val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03, 0xFF.toByte(), 0xD9.toByte())
        val queue1 = ConciergeCaptureQueue(tempDir) { now }

        val t0 = System.nanoTime()
        val entry = queue1.enqueue(
            jpegBytes = photoBytes,
            dayKey = "2026-11-30",
            status = CaptureQueueStatus.QUEUED_OFFLINE,
            note = "Salmon lunch",
            jobId = "job_alpha_1",
            nowEpochMs = now,
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertNotNull(entry)
        assertTrue("Expected fast local enqueue (<200ms), took ${elapsedMs}ms", elapsedMs < 200L)
        assertEquals("job_alpha_1", entry!!.jobId)
        assertEquals(CaptureQueueStatus.QUEUED_OFFLINE, entry.status)
        assertEquals("job_alpha_1.jpg", entry.photoFileName)
        assertEquals(photoBytes.size.toLong(), entry.photoBytes)

        // Atomic write leaves queue.json + {jobId}.jpg and zero .tmp files
        assertTrue(File(tempDir, ConciergeCaptureQueue.MANIFEST_NAME).isFile)
        assertTrue(queue1.photoFile("job_alpha_1").isFile)
        assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        // Update status to READY with unconfirmed payload
        val ready = queue1.updateStatus(
            jobId = "job_alpha_1",
            status = CaptureQueueStatus.READY,
            resolvedJson = """{"foods":[{"name":"Salmon","grams":180}]}""",
            nowEpochMs = now + 5_000L,
        )
        assertNotNull(ready)
        assertEquals(CaptureQueueStatus.READY, ready!!.status)

        // Simulate process restart with a brand-new queue instance over the same folder
        val queue2 = ConciergeCaptureQueue(tempDir) { now + 10_000L }
        val reloaded = queue2.list()
        assertEquals(1, reloaded.size)
        assertEquals("job_alpha_1", reloaded[0].jobId)
        assertEquals(CaptureQueueStatus.READY, reloaded[0].status)
        assertEquals("Salmon lunch", reloaded[0].note)
        assertEquals("""{"foods":[{"name":"Salmon","grams":180}]}""", reloaded[0].resolvedJson)
        assertArrayEquals(photoBytes, queue2.photoFile("job_alpha_1").readBytes())

        // Remove sweeps both manifest entry and {jobId}.jpg
        assertTrue(queue2.remove("job_alpha_1"))
        assertFalse(queue2.photoFile("job_alpha_1").exists())
        assertTrue(ConciergeCaptureQueue(tempDir).list().isEmpty())
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())
    }

    @Test
    fun enforcesTwentyItemCapAndEvictsOldestEntriesAndPhotos() {
        val baseTime = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { baseTime }
        val bytes = ByteArray(1024) { 42 }

        for (i in 1..25) {
            val e = queue.enqueue(
                jpegBytes = bytes,
                dayKey = "2026-11-30",
                jobId = "job_%02d".format(i),
                nowEpochMs = baseTime + i * 1_000L,
            )
            assertNotNull("Expected enqueue #$i to succeed", e)
        }

        val items = queue.list()
        assertEquals(ConciergeCaptureQueue.MAX_ITEMS, items.size)
        assertEquals("job_06", items.first().jobId)
        assertEquals("job_25", items.last().jobId)

        // Evicted oldest 5 photos must be deleted from disk
        for (i in 1..5) {
            assertFalse("Expected evicted photo job_%02d.jpg to be deleted".format(i), queue.photoFile("job_%02d".format(i)).exists())
        }
        for (i in 6..25) {
            assertTrue("Expected retained photo job_%02d.jpg to exist".format(i), queue.photoFile("job_%02d".format(i)).exists())
        }
    }

    @Test
    fun enforcesTenMegabyteCapAndRejectsOversizedSinglePhoto() {
        val baseTime = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { baseTime }

        // Single payload > 10 MB is rejected cleanly
        val tooBig = ByteArray(ConciergeCaptureQueue.MAX_TOTAL_BYTES.toInt() + 1)
        assertNull(queue.enqueue(tooBig, dayKey = "2026-11-30", jobId = "too_big", nowEpochMs = baseTime))
        assertTrue(queue.list().isEmpty())

        // Four 3 MB items -> only the newest three (9 MB <= 10 MB) can fit; oldest is evicted
        val threeMb = ByteArray(3 * 1024 * 1024) { 7 }
        for (i in 1..4) {
            assertNotNull(
                queue.enqueue(
                    jpegBytes = threeMb,
                    dayKey = "2026-11-30",
                    jobId = "big_$i",
                    nowEpochMs = baseTime + i * 1_000L,
                ),
            )
        }

        val items = queue.list()
        assertEquals(3, items.size)
        assertEquals(listOf("big_2", "big_3", "big_4"), items.map { it.jobId })
        assertFalse(queue.photoFile("big_1").exists())
        assertTrue(queue.totalPhotoBytes() <= ConciergeCaptureQueue.MAX_TOTAL_BYTES)
    }

    @Test
    fun sevenDaySweepRemovesExpiredEntriesAndOrphanPhotoFiles() {
        val t0 = 1_700_000_000_000L
        val twoDaysLater = t0 + 2L * 86_400_000L
        val afterSevenDays = t0 + ConciergeCaptureQueue.EXPIRY_MS + 1_000L
        val queue = ConciergeCaptureQueue(tempDir) { t0 }
        val bytes = ByteArray(512) { 1 }

        assertNotNull(queue.enqueue(bytes, dayKey = "2026-11-20", jobId = "expired_1", nowEpochMs = t0))
        assertNotNull(queue.enqueue(bytes, dayKey = "2026-11-22", jobId = "fresh_1", nowEpochMs = twoDaysLater))
        assertEquals(2, queue.list().size)

        // Plant an orphan .jpg and a stale .tmp file in the queue folder
        val orphanPhoto = File(tempDir, "orphan_ghost.jpg").apply { writeBytes(bytes) }
        val staleTmp = File(tempDir, "stale.json.tmp").apply { writeText("partial") }

        val swept = queue.sweep(nowEpochMs = afterSevenDays)
        assertEquals(3, swept)
        assertFalse(queue.photoFile("expired_1").exists())
        assertFalse(orphanPhoto.exists())
        assertFalse(staleTmp.exists())

        val remaining = queue.list()
        assertEquals(1, remaining.size)
        assertEquals("fresh_1", remaining[0].jobId)
        assertTrue(queue.photoFile("fresh_1").exists())
    }

    @Test
    fun foodPhotoEncoderFileOverloadAndQueueEnqueueFileDownscaleOffline() {
        val sourceFile = File(tempDir, "raw_plate_capture.png")
        val bmp = Bitmap.createBitmap(2_600, 1_300, Bitmap.Config.ARGB_8888)
        try {
            sourceFile.outputStream().use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            bmp.recycle()
        }

        val jpegBytes = FoodPhotoEncoder.encodeFile(sourceFile)
        assertNotNull("Expected FoodPhotoEncoder.encodeFile to encode valid image file", jpegBytes)
        val decoded = BitmapFactory.decodeByteArray(jpegBytes!!, 0, jpegBytes.size)
        assertNotNull(decoded)
        try {
            assertTrue(max(decoded!!.width, decoded.height) <= 1_280)
            assertEquals(1_280, decoded.width)
            assertEquals(640, decoded.height)
        } finally {
            decoded?.recycle()
        }

        val base64 = FoodPhotoEncoder.encodeJpegBase64(sourceFile)
        assertNotNull(base64)
        assertTrue(base64!!.isNotBlank())

        // Missing file returns null safely
        assertNull(FoodPhotoEncoder.encodeFile(File(tempDir, "does_not_exist.png")))

        // Queue enqueueFile integrates FoodPhotoEncoder.encodeFile cleanly with zero network calls
        val queueDir = File(tempDir, "queue_from_file")
        val queue = ConciergeCaptureQueue(queueDir) { 1_700_000_000_000L }
        val queued = queue.enqueueFile(sourceFile, dayKey = "2026-11-30", jobId = "snap_1")
        assertNotNull(queued)
        assertTrue(queue.photoFile("snap_1").isFile)
        assertTrue(queue.photoFile("snap_1").length() > 0L)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())
    }

    @Test
    fun rejectsUnsafeJobIdsAndDegradesGracefullyOnCorruptManifest() {
        val queue = ConciergeCaptureQueue(tempDir) { 1_700_000_000_000L }
        val bytes = ByteArray(128) { 9 }

        assertNull(queue.enqueue(bytes, dayKey = "2026-11-30", jobId = "../escape"))
        assertNull(queue.enqueue(bytes, dayKey = "2026-11-30", jobId = "bad/slash"))
        assertNull(queue.enqueue(bytes, dayKey = "2026-11-30", jobId = ""))
        assertFalse(queue.remove("../escape"))

        // Corrupted queue.json degrades safely to empty list without throwing
        File(tempDir, ConciergeCaptureQueue.MANIFEST_NAME).writeText("{not valid json")
        assertTrue(queue.list().isEmpty())

        // Default directory sits under filesDir/concierge_queue (never in SQLite or .noopbak)
        val defaultDir = ConciergeCaptureQueue.defaultDir(ctx())
        assertEquals(ConciergeCaptureQueue.DIR_NAME, defaultDir.name)
        assertEquals(ctx().filesDir, defaultDir.parentFile)
    }

    @Test
    fun concurrentSeparateInstancesSerializeWithoutLostUpdatesOrTmpInterference() {
        val baseTime = 1_700_000_000_000L
        val workerCount = 8
        val startGate = java.util.concurrent.CountDownLatch(1)
        val doneGate = java.util.concurrent.CountDownLatch(workerCount + 1)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = java.util.concurrent.Executors.newFixedThreadPool(workerCount + 1)

        try {
            // 8 concurrent writers using distinct ConciergeCaptureQueue(tempDir) instances (as forContext(ctx) does)
            for (i in 0 until workerCount) {
                executor.execute {
                    try {
                        startGate.await()
                        val instance = ConciergeCaptureQueue(tempDir) { baseTime + i * 1_000L }
                        val jobId = "conc_job_$i"
                        val payload = ByteArray(256) { (i + 1).toByte() }
                        val enqueued = instance.enqueue(
                            jpegBytes = payload,
                            dayKey = "2026-11-30",
                            jobId = jobId,
                            nowEpochMs = baseTime + i * 1_000L,
                        )
                        assertNotNull("Concurrent enqueue failed for $jobId", enqueued)
                        val updated = instance.updateStatus(
                            jobId = jobId,
                            status = CaptureQueueStatus.READY,
                            resolvedJson = """{"idx":$i}""",
                            nowEpochMs = baseTime + i * 1_000L + 500L,
                        )
                        assertNotNull("Concurrent updateStatus failed for $jobId", updated)
                    } catch (t: Throwable) {
                        errors.add(t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }

            // Concurrent sweeper running from yet another distinct instance against the same directory
            executor.execute {
                try {
                    startGate.await()
                    val sweeper = ConciergeCaptureQueue(tempDir) { baseTime + 60_000L }
                    repeat(15) {
                        sweeper.sweep(nowEpochMs = baseTime + 60_000L)
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    doneGate.countDown()
                }
            }

            startGate.countDown()
            assertTrue("Concurrent queue operations timed out", doneGate.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())

            val verifier = ConciergeCaptureQueue(tempDir)
            val entries = verifier.list()
            assertEquals("Zero lost updates expected across concurrent instances", workerCount, entries.size)
            for (i in 0 until workerCount) {
                val entry = verifier.get("conc_job_$i")
                assertNotNull("Missing entry conc_job_$i", entry)
                assertEquals(CaptureQueueStatus.READY, entry!!.status)
                assertEquals("""{"idx":$i}""", entry.resolvedJson)
                assertTrue("Photo missing for conc_job_$i", verifier.photoFile("conc_job_$i").isFile)
            }
            assertTrue(
                "No stale .tmp files should remain",
                tempDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun failedManifestReplacementKeepsBothJobsAcrossReopenAndRemovalRetry() {
        val now = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { now }
        val meal = byteArrayOf(1, 2, 3)
        val other = byteArrayOf(4, 5)
        val ready = requireNotNull(queue.enqueue(meal, "2026-11-30", CaptureQueueStatus.READY, jobId = "meal"))
        val pending = requireNotNull(queue.enqueue(other, "2026-11-30", jobId = "other", nowEpochMs = now + 1))
        val manifest = File(tempDir, ConciergeCaptureQueue.MANIFEST_NAME)
        val original = manifest.readBytes()
        val staged = File(tempDir, "queue.json.tmp")
        var attempted = false
        val blocked = ConciergeCaptureQueue(tempDir, { now }) { source, target ->
            assertEquals(manifest, target)
            assertEquals(staged, source)
            assertEquals(listOf(pending), ConciergeCaptureQueue.parseManifestJson(source.readText()))
            attempted = true
            false
        }

        assertFalse(blocked.remove(ready.jobId))
        assertTrue(attempted)
        assertFalse(staged.exists())
        val reopened = ConciergeCaptureQueue(tempDir) { now + 2 }
        assertEquals(listOf(ready, pending), reopened.list())
        assertArrayEquals(original, manifest.readBytes())
        assertEquals(0, reopened.sweep())
        assertArrayEquals(meal, reopened.photoFile(ready.jobId).readBytes())
        assertArrayEquals(other, reopened.photoFile(pending.jobId).readBytes())

        assertTrue(reopened.remove(ready.jobId))
        assertFalse(reopened.photoFile(ready.jobId).exists())
        val afterRetry = ConciergeCaptureQueue(tempDir)
        assertEquals(listOf(pending), afterRetry.list())
        assertArrayEquals(other, afterRetry.photoFile(pending.jobId).readBytes())
    }

    @Test
    fun failedPhotoReplacementKeepsTheOriginalBytesAndEntry() {
        val now = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { now }
        val original = byteArrayOf(1, 2, 3)
        val replacement = byteArrayOf(4, 5)
        val entry = requireNotNull(queue.enqueue(original, "2026-11-30", jobId = "meal"))
        val photo = queue.photoFile(entry.jobId)
        var attempted = false
        val blocked = ConciergeCaptureQueue(tempDir, { now + 1 }) { source, target ->
            assertEquals(photo, target)
            assertArrayEquals(replacement, source.readBytes())
            attempted = true
            false
        }

        assertNull(blocked.enqueue(replacement, "2026-11-30", jobId = entry.jobId))
        assertTrue(attempted)
        assertFalse(File(tempDir, "meal.jpg.tmp").exists())
        val reopened = ConciergeCaptureQueue(tempDir) { now + 2 }
        assertEquals(entry, reopened.get(entry.jobId))
        assertTrue(photo.isFile)
        assertArrayEquals(original, photo.readBytes())
        assertNotNull(reopened.enqueue(replacement, "2026-11-30", jobId = entry.jobId))
        assertArrayEquals(replacement, photo.readBytes())
    }

    @Test
    fun refusedManifestAfterPhotoReplacementRestoresOriginalJobAndBytes() {
        val now = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { now }
        val original = byteArrayOf(1, 2, 3)
        val replacement = byteArrayOf(4, 5, 6, 7)
        val other = byteArrayOf(8, 9)
        assertNotNull(queue.enqueue(original, "2026-11-30", note = "original", jobId = "meal"))
        val ready = requireNotNull(queue.updateStatus(
            "meal", CaptureQueueStatus.READY, resolvedJson = """{"foods":[]}""", incrementRetry = true, nowEpochMs = now + 1,
        ))
        val pending = requireNotNull(queue.enqueue(other, "2026-11-30", jobId = "other", nowEpochMs = now + 2))
        val manifest = File(tempDir, ConciergeCaptureQueue.MANIFEST_NAME)
        val before = manifest.readBytes()
        val photo = queue.photoFile(ready.jobId)
        var refused = false
        val blocked = ConciergeCaptureQueue(tempDir, { now + 3 }) { source, target ->
            if (target == manifest) {
                assertArrayEquals(replacement, photo.readBytes())
                val staged = ConciergeCaptureQueue.parseManifestJson(source.readText())
                assertEquals("replacement", staged.single { it.jobId == ready.jobId }.note)
                refused = true
                false
            } else {
                source.renameTo(target)
            }
        }

        assertNull(blocked.enqueue(replacement, "2026-12-01", note = "replacement", jobId = ready.jobId))
        assertTrue(refused)
        val reopened = ConciergeCaptureQueue(tempDir) { now + 4 }
        assertEquals(listOf(ready, pending), reopened.list())
        assertArrayEquals(before, manifest.readBytes())
        reopened.sweep()
        assertEquals(listOf(ready, pending), reopened.list())
        assertArrayEquals(original, reopened.photoFile(ready.jobId).readBytes())
        assertArrayEquals(other, reopened.photoFile(pending.jobId).readBytes())
        assertEquals((original.size + other.size).toLong(), reopened.totalPhotoBytes())

        val retried = requireNotNull(reopened.enqueue(replacement, "2026-12-01", note = "replacement", jobId = ready.jobId))
        val saved = ConciergeCaptureQueue(tempDir) { now + 5 }
        saved.sweep()
        assertEquals(listOf(pending, retried), saved.list())
        assertArrayEquals(replacement, saved.photoFile(ready.jobId).readBytes())
        assertArrayEquals(other, saved.photoFile(pending.jobId).readBytes())
    }

    @Test
    fun interruptedPhotoReplacementUsesManifestRenameEvenWithIdenticalMetadata() {
        val now = 1_700_000_000_000L
        val live = File(tempDir, "live")
        val beforePhoto = File(tempDir, "before_photo")
        val before = File(tempDir, "before")
        val after = File(tempDir, "after")
        val original = byteArrayOf(1, 2, 3)
        val replacement = byteArrayOf(4, 5, 6)
        val entry = requireNotNull(ConciergeCaptureQueue(live) { now }.enqueue(original, "2026-11-30", jobId = "meal"))
        val manifest = File(live, ConciergeCaptureQueue.MANIFEST_NAME)
        val queue = ConciergeCaptureQueue(live, { now }) { source, target ->
            if (target == manifest) {
                // Snapshot the actual on-disk state on either side of commit, before cleanup.
                assertArrayEquals(replacement, File(live, entry.photoFileName).readBytes())
                assertEquals(listOf(entry), ConciergeCaptureQueue.parseManifestJson(source.readText()))
                assertTrue(live.copyRecursively(before))
                assertTrue(source.renameTo(target))
                assertTrue(live.copyRecursively(after))
                true
            } else {
                assertEquals(entry.photoFileName, target.name)
                assertTrue(live.copyRecursively(beforePhoto))
                source.renameTo(target)
            }
        }
        assertEquals(entry, queue.enqueue(replacement, entry.dayKey, jobId = entry.jobId))
        for ((snapshot, expected) in listOf(beforePhoto to original, before to original, after to replacement)) {
            val reopened = ConciergeCaptureQueue(snapshot) { now }
            assertEquals(listOf(entry), reopened.list())
            assertArrayEquals(expected, reopened.photoFile(entry.jobId).readBytes())
            reopened.sweep()
            val again = ConciergeCaptureQueue(snapshot) { now }
            assertEquals(listOf(entry), again.list())
            assertArrayEquals(expected, again.photoFile(entry.jobId).readBytes())
            assertEquals(setOf(".nomedia", manifest.name, entry.photoFileName), snapshot.list()!!.toSet())
            assertTrue(again.remove(entry.jobId))
            assertFalse(ConciergeCaptureQueue(snapshot).photoFile(entry.jobId).exists())
        }
    }

    @Test
    fun blockedRollbackRetainsOriginalThroughSweepUntilCanonicalNameIsAvailable() {
        val now = 1_700_000_000_000L
        val original = byteArrayOf(1, 2, 3)
        val queue = ConciergeCaptureQueue(tempDir) { now }
        val entry = requireNotNull(queue.enqueue(original, "2026-11-30", jobId = "meal"))
        val photo = queue.photoFile(entry.jobId)
        val blocked = ConciergeCaptureQueue(tempDir, { now + 1 }) { source, target ->
            if (target.name == ConciergeCaptureQueue.MANIFEST_NAME) {
                // Obstruct the rollback rename after the new bytes have been published.
                assertArrayEquals(byteArrayOf(4, 5), photo.readBytes())
                assertTrue(photo.delete())
                assertTrue(photo.mkdir())
                false
            } else {
                source.renameTo(target)
            }
        }
        assertNull(blocked.enqueue(byteArrayOf(4, 5), "2026-12-01", jobId = entry.jobId))
        val reopened = ConciergeCaptureQueue(tempDir) { now + 2 }
        assertEquals(0, reopened.sweep())
        assertNull(reopened.updateStatus(entry.jobId, CaptureQueueStatus.PROCESSING))
        assertEquals(entry, reopened.get(entry.jobId))
        assertArrayEquals(original, reopened.photoFile(entry.jobId).readBytes())
        assertTrue(photo.isDirectory)
        assertTrue(photo.delete())
        val recovered = ConciergeCaptureQueue(tempDir) { now + 3 }
        assertArrayEquals(original, photo.readBytes())
        assertEquals(entry, recovered.get(entry.jobId))
        assertTrue(recovered.remove(entry.jobId))
        assertFalse(ConciergeCaptureQueue(tempDir).photoFile(entry.jobId).exists())
    }

    @Test
    fun failedManifestPersistDoesNotDeleteEvictedPhotos() {
        val baseTime = 1_700_000_000_000L
        val queue = ConciergeCaptureQueue(tempDir) { baseTime }
        val bytes = ByteArray(256) { 5 }

        // Enqueue 20 items to fill cap completely
        for (i in 1..ConciergeCaptureQueue.MAX_ITEMS) {
            assertNotNull(
                queue.enqueue(bytes, dayKey = "2026-11-30", jobId = "cap_%02d".format(i), nowEpochMs = baseTime + i * 1_000L),
            )
        }

        // Force manifest persistence failure AFTER loadEntriesLocked() succeeds (triggering real
        // eviction of cap_01) by placing a non-empty directory at queue.json.tmp.
        val manifestTmpBlocker = File(tempDir, "${ConciergeCaptureQueue.MANIFEST_NAME}.tmp")
        assertTrue(manifestTmpBlocker.mkdir())
        File(manifestTmpBlocker, "blocker").writeText("prevent overwrite")

        try {
            val res = queue.enqueue(bytes, dayKey = "2026-11-30", jobId = "cap_21", nowEpochMs = baseTime + 30_000L)
            assertNull("Expected enqueue to fail when manifest persist fails", res)
            assertTrue("Oldest photo cap_01.jpg must survive failed persist", queue.photoFile("cap_01").isFile)
            assertFalse("Rolled-back new photo cap_21.jpg must be cleaned up", queue.photoFile("cap_21").exists())
            assertEquals(ConciergeCaptureQueue.MAX_ITEMS, queue.list().size)
            assertNotNull("Manifest must still reference cap_01", queue.get("cap_01"))
        } finally {
            File(manifestTmpBlocker, "blocker").delete()
            manifestTmpBlocker.delete()
        }
    }
}
