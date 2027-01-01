package com.noop.data

import com.noop.core.AnalysisFingerprintRequest
import com.noop.core.AppleDailyCountRequest
import com.noop.core.AppleDailyRequest
import com.noop.core.BatteryReadingsRequest
import com.noop.core.BatterySamplesRequest
import com.noop.core.ClearCoachMessagesRequest
import com.noop.core.CommitHealthConnectWakeDayRequest
import com.noop.core.CoreHydratedStore
import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.CoreWrite
import com.noop.core.CountBatteryRequest
import com.noop.core.CountEcgWaveformRequest
import com.noop.core.CountEventsRequest
import com.noop.core.CountGravityRequest
import com.noop.core.CountHrInWindowRequest
import com.noop.core.CountHrRequest
import com.noop.core.CountPpgHrRequest
import com.noop.core.CountPpgWaveformRequest
import com.noop.core.CountRespRequest
import com.noop.core.CountRrRequest
import com.noop.core.CountSkinTempRequest
import com.noop.core.CountSleepStateRequest
import com.noop.core.CountSpo2Request
import com.noop.core.CountStepsRequest
import com.noop.core.CountV18AuxRequest
import com.noop.core.DailyMetricDaysRequest
import com.noop.core.DailyMetricDeviceIdsRequest
import com.noop.core.DailyMetricsRangeFlowRequest
import com.noop.core.DailyMetricsRangeRequest
import com.noop.core.DayOwnerRequest
import com.noop.core.DayStreamFingerprintRequest
import com.noop.core.DaysCountRequest
import com.noop.core.DaysFlowRequest
import com.noop.core.DaysRequest
import com.noop.core.DeleteDailyMetricsInRangeRequest
import com.noop.core.DeleteDismissedSleepRequest
import com.noop.core.DeleteLabMarkerRawRequest
import com.noop.core.DeleteMetricSeriesKeyInRangeRequest
import com.noop.core.DeleteMetricSeriesPointRequest
import com.noop.core.DeleteMetricSeriesRequest
import com.noop.core.DeleteScoreInputProvenanceInRangeRequest
import com.noop.core.DeleteSleepSessionRequest
import com.noop.core.DeleteWorkoutByKeyRequest
import com.noop.core.DeviceId
import com.noop.core.DeviceRequest
import com.noop.core.DismissedSleepsRequest
import com.noop.core.DismissedWorkoutsRequest
import com.noop.core.EditedSleepSessionsFlowRequest
import com.noop.core.EditedSleepSessionsRequest
import com.noop.core.EpochSeconds
import com.noop.core.EventsByKindRequest
import com.noop.core.EventsRequest
import com.noop.core.FirstRecordedRrTsRequest
import com.noop.core.FirstScorableWhoop5RrTsRequest
import com.noop.core.FirstStepTimestampRequest
import com.noop.core.GravitySamplesRequest
import com.noop.core.GravityWitnessInWindowRequest
import com.noop.core.HasHrInWindowRequest
import com.noop.core.HasStepActivityClassesRequest
import com.noop.core.HasWhoop4HistoricalRrSourceRequest
import com.noop.core.HasWhoop5RrSourceRequest
import com.noop.core.HideDismissedSleepFromManagementRequest
import com.noop.core.HrBucketsRequest
import com.noop.core.HrDifferingSecondsRequest
import com.noop.core.HrSamplesRequest
import com.noop.core.HrTimedRequest
import com.noop.core.HrWindowStatsRequest
import com.noop.core.InsertBatteryReply
import com.noop.core.InsertBatteryRequest
import com.noop.core.InsertCoachMessagesRawRequest
import com.noop.core.InsertHrReply
import com.noop.core.InsertHrRequest
import com.noop.core.InsertLabMarkersRawRequest
import com.noop.core.InsertRrReply
import com.noop.core.InsertRrRequest
import com.noop.core.InsertSleepSessionRequest
import com.noop.core.JournalRequest
import com.noop.core.LabMarkerByIdRequest
import com.noop.core.LabMarkersByCategoryRequest
import com.noop.core.LabMarkersByKeyRequest
import com.noop.core.LastStepTimestampRequest
import com.noop.core.LatestBatteryRequest
import com.noop.core.LatestHrRequest
import com.noop.core.LatestHrSampleTsRequest
import com.noop.core.LatestMetricSeriesRowRequest
import com.noop.core.LatestNumericForCellRequest
import com.noop.core.LegacyHydrationInputsRequest
import com.noop.core.LegacyJournalInputsRequest
import com.noop.core.LegacyWhoop5RrWithheldRequest
import com.noop.core.LogicalDay
import com.noop.core.MarkerKeysPresentRequest
import com.noop.core.MaxHrTsInWindowRequest
import com.noop.core.MaxHrTsRequest
import com.noop.core.MetricKey
import com.noop.core.MetricKeysRequest
import com.noop.core.MetricSeriesCountRequest
import com.noop.core.MetricSeriesFlowRequest
import com.noop.core.MetricSeriesKeyCountRequest
import com.noop.core.MetricSeriesRequest
import com.noop.core.PpgHrSamplesRequest
import com.noop.core.PpgWaveformSamplesRequest
import com.noop.core.RawHrSamplesRequest
import com.noop.core.RawRrIntervalsRequest
import com.noop.core.RawSampleCountsByDeviceRequest
import com.noop.core.ReassignAppleDailyRequest
import com.noop.core.ReassignWorkoutsBySourceRequest
import com.noop.core.RecentDaysFlowRequest
import com.noop.core.RecentLiveSessionsRequest
import com.noop.core.RespSamplesRequest
import com.noop.core.Result as StoreResult
import com.noop.core.RrIntervalsRequest
import com.noop.core.RrTimedRequest
import com.noop.core.ScoreInputSourceRequest
import com.noop.core.SessionMotion
import com.noop.core.SessionMotionJsonRequest
import com.noop.core.SessionSleepState
import com.noop.core.SessionSleepStateJsonRequest
import com.noop.core.SetDayOwnerRequest
import com.noop.core.SkinTempSamplesRequest
import com.noop.core.SleepSessionRequest
import com.noop.core.SleepSessionsRequest
import com.noop.core.SleepStateSamplesRequest
import com.noop.core.Spo2SamplesRequest
import com.noop.core.StepSampleBeforeRequest
import com.noop.core.StepSamplesPageRequest
import com.noop.core.StepSamplesRequest
import com.noop.core.StoreFailure
import com.noop.core.StorePort
import com.noop.core.StreamPresenceRequest
import com.noop.core.SumWorkoutStepsRequest
import com.noop.core.UndoDeleteSleepSessionRequest
import com.noop.core.UpdateSessionMotionRequest
import com.noop.core.UpdateSessionSleepStateRequest
import com.noop.core.UpdateSleepSessionRequest
import com.noop.core.UpsertAppleDailyRequest
import com.noop.core.UpsertDailyMetricsRequest
import com.noop.core.UpsertDeviceRequest
import com.noop.core.UpsertMetricSeriesRequest
import com.noop.core.UpsertScoreInputProvenanceRequest
import com.noop.core.UpsertSleepSessionsRequest
import com.noop.core.UpsertWorkoutsRequest
import com.noop.core.V18AuxSamplesRequest
import com.noop.core.Whoop4RrIntervalsRequest
import com.noop.core.Whoop5RrIntervalsRequest
import com.noop.core.WorkoutsCountRequest
import com.noop.core.WorkoutsPageRequest
import com.noop.core.WorkoutsRequest
import com.noop.core.observe
import com.noop.core.requireStore
import com.noop.protocol.RrSourceChannel
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

/** Application-facing storage contract. Time windows and limits are explicit at the caller. */
interface WhoopDao : DeviceRegistryDao {

    // MARK: - Device

    suspend fun upsertDevice(device: DeviceRow)

    suspend fun device(id: String): DeviceRow?

    // MARK: - Stream inserts (idempotent by natural key)

    suspend fun insertHr(
        rows: List<HrSample>, clock: WriteClock, recvMs: List<Long?>? = null, clockAdjusted: BooleanArray? = null,
    ): List<Long>

    suspend fun hrDifferingSeconds(deviceId: String, from: Long, to: Long): Int

    suspend fun insertRr(
        rows: List<RrInterval>, clock: WriteClock, recvMs: List<Long?>? = null, clockAdjusted: BooleanArray? = null,
    ): List<Long>

    suspend fun insertEvents(rows: List<EventRow>): List<Long>

    suspend fun insertBattery(rows: List<BatterySample>): List<Long>

    suspend fun insertSpo2(rows: List<Spo2Sample>): List<Long>

    suspend fun insertSkinTemp(rows: List<SkinTempSample>): List<Long>

    suspend fun insertSteps(rows: List<StepSample>): List<Long>

    /** The strap's OWN band sleep_state per record (#175). Idempotent by (deviceId, ts). */
    suspend fun insertSleepState(rows: List<SleepStateSampleEntity>): List<Long>

    /** Upsert one Live Session (v22). Natural key (deviceId, startTs) — start (endTs null) then end.
     *  The `WHERE excluded.endTs IS NOT NULL OR liveSession.endTs IS NULL` guard makes a start-write
     *  refuse to overwrite an already-ended row: start/end persist as independent, unordered coroutines,
     *  so a late start-write would otherwise clobber the final row back to "in progress" and lose the
     *  totals. Ordering-independent. Byte-parity with the Swift LiveSessionStore upsert. (@bhelm) */
    suspend fun upsertLiveSession(
        deviceId: String,
        startTs: Long,
        endTs: Long?,
        chargeAtStart: Double?,
        floorBpm: Double,
        ceilingBpm: Double,
        inBandSec: Double,
        belowSec: Double,
        aboveSec: Double,
        pushCount: Int,
        easeCount: Int,
        hrSource: String,
    )

    /** Most-recent Live Sessions first, for the look-back summary + streak. */
    suspend fun recentLiveSessions(deviceId: String, limit: Int): List<LiveSessionRow>

    suspend fun insertResp(rows: List<RespSample>): List<Long>

    suspend fun insertGravity(rows: List<GravitySample>): List<Long>

    /** PPG-derived HR from the v26 optical waveform. Idempotent by (deviceId, ts). (#156) */
    suspend fun insertPpgHr(rows: List<PpgHrSample>): List<Long>

    /** RAW v26 optical PPG waveform (packed i16 BLOB). Idempotent by (deviceId, ts). (#156 follow-up) */
    suspend fun insertPpgWaveform(rows: List<PpgWaveformSampleEntity>): List<Long>

    /** Flash-banked MG ECG records, the inner record verbatim. Idempotent by (deviceId, ts). (#2847) */
    suspend fun insertEcgWaveform(rows: List<EcgWaveformSampleEntity>): List<Long>

    /**
     * The remaining 5/MG v18 per-second fields, one compact blob per strap-second. Idempotent by
     * (deviceId, ts) — IGNORE keeps the FIRST-seen row, matching every other per-second stream, so a
     * re-sync cannot duplicate or overwrite. Instrumentation only.
     */
    suspend fun insertV18Aux(rows: List<V18AuxSampleEntity>): List<Long>

    /**
     * Bound the PPG waveform table to the newest [keep] rows for [deviceId] (#1911 rolling retention).
     * Same shape as [pruneV18Aux] below, and deliberately the same NEWEST-N semantic rather than an
     * age-based delete: see `WhoopRepository.PPG_WAVEFORM_RETENTION_ROWS`. Swift twin: the DELETE at the
     * end of `WhoopStore.insert`.
     */
    suspend fun prunePpgWaveform(deviceId: String, keep: Int)

    /**
     * Bound the ECG table to the newest [keep] records for [deviceId] (#2847 rolling retention). Same
     * shape and the same NEWEST-N semantic as [prunePpgWaveform] above, and here that also makes it
     * behave like a cap counted in READINGS: cutting from the oldest end can only ever leave the OLDEST
     * reading as a fragment. See `WhoopRepository.ECG_WAVEFORM_RETENTION_ROWS`. Swift twin: the DELETE at
     * the end of `WhoopStore.insert`.
     */
    suspend fun pruneEcgWaveform(deviceId: String, keep: Int)

    /**
     * Bound the v18 aux table to the newest [keep] rows for [deviceId] (rolling retention, v31). Same
     * shape as [pruneRawImu] — this is instrumentation nothing reads yet, so it is capped rather than
     * unbounded. Swift twin: the DELETE at the end of `WhoopStore.insert`.
     */
    suspend fun pruneV18Aux(deviceId: String, keep: Int)

    // MARK: - Server-derived caches (latest value wins)

    suspend fun upsertDailyMetrics(rows: List<DailyMetric>)

    suspend fun upsertSleepSessions(rows: List<SleepSession>)

    /** Exact row read for the repository's transactional sleep-cache replacement guard (#1976). */
    suspend fun sleepSession(deviceId: String, startTs: Long): SleepSession?

    /** Update an existing row after [SleepSessionUpsertPolicy] has preserved its protected fields. */
    suspend fun updateSleepSession(row: SleepSession): Int

    /** Remove one sleep session by its full primary key (deviceId, startTs) — used by the
     *  bed/wake-time edit, which deletes then re-inserts because startTs is part of the PK. */
    suspend fun deleteSleepSession(deviceId: String, startTs: Long)

    /** The store restores a deleted sleep and its marker atomically, subject to conflict checks. */
    suspend fun undoDeleteSleepSession(session: SleepSession)

    /** Insert a cached session, returning its row id or -1 when the natural key already exists.
     * Hand-edited nights go through the sleep editor. */
    suspend fun insertSleepSession(row: SleepSession): Long

    /**
     * v18 (H8): write the per-epoch motion magnitudes (compact JSON array) for one session, banked beside
     * `stagesJSON` on the same row. Keyed by the IMMUTABLE detected key (deviceId, startTs). `null` clears
     * the column (no series). Port of iOS WhoopStore.persistSessionMotion (the repository encodes the array).
     * Returns rows changed (0 when no such session). Targeted UPDATE owns this column;
     * [SleepSessionUpsertPolicy] preserves it through recompute/import refreshes. */
    suspend fun updateSessionMotion(deviceId: String, sessionStart: Long, json: String?): Int

