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
import kotlin.math.abs
import kotlin.math.exp

/**
 * Pins all 12 hand-verified IEEE-754 numerical reference test vectors (`V01`–`V12`) from
 * `docs/architecture/PK_MODELS.md` §3 and falsifiers `PK-F01`, `PK-F02`, `PK-F04`, `PK-F05`,
 * `PK-F06`, `PK-F07`, `PK-F08`, and `PK-F10`.
 */
class PkReferenceVectorsTest {

    private val baseEpoch: Long = 1_760_000_000L // arbitrary fixed UTC anchor

    // -------------------------------------------------------------------------
    // V01 + PK-F01: Single-Dose Oral Caffeine (Bateman vs. Legacy Instantaneous)
    // -------------------------------------------------------------------------
    @Test
    fun v01_singleDoseOralCaffeineBatemanMatchesReferenceVectorAndPeakDerivative() {
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 0.75, halfLifeHours = 5.5)
        assertEquals(0.12602676, solved.kePerHour, 1e-6)
        assertEquals(5.04577698, solved.kaPerHour, 1e-6)
        assertEquals(KaRegime.NORMAL_ABSORPTION, solved.regime)
        assertTrue("Expected fast convergence (<= 8 iter), got ${solved.iterations}", solved.iterations <= 8)

        val expectedRows = listOf(
            // tHours, A_central, A_total, A_depot, legacy
            doubleArrayOf(0.00, 0.0000, 198.0000, 198.0000, 200.0000),
            doubleArrayOf(0.25, 139.2546, 195.3370, 56.0824, 193.7969),
            doubleArrayOf(0.75, 180.1423, 184.6416, 4.4994, 181.9619),
            doubleArrayOf(2.00, 157.8198, 157.8280, 0.0082, 155.4406),
            doubleArrayOf(5.50, 101.5360, 101.5360, 0.0000, 100.0000),
            doubleArrayOf(12.00, 44.7566, 44.7566, 0.0000, 44.0796),
            doubleArrayOf(27.50, 6.3460, 6.3460, 0.0000, 6.2500),
        )

        for (row in expectedRows) {
            val t = row[0]
            val central = PkSolver.batemanCentral(200.0, 0.99, solved.kaPerHour, solved.kePerHour, t)
            val total = PkSolver.batemanTotal(200.0, 0.99, solved.kaPerHour, solved.kePerHour, t)
            val depot = PkSolver.batemanDepot(200.0, 0.99, solved.kaPerHour, t)
            val legacy = Pharmacokinetics.instantaneousDecayFromSingleDose(
                doseMg = 200.0,
                takenAtEpochSec = baseEpoch,
                targetEpochSec = baseEpoch + (t * 3600.0).toLong(),
                halfLifeHours = 5.5,
            )
            assertEquals("V01 A_central at t=$t", row[1], central, 1e-4)
            assertEquals("V01 A_total at t=$t", row[2], total, 1e-4)
            assertEquals("V01 A_depot at t=$t", row[3], depot, 1e-4)
            assertEquals("V01 legacy at t=$t", row[4], legacy, 1e-4)
        }

