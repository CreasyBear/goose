package com.noop.data.mg

import android.app.Application
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Looper
import com.noop.ble.ClaspEcgController
import com.noop.ble.EcgCaptureLifecycleState
import com.noop.ble.EcgCaptureStopLatch
import com.noop.core.CoreEcg
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.data.export.ChosenDocument
import com.noop.mgcore.*
import com.noop.protocol.Framing
import com.noop.protocol.Whoop5Ecg
import com.noop.ui.device.LocalCreateDocument
import com.noop.ui.device.exportLocalStrip
import com.noop.ui.device.isLocalAcquisitionDocument
import com.noop.ui.device.stripFilename
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[34],manifest=Config.NONE)
class ClaspClosureTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()

    private fun frame(seq: Int, second: Int, progress: Int, counts: List<Int>,
                      flags: Int = 10): ByteArray {
        val payload = ByteBuffer.allocate(23 + 2*counts.size).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(seq).putInt(second).putShort(0)
        payload.put(2).put(flags.toByte()).put(1).put(1).put(progress.toByte()).put(0)
        payload.put(70).put(70).putShort(600).put(0).putShort(counts.size.toShort())
        counts.forEach { payload.putShort(it.toShort()) }
        return Framing.puffinCommandFrame(cmd=0,seq=17,payload=payload.array(),type=43)
    }

    @Test fun journalReplayClearsLostAndRegressedWindowsAndKeepsBeatTimes() = runBlocking {
        val file = temp.newFile()
        val journal = ClaspEcgRawJournal(file)
        val full = List(100) { if (it==20 || it==70) 900 else 0 }
        val frames = listOf(
            frame(1,100,10,listOf(111)), frame(2,101,15,listOf(222),flags=0),
            frame(3,102,10,listOf(333)), frame(4,103,5,listOf(444)),
            frame(5,104,12,full.take(45)), frame(6,104,12,emptyList()),
            frame(7,105,55,full), frame(9,107,90,full), frame(10,108,100,emptyList()),
            frame(11,109,100,listOf(555)))
        frames.forEachIndexed { i, bytes -> journal.append(i.toLong(),bytes) }
        val replay = journal.replay()
        assertEquals(frames.size,replay.size)
        val window = ClaspReadingWindow.select(replay.map { it.receivedMs to Whoop5Ecg.r17FromFrame(it.raw)!! })!!
        assertEquals(2,window.interruptions)
        assertEquals(listOf(5L,7L,null,9L),window.slots.map { it.packet?.sequence })
        val samples = window.samples()
        assertEquals(400,samples.size)
        assertTrue(samples.subList(45,100).all { it==null })
        assertTrue(samples.subList(200,300).all { it==null })
        assertEquals(900,samples[320])
        val signal = EcgSignalAnalysis.analyze(EcgBuffer(100,EcgHonestyContract.R17_RATE,samples))
        assertEquals(listOf(1700.0,3700.0),signal.intervals.map { it.endMs })
        assertEquals(listOf(500.0,500.0),signal.intervals.map { it.ms })
        assertNull(ClaspReadingWindow.select(replay.take(8).map { it.receivedMs to Whoop5Ecg.r17FromFrame(it.raw)!! }))
        val entry = JournalEntry(UUID.randomUUID().toString(),"mg",0L)
        val target = temp.newFile()
        val archive = ClaspEcgArchive(app,MgWaveIndexStore(app),openCore={},saveReading={ body ->
            target.writeText(body.toString())
            true
        })
        archive.prepare(entry)
        frames.forEachIndexed { i,bytes -> archive.journal(entry).append(i.toLong(),bytes) }
        assertTrue(archive.commit(entry))
        val persisted = org.json.JSONObject(target.readText())
        assertEquals(2,persisted.getInt("interruptions"))
        val packets = persisted.getJSONArray("packets")
        assertEquals(listOf(5L,7L,8L,9L),(0 until packets.length()).map { packets.getJSONObject(it).getLong("sequence") })
        assertEquals(listOf(45,100,0,100),(0 until packets.length()).map { packets.getJSONObject(it).getJSONArray("samples").length() })
        assertTrue(packets.getJSONObject(2).getBoolean("isPlaceholder"))
        assertEquals(frames.size,archive.journal(entry).replay().size)

    }

    @Test fun zeroSampleRestartClearsStoredPacketsAndAnalyzedWaveform() = checkRestart(emptyList(), 2)

    @Test fun sameSequenceSampledRestartClearsStoredPacketsAndAnalyzedWaveform() = checkRestart(listOf(777), 1)

    private fun checkRestart(restartSamples: List<Int>, restartSequence: Int) = runBlocking {
        fun beat(peak: Int) = List(100) { if (it == 40) peak else 0 }
        val frames = listOf(frame(1, 100, 30, beat(1200)),
            frame(restartSequence, 101, 30, restartSamples, flags = 8),
            frame(3, 102, 40, beat(600)), frame(3, 102, 40, beat(888)), frame(4, 103, 100, emptyList()))
        val entry = JournalEntry(UUID.randomUUID().toString(), "mg", 0)
        lateinit var stored: org.json.JSONObject
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, saveReading = { stored = it; true })
        archive.prepare(entry)
        val journal = archive.journal(entry)
        frames.forEachIndexed { i, raw -> journal.append(1000L * i, raw) }
        assertTrue(archive.commit(entry))
        val packets = stored.getJSONArray("packets")
        assertEquals(1, packets.length())
        assertEquals(3L, packets.getJSONObject(0).getLong("sequence"))
        assertEquals(beat(600), packets.getJSONObject(0).getJSONArray("samples").let { a ->
            (0 until a.length()).map { a.getInt(it) } })
        assertEquals(2L, stored.getLong("startTs"))
        assertEquals(0, stored.getInt("interruptions"))
        val decoded = journal.replay().map { it.receivedMs to Whoop5Ecg.r17FromFrame(it.raw)!! }
        assertEquals(beat(600), ClaspReadingWindow.select(decoded)!!.samples())
        val template = File(app.filesDir, "clasp-ecg/beat_" + entry.id.replace("-", "") + ".dat")
        val counts = ByteBuffer.wrap(template.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        assertEquals(List(67) { if (it == 24) 600 else 0 }, List(counts.remaining()) { counts.get() })
        var state = ClaspEcgSessionReducer.reduce(ClaspSession(), ClaspEvent.Start)
        for ((ms, packet) in decoded.take(2)) state = ClaspEcgSessionReducer.reduce(state, packet.event(ms))
        assertEquals(CapturePhase.Arming, state.phase)
        assertEquals(0, state.samples)
        assertEquals(0, state.losses)
    }

    @Test fun rawStrapNormalizationRejectsPhoneCorrectedAndUnqualifiedHistory() {
        for (tag in listOf("phone-receipt","strap-clock-corrected","unknown-legacy","imported"))
            assertNull(rawStrapInterval(5,tag,101,100,250.0,700.0))
        assertNull(rawStrapInterval(7,"strap-clock-raw",101,100,250.0,700.0))
        assertEquals(1250.0,rawStrapInterval(5,"strap-clock-raw",101,100,250.0,700.0)!!.endMs,0.0)
    }

    @Test fun remoteProviderAndCancelledPickerWriteNothingAndFilenameIsIdFree() {
        val picker = LocalCreateDocument("text/csv").createIntent(app,stripFilename("csv"))
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY,false))
        assertTrue(picker.getStringExtra(Intent.EXTRA_TITLE)!!.matches(Regex("goose_clasp_ecg_[0-9]{8}_[0-9]{4}\\.csv")))
        fun export(uri: Uri?) = exportLocalStrip(uri,{ isLocalAcquisitionDocument(app,it) },{ error("opened") }) { error("rendered") }
        assertNull(export(null))
        assertEquals("Choose device storage to export",export(Uri.parse("content://cloud.example/document/1")))
        assertTrue(temp.root.list()!!.isEmpty())
    }

    @Test fun stagedPayloadPrecedesDestinationAndFailedCopyLeavesNothingBehind() {
        val dest = Uri.parse("content://local/document/strip")
        var rendered = false
        assertThrows(IOException::class.java) {
            exportLocalStrip(dest,{true},{ ChosenDocument(temp.root, read = { ByteArrayInputStream(ByteArray(0)) }, open = {
                assertTrue(rendered)
                object : OutputStream() { override fun write(b: Int) = throw IOException("disk full") }
            }) }) { out -> out.write(byteArrayOf(1,2,3)); rendered=true }
        }
        assertTrue(rendered)
        assertTrue(temp.root.list()!!.isEmpty())
    }

    @Test fun failedExportPutsTheFileItWasReplacingBack() {
        val dest = Uri.parse("content://local/document/strip")
        val earlier = byteArrayOf(9,8,7)
        var content = earlier
        var opens = 0
        assertThrows(IOException::class.java) {
            exportLocalStrip(dest,{true},{ ChosenDocument(temp.root, read = { ByteArrayInputStream(content) }, open = {
                opens++
                content = ByteArray(0)
                if (opens == 1) object : OutputStream() { override fun write(b: Int) = throw IOException("disk full") }
                else object : ByteArrayOutputStream() { override fun close() { content = toByteArray() } }
            }) }) { out -> out.write(byteArrayOf(1,2,3)) }
        }
        assertArrayEquals(earlier,content)
        assertTrue(temp.root.list()!!.isEmpty())

        // The strip could not even be drawn: the earlier file was never opened.
        opens = 0
        assertThrows(IOException::class.java) {
            exportLocalStrip(dest,{true},{
                ChosenDocument(temp.root, read = { ByteArrayInputStream(content) }, open = { error("opened") })
            }) { out -> out.write(1); throw IOException("no room") }
        }
        assertArrayEquals(earlier,content)
    }

    private fun awaitMain(predicate: () -> Boolean) {
        val until = System.nanoTime()+10_000_000_000L
        while (!predicate() && System.nanoTime()<until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate())
    }

    @Test fun refusedOffWithContinuousR17SealsDiskAndLeavesStopReachable() {
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
        val latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
        val lease = CaptureTransferLease()
        val index = MgWaveIndexStore(app)
        var started = false
        var connected = true
        var sends = 0
        val controller = ClaspEcgController(app,scope,{"mg"},{1},{latch},lease,{false},{connected},
            { started=true },{ sends++ },ClaspEcgArchive(app,index,openCore={}), bleDispatcher = Dispatchers.Main.immediate)
        try {
            StrapNativeSession.followActive("mg")
            controller.start()
            awaitMain { started }
            val file = File(app.filesDir,"clasp-ecg").listFiles()!!.single { it.extension == "r17" }
            val raw = frame(1,100,10,listOf(42))
            controller.packet(raw,100)
            awaitMain { file.length()>0 }
            connected = false
            controller.stop()
            awaitMain { latch.stateFor("mg")==EcgCaptureLifecycleState.STOP_PENDING }
            val firstAttempt = latch.currentStopAttemptId("mg")
            repeat(4) {
                val before = file.length()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                controller.packet(raw,(it+1)*1000L)
                latch.onR17FrameReceived("mg",(it+1)*1000L)
                awaitMain { file.length() > before }
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            val sealed = file.length()
            repeat(500) { i ->
                controller.packet(raw,6000L+i)
                latch.onR17FrameReceived("mg",6000L+i)
            }
            assertEquals(sealed,file.length())
            assertEquals(firstAttempt,latch.currentStopAttemptId("mg"))
            assertEquals(0,sends)
            assertTrue(controller.state.value.blocksHistory)
            assertFalse(lease.beginHistory(10))
            assertEquals(EcgCaptureLifecycleState.STOP_PENDING,latch.evaluateQuietWindow("mg",7000))
            connected = true
            controller.stop()
            awaitMain { sends==1 }
        } finally {
            scope.cancel()
            CoreRuntime.resetScopeForTest()
        }
    }

    /** An earlier recording that can no longer be read says nothing about the strip that was just taken. */
    @Test fun aStripIsSavedAlsoWhenAnEarlierOneCannotBeRead() {
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
        var latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
        val saved = java.util.concurrent.CopyOnWriteArrayList<String>()
        val archive = ClaspEcgArchive(app,MgWaveIndexStore(app),openCore={},saveReading={ saved += it.getString("id"); true })
        val earlier = JournalEntry(UUID.randomUUID().toString(),"mg",0L)
        runBlocking { archive.prepare(earlier) }
        File(app.filesDir,"clasp-ecg/${earlier.id}.r17").writeBytes(ByteArray(32) { -1 })
        var started = false
        val controller = ClaspEcgController(app,scope,{"mg"},{1},{latch},CaptureTransferLease(),{false},{true},
            { started=true },{},archive, bleDispatcher = Dispatchers.Main.immediate)
        try {
            StrapNativeSession.followActive("mg")
            controller.start()
            awaitMain { started }
            val file = File(app.filesDir,"clasp-ecg").listFiles()!!.single { it.extension == "r17" && it.nameWithoutExtension != earlier.id }
            val beat = List(100) { if (it == 40) 1200 else 0 }
            listOf(frame(1,100,90,beat),frame(2,101,100,emptyList())).forEachIndexed { i, raw ->
                val before = file.length()
                controller.packet(raw,1000L*i)
                awaitMain { file.length() > before }
            }
            awaitMain { controller.state.value.phase == CapturePhase.StopPending }
            latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())   // the strap has confirmed the stop
            controller.verified("mg")
            awaitMain { controller.state.value.phase == CapturePhase.Completed }
            assertEquals(listOf(file.nameWithoutExtension),saved.toList())
            assertEquals("An earlier strip could not be saved. Its recording is still on this phone.",controller.status.value)
        } finally {
            scope.cancel()
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test fun oversizedJournalCannotAppendOrReplayBeyondDiskCap() {
        val file = temp.newFile()
        val journal = ClaspEcgRawJournal(file)
        RandomAccessFile(file,"rw").use { it.setLength(ClaspEcgRawJournal.MAX_BYTES) }
        assertThrows(IOException::class.java) { journal.append(10,byteArrayOf(1)) }
        assertEquals(ClaspEcgRawJournal.MAX_BYTES,file.length())
        RandomAccessFile(file,"rw").use { it.setLength(ClaspEcgRawJournal.MAX_BYTES+1) }
        assertThrows(IOException::class.java) { journal.replay() }
    }

    @Test fun tombstoneSurvivesCrashAfterReadingDeletionAndPurgesEveryArtifact() = runBlocking {
        val index = MgWaveIndexStore(app)
        val entry = JournalEntry(UUID.randomUUID().toString(),"mg",1)
        val strip = AgreementReading(entry.id,8,8,8,7,2.0)
        val saved = mutableSetOf(entry.id)
        val archive = ClaspEcgArchive(app,index,openCore={},deleteReading={
            assertTrue(saved.remove(it))
            throw IOException("process interrupted after core deletion")
        })
        archive.prepare(entry)
        archive.journal(entry).append(1,byteArrayOf(4))
        val dir = File(app.filesDir,"clasp-ecg")
        val name = "beat_"+entry.id.replace("-","")
        for (ext in listOf("dat","hea")) File(dir,"$name.$ext").writeText("wave")
        assertEquals(1,index.pool("mg",strip).n)
        try { archive.delete(entry.id); fail("simulated crash") } catch (_: IOException) {}
        assertTrue(saved.isEmpty())
        assertEquals("the raw file, what is known of it, the wave in two, and the mark",5,dir.list()!!.size)
        val reopened = MgWaveIndexStore(app)
        assertEquals(listOf(entry.id),reopened.pendingDeletions())
        var deletes = 0
        val recovery = ClaspEcgArchive(app,reopened,openCore={},deleteReading={ error("not a tap") },finishDelete={ deletes++; CoreEcg.Files.GONE })
        recovery.recoverDeletions()
        assertEquals(listOf("deleted.json"),dir.list()!!.toList())
        assertTrue(reopened.isDeleted(entry.id))
        assertTrue(reopened.unfinished("mg").isEmpty())
        assertTrue(reopened.pendingDeletions().isEmpty())
        assertFalse(recovery.commit(entry)) // stale pre-delete recovery work cannot reopen the journal
        assertEquals(0,reopened.pool("mg",strip).n) // even a concurrent viewer cannot reinsert it
        assertTrue(deletes>0)
        SQLiteDatabase.openDatabase(app.getDatabasePath("noop_wave_index.db").path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            for (table in listOf("journal","agreement")) db.rawQuery("SELECT count(*) FROM $table",null).use {
                assertTrue(it.moveToFirst()); assertEquals(0,it.getInt(0))
            }
        }
    }

    @Test fun failedCorePurgeImmediatelyHidesTombstoneFromOpenList() = runBlocking {
        val index = MgWaveIndexStore(app)
        val rows = CoreEcg.parseList("""{"readings":[{"id":"A","startTs":1},{"id":"B","startTs":2}]}""")!!
        val archive = ClaspEcgArchive(app, index, openCore = {}, deleteReading = { null })
        val controller = ClaspEcgController(app, this, {"mg"}, {1}, { error("unexpected latch access") },
            CaptureTransferLease(), {false}, {false}, {}, {}, archive, bleDispatcher = Dispatchers.Main.immediate)

        val deletion = async(Dispatchers.Default) { controller.delete("A") }
        awaitMain { deletion.isCompleted }
        deletion.await()
        assertEquals(listOf("B"), archive.visibleReadings(rows, archive.tombstonedIds.first()).map { it.id })
        assertEquals(listOf("A", "B"), rows.map { it.id })
        assertEquals(listOf("A"), index.pendingDeletions())
    }

    @Test fun tombstoneHidesReadingWhileCorePurgeIsBlocked() = checkOpenListDuringPurge(failPurge = false)

    @Test fun failedPurgePreservesRowsRefreshedDuringDeletion() = checkOpenListDuringPurge(failPurge = true)

    private fun checkOpenListDuringPurge(failPurge: Boolean) = runBlocking {
        val index = MgWaveIndexStore(app)
        val all = CoreEcg.parseList("""{"readings":[{"id":"A","startTs":1},{"id":"B","startTs":2},{"id":"C","startTs":3}]}""")!!
        val rows = MutableStateFlow(all.take(2))
        val purging = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val archive = ClaspEcgArchive(app, index, openCore = {}, deleteReading = {
            purging.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            if (failPurge) null else all.drop(1)
        }, finishDelete = { CoreEcg.Files.GONE })
        val controller = ClaspEcgController(app, this, {"mg"}, {1}, { error("unexpected latch access") },
            CaptureTransferLease(), {false}, {false}, {}, {}, archive, bleDispatcher = Dispatchers.Main.immediate)
        val displayed = rows.combine(archive.tombstonedIds, archive::visibleReadings).produceIn(this)
        suspend fun nextIds() = withTimeout(5000) { displayed.receive().map { it.id } }
        try {
            assertEquals(listOf("A", "B"), nextIds())
            val deletion = async(Dispatchers.Default) { controller.delete("A") }
            withTimeout(5000) { purging.await() }
            assertTrue(index.isDeleted("A"))
            assertEquals(listOf("B"), nextIds())
            if (failPurge) {
                rows.value = all
                assertEquals(listOf("B", "C"), nextIds())
            }
            assertFalse(deletion.isCompleted)
            release.countDown()
            awaitMain { deletion.isCompleted }
            deletion.await()
            val reopened = ClaspEcgArchive(app, MgWaveIndexStore(app))
            val durableIds = reopened.tombstonedIds.first()
            assertEquals(setOf("A"), durableIds)
            assertEquals(if (failPurge) listOf("A") else emptyList<String>(), index.pendingDeletions())
            assertEquals(if (failPurge) listOf("B", "C") else listOf("B"),
                archive.visibleReadings(rows.value, durableIds).map { it.id })
        } finally {
            release.countDown()
            displayed.cancel()
        }
    }

    @Test fun deletingSecondStripRetriesFirstTombstoneAndHidesItFromListViewerAndExport() =
        checkSecondDelete(storageRecovered = false)

    @Test fun recoveredStoragePurgesFirstTombstoneWhenDeletingSecondStrip() =
        checkSecondDelete(storageRecovered = true)

    private fun checkSecondDelete(storageRecovered: Boolean) = runBlocking {
        val index = MgWaveIndexStore(app)
        val rows = CoreEcg.parseList("""{"readings":[{"id":"A","startTs":1},{"id":"B","startTs":2},{"id":"C","startTs":3}]}""")!!.toMutableList()
        val attempts = mutableListOf<String>()
        var refuseFirst = true
        val detailReads = mutableListOf<String>()
        val archive = ClaspEcgArchive(app, index, openCore = {}, deleteReading = { id ->
            attempts += id
            if (id == "A" && refuseFirst) throw IOException("core row still present")
            rows.removeAll { it.id == id }
            rows.toList()
        }, finishDelete = { id ->
            attempts += id
            if (id == "A" && refuseFirst) throw IOException("core row still present")
            rows.removeAll { it.id == id }
            CoreEcg.Files.GONE
        }, readDetail = { id ->
            detailReads += id
            rows.find { it.id == id }?.let { CoreEcg.Detail(it, listOf(42), null) }
        })
        assertEquals(listOf(42), archive.withReading("A") { it.samples })
        try { archive.delete("A"); fail("expected core deletion failure") } catch (_: IOException) {}
        assertEquals(listOf("A"), index.pendingDeletions())
        refuseFirst = !storageRecovered
        assertEquals(listOf("C"), archive.delete("B").map { it.id })
        // The core is asked once more of both, because it says when their files may go.
        assertEquals(listOf("A", "B", "A", "B"), attempts)
        assertEquals(if (storageRecovered) listOf("C") else listOf("A", "C"), rows.map { it.id })
        assertEquals(if (storageRecovered) emptyList() else listOf("A"), index.pendingDeletions())
        assertNull(archive.withReading<Unit>("A") { error("rendered tombstoned strip") })
        val destination = Uri.parse("content://local/document/strip")
        assertNull(archive.withReading("A") {
            exportLocalStrip(destination, { true }, { error("opened") }) { error("rendered") }
        })
        assertEquals(listOf("A"), detailReads)
        assertTrue(temp.root.list()!!.isEmpty())
        refuseFirst = false
        archive.recoverDeletions()
        assertEquals(listOf("C"), rows.map { it.id })
        assertTrue(index.pendingDeletions().isEmpty())
        assertEquals(listOf(42), archive.withReading("C") { it.samples })
    }

    @Test fun upgradeDropsUnqualifiedV1ComparisonsAndKeepsCaptureJournalRows() = runBlocking {
        val path = app.getDatabasePath("noop_wave_index.db")
        path.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path,null).use { db ->
            db.execSQL("CREATE TABLE agreement(id TEXT PRIMARY KEY, device TEXT, matched INTEGER, total INTEGER, diff REAL)")
            db.execSQL("CREATE TABLE journal(id TEXT PRIMARY KEY, device TEXT, started INTEGER, state TEXT)")
            db.execSQL("INSERT INTO journal VALUES('kept','mg',0,'open')")
            repeat(10) { db.execSQL("INSERT INTO agreement VALUES(?,'mg',8,16,1.0)",arrayOf(it.toString())) }
            db.version=1
        }
        File(app.filesDir,"clasp-ecg").apply { mkdirs() }.resolve("kept.r17").createNewFile()
        assertEquals(JournalEntry("kept","mg",0),MgWaveIndexStore(app).unfinished("mg").single())
        assertTrue(SQLiteDatabase.deleteDatabase(path))
        val store = MgWaveIndexStore(app)
        assertEquals("it stands in its file now","kept",store.unfinished("mg").single().id)
        assertEquals(0,store.pool("mg",AgreementReading("none",0,0,0,0,null)).n)
    }

    /** F4b: nothing of a strip is lost while its delete can be undone, and all of it goes after that. */
    @Test fun aDeletedStripKeepsItsFilesUntilItsUndoIsOver() = runBlocking {
        val index = MgWaveIndexStore(app)
        val rows = CoreEcg.parseList("""{"readings":[{"id":"A","startTs":1}]}""")!!
        val entry = JournalEntry(UUID.randomUUID().toString(), "mg", 1)
        var files = CoreEcg.Files.HELD
        val archive = ClaspEcgArchive(app, index, openCore = {}, deleteReading = { rows }, finishDelete = { files })
        val raw = File(app.filesDir, "clasp-ecg/${entry.id}.r17")
        archive.prepare(entry)
        index.journalState(entry.id, "saved")

        archive.delete(entry.id)
        archive.recoverDeletions()
        assertTrue(raw.exists())
        assertTrue("it is hidden at once", index.isDeleted(entry.id))

        files = CoreEcg.Files.BACK
        archive.recoverDeletions()
        assertTrue(raw.exists())
        assertFalse(index.isDeleted(entry.id))
        assertEquals(emptySet<String>(), archive.deletions.value)

        files = CoreEcg.Files.HELD
        archive.delete(entry.id)
        files = CoreEcg.Files.GONE
        archive.recoverDeletions()
        assertFalse(raw.exists())
        assertTrue(index.pendingDeletions().isEmpty())
        assertTrue("a late save does not bring it back", index.isDeleted(entry.id))
    }

    /** strap-103: a capture that was not saved yet was in the index alone, and so was the mark of a deleted strip. */
    @Test fun aLostIndexTakesNoCaptureAndNoDeletionWithIt() = runBlocking {
        val index = MgWaveIndexStore(app)
        val waits = JournalEntry(UUID.randomUUID().toString(),"mg",1_000)
        val saved = JournalEntry(UUID.randomUUID().toString(),"mg",2_000)
        val archive = ClaspEcgArchive(app,index,openCore={},deleteReading={ null })
        archive.prepare(waits); archive.prepare(saved)
        index.journalState(saved.id,"saved")
        try { archive.delete("A"); fail("the core did not delete it") } catch (_: IOException) {}
        index.pool("mg",AgreementReading("none",0,0,0,0,null))
        assertTrue(SQLiteDatabase.deleteDatabase(app.getDatabasePath("noop_wave_index.db")))

        val made = MgWaveIndexStore(app)
        assertEquals(listOf(waits),made.unfinished("mg"))
        assertTrue(made.unfinished("another strap").isEmpty())
        assertEquals(listOf("A"),made.pendingDeletions())
        assertTrue("and the strips are compared again",made.comparedIds().isEmpty())
    }

    /** An index that was lost before this version leaves the raw files alone. */
    @Test fun aRawFileOfWhichNothingIsKnownIsSavedUnlessTheCoreHasIt() = runBlocking {
        val inCore = JournalEntry(UUID.randomUUID().toString(),"mg",1)
        val unsaved = JournalEntry(UUID.randomUUID().toString(),"mg",2)
        val stored = mutableListOf<String>()
        val reading = CoreEcg.parseList("""{"readings":[{"id":"${inCore.id}","startTs":1}]}""")!!.single()
        val archive = ClaspEcgArchive(app,MgWaveIndexStore(app),openCore={},saveReading={ stored += it.getString("id"); true },
            readDetail={ id -> reading.takeIf { it.id == id }?.let { CoreEcg.Detail(it,listOf(42),null) } })
        for (entry in listOf(inCore,unsaved)) {
            archive.prepare(entry)
            for ((i,raw) in listOf(frame(1,100,30,List(100) { 7 }),frame(2,101,100,emptyList())).withIndex())
                archive.journal(entry).append(1000L*i,raw)
            assertTrue(File(app.filesDir,"clasp-ecg/${entry.id}.json").delete())
        }
        val found = archive.index.unfinished("mg")
        assertEquals(setOf(inCore.id,unsaved.id),found.map { it.id }.toSet())
        assertTrue(found.all { it.isFoundAgain && it.device == "mg" })
        assertEquals(setOf(unsaved.id),found.filter { archive.commit(it) }.map { it.id }.toSet())
        assertEquals(listOf(unsaved.id),stored)
        assertTrue("each is settled",archive.index.unfinished("mg").isEmpty())
    }

    @Test fun failedReconKeepsLastCompleteDigestAcrossRestart() = runBlocking {
        val index = MgWaveIndexStore(app)
        val rows = listOf(ConfigRead(115,"count","1"),ConfigRead(116,"x","0"),ConfigRead(121,"x","01"))
        index.recordSnapshot("mg",rows)
        index.partialRecon("mg",MgCapabilityLadder.partial(2,5))
        assertEquals("PARTIAL · 2/5 KEYS · "+MgCapabilityLadder.snapshot(rows),MgWaveIndexStore(app).summary("mg").snapshot)
        assertFalse(MgCapabilityLadder.rows(null,true,true,false).last().canReturn)
    }
}
