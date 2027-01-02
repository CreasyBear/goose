package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class JournalImpactEngineTest {

    @Test fun positiveIntervalCanPassBhAndFailBy() {
        val days = (0L..100).map(LocalDate.of(2024, 1, 1)::plusDays)
        val rng = Random(15)
        val rows = days.drop(20).map { JournalBehaviorRow(it, "habit", rng.nextBoolean()) }
        val yes = rows.filter { it.answeredYes == true }.map { it.date }.toSet()
        val series = days.associateWith { rng.nextDouble() + if (it in yes) .12 else 0.0 }
        val row = JournalImpactEngine.evaluate(mapOf("outcome" to series), rows, bootstrapIterations = 500).single()
        val byAdjusted = row.adjustedP!!
        assertTrue(row.ciLow!! > 0)
        val family = (0..2).map { lag ->
            val observations = JournalImpactEngine.extractObservations(series, rows, "habit", "outcome", lag).observations
            val (on, off) = observations.partition { it.answeredYes }
            JournalImpactEngine.neweyWestStudentT(
                on.map { it.behaviorDate to it.residualValue }, off.map { it.behaviorDate to it.residualValue },
            ).second
        }
        assertTrue(FalseDiscoveryRate.rejected(family, .10)[row.lagDays])
        assertEquals(.15199122153327888, byAdjusted, 1e-10)
        assertFalse(row.byRejected)
        assertFalse(row.fdrSignificant)
    }

    @Test fun fullFamilyCorrectionAndBalanceMatchSelectedCohort() {
        val start = LocalDate.of(2024, 1, 1)
        val rng = Random(48)
        val days = (0L..99).map(start::plusDays)
        val outcomes = listOf("a", "b").associateWith { days.associateWith { rng.nextDouble() } }
        val rows = listOf("x", "y").flatMap { key ->
            days.drop(20).map { JournalBehaviorRow(it, key, rng.nextBoolean()) }
        }
        val fever = setOf(days[50])
        val prior = days.filterIndexed { i, _ -> i % 4 != 0 }.associateWith { rng.nextDouble() }
        val unadjusted = JournalImpactEngine.evaluate(outcomes, rows, fever, bootstrapIterations = 50)
        val evaluated = JournalImpactEngine.evaluate(outcomes, rows, fever, bootstrapIterations = 50,
            covariates = mapOf(JournalCovariate.Hrv to prior))
        val family = buildMap {
            for ((name, series) in outcomes) for (key in listOf("x", "y")) for (lag in 0..2) {
                val obs = JournalImpactEngine.extractObservations(series, rows, key, name, lag, fever).observations
                val (yes, no) = obs.partition { it.answeredYes }
                put(Triple(name, key, lag), JournalImpactEngine.neweyWestStudentT(
                    yes.map { it.behaviorDate to it.residualValue }, no.map { it.behaviorDate to it.residualValue },
                ).second)
            }
        }
        val adjusted = FalseDiscoveryRate.adjusted(family.values.toList())
        val harmonic = (1..12).sumOf { 1.0 / it }
        for ((row, baseline) in evaluated.zip(unadjusted)) {
            assertEquals(baseline, row.copy(balance = baseline.balance))
            val index = family.keys.indexOf(Triple(row.outcome, row.canonical, row.lagDays))
            assertEquals(minOf(1.0, harmonic * adjusted[index]), row.adjustedP!!, 1e-12)
            val obs = JournalImpactEngine.extractObservations(outcomes.getValue(row.outcome), rows,
                row.canonical, row.outcome, row.lagDays, fever).observations
            val measure = row.balance.measures.single { it.covariate == JournalCovariate.Hrv }
            assertEquals(obs.count { it.answeredYes && it.behaviorDate.minusDays(1) in prior }, measure.yesCovered)
            assertEquals(obs.count { !it.answeredYes && it.behaviorDate.minusDays(1) in prior }, measure.noCovered)
        }
    }

    @Test
    fun synthetic1000DayDriftAndFeverPlaceboProduceZeroFalsePositives() {
        val start = LocalDate.of(2023, 1, 1)
        val totalDays = 1000
        val rng = Random(202601L)

        // Fever episodes: 4 multi-day illness bouts that drop HRV sharply (-22 ms)
        val feverDays = buildSet {
            for (episodeStart in listOf(180, 410, 670, 860)) {
                for (k in 0 until 4) add(start.plusDays((episodeStart + k).toLong()))
            }
        }

        val hrvByDate = LinkedHashMap<LocalDate, Double>(totalDays)
        val rhrByDate = LinkedHashMap<LocalDate, Double>(totalDays)
        val journalRows = ArrayList<JournalBehaviorRow>()

        // AR(1) autocorrelated noise + strong secular drift (-10 ms/yr) + seasonal wave
        var arNoise = 0.0
        for (i in 0 until totalDays) {
            val d = start.plusDays(i.toLong())
            val drift = -10.0 * (i / 365.0)
            val seasonal = 3.0 * sin(2.0 * PI * i / 365.0)
            val eps = (rng.nextDouble() - 0.5) * 6.0
            arNoise = 0.35 * arNoise + eps
            val feverShock = if (d in feverDays) -22.0 else 0.0
            hrvByDate[d] = 75.0 + drift + seasonal + arNoise + feverShock
            rhrByDate[d] = 52.0 + 1.5 * (i / 365.0) - 0.1 * arNoise + if (d in feverDays) 9.0 else 0.0

            // Placebo 1: logged mostly late in the 1,000-day series (strong drift confounding if naive!)
            if (i >= 60) {
                val p1Yes = if (i > 650) rng.nextDouble() < 0.75 else rng.nextDouble() < 0.15
                journalRows.add(JournalBehaviorRow(d, "placebo_drifting", p1Yes, "Placebo Drift"))
            }
            // Placebo 2: heavily co-logged on fever days (strong fever confounding if not excluded!)
            if (i >= 60 && (d in feverDays || i % 3 == 0)) {
                val p2Yes = d in feverDays || rng.nextDouble() < 0.25
                journalRows.add(JournalBehaviorRow(d, "placebo_fever_confounded", p2Yes, "Placebo Fever"))
            }
            // Placebo 3: pure random 50/50 habit with zero true effect
            if (i >= 60 && i % 2 == 0) {
                journalRows.add(JournalBehaviorRow(d, "placebo_random", rng.nextBoolean(), "Placebo Random"))
            }
        }

        val results = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("hrv" to hrvByDate, "rhr" to rhrByDate),
            journalRows = journalRows,
            feverDays = feverDays,
            seed = 777L,
        )

        val falsePositives = results.count { it.fdrSignificant }
        assertEquals("Expected 0 FDR-significant false positives under -10 ms/yr drift + fever confounders", 0, falsePositives)
        val feverRow = results.first { it.canonical == "placebo_fever_confounded" && it.outcome == "hrv" }
        assertTrue("Fever days must be explicitly excluded and counted", feverRow.feverDaysExcluded >= feverDays.size)
    }

    @Test
    fun wearGap45DaysProducesZeroFalsePositivesViaHonestAbstention() {
        val start = LocalDate.of(2024, 1, 1)
        val rng = Random(9090L)
        val hrvByDate = LinkedHashMap<LocalDate, Double>()
        val journalRows = ArrayList<JournalBehaviorRow>()

        // Days 0..149: baseline HRV ~65 ms; Days 150..194: 45-day wear gap (no readings!);
        // Days 195..220: resumed wear with a regime shift to ~77 ms (+12 ms jump across the wear gap).
        for (i in 0 until 150) {
            val d = start.plusDays(i.toLong())
            val noise = (rng.nextDouble() - 0.5) * 3.0
            hrvByDate[d] = 65.0 + noise
            if (i in 40 until 140) {
                journalRows.add(JournalBehaviorRow(d, "post_gap_placebo", false, "Post-Gap Placebo"))
            }
        }
        // 45-day wear gap: indices 150..194 omitted completely.
        // Immediately upon resuming wear (days 195..206), user logs a placebo habit Yes every day.
        // Because active days are excluded from cal_day_ex_active and the 45-day gap blocks pre-gap
        // leakage, every post-gap active day honestly abstains -> 0 false positives!
        for (i in 195 until 215) {
            val d = start.plusDays(i.toLong())
            val noise = (rng.nextDouble() - 0.5) * 3.0
            hrvByDate[d] = 77.0 + noise
            if (i in 195 until 207) {
                journalRows.add(JournalBehaviorRow(d, "post_gap_placebo", true, "Post-Gap Placebo"))
            }
        }

        // Verify detrending explicitly abstains right after the 45-day wear gap
        val dated = hrvByDate.entries.map { DatedMetric(it.key.toString(), it.value) }
        val detrended = BlockBootstrapStats.detrendCausalTrailingMedian(dated)
        val firstPostGap = detrended.first { it.date == start.plusDays(195).toString() }
        assertTrue("First day after 45-day wear gap must abstain", firstPostGap.abstained)
        val sixthPostGap = detrended.first { it.date == start.plusDays(201).toString() }
        assertTrue("Day +6 after 45-day wear gap (<7 post-gap prior days) must abstain", sixthPostGap.abstained)
        val seventhPostGap = detrended.first { it.date == start.plusDays(202).toString() }
        assertFalse("Day +7 after 45-day wear gap (>=7 post-gap prior days) resumes cleanly", seventhPostGap.abstained)

        val rows = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("hrv" to hrvByDate),
            journalRows = journalRows,
            feverDays = emptySet(),
            seed = 1234L,
        )
        assertTrue(
            "45-day wear gap regime shift must produce 0 FDR-significant false positives",
            rows.none { it.fdrSignificant },
        )
    }

    @Test
    fun detectsTrueNegative8MsHabitGatesBelow10AsBuildingAndAppliesByFdr() {
        val start = LocalDate.of(2025, 1, 1)
        val rng = Random(5150L)
        val hrvByDate = LinkedHashMap<LocalDate, Double>()
        val journalRows = ArrayList<JournalBehaviorRow>()

        val trueHabitDays = HashSet<LocalDate>()
        for (i in 50 until 260) {
            if (i % 5 == 0) trueHabitDays.add(start.plusDays(i.toLong()))
        }

        for (i in 0 until 270) {
            val d = start.plusDays(i.toLong())
            val drift = -10.0 * (i / 365.0)
            val noise = (rng.nextDouble() - 0.5) * 4.0
            // True -8 ms effect on next morning (lag +1)
            val effect = if (d.minusDays(1) in trueHabitDays) -8.0 else 0.0
            hrvByDate[d] = 72.0 + drift + noise + effect

            if (i in 50 until 260) {
                // Full habit: >= 40 Yes days and >= 150 No days
                journalRows.add(JournalBehaviorRow(d, "late_alcohol", d in trueHabitDays, "Late Alcohol"))

                // Sparse habit: only 6 Yes days (< 10 gate!) -> must emit Building with effectDelta == null
                if (i in 60 until 66) {
                    journalRows.add(JournalBehaviorRow(d, "sparse_habit", true, "Sparse Habit"))
                } else if (i in 66 until 90) {
                    journalRows.add(JournalBehaviorRow(d, "sparse_habit", false, "Sparse Habit"))
                }

                // Unlogged days (answeredYes == null) must be dropped, never counted as No
                if (i in 100 until 130) {
                    journalRows.add(JournalBehaviorRow(d, "unlogged_only", null, "Unlogged Only"))
                }

                // Additional null decoys to exercise multi-behavior BY-FDR family adjustment
                for (decoy in 1..4) {
                    if ((i + decoy) % 2 == 0) {
                        journalRows.add(
                            JournalBehaviorRow(d, "decoy_$decoy", rng.nextBoolean(), "Decoy $decoy"),
                        )
                    }
                }
            }
        }

        val rows = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("hrv" to hrvByDate),
            journalRows = journalRows,
            feverDays = emptySet(),
            seed = 42L,
        )

        // 1. True -8 ms habit is detected cleanly at lag +1 and passes BY-FDR
        val trueRow = rows.firstOrNull { it.canonical == "late_alcohol" }
        assertNotNull(trueRow)
        assertEquals(JournalImpactStatus.Ranked, trueRow!!.status)
        assertEquals(1, trueRow.lagDays)
        assertNotNull(trueRow.effectDelta)
        assertEquals(-8.0, trueRow.effectDelta!!, 2.0)
        assertTrue("95% CI should exclude zero: [${trueRow.ciLow}, ${trueRow.ciHigh}]", trueRow.excludesZero)
        assertTrue("True -8 ms habit must pass BY-FDR at q=0.10", trueRow.fdrSignificant)
        assertNotNull(trueRow.adjustedP)
        assertTrue("Adjusted BY q-value must be >= raw p-value", trueRow.adjustedP!! >= trueRow.pValue!!)

        // 2. Sparse habit (nYes = 6 < 10) emits Building(6, nNo, target = 10) with effectDelta == null
        val sparseRow = rows.firstOrNull { it.canonical == "sparse_habit" }
        assertNotNull(sparseRow)
        assertNull("Below-10 habit must NOT emit effectDelta", sparseRow!!.effectDelta)
        assertNull(sparseRow.ciLow)
        assertNull(sparseRow.ciHigh)
        assertFalse(sparseRow.excludesZero)
        assertFalse(sparseRow.fdrSignificant)
        assertTrue(sparseRow.status is JournalImpactStatus.Building)
        val building = sparseRow.status as JournalImpactStatus.Building
        assertEquals(6, building.nYes)
        assertEquals(10, building.target)

        // 3. Unlogged-only behavior yields no row
        assertNull(rows.firstOrNull { it.canonical == "unlogged_only" })

        // 4. Null decoys do not pass BY-FDR
        val decoyFps = rows.filter { it.canonical.startsWith("decoy_") && it.fdrSignificant }
        assertEquals("Null decoys should not survive BY-FDR", 0, decoyFps.size)
    }
}
