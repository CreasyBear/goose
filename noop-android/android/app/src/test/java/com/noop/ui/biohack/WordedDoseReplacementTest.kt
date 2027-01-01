package com.noop.ui.biohack

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseRouteOrigin
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalQuantity
import com.noop.biohack.SaidRefusal
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreDoseRules
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.journal.JournalDoses
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WordedDoseReplacementTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 29)
    private val at = day.atTime(11, 35).toEpochSecond(zone)
    private val dose = DoseEvent(
        "words", "magnesium_glycinate", "Magnesium Bisglycinate", 0.0, at, 6.0,
        doseUnknown = true, journalQuantity = JournalQuantity("2", "scoops"), utcOffsetSeconds = 0, note = "Evening",
    )
    private val store = InMemoryBiohackStore(emitMutationSignal = false)
    private val open = mutableStateOf(true)
    private var writes = 0

    private fun show(source: DoseEvent) {
        store.logDose(source)
        val reads = DoseReads(source, emptyList(), emptyList(), null, null, RecoveryRead.NotLoaded)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                if (open.value) DoseEditForm(
                    source, source.compoundName, null, GooseMark.NoCurve, zone, reads, emptyList(), at + 60, day,
                    close = { open.value = false }, offeredUnits = { listOf(DoseUnit.MG) },
                ) { submitted, fromVial ->
                    writes++
                    submitted.saveTo(store, source, zone, fromVial)
                }
            }
        }
    }

    private fun chooseMilligrams(action: String = "Replace amount, choose a unit") {
        val placed = SemanticsMatcher("placed unit") { it.layoutInfo.isPlaced }
        compose.onNode(hasContentDescription(action) and hasClickAction() and placed).assertIsDisplayed().performClick()
        val mg = hasText("mg") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(mg).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(mg).performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        compose.onNodeWithText("Enter an amount").assertIsNotEnabled()
    }

    @Test fun theEditorStartsBlankAndOnlySaveChangesReplacesTheWords() {
        show(dose)
        compose.onNodeWithContentDescription("2 scoops Magnesium Bisglycinate, oral, Tue 29 Dec, 11:35").assertIsDisplayed()
        chooseMilligrams()
        for (bad in listOf("0", "-1", "1e2", "2..5")) {
            compose.onNode(hasSetTextAction()).performTextReplacement(bad)
            compose.onNodeWithText("Enter an amount").assertIsNotEnabled()
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("125,5")
        compose.onNodeWithContentDescription("125.5 mg Magnesium Bisglycinate, oral, Tue 29 Dec, 11:35").assertIsDisplayed()
        assertEquals(dose, store.listAllDoses().single())
        assertNull(JournalDoses.lastRepeatable(store.listAllDoses(), at))
        compose.onNodeWithText("Save changes").performClick()
        compose.runOnIdle {
            assertFalse(open.value)
            assertEquals(1, writes)
            val expected = dose.copy(doseUnknown = false, journalQuantity = null, doseMg = 125.5, doseAmount = 125.5)
            assertEquals(expected, store.listAllDoses().single())
            assertEquals(expected, JournalDoses.lastRepeatable(store.listAllDoses(), at))
        }
    }

    @Test fun keepingTheOriginalAndDiscardingANewDraftBothPreserveItsDecimalSpelling() {
        val source = dose.copy(journalQuantity = JournalQuantity("2.50", "level scoops"))
        show(source)
        chooseMilligrams()
        compose.onNode(hasSetTextAction()).performTextReplacement("100")
        compose.onNodeWithText("Keep 2.50 level scoops").performClick()
        compose.onNodeWithText("No changes yet").assertIsNotEnabled()
        compose.onNodeWithContentDescription("2.50 level scoops Magnesium Bisglycinate, oral, Tue 29 Dec, 11:35").assertIsDisplayed()
        chooseMilligrams()
        compose.onNode(hasSetTextAction()).performTextReplacement("50")
        val editor = compose.onNodeWithTag("sheet.editDose")
        editor.assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Close without saving?").assertIsDisplayed()
        compose.onNodeWithText("Discard puts back 2.50 level scoops.", substring = true).assertIsDisplayed()
        // GooseSheetPanel covers both answers for SECOND_TAP_MS, even with reduced motion.
        // Let its guard expire and the cover resize before sending the real pointer tap.
        compose.mainClock.advanceTimeBy(350L)
        compose.waitForIdle()
        compose.onNodeWithText("Discard changes").assertIsDisplayed().performClick()
        compose.mainClock.advanceTimeUntil(timeoutMillis = 1_000L) { !open.value }
        editor.assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(open.value)
            assertEquals(0, writes)
            assertEquals(source, store.listAllDoses().single())
        }
    }

    @Test fun genuineUnknownStillUsesTheOrdinaryUnitPicker() {
        val source = dose.copy(journalQuantity = null)
        show(source)
        compose.onNodeWithContentDescription("Magnesium Bisglycinate, amount not recorded, oral, Tue 29 Dec, 11:35").assertIsDisplayed()
        chooseMilligrams("Choose a unit")
        compose.onNode(hasSetTextAction()).performTextReplacement("50")
        compose.onNodeWithText("Save changes").performClick()
        compose.runOnIdle {
            assertEquals(1, writes)
            assertEquals(source.copy(doseUnknown = false, doseAmount = 50.0, doseMg = 50.0), store.listAllDoses().single())
        }
    }

    @Test fun invalidAndStaleReplacementsCannotOverwriteTheSavedRow() {
        val source = dose.withRouteOrigin(DoseRouteOrigin.Unrecognized("legacy"))
        store.logDose(source)
        val original = DoseEdit.of(source, DoseUnit.MG)
        val blank = original.chooseUnit(CoreDoseRules.DoseEntry("2", DoseUnit.MG))
        assertEquals("", blank.entry.amountText)
        assertTrue(runCatching { blank.saveTo(store, source, zone, false) }.exceptionOrNull() is SaidRefusal)
        assertEquals(source, store.getDoseById(source.id))
        val draft = blank.copy(entry = blank.entry.copy(amountText = "100"), note = "New note")
        val restored = draft.keepAmount(original)
        restored.saveTo(store, source, zone, false)
        val changed = source.copy(note = "New note")
        assertEquals(changed, store.getDoseById(source.id))
        assertTrue(runCatching { draft.saveTo(store, source, zone, false) }.exceptionOrNull() is SaidRefusal)
        assertEquals(changed, store.listAllDoses().single())
    }
}
