package com.noop.ui.goose


import com.noop.ui.biohack.GooseJournalImpactInputs
import com.noop.ui.biohack.JournalImpactEvaluation
import com.noop.ui.biohack.JournalImpactRevision
import com.noop.ui.biohack.JournalImpactSelection
import com.noop.biohack.JournalBehaviorRow
import com.noop.core.CoreReaderScope
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Way-out behaviour proof, risk "Journal impact detail can go blank".
 *
 * Journal keys its impact evaluation and selection on its own `activeDate` (GooseActionFlows.kt:483-487, changed by
 * the day picker at :663). The detail screen rebuilds the key from the global `selectedDate`
 * (GooseRoot.kt:827 -> GooseJournalImpactDetailScreen.kt:215), and `evidence()` requires the anchors to match
 * (GooseJournalImpactInputs.kt:118-122). Pick another day in Journal, tap an impact row, and the detail shows
 * "Reopen this cohort" instead of the row the user tapped.
 *
 * Same fixture as GooseJournalImpactInputsTest.detailBindingCanTakeAnotherSelectionAfterSwitch.
 * Expected to FAIL on rc-h16 (`evidence` is null). Not run: written without a build.
 */
class WayOutJournalImpactAnchorProofTest {

    @Test fun aRowTappedOnAnotherJournalDayOpensInTheDetail() {
        val selectedDate = LocalDate.of(2040, 1, 1)
        val journalDay = selectedDate.minusDays(1)
        val dates = (0L..60L).map(journalDay.minusDays(60)::plusDays)
        val inputs = GooseJournalImpactInputs(
            mapOf("HRV (ms)" to dates.mapIndexed { i, date -> date to (i % 7).toDouble() }.toMap()),
            dates.mapIndexed { i, date -> JournalBehaviorRow(date, "habit", i % 2 == 0) },
            emptySet(), emptyMap(),
        )
        fun key(anchor: LocalDate) =
            JournalImpactRevision(anchor, "b", CoreReaderScope(1, "b", "same"), 1L, ZoneId.of("UTC"), 1L)

        val journalKey = key(journalDay)
        val evaluation = JournalImpactEvaluation(journalKey, inputs)
        val row = evaluation.rows.single()
        val selections = JournalImpactSelection()
        val id = selections.select(evaluation, journalKey, row.canonical, row.outcome)
        assertNotNull("Journal accepted the tap", id)

        // The detail screen's key: same strap, scope and revision, anchored on the global selected date.
        assertNotNull("the tapped row must open in the detail", selections.evidence(id, key(selectedDate)))
    }
}
