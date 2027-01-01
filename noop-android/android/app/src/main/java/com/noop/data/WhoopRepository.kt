package com.noop.data

import android.content.Context
import com.noop.core.CoreRuntime
import com.noop.core.CoreUserInputs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Thin repository facade over [WhoopStreamWriter], [WhoopSleepAndWorkoutStore], and [WhoopSampleQueryStore].
 * Keeps public/internal seams stable for UI, BLE, ingest, and test callers while keeping persistence modular.
 */
class WhoopRepository(
    private val dao: WhoopDao,
    private val transactor: Transactor = object : Transactor {
        override suspend fun <R> run(block: suspend () -> R): R = block()
    },
    private val coreInputs: CoreUserInputs? = null,
    private val inputLanes: com.noop.core.CoreInputLanes? = null,
    registry: com.noop.core.StorePort? = null,
) {
    var coreReads: () -> Boolean = { false }
    var routePointsDir: java.io.File? = null
    @Volatile internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    @Volatile internal var revisionProvider: () -> Long = { CoreRuntime.dataRevision.value }
    @Volatile internal var clockSeconds: () -> Long = { com.noop.domain.GooseSessionClocks.current().nowSec() }

    private val mergedRangeCache = com.noop.core.CoreReadCache(maxEntries = 32, maxApproxBytes = 4L * 1024L * 1024L)
    private val stepRevisionIndex = StepDataRevisionIndex()

    interface Transactor {
        suspend fun <R> run(block: suspend () -> R): R
    }

    private val laneAccess = WhoopCoreLaneAccess(
        dao = dao,
        transactor = transactor,
        coreInputs = coreInputs,
        inputLanes = inputLanes,
        coreReads = { coreReads() },
        registry = registry,
    )

    internal val streamWriter = WhoopStreamWriter(
        dao = dao,
        transactor = transactor,
        access = laneAccess,
        stepRevisionIndex = stepRevisionIndex,
        ioDispatcherProvider = { ioDispatcher },
    )

    internal val sleepAndWorkouts = WhoopSleepAndWorkoutStore(
        dao = dao,
        transactor = transactor,
        access = laneAccess,
        routePointsDirProvider = { routePointsDir },
        clockSecondsProvider = { clockSeconds() },
        revisionProvider = { revisionProvider() },
        mergedRangeCache = mergedRangeCache,
    )

    internal val sampleQueries = WhoopSampleQueryStore(
        dao = dao,
        transactor = transactor,
        access = laneAccess,
        stepRevisionIndex = stepRevisionIndex,
        ioDispatcherProvider = { ioDispatcher },
        revisionProvider = { revisionProvider() },
        clockSecondsProvider = { clockSeconds() },
        mergedRangeCache = mergedRangeCache,
    )

    val sleepSampleRevision: StateFlow<Long> get() = streamWriter.sleepSampleRevision
    val batteryRevision: StateFlow<Long> get() = streamWriter.batteryRevision

    constructor(
        db: WhoopDatabase,
        sharedInputs: CoreUserInputs? = null,
        lanes: com.noop.core.CoreInputLanes? = null,
    ) : this(
        dao = db.whoopDao(),
        transactor = object : Transactor {
            override suspend fun <R> run(block: suspend () -> R): R = block()
        },
        coreInputs = sharedInputs,
        inputLanes = lanes,
        registry = com.noop.core.StorePort,
    )

    fun clearReadCache() = mergedRangeCache.clear()
    suspend fun ensureSharedJournalHydration() = laneAccess.ensureSharedJournalHydration()
    fun computedDeviceId(deviceId: String): String = laneAccess.computedDeviceId(deviceId)
    fun importedSourceIds(activeDeviceId: String): List<String> = importedSourceIdsFor(activeDeviceId)
    fun computedSourceIds(activeDeviceId: String): List<String> = computedSourceIdsFor(activeDeviceId)

    suspend fun upsertDevice(id: String, mac: String? = null, name: String? = null) = streamWriter.upsertDevice(id, mac, name)
    suspend fun setDeviceModel(id: String, model: String) = streamWriter.setDeviceModel(id, model)
    suspend fun pairedDevices(): List<PairedDeviceRow> = streamWriter.pairedDevices()
    suspend fun rawSampleCountsByDevice(from: Long, to: Long): List<Pair<String, Int>> = streamWriter.rawSampleCountsByDevice(from, to)
    suspend fun insert( streams: StreamBatch, deviceId: String, clock: WriteClock, v18AuxRetentionRows: Int = V18_AUX_RETENTION_ROWS, v18AuxPruneEveryRows: Int = V18_AUX_PRUNE_EVERY_ROWS, ppgWaveformRetentionRows: Int = PPG_WAVEFORM_RETENTION_ROWS, ppgWaveformPruneEveryRows: Int = PPG_WAVEFORM_PRUNE_EVERY_ROWS, ecgWaveformRetentionRows: Int = ECG_WAVEFORM_RETENTION_ROWS, ecgWaveformPruneEveryRows: Int = ECG_WAVEFORM_PRUNE_EVERY_ROWS, ): InsertCounts = streamWriter.insert(streams, deviceId, clock, v18AuxRetentionRows, v18AuxPruneEveryRows, ppgWaveformRetentionRows, ppgWaveformPruneEveryRows, ecgWaveformRetentionRows, ecgWaveformPruneEveryRows)
    fun storedByCore(streams: StreamBatch, deviceId: String, new: Map<String, Int>): InsertCounts = streamWriter.storedByCore(streams, deviceId, new)
    fun stepDataRevisionSignature(deviceId: String, onset: Long, endExclusive: Long): String = streamWriter.stepDataRevisionSignature(deviceId, onset, endExclusive)
    suspend fun hrFingerprint(): String = sampleQueries.hrFingerprint()
    suspend fun analysisFingerprint(): String = sampleQueries.analysisFingerprint()
    suspend fun hrFingerprintWindow(deviceId: String, from: Long, to: Long): Pair<Int, Long> = sampleQueries.hrFingerprintWindow(deviceId, from, to)
    suspend fun hasHrInWindow(deviceId: String, from: Long, to: Long): Boolean = sampleQueries.hasHrInWindow(deviceId, from, to)
    suspend fun gravityFingerprintWindow(deviceId: String, from: Long, to: Long): Pair<Int, Long> = sampleQueries.gravityFingerprintWindow(deviceId, from, to)
    suspend fun dayStreamFingerprint(deviceId: String, from: Long, to: Long): String = sampleQueries.dayStreamFingerprint(deviceId, from, to)
    suspend fun upsertDailyMetrics(days: List<DailyMetric>) = streamWriter.upsertDailyMetrics(days)
    suspend fun upsertSleepSessions(sessions: List<SleepSession>) = sleepAndWorkouts.upsertSleepSessions(sessions)
    suspend fun deleteComputedDailyInRange(deviceId: String, from: String, to: String) = streamWriter.deleteComputedDailyInRange(deviceId, from, to)
    suspend fun replaceComputedScoreWindow( deviceId: String, from: String, to: String, dailyMetrics: List<DailyMetric>, metricPoints: List<MetricSeriesRow>, provenance: List<ScoreInputProvenanceRow>, replaceMetricKeys: List<String> = emptyList(), replaceMetricSourceIds: List<String> = listOf(deviceId), ) = streamWriter.replaceComputedScoreWindow(deviceId, from, to, dailyMetrics, metricPoints, provenance, replaceMetricKeys, replaceMetricSourceIds)
    suspend fun computedDailyUnion(activeStrapId: String, from: String, to: String): List<DailyMetric> = sampleQueries.computedDailyUnion(activeStrapId, from, to)
    fun computedDailyUnionFlow(activeStrapId: String, from: String, to: String): Flow<List<DailyMetric>> = sampleQueries.computedDailyUnionFlow(activeStrapId, from, to)
    fun importedDailyUnionFlow(activeStrapId: String, from: String, to: String): Flow<List<DailyMetric>> = sampleQueries.importedDailyUnionFlow(activeStrapId, from, to)
    fun metricSeriesComputedUnionFlow( activeStrapId: String, key: String, from: String, to: String, ): Flow<List<MetricSeriesRow>> = sampleQueries.metricSeriesComputedUnionFlow(activeStrapId, key, from, to)
    suspend fun scoreInputSource(deviceId: String, day: String, key: String): String? = sampleQueries.scoreInputSource(deviceId, day, key)
    suspend fun upsertMetricSeriesWithProvenance( rows: List<MetricSeriesRow>, provenance: List<ScoreInputProvenanceRow>, ) = streamWriter.upsertMetricSeriesWithProvenance(rows, provenance)
    suspend fun editedSleepDays(deviceId: String): Set<String> = sleepAndWorkouts.editedSleepDays(deviceId)
    suspend fun undoDeleteSleepSession(session: SleepSession) = sleepAndWorkouts.undoDeleteSleepSession(session)
    suspend fun allowSleepReDetection(deviceId: String, startTs: Long) = sleepAndWorkouts.allowSleepReDetection(deviceId, startTs)
    suspend fun deleteSleepSessionRowOnly(session: SleepSession) = sleepAndWorkouts.deleteSleepSessionRowOnly(session)
    suspend fun healImplausibleTimestamps( nowSec: Long = com.noop.domain.GooseSessionClocks.current().nowSec(), today: String = java.time.Instant.ofEpochSecond(nowSec).atZone(com.noop.domain.GooseSessionClocks.current().zone).toLocalDate().toString(), minTs: Long = com.noop.protocol.MIN_PLAUSIBLE_UNIX, futureMargin: Long = com.noop.protocol.FUTURE_MARGIN, ): Int = streamWriter.healImplausibleTimestamps(nowSec, today, minTs, futureMargin)
    suspend fun addManualNap(startTs: Long, endTs: Long) = sleepAndWorkouts.addManualNap(startTs, endTs)
    suspend fun persistSessionMotion(deviceId: String, sessionStart: Long, motionEpochs: List<Double>): Int = sleepAndWorkouts.persistSessionMotion(deviceId, sessionStart, motionEpochs)
    suspend fun sessionMotion(deviceId: String, sessionStart: Long): List<Double>? = sleepAndWorkouts.sessionMotion(deviceId, sessionStart)
    suspend fun sessionMotions( activeStrapId: String, sessions: List<SleepSession>, ): Map<Long, List<Double>> = sleepAndWorkouts.sessionMotions(activeStrapId, sessions)
    suspend fun persistSessionSleepState(deviceId: String, sessionStart: Long, states: List<Int>): Int = sleepAndWorkouts.persistSessionSleepState(deviceId, sessionStart, states)
    suspend fun sessionSleepState(deviceId: String, sessionStart: Long): List<Int>? = sleepAndWorkouts.sessionSleepState(deviceId, sessionStart)
    suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>) = streamWriter.upsertMetricSeries(rows)
    suspend fun deleteMetricSeriesPoint(deviceId: String, day: String, key: String) = streamWriter.deleteMetricSeriesPoint(deviceId, day, key)
    suspend fun deleteMetricSeries(deviceId: String, key: String) = streamWriter.deleteMetricSeries(deviceId, key)
    suspend fun upsertJournal(rows: List<JournalEntry>) = streamWriter.upsertJournal(rows)
    suspend fun upsertWorkouts(rows: List<WorkoutRow>) = sleepAndWorkouts.upsertWorkouts(rows)
    internal suspend fun upsertHealthConnectWorkouts(rows: List<WorkoutRow>, legacyTitles: List<WorkoutRow>) =
        sleepAndWorkouts.upsertHealthConnectWorkouts(rows, legacyTitles)
    suspend fun persistWorkoutBackfills(rows: List<WorkoutRow>) = sleepAndWorkouts.persistWorkoutBackfills(rows)
    suspend fun upsertAppleDaily(rows: List<AppleDaily>) = streamWriter.upsertAppleDaily(rows)
    suspend fun upsertLiveSession(row: LiveSessionRow) = streamWriter.upsertLiveSession(row)
    suspend fun recordEvent(deviceId: String, ts: Long, kind: String, payloadJSON: String) = streamWriter.recordEvent(deviceId, ts, kind, payloadJSON)
    suspend fun recentLiveSessions(deviceId: String, limit: Int): List<LiveSessionRow> = sleepAndWorkouts.recentLiveSessions(deviceId, limit)
    suspend fun upsertLabMarkers(rows: List<LabMarkerRow>) = sleepAndWorkouts.upsertLabMarkers(rows)
    suspend fun deleteLabMarker(id: String): Boolean = sleepAndWorkouts.deleteLabMarker(id)
    suspend fun labMarkersByKey(deviceId: String, markerKey: String) = sleepAndWorkouts.labMarkersByKey(deviceId, markerKey)
    suspend fun labMarkersByCategory(deviceId: String, category: String): List<LabMarkerRow> = sleepAndWorkouts.labMarkersByCategory(deviceId, category)
    suspend fun markerKeysPresent(deviceId: String) = sleepAndWorkouts.markerKeysPresent(deviceId)
    suspend fun hrSamplesForDevice(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.hrSamplesForDevice(deviceId, from, to, limit)
    suspend fun hrSamplesFor(deviceIds: List<String>, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<HrSample> = sampleQueries.hrSamplesFor(deviceIds, from, to, limit)
    suspend fun hrUnionFingerprint(activeDeviceId: String, from: Long, to: Long): String = sampleQueries.hrUnionFingerprint(activeDeviceId, from, to)
    suspend fun hrSamplesUnion(activeDeviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<HrSample> = sampleQueries.hrSamplesUnion(activeDeviceId, from, to, limit)
    suspend fun rawHrSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.rawHrSamples(deviceId, from, to, limit)
    suspend fun hrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow> = sampleQueries.hrTimed(deviceId, from, to, limit)
    suspend fun rrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow> = sampleQueries.rrTimed(deviceId, from, to, limit)
    suspend fun ppgHrSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.ppgHrSamples(deviceId, from, to, limit)
    suspend fun ppgWaveformSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<PpgWaveformRow> = sampleQueries.ppgWaveformSamples(deviceId, from, to, limit)
    suspend fun v18AuxSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<V18AuxRow> = sampleQueries.v18AuxSamples(deviceId, from, to, limit)
    suspend fun hrBucketsForDevice(deviceId: String, from: Long, to: Long, bucketSeconds: Long = 300L) = sampleQueries.hrBucketsForDevice(deviceId, from, to, bucketSeconds)
    suspend fun hrBucketsFor(deviceIds: List<String>, from: Long, to: Long, bucketSeconds: Long = 300L): List<HrBucket> = sampleQueries.hrBucketsFor(deviceIds, from, to, bucketSeconds)
    suspend fun hrBucketsUnion(activeDeviceId: String, from: Long, to: Long, bucketSeconds: Long = 300L): List<HrBucket> = sampleQueries.hrBucketsUnion(activeDeviceId, from, to, bucketSeconds)
    suspend fun fillWorkoutHrFromStrap( rows: List<WorkoutRow>, strapDeviceId: String, minSamples: Long = 60, cap: Int = 300, ): List<WorkoutRow> = sampleQueries.fillWorkoutHrFromStrap(rows, strapDeviceId, minSamples, cap)
    suspend fun isWhoop5RrSource(deviceId: String, unlabelledAliasOfWhoop5: Boolean = false): Boolean = sampleQueries.isWhoop5RrSource(deviceId, unlabelledAliasOfWhoop5)
    suspend fun firstScorableWhoop5RrTs(deviceId: String): Long? = sampleQueries.firstScorableWhoop5RrTs(deviceId)
    suspend fun firstRecordedRrTs(deviceId: String): Long? = sampleQueries.firstRecordedRrTs(deviceId)
    suspend fun legacyWhoop5RrWithheld( deviceId: String, from: Long, to: Long, unlabelledAliasOfWhoop5: Boolean = false, ): Boolean = sampleQueries.legacyWhoop5RrWithheld(deviceId, from, to, unlabelledAliasOfWhoop5)
    suspend fun rawRrIntervalsForDevice(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<RrInterval> = sampleQueries.rawRrIntervalsForDevice(deviceId, from, to, limit)
    suspend fun rrIntervalsForDevice(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT, unlabelledAliasOfWhoop5: Boolean = false): List<RrInterval> = sampleQueries.rrIntervalsForDevice(deviceId, from, to, limit, unlabelledAliasOfWhoop5)
    suspend fun rrIntervalsUnion( activeDeviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT, ): List<RrInterval> = sampleQueries.rrIntervalsUnion(activeDeviceId, from, to, limit)
    suspend fun events(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.events(deviceId, from, to, limit)
    suspend fun standardHrContacts( deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT, ): List<StandardHrContactSample> = sampleQueries.standardHrContacts(deviceId, from, to, limit)
    suspend fun batterySamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.batterySamples(deviceId, from, to, limit)
    suspend fun batteryReadings(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.batteryReadings(deviceId, from, to, limit)
    suspend fun spo2Samples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.spo2Samples(deviceId, from, to, limit)
    suspend fun skinTempSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.skinTempSamples(deviceId, from, to, limit)
    suspend fun stepSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.stepSamples(deviceId, from, to, limit)
    suspend fun stepSampleBefore(deviceId: String, onset: Long): StepSample? = sampleQueries.stepSampleBefore(deviceId, onset)
    suspend fun hasStepActivityClasses(deviceId: String, onset: Long, endExclusive: Long): Boolean = sampleQueries.hasStepActivityClasses(deviceId, onset, endExclusive)
    suspend fun stepTimestampCoverage(deviceId: String, onset: Long, endExclusive: Long): StepTimestampCoverage = sampleQueries.stepTimestampCoverage(deviceId, onset, endExclusive)
    suspend fun stepSamplesPage( deviceId: String, afterExclusive: Long, endExclusive: Long, limit: Int, ): List<StepSample> = sampleQueries.stepSamplesPage(deviceId, afterExclusive, endExclusive, limit)
    suspend fun sleepStateSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<SleepStateRow> = sampleQueries.sleepStateSamples(deviceId, from, to, limit)
    suspend fun stepActivityClassLatestUnion(activeDeviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): Int? = sampleQueries.stepActivityClassLatestUnion(activeDeviceId, from, to, limit)
    suspend fun dismissedDetected(strapDeviceId: String = WHOOP_SOURCE): List<DismissedWorkout> = sleepAndWorkouts.dismissedDetected(strapDeviceId)
    suspend fun dismissedDetectedUnion(activeDeviceId: String): List<DismissedWorkout> = sleepAndWorkouts.dismissedDetectedUnion(activeDeviceId)
    suspend fun dismissedSleeps(strapDeviceId: String = WHOOP_SOURCE): List<DismissedSleep> = sleepAndWorkouts.dismissedSleeps(strapDeviceId)
    suspend fun dismissedSleepsUnion(activeDeviceId: String): List<DismissedSleep> = sleepAndWorkouts.dismissedSleepsUnion(activeDeviceId)
    suspend fun workout(key: org.json.JSONObject): WorkoutRow? = sleepAndWorkouts.workout(key)
    suspend fun saveTypedWorkout(
        start: Long, end: Long, sport: String, rating: Int?, replacing: WorkoutRow?, keepOverlap: Boolean, unrated: Boolean = false,
    ): WorkoutRow = sleepAndWorkouts.saveTypedWorkout(start, end, sport, rating, replacing, keepOverlap, unrated)
    suspend fun dismissDetected(row: WorkoutRow) = sleepAndWorkouts.dismissDetected(row)
    suspend fun bulkDeleteWorkouts(rows: List<WorkoutRow>) = sleepAndWorkouts.bulkDeleteWorkouts(rows)
    suspend fun respSamples(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.respSamples(deviceId, from, to, limit)
    suspend fun gravitySamplesForDevice(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sampleQueries.gravitySamplesForDevice(deviceId, from, to, limit)
    suspend fun streamPresence(deviceId: String, from: Long, to: Long) = sampleQueries.streamPresence(deviceId, from, to)
    suspend fun gravitySamplesUnion( activeDeviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT, ): List<GravitySample> = sampleQueries.gravitySamplesUnion(activeDeviceId, from, to, limit)
    suspend fun sleepSessionsForDevice(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT) = sleepAndWorkouts.sleepSessionsForDevice(deviceId, from, to, limit)
    suspend fun habitualMidsleepSec(deviceId: String, days: Int = 4000): Long? = sleepAndWorkouts.habitualMidsleepSec(deviceId, days)
    suspend fun metricSeries(deviceId: String, key: String, from: String, to: String): List<MetricSeriesRow> = sampleQueries.metricSeries(deviceId, key, from, to)
    suspend fun restTraits(activeStrapId: String, from: String = "0000-01-01", to: String = "9999-12-31"): com.noop.analytics.RestTraitLookup = sampleQueries.restTraits(activeStrapId, from, to)
    fun restTraitsFlow(activeStrapId: String, from: String = "0000-01-01", to: String = "9999-12-31"): Flow<com.noop.analytics.RestTraitLookup> = sampleQueries.restTraitsFlow(activeStrapId, from, to)
    suspend fun metricSeriesComputedUnion( activeStrapId: String, key: String, from: String, to: String, ): List<MetricSeriesRow> = sampleQueries.metricSeriesComputedUnion(activeStrapId, key, from, to)
    suspend fun latestMetricComputedUnion(activeStrapId: String, key: String): MetricSeriesRow? = sampleQueries.latestMetricComputedUnion(activeStrapId, key)
    suspend fun metricSeriesKeyCount(deviceId: String, key: String): Int = sampleQueries.metricSeriesKeyCount(deviceId, key)
    suspend fun metricKeys(deviceId: String): List<String> = sampleQueries.metricKeys(deviceId)
    suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<WorkoutRow> = sleepAndWorkouts.workouts(deviceId, from, to, limit)
    suspend fun workoutsCount(deviceId: String, from: Long, to: Long): Int = sleepAndWorkouts.workoutsCount(deviceId, from, to)
    suspend fun sumWorkoutSteps(deviceId: String, from: Long, to: Long): Int = sleepAndWorkouts.sumWorkoutSteps(deviceId, from, to)
    suspend fun journal(deviceId: String, from: String, to: String): List<JournalEntry> = sleepAndWorkouts.journal(deviceId, from, to)
    suspend fun deleteJournalEntry(deviceId: String, day: String, question: String) = streamWriter.deleteJournalEntry(deviceId, day, question)
    suspend fun replaceJournalRange(deviceId: String, from: String, to: String, rows: List<JournalEntry>) = streamWriter.replaceJournalRange(deviceId, from, to, rows)
    suspend fun appleDaily(deviceId: String, from: String, to: String): List<AppleDaily> = sampleQueries.appleDaily(deviceId, from, to)
    suspend fun appleDailyCount(deviceId: String, from: String, to: String): Int = sampleQueries.appleDailyCount(deviceId, from, to)
    suspend fun days(deviceId: String): List<DailyMetric> = sampleQueries.days(deviceId)
    suspend fun daysCount(deviceId: String): Int = sampleQueries.daysCount(deviceId)
    suspend fun hasAnyDay(deviceId: String): Boolean = sampleQueries.hasAnyDay(deviceId)
    suspend fun latestHrSampleTsUnion(activeStrapId: String): Long? = sampleQueries.latestHrSampleTsUnion(activeStrapId)
    suspend fun dailyMetricDeviceIds(): List<String> = sampleQueries.dailyMetricDeviceIds()
    internal suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String> = streamWriter.dailyMetricDays(deviceId, days)
    internal suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean = streamWriter.commitHealthConnectWakeDay(metric, sessions)
    suspend fun refileLegacyHealthConnect() = streamWriter.refileLegacyHealthConnect()
    suspend fun dataVolumeSnapshot( strapDeviceId: String = WHOOP_SOURCE, ): com.noop.analytics.DataVolume = sampleQueries.dataVolumeSnapshot(strapDeviceId)
    suspend fun storageRowCounts(): Map<String, Int> = sampleQueries.storageRowCounts()
    suspend fun daysMerged(deviceId: String): List<DailyMetric> = sampleQueries.daysMerged(deviceId)
    fun daysMergedFlow(deviceId: String): Flow<List<DailyMetric>> = sampleQueries.daysMergedFlow(deviceId)
    fun recentDaysMergedFlow(deviceId: String): Flow<List<DailyMetric>> = sampleQueries.recentDaysMergedFlow(deviceId)
    suspend fun sleepSessionsMerged( deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT, ): List<SleepSession> = sleepAndWorkouts.sleepSessionsMerged(deviceId, from, to, limit)
    suspend fun sleepSessionsUnion(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<SleepSession> = sleepAndWorkouts.sleepSessionsUnion(deviceId, from, to, limit)
    suspend fun computedSleepSessionsUnion(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<SleepSession> = sleepAndWorkouts.computedSleepSessionsUnion(deviceId, from, to, limit)
    suspend fun recentDaysMergedSnapshot(deviceId: String): List<DailyMetric> = sampleQueries.recentDaysMergedSnapshot(deviceId)
    fun recentDaysMergedCoalescedFlow( deviceId: String, revisionFlow: Flow<Long> = com.noop.core.CoreRuntime.dataRevision, ): Flow<List<DailyMetric>> = sampleQueries.recentDaysMergedCoalescedFlow(deviceId, revisionFlow)
    internal suspend fun sleepSessionsPaged( deviceId: String, from: Long, to: Long, pageSize: Int = SLEEP_PAGE_SIZE, maxPages: Int = MAX_KEYSET_PAGES, ): List<SleepSession> = sleepAndWorkouts.sleepSessionsPaged(deviceId, from, to, pageSize, maxPages)
    internal suspend fun workoutsPaged( deviceId: String, from: Long, to: Long, pageSize: Int = WORKOUT_PAGE_SIZE, maxPages: Int = MAX_KEYSET_PAGES, ): List<WorkoutRow> = sleepAndWorkouts.workoutsPaged(deviceId, from, to, pageSize, maxPages)
    suspend fun allSleepSessionsUnion(deviceId: String, days: Int = 4000): List<SleepSession> = sleepAndWorkouts.allSleepSessionsUnion(deviceId, days)
    suspend fun workoutsUnion(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<WorkoutRow> = sleepAndWorkouts.workoutsUnion(deviceId, from, to, limit)
    suspend fun detectedWorkoutsUnion(deviceId: String, from: Long, to: Long, limit: Int = DEFAULT_LIMIT): List<WorkoutRow> = sleepAndWorkouts.detectedWorkoutsUnion(deviceId, from, to, limit)
    suspend fun dailyMetrics(deviceId: String, from: String, to: String): List<DailyMetric> = sampleQueries.dailyMetrics(deviceId, from, to)
    suspend fun resolvedSeries( key: String, preferredSource: String, from: String, to: String, strapDeviceId: String = WHOOP_SOURCE, ): MetricSeriesResolution = sampleQueries.resolvedSeries(key, preferredSource, from, to, strapDeviceId)
    suspend fun freshness(strapDeviceId: String = WHOOP_SOURCE): DataFreshness = sampleQueries.freshness(strapDeviceId)
    fun daysFlow(deviceId: String): Flow<List<DailyMetric>> = sampleQueries.daysFlow(deviceId)
    suspend fun insertHr( rows: List<HrSample>, clock: WriteClock, recvMs: List<Long?>? = null, ): List<Long> = streamWriter.insertHr(rows, clock, recvMs)
    suspend fun hrDifferingSeconds(deviceId: String, from: Long, to: Long): Int = sampleQueries.hrDifferingSeconds(deviceId, from, to)
    suspend fun latestHrSampleTs(deviceId: String): Long? = sampleQueries.latestHrSampleTs(deviceId)
    suspend fun latestHr(deviceId: String): HrSample? = sampleQueries.latestHr(deviceId)
    suspend fun latestBattery(deviceId: String): BatterySample? = sampleQueries.latestBattery(deviceId)

    data class ResolvedMetricPoint(val day: String, val value: Double, val source: String, val sourceKey: String)
    data class MetricSourceCandidate(val source: String, val key: String)
    internal data class CandidateRow(val day: String, val value: Double, val weakSleepTotal: Boolean = false)
    data class MetricSeriesResolution(val requestedSource: String, val candidates: List<MetricSourceCandidate>, val points: List<ResolvedMetricPoint>) {
        val values: List<Pair<String, Double>> get() = points.map { it.day to it.value }
        val usedSources: List<String>
            get() {
                val seen = LinkedHashSet<String>()
                for (p in points) seen.add(p.source)
                return seen.toList()
            }
    }

    companion object {
        const val DEFAULT_LIMIT = 100_000
        const val PPG_WAVEFORM_RETENTION_ROWS = 604_800
        const val ECG_WAVEFORM_RETENTION_ROWS = 36_000
        const val ECG_WAVEFORM_PRUNE_EVERY_ROWS = 600
        const val PPG_WAVEFORM_PRUNE_EVERY_ROWS = 10_000
        const val V18_AUX_RETENTION_ROWS = 604_800
        const val V18_AUX_PRUNE_EVERY_ROWS = 10_000
        const val RECENT_DAYS_CAP = 3650
        internal const val SLEEP_PAGE_SIZE = 1000
        internal const val WORKOUT_PAGE_SIZE = 500
        internal const val MAX_KEYSET_PAGES = 100

        const val WHOOP_SOURCE = "my-whoop"
        const val APPLE_HEALTH_SOURCE = "apple-health"
        const val HEALTH_CONNECT_SOURCE = "health-connect"
        const val ACTIVITY_FILE_SOURCE = "activity-file"

        fun from(context: Context): WhoopRepository =
            WhoopDatabase.get(context).let { db ->
                WhoopRepository(
                    db,
                    CoreUserInputs(context.applicationContext),
                    com.noop.core.CoreInputLanes(context.applicationContext, db),
                ).also { repo ->
                    val app = context.applicationContext
                    repo.coreReads = { com.noop.core.CoreDailyRows.coreReads(app) }
                    repo.routePointsDir = com.noop.location.RoutePointStore.dir(app)
                }
            }

        internal fun encodeDouble(x: Double): String = com.noop.data.encodeDouble(x)
        internal fun encodeDoubleArray(xs: List<Double>): String = com.noop.data.encodeDoubleArray(xs)
        internal fun encodeIntArray(xs: List<Int>): String = com.noop.data.encodeIntArray(xs)
        internal fun decodeDoubleArray(json: String): List<Double>? = com.noop.data.decodeDoubleArray(json)
        internal fun decodeIntArray(json: String): List<Int>? = com.noop.data.decodeIntArray(json)

        fun isStrapNativeWorkout(source: String): Boolean = WhoopSleepAndWorkoutStore.isStrapNativeWorkout(source)
        fun isDetectedWorkout(source: String): Boolean = WhoopSleepAndWorkoutStore.isDetectedWorkout(source)
        fun workoutHrDeviceIds(source: String, rowDeviceId: String, activeStrapId: String): List<String> = WhoopSleepAndWorkoutStore.workoutHrDeviceIds(source, rowDeviceId, activeStrapId)
        fun importedSourceIdsFor(activeDeviceId: String): List<String> = WhoopSampleQueryStore.importedSourceIdsFor(activeDeviceId)
        fun computedSourceIdsFor(activeDeviceId: String): List<String> = WhoopSampleQueryStore.computedSourceIdsFor(activeDeviceId)
        fun rawWhoopSourceIdsFor(activeDeviceId: String, registeredWhoopIds: List<String>): List<String> = WhoopSampleQueryStore.rawWhoopSourceIdsFor(activeDeviceId, registeredWhoopIds)
        fun motionSourceIdsFor(activeDeviceId: String, sessionOwnerId: String): List<String> = WhoopSampleQueryStore.motionSourceIdsFor(activeDeviceId, sessionOwnerId)
        internal fun latestFromPerSourceLatest(perSource: List<MetricSeriesRow?>): MetricSeriesRow? = WhoopSampleQueryStore.latestFromPerSourceLatest(perSource)
        internal fun mergeComputedSeriesUnion(perSource: List<List<MetricSeriesRow>>): List<MetricSeriesRow> = WhoopSampleQueryStore.mergeComputedSeriesUnion(perSource)
        internal fun dedupSleepBlocks(sessions: List<SleepSession>): List<SleepSession> = WhoopSleepAndWorkoutStore.dedupSleepBlocks(sessions)
        internal fun dedupSleepBlocksWithStats(sessions: List<SleepSession>): Pair<List<SleepSession>, Long> = WhoopSleepAndWorkoutStore.dedupSleepBlocksWithStats(sessions)
        internal fun dedupWorkoutsByKey(rows: List<WorkoutRow>): List<WorkoutRow> = WhoopSleepAndWorkoutStore.dedupWorkoutsByKey(rows)
        internal fun sourceCandidates( key: String, preferredSource: String, strapDeviceId: String, ): List<MetricSourceCandidate> = WhoopSampleQueryStore.sourceCandidates(key, preferredSource, strapDeviceId)
        internal fun appleCompatibleKey(key: String): String? = WhoopSampleQueryStore.appleCompatibleKey(key)
        internal fun dailyColumn( key: String, d: DailyMetric, traits: com.noop.analytics.RestTraitLookup, restScore: (DailyMetric, com.noop.analytics.RestTraitLookup) -> Double? = com.noop.core.CoreMath::restFromDaily, ): Double? = WhoopSampleQueryStore.dailyColumn(key, d, traits, restScore)
        internal fun bareSleepAggregate(d: DailyMetric): Boolean = WhoopSampleQueryStore.bareSleepAggregate(d)
        internal fun resolveFirstWins( perCandidate: List<Pair<MetricSourceCandidate, List<CandidateRow>>>, ): List<ResolvedMetricPoint> = WhoopSampleQueryStore.resolveFirstWins(perCandidate)
        internal fun unionByDay(lists: List<List<DailyMetric>>): List<DailyMetric> = WhoopSampleQueryStore.unionByDay(lists)
        internal fun coalesceDay(winner: DailyMetric, filler: DailyMetric): DailyMetric = WhoopSampleQueryStore.coalesceDay(winner, filler)
        internal fun mergeHrByTs(lists: List<List<HrSample>>): List<HrSample> = WhoopSampleQueryStore.mergeHrByTs(lists)
        internal fun mergeRrByIdentity(lists: List<List<RrInterval>>): List<RrInterval> = WhoopSampleQueryStore.mergeRrByIdentity(lists)
        internal fun mergeGravityByTs(lists: List<List<GravitySample>>): List<GravitySample> = WhoopSampleQueryStore.mergeGravityByTs(lists)
        internal fun mergeHrBucketsByStart(lists: List<List<HrBucket>>): List<HrBucket> = WhoopSampleQueryStore.mergeHrBucketsByStart(lists)
        internal fun latestActivityClass(lists: List<List<StepSample>>): Int? = WhoopSampleQueryStore.latestActivityClass(lists)
        internal fun mergeDaily( imported: List<DailyMetric>, computed: List<DailyMetric>, userEditedDays: Set<String> = emptySet(), ): List<DailyMetric> = WhoopSampleQueryStore.mergeDaily(imported, computed, userEditedDays)
        internal fun mergeActivityFileSteps( base: List<DailyMetric>, activityFile: List<DailyMetric>, ): List<DailyMetric> = WhoopSampleQueryStore.mergeActivityFileSteps(base, activityFile)
        internal fun userEditedDays(sessions: List<SleepSession>): Set<String> = WhoopSleepAndWorkoutStore.userEditedDays(sessions)
        internal fun mergeSleep( imported: List<SleepSession>, computed: List<SleepSession>, ): List<SleepSession> = WhoopSleepAndWorkoutStore.mergeSleep(imported, computed)
        internal fun mergeSleepRichness( imported: List<SleepSession>, computed: List<SleepSession>, endDay: (SleepSession) -> String, ): List<SleepSession> = WhoopSleepAndWorkoutStore.mergeSleepRichness(imported, computed, endDay)
    }
}
