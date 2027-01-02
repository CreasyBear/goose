package com.noop.ui.strain

import android.content.Context
import com.noop.ProcessWriterAdmission
import com.noop.analytics.WorkoutSport
import com.noop.biohack.UndoAnswer
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deleted
import com.noop.biohack.format.notUndone
import com.noop.biohack.format.savedNotice
import com.noop.core.ActivitySuggestions
import com.noop.core.CoreRecord
import com.noop.core.CoreUndo
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import com.noop.ingest.HealthConnectWriter
import com.noop.ingest.WritebackResult
import com.noop.location.RoutePointStore
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.invalidateRecoveryStop
import com.noop.ui.today.GooseSampleSandbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.time.Instant

// What the pages about sessions write, and the Undo of it. The core checks and keeps everything. Beside it stand Health Connect, which
// gets a copy only when the user has switched that on, and the timed route, which is a file of this phone.

internal suspend fun guardManualWorkoutMutation(
    context: Context,
    block: suspend () -> ActivitySuggestions.Outcome,
): ActivitySuggestions.Outcome {
    if (GooseSampleSandbox.isSampleActive(context)) return ActivitySuggestions.Outcome.NotSaved
    return block()
}

internal suspend fun executeManualWorkoutSave(
    dayIso: String,
    replacingDayIso: String? = null,
    hcWritebackEnabled: Boolean,
    persistWorkout: suspend () -> Unit,
    rescoreDay: suspend (String) -> Unit,
    noteDataChanged: () -> Unit,
    reloadWorkouts: () -> Unit,
    syncHealthConnect: suspend () -> Unit = {},
) {
    persistWorkout()
    // A rescore or list refresh can fail after commit. Record the external effect first.
    if (hcWritebackEnabled) syncHealthConnect()
    rescoreDay(dayIso)
    if (replacingDayIso != null && replacingDayIso != dayIso) {
        rescoreDay(replacingDayIso)
    }
    noteDataChanged()
    reloadWorkouts()
}

/** A session as the user typed it. A null [rating] or [note] leaves the stored one as it is, [unrated] takes the rating away. */
internal class TypedSession(
    val start: Long, val end: Long, val sport: String, val rating: Int? = null, val unrated: Boolean = false, val note: String? = null,
)

/** The stored row, and the id of the Undo of this save. */
internal class SavedSession(val row: WorkoutRow, val undoId: String?)

/**
 * Saves [typed], or puts it in the place of [replacing], in one write with one Undo. A refusal and the question about an overlap come as
 * [CoreRecord.Refused], and nothing was written then.
 */
internal suspend fun storeSession(context: Context, viewModel: AppViewModel, typed: TypedSession, replacing: WorkoutRow?, keepOverlap: Boolean): SavedSession {
    val args = JSONObject().put("start", typed.start).put("end", typed.end).put("sport", typed.sport).put("keepOverlap", keepOverlap)
    typed.note?.let { args.put("notes", it) }
    if (typed.rating != null) args.put("rating", typed.rating) else if (typed.unrated) args.put("unrated", true)
    if (replacing != null) args.put("replacing", keyOf(replacing))
    val key = CoreRecord.write("workout.save", args) ?: throw CoreRecord.Refused("noAnswer")
    val start = key.getLong("startTs")
    val sport = key.getString("sport")
    // The timed route follows the session to its new start and sport.
    if (replacing != null) RoutePointStore.moveIn(RoutePointStore.dir(context), replacing.startTs, replacing.sport, start, sport)
    // It is saved by now. A read that fails must not say otherwise.
    val row = runCatchingCancellable { viewModel.repo.workout(key) }.getOrNull()
        ?: (replacing ?: WorkoutRow(key.getString("deviceId"), start, typed.end, sport, "manual"))
            .copy(deviceId = key.getString("deviceId"), startTs = start, endTs = typed.end, sport = sport, source = "manual", notes = typed.note ?: replacing?.notes)
    return SavedSession(row, key.optString("undoId").ifEmpty { null })
}

private fun keyOf(row: WorkoutRow) = JSONObject().put("deviceId", row.deviceId).put("startTs", row.startTs).put("sport", row.sport)

private fun civilDay(moment: Long): String = Instant.ofEpochSecond(moment).atZone(GooseSessionClocks.current().zone).toLocalDate().toString()

