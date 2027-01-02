package com.noop.ui

import com.noop.biohack.DueTakeReceipt
import com.noop.biohack.civilInterval
import com.noop.domain.logicalDay
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.work.ListenableWorker
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.ScheduledDoseConfirmation
import com.noop.biohack.CoreBiohackStore
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.ble.HistoryCoreStandIn
import com.noop.ble.HistorySync
import com.noop.ble.PrefsScoringDebtStore
import com.noop.ble.ScoringDebtRecovery
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.give
import com.noop.ble.control.StrapOperationalTruth
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.InMemoryRawChunkArchive
import com.noop.core.CoreRead
import com.noop.data.CannedDue
import com.noop.prefs.NoopPrefs
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.stability.DrainFreshnessStatus
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthEvaluator
import com.noop.stability.SystemHealthInput
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.EditedWallTimeState
import com.noop.ui.capture.boundEditedDoseEpochSec
import com.noop.ui.capture.resolvePickedWallTimeState
import com.noop.ui.today.TodayDoseWriteController
import com.noop.ui.today.TodayDoseWriteOutcome
import com.noop.ui.today.TodayDoseWriteState
import com.noop.biohack.captureWindowSec
import com.noop.ui.capture.formatWallHm24
import com.noop.ui.capture.parseCaptureTimeState
import com.noop.ui.capture.reconcileCaptureTimeZone
import com.noop.ui.capture.resolveCaptureTimeState
import com.noop.ui.capture.resolveEditedWallTimeState
import com.noop.ui.capture.validateCaptureSaveEpochSec
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseDueSlots
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DoseReconcileOutcome
import com.noop.widget.DoseTakeResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Contract, negative-control, and Mode 3 Socratic regression suite for Goal `R1-02` (`r1a-android`):
 * - Original NC-1..NC-5
 * - Repair Round 1 regressions for ALL NINE Examiner defects: `2A`, `2B`, `2C`, `2D`, `3A`, `3B`, `3C`, `3D`, `4A`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseR1aAndroidContractsTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPrefs() {
        NoopPrefs.of(app).edit().clear().commit()
        NoopPrefs.resetFailedScoredCommitFallbackForTest()
        DoseLoopPrefs.clearStale(app)
        DoseLoopPrefs.setReminders(app, false)
    }

    // ---------------------------------------------------------------------------------------------
    // 2A: Durable pre-commit dirty intent BEFORE insert / ACK / owner retirement (fail-closed)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `2A - a sync notes that scores are due before the core stores a block and before the strap is told, and tells nothing when it cannot`() = runBlocking {
        val deviceA = "whoop-device-a"
        val start = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8))
        val rec = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62)
        val end = SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_END,
            2,
            1_760_000_010L,
            SyntheticStrapHistory.buildNonDerivableToken(1010L),
        )
        var isDueWhenTheCoreStores = false
        var isDueWhenTheStrapIsTold = false
        var isPublished = false
        var ref: HistorySync? = null
        fun syncOf(device: String, note: () -> Boolean, told: () -> Unit) = HistorySync(
            deviceId = device,
            core = HistoryCoreStandIn().apply { whileWaiting = { isDueWhenTheCoreStores = NoopPrefs.hasPendingScoringDebt(app, device) } }
                .let { core -> { core } },
            ledger = { InMemoryHistoryOffloadLedger() },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { told(); AckDisposition.SENT },
            mayTell = { true },
            generation = { 1 },
            storedByCore = { _, _ -> com.noop.data.InsertCounts() },
            noteScoresDue = { note() },
            onBlockStored = { isPublished = true },
            wallClockMs = { 1_760_001_000_000L },
        )
        val sync = syncOf(deviceA, note = { NoopPrefs.markSensorGenerationDirtySync(app, "pre_commit_intent", deviceA); true }) {
            isDueWhenTheStrapIsTold = NoopPrefs.hasPendingScoringDebt(app, deviceA)
            // The link goes right after the strap was told, before anything else is done with the block.
            ref?.linkEnded()
        }
        ref = sync
        sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true)
        for (frame in listOf(start, rec, end)) sync.give(frame)
        assertTrue("2A: noted before the core stores", isDueWhenTheCoreStores)
        assertTrue("2A: and before the strap is told", isDueWhenTheStrapIsTold)
        assertFalse("2A: the sync was over then", isPublished)
        assertTrue(
            "2A: a restart still finds that scores are due for $deviceA",
            PrefsScoringDebtStore(app).hasPendingDebt(deviceA),
        )

        var acksOnFailedIntent = 0
        val failClosed = syncOf("whoop-fail-closed", note = { false }) { acksOnFailedIntent++ }
        failClosed.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true)
        for (frame in listOf(start, rec, end)) failClosed.give(frame)
        assertEquals("2A: when it cannot be noted the strap is not told, and sends the block again", 0, acksOnFailedIntent)
    }

    // ---------------------------------------------------------------------------------------------
    // 2B: Per-device & store-generation scoped debt + BACKLOG retained when mid-pass chunk arrives
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `2B - Device B scoring cannot settle Device A debt and mid-pass chunk keeps BACKLOG`() = runBlocking {
        val deviceA = "whoop-A"
        val deviceB = "whoop-B"
        val debtStore = PrefsScoringDebtStore(app)

        // Commit chunk for Device A.
        assertEquals(1L, debtStore.markDirtySync("pre_commit_intent", deviceA))
        assertTrue(debtStore.hasPendingDebt(deviceA))
        assertFalse(debtStore.hasPendingDebt(deviceB))

        // Switch to Device B and complete Device B's scoring pass -> Device A MUST STILL retain pending debt!
        val passB = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceB,
            full = false,
            isForeground = true,
        ) { _, _ -> true }
        assertTrue(passB.scored)
        assertEquals(StrapOperationalTruth.Scoring.CURRENT, passB.operationalTruth)
        assertTrue("2B: scoring Device B MUST NEVER settle Device A's debt", debtStore.hasPendingDebt(deviceA))
        assertEquals(1L, debtStore.lastDirtyGeneration(deviceA))
        assertEquals(0L, debtStore.lastScoredGeneration(deviceA))

        // Switch back to Device A; during pass 1, a second chunk arrives -> operationalTruth MUST stay BACKLOG!
        val passA1 = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceA,
            full = false,
            isForeground = true,
        ) { backstop, _ ->
            assertFalse("Foreground recovery with debt passes backstop=false", backstop)
            debtStore.markDirtySync("chunk_during_pass", deviceA)
            true
        }
        assertTrue(passA1.scored)
        assertTrue("2B: mid-pass chunk MUST keep scoringPending=true", passA1.scoringPending)
        assertEquals(
            "2B: mid-pass chunk MUST keep BACKLOG instead of overwriting with CURRENT",
            StrapOperationalTruth.Scoring.BACKLOG,
            passA1.operationalTruth,
        )
        assertEquals(1L, passA1.lastScoredGeneration)
        assertEquals(2L, passA1.lastDirtyGeneration)

        // Store-generation mismatch (e.g. restore mid-pass) prevents settling the new store's debt.
        val passStaleStore = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceA,
            full = false,
            isForeground = true,
        ) { _, _ ->
            NoopPrefs.bumpScoringStoreGenerationSync(app)
            debtStore.markDirtySync("post_restore_chunk", deviceA)
            true
        }
        assertTrue("2B: pre-restore pass MUST NOT clear post-restore dirty debt", passStaleStore.scoringPending)
        assertEquals(StrapOperationalTruth.Scoring.BACKLOG, passStaleStore.operationalTruth)

        // Final clean pass clears remaining debt and publishes CURRENT.
        val passFinal = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceA,
            full = false,
            isForeground = true,
        ) { _, _ -> true }
        assertTrue(passFinal.scored)
        assertFalse(passFinal.scoringPending)
        assertEquals(StrapOperationalTruth.Scoring.CURRENT, passFinal.operationalTruth)
    }

    // ---------------------------------------------------------------------------------------------
    // 2C: Background service-only cold start & queued full pass after last activity stops
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `2C - background startup and queued full=true after last activity stops NEVER force backstop=false`() = runBlocking {
        val debtStore = PrefsScoringDebtStore(app)
        debtStore.markDirtySync("pre_commit_intent", "my-whoop")

        // Service-only cold start (isForeground = false, full = false) -> MUST pass backstop=true.
        var sawBackstopColdBg = false
        val coldBg = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = "my-whoop",
            full = false,
            isForeground = false,
        ) { backstop, _ ->
            sawBackstopColdBg = backstop
            false // refused by RescoreBackgroundPolicy
        }
        assertTrue("2C: background cold start MUST pass backstop=true", sawBackstopColdBg)
        assertTrue(coldBg.passedBackstopFlag)
        assertTrue(coldBg.scoringPending)
        assertEquals("deferred_background", coldBg.deferredReason)

        // Queued full=true request consumed AFTER last activity stopped (isForeground = false) -> STILL backstop=true!
        var sawBackstopQueuedAfterStop = false
        val afterStop = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = "my-whoop",
            full = true,
            isForeground = false,
        ) { backstop, _ ->
            sawBackstopQueuedAfterStop = backstop
            false
        }
        assertTrue("2C: queued full=true after last activity stops MUST NOT bypass backstop=true", sawBackstopQueuedAfterStop)
        assertTrue(afterStop.passedBackstopFlag)
        assertTrue(afterStop.scoringPending)

        // Actual confirmed foreground transition (isForeground = true) -> admits immediately with backstop=false.
        var sawBackstopFg = true
        val fg = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = "my-whoop",
            full = false,
            isForeground = true,
        ) { backstop, _ ->
            sawBackstopFg = backstop
            true
        }
        assertFalse("2C: confirmed foreground recovery MUST pass backstop=false", sawBackstopFg)
        assertTrue(fg.scored)
        assertFalse(fg.scoringPending)
    }

    // ---------------------------------------------------------------------------------------------
    // 2D: ProcessWriterAdmission restore generation bump, nested re-entry rejection, Today/Widget routing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `2D - Restore invalidates queued writers, nested re-entry rejects without deadlock, and Sample blocks Today and Widget`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val gen1 = admission.currentGeneration()

        // 1. Capture gen 1 -> admit RESTORE (bumps generation!) -> queued SCORING(gen 1) MUST be rejected!
        val restoreResult = admission.admit(ProcessWriterAdmission.Kind.RESTORE, expectedGeneration = gen1) { "restored" }
        assertTrue(restoreResult is ProcessWriterAdmission.AdmissionResult.Executed)
        val postRestoreGen = admission.currentGeneration()
        assertTrue("2D: RESTORE MUST bump generation counter", postRestoreGen > gen1)

        var staleScoringRan = false
        val staleScoring = admission.admit(ProcessWriterAdmission.Kind.SCORING, expectedGeneration = gen1) {
            staleScoringRan = true
        }
        assertTrue("2D: queued SCORING(gen 1) after RESTORE MUST be RejectedStaleGeneration, got $staleScoring",
            staleScoring is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertFalse(staleScoringRan)

        // 2. Nested re-entry without explicit lease rejects immediately (0 deadlock!), while explicit lease succeeds!
        val nestedResult = withTimeout(500L) {
            admission.admitWithLease(ProcessWriterAdmission.Kind.SCORING) { lease ->
                val unleased = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "should_not_run" }
                assertTrue("2D: unleased nested admit MUST immediately return RejectedNestedReentry",
                    unleased is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry)
                val leased = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, lease = lease) { "leased_ok" }
                assertTrue("2D: explicit lease MUST execute cleanly inside outer scope",
                    leased is ProcessWriterAdmission.AdmissionResult.Executed)
                (leased as ProcessWriterAdmission.AdmissionResult.Executed).value
            }
        }
        assertTrue(nestedResult is ProcessWriterAdmission.AdmissionResult.Executed && nestedResult.value == "leased_ok")

        // 3. Entering Sample mode blocks BOTH Today dose writes AND Glance widget Take!
        val store = InMemoryBiohackStore()
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 8)
        val nowSec = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val sched = DoseSchedule(
            id = "sched_sample_guard",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            startEpochSec = day.minusDays(2).atTime(8, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(50.0, DoseUnit.MG), 24.0, 30, "50 mg")),
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
        )
        store.upsertSchedule(sched)
        val dueItem = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = sched.id,
            slotKey = PkSnapshotLoader.dailyScheduleSlotKey(sched.id, day.toString()),
            compoundId = sched.compoundId,
            compoundName = "Caffeine",
            doseQuantity = DoseQuantity(50.0, DoseUnit.MG),
            scheduledEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            stepIndex = 0,
            stepLabel = "50 mg",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 5.0,
        )

        admission.enterSampleMode()
        val todaySampleOutcome = TodayDoseWriteController.confirmStreamDue(
            state = TodayDoseWriteState(),
            item = dueItem,
            store = store,
            nowEpochSec = nowSec,
            ioDispatcher = Dispatchers.Unconfined,
            writerAdmission = admission,
        )
        assertTrue(
            "2D/M2: Sample mode Today dose write confirms in-memory session",
            todaySampleOutcome is TodayDoseWriteOutcome.Confirmed,
        )
        assertEquals(
            "2D/M2: Sample mode Today dose write stays in sampleSession",
            1,
            admission.sampleSession.value.loggedDoses.size,
        )
        assertTrue("2D: Sample mode MUST leave live store empty", store.listAllDoses().isEmpty())

        val widgetBlocked = DoseDueSlots.take(
            source = CannedDue.source(store, zone),
            store = store,
            specs = ClinicalCatalog.ALL,
            drawn = DoseDueSlots.resolve(CannedDue.source(store, zone), store, ClinicalCatalog.ALL, nowSec, zone).due.first().drawn,
            nowSec = nowSec,
            zone = zone,
            writerAdmission = admission,
        )
        assertEquals("2D: Sample mode MUST reject Glance widget Take", DoseTakeResult.NotTakeable, widgetBlocked)
        assertTrue("2D: Sample mode MUST leave store empty after widget Take", store.listAllDoses().isEmpty())

        // Serialization check: live writes execute cleanly after exiting Sample mode.
        val liveGen = admission.exitSampleMode()
        val enteredHc = CompletableDeferred<Unit>()
        val releaseHc = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val hcJob = async(Dispatchers.Default) {
            admission.admit(ProcessWriterAdmission.Kind.DAY0_HC_IMPORT, expectedGeneration = liveGen) {
                order += "hc_start"; enteredHc.complete(Unit); releaseHc.await(); order += "hc_end"
            }
        }
        enteredHc.await()
        val scoreJob = async(Dispatchers.Default) {
            admission.admit(ProcessWriterAdmission.Kind.SCORING, expectedGeneration = liveGen) { order += "score" }
        }
        releaseHc.complete(Unit)
        hcJob.await(); scoreJob.await()
        assertEquals(listOf("hc_start", "hc_end", "score"), order)
    }

    // ---------------------------------------------------------------------------------------------
    // NC-2: PEEK vs Drain freshness honesty (`SystemHealthEvaluator`)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `negative control 2 - SystemHealthEvaluator on Peek-only never returns OK and separates contact from drain`() {
        val nowMs = 1_800_000_000_000L
        val hourMs = 3_600_000L
        assertFalse("History ACK safety gate must remain opt-in default false", NoopPrefs.historyAckEnabled(app))

        val baseInput = SystemHealthInput(
            nowMs = nowMs,
            lastHistorySyncAtSec = null,
            bluetoothEnabled = true,
            hasPairedStrap = true,
            dbQuickCheckOk = true,
            combinedDbBytes = 40L * 1024L * 1024L,
            freeDiskBytes = 4_096L * 1024L * 1024L,
            backupAutoEnabled = true,
            backupFolderArmed = true,
            lastBackupMs = nowMs - 2 * hourMs,
            lastCrashPresent = false,
            safeModeActive = false,
            batteryOptimizationExempt = true,
            blePermissionsGranted = true,
            notificationsGranted = true,
            historyAckEnabled = false,
            lastHistoryPeekAtSec = (nowMs - 15 * 60_000L) / 1000L,
        )

        val peekReport = SystemHealthEvaluator.evaluate(baseInput)
        val syncItem = peekReport.checks.first { it.id == HealthCheckId.SYNC_FRESHNESS }
        assertNotEquals("Peek-only MUST NEVER return HealthStatus.OK", HealthStatus.OK, syncItem.status)
        assertEquals(HealthStatus.WARN, syncItem.status)
        assertEquals(DrainFreshnessStatus.PEEK_ONLY, syncItem.drainFreshness)
        assertEquals(DrainFreshnessStatus.PEEK_ONLY, peekReport.drainFreshness)
        assertEquals(HealthStatus.OK, peekReport.contactHealth)
        assertNotEquals(HealthStatus.OK, peekReport.overall)

        val healthyReport = SystemHealthEvaluator.evaluate(
            baseInput.copy(
                historyAckEnabled = true,
                lastHistorySyncAtSec = (nowMs - 1 * hourMs) / 1000L,
                lastHistoryPeekAtSec = null,
                scoringPending = false,
            ),
        )
        assertEquals(HealthStatus.OK, healthyReport.overall)
        assertEquals(DrainFreshnessStatus.DRAINING_FRESH, healthyReport.drainFreshness)
    }

    // ---------------------------------------------------------------------------------------------
    // 3B: prev-day 02:00 isolation & [04:00, 04:00) totals. The slot windows (3A) are the core's (`DoseDueSlots`), tested there.
    // ---------------------------------------------------------------------------------------------

    /** The daily schedule a due row came from, so the store has the dose the core would store for it. */
    private fun scheduleFor(item: PkPendingScheduleItem) = DoseSchedule(
        id = item.scheduleId, compoundId = item.compoundId, startEpochSec = item.scheduledEpochSec - 2L * 86_400L,
        steps = listOf(TitrationStep(0, item.doseQuantity, 24.0, 60, item.stepLabel)), route = item.route, formulation = item.formulation,
    )

    // ---------------------------------------------------------------------------------------------
    // 3C & NC-3: Honest Today writes, mixed-ownership [A, B] Undo isolation, and atomic multi-row Undo
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `3C and NC-3 - Today stack Undo deletes ONLY newly inserted B preserving Widget A, and fails atomically`() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 8)
        val nowSec = day.atTime(9, 0).toEpochSecond(zone)
        val itemA = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = "sched_A",
            slotKey = PkSnapshotLoader.dailyScheduleSlotKey("sched_A", day.toString()),
            compoundId = ClinicalCatalog.CAFFEINE.id,
            compoundName = "Caffeine",
            doseQuantity = DoseQuantity(50.0, DoseUnit.MG),
            scheduledEpochSec = day.atTime(8, 0).toEpochSecond(zone),
            stepIndex = 0,
            stepLabel = "50 mg",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 5.0,
        )
        val itemB = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = "sched_B",
            slotKey = PkSnapshotLoader.dailyScheduleSlotKey("sched_B", day.toString()),
            compoundId = ClinicalCatalog.L_THEANINE.id,
            compoundName = "L-Theanine",
            doseQuantity = DoseQuantity(200.0, DoseUnit.MG),
            scheduledEpochSec = day.atTime(8, 0).toEpochSecond(zone),
            stepIndex = 0,
            stepLabel = "200 mg",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 1.1,
        )

        // Examiner 3C exact race on CoreBiohackStore backed by FakeCoreBiohackSeam:
        // Widget already inserted A (with its own UUID row ID and externalRefId = itemA.slotKey).
        val dbName = "r1a_3c_undo_race_${System.nanoTime()}.db"
        val sqliteStore = FakeCoreBiohackSeam.openStore(app, dbName, zoneId = zone)
        try {
            sqliteStore.upsertSchedule(scheduleFor(itemA))
            sqliteStore.upsertSchedule(scheduleFor(itemB))
            val widgetDoseA = itemA.toConfirmDoseEvent(nowSec - 5L, zone).copy(id = "widget_row_A_uuid")
            assertTrue(sqliteStore.confirmScheduledDose(itemA.scheduleId, itemA.slotKey, widgetDoseA))

            // Today confirms stack [A, B] -> SQLite skips pre-existing A and inserts ONLY B!
            val confirmed = TodayDoseWriteController.confirmScheduleStack(
                state = TodayDoseWriteState(),
                items = listOf(itemA, itemB),
                streamStickySlotKey = null,
                store = sqliteStore,
                nowEpochSec = nowSec,
                ioDispatcher = Dispatchers.Unconfined,
            )
            assertTrue(confirmed is TodayDoseWriteOutcome.Confirmed)
            assertEquals("3C: Today's receipt MUST contain ONLY newly inserted [B]", listOf(itemB), confirmed.state.loggedDue)
            assertFalse("3C: Widget's pre-existing A MUST NOT be adopted into Today's Undo receipt", itemA.slotKey in confirmed.state.committedDoseIdsBySlot)
            assertTrue(itemB.slotKey in confirmed.state.committedDoseIdsBySlot)

            // Today taps Undo -> B is deleted, and Widget's A MUST STILL BE PRESENT in SQLite!
            val undone = TodayDoseWriteController.undoReceipt(
                state = confirmed.state,
                undoLogged = confirmed.state.loggedDue,
                undoSkipped = null,
                store = sqliteStore,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = nowSec * 1_000L,
            )
            assertTrue(undone is TodayDoseWriteOutcome.Confirmed)
            assertNotNull("3C: Widget's pre-existing dose A MUST survive Today's Undo", sqliteStore.getDoseById("widget_row_A_uuid"))
            assertNull("3C: Today's newly inserted dose B MUST be deleted by Undo", sqliteStore.findDoseByExternalRef(itemB.slotKey))

            // Atomic multi-row Undo: if row 2 is missing (deleted/replaced externally), row 1 MUST NOT be partially deleted!
            val itemC = itemA.copy(scheduleId = "sched_C", slotKey = PkSnapshotLoader.dailyScheduleSlotKey("sched_C", day.toString()))
            val itemD = itemB.copy(scheduleId = "sched_D", slotKey = PkSnapshotLoader.dailyScheduleSlotKey("sched_D", day.toString()))
            sqliteStore.upsertSchedule(scheduleFor(itemC))
            sqliteStore.upsertSchedule(scheduleFor(itemD))
            val stackCD = TodayDoseWriteController.confirmScheduleStack(
                state = TodayDoseWriteState(),
                items = listOf(itemC, itemD),
                streamStickySlotKey = null,
                store = sqliteStore,
                nowEpochSec = nowSec,
                ioDispatcher = Dispatchers.Unconfined,
            )
            assertEquals(2, stackCD.state.loggedDue.size)
            val idC = stackCD.state.committedDoseIdsBySlot.getValue(itemC.slotKey)
            val idD = stackCD.state.committedDoseIdsBySlot.getValue(itemD.slotKey)
            // Externally delete D so atomic Undo of [C, D] must roll back C instead of leaving partial deletes!
            assertTrue(sqliteStore.deleteDose(idD))
            val atomicFailUndo = TodayDoseWriteController.undoReceipt(
                state = stackCD.state,
                undoLogged = stackCD.state.loggedDue,
                undoSkipped = null,
                store = sqliteStore,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = nowSec * 1_000L,
            )
            assertTrue("3C: missing second row must fail atomic multi-row Undo", atomicFailUndo is TodayDoseWriteOutcome.Rejected)
            assertNotNull("3C: atomic rollback MUST preserve row C when row D failed", sqliteStore.getDoseById(idC))
        } finally {
            app.deleteDatabase(dbName)
        }

        // NC-3: false or throwing store MUST NOT flip Today UI state.
        val falseStore = object : BiohackStore by InMemoryBiohackStore() {
            override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean = false
            override fun takeDue(items: List<ScheduledDoseConfirmation>, nowMs: Long) = DueTakeReceipt(null, emptyList())
            override fun deleteDose(id: String): Boolean = false
        }
        val rejected = TodayDoseWriteController.confirmStreamDue(TodayDoseWriteState(), itemA, falseStore, nowSec, Dispatchers.Unconfined)
        assertTrue(rejected is TodayDoseWriteOutcome.Rejected)
        assertTrue(rejected.state.loggedSlots.isEmpty())
        assertNotNull(rejected.state.lastError)

        val throwingStore = object : BiohackStore by InMemoryBiohackStore() {
            override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean =
                throw IllegalStateException("SQLite disk full")
            override fun takeDue(items: List<ScheduledDoseConfirmation>, nowMs: Long): DueTakeReceipt =
                throw IllegalStateException("SQLite disk full")
            override fun deleteDose(id: String): Boolean = throw IllegalStateException("SQLite busy")
            override fun deleteDosesAtomicallyByIds(doseIds: List<String>): Boolean = throw IllegalStateException("SQLite busy")
        }
        val failed = TodayDoseWriteController.confirmStreamDue(TodayDoseWriteState(), itemA, throwingStore, nowSec, Dispatchers.Unconfined)
        assertTrue(failed is TodayDoseWriteOutcome.Failed)
        assertTrue(failed.state.loggedSlots.isEmpty())
        // The page says that the dose was not logged. The text of the store's error is not for the user (6f97ce4cb).
        val said = failed.state.lastError!!
        assertTrue(said, said.startsWith("Could not log ") && !said.contains("SQLite"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3D: DoseDueWorker never hides widget enumeration, state-load, Glance-update, or alarm failures
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun `3D - DoseDueLoop persists stale state and retries on enumeration, state-load, Glance-update, and alarm failures`() = runBlocking {
        val nowMs = 1_800_000_000_000L
        val nowSec = nowMs / 1_000L

        // 1. Throwing during widget enumeration with reminders OFF -> FailedWidgetEnumeration + Result.retry() (NEVER NoOp/success!).
        DoseLoopPrefs.setReminders(app, false)
        val enumFail = DoseDueLoop.reconcileWith(
            context = app,
            nowMs = nowMs,
            placedProvider = { throw SecurityException("AppWidgetService binder died") },
            stateLoader = { _, _ -> DoseDueState(dayKey = "2026-12-08") },
            widgetUpdater = { Unit },
            alarmScheduler = { _, _ -> Unit },
        )
        assertTrue("3D: enumeration throw MUST return FailedWidgetEnumeration, got $enumFail", enumFail is DoseReconcileOutcome.FailedWidgetEnumeration)
        assertEquals(ListenableWorker.Result.retry(), DoseDueLoop.workerResultFor(enumFail))
        assertTrue(DoseLoopPrefs.staleReason(app)?.contains("widget_enum_failed") == true)

        // 2. Throwing during required alarm scheduling -> FailedAlarmSchedule + Result.retry() (NEVER Succeeded!).
        DoseLoopPrefs.setReminders(app, true)
        val alarmFail = DoseDueLoop.reconcileWith(
            context = app,
            nowMs = nowMs + 1_000L,
            placedProvider = { 1 },
            stateLoader = { _, _ -> DoseDueState(dayKey = "2026-12-08", wakeAtSec = nowSec + 3_600L) },
            widgetUpdater = { Unit },
            alarmScheduler = { _, atMs ->
                if (atMs != null) throw SecurityException("AlarmManager quota exceeded")
            },
        )
        assertTrue("3D: required alarm failure MUST return FailedAlarmSchedule, got $alarmFail", alarmFail is DoseReconcileOutcome.FailedAlarmSchedule)
        assertEquals(ListenableWorker.Result.retry(), DoseDueLoop.workerResultFor(alarmFail))
        assertTrue(DoseLoopPrefs.staleReason(app)?.contains("alarm_schedule_failed") == true)

        // 3. State load failure & Glance update failure still retry cleanly.
        val stateFail = DoseDueLoop.reconcileWith(
            context = app,
            nowMs = nowMs + 2_000L,
            placedProvider = { 1 },
            stateLoader = { _, _ -> throw IllegalStateException("biohack db locked") },
            widgetUpdater = { Unit },
            alarmScheduler = { _, _ -> Unit },
        )
        assertTrue(stateFail is DoseReconcileOutcome.FailedStateLoad)
        assertEquals(ListenableWorker.Result.retry(), DoseDueLoop.workerResultFor(stateFail))

        val widgetFail = DoseDueLoop.reconcileWith(
            context = app,
            nowMs = nowMs + 3_000L,
            placedProvider = { 1 },
            stateLoader = { _, _ -> DoseDueState(dayKey = "2026-12-08") },
            widgetUpdater = { throw RuntimeException("Glance session dead") },
            alarmScheduler = { _, _ -> Unit },
        )
        assertTrue(widgetFail is DoseReconcileOutcome.FailedWidgetUpdate)
        assertEquals(ListenableWorker.Result.retry(), DoseDueLoop.workerResultFor(widgetFail))

        // 4. Clean reconcile clears stale state and returns Result.success().
        val ok = DoseDueLoop.reconcileWith(
            context = app,
            nowMs = nowMs + 4_000L,
            placedProvider = { 1 },
            stateLoader = { _, _ -> DoseDueState(dayKey = "2026-12-08", wakeAtSec = nowSec + 3_600L) },
            widgetUpdater = { Unit },
            alarmScheduler = { _, _ -> Unit },
        )
        assertTrue(ok is DoseReconcileOutcome.Succeeded)
        assertEquals(ListenableWorker.Result.success(), DoseDueLoop.workerResultFor(ok))
        assertNull(DoseLoopPrefs.staleReason(app))
    }

    // ---------------------------------------------------------------------------------------------
    // 4A & NC-5: DST Gap/Repeated/Rollover/Lord Howe + Food & Dose editor original-instant preservation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `4A and NC-5 - editors preserve unchanged fall-back instants and reject DST Gap or unresolved Repeated edits`() {
        val ny = ZoneId.of("America/New_York")
        val la = ZoneId.of("America/Los_Angeles")
        val lordHowe = ZoneId.of("Australia/Lord_Howe")

        // 4A-1: NY Nov 1 01:30 originally at 06:30Z (-05:00 later offset) -> unchanged edit MUST preserve 06:30Z!
        val fallDate = LocalDate.of(2026, 11, 1)
        val nyLater0130Epoch = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withLaterOffsetAtOverlap().toEpochSecond()
        val nyEarlier0130Epoch = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withEarlierOffsetAtOverlap().toEpochSecond()
        assertEquals(3_600L, nyLater0130Epoch - nyEarlier0130Epoch)

        val unchangedFoodState = resolveEditedWallTimeState(
            hmText = "01:30",
            originalEpochSec = nyLater0130Epoch,
            originalFormattedHm = "01:30",
            civilDate = fallDate,
            zoneId = ny,
        )
        assertEquals(
            "4A: Food editor with unchanged 01:30 MUST keep original 06:30Z instant (never shift to 05:30Z)",
            nyLater0130Epoch,
            validateCaptureSaveEpochSec(unchangedFoodState, ny),
        )
        fun resolvePickedDoseTimeEpochSec(
            epoch: Long,
            hour: Int,
            minute: Int,
            zone: ZoneId,
            editing: Boolean,
            nowEpochSec: Long,
        ): Long? {
            val pickedState = resolvePickedWallTimeState(epoch, hour, minute, zone, editing)
            val candidate = validateCaptureSaveEpochSec(pickedState, zone) ?: return null
            return if (editing) boundEditedDoseEpochSec(candidate, epoch, nowEpochSec) else candidate
        }
        assertEquals(
            "4A: Dose time picker with unchanged 01:30 MUST keep original 06:30Z instant",
            nyLater0130Epoch,
            resolvePickedDoseTimeEpochSec(nyLater0130Epoch, 1, 30, ny, editing = true, nowEpochSec = nyLater0130Epoch + 3_600L),
        )

        // 4A-2: Lord Howe Apr 5 01:45 at later +10:30 offset -> unchanged edit MUST preserve exact instant (never lose 1,800s)!
        val lhFall = LocalDate.of(2026, 4, 5)
        val lhLater0145Epoch = ZonedDateTime.of(2026, 4, 5, 1, 45, 0, 0, lordHowe).withLaterOffsetAtOverlap().toEpochSecond()
        val unchangedLhFood = resolveEditedWallTimeState("01:45", lhLater0145Epoch, "01:45", lhFall, lordHowe)
        assertEquals(lhLater0145Epoch, validateCaptureSaveEpochSec(unchangedLhFood, lordHowe))
        assertEquals(
            lhLater0145Epoch,
            resolvePickedDoseTimeEpochSec(lhLater0145Epoch, 1, 45, lordHowe, editing = true, nowEpochSec = lhLater0145Epoch + 3_600L),
        )

        // 4A-3: Changing time to DST Gap (NY Mar 8 02:30 or Lord Howe Oct 4 02:15) MUST be rejected (null, NEVER shifted to 03:30 / 02:45)!
        val springDate = LocalDate.of(2026, 3, 8)
        val nySpringMorning = ZonedDateTime.of(2026, 3, 8, 9, 0, 0, 0, ny).toEpochSecond()
        val changedToNyGap = resolveEditedWallTimeState("02:30", nySpringMorning, "09:00", springDate, ny)
        assertTrue("4A: food edit to NY Mar 8 02:30 MUST be Gap", changedToNyGap is CaptureTimeState.Gap)
        assertNull(validateCaptureSaveEpochSec(changedToNyGap, ny))
        assertNull(
            "4A: direct dose picker for NY Mar 8 02:30 MUST return null (never normalize to 03:30)",
            resolvePickedDoseTimeEpochSec(nySpringMorning, 2, 30, ny, editing = true, nowEpochSec = nySpringMorning + 3_600L),
        )

        val lhSpring = LocalDate.of(2026, 10, 4)
        val lhSpringMorning = ZonedDateTime.of(2026, 10, 4, 9, 0, 0, 0, lordHowe).toEpochSecond()
        val changedToLhGap = resolveEditedWallTimeState("02:15", lhSpringMorning, "09:00", lhSpring, lordHowe)
        assertTrue("4A: food edit to Lord Howe Oct 4 02:15 MUST be Gap", changedToLhGap is CaptureTimeState.Gap)
        assertNull(validateCaptureSaveEpochSec(changedToLhGap, lordHowe))
        assertNull(
            "4A: direct dose picker for Lord Howe Oct 4 02:15 MUST return null (never normalize to 02:45)",
            resolvePickedDoseTimeEpochSec(lhSpringMorning, 2, 15, lordHowe, editing = true, nowEpochSec = lhSpringMorning + 3_600L),
        )

        // 4A-4: Changing time from 09:00 into unresolved Repeated (NY Nov 1 01:30) MUST be rejected until offset chosen!
        val nyFallMorning = ZonedDateTime.of(2026, 11, 1, 9, 0, 0, 0, ny).toEpochSecond()
        val changedToRepeated = resolveEditedWallTimeState("01:30", nyFallMorning, "09:00", fallDate, ny)
        assertTrue(changedToRepeated is CaptureTimeState.Repeated)
        assertNull(validateCaptureSaveEpochSec(changedToRepeated, ny))
        assertNull(resolvePickedDoseTimeEpochSec(nyFallMorning, 1, 30, ny, editing = true, nowEpochSec = nyFallMorning + 3_600L))

        // NC-5: Direct DST probes (Gap, Repeated offsets 3600s apart, wall-clock 04:00 rollover, Lord Howe 30m shift, Stale).
        val springGap = parseCaptureTimeState("02:30", springDate, ny, logical = false)
        assertTrue(springGap !is CaptureTimeState.Resolved && springGap !is CaptureTimeState.Repeated)
        val rep = resolveCaptureTimeState(fallDate, LocalTime.of(1, 30), ny, logical = false) as CaptureTimeState.Repeated
        assertEquals(3_600, rep.offsetDifferenceSeconds)
        assertEquals(3_600L, validateCaptureSaveEpochSec(rep.chooseOffset(rep.laterOffset), ny)!! -
            validateCaptureSaveEpochSec(rep.chooseOffset(rep.earlierOffset), ny)!!)

        val springAt0400 = ZonedDateTime.of(2026, 3, 8, 4, 0, 0, 0, ny)
        assertEquals(ZoneOffset.ofHours(-4), springAt0400.offset)
        assertEquals(springDate, logicalDay(springAt0400))
        assertEquals(LocalDate.of(2026, 3, 7), logicalDay(ZonedDateTime.of(2026, 3, 8, 3, 59, 0, 0, ny)))
        assertEquals(springAt0400.toEpochSecond(), captureWindowSec(springDate, ny, logical = true).first)
        assertEquals(23L * 3_600L, civilInterval("2026-03-08", ny).durationSeconds)
        assertEquals(25L * 3_600L, civilInterval("2026-11-01", ny).durationSeconds)
        assertEquals(88_200L, civilInterval(lhFall, lordHowe).durationSeconds)
        assertEquals(84_600L, civilInterval(lhSpring, lordHowe).durationSeconds)
        assertEquals(1_800, (resolveCaptureTimeState(lhFall, LocalTime.of(1, 45), lordHowe, logical = false) as CaptureTimeState.Repeated).offsetDifferenceSeconds)

        val unselected = parseCaptureTimeState("", springDate, ny, logical = false)
        assertFalse(unselected.canSave)
        assertNull(validateCaptureSaveEpochSec(unselected, ny))
        val resolvedNy = resolveCaptureTimeState(LocalDate.of(2026, 6, 15), LocalTime.of(9, 0), ny, logical = false)
        assertTrue(reconcileCaptureTimeZone(resolvedNy, la) is CaptureTimeState.Stale)
        assertNull(validateCaptureSaveEpochSec(resolvedNy, la))
    }

    // ---------------------------------------------------------------------------------------------
    // Repair Round 2 Regressions: 2A-2B, 2D, 3A-3B, 3C, 4A
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `2A-2B R2 - maintenance pass during pre-sink barrier cannot retire in-flight intent and false disk commit retains BACKLOG`() = runBlocking {
        val deviceA = "whoop-r2-barrier"
        val debtStore = PrefsScoringDebtStore(app)

        // Start cleanly at dirty = scored = 2.
        debtStore.markDirtySync("chunk_1", deviceA)
        debtStore.markDirtySync("chunk_2", deviceA)
        assertTrue(debtStore.markScoredSync(2L, deviceA, expectedStoreGeneration = debtStore.storeGeneration()))
        assertFalse(debtStore.hasPendingDebt(deviceA))
        assertEquals(2L, debtStore.lastDirtyGeneration(deviceA))
        assertEquals(2L, debtStore.lastScoredGeneration(deviceA))

        // 1. Persist in-flight intent 3 BEFORE sink commits (holding sink at a barrier!).
        val intentGen = debtStore.markIntentInFlightSync("pre_commit_intent", deviceA)
        assertEquals(3L, intentGen)
        assertEquals("2A R2: committed dirty gen MUST stay 2 while sink is still in-flight", 2L, debtStore.lastDirtyGeneration(deviceA))
        assertEquals(3L, debtStore.lastInFlightGeneration(deviceA))
        assertTrue(debtStore.hasPendingDebt(deviceA))

        // 2. While suspended BEFORE sink (rows = 0 for chunk 3), run BOTH maintenance pass AND direct post-offload settlement.
        val passDuringBarrier = ScoringDebtRecovery.runPass(
            store = debtStore,
            deviceId = deviceA,
            full = false,
            isForeground = true,
        ) { _, _ -> true }
        assertTrue("2A R2: pass during pre-sink barrier MUST keep scoringPending=true", passDuringBarrier.scoringPending)
        assertEquals(
            "2A R2: pass during pre-sink barrier MUST retain BACKLOG (never publish CURRENT over empty rows)",
            StrapOperationalTruth.Scoring.BACKLOG,
            passDuringBarrier.operationalTruth,
        )
        assertEquals("2A R2: scored generation MUST NOT advance to 3 before sink commits", 2L, debtStore.lastScoredGeneration(deviceA))
        // Direct post-offload markScoredSync attempt against committedDirty=2 also cannot retire inFlight=3.
        val postOffloadCleared = NoopPrefs.markSensorGenerationScoredSync(
            context = app,
            scoredUpToGeneration = NoopPrefs.lastDirtySensorGeneration(app, deviceA),
            deviceId = deviceA,
            expectedStoreGeneration = NoopPrefs.scoringStoreGeneration(app),
        )
        assertFalse("2A R2: post-offload pass during barrier MUST NOT clear debt", postOffloadCleared)
        assertTrue(debtStore.hasPendingDebt(deviceA))

        // 3. Sink commits row, process crashes BEFORE afterChunkPersist/onChunkCommitted -> simulated restart!
        val restartedStore = PrefsScoringDebtStore(app)
        assertTrue("2A R2: reopened prefs after kill MUST still see pending=true", restartedStore.hasPendingDebt(deviceA))
        val promoted = restartedStore.reconcileInFlightOnRestartSync()
        assertEquals(1, promoted)
        assertEquals(3L, restartedStore.lastDirtyGeneration(deviceA))
        assertEquals(2L, restartedStore.lastScoredGeneration(deviceA))

        // 4. Restarted recovery pass analyzes the committed rows and settles gen 3 -> CURRENT.
        val passAfterRestart = ScoringDebtRecovery.runPass(
            store = restartedStore,
            deviceId = deviceA,
            full = false,
            isForeground = true,
        ) { _, _ -> true }
        assertTrue(passAfterRestart.scored)
        assertFalse(passAfterRestart.scoringPending)
        assertEquals(StrapOperationalTruth.Scoring.CURRENT, passAfterRestart.operationalTruth)
        assertEquals(3L, restartedStore.lastScoredGeneration(deviceA))

        // 5. 2B R2: SharedPreferences double that mutates in-memory map but returns FALSE on disk commit()!
        val deviceFail = "whoop-r2-disk-fail"
        var failNextCommit = false
        val realPrefs = NoopPrefs.of(app)
        val flakyContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val realEditor = delegate.edit()
                        return object : SharedPreferences.Editor by realEditor {
                            override fun commit(): Boolean {
                                if (failNextCommit) {
                                    // Mutate in-memory map just like a buggy/failing SharedPreferences double, then return false!
                                    realEditor.apply()
                                    return false
                                }
                                return realEditor.commit()
                            }
                        }
                    }
                }
            }
        }
        val flakyStore = PrefsScoringDebtStore(flakyContext)
        flakyStore.markDirtySync("chunk_disk_fail", deviceFail)
        assertTrue(flakyStore.hasPendingDebt(deviceFail))

        failNextCommit = true
        val failedCommitOutcome = ScoringDebtRecovery.runPass(
            store = flakyStore,
            deviceId = deviceFail,
            full = false,
            isForeground = true,
        ) { _, _ -> true }
        failNextCommit = false

        assertFalse("2B R2: failed disk commit MUST NOT report scored=true", failedCommitOutcome.scored)
        assertTrue("2B R2: failed disk commit MUST retain scoringPending=true independently of in-memory prefs", failedCommitOutcome.scoringPending)
        assertEquals(
            "2B R2: failed disk commit MUST retain BACKLOG (never CURRENT)",
            StrapOperationalTruth.Scoring.BACKLOG,
            failedCommitOutcome.operationalTruth,
        )
        assertEquals("scored_watermark_commit_failed", failedCommitOutcome.deferredReason)
        assertTrue("2B R2: in-process debt query MUST still see pending=true after failed disk commit", NoopPrefs.hasPendingScoringDebt(flakyContext, deviceFail))
        assertNotNull(realPrefs)
    }

    @Test
    fun `2D R2 - queued Today and Widget writes capture submission gen before RESTORE and reject nested RESTORE or Sample`() = runBlocking {
        val admission = ProcessWriterAdmission()
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 8)
        val nowSec = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val spec = ClinicalCatalog.CAFFEINE
        val sched = DoseSchedule(
            id = "s_r2_2d",
            compoundId = spec.id,
            startEpochSec = day.minusDays(2).atTime(8, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(50.0, DoseUnit.MG), 24.0, 30, "50 mg")),
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
        )
        val oldStore = InMemoryBiohackStore().apply { upsertSchedule(sched) }
        val item = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = sched.id,
            slotKey = PkSnapshotLoader.dailyScheduleSlotKey(sched.id, day.toString()),
            compoundId = spec.id,
            compoundName = spec.name,
            doseQuantity = DoseQuantity(50.0, DoseUnit.MG),
            scheduledEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            stepIndex = 0,
            stepLabel = "50 mg",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = spec.halfLifeHours ?: 5.0,
        )

        // 1. Hold SCORING (gen 1) -> queue RESTORE -> queue Today AND Widget writes WITHOUT explicit expectedGeneration!
        val scoringEntered = CompletableDeferred<Unit>()
        val releaseScoring = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var todayStoreProviderCalls = 0
        var widgetStoreProviderCalls = 0

        val scoringJob = async(Dispatchers.Default) {
            admission.admitWithLease(ProcessWriterAdmission.Kind.SCORING) { lease ->
                scoringEntered.complete(Unit)
                // 2D R2: nested RESTORE using SCORING's parent lease MUST be rejected (never skip gen bump!).
                val nestedRestore = admission.admit(ProcessWriterAdmission.Kind.RESTORE, lease = lease) { "bad" }
                assertTrue("2D R2: nested RESTORE on SCORING lease MUST be rejected, got $nestedRestore",
                    nestedRestore is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry)
                // 2D R2: nested enterSampleMode / exitSampleMode MUST fail immediately (zero mutex self-deadlock!).
                val enterRefused = withTimeout(200L) {
                    runCatching { admission.enterSampleMode() }.exceptionOrNull()
                }
                assertTrue("2D R2: nested enterSampleMode MUST throw IllegalStateException immediately",
                    enterRefused is IllegalStateException)
                val exitRefused = withTimeout(200L) {
                    runCatching { admission.exitSampleMode() }.exceptionOrNull()
                }
                assertTrue("2D R2: nested exitSampleMode MUST throw IllegalStateException immediately",
                    exitRefused is IllegalStateException)
                releaseScoring.await()
            }
        }
        scoringEntered.await()

        val restoreJob = async(Dispatchers.Default) {
            admission.admit(ProcessWriterAdmission.Kind.RESTORE) {
                events += "swap"
                "restored"
            }
        }
        // Small yield so restore queues ahead of Today/Widget while SCORING holds mutex.
        kotlinx.coroutines.delay(25L)

        // Note: expectedGeneration is intentionally OMITTED — controller/DoseDueSlots MUST capture gen 1 at submission!
        val queuedTodayJob = async(Dispatchers.Default) {
            TodayDoseWriteController.confirmScheduleItem(
                state = TodayDoseWriteState(),
                item = item,
                streamStickySlotKey = null,
                storeProvider = { todayStoreProviderCalls++; oldStore },
                nowEpochSec = nowSec,
                ioDispatcher = Dispatchers.Unconfined,
                writerAdmission = admission,
            )
        }
        val card = DoseDueSlots.resolve(CannedDue.source(oldStore, zone), oldStore, listOf(spec), nowSec, zone).due.first().drawn
        val queuedWidgetJob = async(Dispatchers.Default) {
            DoseDueSlots.takeWithProvider(
                source = CannedDue.source(oldStore, zone),
                storeProvider = { widgetStoreProviderCalls++; oldStore },
                specsProvider = { listOf(spec) },
                drawn = card,
                nowSec = nowSec,
                zone = zone,
                writerAdmission = admission,
            )
        }
        kotlinx.coroutines.delay(25L)
        releaseScoring.complete(Unit)

        scoringJob.await()
        val restoreResult = restoreJob.await()
        val todayOutcome = queuedTodayJob.await()
        val widgetOutcome = queuedWidgetJob.await()

        assertTrue(restoreResult is ProcessWriterAdmission.AdmissionResult.Executed)
        assertEquals(2L, admission.currentGeneration())
        assertTrue("2D R2: queued Today write before RESTORE MUST be rejected, got $todayOutcome",
            todayOutcome is TodayDoseWriteOutcome.Rejected)
        assertFalse(todayOutcome.committed)
        assertEquals("2D R2: stale Today write MUST NOT even resolve BiohackStore", 0, todayStoreProviderCalls)
        assertEquals("2D R2: queued Widget take before RESTORE MUST be NotTakeable", DoseTakeResult.NotTakeable, widgetOutcome)
        assertEquals("2D R2: stale Widget write MUST NOT even resolve BiohackStore", 0, widgetStoreProviderCalls)
        assertTrue("2D R2: zero doses written to pre-restore store", oldStore.listAllDoses().isEmpty())
        assertEquals(listOf("swap"), events)
    }

    @Test
    fun `3A R2 - the present day is asked about at the real instant and any other day at noon`() {
        val utc = ZoneOffset.UTC
        val dec1 = LocalDate.of(2026, 12, 1)
        val dec8 = LocalDate.of(2026, 12, 8)
        val dec8_0400 = dec8.atTime(4, 0).atZone(utc).toEpochSecond()
        assertEquals(dec8_0400, PkSnapshotLoader.defaultScheduleReferenceEpochSec(dec8, utc, nowEpochSec = dec8_0400))
        assertEquals(
            dec1.atTime(12, 0).atZone(utc).toEpochSecond(),
            PkSnapshotLoader.defaultScheduleReferenceEpochSec(dec1, utc, nowEpochSec = dec8_0400),
        )
    }

    @Test
    fun `3C R2 - retake generates distinct capture ID and replaying stale Undo receipt cannot delete replacement`() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 8)
        val t0 = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val spec = ClinicalCatalog.CREATINE_MONOHYDRATE
        val slotB = PkSnapshotLoader.dailyScheduleSlotKey("sched_retake_B", day.toString())
        val itemB = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = "sched_retake_B",
            slotKey = slotB,
            compoundId = spec.id,
            compoundName = spec.name,
            doseQuantity = DoseQuantity(5.0, DoseUnit.G),
            scheduledEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            stepIndex = 0,
            stepLabel = "5 g",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = spec.halfLifeHours ?: 5.0,
        )

        val stores = listOf(
            InMemoryBiohackStore(),
            FakeCoreBiohackSeam.openStore(app, "r1a_3c_r2_${java.util.UUID.randomUUID()}.sqlite", zoneId = zone),
        )
        for (store in stores) {
            try {
                store.upsertSchedule(scheduleFor(itemB))
                // 1. Stream single-row flow: confirm B -> undo B -> retake B 30s later -> replay OLD Undo receipt!
                val firstConfirm = TodayDoseWriteController.confirmStreamDue(
                    state = TodayDoseWriteState(),
                    item = itemB,
                    store = store,
                    nowEpochSec = t0,
                    ioDispatcher = Dispatchers.Unconfined,
                )
                assertTrue(firstConfirm is TodayDoseWriteOutcome.Confirmed)
                val firstReceiptState = firstConfirm.state
                val firstCaptureId = firstReceiptState.committedDoseIdsBySlot[slotB]
                assertNotNull(firstCaptureId)
                assertNotEquals("3C R2: capture ID MUST NOT reuse slotKey", slotB, firstCaptureId)
                assertEquals(slotB, store.findDoseByExternalRef(slotB)?.externalRefId)

                val firstUndo = TodayDoseWriteController.undoStreamDue(
                    state = firstReceiptState,
                    item = itemB,
                    store = store,
                    ioDispatcher = Dispatchers.Unconfined,
                    nowMs = (t0 + 30L) * 1_000L,
                )
                assertTrue(firstUndo is TodayDoseWriteOutcome.Confirmed)
                assertNull(store.findDoseByExternalRef(slotB))

                // Retake B 30 seconds later!
                val retakeConfirm = TodayDoseWriteController.confirmStreamDue(
                    state = firstUndo.state,
                    item = itemB,
                    store = store,
                    nowEpochSec = t0 + 30L,
                    ioDispatcher = Dispatchers.Unconfined,
                )
                assertTrue(retakeConfirm is TodayDoseWriteOutcome.Confirmed)
                val secondCaptureId = retakeConfirm.state.committedDoseIdsBySlot[slotB]
                assertNotNull(secondCaptureId)
                assertNotEquals("3C R2: retake MUST generate a brand-new capture ID distinct from first commit", firstCaptureId, secondCaptureId)
                assertNotEquals(slotB, secondCaptureId)

                // Replay OLD stream Undo receipt -> MUST reject and replacement B MUST STILL EXIST!
                val staleStreamUndo = TodayDoseWriteController.undoStreamDue(
                    state = firstReceiptState,
                    item = itemB,
                    store = store,
                    ioDispatcher = Dispatchers.Unconfined,
                    nowMs = (t0 + 30L) * 1_000L,
                )
                assertTrue("3C R2: replaying old stream Undo receipt MUST be Rejected, got $staleStreamUndo",
                    staleStreamUndo is TodayDoseWriteOutcome.Rejected)
                assertEquals(
                    "3C R2: replacement B MUST STILL EXIST after replaying stale stream Undo",
                    secondCaptureId,
                    store.findDoseByExternalRef(slotB)?.id,
                )

                // Replay OLD stack Undo receipt -> MUST ALSO reject and replacement B MUST STILL EXIST!
                val staleStackUndo = TodayDoseWriteController.undoReceipt(
                    state = firstReceiptState.copy(loggedDue = listOf(itemB)),
                    undoLogged = listOf(itemB),
                    undoSkipped = null,
                    store = store,
                    ioDispatcher = Dispatchers.Unconfined,
                    nowMs = (t0 + 30L) * 1_000L,
                )
                assertTrue("3C R2: replaying old stack Undo receipt MUST be Rejected, got $staleStackUndo",
                    staleStackUndo is TodayDoseWriteOutcome.Rejected)
                assertEquals(
                    "3C R2: replacement B MUST STILL EXIST after replaying stale stack Undo",
                    secondCaptureId,
                    store.findDoseByExternalRef(slotB)?.id,
                )

                // Store-level safety: even if a legacy caller reuses the retired firstCaptureId on a retake,
                // store MUST mint a brand-new capture ID so replaying firstCaptureId can NEVER delete the retake!
                assertTrue(store.deleteDosesAtomicallyByIds(listOf(secondCaptureId!!)))
                val reusedRetiredIdEvent = itemB.toConfirmDoseEvent(t0 + 60L, zone).copy(id = firstCaptureId!!)
                val retakeReceipt = store.confirmScheduledStackWithReceipts(
                    listOf(ScheduledDoseConfirmation(itemB.scheduleId, slotB, reusedRetiredIdEvent)),
                ).single()
                assertNotEquals(
                    "3C R2: store MUST mint a fresh capture ID when caller reuses a retired capture ID on retake",
                    firstCaptureId,
                    retakeReceipt.doseId,
                )
                assertFalse("3C R2: replaying retired firstCaptureId MUST fail", store.deleteDosesAtomicallyByIds(listOf(firstCaptureId)))
                assertEquals(retakeReceipt.doseId, store.findDoseByExternalRef(slotB)?.id)
            } finally {
                if (store is CoreBiohackStore) store.close()
            }
        }
    }

    @Test
    fun `4A R2 - FoodPortionEditor couples source zone, current edited epoch, and displayed label across timezone switches`() {
        val ny = ZoneId.of("America/New_York")
        val utc = ZoneOffset.UTC
        val lordHowe = ZoneId.of("Australia/Lord_Howe")

        // 1. NY Nov 1 01:30:17 (-05:00 later offset = 2026-11-01T06:30:17Z) -> +15m -> switch to UTC!
        val nyFallDate = LocalDate.of(2026, 11, 1)
        val nyLater013017 = ZonedDateTime.of(2026, 11, 1, 1, 30, 17, 0, ny).withLaterOffsetAtOverlap().toEpochSecond()
        assertEquals(Instant.parse("2026-11-01T06:30:17Z").epochSecond, nyLater013017)

        var editor = EditedWallTimeState.initial(nyLater013017, ny, ::formatWallHm24)
        assertEquals("01:30", editor.hmText)
        assertEquals(nyLater013017, validateCaptureSaveEpochSec(editor.resolveIn(nyFallDate, ny), ny))

        // Press +15m in NY -> 06:45:17Z, displayed "01:45".
        val steppedNy = editor.currentEpochSec + 900L
        editor = editor.withSteppedEpoch(steppedNy, ny, ::formatWallHm24)
        assertEquals("01:45", editor.hmText)
        assertEquals(Instant.parse("2026-11-01T06:45:17Z").epochSecond, editor.currentEpochSec)

        // Switch open editor to UTC: MUST be marked Stale and refuse implicit save!
        val afterZoneSwitch = editor.resolveIn(nyFallDate, utc)
        assertTrue("4A R2: zone switch MUST mark open editor Stale, got $afterZoneSwitch",
            afterZoneSwitch is CaptureTimeState.Stale)
        assertNull("4A R2: stale editor MUST refuse implicit save", validateCaptureSaveEpochSec(afterZoneSwitch, utc))

        // Re-anchor explicitly to UTC: displayed label and saved epoch MUST round-trip identically (06:45 <-> 06:45:17Z)!
        val reanchoredUtc = editor.reanchorToZone(utc, ::formatWallHm24)
        assertEquals("06:45", reanchoredUtc.hmText)
        val savedUtc = validateCaptureSaveEpochSec(reanchoredUtc.resolveIn(nyFallDate, utc), utc)
        assertEquals(Instant.parse("2026-11-01T06:45:17Z").epochSecond, savedUtc)
        assertEquals(reanchoredUtc.hmText, formatWallHm24(savedUtc!!, utc))

        // 2. Lord Howe Apr 5 01:45:17 (+10:30 later offset = 2026-04-04T15:15:17Z) -> +15m (15:30:17Z) -> switch to UTC!
        val lhFallDate = LocalDate.of(2026, 4, 5)
        val lhLater014517 = ZonedDateTime.of(2026, 4, 5, 1, 45, 17, 0, lordHowe).withLaterOffsetAtOverlap().toEpochSecond()
        assertEquals(Instant.parse("2026-04-04T15:15:17Z").epochSecond, lhLater014517)

        var lhEditor = EditedWallTimeState.initial(lhLater014517, lordHowe, ::formatWallHm24)
        val steppedLh = lhEditor.currentEpochSec + 900L
        lhEditor = lhEditor.withSteppedEpoch(steppedLh, lordHowe, ::formatWallHm24)
        assertEquals("02:00", lhEditor.hmText)
        assertEquals(Instant.parse("2026-04-04T15:30:17Z").epochSecond, lhEditor.currentEpochSec)

        // Switching to UTC marks Stale (refuses implicit save); re-anchoring shows "15:30" and saves 15:30:17Z (NEVER "15:15" vs 15:30:17Z)!
        assertTrue(lhEditor.resolveIn(LocalDate.of(2026, 4, 4), utc) is CaptureTimeState.Stale)
        assertNull(validateCaptureSaveEpochSec(lhEditor.resolveIn(LocalDate.of(2026, 4, 4), utc), utc))
        val reanchoredLhUtc = lhEditor.reanchorToZone(utc, ::formatWallHm24)
        assertEquals("15:30", reanchoredLhUtc.hmText)
        val savedLhUtc = validateCaptureSaveEpochSec(reanchoredLhUtc.resolveIn(LocalDate.of(2026, 4, 4), utc), utc)
        assertEquals(Instant.parse("2026-04-04T15:30:17Z").epochSecond, savedLhUtc)
        assertEquals(reanchoredLhUtc.hmText, formatWallHm24(savedLhUtc!!, utc))

        // 3. Direct resolver guard: mismatched display label ("06:30") and anchor epoch (06:45:17Z) in UTC MUST NOT save 06:45:17Z!
        val mismatchedDirect = resolveEditedWallTimeState(
            hmText = "06:30",
            originalEpochSec = Instant.parse("2026-11-01T06:45:17Z").epochSecond,
            originalFormattedHm = "06:30",
            civilDate = nyFallDate,
            zoneId = utc,
        )
        val resolvedMismatch = validateCaptureSaveEpochSec(mismatchedDirect, utc)!!
        assertEquals("06:30", formatWallHm24(resolvedMismatch, utc))
        assertNotEquals(Instant.parse("2026-11-01T06:45:17Z").epochSecond, resolvedMismatch)
    }

    private object NoopFoodBackend : IntakeFoodBackend {
        override fun logCart(lines: List<com.noop.core.CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) =
            emptyList<com.noop.core.CoreFood.Entry>()
        override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String) =
            emptyList<com.noop.core.CoreFood.Entry>()
        override fun deleteEntries(ids: List<String>) = com.noop.core.CoreFood.Removed(emptyList(), null, withDoses = false)
        override fun takeBack(ids: List<String>, doses: List<String>) = com.noop.core.CoreFood.TakenBack.Done(deleteEntries(ids).entries)
        override fun entriesForDay(dayKey: String) = emptyList<com.noop.core.CoreFood.Entry>()
    }

    private object NoopTelemetrySource : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext()
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId) = null
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
