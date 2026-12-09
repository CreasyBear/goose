package com.noop.biohack.pk

import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pharmacokinetics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * Property tests, solver sweep (`PK-F03`), epistemic guard (`PK-F09`), locked design choices
 * (USER_OVERRIDE, multi-compound normalized Y-axis, 14-day adherent forecast tail, MG overlay),
 * and 20-compound catalog integrity verification.
 */
class PkPropertyAndLedgerTest {

    private val baseEpoch: Long = 1_760_000_000L

    // -------------------------------------------------------------------------
    // PK-F03: Safeguarded Log-Ratio Newton-Bisection Convergence Sweep
    // -------------------------------------------------------------------------
    @Test
    fun pkF03_newtonBisectionSolverConvergesAcrossFastSingularAndFlipFlopRegimes() {
        val halfLife = 10.0
        val ke = PkSolver.eliminationRateKe(halfLife)

        // 60 log-spaced Tmax/t½ ratios spanning [1e-4, 5.0] + exact singular point 1/ln(2)
        val ratios = (0..59).map { i ->
            1e-4 * (5.0 / 1e-4).pow(i / 59.0)
        } + listOf(1.0 / PkSolver.LN_2, 1.0 / PkSolver.LN_2 + 1e-7, 1.0 / PkSolver.LN_2 - 1e-7)

        for (ratio in ratios) {
            val tmax = ratio * halfLife
            val res = PkSolver.solveAbsorptionRateKa(timeToPeakHours = tmax, halfLifeHours = halfLife)
            assertTrue(
                "Solver exceeded 12 iterations ($res) for ratio=$ratio",
                res.iterations <= 12,
            )
            assertTrue("ka must be finite and positive for Tmax > 0", res.kaPerHour.isFinite() && res.kaPerHour > 0.0)

            val u = ln(res.kaPerHour / ke)
            assertEquals(
                "Dimensionless peak-time residual failed for ratio=$ratio (regime=${res.regime})",
                ke * tmax,
                PkSolver.evalG(u),
                1e-11,
            )
            val reconstructedTmax = if (abs(res.kaPerHour - ke) < 1e-9) {
                1.0 / ke
            } else {
                u / (res.kaPerHour - ke)
            }
            val tol = if (abs(res.kaPerHour - ke) < 1e-6) 1e-8 else 1e-10
            assertEquals(
                "Peak-time transcendental identity failed for ratio=$ratio (regime=${res.regime})",
                tmax,
                reconstructedTmax,
                tol,
            )
        }

        // Instantaneous IV bolus (Tmax == 0)
        val iv = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 0.0, halfLifeHours = 5.5)
        assertEquals(KaRegime.INSTANTANEOUS_IV, iv.regime)
        assertTrue(iv.kaPerHour.isInfinite())
        assertEquals(0, iv.iterations)
    }

    // -------------------------------------------------------------------------
    // Mass Conservation & Monotonicity Invariants
    // -------------------------------------------------------------------------
    @Test
    fun batemanAndBimodalMaintainStrictMassConservationAndMonotonicTotalRemaining() {
        val scenarios = listOf(
            // (D, F, Tmax, tHalf, lag)
            doubleArrayOf(200.0, 0.99, 0.75, 5.5, 0.0),
            doubleArrayOf(0.5, 0.89, 48.0, 168.0, 0.0),
            doubleArrayOf(100.0, 1.0, 1.0 / PkSolver.eliminationRateKe(4.0), 4.0, 0.0), // singular ka == ke
            doubleArrayOf(100.0, 0.8, 15.0, 4.0, 0.5), // flip-flop + lag
        )

        for (s in scenarios) {
            val d = s[0]
            val f = s[1]
            val df = d * f
            val solved = PkSolver.solveAbsorptionRateKa(s[2], s[3])
            var prevTotal = df
            for (step in 0..200) {
                val t = step * (s[3] * 0.08)
                val central = PkSolver.batemanCentral(d, f, solved.kaPerHour, solved.kePerHour, t, s[4])
                val total = PkSolver.batemanTotal(d, f, solved.kaPerHour, solved.kePerHour, t, s[4])
                val depot = PkSolver.batemanDepot(d, f, solved.kaPerHour, t, s[4])
                assertTrue("0 <= central at t=$t", central >= 0.0)
                assertTrue("central <= total at t=$t", central <= total + 1e-9)
                assertTrue("total <= D*F at t=$t", total <= df + 1e-9)
                assertEquals("depot + central == total at t=$t", total, depot + central, 1e-7)
                assertTrue("A_total must be non-increasing at t=$t", total <= prevTotal + 1e-9)
                prevTotal = total
            }
            // Asymptotic elimination approaches D*F (rate-limited by min(ka, ke) in flip-flop kinetics)
            val limitingRate = minOf(solved.kaPerHour, solved.kePerHour)
            val farTotal = PkSolver.batemanTotal(d, f, solved.kaPerHour, solved.kePerHour, s[4] + 14.0 / limitingRate, s[4])
            assertTrue("Eliminated mass approaches D*F (remaining=$farTotal)", farTotal < df * 1e-4)
        }

        // Bimodal release total body remaining is also strictly non-increasing and bounded by D*F
        val erModel = PkCompoundCatalog.MELATONIN_ER.model as KineticModel.BimodalRelease
        val erDf = 2.0 * erModel.bioavailability
        var prevErTotal = erDf
        for (step in 0..120) {
            val t = step * 0.1
            val c = PkSolver.bimodalCentral(2.0, erModel, t)
            val tot = PkSolver.bimodalTotal(2.0, erModel, t)
            assertTrue(c >= 0.0 && c <= tot + 1e-9 && tot <= erDf + 1e-9)
            assertTrue("Bimodal total non-increasing at t=$t", tot <= prevErTotal + 1e-9)
            prevErTotal = tot
        }
    }

    // -------------------------------------------------------------------------
    // Locked Design Choice #3: Personal USER_OVERRIDE Half-Life
    // -------------------------------------------------------------------------
    @Test
    fun personalUserOverrideHalfLifeTagsProvenanceAndRejectsNonKineticCompounds() {
        val personalCaffeine = PkCompoundCatalog.CAFFEINE.withUserOverrideHalfLife(8.0)
        assertEquals(8.0, personalCaffeine.halfLifeHours!!, 1e-9)
        assertEquals(PkProvenanceTier.USER_OVERRIDE, personalCaffeine.provenance.sourceTier)
        assertTrue(personalCaffeine.isUserOverride)

        val defaultCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 12L * 3600L,
            stepSec = 3600L,
        ) as PkCurveResult.SystemicMassCurve

        val slowCurve = PkEngine.evaluateCurve(
            compound = personalCaffeine,
            doses = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 12L * 3600L,
            stepSec = 3600L,
        ) as PkCurveResult.SystemicMassCurve

        assertEquals(PkProvenanceTier.USER_OVERRIDE, slowCurve.provenanceTier)
        assertTrue(
            "Personal 8h half-life must yield higher 12h residual than 5.5h default",
            slowCurve.points.last().centralCanonical > defaultCurve.points.last().centralCanonical + 20.0,
        )

        // Refuses half-life override on non-kinetic or ethanol compounds
        assertThrows(IllegalArgumentException::class.java) {
            PkCompoundCatalog.VITAMIN_D3.withUserOverrideHalfLife(10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkCompoundCatalog.ETHANOL.withUserOverrideHalfLife(2.0)
        }
    }

    // -------------------------------------------------------------------------
    // Locked Design Choice #4: Multi-Compound 24h Exact vs. Normalized % of Peak
    // -------------------------------------------------------------------------
    @Test
    fun multiCompound24hUsesExactUnitsForSingleAndNormalizedPctOfPeakForMultiple() {
        val caffeineDose = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(150.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED))
        val semaDose = listOf(PkDoseInput("s1", "semaglutide_sc", DoseQuantity(0.5, DoseUnit.MG), baseEpoch - 24L * 3600L))
        val vitDDose = listOf(PkDoseInput("v1", "vitamin_d3", DoseQuantity(4000.0, DoseUnit.IU), baseEpoch))

        // Single kinetic compound (+ non-kinetic Vitamin D3 which is excluded) -> exact units
        val singleChart = PkEngine.evaluateMultiCompound24h(
            compoundsWithDoses = listOf(
                PkCompoundCatalog.CAFFEINE to caffeineDose,
                PkCompoundCatalog.VITAMIN_D3 to vitDDose,
            ),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 1_800L,
        )
        assertEquals(MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND, singleChart.yAxisMode)
        assertEquals(1, singleChart.series.size)
        assertEquals(DoseUnit.MG, singleChart.series[0].displayUnit)
        assertTrue("Single compound preserves exact mg peak (>120 mg)", singleChart.series[0].peakValue > 120.0)

        // Two kinetic compounds (Caffeine 150 mg + Semaglutide 0.5 mg) -> normalized % of peak (0..100%)
        val multiChart = PkEngine.evaluateMultiCompound24h(
            compoundsWithDoses = listOf(
                PkCompoundCatalog.CAFFEINE to caffeineDose,
                PkCompoundCatalog.SEMAGLUTIDE_SC to semaDose,
                PkCompoundCatalog.VITAMIN_D3 to vitDDose,
            ),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 24L * 3600L,
            stepSec = 1_800L,
        )
        assertEquals(MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK, multiChart.yAxisMode)
        assertEquals(2, multiChart.series.size)
        for (series in multiChart.series) {
            val maxY = series.points.maxOf { it.second }
            val minY = series.points.minOf { it.second }
            assertEquals("Normalized peak must hit 100%", 100.0, maxY, 1e-6)
            assertTrue("Normalized min must stay >= 0%", minY >= 0.0)
        }
    }

    // -------------------------------------------------------------------------
    // Locked Design Choice #5: Confirmed History vs. 14-Day Adherent Forecast Tail
    // -------------------------------------------------------------------------
    @Test
    fun glp1HistoryUsesConfirmedDosesOnlyAndProjectsOptional14DayAdherentTail() {
        val weekSec = 7L * 86_400L
        val schedule = DoseSchedule(
            id = "sched_tirz",
            compoundId = "tirzepatide_sc",
            startEpochSec = baseEpoch,
            active = true,
            route = Route.SUBCUTANEOUS,
            steps = listOf(
                TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 28, "2.5 mg"),
                TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg"),
            ),
        )
        // Confirmed: first 4 weekly doses at 2.5 mg
        val confirmed = (0 until 4).map { w ->
            PkDoseInput("c_w$w", "tirzepatide_sc", DoseQuantity(2.5, DoseUnit.MG), baseEpoch + w * weekSec, Route.SUBCUTANEOUS)
        }
        val asOf = baseEpoch + 4L * weekSec - 3600L // 1 hour before Week 5 step-up

        // Confirmed-only curve after asOf decays downward (never invents unlogged Week 5 injection)
        val confirmedOnlyTail = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.TIRZEPATIDE_SC,
            doses = confirmed,
            startEpochSec = asOf,
            endEpochSec = asOf + 14L * 86_400L,
            stepSec = 6L * 3600L,
        ) as PkCurveResult.SystemicMassCurve
        assertTrue(confirmedOnlyTail.points.all { !it.isProjected })
        assertTrue(
            "Confirmed-only curve must decay when no future injections are logged",
            confirmedOnlyTail.points.last().centralCanonical < confirmedOnlyTail.points.first().centralCanonical,
        )

        // Optional 14-day forecast tail includes planned Week 5 & Week 6 5.0 mg injections
        val forecast = PkEngine.projectAdherentForecast(
            compound = PkCompoundCatalog.TIRZEPATIDE_SC,
            confirmedDoses = confirmed,
            schedule = schedule,
            asOfEpochSec = asOf,
            horizonDays = 14,
            stepSec = 6L * 3600L,
        )
        assertNotNull(forecast)
        assertEquals(PkForecast.PROJECTED_ADHERENT_LABEL, forecast!!.label)
        assertEquals(2, forecast.plannedDoseEpochsSec.size)
        assertTrue(forecast.points.all { it.isProjected })
        assertTrue(
            "Adherent forecast with 5.0 mg step-up must rise well above confirmed-only tail",
            forecast.points.maxOf { it.centralCanonical } > confirmedOnlyTail.peakCanonical * 2.0,
        )
    }

    // -------------------------------------------------------------------------
    // WHOOP MG Biometric Overlay, Lookback Rule & Unknown-Dose Honesty
    // -------------------------------------------------------------------------
    @Test
    fun biometricOverlayQuantifiesTitrationRhrDeltaAndEnforcesLookbackAndUnknownDoseHonesty() {
        assertTrue(PkSteadyState.recommendedLookbackSec(5.5) >= 45L * 86_400L)
        assertTrue(PkSteadyState.recommendedLookbackSec(168.0) >= 45L * 86_400L)
        assertEquals(6L * 200L * 3600L, PkSteadyState.recommendedLookbackSec(200.0))

        // Unknown dose contributes 0.0 mass and raises hasUnknownDose flag
        val unknownCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = listOf(PkDoseInput("u1", "caffeine", DoseQuantity(0.0, DoseUnit.MG), baseEpoch, doseUnknown = true)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 6L * 3600L,
        ) as PkCurveResult.SystemicMassCurve
        assertTrue(unknownCurve.hasUnknownDose)
        assertEquals(0.0, unknownCurve.peakCanonical, 1e-12)

        // 42-day synthetic overlay: 14 days pre-start (RHR 52, HRV 68), 28 days Semaglutide (RHR 56, HRV 62)
        val startDate = LocalDate.of(2026, 10, 1)
        val endDate = startDate.plusDays(41)
        val doseStartDate = startDate.plusDays(14)
        val doses = listOf(
            PkDoseInput("s1", "semaglutide_sc", DoseQuantity(0.25, DoseUnit.MG), doseStartDate.atStartOfDay(ZoneOffset.UTC).toEpochSecond()),
            PkDoseInput("s2", "semaglutide_sc", DoseQuantity(0.25, DoseUnit.MG), doseStartDate.plusDays(7).atStartOfDay(ZoneOffset.UTC).toEpochSecond()),
            PkDoseInput("s3", "semaglutide_sc", DoseQuantity(0.50, DoseUnit.MG), doseStartDate.plusDays(14).atStartOfDay(ZoneOffset.UTC).toEpochSecond()),
            PkDoseInput("s4", "semaglutide_sc", DoseQuantity(0.50, DoseUnit.MG), doseStartDate.plusDays(21).atStartOfDay(ZoneOffset.UTC).toEpochSecond()),
        )
        val rhrMap = mutableMapOf<String, Double>()
        val hrvMap = mutableMapOf<String, Double>()
        for (i in 0..41) {
            val iso = startDate.plusDays(i.toLong()).toString()
            rhrMap[iso] = if (i < 14) 52.0 else 56.0
            hrvMap[iso] = if (i < 14) 68.0 else 62.0
        }

        val overlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.SEMAGLUTIDE_SC,
            confirmedDoses = doses,
            dailyRhrBpm = rhrMap,
            dailyHrvMs = hrvMap,
            windowStartDayIso = startDate.toString(),
            windowEndDayIso = endDate.toString(),
            zone = ZoneOffset.UTC,
        )
        assertEquals(42, overlay.days.size)
        assertEquals(52.0, overlay.preStartBaselineRhrBpm!!, 1e-6)
        assertEquals(56.0, overlay.recent14dMeanRhrBpm!!, 1e-6)
        assertEquals(4.0, overlay.deltaRhrBpm!!, 1e-6)
        assertEquals(-6.0, overlay.deltaHrvMs!!, 1e-6)
        // Automatic titration marker detected on step from 0.25 mg -> 0.5 mg
        val stepDay = overlay.days.first { it.dayIso == doseStartDate.plusDays(14).toString() }
        assertNotNull("Expected automatic titration marker on step-up date", stepDay.titrationStepLabel)
        assertTrue(stepDay.titrationStepLabel!!.contains("→"))
    }

    // -------------------------------------------------------------------------
    // PK-F09: 20-Compound Ledger Integrity & Epistemic Copy Guard
    // -------------------------------------------------------------------------
    @Test
    fun pkF09_catalogHasAll20CitedCompoundsAndZeroProhibitedEpistemicClaims() {
        assertEquals(20, PkCompoundCatalog.ALL.size)
        assertEquals(20, PkCompoundCatalog.ALL.map { it.id }.toSet().size)

        // Verify category counts (3 Nutrition/Timing + 4 GLP-1 + 13 Supplements/Nootropics)
        assertEquals(3, PkCompoundCatalog.byCategory(PkCompoundCategory.NUTRITION_TIMING).size)
        assertEquals(4, PkCompoundCatalog.byCategory(PkCompoundCategory.GLP1_INCRETIN).size)
        assertEquals(13, PkCompoundCatalog.byCategory(PkCompoundCategory.SUPPLEMENT_NOOTROPIC).size)

        // Verify legacy IDs & aliases resolve cleanly
        assertEquals("creatine_monohydrate", PkCompoundCatalog.findByIdOrAlias("creatine")?.id)
        assertEquals("melatonin_ir", PkCompoundCatalog.findByIdOrAlias("melatonin")?.id)
        assertEquals("magnesium_l_threonate", PkCompoundCatalog.findByIdOrAlias("magnesium_l_threonate")?.id)
        assertEquals("omega_3", PkCompoundCatalog.findByIdOrAlias("omega_3")?.id)
        assertEquals("nicotine_buccal", PkCompoundCatalog.findByIdOrAlias("nicotine")?.id)
        assertEquals("vitamin_d3", PkCompoundCatalog.findByIdOrAlias("vitamin_d")?.id)

        // Prohibited patterns: fabricated CYP fold multipliers, sobriety guarantees, prescriptive dosing
        val forbiddenPatterns = listOf(
            Regex("""\b0\.\d+\s*x\b""", RegexOption.IGNORE_CASE),
            Regex("""\b1\.[89]\d*\s*x\b""", RegexOption.IGNORE_CASE),
            Regex("""safe to drive""", RegexOption.IGNORE_CASE),
            Regex("""sober by""", RegexOption.IGNORE_CASE),
            Regex("""\btake \d+\s*(mg|mcg|g|iu)\b""", RegexOption.IGNORE_CASE),
            Regex("""increase your dose""", RegexOption.IGNORE_CASE),
            Regex("""stop taking""", RegexOption.IGNORE_CASE),
            Regex("""receptor occupancy""", RegexOption.IGNORE_CASE),
        )

        val allTexts = PkCompoundCatalog.ALL.flatMap { spec ->
            assertTrue("${spec.id} must have primary citation", spec.provenance.citation.isNotBlank())
            assertTrue("${spec.id} must have qualitative notes", spec.qualitativeNotes.isNotBlank())
            listOf(spec.name, spec.qualitativeNotes, spec.provenance.citation)
        } + listOf(PkEthanolModel.EPISTEMIC_DISCLAIMER, PkForecast.PROJECTED_ADHERENT_LABEL)

        for (text in allTexts) {
            for (pattern in forbiddenPatterns) {
                assertFalse(
                    "Epistemic guard violation ($pattern) in: $text",
                    pattern.containsMatchIn(text),
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // R2 Regression M1: Mixed Fed/Fasted & Large-Then-Small Clearance Finder
    // -------------------------------------------------------------------------
    @Test
    fun m1_findClearBelowEpochSecHandlesMixedFedFastedAndLargeThenSmallSequences() {
        val t0800 = baseEpoch
        val t1900 = t0800 + 11L * 3600L
        val t2000 = t0800 + 12L * 3600L

        // Counterexample A: 115 mg fed @ 08:00 + 28 mg fasted @ 19:00, bedtime @ 20:00
        // At 20:00 A_central = 52.56 mg (MODERATE >= 50 mg); true < 50 mg clearance is ~20:25 (+25.24 min).
        val ceAEvents = listOf(
            DoseEvent("a1", "caffeine", "Caffeine", 115.0, t0800, 5.5, fedState = FedState.FED),
            DoseEvent("a2", "caffeine", "Caffeine", 28.0, t1900, 5.5, fedState = FedState.FASTED),
        )
        val ceABedtime = Pharmacokinetics.assessCaffeineAtBedtimeBateman(ceAEvents, t2000)
        assertEquals(CaffeineRiskTier.MODERATE, ceABedtime.base.riskTier)
        assertEquals(52.5623, ceABedtime.base.residualMgAtBedtime, 1e-3)
        assertNotNull("Mixed fed/fasted sequence above threshold must not return null clearance", ceABedtime.clearBelowCautionEpochSec)
        val ceAMinsAfterBed = (ceABedtime.clearBelowCautionEpochSec!! - t2000) / 60.0
        assertEquals(25.24, ceAMinsAfterBed, 0.25)

        // Counterexample B (10 mg): 200 mg fasted @ 08:00 + 10 mg fasted @ 20:00
        // Superposed curve transiently re-peaks at 50.86 mg around 20:25 and finally clears < 50 mg at ~20:41.7 (12.695 h).
        val ceBDoses = listOf(
            PkDoseInput("b1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), t0800, fedState = FedState.FASTED),
            PkDoseInput("b2", "caffeine", DoseQuantity(10.0, DoseUnit.MG), t2000, fedState = FedState.FASTED),
        )
        val ceBResolved = ceBDoses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, it, emptyList()) }
        val ceBClear = PkSolver.findClearBelowEpochSec(ceBResolved, 50.0, t0800)
        assertNotNull("Large-then-small sequence must not return null clearance", ceBClear)
        assertEquals(12.6952, (ceBClear!! - t0800) / 3600.0, 1e-2)

        // Counterexample B variant (5 mg): 200 mg fasted @ 08:00 + 5 mg fasted @ 20:00
        // Second dose peaks strictly below 50 mg (46.87 mg), so final < 50 mg clearance is Dose 1's crossing at ~19:07 (11.121 h).
        val ceB5Doses = listOf(
            PkDoseInput("b5_1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), t0800, fedState = FedState.FASTED),
            PkDoseInput("b5_2", "caffeine", DoseQuantity(5.0, DoseUnit.MG), t2000, fedState = FedState.FASTED),
        )
        val ceB5Resolved = ceB5Doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, it, emptyList()) }
        val ceB5Clear = PkSolver.findClearBelowEpochSec(ceB5Resolved, 50.0, t0800)
        assertNotNull("Large dose followed by sub-threshold dose must still report earlier crossing", ceB5Clear)
        assertEquals(11.1210, (ceB5Clear!! - t0800) / 3600.0, 1e-2)

        // Truly sub-threshold sequence returns null
        val lowDoses = listOf(
            PkDoseInput("low1", "caffeine", DoseQuantity(20.0, DoseUnit.MG), t0800, fedState = FedState.FASTED),
            PkDoseInput("low2", "caffeine", DoseQuantity(10.0, DoseUnit.MG), t1900, fedState = FedState.FASTED),
        )
        val lowResolved = lowDoses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, it, emptyList()) }
        assertNull(PkSolver.findClearBelowEpochSec(lowResolved, 50.0, t0800))
    }

    // -------------------------------------------------------------------------
    // R2 Regression M2: Strict UnitFamily Validation Across All Solver/Forecast/Bridge Paths
    // -------------------------------------------------------------------------
    @Test
    fun m2_unitFamilyMismatchIsRejectedAcrossSolverForecastOverlayAndBedtimeBridge() {
        val badIuDose = PkDoseInput("bad_iu", "caffeine", DoseQuantity(2000.0, DoseUnit.IU), baseEpoch)
        val badMlDose = PkDoseInput("bad_ml", "caffeine", DoseQuantity(15.0, DoseUnit.ML), baseEpoch)

        // 1. Direct PkSolver.resolveDoseKinetics
        assertThrows(IllegalArgumentException::class.java) {
            PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, badIuDose, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, badMlDose, emptyList())
        }

        // 2. PkEngine.projectAdherentForecast (bad confirmed dose AND bad schedule step)
        val validSchedule = DoseSchedule(
            id = "sched_ok",
            compoundId = "caffeine",
            startEpochSec = baseEpoch,
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 14)),
        )
        val badSchedule = DoseSchedule(
            id = "sched_bad",
            compoundId = "caffeine",
            startEpochSec = baseEpoch,
            steps = listOf(TitrationStep(0, DoseQuantity(2000.0, DoseUnit.IU), 24.0, 14)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            PkEngine.projectAdherentForecast(
                compound = PkCompoundCatalog.CAFFEINE,
                confirmedDoses = listOf(badIuDose),
                schedule = validSchedule,
                asOfEpochSec = baseEpoch + 3600L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkEngine.projectAdherentForecast(
                compound = PkCompoundCatalog.CAFFEINE,
                confirmedDoses = emptyList(),
                schedule = badSchedule,
                asOfEpochSec = baseEpoch + 3600L,
            )
        }

        // 3. PkEngine.evaluateBiometricOverlay
        assertThrows(IllegalArgumentException::class.java) {
            PkEngine.evaluateBiometricOverlay(
                compound = PkCompoundCatalog.CAFFEINE,
                confirmedDoses = listOf(badMlDose),
                dailyRhrBpm = emptyMap(),
                dailyHrvMs = emptyMap(),
                windowStartDayIso = "2026-10-01",
                windowEndDayIso = "2026-10-07",
                zone = ZoneOffset.UTC,
            )
        }

        // 4. Pharmacokinetics.assessCaffeineAtBedtimeBateman (IU and ML DoseEvents)
        assertThrows(IllegalArgumentException::class.java) {
            Pharmacokinetics.assessCaffeineAtBedtimeBateman(
                doses = listOf(
                    DoseEvent(
                        id = "bad_ev_iu",
                        compoundId = "caffeine",
                        compoundName = "Caffeine",
                        doseMg = 2000.0,
                        takenAtEpochSec = baseEpoch,
                        halfLifeHours = 5.5,
                        doseAmount = 2000.0,
                        doseUnit = DoseUnit.IU,
                    ),
                ),
                bedtimeEpochSec = baseEpoch + 3600L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            Pharmacokinetics.assessCaffeineAtBedtimeBateman(
                doses = listOf(
                    DoseEvent(
                        id = "bad_ev_ml",
                        compoundId = "caffeine",
                        compoundName = "Caffeine",
                        doseMg = 10.0,
                        takenAtEpochSec = baseEpoch,
                        halfLifeHours = 5.5,
                        doseAmount = 10.0,
                        doseUnit = DoseUnit.ML,
                    ),
                ),
                bedtimeEpochSec = baseEpoch + 3600L,
            )
        }

        // 5. Non-MASS compound step-up formatting in evaluateBiometricOverlay preserves IU (never labels mg/g)
        val d1 = LocalDate.of(2026, 10, 1)
        val d2 = LocalDate.of(2026, 10, 4)
        val vitDOverlay = PkEngine.evaluateBiometricOverlay(
            compound = PkCompoundCatalog.VITAMIN_D3,
            confirmedDoses = listOf(
                PkDoseInput("vd1", "vitamin_d3", DoseQuantity(2000.0, DoseUnit.IU), d1.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), scheduleId = "sched_vitd"),
                PkDoseInput("vd2", "vitamin_d3", DoseQuantity(4000.0, DoseUnit.IU), d2.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), scheduleId = "sched_vitd"),
            ),
            dailyRhrBpm = emptyMap(),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = d1.toString(),
            windowEndDayIso = d2.toString(),
            zone = ZoneOffset.UTC,
        )
        val vitDStepLabel = vitDOverlay.days.first { it.dayIso == d2.toString() }.titrationStepLabel
        assertEquals("2000 IU → 4000 IU", vitDStepLabel)
    }

    // -------------------------------------------------------------------------
    // R2 Regression L1–L3: Ultra-Small Alpha Precision, Ethanol Small-Km / Window Guard, Finite Guards
    // -------------------------------------------------------------------------
    @Test
    fun l1ToL3_precisionAndBoundaryHardeningChecks() {
        // L1: Ultra-small alpha = ke * Tmax = 1e-12 converges in <= 12 iterations to full relative precision
        val halfLife = 10.0
        val ke = PkSolver.eliminationRateKe(halfLife)
        val ultraFastTmax = 1e-12 / ke
        val res = PkSolver.solveAbsorptionRateKa(ultraFastTmax, halfLife)
        assertTrue("Ultra-small alpha exceeded 12 iterations: ${res.iterations}", res.iterations <= 12)
        val u = ln(res.kaPerHour / ke)
        val reconstructed = PkSolver.evalG(u) / ke
        assertTrue(
            "Relative error too large for alpha=1e-12: ${abs(reconstructed - ultraFastTmax) / ultraFastTmax}",
            abs(reconstructed - ultraFastTmax) / ultraFastTmax < 1e-12,
        )

        // L3a: Michaelis-Menten custom small Km where 700 * Km < target < C0 does not prematurely return 0.0
        val cAfter = PkEthanolModel.michaelisMentenConcentrationAfter(
            initialBacGdL = 0.08,
            dtHours = 1.0,
            vmaxGdLPerHour = 0.05,
            kmGdL = 1e-5,
        )
        assertEquals(0.0300098, cAfter, 1e-5)

        // L3b: Ethanol evaluateTimeline ignores doses strictly after endEpochSec for clearedByEpochSec
        val male75 = PkBodyContext(weightKg = 75.0, sex = "male")
        val drinkNow = PkDoseInput("e1", "ethanol", DoseQuantity(14.0, DoseUnit.G), baseEpoch)
        val drinkFuture = PkDoseInput("e2", "ethanol", DoseQuantity(28.0, DoseUnit.G), baseEpoch + 10L * 3600L)
        val curveSingle = PkEthanolModel.evaluateTimeline(
            doses = listOf(drinkNow),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 6L * 3600L,
            body = male75,
        )
        val curveWithFuture = PkEthanolModel.evaluateTimeline(
            doses = listOf(drinkNow, drinkFuture),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 6L * 3600L,
            body = male75,
        )
        assertEquals(curveSingle.clearedByEpochSec, curveWithFuture.clearedByEpochSec)

        // L3c: assessCaffeineAtBedtimeBateman derives totalDailyMg from canonical DoseQuantity
        val gramCaffeine = DoseEvent(
            id = "g1",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 0.0, // unsynced legacy field
            takenAtEpochSec = baseEpoch,
            halfLifeHours = 5.5,
            doseAmount = 0.2,
            doseUnit = DoseUnit.G,
            fedState = FedState.FASTED,
        )
        val batemanFromGrams = Pharmacokinetics.assessCaffeineAtBedtimeBateman(
            doses = listOf(gramCaffeine),
            bedtimeEpochSec = baseEpoch + 6L * 3600L,
        )
        assertEquals(200.0, batemanFromGrams.base.totalDailyMg, 1e-9)

        // L3d: .isFinite() guards on SaturableEthanol, TitrationStep, recommendedLookbackSec
        assertThrows(IllegalArgumentException::class.java) {
            KineticModel.SaturableEthanol(zeroOrderBetaGdLPerHour = Double.POSITIVE_INFINITY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TitrationStep(0, DoseQuantity(1.0, DoseUnit.MG), intervalHours = Double.NaN, durationDays = 7)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkSteadyState.recommendedLookbackSec(Double.POSITIVE_INFINITY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PkSteadyState.recommendedLookbackSec(Double.NaN)
        }
    }

    @Test
    fun evaluateSuperpositionSeriesMatchesPointwiseOracleAcrossAllCatalogRegimes() {
        val singularCaffeine = PkCompoundCatalog.CAFFEINE.copy(
            id = "test_singular_lhopital",
            model = KineticModel.Bateman1Comp(
                halfLifeHours = PkSolver.LN_2,
                timeToPeakHours = 1.0,
                bioavailability = 0.9,
                fedEffect = FedEffectSpec(tmaxMultiplier = 1.5, lagHours = 0.75),
            ),
        )
        val flipFlop = PkCompoundCatalog.CAFFEINE.copy(
            id = "test_flipflop",
            model = KineticModel.Bateman1Comp(
                halfLifeHours = 2.0,
                timeToPeakHours = 6.0,
                bioavailability = 0.8,
            ),
        )
        val specs = PkCompoundCatalog.ALL.filter {
            it.model is KineticModel.Bateman1Comp || it.model is KineticModel.BimodalRelease
        } + listOf(singularCaffeine, flipFlop)

        val meals = listOf(baseEpoch + 3_600L, baseEpoch + 25_000L, baseEpoch + 55_000L)
        val sortedMeals = PkSolver.sortMealEpochs(meals)
        val grid = LongArray(240) { idx -> baseEpoch + idx * 900L }

        for (spec in specs) {
            val doses = (0 until 10).map { k ->
                PkDoseInput(
                    id = "${spec.id}_$k",
                    compoundId = spec.id,
                    quantity = spec.defaultDose,
                    takenAtEpochSec = baseEpoch + k * 14_400L,
                    route = if (k == 3 && spec.model is KineticModel.Bateman1Comp) Route.IV_BOLUS else spec.defaultRoute,
                    formulation = spec.defaultFormulation,
                    fedState = FedState.AUTO,
                )
            }
            val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(spec, it, sortedMeals) }
            val (centralArr, totalArr) = PkSolver.evaluateSuperpositionSeries(resolved, grid)
            for (idx in grid.indices) {
                val (expC, expT) = PkSolver.evaluateSuperpositionAt(resolved, grid[idx])
                assertEquals("${spec.id} central[$idx]", expC, centralArr[idx], 1e-10)
                assertEquals("${spec.id} total[$idx]", expT, totalArr[idx], 1e-10)
            }
        }
    }
}
