package com.noop.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.data.CannedDue
import com.noop.data.PresetMode
import com.noop.data.VialBenchLotCardDto
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.GooseDoseLoggerMode
import com.noop.ui.biohack.PkReconstitutionSheetTab
import com.noop.ui.biohack.buildStagedDose
import com.noop.ui.biohack.notSavedWords
import com.noop.ui.biohack.resolveDoseFormValues
import com.noop.ui.capture.PkLastDoseMemory
import com.noop.ui.capture.exactAmountText
import com.noop.ui.presenter.DoseCommitGate
import com.noop.ui.presenter.resolveDoseCommitGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the P0 watchdog fix: user-selected injection site and vial lot flow cleanly from
 * [DoseLoggerController] into [CoreBiohack.SiteDecisionWire] / [CoreBiohack.LotDecisionWire],
 * survive state save/restore, reset on compound change, and stay `.NotRecorded` by default.
 */
class DoseSiteLotWiringTest {

    private fun newController() = DoseLoggerController(
        initialMode = GooseDoseLoggerMode.STACK_AND_CABINET,
        initialSupplyTab = PkReconstitutionSheetTab.VIAL_U100,
        initialSpec = ClinicalCatalog.TIRZEPATIDE_SC,
        initialAmountText = "0.25",
        initialUnit = DoseUnit.MG,
        initialRoute = Route.SUBCUTANEOUS,
        initialFormulation = Formulation.IMMEDIATE_RELEASE,
        initialFedState = FedState.AUTO,
        initialDoseUnknown = false,
        initialNoteText = "",
        initialOverrideText = "",
        initialEpochSec = 1_766_197_800L,
        initialOptionsExpanded = false,
    )

    private fun sampleLot(id: String = "lot_bpc_active", presetId: String = "preset_bpc_1") =
        VialBenchLotCardDto(
            id = id,
            compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
            presetId = presetId,
            label = "Vial 10mg/2mL",
            mode = PresetMode.VIAL_RECONSTITUTION,
            isActiveDraw = true,
            vialMg = 10.0,
            diluentMl = 2.0,
            concentrationMgPerMl = 5.0,
            targetDoseAmount = 0.25,
            targetDoseUnit = null,
            drawMl = 0.05,
            u100UnitsPerDose = 5.0,
            initialAmount = 10.0,
            remainingAmount = 10.0,
            unitLabel = "mg",
            remainingDoses = 40,
            lowThreshold = 1.0,
            isLow = false,
            expiresAtEpochSec = 1_768_000_000L,
            expiresAtUtcMs = 1_768_000_000_000L,
            isExpired = false,
        )

    @Test
    fun defaultsStayNotRecordedUntilUserExplicitlySelectsSiteAndLot() {
        val c = newController()
        assertEquals(CoreBiohack.SiteDecisionWire.NotRecorded, c.siteDecisionWire())
        assertEquals(CoreBiohack.LotDecisionWire.NotRecorded, c.lotDecisionWire())
        val form = resolveDoseFormValues(c)
        val staged = buildStagedDose(c, form)
        assertNull(staged.injectionSite)
        assertNull(staged.injectionSiteSource)
        assertNull(staged.lotId)
        assertNull(staged.presetId)
    }

    @Test
    fun selectedSiteAndLotReachWireStagedDoseAndSurviveStateRestore() {
        val c = newController()
        val lot = sampleLot()
        c.selectSite("LEFT_QUAD", "userPicked")
        c.selectLot(lot, "userPicked")

        val siteWire = c.siteDecisionWire()
        assertTrue(siteWire is CoreBiohack.SiteDecisionWire.Confirmed)
        assertEquals("LEFT_QUAD", (siteWire as CoreBiohack.SiteDecisionWire.Confirmed).siteCode)
        assertEquals("userPicked", siteWire.source)

        val lotWire = c.lotDecisionWire()
        assertTrue(lotWire is CoreBiohack.LotDecisionWire.Confirmed)
        assertEquals("lot_bpc_active", (lotWire as CoreBiohack.LotDecisionWire.Confirmed).lotId)
        assertEquals("preset_bpc_1", lotWire.presetId)

        val staged = buildStagedDose(c, resolveDoseFormValues(c))
        assertEquals("LEFT_QUAD", staged.injectionSite)
        assertEquals("userPicked", staged.injectionSiteSource)
        assertEquals("lot_bpc_active", staged.lotId)
        assertEquals("preset_bpc_1", staged.presetId)

        // State save/restore survival (rotation / process death)
        val encoded = DoseLoggerController.encodeState(c)
        val restored = DoseLoggerController.decodeState(encoded, ClinicalCatalog.TIRZEPATIDE_SC, 1_766_197_800L)
        assertEquals(siteWire, restored.siteDecisionWire())
        assertEquals(lotWire, restored.lotDecisionWire())
        assertEquals("Vial 10mg/2mL", restored.selectedLotLabel)
    }

