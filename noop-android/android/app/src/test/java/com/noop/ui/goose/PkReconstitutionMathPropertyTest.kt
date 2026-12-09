package com.noop.ui.goose


import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.trends.ioDispatcher
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.floor
import kotlin.random.Random

/**
 * Property-based arithmetic & inventory symmetry verification for [PkReconstitutionMath]
 * and [IntakeCommitExecutor] (`log -> undo` exact inventory restoration).
 */
class PkReconstitutionMathPropertyTest {

    private object NoOpFoodBackend : IntakeFoodBackend {
        override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
        override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
        override fun deleteEntries(ids: List<String>) = emptyList<CoreFood.Entry>()
        override fun entriesForDay(dayKey: String) = emptyList<CoreFood.Entry>()
    }

    @Test
    fun property500TuplesVerifyExactMgMlU100RoundTripWithin1eMinus6() {
        val rng = Random(20261202)
        val tol = 1e-6

        repeat(500) { idx ->
            val vialMg = 0.5 + rng.nextDouble() * 99.5        // [0.5, 100.0] mg
            val diluentMl = 0.25 + rng.nextDouble() * 9.75    // [0.25, 10.0] mL
            val targetMg = 0.05 + rng.nextDouble() * 24.95    // [0.05, 25.0] mg

            val res = PkReconstitutionMath.computeVialReconstitution(
                vialTotalMg = vialMg,
                diluentMl = diluentMl,
                targetDoseMg = targetMg,
            )

            val expectedConc = vialMg / diluentMl
            val expectedDrawMl = targetMg / expectedConc
            val expectedU100 = expectedDrawMl * 100.0
            val expectedDosesPerVial = vialMg / targetMg
            val expectedWholeDoses = floor(expectedDosesPerVial + 1e-9).toInt().coerceAtLeast(0)

            assertEquals("Tuple #$idx concentration mismatch", expectedConc, res.concentrationMgPerMl, tol)
            assertEquals("Tuple #$idx drawMl mismatch", expectedDrawMl, res.drawMl, tol)
            assertEquals("Tuple #$idx U-100 units mismatch", expectedU100, res.u100SyringeUnits, tol)
            assertEquals("Tuple #$idx dosesPerVial mismatch", expectedDosesPerVial, res.dosesPerVial, tol)
            assertEquals("Tuple #$idx wholeDosesPerVial mismatch", expectedWholeDoses, res.wholeDosesPerVial)

            // Exact mg <-> mL <-> U-100 round-trip:
            val mlFromUnits = res.u100SyringeUnits / PkReconstitutionMath.U100_UNITS_PER_ML
            val mgFromMl = mlFromUnits * res.concentrationMgPerMl
            assertTrue(
                "Tuple #$idx round-trip error |mgFromMl - targetMg| = ${abs(mgFromMl - targetMg)} > $tol",
                abs(mgFromMl - targetMg) <= tol,
            )
            assertTrue(
                "Tuple #$idx ml round-trip error |mlFromUnits - drawMl| = ${abs(mlFromUnits - res.drawMl)} > $tol",
                abs(mlFromUnits - res.drawMl) <= tol,
            )

            // Cross-check mg per 10 U-100 units
            val expectedMgPer10u = res.concentrationMgPerMl * 0.1
            assertEquals("Tuple #$idx mgPerTenU100Units mismatch", expectedMgPer10u, res.mgPerTenU100Units, tol)
        }
    }

    @Test
    fun rejectsAllZeroNegativeAndNonFiniteInputsCleanly() {
        val badValues = listOf(0.0, -0.0, -1e-9, -1.0, -50.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)

        for (bad in badValues) {
            assertThrowsIae("vialTotalMg=$bad") {
                PkReconstitutionMath.computeVialReconstitution(bad, 2.0, 2.5)
            }
            assertThrowsIae("diluentMl=$bad") {
                PkReconstitutionMath.computeVialReconstitution(10.0, bad, 2.5)
            }
            assertThrowsIae("targetDoseMg=$bad") {
                PkReconstitutionMath.computeVialReconstitution(10.0, 2.0, bad)
            }
            assertNull(PkReconstitutionMath.computeVialReconstitutionOrNull(bad, 2.0, 2.5))
            assertNull(PkReconstitutionMath.computeVialReconstitutionOrNull(10.0, bad, 2.5))
            assertNull(PkReconstitutionMath.computeVialReconstitutionOrNull(10.0, 2.0, bad))

            assertThrowsIae("unitStrengthMg=$bad") {
                PkReconstitutionMath.computeUnitPresetTotal(bad, 2.0)
            }
            assertThrowsIae("count=$bad") {
                PkReconstitutionMath.computeUnitPresetTotal(200.0, bad)
            }
            assertNull(PkReconstitutionMath.computeUnitPresetTotalOrNull(bad, 2.0))
            assertNull(PkReconstitutionMath.computeUnitPresetTotalOrNull(200.0, bad))

            assertThrowsIae("toCanonicalMg=$bad") {
                PkReconstitutionMath.toCanonicalMg(bad, DoseUnit.MG)
            }
        }
    }

