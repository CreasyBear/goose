package com.noop.core

import com.noop.NoopApplication
import com.noop.biohack.UndoAnswer
import com.noop.biohack.UndoableOperation
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * What the user deletes from the strap's store, and the Undo of it (Swift `CoreUndo`, `CanBeUndone`): a workout, a night, a nap, a recording,
 * an answer and a food of their own. A tap that added or changed a workout, a night or a nap is in it too.
 *
 * A delete acts at once and answers with its entry in the list, whose name is ready for the notice. [undo] takes its id, and so does
 * [com.noop.biohack.BiohackStore.undo], whose list has these beside the doses. This one needs no dose journal, so it also works while that
 * does not open. The core keeps the 15 minutes, and has the day scored again.
 *
 * What the core refuses, and a store that cannot be asked, is a [CoreRecord.Refused]. Nothing has changed then.
 */
object CoreUndo {
    /** Whether the strap's store has the Undo with this id, and not the dose journal. */
    fun isOfTheStrap(operationId: String): Boolean = operationId.startsWith("strap:")

    /** Deletes a night or a nap, all its parts. */
    suspend fun deleteNight(night: NightRef): UndoableOperation =
        deleted("write.sleepMutation", JSONObject().put("action", "deleteByRef").put("nightRef", night.toJson()), gone = "sleepChanged")

    /** Deletes a workout with what was recorded and said of it. */
    suspend fun deleteWorkout(row: WorkoutRow): UndoableOperation = deleteWorkout(row, UUID.randomUUID().toString())

    /** Retry the original action after an unanswered write. A new tap needs a new ID. */
    suspend fun deleteWorkout(row: WorkoutRow, actionId: String): UndoableOperation {
        if (actionId.isBlank()) throw CoreRecord.Refused("invalidArguments")
        val args = JSONObject().put("deviceId", row.deviceId).put("startTs", row.startTs)
            .put("sport", row.sport).put("actionId", actionId)
        return deleted("workout.delete", args, gone = "workoutGone")
    }

    /** Deletes a food that the user made. Meals logged from it stay. */
    suspend fun deleteOwnFood(id: String): UndoableOperation = deleted("food.deleteOwn", JSONObject().put("id", id), gone = "foodGone")

    /** Takes back the answer of a day. An imported answer to the same question stays. Null when there was none. */
    suspend fun deleteAnswer(inputs: CoreUserInputs, day: String, question: String): UndoableOperation? =
        inputs.deleteJournal(com.noop.domain.JOURNAL_DEVICE_ID, day, question)?.let { find(it) }

    /** The entry with this id. Every write of a workout, a night or a nap names it (`undoId`). Null when it changed nothing, or is too old. */
    suspend fun find(undoId: String): UndoableOperation? = all().firstOrNull { it.id == undoId }

    /** What the strap's store can still take back, the newest first. */
    suspend fun all(): List<UndoableOperation> {
        val reply = CoreRecord.ask("undo.list", now()) ?: throw CoreRecord.Refused("noAnswer")
        val rows = reply.optJSONArray("operations") ?: throw CoreRecord.Refused("noAnswer", reply)
        return try {
            List(rows.length()) { index -> operation(rows.getJSONObject(index)) }
        } catch (_: org.json.JSONException) {
            throw CoreRecord.Refused("noAnswer", reply)
        }
    }

    /** Puts back all that one tap changed, or nothing. */
    suspend fun undo(operationId: String): UndoAnswer = withContext(Dispatchers.IO + GooseSessionClocks.element()) { undoNow(operationId, GooseSessionClocks.current().nowMs()) }

    /** Blocking (JNI and SQLite): off the main thread only. */
    internal fun undoNow(operationId: String, nowMs: Long): UndoAnswer {
        val answer = CoreRecord.askNow("undo.run", now(nowMs).put("operationId", operationId)) ?: throw CoreRecord.Refused("noAnswer")
        return when (val word = answer.optString("answer")) {
            "done" -> UndoAnswer.Done.also { changed(answer.optString("day").ifEmpty { null }) }
            "tooLate" -> UndoAnswer.TooLate
            "notFound" -> UndoAnswer.NotFound
            "changedSince" -> UndoAnswer.ChangedSince(answer.optString("kind"), answer.optString("name"), answer.getLong("atMs"))
            else -> throw CoreRecord.Refused("noAnswer", answer).also { android.util.Log.w("CoreUndo", "unknown answer $word") }
        }
    }

    private suspend fun deleted(op: String, args: JSONObject, gone: String): UndoableOperation {
        val reply = CoreRecord.ask(op, args) ?: throw CoreRecord.Refused(gone)
        val id = reply.optString("undoId").ifEmpty { null } ?: throw CoreRecord.Refused(gone)
        // A consumed or erased delete still has an action receipt. Preserve its id with no Undo window.
        val at = reply.optLong("madeAtMs", GooseSessionClocks.current().nowMs())
        if (!reply.optBoolean("undoAvailable", true)) return UndoableOperation(id, "", "", emptyMap(), at, at)
        // It is deleted by now. A list that cannot be read must not say otherwise, and the Undo goes by the id.
        val lookup = runCatchingCancellable { find(id) }
        val done = lookup.getOrNull()
        if (!reply.optBoolean("replayed", false)) changed(done?.day)
        if (done != null) return done
        // A failed list read cannot retract the commit's live window. A successful empty lookup can.
        val until = if (lookup.isFailure) reply.optLong("endsAtMs", at) else at
        return UndoableOperation(id, "", "", emptyMap(), at, until)
    }

    private fun now(ms: Long = GooseSessionClocks.current().nowMs()): JSONObject = JSONObject().put("nowEpochMs", ms)
        .put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(GooseSessionClocks.current().zone, Instant.ofEpochMilli(ms))))

    private fun operation(row: JSONObject): UndoableOperation {
        val counts = row.optJSONObject("counts") ?: JSONObject()
        return UndoableOperation(
            row.getString("id"), row.getString("kind"), row.getString("name"), counts.keys().asSequence().associateWith { counts.getInt(it) },
            row.getLong("madeAtMs"), row.getLong("endsAtMs"), row.optString("day").ifEmpty { null },
        )
    }

    /** The pages read again at once. The scores of [day] follow, and no notice waits for them. */
    private fun changed(day: String?) {
        if (CoreRecord.callSeam != null) return
        CoreRuntime.noteDataChanged()
        val app = NoopApplication.instanceOrNull() ?: return
        if (day == null || !CoreShadowHost.available) return
        app.appIoScope.launch {
            val isScored = runCatchingCancellable {
                val activeId = if (app.isSampleProcess) com.noop.data.WhoopRepository.WHOOP_SOURCE else app.activeDeviceId
                CoreShadowHost.ensureStarted(app, activeId)
                CoreAnalysis.rescoreAfterEdit(day)
            }.getOrDefault(false)
            if (!isScored) app.oweScoring("edit")
        }
    }
}
