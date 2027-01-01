package com.noop.ui.goose

import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.core.CoreRead
import com.noop.core.CoreReaderScope
import com.noop.core.CoreRuntime
import com.noop.corebridge.BehavioursAdapter
import com.noop.data.GooseJournalImpactInputs
import com.noop.data.JournalAnswer
import com.noop.data.JournalCheckInDay
import com.noop.data.JournalEntry
import com.noop.data.JournalImpactEvaluation
import com.noop.data.JournalImpactRevision
import com.noop.data.JournalImpactSelection
import com.noop.data.ReducedBehaviourImpact
import com.noop.data.ToolsAndMoreStore
import com.noop.data.countIsYes
import com.noop.data.formatImpactBalanceBadge
import com.noop.data.formatImpactCorrection
import com.noop.data.formatImpactLagLabel
import com.noop.data.resolveJournalSpellings
import com.noop.data.toImpactBehaviorRows
import com.noop.readmodel.BehaviourImpactRequest
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalCatalogItem
import com.noop.ui.mergeJournalEntries
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class GooseJournalImpactInputsTest {
    @Test fun capturingRevisionSuspendsCallerWhileWriterHoldsScope() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = async(Dispatchers.IO) {
            CoreRuntime.withReaderScope {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val capture = async(start = CoroutineStart.UNDISPATCHED) {
                JournalImpactRevision.capture(LocalDate.of(2040, 1, 1), "fixture")
            }
            assertFalse(capture.isCompleted)
            release.countDown()
            capture.await()
        } finally {
            release.countDown()
            writer.await()
        }
        Unit
    }

    @Test fun nativeSpellingWinsBothSortOrdersAndSkipTargetsItsExactKey() = runTest {
        val date = "2040-01-01"
        val tight = "Evening Walk?"
        val spaced = "Evening  walk?"
        for ((nativeKey, importKey) in listOf(tight to spaced, spaced to tight)) {
            val native = mutableListOf(JournalEntry(JOURNAL_DEVICE_ID, date, nativeKey, false))
            val imported = listOf(JournalEntry("my-whoop", date, importKey, true))
            fun resolved() = resolveJournalSpellings(mergeJournalEntries(imported, native))
            assertEquals(native.single(), resolved().single())
            val checkIn = JournalCheckInDay(date, { resolved().associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) } },
                { _, q, value ->
                    assertNull(value)
                    assertEquals(nativeKey, q)
                    native.removeAll { it.question == q }
                })
            val result = checkIn.update { setBooleanAnswer(tight, null, listOf(JournalCatalogItem(tight))) }
            assertFalse(result.writeFailed)
            assertEquals(mapOf(importKey to JournalAnswer(true)), result.answers)
        }
    }

    @Test fun impactDefersDuringAnIdentitySwitchAndDiscardsAnInterruptedRead() = runTest {
        val anchor = LocalDate.of(2040, 1, 1)
        val coherent = JournalImpactRevision(anchor, "b", CoreReaderScope(1, "b", ""), 2, ZoneId.of("UTC"), 1L)
        val mixed = coherent.copy(scope = coherent.scope.copy(activeDeviceId = "a"))
        val empty = GooseJournalImpactInputs(emptyMap(), emptyList(), emptySet(), emptyMap())
        var reads = 0
        assertNull(mixed.evaluateIfCurrent({ mixed }) { reads++; empty })
        assertEquals(0, reads)
        var live = coherent
        assertNull(coherent.evaluateIfCurrent({ live }) { reads++; live = mixed; empty })
        assertEquals(1, reads)
        assertNotNull(coherent.evaluateIfCurrent({ coherent }) { empty })
    }

    @Test fun baselineReadDoesNotExtendOutcomeWindowAndDetailMatchesList() {
        val anchor = LocalDate.of(2025, 1, 1)
        val start = anchor.minusDays(364)
        val dates = (0L..60L).map(start::plusDays)
        val rows = dates.drop(14).mapIndexed { i, d -> JournalBehaviorRow(d, "habit", i % 2 == 0) }
        val fever = dates[28]
        val inputs = GooseJournalImpactInputs.build(anchor, rows, setOf(fever)) { metric, from, to ->
            assertEquals(anchor, to)
            assertEquals(if (metric == CoreRead.Metric.Charge) start else start.minusDays(1), from)
            (listOf(from) + dates).associateWith { day ->
                (day.toEpochDay() % 5 + 10 * (day.toEpochDay() % 2)).toDouble()
            }
        }
        assertTrue(inputs.covariates.getValue(JournalCovariate.Hrv).containsKey(start.minusDays(1)))
        assertTrue(inputs.outcomes.values.none { start.minusDays(1) in it })
        val key = JournalImpactRevision(anchor, "synthetic", CoreReaderScope(1, "synthetic", ""), 3L, ZoneId.of("UTC"), 1L)
        val evaluated = JournalImpactEvaluation(key, inputs)
        val row = evaluated.rows.first()
        val selection = JournalImpactSelection()
        assertNull(selection.select(evaluated, key.copy(revision = 4L), row.canonical, row.outcome))
        assertNull(selection.select(evaluated, key.copy(anchor = anchor.plusDays(1)), row.canonical, row.outcome))
        val firstId = selection.select(evaluated, key, row.canonical, row.outcome)!!
        val second = evaluated.rows.first { it.outcome != row.outcome }
        val secondId = selection.select(evaluated, key, second.canonical, second.outcome)!!
        assertNotEquals(firstId, secondId)
        assertSame(second, selection.evidence(secondId, key)!!.row)
        assertSame(evaluated, selection.evidence(firstId, key)!!.evaluation)
        assertSame(row, selection.evidence(firstId, key)!!.row)
        val item = ToolsAndMoreStore.reduceBehaviourImpact(listOf(row)).single() as ReducedBehaviourImpact.Ranked
        val obs = inputs.observations(row, row.canonical, row.outcome)
        assertEquals(item.nYes, obs.nYes)
        assertEquals(item.nNo, obs.nNo)
        assertEquals(item.lagLabel, formatImpactLagLabel(obs.lagDays))
        assertEquals(item.effectDelta, obs.effectDelta!!, 1e-10)
        assertEquals(formatImpactCorrection(row.adjustedP, row.byRejected), item.correction)
        assertEquals(row.fdrSignificant, item.fdrSignificant)
        assertNotNull(item.balanceBadge)
        assertEquals(formatImpactBalanceBadge(row), item.balanceBadge)
        assertTrue(item.balanceBadge!!.endsWith("· observational"))
        assertFalse(item.balanceBadge!!.contains("N-of-1 Lab"))
        assertTrue(obs.observations.none { fever == it.behaviorDate || fever == it.outcomeDate })
    }

    /** BEHAVIOURS-041: none of something is a No, for a count saved now and for one saved as Yes with 0 before. */
    @Test fun aCountOfZeroIsANoDay() {
        assertFalse(countIsYes(0.0))
        assertTrue(countIsYes(1.0))
        fun row(day: String, yes: Boolean, count: Double?) = JournalEntry(JOURNAL_DEVICE_ID, day, "Alcohol", yes, numericValue = count)
        val rows = toImpactBehaviorRows(listOf(row("2025-01-01", true, 0.0), row("2025-01-02", true, 2.0), row("2025-01-03", true, null), row("2025-01-04", false, 0.0)))
        assertEquals(listOf(false, true, true, false), rows.sortedBy { it.date }.map { it.answeredYes })
    }

    @Test fun dailyNoteIsExcludedFromImpactEngineAndDoesNotInflateByFdrFamily() {
        val anchor = LocalDate.of(2025, 1, 1)
        val start = anchor.minusDays(364)
        val dates = (0L..60L).map(start::plusDays)
        val entries = dates.drop(14).flatMapIndexed { i, d ->
            listOf(
                JournalEntry(JOURNAL_DEVICE_ID, d.toString(), "Did you take magnesium?", i % 2 == 0),
                JournalEntry(JOURNAL_DEVICE_ID, d.toString(), DAILY_NOTE_CANONICAL, i % 2 == 0, notes = "2 coffees before noon"),
                JournalEntry(JOURNAL_DEVICE_ID, d.toString(), "  DAILY\u00a0 note \n", i % 2 == 1, notes = "variant casing"),
            )
        }

        val filtered = toImpactBehaviorRows(entries)
        assertTrue(filtered.isNotEmpty())
        assertTrue(filtered.none { it.canonical.contains("daily note") })

        val readMetric: (CoreRead.Metric, LocalDate, LocalDate) -> Map<LocalDate, Double> = { _, from, _ ->
            (listOf(from) + dates).associateWith { day ->
                (day.toEpochDay() % 5 + 10 * (day.toEpochDay() % 2)).toDouble()
            }
        }

        val baseRows = dates.drop(14).mapIndexed { i, d -> JournalBehaviorRow(d, "did you take magnesium?", i % 2 == 0, "Did you take magnesium?") }
        val withDailyNoteRows = baseRows + dates.drop(14).mapIndexed { i, d ->
            JournalBehaviorRow(d, "daily note", i % 2 == 0, DAILY_NOTE_CANONICAL)
        }

        val baseEval = GooseJournalImpactInputs.build(anchor, baseRows, emptySet(), readMetric).evaluate()
        val noteEval = GooseJournalImpactInputs.build(anchor, withDailyNoteRows, emptySet(), readMetric).evaluate()

        assertTrue(noteEval.none { it.canonical.contains("daily note") })
        assertEquals(baseEval.size, noteEval.size)
        assertEquals(baseEval.map { it.outcome to it.adjustedP }, noteEval.map { it.outcome to it.adjustedP })
    }
    @Test fun detailBindingCanTakeAnotherSelectionAfterSwitch() {
        val anchor = LocalDate.of(2040, 1, 1)
        val dates = (0L..60L).map(anchor.minusDays(60)::plusDays)
        val inputs = GooseJournalImpactInputs(
            mapOf("HRV (ms)" to dates.mapIndexed { i, date -> date to (i % 7).toDouble() }.toMap()),
            dates.mapIndexed { i, date -> JournalBehaviorRow(date, "habit", i % 2 == 0) },
            emptySet(), emptyMap(),
        )
        fun key(strap: String, revision: Long) =
            JournalImpactRevision(anchor, strap, CoreReaderScope(1, strap, "same"), revision, ZoneId.of("UTC"), 1L)
        val keyB = key("b", 1)
        val keyA = key("a", 2)
        val b = JournalImpactEvaluation(keyB, inputs)
        val a = JournalImpactEvaluation(keyA, inputs)
        val row = a.rows.single()
        val selections = JournalImpactSelection()
        val priorB = selections.select(b, keyB, row.canonical, row.outcome)!!
        assertSame(b, selections.evidence(priorB, keyB)?.evaluation)
        val tapA = selections.select(a, keyA, row.canonical, row.outcome)!!
        val route = GooseRoute.JournalEvidence(row.canonical, row.outcome, journalSelectionId = tapA)
        val restored = decodeRoute(encodeRoute(route)!!, emptyList()) as GooseRoute.JournalEvidence
        assertEquals(tapA, restored.journalSelectionId)
        val switchedBack = key("b", 3).copy(scopeGeneration = 3)
        assertNull(selections.evidence(restored.journalSelectionId, switchedBack))
        assertNull(selections.evidence(priorB, switchedBack))
        assertSame(a, selections.evidence(tapA, keyA)?.evaluation)
        repeat(16) { selections.select(b, keyB, row.canonical, row.outcome) }
        assertNull(selections.evidence(tapA, keyA))
    }

    @Test fun followingWakeWinsOverStrongerSameDayAndSecondDaySignals() {
        val anchor = LocalDate.of(2026, 12, 22)
        val question = "breakfast"
        val outcome = "HRV (ms)"
        val dates = (0L..19L).map { anchor.minusDays(80 - 4 * it) }
        val rows = dates.mapIndexed { index, date -> JournalBehaviorRow(date, question, index % 2 == 0) }
        val values = buildMap {
            for (offset in 1L..10L) put(dates.first().minusDays(offset), 60.0)
            for ((index, date) in dates.withIndex()) {
                val yes = index % 2 == 0
                put(date, if (yes) 95.0 else 25.0)
                put(date.plusDays(1), (if (yes) 54.0 else 66.0) + index % 3)
                put(date.plusDays(2), if (yes) 95.0 else 25.0)
                put(date.plusDays(3), 60.0)
            }
        }
        val inputs = GooseJournalImpactInputs(mapOf(outcome to values), rows, emptySet(), emptyMap())
        val strongest = JournalImpactEngine.evaluate(inputs.outcomes, rows).single()
        assertTrue(strongest.lagDays in setOf(0, 2) && strongest.effectDelta!! > 0)
        val expected = inputs.evaluate().single()
        assertEquals(1, expected.lagDays)
        assertTrue(expected.effectDelta!! < 0)
        val request = BehaviourImpactRequest(1, "synthetic", 1, 0, anchor.toString(), "Australia/Perth",
            question, outcome, 2, emptyList())
        fun project(readings: Map<LocalDate, Double>, excluded: Set<String> = emptySet()) =
            BehavioursAdapter.computeImpactProjectionPure(
                request, outcome, rows.map { Triple(it.date.toString(), question, it.answeredYes!!) },
                readings.mapKeys { it.key.toString() } + (anchor.plusDays(1).toString() to 80.0), excluded,
            )
        val actual = project(values)
        assertEquals(1, actual.lagDays)
        assertEquals(10, actual.exposed)
        assertEquals(10, actual.comparison)
        assertEquals(expected.nYes, actual.exposed)
        assertEquals(expected.nNo, actual.comparison)
        assertEquals(expected.effectDelta, actual.effect)
        assertEquals(expected.ciLow, actual.lower)
        assertEquals(expected.ciHigh, actual.upper)
        assertEquals(expected.adjustedP, actual.adjustedP)
        val item = ToolsAndMoreStore.reduceBehaviourImpact(actual) as ReducedBehaviourImpact.Ranked
        assertEquals("next morning", item.lagLabel)
        assertEquals(expected.fdrSignificant, item.fdrSignificant)
        assertEquals(listOf(expected), ToolsAndMoreStore.extractPromotableJournalFindings(listOf(strongest, expected)))
        val missingNo = project(values - dates.last().plusDays(1))
        assertEquals(10, missingNo.exposed)
        assertEquals(9, missingNo.comparison)
        assertNull(missingNo.effect)
        assertFalse(missingNo.trialEligible)
        for (day in listOf(dates.first(), dates.first().plusDays(1))) {
            val excluded = project(values, setOf(day.toString()))
            assertEquals(9, excluded.exposed)
            assertEquals(10, excluded.comparison)
            assertEquals(1, excluded.excluded)
            assertNull(excluded.effect)
            assertFalse(excluded.trialEligible)
        }
    }

    /** DC-P3FBW-550: source switch mid-cohort-read discards stale results; 9 vs 10 observations per arm gates disclosure & CI. */
    @Test fun sourceSwitchDuringCohortReadDiscardsStaleAndNineVersusTenPerArmGatesEffectDisclosure() = runTest {
        val anchor = LocalDate.of(2026, 12, 22)
        val initialRev = JournalImpactRevision(anchor, "strap-a", CoreReaderScope(1L, "strap-a", ""), 10L, ZoneId.of("Australia/Perth"), 1L)
        val switchedSource = initialRev.copy(
            strap = "strap-b",
            scope = CoreReaderScope(2L, "strap-b", ""),
            scopeGeneration = 2L,
        )
        var liveRev = initialRev
        val syntheticInputs = GooseJournalImpactInputs(emptyMap(), emptyList(), emptySet(), emptyMap())
        val discarded = initialRev.evaluateIfCurrent({ liveRev }) {
            liveRev = switchedSource
            syntheticInputs
        }
        assertNull("Cohort read interrupted by source/generation switch must be discarded", discarded)

        val request = BehaviourImpactRequest(
            generation = 2L,
            sessionId = "strap-b",
            sourceRevision = 11L,
            nowSec = 1_798_000_000L,
            dayISO = anchor.toString(),
            zoneID = "Australia/Perth",
            questionId = "Did you take magnesium?",
            outcome = "HRV (ms)",
            lagDays = 1,
            cohortIds = emptyList(),
        )

        // Build deterministic nights: 1 fever-excluded day + 10 Yes days (~72 ms next morning) + 10 No days (~58 ms next morning).
        val start = LocalDate.of(2026, 11, 1)
        val feverDay = start.toString()
        val entries9 = buildList {
            add(Triple(feverDay, "Did you take magnesium?", true))
            for (i in 1..9) add(Triple(start.plusDays(i.toLong()).toString(), "Did you take magnesium?", true))
            for (i in 11..20) add(Triple(start.plusDays(i.toLong()).toString(), "Did you take magnesium?", false))
        }
        val outcomes = buildMap {
            // Unanswered baseline days let the engine admit the first measured pair.
            for (i in 1L..20L) put(start.minusDays(i).toString(), 58.0)
            for (i in 0..25) {
                val d = start.plusDays(i.toLong())
                val nextDay = d.plusDays(1).toString()
                val hrv = if (i <= 10) 72.0 + (i % 3) else 58.0 + (i % 3)
                put(nextDay, hrv)
            }
        }

        val atNine = BehavioursAdapter.computeImpactProjectionPure(
            request = request,
            source = "HRV (ms)",
            entries = entries9,
            outcomeByDay = outcomes,
            excludedDays = setOf(feverDay),
        )
        assertEquals(9, atNine.exposed)
        assertEquals(10, atNine.comparison)
        assertEquals(1, atNine.excluded)
        assertEquals("building", atNine.disclosure)
        assertNull("Below 10 nights per arm must withhold point effect", atNine.effect)
        assertNull("Below 10 nights per arm must withhold lower CI", atNine.lower)
        assertNull("Below 10 nights per arm must withhold upper CI", atNine.upper)
        assertNull(atNine.adjustedP)
        assertFalse(atNine.trialEligible)
        val reducedNine = ToolsAndMoreStore.reduceBehaviourImpact(atNine) as ReducedBehaviourImpact.Building
        assertEquals(9, reducedNine.minGroupCount)
        assertEquals(10, reducedNine.target)

        // Adding the 10th valid Yes observation unlocks ranked effect, 95% CI, adjusted p, and trial eligibility.
        val entries10 = entries9 + Triple(start.plusDays(10L).toString(), "Did you take magnesium?", true)
        val atTen = BehavioursAdapter.computeImpactProjectionPure(
            request = request,
            source = "HRV (ms)",
            entries = entries10,
            outcomeByDay = outcomes,
            excludedDays = setOf(feverDay),
        )
        assertEquals(10, atTen.exposed)
        assertEquals(10, atTen.comparison)
        assertEquals(1, atTen.excluded)
        assertEquals("verified", atTen.disclosure)
        assertNotNull(atTen.effect)
        assertTrue(atTen.effect!! > 12.0)
        assertNotNull(atTen.lower)
        assertTrue(atTen.lower!! > 0.0)
        assertNotNull(atTen.upper)
        assertEquals(0.95, atTen.confidence!!, 1e-9)
        assertTrue(atTen.adjustedP!! < 0.05)
        assertTrue(atTen.trialEligible)
        val reducedTen = ToolsAndMoreStore.reduceBehaviourImpact(atTen) as ReducedBehaviourImpact.Ranked
        assertEquals(10, reducedTen.nYes)
        assertEquals(10, reducedTen.nNo)
        assertTrue(reducedTen.excludesZero)
        assertTrue(reducedTen.isPositiveForOutcome)
    }
}
