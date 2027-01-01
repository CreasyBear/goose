package com.noop.data.mg

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.noop.data.OneStore
import com.noop.data.StoreOpenHelper
import com.noop.mgcore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** [isFoundAgain]: only the raw file is there. The strap is the one that asked, and the time is that of the file. */
internal data class JournalEntry(val id: String, val device: String, val startedMs: Long, val isFoundAgain: Boolean = false)
internal data class ReconSummary(
    val snapshot: String?,
    val pagesPerHour: Double?,
    val rows: List<ConfigRead> = emptyList(),
    val capturedAtMs: Long? = null,
)

private class MgWaveIndexDb(context: Context, name: String) : StoreOpenHelper(context, name, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE config(device TEXT, run TEXT, t INTEGER, opcode INTEGER, name TEXT, value TEXT, PRIMARY KEY(device,run,opcode,name))")
        db.execSQL("CREATE INDEX config_latest ON config(device,t DESC)")
        db.execSQL("CREATE TABLE fill(device TEXT, t INTEGER, page INTEGER, capacity INTEGER, PRIMARY KEY(device,t))")
        db.execSQL("CREATE TABLE bunk(device TEXT, night TEXT, n INTEGER, rms REAL, swell REAL, vx REAL, vy REAL, vz REAL, still REAL, class TEXT, PRIMARY KEY(device,night))")
        db.execSQL("CREATE TABLE journal(id TEXT PRIMARY KEY, device TEXT, started INTEGER, state TEXT)")
        createV2(db)
        createImuTable(db)
        addImuFault(db)
    }
    private fun createV2(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE agreement(id TEXT PRIMARY KEY, device TEXT, matched INTEGER, ecg INTEGER, optical INTEGER, pairs INTEGER, diff REAL NOT NULL)")
        db.execSQL("CREATE TABLE deleted_capture(id TEXT PRIMARY KEY, pending INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE partial_recon(device TEXT PRIMARY KEY, verdict TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            db.execSQL("DROP TABLE agreement") // v1 compared unqualified clock domains.
            createV2(db)
        }
        if (old < 3) createImuTable(db)
        if (old < 4) addImuFault(db)
    }
}

/**
 * The index holds no recording, and nothing that a recording needs: when it is damaged, a new one begins and nothing recorded is lost. It
 * has the comparisons of the ECG strips, which are made again from the core ([ClaspEcgArchive.compareAll]), and what the strap last
 * answered about its own settings, which it answers again. What is known of the captures is in files beside them. Their tables here
 * are of earlier versions, and are emptied into those files.
 */
internal class MgWaveIndexStore(private val context: Context) {
    companion object {
        const val DATABASE = "noop_wave_index.db"
        private val store = OneStore(DATABASE, ::MgWaveIndexDb)
    }
    private val app = context.applicationContext
    internal val exists get() = app.getDatabasePath(DATABASE).isFile
    private val helper = store.helper(context)
    internal suspend fun <T> useDb(action: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) { helper.twiceAtMost(action) }

