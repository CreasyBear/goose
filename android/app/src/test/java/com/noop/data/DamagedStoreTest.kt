package com.noop.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.noop.ble.ClockRef
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.HistoryServedVerdict
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadAttemptFinish
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.data.mg.MgWaveIndexStore
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.SqliteRawOutbox
import com.noop.ui.device.GooseStrapHistory
import com.noop.ui.device.damagedStrapRecords
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** What Goose does without one of its own records of the strap: it keeps the damaged file, goes on, and does not call it empty. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DamagedStoreTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val garbage = ByteArray(8_192) { 0x41 }

    private fun link(id: String) = LinkLedgerRecord(
        linkId = id, startedAtMs = 1_800_000_000_000L, endedAtMs = 1_800_000_050_000L, redactedDeviceId = "AA:XX:XX:XX:XX:FF",
        hardwareFamily = "whoop5",
    )

    private fun attempt(at: Long) = OffloadAttempt(
        deviceKey = "strap", sessionSeq = 1, trigger = "manual", family = "whoop5", mode = OffloadMode.ACK, startedAtMs = at,
    )

    private fun aside(name: String): File = app.getDatabasePath("$name.damaged-${StoreFile.putAsideAtMs(app, name)}")

    @Test
    fun eachRecordOfTheStrapGoesOnWithANewFileAndTheDamagedOneStays() = runBlocking {
        val names = listOf(SqliteHistoryOffloadLedger.DEFAULT_DB_NAME, SqliteLinkLedger.DEFAULT_DB_NAME,
            SqliteRawOutbox.DEFAULT_DB_NAME, MgWaveIndexStore.DATABASE)
        for (name in names) app.getDatabasePath(name).apply { parentFile!!.mkdirs(); writeBytes(garbage) }
        assertEquals(emptyList<Any>(), damagedStrapRecords(app))

        SqliteHistoryOffloadLedger(app).use { ledger ->
            val id = ledger.startAttempt(attempt(1_800_000_000_000L))
            assertEquals(id, ledger.latestAttempt()?.id)
        }
        SqliteLinkLedger(app).use { ledger ->
            ledger.upsert(link("new"))
            assertEquals(listOf("new"), ledger.all().map { it.linkId })
        }
        SqliteRawOutbox(app).use { outbox ->
            val batch = RawBatchMeta(batchId = "b", deviceId = "strap", clockRef = ClockRef(device = 0, wall = 0), capturedAt = 1, startTs = 1,
                endTs = 1, frameCount = 1, byteSize = 1)
            outbox.enqueueRawBatch(batch, listOf(byteArrayOf(7)))
            assertArrayEquals(byteArrayOf(7), outbox.rawFrames("b").single())
        }
        assertNull(MgWaveIndexStore(app).summary("strap").snapshot)

        for (name in names) assertArrayEquals(name, garbage, aside(name).readBytes())
        assertEquals(names, damagedStrapRecords(app).map { it.name })
    }

    /** The file opens, and the damage is met in a read. That call fails, and the next one has a new file. */
    @Test
    fun damageInTheMiddleOfAFileEndsOneCall() {
        val name = "half.db"
        val file = app.getDatabasePath(name)
        SqliteLinkLedger(app, name).use { ledger -> repeat(300) { ledger.upsert(link("old-$it")) } }
        val good = file.readBytes()
        val damaged = good.copyOf().also { it.fill(0x41, fromIndex = 4_096) }
        assertTrue(good.size > 32_768)
        file.writeBytes(damaged)

        SqliteLinkLedger(app, name).use { ledger ->
            runCatching { ledger.all() }
            ledger.upsert(link("new"))
            assertEquals(listOf("new"), ledger.all().map { it.linkId })
        }
        assertEquals(damaged.size.toLong(), aside(name).length())
    }

    /** The phone dies after the log has its new name, and before the file has. The next start does not open the one without the other. */
    @Test
    fun aFileThatWasHalfPutAsideIsPutAsideWhole() {
        val name = "died.db"
        val file = app.getDatabasePath(name)
        SqliteLinkLedger(app, name).use { ledger -> ledger.upsert(link("old")) }
        val good = file.readBytes()
        val log = File("${file.path}.damaged-1800000000000-wal").apply { writeBytes(garbage) }

        SqliteLinkLedger(app, name).use { ledger ->
            assertEquals(emptyList<String>(), ledger.all().map { it.linkId })
            ledger.upsert(link("new"))
        }
        assertArrayEquals(good, File("${file.path}.damaged-1800000000000").readBytes())
        assertArrayEquals("under the same name", garbage, log.readBytes())
        SqliteLinkLedger(app, name).use { ledger -> assertEquals("and only once", listOf("new"), ledger.all().map { it.linkId }) }
    }

    /** A second connection holds the file, as a long clean-up does. The end of the sync waits, and no page reads the old row meanwhile. */
    @Test
    fun theEndOfASyncThatTheDiskRefusesIsWrittenLater() {
        val name = "busy.db"
        SqliteHistoryOffloadLedger(app, name, asyncWrites = true).use { ledger ->
            val id = ledger.startAttempt(attempt(1_800_000_000_000L))
            assertTrue(ledger.flush())
            StoreFile.open(app.getDatabasePath(name).path, SQLiteDatabase.OPEN_READWRITE).use { other ->
                other.beginTransaction()
                ledger.enqueueOrdered {
                    ledger.finishAttempt(id, OffloadAttemptFinish(
                        endedAtMs = 1_800_000_060_000L, end = OffloadEnd.HISTORY_COMPLETE, recordsDecoded = 60, frames = 60, bytes = 60, chunks = 1,
                    ))
                    ledger.upsertHistoryServedLatch(HistoryServedLatchState(deviceKey = "strap", firmware = "1",
                        verdict = HistoryServedVerdict.YES, sinceMs = 1_800_000_060_000L, qualifyingAttempts = 0))
                }
                // However many wait, the first of them is not let go.
                repeat(300) { ledger.enqueueCloseOrphans(1_800_000_070_000L) }
                assertThrows(IllegalStateException::class.java) { ledger.latestAttemptForDevice("strap") }
                assertThrows(IllegalStateException::class.java) { ledger.historyServedLatch("strap") }
                other.endTransaction()
            }
            val last = checkNotNull(ledger.latestAttemptForDevice("strap"))
            assertEquals(OffloadEnd.HISTORY_COMPLETE to 60, last.end to last.recordsDecoded)
            assertEquals(HistoryServedVerdict.YES, ledger.historyServedLatch("strap")?.verdict)
        }
    }

    /** The app dies, or something throws, between the end of a sync and the verdict that goes with it. */
    @Test
    fun theEndOfASyncAndItsVerdictAreSavedTogether() {
        SqliteHistoryOffloadLedger(app, "together.db").use { ledger ->
            val id = ledger.startAttempt(attempt(1_800_000_000_000L))
            assertThrows(IllegalStateException::class.java) {
                ledger.enqueueOrdered {
                    ledger.finishAttempt(id, OffloadAttemptFinish(endedAtMs = 1_800_000_060_000L, end = OffloadEnd.HISTORY_COMPLETE,
                        recordsDecoded = 60, frames = 60, bytes = 60, chunks = 1))
                    error("before the verdict")
                }
            }
            assertNull("one without the other would contradict itself on the page", ledger.latestAttempt()?.end)
            ledger.enqueueOrdered {
                ledger.finishAttempt(999L, OffloadAttemptFinish(endedAtMs = 1L, end = OffloadEnd.HISTORY_COMPLETE, recordsDecoded = 0,
                    frames = 0, bytes = 0, chunks = 0))
                ledger.upsertHistoryServedLatch(HistoryServedLatchState(deviceKey = "strap", firmware = "1",
                    verdict = HistoryServedVerdict.YES, sinceMs = 1L, qualifyingAttempts = 0))
            }
            assertEquals("an attempt that is not there takes nothing else along", HistoryServedVerdict.YES,
                ledger.historyServedLatch("strap")?.verdict)
        }
    }

    @Test
    fun anEmptyRecordAfterDamageIsNotCalledNoSync() {
        val lost = GooseStrapHistory.readout(attempt = null, latch = null, damaged = true)
        assertEquals("EARLIER RECORD DAMAGED", lost.trailing)
        assertEquals(setOf("—" to "Not known"), listOf(lost.mode, lost.decoded, lost.backlog, lost.served, lost.trim, lost.end)
            .map { it.value to it.sub }.toSet())
        assertEquals("NO ATTEMPT", GooseStrapHistory.readout(attempt = null, latch = null).trailing)
    }
}
