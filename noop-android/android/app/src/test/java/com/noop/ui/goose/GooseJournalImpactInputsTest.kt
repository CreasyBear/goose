package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseRoute
import com.noop.ui.JournalImpactItemUi
import com.noop.ui.JournalImpactUiReducer
import com.noop.ui.decodeRoute
import com.noop.ui.encodeRoute
import com.noop.ui.biohack.*
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.core.CoreRead
import java.time.LocalDate
import java.time.ZoneId
import com.noop.core.CoreReaderScope
import com.noop.core.CoreRuntime
import com.noop.data.JournalEntry
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCheckInDay
import com.noop.ui.mergeJournalEntries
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
        val item = JournalImpactUiReducer.mapRows(listOf(row)).single() as JournalImpactItemUi.ImpactRanked
        val obs = inputs.observations(row, row.canonical, row.outcome)
        assertEquals(item.nYes, obs.nYes)
        assertEquals(item.nNo, obs.nNo)
        assertEquals(item.lagLabel, JournalImpactUiReducer.lagLabel(obs.lagDays))
        assertEquals(item.effectDelta, obs.effectDelta!!, 1e-10)
        assertEquals(JournalImpactUiReducer.correction(row), item.correction)
        assertEquals(row.fdrSignificant, item.fdrSignificant)
        assertNotNull(item.balanceBadge)
        assertEquals(JournalImpactUiReducer.balanceBadge(row), item.balanceBadge)
        assertTrue(item.balanceBadge!!.endsWith("· observational"))
        assertFalse(item.balanceBadge!!.contains("N-of-1 Lab"))
        assertTrue(obs.observations.none { fever == it.behaviorDate || fever == it.outcomeDate })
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
        val route = GooseRoute.Drilldown(GooseDrilldownRoute.JournalEvidence(row.canonical, row.outcome), journalSelectionId = tapA)
        val restored = decodeRoute(encodeRoute(route)!!, emptyList()) as GooseRoute.Drilldown
        assertEquals(tapA, restored.journalSelectionId)
        val switchedBack = key("b", 3).copy(scopeGeneration = 3)
        assertNull(selections.evidence(restored.journalSelectionId, switchedBack))
        assertNull(selections.evidence(priorB, switchedBack))
        assertSame(a, selections.evidence(tapA, keyA)?.evaluation)
        repeat(16) { selections.select(b, keyB, row.canonical, row.outcome) }
        assertNull(selections.evidence(tapA, keyA))

    }
}
