package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseTrainingSessionResolverTest {

    private fun fixture(name: String): String =
        javaClass.getResource("/training/$name.json")!!.readText()

    @Test
    fun sportKeyMirrorsStrandCoreCamelCaseAndDetectedNormalization() {
        assertEquals("strengthtraining", GooseTrainingSessionResolver.sportKey("Strength Training"))
        assertEquals(
            "traditionalstrengthtraining",
            GooseTrainingSessionResolver.sportKey("TraditionalStrengthTraining"),
        )
        assertEquals(
            "traditionalstrengthtraining",
            GooseTrainingSessionResolver.sportKey("Traditional Strength Training"),
        )
        assertEquals("activity", GooseTrainingSessionResolver.sportKey("detected"))
        assertEquals("activity", GooseTrainingSessionResolver.sportKey("Activity"))
        assertEquals("cycling", GooseTrainingSessionResolver.sportKey("Cycling"))
        assertEquals("hiit", GooseTrainingSessionResolver.sportKey("HIIT"))
    }

    @Test
    fun candidateSessionIdsMatchSwiftCoreStrengthAndCardioGoldenEnvelopes() {
        val strengthSession = CoreTrainingSession.parse(fixture("session-strength"))!!
        val strengthRow = WorkoutRow(
            deviceId = "strap-1",
            startTs = 1793016000L,
            endTs = 1793019600L,
            sport = "Strength Training",
            source = "gym-noop",
            durationS = 3600.0,
        )
        val strengthCandidates = GooseTrainingSessionResolver.candidateSessionIds(strengthRow)
        assertEquals(strengthSession.canonicalId, strengthCandidates.first())
        assertTrue(strengthCandidates.none { it.contains("strap-1:1793016000:") })

        val cardioReport = CoreTrainingReports.parseCardio(fixture("cardio"))!!
        val expectedCardioId = cardioReport.sessions.first().id
        val cardioRow = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1793005200L,
            endTs = 1793008800L,
            sport = "Cycling",
            source = "manual",
            durationS = 3600.0,
        )
        val cardioCandidates = GooseTrainingSessionResolver.candidateSessionIds(cardioRow)
        assertEquals(expectedCardioId, cardioCandidates.first())
        assertEquals(
            expectedCardioId,
            GooseTrainingSessionResolver.manualEnvelopeId(1793005200L, "Cycling"),
        )
    }

    @Test
    fun candidateSessionIdsIncludeOverlappingHevyLoggedSessionIdsAt80PercentThreshold() {
        val strengthReport = CoreTrainingReports.parseStrength(fixture("strength"))!!
        // Room holds a slightly shifted manual/lifting wrapper [1793005500..1793008800] (3300s)
        // overlapping bench-0 [1793005200..1793008800] (3600s) by 100% of shorter span (>= 0.80).
        val overlappingRow = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1793005500L,
            endTs = 1793008800L,
            sport = "TraditionalStrengthTraining",
            source = "lifting",
            durationS = 3300.0,
        )
        val candidates = GooseTrainingSessionResolver.candidateSessionIds(
            workout = overlappingRow,
            recentStrengthSessions = strengthReport.recentSessions,
        )
        assertEquals("session|lifting|1793005500|traditionalstrengthtraining", candidates[0])
        assertTrue("Expected bench-0 in candidates: $candidates", "bench-0" in candidates)
        assertTrue("Expected detail|bench-0 in candidates: $candidates", "detail|bench-0" in candidates)
        assertFalse("Earlier non-overlapping bench-1 must not match", "bench-1" in candidates)

        // 50% overlap (< 0.80) must NOT link to bench-0
        val weakOverlapRow = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1793007000L,
            endTs = 1793010600L,
            sport = "Strength Training",
            source = "lifting",
            durationS = 3600.0,
        )
        val weakCandidates = GooseTrainingSessionResolver.candidateSessionIds(
            workout = weakOverlapRow,
            recentStrengthSessions = strengthReport.recentSessions,
        )
        assertFalse("50% overlap must not resolve bench-0", "bench-0" in weakCandidates)
    }

    @Test
    fun r2_m1_sequenceManualSaveAndRateCommitsBeforeRatingAndDismissesAfter() {
        val events = ArrayList<String>()
        var persisted = false
        val manualRow = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1793005200L,
            endTs = 1793008800L,
            sport = "TraditionalStrengthTraining",
            source = "manual",
            durationS = 3600.0,
        )

        kotlinx.coroutines.runBlocking {
            GooseTrainingSessionResolver.sequenceManualSaveAndRate(
                workout = manualRow,
                selectedRpe = 8,
                coreAvailable = true,
                persistWorkout = {
                    events.add("persist")
                    persisted = true
                },
                readDismissedSpans = {
                    assertTrue("Workout must be persisted before reading dismissed spans", persisted)
                    events.add("readDismissed")
                    listOf("100:200")
                },
                rateSession = { sessionId, rpe, dismissed ->
                    assertTrue("Workout must be persisted in sqlite before rating RPE", persisted)
                    assertEquals("session|manual|1793005200|traditionalstrengthtraining", sessionId)
                    assertEquals(8.0, rpe, 1e-6)
                    assertEquals(listOf("100:200"), dismissed)
                    events.add("rate")
                },
            )
            events.add("dismiss")
        }
        assertEquals(listOf("persist", "readDismissed", "rate", "dismiss"), events)

        // When selectedRpe == null, persist still completes before dismiss and rateSession is skipped
        val unsetEvents = ArrayList<String>()
        kotlinx.coroutines.runBlocking {
            GooseTrainingSessionResolver.sequenceManualSaveAndRate(
                workout = manualRow,
                selectedRpe = null,
                coreAvailable = true,
                persistWorkout = { unsetEvents.add("persist") },
                rateSession = { _, _, _ -> unsetEvents.add("rate") },
            )
            unsetEvents.add("dismiss")
        }
        assertEquals(listOf("persist", "dismiss"), unsetEvents)
    }
}
