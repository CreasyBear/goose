package com.noop.core

import android.app.Application
import android.content.ContextWrapper
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.core.database.sqlite.transaction
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.analytics.BatteryEstimator
import com.noop.data.HrRow
import com.noop.data.HrSample
import com.noop.data.InsertCounts
import com.noop.data.JournalEntry
import com.noop.data.MetricSeriesRow
import com.noop.data.RrRow
import com.noop.data.StoreWhoopDao
import com.noop.data.StreamBatch
import com.noop.data.WhoopRepository
import com.noop.ingest.RawSensorExport
import com.noop.ingest.HealthConnectImporter
import com.noop.prefs.NoopPrefs
import com.noop.ui.sleep.SleepSpan
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import com.noop.protocol.RrSourceChannel
import java.io.Closeable
import java.io.File
import java.io.StringWriter
import com.noop.data.HrTimedRow
import com.noop.data.RrTimedRow
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import java.util.UUID
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The native session keeps its first path for the lifetime of the process. Select it before app warm-up. */
class IsolatedStoreRunner : AndroidJUnitRunner() {
    private var isolated = false
    private var fixtureDb: SQLiteDatabase? = null
    internal var fixture: ContextWrapper? = null
        private set

    override fun onCreate(arguments: Bundle) {
        isolated = arguments.getString("isolatedStore").toBoolean() ||
            arguments.getString("class")?.split(',')?.all {
                it.substringBefore('#') == CoreDaoBridgeTest::class.java.name
            } == true
        super.onCreate(arguments)
    }

    override fun callApplicationOnCreate(app: Application) {
        if (!isolated) return super.callApplicationOnCreate(app)
        // attachBaseContext has already published the app even though this runner skips its startup.
        // Retire its unused scope before any test can launch CoreUndo's background rescore with the
        // real app context. Only the disposable StoreHost below owns work in this process.
        if (app is NoopApplication) {
            val appJob = app.appIoScope.coroutineContext.job
            check(!app.fullStartupRan && appJob.children.none()) { "Expected an unstarted application" }
            appJob.cancel()
            check(appJob.isCompleted) { "Application work escaped fixture isolation" }
        }
        val root = File(app.cacheDir, "core-dao-${UUID.randomUUID()}")
        check(root.mkdirs())
        val context = object : ContextWrapper(app) {
            override fun getFilesDir() = root
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${root.name}-$name", mode)
        }
        fixture = context
        CoreRuntime.start(context)
        StorePort.attach(object : StoreHost {
            override fun snapshot() = StartupSnapshot(DeviceId("core-dao"))
            override fun open(seed: StoreSeed) = CoreShadowHost.openStore(context, checkNotNull(seed.whoopId).value)
            override suspend fun publishChanges() = true
        }).requireStore()
    }

    // Closing a second SQLite handle can release process-wide file locks while GRDB still uses the WAL.
    @Synchronized
    internal fun openFixtureDb(): SQLiteDatabase {
        // The native open enqueues archive replay. Drain it before Android opens or resets this WAL.
        check(CoreRuntime.flushAndAwaitQueuedEvents()) { "Native fixture writer did not reach its barrier" }
        fixtureDb?.let { return it }
        val root = checkNotNull(fixture).filesDir
        val file = File(root, "core/noop-core.sqlite")
        check(file.isFile && file.canonicalFile.parentFile?.parentFile == root.canonicalFile)
        return SQLiteDatabase.openDatabase(
            file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
        ).also { fixtureDb = it }
    }

    override fun finish(resultCode: Int, results: Bundle) {
        try {
            fixtureDb?.close()
        } finally {
            super.finish(resultCode, results)
        }
    }
}

