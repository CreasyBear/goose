package com.noop.widget

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.runtime.snapshots.Snapshot
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.impl.Processor
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.constraints.trackers.Trackers
import androidx.work.impl.utils.SynchronousExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.LiveStartup
import com.noop.ProcessWriterAdmission
import com.noop.biohack.JournalStart
import com.noop.core.CoreBiohack
import com.noop.core.CoreStoreAvailability
import com.noop.domain.GooseSessionClocks
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.TitrationStep
import com.noop.notif.DoseDueActionReceiver
import com.noop.notif.DoseDueNotifier
import com.noop.notif.UndoNoticeDelivery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** The loop against real WorkManager and prefs: no work without a widget or reminders, and a running session redraws. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
class DoseDueLoopAndroidTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val active = listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)
    private var previous: WorkManagerImpl? = null
    /** Held as Any: Room, WorkDatabase's supertype, is not on the test compile classpath. */
    private var db: Any? = null

    /**
     * Its own in-memory WorkManager, as `NetworkDefaultsTest` builds one: the delegate is static in a shared sandbox, so
     * another class's leftover work (BackupSync) or executor never reaches these assertions, and the one before is put back.
     */
    @Before
    fun installWorkManager() {
        com.noop.biohack.FakeCoreBiohackSeam.install()
        previous = WorkManagerImpl.getInstance()
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        val executor = WorkManagerTaskExecutor(config.taskExecutor)
        val workDb = WorkDatabase.create(app, executor.serialTaskExecutor, config.clock, true)
        db = workDb
        WorkManagerImpl.setDelegate(
            WorkManagerImpl(app, config, executor, workDb, emptyList(), Processor(app, config, executor, workDb), Trackers(app, executor)),
        )
    }

    @After
    fun restoreWorkManager() {
        DoseDueLoop.coldStartupProbeOverride = null
        DoseDueLoop.writerAdmissionOverride = null
        DoseDueLoop.wakeAlarmSchedulerOverride = null
        com.noop.stability.WorkManagerAccess.resetForTest()
        WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
        FakeCoreBiohackSeam.uninstall()
        WorkManagerImpl.setDelegate(previous)
        db?.let { it.javaClass.getMethod("close").invoke(it) }
    }

    // CannedDue supplies slots and phases but omits the wake the core sends for the next change.
    // Only fill that field for the specified reads, leaving the next-day lookups alone.
    private fun coreWakes(vararg readings: Pair<String, String>) {
        val wakes = readings.associate { (now, wake) -> Instant.parse(now).epochSecond to Instant.parse(wake).epochSecond }
        CoreBiohack.callSeam = { op, args ->
            val response = FakeCoreBiohackSeam.dispatch(op, args)
            val wake = if (op == CoreBiohack.DUE_GROUPS) wakes[JSONObject(args).getLong("nowEpochSec")] else null
            if (wake == null) response else JSONObject(response).put("wakeAtEpochSec", wake).toString()
        }
    }

    /**
     * Reminders on with a dose due later arms exactly one Doze-permitted alarm (B1) and no work. Turning reminders off
     * with no widget placed leaves no alarm and no work at all, periodic or otherwise.
     */
    @Test
    fun `no widget and no reminders leaves zero work enqueued`() = runBlocking(
        GooseSessionClocks.element(GooseSessionClocks.fixed(Instant.parse("2026-12-08T01:00:00Z"), ZoneId.of("Australia/Perth"))),
    ) {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val workManager = WorkManager.getInstance(app)
        BiohackStoreProvider.openOrShut(app).upsertSchedule(
            DoseSchedule(
                id = "sched_later",
                compoundId = ClinicalCatalog.MAGNESIUM_GLYCINATE.id,
                startEpochSec = Instant.parse("2026-11-28T11:00:00+08:00").epochSecond,
                steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60)),
            ),
        )

        coreWakes("2026-12-08T09:00:00+08:00" to "2026-12-08T11:00:00+08:00")
        DoseLoopPrefs.setReminders(app, true)
        assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
        assertNull(DoseLoopPrefs.notifiedSlots(app))
        val alarm = alarms.scheduledAlarms.single()
        assertTrue("the wake must be allowed through Doze", alarm.isAllowWhileIdle)
        assertEquals(Instant.parse("2026-12-08T03:00:00Z").toEpochMilli(), alarm.triggerAtMs)
        assertEquals(DoseDueNotifier.ACTION_WAKE, shadowOf(alarm.operation).savedIntent.action)
        assertEquals(DoseDueActionReceiver::class.java.name, shadowOf(alarm.operation).savedIntent.component?.className)
        assertEquals("a wake is an alarm, not delayed work", emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get())

        DoseLoopPrefs.setReminders(app, false)
        DoseDueLoop.reconcile(app)
        assertEquals("the alarm is cancelled", emptyList<Any>(), alarms.scheduledAlarms)
        assertEquals(emptyList<WorkInfo>(), workManager.getWorkInfosForUniqueWork("noop.doseDue").get().filter { it.state in active })
        assertEquals(emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get().filter { it.periodicityInfo != null })
        assertEquals("no work at all, under any name", emptyList<WorkInfo>(), workManager.getWorkInfos(WorkQuery.fromStates(active)).get())
    }

    @Test fun `the wake callback retires the previous dose at four in the morning`() = runBlocking {
        val zone = ZoneId.of("Australia/Perth")
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        BiohackStoreProvider.openOrShut(app).upsertSchedule(
            DoseSchedule(
                id = "overnight", compoundId = ClinicalCatalog.MAGNESIUM_GLYCINATE.id,
                startEpochSec = Instant.parse("2026-12-01T03:00:00+08:00").epochSecond,
                steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60)),
            ),
        )
        coreWakes(
            "2026-12-09T03:59:59+08:00" to "2026-12-09T04:00:00+08:00",
            "2026-12-09T04:00:00+08:00" to "2026-12-10T03:00:00+08:00",
        )
        DoseLoopPrefs.setReminders(app, true)
        val workManager = WorkManager.getInstance(app)
        suspend fun wake(utc: String) = withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(Instant.parse(utc), zone))) {
            DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_WAKE))
            assertTrue(
                "ACTION_WAKE must hand off reconciliation to durable WorkManager work",
                workManager.getWorkInfosForUniqueWork("noop.doseDue").get().any { it.state in active },
            )
            assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
            DoseDueLoop.state(app)
        }
        val before = wake("2026-12-08T19:59:59Z")
        assertEquals("2026-12-08", before.dayKey)
        assertEquals("sched:overnight:2026-12-08", before.remindersDue.single().slotKey)
        assertTrue(before.remindersDue.single().isOverdue)
        assertTrue(DoseLoopPrefs.notifiedSlots(app) != null)
        assertEquals(Instant.parse("2026-12-08T20:00:00Z").toEpochMilli(), alarms.scheduledAlarms.single().triggerAtMs)

        val after = wake("2026-12-08T20:00:00Z")
        assertEquals("2026-12-09", after.dayKey)
        assertTrue(after.remindersDue.isEmpty())
        assertNull(DoseLoopPrefs.notifiedSlots(app))
        assertEquals(Instant.parse("2026-12-09T19:00:00Z").toEpochMilli(), alarms.scheduledAlarms.single().triggerAtMs)
    }

    /** Hiding names has to redraw at once: a name already on the home screen stays there until something redraws it. */
    @Test
    fun `hiding names asks for a redraw`() {
        fun asked() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("noop.doseDue").get().count { it.state in active }
        DoseLoopPrefs.setHideCompoundNames(app, false)
        assertEquals(0, asked())
        DoseDueLoop.setHideNames(app, true)
        assertTrue(DoseLoopPrefs.hideCompoundNames(app))
        assertEquals(1, asked())
    }

    /** A2: tapping Undo after its window closed undoes nothing but still redraws from what is true now. */
    @Test
    fun `an expired undo tap still reconciles`() = runBlocking {
        DoseLoopPrefs.setReminders(app, false)
        val token = checkNotNull(DoseLoopPrefs.saveReceipt(app, "{}", System.currentTimeMillis() - DoseLoopPrefs.UNDO_WINDOW_MS - 1))
        DoseLoopPrefs.setNotifiedSlots(app, "stale")
        assertEquals(IntakeUndoResult.WindowExpired, DoseDueLoop.undo(app, token))
        assertNull(DoseLoopPrefs.issued(app, System.currentTimeMillis()))
        // Only a reconcile clears the notified mark here, so this is the redraw having happened.
        assertNull(DoseLoopPrefs.notifiedSlots(app))
    }

    @Test fun onlyTheOriginalSourceMayReadLegacyAndRetainedSnapshots() {
        val p = app.getSharedPreferences("noop_widget", 0)
        p.edit().clear().putInt("recovery", 80).putString("hrSeries", "bad,60:73").commit()
        val previous = WidgetSnapshotStore.loadAt(app, 61_000L, ZoneId.of("UTC"))
        assertEquals(80, previous.recoveryPct)
        assertEquals(listOf(HrPoint(60, 73)), previous.hrSeries)
        p.edit().putLong("widgetSourceGeneration", 17).commit()
        assertEquals(WidgetSnapshot(), WidgetSnapshotStore.loadAt(app, 61_000L, ZoneId.of("UTC")))
        WidgetSnapshotStore.save(app, WidgetSnapshot(restPct = 72, updatedAtMs = 61_000L))
        val next = WidgetSnapshotStore.loadAt(app, 61_000L, ZoneId.of("UTC"))
        assertEquals(72, next.restPct)
        assertNull(next.recoveryPct)
        assertTrue(next.hrSeries.isEmpty())
        p.edit().putString("rest", "broken").commit()
        assertEquals(WidgetSnapshot(), WidgetState.read(app).snapshot)
    }

    @Test fun undoRequiresTheSameOperationAndReceiptAtAdmission() = runBlocking {
        val at = 1_800_000_000_000L
        val token = checkNotNull(DoseLoopPrefs.saveReceipt(app, "one", at))
        var calls = 0
        suspend fun attempt(t: UndoToken, age: Long) = DoseDueLoop.undoIssued(app, t, { at + age }) {
            calls++
            IntakeUndoResult.Undone(1, 0, 0)
        }
        assertNull(UndoToken.parse(null))
        assertNull(UndoToken.parse("bad"))
        assertEquals(token, UndoToken.parse(token.wire))
        assertEquals(IntakeUndoResult.WindowExpired, attempt(token, -1))
        assertEquals(IntakeUndoResult.WindowExpired, attempt(token, 900_000))
        assertEquals(IntakeUndoResult.WindowExpired, attempt(token.copy(operation = "other"), 10))
        assertEquals(IntakeUndoResult.WindowExpired, attempt(token.copy(generation = 41L), 10))
        val replacement = checkNotNull(DoseLoopPrefs.saveReceipt(app, "two", at))
        assertEquals(IntakeUndoResult.WindowExpired, attempt(token, 100))
        val failed = DoseDueLoop.undoIssued(app, replacement, { at + 500 }) { IntakeUndoResult.Failed("busy") }
        assertTrue(failed is IntakeUndoResult.Failed)
        assertEquals(replacement, DoseLoopPrefs.issued(app, at + 500)?.token)
        val unbound = DoseDueLoop.undoIssued(app, replacement, { at + 600 }) { IntakeUndoResult.NoRollbackBound }
        assertEquals(IntakeUndoResult.NoRollbackBound, unbound)
        assertEquals(
            com.noop.R.string.doses_n_not_undone to com.noop.R.string.doses_n_not_undone_text,
            unbound.whyNot,
        )
        assertEquals(replacement, DoseLoopPrefs.issued(app, at + 600)?.token)
        assertNull(IntakeUndoResult.Recovered("dose-1").whyNot)
        assertEquals(0, calls)
        assertTrue(attempt(replacement, 899_999) is IntakeUndoResult.Undone)
        assertEquals(IntakeUndoResult.WindowExpired, attempt(replacement, 899_999))
        assertEquals(1, calls)
    }

    @Test fun mismatchedStorageAndLateCompletionCannotReverseOrClearANewerReceipt() = runBlocking {
        val at = 1_800_000_000_000L
        val token = checkNotNull(DoseLoopPrefs.saveReceipt(app, "one", at))
        app.getSharedPreferences("noop_dose_loop", 0).edit().putString("receipt", "two").commit()
        assertEquals(IntakeUndoResult.WindowExpired, DoseDueLoop.undoIssued(app, token, { at }) { error("mismatch") })
        val newer = DoseLoopPrefs.saveReceipt(app, "two", at + 1)
        DoseLoopPrefs.clearReceipt(app, token)
        assertEquals(newer, DoseLoopPrefs.issued(app, at + 1)?.token)
    }

    @Test fun sampleAndObsoleteGenerationsCannotReachASurfaceWriter() = runBlocking {
        val writer = ProcessWriterAdmission()
        val before = writer.currentGeneration()
        val sample = writer.enterSampleMode(LocalDate.of(2026, 12, 8))
        assertFalse(DoseDueLoop.admitted(app, sample, false, writer) { true })
        val live = writer.exitSampleMode()
        assertFalse(DoseDueLoop.admitted(app, before, false, writer) { true })
        assertTrue(DoseDueLoop.admitted(app, live, false, writer) { true })
    }

    private val at = LocalDate.of(2026, 12, 8).atTime(9, 0).atZone(ZoneId.of("UTC")).toInstant()

    private suspend fun showDose(): DosesWidgetModel {
        DoseLoopPrefs.setReminders(app, false)
        DoseLoopPrefs.setHideCompoundNames(app, false)
        BiohackStoreProvider.openOrShut(app).upsertSchedule(
            DoseSchedule(id = "shown", compoundId = ClinicalCatalog.MAGNESIUM_GLYCINATE.id,
                startEpochSec = at.epochSecond - 86_400L - 3_600L,
                steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60))),
        )
        return DoseDueLoop.widgetModel(app, at.toEpochMilli())
    }

    /** Fail every attempt to read back the committed receipt until this simulated process stops. */
    private suspend fun interruptedTake(notice: Boolean = false): PendingTake {
        val card = showDose()
        val offer = if (notice) {
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            DoseOffer(widgetGeneration(app), checkNotNull(DoseLoopPrefs.notifiedSlots(app)), true)
        } else checkNotNull(card.offer)
        val seam = checkNotNull(CoreBiohack.callSeam)
        var takes = 0
        try {
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.TAKE_DUE) takes++
                if (op == CoreBiohack.OPEN_RECEIPTS) error("receipt unavailable until restart")
                seam(op, args)
            }
            val result = DoseDueLoop.take(app, offer) as DoseTakeResult.Logged
            assertNull(result.undo)
            assertEquals(1, takes)
            val pointer = checkNotNull(PendingTake.parse(checkNotNull(DoseLoopPrefs.pending(app))))
            assertEquals(offer, pointer.offer)
            assertEquals(pointer.key, result.receipt.widget)
            assertEquals(at.toEpochMilli(), pointer.atMs)
            assertFalse(pointer.wire.contains("shown"))
            assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            return pointer
        } finally {
            CoreBiohack.callSeam = seam
        }
    }

    private fun dropProcessState() {
        DosesWidgetLive.model.value = null
        BiohackStoreProvider.replaceMountedDatabase { /* drop the mounted handle, keep the fixture journal */ }
    }

    private suspend fun reopen() {
        dropProcessState()
        assertTrue(DoseDueLoop.reconcile(app).isSuccess)
    }

    @Test fun stopBeforeNativeCommitNeverTakesOnLaunchOrBorrowsAnotherWritersSlot() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val offer = checkNotNull(showDose().offer)
            val now = at.toEpochMilli()
            DoseLoopPrefs.begin(app, offer, BiohackStoreProvider.openOrShut(app).widgetRevision(), now)
            repeat(2) { reopen() }
            val store = BiohackStoreProvider.openOrShut(app)
            assertTrue(store.listAllDoses().isEmpty())
            assertNull(FakeCoreBiohackSeam.lastTakeDue)
            assertNull(DoseLoopPrefs.pending(app))
            assertNull(DoseLoopPrefs.issued(app, now))
            val slot = checkNotNull(DoseDueLoop.state(app).takeable?.suggestion?.slot)
            DoseLoopPrefs.begin(app, offer, store.widgetRevision(), now)
            val other = store.takeDue(listOf(slot.drawnFrom(null).toConfirmation(at.epochSecond)), now)
            repeat(2) { reopen() }
            assertNull(DoseLoopPrefs.issued(app, now))
            assertEquals(other.doses.single().doseId, BiohackStoreProvider.openOrShut(app).listAllDoses().single().id)
        }

    @Test fun lostPublicationReopensTwiceWithoutATapAndUndoesOnlyTheOriginalWrite() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake()
            val before = BiohackStoreProvider.openOrShut(app).listAllDoses().single()
            // Android changes the process view before reporting a failed preferences disk write.
            assertNull(DoseLoopPrefs.saveReceipt(app, "unpublished", pointer.atMs, operation = pointer.operation,
                expected = pointer, commit = { it.commit(); false }))
            assertEquals(pointer.wire, DoseLoopPrefs.pending(app))
            assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            val seam = checkNotNull(CoreBiohack.callSeam)
            var repeats = 0
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.TAKE_DUE) repeats++
                seam(op, args)
            }
            try {
                var first: IssuedUndo? = null
                repeat(2) { index ->
                    kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(30L + index)))) {
                        reopen()
                        val issued = checkNotNull(DoseLoopPrefs.issued(app, pointer.atMs + 31_000))
                        assertEquals(pointer.atMs, issued.token.atMs)
                        assertEquals(pointer.operation, issued.token.operation)
                        assertEquals(before.id, org.json.JSONObject(issued.encoded).getString("id"))
                        assertEquals(before, BiohackStoreProvider.openOrShut(app).listAllDoses().single())
                        if (index == 0) first = issued else assertEquals(first, issued)
                        assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, pointer.offer))
                    }
                }
                val original = checkNotNull(first).token
                assertNull(DoseLoopPrefs.issued(app, pointer.atMs + 900_000))
                kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusMillis(899_999)))) {
                    assertTrue(DoseDueLoop.undo(app, original) is IntakeUndoResult.Undone)
                    assertEquals(IntakeUndoResult.WindowExpired, DoseDueLoop.undo(app, original))
                }
                // Even replaying the old pointer cannot resurrect the retired native receipt.
                app.getSharedPreferences("noop_dose_loop", 0).edit().putString("pendingTake", pointer.wire).commit()
                repeat(2) {
                    reopen()
                    assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
                    assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, pointer.offer))
                }
                assertEquals(0, repeats)
                assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun interruptedNoticeKeepsItsOriginalTimeoutAndHidesNamesAfterRestart() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake(notice = true)
            DoseLoopPrefs.setHideCompoundNames(app, true)
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(60)))) {
                reopen()
                val issued = checkNotNull(DoseLoopPrefs.issued(app, pointer.atMs + 60_000))
                assertNull(issued.name)
                val logged = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification("dose-logged", 4260)!!
                assertEquals(840_000L, logged.timeoutAfter)
                val undo = shadowOf(logged.actions.single().actionIntent).savedIntent
                assertEquals(issued.token, UndoToken.parse(undo.getStringExtra("receipt")))
                assertFalse(undo.toUri(Intent.URI_INTENT_SCHEME).contains("shown"))
            }
        }

    @Test fun pendingAdoptionFailedAdoptionAndExpiredTermsMaskRetainedContentAndDeferRecovery() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake(notice = true)
            val original = BiohackStoreProvider.openOrShut(app).listAllDoses().single()
            val widget = app.getSharedPreferences("noop_widget", 0)
            widget.edit().putInt("recovery", 80).commit()
            val prefs = app.getSharedPreferences("noop_dose_loop", 0)
            val before = prefs.all
            val seam = checkNotNull(CoreBiohack.callSeam)
            val calls = mutableListOf<String>()
            val ready = WidgetLaunchShadow.ready
            val consent = com.noop.prefs.NoopPrefs.of(app)
            assertTrue(com.noop.prefs.NoopPrefs.commitConsent(consent, "expired-version", at))
            val expired = ready.copy(consent = com.noop.prefs.NoopPrefs.consentAccepted(consent, com.noop.ui.device.Terms.CURRENT_VERSION))
            try {
                CoreBiohack.callSeam = { op, args -> calls += op; seam(op, args) }
                for (denied in listOf(
                    ready.copy(adoptionReady = false, store = com.noop.core.CoreStoreAvailability.State.Opening),
                    ready.copy(adoptionReady = false, store = com.noop.core.CoreStoreAvailability.State.Unavailable),
                    expired,
                )) {
                    WidgetLaunchShadow.snapshot = denied
                    assertEquals(WidgetSnapshot(), WidgetState.read(app).snapshot)
                    WidgetSnapshotStore.save(app, WidgetSnapshot(recoveryPct = 42))
                    assertEquals(80, widget.getInt("recovery", -1))
                    assertEquals(dosesPlaceholder(app.resources), DoseDueLoop.widgetModel(app, pointer.atMs))
                    assertTrue(DoseDueLoop.state(app).due.isEmpty())
                    assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, pointer.offer))
                    DoseDueLoop.snooze(app, pointer.offer, at.epochSecond)
                    assertTrue(DoseDueLoop.recoverPending(app))
                    assertEquals(DoseReconcileOutcome.NoOp, DoseDueLoop.reconcileWith(app,
                        placedProvider = { error("blocked before enumeration") },
                        stateLoader = { _, _ -> error("blocked before journal read") }))
                    assertEquals(before, prefs.all)
                    assertNull(loggedNotice())
                }
                assertTrue(calls.isEmpty())
            } finally {
                CoreBiohack.callSeam = seam
                WidgetLaunchShadow.snapshot = ready
            }
            assertTrue(com.noop.prefs.NoopPrefs.commitConsent(consent, com.noop.ui.device.Terms.CURRENT_VERSION, at))
            reopen()
            assertEquals(pointer.operation, DoseLoopPrefs.issued(app, pointer.atMs)?.token?.operation)
            assertEquals(original, BiohackStoreProvider.openOrShut(app).listAllDoses().single())
        }

    @Test fun aGlanceUpdateCanStartAColdSessionOutsideTheSurfaceLock() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val card = showDose()
            var redrawn = false
            val outcome = DoseDueLoop.reconcileWith(app, placedProvider = { 1 }, widgetUpdater = {
                assertFalse(DoseDueSlots.lock.isLocked)
                assertEquals(card.offer, DoseDueLoop.widgetModel(app, at.toEpochMilli()).offer)
                redrawn = true
            }, alarmScheduler = { _, _ -> })
            assertEquals(DoseReconcileOutcome.Succeeded, outcome)
            assertTrue(redrawn)
        }

    @Test fun permissionAndSourceAreRecheckedAfterWaitingForAdmission() = runBlocking {
        var writes = 0
        val ready = WidgetLaunchShadow.ready
        val consentChanges = ProcessWriterAdmission(startupBarrier = {
            WidgetLaunchShadow.snapshot = ready.copy(consent = false)
        })
        assertFalse(DoseDueLoop.externalAction(app, consentChanges.currentGeneration(), false, consentChanges) { writes++; true })
        assertFalse(WidgetLaunchShadow.snapshot.consent)
        WidgetLaunchShadow.snapshot = ready
        lateinit var sourceChanges: ProcessWriterAdmission
        sourceChanges = ProcessWriterAdmission(startupBarrier = { sourceChanges.advanceGeneration() })
        val old = sourceChanges.currentGeneration()
        assertFalse(DoseDueLoop.externalAction(app, old, false, sourceChanges) { writes++; true })
        assertEquals(old + 1L, sourceChanges.currentGeneration())
        assertEquals(0, writes)
    }

    @Test fun permissionLossAfterReceiptPersistenceDefersBothUndoAndDelivery() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(consent = false)
            assertNull(DoseLoopPrefs.issued(app, token.atMs))
            assertTrue(DoseDueLoop.recoverPending(app))
            assertEquals(IntakeUndoResult.WindowExpired, DoseDueLoop.undo(app, token))
            assertEquals(token.wire, DoseLoopPrefs.delivery(app))
            assertNull(loggedNotice())
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            repeat(2) { reopen() }
            assertNull(DoseLoopPrefs.delivery(app))
            assertEquals(token, DoseLoopPrefs.issued(app, token.atMs)?.token)
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
            assertTrue(loggedNotice() != null)
        }

    private fun loggedNotice() = shadowOf(app.getSystemService(NotificationManager::class.java))
        .getNotification("dose-logged", 4260)

    /** Simulate termination either side of NotificationManager.notify, before its acknowledgment. */
    private suspend fun stopAtDelivery(afterPosting: Boolean): UndoToken {
        val pointer = interruptedTake(notice = true)
        assertEquals(0, DoseDueLoop.placedWidgets(app))
        var reached = false
        try {
            DoseDueLoop.recoverPending(app) { context, token, now ->
                assertNull(DoseLoopPrefs.pending(app))
                assertEquals(pointer.operation, token.operation)
                assertEquals(pointer.atMs, token.atMs)
                assertEquals(token.wire, DoseLoopPrefs.delivery(app))
                if (afterPosting) check(DoseDueNotifier.showRecoveredUndo(context, token, now))
                reached = true
                throw kotlinx.coroutines.CancellationException("simulated stop")
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            // The application stopped without acknowledging the notice.
        }
        assertTrue(reached)
        val issued = checkNotNull(DoseLoopPrefs.issued(app, pointer.atMs))
        assertEquals(issued.token.wire, DoseLoopPrefs.delivery(app))
        assertEquals(afterPosting, loggedNotice() != null)
        return issued.token
    }

    @Test fun persistedNoticeRetriesFailureOnTwoColdStartsWithoutRepeatingTake() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            val dose = BiohackStoreProvider.openOrShut(app).listAllDoses().single()
            val seam = checkNotNull(CoreBiohack.callSeam)
            var takes = 0
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.TAKE_DUE) takes++
                seam(op, args)
            }
            try {
                var failedPosts = 0
                assertFalse(DoseDueLoop.recoverPending(app) { _, _, _ -> failedPosts++; false })
                assertEquals(1, failedPosts)
                assertEquals(token.wire, DoseLoopPrefs.delivery(app))
                val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
                manager.setNotificationsEnabled(false)
                assertFalse(DoseDueLoop.recoverPending(app))
                manager.setNotificationsEnabled(true)
                assertEquals(deliveryId(token).attempted, deliveryFile.readText())
                assertNull(loggedNotice())
                assertEquals(token.wire, DoseLoopPrefs.delivery(app))
                DoseLoopPrefs.setHideCompoundNames(app, true)
                repeat(2) { index ->
                    kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(60L + index)))) {
                        reopen()
                        assertNull(DoseLoopPrefs.delivery(app))
                        val logged = checkNotNull(loggedNotice())
                        assertFalse(deliveryFile.exists())
                        assertEquals(840_000L, logged.timeoutAfter)
                        assertTrue(logged.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
                        val undo = shadowOf(logged.actions.single().actionIntent).savedIntent
                        assertEquals(token.wire, undo.getStringExtra("receipt"))
                        assertFalse(undo.toUri(Intent.URI_INTENT_SCHEME).contains("shown"))
                        assertNull(DoseLoopPrefs.issued(app, token.atMs + 61_000L)?.name)
                        assertEquals(dose, BiohackStoreProvider.openOrShut(app).listAllDoses().single())
                    }
                }
                assertEquals(0, takes)
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun aPostWithoutAcknowledgmentKeepsItsExistingDeadlineAndStaysDismissed() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = true)
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(90)))) {
                reopen()
                assertNull(DoseLoopPrefs.delivery(app))
                assertEquals(DoseLoopPrefs.UNDO_WINDOW_MS, checkNotNull(loggedNotice()).timeoutAfter)
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                reopen()
                assertNull(loggedNotice())
                assertEquals(token, DoseLoopPrefs.issued(app, token.atMs + 90_000L)?.token)
            }
        }

    @Test fun deletionBeforeAcknowledgmentRetiresOnlyThatDeliveryAcrossTwoRestarts() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = true)
            val dismiss = shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent
            app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
            DoseDueNotifier.handle(app, Intent(dismiss).putExtra("generation", token.generation + 1))
            assertEquals(token.wire, DoseLoopPrefs.delivery(app))
            DoseDueNotifier.handle(app, dismiss)
            assertNull(DoseLoopPrefs.delivery(app))
            repeat(2) { reopen() }
            assertNull(loggedNotice())
            assertEquals(token, DoseLoopPrefs.issued(app, token.atMs)?.token)
        }

    private val deliveryFile get() = app.noBackupFilesDir.resolve("goose.notice-delivery")
    private fun deliveryId(token: UndoToken) = UndoNoticeDelivery.Identity(token.generation, token.fingerprint)

    /** A fresh receiver and installation-local disk are all that the barred process can use. */
    private fun coldDelete(intent: Intent) {
        val cold = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                error("Dismissal opened live preferences")
        }
        val seam = CoreBiohack.callSeam
        var calls = 0
        try {
            CoreBiohack.callSeam = { _, _ -> calls++; error("Dismissal opened the journal") }
            DoseDueActionReceiver().onReceive(cold, Intent(intent))
            assertEquals(0, calls)
        } finally {
            CoreBiohack.callSeam = seam
        }
    }

    @Test fun aColdDismissalDuringAdoptionCannotReadOrWriteTheLiveReceipt() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = true)
            val original = checkNotNull(DoseLoopPrefs.issued(app, token.atMs))
            val dose = BiohackStoreProvider.openOrShut(app).listAllDoses().single()
            val dismiss = shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent
            assertFalse(dismiss.hasExtra("receipt"))
            assertFalse(dismiss.toUri(Intent.URI_INTENT_SCHEME).contains(token.operation))
            assertEquals(deliveryId(token).attempted, deliveryFile.readText())

            dropProcessState() // Kill after notify, before the live acknowledgment.
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(adoptionReady = false)
            app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
            coldDelete(dismiss)
            assertEquals(deliveryId(token).dismissed, deliveryFile.readText())
            assertEquals(token.wire, DoseLoopPrefs.delivery(app))
            dropProcessState() // Kill the delete receiver's process while adoption is still pending.

            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(60)))) {
                repeat(2) {
                    reopen()
                    assertNull(DoseLoopPrefs.delivery(app))
                    assertFalse(deliveryFile.exists())
                    assertNull(loggedNotice())
                    assertEquals(original, DoseLoopPrefs.issued(app, token.atMs + 899_999))
                    assertNull(DoseLoopPrefs.issued(app, token.atMs + 900_000))
                    assertEquals(dose, BiohackStoreProvider.openOrShut(app).listAllDoses().single())
                }
            }
        }

    private suspend fun retiredDeleteIntent(): Intent {
        val first = stopAtDelivery(afterPosting = true)
        val old = shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent
        app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
        DoseDueNotifier.handle(app, old)
        assertTrue(DoseDueLoop.undo(app, first) is IntakeUndoResult.Undone)
        return old
    }

    @Test fun failedDisplayOfNewerNoticeRetriesDespiteAnOldDelete() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val old = retiredDeleteIntent()
            val newer = stopAtDelivery(afterPosting = false)
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            manager.setNotificationsEnabled(false)
            try {
                assertFalse(DoseDueLoop.recoverPending(app))
                assertNull(loggedNotice())
            } finally {
                manager.setNotificationsEnabled(true)
            }
            dropProcessState()
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(adoptionReady = false)
            coldDelete(old)
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            repeat(2) { reopen() }
            val posted = checkNotNull(loggedNotice())
            assertEquals(newer.wire, shadowOf(posted.actions.single().actionIntent).savedIntent.getStringExtra("receipt"))
            assertNull(DoseLoopPrefs.delivery(app))
            assertFalse(deliveryFile.exists())
        }

    @Test fun delayedDuplicateCannotSuppressNewerDeliveryOrEraseItsOwnDismissal() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val old = retiredDeleteIntent()
            val newer = stopAtDelivery(afterPosting = true)
            assertFalse(old.data?.schemeSpecificPart == newer.fingerprint)
            val current = shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent
            dropProcessState()
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(adoptionReady = false)
            repeat(2) { coldDelete(old) }
            assertEquals(deliveryId(newer).attempted, deliveryFile.readText())
            assertEquals(newer.wire, DoseLoopPrefs.delivery(app))
            app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
            coldDelete(current)
            coldDelete(old)
            coldDelete(current)
            assertEquals(deliveryId(newer).dismissed, deliveryFile.readText())
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            repeat(2) { reopen() }
            assertNull(loggedNotice())
            assertNull(DoseLoopPrefs.delivery(app))
            assertEquals(newer, DoseLoopPrefs.issued(app, newer.atMs)?.token)
        }

    @Test fun aLegacyDeleteWithoutAPreparedFileStillSuppressesOnlyItsReceipt() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = true)
            val dismiss = Intent(shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent)
                .setData(android.net.Uri.fromParts("dose", token.wire, null)).putExtra("receipt", token.wire)
            app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
            assertTrue(deliveryFile.delete()) // Previous releases never prepared an installation-local file.
            dropProcessState()
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(adoptionReady = false)
            coldDelete(dismiss)
            assertEquals(deliveryId(token).dismissed, deliveryFile.readText())
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            repeat(2) { reopen() }
            assertNull(loggedNotice())
            assertNull(DoseLoopPrefs.delivery(app))
            assertEquals(token, DoseLoopPrefs.issued(app, token.atMs)?.token)
        }

    @Test fun sampleCannotDismissALiveNotification() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = true)
            val dismiss = shadowOf(checkNotNull(loggedNotice()).deleteIntent).savedIntent
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, isSample = true))) {
                coldDelete(dismiss)
            }
            assertEquals(deliveryId(token).attempted, deliveryFile.readText())
            assertEquals(token.wire, DoseLoopPrefs.delivery(app))
            reopen()
            assertTrue(loggedNotice() != null)
            assertNull(DoseLoopPrefs.delivery(app))
        }

    @Test fun remindersDisabledBeforeRetryRetireOnlyTheNotice() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            DoseLoopPrefs.setReminders(app, false)
            DoseLoopPrefs.setReminders(app, true)
            repeat(2) { reopen() }
            assertNull(DoseLoopPrefs.delivery(app))
            assertNull(loggedNotice())
            assertEquals(token, DoseLoopPrefs.issued(app, token.atMs)?.token)
        }

    @Test fun expiredOrSupersededDeliveryCannotFollowAReplacement() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusSeconds(900)))) {
                reopen()
                assertNull(DoseLoopPrefs.delivery(app))
                assertNull(loggedNotice())
            }
            val prefs = app.getSharedPreferences("noop_dose_loop", 0)
            prefs.edit().putString("undoNoticeOwed", token.wire).commit()
            val replacement = checkNotNull(DoseLoopPrefs.saveReceipt(app, "replacement", token.atMs))
            assertNull(DoseLoopPrefs.delivery(app))
            prefs.edit().putString("undoNoticeOwed", token.wire).commit()
            repeat(2) { reopen() }
            assertEquals(replacement, DoseLoopPrefs.issued(app, token.atMs)?.token)
            assertNull(DoseLoopPrefs.delivery(app))
            assertNull(loggedNotice())
        }

    @Test fun deliveryFromAnObsoleteGenerationDoesNotConsultTheCurrentJournal() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            val issued = checkNotNull(DoseLoopPrefs.issued(app, token.atMs))
            val stale = UndoToken.issue(token.generation + 1, token.operation, token.atMs, issued.encoded)
            app.getSharedPreferences("noop_dose_loop", 0).edit()
                .putString("receiptToken", stale.wire).putString("undoNoticeOwed", stale.wire).commit()
            val seam = checkNotNull(CoreBiohack.callSeam)
            var lookups = 0
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.OPEN_RECEIPTS) lookups++
                seam(op, args)
            }
            try {
                repeat(2) { assertTrue(DoseDueLoop.recoverPending(app)) }
                assertEquals(0, lookups)
                assertNull(DoseLoopPrefs.delivery(app))
                assertNull(loggedNotice())
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun nativeChangeAfterPublicationInvalidatesDelivery() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            stopAtDelivery(afterPosting = false)
            val store = BiohackStoreProvider.openOrShut(app)
            store.updateDose(store.listAllDoses().single().copy(note = "edited", userModified = true))
            repeat(2) { reopen() }
            assertNull(DoseLoopPrefs.delivery(app))
            assertNull(loggedNotice())
            assertEquals("edited", BiohackStoreProvider.openOrShut(app).listAllDoses().single().note)
        }

    @Test fun undoBeforeDeliveryAndWidgetOnlyTakeNeverPost() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val token = stopAtDelivery(afterPosting = false)
            assertTrue(DoseDueLoop.undo(app, token) is IntakeUndoResult.Undone)
            assertNull(DoseLoopPrefs.delivery(app))
            repeat(2) { reopen() }
            val card = checkNotNull(DoseDueLoop.widgetModel(app, token.atMs).offer)
            assertTrue(DoseLoopPrefs.reminders(app))
            assertTrue(DoseDueLoop.take(app, card) is DoseTakeResult.Logged)
            assertNull(DoseLoopPrefs.delivery(app))
            repeat(2) { reopen() }
            assertNull(loggedNotice())
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
        }

    @Test fun redeliveryBeforeStartupRecoversTheSameRequestWithoutCallingTakeAgain() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake()
            val seam = checkNotNull(CoreBiohack.callSeam)
            var writes = 0
            try {
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.TAKE_DUE) writes++
                    seam(op, args)
                }
                val recovered = DoseDueLoop.take(app, pointer.offer) as DoseTakeResult.Logged
                assertEquals(pointer.key, recovered.receipt.widget)
                assertEquals(pointer.operation, checkNotNull(recovered.undo).operation)
                assertEquals(pointer.atMs, recovered.atMs)
                assertEquals(recovered.undo, DoseLoopPrefs.issued(app, pointer.atMs)?.token)
                repeat(2) {
                    reopen()
                    assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, pointer.offer))
                }
                assertEquals(0, writes)
                assertEquals(recovered.receipt.doses.single().doseId, BiohackStoreProvider.openOrShut(app).listAllDoses().single().id)
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun aForeignWidgetRequestInTheReplyCannotIssueUndoWithoutJournalProof() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val offer = checkNotNull(showDose().offer)
            val seam = checkNotNull(CoreBiohack.callSeam)
            var writes = 0
            try {
                CoreBiohack.callSeam = { op, args ->
                    when (op) {
                        CoreBiohack.TAKE_DUE -> {
                            writes++
                            val response = org.json.JSONObject(checkNotNull(seam(op, args)))
                            response.getJSONObject("receipt").getJSONArray("itemReceipts")
                                .getJSONObject(0).put("widgetRequestId", "android-take:another")
                            response.toString()
                        }
                        CoreBiohack.OPEN_RECEIPTS -> error("journal unavailable until restart")
                        else -> seam(op, args)
                    }
                }
                assertEquals(DoseTakeResult.WriteFailed, DoseDueLoop.take(app, offer))
                assertEquals(1, writes)
                assertNull(DoseLoopPrefs.issued(app, at.toEpochMilli()))
                val pending = checkNotNull(PendingTake.parse(checkNotNull(DoseLoopPrefs.pending(app))))
                assertEquals(offer, pending.offer)
            } finally {
                CoreBiohack.callSeam = seam
            }
            val original = BiohackStoreProvider.openOrShut(app).listAllDoses().single()
            reopen()
            val undo = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli()))
            assertEquals(offer.publication.substringAfterLast(':'), undo.token.operation)
            assertEquals(original.id, org.json.JSONObject(undo.encoded).getString("id"))
        }

    @Test fun aLostNativeReplyStillReturnsTheCommittedDoseAndItsOriginalUndo() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val offer = checkNotNull(showDose().offer)
            val seam = checkNotNull(CoreBiohack.callSeam)
            var writes = 0
            try {
                CoreBiohack.callSeam = { op, args ->
                    val answer = seam(op, args)
                    if (op == CoreBiohack.TAKE_DUE) {
                        writes++
                        error("lost reply after native commit")
                    }
                    answer
                }
                val logged = DoseDueLoop.take(app, offer) as DoseTakeResult.Logged
                val token = checkNotNull(logged.undo)
                assertEquals(offer.publication.substringAfterLast(':'), token.operation)
                assertEquals(at.toEpochMilli(), token.atMs)
                assertEquals(logged.receipt.doses.single().doseId, BiohackStoreProvider.openOrShut(app).listAllDoses().single().id)
                assertEquals(1, writes)
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun interruptedTakeCannotDisplaceANewerUndoOrCrossASourceBoundary() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake()
            val prefs = app.getSharedPreferences("noop_dose_loop", 0)
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, isSample = true))) {
                DoseDueLoop.reconcile(app)
                assertEquals(pointer.wire, DoseLoopPrefs.pending(app))
                assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            }
            val stale = pointer.copy(offer = pointer.offer.copy(publication =
                pointer.offer.publication.replace(":${pointer.offer.generation}:", ":77:")))
            prefs.edit().putString("pendingTake", stale.wire).commit()
            reopen()
            assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            assertNull(DoseLoopPrefs.pending(app))
            val newer = checkNotNull(DoseLoopPrefs.saveReceipt(app, "newer", pointer.atMs))
            prefs.edit().putString("pendingTake", pointer.wire).commit()
            repeat(2) { reopen() }
            assertEquals(newer, DoseLoopPrefs.issued(app, pointer.atMs)?.token)
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
        }

    @Test fun changedOrExpiredNativeTakeNeverReissuesUndo() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val pointer = interruptedTake()
            val prefs = app.getSharedPreferences("noop_dose_loop", 0)
            for (age in listOf(-1L, 900_000L)) {
                prefs.edit().putString("pendingTake", pointer.wire).commit()
                kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusMillis(age)))) {
                    reopen()
                    assertNull(DoseLoopPrefs.pending(app))
                    assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
                }
            }
            prefs.edit().putString("pendingTake", pointer.copy(offer = pointer.offer.copy(fromNotice = true)).wire).commit()
            reopen()
            assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            val store = BiohackStoreProvider.openOrShut(app)
            store.updateDose(store.listAllDoses().single().copy(note = "edited", userModified = true))
            prefs.edit().putString("pendingTake", pointer.wire).commit()
            repeat(2) { reopen() }
            assertNull(DoseLoopPrefs.issued(app, pointer.atMs))
            assertEquals("edited", BiohackStoreProvider.openOrShut(app).listAllDoses().single().note)
        }

    @Test fun displayedTakeSurvivesReopeningAndCannotReplayAfterUndo() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val card = showDose()
            val intent = checkNotNull(DoseWidgetCommand.intent(app, card, checkNotNull(card.wideAction)))
            repeat(2) {
                DosesWidgetLive.model.value = null
                assertEquals(card.offer, DoseDueLoop.widgetModel(app, at.toEpochMilli()).offer)
            }
            DoseDueNotifier.handle(app, Intent(intent))
            val store = BiohackStoreProvider.openOrShut(app)
            assertEquals(1, store.listAllDoses().size)
            val undo = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli())).token
            repeat(2) { assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, checkNotNull(card.offer))) }
            assertEquals(1, store.listAllDoses().size)
            kotlinx.coroutines.withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at.plusMillis(899_999L)))) {
                assertTrue(DoseDueLoop.undo(app, checkNotNull(UndoToken.parse(undo.wire))) is IntakeUndoResult.Undone)
                assertEquals(IntakeUndoResult.WindowExpired, DoseDueLoop.undo(app, undo))
            }
            val next = DoseDueLoop.widgetModel(app, at.toEpochMilli())
            assertTrue(next.offer != null && next.offer != card.offer)
            assertEquals(DoseTakeResult.NotTakeable, DoseDueLoop.take(app, checkNotNull(card.offer)))
            assertTrue(store.listAllDoses().isEmpty())
        }

    @Test fun notificationUndoRedeliveryCannotClearAReplacement() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val take = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent
            repeat(2) { DoseDueNotifier.handle(app, Intent(take)) }
            val logged = manager.getNotification("dose-logged", 4260)!!
            val undo = shadowOf(logged.actions.single().actionIntent).savedIntent
            val original = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli()))
            assertEquals(original.token, UndoToken.parse(undo.getStringExtra("receipt")))
            val replacement = checkNotNull(DoseLoopPrefs.saveReceipt(app, original.encoded, at.toEpochMilli()))
            assertFalse(replacement == original.token)
            DoseDueNotifier.handle(app, Intent(undo).apply { removeExtra("receipt") })
            DoseDueNotifier.handle(app, Intent(undo))
            assertEquals(replacement, DoseLoopPrefs.issued(app, at.toEpochMilli())?.token)
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
        }

    @Test fun hiddenReminderKeepsNamesOutOfAllIntentsAndSnoozesItsOwnSlotOnce() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setHideCompoundNames(app, true)
            DoseLoopPrefs.setReminders(app, true)
            val state = DoseDueLoop.state(app)
            val dose = state.remindersDue.single()
            DoseDueNotifier.publish(app, state)
            val notice = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification("dose-due", 4260)!!
            for (version in listOf(notice, notice.publicVersion!!)) {
                val intents = version.actions.map { shadowOf(it.actionIntent).savedIntent } + shadowOf(version.contentIntent).savedIntent
                for (intent in intents) {
                    val attributes = intent.toUri(Intent.URI_INTENT_SCHEME)
                    for (word in listOf(dose.suggestion.compoundId, dose.name, "shown", "200 mg")) {
                        assertFalse(attributes.contains(word, ignoreCase = true))
                    }
                    assertNull(intent.getStringExtra("slotKey"))
                    assertNull(intent.getStringExtra("scheduleId"))
                    assertNull(intent.getStringExtra("drawn"))
                }
                assertEquals(GooseWidgetDeepLinks.LOG_DOSE, intents.first().dataString)
            }
            val snooze = shadowOf(notice.actions.last().actionIntent).savedIntent
            val seam = checkNotNull(CoreBiohack.callSeam)
            val asked = mutableListOf<String>()
            try {
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.SNOOZE) {
                        asked += org.json.JSONObject(args).getString("slotKey")
                        """{"isSnoozed":true,"untilEpochSec":${at.epochSecond + 900}}"""
                    } else seam(op, args)
                }
                repeat(2) { DoseDueNotifier.handle(app, Intent(snooze), at.epochSecond) }
                assertEquals(listOf(dose.slotKey), asked)
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test fun failedTakeIsRetryableAndChangedReminderCannotSnooze() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val card = showDose()
            val offer = checkNotNull(card.offer)
            val seam = checkNotNull(CoreBiohack.callSeam)
            var writes = 0
            try {
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.TAKE_DUE) error("busy")
                    if (op == CoreBiohack.SNOOZE) writes++
                    seam(op, args)
                }
                assertEquals(DoseTakeResult.WriteFailed, DoseDueLoop.take(app, offer))
                assertTrue(DoseLoopPrefs.current(app, offer))
                val state = DoseDueLoop.state(app)
                DoseLoopPrefs.setReminders(app, true)
                DoseDueNotifier.publish(app, state)
                val notice = DoseOffer(0, checkNotNull(DoseLoopPrefs.notifiedSlots(app)), true)
                val store = BiohackStoreProvider.openOrShut(app)
                val schedule = store.activeSchedules().single()
                store.upsertSchedule(schedule.copy(steps = listOf(schedule.steps.single().copy(doseQuantity = DoseQuantity(400.0, DoseUnit.MG)))))
                DoseDueLoop.snooze(app, notice, at.epochSecond)
                assertEquals(0, writes)
                assertTrue(store.listAllDoses().isEmpty())
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    /**
     * A1: the widget's composition reads its model from snapshot state, so a publish after a Taken recomposes a
     * session that is still running, and the newer model wins over the one the session started with.
     */
    @Test
    fun `a publish reaches a running session's composition`() {
        val started = dosesPlaceholder(app.resources).copy(state = DoseWidgetState.OVERDUE, atMs = 1_000L)
        val logged = dosesPlaceholder(app.resources).copy(state = DoseWidgetState.LOGGED, atMs = 2_000L)
        Snapshot.withMutableSnapshot { DosesWidgetLive.model.value = null }

        var observed = false
        val reading = Snapshot.takeSnapshot(readObserver = { if (it === DosesWidgetLive.model) observed = true })
        assertSame(started, reading.enter { DosesWidgetLive.newest(started) })
        reading.dispose()
        assertTrue("the composition must subscribe to the published model", observed)

        var changed = false
        val handle = Snapshot.registerApplyObserver { written, _ -> if (DosesWidgetLive.model in written) changed = true }
        DosesWidgetLive.publish(logged)
        handle.dispose()
        assertTrue("publishing must invalidate that read", changed)
        assertSame(logged, DosesWidgetLive.newest(started))
        // An older model never replaces a newer cold start.
        assertSame(logged, DosesWidgetLive.newest(started.copy(atMs = 500L)))
        assertEquals(3_000L, DosesWidgetLive.newest(started.copy(atMs = 3_000L)).atMs)
    }

    /** B-R2-1: a reconcile that read the store before a Taken but publishes after it cannot put the old model back. */
    @Test
    fun `publish keeps the newest model`() {
        Snapshot.withMutableSnapshot { DosesWidgetLive.model.value = null }
        val newer = dosesPlaceholder(app.resources).copy(atMs = 2L)
        DosesWidgetLive.publish(newer)
        DosesWidgetLive.publish(newer.copy(state = DoseWidgetState.DUE, atMs = 1L))
        assertSame(newer, DosesWidgetLive.model.value)
    }

    /** The loop's wake alarm hands off to durable WorkManager work so a contended writer cannot block the receiver. */
    @Test
    fun `the wake alarm enqueues durable background work without blocking on contended writers`() = runBlocking {
        val contendedWriter = ProcessWriterAdmission(initialGeneration = 1L)
        DoseDueLoop.writerAdmissionOverride = { contendedWriter }
        val writerEntered = CompletableDeferred<Unit>()
        val releaseWriter = CompletableDeferred<Unit>()
        val holder = launch(kotlinx.coroutines.Dispatchers.IO) {
            contendedWriter.admit(ProcessWriterAdmission.Kind.SCORING) {
                writerEntered.complete(Unit)
                releaseWriter.await()
            }
        }
        writerEntered.await()
        try {
            DoseLoopPrefs.setReminders(app, false)
            DoseLoopPrefs.setNotifiedSlots(app, "stale")
            DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_WAKE), admissionTimeoutMs = 60L)
            assertEquals(
                1,
                WorkManager.getInstance(app).getWorkInfosForUniqueWork("noop.doseDue").get().count { it.state in active },
            )
            assertEquals("receiver returns before contended background reconcile runs", "stale", DoseLoopPrefs.notifiedSlots(app))
        } finally {
            releaseWriter.complete(Unit)
            holder.join()
            DoseDueLoop.writerAdmissionOverride = null
        }
        assertEquals(DoseReconcileOutcome.NoOp, DoseDueLoop.reconcile(app))
        assertNull(DoseLoopPrefs.notifiedSlots(app))
    }

    @Test
    fun coldProcessTakenSnoozeAndUndoWaitForAdmissionAndSucceedOnceAdmitted() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val coldOpening = WidgetLaunchShadow.ready.copy(
                startupReady = false,
                store = CoreStoreAvailability.State.Opening,
                journal = JournalStart.Asking,
            )

            // 1. Cold widget Taken waits for LiveStartup.awaitAdmission and logs the dose once admitted.
            val card = showDose()
            val widgetTake = checkNotNull(DoseWidgetCommand.intent(app, card, checkNotNull(card.wideAction)))
            dropProcessState()
            WidgetLaunchShadow.snapshot = coldOpening
            val takeStartup = LiveStartup { com.noop.allowsExternalLiveAccess(app) }
            DoseDueLoop.coldStartupProbeOverride = { DoseDueLoop.ColdStartupProbe(takeStartup) }

            val pendingTakeJob = async(start = CoroutineStart.UNDISPATCHED) {
                DoseDueNotifier.handle(app, Intent(widgetTake))
            }
            assertFalse("cold Taken must suspend until admission finishes", pendingTakeJob.isCompleted)
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            assertTrue(takeStartup.begin())
            pendingTakeJob.await()
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)

            // 2. Cold widget Undo waits for admission and reverses the dose once admitted.
            val loggedModel = DoseDueLoop.widgetModel(app, at.toEpochMilli())
            val widgetUndo = checkNotNull(DoseWidgetCommand.intent(app, loggedModel, DosesWidgetAction.Undo))
            dropProcessState()
            WidgetLaunchShadow.snapshot = coldOpening
            val undoStartup = LiveStartup { com.noop.allowsExternalLiveAccess(app) }
            DoseDueLoop.coldStartupProbeOverride = { DoseDueLoop.ColdStartupProbe(undoStartup) }

            val pendingUndoJob = async(start = CoroutineStart.UNDISPATCHED) {
                DoseWidgetCommand.handle(app, Intent(widgetUndo))
            }
            assertFalse("cold Undo must suspend until admission finishes", pendingUndoJob.isCompleted)
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            assertTrue(undoStartup.begin())
            assertTrue(pendingUndoJob.await())
            assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())

            // 3. Cold notification Snooze waits for admission and records the tap-time snooze once admitted.
            DoseLoopPrefs.setReminders(app, true)
            val state = DoseDueLoop.state(app)
            val dueSlot = state.remindersDue.single().slotKey
            DoseDueNotifier.publish(app, state)
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val snoozeIntent = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.last().actionIntent).savedIntent

            val seam = checkNotNull(CoreBiohack.callSeam)
            val snoozedSlots = mutableListOf<Pair<String, Long>>()
            try {
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.SNOOZE) {
                        val parsed = JSONObject(args)
                        snoozedSlots += parsed.getString("slotKey") to parsed.getLong("tappedAtEpochSec")
                    }
                    seam(op, args)
                }
                dropProcessState()
                WidgetLaunchShadow.snapshot = coldOpening
                val snoozeStartup = LiveStartup { com.noop.allowsExternalLiveAccess(app) }
                DoseDueLoop.coldStartupProbeOverride = { DoseDueLoop.ColdStartupProbe(snoozeStartup) }

                val pendingSnoozeJob = async(start = CoroutineStart.UNDISPATCHED) {
                    DoseDueNotifier.handle(app, Intent(snoozeIntent), tappedAtSec = at.epochSecond)
                }
                assertFalse("cold Snooze must suspend until admission finishes", pendingSnoozeJob.isCompleted)
                WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
                assertTrue(snoozeStartup.begin())
                pendingSnoozeJob.await()
                assertEquals(listOf(dueSlot to at.epochSecond), snoozedSlots)
            } finally {
                CoreBiohack.callSeam = seam
                DoseDueLoop.coldStartupProbeOverride = null
            }
        }

    @Test
    fun refusedAndTimedOutColdActionsDoNotMutateAndSurfaceWearerRefusalFeedback() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val card = showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val dueNotice = checkNotNull(manager.getNotification("dose-due", 4260))
            val notifTake = shadowOf(dueNotice.actions.first().actionIntent).savedIntent
            val notifSnooze = shadowOf(dueNotice.actions.last().actionIntent).savedIntent
            val widgetTake = checkNotNull(DoseWidgetCommand.intent(app, card, checkNotNull(card.wideAction)))
            val fakeUndo = UndoToken.issue(0L, UUID.randomUUID().toString(), at.toEpochMilli(), "{}")
            val notifUndo = Intent(app, DoseDueActionReceiver::class.java)
                .setAction(DoseDueNotifier.ACTION_UNDO)
                .setData(android.net.Uri.fromParts("dose", fakeUndo.wire, null))
                .putExtra("generation", 0L)
                .putExtra("receipt", fakeUndo.wire)
            val widgetUndo = Intent(app, DoseDueActionReceiver::class.java)
                .setAction("com.noop.widget.UNDO")
                .addCategory("com.noop.widget.${fakeUndo.wire}")
                .putExtra("operation", fakeUndo.wire)
                .putExtra("generation", 0L)

            val prefs = app.getSharedPreferences("noop_dose_loop", 0)
            val prefsBefore = prefs.all
            val seam = checkNotNull(CoreBiohack.callSeam)
            var coreMutations = 0
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.TAKE_DUE || op == CoreBiohack.SNOOZE || op == CoreBiohack.UNDO_STACK_BATCH) coreMutations++
                seam(op, args)
            }
            try {
                // (b) Refused admission (expired terms & locked/held store): zero mutation + clear wearer feedback.
                for (refused in listOf(
                    WidgetLaunchShadow.ready.copy(consent = false),
                    WidgetLaunchShadow.ready.copy(held = true),
                )) {
                    WidgetLaunchShadow.snapshot = refused
                    DoseDueLoop.coldStartupProbeOverride = {
                        DoseDueLoop.ColdStartupProbe(LiveStartup { false }, canWait = { false })
                    }

                    app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                    DoseDueNotifier.handle(app, Intent(notifTake), admissionTimeoutMs = 50L)
                    val takenRefusal = checkNotNull(loggedNotice())
                    assertEquals("Nothing was logged", takenRefusal.extras.getCharSequence("android.title")?.toString())
                    assertEquals(
                        "Goose could not save it. Open Goose to log it.",
                        takenRefusal.extras.getCharSequence("android.text")?.toString(),
                    )

                    app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                    DoseDueNotifier.handle(app, Intent(notifSnooze), admissionTimeoutMs = 50L)
                    val snoozeRefusal = checkNotNull(loggedNotice())
                    assertEquals("Reminder not snoozed", snoozeRefusal.extras.getCharSequence("android.title")?.toString())
                    assertEquals("Open Goose to check your doses.", snoozeRefusal.extras.getCharSequence("android.text")?.toString())

                    app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                    DoseDueNotifier.handle(app, Intent(notifUndo), admissionTimeoutMs = 50L)
                    val undoRefusal = checkNotNull(loggedNotice())
                    assertEquals("Undo did not finish", undoRefusal.extras.getCharSequence("android.title")?.toString())
                    assertEquals("The dose is still logged.", undoRefusal.extras.getCharSequence("android.text")?.toString())

                    val toastsBeforeTake = ShadowToast.shownToastCount()
                    assertTrue(DoseWidgetCommand.handle(app, Intent(widgetTake), admissionTimeoutMs = 50L))
                    assertEquals(toastsBeforeTake + 1, ShadowToast.shownToastCount())
                    assertEquals(
                        "Nothing was logged. Goose could not save it. Open Goose to log it.",
                        ShadowToast.getTextOfLatestToast(),
                    )

                    val toastsBeforeUndo = ShadowToast.shownToastCount()
                    assertTrue(DoseWidgetCommand.handle(app, Intent(widgetUndo), admissionTimeoutMs = 50L))
                    assertEquals(toastsBeforeUndo + 1, ShadowToast.shownToastCount())
                    assertEquals("Undo did not finish. The dose is still logged.", ShadowToast.getTextOfLatestToast())
                    assertEquals(prefsBefore, prefs.all)
                }

                // (c) Timed-out wait: bounded timeout expires cleanly without mutating or hanging the receiver.
                WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(
                    startupReady = false,
                    store = CoreStoreAvailability.State.Opening,
                    journal = JournalStart.Asking,
                )
                DoseDueLoop.coldStartupProbeOverride = {
                    DoseDueLoop.ColdStartupProbe(LiveStartup { false })
                }
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(notifTake), admissionTimeoutMs = 40L)
                val timedOutNotice = checkNotNull(loggedNotice())
                assertEquals("Nothing was logged", timedOutNotice.extras.getCharSequence("android.title")?.toString())

                val toastsBeforeTimeout = ShadowToast.shownToastCount()
                assertTrue(DoseWidgetCommand.handle(app, Intent(widgetTake), admissionTimeoutMs = 40L))
                assertEquals(toastsBeforeTimeout + 1, ShadowToast.shownToastCount())
                assertEquals(
                    "Nothing was logged. Goose could not save it. Open Goose to log it.",
                    ShadowToast.getTextOfLatestToast(),
                )

                assertEquals(0, coreMutations)
                assertEquals(prefsBefore, prefs.all)
            } finally {
                CoreBiohack.callSeam = seam
                DoseDueLoop.coldStartupProbeOverride = null
                WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            }
            assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
        }

    @Test
    fun coldWorkerMaskDuringLockedStartupRepostsDueReminderOnceAdmitted() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            assertNotNull(manager.getNotification("dose-due", 4260))
            assertNotNull(DoseLoopPrefs.notifiedSlots(app))

            // A cold worker runs while startup is still barred -> masks active notifications.
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready.copy(startupReady = false)
            assertEquals(DoseReconcileOutcome.NoOp, DoseDueLoop.reconcile(app))
            assertNull(manager.getNotification("dose-due", 4260))

            // Startup finishes and next reconcile runs -> the still-due dose notice is re-posted.
            WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
            assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
            assertNotNull("due reminder masked during cold startup must be re-posted once admitted",
                manager.getNotification("dose-due", 4260))
        }

    @Test
    fun writerContentionAfterSlowColdStartBoundsReceiverCompletionAndSurfacesExplicitRefusal() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            val writer = ProcessWriterAdmission(initialGeneration = 11L)
            DoseDueLoop.writerAdmissionOverride = { writer }

            val card = showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app), generation = writer.currentGeneration())
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val dueNotice = checkNotNull(manager.getNotification("dose-due", 4260))
            val notifTake = shadowOf(dueNotice.actions.first().actionIntent).savedIntent
            val notifSnooze = shadowOf(dueNotice.actions.last().actionIntent).savedIntent
            val widgetTake = checkNotNull(DoseWidgetCommand.intent(app, card, checkNotNull(card.wideAction)))
            val publishedBefore = checkNotNull(DoseLoopPrefs.notifiedSlots(app))

            val coldOpening = WidgetLaunchShadow.ready.copy(
                startupReady = false,
                store = CoreStoreAvailability.State.Opening,
                journal = JournalStart.Asking,
            )

            // Hold ProcessWriterAdmission across a slow cold startup so startup consumes ~60 ms of a 130 ms
            // shared monotonic budget and lock acquisition times out cleanly in the remaining ~70 ms.
            val writerEntered = CompletableDeferred<Unit>()
            val releaseWriter = CompletableDeferred<Unit>()
            val contendedJob = launch(kotlinx.coroutines.Dispatchers.IO) {
                writer.admit(ProcessWriterAdmission.Kind.SCORING) {
                    writerEntered.complete(Unit)
                    releaseWriter.await()
                }
            }
            writerEntered.await()
            try {
                suspend fun exerciseSlowColdStartThenContendedLock(action: suspend () -> Unit): Long {
                    WidgetLaunchShadow.snapshot = coldOpening
                    val startup = LiveStartup { com.noop.allowsExternalLiveAccess(app) }
                    DoseDueLoop.coldStartupProbeOverride = { DoseDueLoop.ColdStartupProbe(startup) }
                    val opener = launch(kotlinx.coroutines.Dispatchers.Default) {
                        delay(55L)
                        WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
                        startup.begin()
                    }
                    val startedNs = System.nanoTime()
                    action()
                    val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                    opener.join()
                    return elapsedMs
                }

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                val takeElapsedMs = exerciseSlowColdStartThenContendedLock {
                    DoseDueNotifier.handle(app, Intent(notifTake), admissionTimeoutMs = 130L)
                }
                assertTrue("shared monotonic budget must finish without hanging (took ${takeElapsedMs}ms)", takeElapsedMs < 1_500L)
                val takeRefusal = checkNotNull(loggedNotice())
                assertEquals("Nothing was logged", takeRefusal.extras.getCharSequence("android.title")?.toString())
                assertEquals("Goose could not save it. Open Goose to log it.", takeRefusal.extras.getCharSequence("android.text")?.toString())

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                val snoozeElapsedMs = exerciseSlowColdStartThenContendedLock {
                    DoseDueNotifier.handle(app, Intent(notifSnooze), tappedAtSec = at.epochSecond, admissionTimeoutMs = 130L)
                }
                assertTrue("contended Snooze must finish within shared budget (took ${snoozeElapsedMs}ms)", snoozeElapsedMs < 1_500L)
                val snoozeRefusal = checkNotNull(loggedNotice())
                assertEquals("Reminder not snoozed", snoozeRefusal.extras.getCharSequence("android.title")?.toString())
                assertEquals("Open Goose to check your doses.", snoozeRefusal.extras.getCharSequence("android.text")?.toString())

                val toastsBefore = ShadowToast.shownToastCount()
                val widgetElapsedMs = exerciseSlowColdStartThenContendedLock {
                    assertTrue(DoseWidgetCommand.handle(app, Intent(widgetTake), admissionTimeoutMs = 130L))
                }
                assertTrue("contended widget Take must finish within shared budget (took ${widgetElapsedMs}ms)", widgetElapsedMs < 1_500L)
                assertEquals(toastsBefore + 1, ShadowToast.shownToastCount())
                assertEquals(
                    "Nothing was logged. Goose could not save it. Open Goose to log it.",
                    ShadowToast.getTextOfLatestToast(),
                )

                assertEquals("due publication must stay unconsumed for retry after contention timeout", publishedBefore, DoseLoopPrefs.notifiedSlots(app))
                assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
            } finally {
                releaseWriter.complete(Unit)
                contendedJob.join()
                WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
                DoseDueLoop.coldStartupProbeOverride = null
            }

            // Also verify contention on the inner DoseDueSlots.lock shares the same monotonic deadline.
            DoseDueSlots.lock.lock()
            try {
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(notifTake), admissionTimeoutMs = 80L)
                val surfaceLockRefusal = checkNotNull(loggedNotice())
                assertEquals("Nothing was logged", surfaceLockRefusal.extras.getCharSequence("android.title")?.toString())
                assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
            } finally {
                DoseDueSlots.lock.unlock()
            }
        }

    @Test
    fun snoozeFailureAndStalePublicationSurfaceExplicitFeedbackWithoutConsumingDueNotice() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val initialSnooze = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.last().actionIntent).savedIntent
            val initialPublication = checkNotNull(DoseLoopPrefs.notifiedSlots(app))

            val seam = checkNotNull(CoreBiohack.callSeam)
            var snoozeCalls = 0
            try {
                // 1. Failed snooze write (isSnoozed = false / null) leaves notice unconsumed and posts explicit failure feedback.
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.SNOOZE) {
                        snoozeCalls++
                        """{"isSnoozed":false}"""
                    } else seam(op, args)
                }
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(initialSnooze), tappedAtSec = at.epochSecond)
                assertEquals(1, snoozeCalls)
                assertEquals("failed snooze must not consume notifiedSlots", initialPublication, DoseLoopPrefs.notifiedSlots(app))
                val failedFeedback = checkNotNull(loggedNotice())
                assertEquals("Reminder not snoozed", failedFeedback.extras.getCharSequence("android.title")?.toString())
                assertEquals("Open Goose to check your doses.", failedFeedback.extras.getCharSequence("android.text")?.toString())

                // 2. Schedule changes to 400 mg and re-publishes -> tapping the stale 200 mg Snooze button performs 0 writes
                //    and tells the wearer it was out of date.
                val store = BiohackStoreProvider.openOrShut(app)
                val schedule = store.activeSchedules().single()
                store.upsertSchedule(schedule.copy(steps = listOf(schedule.steps.single().copy(doseQuantity = DoseQuantity(400.0, DoseUnit.MG)))))
                DoseDueNotifier.publish(app, DoseDueLoop.state(app))
                val updatedPublication = checkNotNull(DoseLoopPrefs.notifiedSlots(app))
                assertFalse(initialPublication == updatedPublication)

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(initialSnooze), tappedAtSec = at.epochSecond)
                assertEquals("stale Snooze publication must not invoke native SNOOZE", 1, snoozeCalls)
                val staleFeedback = checkNotNull(loggedNotice())
                assertEquals("Reminder not snoozed", staleFeedback.extras.getCharSequence("android.title")?.toString())
                assertEquals("This was out of date. Check the dose and try again.", staleFeedback.extras.getCharSequence("android.text")?.toString())
            } finally {
                CoreBiohack.callSeam = seam
            }
        }

    @Test
    fun staleTakenPublicationSurfacesOutOfDateFeedbackWhileDuplicateDeliveryAndUnrelatedUndoStaySafe() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val staleTake = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent

            // Schedule changes from 200 mg to 400 mg and publishes a fresh notice.
            val store = BiohackStoreProvider.openOrShut(app)
            val schedule = store.activeSchedules().single()
            store.upsertSchedule(schedule.copy(steps = listOf(schedule.steps.single().copy(doseQuantity = DoseQuantity(400.0, DoseUnit.MG)))))
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val currentTake = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent

            // 1. Tapping stale 200 mg Taken must NOT return silently: logs 0 doses and posts out-of-date feedback.
            app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
            DoseDueNotifier.handle(app, Intent(staleTake))
            assertTrue(store.listAllDoses().isEmpty())
            val outOfDate = checkNotNull(loggedNotice())
            assertEquals("Nothing was logged", outOfDate.extras.getCharSequence("android.title")?.toString())
            assertEquals("This was out of date. Check the dose and try again.", outOfDate.extras.getCharSequence("android.text")?.toString())

            // 2. Tapping current 400 mg Taken twice logs once and keeps the Undo notice intact on duplicate delivery.
            repeat(2) { DoseDueNotifier.handle(app, Intent(currentTake)) }
            assertEquals(1, store.listAllDoses().size)
            assertEquals(400.0, store.listAllDoses().single().doseMg, 1e-6)
            val activeUndoNotice = checkNotNull(loggedNotice())
            assertEquals("Dose logged", activeUndoNotice.extras.getCharSequence("android.title")?.toString())
            assertEquals(1, activeUndoNotice.actions.size)

            // 3. Tapping the old stale 200 mg Taken while 400 mg's Undo notice is active preserves the Undo button
            //    in the shade and delivers out-of-date feedback via Toast.
            val toastsBefore = ShadowToast.shownToastCount()
            DoseDueNotifier.handle(app, Intent(staleTake))
            assertEquals(toastsBefore + 1, ShadowToast.shownToastCount())
            assertEquals(
                "Nothing was logged. This was out of date. Check the dose and try again.",
                ShadowToast.getTextOfLatestToast(),
            )
            assertEquals("active Undo notice in shade must remain intact", "Dose logged", checkNotNull(loggedNotice()).extras.getCharSequence("android.title")?.toString())
            assertEquals(1, checkNotNull(loggedNotice()).actions.size)
        }

    @Test
    fun keyedInProgressCommitFinishesReceiverWithinBudgetWithoutFalseFailureOrDuplicateReplay() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val takeIntent = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent

            val seam = checkNotNull(CoreBiohack.callSeam)
            val enteredCommit = java.util.concurrent.CountDownLatch(1)
            val releaseCommit = java.util.concurrent.CountDownLatch(1)
            val takeCalls = java.util.concurrent.atomic.AtomicInteger(0)
            try {
                CoreBiohack.callSeam = { op, args ->
                    if (op == CoreBiohack.TAKE_DUE) {
                        takeCalls.incrementAndGet()
                        enteredCommit.countDown()
                        check(releaseCommit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    seam(op, args)
                }

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                val toastsBefore = ShadowToast.shownToastCount()

                // First receiver call acquires locks and arms the keyed commit, then detaches when its 70 ms budget expires.
                val firstReceiver = async(kotlinx.coroutines.Dispatchers.Default) {
                    DoseDueNotifier.handle(app, Intent(takeIntent), admissionTimeoutMs = 70L)
                }
                assertTrue("commit must arm inside lock before budget expires", enteredCommit.await(2, java.util.concurrent.TimeUnit.SECONDS))
                firstReceiver.await()

                // Receiver finished on time with ZERO false "Nothing was logged" notice or Toast while commit is still running!
                assertNull("finishing receiver must not report a false failure for an armed commit", loggedNotice())
                assertEquals(toastsBefore, ShadowToast.shownToastCount())

                // A duplicate broadcast arriving while the commit is still in-flight joins the keyed operation without replaying TAKE_DUE.
                val duplicateInFlight = async(kotlinx.coroutines.Dispatchers.Default) {
                    DoseDueNotifier.handle(app, Intent(takeIntent), admissionTimeoutMs = 40L)
                }
                duplicateInFlight.await()
                assertEquals("in-flight duplicate broadcast must never replay TAKE_DUE", 1, takeCalls.get())
                assertNull(loggedNotice())

                // Unblock the native commit and allow the background keyed commit to finish publishing its Undo receipt.
                releaseCommit.countDown()
                val waitEndNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
                while (loggedNotice() == null && System.nanoTime() < waitEndNs) {
                    delay(15L)
                }
                val logged = checkNotNull(loggedNotice())
                assertEquals("Dose logged", logged.extras.getCharSequence("android.title")?.toString())
                assertEquals(1, takeCalls.get())
                assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)

                // A post-completion replay of the same Taken intent remains idempotent.
                DoseDueNotifier.handle(app, Intent(takeIntent), admissionTimeoutMs = 200L)
                assertEquals(1, takeCalls.get())
                assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
                assertEquals("Dose logged", checkNotNull(loggedNotice()).extras.getCharSequence("android.title")?.toString())
            } finally {
                releaseCommit.countDown()
                CoreBiohack.callSeam = seam
            }
        }

    /**
     * R5 (attached): after a Take commits and recoverLocked matches the keyed receipt and saves Undo,
     * a transient read failure on the SECOND journal lookup inside deliverLocked must NEVER escape or
     * report "Nothing was logged" — it retains Logged, preserves Undo + delivery debt, and requests reconcile.
     */
    @Test
    fun postCommitDeliverLockedReadFailureAttachedRetainsLoggedUndoAndRequestsReconcile() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val takeIntent = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent

            val seam = checkNotNull(CoreBiohack.callSeam)
            var takeCalls = 0
            var openReceiptsCalls = 0
            val toastsBefore = ShadowToast.shownToastCount()
            try {
                CoreBiohack.callSeam = { op, args ->
                    when (op) {
                        CoreBiohack.TAKE_DUE -> {
                            takeCalls++
                            // Commit in SQLite, then simulate lost JNI reply so recoverLocked resolves via OPEN_RECEIPTS #1.
                            seam(op, args)
                            error("lost reply after native commit")
                        }
                        CoreBiohack.OPEN_RECEIPTS -> {
                            openReceiptsCalls++
                            if (openReceiptsCalls == 2) {
                                error("transient second journal read failure inside deliverLocked")
                            }
                            seam(op, args)
                        }
                        else -> seam(op, args)
                    }
                }

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(takeIntent))

                assertEquals("exactly one dose must be committed", 1, takeCalls)
                assertTrue("second journal lookup inside deliverLocked must have been exercised", openReceiptsCalls >= 2)
                assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
                assertEquals("zero failure Toasts on committed Take", toastsBefore, ShadowToast.shownToastCount())

                val notice = checkNotNull(loggedNotice())
                val title = notice.extras.getCharSequence("android.title")?.toString()
                assertEquals("committed Take must never say Nothing was logged", "Dose logged", title)
                assertNull("due reminder must be cancelled after commit", manager.getNotification("dose-due", 4260))

                val issued = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli()))
                assertEquals("delivery debt must stay intact for retry", issued.token.wire, DoseLoopPrefs.delivery(app))
                assertTrue(
                    "reconciliation must be requested after post-commit delivery failure",
                    WorkManager.getInstance(app).getWorkInfosForUniqueWork("noop.doseDue").get().any { it.state in active },
                )
            } finally {
                CoreBiohack.callSeam = seam
            }

            // Once the transient read error clears, reconcile delivers the full verified Undo notice and Undo works.
            assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
            assertNull("delivery debt clears after successful retry", DoseLoopPrefs.delivery(app))
            val delivered = checkNotNull(loggedNotice())
            assertEquals("Dose logged", delivered.extras.getCharSequence("android.title")?.toString())
            val undoAction = shadowOf(delivered.actions.single().actionIntent).savedIntent
            val recoveredToken = checkNotNull(UndoToken.parse(undoAction.getStringExtra("receipt")))
            assertEquals(DoseLoopPrefs.issued(app, at.toEpochMilli())?.token, recoveredToken)
            assertTrue(DoseDueLoop.undo(app, recoveredToken) is IntakeUndoResult.Undone)
            assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
        }

    /**
     * R5 (detached): when the receiver budget expires while commit is armed and a transient failure hits the
     * SECOND journal read inside deliverLocked after commit, the detached completion callback MUST still run
     * with Finished(Logged), zero "Nothing was logged" feedback, intact Undo + delivery debt, and reconciliation.
     */
    @Test
    fun postCommitDeliverLockedReadFailureDetachedRetainsLoggedRunsCallbackAndRequestsReconcile() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val offer = DoseOffer(widgetGeneration(app), checkNotNull(DoseLoopPrefs.notifiedSlots(app)), true)

            val seam = checkNotNull(CoreBiohack.callSeam)
            val enteredCommit = java.util.concurrent.CountDownLatch(1)
            val releaseCommit = java.util.concurrent.CountDownLatch(1)
            val takeCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val doseReadCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val detachedOutcome = CompletableDeferred<DoseReceiverTakeOutcome>()
            val detachedFailures = java.util.concurrent.atomic.AtomicInteger(0)
            val toastsBefore = ShadowToast.shownToastCount()

            try {
                CoreBiohack.callSeam = { op, args ->
                    when (op) {
                        CoreBiohack.TAKE_DUE -> {
                            takeCalls.incrementAndGet()
                            enteredCommit.countDown()
                            check(releaseCommit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            seam(op, args)
                        }
                        "biohack.doseRead" -> {
                            if (JSONObject(args).optString("op") == "getDoseById" && doseReadCalls.incrementAndGet() == 2) {
                                error("transient second doseRead failure inside deliverLocked")
                            }
                            seam(op, args)
                        }
                        else -> seam(op, args)
                    }
                }

                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                val firstOutcome = async(kotlinx.coroutines.Dispatchers.Default) {
                    DoseDueLoop.takeFromReceiver(
                        context = app,
                        offer = offer,
                        deadline = DoseActionDeadline.fromBudgetMs(70L),
                        onDetachedOutcome = { outcome -> detachedOutcome.complete(outcome) },
                        onDetachedFailure = { detachedFailures.incrementAndGet() },
                    )
                }
                assertTrue("commit must arm before budget expires", enteredCommit.await(2, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(DoseReceiverTakeOutcome.CommitInProgress, firstOutcome.await())

                releaseCommit.countDown()
                val completed = kotlinx.coroutines.withTimeout(3_000L) { detachedOutcome.await() }
                assertTrue("detached completion must deliver Finished(Logged), got $completed",
                    completed is DoseReceiverTakeOutcome.Finished && completed.result is DoseTakeResult.Logged)
                assertEquals("detached failure callback must never fire for Logged", 0, detachedFailures.get())
                assertEquals(1, takeCalls.get())
                assertTrue("second doseRead inside deliverLocked must have been exercised", doseReadCalls.get() >= 2)
                assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
                assertEquals("zero failure Toasts", toastsBefore, ShadowToast.shownToastCount())

                val notice = checkNotNull(loggedNotice())
                assertEquals("Dose logged", notice.extras.getCharSequence("android.title")?.toString())

                val issued = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli()))
                assertEquals("delivery debt must stay intact for retry", issued.token.wire, DoseLoopPrefs.delivery(app))
                assertTrue(
                    WorkManager.getInstance(app).getWorkInfosForUniqueWork("noop.doseDue").get().any { it.state in active },
                )
            } finally {
                releaseCommit.countDown()
                CoreBiohack.callSeam = seam
            }

            assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
            assertNull(DoseLoopPrefs.delivery(app))
            val token = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli())?.token)
            assertTrue(DoseDueLoop.undo(app, token) is IntakeUndoResult.Undone)
            assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
        }

    /**
     * R5 (uncertain commit): when TAKE_DUE throws after committing and keyed OPEN_RECEIPTS also fails transiently,
     * the wearer is never told "Nothing was logged"; pendingTake stays intact and resolves strictly by key without replay.
     */
    @Test
    fun uncertainTakeCommitResolvesStrictlyByKeyedReceiptWithoutFalseNegativeOrReplay() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val takeIntent = shadowOf(manager.getNotification("dose-due", 4260)!!.actions.first().actionIntent).savedIntent

            val seam = checkNotNull(CoreBiohack.callSeam)
            var takeCalls = 0
            try {
                CoreBiohack.callSeam = { op, args ->
                    when (op) {
                        CoreBiohack.TAKE_DUE -> {
                            takeCalls++
                            seam(op, args)
                            error("lost JNI reply after SQLite commit")
                        }
                        CoreBiohack.OPEN_RECEIPTS -> error("transient journal read failure during recovery")
                        else -> seam(op, args)
                    }
                }
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(takeIntent))

                val notice = checkNotNull(loggedNotice())
                assertEquals("Check your doses", notice.extras.getCharSequence("android.title")?.toString())
                assertEquals(
                    "Open Goose to check if your dose was logged.",
                    notice.extras.getCharSequence("android.text")?.toString(),
                )
                assertNotNull("pendingTake must remain persisted for keyed resolution", DoseLoopPrefs.pending(app))
                assertTrue(
                    WorkManager.getInstance(app).getWorkInfosForUniqueWork("noop.doseDue").get().any { it.state in active },
                )
            } finally {
                CoreBiohack.callSeam = seam
            }

            // Redelivery after journal recovers resolves by keyed receipt without replaying TAKE_DUE.
            DoseDueNotifier.handle(app, Intent(takeIntent))
            assertEquals("redelivery must never replay TAKE_DUE", 1, takeCalls)
            assertNull(DoseLoopPrefs.pending(app))
            assertEquals(1, BiohackStoreProvider.openOrShut(app).listAllDoses().size)
            val token = checkNotNull(DoseLoopPrefs.issued(app, at.toEpochMilli())?.token)
            assertTrue(DoseDueLoop.undo(app, token) is IntakeUndoResult.Undone)
            assertTrue(BiohackStoreProvider.openOrShut(app).listAllDoses().isEmpty())
        }

    /**
     * R6: when WorkManager.enqueueUniqueWork fails ASYNCHRONOUSLY after ACTION_WAKE fires (the real Operation.result
     * completes with FAILURE on the task thread), a durable Doze fallback alarm MUST be armed, and the next
     * healthy reconciliation cleanly replaces that fallback alarm with the real next wake.
     */
    @Test
    fun wakeHandoffAsyncEnqueueFailureArmsDurableFallbackAlarmAndReconcileReplacesIt() = runBlocking(
        GooseSessionClocks.element(GooseSessionClocks.fixed(Instant.parse("2026-12-08T01:00:00Z"), ZoneId.of("Australia/Perth"))),
    ) {
        val nowMs = Instant.parse("2026-12-08T01:00:00Z").toEpochMilli()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        BiohackStoreProvider.openOrShut(app).upsertSchedule(
            DoseSchedule(
                id = "sched_later_r6",
                compoundId = ClinicalCatalog.MAGNESIUM_GLYCINATE.id,
                startEpochSec = Instant.parse("2026-11-28T11:00:00+08:00").epochSecond,
                steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60)),
            ),
        )
        coreWakes("2026-12-08T09:00:00+08:00" to "2026-12-08T11:00:00+08:00")
        DoseLoopPrefs.setReminders(app, true)

        val healthyDelegate = WorkManagerImpl.getInstance()
        val asyncPool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val failingConfig = Configuration.Builder().setExecutor(asyncPool).setTaskExecutor(asyncPool).build()
        val failingTaskExecutor = WorkManagerTaskExecutor(failingConfig.taskExecutor)
        val closedDb = WorkDatabase.create(app, failingTaskExecutor.serialTaskExecutor, failingConfig.clock, true)
        val failingWm = WorkManagerImpl(
            app,
            failingConfig,
            failingTaskExecutor,
            closedDb,
            emptyList(),
            Processor(app, failingConfig, failingTaskExecutor, closedDb),
            Trackers(app, failingTaskExecutor),
        )
        // Wait for WorkManagerImpl constructor startup (ForceStopRunnable) to finish opening the in-memory DB,
        // then drop WorkSpec via Any reflection (RoomDatabase is absent from the unit-test compile classpath)
        // so enqueueUniqueWork returns an Operation synchronously and EnqueueRunnable fails asynchronously on asyncPool.
        val closedDbAsAny: Any = closedDb
        val startupDrained = java.util.concurrent.CountDownLatch(1)
        failingTaskExecutor.serialTaskExecutor.execute { startupDrained.countDown() }
        assertTrue(startupDrained.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val openHelper = closedDbAsAny.javaClass.getMethod("getOpenHelper").invoke(closedDbAsAny)!!
        val writableDb = Class.forName("androidx.sqlite.db.SupportSQLiteOpenHelper")
            .getMethod("getWritableDatabase")
            .invoke(openHelper)!!
        val execSql = Class.forName("androidx.sqlite.db.SupportSQLiteDatabase")
            .getMethod("execSQL", String::class.java)
        execSql.invoke(writableDb, "PRAGMA foreign_keys = OFF")
        execSql.invoke(writableDb, "DROP TABLE WorkSpec")
        WorkManagerImpl.setDelegate(failingWm)
        try {
            // Simulate Android having consumed the fired wake alarm.
            alarms.scheduledAlarms.toList().forEach { app.getSystemService(AlarmManager::class.java).cancel(it.operation) }
            assertTrue(alarms.scheduledAlarms.isEmpty())

            DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_WAKE))

            val fallback = alarms.scheduledAlarms.single()
            assertTrue("fallback wake must survive Doze", fallback.isAllowWhileIdle)
            assertEquals(nowMs + DoseDueLoop.JOURNAL_IN_USE_RETRY_MS, fallback.triggerAtMs)
            assertEquals(DoseDueNotifier.ACTION_WAKE, shadowOf(fallback.operation).savedIntent.action)
            assertEquals("wake_enqueue_failed_fallback_armed", DoseLoopPrefs.staleReason(app))
        } finally {
            WorkManagerImpl.setDelegate(healthyDelegate)
            asyncPool.shutdownNow()
            asyncPool.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)
            closedDbAsAny.javaClass.getMethod("close").invoke(closedDbAsAny)
        }

        // Once WorkManager recovers and reconcile runs, the fallback alarm is replaced by the real 11:00 wake.
        assertEquals(DoseReconcileOutcome.Succeeded, DoseDueLoop.reconcile(app))
        val realWake = alarms.scheduledAlarms.single()
        assertEquals(Instant.parse("2026-12-08T03:00:00Z").toEpochMilli(), realWake.triggerAtMs)
        assertNull(DoseLoopPrefs.staleReason(app))
    }

    /**
     * R6 (process exit / hung handoff): ACTION_WAKE arms a durable AlarmManager fallback BEFORE awaiting
     * WorkManager enqueue, so even abrupt process death or a wedged enqueue mid-handoff leaves a durable
     * successor armed and finishes within the bounded receiver deadline.
     */
    @Test
    fun wakeHandoffArmsDurableSuccessorBeforeEnqueueCompletesAndBoundsHungEnqueue() = runBlocking(
        GooseSessionClocks.element(GooseSessionClocks.fixed(at)),
    ) {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val healthyDelegate = WorkManagerImpl.getInstance()
        val intercept = java.util.concurrent.atomic.AtomicBoolean(false)
        val enqueueStarted = java.util.concurrent.CountDownLatch(1)
        val releaseEnqueue = java.util.concurrent.CountDownLatch(1)
        val background = java.util.concurrent.Executors.newSingleThreadExecutor()
        val blockingExecutor = java.util.concurrent.Executor { runnable ->
            background.execute {
                if (intercept.get()) {
                    enqueueStarted.countDown()
                    releaseEnqueue.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                runnable.run()
            }
        }
        val hungConfig = Configuration.Builder().setExecutor(blockingExecutor).setTaskExecutor(blockingExecutor).build()
        val hungTaskExecutor = WorkManagerTaskExecutor(hungConfig.taskExecutor)
        val hungDb = WorkDatabase.create(app, hungTaskExecutor.serialTaskExecutor, hungConfig.clock, true)
        val hungWm = WorkManagerImpl(
            app,
            hungConfig,
            hungTaskExecutor,
            hungDb,
            emptyList(),
            Processor(app, hungConfig, hungTaskExecutor, hungDb),
            Trackers(app, hungTaskExecutor),
        )
        WorkManagerImpl.setDelegate(hungWm)
        try {
            // Drain WorkManagerImpl constructor startup (ForceStopRunnable) before enabling enqueue interception.
            val startupDrained = java.util.concurrent.CountDownLatch(1)
            hungTaskExecutor.serialTaskExecutor.execute { startupDrained.countDown() }
            assertTrue(startupDrained.await(2, java.util.concurrent.TimeUnit.SECONDS))

            alarms.scheduledAlarms.toList().forEach { app.getSystemService(AlarmManager::class.java).cancel(it.operation) }
            assertTrue(alarms.scheduledAlarms.isEmpty())

            intercept.set(true)
            val startedNs = System.nanoTime()
            val handleJob = async(kotlinx.coroutines.Dispatchers.Default) {
                DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_WAKE), admissionTimeoutMs = 90L)
            }
            assertTrue("WorkManager enqueue task must start", enqueueStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))

            // Even BEFORE enqueue settles (simulating abrupt process exit mid-handoff), a durable alarm is ALREADY armed!
            val midHandoffAlarm = alarms.scheduledAlarms.single()
            assertTrue(midHandoffAlarm.isAllowWhileIdle)
            assertEquals(at.toEpochMilli() + DoseDueLoop.JOURNAL_IN_USE_RETRY_MS, midHandoffAlarm.triggerAtMs)
            assertEquals(DoseDueNotifier.ACTION_WAKE, shadowOf(midHandoffAlarm.operation).savedIntent.action)

            // Receiver finishes cleanly within bounded deadline without hanging on the wedged enqueue.
            handleJob.await()
            val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            assertTrue("ACTION_WAKE handoff must stay bounded (took ${elapsedMs}ms)", elapsedMs < 1_500L)
            assertEquals(at.toEpochMilli() + DoseDueLoop.JOURNAL_IN_USE_RETRY_MS, alarms.scheduledAlarms.single().triggerAtMs)
        } finally {
            intercept.set(false)
            releaseEnqueue.countDown()
            WorkManagerImpl.setDelegate(healthyDelegate)
            background.shutdownNow()
            background.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)
            val hungDbAsAny: Any = hungDb
            hungDbAsAny.javaClass.getMethod("close").invoke(hungDbAsAny)
        }
    }

    /**
     * R6 (saved Snooze with AlarmManager rejection):
     * (a) If AlarmManager rejects the snooze wake while WorkManager is available, the snooze stays saved
     *     and a durable delayed WorkManager wake fallback is confirmed.
     * (b) If BOTH AlarmManager AND WorkManager fallback fail, the snooze STILL remains saved and an explicit
     *     plain, name-free wearer scheduling warning is surfaced instead of silent success.
     */
    @Test
    fun savedSnoozeWithAlarmRejectionUsesWorkFallbackOrSurfacesExplicitWearerWarning() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(at))) {
            showDose()
            DoseLoopPrefs.setReminders(app, true)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
            val firstNotice = checkNotNull(manager.getNotification("dose-due", 4260))
            val snoozeIntent1 = shadowOf(firstNotice.actions.last().actionIntent).savedIntent
            val offer1 = DoseOffer(widgetGeneration(app), checkNotNull(DoseLoopPrefs.notifiedSlots(app)), true)

            val seam = checkNotNull(CoreBiohack.callSeam)
            val snoozedSlots = linkedMapOf<String, Long>()
            try {
                CoreBiohack.callSeam = { op, args ->
                    when (op) {
                        CoreBiohack.SNOOZE -> {
                            val req = JSONObject(args)
                            val untilSec = req.getLong("tappedAtEpochSec") + 900L
                            snoozedSlots[req.getString("slotKey")] = untilSec
                            """{"isSnoozed":true,"untilEpochSec":$untilSec}"""
                        }
                        CoreBiohack.DUE_GROUPS -> {
                            val response = JSONObject(checkNotNull(seam(op, args)))
                            val slots = response.optJSONArray("slots")
                            if (slots != null) {
                                for (i in 0 until slots.length()) {
                                    val slotObj = slots.getJSONObject(i)
                                    val until = snoozedSlots[slotObj.getString("slotKey")]
                                    if (until != null) slotObj.put("snoozedUntilEpochSec", until)
                                }
                            }
                            response.toString()
                        }
                        else -> seam(op, args)
                    }
                }

                // (a) AlarmManager rejects, WorkManager healthy -> snooze saved + delayed WorkManager fallback armed.
                DoseDueLoop.wakeAlarmSchedulerOverride = { _, _ -> throw SecurityException("alarm limit reached") }
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(snoozeIntent1), tappedAtSec = at.epochSecond)

                assertEquals(1, snoozedSlots.size)
                assertTrue("snooze publication must stay recorded", DoseLoopPrefs.wasSnoozed(app, offer1))
                assertTrue("slot must be snoozed in SQLite", DoseDueLoop.state(app).remindersDue.isEmpty())
                assertNull("current due notice must be cancelled", manager.getNotification("dose-due", 4260))
                assertTrue(
                    "durable delayed WorkManager wake fallback must be active when AlarmManager rejects",
                    WorkManager.getInstance(app).getWorkInfosForUniqueWork(DoseDueLoop.WORK_WAKE_FALLBACK).get().any { it.state in active },
                )
                assertEquals("snooze_alarm_schedule_failed:SecurityException", DoseLoopPrefs.staleReason(app))

                // (b) AlarmManager rejects AND WorkManager fails -> snooze stays saved + explicit wearer warning posted!
                BiohackStoreProvider.openOrShut(app).upsertSchedule(
                    DoseSchedule(
                        id = "second_snooze",
                        compoundId = ClinicalCatalog.MELATONIN_IR.id,
                        startEpochSec = at.epochSecond - 86_400L - 3_600L,
                        steps = listOf(TitrationStep(0, DoseQuantity(3.0, DoseUnit.MG), 24.0, 60)),
                    ),
                )
                DoseDueNotifier.publish(app, DoseDueLoop.state(app))
                val secondNotice = checkNotNull(manager.getNotification("dose-due", 4260))
                val snoozeIntent2 = shadowOf(secondNotice.actions.last().actionIntent).savedIntent
                val offer2 = DoseOffer(widgetGeneration(app), checkNotNull(DoseLoopPrefs.notifiedSlots(app)), true)

                com.noop.stability.WorkManagerAccess.provider = { throw IllegalStateException("WorkManager unavailable") }
                app.getSystemService(NotificationManager::class.java).cancel("dose-logged", 4260)
                DoseDueNotifier.handle(app, Intent(snoozeIntent2), tappedAtSec = at.epochSecond)

                assertEquals(2, snoozedSlots.size)
                assertTrue("second snooze must stay saved in prefs", DoseLoopPrefs.wasSnoozed(app, offer2))
                assertTrue("second slot must stay snoozed in SQLite", DoseDueLoop.state(app).remindersDue.isEmpty())
                assertNull(manager.getNotification("dose-due", 4260))

                val warning = checkNotNull(loggedNotice())
                val warnTitle = warning.extras.getCharSequence("android.title")?.toString()
                val warnText = warning.extras.getCharSequence("android.text")?.toString()
                val warnPublic = warning.publicVersion?.extras?.getCharSequence("android.title")?.toString()
                assertEquals("Reminder snoozed", warnTitle)
                assertEquals(
                    "Snoozed, but the next reminder could not be set. Open Goose to refresh alerts.",
                    warnText,
                )
                assertEquals("Reminder snoozed", warnPublic)
                val allWords = "$warnTitle $warnText $warnPublic"
                assertFalse("warning must never leak compound names", allWords.contains("Melatonin", ignoreCase = true))
                assertFalse("warning must never leak amounts", allWords.contains("3 mg", ignoreCase = true))
            } finally {
                DoseDueLoop.wakeAlarmSchedulerOverride = null
                com.noop.stability.WorkManagerAccess.resetForTest()
                CoreBiohack.callSeam = seam
            }
        }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