    suspend fun recordSnapshot(device: String, rows: List<ConfigRead>) = useDb { db ->
        val run = java.util.UUID.randomUUID().toString()
        val at = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.delete("partial_recon","device=?",arrayOf(device))
            for (row in rows.distinct()) db.execSQL("INSERT OR REPLACE INTO config VALUES(?,?,?,?,?,?)",
                arrayOf(device, run, at, row.opcode, row.key, row.value))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    suspend fun partialRecon(device: String, verdict: String) = useDb {
        it.execSQL("INSERT OR REPLACE INTO partial_recon VALUES(?,?)",arrayOf(device,verdict))
    }
    suspend fun range(device: String, s: RangeSample) = useDb {
        it.execSQL("INSERT OR REPLACE INTO fill VALUES(?,?,?,?)", arrayOf(device,s.second,s.writePage,s.capacity))
    }
    suspend fun summary(device: String): ReconSummary = useDb { db ->
        var capturedAtMs: Long? = null
        val rows = db.rawQuery(
            "SELECT opcode,name,value,t FROM config WHERE device=? AND run=(SELECT run FROM config WHERE device=? ORDER BY t DESC LIMIT 1) ORDER BY opcode,name,value",
            arrayOf(device, device),
        ).use {
            buildList {
                while (it.moveToNext()) {
                    if (capturedAtMs == null && !it.isNull(3)) capturedAtMs = it.getLong(3)
                    add(ConfigRead(it.getInt(0), it.getString(1), it.getString(2)))
                }
            }
        }
        val samples = db.rawQuery("SELECT t,page,capacity FROM fill WHERE device=? ORDER BY t DESC LIMIT 2", arrayOf(device)).use {
            buildList { while (it.moveToNext()) add(RangeSample(it.getLong(0),it.getLong(1),it.getLong(2))) }
        }
        val partial = db.rawQuery("SELECT verdict FROM partial_recon WHERE device=?",arrayOf(device)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val snapshot = listOfNotNull(partial,MgCapabilityLadder.snapshot(rows)).joinToString(" · ").ifEmpty { null }
        ReconSummary(
            snapshot = snapshot,
            pagesPerHour = if (samples.size == 2) MgCapabilityLadder.pagesPerHour(samples[1],samples[0]) else null,
            rows = rows,
            capturedAtMs = capturedAtMs,
        )
    }

    /** The folder of [ClaspEcgArchive]. */
    private val captures by lazy { ClaspCaptureFiles(File(context.filesDir,"clasp-ecg")) }
    private val moving = Mutex()
    private var isMoved = false

    private suspend fun <T> inFiles(action: (ClaspCaptureFiles) -> T): T = withContext(Dispatchers.IO) {
        moving.withLock { if (!isMoved) isMoved = moveCaptures() }
        action(captures)
    }

    /** Whether the captures and the deletions that an earlier version kept here alone are in their files now. */
    private suspend fun moveCaptures(): Boolean = try {
        if (exists) {
            val rows = useDb { db ->
                db.rawQuery("SELECT id,device,started,state FROM journal",null).use {
                    buildList { while (it.moveToNext()) add(JournalEntry(it.getString(0),it.getString(1),it.getLong(2)) to it.getString(3)) }
                }
            }
            for ((entry,state) in rows) captures.take(entry,state)
            captures.mark(useDb { db ->
                db.rawQuery("SELECT id,pending FROM deleted_capture",null).use {
                    buildMap { while (it.moveToNext()) put(it.getString(0),it.getInt(1)!=0) }
                }
            })
            useDb { it.delete("journal",null,null); it.delete("deleted_capture",null,null) }
        }
        true
    } catch (e: IOException) { notMoved(e) } catch (e: SQLException) { notMoved(e) }

    /** The raw files are all there, and are found without the index. */
    private fun notMoved(e: Exception): Boolean { Log.w("MgWaveIndex","what the index knew of the ECG captures was not moved",e); return false }

    suspend fun openJournal(e: JournalEntry) = inFiles { it.open(e) }
    suspend fun journalState(id: String, state: String) = inFiles { it.setState(id,state) }
    suspend fun unfinished(device: String) = inFiles { it.unfinished(device) }
    suspend fun markDeleted(id: String) = inFiles { it.mark(mapOf(id to true)) }
    /** The delete was undone. */
    suspend fun unmarkDeleted(id: String) = inFiles { it.unmark(id) }
    suspend fun pendingDeletions() = inFiles { files -> files.marked().filterValues { it }.keys.toList() }
    suspend fun deletedIds(): Set<String> = inFiles { it.marked().keys }
    suspend fun isDeleted(id: String) = id in deletedIds()
    suspend fun finishDeletion(id: String) {
        inFiles { it.mark(mapOf(id to false)) }
        // A comparison that stays is of a deleted strip, and [pool] leaves those out.
        try { forgetAgreement(id) } catch (e: SQLException) { Log.w("MgWaveIndex","a comparison of a deleted strip stays",e) }
    }

    suspend fun forgetAgreement(id: String) = useDb { it.delete("agreement","id=?",arrayOf(id)) }

    suspend fun comparedIds(): Set<String> = useDb { db ->
        db.rawQuery("SELECT id FROM agreement",null).use { buildSet { while (it.moveToNext()) add(it.getString(0)) } }
    }

    /** Each strip that was compared is written down, also one that does not count, so that [comparedIds] knows it. */
    suspend fun pool(device: String, a: AgreementReading): PooledAgreement {
        val deleted = deletedIds()
        return useDb { db ->
            db.beginTransaction()
            try {
                db.delete("agreement","id=?",arrayOf(a.id))
                if (a.id !in deleted) db.execSQL("INSERT INTO agreement VALUES(?,?,?,?,?,?,?)",
                    arrayOf(a.id,device,a.matched,a.ecgCount,a.opticalCount,a.successivePairs,a.rmssdDifferenceMs ?: 0.0))
                val readings = db.rawQuery("SELECT id,matched,ecg,optical,pairs,diff FROM agreement WHERE device=?",arrayOf(device)).use {
                    buildList { while (it.moveToNext()) add(AgreementReading(it.getString(0),it.getInt(1),it.getInt(2),it.getInt(3),it.getInt(4),it.getDouble(5))) }
                }
                db.setTransactionSuccessful()
                EcgAgreement.pool(readings.filter { it.id !in deleted })
            } finally { db.endTransaction() }
        }
    }
}
