package com.noop.ui.presenter

import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohack.DoseWhenDraftWire
import com.noop.core.CoreGoose
import com.noop.data.CannedDue
import com.noop.data.PresetMode
import com.noop.data.VialBenchLotCardDto
import com.noop.ui.biohack.DoseDeckActions
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.GooseDoseLoggerMode
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.PkReconstitutionSheetTab
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.doseAmountProblem
import com.noop.ui.biohack.doseBlockerProblem
import com.noop.ui.biohack.doseNotSaved
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.refusal
import com.noop.ui.biohack.drawWithTray
import com.noop.ui.biohack.targetDose
import com.noop.ui.capture.CaptureSaveFailure
import com.noop.ui.capture.PkStackBundleResolver
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** What the Log dose sheet will save, and when it refuses to, decided in [CaptureDeckController] with no screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class CaptureDeckControllerTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    private lateinit var app: NoopApplication
    private val zone: ZoneId = ZoneOffset.UTC
    private val opened = Instant.parse("2026-12-01T09:00:00Z")

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as NoopApplication
        sessionClock.pin(opened)
    }

    @After fun tearDown() {
        FakeCoreBiohackSeam.uninstall()
        CoreGoose.callSeam = null
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) admission.exitSampleMode()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    /** The sheet's state as `rememberCaptureDeckPresenter` holds it. */
    private inner class Sheet(isSample: Boolean = true, compound: PkCompoundSpec? = null, startsAtNow: Boolean = true) {
        var staging: IntakeStagingState = IntakeStagingState.Empty
        var takenAt = opened.epochSecond
        var isNow = startsAtNow
        var mode = CaptureMode.Dose
        var path = arrayListOf<String>()
        var baseline: String? = null
        var preview: CoreGoose.DoseCommitPreviewResponse? = null
        var draft: CoreBiohack.DoseDraftWire? = null
        var partial: CaptureSaveFailure? = null
        var error: String? = null
        var leave: (() -> Unit)? = null
        var left = 0
        val saved = CompletableDeferred<UndoableCommitReceipt>()
        val dose = DoseLoggerController(
            GooseDoseLoggerMode.STACK_AND_CABINET, PkReconstitutionSheetTab.VIAL_U100, compound ?: ClinicalCatalog.CAFFEINE,
            "", DoseUnit.MG, Route.ORAL, (compound ?: ClinicalCatalog.CAFFEINE).defaultFormulation, FedState.AUTO,
            false, "", "", opened.epochSecond, false, initialCompoundChosen = compound != null,
        ).also { c -> compound?.let { c.applyCompoundSelection(it, emptyMap()) } }
        val deck = CaptureDeckController(
            sessionId = "sheet", selectedDate = LocalDate.of(2026, 12, 1), zone = zone, isSample = isSample, editingDose = null,
            writeState = DoseWriteState.Ready, editActions = DoseDeckActions(), doseController = dose,
            answerReminders = {}, onDismiss = { left++ }, onCommitted = { saved.complete(it) },
            onActivityAction = {}, context = app, scope = CoroutineScope(Dispatchers.Unconfined), onRequestClosed = {},
            getStagingState = { staging }, setStagingState = { staging = it },
            getTakenAtEpochSec = { takenAt }, setTakenAtEpochSec = { takenAt = it },
            getTakenIsNow = { isNow }, setTakenIsNow = { isNow = it },
            getActiveMode = { mode }, setActiveMode = { mode = it },
            getPath = { path }, setPath = { path = it },
            getOriginalDoseDraft = { baseline }, setOriginalDoseDraft = { baseline = it },
            getEditSpecResolved = { true }, setEditSpecResolved = {},
            getPartialCapture = { partial }, setPartialCapture = { partial = it },
            getSavedWithOption = { null }, setSavedWithOption = {},
            getStatusError = { error }, setStatusError = { error = it },
            getPendingLeaveAction = { leave }, setPendingLeaveAction = { leave = it },
            doseZonesTimeBlock = { null }, setZoneResolvedInstant = {},
            getCommitPreview = { preview },
            getPendingDraftWire = { draft },
        )

        fun choose(spec: PkCompoundSpec, amount: String) {
            dose.applyCompoundSelection(spec, emptyMap())
            dose.amountText = amount
        }
    }

    @Test fun bothFootersAskBeforeReplacingJustTheRouteOfASavedStack() {
        val store = InMemoryBiohackStore()
        val name = "Pre-Sleep Stack"
        val spec = ClinicalCatalog.MELATONIN_IR
        val first = StagedIntakeItem.Dose("one", spec, spec.name, spec.defaultDose, Route.ORAL)
        val second = StagedIntakeItem.Dose("two", spec, spec.name, DoseQuantity(0.6, DoseUnit.MG), Route.SUBLINGUAL)
        PkStackBundleResolver.saveCustomStackFromStagedDoses(name, listOf(first, second), store, opened.epochSecond)
        val saved = store.listStack()
        fun sheet(vararg doses: StagedIntakeItem.Dose) = Sheet(isSample = false).also { sheet ->
            sheet.dose.loaded = sheet.dose.loaded.copy(initialized = true, stackItems = saved)
            doses.forEach { sheet.deck.stageDoseItem(it) }
            sheet.deck.nameRecipe(name)
        }
        assertNull(sheet(first, second).deck.stackLoss)
        assertNull(sheet(second, first).deck.stackLoss)
        val changed = sheet(first.copy(route = Route.SUBLINGUAL), second)
        for (mode in listOf(CaptureMode.Dose, CaptureMode.Food, CaptureMode.Activity)) {
            changed.mode = mode
            val question = requireNotNull(changed.deck.stackLoss) { "Missing route warning on $mode" }
            assertEquals("Replace $name?", question.title)
            assertTrue(question.message.contains("Melatonin"))
            assertTrue(question.message.contains("route", ignoreCase = true))
            assertTrue(question.message.contains("Oral") && question.message.contains("Sublingual"))
            assertFalse(question.message.contains("saved amount"))
            assertTrue(question.message.contains("Logged doses stay."))
        }
        // Same multiset of routes and amounts, but each route has moved to the other amount.
        val swapped = sheet(first.copy(route = second.route), second.copy(route = first.route))
        assertNotNull(swapped.deck.stackLoss)
        assertEquals(saved, store.listStack())
        assertFalse(changed.saved.isCompleted)
    }

    private fun enterSample() = runBlocking {
        requireNotNull(NoopApplication.writerAdmissionOrNull(app)).enterSampleMode(LocalDate.of(2026, 12, 1))
    }

    private fun loggedDoses() = requireNotNull(NoopApplication.writerAdmissionOrNull(app)).sampleSession.value.loggedDoses

    /** DOSES-001 */
    @Test fun nothingCanBeSavedOrStagedBeforeACompoundIsChosen() {
        val sheet = Sheet()
        assertFalse(sheet.deck.canCommit)
        sheet.dose.amountText = "100"
        assertFalse("an amount alone is not a dose", sheet.deck.canCommit)
        sheet.deck.stageDoseItem()
        assertTrue(sheet.deck.items.isEmpty())
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        assertTrue(sheet.deck.canCommit)
    }

    /** DOSES-001: the last-logged amount may still be on its way, so the default is not saveable in its place. */
    @Test fun aLiveSheetWaitsForTheRememberedAmount() {
        val sheet = Sheet(isSample = false)
        sheet.dose.compoundChosen = true
        sheet.dose.amountText = "100"
        assertFalse(sheet.deck.validDose)
        sheet.dose.memorySeeded = true
        assertTrue(sheet.deck.validDose)
    }

    /** DOSES-099, DOSES-035: one tap saves the tray and the dose still on the form, at one time. */
    @Test fun theDoseOnTheFormIsSavedWithTheTray() = runBlocking {
        enterSample()
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        sheet.deck.stageDoseItem()
        assertFalse("what is staged leaves the form", sheet.dose.compoundChosen)
        sheet.choose(ClinicalCatalog.L_THEANINE, "200")
        assertTrue(sheet.deck.hasUnstagedDose)
        assertEquals("the button counts both", 2, sheet.deck.itemsToSave.size)

        sheet.deck.commit()
        withTimeout(10_000) { sheet.saved.await() }
        val logged = loggedDoses()
        assertEquals(setOf(ClinicalCatalog.CAFFEINE.id to 100.0, ClinicalCatalog.L_THEANINE.id to 200.0), logged.map { it.compoundId to it.doseAmount }.toSet())
        assertEquals(1, logged.map { it.takenAtEpochSec }.toSet().size)
    }

    /** DOSES-099: a form that cannot be saved holds the whole tap back and says why. Nothing is dropped in silence. */
    @Test fun aBadDoseOnTheFormHoldsTheTrayBackWithAReason() {
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        sheet.deck.stageDoseItem()
        assertTrue(sheet.deck.canCommit)
        sheet.choose(ClinicalCatalog.L_THEANINE, "")
        assertFalse(sheet.deck.canCommit)
        assertEquals("Enter an amount", sheet.deck.doseProblem)
    }

    /** DOSES-035: the same compound twice is two doses. The second used to replace the first in the tray. */
    @Test fun aSecondDoseOfTheSameCompoundDoesNotReplaceTheFirst() {
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        sheet.deck.stageDoseItem()
        sheet.choose(ClinicalCatalog.CAFFEINE, "50")
        sheet.deck.stageDoseItem()
        assertEquals(listOf(100.0, 50.0), sheet.deck.items.map { (it as StagedIntakeItem.Dose).quantity.amount })
        assertEquals(2, sheet.deck.items.map { (it as StagedIntakeItem.Dose).occurrenceId }.toSet().size)
    }

    /** DOSES-035: a dose that was taken out keeps its row, and comes back at its place. */
    @Test fun aDoseTakenOutOfTheStackCanBePutBackAtItsPlace() {
        val sheet = Sheet()
        for ((spec, amount) in listOf(ClinicalCatalog.CAFFEINE to "100", ClinicalCatalog.L_THEANINE to "200", ClinicalCatalog.CREATINE_MONOHYDRATE to "5")) {
            sheet.choose(spec, amount)
            sheet.deck.stageDoseItem()
        }
        fun rows() = sheet.deck.stackRows.map { it.dose.compoundSpec.id to it.isRemoved }
        val (first, second, third) = rows().map { it.first }
        val keys = sheet.deck.items.map { it.key }
        sheet.deck.takeOut(keys[1])
        sheet.deck.takeOut(keys[0])
        assertEquals(listOf(first to true, second to true, third to false), rows())
        assertEquals("only what is left is saved", 1, sheet.deck.itemsToSave.size)
        sheet.deck.putBack(keys[1])
        assertEquals(listOf(first to true, second to false, third to false), rows())
        sheet.deck.putBack(keys[0])
        assertEquals(keys, sheet.deck.items.map { it.key })
    }

    /** What nobody said is asked for by name, in the order of the line above the button, and nothing is saved with a guess. */
    @Test fun whatNobodySaidIsAskedFor() {
        val sheet = Sheet()
        assertEquals("Choose a compound", sheet.deck.asks)
        sheet.deck.chooseCompound(ClinicalCatalog.TIRZEPATIDE_SC)
        assertEquals("the library's amount is no answer", "" to "Enter an amount", sheet.dose.amountText to sheet.deck.asks)
        sheet.dose.amountText = "5"
        assertEquals("Choose a unit", sheet.deck.asks)
        assertFalse(sheet.deck.canCommit)
        sheet.deck.takeAmount(DoseQuantity(5.0, DoseUnit.MG))
        assertEquals("Choose a route", sheet.deck.asks)
        sheet.deck.pickRoute(Route.SUBCUTANEOUS)
        assertNull(sheet.deck.asks)
        assertTrue(sheet.deck.canCommit)
        sheet.deck.log.vials = DoseVials(all = listOf(vial("lot_a"), vial("lot_b")))
        assertEquals("with two that can give it, nobody guesses", "Choose a vial", sheet.deck.asks)
        sheet.deck.pickVial(null)
        assertNull("no vial is an answer", sheet.deck.asks)
    }

    /** "Was it taken from this vial?": the yes stays with its dose in the stack, and goes when another vial is picked. */
    @Test fun theYesToAVialGoesWithItsDose() {
        val sheet = Sheet(isSample = false)
        sheet.deck.chooseCompound(ClinicalCatalog.TIRZEPATIDE_SC)
        sheet.deck.takeAmount(DoseQuantity(5.0, DoseUnit.MG))
        sheet.deck.pickRoute(Route.SUBCUTANEOUS)
        sheet.deck.pickVial(vial("lot_a", refusal = "expiredLot"), taken = true)
        assertTrue(sheet.deck.formTakenFromVial)
        sheet.deck.pickVial(vial("lot_b"))
        assertFalse("the yes was about the other one", sheet.deck.formTakenFromVial)
        sheet.deck.pickVial(vial("lot_a", refusal = "expiredLot"), taken = true)
        sheet.deck.stageDoseItem()
        assertFalse("the next dose starts without it", sheet.deck.formTakenFromVial)
        assertEquals(listOf(true), sheet.deck.savingDrafts(opened.epochSecond)?.map { it.takenFromVial })
    }

    /** A recipe's dose whose compound was deleted, or that nobody knows, keeps its row and holds the save back until it is taken out. */
    @Test fun aRecipesDeletedCompoundStaysInTheStackAndSaysSo() {
        val sheet = Sheet()
        val recipe = CoreBiohack.StackRecipeWire("r", "Evening stack", "sig")
        fun item(index: Int, id: String, name: String?, problem: CoreBiohack.RecipeProblemWire?) =
            CoreBiohack.RecipeDoseWire(index, id, name, 100.0, com.noop.data.DoseUnitCode.MG, "ORAL", "IMMEDIATE_RELEASE", problem = problem)
        val answer = CoreBiohack.RecipeDosesResponse(
            "r", "Evening stack",
            listOf(item(0, "caffeine", "Caffeine", null), item(1, "custom_1", "My blend", CoreBiohack.RecipeProblemWire.compoundGone)),
        )
        val (doses, problems, expired) = com.noop.ui.capture.stagedRecipeDoses(recipe, answer, ClinicalCatalog.ALL, emptySet(), emptyList(), "sheet")
        assertEquals("none is left out", listOf("Caffeine", "My blend"), doses.map { it.compoundSpec.name })
        assertEquals(mapOf(doses[1].key to "It is not in your library any more. Take it out of the stack"), problems)
        assertTrue(expired.isEmpty())

        sheet.deck.stageDoseItem(doses[0])
        assertTrue(sheet.deck.canCommit)
        sheet.deck.stageUnsaveable(doses[1], problems.getValue(doses[1].key))
        assertFalse("nothing is saved while it is there", sheet.deck.canCommit)
        sheet.deck.takeOut(doses[1].key)
        assertTrue(sheet.deck.canCommit)
        sheet.deck.putBack(doses[1].key)
        assertFalse("and it is as it was when it is put back", sheet.deck.canCommit)
    }

    /** The list of every compound, as on the iPhone: the wearer's own, the common ones, then the rest. A deleted one is not in it. */
    @Test fun everyCompoundIsListedTheWearersOwnFirst() {
        val common = ClinicalCatalog.CAFFEINE
        val own = common.copy(id = "custom_1", name = "My blend", category = com.noop.biohack.pk.PkCompoundCategory.CUSTOM)
        val gone = own.copy(id = "custom_2", name = "Old blend")
        val rest = common.copy(id = "wiki_1", name = "Reference", provenance = common.provenance.copy(sourceTier = com.noop.biohack.pk.PkProvenanceTier.DOSEWIKI_CC0))
        val loaded = com.noop.ui.biohack.DoseLoggerLoadedSnapshot(allCompounds = listOf(rest, common, gone, own), deletedCompoundIds = setOf("custom_2"))
        assertEquals(listOf("My blend", "Caffeine", "Reference"), com.noop.ui.biohack.allCompounds(loaded).map { it.name })
    }

    private fun vial(id: String, refusal: String? = null) = DoseVial(
        id = id, presetId = null, name = id, draw = null, strength = null, left = 10.0, unit = DoseUnit.MG, mixed = null, lastDay = null, closed = null,
        dosesLeft = null, countedTo = null, note = null, refusal = refusal, asksIfTaken = refusal != null,
    )

    private fun due(amount: Double, key: String = "dose:sched:t:slot_3") = StagedIntakeItem.Dose(
        key = key, compoundSpec = ClinicalCatalog.TIRZEPATIDE_SC, label = "Tirzepatide", quantity = DoseQuantity(amount, DoseUnit.MG),
        scheduleId = "t", scheduleSlotKey = "sched:t:slot_3",
    )

    /** DOSES-040: one due dose is one row, whether it was chosen on the form first or tapped twice. */
    @Test fun oneDueDoseIsSavedOnce() = runBlocking {
        enterSample()
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.TIRZEPATIDE_SC, "5")
        sheet.dose.noteText = "left side"
        sheet.deck.stageDueDose(due(5.0))
        assertFalse("the dose on the form was the due one", sheet.dose.compoundChosen)
        assertTrue("so its row is no longer offered", sheet.deck.holdsSlot("sched:t:slot_3"))
        sheet.deck.stageDueDose(due(5.0))
        sheet.deck.stageDoseItem(due(5.0, key = "dose:another-key"))
        assertEquals(1, sheet.deck.itemsToSave.size)

        sheet.deck.commit()
        withTimeout(10_000) { sheet.saved.await() }
        val stored = loggedDoses().single()
        assertEquals(listOf(5.0, "sched:t:slot_3", "left side"), listOf(stored.doseAmount, stored.scheduleSlotKey, stored.note))
    }

    /** DOSES-035: a second dose of the same compound can be saved with the first, and the sheet says so with the sum. */
    @Test fun theSameCompoundTwiceIsSaidBeforeItIsSaved() {
        fun lines(sheet: Sheet) = IntakeStagingReducer.sameCompoundLines(sheet.deck.itemsToSave)
        val sheet = Sheet()
        sheet.deck.stageDueDose(due(5.0))
        assertEquals(emptyList<String>(), lines(sheet))
        sheet.choose(ClinicalCatalog.TIRZEPATIDE_SC, "")
        assertEquals("nothing is typed yet", emptyList<String>(), lines(sheet))
        sheet.dose.amountText = "2.5"
        assertEquals(listOf("Tirzepatide twice: 5 mg and 2.5 mg, 7.5 mg together"), lines(sheet))
        sheet.dose.doseUnknown = true
        assertEquals(listOf("Tirzepatide twice: 5 mg and an amount not recorded"), lines(sheet))
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        assertEquals(emptyList<String>(), lines(sheet))
    }

    /** DOSES-015: ten minutes after opening, "Now" is the minute of the tap, for one dose and for a tray. */
    @Test fun nowIsTheMomentOfSaving() = runBlocking {
        enterSample()
        val later = opened.plusSeconds(600)
        val single = Sheet()
        single.choose(ClinicalCatalog.CAFFEINE, "100")
        sessionClock.pin(later)
        single.deck.commit()
        withTimeout(10_000) { single.saved.await() }
        assertEquals(later.epochSecond, loggedDoses().single().takenAtEpochSec)

        sessionClock.pin(opened)
        val tray = Sheet()
        tray.choose(ClinicalCatalog.L_THEANINE, "200")
        tray.deck.stageDoseItem()
        sessionClock.pin(later)
        tray.deck.commit()
        withTimeout(10_000) { tray.saved.await() }
        assertEquals(later.epochSecond, loggedDoses().last().takenAtEpochSec)
    }

    /** DOSES-022: a sheet previewed before 04:00 and saved after it is checked again at the tap, on the new day. */
    @Test fun aNowDosePreviewedBeforeRolloverIsSavedWithAFreshPreview() = runBlocking {
        val sentHashes = mutableListOf<String>()
        FakeCoreBiohackSeam.install()
        CoreBiohack.callSeam = { op, args ->
            if (op == CoreBiohack.COMMIT_DOSE) sentHashes += JSONObject(args).getString("draftHash")
            FakeCoreBiohackSeam.dispatch(op, args)
        }
        // The core hashes the biological day for a "now" draft; the seam answers with the instant it was asked about.
        CoreGoose.callSeam = { op, args ->
            if (op != CoreGoose.DOSE_COMMIT_PREVIEW) null
            else JSONObject().put("draftHash", "at-${JSONObject(args).getLong("nowMs")}").put("sentence", "Log").put("spoken", "Log").toString()
        }
        val sheet = Sheet(isSample = false)
        sheet.choose(ClinicalCatalog.CAFFEINE, "100")
        sheet.draft = CoreBiohack.DoseDraftWire(
            requestId = "req", compoundId = "caffeine", compoundName = "Caffeine",
            amount = CoreBiohack.DoseAmountDraftWire.Known(100.0, "MG"), route = "ORAL", formulation = "IMMEDIATE_RELEASE",
            whenDraft = DoseWhenDraftWire.Now, zoneId = zone.id,
        )
        sheet.preview = CoreGoose.DoseCommitPreviewResponse("at-the-old-day", "Log", "Log")
        val tap = opened.plusSeconds(240)
        sessionClock.pin(tap)
        sheet.deck.commit()
        withTimeout(10_000) { sheet.saved.await() }
        assertNull(sheet.error)
        assertEquals(listOf("at-${tap.toEpochMilli()}"), sentHashes)
    }

    /** DOSES-015: a time the wearer picked is never moved. */
    @Test fun aPickedTimeStands() {
        val sheet = Sheet()
        val picked = opened.epochSecond - 3_600L
        sheet.deck.syncTakenAt(picked)
        sheet.deck.followNow(opened.epochSecond + 600L)
        assertEquals(picked, sheet.takenAt)
        assertEquals(DoseWhenDraftWire.At(picked), doseWhenWire(sheet.isNow, picked, opened.epochSecond))
        assertEquals(DoseWhenDraftWire.At(opened.epochSecond - 30L), doseWhenWire(false, opened.epochSecond - 30L, opened.epochSecond))
        assertEquals(DoseWhenDraftWire.Now, doseWhenWire(true, opened.epochSecond, opened.epochSecond + 600L))
        assertEquals(DoseWhenDraftWire.Now, doseWhenWire(false, opened.epochSecond + 20L, opened.epochSecond))
    }

    /** DOSES-015: a tray whose first try may have been written keeps the time it was written at. */
    @Test fun aRetriedTrayKeepsItsFirstTime() {
        val sheet = Sheet()
        val item = StagedIntakeItem.Dose("dose:a", ClinicalCatalog.CAFFEINE, "Caffeine", DoseQuantity(100.0, DoseUnit.MG))
        sheet.staging = IntakeStagingState.Staging(listOf(item), opened.epochSecond, null, replay = true)
        sheet.deck.followNow(opened.epochSecond + 600L)
        assertEquals(opened.epochSecond, sheet.staging.stagedAtEpochSec)
    }

    /** DOSES-044: a changed time or half-life is part of the draft, and leaving asks before it is lost. */
    @Test fun leavingAsksOnceTheTimeOrHalfLifeChanged() {
        val changes = listOf<(Sheet) -> Unit>(
            { it.deck.syncTakenAt(opened.epochSecond - 3_600L) },
            { it.dose.overrideHalfLifeText = "7" },
            { it.choose(ClinicalCatalog.CAFFEINE, "100") },
        )
        for (change in changes) {
            val sheet = Sheet()
            sheet.baseline = sheet.deck.doseDraftKey()
            change(sheet)
            sheet.deck.requestLeave()
            assertEquals(listOf("discard"), sheet.path.toList())
            assertEquals(0, sheet.left)
        }
        val untouched = Sheet()
        untouched.baseline = untouched.deck.doseDraftKey()
        untouched.deck.followNow(opened.epochSecond + 600L)
        untouched.deck.requestLeave()
        assertEquals("time passing is not an edit", 1, untouched.left)
    }

    /** DOSES-005, DOSES-085: every bad amount has a reason, and a decimal comma is a number. */
    @Test fun aBadAmountIsRefusedWithAReason() {
        assertEquals("Enter an amount", doseAmountProblem(" ", false))
        assertEquals("Enter a number above 0", doseAmountProblem("abc", false))
        assertEquals("Enter a number above 0", doseAmountProblem("0", false))
        assertEquals("Enter a number above 0", doseAmountProblem("-5", false))
        assertNull(doseAmountProblem("1,5", false))
        assertNull(doseAmountProblem("", true))
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.CAFFEINE, "0")
        assertNotNull(sheet.deck.doseProblem)
        assertFalse(sheet.deck.canCommit)
    }

    /** DOSES-030: the tray may not draw more from a vial than it holds, by the core's rule and counted across the tray. */
    @Test fun theTrayCannotDrawMoreThanTheVialHolds() = runBlocking {
        val spec = ClinicalCatalog.TIRZEPATIDE_SC
        val vial = CannedDue.vial("lot_a", "Vial 10 mg")
        val sheet = Sheet()
        fun draw(amount: Double) = StagedIntakeItem.Dose("dose:$amount", spec, spec.name, DoseQuantity(amount, DoseUnit.MG), lotId = "lot_a")

        // What the sheet asks the core about is this dose and what the tray already draws.
        val asked = drawWithTray(DoseQuantity(6.0, DoseUnit.MG), spec.id, listOf(draw(6.0), draw(1.0).copy(lotId = null)))
        assertEquals(DoseQuantity(12.0, DoseUnit.MG), asked)
        assertEquals("a dose from another vial does not count against the picked one", DoseQuantity(6.0, DoseUnit.MG),
            drawWithTray(DoseQuantity(6.0, DoseUnit.MG), spec.id, listOf(draw(6.0)), lotId = "lot_b"))

        sheet.choose(spec, "6")
        sheet.dose.selectLot(lot(spec, remaining = 10.0))
        sheet.dose.applyUsableLots(CoreBiohack.UsableLotsResponse(null, emptyList()))
        assertEquals("Vial 10 mg has too little left", sheet.deck.doseProblem)
        assertFalse(sheet.deck.canCommit)
        sheet.dose.applyUsableLots(CoreBiohack.UsableLotsResponse(vial, listOf(vial)))
        assertNull(sheet.deck.doseProblem)
    }

    /**
     * DOSES-030, SUPPLY-049: a single live dose is held to the same rule on the sheet, and the save itself is the last word: the
     * core refuses a vial that changed since, and the sheet says which vial and why.
     */
    @Test fun aSingleDoseIsNotSavedFromAVialThatCannotGiveIt() = runBlocking {
        val spec = ClinicalCatalog.TIRZEPATIDE_SC
        val vial = CannedDue.vial("lot_a", "Vial 10 mg")
        val saves = mutableListOf<String>()
        var refusal: String? = """{"error":"tirzepatide_sc: Vial 10 mg is not open.","refusal":{"reason":"lotClosed","compoundId":"${spec.id}","compoundName":"${spec.name}","lotId":"lot_a","lotLabel":"Vial 10 mg"}}"""
        FakeCoreBiohackSeam.install()
        CoreBiohack.callSeam = { op, args ->
            if (op == CoreBiohack.COMMIT_DOSE) saves += op
            refusal?.takeIf { op == CoreBiohack.COMMIT_DOSE } ?: FakeCoreBiohackSeam.dispatch(op, args)
        }
        val passes = CoreGoose.DoseCommitPreviewResponse("hash", "Log", "Log")
        CoreGoose.callSeam = { op, _ ->
            if (op == CoreGoose.DOSE_COMMIT_PREVIEW) """{"draftHash":"hash","sentence":"Log","spoken":"Log"}""" else null
        }
        val sheet = Sheet(isSample = false)
        sheet.choose(spec, "5")
        sheet.dose.selectLot(lot(spec, remaining = 10.0))
        sheet.draft = CoreBiohack.DoseDraftWire(
            requestId = "req", compoundId = spec.id, compoundName = spec.name, amount = CoreBiohack.DoseAmountDraftWire.Known(5.0, "MG"),
            route = "SUBCUTANEOUS", formulation = "IMMEDIATE_RELEASE", lot = sheet.dose.lotDecisionWire(), zoneId = zone.id,
        )
        sheet.preview = passes
        sheet.dose.applyUsableLots(CoreBiohack.UsableLotsResponse(null, emptyList()))
        assertEquals("Vial 10 mg has too little left", sheet.deck.doseProblem)
        assertFalse(sheet.deck.canCommit)

        // The sheet was told the vial was fine, and it is not by the time Save is tapped.
        sheet.dose.applyUsableLots(CoreBiohack.UsableLotsResponse(vial, listOf(vial)))
        assertTrue(sheet.deck.canCommit)
        sheet.deck.commit()
        withTimeout(10_000) { while (sheet.error == null) kotlinx.coroutines.delay(5) }
        assertEquals("Not saved. ${spec.name}: Vial 10 mg was closed before this dose. Nothing was logged and no vial changed.", sheet.error)
        assertFalse("nothing was saved", sheet.saved.isCompleted)

        refusal = null
        sheet.deck.commit()
        withTimeout(10_000) { sheet.saved.await() }
        assertEquals(2, saves.size)
    }

    /** DOSES-006: a dose far above the usual is asked about, on the form and in the tray, and saved only on the answer. */
    @Test fun aLargeAmountIsAskedAboutBeforeItIsSaved() = runBlocking {
        enterSample()
        CoreGoose.callSeam = { op, args ->
            val sent = JSONObject(args)
            if (op != com.noop.core.CoreDoseRules.AMOUNT_CHECK) null
            else if (sent.getDouble("amount") < 1_000.0) """{"isLarge":false}"""
            else """{"isLarge":true,"usualAmount":100,"usualUnit":"MG","multiple":20}"""
        }
        val sheet = Sheet()
        sheet.choose(ClinicalCatalog.CAFFEINE, "2000")
        sheet.deck.commit()
        withTimeout(10_000) { while (sheet.dose.largeAmounts.isEmpty()) kotlinx.coroutines.delay(5) }
        assertTrue("nothing is saved while it asks", loggedDoses().isEmpty())
        val asked = sheet.dose.largeAmounts.single()
        assertEquals(DoseQuantity(2_000.0, DoseUnit.MG) to DoseQuantity(100.0, DoseUnit.MG), asked.typed to asked.usual)

        sheet.deck.changeLargeAmounts()
        assertTrue(loggedDoses().isEmpty() && sheet.dose.largeAmounts.isEmpty())
        assertEquals("the amount is still there to change", "2000", sheet.dose.amountText)

        // In the tray it is asked about too, and an ordinary dose beside it is not.
        sheet.deck.stageDoseItem()
        sheet.choose(ClinicalCatalog.L_THEANINE, "200")
        sheet.deck.commit()
        withTimeout(10_000) { while (sheet.dose.largeAmounts.isEmpty()) kotlinx.coroutines.delay(5) }
        assertEquals(listOf(2_000.0), sheet.dose.largeAmounts.map { it.typed.amount })
        assertTrue(loggedDoses().isEmpty())
        sheet.deck.logLargeAmounts()
        withTimeout(10_000) { sheet.saved.await() }
        assertEquals("it is asked about, never refused", setOf(2_000.0, 200.0), loggedDoses().map { it.doseAmount }.toSet())
    }

    /** A vial's dose is what was saved with it. A missing unit is missing, never mg, and a missing dose is never the usual one. */
    @Test fun aVialWithNoUnitForItsDoseHasNoDose() {
        val vial = lot(ClinicalCatalog.TIRZEPATIDE_SC, remaining = 10.0)
        assertNull(vial.copy(targetDoseAmount = 250.0, targetDoseUnit = null).targetDose())
        assertNull(vial.copy(targetDoseAmount = null, targetDoseUnit = null).targetDose())
        assertEquals(DoseQuantity(250.0, DoseUnit.MCG), vial.copy(targetDoseAmount = 250.0, targetDoseUnit = com.noop.data.DoseUnitCode.MCG).targetDose())
    }

    /** DOSES-030: the core's reason reaches the sheet in words, never as `lotTooSmall`. */
    @Test fun theCoresBlockersAreWorded() {
        val sheet = Sheet(isSample = false)
        sheet.choose(ClinicalCatalog.TIRZEPATIDE_SC, "5")
        sheet.preview = CoreGoose.DoseCommitPreviewResponse("", "Cannot log Tirzepatide: lotTooSmall", "", blockers = listOf("lotTooSmall"))
        assertEquals("The vial has too little left", sheet.deck.doseProblem)
        assertFalse(sheet.deck.canCommit)
        sheet.dose.selectLot(lot(ClinicalCatalog.TIRZEPATIDE_SC, remaining = 1.0))
        sheet.preview = sheet.preview?.copy(blockers = listOf("futureTime", "lotNotForRoute"))
        assertEquals("Vial 10 mg is only for injected doses. Choose No vial, or an injected route", sheet.deck.doseProblem)
        assertNull("the time has its own line", doseBlockerProblem(listOf("futureTime"), null, null))
        assertEquals("a unit that is wrong for the compound is not the vial's fault", "That unit does not fit this compound",
            doseBlockerProblem(listOf("unitMismatch"), null, "Vial A", unitFits = false))
    }

    /** Every reason the core has (`DoseRefusal.Reason`) has words of its own, with the names in them and no code. */
    @Test fun everyRefusalHasItsOwnWords() {
        val reasons = listOf(
            "noCompound", "noAmount", "amountNotPositive", "noSite", "noTime", "futureTime", "skippedTime", "repeatedTime", "expiredLot",
            "lotTooSmall", "unitMismatch", "draftHashMismatch", "unknownLot", "lotCompoundMismatch", "invalidSiteForRoute", "lotClosed",
            "lotNotMixedYet", "lotNotForRoute", "alreadySaved", "slotAlreadyLogged",
        )
        val words = reasons.associateWith { GooseFormatter.refusal(it, "Vial A") }
        assertEquals("no two reasons read the same", reasons.size, words.values.toSet().size)
        val unknown = GooseFormatter.refusal("someNewCode", "Vial A")
        for ((reason, text) in words) {
            assertNotEquals("$reason falls through", unknown, text)
            assertFalse("$reason shows its code", text.contains(reason))
        }
        for (reason in listOf("expiredLot", "lotTooSmall", "unitMismatch", "unknownLot", "lotCompoundMismatch", "lotClosed", "lotNotMixedYet", "lotNotForRoute")) {
            assertTrue("$reason names the vial", words.getValue(reason).startsWith("Vial A "))
        }

        // A compound of the wearer's own can arrive with its id for a name.
        val refused = com.noop.core.CoreBiohackException(
            "biohack.takeDue: custom_1: It is already saved.", CoreBiohack.DoseRefusalWire("alreadySaved", "custom_1", "custom_1"),
        )
        assertEquals("Nothing was saved. My blend: This dose is already saved.", doseNotSaved(IllegalStateException(refused), several = true) { "My blend" })
        assertNull("a store that failed is not a refusal", doseNotSaved(com.noop.core.CoreBiohackException("disk full")))
    }

    private fun lot(spec: PkCompoundSpec, remaining: Double) = VialBenchLotCardDto(
        id = "lot_a", compoundId = spec.id, presetId = null, label = "Vial 10 mg", mode = PresetMode.VIAL_RECONSTITUTION,
        isActiveDraw = true, vialMg = 10.0, diluentMl = 2.0, concentrationMgPerMl = 5.0, targetDoseAmount = null,
        targetDoseUnit = null, drawMl = null, u100UnitsPerDose = null, initialAmount = 10.0, remainingAmount = remaining,
        unitLabel = "mg", remainingDoses = null, lowThreshold = 1.0, isLow = false, expiresAtEpochSec = null,
        expiresAtUtcMs = null, isExpired = false,
    )
}