    @Test
    fun switchingCompoundClearsSiteAndLotSelections() {
        val c = newController()
        c.selectSite("ABDOMEN_UL", "acceptedSuggestion")
        c.selectLot(sampleLot(), "userPicked")
        c.applyCompoundSelection(ClinicalCatalog.CAFFEINE, emptyMap())

        assertEquals(CoreBiohack.SiteDecisionWire.NotRecorded, c.siteDecisionWire())
        assertEquals(CoreBiohack.LotDecisionWire.NotRecorded, c.lotDecisionWire())
        assertNull(c.selectedLotLabel)
        assertTrue(c.activeBenchLots.isEmpty())
    }

    /** DOSES-014: a route that takes no injection cannot keep the site or the vial of one. */
    @Test
    fun changingToAnOralRouteDropsTheSiteAndTheVial() {
        val c = newController()
        c.activeBenchLots = listOf(sampleLot())
        c.selectSite("LEFT_QUAD")
        c.selectLot(sampleLot())
        val vial = CannedDue.vial("lot_bpc_active", "Vial 10mg/2mL")
        c.selectRoute(Route.INTRAMUSCULAR)
        c.applyUsableLots(CoreBiohack.UsableLotsResponse(vial, listOf(vial)))
        assertEquals("another injected route keeps both", "LEFT_QUAD", c.selectedSiteCode)
        assertEquals("lot_bpc_active", c.selectedLotId)

        // At once, and without asking: an edited dose never asks, and the core refuses one that keeps its vial.
        c.selectRoute(Route.ORAL)
        assertEquals(Route.ORAL, c.route)
        assertEquals(CoreBiohack.SiteDecisionWire.NotRecorded, c.siteDecisionWire())
        assertEquals(CoreBiohack.LotDecisionWire.NotRecorded, c.lotDecisionWire())

        c.selectRoute(Route.SUBCUTANEOUS)
        c.applyUsableLots(CoreBiohack.UsableLotsResponse(vial, listOf(vial)))
        assertEquals("back on an injected route the one usable vial is offered again", "lot_bpc_active", c.selectedLotId)
        c.chooseNoLot()
        c.selectRoute(Route.ORAL)
        c.selectRoute(Route.SUBCUTANEOUS)
        c.applyUsableLots(CoreBiohack.UsableLotsResponse(vial, listOf(vial)))
        assertNull("no vial stays no vial", c.selectedLotId)
    }

    /** DOSES-069: the one usable vial is picked and named when the sheet opens. "No vial" and the wearer's own pick both stay. */
    @Test
    fun theSheetOffersTheOneUsableVialAndKeepsTheWearersChoice() {
        val a = CannedDue.vial("lot_a", "Vial A")
        val b = CannedDue.vial("lot_b", "Vial B")
        val one = CoreBiohack.UsableLotsResponse(a, listOf(a))
        val two = CoreBiohack.UsableLotsResponse(null, listOf(a, b))
        val c = newController()
        c.applyUsableLots(one)
        assertEquals("Vial A", c.selectedLotLabel)
        assertEquals(CoreBiohack.LotDecisionWire.Confirmed("lot_a", "preset_lot_a", "acceptedSuggestion"), c.lotDecisionWire())
        assertEquals("lot_a", buildStagedDose(c, resolveDoseFormValues(c)).lotId)

        c.applyUsableLots(two)
        assertEquals("with two, none is picked for the wearer", CoreBiohack.LotDecisionWire.NotRecorded, c.lotDecisionWire())

        c.applyUsableLots(one)
        c.chooseNoLot()
        c.applyUsableLots(one)
        assertEquals("no vial stays no vial", CoreBiohack.LotDecisionWire.NotRecorded, c.lotDecisionWire())

        c.selectLot(sampleLot())
        c.applyUsableLots(two)
        assertEquals("the wearer's own pick is not replaced", "lot_bpc_active", c.selectedLotId)
        assertTrue("and the sheet says it cannot give this dose", c.pickedLotUnusable)
    }

    /** DOSES-106: what is filled in is what gets stored, to the last digit. */
    @Test
    fun aRememberedAmountFillsInExactly() {
        val spec = ClinicalCatalog.TIRZEPATIDE_SC
        for (amount in listOf(0.125, 0.004, 0.0625, 2.5, 100.0)) {
            val memory = PkLastDoseMemory(spec.id, DoseQuantity(amount, DoseUnit.MG), Route.SUBCUTANEOUS, Formulation.IMMEDIATE_RELEASE, FedState.AUTO, 1L)
            val c = newController()
            c.applyCompoundSelection(spec, mapOf(spec.id.lowercase() to memory))
            assertEquals(amount, buildStagedDose(c, resolveDoseFormValues(c)).quantity.amount, 0.0)
        }
        assertEquals("0.125", exactAmountText(0.125))
        assertEquals("250", exactAmountText(250.0))
        assertEquals("a conversion's binary noise is not an amount", "0.3", exactAmountText(0.1 + 0.2))
    }