    /** v18 (H8): read the per-epoch motion JSON for one session, or null when unset / no such session.
     *  The repository decodes it to `List<Double>?` (absent stays absent). */
    suspend fun sessionMotionJson(deviceId: String, sessionStart: Long): String?

    /**
     * v18 (H2 persist half): write the decoded v18 band sleep_state per epoch (compact JSON int array) for
     * one session. Keyed by (deviceId, startTs). `null` clears the column. Port of iOS
     * WhoopStore.persistSessionSleepState. Returns rows changed. Targeted UPDATE so the upsert path
     * preserves it. */
    suspend fun updateSessionSleepState(deviceId: String, sessionStart: Long, json: String?): Int

    /** v18 (H2): read the decoded v18 band sleep_state JSON for one session, or null when unset.
     *  The repository decodes it to `List<Int>?`. */
    suspend fun sessionSleepStateJson(deviceId: String, sessionStart: Long): String?

    suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>)

    suspend fun upsertScoreInputProvenance(rows: List<ScoreInputProvenanceRow>)

    suspend fun scoreInputSource(deviceId: String, day: String, key: String): String?

    suspend fun deleteScoreInputProvenanceInRange(deviceId: String, from: String, to: String)

    /** Write points before their specialized provenance. */
    suspend fun upsertMetricSeriesWithProvenance(
        rows: List<MetricSeriesRow>,
        provenance: List<ScoreInputProvenanceRow>,
    ) {
        if (rows.isNotEmpty()) upsertMetricSeries(rows)
        if (provenance.isNotEmpty()) upsertScoreInputProvenance(provenance)
    }

    suspend fun deleteMetricSeriesKeyInRange(deviceId: String, from: String, to: String, key: String)

    /** Only replace days after the scorer has produced a nonempty window. */
    suspend fun replaceComputedScoreWindow(
        deviceId: String,
        from: String,
        to: String,
        dailyMetrics: List<DailyMetric>,
        metricPoints: List<MetricSeriesRow>,
        provenance: List<ScoreInputProvenanceRow>,
        replaceMetricKeys: List<String> = emptyList(),
        replaceMetricSourceIds: List<String> = listOf(deviceId),
    ) {
        // #1196: a scoring pass that produced NO computed daily rows must NOT wipe the persisted window.
        // That happens transiently during a reconnect+offload storm (a pass runs over a still-incomplete
        // raw store, or the active strap momentarily resolves to an empty id) — the old unconditional
        // whole-window delete then blanked recovery/strain/streak history until the next pass repopulated
        // it, and the reactive Trends/streak Flows surfaced that as a "0 days / lost streak" scare that
        // looked like data loss. In steady state `dailyMetrics` covers the window, so this guard never
        // fires and the write is byte-identical to before. (Twin of the Swift IntelligenceEngine
        // empty-window guard; the post-offload trigger is additionally gated on newData — see #1146.)
        if (dailyMetrics.isEmpty()) return
        deleteDailyMetricsInRange(deviceId, from, to)
        deleteScoreInputProvenanceInRange(deviceId, from, to)
        for (sourceId in replaceMetricSourceIds) {
            for (key in replaceMetricKeys) deleteMetricSeriesKeyInRange(sourceId, from, to, key)
        }
        upsertDailyMetrics(dailyMetrics)
        if (metricPoints.isNotEmpty()) upsertMetricSeries(metricPoints)
        if (provenance.isNotEmpty()) upsertScoreInputProvenance(provenance)
    }

    suspend fun upsertWorkouts(rows: List<WorkoutRow>)

    suspend fun replaceHealthConnectWorkouts(rows: List<WorkoutRow>, legacyTitles: List<WorkoutRow>)

    suspend fun upsertAppleDaily(rows: List<AppleDaily>)

    // MARK: - Range reads (ORDER BY ts ASC, inclusive [from, to], limited)

    /** COALESCE union (#172/#219 parity with Swift's hrSamples): the measured `hrSample` is
     *  authoritative; the v26 PPG-derived `ppgHrSample` fills ONLY seconds the strap never reported a
     *  bpm for (anti-join), so a PPG-only WHOOP 5 night still clears the scoring gate and is scorable —
     *  exactly as `hrBuckets` already coalesces for charts. PPG rows carry synced = 0. */
    suspend fun hrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<HrSample>

    /** RAW measured HR only — the `hrSample` table with NO v26 PPG-derived union (cf. [hrSamples]).
     *  Backs the raw-sensor diagnostic export, which emits measured HR and PPG-derived HR as two
     *  distinct streams so they're never conflated. Range read, ts asc, row-limited. */
    suspend fun rawHrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<HrSample>

    /** Acquisition export read: primary HR and coexisting alternates over `[from, to)` with provenance. */
    suspend fun hrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow>

    /** Downsampled HR for charting: mean bpm per [bucketSeconds]-wide bucket over [from, to],
     *  keyed by the bucket start (floor(ts/bucket)*bucket). Aggregated in SQL so a 24h window
     *  returns ~(to-from)/bucketSeconds rows, not every ~1 Hz sample. Mirrors macOS hrBuckets.
     *
     *  COALESCE union (#156): the real sensor `hrSample` is authoritative; the v26 PPG-derived
     *  `ppgHrSample` only contributes seconds the strap NEVER reported a bpm for (WHERE NOT EXISTS),
     *  so derived HR fills gaps without ever overriding or double-counting a true HR sample. The two
     *  selects are UNION ALL'd into one bpm stream, then bucket-averaged exactly as before. Matches
     *  the Swift hrBuckets COALESCE union. */
    suspend fun hrBuckets(deviceId: String, from: Long, to: Long, bucketSeconds: Long): List<HrBucket>

    /** HR only in the requested inclusive night windows, in the same order as those windows. */
    suspend fun hrBucketsForNights(deviceId: String, windows: List<LongRange>, bucketSeconds: Long = 900L): List<List<HrBucket>> =
        windows.map { hrBuckets(deviceId, it.first, it.last, bucketSeconds) }

    /** Raw v26 PPG-derived HR samples in [from, to] (ascending). (#156) */
    suspend fun ppgHrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<PpgHrSample>

    /** RAW v26 optical PPG waveform rows in [from, to] (ascending), packed i16 BLOB. (#156 follow-up) */
    suspend fun ppgWaveformSamples(deviceId: String, from: Long, to: Long, limit: Int):
        List<PpgWaveformSampleEntity>

    /**
     * The banked 5/MG v18 auxiliary-field rows in [from, to] (ascending). Empty on a WHOOP 4.0 and for
     * any window offloaded before the columns existed. INSTRUMENTATION: no analytic calls this — it
     * exists so the banked bytes are reachable for a census, and so the write path has a round-trip test.
     */
    suspend fun v18AuxSamples(deviceId: String, from: Long, to: Long, limit: Int):
        List<V18AuxSampleEntity>

    /** Aggregate HR over a window (one indexed (deviceId,ts) range scan — no row materialisation,
     *  no [hrSamples] LIMIT truncation). Backs the imported-workout HR fallback (#77).
     *
     *  #836: aggregates the SAME measured-∪-PPG rows [hrSamples] returns, not `hrSample` alone. It used
     *  to read only measured rows, so on a WHOOP 5 — where the firmware banks v26 PPG instead of v18 HR
     *  per second — a PPG-heavy workout charted a full trace (the chart uses [hrSamples]) while this
     *  counted under `fillWorkoutHrFromStrap`'s 60-sample floor, and Avg HR rendered blank. iOS never had
     *  it: its twin reduces `store.hrSamples`, the coalescing read. Same anti-join as [hrSamples], so a
     *  measured second is never double-counted by its PPG estimate. */
    suspend fun hrWindowStats(primaryId: String, secondaryId: String, from: Long, to: Long): HrWindowStats

    /** Scored beats in emission order. The store selects one optical channel for the whole window. */
    suspend fun rrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval>

    /** Diagnostic export includes all channels. */
    suspend fun rawRrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval>

    /** Acquisition export read: raw R-R intervals over `[from, to)` with provenance. */
    suspend fun rrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow>

    /** WHOOP 5: one eligible transport over the entire requested interval, selected before LIMIT. */
    suspend fun whoop5RrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval>

    suspend fun whoop4RrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval>

    suspend fun hasWhoop5RrSource(deviceId: String): Boolean

    suspend fun hasWhoop4HistoricalRrSource(deviceId: String): Boolean

    /** Exact-window twin of Swift `legacyWhoop5RRWithheld`; source-family gating stays in Repository. */
    suspend fun legacyWhoop5RrWithheld(deviceId: String, from: Long, to: Long): Boolean

    /** Nullable because MIN over no rows is SQL NULL: a device with nothing scorable yet. */
    suspend fun firstScorableWhoop5RrTs(deviceId: String): Long?

    /** Nullable for the same reason: a device that has banked no beats at all. */
    suspend fun firstRecordedRrTs(deviceId: String): Long?

    /** Newly observed canonical source wins exact-key collisions: history > standard > native/legacy. */
    suspend fun promoteWhoop5RrSource(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int, source: Int)

    suspend fun promoteWhoop4HistoricalRr(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int)

    /** #2371: mark the WHOOP 5 500 ms fill beats in one device's window. */
    suspend fun flagWhoop5RrFill(deviceId: String, fromTs: Long, toTs: Long)

    /** FIX-1: mark the WHOOP 5 333 / 2,400 ms saturation sentinels in one device's window. */
    suspend fun flagWhoop5RrSentinel(deviceId: String, fromTs: Long, toTs: Long)

    suspend fun events(deviceId: String, from: Long, to: Long, limit: Int): List<EventRow>

    suspend fun eventsByKind(
        deviceId: String,
        kind: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<EventRow>

    /** The newest [limit] levels of the range, oldest first. What is left on the battery goes by the last one. */
    suspend fun batterySamples(deviceId: String, from: Long, to: Long, limit: Int): List<BatterySample>

    /** The newest [limit] readings of the range from every source (including `std_2a19`), oldest first. */
    suspend fun batteryReadings(deviceId: String, from: Long, to: Long, limit: Int): List<BatterySample>

    suspend fun spo2Samples(deviceId: String, from: Long, to: Long, limit: Int): List<Spo2Sample>

    suspend fun skinTempSamples(deviceId: String, from: Long, to: Long, limit: Int): List<SkinTempSample>

    suspend fun stepSamples(deviceId: String, from: Long, to: Long, limit: Int): List<StepSample>

    /** One predecessor for a half-open physiological-cycle scan. Device-scoped by construction. */
    suspend fun stepSampleBefore(deviceId: String, onset: Long): StepSample?

    /** Stable activity-class mode for the complete cycle; it must never be re-decided per page. */
    suspend fun hasStepActivityClasses(deviceId: String, onset: Long, endExclusive: Long): Boolean

    /** PK-index seek: never aggregate-scan the whole cycle merely to find its first sample. */
    suspend fun firstStepTimestamp(
        deviceId: String,
        onset: Long,
        endExclusive: Long,
    ): Long?

    /** PK-index seek paired with [firstStepTimestamp]; warm candidate coverage stays O(log n). */
    suspend fun lastStepTimestamp(
        deviceId: String,
        onset: Long,
        endExclusive: Long,
    ): Long?

    /** Keyset page for [afterExclusive, endExclusive); avoids both OFFSET and the legacy 200k cap. */
    suspend fun stepSamplesPage(
        deviceId: String,
        afterExclusive: Long,
        endExclusive: Long,
        limit: Int,
    ): List<StepSample>

    /** The strap's OWN banked band sleep_state (#175) in [from, to], ascending. Feeds the Deep Timeline
     *  band-state track and the per-session grid the H7 re-onset confirm guard reads. */
    suspend fun sleepStateSamples(deviceId: String, from: Long, to: Long, limit: Int): List<SleepStateSampleEntity>

    suspend fun respSamples(deviceId: String, from: Long, to: Long, limit: Int): List<RespSample>

    suspend fun gravitySamples(deviceId: String, from: Long, to: Long, limit: Int): List<GravitySample>

    /**
     * Which raw streams a device has ANY rows for in a window — the strap-capability question, answered
     * without counting.
     *
     * EXISTS rather than COUNT on purpose. The question is presence, and every one of these tables is
     * keyed `(deviceId, ts)`, so each subquery is an index seek that stops at the first row instead of
     * walking a night's worth — a 4.0 night carries ~190k gravity rows and counting them to learn "yes"
     * would be absurd. One statement so it is one round trip.
     *
     * Answers what no existing line could: a strap streaming live HR with no motion cannot produce a
     * staged night or an auto-detected workout, and until now a reader had to infer that from the absence
     * of other lines. Diagnostics-export only, like [rawSampleCountsByDevice]. Swift twin:
     * `WhoopStore.streamPresence`.
     */
    data class StreamPresence(
        val hr: Boolean, val rr: Boolean, val gravity: Boolean, val steps: Boolean,
    )

    suspend fun streamPresence(deviceId: String, from: Long, to: Long): StreamPresence

    /** Raw biometric sample counts per device id in a window - see [rawSampleCountsByDevice]. */
    data class DeviceSampleCount(val deviceId: String, val total: Int)

    /**
     * Raw biometric sample counts per device id in a window, across every id present in the tables -
     * including ids the device registry cannot see.
     *
     * The registry is the wrong place to ask "where did this night's samples go". `my-whoop` is a source
     * LABEL for imported/computed data, not necessarily a `pairedDevice` row, and forgetting a device
     * deletes its row while leaving every sample table untouched. So a forgotten or import-only id owns
     * rows the registry will never list. Asking the sample tables directly has no such blind spot.
     *
     * Counts `hrSample` + `ppgHrSample` + `gravitySample` - the same streams the night funnel's
     * "no raw biometric samples" guard tests. Unordered; callers sort.
     *
     * Filtering on `ts` without a `deviceId` cannot seek into the `(deviceId, ts)` primary key, so this is
     * an index-ONLY scan (both columns live in that index, so no table rows are touched) with `deviceId`
     * leading, which also lets the GROUP BY skip a temp b-tree. Cheap enough for a user-triggered
     * diagnostics export, which is the only caller. Swift twin: `WhoopStore.rawSampleCountsByDevice`.
     */
    suspend fun rawSampleCountsByDevice(from: Long, to: Long): List<DeviceSampleCount>

    // MARK: - Daily metrics / sleep reads (mirror MetricsCache.swift)

    /**
     * Cached daily metrics for days in [from, to] (lexicographic YYYY-MM-DD compare), oldest first.
     * Port of MetricsCache.swift dailyMetrics(deviceId:from:to:).
     */
    suspend fun dailyMetricsRange(deviceId: String, from: String, to: String): List<DailyMetric>

    fun dailyMetricsRangeFlow(deviceId: String, from: String, to: String): Flow<List<DailyMetric>>

    /**
     * Delete a source's cached daily rows whose day-key is in [from, to] (inclusive, yyyy-MM-dd
     * lexicographic = chronological). The #277 local-day re-bucketing migration uses this to drop the
     * computed ("-noop") UTC-keyed rows across the recompute window before re-upserting the LOCAL-keyed
     * rows, so a UTC/local duplicate day can't linger. Source-scoped, so imported "my-whoop" rows are
     * never touched. Mirrors WhoopStore MetricsCache.deleteDailyMetrics.
     */
    suspend fun deleteDailyMetricsInRange(deviceId: String, from: String, to: String)

    /** All cached daily metrics for a device, oldest first. Convenience for analytics windows. */
    suspend fun days(deviceId: String): List<DailyMetric>

    /** Scalar COUNT twin of [days], for count badges that were materializing every row for `.size`. */
    suspend fun daysCount(deviceId: String): Int

    /** Reactive stream of all daily metrics for a device, oldest first. */
    fun daysFlow(deviceId: String): Flow<List<DailyMetric>>

    /**
     * Every distinct source id with at least one cached daily row. The Health Connect backfill's
     * covered-days gate filters these to the strap-native ids
     * (HealthConnectImporter.isStrapNativeSourceId), so its #112 skip-set also covers an actively
     * paired strap's "whoop-<mac>" / "whoop-<mac>-noop" rows — not just the canonical
     * "my-whoop" / "my-whoop-noop" pair.
     */
    suspend fun dailyMetricDeviceIds(): List<String>

    suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String>

    /** Inserts one unowned wake day and its sessions in a single store transaction. */
    suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean

    /**
     * #797: the most-recent [limit] daily metrics for a device, returned oldest-first. Backs the bounded
     * dashboard merge: the SQL takes the newest rows (ORDER BY day DESC LIMIT), and the repository flips
     * them to ascending so every downstream consumer sees the SAME oldest-first order as [daysFlow]. A
     * generous bound (the repository's RECENT_DAYS_CAP) keeps every current surface intact (Trends' deepest
     * view, Fitness Age / Vitality 7-day windows) while a years-deep import no longer re-merges the WHOLE
     * history on every DB change.
     */
    fun recentDaysFlow(deviceId: String, limit: Int): Flow<List<DailyMetric>>

    suspend fun sleepSessions(deviceId: String, from: Long, to: Long, limit: Int): List<SleepSession>

    /** Hand-edited sessions for a device (userEdited = 1), oldest first. Backs the H5 edit-merge (#509):
     *  the repository maps each to its LOCAL wake-day so [WhoopRepository.mergeDaily] lets the computed
     *  sleep fields win on those days over a re-imported night. */
    suspend fun editedSleepSessions(deviceId: String): List<SleepSession>

    /** Reactive variant of [editedSleepSessions] for the merged daily Flow. */
    fun editedSleepSessionsFlow(deviceId: String): Flow<List<SleepSession>>

    // MARK: - Generic metric series (Swift metricSeries, v9)

    suspend fun metricSeries(
        deviceId: String,
        key: String,
        from: String,
        to: String,
    ): List<MetricSeriesRow>

    fun metricSeriesFlow(
        deviceId: String,
        key: String,
        from: String,
        to: String,
    ): Flow<List<MetricSeriesRow>>

    /** Distinct metric keys present for a device, sorted ascending (Swift metricKeys, v9). */
    suspend fun metricKeys(deviceId: String): List<String>

    /** Row count for one (deviceId, key) series — the scalar COUNT twin of [metricSeries], for count
     *  badges (Data Sources) that were materializing the full history just to call `.size`. */
    suspend fun metricSeriesKeyCount(deviceId: String, key: String): Int

    /** The NEWEST row of a (deviceId, key) series, or null — the ORDER BY day DESC LIMIT 1 twin of
     *  [metricSeries] for latest-value tiles (day is yyyy-MM-dd, so lexicographic MAX(day) = newest).
     *  Rides the same idx_metricSeries_device_key_day index, so the read stops at one row instead of
     *  materializing the whole series for a `.lastOrNull()`. */
    suspend fun latestMetricSeriesRow(deviceId: String, key: String): MetricSeriesRow?

    /** Delete one projected day for a key (used when a Lab Book reading's last numeric value
     *  for a (markerKey, day) cell is removed). Swift LabMarkerStore.reprojectCells delete branch. */
    suspend fun deleteMetricSeriesPoint(deviceId: String, day: String, key: String)

    /** Delete one complete source/key series atomically. */
    suspend fun deleteMetricSeries(deviceId: String, key: String)

    // MARK: - Lab Book markers (Swift labMarker, v17 / LabMarkerStore.swift)
    //
    // The book is `labMarker` (one row per dated reading the user entered themselves); the daily
    // `metricSeries` projection under source [LAB_BOOK_SOURCE_ID] is HOW the book talks to the rest
    // of the app. Reproject every touched cell after a marker change.

    /** Raw upsert of marker rows by the natural key (UNIQUE index idx_labMarker_natural): a
     *  re-import of the same (deviceId, markerKey, takenAt, source) REPLACEs in place rather than
     *  duplicating, mirroring the Swift `ON CONFLICT(deviceId, markerKey, takenAt, source) DO UPDATE`.
     *  Prefer [upsertLabMarkers] (which also re-projects); this primitive backs it. */
    suspend fun insertLabMarkersRaw(rows: List<LabMarkerRow>)

    /** All readings in a category, oldest first (by takenAt). */
    suspend fun labMarkersByCategory(deviceId: String, category: String): List<LabMarkerRow>

    /** Full reading history for one marker, oldest first (by takenAt). */
    suspend fun labMarkersByKey(deviceId: String, markerKey: String): List<LabMarkerRow>

    /** Distinct marker keys present for a device, sorted ascending. */
    suspend fun markerKeysPresent(deviceId: String): List<String>

    /** One reading by id, or null. Backs the delete-then-reproject flow. */
    suspend fun labMarkerById(id: String): LabMarkerRow?

    /** Latest NUMERIC value for a (markerKey, day) cell (greatest takenAt with value not null),
     *  or null if the cell has no numeric reading. The latest-per-day projection rule. */
    suspend fun latestNumericForCell(deviceId: String, markerKey: String, day: String): Double?

    suspend fun deleteLabMarkerRaw(id: String)

    /**
     * Upsert marker rows, then re-project each affected (markerKey, day) cell into `metricSeries`
     * under [LAB_BOOK_SOURCE_ID]. Idempotent by natural key; LATEST-numeric-per-day wins in the
     * projection. Qualitative readings do not project a numeric cell.
     */
    suspend fun upsertLabMarkers(rows: List<LabMarkerRow>) {
        if (rows.isEmpty()) return
        insertLabMarkersRaw(rows)
        // Distinct touched cells, in a deterministic order.
        val cells = rows.map { Triple(it.deviceId, it.markerKey, it.day) }.toSet()
        for ((deviceId, markerKey, day) in cells) {
            reprojectCell(deviceId, markerKey, day)
        }
    }

    /**
     * Delete one reading by id; if it was the last numeric reading for its (markerKey, day) cell the
     * projected day is removed, otherwise the projection is recomputed from the remainder. Returns
     * true if a row was deleted. Byte-identical to Swift WhoopStore.deleteLabMarker.
     */
    suspend fun deleteLabMarker(id: String): Boolean {
        val row = labMarkerById(id) ?: return false
        deleteLabMarkerRaw(id)
        reprojectCell(row.deviceId, row.markerKey, row.day)
        return true
    }

    /** Recompute the `metricSeries` projection (under [LAB_BOOK_SOURCE_ID]) for one cell from the
     *  CURRENT labMarker rows: latest-numeric-per-day wins; no numeric reading → drop the day. */
    suspend fun reprojectCell(deviceId: String, markerKey: String, day: String) {
        val latest = latestNumericForCell(deviceId, markerKey, day)
        if (latest != null) {
            upsertMetricSeries(listOf(MetricSeriesRow(LAB_BOOK_SOURCE_ID, day, markerKey, latest)))
        } else {
            deleteMetricSeriesPoint(LAB_BOOK_SOURCE_ID, day, markerKey)
        }
    }

    companion object {
        /** The constant device-id the daily marker projection is written under, so Compare/Explore/
         *  Coach see markers as a single-source series (Swift WhoopStore.labBookSourceId). */
        const val LAB_BOOK_SOURCE_ID = "lab-book"
    }

    // MARK: - One-time #34 refile: separate legacy Health Connect data from the Apple Health bucket.
    // Only an Apple Health EXPORT writes metricSeries, so metricSeries-count==0 means the apple-health
    // daily rows are Health-Connect-origin and safe to move. HC workouts are tagged source so they move
    // unconditionally. Safe on first run: no `to` rows exist yet (no PK conflict), and post-#34 nothing
    // ever writes HC data to apple-health again, so it's idempotent (re-runs match 0 rows).
    suspend fun metricSeriesCount(deviceId: String): Int

    suspend fun reassignAppleDaily(from: String, to: String)

    suspend fun reassignWorkoutsBySource(from: String, to: String, source: String)

    suspend fun legacyJournalInputs(): List<JournalEntry>

    suspend fun legacyHydrationInputs(): List<MetricSeriesRow>

    // MARK: - Journal / workouts / Apple-Health reads (mirror JournalWorkoutAppleCache.swift, v8)

    /**
     * Journal entries for days in [from, to] (lexicographic YYYY-MM-DD compare), oldest day first
     * then by question. Port of JournalWorkoutAppleCache.swift journalEntries(deviceId:from:to:).
     */
    suspend fun journal(deviceId: String, from: String, to: String): List<JournalEntry>

    /**
     * Workouts whose startTs falls in [from, to] (unix seconds), oldest first, row-limited.
     * Port of JournalWorkoutAppleCache.swift workouts(deviceId:from:to:limit:).
     */
    suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int): List<WorkoutRow>

    /**
     * Composite keyset pagination over PK `(deviceId, startTs, sport)` with zero OFFSET (W6.2 P2 #4).
     * Resumes strictly after `(afterTs, afterSport)` up to inclusive upper bound `to`.
     */
    suspend fun workoutsPage(
        deviceId: String,
        afterTs: Long,
        afterSport: String,
        to: Long,
        limit: Int,
    ): List<WorkoutRow>

    /** Scalar COUNT twin of [workouts] (no row limit — a count badge wants the exact total), for
     *  badges that were materializing the row list for `.size`. */
    suspend fun workoutsCount(deviceId: String, from: Long, to: Long): Int

    /**
     * #1058: sum per-session `steps` over one source's workouts whose startTs is in [from, to). Used to
     * recompute an activity-file day's step total from ALL its sessions, so a second file on the same day
     * ADDS rather than clobbers — and re-importing a file is idempotent (its row's steps are replaced, not
     * re-added, by [upsertWorkouts]). Returns 0 when no session in the range carried steps. Byte-parity
     * with Swift WhoopStore `sumWorkoutSteps`.
     */
    suspend fun sumWorkoutSteps(deviceId: String, from: Long, to: Long): Int

    /**
     * Apple-Health daily aggregates for days in [from, to] (lexicographic compare), oldest first.
     * Port of JournalWorkoutAppleCache.swift appleDaily(deviceId:from:to:).
     */
    suspend fun appleDaily(deviceId: String, from: String, to: String): List<AppleDaily>

    /** Scalar COUNT twin of [appleDaily], for badges that were materializing the rows for `.size`. */
    suspend fun appleDailyCount(deviceId: String, from: String, to: String): Int

    /** Delete ONE workout by its full natural key (deviceId, startTs, sport), for an import that writes it again under another key.
     *  What the user deletes goes through the core ([com.noop.core.CoreUndo]). */
    suspend fun deleteWorkoutByKey(deviceId: String, startTs: Long, sport: String)

    // MARK: - Dismissed detected bouts (durable #107 marker; retained for legacy history/suggestions)

    /** All dismissed markers for a [deviceId] (the computed "<id>-noop" source the detector writes). */
    suspend fun dismissedWorkouts(deviceId: String): List<DismissedWorkout>

    /** All deleted-sleep markers for a [deviceId]. The engine reads the UNION of the imported id and its
     *  computed "<id>-noop" id (see WhoopRepository.dismissedSleeps, #65 3A), since a tombstone is written
     *  under whichever namespace owned the deleted row. */
    suspend fun dismissedSleeps(deviceId: String): List<DismissedSleep>

    /** Lift ONE deleted-sleep tombstone (#65 undo / "allow re-detection"): removes the marker so the
     *  night is re-detected from raw on the next analyze pass. Keyed by (deviceId, startTs): the same
     *  natural key the insert uses, so it removes exactly the tombstone [deleteSleepSession] wrote. */
    suspend fun deleteDismissedSleep(deviceId: String, startTs: Long)

    suspend fun hideDismissedSleepFromManagement(deviceId: String, startTs: Long): Int

    // MARK: - Frontier / stats (Reads.swift)

    /** The latest measured or PPG-derived HR timestamp, or null when neither stream exists. */
    suspend fun latestHrSampleTs(deviceId: String): Long?

    suspend fun countHr(): Int
    // #836: max raw-HR timestamp across all devices. Paired with countHr() as a cheap whole-history change
    // fingerprint so the 15-min idle rescore can skip when nothing new has landed (COALESCE → 0 when empty).
    suspend fun maxHrTs(): Long
    /** Complete raw-analysis fingerprint. A sleep offload can add gravity/RR after HR, so the whole-pass
     * gate must move when any scoring input changes, not only when measured HR changes. */
    suspend fun analysisFingerprint(): String
    // #1005: per-day (device + window) HR fingerprint — row count + newest ts — for analyzeRecent's per-day
    // reuse cache. Cheap COUNT/MAX aggregate over the (deviceId, ts) index, never a row fetch; mirrors Swift
    // WhoopStore.hrFingerprint(deviceId:from:to:). COALESCE(MAX) → 0 for an empty window.
    suspend fun countHrInWindow(deviceId: String, from: Long, to: Long): Int
    suspend fun maxHrTsInWindow(deviceId: String, from: Long, to: Long): Long
    // Does this device have ANY heart rate in the window? A scalar EXISTS, not a row.
    //
    // The day-owner resolver asks this once per candidate per day, so a 60-day steps-calibration window
    // on a two-strap install asks it 120 times per pass. It used to be answered by fetching a LIMIT 1
    // ROW from [hrSamples] and testing the list for emptiness, which materialises a cursor and an
    // HrSample for a question whose answer is one bit.
    //
    // BOTH tables, because [hrSamples] is a UNION and "has heart rate" has always meant either of them.
    // A WHOOP 4.0 v25 record stores no per-second HR at all — it is PPG-derived and lands in
    // `ppgHrSample` — so checking `hrSample` alone would have quietly stopped those days from owning
    // themselves. The union's `NOT EXISTS` de-dupe does not affect PRESENCE: a ppgHr row suppressed
    // because an hrSample shares its ts implies hrSample is non-empty, so "union non-empty" is exactly
    // "hrSample non-empty OR ppgHrSample non-empty". OR short-circuits, so the common case is one probe.
    suspend fun hasHrInWindow(deviceId: String, from: Long, to: Long): Boolean

    //
    // ONE query returning both columns, not two returning one each. Two would let an insert land between
    // them and yield a count from before it beside a newest-timestamp from after — a witness describing a
    // state the day was never in. The pair has to be read atomically to mean anything.
    suspend fun gravityWitnessInWindow(deviceId: String, from: Long, to: Long): GravityWitness
    suspend fun dayStreamFingerprint(deviceId: String, from: Long, to: Long): String
    suspend fun countRr(): Int
    suspend fun countEvents(): Int
    suspend fun countBattery(): Int
    suspend fun countSpo2(): Int
    suspend fun countSkinTemp(): Int
    suspend fun countSteps(): Int
    // The remaining accumulating decoded raw streams, so the Test-Centre footprint counts ALL of them
    // (keep in sync with Swift storageStats / TimestampHeal's raw-table list). ppgHrSample (#156 v26
    // PPG-derived HR), ppgWaveformSample (raw v26 optical waveform) and rawImuSample can each bank a lot.
    suspend fun countPpgHr(): Int
    suspend fun countSleepState(): Int
    suspend fun countPpgWaveform(): Int
    suspend fun countEcgWaveform(): Int
    suspend fun countV18Aux(): Int
    suspend fun countResp(): Int
    suspend fun countGravity(): Int

    // MARK: - Live convenience reads

    /** Latest HR sample for a device (most recent ts), or null. */
    suspend fun latestHr(deviceId: String): HrSample?

    /** Latest battery sample for a device (most recent ts, excluding `std_2a19`), or null. */
    suspend fun latestBattery(deviceId: String): BatterySample?

    // MARK: - #547 one-time heal: purge rows polluted by a bad-strap-clock timestamp
    //
    // pikapik's WHOOP 4.0 (#547) emitted records whose `unix` decoded to garbage (far-past / a 2027 spike
    // / a future date), which entered the DB verbatim before the ingest gate existed. These deletes purge
    // the already-stored pollution ONCE on upgrade across EVERY device id (the bad rows can sit under
    // "my-whoop" raw streams AND the "-noop" computed daily/sleep rows), so a normal analyzeRecent rescore
    // recomputes the real days cleanly. Bounds are passed in from [MIN_PLAUSIBLE_UNIX]/[FUTURE_MARGIN]; the
    // future-day string is the local "today" key so a future-DATED computed day is removed. Each returns
    // the row count deleted (for the heal log). Re-running is harmless (idempotent — nothing left to match).

    /** Raw stream rows whose unix-second `ts` is implausible (before [minTs] or after [maxTs]). One per
     *  raw table (all keyed by `ts`); summed by the repository. */
    suspend fun pruneHrByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneHrAltByTs(minTs: Long, maxTs: Long): Int

    suspend fun prunePpgHrByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneRrByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneSkinTempByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneStepByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneRespByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneGravityByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneSpo2ByTs(minTs: Long, maxTs: Long): Int

    // The instrumentation streams landed AFTER this heal was written and were never added to it, so a
    // bad-clock strap's garbage-ts rows survived in them while every sibling stream above was cleaned.
    // They are keyed by the SAME `ts` from the SAME type-47 ingest path, so there is no reason to exempt
    // them. Legacy-rows only in practice (the #547 ingest gate now rejects an implausible ts before it is
    // banked), which is why it went unnoticed. Keep this list synchronized with the `rawTables` local in
    // Swift `WhoopStore.healImplausibleTimestamps`.
    suspend fun pruneSleepStateByTs(minTs: Long, maxTs: Long): Int

    suspend fun prunePpgWaveformByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneEcgWaveformByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneV18AuxByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneEventByTs(minTs: Long, maxTs: Long): Int

    suspend fun pruneBatteryByTs(minTs: Long, maxTs: Long): Int

    /** Daily-metric rows whose `day` key is FUTURE (lexicographically after [today], valid for "yyyy-MM-dd",
     *  any source) or implausibly old (before [minDay]) AND computed (`-noop`). The far-past floor is
     *  `-noop`-scoped so a WHOOP CSV import (bare "my-whoop") carrying REAL multi-year history is never
     *  purged (v8.2.1). String compare is correct for ISO dates. */
    suspend fun pruneDailyMetricByDay(today: String, minDay: String): Int

    /** Sleep-session rows whose onset `startTs` is future (after [maxTs], any source) or implausibly old
     *  (before [minTs]) AND computed (`-noop`), so an imported multi-year sleep history survives (v8.2.1). */
    suspend fun pruneSleepSessionByTs(minTs: Long, maxTs: Long): Int

    // MARK: - PRD-K2: persisted Coach conversation

    suspend fun insertCoachMessagesRaw(rows: List<CoachMessageRow>)

    /** Wipe the entire stored conversation (the Coach toolbar's "Clear conversation" action, and the
     *  first half of a full replace). */
    suspend fun clearCoachMessages()

    /** Replace the capped conversation with the supplied ordered rows. */
    suspend fun replaceCoachMessages(rows: List<CoachMessageRow>) {
        clearCoachMessages()
        if (rows.isNotEmpty()) insertCoachMessagesRaw(rows)
    }
}

