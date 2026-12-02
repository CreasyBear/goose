package com.noop.data.mg

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.noop.data.ExportPublicationDestination
import com.noop.mgcore.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

/** The last recovery or reclaim failure for one row. Null once that row recovers. */
internal fun addImuFault(db: SQLiteDatabase) = db.execSQL("ALTER TABLE imu_session ADD COLUMN fault TEXT")

internal data class ImuEntry(val id: String, val device: String, val started: Long, val stage: ImuStage,
    val partial: Boolean, val frames: Int, val dropped: Int, val digest: String?, val receipt: String?, val deleting: Boolean,
    val fault: String? = null)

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
 * Makes [dir] exist durably before a receipt, manifest or OPEN row relies on it. Each missing component is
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

/** The active payload has one writer. Seal follows its drain; archive actions serialize with recovery. */
internal class ImuArchive(private val root: () -> File, private val index: MgWaveIndexStore,
    private val remove: (File) -> Boolean = File::deleteRecursively) {
    constructor(root: File,index: MgWaveIndexStore,remove: (File) -> Boolean = File::deleteRecursively) : this({ root },index,remove)
    private val lock = Mutex()
    private fun dir(id: String) = File(root(), id)
    private fun payload(id: String) = File(dir(id), "session.imus")
    private fun manifest(id: String) = File(dir(id), "manifest.json")
    private suspend fun rows() = index.useDb { db ->
        db.rawQuery("SELECT id,device,started,state,partial,frames,dropped,digest,receipt,deleting,fault FROM imu_session ORDER BY started DESC",null).use {
            buildList { while (it.moveToNext()) add(ImuEntry(it.getString(0),it.getString(1),it.getLong(2),
                ImuStage.valueOf(it.getString(3)),it.getInt(4)!=0,it.getInt(5),it.getInt(6),it.getString(7),it.getString(8),it.getInt(9)!=0,it.getString(10))) }
        }
    }
    suspend fun list(device: String) = rows().filter { it.device == device && !it.deleting }
    private suspend fun row(id: String) = rows().first { it.id == id }
    private suspend fun writeManifest(entry: ImuEntry) {
        val markers = index.useDb { db -> db.rawQuery("SELECT elapsed,kind FROM imu_marker WHERE session=? ORDER BY rowid", arrayOf(entry.id)).use {
            buildList { while(it.moveToNext()) add(ImuMarker(it.getLong(0),Manoeuvre.valueOf(it.getString(1)))) }
        } }
        atomicSidecar(manifest(entry.id)) { it.write(ImuLedger.manifest(entry.frames,entry.dropped,entry.partial,entry.digest,markers).toByteArray()) }
    }
    suspend fun open(id: String, device: String, ms: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureDirDurable(dir(id))
            index.useDb { it.execSQL("INSERT INTO imu_session(id,device,started,state) VALUES(?,?,?,'OPEN')",arrayOf(id,device,ms)) }
            ensurePayload(row(id))
            writeManifest(row(id))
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
            val entry = row(id)
            check(entry.stage == ImuStage.OPEN)
            index.useDb { it.execSQL("INSERT INTO imu_marker VALUES(?,?,?)", arrayOf(id,elapsed,kind.name)) }
            writeManifest(entry)
        }
    }
    suspend fun checkpoint(id: String, dropped: Int) = index.useDb {
        it.execSQL("UPDATE imu_session SET dropped=? WHERE id=? AND state='OPEN'",arrayOf(dropped,id))
    }
    suspend fun seal(id: String, dropped: Int, partial: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock { sealLocked(row(id),dropped,partial) }
    }
    private suspend fun sealLocked(e: ImuEntry, dropped: Int, partial: Boolean) {
        ensurePayload(e)
        val file = payload(e.id)
        val frames = ImuPayload.scan(file,partial)
        val digest = ImuPayload.sha256(file)
        check(ImuLedger.permits(e.stage,ImuStage.SEALED,digest,null))
        writeManifest(e.copy(frames=frames,dropped=dropped,partial=partial,digest=digest))
        index.useDb { it.execSQL("UPDATE imu_session SET state='SEALED',partial=?,frames=?,dropped=?,digest=? WHERE id=?",
            arrayOf(if(partial) 1 else 0,frames,dropped,digest,e.id)) }
    }
    /** Each row recovers alone. A failure is recorded on its own row and never reaches another session. */
    suspend fun recover() = withContext(Dispatchers.IO) {
        lock.withLock {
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
                val state = if (failure is ImuHeaderCorrupt && !e.deleting) ImuStage.CORRUPT.name else null
                val fault = failure?.let { it.message ?: it.javaClass.simpleName }
                try {
                    index.useDb { it.execSQL("UPDATE imu_session SET fault=?,state=COALESCE(?,state) WHERE id=?",arrayOf(fault,state,e.id)) }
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
            // Reconstruct the canonical manifest from the ledger before handing bytes to SAF.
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
                    index.useDb { it.execSQL("UPDATE imu_session SET state='EXPORTED',receipt=digest,export_sha256=? WHERE id=?", arrayOf(bundleDigest,id)) }
                }
            } finally { bundle.delete() }
        }
    }
    suspend fun prune(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val e = row(id)
            check(ImuLedger.permits(e.stage,ImuStage.PRUNED,e.digest,e.receipt))
            check(ImuPayload.sha256(payload(id)) == e.digest)
            index.useDb { it.execSQL("UPDATE imu_session SET state='PRUNED' WHERE id=?",arrayOf(id)) }
            reclaim(id)
        }
    }
    private fun reclaim(id: String) { check(!dir(id).exists() || remove(dir(id))) { "Local files could not be removed" } }
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(row(id).stage != ImuStage.OPEN)
            index.useDb { it.execSQL("UPDATE imu_session SET deleting=1 WHERE id=?",arrayOf(id)) }
            finishDelete(id)
        }
    }
    private suspend fun finishDelete(id: String) {
        reclaim(id)
        index.useDb { db ->
            db.beginTransaction()
            try {
                db.delete("imu_marker","session=?",arrayOf(id)); db.delete("imu_session","id=?",arrayOf(id))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }
}
