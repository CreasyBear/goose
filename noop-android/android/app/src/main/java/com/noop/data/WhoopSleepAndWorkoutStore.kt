package com.noop.data

import com.noop.domain.GooseSessionClocks
import android.content.Context
import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.DeviceId
import com.noop.core.DismissDetectedRequest
import com.noop.core.DismissalReceipt
import com.noop.core.EpochSeconds
import com.noop.core.StoreFailure
import com.noop.core.requireStore
import com.noop.core.CoreUserInputs
import com.noop.core.runCatchingCancellable
import com.noop.protocol.RrSourceChannel
import com.noop.protocol.Whoop5Ecg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/** Sleep, workout, journal-read, and lab-marker store plus pure sleep/workout dedup & merge helpers. */
internal class WhoopSleepAndWorkoutStore(
    private val dao: WhoopDao,
    private val transactor: WhoopRepository.Transactor,
    private val access: WhoopCoreLaneAccess,
    private val routePointsDirProvider: () -> java.io.File?,
    private val clockSecondsProvider: () -> Long,
    private val revisionProvider: () -> Long,
    private val mergedRangeCache: com.noop.core.CoreReadCache,
) {
    private val stores = StoreBindings.open()

    /** Bounded cache for habitual midsleep scalar keyed by (revision, sources, offsetSec, days, dayBucket) (W6.2 F06). */
    private val habitualMidsleepLock = Any()
    private val habitualMidsleepCache = LinkedHashMap<String, Long?>(16, 0.75f, true)

    private fun workoutKey(row: WorkoutRow): List<Any?> = listOf(row.deviceId, row.startTs, row.sport)
    private fun sleepKey(row: SleepSession): List<Any?> = listOf(row.deviceId, row.startTs)
    private suspend fun mirrorSleep(rows: List<SleepSession>) =
        access.mirror("sleepSession", rows.filter { !StoredSource(it.deviceId).isComputed || it.userEdited }.map(::sleepKey))

    // MARK: - Device

    /**
     * Upsert cached sleep sessions without letting a partial re-serve replace a fuller night.
     *
     * The read and write share one transaction so every caller gets the same store-level guarantee.
     * Existing hand-edited bounds/stages and the arrays owned by targeted writers are retained by
     * [SleepSessionUpsertPolicy]; derived vitals still refresh. Mirrors WhoopStore's cache upsert.
     */
    suspend fun upsertSleepSessions(sessions: List<SleepSession>) {
        if (sessions.isEmpty()) return
        transactor.run {
            for (candidate in sessions) {
                val existing = dao.sleepSession(candidate.deviceId, candidate.startTs)
                if (existing == null) {
                    dao.insertSleepSession(candidate)
                } else {
                    SleepSessionUpsertPolicy.merge(existing, candidate)?.let {
                        dao.updateSleepSession(it)
                    }
                }
            }
        }
        mirrorSleep(sessions)
    }

    /** The local wake days whose night the wearer edited, whichever source holds the edited row. */
    suspend fun editedSleepDays(deviceId: String): Set<String> =
        userEditedDays((WhoopSampleQueryStore.importedSourceIdsFor(deviceId) + WhoopSampleQueryStore.computedSourceIdsFor(deviceId)).flatMap { dao.editedSleepSessions(it) })

    /**
     * Brings back a sleep the wearer deleted (#65), with its own times, stages and marks. The core refuses it when another
     * sleep was set in those hours since; then nothing has changed and the [com.noop.core.StoreFailure] says why.
     */
    suspend fun undoDeleteSleepSession(session: SleepSession) = dao.undoDeleteSleepSession(session)

    /** Lift a deleted-sleep tombstone by (deviceId, startTs) (#65 "Allow re-detection" escape hatch): the
     *  night regenerates from raw on the next analyze pass for a computed night. An imported night can't be
     *  re-created (no raw to re-derive); the caller shows that honest caption. */
    suspend fun allowSleepReDetection(deviceId: String, startTs: Long) =
        dao.deleteDismissedSleep(deviceId, startTs)

    /** #899 dedup heal: remove ONE sleep-session row WITHOUT the #33 dismissal tombstone. The heal
     *  deletes stale timebase-shifted duplicates of a night whose canonical copy is STAYING; a tombstone
     *  here would overlap the surviving night's window and permanently suppress its re-detection. Only
     *  the engine's dedup heal calls this; the user-facing delete stays [deleteSleepSession]. Mirrors
     *  the Swift heal, which calls the tombstone-free store-level delete directly. */
    suspend fun deleteSleepSessionRowOnly(session: SleepSession) {
        dao.deleteSleepSession(session.deviceId, session.startTs)
        // An imported or hand-edited duplicate sits in the core's lanes too.
        mirrorSleep(listOf(session))
    }

    /**
     * Adds a nap the strap did not find (#508). The core checks the times against what is stored, stages the nap from the
     * readings of those hours and saves it once; its refusal is a [com.noop.core.CoreRecord.Refused].
     */
    suspend fun addManualNap(startTs: Long, endTs: Long) {
        com.noop.core.CoreRecord.write("sleep.addNap", org.json.JSONObject().put("start", startTs).put("end", endTs))
    }

    // MARK: - Per-epoch sleep analytics (v18: motionJSON / sleepStateJSON). Banked beside stagesJSON on
    // the sleepSession row; written/read through targeted methods, then carried through recompute/import
    // refreshes by SleepSessionUpsertPolicy. Port of iOS WhoopStore.persist/sessionMotion +
    // persist/sessionSleepState. HONESTY: an absent signal is stored as NULL and read back as null, never
    // a fabricated zero series; an EMPTY input array clears the column.

    /** Persist the SleepStager's per-epoch motion magnitudes for one session (H8), keyed by the immutable
     *  detected [sessionStart]. Empty clears to NULL. Returns rows changed (0 when no such session). */
    suspend fun persistSessionMotion(deviceId: String, sessionStart: Long, motionEpochs: List<Double>): Int =
        dao.updateSessionMotion(deviceId, sessionStart, if (motionEpochs.isEmpty()) null else encodeDoubleArray(motionEpochs))

    /** The persisted per-epoch motion magnitudes for one session, or null when unset / unparseable. */
    suspend fun sessionMotion(deviceId: String, sessionStart: Long): List<Double>? =
        dao.sessionMotionJson(deviceId, sessionStart)?.let { decodeDoubleArray(it) }

    /** Per-epoch motion for the already-resolved [sessions], keyed by detected start (#407).
     *
     * The engine writes motion under a computed ("-noop") namespace. A selected session can belong to
     * an older strap, however, while [activeStrapId] names the strap worn now. Resolve each start from its
     * owning computed namespace first, then every registered WHOOP's computed namespace (active first,
     * canonical last). This keeps old nights attached to their source across repeated strap switches and
     * still finds a computed twin for an imported canonical session. A missing series remains absent.
     */
    suspend fun sessionMotions(
        activeStrapId: String,
        sessions: List<SleepSession>,
    ): Map<Long, List<Double>> {
        if (sessions.isEmpty()) return emptyMap()
        val fallbackIds = access.computedWhoopSourceIds(activeStrapId)
        val out = HashMap<Long, List<Double>>()
        for (session in sessions) {
            if (out.containsKey(session.startTs)) continue
            val ownerComputed = access.computedDeviceId(session.deviceId)
            for (sourceId in (listOf(ownerComputed) + fallbackIds).distinct()) {
                val motion = dao.sessionMotionJson(sourceId, session.startTs)?.let { decodeDoubleArray(it) }
                if (!motion.isNullOrEmpty()) {
                    out[session.startTs] = motion
                    break
                }
            }
        }
        return out
    }

    /** Persist the decoded v18 band sleep_state per epoch for one session (H2), keyed by [sessionStart].
     *  Empty clears to NULL. Returns rows changed. */
    suspend fun persistSessionSleepState(deviceId: String, sessionStart: Long, states: List<Int>): Int =
        dao.updateSessionSleepState(deviceId, sessionStart, if (states.isEmpty()) null else encodeIntArray(states))

    /** The persisted decoded v18 band sleep_state per epoch for one session, or null when unset. */
    suspend fun sessionSleepState(deviceId: String, sessionStart: Long): List<Int>? =
        dao.sessionSleepStateJson(deviceId, sessionStart)?.let { decodeIntArray(it) }

    suspend fun upsertWorkouts(rows: List<WorkoutRow>) {
        dao.upsertWorkouts(rows)
        access.mirror("workout", rows.map(::workoutKey))
    }

    /**
     * Persist analytics-derived fields onto workouts the user already logged. This is deliberately
     * append/update-only: unlike the retired detected-row reconciliation, an empty or interrupted pass
     * performs no DAO call and can never delete grandfathered `sport="detected"` history (#2187).
     */
    suspend fun persistWorkoutBackfills(rows: List<WorkoutRow>) {
        if (rows.isNotEmpty()) { dao.upsertWorkouts(rows); access.mirror("workout", rows.map(::workoutKey)) }
    }
    suspend fun recentLiveSessions(deviceId: String, limit: Int): List<LiveSessionRow> =
        dao.recentLiveSessions(deviceId, limit)

    // MARK: - Lab Book markers (Swift labMarker, v17). Writing also projects the daily series into
    // metricSeries under WhoopDao.LAB_BOOK_SOURCE_ID, so Compare/Explore/Coach see markers unchanged.
    suspend fun upsertLabMarkers(rows: List<LabMarkerRow>) {
        dao.upsertLabMarkers(rows)
    }

    suspend fun deleteLabMarker(id: String): Boolean = dao.deleteLabMarker(id)

    suspend fun labMarkersByKey(deviceId: String, markerKey: String) = dao.labMarkersByKey(deviceId, markerKey)
    suspend fun labMarkersByCategory(deviceId: String, category: String): List<LabMarkerRow> =
        access.coreLaneRead { com.noop.core.CoreLabMarkers.read(deviceId, category) } ?: dao.labMarkersByCategory(deviceId, category)
    suspend fun markerKeysPresent(deviceId: String) = dao.markerKeysPresent(deviceId)

    // MARK: - Reads

    /** Dismissed detected-bout markers for the computed source of [strapDeviceId]. */
    suspend fun dismissedDetected(strapDeviceId: String = WhoopRepository.WHOOP_SOURCE): List<DismissedWorkout> =
        dao.dismissedWorkouts(access.computedDeviceId(strapDeviceId))

    /**
     * Dismissed detected-bout markers across the same active + archived + canonical WHOOP union used by
     * raw telemetry and workout reads. A rejection recorded before a strap remove/re-add must keep
     * suppressing the corresponding suggestion after the active namespace changes.
     */
    suspend fun dismissedDetectedUnion(activeDeviceId: String): List<DismissedWorkout> =
        access.computedWhoopSourceIds(activeDeviceId)
            .flatMap { dao.dismissedWorkouts(it) }
            .distinctBy { Triple(it.deviceId, it.startTs, it.endTs) }

    /** Deleted-sleep tombstones for BOTH the imported and computed sources of [strapDeviceId] (#33/#65).
     *
     *  HAZARD FIX (#65 3A): [deleteSleepSession] writes the tombstone under the deleted row's OWN
     *  `session.deviceId` ("my-whoop" for an IMPORTED night, "my-whoop-noop" for a computed one). This
     *  read used to consult ONLY the computed id, so a deleted IMPORTED night wrote a tombstone the engine
     *  never saw, and a strap raw re-detection over that window resurrected it as a computed twin. Reading
     *  the UNION of both ids fixes it with NO data migration: tombstones written under either id are now
     *  found. De-duping on (deviceId,startTs) is unnecessary because the two id namespaces never collide. */
    suspend fun dismissedSleeps(strapDeviceId: String = WhoopRepository.WHOOP_SOURCE): List<DismissedSleep> =
        dao.dismissedSleeps(strapDeviceId) + dao.dismissedSleeps(access.computedDeviceId(strapDeviceId))

    /** Deleted-sleep tombstones across the active strap + canonical import union (#515). The Sleep screen
     *  uses this management view so a night deleted before a strap remove/re-add does not lose its
     *  "Recompute this night" escape hatch. The engine-facing [dismissedSleeps] stays scoped to the source
     *  it is currently analysing; this read is deliberately broader because it is user-facing history. */
    suspend fun dismissedSleepsUnion(activeDeviceId: String): List<DismissedSleep> =
        (WhoopSampleQueryStore.importedSourceIdsFor(activeDeviceId) + WhoopSampleQueryStore.computedSourceIdsFor(activeDeviceId))
            .flatMap { dao.dismissedSleeps(it) }
            .filter { it.managementVisible }
            .distinctBy { it.deviceId to it.startTs }
            .sortedByDescending { it.endTs }

    /** One stored workout by its key, `{deviceId, startTs, sport}` as the core gives it. */
    suspend fun workout(key: org.json.JSONObject): WorkoutRow? {
        val start = key.getLong("startTs")
        return dao.workouts(key.getString("deviceId"), start, start, WhoopRepository.DEFAULT_LIMIT)
            .firstOrNull { it.sport == key.getString("sport") }
    }

    /**
     * Saves an activity the wearer typed in, or the one they changed, and its rating with it: both or neither. The core
     * checks the times and the values, and what is not given here stays as it was in [replacing]. Its refusal, or its
     * question about an overlap, is a [com.noop.core.CoreRecord.Refused], and nothing was written. The row as it is stored.
     * [unrated] takes the rating away in the same save: without it, no [rating] leaves the stored one as it is.
     */
    suspend fun saveTypedWorkout(
        start: Long, end: Long, sport: String, rating: Int?, replacing: WorkoutRow?, keepOverlap: Boolean,
        // The wearer took the rating away. It goes with the save, so a save that is refused leaves it.
        unrated: Boolean = false,
    ): WorkoutRow {
        val args = org.json.JSONObject().put("start", start).put("end", end).put("sport", sport).put("keepOverlap", keepOverlap)
        if (rating != null) args.put("rating", rating) else if (unrated) args.put("unrated", true)
        if (replacing != null) args.put("replacing", org.json.JSONObject()
            .put("deviceId", replacing.deviceId).put("startTs", replacing.startTs).put("sport", replacing.sport))
        val key = com.noop.core.CoreRecord.write("workout.save", args) ?: throw com.noop.core.CoreRecord.Refused("noAnswer")
        // D22: an edit's new start or sport is a new route key; the recorded route follows the row it belongs to.
        if (replacing != null) routePointsDirProvider()?.let {
            com.noop.location.RoutePointStore.moveIn(it, replacing.startTs, replacing.sport, key.getLong("startTs"), key.getString("sport"))
        }
        // It is saved by now. A read that fails must not say otherwise.
        return com.noop.core.runCatchingCancellable { workout(key) }.getOrNull()
            ?: (replacing ?: WorkoutRow(key.getString("deviceId"), start, end, sport, "manual"))
                .copy(deviceId = key.getString("deviceId"), startTs = start, endTs = end, sport = key.getString("sport"), source = "manual")
    }

    /** Refuse a replaced bout, including an edit that reused the same primary key.
     * Native admission owns the final source check, marker, exact delete and mirror. */
    suspend fun dismissDetected(row: WorkoutRow): DismissalReceipt {
        if (!isDetectedWorkout(row.source)) return DismissalReceipt(changed = false, dismissed = false)
        if (row.endTs <= row.startTs) throw StoreFailure(CoreStoreError.Invalid)
        val revision = revisionProvider()
        val stored = dao.workouts(row.deviceId, row.startTs, row.startTs, WhoopRepository.DEFAULT_LIMIT)
            .singleOrNull { it.deviceId == row.deviceId && it.startTs == row.startTs && it.sport == row.sport }
        if (stored != null && (stored.source != row.source || stored.endTs != row.endTs)) {
            throw StoreFailure(CoreStoreError.Stale)
        }
        val request = DismissDetectedRequest(
            DeviceId(row.deviceId), EpochSeconds(row.startTs), row.sport, EpochSeconds(clockSecondsProvider()),
        )
        if (revisionProvider() != revision) throw StoreFailure(CoreStoreError.Stale)
        return stores.dismissDetected(request).requireStore()
    }

    /** Publish both sides of a title correction only after the native batch commits. */
    suspend fun upsertHealthConnectWorkouts(rows: List<WorkoutRow>, legacyTitles: List<WorkoutRow>) {
        if (legacyTitles.isEmpty()) return upsertWorkouts(rows)
        dao.replaceHealthConnectWorkouts(rows, legacyTitles)
        access.mirror("workout", (rows + legacyTitles).map(::workoutKey))
    }

    /**
     * #64: bulk-delete the selected sessions, routing per class exactly like the single-row path
     * (detected -> durable dismiss, manual -> delete). Imported rows are never selectable so never reach
     * here. The caller reloads afterwards.
     */
    suspend fun bulkDeleteWorkouts(rows: List<WorkoutRow>) {
        for (row in rows.distinctBy(::workoutKey)) {
            when {
                isDetectedWorkout(row.source) -> dismissDetected(row)
                isStrapNativeWorkout(row.source) -> com.noop.core.CoreUndo.deleteWorkout(row)
            }
        }
    }

    suspend fun sleepSessionsForDevice(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.sleepSessions(deviceId, from, to, limit)

    /**
     * The user's learned habitual midsleep (local time-of-day seconds) for [deviceId], or null under
     * [com.noop.analytics.SleepStageTotals.HABITUAL_MIN_DAYS] of history (cold-start). Computed EXACTLY as
     * `IntelligenceEngine.computeHabitualSleep` does , the SAME raw imported + computed ("-noop")
     * sleep-session union, one HistoryBlock per session (effective bounds, dayKey = the LOCAL calendar day
     * of the midpoint), deferring to the SAME shared [com.noop.analytics.SleepStageTotals.habitualMidsleepSec]
     * pure function , so the Sleep tab's main-night pick aligns to the same value the analytics rollup used.
     * The whole point of #547: the UI hero and the analytics daily total resolve to the SAME block for a
     * shift/late sleeper, not just at cold-start. Reads a wide window so the distinct-day count comfortably
     * clears the threshold; `habitualMidsleepSec` keeps the longest block per day, so window/order/source
     * merge differences wash out. Mirrors Swift `Repository.habitualMidsleepSec`. (#547)
     */
    suspend fun habitualMidsleepSec(deviceId: String, days: Int = 4000): Long? {
        val now = clockSecondsProvider()
        val zone = GooseSessionClocks.current().zone
        val offsetSec = zone.rules.getOffset(java.time.Instant.ofEpochSecond(now)).totalSeconds.toLong()
        val todayKey = com.noop.analytics.DayTimeCodec.dayString(now, offsetSec)
        val todayDate = java.time.LocalDate.parse(todayKey)
        // Align query window cleanly to local calendar day boundaries so (lo, hi) matches the cache key 1:1
        // and refreshes deterministically on local day rollover or timezone shift (W6.2 P2 #5).
        val lo = todayDate.minusDays(days.toLong()).atStartOfDay(zone).toEpochSecond()
        val hi = todayDate.plusDays(2L).atStartOfDay(zone).toEpochSecond() - 1L
        val rev = revisionProvider()
        val scope = com.noop.core.CoreReadCache.storeScopeProvider()
        val cacheKey = "$scope|$rev|${zone.id}|$deviceId|$days|$offsetSec|$todayKey|$lo..$hi"
        synchronized(habitualMidsleepLock) {
            if (habitualMidsleepCache.containsKey(cacheKey)) {
                return habitualMidsleepCache[cacheKey]
            }
        }
        // Parity plan 1.3: the core learns it from the mirrored sleep lane (`StoreReader.habitualMidsleepSec`).
        val computedResult: Long? = access.coreLaneRead {
            com.noop.core.CoreSleepSessions.habitualMidsleep(lo, hi, offsetSec)
        }?.let { it.getOrNull() } ?: run {
            // W6.2 F05: keyset-paged per source so 3,650-day histories (>4,000 blocks) never clip.
            val rawIds = access.rawWhoopSourceIds(deviceId)
            val imported = dedupSleepBlocks(rawIds.flatMap { sleepSessionsPaged(it, lo, hi) })
            val computed = dedupSleepBlocks(rawIds.map(access::computedDeviceId).flatMap { sleepSessionsPaged(it, lo, hi) })
            val blocks = (imported + computed).mapNotNull { s ->
                val start = s.effectiveStartTs
                val end = s.endTs
                if (end <= start) {
                    null
                } else {
                    val mid = start + (end - start) / 2
                    com.noop.analytics.SleepStageTotals.HistoryBlock(
                        start, end, com.noop.analytics.DayTimeCodec.dayString(mid, offsetSec),
                    )
                }
            }
            com.noop.analytics.SleepStageTotals.habitualMidsleepSec(blocks, offsetSec)
        }
        synchronized(habitualMidsleepLock) {
            habitualMidsleepCache[cacheKey] = computedResult
            while (habitualMidsleepCache.size > 16) {
                val firstKey = habitualMidsleepCache.keys.firstOrNull() ?: break
                habitualMidsleepCache.remove(firstKey)
            }
        }
        return computedResult
    }

    /** Workouts whose startTs falls in [from, to] (unix seconds), oldest first, row-limited. */
    suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT): List<WorkoutRow> =
        dao.workouts(deviceId, from, to, limit)

    /** Scalar COUNT twin of [workouts] (exact total, no row limit) for count badges. */
    suspend fun workoutsCount(deviceId: String, from: Long, to: Long): Int =
        dao.workoutsCount(deviceId, from, to)

    /** #1058: SUM of per-session `steps` over one source's workouts with startTs in [from, to). */
    suspend fun sumWorkoutSteps(deviceId: String, from: Long, to: Long): Int =
        dao.sumWorkoutSteps(deviceId, from, to)

    /** Journal entries for the inclusive day range [from, to] (YYYY-MM-DD), oldest first. */
    suspend fun journal(deviceId: String, from: String, to: String): List<JournalEntry> {
        val core = access.coreInputs
        return if (core != null) { access.ensureSharedJournalHydration(); core.journal(deviceId, from, to) }
        else dao.journal(deviceId, from, to)
    }

    /**
     * Sleep sessions for [deviceId] in [from, to] (unix seconds) MERGED with the computed
     * "<deviceId>-noop" sessions. Imported sessions win per night-end day; computed sessions
     * gap-fill. Port of macOS Repository.mergeSleep. Sorted by startTs ascending.
     *
     * Both buckets are the UNION of (active id) AND the canonical "my-whoop" (SPINE / #814 + HIGH-2): the
     * WHOOP-export sleep import stays anchored on the canonical id while a re-added strap records live
     * nights under its fresh id, so a union keeps imported nights visible after a re-add. [mergeSleep] keys
     * each bucket by night-end day, LAST entry winning, so within a bucket the source ids are concatenated
     * canonical-FIRST then active-LAST, so the active (re-added/live) night wins a day both ids cover, and the
     * canonical (imported) night fills a day only it has. Single-WHOOP installs resolve to "my-whoop" only
     * ⇒ a single source per bucket and byte-identical behaviour.
     */
    suspend fun sleepSessionsMerged(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int = WhoopRepository.DEFAULT_LIMIT,
    ): List<SleepSession> = mergeSleep(
        imported = WhoopSampleQueryStore.importedSourceIdsFor(deviceId).reversed().flatMap { dao.sleepSessions(it, from, to, limit) },
        computed = WhoopSampleQueryStore.computedSourceIdsFor(deviceId).reversed().flatMap { dao.sleepSessions(it, from, to, limit) },
    )

    /** ALL imported sleep BLOCKS across every registered WHOOP (active first, archived included,
     *  canonical last), keeping every session
     *  per day (a nap + a main night both survive) and collapsing near-identical nights
     *  recorded under different union ids, active strap FIRST so it keeps the surviving copy. The
     *  Sleep tab's chevron walk reads this instead of the single canonical id, so a night recorded under
     *  a re-added strap's fresh id still surfaces (the downstream per-day imported-wins split is the
     *  caller's, exactly as before). Mirrors Swift Repository.unionSleepSessions. */
    suspend fun sleepSessionsUnion(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<SleepSession> =
        // Parity plan 1.3: the core's union over the mirrored sleep lane (`StoreReader.unionSleepSessions`).
        access.coreLaneRead { com.noop.core.CoreSleepSessions.union(false, from, to, limit, deviceId) }
            ?: dedupSleepBlocks(access.rawWhoopSourceIds(deviceId).flatMap { dao.sleepSessions(it, from, to, limit) })

    /** The COMPUTED ("-noop") twin of [sleepSessionsUnion]: all computed sleep blocks across the computed
     *  union ids, near-identical nights collapsed (active's computed sibling first). Mirrors Swift
     *  Repository.unionComputedSleepSessions. */
    suspend fun computedSleepSessionsUnion(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<SleepSession> {
        access.coreLaneRead { com.noop.core.CoreSleepSessions.union(true, from, to, limit, access.computedDeviceId(deviceId)) }?.let { return it }
        val ids = access.computedWhoopSourceIds(deviceId)
        return dedupSleepBlocks(ids.flatMap { dao.sleepSessions(it, from, to, limit) })
    }

    /**
     * W6.2 F05: Keyset-paged sleep-session reader over `[from, to]` for a single [deviceId].
     * Uses strict PK `(deviceId, startTs)` cursor (`cursorFrom = last.startTs + 1`) so 3,650-day
     * histories with 7,300+ sleep blocks (nights + naps + splits) NEVER silently clip at 4,000 rows.
     * Exhausting [maxPages] while more rows remain throws explicitly instead of silently truncating.
     */
    internal suspend fun sleepSessionsPaged(
        deviceId: String,
        from: Long,
        to: Long,
        pageSize: Int = WhoopRepository.SLEEP_PAGE_SIZE,
        maxPages: Int = WhoopRepository.MAX_KEYSET_PAGES,
    ): List<SleepSession> {
        require(pageSize >= 1) { "pageSize must be >= 1" }
        require(maxPages >= 1) { "maxPages must be >= 1" }
        if (to < from) return emptyList()
        val out = ArrayList<SleepSession>()
        var cursorFrom = from
        var pages = 0
        while (cursorFrom <= to && pages < maxPages) {
            val page = dao.sleepSessions(deviceId, cursorFrom, to, pageSize)
            if (page.isEmpty()) return out
            out.addAll(page)
            pages++
            if (page.size < pageSize) return out
            val lastStart = page.last().startTs
            if (lastStart >= to || lastStart == Long.MAX_VALUE) return out
            cursorFrom = lastStart + 1L
        }
        if (cursorFrom <= to && dao.sleepSessions(deviceId, cursorFrom, to, 1).isNotEmpty()) {
            throw IllegalStateException(
                "sleepSessionsPaged exceeded maxPages=$maxPages (pageSize=$pageSize) for deviceId=$deviceId; refusing silent truncation",
            )
        }
        return out
    }

    /**
     * W6.2 F12 / P2 #4: True SQL composite `(startTs, sport)` keyset-paged workout reader over `[from, to]`
     * for a single [deviceId] using ZERO `OFFSET` clauses. Pages strictly over PK `(deviceId, startTs, sport)`
     * until an empty or short page, handling full-tie pages and upper-bound ties seamlessly, and throwing
     * explicitly if [maxPages] is exhausted while more rows remain (zero silent truncation).
     */
    internal suspend fun workoutsPaged(
        deviceId: String,
        from: Long,
        to: Long,
        pageSize: Int = WhoopRepository.WORKOUT_PAGE_SIZE,
        maxPages: Int = WhoopRepository.MAX_KEYSET_PAGES,
    ): List<WorkoutRow> {
        require(pageSize >= 1) { "pageSize must be >= 1" }
        require(maxPages >= 1) { "maxPages must be >= 1" }
        if (to < from) return emptyList()
        val out = ArrayList<WorkoutRow>()
        var lastTs: Long? = null
        var lastSport: String? = null
        var pages = 0
        while (pages < maxPages) {
            val page = if (lastTs == null) {
                dao.workouts(deviceId, from, to, pageSize)
            } else {
                dao.workoutsPage(deviceId, lastTs, lastSport!!, to, pageSize)
            }
            if (page.isEmpty()) return out
            out.addAll(page)
            pages++
            if (page.size < pageSize) return out
            val tail = page.last()
            lastTs = tail.startTs
            lastSport = tail.sport
        }
        if (dao.workoutsPage(deviceId, lastTs!!, lastSport!!, to, 1).isNotEmpty()) {
            throw IllegalStateException(
                "workoutsPaged exceeded maxPages=$maxPages (pageSize=$pageSize) for deviceId=$deviceId; refusing silent truncation",
            )
        }
        return out
    }

    suspend fun allSleepSessionsUnion(deviceId: String, days: Int = 4000): List<SleepSession> {
        val zone = GooseSessionClocks.current().zone
        val now = clockSecondsProvider()
        val lo = now - days * 86_400L
        val hi = now + 86_400L
        val rawIds = access.rawWhoopSourceIds(deviceId)
        val imported = dedupSleepBlocks(rawIds.flatMap { sleepSessionsPaged(it, lo, hi) })
        val computed = dedupSleepBlocks(rawIds.map(access::computedDeviceId).flatMap { sleepSessionsPaged(it, lo, hi) })
        fun endDay(s: SleepSession) = wakeDayKey(s, zone)
        val importedDays = imported.mapTo(HashSet(), ::endDay)
        val computedKept = computed.filter { endDay(it) !in importedDays }
        return (imported + computedKept).sortedBy { it.effectiveStartTs }
    }

    /** Workouts over every registered WHOOP (active first, archived retained) plus canonical "my-whoop",
     *  matching [hrSamplesUnion] / [sleepSessionsUnion]. A re-added strap owns "whoop-<uuid>" while
     *  imports + prior data live under "my-whoop", so a read pinned to a SINGLE id strands the other's
     *  workouts — the Workouts screen then reads empty while Data Sources (which queries "my-whoop") shows
     *  them (#28). Exact-duplicate rows are dropped on the (startTs, sport) natural key, active-strap-first. */
    suspend fun workoutsUnion(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT): List<WorkoutRow> =
        dedupWorkoutsByKey(
            access.rawWhoopSourceIds(deviceId).flatMap { id ->
                if (limit >= WhoopRepository.DEFAULT_LIMIT) workoutsPaged(id, from, to)
                else dao.workouts(id, from, to, limit)
            },
        )

    /** The COMPUTED ("-noop") twin of [workoutsUnion], including grandfathered detected sessions retained
     *  under "<importedDeviceId>-noop", across the computed union ids. */
    suspend fun detectedWorkoutsUnion(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT): List<WorkoutRow> =
        dedupWorkoutsByKey(
            access.computedWhoopSourceIds(deviceId).flatMap { id ->
                if (limit >= WhoopRepository.DEFAULT_LIMIT) workoutsPaged(id, from, to)
                else dao.workouts(id, from, to, limit)
            },
        )


    companion object {
        /** A workout row is STRAP-NATIVE when NOOP recorded/scored it from a strap trace: a "manual"
         *  session or a detected bout (source "<id>-noop"). Everything else (Apple Health / Health Connect /
         *  WHOOP CSV / activity file) is IMPORTED and carries its own avg/max. Single source of truth for the
         *  classification shared by [fillWorkoutHrFromStrap] and [workoutHrDeviceIds]. */
        fun isStrapNativeWorkout(source: String): Boolean {
            return when (com.noop.domain.WorkoutEditing.classify(source)) {
                com.noop.domain.WorkoutSource.MANUAL, com.noop.domain.WorkoutSource.DETECTED -> true
                else -> false
            }
        }

        /** A workout row is DETECTED when the engine scored it from a strap trace it recorded itself
         *  (source "<id>-noop"). This is the strict subset of [isStrapNativeWorkout] whose stored deviceId is
         *  RELIABLY the strap that recorded it. A "manual" row's is not: it holds whatever its creator passed
         *  — the "my-whoop" placeholder from the Workouts screen, or the active strap id from the auto-workout
         *  nudge — so manual rows read the union instead (see [workoutHrDeviceIds]). */
        fun isDetectedWorkout(source: String): Boolean = com.noop.domain.WorkoutEditing.classify(source) == com.noop.domain.WorkoutSource.DETECTED

        /** #510/#836: the device id(s) whose `hrSample` rows back a workout's Avg HR / calories / Effort
         *  recompute. A DETECTED row was charted from its OWN strap's trace, so read HR under that strap —
         *  strip the computed "-noop" suffix to reach the raw hrSample id (a detected row lives under
         *  "<id>-noop", its HR under "<id>"). Everything else — a MANUAL row or an IMPORTED one — reads the
         *  #814 UNION via [importedSourceIdsFor] (active strap ∪ canonical "my-whoop", active first), the
         *  same window #77 fills IMPORTED rows from. Byte-identical to the Swift twin
         *  (`Repository.workoutHrDeviceIds`), which has always kept only DETECTED on the single-id path.
         *
         *  Why MANUAL cannot key on its own `rowDeviceId`: [com.noop.domain.WorkoutEditing.buildManualRow]
         *  stores whatever `deviceId` its CALLER passes, and the two callers disagree — the Workouts screen
         *  passes the canonical "my-whoop" placeholder, while the old Today auto-detect card deliberately
         *  passes the ACTIVE strap id (mirroring iOS `saveDetectedWorkout`). Both write source "manual", so
         *  the source string cannot tell them apart. Keying on the stored id therefore served the nudge rows
         *  and broke the placeholder ones: a manual workout on a SECOND WHOOP ("whoop-<mac>") or any re-added
         *  strap read the empty "my-whoop" window, leaving Avg HR un-reconciled and a null Effort
         *  un-recomputed (#836).
         *
         *  The union costs a nudge-created row its exact recording strap once the ACTIVE strap changes, which
         *  is deliberate and degrades safely in both directions: an empty window returns the row untouched
         *  (the `stats.n < minSamples` guard below), preserving whatever Avg HR was stored, and a non-empty
         *  one is the same wearer over the same interval — a re-added strap re-banks that history under its
         *  fresh id. A single-WHOOP install still resolves to one id, so nothing changes there.
         *  (This fill only sets avgHr/maxHr/strain; calories come from the detector.) */
        fun workoutHrDeviceIds(source: String, rowDeviceId: String, activeStrapId: String): List<String> =
            if (isDetectedWorkout(source)) listOf(StoredSource(rowDeviceId).rawId)
            else WhoopSampleQueryStore.importedSourceIdsFor(activeStrapId)

        /**
         * Augmented AVL interval tree keyed by `(effectiveStartTs, insertionSeq)` storing subtree
         * `maxEnd`. Enables exact order-preserving cross-source overlap queries in O(log K + hits)
         * instead of scanning every retained block in O(N^2) (W6.2 F01/P05).
         */
        private class SleepIntervalTree {
            private class Node(
                val start: Long,
                val end: Long,
                val seq: Int,
                val session: SleepSession,
            ) {
                var maxEnd: Long = end
                var height: Int = 1
                var left: Node? = null
                var right: Node? = null
            }

            private var root: Node? = null
            private var nextSeq: Int = 0

            fun insert(start: Long, end: Long, session: SleepSession) {
                root = insertNode(root, start, end, nextSeq++, session)
            }

            fun anyOverlapMatch(
                qStart: Long,
                qEnd: Long,
                onCandidate: () -> Unit,
                predicate: (SleepSession) -> Boolean,
            ): Boolean = queryNode(root, qStart, qEnd, onCandidate, predicate)

            private fun height(n: Node?): Int = n?.height ?: 0

            private fun update(n: Node) {
                val lh = height(n.left)
                val rh = height(n.right)
                n.height = 1 + if (lh > rh) lh else rh
                var m = n.end
                n.left?.let { if (it.maxEnd > m) m = it.maxEnd }
                n.right?.let { if (it.maxEnd > m) m = it.maxEnd }
                n.maxEnd = m
            }

            private fun rotateRight(y: Node): Node {
                val x = y.left!!
                val t2 = x.right
                x.right = y
                y.left = t2
                update(y)
                update(x)
                return x
            }

            private fun rotateLeft(x: Node): Node {
                val y = x.right!!
                val t2 = y.left
                y.left = x
                x.right = t2
                update(x)
                update(y)
                return y
            }

            private fun rebalance(n: Node): Node {
                update(n)
                val bf = height(n.left) - height(n.right)
                if (bf > 1) {
                    val left = n.left!!
                    if (height(left.left) < height(left.right)) {
                        n.left = rotateLeft(left)
                    }
                    return rotateRight(n)
                }
                if (bf < -1) {
                    val right = n.right!!
                    if (height(right.right) < height(right.left)) {
                        n.right = rotateRight(right)
                    }
                    return rotateLeft(n)
                }
                return n
            }

            private fun insertNode(node: Node?, start: Long, end: Long, seq: Int, session: SleepSession): Node {
                if (node == null) return Node(start, end, seq, session)
                if (start < node.start || (start == node.start && seq < node.seq)) {
                    node.left = insertNode(node.left, start, end, seq, session)
                } else {
                    node.right = insertNode(node.right, start, end, seq, session)
                }
                return rebalance(node)
            }

            private fun queryNode(
                node: Node?,
                qStart: Long,
                qEnd: Long,
                onCandidate: () -> Unit,
                predicate: (SleepSession) -> Boolean,
            ): Boolean {
                if (node == null || node.maxEnd <= qStart) return false
                if (node.left != null && node.left!!.maxEnd > qStart) {
                    if (queryNode(node.left, qStart, qEnd, onCandidate, predicate)) return true
                }
                if (node.start < qEnd && node.end > qStart) {
                    onCandidate()
                    if (predicate(node.session)) return true
                }
                if (node.start < qEnd && node.right != null && node.right!!.maxEnd > qStart) {
                    if (queryNode(node.right, qStart, qEnd, onCandidate, predicate)) return true
                }
                return false
            }
        }

        /** Keep the active source's copy of a night when another source recorded nearly the same interval.
         *  A majority of BOTH intervals must overlap, preserving a short nap inside a long night.
         *  Separate blocks from one source remain distinct, including split sleeps.
         *  W6.2 F01: uses per-device augmented AVL interval trees to preserve exact input-order
         *  first-kept semantics in O(N log N) for sparse multi-year histories. (#1008) */
        internal fun dedupSleepBlocks(sessions: List<SleepSession>): List<SleepSession> =
            dedupSleepBlocksWithStats(sessions).first

        /** Production dedup returning `(kept, candidateComparisons)` for deterministic P05 complexity guards. */
        internal fun dedupSleepBlocksWithStats(sessions: List<SleepSession>): Pair<List<SleepSession>, Long> {
            val seen = HashSet<Pair<Long, Long>>(sessions.size * 2)
            val kept = ArrayList<SleepSession>(sessions.size)
            val treesByDevice = LinkedHashMap<String, SleepIntervalTree>()
            var comparisons = 0L

            for (session in sessions) {
                if (!seen.add(session.startTs to session.endTs)) continue
                val start = session.effectiveStartTs
                val end = session.endTs
                val duration = end - start
                var duplicate = false
                if (duration > 0L) {
                    for ((otherDevice, tree) in treesByDevice) {
                        if (otherDevice == session.deviceId) continue
                        val matched = tree.anyOverlapMatch(
                            qStart = start,
                            qEnd = end,
                            onCandidate = { comparisons++ },
                        ) { other ->
                            val otherStart = other.effectiveStartTs
                            val otherDuration = other.endTs - otherStart
                            val overlap = minOf(end, other.endTs) - maxOf(start, otherStart)
                            otherDuration > 0L && overlap > duration / 2L && overlap > otherDuration / 2L
                        }
                        if (matched) {
                            duplicate = true
                            break
                        }
                    }
                }
                if (!duplicate) {
                    kept.add(session)
                    if (duration > 0L) {
                        treesByDevice.getOrPut(session.deviceId) { SleepIntervalTree() }
                            .insert(start, end, session)
                    }
                }
            }
            return kept to comparisons
        }

        /** Drop exact-duplicate workouts sharing an identical (startTs, sport) natural key — the same
         *  session read under two #814 union ids — keeping the FIRST seen (callers pass active-strap-first
         *  lists). Twin of [dedupSleepBlocks]. (#28) */
        internal fun dedupWorkoutsByKey(rows: List<WorkoutRow>): List<WorkoutRow> {
            val seen = HashSet<Pair<Long, String>>()
            return rows.filter { seen.add(it.startTs to it.sport) }
        }

        private fun wakeDayKey(session: SleepSession, zone: java.time.ZoneId): String {
            val instant = java.time.Instant.ofEpochSecond(session.endTs)
            val offset = zone.rules.getOffset(instant).totalSeconds.toLong()
            return com.noop.analytics.DayTimeCodec.dayString(session.endTs, offset)
        }

        /**
         * The set of LOCAL wake-days that carry a user-edited sleep session , keyed exactly as
         * `DailyMetric.day` (the engine's offset-local-day keyer, matching [mergeSleep]'s endDay). Drives
         * the H5 edit-merge precedence in [mergeDaily]. Port of macOS Repository.userEditedDays.
         */
        internal fun userEditedDays(sessions: List<SleepSession>): Set<String> {
            val zone = GooseSessionClocks.current().zone
            val days = HashSet<String>()
            for (s in sessions) {
                if (s.userEdited) days.add(wakeDayKey(s, zone))
            }
            return days
        }

        /**
         * Same precedence for sleep sessions, keyed by the LOCAL day the night ends on (#304).
         * Brought into line with macOS Repository.mergeSleep, which keys on the local wake-day. A
         * UTC key put a night that ends after local-but-before-UTC midnight (a UTC+ user waking
         * early) under yesterday's UTC date, so the dashboard's local "today" read missed it and
         * surfaced the previous night. The local key matches how IntelligenceEngine buckets nights
         * and how the resolver looks up "today". REUSES the existing
         * `DayTimeCodec.dayString(ts, offsetSec)` overload , do NOT add a new offset overload,
         * it clashes on the JVM signature and breaks the build.
         */
        internal fun mergeSleep(
            imported: List<SleepSession>,
            computed: List<SleepSession>,
        ): List<SleepSession> {
            val zone = GooseSessionClocks.current().zone
            return mergeSleepRichness(imported, computed, { wakeDayKey(it, zone) }).sortedBy { it.startTs }
        }

        /** Imported-wins-per-day sleep merge WITH the #241 richness exception, returned UNSORTED so callers
         *  can apply their own sort/keyer. [mergeSleep] is this keyed by local wake-day + sorted by startTs;
         *  the Sleep screen (SleepScreen) keys the same way but sorts by effectiveStartTs (#395), so it calls
         *  this directly to get the SAME richness rule the browse/CSV path uses.
         *
         *  #715 — preserve EVERY session (a day with a main night + a nap must keep both). Richness exception
         *  (ryanbr/noop#241): a sparse import (no stage data on ANY of its sessions that day) must NOT clobber
         *  a computed day that HAS stage data — otherwise a stage-less WHOOP/Apple/HC re-import blanks the
         *  stage breakdown for a night the strap fully staged. Days where the import carries stages, or where
         *  neither side does, keep the imported-wins rule. Mirrors WhoopStore.SleepMerge (SleepMergeTests).
         *
         *  Richness is a RANK, not a yes/no ([richness]): 2 = stages covering the span they claim, 1 =
         *  stages present but HOLED, 0 = none — and the computed day wins only when it OUT-RANKS the
         *  import. Collapsing 1 and 0 gives back the original presence rule exactly, so this is a strict
         *  generalisation: every case #241 decided it still decides the same way. What changes is the pair
         *  the old rule could not express — a holed import (a device hypnogram assembled from records that
         *  arrived incomplete: many segments, a fraction of the span) against a COMPLETE computed night,
         *  which used to go to the import and now goes to the night that actually covers itself. */
        internal fun mergeSleepRichness(
            imported: List<SleepSession>,
            computed: List<SleepSession>,
            endDay: (SleepSession) -> String,
        ): List<SleepSession> {
            val importedByDay = imported.groupBy(endDay)
            val computedByDay = computed.groupBy(endDay)
            val out = ArrayList<SleepSession>(imported.size + computed.size)
            for ((day, imp) in importedByDay) {
                val comp = computedByDay[day]
                if (comp != null && dayRichness(comp) > dayRichness(imp)) {
                    out.addAll(comp)   // richer computed day survives a poorer import
                } else {
                    out.addAll(imp)    // imported wins its day (unchanged rule)
                }
            }
            for ((day, comp) in computedByDay) if (day !in importedByDay) out.addAll(comp)
            return out
        }

        /** How much of a night this session's stages actually describe: 2 = covers its span, 1 = present
         *  but HOLED, 0 = none. A timeline whose coverage cannot be measured (the imported minute-dict
         *  shape, which has no timestamps) is never holed, so it ranks 2 — imports keep being judged on
         *  presence exactly as they always were, and this gate cannot reach them.
         *  Twin of WhoopStore.SleepMerge.richness. */
        private fun richness(s: SleepSession): Int = SleepSessionUpsertPolicy.richness(s)

        /** A day's richness is that of its BEST session — a day with a fully-staged main night plus an
         *  unstaged nap is a staged day (#715 keeps every session of the winning day either way).
         *  Twin of WhoopStore.SleepMerge.dayRichness. */
        private fun dayRichness(sessions: List<SleepSession>): Int =
            sessions.fold(0) { acc, s -> maxOf(acc, richness(s)) }
    }
}
