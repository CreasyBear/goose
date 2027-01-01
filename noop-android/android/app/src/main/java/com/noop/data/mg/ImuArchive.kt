package com.noop.data.mg

import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.noop.data.ExportPublicationDestination
import com.noop.mgcore.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun createImuTable(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE imu_session(id TEXT PRIMARY KEY, device TEXT NOT NULL, started INTEGER NOT NULL,
        state TEXT NOT NULL, partial INTEGER NOT NULL DEFAULT 0, frames INTEGER NOT NULL DEFAULT 0,
        dropped INTEGER NOT NULL DEFAULT 0, digest TEXT, receipt TEXT, export_sha256 TEXT, deleting INTEGER NOT NULL DEFAULT 0)""")
    db.execSQL("CREATE TABLE imu_marker(session TEXT NOT NULL, elapsed INTEGER NOT NULL, kind TEXT NOT NULL)")
}

internal fun addImuFault(db: SQLiteDatabase) = db.execSQL("ALTER TABLE imu_session ADD COLUMN fault TEXT")

/** [fault] is the last failure to recover or reclaim this one, and null once that works. */
internal data class ImuEntry(val id: String, val device: String, val started: Long, val stage: ImuStage,
    val partial: Boolean = false, val frames: Int = 0, val dropped: Int = 0, val digest: String? = null, val receipt: String? = null,
    val deleting: Boolean = false, val fault: String? = null, val markers: List<ImuMarker> = emptyList()) {
    /** Only its folder was there. What was recorded is whole, and which strap it came from is not known. */
    val isFoundAgain get() = device.isEmpty()
}

private fun markersOf(facts: JSONObject?): List<ImuMarker> {
    val all = facts?.optJSONArray("markers") ?: return emptyList()
    return (0 until all.length()).map { all.getJSONObject(it) }
        .map { ImuMarker(it.getLong("elapsedMs"),Manoeuvre.valueOf(it.getString("kind"))) }
}

/** The sessions that an earlier version listed in the index alone. */
private fun indexedSessions(db: SQLiteDatabase): List<ImuEntry> {
    val markers = db.rawQuery("SELECT session,elapsed,kind FROM imu_marker ORDER BY rowid",null).use {
        buildList { while (it.moveToNext()) add(it.getString(0) to ImuMarker(it.getLong(1),Manoeuvre.valueOf(it.getString(2)))) }
    }.groupBy({ it.first },{ it.second })
    return db.rawQuery("SELECT id,device,started,state,partial,frames,dropped,digest,receipt,deleting,fault FROM imu_session",null).use {
        buildList { while (it.moveToNext()) add(ImuEntry(it.getString(0),it.getString(1),it.getLong(2),
            ImuStage.valueOf(it.getString(3)),it.getInt(4)!=0,it.getInt(5),it.getInt(6),it.getString(7),it.getString(8),it.getInt(9)!=0,
            it.getString(10),markers[it.getString(0)].orEmpty())) }
    }
}

internal fun atomicSidecar(file: File, write: (FileOutputStream) -> Unit) {
    val directory = requireNotNull(file.parentFile)
    ensureDirDurable(directory)
    val temp = File.createTempFile("stage-", ".tmp", directory)
    try {
        FileOutputStream(temp).use { write(it); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        directorySync(directory)
    } finally { temp.delete() }
}

/** Every directory fsync the sidecar archives request. Tests observe the order through it. */
@Volatile internal var directorySync: (File) -> Unit = ::forceDirectory

private fun forceDirectory(directory: File) {
    try {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (e: IOException) {
        // Android and every POSIX host open a directory read-only, so a failure there is a real one.
        if (File.separatorChar == '/') throw e
        Log.w("ImuArchive", "Directory sync is unsupported on this host; ${directory.name} relies on file syncs", e)
    }
}

private val durableDirectories = ConcurrentHashMap.newKeySet<File>()

/**
 * Makes [dir] exist durably before a receipt, a manifest or the facts of a recording rely on it. Each missing component is
 * created, then synced together with the parent that owns its new entry. A directory found on disk is synced
 * once per process, because an earlier process may have died between its mkdir and that sync.
 */
internal fun ensureDirDurable(dir: File) {
    val path = dir.absoluteFile
    if (path.isDirectory && path in durableDirectories) return
    val parent = requireNotNull(path.parentFile) { "archive directory has no parent" }
    if (!path.isDirectory) {
        ensureDirDurable(parent)
        check(path.mkdir() || path.isDirectory) { "archive directory unavailable" }
    }
    directorySync(path)
    directorySync(parent)
    durableDirectories.add(path)
}

/**
 * The motion recordings. Each has a folder with what was recorded, and `<id>.json` beside that folder with all else that is known of
 * it. That file is the only place for it: there is no list that could lose a recording. Its manifest is written from it.
 *
 * The active payload has one writer. Seal follows its drain; archive actions serialize with recovery.
 */
internal class ImuArchive(private val root: () -> File, private val index: MgWaveIndexStore,
    private val remove: (File) -> Boolean = File::deleteRecursively) {
    constructor(root: File,index: MgWaveIndexStore,remove: (File) -> Boolean = File::deleteRecursively) : this({ root },index,remove)
    private val lock = Mutex()
    private fun dir(id: String) = File(root(), id)
    private fun payload(id: String) = File(dir(id), "session.imus")
    private fun manifest(id: String) = File(dir(id), "manifest.json")
    private fun facts(id: String) = File(root(), "$id.json")
    private fun save(e: ImuEntry) = writeFacts(facts(e.id),JSONObject().put("device",e.device).put("started",e.started)
        .put("stage",e.stage.name).put("partial",e.partial).put("frames",e.frames).put("dropped",e.dropped).put("digest",e.digest)
        .put("receipt",e.receipt).put("deleting",e.deleting).put("fault",e.fault)
        .put("markers",JSONArray(e.markers.map { JSONObject().put("elapsedMs",it.elapsedMs).put("kind",it.kind.name) })))
    private fun entry(id: String): ImuEntry? = readFacts(facts(id))?.let {
        try {
            ImuEntry(id,it.getString("device"),it.getLong("started"),ImuStage.valueOf(it.getString("stage")),it.getBoolean("partial"),
                it.getInt("frames"),it.getInt("dropped"),it.textOrNull("digest"),it.textOrNull("receipt"),it.getBoolean("deleting"),
                it.textOrNull("fault"),markersOf(it))
        } catch (x: JSONException) { null } catch (x: IllegalArgumentException) { null }
    }
    private fun rows() = root().listFiles().orEmpty().filter { it.isFile && it.extension == "json" }
        .mapNotNull { entry(it.nameWithoutExtension) }.sortedByDescending { it.started }
    /** One whose strap is not known is listed under every strap. */
    suspend fun list(device: String) = withContext(Dispatchers.IO) { rows().filter { (it.device == device || it.isFoundAgain) && !it.deleting } }
    private fun row(id: String) = entry(id) ?: throw IOException("Recording unavailable")
    private fun writeManifest(e: ImuEntry) = atomicSidecar(manifest(e.id)) {
        it.write(ImuLedger.manifest(e.frames,e.dropped,e.partial,e.digest,e.markers).toByteArray())
    }
    suspend fun open(id: String, device: String, ms: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureDirDurable(dir(id))
            val entry = ImuEntry(id,device,ms,ImuStage.OPEN)
            save(entry)
            ensurePayload(entry)
            writeManifest(entry)
            ImuPayload(payload(id))
        }
    }
    private fun ensurePayload(entry: ImuEntry) {
        val file = payload(entry.id)
        if (file.exists()) return
        ensureDirDurable(dir(entry.id))
        val tmp = File(dir(entry.id), "header.tmp")
        ImuPayload.create(tmp,entry.started/1000)
        Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE)
        directorySync(dir(entry.id))
    }
    suspend fun mark(id: String, elapsed: Long, kind: Manoeuvre) = withContext(Dispatchers.IO) {
        lock.withLock {
            val entry = row(id).let { it.copy(markers=it.markers+ImuMarker(elapsed,kind)) }
            check(entry.stage == ImuStage.OPEN)
            save(entry)
            writeManifest(entry)
        }
    }
    suspend fun checkpoint(id: String, dropped: Int) = withContext(Dispatchers.IO) {
        lock.withLock {
            val entry = row(id)
            if (entry.stage == ImuStage.OPEN) save(entry.copy(dropped=dropped))
        }
    }
    suspend fun seal(id: String, dropped: Int, partial: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock { sealLocked(row(id),dropped,partial) }
    }
    private fun sealLocked(e: ImuEntry, dropped: Int, partial: Boolean) {
        ensurePayload(e)
        val file = payload(e.id)
        val frames = ImuPayload.scan(file,partial)
        val digest = ImuPayload.sha256(file)
        check(ImuLedger.permits(e.stage,ImuStage.SEALED,digest,null))
        val sealed = e.copy(stage=ImuStage.SEALED,frames=frames,dropped=dropped,partial=partial,digest=digest)
        writeManifest(sealed)
        save(sealed)
    }
    /** What an earlier version listed in the index alone goes to the files, one by one, and leaves the index. */
    private suspend fun takeFromIndex() {
        if (!index.exists) return
        try {
            for (e in index.useDb(::indexedSessions)) {
                val known = entry(e.id)
                if (known == null) {
                    if (dir(e.id).isDirectory || e.deleting || e.stage == ImuStage.PRUNED) save(e)
                } else if (known.isFoundAgain) {
                    save(known.copy(device=e.device,started=e.started,markers=known.markers.ifEmpty { e.markers }))
                }
                index.useDb { it.delete("imu_marker","session=?",arrayOf(e.id)); it.delete("imu_session","id=?",arrayOf(e.id)) }
            }
        } catch (x: SQLException) {
            Log.w("ImuArchive","The index of an earlier version cannot be read. Its recordings are found by their folders",x)
        }
    }
    /** What a folder tells of a recording that nothing else is known of. Its time is that of its first second. */
    private fun foundAgain(id: String): ImuEntry {
        val manifest = readFacts(manifest(id))
        val digest = manifest?.textOrNull("sha256")
        return ImuEntry(id,"",ImuPayload.firstReceivedMs(payload(id)) ?: payload(id).lastModified(),
            if (digest == null) ImuStage.OPEN else ImuStage.SEALED,manifest?.optBoolean("partial") ?: false,
            manifest?.optInt("frames") ?: 0,manifest?.optInt("dropped") ?: 0,digest,markers=markersOf(manifest))
    }
    private fun findAgain() {
        for (id in root().listFiles().orEmpty().map { it.name }) if (payload(id).isFile && entry(id) == null) try {
            save(foundAgain(id))
        } catch (x: Exception) {
            Log.w("ImuArchive","One recording could not be listed again",x)
        }
    }
    /** Each session recovers alone. A failure is written down with its own session and never reaches another. */
    suspend fun recover() = withContext(Dispatchers.IO) {
        lock.withLock {
            takeFromIndex()
            findAgain()
            for (e in rows()) {
                val failure = try {
                    when {
                        e.deleting -> finishDelete(e.id)
                        e.stage == ImuStage.OPEN -> sealLocked(e,e.dropped,true)
                        e.stage == ImuStage.PRUNED -> reclaim(e.id)
                    }
                    null
                } catch (x: Exception) {
                    if (x is CancellationException) throw x
                    x
                }
                if (failure == null && (e.fault == null || e.deleting || e.stage == ImuStage.CORRUPT)) continue
                // Only an unreadable header is final. Any other failure keeps its state for the next start.
                val isCorrupt = failure is ImuHeaderCorrupt && !e.deleting
                val now = entry(e.id) ?: continue
                try {
                    save(now.copy(fault=failure?.let { it.message ?: it.javaClass.simpleName },stage=if (isCorrupt) ImuStage.CORRUPT else now.stage))
                } catch (x: Exception) {
                    if (x is CancellationException) throw x
                    Log.w("ImuArchive","Recovery outcome for one session was not recorded",x)
                }
            }
        }
    }
    suspend fun export(id: String, destination: ExportPublicationDestination, readBack: () -> InputStream?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val e = row(id)
            check(e.stage in setOf(ImuStage.SEALED,ImuStage.EXPORTED))
            val file = payload(id)
            check(ImuPayload.sha256(file) == e.digest && ImuPayload.scan(file,false) == e.frames)
            // Write the canonical manifest again from what is known before handing bytes to SAF.
            writeManifest(e)
            val bundle = File.createTempFile("export-", ".zip",dir(id))
            try {
                ZipOutputStream(bundle.outputStream().buffered()).use { zip ->
                    for (part in listOf(manifest(id),file)) {
                        zip.putNextEntry(ZipEntry(part.name).apply { time = 0L })
                        part.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                    }
                }
                val bundleDigest = ImuPayload.sha256(bundle)
                (destination.openTarget() ?: throw IOException("Document unavailable")).use { target ->
                    bundle.inputStream().use { it.copyTo(target.outputStream) }
                    target.outputStream.flush()
                    target.commitDurable()
                }
                val written = readBack()?.use(ImuPayload::sha256)
                if (written != bundleDigest) throw IOException("Export verification failed")
                if (e.stage == ImuStage.SEALED) {
                    check(ImuLedger.permits(e.stage,ImuStage.EXPORTED,e.digest,e.digest))
                    save(e.copy(stage=ImuStage.EXPORTED,receipt=e.digest))
                }
            } finally { bundle.delete() }
        }
    }
    suspend fun prune(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val e = row(id)
            check(ImuLedger.permits(e.stage,ImuStage.PRUNED,e.digest,e.receipt))
            check(ImuPayload.sha256(payload(id)) == e.digest)
            save(e.copy(stage=ImuStage.PRUNED))
            reclaim(id)
        }
    }
    private fun reclaim(id: String) { check(!dir(id).exists() || remove(dir(id))) { "Local files could not be removed" } }
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val e = row(id)
            check(e.stage != ImuStage.OPEN)
            save(e.copy(deleting=true))
            finishDelete(id)
        }
    }
    /** The facts go last, so that a delete which stops half way is finished at the next start. */
    private fun finishDelete(id: String) {
        reclaim(id)
        check(!facts(id).exists() || facts(id).delete()) { "Local files could not be removed" }
        directorySync(root())
    }
}
