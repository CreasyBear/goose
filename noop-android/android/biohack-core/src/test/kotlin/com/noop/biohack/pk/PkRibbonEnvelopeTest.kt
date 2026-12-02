package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the `[t½_low, t½_high]` population range ribbon envelope, `USER_OVERRIDE` collapse
 * gate, clearance window ordering, bimodal & multi-dose non-crossing invariants, Holford ethanol
 * fast/slow ADH clearance ribbon, and non-kinetic/tissue compound isolation.
 */
class PkRibbonEnvelopeTest {

    private val baseEpoch: Long = 1_760_000_000L

    @Test
    fun singleAndMultiDoseBatemanEnvelopeIsStrictlyNonCrossingAcrossAllCatalogFirstOrderCompounds() {
        val firstOrderCompounds = PkCompoundCatalog.ALL.filter {
            it.model is KineticModel.Bateman1Comp || it.model is KineticModel.BimodalRelease
        }
        assertTrue("Expected at least 12 kinetic catalog compounds", firstOrderCompounds.size >= 12)

        for (spec in firstOrderCompounds) {
            val tHalf = spec.halfLifeHours!!
            val doses = listOf(
                PkDoseInput("d1", spec.id, spec.defaultDose, baseEpoch, route = spec.defaultRoute, fedState = FedState.FASTED),
                PkDoseInput(
                    "d2",
                    spec.id,
                    spec.defaultDose,
                    baseEpoch + (tHalf * 0.5 * 3600.0).toLong().coerceAtLeast(1_800L),
                    route = spec.defaultRoute,
                    fedState = FedState.FED,
                ),
            )
            val spanSec = (tHalf * 4.0 * 3600.0).toLong().coerceIn(6L * 3600L, 14L * 86_400L)
            val stepSec = (spanSec / 96L).coerceAtLeast(300L)

            val result = PkEngine.evaluateCurve(
                compound = spec,
                doses = doses,
                startEpochSec = baseEpoch - stepSec,
                endEpochSec = baseEpoch + spanSec,
                stepSec = stepSec,
            ) as PkCurveResult.SystemicMassCurve

            assertFalse("${spec.id} population curve should not collapse ribbon", result.isRibbonCollapsed)
            assertEquals(spec.provenance.halfLifeRangeHours, result.halfLifeRangeHoursUsed)
            assertTrue("${spec.id} expected sample points", result.points.isNotEmpty())

            var sawPositiveSpread = false
            for (pt in result.points) {
                assertNotNull("${spec.id} low bound must be populated", pt.centralLowCanonical)
                assertNotNull("${spec.id} high bound must be populated", pt.centralHighCanonical)
                val low = pt.centralLowCanonical!!
                val high = pt.centralHighCanonical!!
                assertTrue("${spec.id} low ($low) >= 0", low >= 0.0)
                assertTrue(
                    "${spec.id} non-crossing failed at ${pt.epochSec}: low=$low nom=${pt.centralCanonical} high=$high",
                    low <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= high + 1e-12,
                )
                if (high - low > 1e-6) sawPositiveSpread = true
            }
            assertTrue("${spec.id} should show non-zero ribbon spread across [t½_low, t½_high]", sawPositiveSpread)
        }
    }

    @Test
    fun earlyAbsorptionRiseAndBimodalReleaseNeverCrossEnvelopeBounds() {
        // Fine 2-minute grid across caffeine early absorption rise (0..2h) where faster ka for t½_low
        // rises slightly faster before Tmax: minOf/maxOf must still guarantee low <= nom <= high.
        val cafDose = listOf(
            PkDoseInput("c1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED),
        )
        val cafCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = cafDose,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 120L,
        ) as PkCurveResult.SystemicMassCurve

        assertFalse(cafCurve.isRibbonCollapsed)
        assertEquals(2.5..10.0, cafCurve.halfLifeRangeHoursUsed)
        for (pt in cafCurve.points) {
            val low = pt.centralLowCanonical!!
            val high = pt.centralHighCanonical!!
            assertTrue("Caffeine low <= nom at t=${pt.epochSec}", low <= pt.centralCanonical + 1e-12)
            assertTrue("Caffeine nom <= high at t=${pt.epochSec}", pt.centralCanonical <= high + 1e-12)
        }

        // At +10h post-200 mg caffeine, t½=2.5h is much lower than t½=10.0h
        val at10h = cafCurve.points.first { it.epochSec == baseEpoch + 10L * 3600L }
        assertTrue("Expected wide spread at +10h: low=${at10h.centralLowCanonical}, high=${at10h.centralHighCanonical}",
            at10h.centralHighCanonical!! - at10h.centralLowCanonical!! > 60.0)

        // Bimodal extended-release melatonin over 10h at 5-min spacing
        val melErDoses = listOf(
            PkDoseInput("m1", "melatonin_er", DoseQuantity(2.0, DoseUnit.MG), baseEpoch),
            PkDoseInput("m2", "melatonin_er", DoseQuantity(2.0, DoseUnit.MG), baseEpoch + 3L * 3600L),
        )
        val melErCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.MELATONIN_ER,
            doses = melErDoses,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 10L * 3600L,
            stepSec = 300L,
        ) as PkCurveResult.SystemicMassCurve

