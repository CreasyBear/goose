package com.noop.core

import android.content.Context
import android.util.Base64
import com.noop.NoopApplication
import com.noop.notif.ActivitySuggestionNotifier
import com.noop.ui.AutoWorkoutPrefs
import com.noop.prefs.ProfileStore
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal interface ActivityReaderScope {
    fun <T> locked(action: (CoreReaderSnapshot) -> T): T

    companion object : ActivityReaderScope {
        override fun <T> locked(action: (CoreReaderSnapshot) -> T): T = CoreRuntime.withReaderScope(action)
    }
}

internal class ActivitySuggestions(
    private val read: suspend (Scope, Set<String>) -> CoreActivity.Result?,
    private val acknowledged: (Scope, String) -> Unit,
    private val write: (CoreActivity.Item, String, String, String?, Long?, Long?, Long?) -> Boolean = CoreActivity::answer,
    private val conflicts: (String, CoreActivity.Item, Long, String) -> Boolean = { owner, item, start, sport ->
        occupiedWorkoutKey(owner, item, start, sport)
    },
    private val remove: (CoreActivity.Item) -> Boolean = CoreActivity::undo,
    private val prepare: () -> Unit = {},
    private val reader: ActivityReaderScope = ActivityReaderScope,
    private val onLoaded: (Scope, CoreActivity.Result) -> Unit = { _, _ -> },
) {
    data class Scope(val owner: String, val generation: Long)
    data class Snapshot(val scope: Scope, val rows: CoreActivity.Result)

    private val mutex = Mutex()
    private val shownAt = mutableMapOf<String, Long>()
    private val snoozed = mutableSetOf<String>()
    private val current = MutableStateFlow<Snapshot?>(null)
    val result = current.asStateFlow()
    private val revision = MutableStateFlow(0L)
    val workoutRevision = revision.asStateFlow()

    enum class Outcome(val accepted: Boolean, val message: String?) {
        Saved(true, null),
        SavedRefreshFailed(true, "Activity updated. Refresh unavailable."),
        StaleScope(false, "Device changed. Refresh the activity list."),
        Conflict(false, "A workout already uses this time and sport."),
        Rejected(false, "Activity could not be updated."),
        NotSaved(false, "The activity was not saved. Retry when ready.")
    }

    enum class Reload { Loaded, Superseded, Unavailable }
    private val refreshNotice = MutableStateFlow<String?>(null)
    val notice = refreshNotice.asStateFlow()

    suspend fun reload() = withContext(Dispatchers.IO) { mutex.withLock { reloadLocked() } }

    private suspend fun reloadLocked(): Reload {
        if (recover { prepare(); true } != true) return Reload.Unavailable
        val scope = reader.locked { it.activityScope().also(::switchScope) }
        val fresh = recover { read(scope, snoozed) }
        val published = reader.locked { active ->
            val live = active.activityScope()
            if (live != scope) {
                switchScope(live)
                return@locked Reload.Superseded
            }
            if (fresh == null) return@locked Reload.Unavailable
            current.value = Snapshot(scope, fresh)
            refreshNotice.value = null
            Reload.Loaded
        }
        if (published != Reload.Loaded) return published

        // Delivery checks the scope around system I/O; a switch can finish before the post returns.
        val delivered = recover { onLoaded(scope, checkNotNull(fresh)); true } == true
        return reader.locked { active ->
            val live = active.activityScope()
            when {
                live != scope -> { switchScope(live); Reload.Superseded }
                delivered -> Reload.Loaded
                else -> Reload.Unavailable
            }
        }
    }

    private fun switchScope(scope: Scope) {
        if (current.value?.scope == scope) return
        current.value = null
        shownAt.clear()
        snoozed.clear()
        refreshNotice.value = null
    }

    suspend fun markShown(scope: Scope, item: CoreActivity.Item) = mutex.withLock {
        if (current.value?.scope == scope) shownAt.putIfAbsent(item.id, System.currentTimeMillis() / 1000)
    }

    suspend fun later(scope: Scope, item: CoreActivity.Item) = withContext(Dispatchers.IO) {
        mutex.withLock {
            reader.locked { active ->
                val snapshot = current.value ?: return@locked
                if (scope != active.activityScope() || scope != snapshot.scope) return@locked
                if (snapshot.rows.toAsk.none { it.id == item.id }) return@locked
                snoozed.add(item.id)
                current.value = snapshot.copy(rows = snapshot.rows.copy(toAsk = snapshot.rows.toAsk.filterNot { it.id == item.id }))
            }
        }
    }

    suspend fun answer(scope: Scope, item: CoreActivity.Item, answer: String, origin: String, sport: String? = null,
                       start: Long? = null, end: Long? = null) = mutate(scope, item, undo = false, respectSnooze = origin != "inbox") {
        val workout = answer == "sport" || answer == "walk"
        val name = if (workout) sport ?: if (answer == "walk") "Walking" else "Workout" else null
        val from = start ?: item.start
        if (name != null && conflicts(scope.owner, item, from, name)) Outcome.Conflict
        else try {
            if (write(item, answer, origin, name, from.takeIf { workout }, end, shownAt[item.id])) Outcome.Saved
            else Outcome.Rejected
        } catch (_: CoreActivity.WorkoutKeyConflict) {
            Outcome.Conflict
        }
    }

    suspend fun undo(scope: Scope, item: CoreActivity.Item) = mutate(scope, item, undo = true) {
        if (remove(item)) Outcome.Saved else Outcome.Rejected
    }

    private suspend fun mutate(scope: Scope, item: CoreActivity.Item, undo: Boolean, respectSnooze: Boolean = false,
                               commit: () -> Outcome): Outcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            val snapshot = current.value ?: return@withLock Outcome.Rejected
            val list = snapshot.rows
            val outcome = recover {
                reader.locked { active ->
                    if (scope != active.activityScope() || scope != snapshot.scope || scope.owner.isBlank()) {
                        return@locked Outcome.StaleScope
                    }
                    val live = list.findItem(item.id)
                    if (live?.state != item.state || (live.state == "open") == undo || (respectSnooze && item.id in snoozed)) {
                        return@locked Outcome.Rejected
                    }
                    commit().also { outcome ->
                        if (outcome.accepted) current.value = snapshot.copy(rows = list.copy(
                            toAsk = list.toAsk.filterNot { it.id == item.id }, inbox = list.inbox.filterNot { it.id == item.id }))
                    }
                }
            } ?: Outcome.Rejected
            if (!outcome.accepted) return@withLock outcome

            revision.value++
            shownAt.remove(item.id)
            snoozed.remove(item.id)
            withContext(NonCancellable) {
                val cancelled = undo || recover { acknowledged(scope, item.id); true } == true
                if (reloadLocked() == Reload.Loaded && cancelled) Outcome.Saved else {
                    reportRefreshFailure()
                    Outcome.SavedRefreshFailed
                }
            }
        }
    }

    fun reportRefreshFailure() { refreshNotice.value = Outcome.SavedRefreshFailed.message }

    private inline fun <T> recover(action: () -> T): T? = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private var shared: ActivitySuggestions? = null

        @Synchronized fun from(context: Context): ActivitySuggestions = shared ?: run {
            val appContext = context.applicationContext
            ActivitySuggestions(prepare = { if (CoreActivity.enabled(appContext)) CoreRead.open(appContext) }, read = { scope, snoozed ->
                val app = appContext as NoopApplication
                if (!CoreActivity.enabled(app)) CoreActivity.Result(emptyList(), emptyList(), emptyMap()) else {
                    val dismissed = app.repository.dismissedDetectedUnion(scope.owner).map { "${it.startTs}:${it.endTs}" } +
                        AutoWorkoutPrefs.dismissedTokens(app)
                    CoreActivity.list(app, ProfileStore.from(app).refreshHrMax().bpm, dismissed, snoozed)
                }
            }, onLoaded = { scope, rows -> ActivitySuggestionNotifier.update(appContext, scope, rows) },
                acknowledged = { scope, id -> ActivitySuggestionNotifier.answered(appContext, scope, id) }).also {
                    ActivitySuggestionNotifier.observeScope(appContext)
                    shared = it
                }
        }
    }
}

