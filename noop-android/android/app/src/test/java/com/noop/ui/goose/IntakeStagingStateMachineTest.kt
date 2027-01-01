package com.noop.ui.goose


import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class IntakeStagingStateMachineTest {

    @Test
    fun invInt03_explicitStepperScalesDoseAndRemovesAtZeroWithoutDbWrites() {
        val takenAt = LocalDate.of(2026, 12, 1).atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond()
        val theanine = StagedIntakeItem.Dose(
            key = "dose:theanine",
            compoundSpec = ClinicalCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
        )
        var state = IntakeStagingReducer.toggleStage(IntakeStagingState.Empty, theanine, takenAt)
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, +1)
        val scaled = state.stagedItems.single() as StagedIntakeItem.Dose
        assertEquals(2, scaled.count)
        assertEquals(400.0, scaled.totalQuantity.amount, 1e-6)

        // Progressive disclosure edit in memory
        state = IntakeStagingReducer.updateDoseItem(state, theanine.key) {
            it.copy(fedState = FedState.FASTED, note = "Pre-focus")
        }
        val edited = state.stagedItems.single() as StagedIntakeItem.Dose
        assertEquals(FedState.FASTED, edited.fedState)
        assertEquals("Pre-focus", edited.note)

        // Step down 2 -> 1 -> 0 removes chip cleanly to Empty
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, -1)
        assertEquals(1, state.stagedItems.single().count)
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, -1)
        assertEquals(IntakeStagingState.Empty, state)
    }

    @Test
    fun stagedDoseSixSiteLotProgramFieldsRoundTrip() {
        val original = IntakeStagingState.Staging(
            items = listOf(
                StagedIntakeItem.Dose(
                    key = "dose:bpc_157:rt",
                    compoundSpec = ClinicalCatalog.TIRZEPATIDE_SC,
                    label = "BPC-157",
                    quantity = DoseQuantity(0.25, DoseUnit.MG),
                    route = Route.SUBCUTANEOUS,
                    injectionSite = "LEFT_QUAD",
                    injectionSiteSource = "userPicked",
                    lotId = "lot_bpc_1",
                    presetId = "preset_bpc_1",
                    programId = "prog_bpc_1",
                    scheduleStepIndex = 2,
                ),
            ),
            takenAtEpochSec = 1_766_197_800L,
        )
        val encoded = IntakeStagingPersistence.encode(original)
        val decoded = IntakeStagingPersistence.decode(encoded)
        assertTrue(decoded is IntakeStagingState.Staging)
        val item = (decoded as IntakeStagingState.Staging).items.single() as StagedIntakeItem.Dose
        assertEquals("LEFT_QUAD", item.injectionSite)
        assertEquals("userPicked", item.injectionSiteSource)
        assertEquals("lot_bpc_1", item.lotId)
        assertEquals("preset_bpc_1", item.presetId)
        assertEquals("prog_bpc_1", item.programId)
        assertEquals(2, item.scheduleStepIndex)
    }
}