        assertFalse(melErCurve.isRibbonCollapsed)
        assertEquals(0.65..1.0, melErCurve.halfLifeRangeHoursUsed)
        for (pt in melErCurve.points) {
            val low = pt.centralLowCanonical!!
            val high = pt.centralHighCanonical!!
            assertTrue("Bimodal non-crossing failed at t=${pt.epochSec}", low <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= high + 1e-12)
        }
    }

    @Test
    fun userOverrideFromCompoundOrDoseExactCollapsesRibbonToSingleLine() {
        val dose = PkDoseInput("c1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED)

        // Case 1: Compound-level USER_OVERRIDE (e.g. from PkCompoundOverride / withUserOverrideHalfLife)
        val overriddenSpec = PkCompoundCatalog.CAFFEINE.withUserOverrideHalfLife(7.5)
        val compoundOverrideCurve = PkEngine.evaluateCurve(
            compound = overriddenSpec,
            doses = listOf(dose),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 900L,
        ) as PkCurveResult.SystemicMassCurve

        assertTrue("Compound USER_OVERRIDE must collapse ribbon", compoundOverrideCurve.isRibbonCollapsed)
        assertEquals(PkProvenanceTier.USER_OVERRIDE, compoundOverrideCurve.provenanceTier)
        assertNull("halfLifeRangeHoursUsed must be null when collapsed", compoundOverrideCurve.halfLifeRangeHoursUsed)
        assertEquals(compoundOverrideCurve.clearBelowThresholdEpochSec, compoundOverrideCurve.clearBelowLowEpochSec)
        assertEquals(compoundOverrideCurve.clearBelowThresholdEpochSec, compoundOverrideCurve.clearBelowHighEpochSec)
        for (pt in compoundOverrideCurve.points) {
            assertEquals("Collapsed low == nom", pt.centralCanonical, pt.centralLowCanonical!!, 1e-12)
            assertEquals("Collapsed high == nom", pt.centralCanonical, pt.centralHighCanonical!!, 1e-12)
        }

        // Case 2: Dose-level overrideHalfLifeHours != null
        val doseWithOverride = dose.copy(overrideHalfLifeHours = 4.0)
        val doseOverrideCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = listOf(doseWithOverride),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 900L,
        ) as PkCurveResult.SystemicMassCurve

        assertTrue("Dose overrideHalfLifeHours must collapse ribbon", doseOverrideCurve.isRibbonCollapsed)
        assertEquals(PkProvenanceTier.USER_OVERRIDE, doseOverrideCurve.provenanceTier)
        assertNull(doseOverrideCurve.halfLifeRangeHoursUsed)
        assertEquals(doseOverrideCurve.clearBelowThresholdEpochSec, doseOverrideCurve.clearBelowLowEpochSec)
        assertEquals(doseOverrideCurve.clearBelowThresholdEpochSec, doseOverrideCurve.clearBelowHighEpochSec)
        for (pt in doseOverrideCurve.points) {
            assertEquals(pt.centralCanonical, pt.centralLowCanonical!!, 1e-12)
            assertEquals(pt.centralCanonical, pt.centralHighCanonical!!, 1e-12)
        }

        // Case 3: Custom compound with null halfLifeRangeHours also collapses ribbon cleanly
        val customNoRange = PkCompoundSpec(
            id = "custom_no_range",
            name = "Custom Compound",
            category = PkCompoundCategory.CUSTOM,
            defaultRoute = Route.ORAL,
            defaultFormulation = Formulation.IMMEDIATE_RELEASE,
            unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(100.0, DoseUnit.MG),
            model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 1.0),
            provenance = PkProvenance(
                sourceTier = PkProvenanceTier.USER_CUSTOM,
                citation = "User supplied custom profile",
                halfLifeRangeHours = null,
            ),
            qualitativeNotes = "Custom compound without population range.",
        )
        val customCurve = PkEngine.evaluateCurve(
            compound = customNoRange,
            doses = listOf(PkDoseInput("x1", "custom_no_range", DoseQuantity(100.0, DoseUnit.MG), baseEpoch)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 12L * 3600L,
            stepSec = 900L,
        ) as PkCurveResult.SystemicMassCurve

        assertTrue("Missing halfLifeRangeHours must collapse ribbon", customCurve.isRibbonCollapsed)
        assertNull(customCurve.halfLifeRangeHoursUsed)
        for (pt in customCurve.points) {
            assertEquals(pt.centralCanonical, pt.centralLowCanonical!!, 1e-12)
            assertEquals(pt.centralCanonical, pt.centralHighCanonical!!, 1e-12)
        }
    }

    @Test
    fun clearanceWindowOrderingHoldsForSingleAndMultiDoseCurves() {
        val doses = listOf(
            PkDoseInput("c1", "caffeine", DoseQuantity(150.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED),
            PkDoseInput("c2", "caffeine", DoseQuantity(120.0, DoseUnit.MG), baseEpoch + 6L * 3600L, fedState = FedState.FASTED),
        )
        val curve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = doses,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 900L,
            clearBelowThresholdCanonical = 50.0,
        ) as PkCurveResult.SystemicMassCurve

        val clearLow = curve.clearBelowLowEpochSec
        val clearNom = curve.clearBelowThresholdEpochSec
        val clearHigh = curve.clearBelowHighEpochSec
        assertNotNull(clearLow)
        assertNotNull(clearNom)
        assertNotNull(clearHigh)
        assertTrue(
            "Expected clearLow ($clearLow) < clearNom ($clearNom) < clearHigh ($clearHigh)",
            clearLow!! < clearNom!! && clearNom < clearHigh!!,
        )

        // Sub-threshold dose returns null across all three clearance timestamps
        val tinyCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = listOf(PkDoseInput("tiny", "caffeine", DoseQuantity(20.0, DoseUnit.MG), baseEpoch)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 12L * 3600L,
            clearBelowThresholdCanonical = 50.0,
        ) as PkCurveResult.SystemicMassCurve
        assertNull(tinyCurve.clearBelowLowEpochSec)
        assertNull(tinyCurve.clearBelowThresholdEpochSec)
        assertNull(tinyCurve.clearBelowHighEpochSec)
    }

    @Test
    fun ethanolPopulationRibbonIsNonCrossingWithOrderedFastNominalSlowClearanceAndDisclaimer() {
        val male75 = PkBodyContext(weightKg = 75.0, sex = "male")
        val drinks = listOf(
            PkDoseInput("e1", "ethanol", DoseQuantity(14.0, DoseUnit.G), baseEpoch),
            PkDoseInput("e2", "ethanol", DoseQuantity(14.0, DoseUnit.G), baseEpoch + 3600L),
        )
        val curve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.ETHANOL,
            doses = drinks,
            startEpochSec = baseEpoch - 900L,
            endEpochSec = baseEpoch + 8L * 3600L,
            stepSec = 900L,
            bodyContext = male75,
        ) as PkCurveResult.EthanolBacCurve

        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, curve.disclaimer)
        assertTrue(curve.points.isNotEmpty())
        var sawSpread = false
        for (pt in curve.points) {
            assertNotNull("mmLowGdL must be populated", pt.mmLowGdL)
            assertNotNull("mmHighGdL must be populated", pt.mmHighGdL)
            val low = pt.mmLowGdL!!
            val high = pt.mmHighGdL!!
            assertTrue("Ethanol low >= 0", low >= 0.0)
            assertTrue(
                "Ethanol ribbon non-crossing failed at ${pt.epochSec}: low=$low nom=${pt.michaelisMentenGdL} high=$high",
                low <= pt.michaelisMentenGdL + 1e-12 && pt.michaelisMentenGdL <= high + 1e-12,
            )
            if (high - low > 1e-4) sawSpread = true
        }
        assertTrue("Expected positive ethanol ribbon spread between 1.33x and 0.67x Vmax", sawSpread)

        val fastClear = curve.clearedByFastEpochSec
        val nomClear = curve.michaelisMentenClearedByEpochSec
        val slowClear = curve.clearedBySlowEpochSec
        assertNotNull(fastClear)
        assertNotNull(nomClear)
        assertNotNull(slowClear)
        assertTrue(
            "Expected fast ($fastClear) < nominal ($nomClear) < slow ($slowClear)",
            fastClear!! < nomClear!! && nomClear < slowClear!!,
        )
    }

    @Test
    fun nonKineticAndTissueCompoundsRemainStrictlyUnaffected() {
        val nonKineticSpecs = listOf(
            PkCompoundCatalog.VITAMIN_D3,
            PkCompoundCatalog.OMEGA_3,
            PkCompoundCatalog.ELECTROLYTES_SODIUM,
            PkCompoundCatalog.MAGNESIUM_GLYCINATE,
            PkCompoundCatalog.MAGNESIUM_L_THREONATE,
        )
        for (spec in nonKineticSpecs) {
            val res = PkEngine.evaluateCurve(
                compound = spec,
                doses = listOf(PkDoseInput("d1", spec.id, spec.defaultDose, baseEpoch)),
                startEpochSec = baseEpoch,
                endEpochSec = baseEpoch + 86_400L,
            )
            assertTrue("${spec.id} must remain NonKinetic", res is PkCurveResult.NonKinetic)
            assertNull((res as PkCurveResult.NonKinetic).halfLifeHours)
        }

        val creatineRes = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CREATINE_MONOHYDRATE,
            doses = listOf(PkDoseInput("cr1", "creatine_monohydrate", DoseQuantity(5.0, DoseUnit.G), baseEpoch)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 86_400L,
        )
        assertTrue("Creatine must remain SaturationTimeline", creatineRes is PkCurveResult.SaturationTimeline)
    }
}