@RunWith(AndroidJUnit4::class)
class CoreDaoBridgeTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation() as IsolatedStoreRunner
    private val context get() = checkNotNull(runner.fixture) {
        "Run CoreDaoBridgeTest separately with -e class com.noop.core.CoreDaoBridgeTest or -e isolatedStore true"
    }
    private lateinit var db: SQLiteDatabase
    private val dao = StoreWhoopDao(StorePort)
    private val repo = WhoopRepository(dao)
    private val id = "my-whoop"

    @Before fun open() {
        val isolated = context
        assertTrue(CoreShadowHost.openStore(isolated, "core-dao"))
        assertTrue(CoreShadowHost.running)
        db = runner.openFixtureDb()
        // Only this disposable store is ever opened for setup and fault injection.
        db.beginTransactionNonExclusive()
        try {
            for (table in listOf(
                "pairedDevice", "hrSampleAlt", "hrSample", "ppgHrSample", "rrInterval", "gravitySample",
                "event", "battery", "metricSeries", "journal", "workout", "activitySuggestionAnswer",
                "sleepSession", "spo2Sample", "skinTempSample", "stepSample", "dailyMetric",
            )) sql("DELETE FROM $table")
            // UndoCopy holds the tap and its row snapshots. Both it and host state are created lazily.
            for (table in listOf("undoCopy", "undoTap")) {
                if (hasTable(table)) sql("DELETE FROM $table")
            }
            if (hasTable("coreHostState")) {
                sql("""DELETE FROM coreHostState WHERE key GLOB 'core.workout.delete.action.*'
                    OR key = 'core.workout.delete.revision'""")
            }
            registry("5.0 MG")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        CoreRuntime.noteDataChanged()
    }

    private fun hasTable(name: String): Boolean = DatabaseUtils.longForQuery(
        db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name),
    ) > 0

    private fun sql(text: String) = db.execSQL(text)

    // execSQL on DDL can close Android's pooled readers, dropping process-wide locks while the
    // native pool still owns the WAL. Use the primary connection for every fixture schema change.
    private fun schemaChange(statement: String, verify: () -> Unit = {}) {
        db.transaction(exclusive = false) {
            compileStatement(statement).use { it.execute() }
            verify()
        }
    }

    @Test fun missingSundayKeepsSixSleepReadingsAfterARealReadFailure() {
        val sunday = LocalDate.of(2026, 12, 6)
        val monday = sunday.minusDays(6)
        val day = sunday.toString()
        val minutes = listOf(427.0, 381.0, 392.0, 401.0, 391.0, 421.0)
        val expected = minutes.mapIndexed { index, value -> monday.plusDays(index.toLong()) to value }
        db.transaction(exclusive = false) {
            for ((date, value) in expected) {
                execSQL("INSERT INTO dailyMetric(deviceId,day,totalSleepMin) VALUES(?,?,?)",
                    arrayOf("$id-noop", date.toString(), value))
            }
        }
        CoreRuntime.noteDataChanged()
        val cache = CoreReadCache()
        val night = checkNotNull(CoreRead.nightOfDayResult(day, cache).valueOrNull())
        assertNull(night.night)
        assertNull(night.figures)

        // A failed database query must remain retryable. Restore the same table and retry
        // the same date and cache key without advancing the revision.
        schemaChange("ALTER TABLE dailyMetric RENAME TO heldDailyMetric")
        try {
            val failed = CoreRead.dayResult(day, cache)
            assertEquals("readFailed", (failed as? ReadResult.Failed)?.wireCode)
        } finally {
            schemaChange("ALTER TABLE heldDailyMetric RENAME TO dailyMetric")
        }
        assertEquals(ReadResult.Missing, CoreRead.dayResult(day, cache))
        val series = CoreRead.seriesResult(CoreRead.Metric.SleepMinutes, monday.toString(), day, cache)
        val points = checkNotNull(series.valueOrNull())
        assertEquals(6, points.size)
        val closed = points.filterNot { it.isOpen }.map { LocalDate.parse(it.day) to it.value }
        assertEquals(expected, closed)
        val span = SleepSpan.of(closed, emptySet(), monday, sunday) { false }
        assertEquals(6, span.averaged)
        assertEquals(402.0, checkNotNull(span.mean.mean), 0.5)
        val saturday = checkNotNull(CoreRead.dayResult(sunday.minusDays(1).toString(), cache).valueOrNull())
        assertEquals(421.0, checkNotNull(saturday.sleepMinutes), 0.0)
        assertTrue(saturday.sleepSettled)
    }

    @Test fun startupClearsStandInsOnceAndPreservesTheRestoredBody() {
        val profile = com.noop.prefs.ProfileStore.from(context)
        profile.sentBlank = false
        val enabled = CoreMath.enabled
        CoreMath.enabled = { CoreRuntime.available }
        try {
            CoreRuntime.call("write.body", """{"weightKg":70,"ageYears":30,"maxHeartRate":190}""")
            assertEquals(WearerBody(weightKg = 70.0, ageYears = 30, maxHeartRate = 190), CoreWearerBody.read())
            assertTrue(CoreShadowHost.ensureStarted(context, "core-dao"))
            assertTrue(profile.sentBlank)
            assertEquals(WearerBody(), CoreWearerBody.read())
            assertEquals(CoreMath.HrMax(0, "missing"), profile.refreshHrMax())
            assertNull(profile.hrMax)

            // Restore replaces the core body while the local profile is still empty.
            CoreRuntime.call("write.body", """{"weightKg":82.5,"ageYears":47}""")
            repeat(2) {
                assertTrue(CoreShadowHost.ensureStarted(context, "core-dao"))
                assertEquals(WearerBody(weightKg = 82.5, ageYears = 47), CoreWearerBody.read())
            }
        } finally {
            CoreMath.enabled = enabled
            CoreRuntime.call("write.body", "{}")
        }
    }

    @Test fun theDataAccessWritesAndReadsTheCoresStore() = runBlocking {
        val day = "2099-01-02"
        val entry = JournalEntry("noop-journal", day, " Caffeine\n", true, "Original", 50.0)
        CoreUserInputs(context).writeJournal(listOf(entry))
        assertEquals(listOf(entry), dao.journal("noop-journal", day, day))
        dao.upsertMetricSeries(listOf(MetricSeriesRow("hydration", day, "hydration", 200.0)))
        dao.upsertMetricSeries(listOf(MetricSeriesRow("hydration", day, "hydration", 250.0)))
        assertEquals(250.0, dao.metricSeries("hydration", "hydration", day, day).single().value, 0.0)

        val device = "v92-bridge"
        val ts = 1_736_500_000L
        val receipt = ts * 1000 + 997
        val live = HrSample(device, ts, 65)
        val history = HrSample(device, ts, 70)
        fun HrSample.row() = com.noop.core.HrSample(DeviceId(deviceId), this.ts, bpm, synced, recvMs)
        val inserted = StorePort.insertHr(InsertHrRequest(listOf(live.row()), WriteClock.PHONE_RECEIPT, listOf(receipt), null))
        assertTrue(inserted is Result.Ok)
        assertTrue(inserted.requireStore().value.single() > 0)
        schemaChange("""CREATE TRIGGER reject_alternate_hr BEFORE INSERT ON hrSampleAlt
            BEGIN SELECT RAISE(ABORT, 'alternate fault'); END""")
        val fresh = HrSample(device, ts + 1, 66)
        try {
            val failed = StorePort.insertHr(InsertHrRequest(
                listOf(fresh.row(), history.row()), WriteClock.STRAP_CLOCK_RAW, null, null,
            ))
            assertEquals(Result.Err(CoreStoreError.Invalid), failed)
        } finally {
            schemaChange("DROP TRIGGER reject_alternate_hr")
        }
        assertEquals(listOf(live), dao.rawHrSamples(device, ts, ts + 1, 10))
        assertEquals(0, dao.hrDifferingSeconds(device, ts, ts + 1))
        assertEquals(Result.Ok(InsertHrReply(listOf(-1L))),
            StorePort.insertHr(InsertHrRequest(listOf(history.row()), WriteClock.STRAP_CLOCK_RAW, null, null)))
        assertEquals(1, dao.hrDifferingSeconds(device, ts, ts))
    }

    @Test fun retiredSelectorsRefuseOldPayloadsWithoutChangingTheStore() = runBlocking {
        val day = "2099-02-01"
        val row = MetricSeriesRow("fixture", day, "control", 42.0)
        dao.upsertMetricSeries(listOf(row))
        val revision = CoreRuntime.dataRevision.value
        val statement = """{"sql":"DELETE FROM metricSeries WHERE key = ?","args":["control"]}"""
        val previous = mapOf(
            "sql.query" to """{"sql":"SELECT key FROM metricSeries WHERE key = ?","args":["control"]}""",
            "sql.exec" to """{"statements":[$statement],"impact":"none"}""",
            "sql.execBatch" to """{"batches":[[$statement]],"impact":"none"}""",
        )
        for ((op, payload) in previous) {
            for (args in listOf("{}", payload)) {
                val reply = org.json.JSONObject(checkNotNull(CoreRuntime.call(op, args)))
                assertEquals(op, "unknownOp", reply.getString("error"))
                assertEquals(revision, CoreRuntime.dataRevision.value)
                assertEquals(listOf(row), dao.metricSeries("fixture", "control", day, day))
            }
        }
        val updated = row.copy(value = 43.0)
        dao.upsertMetricSeries(listOf(updated))
        assertEquals(listOf(updated), dao.metricSeries("fixture", "control", day, day))
        assertEquals(revision + 1, CoreRuntime.dataRevision.value)
    }

    @Test fun duplicateWorkoutDeleteKeepsItsReceiptAndCannotDeleteAnotherWorkout() = runBlocking {
        val first = com.noop.data.WorkoutRow("core-dao", 1_741_000_000, 1_741_000_300, "Cycling", "manual")
        val sibling = first.copy(startTs = first.startTs + 600, endTs = first.endTs + 600)
        val action = UUID.randomUUID().toString()
        suspend fun workouts() = dao.workouts(first.deviceId, first.startTs, sibling.endTs, 10)
        for (row in listOf(first, sibling)) {
            db.execSQL("INSERT INTO workout(deviceId,startTs,endTs,sport,source) VALUES (?,?,?,?,?)",
                arrayOf(row.deviceId, row.startTs, row.endTs, row.sport, row.source))
        }
        try {
            // Even without a running app, the real bridge must publish each mutation exactly once.
            val before = CoreRuntime.dataRevision.value
            val receipt = CoreUndo.deleteWorkout(first, action)
            assertEquals("workout.deleted", receipt.kind)
            assertEquals(900_000L, receipt.endsAtMs - receipt.madeAtMs)
            assertEquals(receipt, CoreUndo.deleteWorkout(first, action))
            assertEquals(1, CoreUndo.all().count { it.id == receipt.id })
            val conflict = runCatching { CoreUndo.deleteWorkout(sibling, action) }.exceptionOrNull()
            assertEquals("conflictingActionId", (conflict as? CoreRecord.Refused)?.reason)
            assertEquals(listOf(sibling), workouts())
            assertEquals(before + 1, CoreRuntime.dataRevision.value)
            assertEquals(com.noop.biohack.UndoAnswer.Done, CoreUndo.undo(receipt.id))
            assertEquals(listOf(first, sibling), workouts())
            val consumed = CoreUndo.deleteWorkout(first, action)
            assertEquals(receipt.id, consumed.id)
            assertEquals(receipt.madeAtMs, consumed.madeAtMs)
            assertEquals(consumed.madeAtMs, consumed.endsAtMs)
            assertEquals(listOf(first, sibling), workouts())
            assertNull(CoreUndo.find(receipt.id))
            assertEquals(before + 2, CoreRuntime.dataRevision.value)
        } finally {
            db.delete("workout", "deviceId=? AND sport=?", arrayOf(first.deviceId, first.sport))
        }
    }

    @Test fun refusedHealthConnectTitleReplacementKeepsWorkoutAndCursorUntilRetry() = runBlocking {
        // The importer's optional meal and height readers have their own clients. Deny
        // platform lookup here so only the injected workout provider can return records.
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageManager(): android.content.pm.PackageManager = error("No platform provider")
            override fun getSystemService(name: String): Any? = null
        }
        val hc = HealthConnectImporter.HC_DEVICE
        val start = Instant.parse("2026-03-20T10:00:00Z")
        val at = start.epochSecond
        val old = com.noop.data.WorkoutRow(hc, at, at + 600, "Fixture run", hc,
            energyKcal = 90.0, avgHr = 131, maxHr = 155, strain = 6.5, zonesJSON = "[1,2,3]",
            notes = "Fixture run", distanceM = 1200.0, routePolyline = "fixture-route")
        val sibling = old.copy(sport = "Cycling", notes = "Other session", distanceM = 3400.0, routePolyline = "sibling")
        val foreign = old.copy(deviceId = "fixture-other", distanceM = 5600.0, routePolyline = "foreign")
        repo.upsertWorkouts(listOf(old, sibling, foreign))
        val session = ExerciseSessionRecord(
            startTime = start, startZoneOffset = ZoneOffset.UTC,
            endTime = start.plusSeconds(600), endZoneOffset = ZoneOffset.UTC,
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, title = old.sport,
            metadata = Metadata(dataOrigin = DataOrigin("fixture.provider")),
        )
        val workouts = HealthConnectImporter.ImportType.WORKOUTS
        val permissions = Proxy.newProxyInstance(PermissionController::class.java.classLoader,
            arrayOf(PermissionController::class.java)) { _, method, _ ->
            check(method.name == "getGrantedPermissions")
            setOf(workouts.permission)
        } as PermissionController
        val page = ReadRecordsResponse::class.java.declaredConstructors.single { it.parameterCount == 2 }
            .apply { isAccessible = true }.newInstance(listOf(session), null)
        val provider = Proxy.newProxyInstance(HealthConnectClient::class.java.classLoader,
            arrayOf(HealthConnectClient::class.java)) { _, method, _ ->
            when (method.name) {
                "getPermissionController" -> permissions
                "getChangesToken" -> "fixture-next"
                "readRecords" -> page
                else -> error("Unexpected provider call ${method.name}")
            }
        } as HealthConnectClient
        val admission = ProcessWriterAdmission()
        suspend fun sync() = HealthConnectImporter.importWithOutcome(
            isolated, WhoopRepository(StoreWhoopDao(StorePort)), types = setOf(workouts),
            writerAdmission = admission, expectedGeneration = admission.currentGeneration(),
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE }, clientProvider = { provider },
            hydrationEnabledProvider = { false }, now = start.plusSeconds(3600), zone = ZoneOffset.UTC,
        )
        suspend fun read(owner: String) = StoreWhoopDao(StorePort).workouts(owner, at, at, 10)
        NoopPrefs.setHcChangesToken(isolated, "fixture-before")
        NoopPrefs.setHcChangesTokenScope(isolated, "fixture-scope")
        schemaChange("""CREATE TRIGGER refuse_hc_run BEFORE INSERT ON workout
            WHEN NEW.deviceId = 'health-connect' AND NEW.sport = 'Running'
            BEGIN SELECT RAISE(ABORT, 'synthetic workout refusal'); END""")
        try {
            val failed = sync()
            assertEquals(HealthConnectImporter.SyncStatus.FAILED, failed.status)
            assertTrue(failed.failureReason, failed.failureReason.orEmpty().startsWith("Saving Health Connect data failed"))
            assertEquals("fixture-before", NoopPrefs.hcChangesToken(isolated))
            assertEquals("fixture-scope", NoopPrefs.hcChangesTokenScope(isolated))
            assertEquals(listOf(foreign), read(foreign.deviceId))
            assertEquals(listOf(sibling, old), read(hc))
        } finally {
            schemaChange("DROP TRIGGER refuse_hc_run")
        }
        assertEquals(HealthConnectImporter.SyncStatus.COMPLETE, sync().status)
        assertEquals("fixture-next", NoopPrefs.hcChangesToken(isolated))
        assertEquals(HealthConnectImporter.changesScopeKey(setOf(ExerciseSessionRecord::class)),
            NoopPrefs.hcChangesTokenScope(isolated))
        val persisted = read(hc)
        assertEquals(listOf("Cycling", "Running"), persisted.map { it.sport })
        assertEquals(sibling, persisted.first())
        assertEquals(old.sport, persisted.last().notes)
        assertEquals(listOf(foreign), read(foreign.deviceId))
        assertEquals(old.copy(sport = "Running", durationS = 600.0), persisted.last())
    }

    @Test fun occupiedWorkoutUsesTheExactStoredOwnerStartAndSport() = runBlocking {
        val request = WorkoutOccupiedRequest(DeviceId("core-dao"), EpochSeconds(100), SportId("Running"),
            ActivityTrack.ACTIVITY, EpochSeconds(95), StoreGeneration(CoreRuntime.readerScopeSnapshot().generation))
        sql("DELETE FROM workout")
        assertFalse(StorePort.workoutOccupied(request).requireStore().value)
        sql("INSERT INTO workout(deviceId,startTs,endTs,sport,source) VALUES ('core-dao',100,500,'Running','manual')")
        try {
            assertTrue(StorePort.workoutOccupied(request).requireStore().value)
            assertFalse(StorePort.workoutOccupied(request.copy(owner = DeviceId("other"))).requireStore().value)
            assertFalse(StorePort.workoutOccupied(request.copy(start = EpochSeconds(101))).requireStore().value)
            assertFalse(StorePort.workoutOccupied(request.copy(sport = SportId("Walking"))).requireStore().value)
        } finally {
            sql("DELETE FROM workout")
        }
    }

    @Test fun secondBatchFailureRollsBackAll502MetricsAndRetryCommitsOnce() = runBlocking {
        val rows = (1..502).map { com.noop.core.MetricSeriesRow(DeviceId("fixture"), "2025-01-01", "k$it", it.toDouble()) }
        val request = UpsertMetricSeriesRequest(rows)
        val revision = CoreRuntime.dataRevision.value
        schemaChange("""CREATE TRIGGER interrupt_metrics BEFORE INSERT ON metricSeries WHEN NEW.key='k501'
            BEGIN SELECT RAISE(ABORT, 'tail fault'); END""")
        try {
            assertEquals(Result.Err(CoreStoreError.Invalid), StorePort.upsertMetricSeries(request))
            assertEquals(revision, CoreRuntime.dataRevision.value)
            assertEquals(0L, DatabaseUtils.queryNumEntries(db, "metricSeries"))
        } finally {
            schemaChange("DROP TRIGGER interrupt_metrics")
        }
        assertTrue(StorePort.upsertMetricSeries(request).requireStore().value.changed)
        assertEquals(revision + 1, CoreRuntime.dataRevision.value)
        assertEquals(502L, DatabaseUtils.queryNumEntries(db, "metricSeries"))
        db.rawQuery("SELECT key, value FROM metricSeries ORDER BY value", null).use { stored ->
            for (row in rows) {
                assertTrue(stored.moveToNext())
                assertEquals(row.key, stored.getString(0))
                assertEquals(row.value, stored.getDouble(1), 0.0)
            }
        }
    }

    @Test fun guardedPromotionMatchesPinBeforeDemotingOrPromotingAnyRow() = runBlocking {
        registry("4.0", owner = "original")
        registry("5.0", owner = "destination")
        activate("original")
        sql("UPDATE pairedDevice SET peripheralId='pin-a' WHERE id='original'")
        sql("UPDATE pairedDevice SET peripheralId='pin-b' WHERE id='destination'")
        suspend fun promote(pin: String) = StorePort.promotePinnedDevice(
            PromotePinnedDeviceRequest(DeviceId("destination"), PeripheralId(pin), EpochSeconds(42)),
        ).requireStore().promoted
        fun active() = DatabaseUtils.stringForQuery(db, "SELECT id FROM pairedDevice WHERE status='active'", null)
        assertFalse(promote("pin-a"))
        assertEquals("original", active())
        assertTrue(promote("PIN-B"))
        assertEquals("destination", active())
    }

    @Test fun everyIdBeforeThisOneIsFoundAndNoneThatIsPaired() = runBlocking {
        schemaChange("CREATE TABLE IF NOT EXISTS coreHostState(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        for (owner in listOf("whoop-serial", "my-whoop", "whoop-paired-again")) registry("4.0", owner = owner)
        for ((from, to) in mapOf(
            "whoop-address" to "whoop-middle", "whoop-middle" to "whoop-serial",
            "whoop-paired-again" to "whoop-serial", "whoop-other" to "my-whoop",
        )) db.execSQL("INSERT OR REPLACE INTO coreHostState(key,value) VALUES (?, ?)", arrayOf("device.idGiven.v1:$from", to))
        sql("INSERT OR REPLACE INTO coreHostState(key,value) VALUES ('sleep.epochs.v1:x', 'whoop-serial')")
        assertEquals(setOf("whoop-middle", "whoop-address"), CoreDeviceData.earlierIds("whoop-serial"))
        assertEquals(setOf("whoop-other"), CoreDeviceData.earlierIds("my-whoop"))
        assertEquals(emptySet<String>(), CoreDeviceData.earlierIds("whoop-paired-again"))
    }

    @Test fun boundedBinsKeepMeasuredPrecedenceAndPartialEdges() = runBlocking {
        sql("INSERT INTO hrSample(deviceId,ts,bpm) VALUES ('strap', 299, 98), ('strap', 300, 60), ('strap', 600, 80)")
        sql("INSERT INTO ppgHrSample(deviceId,ts,bpm,conf) VALUES ('strap',300,90,1), ('strap',599,70,1), ('strap',601,10,1), ('other',301,20,1)")
        val actual = dao.hrBuckets("strap", 300, 600, 300).map {
            listOf(it.bucket.toDouble(), it.avgBpm, it.minBpm, it.maxBpm)
        }
        assertEquals(listOf(listOf(300.0, 65.0, 60.0, 70.0), listOf(600.0, 80.0, 80.0, 80.0)), actual)
    }

    @Test fun newestBatteryLevelsAndAllSourcesSurviveLimits() = runBlocking {
        val start = 1_790_000_000L
        val end = start + 14 * 86_400L
        db.beginTransaction()
        try {
            for (i in 0 until 2_600) db.execSQL(
                "INSERT INTO battery(deviceId,ts,soc,source) VALUES ('strap', ?, ?, 'battery_level_event')",
                arrayOf<Any>(start + i * 465L, 100.0 - i * 0.02),
            )
            sql("INSERT INTO battery(deviceId,ts,soc,source) VALUES ('strap', ${start + 2_599 * 465L}, 48.5, 'std_2a19'), ('other', ${start + 2_600 * 465L}, 5, 'x')")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val levels = dao.batterySamples("strap", start, end, 2000).map { it.ts to checkNotNull(it.soc) }
        assertEquals(2_000, levels.size)
        assertEquals("oldest first", levels.sortedBy { it.first }, levels)
        assertEquals(start + 2_599 * 465L, levels.last().first)
        val estimate = checkNotNull(BatteryEstimator.estimate(levels, BatteryEstimator.ratedLifeHoursWhoop5))
        assertEquals("it starts from the level of now", 48.02, estimate.currentSoc, 0.001)
        val readings = dao.batteryReadings("strap", start, end, 3)
        assertEquals(listOf(48.04, 48.02, 48.5), readings.map { Math.round(checkNotNull(it.soc) * 100) / 100.0 })
        assertEquals("none is left out below the limit", 2_601, dao.batteryReadings("strap", start, end, 10_000).size)
    }

    @Test fun repositoryReadsLeaveTheSchemaIntact() = runBlocking {
        fun version() = DatabaseUtils.longForQuery(db, "PRAGMA schema_version", null)
        val original = version()
        CoreReadCache.shared.clear()
        assertEquals("0:0", repo.hrFingerprint())
        assertTrue(dao.hrSamples(id, 0, 3600, 10).isEmpty())
        assertTrue(dao.rrIntervals(id, 0, 3600, 10).isEmpty())
        assertEquals(original, version())
    }

    @Test fun storageEstimatesCountPhysicalRowsAndRealBlobBytes() = runBlocking<Unit> {
        // The process latch drains accepted native writes and excludes new ones. storageFootprint
        // is a permitted read, so every measurement still goes through StorePort and GRDB.
        val latch = CoreStoreLatch.process
        assertEquals(CoreStoreLatch.Begin.CLOSED, latch.beginRestore())
        try {
            measureStorageFixture()
        } finally {
            latch.endRestore()
        }
        assertFalse(latch.refusesWrites)
    }

    private suspend fun measureStorageFixture() {
        // The native pool reads the same WAL for the entire run. Keep the migrated tables, keys and indexes.
        // Each sample alternates a blob and UTF-8 text of the same byte length, even in the INTEGER bpm column.
        fun mixed(bytes: Int): String {
            require(bytes % 4 == 0)
            return "CASE WHEN i%2=0 THEN zeroblob($bytes) ELSE replace(hex(zeroblob(${bytes / 4})), '0', 'é') END"
        }
        fun sample(count: Int, insert: String) {
            sql("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<$count) $insert FROM n")
        }
        fun hotRows(heartRates: Int, eventBytes: Int) {
            // HR: owner 4 + ts/synced 16 + source 8 + bpm 4. Events: owner/kind 8 + ts/synced 16 + payload.
            sample(heartRates, "INSERT INTO hrSample(deviceId,ts,bpm,ts_source) SELECT 'size',i,${mixed(4)},'imported'")
            sample(50, "INSERT INTO event(deviceId,ts,kind,payloadJSON) SELECT 'size',i,'test',${mixed(eventBytes)}")
        }
        fun coldBlocks(count: Int, offset: Int) {
            // 4 owner bytes, four numbers, 64 digest bytes and 3900 payload bytes per physical block.
            sample(count, "INSERT INTO coldHourBlock(deviceId,hourTs,codecVersion,sampleCount,rrCount,payload,sha256) " +
                "SELECT 'size',(i+$offset)*3600,1,1,0,${mixed(3900)},hex(zeroblob(32))")
        }
        suspend fun measured(vararg counts: StorageCount) =
            StorePort.storageFootprint(StorageFootprintRequest(counts.toList(), 500)).requireStore()
                .value.mapNotNull { row -> row.bytes?.let { row.key to it } }.toMap()
        fun renameCold(from: String, to: String) {
            schemaChange("ALTER TABLE $from RENAME TO $to") {
                check(!hasTable(from) && hasTable(to))
            }
        }
        val tables = listOf("hrSample", "event", "ppgWaveformSample", "ecgWaveformSample", "coldHourBlock", "rrInterval")
        db.transaction(exclusive = false) {
            for (table in tables) {
                check(DatabaseUtils.queryNumEntries(this, table, "deviceId=?", arrayOf("size")) == 0L) {
                    "Storage fixture owner already present in $table"
                }
            }
            hotRows(100, 40)
            // PPG has a timestamp and two NULLs. ECG also has an eight-byte sequence.
            sample(10, "INSERT INTO ppgWaveformSample(deviceId,ts,samples) SELECT 'size',i,${mixed(108)}")
            sample(2, "INSERT INTO ecgWaveformSample(deviceId,ts,sequence,record) SELECT 'size',i,1,${mixed(100)}")
            coldBlocks(2, offset = 0)
        }
        // A failing native read still restores the name first and then removes only our committed rows.
        val cleanup = Closeable {
            db.transaction(exclusive = false) {
                for (table in tables) delete(table, "deviceId=?", arrayOf("size"))
            }
        }
        cleanup.use {
            // A stale native snapshot would still report these blocks while the table is absent.
            assertEquals(8000L, measured()[StorageTable.coldHourBlock])
            renameCold("coldHourBlock", "heldColdHourBlock")
            val partial = Closeable { renameCold("heldColdHourBlock", "coldHourBlock") }.use {
                measured(StorageCount(StorageTable.hr, 100), StorageCount(StorageTable.events, 50),
                    StorageCount(StorageTable.ppgWaveform, 10), StorageCount(StorageTable.ecgWaveform, 2))
            }
            assertEquals(3200L, partial[StorageTable.hr])
            assertEquals(3200L, partial[StorageTable.events])
            assertEquals(1200L, partial[StorageTable.ppgWaveform])
            assertEquals(240L, partial[StorageTable.ecgWaveform])
            assertFalse(partial.containsKey(StorageTable.coldHourBlock))
            db.transaction(exclusive = false) {
                delete("hrSample", "deviceId=?", arrayOf("size"))
                delete("event", "deviceId=?", arrayOf("size"))
                hotRows(10000, 16)
                coldBlocks(498, offset = 2)
            }
            val estimates = measured(StorageCount(StorageTable.hr, 1000000), StorageCount(StorageTable.events, 50),
                StorageCount(StorageTable.gravity, 500000), StorageCount(StorageTable.rr, 0))
            assertEquals(320000L, estimates[StorageTable.hr])
            assertFalse(estimates.containsKey(StorageTable.gravity))
            assertEquals(2000000L, estimates[StorageTable.coldHourBlock])
            assertEquals(2000L, estimates[StorageTable.events])
            assertFalse(estimates.containsKey(StorageTable.rr))

            // A second count would see 50 events and one RR row. The caller's snapshot
            // supplies 49 uncompacted events and no RR, so neither table needs recounting.
            db.transaction(exclusive = false) { insertRr(1234, 5, device = "size") }
            val supplied = measured(StorageCount(StorageTable.events, 49), StorageCount(StorageTable.rr, 0))
            assertEquals(1960L, supplied[StorageTable.events])
            assertFalse(supplied.containsKey(StorageTable.rr))
        }
    }

    @Test fun analysisFingerprintMovesForGravityOnlyCommit() = runBlocking {
        sql("DELETE FROM pairedDevice")
        suspend fun fingerprint() = StorePort.analysisFingerprint(AnalysisFingerprintRequest()).requireStore().value
        assertEquals("v6|h0:0|p0|r0|x0|g0|s0|e0|o0|t0|z0|w50|w70|tagged0|w4history0|registry", fingerprint())
        sql("INSERT INTO hrSample(deviceId,ts,bpm) VALUES ('test',1000,60)")
        insertRr(1, null)
        insertRr(2, null)
        val before = fingerprint()
        sql("INSERT INTO gravitySample(deviceId,ts,x,y,z) VALUES ('test',1,0,0,1)")
        assertNotEquals(before, fingerprint())
        assertEquals("v6|h1:1000|p0|r2|x0|g1|s0|e0|o0|t0|z0|w50|w70|tagged0|w4history0|registry", fingerprint())
    }

    private fun registry(model: String, brand: String = "WHOOP", owner: String = id) {
        db.execSQL("INSERT OR REPLACE INTO pairedDevice(id,brand,model,sourceKind,capabilities,status,addedAt,lastSeenAt) " +
            "VALUES(?,?,?,'liveBLE','hr,hrv','paired',1,1)", arrayOf(owner, brand, model))
    }

    private fun activate(owner: String) {
        db.execSQL("UPDATE pairedDevice SET status=CASE WHEN id=? THEN 'active' ELSE 'paired' END", arrayOf(owner))
    }

    private suspend fun WhoopRepository.insert(streams: StreamBatch, deviceId: String): InsertCounts =
        insert(streams, deviceId, clock = com.noop.data.WriteClock.STRAP_CLOCK_RAW)

    @Test fun whoop4PartialHistoryKeepsUnlabelledRowsFromOtherHours() = runBlocking {
        val base = 1_750_000_000L / 3600 * 3600
        fun insert(ts: Long, rr: Int, channel: Int?) {
            db.execSQL("INSERT INTO rrInterval(deviceId,ts,rrMs,seq,synced,ord,srcChannel,tsSuspect) " +
                "VALUES(?,?,?,0,0,0,?,NULL)",
                arrayOf(id, ts, rr, channel))
        }
        insert(base + 10, 800, null)
        insert(base + 3600 + 10, 820, null)
        insert(base + 3600 + 11, 830, null)
        insert(base + 3600 + 12, 840, null)
        insert(base + 10, 805, 8)
        insert(base + 11, 815, 8)
        insert(base + 3600 + 10, 825, 8)

        val selected = dao.whoop4RrIntervals(id, base, base + 7200, 100).map { it.rrMs to it.srcChannel }
        assertEquals(listOf(805 to 8, 815 to 8, 825 to 8), selected)
    }

    private suspend fun read(from: Long = 0, to: Long = 1000, limit: Int = 100) =
        repo.rrIntervalsForDevice(id, from, to, limit)

    /** The date the "this night cannot be scored" explanation names comes from this query, so it has to
     *  agree with what scoring actually accepts: labelled transports only, suspect stamps excluded, and
     *  null rather than a fabricated epoch when the device has banked nothing scorable yet. */
    @Test fun firstScorableTimestampMatchesWhatScoringAccepts() = runBlocking {
        registry("5.0 MG")
        // Legacy unlabelled beats only: nothing here can be scored, so there is no first scorable day.
        repo.insert(StreamBatch(rr = (100L until 110L).map { RrRow(it, 1000) }), id)
        assertNull(repo.firstScorableWhoop5RrTs(id))
        // The lower bound sees those same rows: they WERE recorded, they just cannot be read.
        assertEquals(100L, repo.firstRecordedRrTs(id))
        // A type-40 live beat (6) is labelled but is NOT a scoring transport, so it must not count.
        insertRr(ts = 200L, channel = 6)
        assertNull(repo.firstScorableWhoop5RrTs(id))
        // A future-stamped beat is excluded from scoring (#1073), so it cannot name the day either.
        insertRr(ts = 300L, channel = 7, suspect = 1)
        assertNull(repo.firstScorableWhoop5RrTs(id))
        // The first genuinely scorable beat, and then an earlier one, which must win.
        insertRr(ts = 900L, channel = 7)
        assertEquals(900L, repo.firstScorableWhoop5RrTs(id))
        insertRr(ts = 400L, channel = 5)
        assertEquals(400L, repo.firstScorableWhoop5RrTs(id))
        // The lower bound ignores the channel entirely and still refuses the suspect stamp.
        assertEquals(100L, repo.firstRecordedRrTs(id))
        // Another device's beats never leak into either answer.
        assertNull(repo.firstScorableWhoop5RrTs("someone-else"))
        assertNull(repo.firstRecordedRrTs("someone-else"))
    }

    private fun insertRr(ts: Long, channel: Int?, suspect: Int? = null, device: String = id) {
        db.execSQL("INSERT OR REPLACE INTO rrInterval(deviceId,ts,rrMs,seq,synced,ord,srcChannel,tsSuspect) " +
            "VALUES(?,?,1000,0,0,0,?,?)", arrayOf(device, ts, channel, suspect))
    }

    @Test fun sourceFingerprintQueriesUseCoveringIndex() {
        val plan = listOf(
            "srcChannel = 5 AND (tsSuspect IS NULL OR tsSuspect <> 1)",
            "srcChannel = 7 AND (tsSuspect IS NULL OR tsSuspect <> 1)",
            "srcChannel IN (5,6,7)", "srcChannel = 8",
        ).flatMap { predicate ->
            db.rawQuery("EXPLAIN QUERY PLAN SELECT COUNT(*) FROM rrInterval WHERE $predicate", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(rows.getColumnIndexOrThrow("detail"))) }
            }
        }
        assertEquals(4, plan.count { it.contains("USING COVERING INDEX rrInterval_source_suspect") })
        assertFalse(plan.any { it.contains("SCAN rrInterval") })
    }

    @Test fun legacyWithheldStatusUsesExactScoringWindowAndSourcePolicy() = runBlocking {
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 1000))), id)
        assertTrue(repo.legacyWhoop5RrWithheld(id, 100, 200))
        assertFalse("rows outside the exact read window cannot protect a score",
            repo.legacyWhoop5RrWithheld(id, 101, 200))
        db.execSQL("UPDATE rrInterval SET tsSuspect=1 WHERE deviceId=? AND ts=100", arrayOf(id))
        assertFalse("quarantined rows follow the scoring read exclusion",
            repo.legacyWhoop5RrWithheld(id, 100, 200))
        db.execSQL("UPDATE rrInterval SET tsSuspect=NULL WHERE deviceId=? AND ts=100", arrayOf(id))

        repo.insert(StreamBatch(rr = listOf(RrRow(150, 990,
            srcChannel = RrSourceChannel.WHOOP5_STANDARD))), id)
        assertFalse("a scorable labelled transport ends protection",
            repo.legacyWhoop5RrWithheld(id, 100, 200))

        registry("4.0")
        assertFalse(repo.legacyWhoop5RrWithheld(id, 100, 149))
        registry("5.0 MG", brand = "Oura")
        assertFalse(repo.legacyWhoop5RrWithheld(id, 100, 149))
    }


    @Test fun ordinaryRrReadsAndFingerprintsFollowActiveAliasPolicy() = runBlocking {
        registry("WHOOP")
        registry("4.0", owner = "old-four")
        registry("5.0 MG", owner = "new-five")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 1000))), id)
        activate("old-four")
        val global = dao.analysisFingerprint()
        val day = repo.dayStreamFingerprint(id, 0, 1000)
        assertEquals(listOf(1000), read().map { it.rrMs })
        activate("new-five")
        assertTrue(read().isEmpty())
        assertNotEquals(global, dao.analysisFingerprint())
        assertNotEquals(day, repo.dayStreamFingerprint(id, 0, 1000))
        registry("4.0")
        assertEquals(listOf(1000), read().map { it.rrMs })
    }



    @Test fun rawCsvPreservesMixedTransportsWhileScoringSelectsHistory() = runBlocking {
        repo.insert(StreamBatch(rr = listOf(
            RrRow(100, 1024),
            RrRow(101, 900, RrSourceChannel.WHOOP5_HISTORICAL),
            RrRow(102, 800, RrSourceChannel.WHOOP5_REALTIME),
            RrRow(103, 700, RrSourceChannel.WHOOP5_STANDARD),
            RrRow(104, 600, RrSourceChannel.WHOOP5_HISTORICAL),
        )), id)
        sql("UPDATE rrInterval SET tsSuspect = 1 WHERE ts = 104")
        assertEquals(listOf(900), read().map { it.rrMs })
        val out = StringWriter()
        val counts = RawSensorExport.writeCsv(out, repo, id, 100, 104)
        assertEquals(4, counts["rr"])
        val lines = out.toString().lineSequence().drop(1).filter { it.isNotEmpty() }
            .map { it.split(',') }.toList()
        assertEquals(listOf("100", "101", "102", "103"), lines.map { it[0] })
        assertTrue(lines.all { it[2] == "rr" })
        assertEquals(listOf("1024", "900", "800", "700"), lines.map { it[4] })
        assertEquals(listOf(800, 700), repo.rawRrIntervalsForDevice(id, 102, 104, 2).map { it.rrMs })
    }

    @Test fun sourceSelectionPrecedesLimitAndSharesBoundsAndQuarantine() = runBlocking {
        repo.insert(StreamBatch(rr = (100L until 200L).map { RrRow(it, 1000, RrSourceChannel.WHOOP5_STANDARD) }
            + RrRow(200, 900, RrSourceChannel.WHOOP5_HISTORICAL)
            + RrRow(201, 800, RrSourceChannel.WHOOP5_REALTIME)), id)
        assertEquals(listOf(900), read(limit = 1).map { it.rrMs })
        assertEquals(listOf(1000), read(to = 199, limit = 1).map { it.rrMs })
        sql("UPDATE rrInterval SET tsSuspect = 1 WHERE ts = 200")
        assertEquals(listOf(1000), read(limit = 1).map { it.rrMs })
        assertTrue(read(from = 201).isEmpty())
    }

    @Test fun zeroInsertPromotionRestoresOrderAndInvalidatesBothCaches() = runBlocking {
        repo.insert(StreamBatch(rr = listOf(700, 900, 900, 800).map { RrRow(100, it) }), id)
        val g0 = dao.analysisFingerprint()
        val d0 = dao.dayStreamFingerprint(id, 0, 1000)
        val history = listOf(900, 700, 900, 800).map { RrRow(100, it, RrSourceChannel.WHOOP5_HISTORICAL) }
        assertEquals(0, repo.insert(StreamBatch(rr = history), id).rr)
        val rows = read()
        assertEquals(listOf(900, 700, 900, 800), rows.map { it.rrMs })
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.ord })
        assertEquals(listOf(0, 0, 1, 0), rows.map { it.seq })
        val g1 = dao.analysisFingerprint()
        val d1 = dao.dayStreamFingerprint(id, 0, 1000)
        assertNotEquals(g0, g1)
        assertNotEquals(d0, d1)
        assertEquals(0, repo.insert(StreamBatch(rr = history), id).rr)
        assertEquals(g1, dao.analysisFingerprint())
        assertEquals(d1, dao.dayStreamFingerprint(id, 0, 1000))
    }

    @Test fun interleavedTransportsKeepHistoricalPositionAndDuplicateOccurrence() = runBlocking {
        val h = RrSourceChannel.WHOOP5_HISTORICAL
        val s = RrSourceChannel.WHOOP5_STANDARD
        val rows = listOf(700 to s, 900 to h, 900 to s, 700 to h, 900 to h, 800 to h)
            .map { RrRow(100, it.first, it.second) }
        assertEquals(4, repo.insert(StreamBatch(rr = rows), id).rr)
        val selected = read()
        assertEquals(listOf(900, 700, 900, 800), selected.map { it.rrMs })
        assertEquals(listOf(0, 1, 2, 3), selected.map { it.ord })
        assertEquals(listOf(0, 0, 1, 0), selected.map { it.seq })
    }

    @Test fun registryPolicyPreservesLegacyAndOnlyUsesPositiveWhoop5Evidence() = runBlocking {
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 1000))), id)
        assertTrue(read().isEmpty())
        registry("4.0")
        assertEquals(listOf(1000), read().map { it.rrMs })
        registry("WHOOP")
        val g0 = dao.analysisFingerprint()
        val d0 = dao.dayStreamFingerprint(id, 0, 1000)
        assertEquals(listOf(1000), read().map { it.rrMs })
        registry("5.0 MG")
        assertNotEquals(g0, dao.analysisFingerprint())
        assertNotEquals(d0, dao.dayStreamFingerprint(id, 0, 1000))
        registry("WHOOP")
        repo.insert(StreamBatch(rr = listOf(RrRow(101, 977, RrSourceChannel.WHOOP5_STANDARD))), id)
        assertEquals(listOf(977), read().map { it.rrMs })
        registry("5.0 MG", "Oura")
        assertEquals(listOf(1000, 977), read().map { it.rrMs })
        assertEquals(2, dao.rrIntervals(id, 0, 1000, 100).size)
    }

    @Test fun standardWinsNativeAndLegacyCollisionsInBothArrivalOrders() = runBlocking {
        for (lowerSource in listOf(null, RrSourceChannel.WHOOP5_REALTIME)) {
            for (standardFirst in listOf(false, true)) {
                // Independent owners avoid sharing rows or fingerprints between arrival-order cases.
                val owner = "case-${lowerSource?.code}-$standardFirst"
                registry("5.0 MG", owner = owner)
                val lower = listOf(700, 900, 900, 800).map { RrRow(100, it, lowerSource) }
                val standard = listOf(900, 700, 900, 800).map { RrRow(100, it, RrSourceChannel.WHOOP5_STANDARD) }
                assertEquals(4, repo.insert(StreamBatch(rr = if (standardFirst) standard else lower), owner).rr)
                val g0 = dao.analysisFingerprint()
                val d0 = dao.dayStreamFingerprint(owner, 0, 1000)
                assertEquals(0, repo.insert(StreamBatch(rr = if (standardFirst) lower else standard), owner).rr)
                val rows = repo.rrIntervalsForDevice(owner, 0, 1000, 100)
                assertEquals(listOf(900, 700, 900, 800), rows.map { it.rrMs })
                assertEquals(listOf(0, 1, 2, 3), rows.map { it.ord })
                assertEquals(listOf(0, 0, 1, 0), rows.map { it.seq })
                assertEquals(List(4) { 7 }, rows.map { it.srcChannel })
                val g1 = dao.analysisFingerprint()
                val d1 = dao.dayStreamFingerprint(owner, 0, 1000)
                assertEquals("global cache must see a zero-insert promotion", standardFirst, g0 == g1)
                assertEquals("day cache must see a zero-insert promotion", standardFirst, d0 == d1)
                for (replay in listOf(lower, standard)) {
                    assertEquals(0, repo.insert(StreamBatch(rr = replay), owner).rr)
                }
                assertEquals(g1, dao.analysisFingerprint())
                assertEquals(d1, dao.dayStreamFingerprint(owner, 0, 1000))
                val history = listOf(800, 900, 700, 900).map { RrRow(100, it, RrSourceChannel.WHOOP5_HISTORICAL) }
                assertEquals(0, repo.insert(StreamBatch(rr = history), owner).rr)
                val g2 = dao.analysisFingerprint()
                val d2 = dao.dayStreamFingerprint(owner, 0, 1000)
                assertNotEquals(g1, g2)
                assertNotEquals(d1, d2)
                for (replay in listOf(standard, lower, history)) {
                    assertEquals(0, repo.insert(StreamBatch(rr = replay), owner).rr)
                }
                val final = repo.rrIntervalsForDevice(owner, 0, 1000, 100)
                assertEquals(listOf(800, 900, 700, 900), final.map { it.rrMs })
                assertEquals(listOf(0, 1, 2, 3), final.map { it.ord })
                assertEquals(List(4) { 5 }, final.map { it.srcChannel })
                assertEquals(g2, dao.analysisFingerprint())
                assertEquals(d2, dao.dayStreamFingerprint(owner, 0, 1000))
            }
        }
    }

    @Test fun historicalCanonicalOwnerAfterRePairingUsesActiveWhoop5Policy() = runBlocking {
        registry("WHOOP")
        registry("5.0 MG", owner = "new-five")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 1024))), id)
        val activeFive = repo.isWhoop5RrSource("new-five")
        assertTrue(activeFive)
        assertTrue(repo.isWhoop5RrSource(id, activeFive))
        assertTrue(repo.rrIntervalsForDevice(id, 0, 1000, unlabelledAliasOfWhoop5 = activeFive).isEmpty())
        registry("4.0")
        assertFalse(repo.isWhoop5RrSource(id, activeFive))
        assertEquals(listOf(1024), repo.rrIntervalsForDevice(id, 0, 1000,
            unlabelledAliasOfWhoop5 = activeFive).map { it.rrMs })
    }

    @Test fun deviceSwitchKeepsArchivedPhysicalHistoryAndGuardsOnlyUnknownAlias() = runBlocking {
        registry("WHOOP")
        repo.insert(StreamBatch(rr = listOf(RrRow(90, 1024))), id)
        registry("4.0", owner = "old-four")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 810))), "old-four")
        registry("5.0 MG", owner = "old-five")
        val h = RrSourceChannel.WHOOP5_HISTORICAL
        repo.insert(StreamBatch(rr = listOf(900, 700, 900, 800).map { RrRow(200, it, h) }), "old-five")
        registry("5.0 MG", owner = "new-five")
        repo.insert(StreamBatch(rr = listOf(RrRow(300, 850, RrSourceChannel.WHOOP5_STANDARD))), "new-five")
        val rows = repo.rrIntervalsUnion("new-five", 0, 1000)
        assertEquals(listOf(810, 900, 700, 900, 800, 850), rows.map { it.rrMs })
        assertEquals(listOf("old-four") + List(4) { "old-five" } + "new-five", rows.map { it.deviceId })
        registry("4.0")
        assertEquals(1024, repo.rrIntervalsUnion("new-five", 0, 1000).first().rrMs)
    }

    @Test fun promotionDoesNotRelabelAnotherOpticalChannel() = runBlocking {
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 800, RrSourceChannel.GREEN_QUALITY))), id)
        for (source in listOf(RrSourceChannel.WHOOP5_STANDARD, RrSourceChannel.WHOOP5_HISTORICAL)) {
            assertEquals(0, repo.insert(StreamBatch(rr = listOf(RrRow(100, 800, source))), id).rr)
        }
        assertEquals(1, dao.rrIntervals(id, 0, 1000, 100).single().srcChannel)
    }

    @Test fun whoop4HistoricalRowsWinPerTimestampAndPromoteLegacyRows() = runBlocking {
        registry("4.0")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 800), RrRow(101, 810))), id)
        repo.insert(StreamBatch(rr = listOf(
            RrRow(100, 800, RrSourceChannel.WHOOP4_HISTORICAL),
            RrRow(101, 820, RrSourceChannel.WHOOP4_HISTORICAL),
        )), id)
        val rows = repo.rrIntervalsForDevice(id, 100, 101, 100)
        assertEquals(listOf(800, 820), rows.map { it.rrMs })
        assertEquals(listOf(8, 8), rows.map { it.srcChannel })
    }

    @Test fun whoop4HistoricalSourceHasPriorityWithinItsHour() = runBlocking {
        registry("4.0")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 800), RrRow(101, 810))), id)
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 805, RrSourceChannel.WHOOP4_HISTORICAL))), id)
        val rows = repo.rrIntervalsForDevice(id, 100, 101, 100)
        assertEquals(listOf(805), rows.map { it.rrMs })
    }

    @Test fun whoop4RealtimeSourceWinsOverStandardAndLegacyRows() = runBlocking {
        registry("4.0")
        repo.insert(StreamBatch(rr = listOf(
            RrRow(100, 800),
            RrRow(100, 810, RrSourceChannel.WHOOP4_STANDARD),
            RrRow(100, 820, RrSourceChannel.WHOOP4_REALTIME),
        )), id)
        val rows = repo.rrIntervalsForDevice(id, 100, 100, 100)
        assertEquals(listOf(820), rows.map { it.rrMs })
        assertEquals(listOf(9), rows.map { it.srcChannel })
    }

    @Test fun whoop4FallsBackToUnlabelledRowsWhenNoHistoryExists() = runBlocking {
        registry("4.0")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 800))), id)
        assertEquals(listOf(800), repo.rrIntervalsForDevice(id, 0, 1000).map { it.rrMs })
    }

    @Test fun firstTagOutsideDayAndSuspectPromotionInvalidateOwnerPolicyCaches() = runBlocking {
        registry("WHOOP")
        repo.insert(StreamBatch(rr = listOf(RrRow(100, 800), RrRow(2000, 900))), id)
        sql("UPDATE rrInterval SET tsSuspect = 1 WHERE ts = 2000")
        val g0 = dao.analysisFingerprint()
        val d0 = dao.dayStreamFingerprint(id, 0, 1000)
        assertEquals(listOf(800), read().map { it.rrMs })
        assertEquals(0, repo.insert(StreamBatch(rr = listOf(RrRow(2000, 900, RrSourceChannel.WHOOP5_HISTORICAL))), id).rr)
        assertTrue(read().isEmpty())
        assertNotEquals(g0, dao.analysisFingerprint())
        assertNotEquals(d0, dao.dayStreamFingerprint(id, 0, 1000))
    }

    // #2371: the same cases and the same expected rows as the Swift `Whoop5RrFillTests`, run through the
    // production insert path and the production SQL.
    private val fillT0 = 1_790_000_000L
    private fun storedFillMarks(): List<List<Long>> = db.rawQuery(
        "SELECT ts, rrMs, tsSuspect FROM rrInterval WHERE deviceId = ? ORDER BY ts, ord, rrMs, seq",
        arrayOf(id),
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(listOf(rows.getLong(0) - fillT0, rows.getLong(1), rows.getLong(2))) }
    }

    @Test fun whoop5FillAtRestIsMarkedOnInsertAndNothingElse() = runBlocking {
        repo.insert(StreamBatch(
            hr = listOf(80, 99, 100, 80, 80, 80, 80, 80).mapIndexed { i, bpm -> HrRow(fillT0 + i, bpm) },
            rr = listOf(
                RrRow(fillT0, 500, RrSourceChannel.WHOOP5_HISTORICAL),       // fill: marked
                RrRow(fillT0, 820, RrSourceChannel.WHOOP5_HISTORICAL),       // real beat, same second
                RrRow(fillT0 + 1, 500, RrSourceChannel.WHOOP5_STANDARD),     // fill at 99 bpm: marked
                RrRow(fillT0 + 2, 500, RrSourceChannel.WHOOP5_STANDARD),     // 100 bpm: a beat, kept
                RrRow(fillT0 + 3, 501, RrSourceChannel.WHOOP5_HISTORICAL),   // not 500
                RrRow(fillT0 + 4, 500, RrSourceChannel.WHOOP5_REALTIME),     // channel 6 is never scored
                RrRow(fillT0 + 5, 500, RrSourceChannel.WHOOP4_HISTORICAL),   // a WHOOP 4.0
                RrRow(fillT0 + 6, 500),                                      // no transport label
                RrRow(fillT0 + 8, 500, RrSourceChannel.WHOOP5_HISTORICAL),   // no heart rate that second
            ),
        ), id)
        val rows = storedFillMarks()
        assertEquals("nothing deleted", 9, rows.size)
        assertEquals(listOf(listOf(0L, 500L), listOf(1L, 500L)), rows.filter { it[2] == 1L }.map { it.take(2) })
    }

    @Test fun whoop5FillIsNotScoredButStaysOnDisk() = runBlocking {
        repo.insert(StreamBatch(hr = (0L..2L).map { HrRow(fillT0 + it, 75) }, rr = listOf(
            RrRow(fillT0, 800, RrSourceChannel.WHOOP5_HISTORICAL),
            RrRow(fillT0 + 1, 500, RrSourceChannel.WHOOP5_HISTORICAL),
            RrRow(fillT0 + 2, 790, RrSourceChannel.WHOOP5_HISTORICAL),
        )), id)
        assertEquals(listOf(800, 790), read(fillT0 - 10, fillT0 + 10).map { it.rrMs })
        assertEquals(listOf(800L, 500L, 790L), storedFillMarks().map { it[1] })
    }

    @Test fun whoop5FillResyncKeepsTheMark() = runBlocking {
        val batch = StreamBatch(hr = listOf(HrRow(fillT0, 70)),
            rr = listOf(RrRow(fillT0, 500, RrSourceChannel.WHOOP5_HISTORICAL)))
        repo.insert(batch, id)
        assertEquals(0, repo.insert(batch, id).rr)
        assertEquals(listOf(1L), storedFillMarks().map { it[2] })
    }

    // FIX-1: the 333 / 2,400 ms saturation sentinels. Same cases as the Swift `Whoop5RrSentinelTests`.
    @Test fun whoop5SentinelAtRestIsMarkedOnInsertAndNothingElse() = runBlocking {
        repo.insert(StreamBatch(
            hr = listOf(70, 99, 100, 70, 70, 70, 70, 70, 70).mapIndexed { i, bpm -> HrRow(fillT0 + i, bpm) },
            rr = listOf(
                RrRow(fillT0, 333, RrSourceChannel.WHOOP5_HISTORICAL),       // low sentinel: marked
                RrRow(fillT0, 860, RrSourceChannel.WHOOP5_HISTORICAL),       // real beat, same second
                RrRow(fillT0 + 1, 2400, RrSourceChannel.WHOOP5_STANDARD),    // high sentinel at 99 bpm: marked
                RrRow(fillT0 + 2, 333, RrSourceChannel.WHOOP5_STANDARD),     // 100 bpm: kept
                RrRow(fillT0 + 3, 334, RrSourceChannel.WHOOP5_HISTORICAL),   // not a sentinel
                RrRow(fillT0 + 4, 2399, RrSourceChannel.WHOOP5_HISTORICAL),  // not a sentinel
                RrRow(fillT0 + 5, 333, RrSourceChannel.WHOOP5_REALTIME),     // channel 6 is never scored
                RrRow(fillT0 + 6, 2400, RrSourceChannel.WHOOP4_HISTORICAL),  // a WHOOP 4.0
                RrRow(fillT0 + 7, 333),                                      // no transport label
                RrRow(fillT0 + 9, 2400, RrSourceChannel.WHOOP5_HISTORICAL),  // no heart rate that second
            ),
        ), id)
        val rows = storedFillMarks()
        assertEquals("nothing deleted", 10, rows.size)
        assertEquals(listOf(listOf(0L, 333L), listOf(1L, 2400L)), rows.filter { it[2] == 1L }.map { it.take(2) })
    }

    // Independent five-subquery reference. Swift s5 witnesses the complete five-minute RR segments.
    private val fiveSubSelectFingerprintSql =
        "SELECT 's5|' || " +
            "'p' || (SELECT COUNT(*) FROM ppgHrSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM ppgHrSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'r' || (SELECT COUNT(*) FROM rrInterval WHERE deviceId = :deviceId AND ts >= :rrFrom AND ts <= :rrTo " +
            "AND (srcChannel IS NULL OR srcChannel <> 2) AND (tsSuspect IS NULL OR tsSuspect <> 1)) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM rrInterval WHERE deviceId = :deviceId AND ts >= :rrFrom AND ts <= :rrTo " +
            "AND (srcChannel IS NULL OR srcChannel <> 2) AND (tsSuspect IS NULL OR tsSuspect <> 1)) || '|' || " +
            "'x' || (SELECT COUNT(*) FROM respSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM respSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'o' || (SELECT COUNT(*) FROM spo2Sample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM spo2Sample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'g' || (SELECT COUNT(*) FROM gravitySample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM gravitySample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'z' || (SELECT COUNT(*) FROM stepSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM stepSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'t' || (SELECT COUNT(*) FROM skinTempSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM skinTempSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'b' || (SELECT COUNT(*) FROM sleepStateSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM sleepStateSample WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || '|' || " +
            "'e' || (SELECT COUNT(*) FROM event WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "':' || (SELECT COALESCE(MAX(ts), 0) FROM event WHERE deviceId = :deviceId AND ts >= :from AND ts <= :to) || " +
            "'|w5' || (SELECT COUNT(*) FROM rrInterval WHERE deviceId = :deviceId AND ts >= :rrFrom AND ts <= :rrTo " +
            "AND srcChannel = 5 AND (tsSuspect IS NULL OR tsSuspect <> 1)) || " +
            "'|w7' || (SELECT COUNT(*) FROM rrInterval WHERE deviceId = :deviceId AND ts >= :rrFrom AND ts <= :rrTo " +
            "AND srcChannel = 7 AND (tsSuspect IS NULL OR tsSuspect <> 1)) || " +
            "'|w4h' || (SELECT COUNT(*) FROM rrInterval WHERE deviceId = :deviceId AND ts >= :rrFrom AND ts <= :rrTo " +
            "AND srcChannel = 8 AND (tsSuspect IS NULL OR tsSuspect <> 1)) || " +
            "'|ownerTagged' || EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = :deviceId AND srcChannel IN (5, 6, 7)) || " +
            "'|registry' || COALESCE((SELECT QUOTE(brand) || ':' || QUOTE(model) FROM pairedDevice WHERE id = :deviceId), 'absent')"

    @Test fun dayFingerprintOneWalkMatchesTheFiveSubSelects() = runBlocking {
        val rng = java.util.Random(0x2371)
        val base = 1_790_000_000L
        val channels = listOf(null, 1, 2, 3, 5, 6, 7, 8, 9)
        repeat(4000) { i ->
            val device = if (rng.nextInt(5) == 0) "ring" else id
            val ts = base - 3600 + rng.nextInt(250_000)
            db.execSQL("INSERT OR IGNORE INTO rrInterval(deviceId,ts,rrMs,seq,synced,ord,srcChannel,tsSuspect) " +
                "VALUES(?,?,?,0,0,0,?,?)", arrayOf(device, ts, 600 + rng.nextInt(600),
                channels[rng.nextInt(channels.size)], if (rng.nextInt(9) == 0) 1 else null))
            if (i % 7 == 0) {
                db.execSQL("INSERT OR IGNORE INTO gravitySample(deviceId,ts,x,y,z) VALUES(?,?,0,0,1)", arrayOf(device,ts))
                db.execSQL("INSERT OR IGNORE INTO event(deviceId,ts,kind,payloadJSON) VALUES(?,?,'event','{}')", arrayOf(device,ts))
            }
        }
        val windows = mutableListOf(base to base + 54 * 3600, base - 7200 to base - 1, base + 200_000 to base + 300_000,
            base + 3600 to base + 3600)
        repeat(10) { val from = base - 3600 + rng.nextInt(80_000); windows += from to from + rng.nextInt(200_000) }
        var compared = 0
        for (device in listOf(id, "ring", "absent-device")) for ((from, to) in windows) {
            val now = dao.dayStreamFingerprint(device, from, to)
            val reference = fiveSubSelectFingerprintSql.replace(":deviceId", DatabaseUtils.sqlEscapeString(device))
                .replace(":from", from.toString()).replace(":to", to.toString())
                .replace(":rrFrom", (from - from % 300L).toString())
                .replace(":rrTo", (to - to % 300L + 299L).toString())
            val before = DatabaseUtils.stringForQuery(db, reference, null) + "|rr5=" + (device != "absent-device")
            assertEquals("$device [$from, $to]", before, now)
            compared++
        }
        assertEquals(42, compared)
        val whole = dao.dayStreamFingerprint(id, base, base + 54 * 3600)
        for (zero in listOf("|r0:", "|w50|", "|w70|", "|w4h0|")) assertFalse("fixture never moves $zero: $whole", whole.contains(zero))
    }

    @Test
    fun repositoryRejectsLargeBatchOver500RowsWithBadTailBeforeWritingAnyRow() = runBlocking {
        val base = 1736800000L
        val rows = (0 until 502).map { i ->
            val rx: Long? = if (i == 501) null else (base + i) * 1000L + 123L
            HrRow(ts = base + i, bpm = 65, recvMs = rx)
        }
        try {
            repo.insert(StreamBatch(hr = rows), deviceId = "big-batch", clock = com.noop.data.WriteClock.PHONE_RECEIPT)
            fail("Expected IllegalArgumentException for missing recvMs at index 501")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        run {
            db.rawQuery("SELECT COUNT(*) FROM hrSample WHERE deviceId = 'big-batch'", null).use { rs ->
                assertTrue(rs.moveToNext())
                assertEquals(0, rs.getInt(0))
            }
        }
    }

    @Test
    fun repositoryRejectsPhoneReceiptWithoutPositiveRecvMsBeforeSql() = runBlocking {
        try {
            repo.insert(
                StreamBatch(hr = listOf(HrRow(ts = 100L, bpm = 65, recvMs = null))),
                deviceId = "d",
                clock = com.noop.data.WriteClock.PHONE_RECEIPT,
            )
            fail("Expected IllegalArgumentException for missing recvMs")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        try {
            repo.insertHr(
                listOf(HrSample("d", 100L, 65)),
                clock = com.noop.data.WriteClock.PHONE_RECEIPT,
                recvMs = listOf(0L),
            )
            fail("Expected IllegalArgumentException for non-positive recvMs")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun duplicateHrIgnoredAndRrPromotionPreservesWriteOnceProvenance() = runBlocking {
        val rxMs = 1736000500321L
        val first = repo.insert(
            StreamBatch(
                hr = listOf(HrRow(1736000500L, 70, recvMs = rxMs)),
                rr = listOf(RrRow(1736000500L, 800, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxMs)),
            ),
            deviceId = "strap",
            clock = com.noop.data.WriteClock.PHONE_RECEIPT,
        )
        assertEquals(1, first.hr)
        assertEquals(1, first.rr)

        val second = repo.insert(
            StreamBatch(
                hr = listOf(HrRow(1736000500L, 74)),
                rr = listOf(RrRow(1736000500L, 800, RrSourceChannel.WHOOP5_HISTORICAL)),
            ),
            deviceId = "strap",
            clock = com.noop.data.WriteClock.STRAP_CLOCK_RAW,
        )
        assertEquals(0, second.hr)
        assertEquals(0, second.rr)

        run {
            db.rawQuery("SELECT bpm, ts_source, recv_ms FROM hrSample WHERE deviceId = 'strap'", null).use { rs ->
                assertTrue(rs.moveToNext())
                assertEquals(70, rs.getInt(0))
                assertEquals("phone-receipt", rs.getString(1))
                assertEquals(rxMs, rs.getLong(2))
            }
            db.rawQuery("SELECT srcChannel, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'strap'", null).use { rs ->
                assertTrue(rs.moveToNext())
                assertEquals(RrSourceChannel.WHOOP5_HISTORICAL.code, rs.getInt(0))
                assertEquals("phone-receipt", rs.getString(1))
                assertEquals(rxMs, rs.getLong(2))
            }
        }
    }

    @Test
    fun dualValueCoexistenceBothOrdersAndLegacyPrimaryIsolation() = runBlocking {
        val base = 1736200000L
        val liveRows = (0L until 10L).map { i ->
            HrRow(ts = base + i, bpm = 70 + i.toInt(), recvMs = (base + i) * 1000L + 450L)
        }
        val historyRows = (0L until 10L).map { i ->
            val delta = if (i == 2L || i == 5L || i == 8L) 3 else 0
            HrRow(ts = base + i, bpm = 70 + i.toInt() + delta)
        }

        // Order 1: live-first, history-second.
        assertEquals(10, repo.insert(StreamBatch(hr = liveRows), "devA", com.noop.data.WriteClock.PHONE_RECEIPT).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = historyRows), "devA", com.noop.data.WriteClock.STRAP_CLOCK_RAW).hr)
        // Idempotent replay
        assertEquals(0, repo.insert(StreamBatch(hr = historyRows), "devA", com.noop.data.WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(3, repo.hrDifferingSeconds("devA", base, base + 9L))

        // Order 2: history-first, live-second.
        assertEquals(10, repo.insert(StreamBatch(hr = historyRows), "devB", com.noop.data.WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = liveRows), "devB", com.noop.data.WriteClock.PHONE_RECEIPT).hr)
        assertEquals(3, repo.hrDifferingSeconds("devB", base, base + 9L))

        for ((id, primary, alternate) in listOf(Triple("devA", liveRows, historyRows), Triple("devB", historyRows, liveRows))) {
            run {
                db.rawQuery("""
                    SELECT h.ts, h.bpm, h.ts_source, h.recv_ms, a.bpm, a.ts_source, a.recv_ms
                    FROM hrSample h JOIN hrSampleAlt a USING (deviceId, ts)
                    WHERE h.deviceId = '$id' ORDER BY h.ts
                """.trimIndent(), null).use { rs ->
                    for (i in primary.indices) {
                        assertTrue(rs.moveToNext())
                        assertEquals(primary[i].ts, rs.getLong(0))
                        assertEquals(primary[i].bpm, rs.getInt(1))
                        assertEquals(if (primary[i].recvMs == null) "strap-clock-raw" else "phone-receipt", rs.getString(2))
                        assertEquals(primary[i].recvMs, if (rs.isNull(3)) null else rs.getLong(3))
                        assertEquals(alternate[i].bpm, rs.getInt(4))
                        assertEquals(if (alternate[i].recvMs == null) "strap-clock-raw" else "phone-receipt", rs.getString(5))
                        assertEquals(alternate[i].recvMs, if (rs.isNull(6)) null else rs.getLong(6))
                    }
                    assertTrue(!rs.moveToNext())
                }
            }
        }

        // Legacy primary writes ZERO side rows.
        sql("INSERT INTO hrSample(deviceId,ts,bpm) VALUES ('legacy-dev',1736000001,58)")
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(1736000001L, 99))), "legacy-dev", com.noop.data.WriteClock.STRAP_CLOCK_RAW).hr)
        run {
            db.rawQuery("SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = 'legacy-dev'", null).use { rs ->
                assertTrue(rs.moveToNext())
                assertEquals(0, rs.getInt(0))
            }
        }

        // Two distinct differing alt sources on one second still count ONCE via COUNT(DISTINCT a.ts).
        val multiTs = base + 500L
        assertEquals(
            1,
            repo.insert(
                StreamBatch(hr = listOf(HrRow(multiTs, 70, recvMs = multiTs * 1000L + 100L))),
                "devMulti",
                com.noop.data.WriteClock.PHONE_RECEIPT,
            ).hr,
        )
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(multiTs, 74))), "devMulti", com.noop.data.WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(multiTs, 76))), "devMulti", com.noop.data.WriteClock.STRAP_CLOCK_CORRECTED).hr)
        assertEquals(1, repo.hrDifferingSeconds("devMulti", multiTs, multiTs))
    }

    @Test
    fun perRowHistoryClockSurvivesKeyAssignmentAndReachesSql() = runBlocking {
        val raw = 1_736_100_000L
        val corrected = raw + 1000
        repo.insert(StreamBatch(
            hr = listOf(HrRow(raw, 65), HrRow(corrected, 66, clockAdjusted = true)),
            rr = listOf(RrRow(raw, 800), RrRow(corrected, 820, clockAdjusted = true)),
        ), "mixed", com.noop.data.WriteClock.STRAP_CLOCK_RAW)
        for (table in listOf("hrSample", "rrInterval")) {
            run {
                db.rawQuery("SELECT ts, ts_source, recv_ms FROM $table WHERE deviceId = 'mixed' ORDER BY ts", null).use { rs ->
                    assertTrue(rs.moveToNext())
                    assertEquals(raw, rs.getLong(0))
                    assertEquals("strap-clock-raw", rs.getString(1))
                    assertTrue(rs.isNull(2))
                    assertTrue(rs.moveToNext())
                    assertEquals(corrected, rs.getLong(0))
                    assertEquals("strap-clock-corrected", rs.getString(1))
                    assertTrue(rs.isNull(2))
                    assertTrue(!rs.moveToNext())
                }
            }
        }
    }

    @Test
    fun timedReadsReturnLegacyRowsAsUnknownLegacyWithNullRecvMs() = runBlocking {
        sql("INSERT INTO hrSample(deviceId,ts,bpm) VALUES ('legacy-dev',1736000001,58)")
        sql("INSERT INTO rrInterval(deviceId,ts,rrMs,seq,srcChannel) VALUES ('legacy-dev',1736000001,820,0,5)")
        val hr = repo.hrTimed("legacy-dev", 1736000000L, 1736000010L, limit = 100)
        assertEquals(1, hr.size)
        assertEquals(HrTimedRow(1736000001L, 58, "unknown-legacy", null, alt = false), hr[0])

        val rr = repo.rrTimed("legacy-dev", 1736000000L, 1736000010L, limit = 100)
        assertEquals(1, rr.size)
        assertEquals(RrTimedRow(1736000001L, 820, "unknown-legacy", null), rr[0])
    }

    @Test
    fun timedHrReadReturnsPrimaryThenAlternateInBothArrivalOrders() = runBlocking {
        val tsSameBpm = 1736300000L
        val tsDiffBpm = 1736300001L
        val tsPpgOnly = 1736300002L
        val rx0 = tsSameBpm * 1000L + 111L
        val rx1 = tsDiffBpm * 1000L + 222L

        val liveBatch = StreamBatch(
            hr = listOf(
                HrRow(tsSameBpm, 72, recvMs = rx0),
                HrRow(tsDiffBpm, 70, recvMs = rx1),
            ),
        )
        val histBatch = StreamBatch(
            hr = listOf(
                // Same BPM (72) with different source must coexist in hrSampleAlt!
                HrRow(tsSameBpm, 72),
                HrRow(tsDiffBpm, 74),
            ),
        )

        // Arrival order 1: live first, history second.
        repo.insert(liveBatch, "order-live-first", com.noop.data.WriteClock.PHONE_RECEIPT)
        repo.insert(histBatch, "order-live-first", com.noop.data.WriteClock.STRAP_CLOCK_RAW)
        // Seed ppgHrSample on both an existing second and a PPG-only second — must be excluded!
        sql("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-live-first', $tsSameBpm, 88.0, 0.9)")
        sql("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-live-first', $tsPpgOnly, 91.0, 0.9)")

        val rowsLiveFirst = repo.hrTimed("order-live-first", tsSameBpm, tsPpgOnly + 1L, limit = 100)
        assertEquals(
            listOf(
                HrTimedRow(tsSameBpm, 72, "phone-receipt", rx0, alt = false),
                HrTimedRow(tsSameBpm, 72, "strap-clock-raw", null, alt = true),
                HrTimedRow(tsDiffBpm, 70, "phone-receipt", rx1, alt = false),
                HrTimedRow(tsDiffBpm, 74, "strap-clock-raw", null, alt = true),
            ),
            rowsLiveFirst,
        )

        // Arrival order 2: history first, live second.
        repo.insert(histBatch, "order-hist-first", com.noop.data.WriteClock.STRAP_CLOCK_RAW)
        repo.insert(liveBatch, "order-hist-first", com.noop.data.WriteClock.PHONE_RECEIPT)
        sql("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-hist-first', $tsPpgOnly, 91.0, 0.9)")

        val rowsHistFirst = repo.hrTimed("order-hist-first", tsSameBpm, tsPpgOnly + 1L, limit = 100)
        assertEquals(
            listOf(
                HrTimedRow(tsSameBpm, 72, "strap-clock-raw", null, alt = false),
                HrTimedRow(tsSameBpm, 72, "phone-receipt", rx0, alt = true),
                HrTimedRow(tsDiffBpm, 74, "strap-clock-raw", null, alt = false),
                HrTimedRow(tsDiffBpm, 70, "phone-receipt", rx1, alt = true),
            ),
            rowsHistFirst,
        )
    }

    @Test
    fun storeToCsvCarriesStoredProvenanceEndToEnd() = runBlocking {
        val toS = 1_736_486_400L
        val fromS = toS - AcquisitionExport.WINDOW_SECONDS
        val dev = "e2e-strap"

        val rxLive = (fromS + 10L) * 1_000L + 333L
        // Seed rows across window: before fromS (excluded), inside window across sources + alt, and at toS (excluded half-open).
        repo.insert(
            StreamBatch(
                hr = listOf(HrRow(fromS - 1L, 55), HrRow(fromS, 60), HrRow(toS, 99)),
                rr = listOf(
                    RrRow(fromS - 1L, 910, RrSourceChannel.WHOOP5_HISTORICAL),
                    RrRow(fromS, 1024, RrSourceChannel.WHOOP5_HISTORICAL),
                    RrRow(toS, 930, RrSourceChannel.WHOOP5_HISTORICAL),
                ),
            ),
            deviceId = dev,
            clock = com.noop.data.WriteClock.STRAP_CLOCK_RAW,
        )
        repo.insert(
            StreamBatch(
                hr = listOf(HrRow(fromS + 10L, 64, recvMs = rxLive)),
                rr = listOf(
                    RrRow(fromS + 10L, 840, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxLive),
                    RrRow(fromS + 10L, 810, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxLive),
                ),
            ),
            deviceId = dev,
            clock = com.noop.data.WriteClock.PHONE_RECEIPT,
        )
        // Coexisting alternate HR at fromS + 10s (clockAdjusted -> strap-clock-corrected).
        repo.insert(
            StreamBatch(hr = listOf(HrRow(fromS + 10L, 66, clockAdjusted = true))),
            deviceId = dev,
            clock = com.noop.data.WriteClock.STRAP_CLOCK_RAW,
        )
        repo.insert(
            StreamBatch(hr = listOf(HrRow(fromS, 120)), rr = listOf(RrRow(fromS, 720))),
            deviceId = "AA:BB:CC:DD:EE:FF",
            clock = com.noop.data.WriteClock.IMPORTED,
        )
        // Excluded R-R rows: srcChannel = 2 (SPO2_IBI duplicate) and tsSuspect = 1.
        sql(
            "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, ts_source, recv_ms) " +
                "VALUES ('$dev', ${fromS + 20L}, 777, 0, 0, 0, 2, NULL, 'strap-clock-raw', NULL)",
        )
        sql(
            "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, ts_source, recv_ms) " +
                "VALUES ('$dev', ${fromS + 20L}, 500, 0, 0, 1, 5, 1, 'strap-clock-raw', NULL)",
        )

        val supplier = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
                repo.hrTimed(dev, from, to, limit)

            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> =
                repo.rrTimed(dev, from, to, limit)
        }
        val sw = StringWriter()
        val stats = AcquisitionExport.writeCsv(sw, supplier, toS)
        assertEquals(2, stats.hr)
        assertEquals(1, stats.hrAlt)
        assertEquals(3, stats.rr)

        val lines = sw.toString().split('\n').filter { it.isNotEmpty() }
        assertEquals(AcquisitionExport.CSV_HEADER, lines[0])
        assertEquals(7, lines.size)
        val rows = lines.drop(1).map { it.split(',') }
        assertTrue(rows.all { it.size == 7 })

        val liveS = (fromS + 10L).toString()
        assertEquals(
            listOf(
                listOf(fromS.toString(), "hr", "60", "", "strap-clock-raw", ""),
                listOf(fromS.toString(), "rr", "", "1024", "strap-clock-raw", ""),
                listOf(liveS, "hr", "64", "", "phone-receipt", rxLive.toString()),
                listOf(liveS, "hr_alt", "66", "", "strap-clock-corrected", ""),
                listOf(liveS, "rr", "", "840", "phone-receipt", rxLive.toString()),
                listOf(liveS, "rr", "", "810", "phone-receipt", rxLive.toString()),
            ),
            rows.map { listOf(it[0]) + it.drop(2) },
        )
    }

}