// Fast UI preflight. The core writer checks ownership again inside the confirmation transaction.
internal const val CONFLICTING_WORKOUT_SQL = """
    SELECT 1 FROM workout w
    WHERE w.deviceId = CAST(:owner AS TEXT) AND w.startTs = :start AND w.sport = CAST(:sport AS TEXT)
      AND (w.source != 'detected-confirmed' OR NOT EXISTS (
        SELECT 1 FROM activitySuggestionAnswer a
        WHERE a.track = :track AND a.candidateStartTs = :detectedStart
          AND a.workoutDeviceId = w.deviceId AND a.workoutStartTs = w.startTs AND a.workoutSport = w.sport
      ))
"""

internal fun CoreReaderSnapshot.activityScope() = ActivitySuggestions.Scope(scope.activeDeviceId, generation)

internal val activityReaderScopes = CoreRuntime.dataRevision
    .map { CoreRuntime.readerScopeSnapshot().activityScope() }
    .distinctUntilChanged()
    .flowOn(Dispatchers.IO)

// The store was opened before loading the displayed snapshot. CoreDb.queryBlocking would call openStore
// inside the scope monitor. Bind the same SQL directly against the running native store instead.
internal fun occupiedWorkoutKey(
    owner: String, item: CoreActivity.Item, start: Long, sport: String,
    query: (String) -> String? = { CoreRuntime.call("sql.query", it) },
): Boolean {
    fun utf8(text: String) = JSONObject().put("b64", Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP))
    // CoreSql emits no column metadata for an empty cursor. EXISTS always returns one typed row.
    val (sql, args) = CoreDb.bind("SELECT EXISTS ($CONFLICTING_WORKOUT_SQL) AS occupied", mapOf(
        "owner" to utf8(owner), "start" to start, "sport" to utf8(sport),
        "track" to item.track, "detectedStart" to item.start,
    ))
    val payload = JSONObject().put("sql", sql).put("args", JSONArray(args)).toString().asciiJsonForJni()
    val reply = requireNotNull(query(payload)?.let(StrictJsonObject::parse))
    check(reply.length() == 2 && !reply.has("error"))
    val columns = reply.getJSONArray("columns")
    val rows = reply.getJSONArray("rows")
    check(columns.length() == 1 && columns.get(0) == "occupied" && rows.length() == 1)
    val row = rows.getJSONArray(0)
    check(row.length() == 1)
    return when (row.get(0)) {
        0L -> false
        1L -> true
        else -> error("Invalid workout occupancy result")
    }
}

