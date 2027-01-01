package com.noop.ui.presenter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.IntentFilter
import android.os.Handler
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import com.noop.NoopApplication
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohackException
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.StoreFailure
import com.noop.data.GoldenFixtureBoot
import com.noop.domain.GooseSessionClock
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ReadContext
import com.noop.readmodel.CalendarResult
import com.noop.sample.SampleContext
import com.noop.ui.biohack.ProgramLinks
import com.noop.ui.biohack.ProgramPage
import com.noop.ui.biohack.ProgramsPage
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.GooseShellNotice
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.PkSheetRequest
import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.SupplyPage
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.encodeSupplyRoute
import com.noop.ui.designsystem.GooseTheme
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the production calendar and native store in a disposable SampleContext, without launching the app. */
class SampleCalendarIT {
    private val day = LocalDate.of(2026, 12, 22)
    private val zone = ZoneId.of("Australia/Perth")
    private val at = day.atTime(21, 0).atZone(zone).toInstant()
    private val month = YearMonth.from(day)
    private val clock = CoreGooseWire.ZoneRecord.of(zone, at)

    internal fun inJournal(checks: suspend (NoopApplication, BiohackStore) -> Unit) = runBlocking {
        val host = ApplicationProvider.getApplicationContext<Context>()
        val root = File(host.cacheDir, "calendar-${UUID.randomUUID()}")
        val sandbox = SampleContext.of(object : ContextWrapper(host) {
            override fun getNoBackupFilesDir() = root
        })
        val app = object : NoopApplication() {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = sandbox.getDatabasePath(name)
            override fun getAssets() = sandbox.assets
            override fun getNoBackupFilesDir() = sandbox.noBackupFilesDir
            override fun getFilesDir() = sandbox.filesDir
            // The mounted pages listen for zone changes during their lifetime.
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: Handler?, flags: Int) =
                sandbox.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: Handler?) =
                sandbox.registerReceiver(receiver, filter, broadcastPermission, scheduler)
            override fun unregisterReceiver(receiver: BroadcastReceiver) = sandbox.unregisterReceiver(receiver)
            override fun getSharedPreferences(name: String, mode: Int) = sandbox.getSharedPreferences(name, mode)
        }
        val previous = GoldenFixtureBoot.processNameOverride
        val generation = CoreRuntime.BiohackAdmission.generationVerifier
        val barrier = CoreRuntime.BiohackAdmission.startupBarrierOpen
        val restore = CoreRuntime.BiohackAdmission.scopedRestoreVerifier
        val sample = GooseSessionClocks.fixed(at, zone, isSample = true)
        try {
            GoldenFixtureBoot.processNameOverride = host.packageName + SampleContext.PROCESS_SUFFIX
            assertTrue(app.isSampleProcess)
            assertFalse(app.writerAdmission.isSampleMode)
            assertNull(CoreBiohack.callSeam)
            withContext(GooseSessionClocks.element(sample)) {
                val store = BiohackStoreProvider.openOrShut(app)
                check(File(checkNotNull(BiohackStoreProvider.handleOf(store)).dbPath).startsWith(root))
                checks(app, store)
            }
        } finally {
            app.appIoScope.cancel()
            BiohackStoreProvider.startOver()
            CoreRuntime.BiohackAdmission.generationVerifier = generation
            CoreRuntime.BiohackAdmission.startupBarrierOpen = barrier
            CoreRuntime.BiohackAdmission.scopedRestoreVerifier = restore
            GoldenFixtureBoot.processNameOverride = previous
            BiohackFileGate.journal.kotlinSide { root.deleteRecursively() }
        }
    }

    @Test fun fixedSampleReadsItsOwnJournalWithTheSameCalendarAsAnOrdinaryClock() = inJournal { app, store ->
        val host = ApplicationProvider.getApplicationContext<Context>()
        val spec = ClinicalCatalog.CAFFEINE
        store.upsertSchedule(DoseSchedule(
            "evening", spec.id, day.minusDays(1).atTime(22, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 30)),
        ))
        val dose = DoseEvent("extra", ClinicalCatalog.MELATONIN_IR.id, ClinicalCatalog.MELATONIN_IR.name,
            0.3, at.epochSecond - 600, 1.0, route = Route.SUBLINGUAL)
        store.logDose(dose)
        // The gate clock alone cannot let a live process use a sample read.
        GoldenFixtureBoot.processNameOverride = host.packageName
        val refused = runCatching { SupplyReads.calendar(app, zone, month, null) }.exceptionOrNull()
        assertEquals(CoreStoreError.Refused, (refused as? StoreFailure)?.reason)
        GoldenFixtureBoot.processNameOverride = host.packageName + SampleContext.PROCESS_SUFFIX
        val ordinary = withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, zone))) {
            SupplyReads.calendar(app, zone, month, null)
        }
        val only = ordinary.state.details.programs.single { it.id == "evening" }
        assertFalse(only.isProgram)
        assertEquals(spec.name, only.title)
        assertEquals(CalendarResult.comingUp, ordinary.state.details.slots.single { it.day == day }.result)
        assertEquals(dose.id, ordinary.state.extraDoses(day).single().id)
        val fixed = SupplyReads.calendar(app, zone, month, null)
        assertEquals(ordinary.state, fixed.state)
        assertEquals("0.3 mg", fixed.amounts.getValue(dose.id).text)
        val filtered = SupplyReads.calendar(app, zone, month, only)
        assertEquals(only, filtered.state.only)
        assertEquals(ordinary.state.details.slots, filtered.state.details.slots)
        assertTrue(filtered.state.extraDoses(day).isEmpty())
        assertEquals(Route.SUBLINGUAL, store.getDoseById(dose.id)?.recordedRoute)
    }

    private fun seedMissed(store: BiohackStore): LocalDate {
        val saturday = day.minusDays(10)
        // Sample owns this custom compound. A schedule alone leaves Log on the chooser.
        store.upsertCustomCompound(com.noop.biohack.pk.PkCompoundSpec(
            id = "bpc_157", name = "BPC-157", category = com.noop.biohack.pk.PkCompoundCategory.CUSTOM,
            defaultRoute = Route.SUBCUTANEOUS, defaultFormulation = com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE,
            unitFamily = com.noop.biohack.pk.UnitFamily.MASS, defaultDose = DoseQuantity(0.25, DoseUnit.MG),
            model = com.noop.biohack.pk.KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 0.5, bioavailability = 1.0),
            provenance = com.noop.biohack.pk.PkProvenance(sourceTier = com.noop.biohack.pk.PkProvenanceTier.USER_CUSTOM,
                citation = "Synthetic calendar fixture"), qualitativeNotes = "",
        ))
        val schedule = DoseSchedule(
            "night", "bpc_157", saturday.atTime(21, 30).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(250.0, DoseUnit.MCG), 24.0, 30, targetLocalMin = 1290)),
            route = Route.SUBCUTANEOUS, programId = "course", startDayIso = saturday.toString(),
        )
        store.saveProgramDraft("course", listOf(schedule), zone.id)
        return saturday
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun missedCalendarOpensTheScheduledAmountWithoutLoggingIt() = inJournal { app, store ->
        val saturday = seedMissed(store)
        val slot = SupplyReads.calendar(app, zone, month, null).state.details.slots.single { it.day == saturday }
        assertEquals(CalendarResult.missed, slot.result)
        val before = CoreBiohack.journalRevision(CoreBiohack.defaultDbPath(app), clock, at.epochSecond)
        var chosen: LocalDate? = null
        var displayedAmounts = 0
        var typed: String? = null
        var asksAmount = false
        runComposeUiTest(effectContext = GooseSessionClocks.element(GooseSessionClocks.fixed(at, zone, isSample = true))) {
            setContent {
                CompositionLocalProvider(LocalContext provides mountedContext(app)) {
                    GooseTheme {
                        SubstancesScreen(day, initialCompoundId = encodeSupplyRoute(listOf(SupplyPage.Calendar.name)),
                            onBack = {}, onSelectDate = { chosen = it }, onShowUndo = { error("Nothing was confirmed") })
                    }
                }
            }
            val label = "Sat 12 Dec, 1 missed"
            waitUntil(10_000) { onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription(label).performClick()
            val log = "dosesCalendar.logMissed.${slot.slotKey}"
            onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(log))
            onNodeWithTag(log).performClick()
            // Distinguish a missing sheet, an unresolved compound and a blank figure.
            runOnIdle { assertEquals(saturday, chosen) }
            try {
                waitUntil(10_000) { onAllNodesWithContentDescription("Close").fetchSemanticsNodes().isNotEmpty() }
                waitUntil(10_000) { onAllNodesWithTag("log.figure", true).fetchSemanticsNodes().isNotEmpty() }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError(onAllNodes(isRoot(), useUnmergedTree = true).printToString(), timeout)
            }
            val figure = hasContentDescription("250 micrograms") and hasAnyAncestor(hasTestTag("log.figure"))
            // FirstThatFits composes every candidate, but only the placed amount should be visible.
            val candidates = onAllNodes(figure, useUnmergedTree = true)
            displayedAmounts = candidates.fetchSemanticsNodes().indices.count { candidates[it].isDisplayed() }
            typed = onAllNodesWithTag("log.amount", true).fetchSemanticsNodes().singleOrNull()
                ?.config?.get(SemanticsProperties.EditableText)?.text
            asksAmount = onAllNodes(hasText("Enter an amount")).fetchSemanticsNodes().isNotEmpty()
            onNodeWithContentDescription("Close").performClick()
            waitUntil(10_000) { onAllNodesWithContentDescription("Close").fetchSemanticsNodes().isEmpty() }
            onNodeWithTag("log.figure", useUnmergedTree = true).assertDoesNotExist()
        }
        assertTrue(store.listAllDoses().isEmpty())
        assertEquals(before, CoreBiohack.journalRevision(CoreBiohack.defaultDbPath(app), clock, at.epochSecond))
        assertEquals("Expected one visible 250 micrograms, field=$typed, asks for amount=$asksAmount", 1, displayedAmounts)
        assertEquals("250", typed)
        assertFalse(asksAmount)
    }

    @androidx.compose.runtime.Composable
    private fun mountedContext(app: NoopApplication): Context {
        val host = LocalContext.current
        return androidx.compose.runtime.remember(host) {
            object : ContextWrapper(host) {
                override fun getApplicationContext(): Context = app
                override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(name, mode)
            }
        }
    }

    @Test fun missedLogConfirmsTheExactSlotDebitsOnceAndUndoes() = checkMissedLog(visibleUndo = false)

    @Test fun missedLogVisibleUndoRestoresTheExactDoseAndVialOnTheSessionClock() = checkMissedLog(visibleUndo = true)

    private class ReceiptClock(override val zone: ZoneId, @Volatile var instant: Instant) : GooseSessionClock {
        override fun capture(zone: ZoneId) = ReadContext(instant, zone, isSample = true)
        override fun clockIn(zone: ZoneId): Clock = Clock.fixed(instant, zone)
    }

    private fun checkMissedLog(visibleUndo: Boolean) = inJournal { app, store ->
        val session = ReceiptClock(zone, at)
        withContext(GooseSessionClocks.element(session)) {
            exerciseMissedLog(app, store, session, visibleUndo)
        }
    }

    // runOnIdle and Android input delivery are main-looper callbacks outside the Compose
    // effect context. Install the same session there until the action completes, then
    // restore the original thread state on that same looper, even on assertion failure.
    @OptIn(ExperimentalTestApi::class)
    private fun <T> onReceiptClock(clock: ThreadContextElement<T>, exercise: ComposeUiTest.() -> Unit) {
        runComposeUiTest(effectContext = clock) {
            val previous = runOnUiThread { clock.updateThreadContext(clock) }
            try {
                exercise()
            } finally {
                runOnUiThread { clock.restoreThreadContext(clock, previous) }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private suspend fun exerciseMissedLog(app: NoopApplication, store: BiohackStore, session: ReceiptClock, visibleUndo: Boolean) {
        val saturday = seedMissed(store)
        val path = CoreBiohack.defaultDbPath(app)
        val lot = CoreBiohack.saveVial(
            CoreBiohack.VialDraft(compoundId = "bpc_157", amount = 10.0, unit = DoseUnit.MG, diluentMl = 2.0,
                mixedDayIso = saturday.minusDays(1).toString(), useWithinDays = 28, dose = 250.0, doseUnit = DoseUnit.MCG),
            at.epochSecond, clock, path,
        )
        suspend fun remaining() = CoreBiohack.vialBench(path, clock, at.epochSecond, "bpc_157")
            .lots.single { it.id == lot.lotId }.remainingAmount
        val read = SupplyReads.calendar(app, zone, month, CalendarProgram("course", "Course", true))
        val slot = read.state.details.slots.single { it.day == saturday }
        val missed = read.missed.getValue(slot.slotKey)
        val request = PkSheetRequest(compoundId = slot.compoundId, missed = missed)
        val restored = checkNotNull(PkSheetRequest.decode(PkSheetRequest.encode(request)))
        assertEquals(request, restored)
        val receipts = CopyOnWriteArrayList<UndoableCommitReceipt>()
        val taken = saturday.atTime(21, 35).atZone(zone).toEpochSecond()
        assertEquals(10.0, remaining(), 1e-6)
        val router = GooseRouter(initialEpochDay = saturday.toEpochDay())
        val board = GooseNoticeBoard()
        val rollbacks = CopyOnWriteArrayList<Pair<Long, IntakeUndoResult>>()
        val rollbackReadings = CopyOnWriteArrayList<ReadContext>()
        // Commit on the 22nd for the 12th. Tap Undo 1.409 seconds later on the session clock.
        val undoAt = at.plusMillis(1409)
        lateinit var saved: DoseEvent
        onReceiptClock(GooseSessionClocks.element(session)) {
            lateinit var deck: CaptureDeckController
            setContent {
                CompositionLocalProvider(LocalContext provides mountedContext(app)) {
                    GooseTheme {
                        val current = rememberCaptureDeckPresenter(
                            selectedDate = saturday, zone = zone, initialCompoundId = restored.compoundId,
                            missed = restored.missed,
                            onDismiss = {}, onCommitted = { receipt ->
                                if (visibleUndo) {
                                    val rollback = checkNotNull(receipt.boundRollback)
                                    receipt.boundRollback = { now, enforce ->
                                        rollbackReadings += GooseSessionClocks.current().capture()
                                        rollback(now, enforce).also { rollbacks += now to it }
                                    }
                                    router.showUndo(receipt)
                                }
                                receipts += receipt
                            },
                        )
                        SideEffect { deck = current }
                        if (visibleUndo) Box(Modifier.fillMaxSize()) {
                            GooseShellNotice(board, router.activeUndo, hasDock = false) { id ->
                                if (router.activeUndo?.receiptId == id) router.clearUndo()
                            }
                        }
                    }
                }
            }
            waitUntil(10_000) { deck.doseController.selectedLotId == lot.lotId }
            runOnIdle {
                assertTrue(deck.timeUnset)
                assertFalse(deck.canCommit)
                assertEquals(missed.ref, deck.doseController.slot)
                assertEquals("250", deck.doseController.amountText)
                assertEquals(DoseUnit.MCG, deck.doseController.unit)
                val copy = DoseLoggerController.decodeState(DoseLoggerController.encodeState(deck.doseController), missed.spec, taken)
                assertEquals(missed.ref, copy.slot)
                val first = CoreBiohack.DueDoseLotWire(lot.lotId, label = "A", drawAmount = 0.25, remainingAmount = 10.0, unitLabel = "mg")
                copy.applyUsableLots(CoreBiohack.UsableLotsResponse(usableLots = listOf(first, first.copy(lotId = "other"))))
                assertNull(copy.selectedLotId)
                copy.applyUsableLots(CoreBiohack.UsableLotsResponse(first, listOf(first)))
                assertEquals(lot.lotId, copy.selectedLotId)
                copy.applyUsableLots(null)
                assertNull(copy.selectedLotId)
                copy.applyCompoundSelection(missed.spec, emptyMap())
                assertNull(copy.slot)
                deck.syncTakenAt(taken)
                assertFalse(deck.canCommit)
            }
            waitUntil(10_000) {
                deck.pendingDraftWire?.whenDraft == CoreBiohack.DoseWhenDraftWire.At(taken) &&
                    deck.doseController.selectedLotId == lot.lotId && deck.canCommit
            }
            assertTrue(receipts.isEmpty())
            assertTrue(store.listAllDoses().isEmpty())
            runOnIdle {
                assertEquals(missed.ref, deck.pendingDraftWire?.slot)
                val staging = deck.savingDoses().single().dose
                assertEquals(lot.lotId, staging.lotId)
                assertEquals(slot.slotKey, staging.scheduleSlotKey)
                assertEquals("course", staging.programId)
                assertEquals(at, GooseSessionClocks.current().now())
                assertTrue("Commit must use the mounted Sample session", GooseSessionClocks.current() === session)
                deck.commit()
            }
            waitUntil(10_000) { receipts.isNotEmpty() }
            saved = store.listAllDoses().single()
            assertEquals(9.75, runBlocking { remaining() }, 1e-6)
            val receipt = receipts.single()
            assertEquals(at.toEpochMilli(), receipt.commitUtcMs)
            if (visibleUndo) {
                assertEquals(saturday.toString(), receipt.dayKey)
                val undo = onNodeWithContentDescription("Undo, ${receipt.summaryLabel}")
                assertTrue(undo.isDisplayed())
                runOnIdle {
                    session.instant = undoAt
                    assertEquals(undoAt, GooseSessionClocks.current().now())
                }
                undo.performClick()
                waitUntil(10_000) { rollbacks.isNotEmpty() }
                val (now, result) = rollbacks.single()
                assertEquals(ReadContext(undoAt, zone, isSample = true), rollbackReadings.single())
                assertEquals("Undo returned $result", undoAt.toEpochMilli(), now)
                assertTrue("Undo returned $result", result is IntakeUndoResult.Undone)
                runOnIdle { assertNull(router.activeUndo) }
                undo.assertDoesNotExist()
            }
        }
        val receipt = receipts.single()
        assertEquals(saved.id, receipt.insertedDoseIds.single())
        assertEquals(DoseSourceKind.SCHEDULE, saved.sourceKind)
        assertEquals("course", saved.programId)
        assertEquals("night", saved.scheduleId)
        assertEquals(slot.slotKey, saved.externalRefId)
        assertEquals(0, saved.scheduleStepIndex)
        assertEquals(taken, saved.takenAtEpochSec)
        assertEquals(250.0, saved.doseAmount, 0.0)
        assertEquals(DoseUnit.MCG, saved.doseUnit)
        assertEquals(Route.SUBCUTANEOUS, saved.route)
        assertEquals(lot.lotId, saved.lotId)
        if (!visibleUndo) assertTrue(checkNotNull(receipt.boundRollback)(receipt.commitUtcMs + 1, true) is IntakeUndoResult.Undone)
        assertTrue(store.listAllDoses().isEmpty())
        assertEquals(10.0, remaining(), 1e-6)
        assertEquals(missed, SupplyReads.calendar(app, zone, month, null).missed[slot.slotKey])
    }

    private suspend fun refused(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertEquals(CoreStoreError.Refused, (error as? StoreFailure)?.reason)
    }

    @Test fun fixedSampleProgramsAndDetailUseTheStoredScheduleWithoutOpeningItsEditor() = inJournal { app, store ->
        val spec = ClinicalCatalog.CAFFEINE
        val schedule = DoseSchedule(
            "evening", spec.id, day.minusDays(1).atTime(22, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 30)),
        )
        store.upsertSchedule(schedule)
        refused { SupplyReads.programEditor(app, zone, schedule) }
        refused { SupplyReads.deleteProgram(app, zone, schedule.id, isProgram = false) }
        val listed = SupplyReads.programs(app, zone).programs.single()
        assertEquals(schedule.id, listed.id)
        assertFalse(listed.isProgram)
        assertEquals(spec.id, listed.doses.single().compoundId)
        assertEquals(100.0, listed.doses.single().amount, 0.0)
        val detail = SupplyReads.programs(app, zone, listed.id)
        assertEquals(listed, detail.programs.single())
        assertEquals(schedule.id, detail.schedules.single().id)
        assertEquals(at.epochSecond, detail.supply.now)
    }

    @Test fun fixedSampleProgramsKeepCalendarButDisableChanges() = programActions(fixedSample = true)

    @Test fun ordinarySampleProgramsStillOfferChanges() = programActions(fixedSample = false)

    @OptIn(ExperimentalTestApi::class)
    private fun programActions(fixedSample: Boolean) = inJournal { app, store ->
        val schedule = DoseSchedule(
            "evening", ClinicalCatalog.CAFFEINE.id, day.minusDays(1).atTime(22, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 30)),
        )
        store.upsertSchedule(schedule)
        store.upsertSchedule(schedule.copy(id = "paused", active = false))
        val before = store.listSchedules()
        val detail = mutableStateOf<String?>(null)
        var calendar = 0
        var adds = 0
        val links = ProgramLinks(
            back = { detail.value = null }, add = { adds++ }, edit = { _, _ -> error("Unexpected editor") },
            openProgram = { detail.value = it }, openCompound = {}, openCalendar = { calendar++ }, openVials = {}, openRecipes = {},
        )
        val session = GooseSessionClocks.fixed(at, zone, isSample = fixedSample)
        runComposeUiTest(effectContext = GooseSessionClocks.element(session)) {
            setContent {
                val host = LocalContext.current
                val context = androidx.compose.runtime.remember(host) {
                    object : ContextWrapper(host) { override fun getApplicationContext(): Context = app }
                }
                CompositionLocalProvider(LocalContext provides context) {
                    GooseTheme {
                        val id = detail.value
                        if (id == null) ProgramsPage(links) else ProgramPage(id, links)
                    }
                }
            }
            fun awaitTag(tag: String) = waitUntil(10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            for (id in listOf("evening", "paused")) {
                awaitTag("programs.program.evening")
                val add = onNodeWithText("Add program")
                if (fixedSample) add.assertIsNotEnabled() else add.assertIsEnabled().performClick()
                val row = "programs.program.$id"
                onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(row))
                onNodeWithTag(row).assertIsEnabled().performClick()
                awaitTag("program.dose")
                for (tag in listOf("program.edit", "program.pause", "program.end", "program.delete")) {
                    onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
                    val button = onNodeWithTag(tag)
                    if (fixedSample) button.assertIsNotEnabled() else button.assertIsEnabled()
                }
                onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("program.calendar"))
                onNodeWithTag("program.calendar").assertIsEnabled().performClick()
                runOnIdle { links.back() }
            }
            runOnIdle {
                assertEquals(2, calendar)
                assertEquals(if (fixedSample) 0 else 2, adds)
            }
        }
        assertEquals(before, store.listSchedules())
    }

    @Test fun fixedSampleVialsAndCompoundsReadTheSameLotAndKeepItsQuantity() = inJournal { app, _ ->
        val draft = CoreBiohack.VialDraft(compoundId = "semaglutide_sc", amount = 10.0, unit = DoseUnit.MG,
            diluentMl = 2.0, dose = 250.0, doseUnit = DoseUnit.MCG, useWithinDays = 30)
        val saved = CoreBiohack.saveVial(draft, at.epochSecond, clock, CoreBiohack.defaultDbPath(app))
        refused { SupplyReads.deleteVial(app, zone, saved.lotId) }
        val vials = SupplyReads.vials(app, zone)
        assertEquals(at.epochSecond, vials.now)
        val lot = vials.lots.single()
        assertEquals(saved.lotId, lot.id)
        assertEquals(saved.name, lot.label)
        assertEquals(10.0, lot.remainingAmount, 0.0)
        val compounds = SupplyReads.compounds(app, zone)
        assertEquals(listOf(saved.name), compounds.vials[saved.compoundId])
        assertTrue(compounds.compounds.any { it.id == saved.compoundId })
    }

    @Test fun fixedSampleRecipesKeepTheStoredItemsAndRejectDeletion() = inJournal { app, store ->
        val items = listOf(
            CoreBiohack.StackRecipeItemWire(ClinicalCatalog.CAFFEINE.id, 100.0, "MG", "ORAL", "IMMEDIATE_RELEASE"),
            CoreBiohack.StackRecipeItemWire(ClinicalCatalog.L_THEANINE.id, 200.0, "MG", "ORAL", "IMMEDIATE_RELEASE",
                timingOffsetMinutes = 15),
        )
        // Use the form's writer, which sends even the first item's zero offset.
        withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, zone))) {
            assertEquals(checkNotNull(BiohackStoreProvider.handleOf(store)).dbPath, CoreBiohack.defaultDbPath(app))
            assertTrue(SupplyReads.saveRecipe(app, zone, "pair", "Pair", items))
        }
        assertEquals(ReadContext(at, zone, isSample = true), GooseSessionClocks.current().capture())
        refused { SupplyReads.deleteRecipe(app, zone, "pair") }
        val recipe = SupplyReads.recipes(app, zone).recipes.single()
        assertEquals("pair", recipe.stored.id)
        assertEquals("Pair", recipe.stored.name)
        assertEquals(items, recipe.stored.items)
        assertEquals(items.map { it.compoundId }, recipe.doses.map { it.compoundId })
    }

    @Test fun projectionsRespectTheJournalBarrierAndRejectTheInMemoryStandIn() = inJournal { app, _ ->
        refused { SupplyReads.programs(app, ZoneId.of("UTC")) }
        refused { SupplyReads.vials(app, zone, at.epochSecond + 1) }
        app.writerAdmission.closeStartupBarrier()
        try {
            val error = runCatching { SupplyReads.calendar(app, zone, month, null) }.exceptionOrNull()
            assertTrue((error as? CoreBiohackException)?.notAdmitted == true)
        } finally {
            app.writerAdmission.openStartupBarrier()
        }
        assertTrue(SupplyReads.calendar(app, zone, month, null).state.details.slots.isEmpty())
        app.writerAdmission.enterSampleMode(day)
        try {
            refused { SupplyReads.programs(app, zone) }
            refused { SupplyReads.vials(app, zone) }
            refused { SupplyReads.compounds(app, zone) }
            refused { SupplyReads.recipes(app, zone) }
            refused { SupplyReads.calendar(app, zone, month, null) }
        } finally {
            app.writerAdmission.exitSampleMode()
        }
    }
}