/** [storeSession], and all that follows from it: the scores of its days, the lists, Health Connect, and the notice with its Undo. */
internal suspend fun saveSession(
    context: Context, viewModel: AppViewModel, notices: GooseNoticeBoard?, typed: TypedSession, replacing: WorkoutRow?, keepOverlap: Boolean,
): WorkoutRow {
    var saved: SavedSession? = null
    var detail: String? = null
    val written = runCatchingCancellable {
        withContext(NonCancellable + Dispatchers.IO) {
            executeManualWorkoutSave(
                dayIso = civilDay(typed.start), replacingDayIso = replacing?.let { civilDay(it.startTs) }, hcWritebackEnabled = viewModel.hcWriteback.value,
                persistWorkout = {
                    saved = storeSession(context, viewModel, typed, replacing, keepOverlap)
                },
                syncHealthConnect = {
                    val receipt = checkNotNull(saved)
                    detail = viewModel.mirrorSession(receipt.undoId ?: UUID.randomUUID().toString(), replacing, receipt.row)
                },
                rescoreDay = { viewModel.rescoreAfterEdit(it) },
                noteDataChanged = TrendsAndPhysiologyStore::noteDataChanged,
                reloadWorkouts = viewModel::loadWorkouts,
            )
        }
    }
    val done = saved ?: throw written.exceptionOrNull() ?: CoreRecord.Refused("noAnswer")
    val operation = done.undoId?.let { id -> runCatchingCancellable { CoreUndo.find(id) }.getOrNull() }
    if (operation != null) {
        offerUndo(viewModel, notices, GooseFormatter.savedNotice(operation.name), operation, detail) {
            viewModel.mirrorSession("undo:${operation.id}", done.row, replacing)
        }
    } else if (detail != null) {
        notices?.show(title = checkNotNull(detail))
    }
    return done.row
}

/** A remote refusal leaves the local receipt and its Undo intact. */
internal suspend fun removeSession(context: Context, viewModel: AppViewModel, notices: GooseNoticeBoard?, row: WorkoutRow) {
    if (GooseSampleSandbox.isSampleActive(context)) throw CoreRecord.Refused("sample")
    withContext(NonCancellable) {
        val operation = CoreUndo.deleteWorkout(row)
        val detail = viewModel.mirrorSession(operation.id, row, null)
        viewModel.invalidateRecoveryStop(row)
        viewModel.loadWorkouts()
        val title = GooseFormatter.deleted(operation.name.ifEmpty { GooseSession(row, null).name })
        if (GooseSessionClocks.current().nowMs() !in operation.madeAtMs until operation.endsAtMs) {
            notices?.show(title = title, detail = detail)
            return@withContext
        }
        offerUndo(viewModel, notices, title, operation, detail) {
            viewModel.mirrorSession("undo:${operation.id}", null, row)
        }
    }
}

internal fun offerUndo(
    viewModel: AppViewModel,
    notices: GooseNoticeBoard?,
    title: String,
    operation: UndoableOperation,
    detail: String? = null,
    back: suspend () -> String? = { null },
) {
    notices?.show(title = title, detail = detail) {
        when (val answer = CoreUndo.undo(operation.id)) {
            UndoAnswer.Done -> {
                val pending = withContext(NonCancellable) { back() }
                viewModel.loadWorkouts()
                pending
            }
            is UndoAnswer.ChangedSince -> GooseFormatter.notUndone(answer.name, answer.atMs / 1_000, GooseSessionClocks.current().zone)
            UndoAnswer.TooLate, UndoAnswer.NotFound -> "Not undone"
        }
    }
}

