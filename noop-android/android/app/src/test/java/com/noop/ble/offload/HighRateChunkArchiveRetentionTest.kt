package com.noop.ble.offload

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.stability.GooseMaintenanceEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HighRateChunkArchiveRetentionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dayMs = 86_400_000L
    private val nowMs = 1_800_000_000_000L

    private fun writeChunk(dir: File, hash: String, receipt: String, sizeBytes: Int, mtimeMs: Long): Pair<File, File> {
        val frames = File(dir, "$hash.frames").apply {
            writeBytes(ByteArray(sizeBytes) { 0x5A })
            setLastModified(mtimeMs)
        }
        val index = File(dir, "$receipt.index").apply {
            writeText("$hash\n\n\nHHH")
            setLastModified(mtimeMs)
        }
        return frames to index
    }

    @Test
    fun `age cap removes files older than 7 days and sweeps orphaned index`() {
        val dir = tmp.newFolder("banked-high-rate")
        val (oldFrames, oldIndex) = writeChunk(dir, "oldhash", "oldidx", 256, nowMs - 8 * dayMs)
        val (freshFrames, freshIndex) = writeChunk(dir, "freshhash", "freshidx", 256, nowMs - 2 * dayMs)
        // Fresh index pointing to an old/missing frames file must be cleaned up as an orphan.
        val orphanIndex = File(dir, "orphan.index").apply {
            writeText("oldhash\n\n\nH")
            setLastModified(nowMs - 1 * dayMs)
        }

        val result = HighRateChunkArchive.prune(dir, nowMs = nowMs)

        assertFalse(oldFrames.exists())
        assertFalse(oldIndex.exists())
        assertFalse(orphanIndex.exists())
        assertTrue(freshFrames.exists())
        assertTrue(freshIndex.exists())
        assertEquals(3, result.deletedFiles)
        assertTrue(result.reclaimedBytes >= 256L)
        assertEquals(freshFrames.length() + freshIndex.length(), result.remainingBytes)
    }

    @Test
    fun `size cap evicts oldest files LRU until within budget and cleans orphaned indexes`() {
        val dir = tmp.newFolder("banked-high-rate-lru")
        val (f1, i1) = writeChunk(dir, "h1", "r1", 1_000, nowMs - 3 * dayMs)
        val (f2, i2) = writeChunk(dir, "h2", "r2", 1_000, nowMs - 2 * dayMs)
        val (f3, i3) = writeChunk(dir, "h3", "r3", 1_000, nowMs - 1 * dayMs)

        // Cap at 1,500 bytes: oldest two chunks must be evicted so only the newest chunk remains.
        val result = HighRateChunkArchive.prune(dir, nowMs = nowMs, maxBytes = 1_500L)

        assertFalse(f1.exists())
        assertFalse(i1.exists())
        assertFalse(f2.exists())
        assertFalse(i2.exists())
        assertTrue(f3.exists())
        assertTrue(i3.exists())
        assertTrue("remainingBytes=${result.remainingBytes} must be <= 1500", result.remainingBytes <= 1_500L)
        assertEquals(4, result.deletedFiles)
    }

    @Test
    fun `size cap evicts frames and referencing index as a unit even when index sorts before frames`() {
        val dir = tmp.newFolder("banked-high-rate-unit-lru")
        // Index filename ("0001.index") sorts lexicographically BEFORE frames ("zzzz.frames") with identical mtime.
        val (f1, i1) = writeChunk(dir, "zzzz", "0001", 1_000, nowMs - 2 * dayMs)
        val (f2, i2) = writeChunk(dir, "yyyy", "0002", 1_000, nowMs - 1 * dayMs)
        val total = f1.length() + i1.length() + f2.length() + i2.length()

        // Cap is just barely under total (by half an index size) so deleting only the index would cross the cap.
        // Unit eviction must remove BOTH i1 and f1 together, never leaving an orphaned zzzz.frames file.
        val cap = total - 4L
        val result = HighRateChunkArchive.prune(dir, nowMs = nowMs, maxBytes = cap)

        assertFalse("f1 must be evicted together with its index i1", f1.exists())
        assertFalse("i1 must be evicted together with f1", i1.exists())
        assertTrue("newer chunk f2 must survive", f2.exists())
        assertTrue("newer chunk i2 must survive", i2.exists())
        assertEquals(2, result.deletedFiles)
        assertEquals(f2.length() + i2.length(), result.remainingBytes)
    }

    @Test
    fun `GooseMaintenanceEngine invokes high-rate retention cap on filesDir banked-high-rate`() = runBlocking {
        val cacheDir = tmp.newFolder("cache")
        val filesDir = tmp.newFolder("files")
        val highRateDir = File(filesDir, HighRateChunkArchive.DIRECTORY_NAME).apply { mkdirs() }
        val (oldFrames, oldIndex) = writeChunk(highRateDir, "stale", "stale-idx", 2_048, nowMs - 10 * dayMs)
        val (freshFrames, freshIndex) = writeChunk(highRateDir, "keep", "keep-idx", 512, nowMs - 1 * dayMs)

        val snapshot = GooseMaintenanceEngine.run(
            nowMs = nowMs,
            rawOutbox = InMemoryRawOutbox(),
            linkLedger = InMemoryLinkLedger(),
            biohackStore = InMemoryBiohackStore(),
            cacheDir = cacheDir,
            filesDir = filesDir,
            freeDiskBytesProvider = { 512L * 1024L * 1024L },
        )

        assertFalse(oldFrames.exists())
        assertFalse(oldIndex.exists())
        assertTrue(freshFrames.exists())
        assertTrue(freshIndex.exists())
        assertEquals(2, snapshot.highRateFilesPruned)
        assertTrue(snapshot.highRateBytesReclaimed >= 2_048L)
        assertEquals(snapshot, GooseMaintenanceEngine.readSnapshot(filesDir))
    }
}
