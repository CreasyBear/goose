package com.noop.ui.goose

import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.NoteCommitRequest
import com.noop.readmodel.QuickNoteRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuickNoteReviewTest {
    @get:Rule val files = TemporaryFolder()
    private val writes = mutableListOf<String>()
    private val note = "120 mg caffeine and 250 mcg BPC-157 left thigh, after dinner"
    private val request = QuickNoteRequest(
        1L, "live", 1L, 1_798_000_000L, "2026-12-22", "UTC", "draft", 1_798_000_000L, note, null,
    )

    @Before fun bind() {
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostJournalPathProvider = { files.root.resolve("synthetic.sqlite").path }
        FoodAdapter.runtimeCall = { op, _ ->
            when (op) {
                "food.search" -> """{"items":[]}"""
                "pk.catalog" -> """{"specs":[{"id":"caffeine","name":"Caffeine","unitFamily":"MASS","defaultRoute":"ORAL","defaultFormulation":"IMMEDIATE_RELEASE","model":{"halfLifeHours":5.5}}]}"""
                "biohack.doseWrite", "food.quick" -> { writes.add(op); null }
                else -> null
            }
        }
    }

    @After fun reset() = FoodAdapter.resetForTest()

    @Test fun mixedNoteKeepsTheRecognisedDoseButCannotSubmit() = runBlocking {
        val review = (FoodAdapter.quickNote(request) as Result.Ok).value
        assertEquals(note, review.note)
        assertEquals(listOf("Caffeine · 120 mg"), review.evidenceLabels)
        assertFalse(review.canSubmit)
        assertEquals(listOf("250 mcg BPC-157 left thigh", "after dinner"), review.unrecognised)
        assertTrue(writes.isEmpty())
    }

    @Test fun incompleteEditCannotCommitTheOldReviewOrItsRecognisedSubset() = runBlocking {
        val single = (FoodAdapter.quickNote(request.copy(text = "120 mg caffeine")) as Result.Ok).value
        assertTrue(single.canSubmit)
        val partial = (FoodAdapter.quickNote(request) as Result.Ok).value
        assertEquals(1, partial.itemIds.size)
        for (review in listOf(single, partial)) {
            val result = FoodAdapter.confirmNote(NoteCommitRequest(
                "live", 1L, request.dayISO, "UTC", "confirm", review.sourceRevision,
                requireNotNull(review.draftId), review.itemIds,
            ))
            assertEquals(emptyList<String>(), writes)
            assertEquals(Result.Err(CoreStoreError.Invalid), result)
        }
    }

    @Test fun unsupportedQuantitiesSitesAndTimesStayInReviewInOrder() = runBlocking {
        val cases = listOf(
            "caffeine 120 mg left thigh" to listOf("left thigh"),
            "120 mg caffeine after dinner" to listOf("after dinner"),
            "Gate oats 275 kcal at 19:30" to listOf("at 19:30"),
            "275 kcal Gate oats before bed" to listOf("before bed"),
            "0 g oats; 120 mg caffeine\n250 BPC-157 and 1 ml caffeine" to
                listOf("0 g oats", "250 BPC-157", "1 ml caffeine"),
        )
        for ((text, omitted) in cases) {
            val review = (FoodAdapter.quickNote(request.copy(text = text)) as Result.Ok).value
            assertEquals(1, review.itemIds.size)
            assertEquals(omitted, review.unrecognised)
            assertFalse(review.canSubmit)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun clearingTheFieldInvalidatesTheReviewAndSampleStillRefusesWrites() = runBlocking {
        val valid = request.copy(text = "120 mg caffeine")
        val live = (FoodAdapter.quickNote(valid) as Result.Ok).value
        val command = NoteCommitRequest(
            "live", 1L, valid.dayISO, "UTC", "single", live.sourceRevision, requireNotNull(live.draftId), live.itemIds,
        )
        val cleared = (FoodAdapter.quickNote(valid.copy(text = "")) as Result.Ok).value
        assertFalse(cleared.canSubmit)
        assertEquals(Result.Err(CoreStoreError.Invalid), FoodAdapter.confirmNote(command))
        val sample = (FoodAdapter.quickNote(valid.copy(sessionId = "sample")) as Result.Ok).value
        assertEquals(live.evidenceLabels, sample.evidenceLabels)
        assertEquals(Result.Err(CoreStoreError.Refused), FoodAdapter.confirmNote(command.copy(sessionId = "sample")))
        assertTrue(writes.isEmpty())
    }

    @Test fun completeReviewCanLogOnlyTheExplicitlyRetainedDose() = runBlocking {
        val review = (FoodAdapter.quickNote(request.copy(text = "275 kcal Gate oats and 120 mg caffeine")) as Result.Ok).value
        assertEquals(listOf("food", "dose"), review.itemKinds)
        assertTrue(review.canSubmit)
        assertTrue(review.unrecognised.isEmpty())
        val runtime = FoodAdapter.runtimeCall
        FoodAdapter.runtimeCall = { op, args ->
            if (op == "biohack.doseWrite") {
                writes.add(op)
                """{"ok":true,"changed":true,"journalRevision":12}"""
            } else runtime(op, args)
        }
        val command = NoteCommitRequest(
            "live", 1L, request.dayISO, "UTC", "retained", review.sourceRevision,
            requireNotNull(review.draftId), listOf(review.itemIds.last()),
        )
        val receipt = (FoodAdapter.confirmNote(command) as Result.Ok).value
        assertEquals(1, receipt.actionReceiptIds.size)
        assertEquals(listOf("biohack.doseWrite"), writes)
    }
}