        // PK-F01: numerical derivative dA_central/dt == 0 at t = Tmax within 1e-6
        val h = 1e-6
        val cPlus = PkSolver.batemanCentral(200.0, 0.99, solved.kaPerHour, solved.kePerHour, 0.75 + h)
        val cMinus = PkSolver.batemanCentral(200.0, 0.99, solved.kaPerHour, solved.kePerHour, 0.75 - h)
        val deriv = (cPlus - cMinus) / (2.0 * h)
        assertEquals("dA_central/dt at Tmax must vanish", 0.0, deriv, 1e-6)
    }

    // -------------------------------------------------------------------------
    // V02 + PK-F01: Stacked Multi-Dose Oral Caffeine & Bedtime Clearance
    // -------------------------------------------------------------------------
    @Test
    fun v02_stackedMultiDoseOralCaffeineAndBedtimeClearance() {
        val t0800 = baseEpoch
        val t1400 = t0800 + 6L * 3600L
        val t1445 = t0800 + (6.75 * 3600.0).toLong()
        val t2300 = t0800 + 15L * 3600L

        val doses = listOf(
            PkDoseInput("c1", "caffeine", DoseQuantity(150.0, DoseUnit.MG), t0800, fedState = FedState.FASTED),
            PkDoseInput("c2", "caffeine", DoseQuantity(120.0, DoseUnit.MG), t1400, fedState = FedState.FASTED),
        )
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, it, emptyList()) }

        // 14:00- (just before 2nd dose -> only dose 1 active)
        val (c1400Minus, tot1400Minus) = PkSolver.evaluateSuperpositionAt(resolved.take(1), t1400)
        assertEquals(71.5015, c1400Minus, 1e-4)
        assertEquals(71.5015, tot1400Minus, 1e-4)

        // 14:00+ (immediately after 2nd dose -> 118.80 mg added to GI depot)
        val (c1400Plus, tot1400Plus) = PkSolver.evaluateSuperpositionAt(resolved, t1400)
        assertEquals(71.5015, c1400Plus, 1e-4)
        assertEquals(190.3015, tot1400Plus, 1e-4)

        // 14:45 (2nd peak)
        val (c1445, tot1445) = PkSolver.evaluateSuperpositionAt(resolved, t1445)
        assertEquals(173.1381, c1445, 1e-4)
        assertEquals(175.8377, tot1445, 1e-4)

        // 23:00 bedtime -> 62.1925 mg (MODERATE)
        val (c2300, _) = PkSolver.evaluateSuperpositionAt(resolved, t2300)
        assertEquals(62.1925, c2300, 1e-4)

        // Clear below 50 mg at t = 16.7315 h; below 10 mg at t = 29.5021 h
        val clear50Epoch = PkSolver.findClearBelowEpochSec(resolved, 50.0, t0800)!!
        val clear10Epoch = PkSolver.findClearBelowEpochSec(resolved, 10.0, t0800)!!
        assertEquals(16.7315, (clear50Epoch - t0800) / 3600.0, 1e-3)
        assertEquals(29.5021, (clear10Epoch - t0800) / 3600.0, 1e-3)

        // Bridge check via Pharmacokinetics.assessCaffeineAtBedtimeBateman
        val events = listOf(
            DoseEvent("c1", "caffeine", "Caffeine", 150.0, t0800, 5.5, fedState = FedState.FASTED),
            DoseEvent("c2", "caffeine", "Caffeine", 120.0, t1400, 5.5, fedState = FedState.FASTED),
        )
        val batemanBed = Pharmacokinetics.assessCaffeineAtBedtimeBateman(events, t2300)
        assertEquals(62.1925, batemanBed.base.residualMgAtBedtime, 1e-4)
        assertEquals(CaffeineRiskTier.MODERATE, batemanBed.base.riskTier)
        assertEquals(270.0, batemanBed.base.totalDailyMg, 1e-6)
        assertNotNull(batemanBed.clearBelowCautionEpochSec)
        assertEquals(16.7315, (batemanBed.clearBelowCautionEpochSec!! - t0800) / 3600.0, 1e-3)
    }

    // -------------------------------------------------------------------------
    // V03 + PK-F04: Weekly SC Semaglutide Multi-Week Accumulation & Steady State
    // -------------------------------------------------------------------------
    @Test
    fun v03_weeklyScSemaglutideMultiWeekAccumulationAndSteadyState() {
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 48.0, halfLifeHours = 168.0)
        assertEquals(0.00412588, solved.kePerHour, 1e-6)
        assertEquals(0.05984377, solved.kaPerHour, 1e-6)

        val ss = PkSteadyState.evaluateSteadyState(
            doseCanonical = 0.5,
            bioavailability = 0.89,
            halfLifeHours = 168.0,
            timeToPeakHours = 48.0,
            intervalHours = 168.0,
        )
        assertEquals(2.000000, ss.accumulationRatio, 1e-5)
        assertEquals(35.5605, ss.steadyStateTmaxHours, 1e-4)
        assertEquals(0.477931, ss.steadyStateTroughCanonical, 1e-4)
        assertEquals(0.768548, ss.steadyStatePeakCanonical, 1e-4)
        assertEquals(23.3, ss.hoursTo90Pct / 24.0, 0.1)
        assertEquals(30.3, ss.hoursTo95Pct / 24.0, 0.1)
        assertEquals(35.4, ss.hoursTo97Pct / 24.0, 0.1)

        // 10 weekly doses of 0.5 mg at t = 0, 168, 336, ..., 1512 h
        val doses = (0 until 10).map { week ->
            PkDoseInput(
                id = "sema_w${week + 1}",
                compoundId = "semaglutide_sc",
                quantity = DoseQuantity(0.5, DoseUnit.MG),
                takenAtEpochSec = baseEpoch + week * 168L * 3600L,
                route = Route.SUBCUTANEOUS,
            )
        }
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.SEMAGLUTIDE_SC, it, emptyList()) }

        // Helper for exact pre-dose trough (exclude dose scheduled at evalHour)
        fun evalAt(hours: Double, excludeAtBoundary: Boolean = false): Pair<Double, Double> {
            val evalSec = baseEpoch + Math.round(hours * 3600.0)
            val active = if (excludeAtBoundary) resolved.filter { it.dose.takenAtEpochSec < evalSec } else resolved
            return PkSolver.evaluateSuperpositionAt(active, evalSec)
        }

        val (w1PeakC, w1PeakT) = evalAt(48.0)
        assertEquals(0.365049, w1PeakC, 1e-4)
        assertEquals(0.390217, w1PeakT, 1e-4)

        val (w1TrC, w1TrT) = evalAt(168.0, excludeAtBoundary = true)
        assertEquals(0.238955, w1TrC, 1e-4)
        assertEquals(0.238975, w1TrT, 1e-4)

        val (w4TrC, w4TrT) = evalAt(504.0, excludeAtBoundary = true)
        assertEquals(0.418187, w4TrC, 1e-4)
        assertEquals(0.418207, w4TrT, 1e-4)

        val (w4PeakC, w4PeakT) = evalAt(504.0 + ss.steadyStateTmaxHours)
        assertEquals(0.716957, w4PeakC, 1e-4)
        assertEquals(0.769944, w4PeakT, 1e-4)

        val (w4Day23C, w4Day23T) = evalAt(552.0)
        assertEquals(0.708119, w4Day23C, 1e-4)
        assertEquals(0.733288, w4Day23T, 1e-4)

        val (w6TrC, w6TrT) = evalAt(840.0, excludeAtBoundary = true)
        assertEquals(0.462995, w6TrC, 1e-4)
        assertEquals(0.463015, w6TrT, 1e-4)

        val (w6PeakC, w6PeakT) = evalAt(840.0 + ss.steadyStateTmaxHours)
        assertEquals(0.755650, w6PeakC, 1e-4)
        assertEquals(0.808637, w6PeakT, 1e-4)

        // PK-F04: after 8 * t½ (Week 9 -> t = 1344 h), superposed trough & peak within 0.5% of analytical SS
        val (w9TrC, _) = evalAt(1344.0, excludeAtBoundary = true)
        val (w9PeakC, _) = evalAt(1344.0 + ss.steadyStateTmaxHours)
        assertTrue(abs(w9TrC - ss.steadyStateTroughCanonical) / ss.steadyStateTroughCanonical < 0.005)
        assertTrue(abs(w9PeakC - ss.steadyStatePeakCanonical) / ss.steadyStatePeakCanonical < 0.005)
    }

    // -------------------------------------------------------------------------
    // V04 + PK-F04: Weekly SC Tirzepatide 4-Week Titration Step (2.5 -> 5.0 mg)
    // -------------------------------------------------------------------------
    @Test
    fun v04_weeklyScTirzepatideTitrationStep2Point5To5Point0Mg() {
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 24.0, halfLifeHours = 120.0)
        assertEquals(0.00577623, solved.kePerHour, 1e-6)
        assertEquals(0.13800791, solved.kaPerHour, 1e-6)

        val ss5 = PkSteadyState.evaluateSteadyState(
            doseCanonical = 5.0,
            bioavailability = 0.80,
            halfLifeHours = 120.0,
            timeToPeakHours = 24.0,
            intervalHours = 168.0,
        )
        assertEquals(1.610122, ss5.accumulationRatio, 1e-5)
        assertEquals(20.3979, ss5.steadyStateTmaxHours, 1e-4)
        assertEquals(2.547096, ss5.steadyStateTroughCanonical, 1e-4)
        assertEquals(5.724650, ss5.steadyStatePeakCanonical, 1e-4)

        val doses = (0 until 8).map { week ->
            val mg = if (week < 4) 2.5 else 5.0
            PkDoseInput(
                id = "tirz_w${week + 1}",
                compoundId = "tirzepatide_sc",
                quantity = DoseQuantity(mg, DoseUnit.MG),
                takenAtEpochSec = baseEpoch + week * 168L * 3600L,
                route = Route.SUBCUTANEOUS,
            )
        }
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.TIRZEPATIDE_SC, it, emptyList()) }

        fun evalAt(hours: Double, excludeAtBoundary: Boolean = false): Pair<Double, Double> {
            val evalSec = baseEpoch + Math.round(hours * 3600.0)
            val active = if (excludeAtBoundary) resolved.filter { it.dose.takenAtEpochSec < evalSec } else resolved
            return PkSolver.evaluateSuperpositionAt(active, evalSec)
        }

        val (w1PeakC, w1PeakT) = evalAt(24.0)
        assertEquals(1.741101, w1PeakC, 1e-4)
        assertEquals(1.813974, w1PeakT, 1e-4)

        val (w1TrC, w1TrT) = evalAt(168.0, excludeAtBoundary = true)
        assertEquals(0.790964, w1TrC, 1e-4)
        assertEquals(0.790964, w1TrT, 1e-4)

        val (w4TrC, w4TrT) = evalAt(672.0, excludeAtBoundary = true)
        assertEquals(1.247291, w4TrC, 1e-4)
        assertEquals(1.247291, w4TrT, 1e-4)

        val (w5PeakC, w5PeakT) = evalAt(672.0 + ss5.steadyStateTmaxHours)
        assertEquals(4.569314, w5PeakC, 1e-4)
        assertEquals(4.808916, w5PeakT, 1e-4)

        val (w5Day1C, w5Day1T) = evalAt(696.0)
        assertEquals(4.568032, w5Day1C, 1e-4)
        assertEquals(4.713777, w5Day1T, 1e-4)

        val (w8TrC, w8TrT) = evalAt(1176.0, excludeAtBoundary = true)
        assertEquals(2.476374, w8TrC, 1e-4)
        assertEquals(2.476374, w8TrT, 1e-4)

        val (w8PeakC, w8PeakT) = evalAt(1176.0 + ss5.steadyStateTmaxHours)
        assertEquals(5.661789, w8PeakC, 1e-4)
        assertEquals(5.901391, w8PeakT, 1e-4)
    }

    // -------------------------------------------------------------------------
    // V05 + PK-F04: Daily SC Liraglutide Steady State
    // -------------------------------------------------------------------------
    @Test
    fun v05_dailyScLiraglutideSteadyState() {
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 10.0, halfLifeHours = 13.0)
        assertEquals(0.05331901, solved.kePerHour, 1e-6)
        assertEquals(0.16821255, solved.kaPerHour, 1e-6)

        val ss = PkSteadyState.evaluateSteadyState(
            doseCanonical = 1.8,
            bioavailability = 0.55,
            halfLifeHours = 13.0,
            timeToPeakHours = 10.0,
            intervalHours = 24.0,
        )
        assertEquals(1.385296, ss.accumulationRatio, 1e-5)
        assertEquals(7.3183, ss.steadyStateTmaxHours, 1e-4)
        assertEquals(0.532421, ss.steadyStateTroughCanonical, 1e-4)
        assertEquals(0.928355, ss.steadyStatePeakCanonical, 1e-4)

        val doses = (0 until 6).map { day ->
            PkDoseInput(
                id = "lira_d${day + 1}",
                compoundId = "liraglutide_sc",
                quantity = DoseQuantity(1.8, DoseUnit.MG),
                takenAtEpochSec = baseEpoch + day * 24L * 3600L,
                route = Route.SUBCUTANEOUS,
            )
        }
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.LIRAGLUTIDE_SC, it, emptyList()) }

        fun evalCentral(hours: Double, excludeAtBoundary: Boolean = false): Double {
            val evalSec = baseEpoch + Math.round(hours * 3600.0)
            val active = if (excludeAtBoundary) resolved.filter { it.dose.takenAtEpochSec < evalSec } else resolved
            return PkSolver.evaluateSuperpositionAt(active, evalSec).first
        }

        assertEquals(0.580863, evalCentral(10.0), 1e-4)
        assertEquals(0.377554, evalCentral(24.0, excludeAtBoundary = true), 1e-4)
        assertEquals(0.520406, evalCentral(72.0, excludeAtBoundary = true), 1e-4)
        assertEquals(0.920221, evalCentral(72.0 + ss.steadyStateTmaxHours), 1e-4)

        // After 8 * t½ (~104 h -> Day 5 at t = 120 h), within 0.5% of analytical steady state
        val d6Peak = evalCentral(120.0 + ss.steadyStateTmaxHours)
        assertTrue(abs(d6Peak - ss.steadyStatePeakCanonical) / ss.steadyStatePeakCanonical < 0.005)
    }

    // -------------------------------------------------------------------------
    // V06 + PK-F02: L'Hôpital Singular Limit Stability (ka -> ke)
    // -------------------------------------------------------------------------
    @Test
    fun v06_lhopitalSingularLimitStabilityAndC1Continuity() {
        val halfLife = 4.0
        val ke = PkSolver.eliminationRateKe(halfLife)
        val tmax = 1.0 / ke
        assertEquals(0.1732867951, ke, 1e-9)
        assertEquals(5.7707801636, tmax, 1e-9)

        val analyticCentral = 100.0 * exp(-1.0) // 36.7879441171
        val analyticTotal = 200.0 * exp(-1.0)   // 73.5758882343

        // Solver detects singular regime directly
        val solvedSingular = PkSolver.solveAbsorptionRateKa(tmax, halfLife)
        assertEquals(KaRegime.SINGULAR_LHOPITAL, solvedSingular.regime)
        assertEquals(ke, solvedSingular.kaPerHour, 1e-12)

        val cases = listOf(
            Triple(0.0, 36.7879441171, 73.5758882343),
            Triple(1e-12, 36.7879441171, 73.5758882343),
            Triple(1e-7, 36.7879459565, 73.5758863949),
            Triple(1e-5, 36.7881280556, 73.5757042952),
        )
        for ((eps, expC, expT) in cases) {
            val ka = ke * (1.0 + eps)
            val c = PkSolver.batemanCentral(100.0, 1.0, ka, ke, tmax)
            val t = PkSolver.batemanTotal(100.0, 1.0, ka, ke, tmax)
            val d = PkSolver.batemanDepot(100.0, 1.0, ka, tmax)
            assertFalse("NaN at eps=$eps", c.isNaN() || t.isNaN())
            assertFalse("Inf at eps=$eps", c.isInfinite() || t.isInfinite())
            assertEquals("Central at eps=$eps", expC, c, 1e-6)
            assertEquals("Total at eps=$eps", expT, t, 1e-6)
            assertEquals("Exact depot + central == total at eps=$eps", t, d + c, 1e-12)
        }

        // Exact analytic check at eps = 0 and eps = 1e-12
        assertEquals(analyticCentral, PkSolver.batemanCentral(100.0, 1.0, ke, ke, tmax), 1e-10)
        assertEquals(analyticTotal, PkSolver.batemanTotal(100.0, 1.0, ke, ke, tmax), 1e-10)
        assertEquals(analyticCentral, PkSolver.batemanCentral(100.0, 1.0, ke * (1.0 + 1e-12), ke, tmax), 1e-10)

        // Smooth C1 seam continuity across |ka - ke| = 1e-6 for both short (4 h) and long (168 h) half-lives
        val belowSeam = PkSolver.batemanCentral(100.0, 1.0, ke + 0.999e-6, ke, tmax)
        val aboveSeam = PkSolver.batemanCentral(100.0, 1.0, ke + 1.001e-6, ke, tmax)
        assertTrue("Expected smooth C1 seam (< 1e-5), diff=${abs(belowSeam - aboveSeam)}", abs(belowSeam - aboveSeam) < 1e-5)

        val ke168 = PkSolver.eliminationRateKe(168.0)
        val tmax168 = 1.0 / ke168
        val below168 = PkSolver.batemanCentral(100.0, 1.0, ke168 + 0.999e-6, ke168, tmax168)
        val above168 = PkSolver.batemanCentral(100.0, 1.0, ke168 + 1.001e-6, ke168, tmax168)
        val depot168 = PkSolver.batemanDepot(100.0, 1.0, ke168 + 0.999e-6, tmax168)
        val total168 = PkSolver.batemanTotal(100.0, 1.0, ke168 + 0.999e-6, ke168, tmax168)
        assertTrue("Long-t½ seam jump must stay < 1e-4, diff=${abs(below168 - above168)}", abs(below168 - above168) < 1e-4)
        assertEquals("Long-t½ depot + central == total exact", total168, depot168 + below168, 1e-12)
    }

    // -------------------------------------------------------------------------
    // V07 + PK-F05: Zero-Order Widmark & Michaelis-Menten Ethanol Clearance
    // -------------------------------------------------------------------------
    @Test
    fun v07_ethanolWidmarkAndMichaelisMentenClearanceAndNonLinearAdditivity() {
        val t1900 = baseEpoch
        val twoDrinks = listOf(
            PkDoseInput("e1", "ethanol", DoseQuantity(28.0, DoseUnit.G), t1900),
        )

        // Subject 1: 75 kg Male (r = 0.68, Vd = 51.0 L)
        val male75 = PkBodyContext(weightKg = 75.0, sex = "male")
        assertEquals(51.0, PkEthanolModel.distributionVolumeLiters(male75), 1e-6)
        val maleCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.ETHANOL,
            doses = twoDrinks,
            startEpochSec = t1900,
            endEpochSec = t1900 + 6L * 3600L,
            stepSec = 3600L,
            bodyContext = male75,
        ) as PkCurveResult.EthanolBacCurve

        assertEquals(0.05490, maleCurve.points[0].zeroOrderGdL, 1e-4)
        assertEquals(0.05490, maleCurve.points[0].michaelisMentenGdL, 1e-4)
        assertEquals(0.03990, maleCurve.points[1].zeroOrderGdL, 1e-4)
        assertEquals(0.03991, maleCurve.points[1].michaelisMentenGdL, 1e-4)
        assertEquals(0.02490, maleCurve.points[2].zeroOrderGdL, 1e-4)
        assertEquals(0.02594, maleCurve.points[2].michaelisMentenGdL, 1e-4)
        assertEquals(0.00990, maleCurve.points[3].zeroOrderGdL, 1e-4)
        assertEquals(0.01377, maleCurve.points[3].michaelisMentenGdL, 1e-4)
        assertEquals(0.00000, maleCurve.points[4].zeroOrderGdL, 1e-4)
        assertEquals(0.00501, maleCurve.points[4].michaelisMentenGdL, 1e-4)

        val maleZoClearH = (maleCurve.zeroOrderClearedByEpochSec!! - t1900) / 3600.0
        val maleMmClearH = (maleCurve.michaelisMentenClearedByEpochSec!! - t1900) / 3600.0
        val maleConservativeClearH = (maleCurve.clearedByEpochSec!! - t1900) / 3600.0
        assertEquals(3.66, maleZoClearH, 0.01)
        assertEquals(4.00, maleMmClearH, 0.01)
        assertEquals(4.00, maleConservativeClearH, 0.01) // conservative max(ZO, MM)
        assertTrue(maleCurve.disclaimer.contains("not a sobriety or driving test"))

        // Subject 2: 60 kg Female (r = 0.55, Vd = 33.0 L)
        val female60 = PkBodyContext(weightKg = 60.0, sex = "female")
        assertEquals(33.0, PkEthanolModel.distributionVolumeLiters(female60), 1e-6)
        val femaleCurve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.ETHANOL,
            doses = twoDrinks,
            startEpochSec = t1900,
            endEpochSec = t1900 + 6L * 3600L,
            stepSec = 3600L,
            bodyContext = female60,
        ) as PkCurveResult.EthanolBacCurve

        assertEquals(0.08485, femaleCurve.points[0].zeroOrderGdL, 1e-4)
        assertEquals(0.06985, femaleCurve.points[1].zeroOrderGdL, 1e-4)
        assertEquals(0.06515, femaleCurve.points[1].michaelisMentenGdL, 1e-4)
        assertEquals(0.05485, femaleCurve.points[2].zeroOrderGdL, 1e-4)
        assertEquals(0.04617, femaleCurve.points[2].michaelisMentenGdL, 1e-4)
        assertEquals(0.03985, femaleCurve.points[3].zeroOrderGdL, 1e-4)
        assertEquals(0.02845, femaleCurve.points[3].michaelisMentenGdL, 1e-4)
        assertEquals(0.02485, femaleCurve.points[4].zeroOrderGdL, 1e-4)
        assertEquals(0.01325, femaleCurve.points[4].michaelisMentenGdL, 1e-4)

        val femaleZoClearH = (femaleCurve.zeroOrderClearedByEpochSec!! - t1900) / 3600.0
        val femaleMmClearH = (femaleCurve.michaelisMentenClearedByEpochSec!! - t1900) / 3600.0
        val femaleConservativeClearH = (femaleCurve.clearedByEpochSec!! - t1900) / 3600.0
        assertEquals(5.66, femaleZoClearH, 0.01)
        assertEquals(4.77, femaleMmClearH, 0.01)
        assertEquals(5.66, femaleConservativeClearH, 0.01) // conservative max(ZO, MM)

        // PK-F05 falsifier: 2 simultaneous drinks take 2x as long as 1 drink in zero-order (never parallel 1st-order!)
        val oneDrink = listOf(PkDoseInput("e1", "ethanol", DoseQuantity(14.0, DoseUnit.G), t1900))
        val twoSimultaneous = listOf(
            PkDoseInput("e1", "ethanol", DoseQuantity(14.0, DoseUnit.G), t1900),
            PkDoseInput("e2", "ethanol", DoseQuantity(14.0, DoseUnit.G), t1900),
        )
        val oneCurve = PkEthanolModel.evaluateTimeline(doses = oneDrink, startEpochSec = t1900, endEpochSec = t1900 + 6L * 3600L, body = male75)
        val twoCurve = PkEthanolModel.evaluateTimeline(doses = twoSimultaneous, startEpochSec = t1900, endEpochSec = t1900 + 6L * 3600L, body = male75)
        val oneZoSec = oneCurve.zeroOrderClearedByEpochSec!! - t1900
        val twoZoSec = twoCurve.zeroOrderClearedByEpochSec!! - t1900
        assertEquals(2.0, twoZoSec.toDouble() / oneZoSec.toDouble(), 1e-3)
        // Also verify MM time strictly grows by more than 1 half-life-like constant when doubling drinks
        val oneMmSec = oneCurve.michaelisMentenClearedByEpochSec!! - t1900
        val twoMmSec = twoCurve.michaelisMentenClearedByEpochSec!! - t1900
        assertTrue("2 simultaneous drinks must clear much later in MM ($twoMmSec vs $oneMmSec)", twoMmSec > (oneMmSec * 1.65).toLong())
        assertNull("Ethanol must never declare a half-life", PkCompoundCatalog.ETHANOL.halfLifeHours)
    }

    // -------------------------------------------------------------------------
    // V08 + PK-F06: Immediate-Release vs. Bimodal Extended-Release Melatonin
    // -------------------------------------------------------------------------
    @Test
    fun v08_immediateReleaseVsBimodalExtendedReleaseMelatonin() {
        val irModel = PkCompoundCatalog.MELATONIN_IR.model as KineticModel.Bateman1Comp
        val erModel = PkCompoundCatalog.MELATONIN_ER.model as KineticModel.BimodalRelease
        val irSolved = PkSolver.solveAbsorptionRateKa(irModel.timeToPeakHours, irModel.halfLifeHours)
        assertEquals(0.924196, irSolved.kePerHour, 1e-5)
        assertEquals(3.696785, irSolved.kaPerHour, 1e-5)

        val expectedMcg = listOf(
            // tHours, IR_0.3mg_mcg, ER_2.0mg_mcg
            doubleArrayOf(0.5, 28.35, 47.25),
            doubleArrayOf(1.0, 22.32, 59.73),
            doubleArrayOf(2.0, 9.41, 61.34),
            doubleArrayOf(3.0, 3.75, 61.07),
            doubleArrayOf(4.5, 0.94, 60.92),
            doubleArrayOf(6.0, 0.23, 15.23),
            doubleArrayOf(8.0, 0.04, 2.40),
        )

        for (row in expectedMcg) {
            val t = row[0]
            val irMcg = PkSolver.batemanCentral(0.3, irModel.bioavailability, irSolved.kaPerHour, irSolved.kePerHour, t) * 1_000.0
            val erMcg = PkSolver.bimodalCentral(2.0, erModel, t) * 1_000.0
            assertEquals("IR Melatonin at t=$t", row[1], irMcg, 0.05)
            assertEquals("ER Melatonin at t=$t", row[2], erMcg, 0.05)
        }

        // PK-F06: ER plateau stays > 55 µg across 1.0–4.5 h
        for (step in 10..45) {
            val t = step / 10.0
            val erMcg = PkSolver.bimodalCentral(2.0, erModel, t) * 1_000.0
            assertTrue("Expected ER plateau > 55 µg at t=$t h, got $erMcg", erMcg > 55.0)
        }
    }

    // -------------------------------------------------------------------------
    // V09 + PK-F06: Fed-vs-Fasted Absorption Lag & AUC Conservation
    // -------------------------------------------------------------------------
    @Test
    fun v09_fedVsFastedCaffeineAbsorptionLagAndAucConservation() {
        val mealAtMinus30Min = baseEpoch - 1_800L
        val fastedDose = PkDoseInput("f1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED)
        val autoFedDose = PkDoseInput("f2", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.AUTO)

        assertFalse(PkSolver.isDoseFed(fastedDose, listOf(mealAtMinus30Min)))
        assertTrue(PkSolver.isDoseFed(autoFedDose, listOf(mealAtMinus30Min)))

        val fastedK = PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, fastedDose, emptyList())!!
        val fedK = PkSolver.resolveDoseKinetics(PkCompoundCatalog.CAFFEINE, autoFedDose, listOf(mealAtMinus30Min))!!
        assertEquals(5.045777, fastedK.kaPerHour, 1e-5)
        assertEquals(1.953170, fedK.kaPerHour, 1e-5)
        assertEquals(0.25, fedK.lagHours, 1e-9)

        val expected = listOf(
            // tHours, fastedMg, fedMg
            doubleArrayOf(0.25, 139.2546, 0.0000),
            doubleArrayOf(0.75, 180.1423, 119.0223),
            doubleArrayOf(1.75, 162.8504, 163.8951),
            doubleArrayOf(5.50, 101.5360, 109.2084),
            doubleArrayOf(12.00, 44.7566, 48.1419),
        )
        for (row in expected) {
            val tSec = baseEpoch + Math.round(row[0] * 3600.0)
            val fastedC = PkSolver.evaluateSuperpositionAt(listOf(fastedK), tSec).first
            val fedC = PkSolver.evaluateSuperpositionAt(listOf(fedK), tSec).first
            assertEquals("Fasted at t=${row[0]}", row[1], fastedC, 1e-4)
            assertEquals("Fed at t=${row[0]}", row[2], fedC, 1e-4)
        }

        // Verify analytical & numerical AUC conservation: D * F / ke = 1571.0949 mg·h
        val analyticAuc = (200.0 * 0.99) / fastedK.kePerHour
        assertEquals(1571.0949, analyticAuc, 1e-4)

        val dt = 0.01 // 36 sec trapezoidal quadrature over 0..160 h (>29 half-lives)
        var fastedAuc = 0.0
        var fedAuc = 0.0
        val steps = (160.0 / dt).toInt()
        var prevF = 0.0
        var prevFed = 0.0
        for (i in 1..steps) {
            val t = i * dt
            val curF = PkSolver.batemanCentral(200.0, 0.99, fastedK.kaPerHour, fastedK.kePerHour, t, 0.0)
            val curFed = PkSolver.batemanCentral(200.0, 0.99, fedK.kaPerHour, fedK.kePerHour, t, fedK.lagHours)
            fastedAuc += 0.5 * (prevF + curF) * dt
            fedAuc += 0.5 * (prevFed + curFed) * dt
            prevF = curF
            prevFed = curFed
        }
        assertEquals("Fasted AUC matches D*F/ke", analyticAuc, fastedAuc, 0.05)
        assertEquals("Fed AUC matches D*F/ke", analyticAuc, fedAuc, 0.05)
        assertEquals("Fed vs Fasted AUC conserved", fastedAuc, fedAuc, 0.05)
    }

    // -------------------------------------------------------------------------
    // V10 + PK-F10: Exact Bateman Washout & N-of-1 Lab Trial Advice
    // -------------------------------------------------------------------------
    @Test
    fun v10_exactBatemanWashoutAndNof1TrialProtocolAdvice() {
        val cafWashH = PkSteadyState.exactBatemanWashoutHours(5.5, 0.75)
        val liraWashH = PkSteadyState.exactBatemanWashoutHours(13.0, 10.0)
        val tirzWashH = PkSteadyState.exactBatemanWashoutHours(120.0, 24.0)
        val semaWashH = PkSteadyState.exactBatemanWashoutHours(168.0, 48.0)

        assertEquals(28.0, cafWashH, 0.15)
        assertEquals(72.9, liraWashH, 0.15)
        assertEquals(614.5, tirzWashH, 0.25)
        assertEquals(867.2, semaWashH, 0.25)

        assertEquals(2, PkEngine.adviseTrialProtocol("caffeine").recommendedWashoutDays)
        assertEquals(4, PkEngine.adviseTrialProtocol("liraglutide_sc").recommendedWashoutDays)
        assertEquals(26, PkEngine.adviseTrialProtocol("tirzepatide_sc").recommendedWashoutDays)
        assertEquals(37, PkEngine.adviseTrialProtocol("semaglutide_sc").recommendedWashoutDays)

        val creatineAdvice = PkEngine.adviseTrialProtocol("creatine") // legacy alias
        assertEquals(30, creatineAdvice.recommendedWashoutDays)
        assertEquals(28, creatineAdvice.steadyStateRampDays)
        assertTrue(creatineAdvice.isTissueStored)
    }

    // -------------------------------------------------------------------------
    // V11: Buccal Nicotine Pouch Repeated Daytime Dosing
    // -------------------------------------------------------------------------
    @Test
    fun v11_buccalNicotinePouchRepeatedDaytimeDosing() {
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours = 0.5, halfLifeHours = 2.0)
        assertEquals(0.346574, solved.kePerHour, 1e-5)
        assertEquals(6.073893, solved.kaPerHour, 1e-5)

        val t0900 = baseEpoch
        val doses = listOf(0L, 3L, 6L).mapIndexed { idx, offsetH ->
            PkDoseInput(
                id = "nic_$idx",
                compoundId = "nicotine_buccal",
                quantity = DoseQuantity(4.0, DoseUnit.MG),
                takenAtEpochSec = t0900 + offsetH * 3600L,
                route = Route.BUCCAL,
            )
        }
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(PkCompoundCatalog.NICOTINE_BUCCAL, it, emptyList()) }

        assertEquals(1.6818, PkSolver.evaluateSuperpositionAt(resolved, t0900 + 1_800L).first, 1e-4)
        assertEquals(2.3124, PkSolver.evaluateSuperpositionAt(resolved, t0900 + (3.5 * 3600.0).toLong()).first, 1e-4)
        assertEquals(2.5353, PkSolver.evaluateSuperpositionAt(resolved, t0900 + (6.5 * 3600.0).toLong()).first, 1e-4)
        assertEquals(0.1960, PkSolver.evaluateSuperpositionAt(resolved, t0900 + 14L * 3600L).first, 1e-4)
    }

    // -------------------------------------------------------------------------
    // V12 + PK-F07 + PK-F08: Unit-Family Type Safety & Non-Kinetic Refusal
    // -------------------------------------------------------------------------
    @Test
    fun v12_unitFamilyTypeSafetyAndNonKineticRefusalContract() {
        // PK-F07: Intra-family mass exact conversion & addition
        val sum = DoseQuantity(500.0, DoseUnit.MCG) + DoseQuantity(0.5, DoseUnit.MG)
        assertEquals(DoseUnit.MCG, sum.unit)
        assertEquals(1000.0, sum.amount, 1e-12)
        assertEquals(1.0, sum.toCanonical(), 1e-12)
        assertEquals(5000.0, DoseQuantity(5.0, DoseUnit.G).toCanonical(), 1e-12)
        assertEquals(0.0005, DoseQuantity(500.0, DoseUnit.MCG).convertTo(DoseUnit.G).amount, 1e-12)

        // PK-F07: Cross-family arithmetic structurally rejected
        val iuErr = assertThrows(IllegalArgumentException::class.java) {
            DoseQuantity(200.0, DoseUnit.MG) + DoseQuantity(4000.0, DoseUnit.IU)
        }
        assertTrue(iuErr.message!!.contains("Illegal cross-family dose sum"))

        assertThrows(IllegalArgumentException::class.java) {
            DoseQuantity(100.0, DoseUnit.MG) + DoseQuantity(250.0, DoseUnit.ML)
        }

        // Cross-family mismatch into PkEngine rejected
        assertThrows(IllegalArgumentException::class.java) {
            PkEngine.evaluateCurve(
                compound = PkCompoundCatalog.CAFFEINE,
                doses = listOf(PkDoseInput("bad", "caffeine", DoseQuantity(2000.0, DoseUnit.IU), baseEpoch)),
                startEpochSec = baseEpoch,
                endEpochSec = baseEpoch + 3600L,
            )
        }

        // PK-F08: Tissue-stored & homeostatic compounds refuse exponential plasma decay (halfLifeHours == null)
        val nonKineticSpecs = listOf(
            PkCompoundCatalog.VITAMIN_D3,
            PkCompoundCatalog.OMEGA_3,
            PkCompoundCatalog.ELECTROLYTES_SODIUM,
            PkCompoundCatalog.MAGNESIUM_GLYCINATE,
            PkCompoundCatalog.MAGNESIUM_L_THREONATE,
        )
        for (spec in nonKineticSpecs) {
            assertNull("${spec.id} must have halfLifeHours == null", spec.halfLifeHours)
            val result = PkEngine.evaluateCurve(
                compound = spec,
                doses = listOf(PkDoseInput("d1", spec.id, spec.defaultDose, baseEpoch)),
                startEpochSec = baseEpoch,
                endEpochSec = baseEpoch + 86_400L,
            )
            assertTrue("${spec.id} must return NonKinetic", result is PkCurveResult.NonKinetic)
            val nk = result as PkCurveResult.NonKinetic
            assertNull("${spec.id} NonKinetic halfLifeHours must be null", nk.halfLifeHours)
            assertTrue(nk.reason.isNotBlank())
        }

        // PK-F08: Creatine returns SaturationTimeline (never 3h plasma decay)
        assertNull(PkCompoundCatalog.CREATINE_MONOHYDRATE.halfLifeHours)
        val creatineDoses = (0 until 28).map { d ->
            PkDoseInput(
                id = "cr_$d",
                compoundId = "creatine_monohydrate",
                quantity = DoseQuantity(5.0, DoseUnit.G),
                takenAtEpochSec = baseEpoch + d * 86_400L,
            )
        }
        val creatineResult = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CREATINE_MONOHYDRATE,
            doses = creatineDoses,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 27L * 86_400L,
        )
        assertTrue(creatineResult is PkCurveResult.SaturationTimeline)
        val sat = creatineResult as PkCurveResult.SaturationTimeline
        assertEquals(30, sat.estimatedWashoutDays)
        assertEquals(100.0, sat.currentSaturationPct, 1e-6)
    }
}
