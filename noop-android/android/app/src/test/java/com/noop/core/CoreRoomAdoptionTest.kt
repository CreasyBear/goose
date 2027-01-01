package com.noop.core

import com.noop.core.CoreRoomAdoption.KEEP_MS
import com.noop.core.CoreRoomAdoption.LEGACY_DB_NAME
import com.noop.core.CoreRoomAdoption.Outcome
import com.noop.core.CoreRoomAdoption.ROOM_DB_NAME
import com.noop.core.CoreRoomAdoption.Recovery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.sql.DriverManager

class CoreRoomAdoptionTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_760_000_000_000L
    private val room get() = File(folder.root, ROOM_DB_NAME)
    private val legacy get() = File(folder.root, LEGACY_DB_NAME)
    private val wal get() = File(room.path + "-wal")
    private val shm get() = File(room.path + "-shm")
    private val obstruction get() = File(legacy.path + "-wal")
    private var imports = 0

    private fun reopen(oldStamp: Long = 0L) = Recovery(room) { oldStamp }
    private fun afterSync(action: () -> Unit) = Recovery(room, sync = { dir ->
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        action()
    }) { 0L }
    private fun unexpectedImport(file: File): Nothing = throw AssertionError("Unexpected import of ${file.name}")

    @Test
    fun theKeptRoomFileGoesAfterThirtyDays() {
        val adopted = 1_760_000_000_000L
        assertFalse(CoreRoomAdoption.shouldDeleteLegacy(adopted, adopted + CoreRoomAdoption.KEEP_MS - 1))
        assertTrue(CoreRoomAdoption.shouldDeleteLegacy(adopted, adopted + CoreRoomAdoption.KEEP_MS))
    }

    // Two committed v42 rows live only in the WAL. Freeze the quiescent set before SQLite's last close.
    private fun roomWithWal() {
        val source = File(folder.newFolder(), "fixture.db")
        DriverManager.getConnection("jdbc:sqlite:${source.path}").use { db ->
            db.createStatement().use { sql ->
                sql.execute("PRAGMA page_size=4096")
                sql.execute("PRAGMA journal_mode=WAL")
                sql.execute("PRAGMA wal_autocheckpoint=0")
                sql.execute("PRAGMA user_version=42")
                sql.execute("CREATE TABLE room_master_table(id INTEGER PRIMARY KEY, identity_hash TEXT)")
                sql.execute("CREATE TABLE hrSample(deviceId TEXT, ts INTEGER, bpm INTEGER, PRIMARY KEY(deviceId, ts))")
                sql.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use {
                    assertTrue(it.next())
                    assertEquals(0, it.getInt(1))
                }
                sql.execute("INSERT INTO hrSample VALUES ('S',1760054400,61),('S',1760054401,62)")
            }
            for (suffix in listOf("", "-wal", "-shm")) File(source.path + suffix).copyTo(File(room.path + suffix))
        }
        assertEquals(8272L, wal.length())
        assertEquals(emptyList<Int>(), readings(room, null))
        assertEquals(listOf(61, 62), readings(room, wal))
    }

    // Read a disposable copy so an assertion cannot checkpoint or repair the source.
    private fun readings(primary: File, log: File?): List<Int> {
        val copy = primary.copyTo(File(folder.newFolder(), "read.db"))
        log?.copyTo(File(copy.path + "-wal"))
        return DriverManager.getConnection("jdbc:sqlite:${copy.path}").use { db ->
            db.createStatement().use { sql ->
                sql.executeQuery("SELECT bpm FROM hrSample ORDER BY ts").use { rows ->
                    buildList { while (rows.next()) add(rows.getInt(1)) }
                }
            }
        }
    }

    private fun copyRows(source: File): Outcome {
        imports++
        assertEquals(room, source)
        assertEquals(listOf(61, 62), readings(source, wal))
        return Outcome.Adopted(2)
    }

    @Test
    fun freshInstallAndPublishedRoomOpenWithoutAnotherImport() {
        assertFalse(reopen().pending(now))
        assertEquals(Outcome.NotNeeded, reopen().adopt(now, importRoom = ::unexpectedImport))
        roomWithWal()
        assertTrue(reopen().pending(now))
        assertFalse(reopen().deleteLegacy())
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, importRoom = ::copyRows))
        repeat(3) {
            assertFalse(reopen().pending(now))
            assertEquals(Outcome.NotNeeded, reopen().adopt(now, importRoom = ::unexpectedImport))
        }
        assertEquals(1, imports)
        assertEquals(room.length() + wal.length() + shm.length(), reopen().legacyBytes())
        assertFalse(reopen().pending(now + KEEP_MS - 1))
        assertEquals(listOf(61, 62), readings(room, wal))
        assertTrue(reopen().pending(now + KEEP_MS))
        assertEquals(Outcome.NotNeeded, reopen().adopt(now + KEEP_MS, importRoom = ::unexpectedImport))
        assertFalse(room.exists() || wal.exists() || shm.exists() || reopen().pending(now + KEEP_MS))
    }

    @Test
    fun directoryAtTheFormerWalDestinationIsNeverUsedOrDeleted() {
        roomWithWal()
        assertTrue(obstruction.mkdir())
        val before = listOf(room, wal, shm).associateWith { it.readBytes() }
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, importRoom = ::copyRows))
        assertFalse(reopen().pending(now))
        before.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        assertEquals(listOf(61, 62), readings(room, wal))
        assertFalse(legacy.exists())
        assertTrue(reopen().deleteLegacy())
        assertTrue(obstruction.isDirectory)
    }

    @Test
    fun oldSuccessStampCannotReleaseOrExpireASplitPrimaryAndWal() {
        roomWithWal()
        assertTrue(obstruction.mkdir())
        assertTrue(room.renameTo(legacy))
        assertTrue(shm.renameTo(File(legacy.path + "-shm")))
        val orphan = wal.readBytes()
        for (stamp in listOf(0L, now)) {
            val start = reopen(stamp)
            assertTrue(start.pending(now))
            assertTrue(start.adopt(now + KEEP_MS, importRoom = ::unexpectedImport) is Outcome.Failed)
            assertFalse(start.deleteLegacy())
            assertTrue(obstruction.isDirectory)
            assertArrayEquals(orphan, wal.readBytes())
            assertEquals(emptyList<Int>(), readings(legacy, null))
            assertEquals(listOf(61, 62), readings(legacy, wal))
        }
        // Even without the obstruction the old names still disagree.
        assertTrue(obstruction.delete())
        assertTrue(reopen(now).pending(now))
        assertTrue(reopen(now).adopt(now, importRoom = ::unexpectedImport) is Outcome.Failed)
        // The fixture itself knows which two files belong together. The application cannot guess.
        assertTrue(wal.renameTo(obstruction))
        assertEquals(listOf(61, 62), readings(legacy, obstruction))
        assertFalse(reopen(now).pending(now))
        assertEquals(Outcome.NotNeeded, reopen(now).adopt(now, ::unexpectedImport))
    }

    @Test
    fun previousCopyIsPreservedWhenAnotherPrimaryOrStraySidecarAppears() {
        legacy.writeText("previous")
        assertFalse(reopen(now).pending(now))
        room.writeText("new")
        assertTrue(reopen(now).adopt(now + KEEP_MS, importRoom = ::unexpectedImport) is Outcome.Failed)
        assertEquals("previous", legacy.readText())
        assertEquals("new", room.readText())
        assertTrue(room.delete())
        assertEquals(Outcome.NotNeeded, reopen(now).adopt(now + KEEP_MS, importRoom = ::unexpectedImport))
        assertFalse(legacy.exists())
        obstruction.writeText("old WAL")
        room.writeText("other")
        assertTrue(reopen().pending(now))
        assertTrue(reopen().adopt(now, importRoom = ::unexpectedImport) is Outcome.Failed)
        assertEquals("old WAL", obstruction.readText())
    }

    @Test
    fun failedChunkKeepsTheSourceAndRetriesThroughTheImporter() {
        roomWithWal()
        val failed = Outcome.Failed("adoptFailed")
        assertEquals(failed, reopen().adopt(now) { failed })
        assertTrue(reopen().pending(now))
        assertFalse(reopen().deleteLegacy())
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, importRoom = ::copyRows))
        assertFalse(reopen().pending(now))
    }

    @Test
    fun failedPublicationRetriesOnlyTheReceiptAndStartsRetentionAtPublication() {
        roomWithWal()
        val occupied = File(room.path + ".adopted")
        val result = afterSync { occupied.writeText("unexpected") }.adopt(now, ::copyRows)
        assertTrue(result is Outcome.Failed)
        assertEquals("unexpected", occupied.readText())
        assertTrue(reopen().pending(now))
        assertFalse(reopen().deleteLegacy())
        assertTrue(occupied.delete())
        val later = now + 2 * KEEP_MS
        assertEquals(Outcome.Adopted(2), reopen().adopt(later, importRoom = ::unexpectedImport))
        assertEquals(1, imports)
        assertFalse(reopen().pending(later + KEEP_MS - 1))
        assertEquals(listOf(61, 62), readings(room, wal))
        assertTrue(reopen().pending(later + KEEP_MS))
    }

    private class Stopped : Error()

    @Test
    fun interruptionAfterDurableImportResumesPublicationExactlyOnce() {
        roomWithWal()
        assertThrows(Stopped::class.java) { afterSync { throw Stopped() }.adopt(now, ::copyRows) }
        assertTrue(reopen().pending(now))
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, importRoom = ::unexpectedImport))
        assertFalse(reopen().pending(now))
        assertEquals(Outcome.NotNeeded, reopen().adopt(now, importRoom = ::unexpectedImport))
        assertEquals(1, imports)
        assertTrue(wal.delete())
        assertTrue(reopen().pending(now))
        assertTrue(reopen().adopt(now + KEEP_MS, importRoom = ::unexpectedImport) is Outcome.Failed)
        assertTrue(room.isFile)
    }

    @Test
    fun failedPersistenceCannotOpenAnUnconfirmedStore() {
        roomWithWal()
        val unsynced = Recovery(room, sync = { throw IOException("staging sync") }) { 0L }
        assertTrue(unsynced.adopt(now, ::copyRows) is Outcome.Failed)
        assertTrue(reopen().pending(now))
        val failed = Recovery(room, sync = {
            if (File(room.path + ".adopted").exists()) throw IOException("directory sync")
        }) { 0L }
        assertTrue(failed.adopt(now, ::unexpectedImport) is Outcome.Failed)
        assertTrue(reopen().pending(now))
        assertEquals(listOf(61, 62), readings(room, wal))
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, importRoom = ::unexpectedImport))
        assertFalse(reopen().pending(now))
        assertEquals(1, imports)
    }

    @Test
    fun stopAfterPublicationBeforeTheCallerHearsSuccessDoesNotRepeatTheImport() {
        roomWithWal()
        val start = afterSync { if (File(room.path + ".adopted").exists()) throw Stopped() }
        assertThrows(Stopped::class.java) { start.adopt(now, ::copyRows) }
        assertFalse(reopen().pending(now))
        assertEquals(Outcome.NotNeeded, reopen().adopt(now, ::unexpectedImport))
        assertEquals(1, imports)
        assertEquals(listOf(61, 62), readings(room, wal))
    }

    @Test
    fun interruptionDuringExpiryOnlyFinishesRemovingTheRetainedFiles() {
        roomWithWal()
        assertEquals(Outcome.Adopted(2), reopen().adopt(now, ::copyRows))
        val later = now + KEEP_MS
        assertThrows(Stopped::class.java) {
            afterSync { throw Stopped() }.adopt(later, ::unexpectedImport)
        }
        assertTrue(wal.delete())
        assertTrue(reopen().pending(later))
        assertEquals(Outcome.NotNeeded, reopen().adopt(later, ::unexpectedImport))
        assertFalse(room.exists() || shm.exists() || reopen().pending(later))
    }
}