    /** DOSES-010: 2000 on a mass preset must never land on an IU compound as 2000 mg. */
    @Test
    fun aPresetInAnotherKindOfUnitIsRefusedAndAStackItemKeepsIu() {
        val iu = ClinicalCatalog.ALL.first { it.unitFamily == UnitFamily.ACTIVITY }
        val c = newController()
        c.applyCompoundSelection(iu, emptyMap())
        val before = c.amountText
        assertFalse(c.applyPresetDose(iu, DoseQuantity(2000.0, DoseUnit.MG), emptyMap()))
        assertEquals(before, c.amountText)
        assertEquals(DoseUnit.IU, c.unit)

        c.applyStackItem(StackCompound(iu.id, iu.name, 2000.0, 0.0, "Morning", true), iu, emptyMap())
        assertEquals("2000", c.amountText)
        assertEquals(DoseUnit.IU, c.unit)

        // Saved with no amount: the field is empty, never 1 or the library's usual dose.
        c.applyStackItem(StackCompound(iu.id, iu.name, 0.0, 0.0, "Morning", true), iu, emptyMap())
        assertEquals("", c.amountText)
    }

    /** "Was it taken from this vial?" is answered in the draft. The core asks again and again where the yes does not reach it. */
    @Test
    fun theYesToTheVialsQuestionGoesWithTheDraft() {
        val draft = CoreBiohack.DoseDraftWire(
            requestId = "req_1", compoundId = "semaglutide_sc", compoundName = "Semaglutide",
            amount = CoreBiohack.DoseAmountDraftWire.Known(0.25, "mg"), route = Route.SUBCUTANEOUS.name,
            formulation = Formulation.IMMEDIATE_RELEASE.name, lot = CoreBiohack.LotDecisionWire.Confirmed("lot_a"),
        )
        assertFalse(draft.toJson().has("takenFromVial"))
        assertTrue(draft.copy(takenFromVial = true).toJson().getBoolean("takenFromVial"))
    }

    @Test
    fun law3BlocksNonSampleDoseCommitWithoutValidCorePreviewAndDraftHash() {
        val draft = CoreBiohack.DoseDraftWire(
            requestId = "req_1",
            compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
            compoundName = ClinicalCatalog.TIRZEPATIDE_SC.name,
            amount = CoreBiohack.DoseAmountDraftWire.Known(0.25, "mg"),
            route = Route.SUBCUTANEOUS.name,
            formulation = Formulation.IMMEDIATE_RELEASE.name,
        )
        val validPreview = CoreGoose.DoseCommitPreviewResponse(
            draftHash = "sha256:abc123",
            sentence = "Log 0.25 mg Tirzepatide SC",
            spoken = "Log 0.25 mg Tirzepatide SC",
        )
        val blankHashPreview = validPreview.copy(draftHash = "   ")
        val blockedPreview = validPreview.copy(blockers = listOf("expiredLot"), sentence = "Lot expired")

        assertTrue(resolveDoseCommitGate(isSample = false, preview = null, draftWire = draft) is DoseCommitGate.Blocked)
        assertTrue(resolveDoseCommitGate(isSample = false, preview = validPreview, draftWire = null) is DoseCommitGate.Blocked)
        assertTrue(resolveDoseCommitGate(isSample = false, preview = blankHashPreview, draftWire = draft) is DoseCommitGate.Blocked)
        val blocked = resolveDoseCommitGate(isSample = false, preview = blockedPreview, draftWire = draft)
        assertTrue(blocked is DoseCommitGate.Blocked)
        assertEquals("the reason is in words, not the core's sentence", "The vial has expired",
            (resolveDoseCommitGate(isSample = false, preview = blockedPreview, draftWire = draft.copy(lot = CoreBiohack.LotDecisionWire.Confirmed("lot_a"))) as DoseCommitGate.Blocked).reason)

        val fallback = resolveDoseCommitGate(isSample = false, preview = null, draftWire = draft, fallbackError = "JNI unavailable")
        assertEquals("JNI unavailable", (fallback as DoseCommitGate.Blocked).reason)

        assertTrue(resolveDoseCommitGate(isSample = true, preview = null, draftWire = null) is DoseCommitGate.CommitSampleBatch)
        val ok = resolveDoseCommitGate(isSample = false, preview = validPreview, draftWire = draft)
        assertTrue(ok is DoseCommitGate.CommitViaCore)
        assertEquals("sha256:abc123", (ok as DoseCommitGate.CommitViaCore).preview.draftHash)
    }
}
