package com.noop.ui.biohack

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CoreBiohackStore
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.domain.GooseSessionClocks
import com.noop.ui.capture.CaptureDeckFooter
import com.noop.ui.capture.LogDosePage
import com.noop.ui.capture.PkStackBundleResolver
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.CaptureDeckController
import com.noop.ui.presenter.CaptureMode
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Both Log controls, with a staged tray and a disposable native journal. */
class StackRouteConfirmationIT {
    @get:Rule val compose = createComposeRule()

    @Test fun doseKeepsTheOriginalUntilReplace() = checkFooter(CaptureMode.Dose, "Keep editing")
    @Test fun foodKeepsTheOriginalUntilReplace() = checkFooter(CaptureMode.Food, "Keep")

    private fun checkFooter(mode: CaptureMode, keep: String) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val root = File(app.cacheDir, "stack-route-${UUID.randomUUID()}")
        check(root.mkdir())
        val prefs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = File(root, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${root.name}-$name".also { prefs.add(it) }, mode)
        }
        val name = "Pre-Sleep Stack"
        val clock = GooseSessionClocks.current()
        val at = clock.nowSec() - 300
        val spec = ClinicalCatalog.MELATONIN_IR
        val other = ClinicalCatalog.L_THEANINE
        val first = StagedIntakeItem.Dose("one", spec, spec.name, spec.defaultDose, Route.ORAL)
        val second = StagedIntakeItem.Dose("two", other, other.name, other.defaultDose)
        val receipts = CopyOnWriteArrayList<UndoableCommitReceipt>()
        val failures = CopyOnWriteArrayList<String>()
        try {
            assertNull(CoreBiohack.callSeam)
            val store = BiohackStoreProvider.openOrShut(context) as CoreBiohackStore
            check(BiohackStoreProvider.handleOf(store)?.dbPath == File(root, BiohackStoreProvider.DEFAULT_DB_NAME).absolutePath)
            PkStackBundleResolver.saveCustomStackFromStagedDoses(name, listOf(first, second), store, at)
            val before = store.listStack()
            val revision = store.currentJournalRevision()
            fun unchanged() {
                assertTrue(receipts.isEmpty() && failures.isEmpty())
                assertTrue(store.listAllDoses().isEmpty())
                assertEquals(before, store.listStack())
                assertEquals(revision, store.currentJournalRevision())
            }
            compose.setContent {
                val scope = rememberCoroutineScope()
                val deck = remember {
                    val form = DoseLoggerController(
                        GooseDoseLoggerMode.STACK_AND_CABINET, PkReconstitutionSheetTab.VIAL_U100,
                        spec, "", spec.defaultDose.unit, Route.ORAL, spec.defaultFormulation, FedState.AUTO,
                        false, "", "", at, false, initialCompoundChosen = false,
                    )
                    form.loaded = form.loaded.copy(initialized = true, stackItems = before)
                    var tray: IntakeStagingState = IntakeStagingState.Empty
                    CaptureDeckController(
                        sessionId = "sheet", selectedDate = com.noop.domain.logicalDay(Instant.ofEpochSecond(at), clock.zone), zone = clock.zone,
                        isSample = false, editingDose = null, writeState = DoseWriteState.Ready,
                        editActions = DoseDeckActions(), doseController = form, answerReminders = {}, onDismiss = {},
                        onCommitted = { receipts += it }, onActivityAction = {}, context = context, scope = scope,
                        onRequestClosed = {}, getStagingState = { tray }, setStagingState = { tray = it },
                        getTakenAtEpochSec = { at }, setTakenAtEpochSec = {}, getTakenIsNow = { false }, setTakenIsNow = {},
                        getActiveMode = { mode }, setActiveMode = {}, getPath = { arrayListOf() }, setPath = {},
                        getOriginalDoseDraft = { null }, setOriginalDoseDraft = {}, getEditSpecResolved = { true }, setEditSpecResolved = {},
                        getPartialCapture = { null }, setPartialCapture = { if (it != null) failures += "partial save" },
                        getSavedWithOption = { null }, setSavedWithOption = { if (it != null) failures += "stack save failed" },
                        getStatusError = { null }, setStatusError = { if (it != null) failures += it },
                        getPendingLeaveAction = { null }, setPendingLeaveAction = {}, doseZonesTimeBlock = { null }, setZoneResolvedInstant = {},
                    ).apply {
                        stageDoseItem(first.copy(route = Route.SUBLINGUAL))
                        stageDoseItem(second)
                        nameRecipe(name)
                    }
                }
                GooseTheme {
                    if (mode == CaptureMode.Dose) LogDosePage(deck) else CaptureDeckFooter(deck)
                }
            }
            fun settleDoseSheet() {
                if (mode != CaptureMode.Dose) return
                // GooseSheetPanel covers both the incoming question and the returning
                // footer for SECOND_TAP_MS. Their semantics are enabled under the cover.
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(350L)
                compose.waitForIdle()
            }
            fun log() {
                compose.onNodeWithText("Log 2 doses", substring = true, ignoreCase = true).assertIsDisplayed().assertIsEnabled().performClick()
                settleDoseSheet()
                compose.onNodeWithText("Replace $name?").assertIsDisplayed()
                compose.onNodeWithText("from Oral to Sublingual", substring = true).assertIsDisplayed()
                unchanged()
            }
            log()
            compose.onNodeWithText(keep).assertIsDisplayed().assertIsEnabled().performClick()
            settleDoseSheet()
            compose.onNodeWithText("Replace $name?").assertDoesNotExist()
            unchanged()
            log()
            compose.onNodeWithText("Replace").assertIsDisplayed().assertIsEnabled().performClick()
            compose.waitUntil(10_000) { receipts.isNotEmpty() || failures.isNotEmpty() }
            compose.waitForIdle()
            assertTrue(failures.toString(), failures.isEmpty())
            val doses = store.listAllDoses()
            assertEquals(2, doses.size)
            assertEquals(receipts.single().insertedDoseIds.toSet(), doses.map { it.id }.toSet())
            assertEquals(Route.SUBLINGUAL, doses.single { it.compoundId == spec.id }.recordedRoute)
            assertEquals(Route.SUBLINGUAL, PkStackBundleResolver.savedRoute(store.listStack().single { it.id == spec.id }))
        } finally {
            BiohackStoreProvider.startOver()
            prefs.forEach { app.deleteSharedPreferences(it) }
            BiohackFileGate.journal.kotlinSide { root.deleteRecursively() }
        }
    }
}
