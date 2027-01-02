package com.noop.data.mg

import android.app.Application
import com.noop.ble.*
import com.noop.ble.offload.*
import com.noop.core.CoreRuntime
import com.noop.data.FileExportPublicationDestination
import com.noop.data.export.ChosenDocument
import com.noop.data.export.ExportTarget
import com.noop.data.export.ExportUndoLog
import com.noop.data.raw.*
import com.noop.mgcore.*
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.ui.device.SafExportPublicationDestination
import com.noop.ui.device.imuExportFailure
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[34],manifest=Config.NONE)
class ImuSidecarTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()

    /** A sync of its own, begun. The strap is told when its block is safe. */
    private fun historySync(core: HistoryCoreStandIn, archive: RawChunkArchiveSink, ledger: HistoryOffloadLedger, now: Long) = HistorySync(
        deviceId="strap",core={core},ledger={ledger},rawCopy=archive,tell={ AckDisposition.SENT },mayTell={ true },generation={ 1 },
        storedByCore={ _,_-> com.noop.data.InsertCounts() },wallClockMs={now*1000}
    ).also { sync ->
        val attempt = ledger.startAttempt(OffloadAttempt(deviceKey="strap",sessionSeq=1,trigger="manual",family="whoop5",mode=OffloadMode.ACK,startedAtMs=now*1000))
        assertTrue(sync.begin(DeviceFamily.WHOOP5,attemptId=attempt,generation=1,mayTell=true))
    }

    @Test fun multiMegabyteHistoryIngestPreservesDailyBytesAndCoreRevision() = runBlocking {
        val now = 1760000000L
        SqliteRawOutbox(app).use { daily ->
            val archive = RawOutboxChunkArchive(daily)
            val v18 = SyntheticStrapHistory.buildR18HistoricalRecord(0,now,65)
            val meta = RawBatchMeta("daily","strap",ClockRef(now.toInt(),now.toInt()),capturedAt=now,startTs=now,endTs=now,
                frameCount=1,byteSize=v18.size)
            val baseline = (archive.archive(meta,listOf(v18)) as RawArchiveResult.Durable).receipt
            val before = daily.allocatedDiskBytes()
            val revision = CoreRuntime.dataRevision.value
            val ledger = InMemoryHistoryOffloadLedger()
            val core = HistoryCoreStandIn()
            val drain = historySync(core,archive,ledger,now)
            drain.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START,1,now,ByteArray(8)))
            val frames = List(1800) { i ->
                val optical = i % 10 == 0
                SyntheticStrap.sealInner(ByteArray(if(optical) 2128 else 1232).apply {
                    this[0]=47; this[1]=if(optical) 20 else 21; this[2]=0x80.toByte()
                    for (b in 0..3) { this[3+b]=(i ushr (8*b)).toByte(); this[7+b]=((now+i) ushr (8*b)).toByte() }
                    if(!optical) { this[16]=100; this[622]=100 }
                })
            }
            for (f in frames) drain.give(f)
            drain.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END,2,now,SyntheticStrapHistory.buildNonDerivableToken(1010)))
            assertTrue(frames.sumOf { it.size }>2*1024*1024)
            assertEquals("the core has every one of them",frames,core.frames.filter(::bankedHighRate))
            assertEquals(1,drain.totals.told)
            assertEquals(0, drain.totals.framesInRawCopy)
            assertEquals(before,daily.allocatedDiskBytes())
            assertArrayEquals(v18,daily.rawFrames(baseline.batchId).single())
            assertEquals(revision,CoreRuntime.dataRevision.value)
            assertEquals(1800,ledger.latestAttempt()!!.chunkRows.single().frames)
        }
    }

    @Test fun reopenedSessionSealsPartialKeepsMarkersAndRequiresVerifiedExportToPrune() = runBlocking {
        val root = temp.newFolder()
        val first = ImuArchive(root,MgWaveIndexStore(app))
        first.open("capture","strap",100000).use { it.append(100,100050,ShortArray(600)) }
        first.mark("capture",32,Manoeuvre.GYBE)
        val payload = File(root,"capture/session.imus")
        payload.appendBytes(byteArrayOf(0,0))
        val reopened = ImuArchive(root,MgWaveIndexStore(app))
        reopened.recover()
        val sealed = reopened.list("strap").single()
        assertEquals(ImuStage.SEALED,sealed.stage); assertTrue(sealed.partial); assertEquals(1,sealed.frames)
        assertEquals(ImuPayload.sha256(payload),sealed.digest)
        try { reopened.prune(sealed.id); fail("unexported prune") } catch (_: IllegalStateException) {}
        val bundle = temp.newFile()
        val failing = FileExportPublicationDestination(bundle,onBeforeCommitDurable={throw IOException("sync failed")})
        try { reopened.export(sealed.id,failing) { bundle.inputStream() }; fail("missing sync failure") } catch (_: IOException) {}
        val dest = FileExportPublicationDestination(bundle)
        try { reopened.export(sealed.id,dest) { byteArrayOf(1).inputStream() }; fail("mismatch accepted") } catch (_: IOException) {}
        assertEquals(ImuStage.SEALED,reopened.list("strap").single().stage)
        val digests = mutableListOf<String>()
        repeat(2) {
            reopened.export(sealed.id,dest) { bundle.inputStream() }
            digests += ImuPayload.sha256(bundle)
            ZipFile(bundle).use { z ->
                val manifest = JSONObject(z.getInputStream(z.getEntry("manifest.json")).bufferedReader().readText())
                assertEquals(32,manifest.getJSONArray("markers").getJSONObject(0).getInt("elapsedMs"))
                assertEquals(sealed.digest,z.getInputStream(z.getEntry("session.imus")).use(ImuPayload::sha256))
            }
        }
        assertEquals(digests[0],digests[1])
        reopened.prune(sealed.id)
        assertEquals(ImuStage.PRUNED,reopened.list("strap").single().stage)
        assertFalse(payload.exists())
    }

    private fun type52(i: Int, now: Long) = SyntheticStrap.sealInner(ByteArray(1232).apply {
        this[0]=52; this[2]=0x80.toByte()
        for (b in 0..3) { this[3+b]=(i ushr (8*b)).toByte(); this[7+b]=((now+i) ushr (8*b)).toByte() }
        this[16]=100; this[622]=100
    })

    /** The daily ring has seven days of everything else. A day of these is 290 MB, and the core keeps them apart. */
    @Test fun type52BankedImuNeverEntersTheDailyRingAcrossHomogeneousMixedAndRedeliveredChunks() = runBlocking {
        val now = 1760000000L
        SqliteRawOutbox(app).use { daily ->
            val archive = RawOutboxChunkArchive(daily)
            val ledger = InMemoryHistoryOffloadLedger()
            val core = HistoryCoreStandIn()
            var told = 0
            // Each chunk arrives on its own drain, as a redelivery on a later link does.
            suspend fun chunk(frames: List<ByteArray>, trim: Long) {
                val drain = historySync(core,archive,ledger,now)
                drain.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START,1,now,ByteArray(8)))
                for (f in frames) drain.give(f)
                drain.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END,2,now,SyntheticStrapHistory.buildNonDerivableToken(trim)))
                val row = ledger.latestAttempt()!!.chunkRows.single()
                assertEquals(trim, row.trim)
                assertEquals(frames.size, row.frames)
                assertEquals(AckDisposition.SENT.wireName, row.ackDisposition)
                assertEquals(frames.count { !bankedHighRate(it) }, drain.totals.framesInRawCopy)
                told += drain.totals.told
            }

            // A sustained homogeneous type-52 stream: several megabytes, none of it daily material.
            val bulk = List(1800) { type52(it,now) }
            assertTrue(bulk.all { WhoopBleClient.isOffloadFrame(it,DeviceFamily.WHOOP5) && bankedHighRate(it) })
            assertTrue(bulk.sumOf { it.size } > 2*1024*1024)
            val emptyRing = daily.allocatedDiskBytes()
            val revision = CoreRuntime.dataRevision.value
            chunk(bulk,1010)
            assertEquals(1,told)
            assertEquals(emptyRing,daily.allocatedDiskBytes())
            assertEquals(revision,CoreRuntime.dataRevision.value)
            assertEquals(bulk,core.frames.filter(::bankedHighRate))

            // The same stream interleaved with daily v18: only the v18 bytes reach the ring, and the core gets all in their order.
            val v18 = List(3) { SyntheticStrapHistory.buildR18HistoricalRecord(it.toLong(),now+it,65) }
            val imu = List(4) { type52(5000+it,now) }
            val mixed = listOf(imu[0],v18[0],imu[1],v18[1],imu[2],v18[2],imu[3])
            core.frames.clear()
            chunk(mixed,1020)
            assertEquals(2,told)
            assertEquals(mixed,core.frames.subList(1,1+mixed.size))
            fun ring() = runBlocking { daily.allBatches().flatMap { daily.rawFrames(it.batchId) } }
            assertEquals(v18.map { it.toList() },ring().map { it.toList() })

            // Redelivery of both chunks adds no ring bytes.
            val bytes = daily.allocatedDiskBytes()
            chunk(mixed,1020)
            chunk(bulk,1010)
            assertEquals(4,told)
            assertEquals(bytes,daily.allocatedDiskBytes())
            assertEquals(revision,CoreRuntime.dataRevision.value)
            assertEquals(v18.map { it.toList() },ring().map { it.toList() })
        }
    }

    @Test fun theFirstCaptureSyncsItsParentsBeforeAnyOpenRow() = runBlocking {
        val base = temp.newFolder()
        val capture = File(base,"imu-capture")
        val index = MgWaveIndexStore(app)
        val sessions = ImuArchive(capture,index)
        // Each sync is recorded with whether an OPEN row already existed at that moment.
        val synced = mutableListOf<Pair<File,Boolean>>()
        val real = directorySync
        directorySync = { dir ->
            synced += dir to runBlocking { sessions.list("strap").isNotEmpty() }
            real(dir)
        }
        try {
            fun List<File>.syncsEntryThenParent(entry: File) = contains(entry) && drop(indexOf(entry)+1).contains(entry.parentFile)
            sessions.open("capture","strap",100000).close()
            assertEquals(ImuStage.OPEN,sessions.list("strap").single().stage)
            val beforeRow = synced.takeWhile { !it.second }.map { it.first }
            assertTrue(beforeRow.syncsEntryThenParent(capture))
            assertTrue(beforeRow.syncsEntryThenParent(File(capture,"capture")))
        } finally { directorySync = real }
    }

    private suspend fun sealed(archive: ImuArchive, id: String, started: Long) {
        archive.open(id,"strap",started).use { it.append(started/1000,started+50,ShortArray(600)) }
        archive.seal(id,0,false)
    }

    private suspend fun assertExports(archive: ImuArchive, id: String) {
        val bundle = temp.newFile()
        archive.export(id,FileExportPublicationDestination(bundle)) { bundle.inputStream() }
        assertEquals(ImuStage.EXPORTED,archive.list("strap").single { it.id == id }.stage)
    }

    @Test fun corruptFixedLengthTailRecoversItsPrefixAndCorruptHeaderStaysOnItsOwnRow() = runBlocking {
        val root = temp.newFolder()
        val first = ImuArchive(root,MgWaveIndexStore(app))
        sealed(first,"healthy",100000)
        first.open("torn","strap",200000).use { out -> repeat(2) { out.append(200L+it,200050,ShortArray(600)) } }
        first.mark("torn",40,Manoeuvre.TACK)
        val torn = File(root,"torn/session.imus")
        val prefix = ImuPayload.sha256(torn)
        // A whole block of the declared length whose zlib bytes do not inflate: not an EOF.
        torn.appendBytes(java.nio.ByteBuffer.allocate(12+64).putInt(1).putInt(1220).putInt(64).array())
        first.open("broken","strap",300000).use { it.append(300,300050,ShortArray(600)) }
        val broken = File(root,"broken/session.imus")
        broken.writeBytes(ByteArray(broken.length().toInt()) { 0x5a })
        val damaged = broken.readBytes()

        val reopened = ImuArchive(root,MgWaveIndexStore(app))
        reopened.recover()
        val rows = reopened.list("strap").associateBy { it.id }
        assertEquals(setOf("healthy","torn","broken"),rows.keys)
        rows.getValue("torn").let {
            assertEquals(ImuStage.SEALED,it.stage); assertTrue(it.partial); assertEquals(2,it.frames)
            assertEquals(prefix,it.digest); assertNull(it.fault)
        }
        assertEquals(prefix,ImuPayload.sha256(torn))
        rows.getValue("broken").let {
            assertEquals(ImuStage.CORRUPT,it.stage); assertNull(it.digest)
            assertEquals("IMU payload header is unreadable",it.fault)
        }
        assertArrayEquals(damaged,broken.readBytes())
        assertEquals(ImuStage.SEALED,rows.getValue("healthy").stage)
        assertExports(reopened,"healthy")
        assertExports(reopened,"torn")
        try { reopened.export("broken",FileExportPublicationDestination(temp.newFile())) { null }; fail("corrupt export") } catch (_: IllegalStateException) {}
        sealed(reopened,"fresh",400000)
        assertExports(reopened,"fresh")
        // A later start leaves the corrupt row as it is, and the wearer can remove it.
        ImuArchive(root,MgWaveIndexStore(app)).recover()
        assertEquals(ImuStage.CORRUPT,reopened.list("strap").single { it.id == "broken" }.stage)
        reopened.delete("broken")
        assertFalse(File(root,"broken").exists())
        assertEquals(setOf("healthy","torn","fresh"),reopened.list("strap").map { it.id }.toSet())
    }

    @Test fun failingPendingReclaimIsRecordedOnItsRowWhileHealthySessionsAndNewCapturesProceed() = runBlocking {
        val root = temp.newFolder()
        var stuck = setOf("pruned","deleted")
        val archive = ImuArchive(root,MgWaveIndexStore(app)) { it.name !in stuck && it.deleteRecursively() }
        for ((i,id) in listOf("healthy","pruned","deleted").withIndex()) sealed(archive,id,100000L*(i+1))
        assertExports(archive,"pruned")
        // Both rows persist their intent, then fail to reclaim their files.
        try { archive.prune("pruned"); fail("prune reclaimed") } catch (_: IllegalStateException) {}
        try { archive.delete("deleted"); fail("delete reclaimed") } catch (_: IllegalStateException) {}
        archive.open("crashed","strap",400000).use { it.append(400,400050,ShortArray(600)) }

        archive.recover()
        val rows = archive.list("strap").associateBy { it.id }
        assertEquals(setOf("healthy","pruned","crashed"),rows.keys)
        assertEquals("Local files could not be removed",rows.getValue("pruned").fault)
        assertEquals(ImuStage.PRUNED,rows.getValue("pruned").stage)
        assertEquals(ImuStage.SEALED,rows.getValue("crashed").stage)
        assertTrue(File(root,"deleted").exists())
        assertExports(archive,"healthy")
        sealed(archive,"fresh",500000)
        assertExports(archive,"fresh")

        stuck = emptySet()
        archive.recover()
        assertNull(archive.list("strap").single { it.id == "pruned" }.fault)
        assertFalse(File(root,"pruned").exists())
        assertFalse(File(root,"deleted").exists())
    }

    @Test fun failedExportSaysWhyAndCommitsNoReceipt() = runBlocking {
        val archive = ImuArchive(temp.newFolder(),MgWaveIndexStore(app))
        sealed(archive,"capture",100000)
        val bundle = temp.newFile()
        val failing = FileExportPublicationDestination(bundle,onBeforeCommitDurable={throw IOException("sync failed")})
        val error = try { archive.export("capture",failing) { bundle.inputStream() }; null } catch (e: IOException) { e }
        assertEquals("sync failed",imuExportFailure(error!!) { })
        assertEquals("Export failed",imuExportFailure(IOException()) { })
        val row = archive.list("strap").single()
        assertEquals(ImuStage.SEALED,row.stage); assertNull(row.receipt)
    }

    /** strap-78 and data-09: the motion session goes by the one writer of all exports, with the note for the next start. */
    @Test fun aMotionSessionIsWrittenByTheOneWriter() = runBlocking {
        val archive = ImuArchive(temp.newFolder(),MgWaveIndexStore(app))
        sealed(archive,"capture",100000)
        val before = byteArrayOf(9,8,7)
        val file = temp.newFile().apply { writeBytes(before) }
        val notes = File(temp.newFolder(),"export-undo")
        fun reach(document: File) = ExportTarget({ document.inputStream() },{ document.outputStream() })
        fun destination() = SafExportPublicationDestination(ChosenDocument(notes,file.path,reach(file)))
        fun kept() = notes.walk().filter { it.isFile }.count()

        // The archive reads another content back, so there is no receipt and the earlier file returns.
        destination().use { to ->
            val error = try { archive.export("capture",to) { byteArrayOf(1).inputStream() }; null } catch (e: IOException) { e }
            assertEquals("Export verification failed",imuExportFailure(error!!,to::undo))
        }
        assertArrayEquals(before,file.readBytes()); assertEquals(0,kept())
        assertNull(archive.list("strap").single().receipt)

        // The phone dies half way: the next start puts it back.
        val log = ExportUndoLog(notes,file.path,reach(file))
        ChosenDocument(log.folder,reach(file).read,reach(file).open,log).Steps().content.use { it.write(byteArrayOf(1,2)) }
        assertArrayEquals(byteArrayOf(1,2),file.readBytes())
        log.over()
        ExportUndoLog.settle(notes,ownRun="the next one") { reach(File(it)) }
        assertArrayEquals(before,file.readBytes()); assertEquals(0,kept())

        destination().use { archive.export("capture",it) { file.inputStream() } }
        assertEquals(ImuStage.EXPORTED,archive.list("strap").single().stage)
        ZipFile(file).use { assertNotNull(it.getEntry("session.imus")) }
        assertEquals(0,kept())
    }

    /** strap-78, on a real document: an earlier export stands there, and the new one fails after it was opened. */
    @Test fun aFailedExportLeavesTheEarlierFileAsItWasAndAnEmptyOneToo() {
        val earlier = temp.newFile().apply { writeBytes(byteArrayOf(9,8,7)) }
        val before = com.noop.export.EarlierDocument.of(temp.root) { earlier.inputStream() }
        earlier.writeBytes(byteArrayOf(1))   // a part of the new export
        before.undo(open = { earlier.outputStream() })
        assertArrayEquals(byteArrayOf(9,8,7), earlier.readBytes())
        earlier.writeBytes(byteArrayOf(1))
        val full = assertThrows(IOException::class.java) { before.undo(open = { null }) }
        assertEquals("Export failed, and the earlier file could not be put back", full.message)
        assertEquals(full.message, imuExportFailure(IOException("sync failed")) { throw full })
        before.close()

        val fresh = temp.newFile()
        com.noop.export.EarlierDocument.of(temp.root) { fresh.inputStream() }.use { new ->
            new.undo(open = { error("opened") })
        }
        assertTrue(fresh.exists())
    }

    @Test fun indexWrittenByTheVersion3SchemaGainsTheFaultColumnAndKeepsItsSessions() = runBlocking {
        val path = app.getDatabasePath(MgWaveIndexStore.DATABASE)
        path.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path,null).use { db ->
            createImuTable(db)
            db.execSQL("INSERT INTO imu_session(id,device,started,state) VALUES('earlier','strap',1,'OPEN')")
            db.version = 3
        }
        val root = temp.newFolder()
        File(root,"earlier").mkdirs()
        File(root,"earlier/session.imus").writeBytes(ByteArray(24))
        val archive = ImuArchive(root,MgWaveIndexStore(app))
        archive.recover()
        val row = archive.list("strap").single()
        assertEquals(ImuStage.CORRUPT,row.stage)
        assertEquals("IMU payload header is unreadable",row.fault)
        sealed(archive,"fresh",200000)
        assertTrue(android.database.sqlite.SQLiteDatabase.deleteDatabase(path))
        assertEquals("both stand in their files now",listOf("fresh","earlier"),ImuArchive(root,MgWaveIndexStore(app)).list("strap").map { it.id })
    }

    /** strap-103: the index was the only list of the recordings, and one lost index took them all from the page. */
    @Test fun aLostIndexTakesNoRecordingWithIt() = runBlocking {
        val root = temp.newFolder()
        val index = MgWaveIndexStore(app)
        val archive = ImuArchive(root,index)
        sealed(archive,"kept",100000)
        assertExports(archive,"kept")
        sealed(archive,"pruned",200000)
        assertExports(archive,"pruned")
        archive.prune("pruned")
        sealed(archive,"deleted",300000)
        archive.delete("deleted")
        archive.open("running","strap",400000).use { it.append(400,400050,ShortArray(600)) }
        archive.mark("running",32,Manoeuvre.GYBE)
        archive.checkpoint("running",3)
        index.pool("strap",AgreementReading("none",0,0,0,0,null))
        assertTrue(android.database.sqlite.SQLiteDatabase.deleteDatabase(app.getDatabasePath(MgWaveIndexStore.DATABASE)))

        val made = ImuArchive(root,MgWaveIndexStore(app))
        made.recover()
        val rows = made.list("strap")
        assertEquals(listOf("running","pruned","kept"),rows.map { it.id })
        assertEquals(listOf(ImuStage.SEALED,ImuStage.PRUNED,ImuStage.EXPORTED),rows.map { it.stage })
        assertEquals(listOf(400000L,200000L,100000L),rows.map { it.started })
        assertEquals(3,rows.first().dropped)
        assertEquals(listOf(ImuMarker(32,Manoeuvre.GYBE)),rows.first().markers)
        assertTrue(rows.none { it.isFoundAgain })
        assertTrue(made.list("another strap").isEmpty())
    }

    /** An index that was lost before this version leaves the folders alone. They do not say which strap it was. */
    @Test fun aRecordingOfWhichOnlyTheFolderIsLeftIsListedAgain() = runBlocking {
        val root = temp.newFolder()
        val before = ImuArchive(root,MgWaveIndexStore(app))
        before.open("done","strap",100000).use { it.append(100,100050,ShortArray(600)) }
        before.mark("done",32,Manoeuvre.TACK)
        before.seal("done",2,false)
        before.open("running","strap",200000).use { it.append(200,200050,ShortArray(600)) }
        for (id in listOf("done","running")) assertTrue(File(root,"$id.json").delete())
        File(root,"empty").mkdirs()

        val archive = ImuArchive(root,MgWaveIndexStore(app))
        archive.recover()
        val rows = archive.list("any strap")
        assertEquals(listOf("running","done"),rows.map { it.id })
        assertTrue(rows.all { it.isFoundAgain && it.stage == ImuStage.SEALED && it.frames == 1 })
        assertEquals("when its first second came",listOf(200050L,100050L),rows.map { it.started })
        assertEquals(listOf(true,false),rows.map { it.partial })
        assertEquals(2,rows.last().dropped)
        assertEquals(listOf(ImuMarker(32,Manoeuvre.TACK)),rows.last().markers)
        assertExports(archive,"done")
        archive.delete("running")
        ImuArchive(root,MgWaveIndexStore(app)).also { it.recover() }.list("strap").single().let {
            assertEquals("done",it.id); assertEquals(ImuStage.EXPORTED,it.stage)
        }
    }
}