/** The retry path has no local mutation capability. Only fields used by the exercise writer go on disk. */
internal class SessionWritebacks(
    directory: File,
    private val delete: suspend (Long) -> WritebackResult,
    private val write: suspend (WorkoutRow, Boolean) -> WritebackResult,
    private val current: suspend (WorkoutRow) -> WorkoutRow?,
) {
    @Serializable
    private data class Exercise(val device: String, val start: Long, val end: Long, val sport: String, val distance: Double?) {
        constructor(row: WorkoutRow) : this(row.deviceId, row.startTs, row.endTs, row.sport, row.distanceM)
        fun key() = WorkoutRow(device, start, end, sport, "manual", distanceM = distance)
        fun sameKey(other: Exercise?) = other != null && device == other.device && start == other.start && sport == other.sport
    }

    @Serializable
    private data class Pending(val id: String, val remove: Exercise?, val insert: Exercise?, val skipSession: Boolean = false)

    private val file = File(directory, "session-writebacks.json")

    private fun read(): MutableList<Pending> =
        if (file.exists()) Json.decodeFromString<List<Pending>>(file.readText()).toMutableList() else mutableListOf()

    private fun persist(actions: List<Pending>) {
        val next = File(file.parentFile, file.name + ".new")
        next.outputStream().use {
            it.write(Json.encodeToString(actions).toByteArray())
            it.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun cancel(id: String) = lock.withLock {
        val actions = read()
        if (actions.removeAll { it.id == id }) persist(actions)
    }

    suspend fun record(id: String, out: WorkoutRow?, into: WorkoutRow?) = lock.withLock {
        val actions = read()
        if (actions.any { it.id == id }) return@withLock
        // A later edit or Undo supersedes an unsent replacement. Keep any older deletion it still owes.
        if (out != null) {
            val previous = Exercise(out)
            actions.replaceAll { if (previous.sameKey(it.insert)) it.copy(insert = null) else it }
            actions.removeAll { it.insert == null && it.remove == null }
        }
        actions += Pending(id, out?.let(::Exercise), into?.let(::Exercise))
        persist(actions)
    }

    /** Checkpoint each acknowledged step. Across a crash the writer uses stable client record IDs. */
    suspend fun flush(): Boolean = lock.withLock {
        val actions = read()
        while (actions.isNotEmpty()) {
            val action = actions.first()
            // Undo and restore can happen outside this screen. An unavailable read throws and
            // leaves the journal intact. Never delete a restored row or resend an obsolete edit.
            val replacement = action.insert?.let { expected ->
                current(expected.key())?.takeIf { Exercise(it) == expected }
            }
            val old = action.remove
            if (old != null) {
                val sameKeyEdit = old.sameKey(action.insert) && replacement != null
                if (sameKeyEdit || current(old.key()) == null) {
                    val result = delete(old.start)
                    if (!result.ok || result.written == 0) return@withLock false
                }
                if (replacement != null) {
                    actions[0] = action.copy(remove = null)
                    persist(actions)
                }
            }
            if (replacement != null) {
                val result = write(replacement, action.skipSession)
                if (!result.ok || result.written == 0) {
                    if (result.written > 0) {
                        actions[0] = action.copy(remove = null, skipSession = true)
                        persist(actions)
                    }
                    return@withLock false
                }
            }
            actions.removeAt(0)
            persist(actions)
        }
        true
    }

    private companion object {
        val lock = Mutex()
    }
}

private const val PENDING = "Health Connect update pending"

internal suspend fun AppViewModel.retrySessionWritebacks() = mirrorSession(null, null, null)

private suspend fun AppViewModel.mirrorSession(id: String?, out: WorkoutRow?, into: WorkoutRow?): String? =
    withContext(Dispatchers.IO) {
        if (noopApp.isSampleProcess || GooseSampleSandbox.isSampleActive(appContext)) return@withContext null
        val generation = noopApp.writerAdmission.currentGeneration()
        val directory = runCatchingCancellable { appContext.noBackupFilesDir }.getOrNull()
            ?: return@withContext "Couldn’t queue Health Connect update"
        val queue = SessionWritebacks(
            directory,
            current = { row -> repo.workout(keyOf(row)) },
            delete = { start ->
                if (NoopPrefs.hcWriteback(appContext)) HealthConnectWriter.deleteExerciseChecked(appContext, start)
                else WritebackResult.UNAVAILABLE
            },
            write = { row, skip ->
                if (NoopPrefs.hcWriteback(appContext)) {
                    HealthConnectWriter.writeExercise(appContext, row, WorkoutSport.exerciseTypeForName(row.sport), skipSession = skip)
                } else WritebackResult.UNAVAILABLE
            },
        )
        if (!hcWriteback.value) {
            if (id?.startsWith("undo:") == true) {
                runCatchingCancellable { queue.cancel(id.removePrefix("undo:")) }
                    .getOrElse { return@withContext "Couldn’t cancel Health Connect update" }
            }
            return@withContext null
        }
        if (id != null) {
            runCatchingCancellable { queue.record(id, out, into) }.getOrElse {
                return@withContext "Couldn’t queue Health Connect update"
            }
        }
        val completed = runCatchingCancellable {
            sampleSandbox.admitLiveWrite(expectedGeneration = generation) {
                queue.flush()
            }
        }.getOrNull()
        refreshHcWritebackStatus()
        if (completed is ProcessWriterAdmission.AdmissionResult.Executed && completed.value) null else PENDING
    }