/** "Walk detected" or "Activity detected", from the core's catalog words. */
internal fun titleOf(r: CoreActivity.Result, item: CoreActivity.Item): String =
    r.label(if (item.track == "walk") "walkTitle" else "activityTitle")

internal fun kindName(r: CoreActivity.Result, kind: String): String = r.label("kind.$kind")

/** "Today, 14:05 to 14:40", in the catalog's words and the phone's time format. */
internal fun whenLine(r: CoreActivity.Result, item: CoreActivity.Item, withMinutes: Boolean = false): String {
    val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
    val from = fmt.format(Date(item.start * 1000)); val to = fmt.format(Date(item.end * 1000))
    val start = Calendar.getInstance().apply { timeInMillis = item.start * 1000 }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
        a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    val day = DateFormat.getDateInstance(DateFormat.FULL).format(Date(item.start * 1000))
    val prefix = if (withMinutes) "span" else "when"
    val format = when {
        same(start, today) -> r.label("${prefix}Today")
        same(start, yesterday) -> r.label("${prefix}Yesterday")
        else -> r.label("${prefix}Day")
    }
    val args = if (same(start, today) || same(start, yesterday)) listOf(from, to) else listOf(day, from, to)
    return fill(format, args, item.minutes)
}

/** Fills `%@`/`%1$@` and `%lld` the way the catalog writes them. */
internal fun fill(format: String, strings: List<String>, number: Long): String {
    var next = 0
    return Regex("%(\\d+\\$)?(@|lld)").replace(format) { m ->
        val pos = m.groupValues[1].dropLast(1).toIntOrNull()?.minus(1)
        if (m.groupValues[2] == "lld") number.toString()
        else strings.getOrNull(pos ?: next++).orEmpty()
    }
}
