package com.noop.ui.biohack

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.ProcessWriterAdmission
import com.noop.biohack.DueVial
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.SaidRefusal
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.data.CannedDue
import com.noop.data.DoseUnitCode
import com.noop.data.InjectionSiteCode
import com.noop.domain.SessionClockRule
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.today.DueRows
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class ScheduledDoseTimeTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()
    @get:Rule val clock = SessionClockRule()

    private val zone = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 11, 19)
    private val tap = Instant.parse("2026-11-19T21:40:27.321Z")
    private val writer = ProcessWriterAdmission()
    private val store = InMemoryBiohackStore(emitMutationSignal = false)
    private val first = CannedDue.vial("a", "Vial A", draw = 0.25, units = 5.0)
        .copy(strength = CoreGoose.DrawStrengthDto(5.0, DoseUnitCode.MG))
    private val slot = PkPendingScheduleItem(
        scheduleId = "s", slotKey = "sched:s:$day", compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
        compoundName = ClinicalCatalog.SEMAGLUTIDE_SC.name, doseQuantity = DoseQuantity(0.25, DoseUnit.MG),
        scheduledEpochSec = day.atTime(21, 0).atZone(zone).toEpochSecond(), stepIndex = 0, stepLabel = "First",
        route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE, halfLifeHours = 168.0,
        phase = CoreBiohack.DueSlotPhase.OVERDUE, site = InjectionSiteCode.LEFT_QUAD,
        drawLot = first, usableVials = listOf(DueVial(first)),
    )
    private val due = DueRows.suggestion(slot, null, zone)

    private fun offer(item: PkPendingScheduleItem = slot, today: Boolean = true) =
        ScheduledDoseOffer(item, day, zone, today, writer.isSampleMode, writer.currentGeneration())

    private suspend fun persist(action: ScheduledDoseTap) = action.take(writer) { items, ms, where ->
        assertEquals(action.tap.epochMs, ms)
        assertEquals(zone, where)
        store.takeDue(items.map { it.toConfirmation(ms / 1000, where) }, ms)
    }

    @Test fun dueTimeAndTapAreDistinctAndOpeningLogDoesNotTakeTheDose() {
        clock.pin(tap)
        val shown = offer()
        val actions = mutableListOf<ScheduledDoseTap>()
        val opened = mutableListOf<String>()
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                ScheduledSuggestionsBlock(listOf(due), zone, onLog = { opened.add(it.compoundId) }) {
                    shown.confirm(GooseTimeChoice.Now)?.let(actions::add)
                }
            }
        }
        for (words in listOf("21:00", "Saves at the time you tap Take", "Subcutaneous", "0.25", "Vial A", "Suggested site · Left thigh (not recorded)")) {
            compose.onNodeWithText(words, substring = true).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("Log ${due.compoundName} at another time").performClick()
        assertEquals(listOf(slot.compoundId), opened)
        assertTrue(actions.isEmpty())
        repeat(2) { compose.onNodeWithText("Take now").performClick() }
        val action = actions.single()
        assertEquals(tap.toEpochMilli(), action.tap.epochMs)
        clock.pin(tap.plusSeconds(90))
        runBlocking {
            val receipt = persist(action)
            val saved = store.listAllDoses().single()
            assertEquals(tap.epochSecond, saved.takenAtEpochSec)
            assertEquals(slot.route, saved.route)
            assertEquals(slot.doseQuantity.amount, saved.doseAmount, 0.0)
            assertEquals(first.lotId, saved.lotId)
            assertNull(saved.injectionSite)
            assertEquals(saved.id, receipt.doses.single().doseId)
            assertTrue(store.undoTake(receipt, tap.toEpochMilli() + 91_000))
            assertTrue(store.listAllDoses().isEmpty())
            assertNull(shown.confirm(GooseTimeChoice.Now))
        }
    }

    @Test fun dispatchCrossingFourKeepsThePreviousDayButANewTapCannotUseItsOffer() = runBlocking {
        val before = Instant.parse("2026-11-20T03:59:59.999Z")
        clock.pin(before)
        val action = checkNotNull(offer().confirm(GooseTimeChoice.Now))
        val pending = async(start = CoroutineStart.LAZY) { persist(action) }
        clock.pin(before.plusMillis(1))
        assertNull(offer().confirm(GooseTimeChoice.Now))
        assertEquals(before.toEpochMilli(), action.tap.epochMs)
        assertEquals(slot.slotKey, pending.await().doses.single().slotKey)
        assertEquals(before.epochSecond, store.listAllDoses().single().takenAtEpochSec)
    }

    @Test fun vialDismissalWritesNothingAndPickingUsesTheSecondTap() {
        val second = first.copy(lotId = "b", label = "Vial B", presetId = "preset_b")
        val item = slot.copy(drawLot = null, usableVials = listOf(DueVial(first), DueVial(second)))
        val sug = DueRows.suggestion(item, null, zone)
        val shown = offer(item)
        var open by mutableStateOf(false)
        val saved = mutableListOf<ScheduledDoseTap>()
        clock.pin(tap)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                ScheduledDoseControl(sug, zone) { open = true }
                if (open) ScheduledVialChoice(sug, dismiss = { open = false }) {
                    shown.confirm(GooseTimeChoice.Now, checkNotNull(it.slot))?.let(saved::add)
                    open = false
                }
            }
        }
        assertFalse(sug.takeDetail().contains("Vial A"))
        assertNull(shown.confirm(GooseTimeChoice.Now))
        compose.onNodeWithText(CHOOSE_A_VIAL).performClick()
        compose.onNodeWithText("Vial B").assertIsDisplayed()
        compose.onNode(hasAnyAncestor(isDialog()) and hasText("saves the dose at that moment", substring = true))
            .assertIsDisplayed()
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Vial B").assertDoesNotExist()
        assertTrue(saved.isEmpty())
        compose.onNodeWithText(CHOOSE_A_VIAL).performClick()
        clock.pin(tap.plusSeconds(120))
        compose.onNodeWithText("Vial B").performClick()
        clock.pin(tap.plusSeconds(180))
        runBlocking { persist(saved.single()) }
        val dose = store.listAllDoses().single()
        assertEquals(second.lotId, dose.lotId)
        assertEquals(second.presetId, dose.presetId)
        assertEquals(tap.epochSecond + 120, dose.takenAtEpochSec)
        assertNull(dose.injectionSite)
    }

    @Test fun noVialIsAnExplicitAnswerAndCannotChangeTheShownDose() = runBlocking {
        clock.pin(tap)
        val second = first.copy(lotId = "b", label = "Vial B")
        val item = slot.copy(drawLot = null, usableVials = listOf(DueVial(first), DueVial(second)))
        val shown = offer(item)
        val none = item.drawnFrom(null)
        assertNull(shown.confirm(GooseTimeChoice.Now, none.copy(route = Route.ORAL)))
        assertNull(shown.confirm(GooseTimeChoice.Now, item.drawnFrom(DueVial(second.copy(lotId = "other")))))
        val action = checkNotNull(shown.confirm(GooseTimeChoice.Now, none))
        persist(action)
        assertNull(store.listAllDoses().single().lotId)
        assertNull(store.listAllDoses().single().presetId)
    }

    @Test fun anUpcomingSlotIsNotATakeAndARefusedWriteGetsNoReceipt() = runBlocking {
        clock.pin(tap)
        val later = slot.copy(phase = CoreBiohack.DueSlotPhase.COMING_UP, scheduledEpochSec = tap.epochSecond + 600)
        assertFalse(DueRows.suggestion(later, null, zone).canTakeNow)
        assertNull(offer(later).confirm(GooseTimeChoice.Now))
        val shown = offer()
        val action = checkNotNull(shown.confirm(GooseTimeChoice.Now))
        var attempts = 0
        val outcome = runCatching {
            action.take(writer) { items, ms, where ->
                attempts++
                assertEquals(slot, items.single())
                assertEquals(tap.toEpochMilli(), ms)
                assertEquals(zone, where)
                throw SaidRefusal("Vial closed")
            }
        }
        // Coroutine stack recovery can copy an exception on the way out of writer admission.
        val failure = outcome.exceptionOrNull()
        assertTrue(failure is SaidRefusal)
        assertEquals("Vial closed", failure?.message)
        assertEquals(1, attempts)
        assertNull(outcome.getOrNull())
        assertTrue(store.listAllDoses().isEmpty())
        assertNull(shown.confirm(GooseTimeChoice.Now))
        shown.releaseAfterRefusal()
        val retryTime = tap.plusSeconds(90)
        clock.pin(retryTime)
        val retry = checkNotNull(shown.confirm(GooseTimeChoice.Now))
        assertNull(shown.confirm(GooseTimeChoice.Now))
        clock.pin(retryTime.plusSeconds(30))
        val receipt = persist(retry).doses.single()
        val saved = store.listAllDoses().single()
        assertEquals(retryTime.toEpochMilli(), retry.tap.epochMs)
        assertEquals(retryTime.epochSecond, saved.takenAtEpochSec)
        assertEquals(slot.slotKey, receipt.slotKey)
        assertEquals(saved.id, receipt.doseId)
        assertNull(shown.confirm(GooseTimeChoice.Now))
    }

    @Test fun pastDayStartsEmptyAndOnlyAnExplicitTimeInThatDayCanFillTheShownSlot() {
        clock.pin(tap.plusSeconds(86_400))
        val shown = offer(today = false)
        val logged = mutableListOf<GooseTimeChoice>()
        var open by mutableStateOf(false)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                if (open) PastDoseTime(due, day, zone, dismiss = { open = false }) { logged.add(it) }
                else ScheduledDoseControl(due, zone, pastDay = day) { open = true }
            }
        }
        compose.onNodeWithText("Take now").assertDoesNotExist()
        compose.onNodeWithText("No vial or site recorded", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Choose a time").performClick()
        compose.onNodeWithText("Choose a time").assertIsNotEnabled()
        assertTrue(logged.isEmpty())
        assertNull(shown.confirm(GooseTimeChoice.Empty))
        assertNull(shown.confirm(GooseTimeChoice.Now))
        val rollover = Instant.parse("2026-11-20T04:00:00Z").epochSecond
        assertNull(shown.confirm(GooseTimeChoice.At(rollover)))
        val chosen = GooseTimeChoice.At(rollover - 3600)
        val draft = checkNotNull(shown.confirm(chosen)).pastDraft("fixture", "program")
        assertEquals(CoreBiohack.DoseWhenDraftWire.At(chosen.moment), draft.whenDraft)
        assertEquals(slot.slotKey, draft.slot?.slotKey)
        assertEquals(CoreBiohack.DoseAmountDraftWire.Known(0.25, "MG"), draft.amount)
        assertEquals(slot.route.name, draft.route)
        assertEquals(CoreBiohack.LotDecisionWire.NotRecorded, draft.lot)
        assertEquals(CoreBiohack.SiteDecisionWire.NotRecorded, draft.site)
        assertNull(shown.confirm(chosen))
    }

    @Test fun staleSourceIsRefusedAndSampleCanOnlyUndoItsOwnEntry() = runBlocking {
        clock.pin(tap)
        val live = checkNotNull(offer().confirm(GooseTimeChoice.Now))
        writer.enterSampleMode(day)
        assertTrue(runCatching { persist(live) }.exceptionOrNull() is SaidRefusal)
        val sample = checkNotNull(offer().confirm(GooseTimeChoice.Now))
        val receipt = checkNotNull(sample.sample(writer))
        assertEquals(tap.epochSecond, writer.sampleSession.value.loggedDoses.single().takenAtEpochSec)
        assertNull(sample.sample(writer))
        assertEquals(ProcessWriterAdmission.SampleUndo.Removed, receipt.undo())
        writer.exitSampleMode()
        assertNull(sample.sample(writer))
        assertTrue(runCatching { persist(sample) }.exceptionOrNull() is SaidRefusal)
        assertTrue(runCatching { persist(live) }.exceptionOrNull() is SaidRefusal)
        assertTrue(store.listAllDoses().isEmpty())
    }
}
