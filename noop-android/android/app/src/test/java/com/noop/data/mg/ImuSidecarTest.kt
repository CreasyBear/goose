package com.noop.data.mg

import android.app.Application
import com.noop.ble.*
import com.noop.ble.offload.*
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.data.FileExportPublicationDestination
import com.noop.data.WhoopRepository
import com.noop.data.raw.*
import com.noop.mgcore.*
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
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

    @Test fun multiMegabyteHistoryIngestPreservesDailyBytesAndCoreRevision() = runBlocking {
        val root = temp.newFolder()
        val now = 1760000000L
        SqliteRawOutbox(app).use { daily ->
            val archive = HighRateChunkArchive(root,RawOutboxChunkArchive(daily))
            val v18 = SyntheticStrapHistory.buildR18HistoricalRecord(0,now,65)
            val meta = RawBatchMeta("daily","strap",ClockRef(now.toInt(),now.toInt()),capturedAt=now,startTs=now,endTs=now,
                frameCount=1,byteSize=v18.size)
            val baseline = (archive.archive(meta,listOf(v18)) as RawArchiveResult.Durable).receipt
            val before = daily.allocatedDiskBytes()
            val revision = CoreRuntime.dataRevision.value
            val cursor = mutableMapOf<String,Long>()
            val ledger = InMemoryHistoryOffloadLedger()
            val drain = Backfiller(repository=WhoopRepository.from(app),deviceId="strap",cursorStore=object:TrimCursorStore {
                override suspend fun set(name:String,value:Long) { cursor[name]=value }
                override suspend fun get(name:String) = cursor[name]
            },rawArchiveSink=archive,offloadLedgerProvider={ledger},wallClockMs={now*1000},
                offerCoreFrame={ check(!bankedHighRate(it)) },confirmDecodedDurability={ _,_,_,_,_,_-> true })
            drain.begin(DeviceFamily.WHOOP5,bankedByCore=true)
            drain.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START,1,now,ByteArray(8)))
            val frames = List(1800) { i ->
                val optical = i % 10 == 0
                SyntheticStrap.sealInner(ByteArray(if(optical) 2128 else 1232).apply {
                    this[0]=47; this[1]=if(optical) 20 else 21; this[2]=0x80.toByte()
                    for (b in 0..3) { this[3+b]=(i ushr (8*b)).toByte(); this[7+b]=((now+i) ushr (8*b)).toByte() }
                    if(!optical) { this[16]=100; this[622]=100 }
                })
            }
            for (f in frames) drain.ingest(f)
            drain.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END,2,now,SyntheticStrapHistory.buildNonDerivableToken(1010)))
            assertTrue(frames.sumOf { it.size }>2*1024*1024)
            assertEquals(1010L,cursor[Backfiller.LAST_END_SEEN_CURSOR])
            assertEquals(before,daily.allocatedDiskBytes())
            assertArrayEquals(v18,daily.rawFrames(baseline.batchId).single())
            assertEquals(revision,CoreRuntime.dataRevision.value)
            assertArrayEquals(RawOutboxCodec.packFrames(frames),root.listFiles()!!.single { it.extension=="frames" }.readBytes())
            assertEquals(1800,ledger.latestAttempt()!!.chunkRows.single().frames)
        }
    }

    @Test fun mixedRedeliveryKeepsDailyRowsAndSidecarObjectsIdempotent() = runBlocking {
        val root = temp.newFolder()
        val now = 1760000000L
        val dailyFrame = SyntheticStrapHistory.buildR18HistoricalRecord(0,now,65)
        val optical = SyntheticStrap.sealInner(ByteArray(2128).apply { this[0]=47; this[1]=20 })
        val mixed = listOf(optical,dailyFrame,optical)
        val meta = RawBatchMeta("mixed","strap",ClockRef(now.toInt(),now.toInt()),capturedAt=now,startTs=now,endTs=now,
            frameCount=mixed.size,byteSize=mixed.sumOf { it.size })
        SqliteRawOutbox(app).use { daily ->
            val sink = HighRateChunkArchive(root,RawOutboxChunkArchive(daily))
            val first = sink.archive(meta,mixed) as RawArchiveResult.Durable
            val before = daily.allocatedDiskBytes()
            assertEquals(first,sink.archive(meta,mixed))
            assertEquals(before,daily.allocatedDiskBytes())
            assertEquals(2,root.listFiles()!!.size)
            val receipt = root.listFiles()!!.single { it.extension=="index" }.readLines()
            assertEquals("HDH",receipt.last())
            assertArrayEquals(dailyFrame,daily.rawFrames(receipt[1]).single())
            assertArrayEquals(RawOutboxCodec.packFrames(listOf(optical,optical)),File(root,receipt[0]+".frames").readBytes())
            assertEquals(RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(mixed)),first.receipt.sha256)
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

    @Test fun type52BankedImuNeverEntersDailyRingOrCoreAcrossHomogeneousMixedAndRedeliveredChunks() = runBlocking {
        val root = temp.newFolder()
        val now = 1760000000L
        SqliteRawOutbox(app).use { daily ->
            val archive = HighRateChunkArchive(root,RawOutboxChunkArchive(daily))
            val cursor = mutableMapOf<String,Long>()
            val ledger = InMemoryHistoryOffloadLedger()
            val offered = mutableListOf<ByteArray>()
            // The JVM has no shared core, so decoded v18 rows land in a DAO that accepts every insert.
            val rows = java.lang.reflect.Proxy.newProxyInstance(com.noop.data.WhoopDao::class.java.classLoader,
                arrayOf(com.noop.data.WhoopDao::class.java)) { _,method,args ->
                when {
                    method.name.startsWith("insert") -> List((args?.get(0) as? List<*>)?.size ?: 0) { 1L }
                    method.returnType == List::class.java -> emptyList<Any>()
                    method.returnType == Int::class.javaPrimitiveType -> 0
                    method.returnType == Long::class.javaPrimitiveType -> 0L
                    method.returnType == Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            } as com.noop.data.WhoopDao
            // Each chunk arrives on its own drain, as a redelivery on a later link does.
            suspend fun chunk(frames: List<ByteArray>, trim: Long) {
                val drain = Backfiller(repository=WhoopRepository(rows),deviceId="strap",cursorStore=object:TrimCursorStore {
                    override suspend fun set(name:String,value:Long) { cursor[name]=value }
                    override suspend fun get(name:String) = cursor[name]
                },rawArchiveSink=archive,offloadLedgerProvider={ledger},wallClockMs={now*1000},
                    offerCoreFrame={ offered += it },confirmDecodedDurability={ _,_,_,_,_,_-> true })
                drain.begin(DeviceFamily.WHOOP5,bankedByCore=true)
                drain.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START,1,now,ByteArray(8)))
                for (f in frames) drain.ingest(f)
                drain.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END,2,now,SyntheticStrapHistory.buildNonDerivableToken(trim)))
            }
            fun sidecars(extension: String) = root.listFiles()!!.filter { it.extension == extension }

            // A sustained homogeneous type-52 stream: several megabytes, none of it daily material.
            val bulk = List(1800) { type52(it,now) }
            assertTrue(bulk.all { WhoopBleClient.isOffloadFrame(it,DeviceFamily.WHOOP5) && bankedHighRate(it) })
            assertTrue(bulk.sumOf { it.size } > 2*1024*1024)
            val emptyRing = daily.allocatedDiskBytes()
            val revision = CoreRuntime.dataRevision.value
            chunk(bulk,1010)
            assertEquals(1010L,cursor[Backfiller.LAST_END_SEEN_CURSOR])
            assertEquals(emptyRing,daily.allocatedDiskBytes())
            assertEquals(revision,CoreRuntime.dataRevision.value)
            assertTrue(offered.none { it[8].toInt() == 52 })
            assertArrayEquals(RawOutboxCodec.packFrames(bulk),sidecars("frames").single().readBytes())

            // The same stream interleaved with daily v18: only the v18 bytes reach the ring and the core.
            val v18 = List(3) { SyntheticStrapHistory.buildR18HistoricalRecord(it.toLong(),now+it,65) }
            val imu = List(4) { type52(5000+it,now) }
            val mixed = listOf(imu[0],v18[0],imu[1],v18[1],imu[2],v18[2],imu[3])
            chunk(mixed,1020)
            assertEquals(1020L,cursor[Backfiller.LAST_END_SEEN_CURSOR])
            val core = offered.filter { it[8].toInt() == 47 }
            assertEquals(v18.size,core.size)
            v18.indices.forEach { assertArrayEquals(v18[it],core[it]) }
            assertTrue(offered.none { it[8].toInt() == 52 })
            val receipt = sidecars("index").map { it.readLines() }.single { it.last() == "HDHDHDH" }
            val stored = daily.rawFrames(receipt[1])
            assertEquals(v18.size,stored.size)
            v18.indices.forEach { assertArrayEquals(v18[it],stored[it]) }
            assertArrayEquals(RawOutboxCodec.packFrames(imu),File(root,receipt[0]+".frames").readBytes())
            assertEquals(RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(v18)),receipt[2])

            // Redelivery of both chunks adds no ring bytes, no sidecar object and no second core offer of type 52.
            val ring = daily.allocatedDiskBytes()
            val objects = root.listFiles()!!.map { it.name to it.length() }.toSet()
            chunk(mixed,1020)
            chunk(bulk,1010)
            assertEquals(ring,daily.allocatedDiskBytes())
            assertEquals(objects,root.listFiles()!!.map { it.name to it.length() }.toSet())
            assertTrue(offered.none(::bankedHighRate))
            assertEquals(revision,CoreRuntime.dataRevision.value)
            v18.indices.forEach { assertArrayEquals(v18[it],daily.rawFrames(receipt[1])[it]) }
        }
    }

    @Test fun firstUseArchiveRootsSyncTheirParentBeforeAnyReceiptOrOpenRow() = runBlocking {
        val base = temp.newFolder()
        val banked = File(base,"banked-high-rate")
        val capture = File(base,"imu-capture")
        val index = MgWaveIndexStore(app)
        val sessions = ImuArchive(capture,index)
        // Each sync is recorded with whether a receipt or an OPEN row already existed at that moment.
        val synced = mutableListOf<Pair<File,Boolean>>()
        val real = directorySync
        directorySync = { dir ->
            val published = banked.listFiles()?.any { it.extension == "index" } == true ||
                runBlocking { sessions.list("strap").isNotEmpty() }
            synced += dir to published
            real(dir)
        }
        try {
            SqliteRawOutbox(app).use { daily ->
                val now = 1760000000L
                val frame = type52(1,now)
                val meta = RawBatchMeta("first","strap",ClockRef(now.toInt(),now.toInt()),capturedAt=now,startTs=now,endTs=now,
                    frameCount=1,byteSize=frame.size)
                assertTrue(HighRateChunkArchive(banked,RawOutboxChunkArchive(daily)).archive(meta,listOf(frame)) is RawArchiveResult.Durable)
            }
            assertTrue(banked.listFiles()!!.any { it.extension == "index" })
            fun List<File>.syncsEntryThenParent(entry: File) = contains(entry) && drop(indexOf(entry)+1).contains(entry.parentFile)
            assertTrue(synced.takeWhile { !it.second }.map { it.first }.syncsEntryThenParent(banked))

            synced.clear()
            banked.deleteRecursively()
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

    @Test fun failedExportNamesAnUnremovablePartialFileAndCommitsNoReceipt() = runBlocking {
        val archive = ImuArchive(temp.newFolder(),MgWaveIndexStore(app))
        sealed(archive,"capture",100000)
        val bundle = temp.newFile()
        val failing = FileExportPublicationDestination(bundle,onBeforeCommitDurable={throw IOException("sync failed")})
        val error = try { archive.export("capture",failing) { bundle.inputStream() }; null } catch (e: IOException) { e }
        assertEquals("sync failed · the partial export file could not be removed",imuExportFailure(error!!) { false })
        assertEquals("sync failed · the partial export file could not be removed",imuExportFailure(error) { throw SecurityException("denied") })
        assertEquals("sync failed",imuExportFailure(error) { true })
        assertEquals("Export failed · the partial export file could not be removed",imuExportFailure(IOException()) { false })
        val row = archive.list("strap").single()
        assertEquals(ImuStage.SEALED,row.stage); assertNull(row.receipt)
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
    }
}
