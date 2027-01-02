package com.noop.ui.biohack

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.ProcessWriterAdmission
import com.noop.biohack.DueVial
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.leftValue
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.data.CannedDue
import com.noop.data.DoseUnitCode
import com.noop.data.PresetMode
import com.noop.data.VialBenchLotCardDto
import com.noop.domain.SessionClockRule
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.journal.JournalPage
import com.noop.ui.today.DueRows
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.drawText
import com.noop.ui.today.vialLine
import java.time.Instant
import java.time.ZoneId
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class VialPrecisionTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()
    @get:Rule val clock = SessionClockRule()

    private val spec = ClinicalCatalog.SEMAGLUTIDE_SC
    private val zone = ZoneId.of("UTC")
    private val tap = Instant.parse("2026-11-19T21:40:27.321Z")
    private val first = CannedDue.vial("a", "Vial A", draw = 0.25, remaining = 4.8751, units = 6.25)
        .copy(strength = CoreGoose.DrawStrengthDto(4.0, DoseUnitCode.MG))
    private val second = first.copy(lotId = "b", presetId = "preset_b", remainingAmount = 4.8759)

    @Test fun aDrawKeepsItsUnitAndNeverMakesUpAnUnknownVolume() {
        assertEquals("25 U", first.copy(u100Units = 25.0).drawText())
        assertEquals("6.25 U", first.drawText())
        assertEquals("0.004 U", first.copy(u100Units = 0.004).drawText())
        assertEquals("8.33333 U rounded", first.copy(u100Units = 25.0 / 3).drawText())
        assertEquals("25 U", GooseFormatter.u100Mark(25.0))
        assertEquals("≈6.3 U", GooseFormatter.u100Mark(6.25))
        assertEquals("<0.1 U", GooseFormatter.u100Mark(0.04))
        assertEquals(GooseFormatter.noValue, GooseFormatter.u100Mark(Double.NaN))
        val unknown = first.copy(u100Units = null, strength = null, unitLabel = "IU")
        assertEquals("0.25 IU", unknown.drawText())
        assertNull(unknown.strengthText())
        assertEquals("No draw", unknown.copy(drawAmount = Double.NaN).drawText())
        assertFalse(TodayDueLayout.draw(DueVial(unknown), emptyList()).hasDraw)
        val chosen = TodayDueLayout.draw(DueVial(second), listOf(DueVial(first), DueVial(second)))
        assertEquals("Vial A (4.8759 mg left)", chosen.vial)
        assertEquals("6.3 units rounded", chosen.value.spoken)
        assertTrue(chosen.detail.contains(chosen.value.text))
        val iu = first.copy(strength = CoreGoose.DrawStrengthDto(4.8751, DoseUnitCode.IU))
        assertEquals("4.8751 IU/mL", iu.strengthText())
        assertEquals(iu.strengthText(), TodayDueLayout.draw(DueVial(iu), emptyList()).strength?.text)
    }

    @Test fun theDisplayedTwinIsTheOnlyVialSentAtTheTapTime() {
        clock.pin(tap)
        val writer = ProcessWriterAdmission()
        val day = tap.atZone(zone).toLocalDate()
        val slot = PkPendingScheduleItem(
            scheduleId = "s", slotKey = "sched:s:$day", compoundId = spec.id, compoundName = spec.name,
            doseQuantity = DoseQuantity(0.25, DoseUnit.MG), scheduledEpochSec = tap.epochSecond - 60,
            stepIndex = 0, stepLabel = "First", route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 168.0, phase = CoreBiohack.DueSlotPhase.OVERDUE, usableVials = listOf(DueVial(first), DueVial(second)),
        )
        val offer = ScheduledDoseOffer(slot, day, zone, true, writer.isSampleMode, writer.currentGeneration())
        val actions = mutableListOf<ScheduledDoseTap>()
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                ScheduledVialChoice(DueRows.suggestion(slot, null, zone), dismiss = {}) {
                    actions += checkNotNull(offer.confirm(GooseTimeChoice.Now, checkNotNull(it.slot)))
                }
            }
        }
        compose.onNode(hasText("Vial A (4.8751 mg left)") and hasText("6.25 U")).assertIsDisplayed()
        assertTrue(actions.isEmpty())
        compose.onNode(hasText("Vial A (4.8759 mg left)") and hasText("6.25 U")).performScrollTo().performClick()
        clock.pin(tap.plusSeconds(60))
        val store = InMemoryBiohackStore(emitMutationSignal = false)
        runBlocking {
            actions.single().take(writer) { items, ms, where ->
                assertEquals(tap.toEpochMilli(), ms)
                assertEquals(second, items.single().drawLot)
                assertEquals("Vial A (4.8759 mg left) · 6.25 U", items.single().vialLine())
                store.takeDue(items.map { it.toConfirmation(ms / 1000, where) }, ms)
            }
        }
        val dose = store.listAllDoses().single()
        assertEquals("b", dose.lotId)
        assertEquals("preset_b", dose.presetId)
        assertEquals(0.25, dose.doseAmount, 0.0)
        assertEquals(DoseUnit.MG, dose.doseUnit)
        assertEquals(tap.epochSecond, dose.takenAtEpochSec)
    }

    @Test fun lowStockAndTheVialsPageKeepPositiveBalancesAndTheRecordedUnit() {
        assertEquals("4.8751 of 10 mg left", GooseFormatter.leftValue(4.8751, 10.0, DoseUnit.MG).spoken)
        assertEquals("4.8759 of 10 mg left", GooseFormatter.leftValue(4.8759, 10.0, DoseUnit.MG).text)
        assertEquals("0 IU", GooseFormatter.vialBalance(0.0, "IU").text)
        assertEquals("under 0.000000000001 mL", GooseFormatter.vialBalance(1e-13, "mL").text)
        assertEquals("0.249 mg", GooseFormatter.amountLeft(0.2496, DoseUnit.MG).text)
        assertEquals("0.051 mg more than is left", GooseFormatter.moreThanLeft(0.3, DoseUnit.MG, 0.2496, DoseUnit.MG))
        var opened: String? = null
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                LowSupplyBlock(listOf(PkInventoryItem(spec.id, "mg", 0.004, 1.0)), listOf(spec)) { opened = it }
            }
        }
        compose.onNodeWithText("0.004 mg left").assertIsDisplayed().performClick()
        assertEquals(spec.id, opened)
    }

    @Test fun theProgramSummaryReadsTheSameBalancesEvenOutsideDoseUnits() {
        val lot = JournalPage.Lot(
            id = "a", compoundId = spec.id, label = "Vial A", unitLabel = "mg", remainingAmount = 4.8751,
            initialAmount = 10.0, strengthPerMl = 4.0, remainingDoses = null, u100UnitsPerDose = 6.25,
            lastDayIso = null, depletionDayIso = null, isLow = false, isEmpty = false, isExpired = false,
        )
        val lines = JournalPage.vialLines(
            JournalPage.JournalSource(
                origin = JournalPage.Origin.Fixture, nowEpochSec = tap.epochSecond, zone = zone, bedtimeEpochSec = null,
                onBoard = emptyList(), overlay = null, due = emptyList(), doses = emptyList(), programs = emptyList(),
                lots = listOf(lot, lot.copy(id = "b", remainingAmount = 4.8759), lot.copy(
                    id = "c", unitLabel = "pieces", remainingAmount = 0.004, strengthPerMl = null, u100UnitsPerDose = null,
                )),
                rollups = emptyList(), schedules = emptyList(), adherence = null,
            ),
        )
        assertEquals(listOf("4.8751 mg left of 10 mg", "4.8759 mg left of 10 mg", "0.004 of 10 pieces left"), lines.map { it.remaining })
        assertTrue(lines[0].spoken.contains("6.3 units rounded"))
        assertNull(lines[2].draw)
    }

    private fun lot(id: String, left: Double, dose: Double) = VialBenchLotCardDto(
        id = id, compoundId = spec.id, presetId = "preset_$id", label = "Vial A", mode = PresetMode.VIAL_RECONSTITUTION,
        isActiveDraw = true, vialMg = 10.0, diluentMl = 2.5, concentrationMgPerMl = 4.0, targetDoseAmount = dose,
        targetDoseUnit = DoseUnitCode.MG, drawMl = dose / 4, u100UnitsPerDose = dose * 25, initialAmount = 10.0,
        remainingAmount = left, unitLabel = "mg", remainingDoses = null, lowThreshold = 1.0, isLow = left < 1,
        expiresAtEpochSec = null, expiresAtUtcMs = null, isExpired = false,
    )

    @Test fun theCalculatorKeepsTheEstimateAndDispatchesTheOriginalQuantityAndLot() {
        val a = lot("a", 4.8751, 0.25)
        val b = lot("b", 4.8759, 0.25)
        val tiny = lot("c", 0.004, 0.0016)
        val applied = mutableListOf<DoseQuantity>()
        val selected = mutableListOf<VialBenchLotCardDto>()
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DoseSupplyPane(
                        listOf(spec), emptyList(), emptyMap(), initialCompoundId = spec.id, showCompoundPicker = false,
                        onSavePreset = {}, onDeletePreset = {}, onSaveInventory = {}, onDeleteInventory = {},
                        initialBenchLots = listOf(a, b, tiny), initialOpenLotIds = listOf(a.id, b.id, tiny.id),
                        initialLotInUseId = a.id, nowEpochSecOverride = tap.epochSecond,
                        onSelectLot = { vial, _ -> selected += vial },
                        onApplyPresetDose = { _, dose, _, _ -> applied += dose },
                    )
                }
            }
        }
        compose.onNodeWithText("4.8751 mg left · Shown").assertIsDisplayed()
        compose.onNodeWithText("4.8759 mg left").performClick()
        compose.onNodeWithText("6.3 units rounded").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("6.3 units rounded on U-100, 0.0625 mL").assertExists()
        compose.onNodeWithContentDescription("4.8759 mg remaining").assertExists()
        assertTrue(selected.isEmpty())
        compose.onNodeWithText("Use this vial").performScrollTo().performClick()
        assertEquals(b, selected.single())
        compose.onNodeWithText("Use 6.3 units rounded").performScrollTo().performClick()
        assertEquals(DoseQuantity(0.25, DoseUnit.MG), applied.single())
        compose.onNodeWithText("0.004 mg left").performScrollTo().performClick()
        compose.onNodeWithText("under 0.1 units").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("under 0.1 units on U-100, 0.0004 mL").assertExists()
        compose.onNodeWithContentDescription("0.004 mg remaining").assertExists()
        compose.onNodeWithText("under 1%").performScrollTo().assertIsDisplayed()
        assertEquals("1.66667 mg/mL rounded", PkReconstitutionMath.computeVialReconstitution(5.0, 3.0, 0.25).formatConcentration())
    }
}
