package com.noop.core

import com.noop.biohack.UndoAnswer
import com.noop.data.WorkoutRow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a page gets from [CoreUndo], from the answers the core gives (`CoreUndoOps`). The rule itself is the core's, and is tested there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CoreUndoTest {
    private val calls = mutableListOf<Pair<String, JSONObject>>()
    private val list = """{"operations":[
        {"id":"strap:2","kind":"workout.deleted","name":"Cycling, Sat 19 Dec, 17:00","counts":{},"madeAtMs":2000,"endsAtMs":902000,"day":"2026-12-19"},
        {"id":"strap:1","kind":"food.deleted","name":"Müsli","counts":{},"madeAtMs":1000,"endsAtMs":901000}]}"""

    @After fun tearDown() { CoreRecord.callSeam = null }

    private fun core(answer: (String) -> String) {
        CoreRecord.callSeam = { op, args -> calls += op to JSONObject(args); answer(op) }
    }

    @Test fun aDeleteAnswersWithItsEntryInTheList() = runBlocking {
        core { if (it == "undo.list") list else """{"ok":true,"undoId":"strap:2"}""" }
        val ride = WorkoutRow(deviceId = "strap-a", startTs = 17, endTs = 18, sport = "Cycling", source = "manual")
        val deleted = CoreUndo.deleteWorkout(ride)
        assertEquals("Cycling, Sat 19 Dec, 17:00", deleted.name)
        assertEquals("workout.deleted", deleted.kind)
        assertEquals("2026-12-19", deleted.day)
        assertEquals(900_000L, deleted.endsAtMs - deleted.madeAtMs)
        val (op, args) = calls.first()
        assertEquals("workout.delete", op)
        assertEquals(listOf("strap-a", 17, "Cycling"), listOf(args.get("deviceId"), args.get("startTs"), args.get("sport")))
        assertNull(CoreUndo.all().last().day)
    }

    /** It is deleted by then. The Undo goes by the id, which the delete itself gave. */
    @Test fun aListThatDoesNotOpenDoesNotSayThatNothingWasDeleted() = runBlocking {
        core { if (it == "undo.list") """{"error":"storeFailed"}""" else """{"ok":true,"undoId":"strap:1"}""" }
        assertEquals("strap:1", CoreUndo.deleteOwnFood("own:1").id)
    }

    @Test fun workoutReplayKeepsItsIdButOnlyOffersAConfirmedWindow() = runBlocking {
        val row = WorkoutRow("watch", 100, 400, "Cycling", "manual")
        val receipt = """{"ok":true,"undoId":"strap:2","madeAtMs":2000,"endsAtMs":902000,"undoAvailable":true}"""
        core { if (it == "undo.list") """{"error":"storeFailed"}""" else receipt }
        val lostList = CoreUndo.deleteWorkout(row, "retry")
        assertEquals("strap:2", lostList.id)
        assertEquals(2000L, lostList.madeAtMs)
        assertEquals(902000L, lostList.endsAtMs)

        core { if (it == "undo.list") """{"operations":[]}""" else receipt }
        val gone = CoreUndo.deleteWorkout(row, "retry")
        assertEquals(lostList.id, gone.id)
        assertEquals(gone.madeAtMs, gone.endsAtMs)

        core {
            assertEquals("workout.delete", it)
            """{"ok":true,"undoId":"strap:2","madeAtMs":2000,"endsAtMs":902000,"undoAvailable":false}"""
        }
        val consumed = CoreUndo.deleteWorkout(row, "retry")
        assertEquals(gone, consumed)
    }

    @Test fun whatIsNotThereAnyMoreIsRefused() = runBlocking {
        core { """{"ok":false}""" }
        val refused = runCatching { CoreUndo.deleteOwnFood("own:1") }.exceptionOrNull()
        assertEquals("foodGone", (refused as? CoreRecord.Refused)?.reason)
        core { """{"error":"workoutGone"}""" }
        val gone = runCatching { CoreUndo.deleteWorkout(WorkoutRow("a", 1, 2, "Yoga", "manual")) }.exceptionOrNull()
        assertEquals("workoutGone", (gone as? CoreRecord.Refused)?.reason)
    }

    @Test fun everyAnswerOfAnUndoReachesThePage() = runBlocking {
        val answers = mapOf(
            """{"answer":"done","day":"2026-12-19"}""" to UndoAnswer.Done,
            """{"answer":"tooLate"}""" to UndoAnswer.TooLate,
            """{"answer":"notFound"}""" to UndoAnswer.NotFound,
            """{"answer":"changedSince","kind":"nap.added","name":"Nap, Sat 19 Dec, 14:00","atMs":5}""" to
                UndoAnswer.ChangedSince("nap.added", "Nap, Sat 19 Dec, 14:00", 5),
        )
        for ((wire, answer) in answers) {
            core { wire }
            assertEquals(answer, CoreUndo.undo("strap:2"))
        }
        assertTrue(calls.all { (op, args) -> op == "undo.run" && args.getString("operationId") == "strap:2" && args.has("zone") })
        core { """{"answer":"perhaps"}""" }
        assertTrue(runCatching { CoreUndo.undo("strap:2") }.exceptionOrNull() is CoreRecord.Refused)
    }

    @Test fun deleteNightDispatchesSleepMutationAndResolvesConsistentReceiptWindow() = runBlocking {
        val sampleMadeAt = 1_797_944_400_000L
        val sampleEndsAt = sampleMadeAt + 900_000L
        val nightList = """{"operations":[
            {"id":"strap:night-22","kind":"night.deleted","name":"Night, Tue 22 Dec","counts":{},"madeAtMs":$sampleMadeAt,"endsAtMs":$sampleEndsAt,"day":"2026-12-22"},
            {"id":"strap:1","kind":"food.deleted","name":"Müsli","counts":{},"madeAtMs":${sampleMadeAt - 60_000L},"endsAtMs":${sampleEndsAt - 60_000L}}]}"""
        core { if (it == "undo.list") nightList else """{"changed":true,"count":1,"undoId":"strap:night-22"}""" }
        val ref = NightRef(
            ownerId = "my-whoop",
            startTs = 1_797_862_680L,
            endTs = 1_797_893_100L,
            originKind = "healthImport",
            logicalDay = "2026-12-22",
            groupStartTs = 1_797_862_680L,
            groupEndTs = 1_797_893_100L,
        )
        val deleted = CoreUndo.deleteNight(ref)
        assertEquals("strap:night-22", deleted.id)
        assertEquals("night.deleted", deleted.kind)
        assertEquals("Night, Tue 22 Dec", deleted.name)
        assertEquals("2026-12-22", deleted.day)
        assertEquals(sampleMadeAt, deleted.madeAtMs)
        assertEquals(sampleEndsAt, deleted.endsAtMs)
        val (writeOp, writeArgs) = calls.first()
        assertEquals("write.sleepMutation", writeOp)
        assertEquals("deleteByRef", writeArgs.getString("action"))
        assertEquals("my-whoop", writeArgs.getJSONObject("nightRef").getString("ownerId"))
        assertEquals("2026-12-22", writeArgs.getJSONObject("nightRef").getString("logicalDay"))
        assertEquals(listOf("strap:night-22", "strap:1"), CoreUndo.all().map { it.id })
    }
}
