package com.noop.data

import com.noop.core.CoreStoreError
import com.noop.core.CoreUserInputs
import com.noop.core.CoreWrite
import com.noop.core.DeviceId
import com.noop.core.EpochSeconds
import com.noop.core.FlagWhoop5RrFillRequest
import com.noop.core.FlagWhoop5RrSentinelRequest
import com.noop.core.InsertBatteryRequest
import com.noop.core.InsertEcgWaveformRequest
import com.noop.core.InsertEventsRequest
import com.noop.core.InsertGravityRequest
import com.noop.core.InsertHrRequest
import com.noop.core.InsertPpgHrRequest
import com.noop.core.InsertPpgWaveformRequest
import com.noop.core.InsertRespRequest
import com.noop.core.InsertRrRequest
import com.noop.core.InsertSkinTempRequest
import com.noop.core.InsertSleepStateRequest
import com.noop.core.InsertSpo2Request
import com.noop.core.InsertStepsRequest
import com.noop.core.InsertV18AuxRequest
import com.noop.core.LogicalDay
import com.noop.core.PromoteWhoop4HistoricalRrRequest
import com.noop.core.PromoteWhoop5RrSourceRequest
import com.noop.core.PruneBatteryByTsRequest
import com.noop.core.PruneDailyMetricByDayRequest
import com.noop.core.PruneEcgWaveformByTsRequest
import com.noop.core.PruneEcgWaveformRequest
import com.noop.core.PruneEventByTsRequest
import com.noop.core.PruneGravityByTsRequest
import com.noop.core.PruneHrAltByTsRequest
import com.noop.core.PruneHrByTsRequest
import com.noop.core.PrunePpgHrByTsRequest
import com.noop.core.PrunePpgWaveformByTsRequest
import com.noop.core.PrunePpgWaveformRequest
import com.noop.core.PruneRespByTsRequest
import com.noop.core.PruneRrByTsRequest
import com.noop.core.PruneSkinTempByTsRequest
import com.noop.core.PruneSleepSessionByTsRequest
import com.noop.core.PruneSleepStateByTsRequest
import com.noop.core.PruneSpo2ByTsRequest
import com.noop.core.PruneStepByTsRequest
import com.noop.core.PruneV18AuxByTsRequest
import com.noop.core.PruneV18AuxRequest
import com.noop.core.StorePort
import com.noop.core.UpsertLiveSessionRequest
import com.noop.core.runCatchingCancellable
import com.noop.protocol.RrSourceChannel
import com.noop.protocol.Whoop5Ecg
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Write-path store owning raw/stream ingestion, retention sweeps, and daily/journal/metric persistence. */
internal class WhoopStreamWriter(
    private val dao: WhoopDao,
    private val transactor: WhoopRepository.Transactor,
    private val access: WhoopCoreLaneAccess,
    private val stepRevisionIndex: StepDataRevisionIndex,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
) {
    private val mutations = (dao as? StoreWhoopDao)?.mutations ?: StreamMutations(injected = dao)
    private val registry = dao.registryRows()

    // Swift records per-device retention debt in the ingest transaction. Only injected DAOs
    // and explicit retention overrides need an Android counter and a separate sweep.
    private val ppgSweeps = SweepBudget()
    private val ecgSweeps = SweepBudget()
    private val auxSweeps = SweepBudget()

    private class SweepBudget {
        private val pending = mutableMapOf<String, Int>()

        suspend fun record(device: String, rows: Int, threshold: Int, sweep: suspend () -> Unit) {
            val count = (pending[device] ?: 0) + rows
            pending[device] = count
            if (count < threshold) return
            // A failed sweep keeps its budget for the next batch. Cancellation still propagates.
            runCatchingCancellable { sweep() }.onSuccess { pending.remove(device) }
        }
    }

    private val _sleepSampleRevision = MutableStateFlow(0L)
    val sleepSampleRevision: StateFlow<Long> = _sleepSampleRevision.asStateFlow()
    private val _batteryRevision = MutableStateFlow(0L)
    val batteryRevision: StateFlow<Long> = _batteryRevision.asStateFlow()
    private val readoutRevisionLock = Any()
    private var readoutRevisions = ReadoutDataRevisions()
    suspend fun upsertDevice(id: String, mac: String? = null, name: String? = null) {
        val now = System.currentTimeMillis() / 1000
        // Preserve firstSeen on update: read existing, keep its firstSeen if present.
        val existing = dao.device(id)
        dao.upsertDevice(
            DeviceRow(
                id = id,
                mac = mac,
                name = name,
                firstSeen = existing?.firstSeen ?: now,
                lastSeen = now,
            )
        )
    }

    /** #716: update the model label for the seeded device once the BLE family is known. */
    suspend fun setDeviceModel(id: String, model: String) = registry.setModel(id, model)

    /** #716: read all paired devices (thin pass-through for the BLE scan fix). */
    suspend fun pairedDevices(): List<PairedDeviceRow> = registry.pairedDevices()

    /** Raw biometric sample counts per device id in a window - see [WhoopDao.rawSampleCountsByDevice]. */
    suspend fun rawSampleCountsByDevice(from: Long, to: Long): List<Pair<String, Int>> =
        dao.rawSampleCountsByDevice(from, to).map { it.deviceId to it.total }
            // isNotEmpty, NOT isNotBlank: the Swift twin filters on `!isEmpty`, so a whitespace-only id
            // would be dropped here and kept there. Neither can occur today - the point is that the two
            // predicates stay the same one.
            .filter { it.first.isNotEmpty() && it.second > 0 }

    // MARK: - Insert decoded streams (idempotent by natural key)

    /**
     * Persist one decoded batch under [deviceId]. Returns the number of rows actually inserted
     * per stream (0 for rows that already existed). Empty sub-lists compile/run nothing.
     * Port of WhoopStore.insert(_:deviceId:v18AuxRetentionRows:v18AuxPruneEveryRows:).
     */
    suspend fun insert(
        streams: StreamBatch,
        deviceId: String,
        clock: WriteClock,
        // Injectable for the same reason the Swift twin takes them as parameters rather than reading the
        // statics: once the v18-aux sweep became amortised, a test could no longer observe it at all
        // without inserting 10 000 rows. `StreamStore.insert(_:deviceId:v18AuxRetentionRows:
        // v18AuxPruneEveryRows:)` is the shape being mirrored. Production callers pass neither and get the
        // shipped constants. (#888)
        v18AuxRetentionRows: Int = WhoopRepository.V18_AUX_RETENTION_ROWS,
        v18AuxPruneEveryRows: Int = WhoopRepository.V18_AUX_PRUNE_EVERY_ROWS,
        ppgWaveformRetentionRows: Int = WhoopRepository.PPG_WAVEFORM_RETENTION_ROWS,
        ppgWaveformPruneEveryRows: Int = WhoopRepository.PPG_WAVEFORM_PRUNE_EVERY_ROWS,
        ecgWaveformRetentionRows: Int = WhoopRepository.ECG_WAVEFORM_RETENTION_ROWS,
        ecgWaveformPruneEveryRows: Int = WhoopRepository.ECG_WAVEFORM_PRUNE_EVERY_ROWS,
    ): InsertCounts {
        if (streams.isEmpty) return InsertCounts()
        val hrRecvMs = if (clock == WriteClock.PHONE_RECEIPT || streams.hr.any { it.recvMs != null }) {
            streams.hr.map { it.recvMs }
        } else {
            null
        }
        val rrRecvMs = if (clock == WriteClock.PHONE_RECEIPT || streams.rr.any { it.recvMs != null }) {
            streams.rr.map { it.recvMs }
        } else {
            null
        }
        validateWriteClockReceiveTimes(clock, streams.hr.size, hrRecvMs)
        validateWriteClockReceiveTimes(clock, streams.rr.size, rrRecvMs)
        val result = transactor.run {
            insertWithinTransaction(
                streams = streams,
                deviceId = deviceId,
                clock = clock,
                hrRecvMs = hrRecvMs,
                rrRecvMs = rrRecvMs,
                v18AuxRetentionRows = v18AuxRetentionRows,
                v18AuxPruneEveryRows = v18AuxPruneEveryRows,
                ppgWaveformRetentionRows = ppgWaveformRetentionRows,
                ppgWaveformPruneEveryRows = ppgWaveformPruneEveryRows,
                ecgWaveformRetentionRows = ecgWaveformRetentionRows,
                ecgWaveformPruneEveryRows = ecgWaveformPruneEveryRows,
            )
        }
        val counts = result.counts
        publishReadoutRevisions(counts)
        stepRevisionIndex.record(deviceId, result.insertedStepTimestamps, counts.steps)
        return counts
    }

    /**
     * The core stored [streams] itself, and [new] of its rows were new, by the core's own names. Nothing is written here:
     * one writer for a block. The pages that show these rows hear of them, as they do after [insert] (strap-52).
     *
     * The core does not count steps. They stand in the same record as the movement and are new when that is.
     */
    fun storedByCore(streams: StreamBatch, deviceId: String, new: Map<String, Int>): InsertCounts {
        fun count(kind: String) = new[kind] ?: 0
        val counts = InsertCounts(
            hr = count("hr"), rr = count("rr"), events = count("events"), battery = count("battery"), spo2 = count("spo2"),
            skinTemp = count("skinTemp"), steps = if (count("gravity") > 0) streams.steps.size else 0,
            resp = count("resp"), gravity = count("gravity"),
        )
        publishReadoutRevisions(counts)
        stepRevisionIndex.record(deviceId, streams.steps.map { it.ts }, counts.steps)
        return counts
    }

    private fun publishReadoutRevisions(inserted: InsertCounts) {
        synchronized(readoutRevisionLock) {
            val next = advanceReadoutDataRevisions(readoutRevisions, inserted)
            readoutRevisions = next
            if (_sleepSampleRevision.value != next.sleepSamples) _sleepSampleRevision.value = next.sleepSamples
            if (_batteryRevision.value != next.battery) _batteryRevision.value = next.battery
        }
    }

    /** Bounded process-local cache witness; duplicate rows do not advance because InsertCounts is zero. */
    fun stepDataRevisionSignature(deviceId: String, onset: Long, endExclusive: Long): String =
        stepRevisionIndex.signature(deviceId, onset, endExclusive)

    /** Decoded-chunk result. The Core DAO commits each primary HR and its alternate together. */
    private data class InsertResult(
        val counts: InsertCounts,
        val insertedStepTimestamps: List<Long>,
    )

    private suspend fun insertWithinTransaction(
        streams: StreamBatch,
        deviceId: String,
        clock: WriteClock,
        hrRecvMs: List<Long?>?,
        rrRecvMs: List<Long?>?,
        v18AuxRetentionRows: Int,
        v18AuxPruneEveryRows: Int,
        ppgWaveformRetentionRows: Int,
        ppgWaveformPruneEveryRows: Int,
        ecgWaveformRetentionRows: Int,
        ecgWaveformPruneEveryRows: Int,
    ): InsertResult {
        val hrSamples = streams.hr.map { HrSample(deviceId, it.ts, it.bpm) }
        val hrIds = if (hrSamples.isEmpty()) emptyList() else mutations.insertHr(
            hrSamples, clock, hrRecvMs,
            if (streams.hr.any { it.clockAdjusted }) BooleanArray(hrSamples.size) { streams.hr[it].clockAdjusted } else null,
        )
        val rrRows = assignRrSeq(deviceId, streams.rr)
        val rrIds = if (rrRows.isEmpty()) emptyList() else mutations.insertRr(
            rrRows, clock, rrRecvMs,
            if (streams.rr.any { it.clockAdjusted }) BooleanArray(rrRows.size) { streams.rr[it].clockAdjusted } else null,
        )
        for ((index, row) in rrRows.withIndex()) {
            if (rrIds[index] == -1L && (row.srcChannel == RrSourceChannel.WHOOP5_HISTORICAL.code ||
                    row.srcChannel == RrSourceChannel.WHOOP5_STANDARD.code)) {
                // Counts stay separate; the canonical observation owns this key's order and provenance.
                mutations.promoteWhoop5RrSource(row.deviceId, row.ts, row.rrMs, row.seq, row.ord!!, row.srcChannel)
            }
            if (rrIds[index] == -1L && row.srcChannel == RrSourceChannel.WHOOP4_HISTORICAL.code) {
                mutations.promoteWhoop4HistoricalRr(row.deviceId, row.ts, row.rrMs, row.seq, row.ord!!)
            }
        }
        // #2371: mark the strap's 500 ms fill beats in this batch's window. The batch's heart rate was written
        // above, so the same-second rate the rule reads is already in the table. Only a batch that carries a
        // 500 ms WHOOP 5 beat pays for the statement. iOS runs the same statement from `WhoopStore.insert`.
        val fillTs = rrRows.filter {
            it.rrMs == 500 && (it.srcChannel == RrSourceChannel.WHOOP5_HISTORICAL.code ||
                it.srcChannel == RrSourceChannel.WHOOP5_STANDARD.code)
        }.map { it.ts }
        val fillFrom = fillTs.minOrNull()
        val fillTo = fillTs.maxOrNull()
        if (fillFrom != null && fillTo != null) mutations.flagWhoop5RrFill(deviceId, fillFrom, fillTo)
        // FIX-1: the 333 / 2,400 ms saturation sentinels, under the same rule and the same gate.
        val sentinelTs = rrRows.filter {
            (it.rrMs == 333 || it.rrMs == 2400) && (it.srcChannel == RrSourceChannel.WHOOP5_HISTORICAL.code ||
                it.srcChannel == RrSourceChannel.WHOOP5_STANDARD.code)
        }.map { it.ts }
        val sentinelFrom = sentinelTs.minOrNull()
        val sentinelTo = sentinelTs.maxOrNull()
        if (sentinelFrom != null && sentinelTo != null) mutations.flagWhoop5RrSentinel(deviceId, sentinelFrom, sentinelTo)
        val evIds = if (streams.events.isEmpty()) emptyList() else
            mutations.insertEvents(streams.events.map { EventRow(deviceId, it.ts, it.kind, it.payloadJSON) })
        val batIds = if (streams.battery.isEmpty()) emptyList() else
            mutations.insertBattery(
                streams.battery.map {
                    val soc = it.soc?.takeIf { pct -> pct.isFinite() }
                    BatterySample(
                        deviceId = deviceId,
                        ts = it.ts,
                        soc = soc,
                        mv = it.mv,
                        charging = it.charging,
                        source = it.source ?: BatteryProvenance.UNKNOWN,
                        normalizedPct = BatteryProvenance.normalizedPct(soc),
                    )
                },
            )
        val spo2Ids = if (streams.spo2.isEmpty()) emptyList() else
            mutations.insertSpo2(streams.spo2.map { Spo2Sample(deviceId, it.ts, it.red, it.ir) })
        val skinIds = if (streams.skinTemp.isEmpty()) emptyList() else
            mutations.insertSkinTemp(
                streams.skinTemp.map {
                    SkinTempSample(deviceId, it.ts, it.raw, aux1Raw = it.aux1Raw, aux2Raw = it.aux2Raw)
                },
            )
        // activityClass (#316, v13 column) is the @63 activity-class enum (0=still/1=walk/2=run) the decoder
        // already carries on each StepRow; it was dropped here before v13 (the insert listed only ts/counter).
        // it.activityClass is null when the @63 byte was 0xFF/invalid/absent → stored as SQL NULL.
        val stepIds = if (streams.steps.isEmpty()) emptyList() else
            mutations.insertSteps(streams.steps.map { StepSample(deviceId, it.ts, it.counter, it.activityClass) })
        // Band sleep_state (#175). Persist-only, same as steps — the strap's OWN @81 high-nibble state
        // (0 wake/1 still/2 asleep/3 up), decoded and streamed but dropped at storage until now. Idempotent
        // by (deviceId, ts); not counted into InsertCounts (no consumer reads a count). The raw 0-3 code is
        // stored verbatim — a strap that never reports it inserts nothing.
        if (streams.sleepState.isNotEmpty()) {
            mutations.insertSleepState(
                streams.sleepState.map { SleepStateSampleEntity(deviceId, it.ts, it.state, it.rawByte) },
            )
        }
        val respIds = if (streams.resp.isEmpty()) emptyList() else
            mutations.insertResp(streams.resp.map { RespSample(deviceId, it.ts, it.raw) })
        val gravIds = if (streams.gravity.isEmpty()) emptyList() else
            mutations.insertGravity(
                streams.gravity.map {
                    GravitySample(deviceId, it.ts, it.x, it.y, it.z, dynAccel = it.dynAccel)
                },
            )
        // v26 PPG-derived HR (#156). Idempotent by (deviceId, ts); counted into InsertCounts.hr so the
        // backfill "persisted N" summary reflects HR recovered from the optical waveform too.
        val ppgHrIds = if (streams.ppgHr.isEmpty()) emptyList() else
            mutations.insertPpgHr(streams.ppgHr.map { PpgHrSample(deviceId, it.ts, it.bpm, it.conf) })
        // RAW v26 optical PPG waveform (#156 follow-up) — the samples ppgHr above is derived FROM.
        // Persist-only, same as steps/sleepState: not added to the InsertCounts return. Idempotent by
        // (deviceId, ts), IGNORE-on-conflict keeps the FIRST-seen waveform for a second (mirrors every
        // other per-second stream). Packed into one compact i16 BLOB per row (see packPpgSamples).
        if (streams.ppgWaveform.isNotEmpty()) {
            mutations.insertPpgWaveform(
                streams.ppgWaveform.map {
                    PpgWaveformSampleEntity(deviceId, it.ts, StreamPersistence.packPpgSamples(it.samples),
                        it.burstIndex, it.baseCode)
                },
            )
            if (dao !is StoreWhoopDao ||
                ppgWaveformRetentionRows != WhoopRepository.PPG_WAVEFORM_RETENTION_ROWS ||
                ppgWaveformPruneEveryRows != WhoopRepository.PPG_WAVEFORM_PRUNE_EVERY_ROWS
            ) {
                ppgSweeps.record(deviceId, streams.ppgWaveform.size, ppgWaveformPruneEveryRows) {
                    mutations.prunePpgWaveform(deviceId, ppgWaveformRetentionRows)
                }
            }
        }

        // Flash-banked MG ECG records (#2847), one row per strap-second of a reading, holding the
        // record's inner bytes verbatim. Persist-only, same as steps/sleepState/ppgWaveform: not added to
        // InsertCounts. Idempotent by (deviceId, ts), IGNORE-on-conflict keeps the FIRST-seen record for
        // a second, as every other per-second stream does.
        //
        // The length is ASSERTED rather than trusted. `Whoop5Ecg.parseR16` refuses a record of any other
        // length, so a short blob would read back as undecodable for the rest of that row's life, and
        // keeping the table's one structural invariant true is worth more than a partial row. Mirrors the
        // Swift insert's own guard.
        val ecgRows = streams.ecgWaveform.filter { it.record.size == Whoop5Ecg.R16_INNER_LENGTH }
        if (ecgRows.isNotEmpty()) {
            mutations.insertEcgWaveform(
                ecgRows.map { EcgWaveformSampleEntity(deviceId, it.ts, it.sequence, it.record) },
            )
            if (dao !is StoreWhoopDao ||
                ecgWaveformRetentionRows != WhoopRepository.ECG_WAVEFORM_RETENTION_ROWS ||
                ecgWaveformPruneEveryRows != WhoopRepository.ECG_WAVEFORM_PRUNE_EVERY_ROWS
            ) {
                ecgSweeps.record(deviceId, ecgRows.size, ecgWaveformPruneEveryRows) {
                    mutations.pruneEcgWaveform(deviceId, ecgWaveformRetentionRows)
                }
            }
        }

        // Every remaining v18 slot (v31), one compact blob per strap-second. Persist-only, same as
        // steps/sleepState/ppgWaveform: not added to InsertCounts. A sample whose slots are all absent
        // packs to an empty blob and is SKIPPED rather than banking a meaningless row — which is also
        // what keeps a WHOOP 4.0 offload from writing here at all.
        if (streams.v18Aux.isNotEmpty()) {
            val rows = streams.v18Aux.mapNotNull {
                val blob = V18AuxCodec.pack(it)
                if (blob.isEmpty()) null else V18AuxSampleEntity(deviceId, it.ts, blob)
            }
            if (rows.isNotEmpty()) {
                mutations.insertV18Aux(rows)
                if (dao !is StoreWhoopDao ||
                    v18AuxRetentionRows != WhoopRepository.V18_AUX_RETENTION_ROWS ||
                    v18AuxPruneEveryRows != WhoopRepository.V18_AUX_PRUNE_EVERY_ROWS
                ) {
                    auxSweeps.record(deviceId, rows.size, v18AuxPruneEveryRows) {
                        mutations.pruneV18Aux(deviceId, v18AuxRetentionRows)
                    }
                }
            }
        }

        // OnConflictStrategy.IGNORE returns -1 for skipped (already-present) rows; count the inserts.
        val counts = InsertCounts(
            hr = hrIds.countInserted() + ppgHrIds.countInserted(),
            rr = rrIds.countInserted(),
            events = evIds.countInserted(),
            battery = batIds.countInserted(),
            spo2 = spo2Ids.countInserted(),
            skinTemp = skinIds.countInserted(),
            steps = stepIds.countInserted(),
            resp = respIds.countInserted(),
            gravity = gravIds.countInserted(),
        )
        return InsertResult(
            counts,
            newlyInsertedStepTimestamps(streams.steps.map { it.ts }, stepIds),
        )
    }

    suspend fun upsertDailyMetrics(days: List<DailyMetric>) {
        dao.upsertDailyMetrics(days)
        access.mirror("dailyMetric", days.map { listOf(it.deviceId, it.day) })
    }

    /** Delete the computed source's cached daily rows whose day-key is in [from, to] (inclusive,
     *  yyyy-MM-dd). The #277 local-day re-bucketing migration clears the computed UTC-keyed rows over
     *  the recompute window before re-upserting LOCAL-keyed rows. Imported rows are never touched. */
    suspend fun deleteComputedDailyInRange(deviceId: String, from: String, to: String) =
        dao.deleteDailyMetricsInRange(deviceId, from, to)

    suspend fun replaceComputedScoreWindow(
        deviceId: String,
        from: String,
        to: String,
        dailyMetrics: List<DailyMetric>,
        metricPoints: List<MetricSeriesRow>,
        provenance: List<ScoreInputProvenanceRow>,
        replaceMetricKeys: List<String> = emptyList(),
        replaceMetricSourceIds: List<String> = listOf(deviceId),
    ) = dao.replaceComputedScoreWindow(
        deviceId, from, to, dailyMetrics, metricPoints, provenance,
        replaceMetricKeys, replaceMetricSourceIds,
    )

    suspend fun upsertMetricSeriesWithProvenance(
        rows: List<MetricSeriesRow>,
        provenance: List<ScoreInputProvenanceRow>,
    ) {
        dao.upsertMetricSeriesWithProvenance(rows, provenance)
        access.mirror("metricSeries", rows.map { listOf(it.deviceId, it.day, it.key) })
    }

    /**
     * #547 one-time heal: purge rows polluted by a bad-strap-clock timestamp. pikapik's WHOOP 4.0 emitted
     * records whose `unix` decoded to garbage (far-past / a 2027 spike / a future date) which entered the
     * DB verbatim before the ingest gate existed. This (a) deletes raw stream rows (HR/PPG-HR/RR/skinTemp/
     * step/resp/gravity/spo2/event/battery) whose `ts` is implausible, and (b) deletes COMPUTED daily-metric
     * + sleep-session rows whose day/ts is future or implausibly old , across EVERY device id, since the bad
     * raw rows sit under the strap id and the bad computed rows under the "-noop" id. The caller then runs a
     * normal analyzeRecent rescore so the real days recompute cleanly (the repeated 721-minute block is gone
     * once its garbage rows are purged). Idempotent: a re-run matches nothing.
     *
     * Returns the TOTAL number of rows deleted (for the heal log). Bounds default to the ingest-gate
     * constants; [nowSec] / [today] / [minDay] are injectable so a test pins the boundary deterministically.
     */
    suspend fun healImplausibleTimestamps(
        nowSec: Long = System.currentTimeMillis() / 1000L,
        today: String = java.time.LocalDate.now().toString(),
        minTs: Long = com.noop.protocol.MIN_PLAUSIBLE_UNIX,
        futureMargin: Long = com.noop.protocol.FUTURE_MARGIN,
    ): Int {
        val maxTs = nowSec + futureMargin
        // The far-past floor day (local day of MIN_PLAUSIBLE_UNIX). A computed (`-noop`) row before this
        // can't legitimately predate NOOP, so it is bad-clock garbage and is purged; the prune queries
        // apply this floor ONLY to `-noop` rows so a WHOOP CSV import (bare "my-whoop", REAL dates going
        // back years) is never touched (v8.2.1). A day after `today` is future-dated and always purged.
        val minDay = java.time.Instant.ofEpochSecond(minTs)
            .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
        var deleted = 0
        // (a) raw streams (all keyed by ts)
        deleted += mutations.pruneHrByTs(minTs, maxTs)
        deleted += mutations.pruneHrAltByTs(minTs, maxTs)
        deleted += mutations.prunePpgHrByTs(minTs, maxTs)
        deleted += mutations.pruneRrByTs(minTs, maxTs)
        deleted += mutations.pruneSkinTempByTs(minTs, maxTs)
        deleted += mutations.pruneStepByTs(minTs, maxTs)
        deleted += mutations.pruneRespByTs(minTs, maxTs)
        deleted += mutations.pruneGravityByTs(minTs, maxTs)
        deleted += mutations.pruneSpo2ByTs(minTs, maxTs)
        // The instrumentation streams, missing from this list since they landed (see the DAO note).
        deleted += mutations.pruneSleepStateByTs(minTs, maxTs)
        deleted += mutations.prunePpgWaveformByTs(minTs, maxTs)
        deleted += mutations.pruneEcgWaveformByTs(minTs, maxTs)
        deleted += mutations.pruneV18AuxByTs(minTs, maxTs)
        deleted += mutations.pruneEventByTs(minTs, maxTs)
        deleted += mutations.pruneBatteryByTs(minTs, maxTs)
        // (b) computed daily metrics (by day key) + sleep sessions (by startTs). The prune queries apply
        // the far-past floor ONLY to `-noop` computed rows, so a multi-year import (bare "my-whoop")
        // survives; future rows are always purged (v8.2.1).
        deleted += mutations.pruneDailyMetricByDay(today, minDay)
        deleted += mutations.pruneSleepSessionByTs(minTs, maxTs)
        return deleted
    }

    suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>) {
        val core = access.coreInputs
        if (core == null) { dao.upsertMetricSeries(rows); return }
        val (water, other) = rows.partition { CoreUserInputs.isWater(it.deviceId, it.key) }
        if (water.isNotEmpty()) { access.ensureSharedJournalHydration(); core.writeWater(water) }
        if (other.isNotEmpty()) {
            dao.upsertMetricSeries(other)
            access.mirror("metricSeries", other.map { listOf(it.deviceId, it.day, it.key) })
        }
    }
    suspend fun deleteMetricSeriesPoint(deviceId: String, day: String, key: String) {
        val core = access.coreInputs
        if (core != null && CoreUserInputs.isWater(deviceId, key)) {
            access.ensureSharedJournalHydration(); core.deleteWater(key, day)
        } else {
            dao.deleteMetricSeriesPoint(deviceId, day, key)
            access.mirror("metricSeries", listOf(listOf(deviceId, day, key)))
        }
    }
    suspend fun deleteMetricSeries(deviceId: String, key: String) {
        val core = access.coreInputs
        if (core != null && CoreUserInputs.isWater(deviceId, key)) {
            access.ensureSharedJournalHydration(); core.deleteWater(key)
        } else {
            dao.deleteMetricSeries(deviceId, key)
        }
    }
    /** Every answer is written by the core, which joins it to what the day has ([CoreUserInputs.writeJournal]). */
    private suspend fun journal(): CoreUserInputs {
        val core = checkNotNull(access.coreInputs) { "The journal is written by the shared core only." }
        access.ensureSharedJournalHydration()
        return core
    }

    suspend fun upsertJournal(rows: List<JournalEntry>): List<JournalEntry> = journal().writeJournal(rows)
    suspend fun upsertAppleDaily(rows: List<AppleDaily>) {
        dao.upsertAppleDaily(rows)
        access.mirror("appleDaily", rows.map { listOf(it.deviceId, it.day) })
    }

    // MARK: - Live Sessions (silent guardian, v22). The runner banks the row at start (endTs null) and
    // again at end (totals); the summary reads the recent rows for its guarded-count / streak line.
    suspend fun upsertLiveSession(row: LiveSessionRow) {
        mutations.upsertLiveSession(
            deviceId = row.deviceId, startTs = row.startTs, endTs = row.endTs,
            chargeAtStart = row.chargeAtStart, floorBpm = row.floorBpm, ceilingBpm = row.ceilingBpm,
            inBandSec = row.inBandSec, belowSec = row.belowSec, aboveSec = row.aboveSec,
            pushCount = row.pushCount, easeCount = row.easeCount, hrSource = row.hrSource,
        )
        access.mirror("liveSession", listOf(listOf(row.deviceId, row.startTs)))
    }

    /** #1410: append one app-level event (e.g. APP_VERSION_CHANGED) onto the event table. */
    suspend fun recordEvent(deviceId: String, ts: Long, kind: String, payloadJSON: String) {
        mutations.insertEvents(listOf(EventRow(deviceId, ts, kind, payloadJSON)))
    }
    /** Delete one native journal answer by natural key (only ever called with the "noop-journal"
     *  source id , imported rows are never touched). */
    suspend fun deleteJournalEntry(deviceId: String, day: String, question: String) =
        journal().deleteJournal(deviceId, day, question)

    /** Atomically replace a device's imported journal within a day range (#136) — the WHOOP importer
     *  clears the span it re-writes and upserts in ONE transaction, so the wake-day re-keying leaves no
     *  pre-fix onset-keyed duplicates and a crash mid-import can't drop the range's journal. */
    suspend fun replaceJournalRange(deviceId: String, from: String, to: String, rows: List<JournalEntry>) =
        journal().replaceJournal(deviceId, from, to, rows)

    internal suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String> =
        days.chunked(400).flatMap { dao.dailyMetricDays(deviceId, it) }

    internal suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean =
        dao.commitHealthConnectWakeDay(metric, sessions)

    /**
     * One-time #34 refile: move legacy Health Connect data out of the shared "apple-health" bucket into
     * its own "health-connect" source, so it stops being shown as Apple Health. HC workouts are tagged
     * `source = "health-connect"` so they move unconditionally; the daily aggregates only move when there
     * is no Apple Health EXPORT (no apple-health metricSeries), since only the export writes metricSeries.
     * Idempotent + safe (runs before this import writes any HC data, so no PK conflict).
     */
    suspend fun refileLegacyHealthConnect() {
        dao.reassignWorkoutsBySource(from = "apple-health", to = "health-connect", source = "health-connect")
        if (dao.metricSeriesCount("apple-health") == 0) {
            dao.reassignAppleDaily(from = "apple-health", to = "health-connect")
            upsertDevice("health-connect", name = "Health Connect")
        }
    }

    // MARK: - Merged reads (imported source wins per day; computed "-noop" gap-fills)
    //
    // Mirrors macOS Repository.mergeDaily / mergeSleep: the IntelligenceEngine persists
    // on-device scores under "<deviceId>-noop"; the dashboard should see BOTH sources so
    // a strap-only user still gets a populated dashboard, while a real WHOOP import always
    // wins on the days it covers. The screens point their "my-whoop" reads at these merged
    // variants (the least invasive correct approach , no DAO/schema change, and the per-day
    // precedence lives in one place).

    /** Persist HR samples directly (e.g. a live-tracked workout's 1 Hz series). Dedup-safe:
     *  `insertHr` IGNOREs on the (deviceId, ts) primary key, so re-inserts / a later offload sync
     *  covering the same seconds are no-ops. (#528) */
    suspend fun insertHr(
        rows: List<HrSample>,
        clock: WriteClock,
        recvMs: List<Long?>? = null,
    ): List<Long> {
        if (rows.isEmpty()) return emptyList()
        validateWriteClockReceiveTimes(clock, rows.size, recvMs)
        val ids = mutations.insertHr(rows, clock, recvMs)
        publishReadoutRevisions(InsertCounts(hr = ids.countInserted()))
        return ids
    }

}