/** Translate application entities at one boundary. Swift owns store admission and persistence. */
class StoreWhoopDao internal constructor(
    private val port: StorePort,
    private val writes: CoreWrite,
) : WhoopDao {
    constructor(port: StorePort = StorePort) : this(port, CoreWrite())
    internal constructor(writes: CoreWrite) : this(StorePort, writes)

    internal val mutations = StreamMutations(if (writes.injected) InjectedIngest(writes) else port)
    internal val registry = RegistryRows()

    // DeviceRegistryDao exposes individual steps for in-memory fixtures only.
    private fun refusePartialCustody(): Unit = throw StoreFailure(CoreStoreError.Refused)

    // Live StorePort reads hydrate hot and compacted rows in one Swift snapshot. The existing
    // archive transport override supplies those same streams to offline acquisition clients.
    private suspend fun <T : Any> injectedArchive(read: suspend () -> T?): T? {
        if (port !== StorePort || CoreHydratedStore.rpcOverride == null) return null
        return read() ?: throw StoreFailure(CoreStoreError.Decode)
    }

    // A decoded empty result is different from a failed archive read. Neither may query a live store.
    private fun <T> Pair<Boolean, T?>.archiveValue(): T? =
        if (first) second else throw StoreFailure(CoreStoreError.Decode)

    override suspend fun upsertDevice(device: DeviceRow) {
        port.upsertDevice(UpsertDeviceRequest(device.transfer())).requireStore()
    }

    override suspend fun device(id: String): DeviceRow? =
        port.device(DeviceRequest(DeviceId(id))).requireStore().value?.entity()

    override suspend fun insertHr(
        rows: List<HrSample>, clock: WriteClock, recvMs: List<Long?>?, clockAdjusted: BooleanArray?,
    ): List<Long> =
        mutations.insertHr(rows, clock, recvMs, clockAdjusted)

    override suspend fun hrDifferingSeconds(deviceId: String, from: Long, to: Long): Int =
        injectedArchive { CoreHydratedStore.hrDifferingSeconds(deviceId, from, to) }
            ?: port.hrDifferingSeconds(
                HrDifferingSecondsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun insertRr(
        rows: List<RrInterval>, clock: WriteClock, recvMs: List<Long?>?, clockAdjusted: BooleanArray?,
    ): List<Long> =
        mutations.insertRr(rows, clock, recvMs, clockAdjusted)

    override suspend fun insertEvents(rows: List<EventRow>): List<Long> =
        mutations.insertEvents(rows)

    override suspend fun insertBattery(rows: List<BatterySample>): List<Long> =
        mutations.insertBattery(rows)

    override suspend fun insertSpo2(rows: List<Spo2Sample>): List<Long> =
        mutations.insertSpo2(rows)

    override suspend fun insertSkinTemp(rows: List<SkinTempSample>): List<Long> =
        mutations.insertSkinTemp(rows)

    override suspend fun insertSteps(rows: List<StepSample>): List<Long> =
        mutations.insertSteps(rows)

    override suspend fun insertSleepState(rows: List<SleepStateSampleEntity>): List<Long> =
        mutations.insertSleepState(rows)

    override suspend fun upsertLiveSession(
        deviceId: String, startTs: Long, endTs: Long?,
        chargeAtStart: Double?, floorBpm: Double, ceilingBpm: Double,
        inBandSec: Double, belowSec: Double, aboveSec: Double,
        pushCount: Int, easeCount: Int, hrSource: String,
    ) =
        mutations.upsertLiveSession(deviceId, startTs, endTs, chargeAtStart, floorBpm, ceilingBpm,
            inBandSec, belowSec, aboveSec, pushCount, easeCount, hrSource)

    override suspend fun recentLiveSessions(deviceId: String, limit: Int): List<LiveSessionRow> =
        port.recentLiveSessions(
            RecentLiveSessionsRequest(DeviceId(deviceId), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun insertResp(rows: List<RespSample>): List<Long> =
        mutations.insertResp(rows)

    override suspend fun insertGravity(rows: List<GravitySample>): List<Long> =
        mutations.insertGravity(rows)

    override suspend fun insertPpgHr(rows: List<PpgHrSample>): List<Long> =
        mutations.insertPpgHr(rows)

    override suspend fun insertPpgWaveform(rows: List<PpgWaveformSampleEntity>): List<Long> =
        mutations.insertPpgWaveform(rows)

    override suspend fun insertEcgWaveform(rows: List<EcgWaveformSampleEntity>): List<Long> =
        mutations.insertEcgWaveform(rows)

    override suspend fun insertV18Aux(rows: List<V18AuxSampleEntity>): List<Long> =
        mutations.insertV18Aux(rows)

    override suspend fun prunePpgWaveform(deviceId: String, keep: Int) =
        mutations.prunePpgWaveform(deviceId, keep)

    override suspend fun pruneEcgWaveform(deviceId: String, keep: Int) =
        mutations.pruneEcgWaveform(deviceId, keep)

    override suspend fun pruneV18Aux(deviceId: String, keep: Int) =
        mutations.pruneV18Aux(deviceId, keep)

    override suspend fun upsertDailyMetrics(rows: List<DailyMetric>) {
        port.upsertDailyMetrics(UpsertDailyMetricsRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun upsertSleepSessions(rows: List<SleepSession>) {
        port.upsertSleepSessions(UpsertSleepSessionsRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun sleepSession(deviceId: String, startTs: Long): SleepSession? =
        port.sleepSession(
            SleepSessionRequest(DeviceId(deviceId), EpochSeconds(startTs)),
        ).requireStore().value?.entity()

    override suspend fun updateSleepSession(row: SleepSession): Int =
        port.updateSleepSession(UpdateSleepSessionRequest(row.transfer())).requireStore().value

    override suspend fun deleteSleepSession(deviceId: String, startTs: Long) {
        port.deleteSleepSession(DeleteSleepSessionRequest(DeviceId(deviceId), EpochSeconds(startTs))).requireStore()
    }

    override suspend fun undoDeleteSleepSession(session: SleepSession) {
        port.undoDeleteSleepSession(UndoDeleteSleepSessionRequest(session.transfer())).requireStore()
    }

    override suspend fun insertSleepSession(row: SleepSession): Long =
        port.insertSleepSession(InsertSleepSessionRequest(row.transfer())).requireStore().value

    override suspend fun updateSessionMotion(deviceId: String, sessionStart: Long, json: String?): Int {
        if (!writes.injected) return port.updateSessionMotion(
            UpdateSessionMotionRequest(DeviceId(deviceId), EpochSeconds(sessionStart), json?.let(::SessionMotion)),
        ).requireStore().value
        return writes.sleepMutation(deviceId, sessionStart, CoreWrite.SleepMutation.Motion(json?.let { text ->
            val values = JSONArray(text)
            List(values.length()) { values.getDouble(it) }
        }))
    }

    override suspend fun sessionMotionJson(deviceId: String, sessionStart: Long): String? =
        port.sessionMotionJson(
            SessionMotionJsonRequest(DeviceId(deviceId), EpochSeconds(sessionStart)),
        ).requireStore().value

    override suspend fun updateSessionSleepState(deviceId: String, sessionStart: Long, json: String?): Int {
        if (!writes.injected) return port.updateSessionSleepState(
            UpdateSessionSleepStateRequest(
                DeviceId(deviceId),
                EpochSeconds(sessionStart),
                json?.let(::SessionSleepState),
            ),
        ).requireStore().value
        return writes.sleepMutation(deviceId, sessionStart, CoreWrite.SleepMutation.SleepState(json?.let { text ->
            val values = JSONArray(text)
            List(values.length()) { values.getInt(it) }
        }))
    }

    override suspend fun sessionSleepStateJson(deviceId: String, sessionStart: Long): String? =
        port.sessionSleepStateJson(
            SessionSleepStateJsonRequest(DeviceId(deviceId), EpochSeconds(sessionStart)),
        ).requireStore().value

    override suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>) {
        port.upsertMetricSeries(UpsertMetricSeriesRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun upsertScoreInputProvenance(rows: List<ScoreInputProvenanceRow>) {
        port.upsertScoreInputProvenance(UpsertScoreInputProvenanceRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun scoreInputSource(deviceId: String, day: String, key: String): String? =
        port.scoreInputSource(
            ScoreInputSourceRequest(DeviceId(deviceId), day.logicalDay(), MetricKey(key)),
        ).requireStore().value

    override suspend fun deleteScoreInputProvenanceInRange(deviceId: String, from: String, to: String) {
        port.deleteScoreInputProvenanceInRange(
            DeleteScoreInputProvenanceInRangeRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore()
    }

    override suspend fun deleteMetricSeriesKeyInRange(deviceId: String, from: String, to: String, key: String) {
        port.deleteMetricSeriesKeyInRange(
            DeleteMetricSeriesKeyInRangeRequest(
                DeviceId(deviceId),
                from.logicalDay(),
                to.logicalDay(),
                MetricKey(key),
            ),
        ).requireStore()
    }

    override suspend fun upsertWorkouts(rows: List<WorkoutRow>) {
        port.upsertWorkouts(UpsertWorkoutsRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun replaceHealthConnectWorkouts(rows: List<WorkoutRow>, legacyTitles: List<WorkoutRow>) {
        port.upsertWorkouts(UpsertWorkoutsRequest(
            rows = rows.map { it.transfer() },
            replacingHealthConnectTitles = legacyTitles.map { it.transfer() },
        )).requireStore()
    }

    override suspend fun upsertAppleDaily(rows: List<AppleDaily>) {
        port.upsertAppleDaily(UpsertAppleDailyRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun hrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<HrSample> =
        injectedArchive { CoreHydratedStore.hrSamples(deviceId, from, to, limit, includePpg = true) }
            ?: port.hrSamples(
                HrSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun rawHrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<HrSample> =
        injectedArchive { CoreHydratedStore.hrSamples(deviceId, from, to, limit, includePpg = false) }
            ?: port.rawHrSamples(
                RawHrSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun hrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow> {
        if (port === StorePort) {
            check(CoreRuntime.running || CoreHydratedStore.rpcOverride != null) { "Acquisition store is not open" }
        }
        return injectedArchive { CoreHydratedStore.hrTimed(deviceId, from, to, limit) }
            ?: port.hrTimed(
                HrTimedRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }
    }

    override suspend fun hrBuckets(deviceId: String, from: Long, to: Long, bucketSeconds: Long): List<HrBucket> {
        if (from > to) return emptyList()
        val size = bucketSeconds.coerceAtLeast(1)
        return injectedArchive { CoreHydratedStore.hrBuckets(deviceId, from, to, size) }
            ?: port.hrBuckets(
                HrBucketsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), size),
            ).requireStore().value.map { it.entity() }
    }

    override suspend fun hrBucketsForNights(
        deviceId: String, windows: List<LongRange>, bucketSeconds: Long,
    ): List<List<HrBucket>> {
        if (port === StorePort && CoreHydratedStore.rpcOverride == null) {
            CoreHydratedStore.hrBucketsForNights(deviceId, windows, bucketSeconds)?.let { return it }
        }
        return super<WhoopDao>.hrBucketsForNights(deviceId, windows, bucketSeconds)
    }

    override suspend fun ppgHrSamples(deviceId: String, from: Long, to: Long, limit: Int): List<PpgHrSample> =
        port.ppgHrSamples(
            PpgHrSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun ppgWaveformSamples(deviceId: String, from: Long, to: Long, limit: Int): List<PpgWaveformSampleEntity> =
        port.ppgWaveformSamples(
            PpgWaveformSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun v18AuxSamples(deviceId: String, from: Long, to: Long, limit: Int): List<V18AuxSampleEntity> =
        port.v18AuxSamples(
            V18AuxSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun hrWindowStats(primaryId: String, secondaryId: String, from: Long, to: Long): HrWindowStats =
        injectedArchive { CoreHydratedStore.hrWindowStats(primaryId, secondaryId, from, to) }
            ?: port.hrWindowStats(
                HrWindowStatsRequest(DeviceId(primaryId), DeviceId(secondaryId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value.entity()

    override suspend fun rrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval> =
        injectedArchive { CoreHydratedStore.rrIntervals(deviceId, from, to, limit, mode = "scored") }
            ?: port.rrIntervals(
                RrIntervalsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun rawRrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval> =
        injectedArchive { CoreHydratedStore.rrIntervals(deviceId, from, to, limit, mode = "raw") }
            ?: port.rawRrIntervals(
                RawRrIntervalsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun rrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow> {
        if (port === StorePort) {
            check(CoreRuntime.running || CoreHydratedStore.rpcOverride != null) { "Acquisition store is not open" }
        }
        return injectedArchive { CoreHydratedStore.rrTimed(deviceId, from, to, limit) }
            ?: port.rrTimed(
                RrTimedRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }
    }

    override suspend fun whoop5RrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval> =
        injectedArchive { CoreHydratedStore.rrIntervals(deviceId, from, to, limit, mode = "whoop5") }
            ?: port.whoop5RrIntervals(
                Whoop5RrIntervalsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun whoop4RrIntervals(deviceId: String, from: Long, to: Long, limit: Int): List<RrInterval> =
        injectedArchive { CoreHydratedStore.rrIntervals(deviceId, from, to, limit, mode = "whoop4") }
            ?: port.whoop4RrIntervals(
                Whoop4RrIntervalsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun hasWhoop5RrSource(deviceId: String): Boolean =
        injectedArchive { CoreHydratedStore.rrPolicyBool("hasWhoop5", deviceId) }
            ?: port.hasWhoop5RrSource(HasWhoop5RrSourceRequest(DeviceId(deviceId))).requireStore().value

    override suspend fun hasWhoop4HistoricalRrSource(deviceId: String): Boolean =
        injectedArchive { CoreHydratedStore.rrPolicyBool("hasWhoop4Historical", deviceId) }
            ?: port.hasWhoop4HistoricalRrSource(
                HasWhoop4HistoricalRrSourceRequest(DeviceId(deviceId)),
            ).requireStore().value

    override suspend fun legacyWhoop5RrWithheld(deviceId: String, from: Long, to: Long): Boolean =
        injectedArchive { CoreHydratedStore.rrPolicyBool("legacyWithheld", deviceId, from, to) }
            ?: port.legacyWhoop5RrWithheld(
                LegacyWhoop5RrWithheldRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun firstScorableWhoop5RrTs(deviceId: String): Long? {
        injectedArchive { CoreHydratedStore.rrPolicyTimestamp("firstScorableWhoop5", deviceId) }?.let { return it.archiveValue() }
        return port.firstScorableWhoop5RrTs(FirstScorableWhoop5RrTsRequest(DeviceId(deviceId))).requireStore().value
    }

    override suspend fun firstRecordedRrTs(deviceId: String): Long? {
        injectedArchive { CoreHydratedStore.rrPolicyTimestamp("firstRecorded", deviceId) }?.let { return it.archiveValue() }
        return port.firstRecordedRrTs(FirstRecordedRrTsRequest(DeviceId(deviceId))).requireStore().value
    }

    override suspend fun promoteWhoop5RrSource(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int, source: Int) =
        mutations.promoteWhoop5RrSource(deviceId, ts, rrMs, seq, ord, source)

    override suspend fun promoteWhoop4HistoricalRr(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int) =
        mutations.promoteWhoop4HistoricalRr(deviceId, ts, rrMs, seq, ord)

    override suspend fun flagWhoop5RrFill(deviceId: String, fromTs: Long, toTs: Long) =
        mutations.flagWhoop5RrFill(deviceId, fromTs, toTs)

    override suspend fun flagWhoop5RrSentinel(deviceId: String, fromTs: Long, toTs: Long) =
        mutations.flagWhoop5RrSentinel(deviceId, fromTs, toTs)

    override suspend fun events(deviceId: String, from: Long, to: Long, limit: Int): List<EventRow> =
        port.events(
            EventsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun eventsByKind(deviceId: String, kind: String, from: Long, to: Long, limit: Int): List<EventRow> =
        port.eventsByKind(
            EventsByKindRequest(DeviceId(deviceId), kind, EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun batterySamples(deviceId: String, from: Long, to: Long, limit: Int): List<BatterySample> =
        port.batterySamples(
            BatterySamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun batteryReadings(deviceId: String, from: Long, to: Long, limit: Int): List<BatterySample> =
        port.batteryReadings(
            BatteryReadingsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun spo2Samples(deviceId: String, from: Long, to: Long, limit: Int): List<Spo2Sample> =
        port.spo2Samples(
            Spo2SamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun skinTempSamples(deviceId: String, from: Long, to: Long, limit: Int): List<SkinTempSample> =
        injectedArchive { CoreHydratedStore.skinTempSamples(deviceId, from, to, limit) }
            ?: port.skinTempSamples(
                SkinTempSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun stepSamples(deviceId: String, from: Long, to: Long, limit: Int): List<StepSample> =
        injectedArchive { CoreHydratedStore.stepSamples(deviceId, from, to, limit) }
            ?: port.stepSamples(
                StepSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun stepSampleBefore(deviceId: String, onset: Long): StepSample? {
        injectedArchive { CoreHydratedStore.stepSampleBefore(deviceId, onset) }?.let { return it.archiveValue() }
        return port.stepSampleBefore(
            StepSampleBeforeRequest(DeviceId(deviceId), EpochSeconds(onset)),
        ).requireStore().value?.entity()
    }

    override suspend fun hasStepActivityClasses(deviceId: String, onset: Long, endExclusive: Long): Boolean =
        injectedArchive { CoreHydratedStore.hasStepActivityClasses(deviceId, onset, endExclusive) }
            ?: port.hasStepActivityClasses(
                HasStepActivityClassesRequest(DeviceId(deviceId), EpochSeconds(onset), EpochSeconds(endExclusive)),
            ).requireStore().value

    override suspend fun firstStepTimestamp(deviceId: String, onset: Long, endExclusive: Long): Long? {
        injectedArchive { CoreHydratedStore.stepCoverage(deviceId, onset, endExclusive) }?.let { return it.first }
        return port.firstStepTimestamp(
            FirstStepTimestampRequest(DeviceId(deviceId), EpochSeconds(onset), EpochSeconds(endExclusive)),
        ).requireStore().value
    }

    override suspend fun lastStepTimestamp(deviceId: String, onset: Long, endExclusive: Long): Long? {
        injectedArchive { CoreHydratedStore.stepCoverage(deviceId, onset, endExclusive) }?.let { return it.last }
        return port.lastStepTimestamp(
            LastStepTimestampRequest(DeviceId(deviceId), EpochSeconds(onset), EpochSeconds(endExclusive)),
        ).requireStore().value
    }

    override suspend fun stepSamplesPage(deviceId: String, afterExclusive: Long, endExclusive: Long, limit: Int): List<StepSample> =
        injectedArchive { CoreHydratedStore.stepSamplesPage(deviceId, afterExclusive, endExclusive, limit) }
            ?: port.stepSamplesPage(
                StepSamplesPageRequest(
                    DeviceId(deviceId),
                    EpochSeconds(afterExclusive),
                    EpochSeconds(endExclusive),
                    limit,
                ),
            ).requireStore().value.map { it.entity() }

    override suspend fun sleepStateSamples(deviceId: String, from: Long, to: Long, limit: Int): List<SleepStateSampleEntity> =
        injectedArchive { CoreHydratedStore.sleepStateSamples(deviceId, from, to, limit) }
            ?: port.sleepStateSamples(
                SleepStateSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun respSamples(deviceId: String, from: Long, to: Long, limit: Int): List<RespSample> =
        port.respSamples(
            RespSamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun gravitySamples(deviceId: String, from: Long, to: Long, limit: Int): List<GravitySample> =
        injectedArchive { CoreHydratedStore.gravitySamples(deviceId, from, to, limit) }
            ?: port.gravitySamples(
                GravitySamplesRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
            ).requireStore().value.map { it.entity() }

    override suspend fun streamPresence(deviceId: String, from: Long, to: Long): WhoopDao.StreamPresence =
        injectedArchive { CoreHydratedStore.streamPresence(deviceId, from, to) }
            ?: port.streamPresence(
                StreamPresenceRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value.entity()

    override suspend fun rawSampleCountsByDevice(from: Long, to: Long): List<WhoopDao.DeviceSampleCount> =
        injectedArchive { CoreHydratedStore.rawSampleCountsByDevice(from, to) }
            ?: port.rawSampleCountsByDevice(
                RawSampleCountsByDeviceRequest(EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value.map { it.entity() }

    override suspend fun dailyMetricsRange(deviceId: String, from: String, to: String): List<DailyMetric> =
        port.dailyMetricsRange(
            DailyMetricsRangeRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }

    override fun dailyMetricsRangeFlow(deviceId: String, from: String, to: String): Flow<List<DailyMetric>> = port.observe {
        port.dailyMetricsRangeFlow(
            DailyMetricsRangeFlowRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }
    }

    override suspend fun deleteDailyMetricsInRange(deviceId: String, from: String, to: String) {
        port.deleteDailyMetricsInRange(
            DeleteDailyMetricsInRangeRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore()
    }

    override suspend fun days(deviceId: String): List<DailyMetric> =
        port.days(DaysRequest(DeviceId(deviceId))).requireStore().value.map { it.entity() }

    override suspend fun daysCount(deviceId: String): Int =
        port.daysCount(DaysCountRequest(DeviceId(deviceId))).requireStore().value

    override fun daysFlow(deviceId: String): Flow<List<DailyMetric>> = port.observe {
        port.daysFlow(DaysFlowRequest(DeviceId(deviceId))).requireStore().value.map { it.entity() }
    }

    override suspend fun dailyMetricDeviceIds(): List<String> =
        port.dailyMetricDeviceIds(DailyMetricDeviceIdsRequest()).requireStore().value

    override suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String> =
        port.dailyMetricDays(
            DailyMetricDaysRequest(DeviceId(deviceId), days.map { it.logicalDay() }),
        ).requireStore().value.map { it.value.toString() }

    override suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean {
        if (!writes.injected) return port.commitHealthConnectWakeDay(
            CommitHealthConnectWakeDayRequest(metric.transfer(), sessions.map { it.transfer() }),
        ).requireStore().value
        return writes.importHealthDay(CoreWrite.HealthDay(
            deviceId = metric.deviceId, day = metric.day, dailyMetric = metric,
            calibratedSpo2SourceId = "health-connect",
            sleepSessions = sessions.map { session ->
                require(session.deviceId == metric.deviceId)
                val minutes = session.stagesJSON?.let(::JSONArray)
                CoreWrite.HealthSleep(session.startTs, session.endTs, stageMinutes = minutes?.let {
                    List(it.length()) { i ->
                        val row = it.getJSONObject(i)
                        CoreWrite.StageMinutes(row.getString("stage"), row.getDouble("min"))
                    }
                })
            },
        )).let { it.changed || it.dailyInserted == true }
    }

    override fun recentDaysFlow(deviceId: String, limit: Int): Flow<List<DailyMetric>> = port.observe {
        port.recentDaysFlow(RecentDaysFlowRequest(DeviceId(deviceId), limit)).requireStore().value.map { it.entity() }
    }

    override suspend fun sleepSessions(deviceId: String, from: Long, to: Long, limit: Int): List<SleepSession> =
        port.sleepSessions(
            SleepSessionsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun editedSleepSessions(deviceId: String): List<SleepSession> =
        port.editedSleepSessions(
            EditedSleepSessionsRequest(DeviceId(deviceId)),
        ).requireStore().value.map { it.entity() }

    override fun editedSleepSessionsFlow(deviceId: String): Flow<List<SleepSession>> = port.observe {
        port.editedSleepSessionsFlow(
            EditedSleepSessionsFlowRequest(DeviceId(deviceId)),
        ).requireStore().value.map { it.entity() }
    }

    override suspend fun metricSeries(deviceId: String, key: String, from: String, to: String): List<MetricSeriesRow> =
        port.metricSeries(
            MetricSeriesRequest(DeviceId(deviceId), MetricKey(key), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }

    override fun metricSeriesFlow(deviceId: String, key: String, from: String, to: String): Flow<List<MetricSeriesRow>> = port.observe {
        port.metricSeriesFlow(
            MetricSeriesFlowRequest(DeviceId(deviceId), MetricKey(key), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }
    }

    override suspend fun metricKeys(deviceId: String): List<String> =
        port.metricKeys(MetricKeysRequest(DeviceId(deviceId))).requireStore().value

    override suspend fun metricSeriesKeyCount(deviceId: String, key: String): Int =
        port.metricSeriesKeyCount(MetricSeriesKeyCountRequest(DeviceId(deviceId), MetricKey(key))).requireStore().value

    override suspend fun latestMetricSeriesRow(deviceId: String, key: String): MetricSeriesRow? =
        port.latestMetricSeriesRow(
            LatestMetricSeriesRowRequest(DeviceId(deviceId), MetricKey(key)),
        ).requireStore().value?.entity()

    override suspend fun deleteMetricSeriesPoint(deviceId: String, day: String, key: String) {
        port.deleteMetricSeriesPoint(
            DeleteMetricSeriesPointRequest(DeviceId(deviceId), day.logicalDay(), MetricKey(key)),
        ).requireStore()
    }

    override suspend fun deleteMetricSeries(deviceId: String, key: String) {
        port.deleteMetricSeries(DeleteMetricSeriesRequest(DeviceId(deviceId), MetricKey(key))).requireStore()
    }

    override suspend fun insertLabMarkersRaw(rows: List<LabMarkerRow>) {
        port.insertLabMarkersRaw(InsertLabMarkersRawRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun labMarkersByCategory(deviceId: String, category: String): List<LabMarkerRow> =
        port.labMarkersByCategory(
            LabMarkersByCategoryRequest(DeviceId(deviceId), category),
        ).requireStore().value.map { it.entity() }

    override suspend fun labMarkersByKey(deviceId: String, markerKey: String): List<LabMarkerRow> =
        port.labMarkersByKey(
            LabMarkersByKeyRequest(DeviceId(deviceId), markerKey),
        ).requireStore().value.map { it.entity() }

    override suspend fun markerKeysPresent(deviceId: String): List<String> =
        port.markerKeysPresent(MarkerKeysPresentRequest(DeviceId(deviceId))).requireStore().value

    override suspend fun labMarkerById(id: String): LabMarkerRow? =
        port.labMarkerById(LabMarkerByIdRequest(id)).requireStore().value?.entity()

    override suspend fun latestNumericForCell(deviceId: String, markerKey: String, day: String): Double? =
        port.latestNumericForCell(
            LatestNumericForCellRequest(DeviceId(deviceId), markerKey, day.logicalDay()),
        ).requireStore().value

    override suspend fun deleteLabMarkerRaw(id: String) {
        port.deleteLabMarkerRaw(DeleteLabMarkerRawRequest(id)).requireStore()
    }

    override suspend fun metricSeriesCount(deviceId: String): Int =
        port.metricSeriesCount(MetricSeriesCountRequest(DeviceId(deviceId))).requireStore().value

    override suspend fun reassignAppleDaily(from: String, to: String) {
        port.reassignAppleDaily(ReassignAppleDailyRequest(DeviceId(from), DeviceId(to))).requireStore()
    }

    override suspend fun reassignWorkoutsBySource(from: String, to: String, source: String) {
        port.reassignWorkoutsBySource(
            ReassignWorkoutsBySourceRequest(DeviceId(from), DeviceId(to), source),
        ).requireStore()
    }

    override suspend fun legacyJournalInputs(): List<JournalEntry> =
        port.legacyJournalInputs(LegacyJournalInputsRequest()).requireStore().value.map { it.entity() }

    override suspend fun legacyHydrationInputs(): List<MetricSeriesRow> =
        port.legacyHydrationInputs(LegacyHydrationInputsRequest()).requireStore().value.map { it.entity() }

    override suspend fun journal(deviceId: String, from: String, to: String): List<JournalEntry> =
        port.journal(
            JournalRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }

    override suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int): List<WorkoutRow> =
        port.workouts(
            WorkoutsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun workoutsPage(deviceId: String, afterTs: Long, afterSport: String, to: Long, limit: Int): List<WorkoutRow> =
        port.workoutsPage(
            WorkoutsPageRequest(DeviceId(deviceId), afterTs, afterSport, EpochSeconds(to), limit),
        ).requireStore().value.map { it.entity() }

    override suspend fun workoutsCount(deviceId: String, from: Long, to: Long): Int =
        port.workoutsCount(
            WorkoutsCountRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
        ).requireStore().value

    override suspend fun sumWorkoutSteps(deviceId: String, from: Long, to: Long): Int =
        port.sumWorkoutSteps(
            SumWorkoutStepsRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
        ).requireStore().value

    override suspend fun appleDaily(deviceId: String, from: String, to: String): List<AppleDaily> =
        port.appleDaily(
            AppleDailyRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore().value.map { it.entity() }

    override suspend fun appleDailyCount(deviceId: String, from: String, to: String): Int =
        port.appleDailyCount(
            AppleDailyCountRequest(DeviceId(deviceId), from.logicalDay(), to.logicalDay()),
        ).requireStore().value

    override suspend fun deleteWorkoutByKey(deviceId: String, startTs: Long, sport: String) {
        port.deleteWorkoutByKey(
            DeleteWorkoutByKeyRequest(DeviceId(deviceId), EpochSeconds(startTs), sport),
        ).requireStore()
    }

    override suspend fun dismissedWorkouts(deviceId: String): List<DismissedWorkout> =
        port.dismissedWorkouts(DismissedWorkoutsRequest(DeviceId(deviceId))).requireStore().value.map { it.entity() }

    override suspend fun dismissedSleeps(deviceId: String): List<DismissedSleep> =
        port.dismissedSleeps(DismissedSleepsRequest(DeviceId(deviceId))).requireStore().value.map { it.entity() }

    override suspend fun deleteDismissedSleep(deviceId: String, startTs: Long) {
        port.deleteDismissedSleep(
            DeleteDismissedSleepRequest(DeviceId(deviceId), EpochSeconds(startTs)),
        ).requireStore()
    }

    override suspend fun latestHrSampleTs(deviceId: String): Long? {
        injectedArchive { CoreHydratedStore.latestHrSampleTs(deviceId) }?.let { return it.archiveValue() }
        return port.latestHrSampleTs(LatestHrSampleTsRequest(DeviceId(deviceId))).requireStore().value
    }

    override suspend fun countHr(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.hr }
            ?: port.countHr(CountHrRequest()).requireStore().value

    override suspend fun maxHrTs(): Long =
        injectedArchive { CoreHydratedStore.hrFingerprint()?.maxTs }
            ?: port.maxHrTs(MaxHrTsRequest()).requireStore().value

    override suspend fun analysisFingerprint(): String =
        injectedArchive { CoreHydratedStore.analysisFingerprint() }
            ?: port.analysisFingerprint(AnalysisFingerprintRequest()).requireStore().value

    override suspend fun countHrInWindow(deviceId: String, from: Long, to: Long): Int =
        injectedArchive { CoreHydratedStore.hrFingerprintWindow(deviceId, from, to)?.count }
            ?: port.countHrInWindow(
                CountHrInWindowRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun maxHrTsInWindow(deviceId: String, from: Long, to: Long): Long =
        injectedArchive { CoreHydratedStore.hrFingerprintWindow(deviceId, from, to)?.maxTs }
            ?: port.maxHrTsInWindow(
                MaxHrTsInWindowRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun hasHrInWindow(deviceId: String, from: Long, to: Long): Boolean =
        injectedArchive { CoreHydratedStore.hasHrInWindow(deviceId, from, to) }
            ?: port.hasHrInWindow(
                HasHrInWindowRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun gravityWitnessInWindow(deviceId: String, from: Long, to: Long): GravityWitness =
        injectedArchive { CoreHydratedStore.gravityWitnessInWindow(deviceId, from, to) }
            ?: port.gravityWitnessInWindow(
                GravityWitnessInWindowRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value.entity()

    override suspend fun dayStreamFingerprint(deviceId: String, from: Long, to: Long): String =
        injectedArchive { CoreHydratedStore.dayStreamFingerprint(deviceId, from, to) }
            ?: port.dayStreamFingerprint(
                DayStreamFingerprintRequest(DeviceId(deviceId), EpochSeconds(from), EpochSeconds(to)),
            ).requireStore().value

    override suspend fun countRr(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.rr }
            ?: port.countRr(CountRrRequest()).requireStore().value

    override suspend fun countEvents(): Int =
        port.countEvents(CountEventsRequest()).requireStore().value

    override suspend fun countBattery(): Int =
        port.countBattery(CountBatteryRequest()).requireStore().value

    override suspend fun countSpo2(): Int =
        port.countSpo2(CountSpo2Request()).requireStore().value

    override suspend fun countSkinTemp(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.skinTemp }
            ?: port.countSkinTemp(CountSkinTempRequest()).requireStore().value

    override suspend fun countSteps(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.steps }
            ?: port.countSteps(CountStepsRequest()).requireStore().value

    override suspend fun countPpgHr(): Int =
        port.countPpgHr(CountPpgHrRequest()).requireStore().value

    override suspend fun countSleepState(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.sleepState }
            ?: port.countSleepState(CountSleepStateRequest()).requireStore().value

    override suspend fun countPpgWaveform(): Int =
        port.countPpgWaveform(CountPpgWaveformRequest()).requireStore().value

    override suspend fun countEcgWaveform(): Int =
        port.countEcgWaveform(CountEcgWaveformRequest()).requireStore().value

    override suspend fun countV18Aux(): Int =
        port.countV18Aux(CountV18AuxRequest()).requireStore().value

    override suspend fun countResp(): Int =
        port.countResp(CountRespRequest()).requireStore().value

    override suspend fun countGravity(): Int =
        injectedArchive { CoreHydratedStore.storageCounts()?.gravity }
            ?: port.countGravity(CountGravityRequest()).requireStore().value

    override suspend fun latestHr(deviceId: String): HrSample? {
        injectedArchive { CoreHydratedStore.latestHr(deviceId) }?.let { return it.archiveValue() }
        return port.latestHr(LatestHrRequest(DeviceId(deviceId))).requireStore().value?.entity()
    }

    override suspend fun latestBattery(deviceId: String): BatterySample? =
        port.latestBattery(LatestBatteryRequest(DeviceId(deviceId))).requireStore().value?.entity()

    override suspend fun pruneHrByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneHrByTs(minTs, maxTs)

    override suspend fun pruneHrAltByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneHrAltByTs(minTs, maxTs)

    override suspend fun prunePpgHrByTs(minTs: Long, maxTs: Long): Int =
        mutations.prunePpgHrByTs(minTs, maxTs)

    override suspend fun pruneRrByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneRrByTs(minTs, maxTs)

    override suspend fun pruneSkinTempByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneSkinTempByTs(minTs, maxTs)

    override suspend fun pruneStepByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneStepByTs(minTs, maxTs)

    override suspend fun pruneRespByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneRespByTs(minTs, maxTs)

    override suspend fun pruneGravityByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneGravityByTs(minTs, maxTs)

    override suspend fun pruneSpo2ByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneSpo2ByTs(minTs, maxTs)

    override suspend fun pruneSleepStateByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneSleepStateByTs(minTs, maxTs)

    override suspend fun prunePpgWaveformByTs(minTs: Long, maxTs: Long): Int =
        mutations.prunePpgWaveformByTs(minTs, maxTs)

    override suspend fun pruneEcgWaveformByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneEcgWaveformByTs(minTs, maxTs)

    override suspend fun pruneV18AuxByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneV18AuxByTs(minTs, maxTs)

    override suspend fun pruneEventByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneEventByTs(minTs, maxTs)

    override suspend fun pruneBatteryByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneBatteryByTs(minTs, maxTs)

    override suspend fun pruneDailyMetricByDay(today: String, minDay: String): Int =
        mutations.pruneDailyMetricByDay(today, minDay)

    override suspend fun pruneSleepSessionByTs(minTs: Long, maxTs: Long): Int =
        mutations.pruneSleepSessionByTs(minTs, maxTs)

    override suspend fun insertCoachMessagesRaw(rows: List<CoachMessageRow>) {
        port.insertCoachMessagesRaw(InsertCoachMessagesRawRequest(rows.map { it.transfer() })).requireStore()
    }

    override suspend fun clearCoachMessages() {
        port.clearCoachMessages(ClearCoachMessagesRequest()).requireStore()
    }

    override suspend fun pairedDevices(): List<PairedDeviceRow> =
        registry.pairedDevices()

    override suspend fun activeDeviceId(): String? =
        registry.activeDeviceId()

    override suspend fun upsertPairedDevice(row: PairedDeviceRow) =
        registry.upsertPairedDevice(row)

    override suspend fun demoteActive() = refusePartialCustody()
    override suspend fun promote(id: String, now: Long) = refusePartialCustody()
    override suspend fun touchLastSeen(id: String, now: Long) =
        registry.touchLastSeen(id, now)

    override suspend fun archiveDevice(id: String) =
        registry.archiveDevice(id)

    override suspend fun renameDevice(id: String, nickname: String?) =
        registry.renameDevice(id, nickname)

    override suspend fun setModel(id: String, model: String) =
        registry.setModel(id, model)

    override suspend fun setPeripheralId(id: String, peripheralId: String?) =
        registry.setPeripheralId(id, peripheralId)

    override suspend fun deviceForPeripheralId(peripheralId: String): PairedDeviceRow? =
        registry.deviceForPeripheralId(peripheralId)

    override suspend fun deleteHrFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteHrAltFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteRrFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteSpo2For(deviceId: String) = refusePartialCustody()
    override suspend fun deleteSkinTempFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteRespFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteGravityFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteStepsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deletePpgHrFor(deviceId: String) = refusePartialCustody()
    override suspend fun deletePpgWaveformFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteEcgWaveformFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteV18AuxFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteEventsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteBatteryFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteDailyMetricsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteSleepSessionsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteJournalFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteWorkoutsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteAppleDailyFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteAppleStepHoursFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteMetricSeriesFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteDayOwnershipFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteScoreInputProvenanceFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteSleepStatesFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLabMarkersFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiveSessionsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteDismissedWorkoutsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteDismissedSleepsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftExercisesFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftProgramsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftProgramItemsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftSessionsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftSetsFor(deviceId: String) = refusePartialCustody()
    override suspend fun deleteLiftSets(ids: List<String>) = refusePartialCustody()
    override suspend fun reKeyHr(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyHrAlt(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyRr(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeySpo2(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeySkinTemp(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyResp(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyGravity(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeySteps(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyPpgHr(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyPpgWaveform(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyEcgWaveform(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyV18Aux(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyEvents(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyBattery(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyDailyMetrics(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeySleepSessions(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyJournal(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyWorkouts(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyAppleDaily(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyAppleStepHour(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyMetricSeries(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyDayOwnership(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeySleepStates(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLabMarkers(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiveSessions(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyDismissedWorkouts(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyDismissedSleeps(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiftExercises(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiftPrograms(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiftProgramItems(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiftSessions(from: String, to: String) = refusePartialCustody()
    override suspend fun reKeyLiftSets(from: String, to: String) = refusePartialCustody()
    override suspend fun pairedDevice(id: String): PairedDeviceRow? =
        registry.pairedDevice(id)

    override suspend fun deletePairedDeviceRow(id: String) = refusePartialCustody()
    override suspend fun deleteDeviceRow(id: String) = refusePartialCustody()
    override suspend fun setDayOwner(row: DayOwnershipRow) {
        port.setDayOwner(SetDayOwnerRequest(row.transfer())).requireStore()
    }

    override suspend fun dayOwner(day: String): DayOwnershipRow? =
        port.dayOwner(DayOwnerRequest(day.logicalDay())).requireStore().value?.entity()

    override suspend fun hideDismissedSleepFromManagement(deviceId: String, startTs: Long): Int =
        port.hideDismissedSleepFromManagement(
            HideDismissedSleepFromManagementRequest(DeviceId(deviceId), EpochSeconds(startTs)),
        ).requireStore().value
}

private fun String.logicalDay(): LogicalDay = try {
    LogicalDay(LocalDate.parse(this))
} catch (_: DateTimeParseException) {
    throw StoreFailure(CoreStoreError.Invalid)
}

private fun DeviceRow.transfer() = com.noop.core.DeviceRow(
    id = DeviceId(id),
    mac = mac,
    name = name,
    firstSeen = firstSeen,
    lastSeen = lastSeen,
)

private fun DailyMetric.transfer() = com.noop.core.DailyMetric(
    deviceId = DeviceId(deviceId),
    day = day,
    totalSleepMin = totalSleepMin,
    efficiency = efficiency,
    deepMin = deepMin,
    remMin = remMin,
    lightMin = lightMin,
    disturbances = disturbances,
    restingHr = restingHr,
    avgHrv = avgHrv,
    recovery = recovery,
    strain = strain,
    exerciseCount = exerciseCount,
    spo2Pct = spo2Pct,
    skinTempDevC = skinTempDevC,
    respRateBpm = respRateBpm,
    steps = steps,
    activeKcalEst = activeKcalEst,
    spo2Red = spo2Red,
    spo2Ir = spo2Ir,
    avgSdnn = avgSdnn,
    skinTempC = skinTempC,
    sleepHrOnly = sleepHrOnly,
)

private fun SleepSession.transfer() = com.noop.core.SleepSession(
    deviceId = DeviceId(deviceId),
    startTs = startTs,
    endTs = endTs,
    efficiency = efficiency,
    restingHr = restingHr,
    avgHrv = avgHrv,
    stagesJSON = stagesJSON,
    userEdited = userEdited,
    startTsAdjusted = startTsAdjusted,
    motionJSON = motionJSON,
    sleepStateJSON = sleepStateJSON,
    stagingSparse = stagingSparse,
)

private fun MetricSeriesRow.transfer() = com.noop.core.MetricSeriesRow(
    deviceId = DeviceId(deviceId),
    day = day,
    key = key,
    value = value,
)

private fun ScoreInputProvenanceRow.transfer() = com.noop.core.ScoreInputProvenanceRow(
    deviceId = DeviceId(deviceId),
    day = day,
    key = key,
    sourceId = sourceId,
)

private fun WorkoutRow.transfer() = com.noop.core.WorkoutRow(
    deviceId = DeviceId(deviceId),
    startTs = startTs,
    endTs = endTs,
    sport = sport,
    source = source,
    durationS = durationS,
    energyKcal = energyKcal,
    avgHr = avgHr,
    maxHr = maxHr,
    strain = strain,
    distanceM = distanceM,
    zonesJSON = zonesJSON,
    notes = notes,
    routePolyline = routePolyline,
    steps = steps,
)

private fun AppleDaily.transfer() = com.noop.core.AppleDaily(
    deviceId = DeviceId(deviceId),
    day = day,
    steps = steps,
    activeKcal = activeKcal,
    basalKcal = basalKcal,
    vo2max = vo2max,
    avgHr = avgHr,
    maxHr = maxHr,
    walkingHr = walkingHr,
    weightKg = weightKg,
)

private fun LabMarkerRow.transfer() = com.noop.core.LabMarkerRow(
    id = id,
    deviceId = DeviceId(deviceId),
    markerKey = markerKey,
    category = category,
    day = day,
    takenAt = takenAt,
    value = value,
    valueText = valueText,
    unit = unit,
    source = source,
    note = note,
    referenceText = referenceText,
)

private fun CoachMessageRow.transfer() = com.noop.core.CoachMessageRow(
    id = id,
    role = role,
    text = text,
    provider = provider,
    createdAt = createdAt,
    orderIndex = orderIndex,
)

private fun DayOwnershipRow.transfer() = com.noop.core.DayOwnershipRow(
    day = day,
    deviceId = DeviceId(deviceId),
    locked = locked,
)

private fun com.noop.core.DeviceRow.entity() = DeviceRow(
    id = id.value,
    mac = mac,
    name = name,
    firstSeen = firstSeen,
    lastSeen = lastSeen,
)

private fun com.noop.core.LiveSessionRow.entity() = LiveSessionRow(
    deviceId = deviceId.value,
    startTs = startTs,
    endTs = endTs,
    chargeAtStart = chargeAtStart,
    floorBpm = floorBpm,
    ceilingBpm = ceilingBpm,
    inBandSec = inBandSec,
    belowSec = belowSec,
    aboveSec = aboveSec,
    pushCount = pushCount,
    easeCount = easeCount,
    hrSource = hrSource,
)

private fun com.noop.core.SleepSession.entity() = SleepSession(
    deviceId = deviceId.value,
    startTs = startTs,
    endTs = endTs,
    efficiency = efficiency,
    restingHr = restingHr,
    avgHrv = avgHrv,
    stagesJSON = stagesJSON,
    userEdited = userEdited,
    startTsAdjusted = startTsAdjusted,
    motionJSON = motionJSON,
    sleepStateJSON = sleepStateJSON,
    stagingSparse = stagingSparse,
)

private fun com.noop.core.HrSample.entity() = HrSample(
    deviceId = deviceId.value,
    ts = ts,
    bpm = bpm,
    synced = synced,
    recvMs = recvMs,
)

private fun com.noop.core.HrTimedRow.entity() = HrTimedRow(
    ts = ts,
    bpm = bpm,
    tsSource = tsSource,
    recvMs = recvMs,
    alt = alt,
)

private fun com.noop.core.HrBucket.entity() = HrBucket(
    bucket = bucket,
    avgBpm = avgBpm,
    minBpm = minBpm,
    maxBpm = maxBpm,
)

private fun com.noop.core.PpgHrSample.entity() = PpgHrSample(
    deviceId = deviceId.value,
    ts = ts,
    bpm = bpm,
    conf = conf,
    synced = synced,
)

private fun com.noop.core.PpgWaveformSampleEntity.entity() = PpgWaveformSampleEntity(
    deviceId = deviceId.value,
    ts = ts,
    samples = samples,
    burstIndex = burstIndex,
    baseCode = baseCode,
)

private fun com.noop.core.V18AuxSampleEntity.entity() = V18AuxSampleEntity(
    deviceId = deviceId.value,
    ts = ts,
    fields = fields,
)

private fun com.noop.core.HrWindowStats.entity() = HrWindowStats(
    n = n,
    avg = avg,
    max = max,
)

private fun com.noop.core.RrInterval.entity() = RrInterval(
    deviceId = deviceId.value,
    ts = ts,
    rrMs = rrMs,
    seq = seq,
    synced = synced,
    ord = ord,
    srcChannel = srcChannel,
    tsSuspect = tsSuspect,
)

private fun com.noop.core.RrTimedRow.entity() = RrTimedRow(
    ts = ts,
    rrMs = rrMs,
    tsSource = tsSource,
    recvMs = recvMs,
)

private fun com.noop.core.EventRow.entity() = EventRow(
    deviceId = deviceId.value,
    ts = ts,
    kind = kind,
    payloadJSON = payloadJSON,
    synced = synced,
)

private fun com.noop.core.BatterySample.entity() = BatterySample(
    deviceId = deviceId.value,
    ts = ts,
    soc = soc,
    mv = mv,
    synced = synced,
    charging = charging,
    source = source,
    normalizedPct = normalizedPct,
)

private fun com.noop.core.Spo2Sample.entity() = Spo2Sample(
    deviceId = deviceId.value,
    ts = ts,
    red = red,
    ir = ir,
    synced = synced,
)

private fun com.noop.core.SkinTempSample.entity() = SkinTempSample(
    deviceId = deviceId.value,
    ts = ts,
    raw = raw,
    synced = synced,
    aux1Raw = aux1Raw,
    aux2Raw = aux2Raw,
)

private fun com.noop.core.StepSample.entity() = StepSample(
    deviceId = deviceId.value,
    ts = ts,
    counter = counter,
    activityClass = activityClass,
    synced = synced,
)

private fun com.noop.core.SleepStateSampleEntity.entity() = SleepStateSampleEntity(
    deviceId = deviceId.value,
    ts = ts,
    state = state,
    rawByte = rawByte,
)

private fun com.noop.core.RespSample.entity() = RespSample(
    deviceId = deviceId.value,
    ts = ts,
    raw = raw,
    synced = synced,
)

private fun com.noop.core.GravitySample.entity() = GravitySample(
    deviceId = deviceId.value,
    ts = ts,
    x = x,
    y = y,
    z = z,
    synced = synced,
    dynAccel = dynAccel,
)

private fun com.noop.core.StreamPresence.entity() = WhoopDao.StreamPresence(
    hr = hr,
    rr = rr,
    gravity = gravity,
    steps = steps,
)

private fun com.noop.core.DeviceSampleCount.entity() = WhoopDao.DeviceSampleCount(
    deviceId = deviceId.value,
    total = total,
)

private fun com.noop.core.DailyMetric.entity() = DailyMetric(
    deviceId = deviceId.value,
    day = day,
    totalSleepMin = totalSleepMin,
    efficiency = efficiency,
    deepMin = deepMin,
    remMin = remMin,
    lightMin = lightMin,
    disturbances = disturbances,
    restingHr = restingHr,
    avgHrv = avgHrv,
    recovery = recovery,
    strain = strain,
    exerciseCount = exerciseCount,
    spo2Pct = spo2Pct,
    skinTempDevC = skinTempDevC,
    respRateBpm = respRateBpm,
    steps = steps,
    activeKcalEst = activeKcalEst,
    spo2Red = spo2Red,
    spo2Ir = spo2Ir,
    avgSdnn = avgSdnn,
    skinTempC = skinTempC,
    sleepHrOnly = sleepHrOnly,
)

private fun com.noop.core.MetricSeriesRow.entity() = MetricSeriesRow(
    deviceId = deviceId.value,
    day = day,
    key = key,
    value = value,
)

private fun com.noop.core.LabMarkerRow.entity() = LabMarkerRow(
    id = id,
    deviceId = deviceId.value,
    markerKey = markerKey,
    category = category,
    day = day,
    takenAt = takenAt,
    value = value,
    valueText = valueText,
    unit = unit,
    source = source,
    note = note,
    referenceText = referenceText,
)

private fun com.noop.core.JournalEntry.entity() = JournalEntry(
    deviceId = deviceId.value,
    day = day,
    question = question,
    answeredYes = answeredYes,
    notes = notes,
    numericValue = numericValue,
)

private fun com.noop.core.WorkoutRow.entity() = WorkoutRow(
    deviceId = deviceId.value,
    startTs = startTs,
    endTs = endTs,
    sport = sport,
    source = source,
    durationS = durationS,
    energyKcal = energyKcal,
    avgHr = avgHr,
    maxHr = maxHr,
    strain = strain,
    distanceM = distanceM,
    zonesJSON = zonesJSON,
    notes = notes,
    routePolyline = routePolyline,
    steps = steps,
)

private fun com.noop.core.AppleDaily.entity() = AppleDaily(
    deviceId = deviceId.value,
    day = day,
    steps = steps,
    activeKcal = activeKcal,
    basalKcal = basalKcal,
    vo2max = vo2max,
    avgHr = avgHr,
    maxHr = maxHr,
    walkingHr = walkingHr,
    weightKg = weightKg,
)

private fun com.noop.core.DismissedWorkout.entity() = DismissedWorkout(
    deviceId = deviceId.value,
    startTs = startTs,
    endTs = endTs,
)

private fun com.noop.core.DismissedSleep.entity() = DismissedSleep(
    deviceId = deviceId.value,
    startTs = startTs,
    endTs = endTs,
    managementVisible = managementVisible,
)

private fun com.noop.core.GravityWitness.entity() = GravityWitness(
    c = c,
    m = m,
)

private fun com.noop.core.DayOwnershipRow.entity() = DayOwnershipRow(
    day = day,
    deviceId = deviceId.value,
    locked = locked,
)

internal fun AppleDaily.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("day", day)
    steps?.let { put("steps", it) }
    activeKcal?.let { put("activeKcal", it) }
    basalKcal?.let { put("basalKcal", it) }
    vo2max?.let { put("vo2max", it) }
    avgHr?.let { put("avgHr", it) }
    maxHr?.let { put("maxHr", it) }
    walkingHr?.let { put("walkingHr", it) }
    weightKg?.let { put("weightKg", it) }
}

internal fun AppleStepHour.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("steps", steps)
}

internal fun BatterySample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    soc?.let { put("soc", it) }
    mv?.let { put("mv", it) }
    put("synced", synced)
    charging?.let { put("charging", it) }
    put("source", source)
    normalizedPct?.let { put("normalizedPct", it) }
}

internal fun CoachMessageRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", id)
    put("role", role)
    put("text", text)
    put("provider", provider)
    put("createdAt", createdAt)
    put("orderIndex", orderIndex)
}

internal fun DailyMetric.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("day", day)
    totalSleepMin?.let { put("totalSleepMin", it) }
    efficiency?.let { put("efficiency", it) }
    deepMin?.let { put("deepMin", it) }
    remMin?.let { put("remMin", it) }
    lightMin?.let { put("lightMin", it) }
    disturbances?.let { put("disturbances", it) }
    restingHr?.let { put("restingHr", it) }
    avgHrv?.let { put("avgHrv", it) }
    recovery?.let { put("recovery", it) }
    strain?.let { put("strain", it) }
    exerciseCount?.let { put("exerciseCount", it) }
    spo2Pct?.let { put("spo2Pct", it) }
    skinTempDevC?.let { put("skinTempDevC", it) }
    respRateBpm?.let { put("respRateBpm", it) }
    steps?.let { put("steps", it) }
    activeKcalEst?.let { put("activeKcalEst", it) }
    spo2Red?.let { put("spo2Red", it) }
    spo2Ir?.let { put("spo2Ir", it) }
    avgSdnn?.let { put("avgSdnn", it) }
    skinTempC?.let { put("skinTempC", it) }
    sleepHrOnly?.let { put("sleepHrOnly", it) }
}

internal fun DayOwnershipRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("day", day)
    put("deviceId", deviceId)
    put("locked", locked)
}

internal fun DeviceRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", id)
    mac?.let { put("mac", it) }
    name?.let { put("name", it) }
    firstSeen?.let { put("firstSeen", it) }
    lastSeen?.let { put("lastSeen", it) }
}

internal fun DismissedSleep.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("startTs", startTs)
    put("endTs", endTs)
    put("managementVisible", managementVisible)
}

internal fun DismissedWorkout.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("startTs", startTs)
    put("endTs", endTs)
}

internal fun EcgWaveformSampleEntity.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("sequence", sequence)
    put("record", record.let { org.json.JSONObject().put("b64", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) })
}

internal fun EventRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("kind", kind)
    put("payloadJSON", payloadJSON)
    put("synced", synced)
}

internal fun GravitySample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("x", x)
    put("y", y)
    put("z", z)
    put("synced", synced)
    dynAccel?.let { put("dynAccel", it) }
}

internal fun HrSample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("bpm", bpm)
    put("synced", synced)
}

internal fun JournalEntry.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("day", day)
    put("question", question)
    put("answeredYes", answeredYes)
    notes?.let { put("notes", it) }
    numericValue?.let { put("numericValue", it) }
}

internal fun LabMarkerRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", id)
    put("deviceId", deviceId)
    put("markerKey", markerKey)
    put("category", category)
    put("day", day)
    put("takenAt", takenAt)
    value?.let { put("value", it) }
    valueText?.let { put("valueText", it) }
    put("unit", unit)
    put("source", source)
    note?.let { put("note", it) }
    referenceText?.let { put("referenceText", it) }
}

internal fun LiveSessionRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("startTs", startTs)
    endTs?.let { put("endTs", it) }
    chargeAtStart?.let { put("chargeAtStart", it) }
    put("floorBpm", floorBpm)
    put("ceilingBpm", ceilingBpm)
    put("inBandSec", inBandSec)
    put("belowSec", belowSec)
    put("aboveSec", aboveSec)
    put("pushCount", pushCount)
    put("easeCount", easeCount)
    put("hrSource", hrSource)
}

internal fun MetricSeriesRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("day", day)
    put("key", key)
    put("value", value)
}

internal fun PairedDeviceRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", id)
    put("brand", brand)
    put("model", model)
    nickname?.let { put("nickname", it) }
    peripheralId?.let { put("peripheralId", it) }
    put("sourceKind", sourceKind)
    put("capabilities", capabilities)
    put("status", status)
    put("addedAt", addedAt)
    put("lastSeenAt", lastSeenAt)
}

internal fun PpgHrSample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("bpm", bpm)
    put("conf", conf)
    put("synced", synced)
}

internal fun PpgWaveformSampleEntity.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("samples", samples.let { org.json.JSONObject().put("b64", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) })
    burstIndex?.let { put("burstIndex", it) }
    baseCode?.let { put("baseCode", it) }
}

internal fun RespSample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("raw", raw)
    put("synced", synced)
}

internal fun RrInterval.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("rrMs", rrMs)
    put("seq", seq)
    put("synced", synced)
    ord?.let { put("ord", it) }
    srcChannel?.let { put("srcChannel", it) }
    tsSuspect?.let { put("tsSuspect", it) }
}

internal fun ScoreInputProvenanceRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("day", day)
    put("key", key)
    put("sourceId", sourceId)
}

internal fun SkinTempSample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("raw", raw)
    put("synced", synced)
    aux1Raw?.let { put("aux1Raw", it) }
    aux2Raw?.let { put("aux2Raw", it) }
}

internal fun SleepSession.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("startTs", startTs)
    put("endTs", endTs)
    efficiency?.let { put("efficiency", it) }
    restingHr?.let { put("restingHr", it) }
    avgHrv?.let { put("avgHrv", it) }
    stagesJSON?.let { put("stagesJSON", it) }
    put("userEdited", userEdited)
    startTsAdjusted?.let { put("startTsAdjusted", it) }
    motionJSON?.let { put("motionJSON", it) }
    sleepStateJSON?.let { put("sleepStateJSON", it) }
    stagingSparse?.let { put("stagingSparse", it) }
}

internal fun SleepStateSampleEntity.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("state", state)
    rawByte?.let { put("rawByte", it) }
}

internal fun Spo2Sample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("red", red)
    put("ir", ir)
    put("synced", synced)
}

internal fun StepSample.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("counter", counter)
    activityClass?.let { put("activityClass", it) }
    put("synced", synced)
}

internal fun V18AuxSampleEntity.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("ts", ts)
    put("fields", fields.let { org.json.JSONObject().put("b64", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) })
}

internal fun WorkoutRow.toCoreJson(): org.json.JSONObject = org.json.JSONObject().apply {
    put("deviceId", deviceId)
    put("startTs", startTs)
    put("endTs", endTs)
    put("sport", sport)
    put("source", source)
    durationS?.let { put("durationS", it) }
    energyKcal?.let { put("energyKcal", it) }
    avgHr?.let { put("avgHr", it) }
    maxHr?.let { put("maxHr", it) }
    strain?.let { put("strain", it) }
    distanceM?.let { put("distanceM", it) }
    zonesJSON?.let { put("zonesJSON", it) }
    notes?.let { put("notes", it) }
    routePolyline?.let { put("routePolyline", it) }
    steps?.let { put("steps", it) }
}

/** Existing CoreWrite transport fixtures exercise ingest encoding without a native store.
 * StreamMutations has already partitioned by device and aligned both clock arrays. */
private class InjectedIngest(private val writes: CoreWrite) : StorePort by StorePort {
    private fun clock(source: com.noop.core.WriteClock, corrected: Boolean) =
        if (corrected && source == com.noop.core.WriteClock.STRAP_CLOCK_RAW) WriteClock.STRAP_CLOCK_CORRECTED
        else WriteClock.valueOf(source.name)

    override suspend fun insertHr(request: InsertHrRequest): StoreResult<InsertHrReply, CoreStoreError> {
        val samples = request.rows.mapIndexed { i, row ->
            CoreWrite.Hr(row.ts, row.bpm, clock(request.clock, request.clockAdjusted?.get(i) == true),
                request.recvMs?.get(i), row.synced)
        }
        val batch = CoreWrite.IngestBatch(request.rows.first().deviceId.value, hrSamples = samples)
        return StoreResult.Ok(InsertHrReply(writes.ingestRowids(batch)))
    }

    override suspend fun insertRr(request: InsertRrRequest): StoreResult<InsertRrReply, CoreStoreError> {
        val samples = request.rows.mapIndexed { i, row ->
            CoreWrite.Rr(row.ts, row.rrMs, clock(request.clock, request.clockAdjusted?.get(i) == true),
                request.recvMs?.get(i), RrSourceChannel.fromCode(row.srcChannel), seq = row.seq, ord = row.ord,
                tsSuspect = row.tsSuspect, synced = row.synced)
        }
        val batch = CoreWrite.IngestBatch(request.rows.first().deviceId.value, rrIntervals = samples)
        return StoreResult.Ok(InsertRrReply(writes.ingestRowids(batch)))
    }

    override suspend fun insertBattery(request: InsertBatteryRequest): StoreResult<InsertBatteryReply, CoreStoreError> =
        StoreResult.Ok(InsertBatteryReply(request.rows.map { row ->
            val level = BatteryRow(row.ts, row.soc, row.mv, row.charging, row.source)
            if (writes.ingestBatch(CoreWrite.IngestBatch(row.deviceId.value, batterySamples = listOf(level)))) 1L else -1L
        }))
}
