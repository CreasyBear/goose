package com.noop.data.mg

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.noop.mgcore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class JournalEntry(val id: String, val device: String, val startedMs: Long)
internal data class ReconSummary(
    val snapshot: String?,
    val pagesPerHour: Double?,
    val rows: List<ConfigRead> = emptyList(),
    val capturedAtMs: Long? = null,
)

internal class MgWaveIndexStore(context: Context) {
    companion object { const val DATABASE = "noop_wave_index.db" }
    private val helper = object : SQLiteOpenHelper(context.applicationContext, DATABASE, null, 4) {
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
    internal suspend fun <T> useDb(action: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) { action(helper.writableDatabase) }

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
    suspend fun night(device: String, night: String, n: MotionNight) = useDb {
        it.execSQL("INSERT OR REPLACE INTO bunk VALUES(?,?,?,?,?,?,?,?,?,?)",
            arrayOf(device,night,n.samples,n.rmsG,n.swellBandRmsG,n.xVariance,n.yVariance,n.zVariance,n.stillFraction,n.classification))
    }
    suspend fun openJournal(e: JournalEntry) = useDb {
        it.execSQL("INSERT INTO journal VALUES(?,?,?,'open')", arrayOf(e.id,e.device,e.startedMs))
    }
    suspend fun journalState(id: String, state: String) = useDb {
        it.execSQL("UPDATE journal SET state=? WHERE id=?",arrayOf(state,id))
    }
    suspend fun unfinished(device: String) = useDb { db ->
        db.rawQuery("SELECT id,started FROM journal WHERE device=? AND state='open' ORDER BY started",arrayOf(device)).use {
            buildList { while (it.moveToNext()) add(JournalEntry(it.getString(0),device,it.getLong(1))) }
        }
    }
    suspend fun markDeleted(id: String) = useDb {
        it.execSQL("INSERT OR REPLACE INTO deleted_capture VALUES(?,1)",arrayOf(id))
    }

    suspend fun pendingDeletions() = useDb { db ->
        db.rawQuery("SELECT id FROM deleted_capture WHERE pending=1",null).use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
    }

    suspend fun deletedIds() = useDb { db ->
        db.rawQuery("SELECT id FROM deleted_capture",null).use {
            buildSet { while (it.moveToNext()) add(it.getString(0)) }
        }
    }

    suspend fun isDeleted(id: String) = useDb { db ->
        db.rawQuery("SELECT 1 FROM deleted_capture WHERE id=?",arrayOf(id)).use { it.moveToFirst() }
    }

    suspend fun finishDeletion(id: String) = useDb { db ->
        db.beginTransaction()
        try {
            db.delete("agreement","id=?",arrayOf(id))
            db.delete("journal","id=?",arrayOf(id))
            db.execSQL("UPDATE deleted_capture SET pending=0 WHERE id=?",arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    suspend fun forgetAgreement(id: String) = useDb { it.delete("agreement","id=?",arrayOf(id)) }

    suspend fun pool(device: String, a: AgreementReading): PooledAgreement = useDb { db ->
        db.beginTransaction()
        try {
            db.delete("agreement","id=?",arrayOf(a.id))
            if (a.eligible) db.execSQL("INSERT INTO agreement SELECT ?,?,?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM deleted_capture WHERE id=?)",
                arrayOf(a.id,device,a.matched,a.ecgCount,a.opticalCount,a.successivePairs,a.rmssdDifferenceMs,a.id))
            val readings = db.rawQuery("SELECT id,matched,ecg,optical,pairs,diff FROM agreement WHERE device=? AND id NOT IN (SELECT id FROM deleted_capture)",arrayOf(device)).use {
                buildList { while (it.moveToNext()) add(AgreementReading(it.getString(0),it.getInt(1),it.getInt(2),it.getInt(3),it.getInt(4),it.getDouble(5))) }
            }
            db.setTransactionSuccessful()
            EcgAgreement.pool(readings)
        } finally { db.endTransaction() }
    }
}
