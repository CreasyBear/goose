package com.noop.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Documents are emitted by Swift CoreTrainingLibraryTests, including the imported/native record merge. */
class CoreTrainingLibraryTest {
    private fun fixture(name: String): String = javaClass.getResource("/training/$name.json")!!.readText()

    @Test fun catalogAndDetailKeepTheirCoreIdentityAndProvenance() {
        val catalog = CoreTrainingLibrary.parseCatalog(fixture("library"))!!
        val row = catalog.exercises.single()
        val detail = CoreTrainingLibrary.parseDetail(fixture("exercise-detail"))!!
        assertEquals(row.id, detail.exercise.id)
        assertTrue(row.id.startsWith("user:"))
        assertEquals("Bench press", row.title)
        assertEquals("user", row.source)
        assertEquals("chest", row.region)
        assertEquals(listOf("chest"), row.primary)
        assertEquals(listOf("barbell"), row.equipment)
        assertTrue(row.matchingMuscles.contains("triceps"))
        assertEquals(listOf("Keep a stable setup."), detail.instructions)
        assertEquals(2, detail.records.sessions)
        assertEquals(85.0, detail.records.heaviestKg!!, 0.0)
        assertNotNull(detail.records.estimatedOneRepMaxKg)
        assertEquals(listOf(true, false), detail.recent.map { it.isNative })
        assertEquals(listOf(1, 1), detail.recent.map { it.workingSets })
        assertFalse(detail.hasDraft)
    }

    @Test fun everyCoreMeasurementKindIsPresentInCatalog() {
        val catalog = CoreTrainingLibrary.parseCatalog(fixture("library"))!!
        assertEquals(
            setOf("weight_reps", "bodyweight_reps", "weighted_bodyweight", "assisted_bodyweight", "repetitions", "duration", "distance_duration", "weight_duration", "distance_weight"),
            catalog.modes.toSet(),
        )
    }

    @Test fun draftKeepsDurationDistanceAndEachSideWithoutFallingBackToGenericReps() {
        val draft = CoreTraining.parseDraft(fixture("library-draft"))!!
        val timed = draft.exercises.first().sets.first()
        assertEquals(75, timed.durationS)
        assertEquals(250.5, timed.distanceM!!, 0.0)
        assertTrue(timed.done)
        val sides = draft.exercises.last().sets.first()
        assertEquals(8, sides.leftReps)
        assertEquals(6, sides.rightReps)
        assertNull(sides.reps)
    }

    @Test fun draftCarriesEachSetsEffortRating() {
        val json = """{"id":"d","title":"T","startedAt":1,"exercises":[{"id":"e","exerciseId":"x","restSeconds":90,"sets":[
            {"id":"a","index":0,"phase":"working","isCompleted":true,"effort":{"scale":"rir","value":1.5}},
            {"id":"b","index":1,"phase":"working","isCompleted":false}]}]}"""
        val sets = CoreTraining.parseDraft(json)!!.exercises.single().sets
        assertEquals("rir", sets[0].effortScale)
        assertEquals(1.5, sets[0].effortValue!!, 0.0)
        assertNull(sets[1].effortScale)
        assertNull(sets[1].effortValue)
    }

    /** The finish now carries WHY, so a workout whose sets are all ticked stops being told to tick one
     *  (#43, #47). An answer the core could not give at all stays unreadable rather than reading as saved. */
    @Test fun theFinishReasonComesBackAsTheCoreNamedIt() {
        assertEquals(CoreTraining.Finish.SAVED,
                     CoreTraining.parseFinished("""{"saved":true,"reason":"saved"}"""))
        assertEquals(CoreTraining.Finish.NO_COMPLETED_WORK,
                     CoreTraining.parseFinished("""{"saved":false,"reason":"noCompletedWork"}"""))
        assertEquals(CoreTraining.Finish.CLOCK_WENT_BACKWARDS,
                     CoreTraining.parseFinished("""{"saved":false,"reason":"clockWentBackwards"}"""))
        assertEquals(CoreTraining.Finish.NOT_STORED,
                     CoreTraining.parseFinished("""{"saved":false,"reason":"notStored"}"""))
        assertEquals(CoreTraining.Finish.NO_DRAFT,
                     CoreTraining.parseFinished("""{"saved":false,"reason":"noDraft"}"""))
        assertEquals(CoreTraining.Finish.NO_CORE, CoreTraining.parseFinished("null"))
        assertEquals(CoreTraining.Finish.NO_CORE, CoreTraining.parseFinished("{}"))
        assertEquals(CoreTraining.Finish.NO_CORE,
                     CoreTraining.parseFinished("""{"error":"notSaved"}"""))
    }

    @Test fun anUnperformedExerciseDoesNotInventRecordsAndUnavailableRepliesStayUnavailable() {
        val document = JSONObject(fixture("exercise-detail"))
            .put("records", JSONObject().put("sessions", 0)).put("recent", JSONArray())
        val detail = CoreTrainingLibrary.parseDetail(document.toString())!!
        assertEquals(0, detail.records.sessions)
        assertNull(detail.records.heaviestKg)
        assertNull(detail.records.estimatedOneRepMaxKg)
        assertNull(detail.records.lastPerformedTs)
        assertTrue(detail.recent.isEmpty())
        for (json in listOf("null", "{}", "not json", "{\"error\":\"libraryUnavailable\"}")) {
            assertNull(CoreTrainingLibrary.parseCatalog(json))
            assertNull(CoreTrainingLibrary.parseDetail(json))
        }
    }
}
