package com.noop.ui

import com.noop.domain.DatasetKey

import com.noop.data.BackupSync
import com.noop.data.BackupSyncPrefs
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Looper
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Volume
import com.noop.ProcessWriterAdmission
import com.noop.NoopApplication
import com.noop.StartupScoringReconcileBarrier
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.twin.TwinStateId
import com.noop.ble.NotifyDayStateCache
import com.noop.core.CoreBackup
import com.noop.core.CoreDailyRows
import com.noop.core.CoreRead
import com.noop.core.DoseArchive
import com.noop.widget.WidgetSnapshot
import com.noop.widget.WidgetSnapshotStore
import com.noop.data.AppleDaily
import com.noop.data.StoreWhoopDao
import com.noop.data.DailyMetric
import com.noop.data.DataBackup
import com.noop.data.DeviceRow
import com.noop.data.MetricSeriesRow
import com.noop.data.RrTimedRow
import com.noop.data.SleepSession
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.ingest.AppleHealthImporter
import com.noop.ingest.FoodHealthConnect
import com.noop.ingest.HealthConnectImporter
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.ui.today.CircadianEvent
import com.noop.ui.today.CircadianSleepStage
import com.noop.ui.today.GooseCalibrationStage
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.today.GooseMetricKind
import com.noop.ui.today.GooseMetricSourceKind
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.HrvMethod
import com.noop.ui.today.buildCircadian36hWindow
import com.noop.ui.today.mergeCoreDayWithMergedMetrics
import com.noop.ui.today.readRrTimedPaginated
import com.noop.ui.today.resolveComparisonRecoveryForDate
import com.noop.ui.today.resolveTodayHeroFromInputs
import com.noop.ui.today.resolveTodayHeroRecoveryState
import com.noop.ui.twin.TwinStateReadout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Mandatory V-Model contract & negative-control test suite for Goal `R1-05` (`r1-05-android-truth`):
 * 1. Startup orphan reconciliation IO barrier (off-main, ordered before ingest/maintenance).
 * 2. Bounded 30d Day-0 Health Connect sync (every query window <= 30d, byte-identical tokens/hcLastSync,
 *    no 10-year syncHeight, non-throwing failure never advances hcLastSync).
 * 3. Fault-injected `.noopbak` two-store restore failing AFTER core swap rolls BOTH core + journal back to all-old,
 *    handles journal-free backups, bumps durable store + admission generation on commit, and guards BackupSync.restoreFrom.
 * 4. Zero-write GooseSampleSandbox across simulated log/undo/theme/resume/exit with post-exit live write recovery.
 * 5. Typed HrvValue RMSSD vs SDNN isolation + GooseCalibrationStage suppression across Today, Trends, and
 *    WhoopConnectionService Glance widget publication + off-main hasAnyLocalData presence states.
 * 6. True 36h circadian query `[T - 86,400, T + 43,200)` with straddling night + 7,200-row paginated R-R read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseAndroidDataTruthTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NoopPrefs.of(app).edit().clear().commit()
        NoopPrefs.resetFailedScoredCommitFallbackForTest()
        DoseArchive.clearRecoveryQuarantineForTest()
        DoseArchive.clearRollbackSnapshot(app)
        DoseArchive.pending(app).deleteRecursively()
        DoseArchive.takenBackWasRead(app)
        DoseArchive.coreFile(app).delete()
        DoseArchive.journalFile(app).delete()
        HealthConnectSyncCoordinator.resetForTest()
        WidgetSnapshotStore.resetPlacementCacheForTest()
        app.getSharedPreferences("noop_widget", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        DoseArchive.clearRecoveryQuarantineForTest()
        DoseArchive.clearRollbackSnapshot(app)
        DoseArchive.pending(app).deleteRecursively()
        DoseArchive.takenBackWasRead(app)
        DoseArchive.coreFile(app).delete()
        DoseArchive.journalFile(app).delete()
        HealthConnectSyncCoordinator.resetForTest()
        WidgetSnapshotStore.resetPlacementCacheForTest()
    }

    // ---------------------------------------------------------------------------------------------
    // 0. Startup orphan scoring-debt reconciliation runs strictly on IO behind ordering barrier
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `startup orphan reconciliation runs off-main on IO scope and completes before ingest or maintenance`() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val barrier = StartupScoringReconcileBarrier()
            val admission = ProcessWriterAdmission(startupBarrier = barrier::await)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val reconcileEntered = CompletableDeferred<Unit>()
            val releaseReconcile = CompletableDeferred<Unit>()
            val ranOnMain = AtomicBoolean(true)

            // Seed an orphaned in-flight scoring intent left behind by a crash mid-sink.
            NoopPrefs.markSensorIntentInFlightSync(app, "crash_mid_sink", "whoop-orphan")
            assertEquals(0L, NoopPrefs.lastDirtySensorGeneration(app, "whoop-orphan"))

            barrier.launchOnce(
                scope = ioScope,
                reconcile = {
                    ranOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    events += "reconcile_start"
                    reconcileEntered.complete(Unit)
                    runBlocking { releaseReconcile.await() }
                    NoopPrefs.reconcileInFlightScoringIntentsSync(app)
                    events += "reconcile_done"
                },
                onReconciled = {
                    events += "maintenance_start"
                },
            )

            reconcileEntered.await()
            assertTrue("Barrier must report pending while IO reconciliation is running", barrier.isPending)

            // Queue writer-admitted ingest while reconciliation is still running: it MUST wait!
            val ingestJob = async(Dispatchers.Default) {
                admission.admit(ProcessWriterAdmission.Kind.DAY0_HC_IMPORT) {
                    events += "ingest_run"
                }
            }
            // Give ingest coroutine a chance to suspend at the barrier.
            kotlinx.coroutines.delay(50L)
            assertEquals(listOf("reconcile_start"), events.toList())

            releaseReconcile.complete(Unit)
            barrier.await()
            ingestJob.await()

            assertFalse("Reconciliation MUST NOT run on Android Main thread", ranOnMain.get())
            assertFalse("Barrier must clear after completion", barrier.isPending)
            assertEquals(1L, NoopPrefs.lastDirtySensorGeneration(app, "whoop-orphan"))
            assertTrue(events.indexOf("reconcile_done") < events.indexOf("ingest_run"))
            assertTrue(events.indexOf("reconcile_done") < events.indexOf("maintenance_start"))
        } finally {
            ioScope.cancel()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Bounded 30d Day-0 HC sync: <= 30d query windows, byte-identical tokens/hcLastSync, no 10y syncHeight
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `NC-1 bounded 30d Day-0 HC sync logs every query window under 30d, preserves tokens and hcLastSync, and fails cleanly`() = runBlocking {
        // Seed existing full-history bookkeeping to verify Day-0 leaves every byte untouched.
        val seededLastSync = 1_760_000_000_000L
        val seededToken = "seeded-changes-token-v1"
        val seededScope = "seeded-scope-key"
        NoopPrefs.setHcLastSync(app, seededLastSync)
        NoopPrefs.setHcChangesToken(app, seededToken)
        NoopPrefs.setHcChangesTokenScope(app, seededScope)

        val zone = ZoneId.of("America/New_York")
        // Pick a date right after US spring-forward DST to verify DST-safe local window math.
        val pinnedNow = ZonedDateTime.of(2026, 3, 20, 14, 30, 0, 0, zone).toInstant()
        val (expectedStart, expectedEnd) = HealthConnectImporter.day0WindowBounds(pinnedNow, zone)
        assertEquals(LocalDate.of(2026, 2, 19), expectedStart.atZone(zone).toLocalDate())
        assertEquals(pinnedNow, expectedEnd)

        // Verify Day-0 permission request NEVER includes HISTORY_PERMISSION.
        val requestedPerms = HealthConnectImporter.day0RequestPermissions(
            context = app,
            types = setOf(HealthConnectImporter.ImportType.HRV, HealthConnectImporter.ImportType.WORKOUTS),
            declaredProvider = { _, perms -> perms },
        )
        assertFalse("Day-0 request MUST NEVER include HISTORY_PERMISSION", HealthConnectImporter.HISTORY_PERMISSION in requestedPerms)

        val insideDay = ZonedDateTime.of(2026, 3, 18, 8, 0, 0, 0, zone).toInstant()
        val outsideDay = ZonedDateTime.of(2026, 1, 10, 8, 0, 0, 0, zone).toInstant()
        val workoutStart = ZonedDateTime.of(2026, 2, 19, 0, 1, 0, 0, zone).toInstant() // 1 min after windowStart so -300s buffer MUST clamp!
        val workoutEnd = workoutStart.plusSeconds(1_800L)
        val externalOrigin = DataOrigin("com.other.healthapp")

        val hrvPage1 = listOf(
            HeartRateVariabilityRmssdRecord(
                time = insideDay,
                zoneOffset = zone.rules.getOffset(insideDay),
                heartRateVariabilityMillis = 54.0,
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
            // Out-of-window record that Day-0 MUST reject even if provider returned it!
            HeartRateVariabilityRmssdRecord(
                time = outsideDay,
                zoneOffset = zone.rules.getOffset(outsideDay),
                heartRateVariabilityMillis = 99.0,
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val hrvPage2 = listOf(
            HeartRateVariabilityRmssdRecord(
                time = insideDay.plusSeconds(3_600L),
                zoneOffset = zone.rules.getOffset(insideDay),
                heartRateVariabilityMillis = 58.0,
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val spo2Records = listOf(
            OxygenSaturationRecord(
                time = insideDay,
                zoneOffset = zone.rules.getOffset(insideDay),
                percentage = androidx.health.connect.client.units.Percentage(97.0),
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val workoutRecords = listOf(
            ExerciseSessionRecord(
                startTime = workoutStart,
                startZoneOffset = zone.rules.getOffset(workoutStart),
                endTime = workoutEnd,
                endZoneOffset = zone.rules.getOffset(workoutEnd),
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                title = "Morning Run",
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val distanceRecords = listOf(
            DistanceRecord(
                startTime = workoutStart,
                startZoneOffset = zone.rules.getOffset(workoutStart),
                endTime = workoutEnd,
                endZoneOffset = zone.rules.getOffset(workoutEnd),
                distance = Length.meters(5_000.0),
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val hydrationRecords = listOf(
            HydrationRecord(
                startTime = insideDay,
                startZoneOffset = zone.rules.getOffset(insideDay),
                endTime = insideDay.plusSeconds(60L),
                endZoneOffset = zone.rules.getOffset(insideDay),
                volume = Volume.milliliters(500.0),
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val nutritionRecords = listOf(
            NutritionRecord(
                startTime = insideDay,
                startZoneOffset = zone.rules.getOffset(insideDay),
                endTime = insideDay.plusSeconds(60L),
                endZoneOffset = zone.rules.getOffset(insideDay),
                energy = Energy.kilocalories(600.0),
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )
        val heightRecords = listOf(
            HeightRecord(
                time = insideDay,
                zoneOffset = zone.rules.getOffset(insideDay),
                height = Length.meters(1.80),
                metadata = Metadata(dataOrigin = externalOrigin),
            ),
        )

        var changesCalled = false
        val grantedPerms = setOf(
            HealthConnectImporter.ImportType.HRV.permission,
            HealthConnectImporter.ImportType.OXYGEN_SATURATION.permission,
            HealthConnectImporter.ImportType.WORKOUTS.permission,
            HealthConnectImporter.ImportType.DISTANCE.permission,
            HealthConnectImporter.ImportType.HYDRATION.permission,
            // Granted but NOT selected: Steps MUST NEVER be read!
            HealthConnectImporter.ImportType.STEPS.permission,
            FoodHealthConnect.READ.single(),
            HealthConnectImporter.HEIGHT_PERMISSION,
        )
        val fakeClient = fakeHealthConnectClient(
            grantedPermissions = grantedPerms,
            onChangesCalled = { changesCalled = true },
            readHandler = { req ->
                val recordType = readRequestRecordType(req)
                val pageToken = readRequestPageToken(req)
                when (recordType) {
                    HeartRateVariabilityRmssdRecord::class -> {
                        if (pageToken == null) fakeReadResponse(hrvPage1, nextToken = "page-2")
                        else fakeReadResponse(hrvPage2, nextToken = null)
                    }
                    OxygenSaturationRecord::class -> fakeReadResponse(spo2Records, null)
                    ExerciseSessionRecord::class -> fakeReadResponse(workoutRecords, null)
                    DistanceRecord::class -> fakeReadResponse(distanceRecords, null)
                    HydrationRecord::class -> fakeReadResponse(hydrationRecords, null)
                    NutritionRecord::class -> fakeReadResponse(nutritionRecords, null)
                    HeightRecord::class -> fakeReadResponse(heightRecords, null)
                    StepsRecord::class -> throw AssertionError("Unselected granted StepsRecord MUST NOT be queried")
                    else -> fakeReadResponse(emptyList(), null)
                }
            },
        )

        val recordingDao = RecordingHealthConnectDao()
        val repo = WhoopRepository(recordingDao)
        val admission = ProcessWriterAdmission()

        val outcome = HealthConnectImporter.importBoundedDay0(
            context = app,
            repo = repo,
            selectedTypes = setOf(
                HealthConnectImporter.ImportType.HRV,
                HealthConnectImporter.ImportType.OXYGEN_SATURATION,
                HealthConnectImporter.ImportType.WORKOUTS,
                HealthConnectImporter.ImportType.DISTANCE,
                HealthConnectImporter.ImportType.HYDRATION,
            ),
            includeNutrition = true,
            includeHeight = true,
            now = pinnedNow,
            zone = zone,
            writerAdmission = admission,
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            clientProvider = { fakeClient },
            declaredPermissionsProvider = { _, perms -> perms },
        )

        assertEquals(HealthConnectImporter.SyncStatus.COMPLETE, outcome.status)
        assertTrue(outcome.succeeded)
        assertFalse("Day-0 MUST NEVER call getChanges/getChangesToken", changesCalled)

        // Every single query window (including page 2, workout distance buffer, hydration, nutrition, height) MUST be <= 30d!
        assertTrue("Expected multi-type + page-2 query log entries", outcome.queryLog.size >= 8)
        assertTrue("Page 2 of HRV must be logged", outcome.queryLog.any { it.recordType == "HeartRateVariabilityRmssdRecord" && it.pageToken == "page-2" })
        assertTrue("Nutrition must be logged", outcome.queryLog.any { it.recordType == "NutritionRecord" })
        assertTrue("Height must be logged inside 30d window", outcome.queryLog.any { it.recordType == "HeightRecord" })
        assertFalse("Unselected Steps MUST NOT appear in queryLog", outcome.queryLog.any { it.recordType == "StepsRecord" })
        for (q in outcome.queryLog) {
            assertFalse("Query ${q.recordType} start ${q.start} < expectedStart $expectedStart", q.start.isBefore(expectedStart))
            assertFalse("Query ${q.recordType} end ${q.end} > expectedEnd $expectedEnd", q.end.isAfter(expectedEnd))
            assertTrue(
                "Query ${q.recordType} span must be <= 30d (was ${Duration.between(q.start, q.end)})",
                Duration.between(q.start, q.end) <= Duration.ofDays(30),
            )
        }

        // Full-history bookkeeping MUST remain byte-identical!
        assertEquals(seededLastSync, NoopPrefs.hcLastSync(app))
        assertEquals(seededToken, NoopPrefs.hcChangesToken(app))
        assertEquals(seededScope, NoopPrefs.hcChangesTokenScope(app))

        // Explicit source ID preserved: HC rows written under "health-connect", NEVER "my-whoop", and out-of-window day rejected!
        val byDay = recordingDao.committedDailyMetrics.associateBy { it.day }
        assertEquals("Only in-window workout day (2026-02-19) and vitals day (2026-03-18) may be committed", setOf("2026-02-19", "2026-03-18"), byDay.keys)
        assertFalse("Out-of-window day 2026-01-10 MUST be rejected", "2026-01-10" in byDay)
        assertTrue("Every HC daily row MUST preserve HC_DEVICE (never my-whoop)", recordingDao.committedDailyMetrics.all { it.deviceId == HealthConnectImporter.HC_DEVICE })
        val saved = byDay.getValue("2026-03-18")
        assertEquals(HealthConnectImporter.HC_DEVICE, saved.deviceId)
        assertEquals(56.0, saved.avgHrv!!, 1e-6)
        assertNull("HC RMSSD must leave avgSdnn null", saved.avgSdnn)
        assertEquals(97.0, saved.spo2Pct!!, 1e-6)
        assertEquals(1, byDay.getValue("2026-02-19").exerciseCount)

        // Negative control: non-throwing permission read failure returns SyncStatus.FAILED with 0 reads/writes.
        val failingClient = fakeHealthConnectClient(
            grantedPermissions = emptySet(),
            throwOnPermissions = IllegalStateException("HC IPC unavailable"),
            onChangesCalled = {},
            readHandler = { throw AssertionError("Must not read when permissions call failed") },
        )
        val failOutcome = HealthConnectImporter.importBoundedDay0(
            context = app,
            repo = repo,
            selectedTypes = setOf(HealthConnectImporter.ImportType.HRV),
            now = pinnedNow,
            zone = zone,
            writerAdmission = admission,
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            clientProvider = { failingClient },
            declaredPermissionsProvider = { _, perms -> perms },
        )
        assertEquals(HealthConnectImporter.SyncStatus.FAILED, failOutcome.status)
        assertFalse(failOutcome.succeeded)
        assertTrue(failOutcome.queryLog.isEmpty())
        assertEquals(seededLastSync, NoopPrefs.hcLastSync(app))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Atomic two-store `.noopbak` restore & rollback on fault AFTER core swap
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `NC-2 fault-injected restore failing AFTER core swap rolls BOTH core and journal back to all-old`() = runBlocking {
        val coreFile = File(app.filesDir, "core/noop-core.sqlite").apply { parentFile!!.mkdirs() }
        fun writeCoreFood(file: File, grams: Int) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS foodLogEntry(id TEXT PRIMARY KEY, grams INTEGER)")
                db.execSQL("DELETE FROM foodLogEntry")
                db.execSQL("INSERT INTO foodLogEntry VALUES ('meal-1', ?)", arrayOf(grams))
            }
        }
        fun readCoreFoodGrams(file: File): Int =
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT grams FROM foodLogEntry WHERE id = 'meal-1'", null).use { c ->
                    assertTrue(c.moveToFirst())
                    c.getInt(0)
                }
            }

        // 1. Seed NEW archive pair (food=999g + dose="Archive Espresso") and package into a valid .noopbak ZIP.
        val archiveCoreFile = tmp.newFile("archive-core.sqlite")
        writeCoreFood(archiveCoreFile, 999)
        writeCoreFood(coreFile, 999)
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        val archiveDose = DoseEvent("dose-1", "caffeine", "Archive Espresso", 95.0, 70_000L, 5.0)
            .copy(sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED, externalRefId = "food:meal-1:caffeine")
        store.logDose(archiveDose)
        val exportExtras = tmp.newFolder("export-extras")
        val archiveJournalDigest = checkNotNull(CoreBackup.stageExportSidecars(app, exportExtras))
        val archiveZip = tmp.newFile("valid-pair.noopbak")
        ZipOutputStream(archiveZip.outputStream()).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
            add(DoseArchive.CORE, archiveCoreFile.readBytes())
            add("settings.json", """{"${CoreBackup.JOURNAL_DIGEST}":"$archiveJournalDigest"}""".toByteArray())
            exportExtras.listFiles()!!.forEach { add(it.name, it.readBytes()) }
        }

        // 2. Now mutate live device to ALL-OLD state: food=240g + dose="Original Matcha".
        writeCoreFood(coreFile, 240)
        store.updateDose(archiveDose.copy(compoundName = "Original Matcha"))
        assertEquals(240, readCoreFoodGrams(coreFile))
        assertEquals("Original Matcha", store.getDoseById("dose-1")?.compoundName)

        val preStoreGen = NoopPrefs.scoringStoreGeneration(app)
        val admission = ProcessWriterAdmission()
        val preAdmissionGen = admission.currentGeneration()

        // 3. Fault-inject finalize throwing AFTER replaceCore has ALREADY swapped live core to 999g!
        var coreSwappedToNewDuringRestore = false
        val failedRestore = archiveZip.inputStream().use { input ->
            CoreBackup.restore(
                context = app,
                input = input,
                allowOversize = false,
                writerAdmission = admission,
                finalize = { _, _, _ ->
                    // Prove core WAS actually replaced with new 999g right before journal finalize throws!
                    coreSwappedToNewDuringRestore = readCoreFoodGrams(coreFile) == 999
                    throw IllegalStateException("Injected disk-full failure during journal swap")
                },
                replaceCore = { _, _, _ ->
                    archiveCoreFile.copyTo(coreFile, overwrite = true)
                    "imported"
                },
            )
        }

        assertTrue("Core swap must have occurred before injected finalize fault", coreSwappedToNewDuringRestore)
        assertTrue("Fault-injected restore MUST return Failed, got $failedRestore", failedRestore is CoreBackup.Result.Failed)
        // CRITICAL ROUND 3 INVARIANT: BOTH stores MUST be rolled back to ALL-OLD (zero mixed 999g + Original Matcha!).
        assertEquals("Core food MUST be rolled back to old 240g (zero mixed store!)", 240, readCoreFoodGrams(coreFile))
        assertEquals("Dose journal MUST remain old Original Matcha", "Original Matcha", BiohackStoreProvider.openOrShut(app).getDoseById("dose-1")?.compoundName)
        assertEquals("Durable store generation MUST NOT bump on rolled-back restore", preStoreGen, NoopPrefs.scoringStoreGeneration(app))
        assertFalse("Rollback snapshot must be cleaned once rollback finishes", DoseArchive.hasArmedRollback(app))

        // 4. Positive control: valid restore without injected fault commits BOTH all-new AND bumps durable store + admission generations!
        val successRestore = archiveZip.inputStream().use { input ->
            CoreBackup.restore(
                context = app,
                input = input,
                allowOversize = false,
                writerAdmission = admission,
                replaceCore = { _, _, _ ->
                    archiveCoreFile.copyTo(coreFile, overwrite = true)
                    "imported"
                },
            )
        }
        assertEquals(CoreBackup.Result.Imported, successRestore)
        assertEquals(999, readCoreFoodGrams(coreFile))
        assertEquals("Archive Espresso", BiohackStoreProvider.openOrShut(app).getDoseById("dose-1")?.compoundName)
        assertEquals("Committed restore MUST bump durable NoopPrefs store generation", preStoreGen + 1L, NoopPrefs.scoringStoreGeneration(app))
        assertTrue("ProcessWriterAdmission generation MUST advance on restore", admission.currentGeneration() > preAdmissionGen)

        // 5. Guarded BackupSync.restoreFrom entry: blocks in Sample mode and delegates cleanly in live mode!
        admission.enterSampleMode()
        var importerCalled = false
        val blockedInSample = BackupSync.restoreFrom(
            context = app,
            uri = Uri.parse("content://example/backup.noopbak"),
            writerAdmission = admission,
            importer = { _, _, _ -> importerCalled = true; DataBackup.ImportResult.NeedsRestart() },
        )
        assertTrue("BackupSync.restoreFrom MUST reject in Sample mode", blockedInSample is DataBackup.ImportResult.Failed)
        assertFalse("Importer MUST NOT be called in Sample mode", importerCalled)

        admission.exitSampleMode()
        val liveRestore = BackupSync.restoreFrom(
            context = app,
            uri = Uri.parse("content://example/backup.noopbak"),
            writerAdmission = admission,
            importer = { _, _, _ -> importerCalled = true; DataBackup.ImportResult.NeedsRestart() },
        )
        assertTrue("BackupSync.restoreFrom MUST delegate in live mode", liveRestore is DataBackup.ImportResult.NeedsRestart)
        assertTrue(importerCalled)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Zero-write GooseSampleSandbox: 0 Room/SQLite/core/prefs writes and clean post-exit recovery
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `NC-3 Sample Sandbox leaves zero Room, SQLite, core, or prefs write attempts and restores live mutations on exit`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val sandbox = GooseSampleSandbox(admission)
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        val seededDose = DoseEvent("live-dose-1", "caffeine", "Live Coffee", 80.0, 50_000L, 5.0)
        store.logDose(seededDose)
        NoopPrefs.setHcLastSync(app, 123_456L)

        val preDoseIds = store.listAllDoses().map { it.id }
        val prePrefsSnapshot = NoopPrefs.of(app).all.toMap()
        val preGen = admission.currentGeneration()

        // Pause an in-flight live writer before commit to prove enterSampleMode() drains it cleanly.
        val liveEntered = CompletableDeferred<Unit>()
        val releaseLive = CompletableDeferred<Unit>()
        val liveJob = async(Dispatchers.Default) {
            admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration = preGen) {
                liveEntered.complete(Unit)
                releaseLive.await()
                "drained_before_sample"
            }
        }
        liveEntered.await()
        val enterJob = async(Dispatchers.Default) { sandbox.enter(LocalDate.of(2026, 12, 15)) }
        releaseLive.complete(Unit)
        assertTrue(liveJob.await() is ProcessWriterAdmission.AdmissionResult.Executed)
        val sampleGen = enterJob.await()

        assertTrue(sandbox.isActive)
        assertTrue(admission.isSampleMode)
        assertTrue(sampleGen > preGen)

        // Track attempted persistence writes while in Sample mode.
        val writeAttempts = AtomicInteger(0)

        // Simulate log, undo, theme toggle, lifecycle resume inside Sample.
        val logged = sandbox.logDose("caffeine", "Sample Espresso", 100.0, 60_000L)
        assertNotNull(logged)
        assertEquals(1, sandbox.state.value.loggedDoses.size)
        assertNotNull(sandbox.undoLastDose())
        assertTrue(sandbox.state.value.loggedDoses.isEmpty())
        assertTrue(sandbox.setThemeVariant("high_contrast_sample"))
        assertEquals("high_contrast_sample", sandbox.state.value.themeVariant)
        assertTrue(sandbox.onLifecycleResume())
        assertEquals(1, sandbox.state.value.resumeCount)

        // Attempted live writes, stale pre-Sample callbacks, and HC/Backup operations MUST all be rejected with 0 attempts!
        val blockedLive = sandbox.admitLiveWrite(ProcessWriterAdmission.Kind.LIVE_MUTATION) {
            writeAttempts.incrementAndGet()
        }
        assertTrue(blockedLive is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode)
        val blockedStale = sandbox.admitLiveWrite(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration = preGen) {
            writeAttempts.incrementAndGet()
        }
        assertTrue(blockedStale is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode)
        assertFalse(sandbox.isLiveEffectPermitted())
        assertFalse(sandbox.isLiveEffectPermitted(preGen))

        // Exit Sample (twice to prove idempotency).
        val postExitGen = sandbox.exit()
        assertEquals(postExitGen, sandbox.exit())
        assertFalse(sandbox.isActive)
        assertFalse(admission.isSampleMode)
        assertTrue(postExitGen > sampleGen)

        // Stale callback carrying pre-Sample OR Sample generation MUST STILL be rejected after exit!
        val postExitStalePre = sandbox.admitLiveWrite(expectedGeneration = preGen) { writeAttempts.incrementAndGet() }
        val postExitStaleSample = sandbox.admitLiveWrite(expectedGeneration = sampleGen) { writeAttempts.incrementAndGet() }
        assertTrue(postExitStalePre is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertTrue(postExitStaleSample is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)

        assertEquals("Sample mode MUST perform 0 persistence write attempts", 0, writeAttempts.get())
        assertEquals("Biohack store rows MUST be byte-identical after Sample", preDoseIds, store.listAllDoses().map { it.id })
        assertEquals("NoopPrefs MUST be byte-identical after Sample", prePrefsSnapshot, NoopPrefs.of(app).all)

        // Real live write AFTER exit MUST succeed once!
        val restoredLive = sandbox.admitLiveWrite(expectedGeneration = postExitGen) {
            writeAttempts.incrementAndGet()
            "live_ok"
        }
        assertTrue(restoredLive is ProcessWriterAdmission.AdmissionResult.Executed)
        assertEquals(1, writeAttempts.get())
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Typed HrvValue RMSSD vs SDNN isolation + Calibration suppression across Today, Trends & Widget
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `NC-4 Apple SDNN never contaminates RMSSD baseline and under-4 nights suppresses Recovery across Today and Widget`() = runBlocking {
        // 4A. Apple Health SDNN row keeps avgHrv (RMSSD) null and stores SDNN separately.
        val day = "2026-12-10"
        val appleRow = DailyMetric(deviceId = "apple-health", day = day, avgSdnn = 88.0)
        assertNull("Apple Health SDNN MUST NEVER populate avgHrv (RMSSD)", appleRow.avgHrv)
        assertEquals(88.0, appleRow.avgSdnn!!, 1e-9)

        // 4B. Multi-source merge (M1 #3): strap RMSSD 42 + strap SDNN 21 + Apple SDNN 88 + HC RMSSD 36 + HC SpO2 97%
        val strapRow = DailyMetric(deviceId = "whoop-strap-1-noop", day = day, avgHrv = 42.0, avgSdnn = 21.0, totalSleepMin = 440.0, recovery = 91.0)
        val hcRow = DailyMetric(deviceId = "health-connect", day = day, avgHrv = 36.0, spo2Pct = 97.0)
        val (mergedAll, mergeResultAll) = mergeDailyMetricsWithSourcePolicy(listOf(appleRow, hcRow, strapRow))
        val headlineAll = mergeResultAll.headline(day, GooseMetricKind.HRV)!!
        assertEquals(42.0, headlineAll.value, 1e-9)
        assertEquals(HrvMethod.RMSSD, headlineAll.provenance.method)
        assertEquals(GooseMetricSourceKind.PRIMARY_STRAP, headlineAll.provenance.source)
        assertEquals("HC-only SpO2 97% must fill in on strap-covered day", 97.0, mergedAll.single().spo2Pct!!, 1e-9)
        assertEquals(42.0, mergedAll.single().avgHrv!!, 1e-9)

        // Remove strap RMSSD -> HC RMSSD 36 wins headline RMSSD; Apple SDNN 88 still isolated!
        val (_, mergeWithoutStrapRmssd) = mergeDailyMetricsWithSourcePolicy(listOf(appleRow, hcRow))
        val headlineHc = mergeWithoutStrapRmssd.headline(day, GooseMetricKind.HRV)!!
        assertEquals(36.0, headlineHc.value, 1e-9)
        assertEquals(HrvMethod.RMSSD, headlineHc.provenance.method)
        assertEquals(GooseMetricSourceKind.HEALTH_CONNECT, headlineHc.provenance.source)

        // Remove HC RMSSD too -> ONLY SDNN (88 ms) remains; RMSSD baseline pool MUST BE EMPTY!
        val (mergedSdnnOnly, mergeSdnnOnly) = mergeDailyMetricsWithSourcePolicy(listOf(appleRow))
        assertNull("SDNN-only day MUST keep avgHrv null", mergedSdnnOnly.single().avgHrv)
        assertEquals(88.0, mergedSdnnOnly.single().avgSdnn!!, 1e-9)
        assertTrue("RMSSD baseline pool MUST reject SDNN-only rows", mergeSdnnOnly.baselinePool(GooseMetricKind.HRV).mapNotNull { it.provenance.method }.isEmpty())

        // 4C. Calibration suppression across 0, 1, 3, 4, 8, 14 nights + stale (15d) + regression (4 -> 3)
        fun strapDay(iso: String, rmssd: Double = 48.0, recovery: Double? = 91.0) = DailyMetric(
            deviceId = "whoop-strap-1-noop",
            day = iso,
            totalSleepMin = 450.0,
            restingHr = 52,
            avgHrv = rmssd,
            recovery = recovery,
        )

        val fourNights = listOf(
            strapDay("2026-12-07"),
            strapDay("2026-12-08"),
            strapDay("2026-12-09"),
            strapDay("2026-12-10"),
            // Future day and Apple SDNN rows MUST NOT boost prior qualifying night count!
            strapDay("2026-12-12"),
            appleRow.copy(day = "2026-12-06"),
        )
        // Causal Night 4 check: strictly PRIOR qualifying nights (< Dec 10) = 3 (Dec 7, 8, 9) -> SEEDING!
        val calNight4 = resolveCalibrationStatus(fourNights, "2026-12-10")
        assertEquals(3, calNight4.validNights)
        assertEquals(GooseCalibrationStage.SEEDING, calNight4.stage)
        assertFalse(calNight4.canShowRecoveryPct)
        assertNull(calNight4.displayedRecoveryPct(91.0))

        // Producer 1: Trends / recentDays calibration gate suppresses Nights 1..4 (<4 prior nights)
        val gated4 = gateRecoveryByCalibration(fourNights.filter { it.day <= "2026-12-10" })
        assertTrue("Trends/recentDays MUST suppress Recovery for all Nights 1..4 (<4 prior nights)", gated4.all { it.recovery == null })

        // Producer 2: TodayUiState hero recovery state
        val key = DatasetKey("whoop-strap-1-noop", "today", "1d", "UTC", 1L)
        val rawCoreDay = CoreRead.Day(
            day = "2026-12-10", charge = 91.0, effort = 50.0, rest = 82.0,
            sleepMinutes = 450.0, deepMinutes = 90.0, remMinutes = 100.0, lightMinutes = 260.0,
            efficiency = 92.0, restingHr = 52, hrv = 48.0, respRate = 14.0, spo2 = 97.0,
            skinTempDev = 0.0, steps = 8_000, chargeBaselineNights = 3, sleepSettled = true,
        )
        val todaySnap4 = GooseTodaySnapshot(
            datasetKey = key, date = LocalDate.of(2026, 12, 10), day = rawCoreDay,
            baselines = emptyMap(), hrPoints = emptyList(), journalCount = 0,
            provenance = null, chargeProvenance = null, calibrationStatus = calNight4,
        )
        val heroState4Suppressed = resolveTodayHeroRecoveryState(todaySnap4, TemperatureUnit.CELSIUS)
        assertTrue("Today hero MUST NOT emit Scored on Night 4 (got $heroState4Suppressed)", heroState4Suppressed is RecoveryUiState.WarmingUp)

        // Producer 3: WhoopConnectionService notification + Glance widget publication
        val serviceCache = NotifyDayStateCache()
        val notify4Suppressed = serviceCache.resolve(
            days = fourNights.filter { it.day <= "2026-12-10" },
            logicalKey = "2026-12-10",
            localKey = "2026-12-10",
            illnessEnabled = false,
        )
        assertNull("WhoopConnectionService notification recovery MUST be null on Night 4", notify4Suppressed.todayRecovery)
        assertNull("WhoopConnectionService Glance widget recovery MUST be null on Night 4", notify4Suppressed.widgetRecovery)

        // Producer 4: TwinStateReadout emits calibrating (never cheerleading or recovery %)
        val readout4 = calNight4.twinReadout(isPastDay = false, liveState = TwinStateId.IDLE_PERCH)
        assertTrue(readout4.isValid)
        assertTrue(readout4.text.contains("Calibrating"))

        // Night 5 (4 prior qualifying nights Dec 7..10): permits genuine score 91.0 across ALL producers!
        val fiveNights = listOf(
            strapDay("2026-12-07"),
            strapDay("2026-12-08"),
            strapDay("2026-12-09"),
            strapDay("2026-12-10"),
            strapDay("2026-12-11"),
        )
        val calNight5 = resolveCalibrationStatus(fiveNights, "2026-12-11")
        assertEquals(4, calNight5.validNights)
        assertEquals(GooseCalibrationStage.PROVISIONAL, calNight5.stage)
        assertTrue(calNight5.canShowRecoveryPct)
        assertEquals(91.0, calNight5.displayedRecoveryPct(91.0)!!, 1e-9)
        val notify5 = serviceCache.resolve(fiveNights, "2026-12-11", "2026-12-11", false)
        assertEquals(91, notify5.widgetRecovery)
        assertEquals(91.0, notify5.todayRecovery!!, 1e-9)
        val heroState5 = resolveTodayHeroRecoveryState(todaySnap4.copy(calibrationStatus = calNight5), TemperatureUnit.CELSIUS)
        assertTrue("Night 5 permits genuine Recovery score", heroState5 is RecoveryUiState.Scored)

        // Stale (>14d, e.g., 15 days after latest prior valid night Dec 11 -> Dec 26) suppresses Recovery again!
        val calStale = resolveCalibrationStatus(fiveNights, "2026-12-26")
        assertEquals(GooseCalibrationStage.STALE, calStale.stage)
        assertFalse(calStale.canShowRecoveryPct)
        assertNull(calStale.displayedRecoveryPct(91.0))
        val notifyStale = serviceCache.resolve(fiveNights, "2026-12-26", "2026-12-26", false)
        assertNull("Stale >14d MUST suppress Glance widget Recovery %", notifyStale.widgetRecovery)
        val heroStale = resolveTodayHeroRecoveryState(todaySnap4.copy(calibrationStatus = calStale), TemperatureUnit.CELSIUS)
        assertFalse("Stale >14d MUST NOT emit Scored on Today", heroStale is RecoveryUiState.Scored)

        // 4D. Off-main hasAnyLocalData distinguishes HasData, VerifiedEmpty, and Unavailable
        val emptyPresence = probeLocalDataPresence({ false }, { false }, { false }, { false })
        assertEquals(LocalDataPresence.VerifiedEmpty, emptyPresence)
        val biohackOnly = probeLocalDataPresence({ false }, { true }, { false }, { false })
        assertTrue(biohackOnly is LocalDataPresence.HasData && biohackOnly.hasBiohackData)
        val lockedStore = probeLocalDataPresence({ false }, { throw IllegalStateException("SQLite locked") }, { false }, { false })
        assertTrue(lockedStore is LocalDataPresence.Unavailable && lockedStore.reason.contains("locked"))
    }

    // ---------------------------------------------------------------------------------------------
    // 5. True 36h circadian query `[T - 86,400, T + 43,200)` & complete 7,200-row paginated R-R read
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `NC-5 true 36h query covers 129600s with straddling night and 7200-row R-R fixture retrieves all beats without tail clip`() = runBlocking {
        // 5A. True 36h circadian query
        val anchorT = 1_770_000_000L
        val start = anchorT - 86_400L
        val end = anchorT + 43_200L

        // Straddling night started 3h BEFORE `start` and ended 4h AFTER `start`, with an unknown stage!
        val straddlingNight = CoreRead.Night(
            startTs = start - 10_800L,
            endTs = start + 14_400L,
            efficiency = 90.0,
            restingHr = 51,
            hrv = 62.0,
            edited = false,
            stages = listOf(
                CoreRead.Night.Stage("deep", start - 7_200L, start + 3_600L),
                CoreRead.Night.Stage("unclassified_stage", start + 3_600L, start + 14_400L),
            ),
        )
        // Stage-less second night inside window: MUST map to UNKNOWN, NEVER fabricated LIGHT!
        val stageLessNight = CoreRead.Night(
            startTs = anchorT - 28_800L,
            endTs = anchorT - 3_600L,
            efficiency = null,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = emptyList(),
        )
        val rawHr = listOf(
            CoreRead.HeartPoint(start - 1L, 44.0),   // sentinel: before start -> excluded
            CoreRead.HeartPoint(start, 52.0),        // sentinel: exact start (in straddling night) -> included
            CoreRead.HeartPoint(anchorT - 10_000L, 47.0), // inside second night -> lowest in-sleep HR
            CoreRead.HeartPoint(anchorT - 1_000L, 42.0),  // OUTSIDE sleep -> MUST NOT become sleep nadir!
            CoreRead.HeartPoint(anchorT, 65.0),      // sentinel: exact anchor T -> included
            CoreRead.HeartPoint(end - 1L, 70.0),     // beyond measuredCutoff -> excluded from measured HR
            CoreRead.HeartPoint(end, 72.0),          // sentinel: exact end -> excluded
        )
        val rawEvents = listOf(
            CircadianEvent("before", start - 1L, CircadianEvent.Kind.MEAL, "Old"),
            CircadianEvent("meal_mid", anchorT - 40_000L, CircadianEvent.Kind.MEAL, "Dinner"),
            CircadianEvent("dose_future", end - 1L, CircadianEvent.Kind.DOSE, "Scheduled"),
            CircadianEvent("at_end", end, CircadianEvent.Kind.DOSE, "OutOfWindow"),
        )

        val win = buildCircadian36hWindow(
            anchorEpochSec = anchorT,
            rawHrPoints = rawHr,
            rawNights = listOf(straddlingNight, stageLessNight),
            rawEvents = rawEvents,
            isHistorical = false,
        )
        assertEquals("36h span MUST be 129,600s exact (not 30h)", 129_600L, win.spanSeconds)
        assertEquals(start, win.startEpochSec)
        assertEquals(end, win.endEpochSec)
        assertEquals(2, win.nights.size)
        // Straddling night deep stage clipped cleanly to `start`!
        assertEquals(start, win.sleepSegments.first().startEpochSec)
        assertEquals(CircadianSleepStage.DEEP, win.sleepSegments.first().stage)
        // Unknown and stage-less nights MUST stay UNKNOWN (never fabricated LIGHT!).
        assertEquals(CircadianSleepStage.UNKNOWN, win.sleepSegments[1].stage)
        assertEquals(CircadianSleepStage.UNKNOWN, win.sleepSegments[2].stage)
        assertTrue(win.sleepSegments.none { it.stage == CircadianSleepStage.LIGHT })
        // Sentinels on live events: start-1 and end excluded, end-1 included.
        assertEquals(listOf("meal_mid", "dose_future"), win.events.map { it.id })

        // Negative control 5A-2: historical view MUST block next-day event leakage after anchorT!
        val histWin = buildCircadian36hWindow(
            anchorEpochSec = anchorT,
            rawHrPoints = rawHr,
            rawNights = listOf(stageLessNight),
            rawEvents = rawEvents,
            isHistorical = true,
        )
        assertEquals(listOf("meal_mid"), histWin.events.map { it.id })

        // 5B. Complete R-R pagination on Round 2's exact 7,200-row 120 bpm hour (2 identical 500ms beats/sec)
        val hourStart = 1_770_000_000L
        val hourEnd = hourStart + 3_600L
        val fixture7200 = ArrayList<RrTimedRow>(7_200)
        for (sec in 0L until 3_600L) {
            fixture7200 += RrTimedRow(ts = hourStart + sec, rrMs = 500, tsSource = "whoop5", recvMs = null)
            fixture7200 += RrTimedRow(ts = hourStart + sec, rrMs = 500, tsSource = "whoop5", recvMs = null)
        }
        assertEquals(7_200, fixture7200.size)

        // Exact 6,000-row page limit (matches WhoopStore single-page cap)
        val res6000 = readRrTimedPaginated(hourStart, hourEnd, pageLimit = 6_000) { lo, hi, limit ->
            fixture7200.filter { it.ts in lo until hi }.take(limit)
        }
        assertFalse("Full 7,200-beat hour MUST NOT be truncated", res6000.truncated)
        assertEquals("ALL 7,200 beats must be retrieved with 0 dropped and 0 duplicated", 7_200, res6000.rows.size)
        assertEquals(hourStart + 3_599L, res6000.rows.last().ts)
        assertEquals(2, res6000.pageCount)

        // Odd 5,999-row page limit slicing RIGHT THROUGH THE MIDDLE of a 2-beat second!
        val res5999 = readRrTimedPaginated(hourStart, hourEnd, pageLimit = 5_999) { lo, hi, limit ->
            fixture7200.filter { it.ts in lo until hi }.take(limit)
        }
        assertFalse(res5999.truncated)
        assertEquals("Mid-second split MUST still retrieve all 7,200 beats cleanly", 7_200, res5999.rows.size)

        // Negative controls for R-R pagination: read failure (null) AND maxTotalRows cap MUST set truncated=true!
        val failedPageRes = readRrTimedPaginated(hourStart, hourEnd, pageLimit = 6_000) { lo, _, _ ->
            if (lo == hourStart) fixture7200.take(6_000) else null
        }
        assertTrue("Failed second page MUST set truncated=true", failedPageRes.truncated)

        val cappedRes = readRrTimedPaginated(hourStart, hourEnd, pageLimit = 6_000, maxTotalRows = 6_500) { lo, hi, limit ->
            fixture7200.filter { it.ts in lo until hi }.take(limit)
        }
        assertTrue("Hitting maxTotalRows cap MUST set truncated=true", cappedRes.truncated)
        assertTrue(cappedRes.hitMaxRowsCap)
        assertEquals(6_500, cappedRes.rows.size)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Finding #20: Discrete Gate-0 scaling check (1x -> 8x <= 9.0x) with representative mix
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `F20 gateRecoveryByCalibration scales O(n log n) from 1x to 8x within Gate-0 9x ceiling`() {
        fun buildRepresentativeDays(n: Int): List<DailyMetric> {
            val base = LocalDate.of(2020, 1, 1)
            return List(n) { i ->
                val day = base.plusDays(i.toLong()).toString()
                when (i % 6) {
                    // Valid qualifying strap night (sleep + RHR + RMSSD)
                    0, 1, 2, 3 -> DailyMetric(
                        deviceId = "whoop-1-noop",
                        day = day,
                        totalSleepMin = 440.0 + (i % 45),
                        restingHr = 50 + (i % 8),
                        avgHrv = 50.0 + (i % 20),
                        recovery = 75.0 + (i % 15),
                    )
                    // Apple Health SDNN-only row (non-qualifying)
                    4 -> DailyMetric(
                        deviceId = "apple-health",
                        day = day,
                        totalSleepMin = 430.0,
                        restingHr = 54,
                        avgHrv = null,
                        avgSdnn = 82.0,
                        recovery = 80.0,
                    )
                    // Incomplete strap row missing sleep & RHR (non-qualifying)
                    else -> DailyMetric(
                        deviceId = "whoop-1-noop",
                        day = day,
                        totalSleepMin = null,
                        restingHr = null,
                        avgHrv = 61.0,
                        recovery = 78.0,
                    )
                }
            }
        }
        val small = buildRepresentativeDays(1_000)
        val large = buildRepresentativeDays(8_000) // exact 8x

        // Warmup JIT across both sizes and verify output correctness explicitly!
        repeat(6) {
            val sOut = gateRecoveryByCalibration(small)
            val lOut = gateRecoveryByCalibration(large)
            assertEquals(small.size, sOut.size)
            assertEquals(large.size, lOut.size)
            // First 4 rows (indices 0..3) have 0..3 prior qualifying nights -> ALL suppressed;
            // index 4 (5th day) has 4 prior qualifying nights (indices 0..3) -> permitted!
            assertTrue("Nights 1..4 must be suppressed", sOut.take(4).all { it.recovery == null })
            assertNotNull("Day 5 with 4 prior qualifying nights must keep recovery", sOut[4].recovery)
            assertTrue("Nights 1..4 on large input must be suppressed", lOut.take(4).all { it.recovery == null })
            assertNotNull("Day 5 on large input must keep recovery", lOut[4].recovery)
        }

        // Best-of-25 batches sized so each timed window is >= 20 ms (`r0-turn2` §4.5), keeping 9.0x near-linear ceiling.
        val trials = 25
        val minWindowNs = 20_000_000L
        var smallReps = 1
        run {
            val t0 = System.nanoTime()
            val out = gateRecoveryByCalibration(small)
            val elapsed = (System.nanoTime() - t0).coerceAtLeast(1L)
            assertEquals(small.size, out.size)
            smallReps = (minWindowNs.toDouble() / elapsed).toInt().coerceIn(1, 500)
        }
        var largeReps = 1
        run {
            val t0 = System.nanoTime()
            val out = gateRecoveryByCalibration(large)
            val elapsed = (System.nanoTime() - t0).coerceAtLeast(1L)
            assertEquals(large.size, out.size)
            largeReps = (minWindowNs.toDouble() / elapsed).toInt().coerceIn(1, 200)
        }
        val smallTimes = DoubleArray(trials)
        val largeTimes = DoubleArray(trials)
        var sink = 0
        for (t in 0 until trials) {
            if (t % 2 == 0) {
                val t0 = System.nanoTime()
                repeat(smallReps) { sink += gateRecoveryByCalibration(small).count { it.recovery != null } }
                smallTimes[t] = (System.nanoTime() - t0).coerceAtLeast(1L).toDouble() / smallReps

                val t1 = System.nanoTime()
                repeat(largeReps) { sink += gateRecoveryByCalibration(large).count { it.recovery != null } }
                largeTimes[t] = (System.nanoTime() - t1).coerceAtLeast(1L).toDouble() / largeReps
            } else {
                val t1 = System.nanoTime()
                repeat(largeReps) { sink += gateRecoveryByCalibration(large).count { it.recovery != null } }
                largeTimes[t] = (System.nanoTime() - t1).coerceAtLeast(1L).toDouble() / largeReps

                val t0 = System.nanoTime()
                repeat(smallReps) { sink += gateRecoveryByCalibration(small).count { it.recovery != null } }
                smallTimes[t] = (System.nanoTime() - t0).coerceAtLeast(1L).toDouble() / smallReps
            }
        }
        assertTrue("Consumed checksum must be positive", sink > 0)
        assertEquals("Counted output work must scale exactly 8x", 8 * small.size, large.size)
        smallTimes.sort()
        largeTimes.sort()
        val bestSmall = smallTimes.first()
        val bestLarge = largeTimes.first()
        val ratio = bestLarge / bestSmall
        assertTrue(
            "Expected Gate-0 <= 9.0x best-of-25 wall-clock ratio for 8x input (near-linear), got ${"%.2f".format(ratio)}x",
            ratio <= 9.0,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7. Repair Round 1 Regressions: Findings #1, #2, #5, #8, #9, #10, #13
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `F1 replaceCore throw after core swap rolls BOTH core and journal back to all-old and failed rollback latches quarantine`() = runBlocking {
        fun writeCoreDb(file: File, foodVal: Int) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS food_entries (id INTEGER PRIMARY KEY, calories INTEGER)")
                db.execSQL("DELETE FROM food_entries")
                db.execSQL("INSERT INTO food_entries (id, calories) VALUES (1, $foodVal)")
            }
        }
        fun readCoreFood(file: File): Int = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT calories FROM food_entries WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
        }

        val liveCore = DoseArchive.coreFile(app).apply { parentFile?.mkdirs() }
        val stagedCore = File(tmp.root, "f1_staged_core.sqlite")
        val liveJournal = DoseArchive.journalFile(app).apply { parentFile?.mkdirs() }
        val stagedJournal = File(tmp.root, "f1_staged_journal.sqlite")
        writeCoreDb(liveCore, 999)
        writeCoreDb(stagedCore, 999)

        // Seed NEW archive pair (food=999 + "New Espresso") and stage journal into a valid .noopbak ZIP!
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        val newDose = DoseEvent("f1-dose-1", "caffeine", "New Espresso", 150.0, 1_770_010_000L, 5.0)
        store.logDose(newDose)
        val stagedExtras = File(tmp.root, "f1_staged_extras").apply { mkdirs() }
        checkNotNull(CoreBackup.stageExportSidecars(app, stagedExtras))
        File(stagedExtras, BiohackStoreProvider.DEFAULT_DB_NAME).copyTo(stagedJournal, overwrite = true)

        val zipBytes = java.io.ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry(BiohackStoreProvider.DEFAULT_DB_NAME))
                stagedJournal.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
            bos.toByteArray()
        }

        // Now set live device to ALL-OLD state (food=240 + "Original Matcha")!
        writeCoreDb(liveCore, 240)
        store.updateDose(newDose.copy(compoundName = "Original Matcha", doseMg = 70.0))
        assertEquals(240, readCoreFood(liveCore))
        assertEquals("Original Matcha", BiohackStoreProvider.openOrShut(app).getDoseById("f1-dose-1")?.compoundName)

        // Case 1A: replaceCore overwrites liveCore with 999 AND THEN throws IOException!
        val admission = ProcessWriterAdmission()
        val genBefore = admission.currentGeneration()
        val storeGenBefore = NoopPrefs.scoringStoreGeneration(app)
        val failedReplace = CoreBackup.restore(
            context = app,
            input = ByteArrayInputStream(zipBytes),
            allowOversize = true,
            writerAdmission = admission,
            replaceCore = { _, _, _ ->
                // Simulate core file already overwritten with 999 right before I/O failure!
                stagedCore.copyTo(liveCore, overwrite = true)
                throw java.io.IOException("simulated post-core-swap I/O failure")
            },
        )
        assertTrue("Post-core-swap IOException must return Result.Failed", failedReplace is CoreBackup.Result.Failed)
        assertEquals("Live core MUST roll back to 240 (zero mixed 999+Original Matcha!)", 240, readCoreFood(liveCore))
        assertEquals("Live journal MUST stay Original Matcha", "Original Matcha", BiohackStoreProvider.openOrShut(app).getDoseById("f1-dose-1")?.compoundName)
        assertEquals("Durable store generation MUST NOT bump on failed restore", storeGenBefore, NoopPrefs.scoringStoreGeneration(app))
        assertFalse("Clean rollback must NOT leave recovery quarantined", DoseArchive.isRecoveryQuarantined(app))

        // Case 1B: failed 2nd copy AND failed remount latch quarantine, preserve rollbackDir, and block competing writers!
        val rollbackDir = DoseArchive.captureRollbackSnapshot(app)
        assertTrue(rollbackDir.exists())
        val failedCopy = DoseArchive.rollbackToAllOld(
            context = app,
            replaceJournalFile = { _, _ -> throw java.io.IOException("2nd copy failed") },
        )
        assertFalse("Failed 2nd copy must return false", failedCopy)
        assertTrue("Failed rollback MUST latch recovery quarantine", DoseArchive.isRecoveryQuarantined(app))
        assertTrue("Rollback dir MUST stay durable on disk when rollback fails", rollbackDir.exists())

        val quarantinedAdmission = ProcessWriterAdmission(
            isRecoveryQuarantined = { DoseArchive.isRecoveryQuarantined(app) },
        )
        val blockedLive = quarantinedAdmission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "should-not-run" }
        val blockedImport = quarantinedAdmission.admit(ProcessWriterAdmission.Kind.NORMAL_IMPORT) { "should-not-run" }
        assertTrue("Competing live write MUST be rejected while quarantined", blockedLive is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertTrue("Competing import MUST be rejected while quarantined", blockedImport is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)

        // Failed remount also latches quarantine
        DoseArchive.clearRecoveryQuarantineForTest()
        val failedRemount = DoseArchive.rollbackToAllOld(
            context = app,
            remountJournal = { throw IllegalStateException("journal remount failed") },
        )
        assertFalse("Failed remount must return false", failedRemount)
        assertTrue("Failed remount MUST latch quarantine", DoseArchive.isRecoveryQuarantined(app))

        // Case 1C: kill/relaunch recovery via resumeOrSetAside restores armed pending core + journal cleanly!
        DoseArchive.clearRecoveryQuarantineForTest()
        DoseArchive.clearRollbackSnapshot(app)
        val pendingDir = DoseArchive.pending(app).apply { deleteRecursively(); mkdirs() }
        val restoredExtras = File(pendingDir, "restored-extras").apply { mkdirs() }
        stagedCore.copyTo(File(pendingDir, DoseArchive.PREPARED), overwrite = true)
        val stagedPendingJournal = File(restoredExtras, BiohackStoreProvider.DEFAULT_DB_NAME).apply {
            stagedJournal.copyTo(this, overwrite = true)
        }
        File(pendingDir, DoseArchive.SWAP_MARKER).writeText(CoreBackup.digest(stagedPendingJournal))
        val resumed = DoseArchive.resumeOrSetAside(
            context = app,
            finalize = { _, dir, result ->
                BiohackStoreProvider.replaceMountedDatabase {
                    File(dir, "restored-extras/${BiohackStoreProvider.DEFAULT_DB_NAME}").copyTo(liveJournal, overwrite = true)
                }
                result
            },
        )
        assertTrue("Kill/relaunch resume with valid staged core + journal must succeed", resumed)
        assertFalse("Pending dir must be cleaned after verified resume", pendingDir.exists())
        assertEquals("Live core MUST be 999 after verified kill/relaunch resume", 999, readCoreFood(liveCore))
        assertEquals("New Espresso", BiohackStoreProvider.openOrShut(app).getDoseById("f1-dose-1")?.compoundName)
        assertTrue("Original admission generation remained consistent", admission.currentGeneration() >= genBefore)
    }

    @Test
    fun `F2 consistent WAL snapshot captures committed frame under pinned reader and legacy fallback fails fast before touching live files`() = runBlocking {
        val dbFile = File(tmp.root, "f2_wal_live.sqlite")
        val walFlags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        // Create a real WAL-mode SQLite DB with committed value 240.
        SQLiteDatabase.openDatabase(dbFile.path, null, walFlags).use { db ->
            val mode = db.rawQuery("PRAGMA journal_mode=WAL", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getString(0).lowercase()
            }
            assertEquals("wal", mode)
            db.execSQL("CREATE TABLE ledger (id INTEGER PRIMARY KEY, grams INTEGER)")
            db.execSQL("INSERT INTO ledger (id, grams) VALUES (1, 240)")
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c -> c.moveToFirst() }
        }

        // Open a single-connection OPEN_READONLY handle and start a real SQLite DEFERRED read tx
        // (leading SQL comment prevents Android SQLiteSession.executeSpecial from rewriting BEGIN into BEGIN EXCLUSIVE).
        val pinnedReader = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        val writer = SQLiteDatabase.openDatabase(dbFile.path, null, walFlags)
        try {
            pinnedReader.rawQuery("/*pin*/ BEGIN DEFERRED", null).use { it.moveToFirst() }
            val readerVal = pinnedReader.rawQuery("SELECT grams FROM ledger WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
            assertEquals(240, readerVal)

            // Commit 241 into the WAL while pinnedReader holds the old read snapshot 240!
            writer.execSQL("UPDATE ledger SET grams = 241 WHERE id = 1")
            assertTrue("Committed WAL frame must exist in -wal while reader is pinned", File(dbFile.path + "-wal").length() > 0L)
            // Verify pinnedReader STILL sees snapshot 240 (proving WAL read-mark is truly pinned!).
            val stillPinnedVal = pinnedReader.rawQuery("SELECT grams FROM ledger WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
            assertEquals("Pinned WAL reader must still observe snapshot 240", 240, stillPinnedVal)

            // 2A: Default path (VACUUM INTO) captures consistent committed WAL frame 241 into standalone DB!
            val vacDest = File(tmp.root, "f2_vacuum_snapshot.sqlite")
            DoseArchive.snapshotDatabaseForRollback(dbFile, vacDest, forceLegacyFallback = false)
            assertFalse("Standalone snapshot must not leave -wal sidecar", File(vacDest.path + "-wal").exists())
            assertFalse("Standalone snapshot must not leave -shm sidecar", File(vacDest.path + "-shm").exists())
            val snapVal = SQLiteDatabase.openDatabase(vacDest.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT grams FROM ledger WHERE id = 1", null).use { c ->
                    assertTrue(c.moveToFirst())
                    c.getInt(0)
                }
            }
            assertEquals("VACUUM INTO rollback snapshot MUST capture committed WAL frame 241 (not stale 240)", 241, snapVal)

            // 2B: Legacy checkpoint fallback under pinned reader MUST fail fast with IOException (busy WAL)!
            val legacyDest = File(tmp.root, "f2_legacy_busy.sqlite")
            var busyError: Throwable? = null
            try {
                DoseArchive.snapshotDatabaseForRollback(dbFile, legacyDest, forceLegacyFallback = true)
            } catch (e: java.io.IOException) {
                busyError = e
            }
            assertNotNull("Legacy fallback under busy WAL MUST throw IOException instead of copying stale main file", busyError)
            assertFalse("Failed legacy snapshot must not publish partial dest file", legacyDest.exists())
        } finally {
            runCatching { pinnedReader.rawQuery("/*pin*/ END", null).use { it.moveToFirst() } }
            pinnedReader.close()
            writer.close()
        }

        // After pinned reader closes -> legacy fallback checkpoints cleanly, strips sidecars, and captures 241!
        val legacyCleanDest = File(tmp.root, "f2_legacy_clean.sqlite")
        File(legacyCleanDest.path + "-wal").writeText("stale-wal")
        File(legacyCleanDest.path + "-shm").writeText("stale-shm")
        DoseArchive.snapshotDatabaseForRollback(dbFile, legacyCleanDest, forceLegacyFallback = true)
        assertFalse("Residual -wal at dest must be removed", File(legacyCleanDest.path + "-wal").exists())
        assertFalse("Residual -shm at dest must be removed", File(legacyCleanDest.path + "-shm").exists())
        val cleanVal = SQLiteDatabase.openDatabase(legacyCleanDest.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT grams FROM ledger WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
        }
        assertEquals(241, cleanVal)

        // 2C: IO / disk-full failure during rollback snapshot aborts CoreBackup.restore BEFORE touching live files!
        var replaceCalled = false
        val zipBytes = java.io.ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("noop.sqlite"))
                zos.write("dummy".toByteArray())
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val failedSnap = CoreBackup.restore(
            context = app,
            input = ByteArrayInputStream(zipBytes),
            allowOversize = true,
            captureRollback = { throw java.io.IOException("ENOSPC: disk full capturing rollback snapshot") },
            replaceCore = { _, _, _ ->
                replaceCalled = true
                """{"ok":true}"""
            },
        )
        assertTrue("Failing rollback snapshot must return Result.Failed", failedSnap is CoreBackup.Result.Failed)
        assertFalse("Live core MUST NOT be replaced when rollback snapshot capture fails", replaceCalled)
    }

    @Test
    fun `F5 ordinary HC sync total and partial late failures preserve token scope and hcLastSync while clean empty advances and Day-0 clamps DST straddlers`() = runBlocking {
        val granted = setOf(
            HealthConnectImporter.ImportType.STEPS.permission,
            HealthConnectImporter.ImportType.HRV.permission,
            HealthConnectImporter.ImportType.SLEEP.permission,
            HealthConnectImporter.ImportType.WORKOUTS.permission,
            HealthConnectImporter.ImportType.HYDRATION.permission,
        )
        val dao = RecordingHealthConnectDao()
        val repo = WhoopRepository(dao)

        // Seed existing Changes token, scope, and hcLastSync
        val initialToken = "token-before"
        val initialScope = "scope-before"
        val initialLastSync = 123_456_789L
        NoopPrefs.setHcChangesToken(app, initialToken)
        NoopPrefs.setHcChangesTokenScope(app, initialScope)
        NoopPrefs.setHcLastSync(app, initialLastSync)

        fun ordinaryClient(
            newToken: String = "token-after",
            onRead: (ReadRecordsRequest<out Record>) -> ReadRecordsResponse<out Record>,
        ): HealthConnectClient {
            val permController = Proxy.newProxyInstance(
                PermissionController::class.java.classLoader,
                arrayOf(PermissionController::class.java),
            ) { _, method, _ ->
                if (method.name == "getGrantedPermissions") granted else Unit
            } as PermissionController
            return Proxy.newProxyInstance(
                HealthConnectClient::class.java.classLoader,
                arrayOf(HealthConnectClient::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getPermissionController" -> permController
                    "getChangesToken" -> newToken
                    "readRecords" -> {
                        @Suppress("UNCHECKED_CAST")
                        onRead(args!![0] as ReadRecordsRequest<out Record>)
                    }
                    else -> Unit
                }
            } as HealthConnectClient
        }

        val fixedNow = ZonedDateTime.of(2026, 3, 20, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant()

        // 5A: Total failure (every readRecords throws) -> FAILED, token/scope/hcLastSync byte-identical!
        val totalFailOutcome = HealthConnectImporter.importWithOutcome(
            context = app,
            repo = repo,
            types = setOf(HealthConnectImporter.ImportType.HRV),
            incremental = false,
            writerAdmission = ProcessWriterAdmission(),
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            clientProvider = {
                ordinaryClient { throw IllegalStateException("HC IPC offline") }
            },
            now = fixedNow,
            zone = ZoneId.of("UTC"),
        )
        assertEquals(HealthConnectImporter.SyncStatus.FAILED, totalFailOutcome.status)
        assertFalse("Total read failure MUST NOT report succeeded=true", totalFailOutcome.succeeded)
        assertEquals("Changes token MUST stay unchanged on total failure", initialToken, NoopPrefs.hcChangesToken(app))
        assertEquals("Changes scope MUST stay unchanged on total failure", initialScope, NoopPrefs.hcChangesTokenScope(app))
        assertEquals("hcLastSync MUST stay unchanged on total failure", initialLastSync, NoopPrefs.hcLastSync(app))

        // 5B: Partial late failure (Steps succeeds, HRV fails on page 2!) -> FAILED, cursor/hcLastSync unchanged!
        val partialFailOutcome = HealthConnectImporter.importWithOutcome(
            context = app,
            repo = repo,
            types = setOf(HealthConnectImporter.ImportType.STEPS, HealthConnectImporter.ImportType.HRV),
            incremental = false,
            writerAdmission = ProcessWriterAdmission(),
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            clientProvider = {
                ordinaryClient { req ->
                    val type = readRequestRecordType(req)
                    val pageTok = readRequestPageToken(req)
                    when {
                        type == StepsRecord::class -> fakeReadResponse(
                            listOf(
                                StepsRecord(
                                    startTime = fixedNow.minusSeconds(3600),
                                    startZoneOffset = ZoneOffset.UTC,
                                    endTime = fixedNow.minusSeconds(1800),
                                    endZoneOffset = ZoneOffset.UTC,
                                    count = 1500,
                                    metadata = Metadata(dataOrigin = DataOrigin("com.other.app")),
                                ),
                            ),
                            null,
                        )
                        type == HeartRateVariabilityRmssdRecord::class && pageTok == null ->
                            fakeReadResponse(emptyList<HeartRateVariabilityRmssdRecord>(), "hrv-p2")
                        type == HeartRateVariabilityRmssdRecord::class && pageTok == "hrv-p2" ->
                            throw IllegalStateException("page 2 transport reset")
                        else -> fakeReadResponse(emptyList<Record>(), null)
                    }
                }
            },
            now = fixedNow,
            zone = ZoneId.of("UTC"),
        )
        assertEquals(HealthConnectImporter.SyncStatus.FAILED, partialFailOutcome.status)
        assertFalse("Partial late failure MUST set succeeded=false", partialFailOutcome.succeeded)
        assertTrue("Failed HRV type must be recorded", partialFailOutcome.failedTypes.isNotEmpty())
        assertEquals("Changes token MUST NOT advance on partial late failure", initialToken, NoopPrefs.hcChangesToken(app))
        assertEquals("Changes scope MUST NOT advance on partial late failure", initialScope, NoopPrefs.hcChangesTokenScope(app))

        // 5C: Clean empty success -> SyncStatus.EMPTY, succeeded=true, token advances to new-token!
        val cleanEmptyOutcome = HealthConnectImporter.importWithOutcome(
            context = app,
            repo = repo,
            types = setOf(HealthConnectImporter.ImportType.HRV),
            incremental = false,
            writerAdmission = ProcessWriterAdmission(),
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            clientProvider = {
                ordinaryClient(newToken = "token-clean-empty") { fakeReadResponse(emptyList<Record>(), null) }
            },
            now = fixedNow,
            zone = ZoneId.of("UTC"),
        )
        assertEquals(HealthConnectImporter.SyncStatus.EMPTY, cleanEmptyOutcome.status)
        assertTrue("Clean empty sync MUST report succeeded=true", cleanEmptyOutcome.succeeded)
        assertEquals("Clean empty sync MUST commit new Changes token", "token-clean-empty", NoopPrefs.hcChangesToken(app))

        // 5D: Day-0 straddling sleep + workout + route points clamped across BOTH spring & fall DST!
        val nyZone = ZoneId.of("America/New_York")
        for (dstNow in listOf(
            ZonedDateTime.of(2026, 3, 20, 10, 0, 0, 0, nyZone).toInstant(),   // spans spring-forward 2026-03-08
            ZonedDateTime.of(2026, 11, 10, 10, 0, 0, 0, nyZone).toInstant(),  // spans fall-back 2026-11-01
        )) {
            val (winStart, winEnd) = HealthConnectImporter.day0WindowBounds(dstNow, nyZone)
            val straddlingSleep = SleepSessionRecord(
                startTime = winStart.minusSeconds(7_200L), // 2h BEFORE windowStart
                startZoneOffset = nyZone.rules.getOffset(winStart.minusSeconds(7_200L)),
                endTime = winStart.plusSeconds(14_400L),   // 4h INSIDE windowStart
                endZoneOffset = nyZone.rules.getOffset(winStart.plusSeconds(14_400L)),
                stages = listOf(
                    SleepSessionRecord.Stage(winStart.minusSeconds(7_200L), winStart.plusSeconds(7_200L), SleepSessionRecord.STAGE_TYPE_DEEP),
                    SleepSessionRecord.Stage(winStart.plusSeconds(7_200L), winStart.plusSeconds(14_400L), SleepSessionRecord.STAGE_TYPE_REM),
                ),
                metadata = Metadata(dataOrigin = DataOrigin("com.other.sleep")),
            )
            val route = ExerciseRoute(
                listOf(
                    ExerciseRoute.Location(winEnd.minusSeconds(1_800L), 40.70, -74.00), // inside
                    ExerciseRoute.Location(winEnd.minusSeconds(600L), 40.71, -74.01),   // inside
                    ExerciseRoute.Location(winEnd.plusSeconds(1_800L), 40.99, -73.00),  // OUTSIDE -> must be filtered!
                ),
            )
            val straddlingWorkout = ExerciseSessionRecord(
                startTime = winEnd.minusSeconds(1_800L),
                startZoneOffset = nyZone.rules.getOffset(winEnd.minusSeconds(1_800L)),
                endTime = winEnd.plusSeconds(3_600L), // 1h AFTER windowEnd -> must clamp to winEnd!
                endZoneOffset = nyZone.rules.getOffset(winEnd.plusSeconds(3_600L)),
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                title = "DST Straddle Run",
                exerciseRoute = route,
                metadata = Metadata(dataOrigin = DataOrigin("com.other.run")),
            )
            val dstDao = RecordingHealthConnectDao()
            val dstRepo = WhoopRepository(dstDao)
            val dstOutcome = HealthConnectImporter.importBoundedDay0(
                context = app,
                repo = dstRepo,
                selectedTypes = setOf(HealthConnectImporter.ImportType.SLEEP, HealthConnectImporter.ImportType.WORKOUTS),
                now = dstNow,
                zone = nyZone,
                writerAdmission = ProcessWriterAdmission(),
                sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                declaredPermissionsProvider = { _, perms -> perms },
                clientProvider = {
                    fakeHealthConnectClient(grantedPermissions = granted, onChangesCalled = {}) { req ->
                        when (readRequestRecordType(req)) {
                            SleepSessionRecord::class -> fakeReadResponse(listOf(straddlingSleep), null)
                            ExerciseSessionRecord::class -> fakeReadResponse(listOf(straddlingWorkout), null)
                            else -> fakeReadResponse(emptyList<Record>(), null)
                        }
                    }
                },
            )
            assertTrue("DST bounded Day-0 sync must succeed", dstOutcome.succeeded)
            val sleepMetric = dstDao.committedDailyMetrics.firstOrNull { it.totalSleepMin != null }
            assertNotNull("Straddling sleep must produce clamped daily metric", sleepMetric)
            assertEquals("Clamped sleep must exclude pre-window 2h (keep only 4h = 240 min)", 240.0, sleepMetric!!.totalSleepMin!!, 0.5)
            val workout = dstDao.upsertedWorkouts.single()
            assertTrue("Clamped workout start >= windowStart", workout.startTs >= winStart.epochSecond)
            assertEquals("Clamped workout end MUST NOT exceed windowEnd", winEnd.epochSecond, workout.endTs)
            assertEquals("Clamped workout duration must be 1800s", 1_800.0, workout.durationS!!, 1e-6)
            assertNotNull("In-window 2 route points should produce encoded polyline", workout.routePolyline)
            val decoded = com.noop.analytics.RouteMath.decode(workout.routePolyline!!)
            assertEquals("Out-of-window 3rd route point MUST be filtered out", 2, decoded.size)
        }

        // 5E: Day-0 hydration persistence failure propagates into SyncStatus.FAILED!
        NoopPrefs.setHydrationTracking(app, true)
        val hydrationFail = HealthConnectImporter.importBoundedDay0(
            context = app,
            repo = repo,
            selectedTypes = setOf(HealthConnectImporter.ImportType.HYDRATION),
            now = fixedNow,
            zone = ZoneId.of("UTC"),
            writerAdmission = ProcessWriterAdmission(),
            sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
            declaredPermissionsProvider = { _, perms -> perms },
            clientProvider = {
                fakeHealthConnectClient(grantedPermissions = granted, onChangesCalled = {}) { req ->
                    when (readRequestRecordType(req)) {
                        HydrationRecord::class -> fakeReadResponse(
                            listOf(
                                HydrationRecord(
                                    startTime = fixedNow.minusSeconds(1800),
                                    startZoneOffset = ZoneOffset.UTC,
                                    endTime = fixedNow.minusSeconds(1700),
                                    endZoneOffset = ZoneOffset.UTC,
                                    volume = Volume.milliliters(500.0),
                                    metadata = Metadata(dataOrigin = DataOrigin("com.other.water")),
                                ),
                            ),
                            null,
                        )
                        else -> fakeReadResponse(emptyList<Record>(), null)
                    }
                }
            },
            persistHydration = { _, _ -> throw java.io.IOException("hydration store write failed") },
            hydrationEnabledProvider = { true },
        )
        assertEquals(HealthConnectImporter.SyncStatus.FAILED, hydrationFail.status)
        assertFalse("Day-0 hydration persistence failure MUST fail SyncOutcome", hydrationFail.succeeded)
        assertTrue("hydration" in hydrationFail.failedTypes)
    }

    @Test
    fun `F8 calibration counts prior qualifying nights preserves per-metric provenance normalizes SpO2 reads HC on empty core and calibrates widget anchor`() = runBlocking {
        // 8A: HC-only user with core ready (non-null emptyList()) STILL reads HC & Apple tables!
        val hcDay = DailyMetric(
            deviceId = "health-connect",
            day = "2026-12-10",
            totalSleepMin = 450.0,
            restingHr = 52,
            avgHrv = 42.0,
        )
        val loaded = loadRecentRawDailyRows(
            coreRows = emptyList(),
            readRoomBase = { error("Room fallback must not run when coreRows is non-null") },
            readHealthConnect = { listOf(hcDay) },
            readAppleHealth = { emptyList() },
        )
        assertEquals(listOf(hcDay), loaded)

        // 8B: Both source orders ([apple, hc] vs [hc, apple]) with Apple SDNN 88 + HC RMSSD 42 + fractional SpO2 0.97!
        val apple = DailyMetric(
            deviceId = "apple-health",
            day = "2026-12-10",
            avgHrv = null,
            avgSdnn = 88.0,
            spo2Pct = 0.97,
        )
        val (mergedAH, resAH) = mergeDailyMetricsWithSourcePolicy(listOf(apple, hcDay))
        val (mergedHA, resHA) = mergeDailyMetricsWithSourcePolicy(listOf(hcDay, apple))
        assertEquals("Merge output MUST be identical regardless of input order", mergedAH, mergedHA)
        assertEquals("SourceMergeResult MUST be identical regardless of input order", resAH, resHA)
        val row = mergedAH.single()
        assertEquals("HC RMSSD 42 must survive Apple SDNN pairing", 42.0, row.avgHrv!!, 1e-9)
        assertEquals("Apple SDNN 88 must stay isolated in avgSdnn", 88.0, row.avgSdnn!!, 1e-9)
        assertEquals("Fractional SpO2 0.97 must normalize once to 97.0%", 97.0, row.spo2Pct!!, 1e-9)
        assertEquals("deviceId must NOT collapse to apple-health and kill RMSSD", "health-connect", row.deviceId)
        // CoreDailyRows.parse also normalizes 0.97 -> 97.0 once and keeps 97.0 as 97.0!
        val parsedCore = CoreDailyRows.parse(
            """[{"day":"2026-12-10","spo2Pct":0.97},{"day":"2026-12-11","spo2Pct":97.0}]""",
            "whoop-1-noop",
        )!!
        assertEquals(97.0, parsedCore[0].spo2Pct!!, 1e-9)
        assertEquals(97.0, parsedCore[1].spo2Pct!!, 1e-9)

        // 8C: 5 RMSSD-only rows WITHOUT sleep or RHR -> ALL null Recovery!
        val rmssdOnlyDays = (1..5).map { d ->
            DailyMetric(
                deviceId = "whoop-1-noop",
                day = "2026-12-0$d",
                totalSleepMin = null,
                restingHr = null,
                avgHrv = 60.0,
                recovery = 91.0,
            )
        }
        val gatedRmssdOnly = gateRecoveryByCalibration(rmssdOnlyDays)
        assertTrue("5 RMSSD-only days without sleep+RHR MUST suppress all Recovery", gatedRmssdOnly.all { it.recovery == null })

        // 8D: Causal 4th vs 5th night, 14d vs 15d stale, AND a widget that never carries an older day.
        fun validNight(day: String, rec: Double = 88.0) = DailyMetric(
            deviceId = "whoop-1-noop",
            day = day,
            totalSleepMin = 440.0,
            restingHr = 51,
            avgHrv = 55.0,
            recovery = rec,
        )
        val fourQualifying = listOf(
            validNight("2026-12-07", 81.0),
            validNight("2026-12-08", 82.0),
            validNight("2026-12-09", 83.0),
            validNight("2026-12-10", 84.0),
        )
        val gated4 = gateRecoveryByCalibration(fourQualifying)
        assertEquals(listOf(null, null, null, null), gated4.map { it.recovery })

        // Today is Dec 11 with no night yet: the widget shows no Recovery, as Today does (TODAY-066).
        val cache = NotifyDayStateCache()
        val olderAnchorState = cache.resolve(fourQualifying, logicalKey = "2026-12-11", localKey = "2026-12-11", illnessEnabled = false)
        assertNull("Dec 10's score is not Dec 11's", olderAnchorState.widgetRecovery)

        // 5th qualifying night (Dec 11): has 4 prior nights -> Recovery 85.0 permitted!
        val fiveQualifying = fourQualifying + validNight("2026-12-11", 85.0)
        val gated5 = gateRecoveryByCalibration(fiveQualifying)
        assertEquals(listOf(null, null, null, null, 85.0), gated5.map { it.recovery })
        // On Dec 11 its own score shows; on an unscored Dec 12 it is not carried over.
        assertEquals(85, cache.resolve(fiveQualifying, logicalKey = "2026-12-11", localKey = "2026-12-11", illnessEnabled = false).widgetRecovery)
        assertNull(cache.resolve(fiveQualifying, logicalKey = "2026-12-12", localKey = "2026-12-12", illnessEnabled = false).widgetRecovery)

        // 14d vs 15d stale boundary from latest prior qualifying night (Dec 11):
        val fresh14 = resolveCalibrationStatus(fiveQualifying, "2026-12-25") // 25 - 11 = 14d
        assertTrue("14 days elapsed must remain fresh", fresh14.canShowRecoveryPct)
        val stale15 = resolveCalibrationStatus(fiveQualifying, "2026-12-26") // 26 - 11 = 15d > 14d
        assertEquals(GooseCalibrationStage.STALE, stale15.stage)
        assertFalse("15 days elapsed must be STALE", stale15.canShowRecoveryPct)
        val staleAnchorState = cache.resolve(fiveQualifying, logicalKey = "2026-12-26", localKey = "2026-12-26", illnessEnabled = false)
        assertNull("15-day stale baseline MUST suppress carried widget anchor", staleAnchorState.widgetRecovery)
    }

    @Test
    fun `F9 process-wide Sample session stays synchronized across multiple sandboxes rapid flips cancellation and fresh reentry`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val vm1Sandbox = GooseSampleSandbox(admission)
        val vm2Sandbox = GooseSampleSandbox(admission)

        // Enter on VM1, log dose & flip theme -> VM2 sees EXACT same state synchronously!
        val gen1 = vm1Sandbox.enter(LocalDate.of(2026, 12, 10))
        val dose = vm1Sandbox.logDose("caffeine", "Matcha", 70.0, 1_770_000_000L)
        assertNotNull(dose)
        assertTrue(vm1Sandbox.setThemeVariant("high_contrast"))

        assertTrue("VM2 MUST immediately see active=true", vm2Sandbox.isActive)
        assertTrue(vm2Sandbox.state.value.active)
        assertEquals(gen1, vm2Sandbox.state.value.sessionGeneration)
        assertEquals(listOf(dose), vm2Sandbox.state.value.loggedDoses)
        assertEquals("high_contrast", vm2Sandbox.state.value.themeVariant)

        // Rapid enter/exit cycles keep both sandboxes synchronized and monotonic!
        val exitGen = vm2Sandbox.exit()
        assertTrue(exitGen > gen1)
        assertFalse(vm1Sandbox.isActive)
        assertFalse(vm1Sandbox.state.value.active)
        assertTrue(vm1Sandbox.state.value.loggedDoses.isEmpty())

        // Re-entry produces a genuinely fresh session (zero stale doses/theme/resumeCount from prior session)
        val gen2 = vm2Sandbox.enter(LocalDate.of(2026, 12, 11))
        assertTrue(gen2 > exitGen)
        assertTrue(vm1Sandbox.isActive)
        assertTrue(vm1Sandbox.state.value.loggedDoses.isEmpty())
        assertEquals(0, vm1Sandbox.state.value.resumeCount)
        assertEquals(com.noop.ProcessSampleSession.DEFAULT_THEME, vm1Sandbox.state.value.themeVariant)
        vm1Sandbox.exit()

        // Cancellation while waiting to enter Sample mode leaves mode and session aligned (never diverged!)
        val enteredWriter = CompletableDeferred<Unit>()
        val releaseWriter = CompletableDeferred<Unit>()
        val liveJob = async(Dispatchers.Default) {
            admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) {
                enteredWriter.complete(Unit)
                releaseWriter.await()
            }
        }
        enteredWriter.await()
        val cancelledEnter = async(Dispatchers.Default) { vm1Sandbox.enter() }
        kotlinx.coroutines.delay(25L)
        cancelledEnter.cancel()
        releaseWriter.complete(Unit)
        liveJob.await()
        assertFalse("Cancelled enter MUST NOT leave admission in Sample mode", admission.isSampleMode)
        assertFalse("Cancelled enter MUST NOT leave session active", vm1Sandbox.state.value.active)
        assertFalse(vm2Sandbox.state.value.active)
    }

    @Test
    @Config(shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun `F10 Sample flip blocks backup widget and HC side effects cancellation releases HC busy and failed startup barrier blocks until retry succeeds`() = runBlocking {
        // 10A: Stale generation after Sample mode flip blocks BackupSync export + stamp + prune!
        val admission = ProcessWriterAdmission()
        val preSampleGen = admission.currentGeneration()
        BackupSyncPrefs.setTreeUri(app, Uri.parse("content://com.example.provider/tree/backups"))
        BackupSyncPrefs.setAutoEnabled(app, true)
        BackupSyncPrefs.setLastBackupMs(app, 1_000L)

        admission.enterSampleMode()
        var writerCalls = 0
        var pruneCalls = 0
        val blockedInSample = BackupSync.backupNowSuspending(
            context = app,
            writerAdmission = admission,
            expectedGeneration = preSampleGen,
            snapshotWriter = { _, _ -> writerCalls++; Uri.parse("content://com.example/doc/1") },
            pruner = { _, _ -> pruneCalls++ },
        )
        assertFalse("Backup MUST be rejected in Sample mode", blockedInSample)
        assertEquals(0, writerCalls)
        assertEquals(0, pruneCalls)
        assertEquals(1_000L, BackupSyncPrefs.lastBackupMs(app))

        // Exit Sample mode: stale preSampleGen MUST STILL be rejected!
        admission.exitSampleMode()
        val blockedStaleGen = BackupSync.backupNowSuspending(
            context = app,
            writerAdmission = admission,
            expectedGeneration = preSampleGen,
            snapshotWriter = { _, _ -> writerCalls++; Uri.parse("content://com.example/doc/1") },
            pruner = { _, _ -> pruneCalls++ },
        )
        assertFalse("Backup carrying pre-Sample generation MUST be rejected after exit", blockedStaleGen)
        assertEquals(0, writerCalls)
        assertEquals(0, pruneCalls)

        // 10B: WidgetSnapshotStore.push with stale generation / Sample mode writes ZERO noop_widget prefs!
        WidgetSnapshotStore.placementProbeOverride = { true }
        val widgetPrefs = app.getSharedPreferences("noop_widget", android.content.Context.MODE_PRIVATE)
        widgetPrefs.edit().clear().commit()
        val preWidgetGen = admission.currentGeneration()
        admission.enterSampleMode()
        WidgetSnapshotStore.push(
            context = app,
            snap = WidgetSnapshot(recoveryPct = 88, restPct = 80, strainTenths = 40, heartRate = 62, batteryPct = 90, connected = true, updatedAtMs = 5_000L),
            writerAdmission = admission,
            expectedGeneration = preWidgetGen,
        )
        assertEquals("Widget push in Sample mode must write zero prefs", -1, widgetPrefs.getInt("recovery", -1))
        admission.exitSampleMode()
        WidgetSnapshotStore.push(
            context = app,
            snap = WidgetSnapshot(recoveryPct = 88, restPct = 80, strainTenths = 40, heartRate = 62, batteryPct = 90, connected = true, updatedAtMs = 5_000L),
            writerAdmission = admission,
            expectedGeneration = preWidgetGen,
        )
        assertEquals("Widget push with stale pre-Sample generation must write zero prefs", -1, widgetPrefs.getInt("recovery", -1))

        // 10C: HC single-flight cancellation before dispatch releases busy flag so next sync succeeds!
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        val cancelledJob = HealthConnectSyncCoordinator.launchSingleFlight(
            scope = cancelledScope,
            generation = admission.currentGeneration(),
            fallbackCompletedAtMs = { 0L },
        ) {
            Triple(HealthConnectImporter.SyncStatus.COMPLETE, null, 999L)
        }
        cancelledJob?.join()
        assertFalse(
            "Pre-dispatch cancellation on cancelled scope MUST release HealthConnectSyncCoordinator.inFlight",
            HealthConnectSyncCoordinator.state.value.inFlight,
        )
        // Next legitimate sync acquires immediately and succeeds!
        val healthyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val okJob = HealthConnectSyncCoordinator.launchSingleFlight(
            scope = healthyScope,
            generation = admission.currentGeneration(),
            fallbackCompletedAtMs = { 0L },
        ) {
            Triple(HealthConnectImporter.SyncStatus.COMPLETE, null, 777L)
        }
        assertNotNull("Next legitimate sync MUST acquire single-flight after cancelled dispatch", okJob)
        okJob!!.join()
        assertFalse(HealthConnectSyncCoordinator.state.value.inFlight)
        assertEquals(HealthConnectImporter.SyncStatus.COMPLETE, HealthConnectSyncCoordinator.state.value.lastStatus)
        assertEquals(777L, HealthConnectSyncCoordinator.state.value.lastCompletedAtMs)
        healthyScope.cancel()

        // 10D: Delayed HC no-grants pref update carrying stale generation after Sample flip is rejected!
        NoopPrefs.setHcAutoSync(app, true)
        val preHcGen = admission.currentGeneration()
        admission.enterSampleMode()
        admission.exitSampleMode()
        val staleHcUpdate = admission.admit(
            kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
            expectedGeneration = preHcGen,
        ) {
            NoopPrefs.setHcAutoSync(app, false)
        }
        assertTrue("Stale HC pref flip after Sample mode MUST be rejected", staleHcUpdate is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertTrue("hcAutoSync pref MUST stay true after rejected stale no-grants callback", NoopPrefs.hcAutoSync(app))

        // 10E: Failed startup orphan reconciliation keeps barrier closed and blocks ALL writers until retry succeeds!
        val barrier = StartupScoringReconcileBarrier()
        val gatedAdmission = ProcessWriterAdmission(startupBarrier = barrier::await)
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val attempts = AtomicInteger(0)
        val onReconciledCount = AtomicInteger(0)
        val firstRun = barrier.launchOnce(
            scope = ioScope,
            reconcile = {
                if (attempts.incrementAndGet() == 1) {
                    throw java.io.IOException("simulated prefs reconciliation failure")
                }
            },
            onReconciled = { onReconciledCount.incrementAndGet() },
        )
        runCatching { firstRun.await() }
        assertTrue("Barrier MUST stay in FAILED state when reconciliation throws", barrier.isFailed)
        assertFalse("Barrier MUST NOT report ready after failure", barrier.isReady)
        assertEquals("onReconciled MUST NOT run when reconciliation fails", 0, onReconciledCount.get())

        // Foreground, worker, and backup writers are ALL blocked while barrier is FAILED!
        val fgBlocked = gatedAdmission.admit(ProcessWriterAdmission.Kind.SCORING) { "ran" }
        val importBlocked = gatedAdmission.admit(ProcessWriterAdmission.Kind.NORMAL_IMPORT) { "ran" }
        val backupBlocked = BackupSync.backupNowSuspending(
            context = app,
            writerAdmission = gatedAdmission,
            snapshotWriter = { _, _ -> writerCalls++; Uri.parse("content://com.example/doc/2") },
            pruner = { _, _ -> pruneCalls++ },
        )
        assertTrue("Foreground scoring MUST be blocked while barrier failed", fgBlocked is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertTrue("Worker/HC import MUST be blocked while barrier failed", importBlocked is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertFalse("Backup MUST be blocked while barrier failed", backupBlocked)

        // Retry succeeds -> barrier opens, onReconciled runs once, next legitimate writer succeeds!
        barrier.retry(ioScope).await()
        assertTrue("Barrier MUST be READY after successful retry", barrier.isReady)
        assertFalse(barrier.isFailed)
        assertEquals(1, onReconciledCount.get())
        val admittedAfterRetry = gatedAdmission.admit(ProcessWriterAdmission.Kind.NORMAL_IMPORT) { "ok-after-retry" }
        assertTrue(admittedAfterRetry is ProcessWriterAdmission.AdmissionResult.Executed && admittedAfterRetry.value == "ok-after-retry")
        ioScope.cancel()
    }

    @Test
    fun `F13 historical next-midnight exclusive cutoff blocks next-day leak across DST`() {
        val nyZone = ZoneId.of("America/New_York")
        // Spring-forward historical day (2026-03-08, 23h civil day) & fall-back (2026-11-01, 25h civil day)
        for (histDate in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            val dayStart = histDate.atStartOfDay(nyZone).toEpochSecond()
            val nextMidnight = histDate.plusDays(1).atStartOfDay(nyZone).toEpochSecond()
            val straddlingNight = CoreRead.Night(
                startTs = dayStart - 7_200L, // 22:00 previous evening
                endTs = dayStart + 21_600L,  // 06:00 local
                efficiency = 91.0,
                restingHr = 52,
                hrv = 60.0,
                edited = false,
                stages = listOf(
                    CoreRead.Night.Stage("awake", dayStart - 7_200L, dayStart + 3_600L),
                    CoreRead.Night.Stage("deep", dayStart + 3_600L, dayStart + 14_400L),
                    CoreRead.Night.Stage("rem", dayStart + 14_400L, dayStart + 21_600L),
                ),
            )
            val hr = listOf(
                CoreRead.HeartPoint(dayStart + 600L, 47.0),     // inside AWAKE stage -> MUST NOT win nadir!
                CoreRead.HeartPoint(dayStart + 7_200L, 55.0),   // inside DEEP stage -> TRUE nadir!
                CoreRead.HeartPoint(dayStart + 18_000L, 58.0),  // inside REM stage
                CoreRead.HeartPoint(nextMidnight - 1L, 64.0),   // exact nextMidnight - 1 -> INCLUDED
                CoreRead.HeartPoint(nextMidnight, 61.0),        // exact nextMidnight -> EXCLUDED!
                CoreRead.HeartPoint(nextMidnight + 1L, 59.0),   // nextMidnight + 1 -> EXCLUDED!
            )
            val events = listOf(
                CircadianEvent("e-before-mid", nextMidnight - 1L, CircadianEvent.Kind.MEAL, "Late Snack"),
                CircadianEvent("e-at-mid", nextMidnight, CircadianEvent.Kind.MEAL, "Next Day Midnight"),
                CircadianEvent("e-after-mid", nextMidnight + 1L, CircadianEvent.Kind.DOSE, "Next Day +1s"),
            )
            val win = buildCircadian36hWindow(
                anchorEpochSec = nextMidnight,
                rawHrPoints = hr,
                rawNights = listOf(straddlingNight),
                rawEvents = events,
                isHistorical = true,
            )
            assertEquals("Circadian span MUST stay 129,600s on DST day $histDate", 129_600L, win.spanSeconds)
            assertTrue("nextMidnight - 1 MUST be included", win.hrSamples.any { it.ts == nextMidnight - 1L })
            assertTrue("Exact nextMidnight HR MUST NEVER leak on historical view", win.hrSamples.none { it.ts >= nextMidnight })
            assertEquals("Only pre-midnight event allowed on historical view", listOf("e-before-mid"), win.events.map { it.id })
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 8. Repair Round 2 Regressions: Findings #1a, #1b, #10a, #10b, #8, #13
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `R2-F1a second TooLarge restore cannot clear first restore quarantine or admit live mutation until explicit reconciliation`() = runBlocking {
        fun writeCoreDb(file: File, foodVal: Int) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS food_entries (id INTEGER PRIMARY KEY, calories INTEGER)")
                db.execSQL("DELETE FROM food_entries")
                db.execSQL("INSERT INTO food_entries (id, calories) VALUES (1, $foodVal)")
            }
        }
        fun readCoreFood(file: File): Int = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT calories FROM food_entries WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
        }

        val liveCore = DoseArchive.coreFile(app).apply { parentFile?.mkdirs() }
        val stagedCore = File(tmp.root, "r2_f1a_staged_core.sqlite")
        writeCoreDb(liveCore, 999)
        writeCoreDb(stagedCore, 999)

        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        val newDose = DoseEvent("r2-f1a-dose", "caffeine", "New Espresso", 150.0, 1_770_010_000L, 5.0)
        store.logDose(newDose)
        val stagedExtras = File(tmp.root, "r2_f1a_extras").apply { mkdirs() }
        checkNotNull(CoreBackup.stageExportSidecars(app, stagedExtras))
        val stagedJournal = File(stagedExtras, BiohackStoreProvider.DEFAULT_DB_NAME)

        val journalZip = java.io.ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry(BiohackStoreProvider.DEFAULT_DB_NAME))
                stagedJournal.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val journalFreeZip = java.io.ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry(DoseArchive.CORE))
                stagedCore.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
            bos.toByteArray()
        }

        // Seed all-old live pair: food=240 + "Original Matcha".
        writeCoreDb(liveCore, 240)
        store.updateDose(newDose.copy(compoundName = "Original Matcha", doseMg = 70.0))

        val admission = ProcessWriterAdmission(
            isRecoveryQuarantined = { DoseArchive.isRecoveryQuarantined(app) },
        )

        // Step 1: First restore copies 999 over 240, throws IOException, AND rollback returns false -> ARMED & QUARANTINED!
        val first = CoreBackup.restore(
            context = app,
            input = ByteArrayInputStream(journalZip),
            allowOversize = true,
            writerAdmission = admission,
            rollback = { false },
            replaceCore = { _, _, _ ->
                stagedCore.copyTo(liveCore, overwrite = true)
                throw java.io.IOException("disk fault after core swap")
            },
        )
        assertTrue(first is CoreBackup.Result.Failed)
        assertEquals(999, readCoreFood(liveCore))
        assertEquals("Original Matcha", BiohackStoreProvider.openOrShut(app).getDoseById("r2-f1a-dose")?.compoundName)
        assertTrue("Quarantine MUST be active after failed rollback", DoseArchive.isRecoveryQuarantined(app))
        assertTrue("Rollback dir MUST remain armed", DoseArchive.hasArmedRollback(app))

        // Step 2a: Second journal-free restore with replaceCore returning tooLarge:core via real admission MUST be refused!
        var secondReplaceCalled = false
        val secondAdmitted = CoreBackup.restore(
            context = app,
            input = ByteArrayInputStream(journalFreeZip),
            allowOversize = false,
            writerAdmission = admission,
            replaceCore = { _, _, _ ->
                secondReplaceCalled = true
                "tooLarge:core"
            },
        )
        assertTrue("Second restore while quarantined MUST return Failed (not TooLarge)", secondAdmitted is CoreBackup.Result.Failed)
        assertFalse("Second restore MUST NOT even reach replaceCore while quarantined", secondReplaceCalled)
        assertTrue("Quarantine MUST remain active after rejected second restore", DoseArchive.isRecoveryQuarantined(app))
        assertTrue("Rollback image MUST remain armed after rejected second restore", DoseArchive.hasArmedRollback(app))

        // Step 2b: Even bypassing admission (writerAdmission=null), CoreBackup.restore refuses & preserves armed rollback!
        val secondDirect = CoreBackup.restore(
            context = app,
            input = ByteArrayInputStream(journalFreeZip),
            allowOversize = false,
            writerAdmission = null,
            replaceCore = { _, _, _ -> "tooLarge:core" },
        )
        assertTrue("Direct second restore while quarantined MUST also be refused", secondDirect is CoreBackup.Result.Failed)
        assertTrue(DoseArchive.isRecoveryQuarantined(app))
        assertTrue(DoseArchive.hasArmedRollback(app))
        assertFalse(
            "Mismatched operationId MUST NOT clear armed rollback dir",
            DoseArchive.clearRollbackSnapshot(app, expectedOperationId = "foreign-operation-id"),
        )
        assertTrue(DoseArchive.hasArmedRollback(app))

        // Competing live mutation MUST STILL be rejected!
        val blockedMutation = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "entered" }
        assertTrue(
            "Live mutation MUST stay blocked while mixed pair is quarantined (got $blockedMutation)",
            blockedMutation is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration,
        )

        // Step 3: Explicit reconciliation restores all-old (240 + Original Matcha) and clears quarantine cleanly!
        assertTrue("Explicit reconciliation must succeed", DoseArchive.reconcileArmedRestore(app))
        assertFalse(DoseArchive.isRecoveryQuarantined(app))
        assertFalse(DoseArchive.hasArmedRollback(app))
        assertEquals(240, readCoreFood(liveCore))
        assertEquals("Original Matcha", BiohackStoreProvider.openOrShut(app).getDoseById("r2-f1a-dose")?.compoundName)
        val afterRecovery = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "live-ok" }
        assertTrue(afterRecovery is ProcessWriterAdmission.AdmissionResult.Executed && afterRecovery.value == "live-ok")
    }

    @Test
    fun `R2-F1b staged restart on both sides of pref update and marker removal preserves all-old debt or rolls forward all-new idempotently`() {
        fun writeCoreDb(file: File, foodVal: Int) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS food_entries (id INTEGER PRIMARY KEY, calories INTEGER)")
                db.execSQL("DELETE FROM food_entries")
                db.execSQL("INSERT INTO food_entries (id, calories) VALUES (1, $foodVal)")
            }
        }
        fun readCoreFood(file: File): Int = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT calories FROM food_entries WHERE id = 1", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
        }

        val liveCore = DoseArchive.coreFile(app).apply { parentFile?.mkdirs() }
        val deviceId = "whoop-r2-debt"

        // Case 1: Crash while phase is ARMED (BEFORE COMMITTED) — even if NoopPrefs was bumped prematurely,
        // restart MUST roll back to food=240 AND restore generation=0 with hasPendingScoringDebt == true!
        writeCoreDb(liveCore, 240)
        NoopPrefs.markSensorGenerationDirtySync(app, reason = "r2-test", deviceId = deviceId)
        assertEquals(0L, NoopPrefs.scoringStoreGeneration(app))
        assertTrue(NoopPrefs.hasPendingScoringDebt(app, deviceId))

        DoseArchive.captureRollbackSnapshot(app)
        assertEquals(DoseArchive.RestoreCommitPhase.ARMED, DoseArchive.commitPhase(app))
        writeCoreDb(liveCore, 999)
        NoopPrefs.bumpScoringStoreGenerationSync(app)
        assertEquals(1L, NoopPrefs.scoringStoreGeneration(app))
        assertFalse(NoopPrefs.hasPendingScoringDebt(app, deviceId))

        val rolledBack = DoseArchive.resumeOrSetAside(app)
        assertTrue("Restart reconciliation on ARMED phase must succeed", rolledBack)
        assertEquals("ARMED restart MUST restore food=240", 240, readCoreFood(liveCore))
        assertEquals("ARMED restart MUST restore prior scoringStoreGeneration=0", 0L, NoopPrefs.scoringStoreGeneration(app))
        assertTrue("ARMED restart MUST preserve dirty scoring debt (debtAfter=true)", NoopPrefs.hasPendingScoringDebt(app, deviceId))
        assertFalse(DoseArchive.hasArmedRollback(app))

        // A committed pair always includes a readable local journal, even for core-only inputs.
        FakeCoreBiohackSeam.install()
        BiohackStoreProvider.openOrShut(app)

        // Case 2: Crash AFTER durable COMMITTED fsync, BEFORE NoopPrefs generation bump!
        // Restart MUST roll forward idempotently to food=999 + generation=1 (clearing old debt) and retire marker!
        DoseArchive.captureRollbackSnapshot(app)
        val op2 = DoseArchive.armedOperationId(app)
        writeCoreDb(liveCore, 999)
        val targetGen2 = DoseArchive.markRestoreCommitted(app, expectedOperationId = op2)
        assertEquals(1L, targetGen2)
        assertEquals(0L, NoopPrefs.scoringStoreGeneration(app)) // crashed BEFORE pref update!

        val rolledForwardPrePref = DoseArchive.resumeOrSetAside(app)
        assertTrue("COMMITTED pre-pref restart must succeed", rolledForwardPrePref)
        assertEquals("COMMITTED restart MUST keep food=999", 999, readCoreFood(liveCore))
        assertEquals("COMMITTED restart MUST advance scoringStoreGeneration to 1", 1L, NoopPrefs.scoringStoreGeneration(app))
        assertFalse("Old store debt MUST be cleared on committed new store", NoopPrefs.hasPendingScoringDebt(app, deviceId))
        assertFalse(DoseArchive.hasArmedRollback(app))

        // Case 3: Crash AFTER durable COMMITTED AND AFTER NoopPrefs generation bump, BEFORE marker removal!
        // Restart MUST keep food=999 and NOT double-bump scoringStoreGeneration (stays 2, not 3)!
        DoseArchive.captureRollbackSnapshot(app)
        val op3 = DoseArchive.armedOperationId(app)
        writeCoreDb(liveCore, 1234)
        val targetGen3 = DoseArchive.markRestoreCommitted(app, expectedOperationId = op3)
        assertEquals(2L, targetGen3)
        DoseArchive.ensureCommittedScoringGeneration(app, targetGen3)
        assertEquals(2L, NoopPrefs.scoringStoreGeneration(app))
        assertTrue(DoseArchive.hasArmedRollback(app)) // crashed BEFORE marker retirement!

        val rolledForwardPostPref = DoseArchive.resumeOrSetAside(app)
        assertTrue("COMMITTED post-pref restart must succeed", rolledForwardPostPref)
        assertEquals(1234, readCoreFood(liveCore))
        assertEquals("Idempotent roll-forward MUST NOT double-bump generation", 2L, NoopPrefs.scoringStoreGeneration(app))
        assertFalse(DoseArchive.hasArmedRollback(app))
    }

    private companion object {
        const val RESTORE_DEBT_DEVICE = "whoop-mega-restore"
        const val RESTORE_DOSE = "mega-restore-dose"
    }

    private fun stageJournalRestore(): File {
        val liveCore = DoseArchive.coreFile(app).apply { parentFile?.mkdirs() }
        fun food(file: File, amount: Int) {
            SQLiteDatabase.openOrCreateDatabase(file, null).use {
                it.execSQL("CREATE TABLE IF NOT EXISTS food_entries (calories INTEGER)")
                it.execSQL("DELETE FROM food_entries")
                it.execSQL("INSERT INTO food_entries VALUES (?)", arrayOf(amount))
            }
        }

        val pending = DoseArchive.pending(app).apply { mkdirs() }
        val newDose = DoseEvent(RESTORE_DOSE, "caffeine", "New Espresso", 150.0, 1_770_010_000L, 5.0)
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        if (store.getDoseById(RESTORE_DOSE) == null) store.logDose(newDose)
        else store.updateDose(newDose)
        val digest = checkNotNull(CoreBackup.stageExportSidecars(app, File(pending, "restored-extras")))
        File(pending, DoseArchive.SWAP_MARKER).writeText(digest)
        food(File(pending, DoseArchive.PREPARED), 999)
        food(liveCore, 240)
        store.updateDose(newDose.copy(compoundName = "Original Matcha", doseMg = 70.0))
        NoopPrefs.of(app).edit().clear().commit()
        NoopPrefs.markSensorGenerationDirtySync(app, reason = "mega-restore", deviceId = RESTORE_DEBT_DEVICE)
        DoseArchive.captureRollbackSnapshot(app)
        File(pending, DoseArchive.PREPARED).copyTo(liveCore, overwrite = true)
        return pending
    }

    private fun commitJournalRestore(pending: File): Long {
        assertEquals(CoreBackup.Result.Imported, CoreBackup.finalizeImport(app, pending, CoreBackup.Result.Imported))
        return DoseArchive.markRestoreCommitted(app, DoseArchive.armedOperationId(app))
    }

    private fun assertTerminalPair(committed: Boolean) {
        val food = SQLiteDatabase.openDatabase(DoseArchive.coreFile(app).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT calories FROM food_entries", null).use { rows ->
                assertTrue(rows.moveToFirst())
                rows.getInt(0)
            }
        }
        assertEquals(if (committed) 999 else 240, food)
        assertEquals(
            if (committed) "New Espresso" else "Original Matcha",
            BiohackStoreProvider.openOrShut(app).getDoseById(RESTORE_DOSE)?.compoundName,
        )
        assertEquals(if (committed) 1L else 0L, NoopPrefs.scoringStoreGeneration(app))
        assertEquals(!committed, NoopPrefs.hasPendingScoringDebt(app, RESTORE_DEBT_DEVICE))
    }

    @Test
    fun `a restore that could not be taken back is taken back at the next start`() {
        stageJournalRestore()
        assertFalse(DoseArchive.rollbackToAllOld(app, replaceJournalFile = { _, _ -> throw java.io.IOException("no space") }))
        assertEquals(DoseArchive.RestoreCommitPhase.QUARANTINED, DoseArchive.commitPhase(app))
        DoseArchive.clearRecoveryQuarantineForTest() // a new process
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertTerminalPair(committed = false)
        assertFalse(DoseArchive.isRecoveryQuarantined(app))
        assertTrue(DoseArchive.wasTakenBack(app))
    }

    /** The settings go into the phone before the restore is decided, so they go back with the two stores. */
    @Test
    fun `a restore that is taken back leaves no setting of the backup`() {
        val profile = app.getSharedPreferences("noop_profile", android.content.Context.MODE_PRIVATE)
        profile.edit().clear().putString("sex", "female").putFloat("made_up", 1.5f).commit()
        val core = DoseArchive.coreDefaults(app).apply { parentFile!!.mkdirs(); writeText("before") }
        stageJournalRestore()
        val before = profile.all
        com.noop.data.BackupSettingsBridge.apply(app, """{"profile.sex":"male","profile.weightKg":90.0,"units.system":"imperial"}""")
        core.writeText("of the backup")
        assertTrue(before != profile.all && NoopPrefs.of(app).contains(NoopPrefs.KEY_UNIT_SYSTEM))

        assertTrue(DoseArchive.rollbackToAllOld(app))
        assertEquals(before, profile.all)
        assertFalse(NoopPrefs.of(app).contains(NoopPrefs.KEY_UNIT_SYSTEM))
        assertEquals("before", core.readText())
        assertTerminalPair(committed = false)
        assertTrue(core.delete())
    }

    @Test
    fun `every start that takes a restore back says so, and one that finishes it does not`() {
        // The app died in the import, before the prepared store was there.
        assertTrue(File(stageJournalRestore(), DoseArchive.PREPARED).delete())
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertTerminalPair(committed = false)
        assertTrue(DoseArchive.wasTakenBack(app))

        // It died in the cleaning up. Nothing but the note knows of the restore afterwards.
        DoseArchive.takenBackWasRead(app)
        stageJournalRestore()
        org.junit.Assert.assertThrows(InterruptedRestore::class.java) {
            DoseArchive.rollbackToAllOld(app, retirePending = { throw InterruptedRestore() })
        }
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertTrue(DoseArchive.wasTakenBack(app))

        // The user has not read it yet, and the next restore is in place.
        commitJournalRestore(stageJournalRestore())
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertTerminalPair(committed = true)
        assertFalse(DoseArchive.wasTakenBack(app))
    }

    @Test
    fun `without the image of an old store nothing is touched, and the app can open with what is there`() {
        stageJournalRestore()
        assertTrue(File(DoseArchive.rollbackDir(app), "old-core.sqlite").delete())
        val live = DoseArchive.coreFile(app).readBytes()
        assertFalse(DoseArchive.rollbackToAllOld(app))
        assertArrayEquals(live, DoseArchive.coreFile(app).readBytes())
        assertEquals(false, DoseArchive.stoppedRestore(app)?.hasDataFromBefore)

        DoseArchive.setAside(app, nowMs = 1L, isAskedWithoutNights = false)
        DoseArchive.clearRecoveryQuarantineForTest()
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertFalse(DoseArchive.isRecoveryQuarantined(app))
        assertArrayEquals(live, DoseArchive.coreFile(app).readBytes())
        val aside = File(app.filesDir, "restore-set-aside-1")
        assertTrue(File(aside, "dose-archive-rollback/old-journal.sqlite").isFile)
        assertTrue(aside.deleteRecursively())
    }

    /** The page of a strap's store that does not open has no way out, so this one may never lead there. */
    @Test
    fun `open with what is there puts aside a strap's store that cannot be read`() {
        for (oldNightsAreWhole in listOf(true, false)) {
            stageJournalRestore()
            val rollback = DoseArchive.rollbackDir(app)
            assertTrue(File(rollback, "old-journal.sqlite").delete())
            if (!oldNightsAreWhole) File(rollback, "old-core.sqlite").writeBytes(byteArrayOf(4, 5, 6))
            DoseArchive.coreFile(app).writeBytes(byteArrayOf(1, 2, 3))
            assertFalse(DoseArchive.rollbackToAllOld(app))
            assertEquals(!oldNightsAreWhole, DoseArchive.stoppedRestore(app)?.opensWithoutNights)

            if (!oldNightsAreWhole) {
                org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                    DoseArchive.setAside(app, nowMs = 2L, isAskedWithoutNights = false)
                }
                assertArrayEquals("nothing moved", byteArrayOf(1, 2, 3), DoseArchive.coreFile(app).readBytes())
                assertTrue(rollback.isDirectory)
            }
            DoseArchive.setAside(app, nowMs = 2L, isAskedWithoutNights = !oldNightsAreWhole)
            val aside = File(app.filesDir, "restore-set-aside-2")
            assertArrayEquals(byteArrayOf(1, 2, 3), File(aside, DoseArchive.coreFile(app).name).readBytes())
            DoseArchive.clearRecoveryQuarantineForTest()
            assertTrue(DoseArchive.resumeOrSetAside(app))
            assertEquals(oldNightsAreWhole, DoseArchive.coreFile(app).isFile)
            if (oldNightsAreWhole) DoseArchive.verifySqliteReadable(DoseArchive.coreFile(app))
            assertTrue(aside.deleteRecursively())
        }
    }

    @Test
    fun `a backup that is in place and cannot be read gives way to the data from before`() {
        val pending = stageJournalRestore()
        commitJournalRestore(pending)
        assertTrue(File(pending, DoseArchive.PREPARED).delete())
        DoseArchive.coreFile(app).writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(DoseArchive.resumeOrSetAside(app))
        assertEquals(DoseArchive.StoppedRestore(backupIsInPlace = true, hasDataFromBefore = true, needBytes = null), DoseArchive.stoppedRestore(app))

        DoseArchive.goBackAtNextStart(app)
        DoseArchive.clearRecoveryQuarantineForTest()
        assertTrue(DoseArchive.resumeOrSetAside(app))
        assertTerminalPair(committed = false)
    }

    private class InterruptedRestore : Error()

    @Test
    fun `journal-bearing terminal restore stops never replay a prepared pair on repeated restart`() {
        for (stop in listOf("committed", "swap marker cleared", "pending retired", "rollback verified")) {
            val pending = stageJournalRestore()
            val operationId = checkNotNull(DoseArchive.armedOperationId(app))
            val committed = stop != "rollback verified"
            if (committed) {
                DoseArchive.ensureCommittedScoringGeneration(app, commitJournalRestore(pending))
                if (stop != "committed") {
                    assertTrue(File(pending, DoseArchive.SWAP_MARKER).delete())
                    assertFalse(DoseArchive.clearRollbackSnapshot(app, operationId))
                }
                if (stop == "pending retired") {
                    DoseArchive.retire(pending)
                    assertTrue(DoseArchive.clearRollbackSnapshot(app, operationId))
                }
            } else {
                org.junit.Assert.assertThrows(InterruptedRestore::class.java) {
                    DoseArchive.rollbackToAllOld(app, retirePending = { throw InterruptedRestore() })
                }
                assertEquals(DoseArchive.RestoreCommitPhase.ROLLED_BACK, DoseArchive.commitPhase(app))
                assertEquals(operationId, DoseArchive.armedOperationId(app))
                assertTrue(File(pending, DoseArchive.PREPARED).isFile)
            }
            assertTerminalPair(committed)
            repeat(2) {
                assertTrue(stop, DoseArchive.resumeOrSetAside(app))
                assertTerminalPair(committed)
                assertFalse(pending.exists())
                assertFalse(DoseArchive.hasArmedRollback(app))
            }
        }
    }

    @Test
    fun `rollback interrupted before verification completes resumes rollback with prepared pair intact`() {
        val pending = stageJournalRestore()
        org.junit.Assert.assertThrows(InterruptedRestore::class.java) {
            DoseArchive.rollbackToAllOld(app, remountJournal = { throw InterruptedRestore() })
        }
        assertEquals(DoseArchive.RestoreCommitPhase.ROLLING_BACK, DoseArchive.commitPhase(app))
        assertTrue(File(pending, DoseArchive.PREPARED).isFile)
        repeat(2) {
            assertTrue(DoseArchive.resumeOrSetAside(app))
            assertTerminalPair(committed = false)
        }
    }

    @Test
    fun `startup interruption after committed decision retires the same pair on relaunch`() {
        val pending = stageJournalRestore()
        val barrier = StartupScoringReconcileBarrier()
        org.junit.Assert.assertThrows(InterruptedRestore::class.java) {
            NoopApplication.recoverDoseArchiveBeforeOpeningStores(app, barrier) { context ->
                DoseArchive.resumeOrSetAside(context, finalize = { _, dir, _ ->
                    assertEquals(pending, dir)
                    DoseArchive.ensureCommittedScoringGeneration(app, commitJournalRestore(dir))
                    assertTrue(File(dir, DoseArchive.SWAP_MARKER).delete())
                    throw InterruptedRestore()
                })
            }
        }
        assertTerminalPair(committed = true)
        repeat(2) {
            assertTrue(NoopApplication.recoverDoseArchiveBeforeOpeningStores(app, StartupScoringReconcileBarrier()))
            assertTerminalPair(committed = true)
        }
        assertFalse(pending.exists())
        assertFalse(DoseArchive.hasArmedRollback(app))
    }

    @Test
    fun `both committed recovery entry points verify both stores or keep admission closed`() = runBlocking {
        val admission = ProcessWriterAdmission(isRecoveryQuarantined = { DoseArchive.isRecoveryQuarantined(app) })
        for (recoverViaRollback in listOf(false, true)) {
            for (damageCore in listOf(false, true)) {
                for (damage in listOf("missing", "truncated", "unreadable")) {
                    for (keepPrepared in listOf(false, true)) {
                        val pending = stageJournalRestore()
                        commitJournalRestore(pending)
                        val live = if (damageCore) DoseArchive.coreFile(app) else DoseArchive.journalFile(app)
                        BiohackStoreProvider.replaceMountedDatabase {
                            when (damage) {
                                "missing" -> assertTrue(live.delete())
                                "truncated" -> live.writeBytes(byteArrayOf(1, 2, 3))
                                else -> live.writeBytes("SQLite format 3\u0000".toByteArray() + ByteArray(496))
                            }
                        }
                        val prepared = File(pending, DoseArchive.PREPARED)
                        val saved = File(tmp.root, "removed-prepared.sqlite")
                        if (!keepPrepared) prepared.copyTo(saved, overwrite = true).also { assertTrue(prepared.delete()) }

                        val recovered = if (recoverViaRollback) DoseArchive.rollbackToAllOld(app)
                            else DoseArchive.resumeOrSetAside(app)
                        val case = "rollback=$recoverViaRollback core=$damageCore damage=$damage prepared=$keepPrepared"
                        assertEquals(case, keepPrepared, recovered)
                        if (!keepPrepared) {
                            assertTrue(case, DoseArchive.hasArmedRollback(app))
                            assertTrue(case, DoseArchive.isRecoveryQuarantined(app))
                            assertTrue(case, pending.exists())
                            assertEquals(0L, NoopPrefs.scoringStoreGeneration(app))
                            assertTrue(NoopPrefs.hasPendingScoringDebt(app, RESTORE_DEBT_DEVICE))
                            assertTrue(admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "entered" }
                                is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
                            val barrier = StartupScoringReconcileBarrier()
                            assertFalse(NoopApplication.recoverDoseArchiveBeforeOpeningStores(app, barrier))
                            assertTrue(barrier.isFailed)
                            saved.copyTo(prepared)
                            assertTrue(DoseArchive.resumeOrSetAside(app))
                        }
                        assertTerminalPair(committed = true)
                        assertFalse(DoseArchive.hasArmedRollback(app))
                        assertFalse(DoseArchive.isRecoveryQuarantined(app))
                        assertTrue(admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "entered" }
                            is ProcessWriterAdmission.AdmissionResult.Executed)
                    }
                }
            }
        }
    }

    @Test
    fun `R2-F10a BackupSync backupNow and restoreFrom obey single global lock order without ABBA deadlock across both schedules cancellation and Sample flip`() = runBlocking {
        val admission = ProcessWriterAdmission()
        BackupSyncPrefs.setTreeUri(app, Uri.parse("content://com.example.provider/tree/r2-lock"))
        BackupSyncPrefs.setAutoEnabled(app, true)
        val dummyUri = Uri.parse("content://com.example.provider/doc/restore.noopbak")
        val emptyZip = java.io.ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry(DoseArchive.CORE))
                zos.write("not-sqlite".toByteArray())
                zos.closeEntry()
            }
            bos.toByteArray()
        }

        // Schedule 1 (Examiner exact ABBA scenario): restoreFrom pauses inside importer, backup starts concurrently,
        // then restoreFrom calls real CoreBackup.restore with the SAME writerAdmission!
        kotlinx.coroutines.withTimeout(5_000L) {
            val restoreEntered = CompletableDeferred<Unit>()
            val resumeRestore = CompletableDeferred<Unit>()
            val reachedReplace = AtomicBoolean(false)
            val restoreJob = async(Dispatchers.IO) {
                BackupSync.restoreFromSuspending(
                    context = app,
                    uri = dummyUri,
                    allowOversize = false,
                    writerAdmission = admission,
                    importer = { ctx, _, large ->
                        restoreEntered.complete(Unit)
                        runBlocking { resumeRestore.await() }
                        val res = CoreBackup.restore(
                            context = ctx,
                            input = ByteArrayInputStream(emptyZip),
                            allowOversize = large,
                            writerAdmission = admission,
                            replaceCore = { _, _, _ ->
                                reachedReplace.set(true)
                                "tooLarge:core"
                            },
                        )
                        DataBackup.mapImportResult(res)
                    },
                )
            }
            restoreEntered.await()
            val backupDone = AtomicBoolean(false)
            val backupJob = async(Dispatchers.IO) {
                val ok = BackupSync.backupNowSuspending(
                    context = app,
                    writerAdmission = admission,
                    snapshotWriter = { _, _ -> dummyUri },
                    pruner = { _, _ -> },
                )
                backupDone.set(ok)
                ok
            }
            kotlinx.coroutines.delay(40L)
            resumeRestore.complete(Unit)
            val restoreRes = restoreJob.await()
            assertTrue("Restore MUST reach replaceCore without ABBA deadlock", reachedReplace.get())
            assertTrue("Expected TooLarge result from restore", restoreRes is DataBackup.ImportResult.TooLarge)
            // Backup waited cleanly on writerAdmission and finishes (rejected on stale gen or completes cleanly) without hanging!
            backupJob.await()
            val probe = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "probe-ok" }
            assertTrue("No abandoned lease after Schedule 1", probe is ProcessWriterAdmission.AdmissionResult.Executed)
        }

        // Schedule 2 (Reverse): backupNowSuspending pauses inside snapshotWriter, restoreFromSuspending starts concurrently!
        kotlinx.coroutines.withTimeout(5_000L) {
            val backupEntered = CompletableDeferred<Unit>()
            val resumeBackup = CompletableDeferred<Unit>()
            val backupJob = async(Dispatchers.IO) {
                BackupSync.backupNowSuspending(
                    context = app,
                    writerAdmission = admission,
                    snapshotWriter = { _, _ ->
                        backupEntered.complete(Unit)
                        runBlocking { resumeBackup.await() }
                        dummyUri
                    },
                    pruner = { _, _ -> },
                )
            }
            backupEntered.await()
            val restoreJob = async(Dispatchers.IO) {
                BackupSync.restoreFromSuspending(
                    context = app,
                    uri = dummyUri,
                    allowOversize = false,
                    writerAdmission = admission,
                    importer = { _, _, _ -> DataBackup.ImportResult.NeedsRestart() },
                )
            }
            kotlinx.coroutines.delay(40L)
            resumeBackup.complete(Unit)
            assertTrue(backupJob.await())
            assertTrue(restoreJob.await() is DataBackup.ImportResult.NeedsRestart)
        }

        // Schedule 3: Cancelled restore + pending Sample mode switch leaves zero abandoned leases!
        kotlinx.coroutines.withTimeout(5_000L) {
            val holdBackup = CompletableDeferred<Unit>()
            val backupStarted = CompletableDeferred<Unit>()
            val holdingJob = async(Dispatchers.IO) {
                BackupSync.backupNowSuspending(
                    context = app,
                    writerAdmission = admission,
                    snapshotWriter = { _, _ ->
                        backupStarted.complete(Unit)
                        runBlocking { holdBackup.await() }
                        dummyUri
                    },
                    pruner = { _, _ -> },
                )
            }
            backupStarted.await()
            val cancelledRestore = async(Dispatchers.IO) {
                BackupSync.restoreFromSuspending(
                    context = app,
                    uri = dummyUri,
                    writerAdmission = admission,
                    importer = { _, _, _ -> DataBackup.ImportResult.NeedsRestart() },
                )
            }
            val sampleEnterJob = async(Dispatchers.IO) { admission.enterSampleMode() }
            kotlinx.coroutines.delay(30L)
            cancelledRestore.cancel()
            holdBackup.complete(Unit)
            holdingJob.await()
            sampleEnterJob.await()
            assertTrue("Pending Sample flip must settle cleanly", admission.isSampleMode)
            admission.exitSampleMode()
            val postProbe = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "recovered" }
            assertTrue("Zero abandoned lease after cancel + Sample switch", postProbe is ProcessWriterAdmission.AdmissionResult.Executed)
        }
    }

    @Test
    @Config(shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun `R2-F10b stale daily summary widget push latched across Sample enter and exit leaves widget prefs untouched`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val widgetPrefs = app.getSharedPreferences("noop_widget", android.content.Context.MODE_PRIVATE)
        widgetPrefs.edit().clear().commit()

        val probeEntered = CompletableDeferred<Unit>()
        val resumeProbe = CompletableDeferred<Unit>()
        WidgetSnapshotStore.placementProbeOverride = {
            probeEntered.complete(Unit)
            runBlocking { resumeProbe.await() }
            true
        }

        val summaryGenBefore = admission.currentGeneration()
        val stalePushJob = async(Dispatchers.IO) {
            pushDailySummaryWidgetSnapshot(
                context = app,
                writerAdmission = admission,
                expectedGeneration = summaryGenBefore,
                snap = WidgetSnapshot(
                    recoveryPct = 79,
                    restPct = 82,
                    strainTenths = 44,
                    heartRate = 60,
                    batteryPct = 88,
                    connected = true,
                    updatedAtMs = 9_000L,
                ),
            )
        }

        // Wait until the old summary push is inside WidgetSnapshotStore.hasAnyPlacedWidget(...)!
        probeEntered.await()
        // Complete a full Sample enter -> exit round-trip while the old 79% push is latched!
        admission.enterSampleMode()
        assertEquals("Mid-Sample widget recovery must stay -1", -1, widgetPrefs.getInt("recovery", -1))
        admission.exitSampleMode()
        assertTrue("Generation must have advanced across Sample round-trip", admission.currentGeneration() > summaryGenBefore)

        // Resume the old 79% summary push -> MUST reject on stale summaryGenBefore and write ZERO prefs!
        resumeProbe.complete(Unit)
        stalePushJob.await()
        assertEquals("Stale 79% summary push crossing a Sample session MUST leave saved == -1", -1, widgetPrefs.getInt("recovery", -1))
    }

    @Test
    fun `R2-F8 HC-only Today hero and Twin surface real metrics and Day 5 suppresses unearned Day 4 comparison`() {
        // 8a: HC-only day (CoreRead.day == null, populated health-connect row with fractional SpO2 0.97)
        val hcRow = DailyMetric(
            deviceId = "health-connect",
            day = "2026-12-10",
            totalSleepMin = 415.0,
            restingHr = 52,
            avgHrv = 42.0,
            spo2Pct = 0.97,
            recovery = null,
        )
        val (mergedDays, _) = mergeDailyMetricsWithSourcePolicy(listOf(hcRow))
        val hcMerged = mergedDays.single()
        val calDay1 = resolveCalibrationStatus(mergedDays, "2026-12-10")
        val (hcHeroDay, hcYesterday, hcTwin) = resolveTodayHeroFromInputs(
            coreDay = null, // mirrors CoreRead.day returning null on HC-only installs
            mergedMetric = hcMerged,
            selectedDateCalibration = calDay1,
            yesterdayRawRecovery = null,
            yesterdayCalibration = GooseCalibrationStatus(0, 0),
            isPastDay = false,
        )
        assertNotNull("HC-only Today hero MUST NOT be null when health-connect row exists", hcHeroDay)
        assertEquals(415.0, hcHeroDay!!.sleepMinutes!!, 1e-6)
        assertEquals(52, hcHeroDay.restingHr)
        assertEquals(42.0, hcHeroDay.hrv!!, 1e-6)
        assertEquals(97.0, hcHeroDay.spo2!!, 1e-6)
        assertEquals(listOf("health-connect"), hcHeroDay.heroSource)
        assertNull("Uncalibrated HC-only day MUST keep charge null", hcHeroDay.charge)
        assertNull(hcYesterday)
        assertTrue("Twin readout must be valid on HC-only day", hcTwin.isValid)

        // Verify Twin carries HC-only sleep + RHR signals once calibrated (5 qualifying HC nights)!
        val hc5Nights = (7..11).map { d ->
            DailyMetric(
                deviceId = "health-connect",
                day = "2026-12-${"%02d".format(d)}",
                totalSleepMin = 415.0,
                restingHr = 52,
                avgHrv = 42.0,
                spo2Pct = 97.0,
                recovery = if (d == 11) 85.0 else 91.0,
            )
        }
        val cal5 = resolveCalibrationStatus(hc5Nights, "2026-12-11")
        val cal4 = resolveCalibrationStatus(hc5Nights, "2026-12-10")
        assertTrue("Day 5 has 4 prior nights -> Recovery permitted", cal5.canShowRecoveryPct)
        assertFalse("Day 4 has only 3 prior nights -> Recovery suppressed", cal4.canShowRecoveryPct)

        // 8b: Day 5 view with raw Day 4 comparison charge 91.0 -> Day 5 keeps 85.0, Day 4 comparison MUST stay null!
        val (day5Hero, day4Comparison, day5Twin) = resolveTodayHeroFromInputs(
            coreDay = null,
            mergedMetric = hc5Nights.last(),
            selectedDateCalibration = cal5,
            yesterdayRawRecovery = 91.0,
            yesterdayCalibration = cal4,
            isPastDay = false,
        )
        assertEquals(85.0, day5Hero!!.charge!!, 1e-9)
        assertNull("Day 5 view MUST suppress Day 4's unearned 91.0 comparison by Day 4's own eligibility", day4Comparison)
        assertNull(resolveComparisonRecoveryForDate(91.0, cal4))
        assertEquals(85.0, resolveComparisonRecoveryForDate(85.0, cal5)!!, 1e-9)
        assertTrue("Calibrated HC-only Twin must render real sleep/RHR signals", day5Twin.text.contains("6h 55m"))
    }

    // ---------------------------------------------------------------------------------------------
    // Test helpers
    // ---------------------------------------------------------------------------------------------

    private class RecordingHealthConnectDao : WhoopDao by StoreWhoopDao() {
        val committedDailyMetrics = mutableListOf<DailyMetric>()
        val upsertedWorkouts = mutableListOf<WorkoutRow>()
        val upsertedMetricSeries = mutableListOf<MetricSeriesRow>()

        override suspend fun device(id: String): DeviceRow? = null
        override suspend fun upsertDevice(device: DeviceRow) = Unit
        override suspend fun dailyMetricDeviceIds(): List<String> = emptyList()
        override suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String> = emptyList()
        override suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean {
            committedDailyMetrics += metric
            return true
        }
        override suspend fun upsertAppleDaily(rows: List<AppleDaily>) = Unit
        override suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>) { upsertedMetricSeries += rows }
        override suspend fun upsertWorkouts(rows: List<WorkoutRow>) { upsertedWorkouts += rows }
        override suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int): List<WorkoutRow> = emptyList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun readRequestRecordType(req: ReadRecordsRequest<out Record>): kotlin.reflect.KClass<out Record> {
        val field = req.javaClass.getDeclaredField("recordType").apply { isAccessible = true }
        return field.get(req) as kotlin.reflect.KClass<out Record>
    }

    private fun readRequestPageToken(req: ReadRecordsRequest<out Record>): String? {
        val field = req.javaClass.getDeclaredField("pageToken").apply { isAccessible = true }
        return field.get(req) as String?
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Record> fakeReadResponse(records: List<T>, nextToken: String?): ReadRecordsResponse<T> {
        val ctor = ReadRecordsResponse::class.java.declaredConstructors.first { it.parameterCount == 2 }
        ctor.isAccessible = true
        return ctor.newInstance(records, nextToken) as ReadRecordsResponse<T>
    }

    private fun fakeHealthConnectClient(
        grantedPermissions: Set<String>,
        throwOnPermissions: Throwable? = null,
        onChangesCalled: () -> Unit,
        readHandler: (ReadRecordsRequest<out Record>) -> ReadRecordsResponse<out Record>,
    ): HealthConnectClient {
        val permController = Proxy.newProxyInstance(
            PermissionController::class.java.classLoader,
            arrayOf(PermissionController::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getGrantedPermissions" -> {
                    if (throwOnPermissions != null) throw throwOnPermissions
                    grantedPermissions
                }
                else -> Unit
            }
        } as PermissionController

        return Proxy.newProxyInstance(
            HealthConnectClient::class.java.classLoader,
            arrayOf(HealthConnectClient::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getPermissionController" -> permController
                "readRecords" -> {
                    @Suppress("UNCHECKED_CAST")
                    val req = args!![0] as ReadRecordsRequest<out Record>
                    readHandler(req)
                }
                "getChanges", "getChangesToken" -> {
                    onChangesCalled()
                    throw AssertionError("Changes API must not be invoked during Day-0 bounded sync")
                }
                else -> Unit
            }
        } as HealthConnectClient
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