/** Adapts the application's persistence rows at a single seam shared with the remaining WhoopDao callers.
 * Only an explicitly injected DAO receives fixture writes. Production never retries through another writer. */
internal class StreamMutations(
    private val port: StorePort = StorePort,
    private val injected: WhoopDao? = null,
) {
    /** Keep device runs contiguous and slice all clock metadata with exactly the same bounds as the rows. */
    private suspend inline fun <T> orderedBatches(
        rows: List<T>, limit: Int, device: (T) -> String, write: (Int, Int) -> List<Long>,
    ): List<Long> {
        val ids = ArrayList<Long>(rows.size)
        var start = 0
        while (start < rows.size) {
            val id = device(rows[start])
            val bound = minOf(rows.size, start + limit)
            var end = start + 1
            while (end < bound && device(rows[end]) == id) end++
            ids.addAll(write(start, end))
            start = end
        }
        return ids
    }

    suspend fun insertHr(
        rows: List<HrSample>,
        clock: WriteClock,
        recvMs: List<Long?>?,
        clockAdjusted: BooleanArray? = null,
    ): List<Long> {
        if (injected != null) return injected.insertHr(rows, clock, recvMs, clockAdjusted)
        validateWriteClockReceiveTimes(clock, rows.size, recvMs)
        require(clockAdjusted == null || clockAdjusted.size == rows.size)
        return orderedBatches(rows, 250, HrSample::deviceId) { start, end ->
            port.insertHr(InsertHrRequest(
                rows = rows.subList(start, end).map { it.transfer() },
                clock = com.noop.core.WriteClock.valueOf(clock.name),
                recvMs = recvMs?.subList(start, end),
                clockAdjusted = clockAdjusted?.copyOfRange(start, end),
            )).requireWrite().value
        }
    }

    suspend fun insertRr(
        rows: List<RrInterval>,
        clock: WriteClock,
        recvMs: List<Long?>?,
        clockAdjusted: BooleanArray? = null,
    ): List<Long> {
        if (injected != null) return injected.insertRr(rows, clock, recvMs, clockAdjusted)
        validateWriteClockReceiveTimes(clock, rows.size, recvMs)
        require(clockAdjusted == null || clockAdjusted.size == rows.size)
        return orderedBatches(rows, 500, RrInterval::deviceId) { start, end ->
            port.insertRr(InsertRrRequest(
                rows = rows.subList(start, end).map { it.transfer() },
                clock = com.noop.core.WriteClock.valueOf(clock.name),
                recvMs = recvMs?.subList(start, end),
                clockAdjusted = clockAdjusted?.copyOfRange(start, end),
            )).requireWrite().value
        }
    }

    suspend fun insertEvents(rows: List<EventRow>): List<Long> {
        if (injected != null) return injected.insertEvents(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertEvents(InsertEventsRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertBattery(rows: List<BatterySample>): List<Long> {
        if (injected != null) return injected.insertBattery(rows)
        return orderedBatches(rows, 500, BatterySample::deviceId) { start, end ->
            port.insertBattery(InsertBatteryRequest(
                rows = rows.subList(start, end).map { it.transfer() },
            )).requireWrite().value
        }
    }

    suspend fun insertSpo2(rows: List<Spo2Sample>): List<Long> {
        if (injected != null) return injected.insertSpo2(rows)
        return orderedBatches(rows, 500, Spo2Sample::deviceId) { start, end ->
            port.insertSpo2(InsertSpo2Request(
                rows = rows.subList(start, end).map { it.transfer() },
            )).requireWrite().value
        }
    }

    suspend fun insertSkinTemp(rows: List<SkinTempSample>): List<Long> {
        if (injected != null) return injected.insertSkinTemp(rows)
        return orderedBatches(rows, 500, SkinTempSample::deviceId) { start, end ->
            port.insertSkinTemp(InsertSkinTempRequest(
                rows = rows.subList(start, end).map { it.transfer() },
            )).requireWrite().value
        }
    }

    suspend fun insertSteps(rows: List<StepSample>): List<Long> {
        if (injected != null) return injected.insertSteps(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertSteps(InsertStepsRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertSleepState(rows: List<SleepStateSampleEntity>): List<Long> {
        if (injected != null) return injected.insertSleepState(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertSleepState(InsertSleepStateRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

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
    ) {
        if (injected != null) return injected.upsertLiveSession(deviceId, startTs, endTs, chargeAtStart, floorBpm, ceilingBpm, inBandSec, belowSec, aboveSec, pushCount, easeCount, hrSource)
        port.upsertLiveSession(UpsertLiveSessionRequest(
            deviceId = DeviceId(deviceId),
            startTs = EpochSeconds(startTs),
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
        )).requireWrite()
    }

    suspend fun insertResp(rows: List<RespSample>): List<Long> {
        if (injected != null) return injected.insertResp(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertResp(InsertRespRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertGravity(rows: List<GravitySample>): List<Long> {
        if (injected != null) return injected.insertGravity(rows)
        return orderedBatches(rows, 500, GravitySample::deviceId) { start, end ->
            port.insertGravity(InsertGravityRequest(
                rows = rows.subList(start, end).map { it.transfer() },
            )).requireWrite().value
        }
    }

    suspend fun insertPpgHr(rows: List<PpgHrSample>): List<Long> {
        if (injected != null) return injected.insertPpgHr(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertPpgHr(InsertPpgHrRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertPpgWaveform(rows: List<PpgWaveformSampleEntity>): List<Long> {
        if (injected != null) return injected.insertPpgWaveform(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertPpgWaveform(InsertPpgWaveformRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertEcgWaveform(rows: List<EcgWaveformSampleEntity>): List<Long> {
        if (injected != null) return injected.insertEcgWaveform(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertEcgWaveform(InsertEcgWaveformRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun insertV18Aux(rows: List<V18AuxSampleEntity>): List<Long> {
        if (injected != null) return injected.insertV18Aux(rows)
        if (rows.isEmpty()) return emptyList()
        return port.insertV18Aux(InsertV18AuxRequest(rows = rows.map { it.transfer() })).requireWrite().value
    }

    suspend fun prunePpgWaveform(deviceId: String, keep: Int) {
        if (injected != null) return injected.prunePpgWaveform(deviceId, keep)
        port.prunePpgWaveform(PrunePpgWaveformRequest(
            deviceId = DeviceId(deviceId), keep = keep,
        )).requireWrite()
    }

    suspend fun pruneEcgWaveform(deviceId: String, keep: Int) {
        if (injected != null) return injected.pruneEcgWaveform(deviceId, keep)
        port.pruneEcgWaveform(PruneEcgWaveformRequest(
            deviceId = DeviceId(deviceId), keep = keep,
        )).requireWrite()
    }

    suspend fun pruneV18Aux(deviceId: String, keep: Int) {
        if (injected != null) return injected.pruneV18Aux(deviceId, keep)
        port.pruneV18Aux(PruneV18AuxRequest(
            deviceId = DeviceId(deviceId), keep = keep,
        )).requireWrite()
    }

    suspend fun promoteWhoop5RrSource(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int, source: Int) {
        if (injected != null) return injected.promoteWhoop5RrSource(deviceId, ts, rrMs, seq, ord, source)
        port.promoteWhoop5RrSource(PromoteWhoop5RrSourceRequest(
            deviceId = DeviceId(deviceId),
            ts = EpochSeconds(ts),
            rrMs = rrMs,
            seq = seq,
            ord = ord,
            source = source,
        )).requireWrite()
    }

    suspend fun promoteWhoop4HistoricalRr(deviceId: String, ts: Long, rrMs: Int, seq: Int, ord: Int) {
        if (injected != null) return injected.promoteWhoop4HistoricalRr(deviceId, ts, rrMs, seq, ord)
        port.promoteWhoop4HistoricalRr(PromoteWhoop4HistoricalRrRequest(
            deviceId = DeviceId(deviceId), ts = EpochSeconds(ts), rrMs = rrMs, seq = seq, ord = ord,
        )).requireWrite()
    }

    suspend fun flagWhoop5RrFill(deviceId: String, fromTs: Long, toTs: Long) {
        if (injected != null) return injected.flagWhoop5RrFill(deviceId, fromTs, toTs)
        port.flagWhoop5RrFill(FlagWhoop5RrFillRequest(
            deviceId = DeviceId(deviceId), fromTs = fromTs, toTs = toTs,
        )).requireWrite()
    }

    suspend fun flagWhoop5RrSentinel(deviceId: String, fromTs: Long, toTs: Long) {
        if (injected != null) return injected.flagWhoop5RrSentinel(deviceId, fromTs, toTs)
        port.flagWhoop5RrSentinel(FlagWhoop5RrSentinelRequest(
            deviceId = DeviceId(deviceId), fromTs = fromTs, toTs = toTs,
        )).requireWrite()
    }

    suspend fun pruneHrByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneHrByTs(minTs, maxTs)
        return port.pruneHrByTs(PruneHrByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneHrAltByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneHrAltByTs(minTs, maxTs)
        return port.pruneHrAltByTs(PruneHrAltByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun prunePpgHrByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.prunePpgHrByTs(minTs, maxTs)
        return port.prunePpgHrByTs(PrunePpgHrByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneRrByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneRrByTs(minTs, maxTs)
        return port.pruneRrByTs(PruneRrByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneSkinTempByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneSkinTempByTs(minTs, maxTs)
        return port.pruneSkinTempByTs(PruneSkinTempByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneStepByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneStepByTs(minTs, maxTs)
        return port.pruneStepByTs(PruneStepByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneRespByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneRespByTs(minTs, maxTs)
        return port.pruneRespByTs(PruneRespByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneGravityByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneGravityByTs(minTs, maxTs)
        return port.pruneGravityByTs(PruneGravityByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneSpo2ByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneSpo2ByTs(minTs, maxTs)
        return port.pruneSpo2ByTs(PruneSpo2ByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneSleepStateByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneSleepStateByTs(minTs, maxTs)
        return port.pruneSleepStateByTs(PruneSleepStateByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun prunePpgWaveformByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.prunePpgWaveformByTs(minTs, maxTs)
        return port.prunePpgWaveformByTs(PrunePpgWaveformByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneEcgWaveformByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneEcgWaveformByTs(minTs, maxTs)
        return port.pruneEcgWaveformByTs(PruneEcgWaveformByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneV18AuxByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneV18AuxByTs(minTs, maxTs)
        return port.pruneV18AuxByTs(PruneV18AuxByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneEventByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneEventByTs(minTs, maxTs)
        return port.pruneEventByTs(PruneEventByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneBatteryByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneBatteryByTs(minTs, maxTs)
        return port.pruneBatteryByTs(PruneBatteryByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }

    suspend fun pruneDailyMetricByDay(today: String, minDay: String): Int {
        if (injected != null) return injected.pruneDailyMetricByDay(today, minDay)
        return port.pruneDailyMetricByDay(PruneDailyMetricByDayRequest(
            today = LogicalDay(java.time.LocalDate.parse(today)),
            minDay = LogicalDay(java.time.LocalDate.parse(minDay)),
        )).requireWrite().value
    }

    suspend fun pruneSleepSessionByTs(minTs: Long, maxTs: Long): Int {
        if (injected != null) return injected.pruneSleepSessionByTs(minTs, maxTs)
        return port.pruneSleepSessionByTs(PruneSleepSessionByTsRequest(
            minTs = EpochSeconds(minTs), maxTs = EpochSeconds(maxTs),
        )).requireWrite().value
    }
}

private fun <T> com.noop.core.Result<T, CoreStoreError>.requireWrite(): T = fold(
    onOk = { it },
    onErr = { reason ->
        throw CoreWrite.WriteException(when (reason) {
            CoreStoreError.Unavailable -> "noStore"
            CoreStoreError.Invalid -> "invalidRequest"
            CoreStoreError.Refused -> "refused"
            CoreStoreError.Stale -> "stale"
            CoreStoreError.Decode -> "invalidResponse"
            CoreStoreError.Storage -> "writeFailed"
            CoreStoreError.UnknownCommit -> "unknownCommit"
        })
    },
)

private fun HrSample.transfer() = com.noop.core.HrSample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    bpm = bpm,
    synced = synced,
    recvMs = recvMs,
)

private fun RrInterval.transfer() = com.noop.core.RrInterval(
    deviceId = DeviceId(deviceId),
    ts = ts,
    rrMs = rrMs,
    seq = seq,
    synced = synced,
    ord = ord,
    srcChannel = srcChannel,
    tsSuspect = tsSuspect,
)

private fun EventRow.transfer() = com.noop.core.EventRow(
    deviceId = DeviceId(deviceId),
    ts = ts,
    kind = kind,
    payloadJSON = payloadJSON,
    synced = synced,
)

private fun BatterySample.transfer() = com.noop.core.BatterySample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    soc = soc,
    mv = mv,
    synced = synced,
    charging = charging,
    source = source,
    normalizedPct = normalizedPct,
)

private fun Spo2Sample.transfer() = com.noop.core.Spo2Sample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    red = red,
    ir = ir,
    synced = synced,
)

private fun SkinTempSample.transfer() = com.noop.core.SkinTempSample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    raw = raw,
    synced = synced,
    aux1Raw = aux1Raw,
    aux2Raw = aux2Raw,
)

private fun StepSample.transfer() = com.noop.core.StepSample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    counter = counter,
    activityClass = activityClass,
    synced = synced,
)

private fun SleepStateSampleEntity.transfer() = com.noop.core.SleepStateSampleEntity(
    deviceId = DeviceId(deviceId),
    ts = ts,
    state = state,
    rawByte = rawByte,
)

private fun RespSample.transfer() = com.noop.core.RespSample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    raw = raw,
    synced = synced,
)

private fun GravitySample.transfer() = com.noop.core.GravitySample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    x = x,
    y = y,
    z = z,
    synced = synced,
    dynAccel = dynAccel,
)

private fun PpgHrSample.transfer() = com.noop.core.PpgHrSample(
    deviceId = DeviceId(deviceId),
    ts = ts,
    bpm = bpm,
    conf = conf,
    synced = synced,
)

private fun PpgWaveformSampleEntity.transfer() = com.noop.core.PpgWaveformSampleEntity(
    deviceId = DeviceId(deviceId),
    ts = ts,
    samples = samples,
    burstIndex = burstIndex,
    baseCode = baseCode,
)

private fun EcgWaveformSampleEntity.transfer() = com.noop.core.EcgWaveformSampleEntity(
    deviceId = DeviceId(deviceId),
    ts = ts,
    sequence = sequence,
    record = record,
)

private fun V18AuxSampleEntity.transfer() = com.noop.core.V18AuxSampleEntity(
    deviceId = DeviceId(deviceId),
    ts = ts,
    fields = fields,
)
