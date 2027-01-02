package com.noop.data.mg

import android.app.Application
import com.noop.mgcore.*
import com.noop.protocol.Whoop5Ecg
import com.noop.ui.device.writeWfdb
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[34],manifest=Config.NONE)
class MgWave2FalsifierTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun noColdStartDatabaseAndSnapshotsSurviveReopenByDevice() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = context.getDatabasePath("noop_wave_index.db")
        val store = MgWaveIndexStore(context)
        assertFalse(db.exists())
        val rows = listOf(ConfigRead(116,"x","1"),ConfigRead(121,"x","03"))
        store.recordSnapshot("a",rows)
        store.range("a",RangeSample(0,90,100))
        store.range("a",RangeSample(3600,2,100))
        val other = MgWaveIndexStore(context)
        assertNull(other.summary("b").snapshot)
        assertTrue(other.summary("b").rows.isEmpty())
        assertNull(other.summary("b").capturedAtMs)
        val summaryA = other.summary("a")
        assertEquals(MgCapabilityLadder.snapshot(rows),summaryA.snapshot)
        assertEquals(12.0,summaryA.pagesPerHour!!,0.0)
        assertEquals(rows,summaryA.rows)
        assertNotNull(summaryA.capturedAtMs)
        assertTrue(summaryA.capturedAtMs!! > 0L)
    }

    @Test fun reconSummaryExposesLatestRunRowsAndTimestampWithoutChangingDigest() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = MgWaveIndexStore(context)
        val run1 = listOf(ConfigRead(116, "ff_old", "0"))
        val run2 = listOf(
            ConfigRead(121, "ecg_raw_data", "01"),
            ConfigRead(116, "ff_alpha", "1"),
            ConfigRead(118, "cfg_beta", "2"),
        )
        store.recordSnapshot("mg-1", run1)
        Thread.sleep(2)
        val beforeRun2 = System.currentTimeMillis()
        store.recordSnapshot("mg-1", run2)
        val afterRun2 = System.currentTimeMillis()
        store.range("mg-1", RangeSample(1000, 10, 100))
        store.range("mg-1", RangeSample(4600, 25, 100))

        val summary = store.summary("mg-1")
        assertEquals(MgCapabilityLadder.snapshot(run2), summary.snapshot)
        assertEquals(15.0, summary.pagesPerHour!!, 0.0)
        assertEquals(run2.sortedWith(compareBy(ConfigRead::opcode, ConfigRead::key, ConfigRead::value)), summary.rows)
        assertNotNull(summary.capturedAtMs)
        assertTrue(summary.capturedAtMs!! in beforeRun2..afterRun2)
    }
    @Test fun journalRetainsLastSyncedSecondAcrossTornTail() {
        val file = tmp.newFile()
        val journal = ClaspEcgRawJournal(file)
        journal.append(12345,byteArrayOf(0,1,-1))
        journal.append(13345,byteArrayOf(-1,42))
        RandomAccessFile(file,"rw").use { it.setLength(it.length()-2) }
        val survived = ClaspEcgRawJournal(file).replay().single()
        assertEquals(12345,survived.receivedMs)
        assertArrayEquals(byteArrayOf(0,1,-1),survived.raw)
    }
    @Test fun corruptJournalCannotSilentlyCommit() {
        val file = tmp.newFile()
        val journal = ClaspEcgRawJournal(file)
        journal.append(123,byteArrayOf(77))
        RandomAccessFile(file,"rw").use { it.seek(12); it.writeByte(76) }
        assertThrows(IOException::class.java) { journal.replay() }
    }
    @Test fun wfdbRoundTripsSignedCountsGapsAndActualRate() {
        val stream = ByteArrayOutputStream()
        writeWfdb(stream,EcgBuffer(250,"tagged fixture",listOf(-32768,null,32767)))
        ZipInputStream(stream.toByteArray().inputStream()).use { zip ->
            assertEquals("clasp.hea",zip.nextEntry.name)
            val header = zip.readBytes().decodeToString()
            assertTrue(header.startsWith("clasp 1 250 3"))
            assertTrue(header.contains("VAR (RAW) · tagged fixture"))
            assertEquals("clasp.dat",zip.nextEntry.name)
            val data = ByteBuffer.wrap(zip.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(listOf(-32768,Int.MIN_VALUE,32767),List(3){data.int})
        }
    }
    @Test fun teardownMatchesWireStopNotZero() {
        val stop = ClaspEcgSessionReducer.stopCommands.first()
        assertEquals(124,stop.opcode)
        assertEquals(Whoop5Ecg.ControlSignal.STOP.raw,stop.argument)
        assertNotEquals(0,stop.argument)
    }
}