    @Test
    fun logThenUndoPreservesExactInventorySymmetryAcrossVialMlMassMgAndDiscreteCapsules() = runBlocking {
        val store = InMemoryBiohackStore()
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        // 1. Vial mL inventory: 15 mg / 3.0 mL = 5 mg/mL; target 2.5 mg => 0.50 mL draw
        store.upsertPreset(
            PkPreset(
                id = "p_tirz_15",
                compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
                label = "Tirz 15mg/3mL",
                mode = PkPresetMode.VIAL_RECONSTITUTION,
                vialMg = 15.0,
                diluentMl = 3.0,
                defaultCountOrDose = 2.5,
                unit = DoseUnit.MG,
            ),
        )
        val initialVialInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            unitLabel = "mL",
            remainingAmount = 3.0,
            lowThreshold = 0.5,
            updatedAtEpochSec = 50L,
        )
        // 2. Mass mg inventory: 6,000 mg
        val initialMassInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            unitLabel = "mg",
            remainingAmount = 6_000.0,
            lowThreshold = 1_000.0,
            updatedAtEpochSec = 50L,
        )
        // 3. Discrete count inventory: 30 capsules
        val initialCapInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.MAGNESIUM_GLYCINATE.id,
            unitLabel = "capsules",
            remainingAmount = 30.0,
            lowThreshold = 5.0,
            updatedAtEpochSec = 50L,
        )
        store.upsertInventory(initialVialInv)
        store.upsertInventory(initialMassInv)
        store.upsertInventory(initialCapInv)

        val stagedItems = listOf(
            StagedIntakeItem.Dose(
                key = "dose:tirz",
                compoundSpec = PkCompoundCatalog.TIRZEPATIDE_SC,
                label = "Tirzepatide",
                quantity = DoseQuantity(2.5, DoseUnit.MG),
                route = Route.SUBCUTANEOUS,
                isInjectableOrVial = true,
            ),
            StagedIntakeItem.Dose(
                key = "dose:theanine",
                compoundSpec = PkCompoundCatalog.L_THEANINE,
                label = "L-Theanine",
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                count = 2, // 400 mg
            ),
            StagedIntakeItem.Dose(
                key = "dose:mg",
                compoundSpec = PkCompoundCatalog.MAGNESIUM_GLYCINATE,
                label = "Magnesium",
                quantity = DoseQuantity(200.0, DoseUnit.MG),
            ),
        )

        val receipt = IntakeCommitExecutor.commit(
            items = stagedItems,
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = NoOpFoodBackend,
            zone = ZoneOffset.UTC,
            nowEpochMs = 10_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )

        // Exact post-commit decrements verified
        assertEquals(2.5, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id)!!.remainingAmount, 1e-6)
        assertEquals(5_600.0, store.getInventory(PkCompoundCatalog.L_THEANINE.id)!!.remainingAmount, 1e-6)
        assertEquals(29.0, store.getInventory(PkCompoundCatalog.MAGNESIUM_GLYCINATE.id)!!.remainingAmount, 1e-6)

        // Exact symmetry on undo
        val undoRes = receipt.undo(nowEpochMs = 12_000L)
        assertTrue(undoRes is IntakeUndoResult.Undone)
        assertEquals(initialVialInv, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id))
        assertEquals(initialMassInv, store.getInventory(PkCompoundCatalog.L_THEANINE.id))
        assertEquals(initialCapInv, store.getInventory(PkCompoundCatalog.MAGNESIUM_GLYCINATE.id))
        assertTrue(store.listAllDoses().isEmpty())
    }

    private fun assertThrowsIae(label: String, block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException for $label")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
