package com.noop.data

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.os.Looper
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.SynchronousExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ble.HistoryCoreStandIn
import com.noop.ble.HistorySync
import com.noop.ble.LiveStoreStandIn
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.WhoopBleClient
import com.noop.ble.give
import com.noop.ble.beginBackfill
import com.noop.ble.flushLive
import com.noop.ble.flushStandardHr
import com.noop.ble.ingestLiveFrame
import com.noop.ble.ingestStandardHr
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.ToldBlock
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.InMemoryRawChunkArchive
import com.noop.ble.shutdownAndAwaitActorTeardown
import com.noop.ble.waitUntil
import com.noop.ble.waitingReadings
import com.noop.core.CoreDeviceData
import com.noop.core.CoreReadCache
import com.noop.core.CoreRecord
import com.noop.core.CoreWrite
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.protocol.StandardHrContact
import com.noop.widget.StressPoint
import com.noop.widget.StressWidgetRefreshWorker
import com.noop.widget.WidgetSnapshot
import com.noop.widget.WidgetSnapshotStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DataIntegrityLaneBTest {


    @Before
    fun setUp() {
        CoreRecord.callSeam = null
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.shared.clear()
    }

    @After
    fun tearDown() {
        CoreRecord.callSeam = null
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.shared.clear()
    }

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun openSqliteFixture(): ScopedSqliteFixture =
        ScopedSqliteFixture(createInMemoryConnection())

    private inner class ScopedSqliteFixture(
        val sqlite: Connection,
    ) : AutoCloseable {
        @Synchronized
        fun countSql(sql: String): Int =
            sqlite.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertTrue(rs.next())
                    rs.getInt(1)
                }
            }

        @Synchronized
        override fun close() {
            sqlite.close()
        }

        @Synchronized
        fun executeSqliteOp(op: String, argsJson: String): String =
            executeSqliteOpOn(sqlite, op, argsJson)
    }

    private fun createInMemoryConnection(): Connection =
        org.sqlite.JDBC().connect("jdbc:sqlite::memory:", Properties()).apply {
            createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE pairedDevice (
                        id TEXT PRIMARY KEY,
                        brand TEXT NOT NULL,
                        model TEXT NOT NULL,
                        nickname TEXT,
                        peripheralId TEXT,
                        sourceKind TEXT NOT NULL,
                        capabilities TEXT NOT NULL,
                        status TEXT NOT NULL,
                        addedAt INTEGER NOT NULL,
                        lastSeenAt INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE sleepSession (
                        deviceId TEXT NOT NULL,
                        startTs INTEGER NOT NULL,
                        endTs INTEGER NOT NULL,
                        userEdited INTEGER NOT NULL DEFAULT 0,
                        startTsAdjusted INTEGER,
                        restingHr INTEGER,
                        efficiency REAL,
                        avgHrv REAL,
                        stagesJSON TEXT,
                        motionJSON TEXT,
                        sleepStateJSON TEXT,
                        stagingSparse INTEGER,
                        PRIMARY KEY (deviceId, startTs)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE dismissedSleep (
                        deviceId TEXT NOT NULL,
                        startTs INTEGER NOT NULL,
                        endTs INTEGER NOT NULL,
                        managementVisible INTEGER NOT NULL DEFAULT 1,
                        PRIMARY KEY (deviceId, startTs)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE hostState (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE metricSeries (
                        deviceId TEXT NOT NULL,
                        day TEXT NOT NULL,
                        key TEXT NOT NULL,
                        value REAL NOT NULL,
                        PRIMARY KEY (deviceId, day, key)
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE dailyMetric (
                        deviceId TEXT NOT NULL,
                        day TEXT NOT NULL,
                        totalSleepMin REAL,
                        efficiency REAL,
                        deepMin REAL,
                        remMin REAL,
                        lightMin REAL,
                        disturbances INTEGER,
                        restingHr INTEGER,
                        avgHrv REAL,
                        recovery REAL,
                        strain REAL,
                        exerciseCount INTEGER,
                        spo2Pct REAL,
                        skinTempDevC REAL,
                        respRateBpm REAL,
                        steps INTEGER,
                        activeKcalEst REAL,
                        avgSdnn REAL,
                        skinTempC REAL,
                        sleepHrOnly INTEGER,
                        energyCoverageSeconds INTEGER,
                        PRIMARY KEY (deviceId, day)
                    )
                    """.trimIndent(),
                )
            }
        }

    private fun executeSqliteOpOn(sqlite: Connection, op: String, argsJson: String): String {
        val args = JSONObject(argsJson)
        return when (op) {
            "device.setActive" -> {
                val id = args.optString("id")
                val now = args.optLong("now", 1_735_776_100L)
                if (id.isEmpty()) return """{"error":"invalid"}"""
                sqlite.autoCommit = false
                try {
                    val exists = sqlite.prepareStatement("SELECT 1 FROM pairedDevice WHERE id = ? LIMIT 1").use { ps ->
                        ps.setString(1, id)
                        ps.executeQuery().use { it.next() }
                    }
                    if (!exists) {
                        sqlite.rollback()
                        return """{"error":"notFound"}"""
                    }
                    sqlite.prepareStatement("UPDATE pairedDevice SET status = 'paired' WHERE status = 'active' AND id <> ?").use { ps ->
                        ps.setString(1, id)
                        ps.executeUpdate()
                    }
                    sqlite.prepareStatement("UPDATE pairedDevice SET status = 'active', lastSeenAt = ? WHERE id = ?").use { ps ->
                        ps.setLong(1, now)
                        ps.setString(2, id)
                        ps.executeUpdate()
                    }
                    sqlite.commit()
                    """{"ok":true}"""
                } catch (t: Throwable) {
                    sqlite.rollback()
                    """{"error":"setActiveFailed","detail":"${t.message}"}"""
                } finally {
                    sqlite.autoCommit = true
                }
            }

            "sleep.delete" -> {
                val deviceId = args.getString("deviceId")
                val startTs = args.getLong("startTs")
                val reqEndTs = if (args.has("endTs") && !args.isNull("endTs")) args.getLong("endTs") else null
                val reqUserEdited = if (args.has("userEdited") && !args.isNull("userEdited")) args.getBoolean("userEdited") else null
                sqlite.autoCommit = false
                try {
                    var existingEndTs: Long? = null
                    var existingUserEdited: Boolean? = null
                    sqlite.prepareStatement("SELECT endTs, userEdited FROM sleepSession WHERE deviceId = ? AND startTs = ?").use { ps ->
                        ps.setString(1, deviceId)
                        ps.setLong(2, startTs)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                existingEndTs = rs.getLong(1)
                                existingUserEdited = rs.getInt(2) != 0
                            }
                        }
                    }
                    if (existingEndTs == null && reqEndTs == null) {
                        sqlite.commit()
                        return """{"changes":0}"""
                    }
                    val editBaseKey = "sleep.editBase.v1:$deviceId:$startTs"
                    val editBase = sqlite.prepareStatement("SELECT value FROM hostState WHERE key = ?").use { ps ->
                        ps.setString(1, editBaseKey)
                        ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                    }
                    sqlite.prepareStatement("DELETE FROM hostState WHERE key = ?").use { ps ->
                        ps.setString(1, editBaseKey)
                        ps.executeUpdate()
                    }
                    val effectiveEndTs = existingEndTs ?: reqEndTs!!
                    val effectiveEdited = existingUserEdited ?: reqUserEdited ?: false
                    if (!effectiveEdited) {
                        sqlite.prepareStatement(
                            "INSERT OR IGNORE INTO dismissedSleep (deviceId, startTs, endTs, managementVisible) VALUES (?, ?, ?, 1)",
                        ).use { ps ->
                            ps.setString(1, deviceId)
                            ps.setLong(2, startTs)
                            ps.setLong(3, effectiveEndTs)
                            ps.executeUpdate()
                        }
                    }
                    val changes = sqlite.prepareStatement("DELETE FROM sleepSession WHERE deviceId = ? AND startTs = ?").use { ps ->
                        ps.setString(1, deviceId)
                        ps.setLong(2, startTs)
                        ps.executeUpdate()
                    }
                    sqlite.commit()
                    JSONObject().put("changes", changes).apply {
                        if (editBase != null) put("editBase", editBase)
                    }.toString()
                } catch (t: Throwable) {
                    sqlite.rollback()
                    """{"error":"sleepWriteFailed","detail":"${t.message}"}"""
                } finally {
                    sqlite.autoCommit = true
                }
            }

            "sleep.undoDelete" -> {
                val deviceId = args.getString("deviceId")
                val startTs = args.getLong("startTs")
                val endTs = args.getLong("endTs")
                val userEdited = args.getBoolean("userEdited")
                val editBase = if (args.has("editBase") && !args.isNull("editBase")) args.getString("editBase") else null
                sqlite.autoCommit = false
                try {
                    sqlite.prepareStatement("DELETE FROM dismissedSleep WHERE deviceId = ? AND startTs = ?").use { ps ->
                        ps.setString(1, deviceId)
                        ps.setLong(2, startTs)
                        ps.executeUpdate()
                    }
                    val changes = sqlite.prepareStatement(
                        """
                        INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited, startTsAdjusted, restingHr,
                            efficiency, avgHrv, stagesJSON, motionJSON, sleepStateJSON, stagingSparse)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(deviceId, startTs) DO UPDATE SET
                            endTs = excluded.endTs, userEdited = excluded.userEdited,
                            startTsAdjusted = excluded.startTsAdjusted, restingHr = excluded.restingHr,
                            efficiency = excluded.efficiency, avgHrv = excluded.avgHrv,
                            stagesJSON = excluded.stagesJSON, motionJSON = excluded.motionJSON,
                            sleepStateJSON = excluded.sleepStateJSON, stagingSparse = excluded.stagingSparse
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setString(1, deviceId)
                        ps.setLong(2, startTs)
                        ps.setLong(3, endTs)
                        ps.setInt(4, if (userEdited) 1 else 0)
                        if (args.has("startTsAdjusted")) ps.setLong(5, args.getLong("startTsAdjusted")) else ps.setObject(5, null)
                        if (args.has("restingHr")) ps.setInt(6, args.getInt("restingHr")) else ps.setObject(6, null)
                        if (args.has("efficiency")) ps.setDouble(7, args.getDouble("efficiency")) else ps.setObject(7, null)
                        if (args.has("avgHrv")) ps.setDouble(8, args.getDouble("avgHrv")) else ps.setObject(8, null)
                        if (args.has("stagesJSON")) ps.setString(9, args.getString("stagesJSON")) else ps.setObject(9, null)
                        if (args.has("motionJSON")) ps.setString(10, args.getString("motionJSON")) else ps.setObject(10, null)
                        if (args.has("sleepStateJSON")) ps.setString(11, args.getString("sleepStateJSON")) else ps.setObject(11, null)
                        if (args.has("stagingSparse")) ps.setInt(12, if (args.getBoolean("stagingSparse")) 1 else 0) else ps.setObject(12, null)
                        ps.executeUpdate()
                    }
                    if (!editBase.isNullOrEmpty()) {
                        sqlite.prepareStatement("INSERT OR REPLACE INTO hostState (key, value) VALUES (?, ?)").use { ps ->
                            ps.setString(1, "sleep.editBase.v1:$deviceId:$startTs")
                            ps.setString(2, editBase)
                            ps.executeUpdate()
                        }
                    }
                    sqlite.commit()
                    JSONObject().put("changes", changes).put("rowId", 1L).toString()
                } catch (t: Throwable) {
                    sqlite.rollback()
                    """{"error":"sleepWriteFailed","detail":"${t.message}"}"""
                } finally {
                    sqlite.autoCommit = true
                }
            }

            "write.importHealthDay" -> {
                val deviceId = args.getString("deviceId")
                val daily = args.optJSONObject("dailyMetric")
                val sleeps = args.optJSONArray("sleepSessions")
                sqlite.autoCommit = false
                try {
                    var dailyInserted: Boolean? = null
                    var changed = false
                    if (daily != null) {
                        val day = daily.getString("day")
                        sqlite.prepareStatement(
                            """
                            INSERT INTO dailyMetric (deviceId, day, totalSleepMin, deepMin, restingHr, efficiency)
                            VALUES (?, ?, ?, ?, ?, ?)
                            ON CONFLICT(deviceId, day) DO UPDATE SET
                                totalSleepMin = COALESCE(excluded.totalSleepMin, dailyMetric.totalSleepMin),
                                deepMin = COALESCE(excluded.deepMin, dailyMetric.deepMin),
                                restingHr = COALESCE(excluded.restingHr, dailyMetric.restingHr),
                                efficiency = COALESCE(excluded.efficiency, dailyMetric.efficiency)
                            WHERE (dailyMetric.totalSleepMin, dailyMetric.deepMin, dailyMetric.restingHr, dailyMetric.efficiency)
                               IS NOT (COALESCE(excluded.totalSleepMin, dailyMetric.totalSleepMin),
                                       COALESCE(excluded.deepMin, dailyMetric.deepMin),
                                       COALESCE(excluded.restingHr, dailyMetric.restingHr),
                                       COALESCE(excluded.efficiency, dailyMetric.efficiency))
                            """.trimIndent(),
                        ).use { ps ->
                            ps.setString(1, deviceId)
                            ps.setString(2, day)
                            if (daily.has("totalSleepMin")) ps.setDouble(3, daily.getDouble("totalSleepMin")) else ps.setObject(3, null)
                            if (daily.has("deepMin")) ps.setDouble(4, daily.getDouble("deepMin")) else ps.setObject(4, null)
                            if (daily.has("restingHr")) ps.setInt(5, daily.getInt("restingHr")) else ps.setObject(5, null)
                            if (daily.has("efficiency")) ps.setDouble(6, daily.getDouble("efficiency")) else ps.setObject(6, null)
                            val n = ps.executeUpdate()
                            dailyInserted = n > 0
                            if (n > 0) changed = true
                        }
                    }
                    if (sleeps != null) {
                        for (i in 0 until sleeps.length()) {
                            val s = sleeps.getJSONObject(i)
                            val stages = s.optJSONArray("stageMinutes")?.toString()
                            val n = sqlite.prepareStatement(
                                """
                                INSERT INTO sleepSession (deviceId, startTs, endTs, stagesJSON)
                                VALUES (?, ?, ?, ?)
                                ON CONFLICT(deviceId, startTs) DO UPDATE SET
                                    endTs = excluded.endTs,
                                    stagesJSON = COALESCE(excluded.stagesJSON, sleepSession.stagesJSON)
                                WHERE sleepSession.userEdited = 0
                                  AND (sleepSession.endTs, sleepSession.stagesJSON)
                                   IS NOT (excluded.endTs, COALESCE(excluded.stagesJSON, sleepSession.stagesJSON))
                                """.trimIndent(),
                            ).use { ps ->
                                ps.setString(1, deviceId)
                                ps.setLong(2, s.getLong("startTs"))
                                ps.setLong(3, s.getLong("endTs"))
                                ps.setString(4, stages)
                                ps.executeUpdate()
                            }
                            if (n > 0) changed = true
                        }
                    }
                    sqlite.commit()
                    JSONObject().put("ok", true).put("changed", changed).apply {
                        if (dailyInserted != null) put("dailyInserted", dailyInserted)
                    }.toString()
                } catch (t: Throwable) {
                    sqlite.rollback()
                    """{"error":"sql","detail":"${t.message}"}"""
                } finally {
                    sqlite.autoCommit = true
                }
            }

            else -> error("Unhandled test op: $op")
        }
    }

    @Test
    fun `P0-1 DeviceRegistry setActive fails atomically on missing id without leaving zero active devices`() = runBlocking {
        openSqliteFixture().use { fixture ->
            fixture.sqlite.createStatement().use { st ->
                st.execute("INSERT INTO pairedDevice VALUES ('dev-a','WHOOP','4.0',NULL,'p-a','liveBLE','hr','active',100,100)")
                st.execute("INSERT INTO pairedDevice VALUES ('dev-b','WHOOP','5.0',NULL,'p-b','liveBLE','hr','paired',110,110)")
            }

            var daoDemoteCalls = 0
            var daoPromoteCalls = 0
            val dao = Proxy.newProxyInstance(DeviceRegistryDao::class.java.classLoader, arrayOf(DeviceRegistryDao::class.java)) { _, m, _ ->
                when (m.name) {
                    "demoteActive" -> { daoDemoteCalls++; Unit }
                    "promote" -> { daoPromoteCalls++; Unit }
                    else -> error("unexpected DAO call ${m.name}")
                }
            } as DeviceRegistryDao

            val core = object : DeviceRegistry.SharedCore {
                override suspend fun forget(id: String) = Unit
                override suspend fun clearRecordings(id: String) = Unit
                override suspend fun adoptSerial(from: String, to: String, peripheralId: String) = false
                override suspend fun setActive(id: String, now: Long) =
                    CoreDeviceData.setActiveWith(id, now) { op, wire -> fixture.executeSqliteOp(op, wire) }
                override suspend fun earlierIds(id: String) = emptySet<String>()
            }
            val registry = DeviceRegistry(
                dao = dao,
                transactor = object : DeviceRegistry.Transactor {
                    override suspend fun <R> run(block: suspend () -> R): R = block()
                },
                core = core,
            )

            assertThrows(NoSuchElementException::class.java) {
                runBlocking { registry.setActive("missing-strap", now = 1_735_776_100L) }
            }
            val activeAfterFailure = fixture.sqlite.createStatement().use { st ->
                st.executeQuery("SELECT id FROM pairedDevice WHERE status = 'active'").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
            assertEquals(listOf("dev-a"), activeAfterFailure)

            registry.setActive("dev-b", now = 1_735_776_200L)
            val statuses = fixture.sqlite.createStatement().use { st ->
                st.executeQuery("SELECT id || ':' || status || ':' || lastSeenAt FROM pairedDevice ORDER BY id").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
            assertEquals(listOf("dev-a:paired:100", "dev-b:active:1735776200"), statuses)
            assertEquals(0, daoDemoteCalls)
            assertEquals(0, daoPromoteCalls)
        }
    }

    @Test
    fun `P0-2 the strap is recorded on in Sample Mode, and history writes no DB or cursor state`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val dbWrites = AtomicInteger(0)
        val trackingDao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, m, a ->
            when {
                m.name.startsWith("insert") || m.name.startsWith("upsert") || m.name.startsWith("delete") ||
                    m.name.startsWith("promote") || m.name.startsWith("flag") -> {
                    dbWrites.incrementAndGet()
                    when (m.name) {
                        "insertHr", "insertRr", "insertEvents", "insertBattery", "insertSpo2",
                        "insertSkinTemp", "insertSteps", "insertSleepState", "insertResp",
                        "insertGravity", "insertPpgHr", "insertPpgWaveform", "insertEcgWaveform",
                        "insertV18Aux" -> List(((a?.getOrNull(0) as? List<*>)?.size) ?: 0) { 1L }
                        else -> Unit
                    }
                }
                m.name == "device" -> null
                else -> Unit
            }
        } as WhoopDao
        val repo = WhoopRepository(
            dao = trackingDao,
            transactor = object : WhoopRepository.Transactor {
                override suspend fun <R> run(block: suspend () -> R): R = block()
            },
        )
        val client = WhoopBleClient(
            context = app(),
            repository = repo,
            deviceId = "strap-p02",
            bleLooper = Looper.getMainLooper(),
            writerAdmission = admission,
        )
        val previousRecordSeam = CoreRecord.callSeam
        try {
            val archive = InMemoryRawChunkArchive()
            val ledger = InMemoryHistoryOffloadLedger()
            val acks = mutableListOf<ToldBlock>()
            val preIntentCalls = AtomicInteger(0)
            val postIntentCalls = AtomicInteger(0)
            val sync = HistorySync(
                deviceId = "strap-p02",
                core = HistoryCoreStandIn().let { core -> { core } },
                ledger = { ledger },
                rawCopy = archive,
                tell = { block -> acks += block; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                isSampleMode = { admission.isSampleMode },
                admitLive = { block ->
                    when (admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, block = block)) {
                        is ProcessWriterAdmission.AdmissionResult.Executed -> true
                        else -> false
                    }
                },
                storedByCore = { _, _ -> dbWrites.incrementAndGet(); com.noop.data.InsertCounts() },
                noteScoresDue = { preIntentCalls.incrementAndGet(); true },
                scoresAreDue = { _, _ -> postIntentCalls.incrementAndGet() },
                wallClockMs = { 1_760_001_000_000L },
            )
            fun begin(): Boolean = sync.begin(DeviceFamily.WHOOP5, generation = 1, mayTell = true, attemptId = ledger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(deviceKey = "strap-p02", sessionSeq = 1, trigger = "manual", family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK, startedAtMs = 0L)))

            // Enter Sample Mode first and exercise every live + backfill entry point.
            admission.enterSampleMode()
            assertTrue(admission.isSampleMode)

            // 1. What the strap sends live is the user's own recording, whatever the page shows.
            val rtPayload = ByteArray(16).apply {
                this[0] = 0x00
                this[1] = 0x00
                this[2] = 0x00
                this[3] = 0x00
                this[4] = 68
            }
            val core = LiveStoreStandIn()
            CoreRecord.callSeam = core::answer
            val rtFrame = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, rtPayload)
            client.assembly.ingestLiveFrame(rtFrame, 1_760_000_005, "strap-p02")
            client.assembly.flushLive()
            assertEquals("a live frame", 1, core.frames("strap-p02").size)
            client.assembly.ingestStandardHr(72, listOf(830), StandardHrContact.SUPPORTED_DETECTED, 1_760_000_010_000L, DeviceFamily.WHOOP5, "strap-p02")
            waitUntil("live heart rate is stored while the sample shows") { core.bpm("strap-p02") == listOf(72) }
            waitUntil("and it does not wait any more") { client.waitingReadings().isEmpty() }
            dbWrites.set(0)

            // 3. WhoopHistoryStore.beginBackfill gate (must return before starting any ledger attempt)
            client.assembly.link.connectHandshakeDone = true
            client.assembly.beginBackfill()
            assertFalse(client.assembly.history.backfilling)
            assertEquals(0L, client.assembly.history.activeOffloadAttemptId)

            // 4. No sync begins in Sample Mode
            assertFalse(sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))

            // 5. Mid-session Sample Mode entry: begin in LIVE, ingest START + DATA, enter Sample Mode, ingest END.
            admission.exitSampleMode()
            assertTrue(begin())
            val attemptId = ledger.recentAttempts(limit = 10).single().id
            val startFrame = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8))
            val recFrame = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 64)
            val endFrame = SyntheticStrapHistory.buildMetadataFrame(
                MetadataType.HISTORY_END, 2, 1_760_000_020L, SyntheticStrapHistory.buildNonDerivableToken(2020L),
            )
            sync.give(startFrame)
            sync.give(recFrame)
            admission.enterSampleMode()
            sync.give(endFrame)

            assertEquals(0, dbWrites.get())
            assertEquals(0, preIntentCalls.get())
            assertEquals(0, postIntentCalls.get())
            assertEquals(0, acks.size)
            assertTrue(ledger.attemptWithChunks(attemptId)?.chunkRows.orEmpty().isEmpty())
            assertTrue(archive.outbox.pendingRawBatches(limit = 10).isEmpty())

            // 6. After Sample Mode live persistence goes on.
            admission.exitSampleMode()
            client.assembly.ingestStandardHr(70, emptyList(), StandardHrContact.SUPPORTED_DETECTED, 1_760_000_030_000L, DeviceFamily.WHOOP5, "strap-p02")
            client.assembly.flushStandardHr()
            assertEquals("live heart rate after the sample", listOf(72, 70), core.bpm("strap-p02"))
        } finally {
            CoreRecord.callSeam = previousRecordSeam
            client.assembly.shutdownAndAwaitActorTeardown()
        }
    }

    @Test
    fun `P0-4 StoreWhoopDao commitHealthConnectWakeDay merges repeat updates and imports new sleep sessions`() = runBlocking {
        openSqliteFixture().use { fixture ->
            val dao = StoreWhoopDao(CoreWrite { op, wire -> fixture.executeSqliteOp(op, wire) })
            val day = "2025-01-02"
            val start1 = 1_735_776_000L
            val start2 = start1 + 43_200L

            assertTrue(dao.commitHealthConnectWakeDay(DailyMetric("health-connect", day, restingHr = 52), emptyList()))
            assertTrue(
                dao.commitHealthConnectWakeDay(
                    DailyMetric("health-connect", day, totalSleepMin = 420.0, deepMin = 90.0, efficiency = 0.91),
                    listOf(SleepSession("health-connect", start1, start1 + 25_200L, stagesJSON = """[{"stage":"deep","min":90.0}]""")),
                ),
            )
            // Third sync: dailyMetric unchanged, but a nap session arrives on the same wake day.
            assertTrue(
                dao.commitHealthConnectWakeDay(
                    DailyMetric("health-connect", day, totalSleepMin = 420.0, deepMin = 90.0, efficiency = 0.91),
                    listOf(SleepSession("health-connect", start2, start2 + 1_800L, stagesJSON = """[{"stage":"light","min":30.0}]""")),
                ),
            )

            fixture.sqlite.createStatement().use { st ->
                st.executeQuery("SELECT restingHr, totalSleepMin, deepMin, efficiency FROM dailyMetric WHERE deviceId = 'health-connect' AND day = '$day'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(52, rs.getInt(1))
                    assertEquals(420.0, rs.getDouble(2), 1e-6)
                    assertEquals(90.0, rs.getDouble(3), 1e-6)
                    assertEquals(0.91, rs.getDouble(4), 1e-6)
                }
            }
            assertEquals(2, fixture.countSql("SELECT COUNT(*) FROM sleepSession WHERE deviceId = 'health-connect'"))
        }
    }

    @Test
    @Config(shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun `P1-6 and P1-10 WidgetSnapshotStore and CoreReadCache keep D-1 at 02_30 and StressWidgetRefreshWorker skips DB in Sample Mode`() = runBlocking {
        val zone = ZoneId.of("America/New_York")
        val dayMinusOne = LocalDate.of(2026, 12, 16)
        val at0230Ms = ZonedDateTime.of(2026, 12, 17, 2, 30, 0, 0, zone).toEpochSecond() * 1_000L
        val at0400Ms = ZonedDateTime.of(2026, 12, 17, 4, 0, 0, 0, zone).toEpochSecond() * 1_000L

        // P1-6a: WidgetSnapshotStore.loadAt keeps D-1 stress series at 02:30 and rolls at 04:00.
        val ctx = app()
        ctx.getSharedPreferences("noop_widget", Context.MODE_PRIVATE).edit().clear().commit()
        WidgetSnapshotStore.resetPlacementCacheForTest()
        com.noop.widget.PushGate.resetForTest()
        com.noop.widget.RenderedGate.resetForTest()
        com.noop.widget.WidgetTelemetry.resetForTest()
        WidgetSnapshotStore.placementProbeOverride = { true }
        try {
            WidgetSnapshotStore.save(
                ctx,
                WidgetSnapshot(
                    stressSeries = listOf(StressPoint(ts = at0230Ms / 1_000L, level = 1.4)),
                    stressDay = dayMinusOne.toEpochDay(),
                    updatedAtMs = at0230Ms,
                ),
                writerAdmission = null,
            )
            val beforeRollover = WidgetSnapshotStore.loadAt(ctx, nowMs = at0230Ms, zone = zone)
            assertEquals(dayMinusOne.toEpochDay(), beforeRollover.stressDay)
            assertEquals(1, beforeRollover.stressSeries.size)

            val afterRollover = WidgetSnapshotStore.loadAt(ctx, nowMs = at0400Ms, zone = zone)
            assertNull(afterRollover.stressDay)
            assertTrue(afterRollover.stressSeries.isEmpty())
        } finally {
            WidgetSnapshotStore.resetPlacementCacheForTest()
            com.noop.widget.PushGate.resetForTest()
            com.noop.widget.RenderedGate.resetForTest()
            com.noop.widget.WidgetTelemetry.resetForTest()
        }

        // P1-6b: CoreReadCache.dayBoundaryProvider resolves D-1 at 02:30 and D at 04:00.
        CoreReadCache.zoneProvider = { zone.id }
        CoreReadCache.clockMillisProvider = { at0230Ms }
        assertEquals("2026-12-16", CoreReadCache.dayBoundaryProvider())
        CoreReadCache.clockMillisProvider = { at0400Ms }
        assertEquals("2026-12-17", CoreReadCache.dayBoundaryProvider())

        // P1-10: StressWidgetRefreshWorker.doWork short-circuits before any DB reads in Sample Mode.
        val noopApp = Instrumentation.newApplication(NoopApplication::class.java, ctx) as NoopApplication
        val dbReadAttempted = AtomicInteger(0)
        val throwingDao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, m, _ ->
            dbReadAttempted.incrementAndGet()
            throw AssertionError("StressWidgetRefreshWorker touched DB (${m.name}) while in Sample Mode")
        } as WhoopDao
        val testRepo = WhoopRepository(
            dao = throwingDao,
            transactor = object : WhoopRepository.Transactor {
                override suspend fun <R> run(block: suspend () -> R): R = block()
            },
        )
        NoopApplication::class.java.getDeclaredField("repository\$delegate").apply {
            isAccessible = true
            set(noopApp, lazyOf(testRepo))
        }
        noopApp.writerAdmission.enterSampleMode(dayMinusOne)
        try {
            val executor = SynchronousExecutor()
            val params = WorkerParameters(
                java.util.UUID.randomUUID(),
                Data.EMPTY,
                emptyList(),
                WorkerParameters.RuntimeExtras(),
                1,
                0,
                executor,
                WorkManagerTaskExecutor(executor),
                WorkerFactory.getDefaultWorkerFactory(),
                ProgressUpdater { _, _, _ -> throw AssertionError("unexpected progress update") },
                ForegroundUpdater { _, _, _ -> throw AssertionError("unexpected foreground update") },
            )
            val result = StressWidgetRefreshWorker(noopApp, params).doWork()
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(0, dbReadAttempted.get())
        } finally {
            try {
                noopApp.writerAdmission.exitSampleMode()
            } finally {
                noopApp.onTerminate()
            }
        }
    }
}
