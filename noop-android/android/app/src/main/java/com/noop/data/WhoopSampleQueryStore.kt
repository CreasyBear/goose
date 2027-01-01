package com.noop.data

import com.noop.core.CoreUserInputs
import com.noop.core.DeviceId
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Read-path store owning fingerprints, sensor/metric/daily queries, resolved series, and pure merge helpers. */
internal class WhoopSampleQueryStore(
    private val dao: WhoopDao,
    private val transactor: WhoopRepository.Transactor,
    private val access: WhoopCoreLaneAccess,
    private val stepRevisionIndex: StepDataRevisionIndex,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val revisionProvider: () -> Long,
    private val clockSecondsProvider: () -> Long,
    private val mergedRangeCache: com.noop.core.CoreReadCache,
) {
    private val registry = dao.registryRows()

    private suspend fun rawSources(active: String): List<DeviceId> {
        val registered = registry.pairedDevices().filter { it.brand.equals("WHOOP", ignoreCase = true) }
        return StoreReader(active, registered.map { it.id }).sourceIDs(ReadScope.Raw)
    }

    /** #836 — cheap whole-history raw-HR change fingerprint `"count:maxTs"`. The idle 15-min rescore (the
     *  AppViewModel backstop) skips when this is unchanged since the last completed run. Any HR insert/delete
     *  moves it (count or maxTs), so a real change always rescores; mirrors Swift WhoopStore.hrFingerprint. */
    suspend fun hrFingerprint(): String = "${dao.countHr()}:${dao.maxHrTs()}"

    /** Complete cross-device scoring-input change detector. Unlike [hrFingerprint], this also moves when
     * a trailing sleep-critical stream (especially gravity) lands after HR in the same history sync. */
    suspend fun analysisFingerprint(): String = dao.analysisFingerprint()

    /** #1005 — per-day (device + window) HR fingerprint as (count, newestTs) for analyzeRecent's per-day
     *  reuse cache. Cheap COUNT/MAX aggregate, never a row fetch; mirrors Swift
     *  WhoopStore.hrFingerprint(deviceId:from:to:). */
    suspend fun hrFingerprintWindow(deviceId: String, from: Long, to: Long): Pair<Int, Long> =
        Pair(dao.countHrInWindow(deviceId, from, to), dao.maxHrTsInWindow(deviceId, from, to))

    /** Whether [deviceId] has ANY heart-rate row in the window, as a scalar EXISTS rather than a fetched
     *  row. The day-owner resolver's per-candidate-per-day probe; see [WhoopDao.hasHrInWindow]. */
    suspend fun hasHrInWindow(deviceId: String, from: Long, to: Long): Boolean {
        // Timed HERE rather than at the call site: the steps loop that drives most of these sits inside
        // `analyzeRecentOnCpu`, which has 210 bytes of JaCoCo ratchet margin and no room for a stopwatch.
        // See StoreProbeTally. Instrumentation only.
        val started = System.nanoTime()
        val present = dao.hasHrInWindow(deviceId, from, to)
        com.noop.analytics.StoreProbeTally.recordOwnerHr(System.nanoTime() - started)
        return present
    }

    /** Per-day (device + window) gravity fingerprint as (count, newestTs) for the steps-calibration
     *  motion cache. Narrower than [dayStreamFingerprint] on purpose: dayMotionIntensity folds gravity
     *  alone, so a new HR row must not invalidate it. Mirrors Swift WhoopStore.gravityFingerprint. */
    suspend fun gravityFingerprintWindow(deviceId: String, from: Long, to: Long): Pair<Int, Long> {
        // Timed here for the same budget reason as [hasHrInWindow]; see StoreProbeTally.
        val started = System.nanoTime()
        val witness = dao.gravityWitnessInWindow(deviceId, from, to)
        com.noop.analytics.StoreProbeTally.recordGravityFp(System.nanoTime() - started)
        return witness.c to witness.m
    }

    /** #29 — the same per-day (device + window) witness for every OTHER stream analyzeDay scores: PPG-derived
     *  HR, R-R, respiration, SpO2, gravity, steps, skin temp and events. [hrFingerprintWindow] cannot see a
     *  channel that lands after HR, and an offload commits its channels independently, so keyed on HR alone
     *  the reuse cache re-served an HRV-less scan for the rest of the process. See
     *  DAY_STREAM_FINGERPRINT_SQL; mirrors Swift WhoopStore.dayStreamFingerprint. */
    suspend fun dayStreamFingerprint(deviceId: String, from: Long, to: Long): String =
        dao.dayStreamFingerprint(deviceId, from, to) + "|rr5=${isWhoop5RrSource(deviceId)}"

    // MARK: - Server-derived caches (latest value wins on conflict)

    /** Computed-only daily rows; unlike daysMerged this can never substitute imported/calendar steps. */
    suspend fun computedDailyUnion(activeStrapId: String, from: String, to: String): List<DailyMetric> =
        unionByDay(WhoopSampleQueryStore.computedSourceIdsFor(activeStrapId).map { dao.dailyMetricsRange(it, from, to) })

    fun computedDailyUnionFlow(activeStrapId: String, from: String, to: String): Flow<List<DailyMetric>> =
        unionDaysFlow(WhoopSampleQueryStore.computedSourceIdsFor(activeStrapId).map { dao.dailyMetricsRangeFlow(it, from, to) })

    /** Imported-only daily rows over the same active-and-canonical union, the twin of
     *  [computedDailyUnionFlow]. The Charge baselines (#2525) read the two buckets apart, because their rule
     *  needs to know which nights are imported; [daysMergedFlow] has already blended them. */
    fun importedDailyUnionFlow(activeStrapId: String, from: String, to: String): Flow<List<DailyMetric>> =
        unionDaysFlow(WhoopSampleQueryStore.importedSourceIdsFor(activeStrapId).map { dao.dailyMetricsRangeFlow(it, from, to) })

    fun metricSeriesComputedUnionFlow(
        activeStrapId: String,
        key: String,
        from: String,
        to: String,
    ): Flow<List<MetricSeriesRow>> {
        val flows = WhoopSampleQueryStore.computedSourceIdsFor(activeStrapId).map { dao.metricSeriesFlow(it, key, from, to) }
        return if (flows.size == 1) flows[0]
        else combine(flows) { rows -> mergeComputedSeriesUnion(rows.toList()) }
    }

    suspend fun scoreInputSource(deviceId: String, day: String, key: String): String? =
        dao.scoreInputSource(deviceId, day, key)

    suspend fun hrSamplesForDevice(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.hrSamples(deviceId, from, to, limit)

    /** #856: HR samples over an EXPLICIT id list, deduped by ts with earlier ids winning — the sample
     *  twin of [hrBucketsFor], so a workout's ZONE MINUTES bin the same rows its chart plots and its
     *  Avg HR aggregates. One id ⇒ a plain single-id read. */
    suspend fun hrSamplesFor(deviceIds: List<String>, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<HrSample> =
        if (deviceIds.isEmpty()) emptyList()
        else mergeHrByTs(deviceIds.map { dao.hrSamples(it, from, to, limit) })

    /** Count and newest timestamp of measured HR per source [hrSamplesUnion] reads, as one opaque string:
     *  an index-only witness of whether a window's heart rate changed, without fetching a row.
     *
     * A fingerprint narrower than the read it guards is worse than none: it would serve a cached result
     * after a backfill landed rows under an alias id, which is exactly the id set [hrSamplesUnion] exists
     * to cover (#908, a re-added strap banking under its own fresh id). So this walks the same ids rather
     * than the bare [activeDeviceId].
     *
     * Cost is one COUNT plus one MAX per id via [hrFingerprintWindow], index range walks that materialise
     * no rows, against the full per-day row fetches a caller would otherwise repeat. Compared only to
     * itself, so the format carries no contract beyond equality. One caller does persist a value
     * ([com.noop.widget.StressWidgetRefresh.storedFingerprint], whose worker has no process memory
     * between wakes), and a stored value only ever compares equal to one written in the same format, so
     * changing the format costs one extra scoring pass and can never produce a false hit. The Swift
     * `Repository.hrFingerprintUnion` is a twin in ROLE only, encoding the same facts differently; there
     * is no byte-identity contract between them and no oracle asserting one.
     *
     * The single union witness for every caller (#2566): the cycle load cache in
     * [com.noop.analytics.PhysiologicalStepCycleEngine], the daytime stress lens memo in
     * the stress widget, and all three stress gates standing in front of a union
     * read (#2710) — [com.noop.widget.StressWidgetProducer]'s memo, the Stress screen's periodic
     * re-read, and [com.noop.widget.StressWidgetRefresh.storedFingerprint]'s stored value. Two of these
     * that were free to disagree is what #2566 removed, so route a new caller here rather than adding
     * another.
     */
    suspend fun hrUnionFingerprint(activeDeviceId: String, from: Long, to: Long): String {
        // An explicit loop rather than joinToString: the per-id read suspends and that builder's lambda
        // is not a suspend function.
        val parts = ArrayList<String>()
        for (id in rawSources(activeDeviceId)) {
            val (count, maxTs) = hrFingerprintWindow(id.value, from, to)
            parts += "${id.value}=$count:$maxTs"
        }
        return parts.joinToString(",")
    }

    /**
     * HR samples over every registered WHOOP plus canonical "my-whoop", deduped by timestamp with the
     * active strap winning and archived straps retained for historical windows.
     *
     * #908: a strap re-added through the in-app device manager banks its LIVE raw under its OWN fresh id
     * (e.g. "whoop-<uuid>"), NOT "my-whoop". A Today-curve / live-Effort read pinned to the hardcoded
     * "my-whoop" then finds NOTHING and the day looks frozen (and Effort integrates to 0 off an empty
     * series). Reading the union surfaces the re-added strap's live data AND the canonical import history.
     * A single-WHOOP install resolves [activeDeviceId] to "my-whoop" ⇒ ONE id ⇒ byte-identical read.
     */
    suspend fun hrSamplesUnion(activeDeviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<HrSample> = mergeHrByTs(rawSources(activeDeviceId).map { dao.hrSamples(it.value, from, to, limit) })

    /** Raw measured HR only (no v26 PPG-derived union) for the raw-sensor diagnostic export. */
    suspend fun rawHrSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.rawHrSamples(deviceId, from, to, limit)

    /** Primary HR and coexisting alternates over half-open `[from, to)` with timestamp provenance. */
    suspend fun hrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow> =
        dao.hrTimed(deviceId, from, to, limit)

    /** Raw R-R intervals over half-open `[from, to)` with timestamp provenance. */
    suspend fun rrTimed(deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow> =
        dao.rrTimed(deviceId, from, to, limit)

    /** v26 PPG-derived HR samples (own stream) for the raw-sensor diagnostic export. (#156) */
    suspend fun ppgHrSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.ppgHrSamples(deviceId, from, to, limit)

    /**
     * The RAW v26 optical PPG waveform (#156 follow-up), one record per second, in [from, to] for one
     * device, ascending by ts. [PpgWaveformRow.samples] are the raw i16 ADC counts the strap sent,
     * unpacked from the compact on-disk BLOB ([StreamPersistence.packPpgSamples]/[unpackPpgSamples]).
     * Empty when the strap never emitted v26 (the WHOOP 4.0 / v18-only case) or the window has no
     * v26-heavy stretch. Kotlin twin of the Swift `WhoopStore.ppgWaveformSamples(deviceId:from:to:)`.
     */
    suspend fun ppgWaveformSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<PpgWaveformRow> =
        dao.ppgWaveformSamples(deviceId, from, to, limit)
            .map { PpgWaveformRow(it.ts, StreamPersistence.unpackPpgSamples(it.samples)) }

    /**
     * The banked 5/MG v18 auxiliary fields in [from, to] for one device, ascending by ts — one row per
     * strap-second, decoded from the compact blob by [V18AuxCodec]. Empty on a WHOOP 4.0 and for any
     * window offloaded before the table existed. INSTRUMENTATION: nothing in the app calls this; it
     * exists so the banked bytes are reachable for a census and so the write path has a round-trip test.
     * Kotlin twin of the Swift `WhoopStore.v18AuxSamples(deviceId:from:to:)`.
     */
    suspend fun v18AuxSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<V18AuxRow> =
        dao.v18AuxSamples(deviceId, from, to, limit)
            .map { V18AuxCodec.unpack(it.fields, it.ts) }


    /** Downsampled HR (mean bpm per [bucketSeconds]) for the strap, for the Today 24h trend chart. */
    suspend fun hrBucketsForDevice(deviceId: String, from: Long, to: Long, bucketSeconds: Long = 300L) =
        dao.hrBuckets(deviceId, from, to, bucketSeconds)

    /** #856: the same dedup over an EXPLICIT id list, so a workout can read its OWN recording strap
     *  rather than the day-level active ∪ canonical. Order is precedence — earlier ids win per bucket
     *  start, exactly as [hrBucketsUnion] does. One id ⇒ a plain single-id read. */
    suspend fun hrBucketsFor(deviceIds: List<String>, from: Long, to: Long, bucketSeconds: Long = 300L):
        List<HrBucket> =
        if (deviceIds.isEmpty()) emptyList()
        else mergeHrBucketsByStart(deviceIds.map { dao.hrBuckets(it, from, to, bucketSeconds) })

    /**
     * Downsampled HR buckets over every registered WHOOP (active first, archived included, canonical
     * last), deduped by bucket start with the active source winning. Kotlin twin of the raw-sample union.
     * A legacy canonical-only install remains a single byte-identical DAO read.
     */
    suspend fun hrBucketsUnion(activeDeviceId: String, from: Long, to: Long, bucketSeconds: Long = 300L):
        List<HrBucket> = mergeHrBucketsByStart(
            rawSources(activeDeviceId).map { dao.hrBuckets(it.value, from, to, bucketSeconds) },
        )

    /**
     * DISPLAY-ONLY: reconcile a workout's shown HR with the strap trace that actually drives its
     * graph / zones / effort (#77, #499). The detail screen always charts and zone-bins the strap's
     * own ~1 Hz samples over [startTs, endTs] (under [strapDeviceId]); the displayed Avg HR comes from
     * the stored `avgHr` column. Those two can DIVERGE , a hand-edited Avg (128→139) changes the number
     * but not the trace, so the average no longer matches the graph/zones/effort (#499). Here we make the
     * stored field defer to the trace whenever the trace is present:
     *
     *  - STRAP-NATIVE rows (source "manual" or detected "<id>-noop") are charted/zoned/scored straight
     *    from this strap trace, so their Avg HR is ALWAYS recomputed as the true mean of those samples ,
     *    a manual edit can no longer drift it out of agreement with the graph. (max likewise → true peak.)
     *  - IMPORTED rows (Apple Health / Health Connect / Whoop CSV) carry their OWN avg/max from the
     *    import; we only FILL them when null (and the strap happened to be worn), never override a real
     *    imported value with strap-derived numbers.
     *
     * Requires [minSamples] (~1 min of data) so a few stray samples can't fabricate an average, and caps
     * the lookups so a huge history can't jank first paint. NEVER persisted , the derived value is a
     * read-time projection of the trace (the workout PK upsert would wipe it anyway, and re-deriving on
     * every load keeps display == graph == zones == effort by construction).
     */
    suspend fun fillWorkoutHrFromStrap(
        rows: List<WorkoutRow>,
        // HR read key for IMPORTED rows ONLY (Apple/HC/CSV/activity file): they carry no strap HR of their
        // own, so #77 derives it from the worn strap. STRAP-NATIVE rows ignore this and key on their OWN
        // recording strap (see [workoutHrDeviceIds]).
        //
        // #1601: both UI callers now pass the ACTIVE strap id. This used to be left at the canonical
        // default on the reasoning that which strap was worn during an imported session is undetermined on
        // a MULTI-strap install — true, but it made the common SINGLE-strap case wrong, because an install
        // whose one strap banks under a non-canonical id (a re-add, or a 5/MG's transient CB-UUID pairing,
        // #1193) resolved `importedSourceIdsFor("my-whoop")` to the canonical id ALONE while the detail
        // sheet's chart, zones and HR-recovery resolved active ∪ canonical. The graph found HR and this
        // fill did not, so the session showed "AVG –" against a populated curve — the state this function's
        // own promise of "display == graph == zones == effort by construction" exists to prevent.
        //
        // The multi-strap ambiguity is not resolved by this, and is not made worse by it either: the union
        // and its first-wins merge are exactly what the chart already applies to the same window, so the two
        // now agree rather than disagreeing.
        //
        // REQUIRED, no default. The canonical default is what caused this — #857 unified the RESOLVER
        // ("one HR device-id rule for the chart, zones, Avg HR and HRR") but this parameter, inherited from
        // #77, kept feeding it a different active id, so the one rule ran on two inputs and Avg HR was the
        // surface that missed out. Nothing depended on the default once both call sites were corrected, and
        // a caller that cannot name the strap it means should not be silently given the canonical one.
        strapDeviceId: String,
        minSamples: Long = 60,
        cap: Int = 300,
    ): List<WorkoutRow> {
        var budget = cap
        return rows.map { row ->
            if (row.endTs <= row.startTs || budget <= 0) return@map row
            // Strap-native rows are graphed/zoned/scored from the strap trace, so their Avg HR must come
            // from that same trace (recompute, overriding any stored/edited value). Imported rows keep
            // their own avg/max and are only filled when missing.
            val strapNative = WhoopSleepAndWorkoutStore.isStrapNativeWorkout(row.source)
            // A missing strain stays missing here: the core scores the row, with the resting heart rate of its own days.
            if (!strapNative && row.avgHr != null) return@map row
            budget -= 1
            // #510: read the HR window under the device that ACTUALLY recorded this workout — its OWN strap
            // for a strap-native row (never a hardcoded id), the [strapDeviceId] worn-strap default for an
            // imported one. A 2nd WHOOP (id "whoop-<mac>") used to read the empty "my-whoop" window, so its
            // strap-native workouts' Avg HR wasn't reconciled from the trace and a null Effort wasn't recomputed.
            // #856: up to two ids, the first winning per second. A detected bout reads only the strap
            // that recorded it; an imported row reads the active ∪ canonical union, because it has no
            // strap of its own and the worn strap may bank under either after a re-add.
            val hrIds = WhoopSleepAndWorkoutStore.workoutHrDeviceIds(row.source, row.deviceId, strapDeviceId)
            val stats = dao.hrWindowStats(
                hrIds[0], hrIds.getOrElse(1) { hrIds[0] }, row.startTs, row.endTs,
            )
            if (stats.n < minSamples || stats.avg == null || stats.max == null) return@map row
            if (strapNative) {
                // True mean / peak of the very samples the graph + zones + effort use.
                row.copy(avgHr = stats.avg.roundToInt(), maxHr = stats.max)
            } else {
                // Imported row with no avg , fill from strap, preserving any imported max.
                row.copy(avgHr = stats.avg.roundToInt(), maxHr = row.maxHr ?: stats.max)
            }
        }
    }

    suspend fun isWhoop5RrSource(deviceId: String, unlabelledAliasOfWhoop5: Boolean = false): Boolean {
        val owner = registry.pairedDevice(deviceId)
        val known = com.noop.protocol.DeviceFamily.confirmedRegistryFamily(owner?.model, owner?.brand)
        val nonWhoop = !owner?.brand.isNullOrEmpty() && !owner?.brand.equals("WHOOP", ignoreCase = true)
        var tagged = known == null && !nonWhoop && dao.hasWhoop5RrSource(deviceId)
        // Re-pairing leaves some callers and historical rows under the canonical alias. Resolve
        // its active strap here so sleep edits, manual naps and nightly reads share one policy.
        // Confirmed WHOOP 4 and physical owners retain their own identity.
        if (known == null && !nonWhoop && !tagged && !unlabelledAliasOfWhoop5 && deviceId == WhoopRepository.WHOOP_SOURCE) {
            val active = registry.activeDeviceId()
            if (active != null && active != deviceId) tagged = isWhoop5RrSource(active)
        }
        return com.noop.protocol.Whoop5RR.usesCanonicalSource(owner?.model, owner?.brand, tagged || unlabelledAliasOfWhoop5)
    }

    /** The earliest beat this device has banked that the unit policy can actually score, or null when
     *  it has none. See [FIRST_SCORABLE_WHOOP5_RR_SQL]; the caller turns it into a local day key, since
     *  the calendar is the app's policy and not the store's. Twin of Swift
     *  `firstScorableWhoop5RRTimestamp`. */
    suspend fun firstScorableWhoop5RrTs(deviceId: String): Long? =
        dao.firstScorableWhoop5RrTs(deviceId)

    /** The earliest beat this device has banked at all, or null when it has none. See
     *  [FIRST_RECORDED_RR_SQL]. Twin of Swift `firstRecordedRRTimestamp`. */
    suspend fun firstRecordedRrTs(deviceId: String): Long? =
        dao.firstRecordedRrTs(deviceId)

    /** True only when strict WHOOP 5 policy withheld unlabelled legacy beats in this exact scoring window. */
    suspend fun legacyWhoop5RrWithheld(
        deviceId: String,
        from: Long,
        to: Long,
        unlabelledAliasOfWhoop5: Boolean = false,
    ): Boolean = transactor.run {
        isWhoop5RrSource(deviceId, unlabelledAliasOfWhoop5) &&
            dao.legacyWhoop5RrWithheld(deviceId, from, to)
    }

    /** Diagnostic export keeps all WHOOP transports, both Oura beat channels and legacy values without
     * scoring selection. Existing quarantine and Oura SpO2-IBI exclusions still apply. */
    suspend fun rawRrIntervalsForDevice(deviceId: String, from: Long, to: Long,
                                        limit: Int = WhoopRepository.DEFAULT_LIMIT): List<RrInterval> =
        dao.rawRrIntervals(deviceId, from, to, limit)

    suspend fun rrIntervalsForDevice(deviceId: String, from: Long, to: Long,
                                     limit: Int = WhoopRepository.DEFAULT_LIMIT,
                                     unlabelledAliasOfWhoop5: Boolean = false): List<RrInterval> = transactor.run {
        // A WHOOP 4 reads its labelled type-47 history OR its unlabelled standard-BLE feed, never both
        // spliced together: they overlap, and the pair over-counts coverage the same way two Oura
        // channels did.
        //
        // A ring record served twice is stored twice: each connection anchors on its own SyncTime, so
        // the second copy lands a second or two off the first and misses the row key instead of
        // colliding with it (#2456). Collapsed HERE rather than at one scorer, so every SCORING reader
        // agrees: the damage shows up as a coverage over-count, and coverage is computed from this read.
        //
        // `rawRrIntervalsForDevice` above deliberately does NOT collapse and still shows both copies.
        // That is the point of a raw export, and it is the evidence the duplication was diagnosed from,
        // so a diagnostic export and the app can legitimately disagree on beat counts.
        when {
            isWhoop5RrSource(deviceId, unlabelledAliasOfWhoop5) ->
                dao.whoop5RrIntervals(deviceId, from, to, limit)
            isWhoop4RrSource(deviceId) || dao.hasWhoop4HistoricalRrSource(deviceId) ->
                dao.whoop4RrIntervals(deviceId, from, to, limit)
            else -> dao.rrIntervals(deviceId, from, to, limit)
        }
    }

    /** Whether the device registry CONFIRMS this owner is a WHOOP 4, so its type-47 history is scorable. */
    private suspend fun isWhoop4RrSource(deviceId: String): Boolean {
        val owner = registry.pairedDevice(deviceId)
        return com.noop.protocol.DeviceFamily.confirmedRegistryFamily(owner?.model, owner?.brand) ==
            com.noop.protocol.DeviceFamily.WHOOP4
    }

    /** R-R beats over active strap + canonical history. Exact duplicate beats are removed with the
     * active source winning; distinct beats sharing a timestamp remain intact. */
    suspend fun rrIntervalsUnion(
        activeDeviceId: String,
        from: Long,
        to: Long,
        limit: Int = WhoopRepository.DEFAULT_LIMIT,
    ): List<RrInterval> = transactor.run {
        val sources = rawSources(activeDeviceId)
        val activeWhoop5 = isWhoop5RrSource(sources.first().value)
        // Preserve archived physical straps; guard only the ambiguous canonical alias's units.
        mergeRrByIdentity(sources.map {
            rrIntervalsForDevice(it.value, from, to, limit,
                unlabelledAliasOfWhoop5 = activeWhoop5 && it.value == WhoopRepository.WHOOP_SOURCE)
        })
    }

    suspend fun events(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.events(deviceId, from, to, limit)

    /** Standard-BLE contact readings only; legacy HR rows have no companion event and stay absent. */
    suspend fun standardHrContacts(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int = WhoopRepository.DEFAULT_LIMIT,
    ): List<StandardHrContactSample> = dao.eventsByKind(
        deviceId, StandardHrMapping.CONTACT_EVENT_KIND, from, to, limit,
    ).map(StandardHrMapping::contactSample)

    suspend fun batterySamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.batterySamples(deviceId, from, to, limit)

    suspend fun batteryReadings(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.batteryReadings(deviceId, from, to, limit)

    suspend fun spo2Samples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.spo2Samples(deviceId, from, to, limit)

    suspend fun skinTempSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.skinTempSamples(deviceId, from, to, limit)

    suspend fun stepSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.stepSamples(deviceId, from, to, limit)

    suspend fun stepSampleBefore(deviceId: String, onset: Long): StepSample? =
        dao.stepSampleBefore(deviceId, onset)

    suspend fun hasStepActivityClasses(deviceId: String, onset: Long, endExclusive: Long): Boolean =
        dao.hasStepActivityClasses(deviceId, onset, endExclusive)

    suspend fun stepTimestampCoverage(deviceId: String, onset: Long, endExclusive: Long): StepTimestampCoverage =
        StepTimestampCoverage(
            firstTs = dao.firstStepTimestamp(deviceId, onset, endExclusive),
            lastTs = dao.lastStepTimestamp(deviceId, onset, endExclusive),
        )

    suspend fun stepSamplesPage(
        deviceId: String,
        afterExclusive: Long,
        endExclusive: Long,
        limit: Int,
    ): List<StepSample> = dao.stepSamplesPage(deviceId, afterExclusive, endExclusive, limit)

    /**
     * The strap's OWN band sleep_state samples (#175) in [from, to] as (ts, state) pairs, ascending. Feeds
     * the Deep Timeline band-state track and the per-session grid the H7 re-onset confirm guard reads. Empty
     * when the strap never reported it (a WHOOP 4.0, or a not-yet-offloaded window). Swift `sleepStateSamples`.
     */
    suspend fun sleepStateSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        List<SleepStateRow> =
        dao.sleepStateSamples(deviceId, from, to, limit).map { SleepStateRow(it.ts, it.state, it.rawByte) }

    /**
     * The latest (greatest-ts) non-null @63 activity class over [from, to], read across the active strap ∪
     * canonical "my-whoop" union ([importedSourceIds]), for the Steps tile icon (#316 / @63). Kotlin twin of
     * the Swift Repository.stepActivityClassLatest(from:to:). #908 family: a re-added strap banks its LIVE step
     * samples (which carry [com.noop.data.StepSample.activityClass]) under its OWN fresh id, exactly like HR,
     * so a read pinned to the canonical "my-whoop" returned nothing and the tile icon vanished for a re-added
     * strap. A single-WHOOP install resolves to one id ⇒ byte-identical read. A ts tie favours the active strap
     * (its list is scanned first by [latestActivityClass]).
     */
    suspend fun stepActivityClassLatestUnion(activeDeviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT):
        Int? = latestActivityClass(WhoopSampleQueryStore.importedSourceIdsFor(activeDeviceId).map { dao.stepSamples(it, from, to, limit) })

    // MARK: - Workout editing (manual add/edit · relabel · dismiss · delete) (#107)
    //
    // Mirrors macOS Repository's workout-editing surface. Manual workouts live under the strap source
    // ([strapDeviceId], source "manual") , the same place live-tracked sessions land. Grandfathered
    // detected bouts live under "<strapDeviceId>-noop" with sport "detected"; the engine no longer
    // creates or reconciles them, but their durable dismissal path remains supported.

    suspend fun respSamples(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.respSamples(deviceId, from, to, limit)

    suspend fun gravitySamplesForDevice(deviceId: String, from: Long, to: Long, limit: Int = WhoopRepository.DEFAULT_LIMIT) =
        dao.gravitySamples(deviceId, from, to, limit)

    /** Which raw streams this device has any rows for — see [WhoopDao.streamPresence]. Presence, not
     *  counts, so it is four index seeks that stop at the first row. Diagnostics-export only. */
    suspend fun streamPresence(deviceId: String, from: Long, to: Long) =
        dao.streamPresence(deviceId, from, to)

    /**
     * Gravity samples over the read-side union of the active strap id and canonical "my-whoop",
     * deduped by timestamp with the active strap winning. A re-added strap banks live motion under its
     * fresh device id while older/imported motion can remain under the canonical id; calibration reads
     * need both histories just like [hrSamplesUnion]. A canonical active id still performs one unchanged
     * DAO read.
     */
    suspend fun gravitySamplesUnion(
        activeDeviceId: String,
        from: Long,
        to: Long,
        limit: Int = WhoopRepository.DEFAULT_LIMIT,
    ): List<GravitySample> = mergeGravityByTs(
        rawSources(activeDeviceId).map { dao.gravitySamples(it.value, from, to, limit) },
    )

    suspend fun metricSeries(deviceId: String, key: String, from: String, to: String): List<MetricSeriesRow> {
        val core = access.coreInputs
        return if (core != null && CoreUserInputs.isWater(deviceId, key)) {
            access.ensureSharedJournalHydration(); core.water(key, from, to)
        } else access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.metricSeries(deviceId, key, from, to) }
            ?: dao.metricSeries(deviceId, key, from, to)
    }

    /**
     * AI-35: the stored Rest traits of the wearer's nights ([RestTraitLookup]), from the computed union, so a
     * Rest rebuilt from a daily row uses the night's own need and regularity. Swift twin: `StoreReader.restTraits`.
     */
    suspend fun restTraits(activeStrapId: String, from: String = "0000-01-01", to: String = "9999-12-31"):
        com.noop.analytics.RestTraitLookup = com.noop.analytics.RestTraitLookup(
        metricSeriesComputedUnion(activeStrapId, com.noop.analytics.RestTraitLookup.NEED_KEY, from, to)
            .associate { it.day to it.value },
        metricSeriesComputedUnion(activeStrapId, com.noop.analytics.RestTraitLookup.CONSISTENCY_KEY, from, to)
            .associate { it.day to it.value },
    )

    /** [restTraits] as a flow over the computed union. */
    fun restTraitsFlow(activeStrapId: String, from: String = "0000-01-01", to: String = "9999-12-31"):
        Flow<com.noop.analytics.RestTraitLookup> = combine(
        metricSeriesComputedUnionFlow(activeStrapId, com.noop.analytics.RestTraitLookup.NEED_KEY, from, to),
        metricSeriesComputedUnionFlow(activeStrapId, com.noop.analytics.RestTraitLookup.CONSISTENCY_KEY, from, to),
    ) { need, cons ->
        com.noop.analytics.RestTraitLookup(need.associate { it.day to it.value }, cons.associate { it.day to it.value })
    }

    /**
     * Computed ("-noop") [key] series across the active-strap UNION (the active strap's own computed
     * sibling + the canonical "my-whoop-noop"), deduped per day with the active strap winning. This is
     * how the weekly computed scores (fitness_age / vo2max_est / vitality / body_age) MUST be read:
     * IntelligenceEngine writes them under "<activeStrapId>-noop", so a live-BLE strap banks them under
     * "whoop-<mac>-noop", NOT the canonical "my-whoop-noop" a hardcoded read assumes (#349). Import users
     * (activeStrapId == "my-whoop") collapse to the single canonical id, unchanged. Mirrors the computed
     * layer of Swift Repository.exploreSeries.
     */
    suspend fun metricSeriesComputedUnion(
        activeStrapId: String,
        key: String,
        from: String,
        to: String,
    ): List<MetricSeriesRow> {
        val ids = WhoopSampleQueryStore.computedSourceIdsFor(activeStrapId)
        if (ids.size == 1) return metricSeries(ids[0], key, from, to)
        return mergeComputedSeriesUnion(ids.map { metricSeries(it, key, from, to) })
    }

    /**
     * The LATEST computed ("-noop") [key] row across the active-strap union, or null — the LIMIT-1
     * twin of [metricSeriesComputedUnion] for "latest value" tiles (Today pinned cards, the Health
     * hub heroes), which were materializing the FULL series just to take `.lastOrNull()`. Reads one
     * indexed row per source id; the newest day wins, and on a shared newest day the ACTIVE strap
     * wins (ids are active-first) — byte-identical to `metricSeriesComputedUnion(...).lastOrNull()`.
     */
    suspend fun latestMetricComputedUnion(activeStrapId: String, key: String): MetricSeriesRow? =
        latestFromPerSourceLatest(
            WhoopSampleQueryStore.computedSourceIdsFor(activeStrapId).map { dao.latestMetricSeriesRow(it, key) },
        )

    /** Scalar row count for one (deviceId, key) series — the COUNT twin of [metricSeries]. */
    suspend fun metricSeriesKeyCount(deviceId: String, key: String): Int {
        val core = access.coreInputs
        return if (core != null && CoreUserInputs.isWater(deviceId, key)) {
            access.ensureSharedJournalHydration(); core.waterCount(key)
        } else access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.metricCount(deviceId, key) }
            ?: dao.metricSeriesKeyCount(deviceId, key)
    }

    /** Distinct metric keys present for a [deviceId]/source, sorted ascending. */
    suspend fun metricKeys(deviceId: String): List<String> {
        val core = access.coreInputs
        return if (core != null && deviceId == "hydration") {
            access.ensureSharedJournalHydration()
            (core.waterKeys() + dao.metricKeys(deviceId).filterNot { CoreUserInputs.isWater(deviceId, it) }).distinct().sorted()
        } else access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.metricKeys(deviceId) } ?: dao.metricKeys(deviceId)
    }

    /** Apple-Health daily aggregates for the inclusive day range [from, to] (YYYY-MM-DD), oldest first. */
    suspend fun appleDaily(deviceId: String, from: String, to: String): List<AppleDaily> =
        access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.appleDaily(deviceId, from, to) } ?: dao.appleDaily(deviceId, from, to)

    /** Scalar COUNT twin of [appleDaily] for count badges (W6.2 F07: uses scalar SQL COUNT, never decodes rows). */
    suspend fun appleDailyCount(deviceId: String, from: String, to: String): Int =
        dao.appleDailyCount(deviceId, from, to)

    /** All cached daily metrics for a device, oldest first. Feeds com.noop.analytics.IllnessWatch. */
    suspend fun days(deviceId: String): List<DailyMetric> =
        access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.dailyMetrics(deviceId, "0000-01-01", "9999-12-31") }
            ?: dao.days(deviceId)

    /** Scalar COUNT twin of [days] for count badges (W6.2 F07: uses scalar SQL COUNT, never decodes 10y rows). */
    suspend fun daysCount(deviceId: String): Int =
        dao.daysCount(deviceId)

    /**
     * W6.2 F07: Fast existence check over all daily contributors (imported, computed, activity-file)
     * without decoding ten years of daily or sleep rows.
     */
    suspend fun hasAnyDay(deviceId: String): Boolean {
        for (id in WhoopSampleQueryStore.importedSourceIdsFor(deviceId)) {
            if (dao.daysCount(id) > 0) return true
        }
        for (id in WhoopSampleQueryStore.computedSourceIdsFor(deviceId)) {
            if (dao.daysCount(id) > 0) return true
        }
        return dao.daysCount(WhoopRepository.ACTIVITY_FILE_SOURCE) > 0
    }

    /** #1304/#512: the newest HR-sample ts across the active-strap union, or null — the union twin of
     *  [latestHrSampleTs] for the Data Sources "has HR" badge (a 2nd strap banks HR under its own id, so a
     *  raw "my-whoop" read reported no HR). Collapses to a single id for an import-only install. */
    suspend fun latestHrSampleTsUnion(activeStrapId: String): Long? =
        WhoopSampleQueryStore.importedSourceIdsFor(activeStrapId).mapNotNull { dao.latestHrSampleTs(it) }.maxOrNull()

    /** Every distinct source id with at least one cached daily row. Feeds the Health Connect
     *  backfill's strap-coverage gate (see HealthConnectImporter.isStrapNativeSourceId). */
    suspend fun dailyMetricDeviceIds(): List<String> = dao.dailyMetricDeviceIds()

    /**
     * CAPTURE-D (#797): the on-device DATA VOLUME read FRESH from the store (never the reactive dashboard
     * caches), for the Display & Performance test mode's `dataVolume` line. Kotlin twin of the Swift
     * Repository.dataVolumeSnapshot:
     *   - dbRows = the raw decoded-stream footprint (HR + RR + events + the biometric streams), the dominant cost;
     *   - importedDays = imported daily-metric rows under [strapDeviceId] (the #799 import surface);
     *   - workouts = recorded/detected workout-row count under [strapDeviceId];
     *   - lastRenderRows = the size of the merged DAILY set the dashboard renders: the union of distinct days
     *     across the three daily sources (imported strap + on-device computed + Apple), the read-set whose
     *     size drives post-import list/chart lag.
     * [strapDeviceId] is the registry's ACTIVE strap id (SPINE / #814), so it reads the right source, not the
     * hardcoded legacy id. Pure store reads: no merge, no scoring, nothing reactive mutates, so calling it
     * never perturbs the screens it measures. Best-effort: a read failure contributes 0 rather than throwing.
     */
    suspend fun dataVolumeSnapshot(
        strapDeviceId: String = WhoopRepository.WHOOP_SOURCE,
    ): com.noop.analytics.DataVolume {
        val dbRows = runCatchingCancellable {
            dao.countHr() + dao.countRr() + dao.countEvents() + dao.countSpo2() +
                dao.countSkinTemp() + dao.countSteps() + dao.countResp() + dao.countGravity()
        }.getOrDefault(0)
        val imported = runCatchingCancellable { dao.days(strapDeviceId) }.getOrDefault(emptyList())
        // W6.2 F07: scalar COUNT instead of materializing up to 1,000,000 WorkoutRow objects just for .size.
        val workoutsCount = runCatchingCancellable {
            dao.workoutsCount(strapDeviceId, 0L, 4_102_444_800L)
        }.getOrDefault(0)
        // The merged daily read-set the dashboard renders over: union of distinct days across the three
        // daily sources. Mirrors the Swift renderDays union.
        val computed = runCatchingCancellable { dao.days(access.computedDeviceId(strapDeviceId)) }.getOrDefault(emptyList())
        val apple = runCatchingCancellable { dao.days(WhoopRepository.APPLE_HEALTH_SOURCE) }.getOrDefault(emptyList())
        val renderDays = HashSet<String>()
        for (m in imported) renderDays.add(m.day)
        for (m in computed) renderDays.add(m.day)
        for (m in apple) renderDays.add(m.day)
        return com.noop.analytics.DataVolume(
            dbRows = dbRows,
            importedDays = imported.size,
            workouts = workoutsCount,
            lastRenderRows = renderDays.size,
        )
    }

    /**
     * #1002: per-table row counts for meta.json's storage block, read via the store (the same COUNTs
     * [dataVolumeSnapshot] sums), so a Test Centre export shows the REAL on-device footprint instead of
     * the Phase-1 zeros. Keys mirror the Swift probe (TestCentreReport.storageProbe) so a maintainer
     * reads the same map from either platform. Best-effort: a read failure returns empty (the caller's
     * zeroed fallback stays an honest "unreadable"), never a fabricated figure.
     *
     * THE KEY SET IS A CROSS-PLATFORM CONTRACT. Apple pins it in `WhoopStoreTests.ReadTests`
     * (`testStorageRowCountsNamesEveryAccumulatingTable`) against this exact list, so adding a table
     * there fails loudly until both sides agree. There is no equivalent pin on this side: these counts
     * need a DAO, and the JVM unit tests have no in-memory Room, so a key added HERE and not there goes
     * unnoticed. Add it to `WhoopStore.rawTableKeys` in the same change - the Apple probe reads that list
     * for both its total and its breakdown, so a table missing from it is invisible in the footprint,
     * which is how ppgWaveform - the only blob table, and the one a row-count model misprices worst -
     * stayed unreported on Apple until #1911 asked which table was large.
     */
    suspend fun storageRowCounts(): Map<String, Int> = runCatchingCancellable {
        mapOf(
            "hr" to dao.countHr(), "rr" to dao.countRr(), "events" to dao.countEvents(),
            "battery" to dao.countBattery(), "spo2" to dao.countSpo2(),
            "skinTemp" to dao.countSkinTemp(), "steps" to dao.countSteps(),
            "resp" to dao.countResp(), "gravity" to dao.countGravity(),
            // The rest of the accumulating decoded raw streams, so the Test-Centre footprint counts ALL of
            // them (keep in sync with Swift storageStats / TimestampHeal's raw-table list). ppgHr/ppgWaveform
            // /v18Aux can each be large.
            "ppgHr" to dao.countPpgHr(), "sleepState" to dao.countSleepState(),
            "ppgWaveform" to dao.countPpgWaveform(),
            "ecgWaveform" to dao.countEcgWaveform(),
            "v18Aux" to dao.countV18Aux(),
        )
    }.getOrDefault(emptyMap())

    /**
     * All cached daily metrics for [deviceId], oldest first, MERGED with the on-device
     * computed scores from "<deviceId>-noop". Imported rows win per day; computed rows
     * fill the days the import doesn't cover. Port of macOS Repository.mergeDaily.
     *
     * [deviceId] is the registry's ACTIVE strap id. Both the imported and computed buckets are read as the
     * UNION of (active id) AND the canonical "my-whoop" (SPINE / #814 + HIGH-2): a re-added strap writes
     * LIVE data under its fresh id while imported/computed HISTORY stays anchored on the canonical id, so a
     * union is what keeps that history visible. A single-WHOOP install resolves to "my-whoop" only, so this
     * is byte-identical there. Active id wins per day inside each bucket ([unionByDay]); imports still win
     * over computed across buckets ([mergeDaily]).
     */
    suspend fun daysMerged(deviceId: String): List<DailyMetric> {
        val imported = unionByDay(WhoopSampleQueryStore.importedSourceIdsFor(deviceId).map { dao.days(it) })
        val computed = unionByDay(WhoopSampleQueryStore.computedSourceIdsFor(deviceId).map { dao.days(it) })
        val activityFile = dao.days(WhoopRepository.ACTIVITY_FILE_SOURCE)
        // H5 (#509): days the user hand-edited the sleep of (the edit lives under the computed source); on
        // those days the computed sleep fields win over a re-imported night. Pool the edited sessions across
        // every computed source in the union so a re-add doesn't lose an earlier-id edit's precedence.
        val editedSessions = WhoopSampleQueryStore.computedSourceIdsFor(deviceId).flatMap { dao.editedSleepSessions(it) }
        return mergeActivityFileSteps(
            mergeDaily(imported = imported, computed = computed, userEditedDays = WhoopSleepAndWorkoutStore.userEditedDays(editedSessions)),
            activityFile,
        )
    }

    /**
     * Union ([unionByDay]) of one daily flow per source id, emitting whenever any source changes. For the
     * common single-source (single-WHOOP) case it is the plain source flow (no extra operator). SPINE /
     * #814 + HIGH-2 read-side helper for [daysMergedFlow] / [recentDaysMergedFlow].
     */
    private fun unionDaysFlow(flows: List<Flow<List<DailyMetric>>>): Flow<List<DailyMetric>> =
        if (flows.size == 1) flows[0]
        else combine(flows) { arrays -> unionByDay(arrays.toList()) }

    /**
     * Reactive merged daily metrics (oldest first): imported rows win per day, computed "-noop" rows
     * gap-fill. Emits whenever any contributing source changes.
     *
     * [deviceId] is the registry's ACTIVE strap id. Imported and computed are each the UNION of (active id)
     * AND the canonical "my-whoop" (SPINE / #814 + HIGH-2): live data lands under a re-added strap's fresh
     * id while imported/computed history stays anchored on the canonical id, so the union is what keeps that
     * history on the dashboard after a re-add. Single-WHOOP installs resolve to "my-whoop" only ⇒ byte-
     * identical.
     *
     * H5 (#509): also keys off the computed sources' user-edited sessions so a hand-edited night's sleep
     * figures keep precedence over a re-imported night (and the chart re-emits when an edit lands).
     */
    fun daysMergedFlow(deviceId: String): Flow<List<DailyMetric>> =
        combine(
            unionDaysFlow(WhoopSampleQueryStore.importedSourceIdsFor(deviceId).map { dao.daysFlow(it) }),
            unionDaysFlow(WhoopSampleQueryStore.computedSourceIdsFor(deviceId).map { dao.daysFlow(it) }),
            dao.daysFlow(WhoopRepository.ACTIVITY_FILE_SOURCE),
            access.editedSleepSessionsFlow(deviceId),
        ) { imported, computed, activityFile, edited ->
            com.noop.core.CoreShownScores.onto(mergeActivityFileSteps(
                mergeDaily(imported = imported, computed = computed, userEditedDays = WhoopSleepAndWorkoutStore.userEditedDays(edited)),
                activityFile,
            ))
        }

    /**
     * #797: BOUNDED reactive merged daily metrics for the dashboard. Same per-day merge as
     * [daysMergedFlow] (imported wins, computed gap-fills, edited days keep the correction), but each
     * SOURCE is capped to the most-recent [WhoopRepository.RECENT_DAYS_CAP] rows before the merge, so a years-deep import
     * stops re-merging the WHOLE history on every DB change (the heavy refresh #797 is about). The cap is
     * generous enough to cover every current dashboard surface (Trends' deepest range, the 7-day Fitness
     * Age / Vitality windows). Rows come back oldest-first, IDENTICAL ordering to [daysMergedFlow], so the
     * consumer (Today / illness watch / Trends) is unchanged apart from no longer carrying ancient days the
     * UI never shows. Edited-day precedence still reads the userEdited sessions (not day-capped: the set is
     * already tiny), so a hand-edited recent night keeps winning.
     *
     * Like [daysMergedFlow] the imported/computed buckets are the active-id ∪ canonical "my-whoop" union
     * (SPINE / #814 + HIGH-2): the cap stays PER SOURCE, so the union is still bounded (at most two capped
     * pages per bucket) and #797's "never re-merge the whole 3000-day history" guarantee holds.
     */
    fun recentDaysMergedFlow(deviceId: String): Flow<List<DailyMetric>> =
        combine(
            unionDaysFlow(WhoopSampleQueryStore.importedSourceIdsFor(deviceId).map { dao.recentDaysFlow(it, WhoopRepository.RECENT_DAYS_CAP) }),
            unionDaysFlow(WhoopSampleQueryStore.computedSourceIdsFor(deviceId).map { dao.recentDaysFlow(it, WhoopRepository.RECENT_DAYS_CAP) }),
            dao.recentDaysFlow(WhoopRepository.ACTIVITY_FILE_SOURCE, WhoopRepository.RECENT_DAYS_CAP),
            access.editedSleepSessionsFlow(deviceId),
        ) { imported, computed, activityFile, edited ->
            // recentDaysFlow returns newest-first (DESC LIMIT); mergeDaily re-sorts ascending by day, so the
            // emitted order matches daysMergedFlow exactly.
            com.noop.core.CoreShownScores.onto(mergeActivityFileSteps(
                mergeDaily(imported = imported, computed = computed, userEditedDays = WhoopSleepAndWorkoutStore.userEditedDays(edited)),
                activityFile,
            ))
        }

    /**
     * ALL sleep sessions across every registered WHOOP (active first, archived included, canonical
     * last) over the last [days], imported [sleepSessionsUnion] merged with the computed
     * [computedSleepSessionsUnion] twin: a computed session is kept only when its LOCAL wake-day (the
     * same `DayTimeCodec.dayString` keyer `mergeSleep` uses) is NOT already covered by an imported
     * session that day — no richness exception, unlike `mergeSleepRichness`/[sleepSessionsMerged].
     * Sorted by [SleepSession.effectiveStartTs] ascending, so the caller's `.lastOrNull()` is the most
     * recent night. Robust to a stale/wrong [deviceId] (e.g. no strap currently connected) because
     * [rawSources] enumerates every registered WHOOP regardless of which id is passed in.
     * Mirrors Swift `Repository.allSleepSessions(days:)` exactly.
     */
    /**
     * W6.2 F02/P08: Revision-coalesced merged daily read. Performs ONE deterministic read snapshot
     * per `(deviceId, revision)` (with single-flight coalescing via [mergedRangeCache]) instead of
     * combining 4-7 independent DAO flows that emit intermediate partial states.
     */
    suspend fun recentDaysMergedSnapshot(deviceId: String): List<DailyMetric> = withContext(ioDispatcherProvider()) {
        val rev = revisionProvider()
        val now = clockSecondsProvider()
        val zone = java.time.ZoneId.systemDefault()
        val offsetSec = zone.rules.getOffset(java.time.Instant.ofEpochSecond(now)).totalSeconds.toLong()
        val todayKey = com.noop.analytics.DayTimeCodec.dayString(now, offsetSec)
        val cutoff = com.noop.analytics.Baselines.cutoffKey(todayKey, WhoopRepository.RECENT_DAYS_CAP)
        val key = com.noop.core.CoreReadCache.Key(
            storeScope = com.noop.core.CoreReadCache.storeScopeProvider(),
            revision = rev,
            zoneId = zone.id,
            dayBoundary = todayKey,
            kind = "recentDaysMerged",
            args = "$deviceId:$WhoopRepository.RECENT_DAYS_CAP:$cutoff",
        )
        mergedRangeCache.getOrComputeSuspend(
            key = key,
            estimateBytes = { list -> 256L + list.size * 256L },
        ) {
            val imported = unionByDay(WhoopSampleQueryStore.importedSourceIdsFor(deviceId).map { dao.dailyMetricsRange(it, cutoff, "9999-12-31") })
            val computed = unionByDay(WhoopSampleQueryStore.computedSourceIdsFor(deviceId).map { dao.dailyMetricsRange(it, cutoff, "9999-12-31") })
            val activityFile = dao.dailyMetricsRange(WhoopRepository.ACTIVITY_FILE_SOURCE, cutoff, "9999-12-31")
            val edited = WhoopSampleQueryStore.computedSourceIdsFor(deviceId).flatMap { dao.editedSleepSessions(it) }
            com.noop.core.CoreShownScores.onto(mergeActivityFileSteps(
                mergeDaily(imported = imported, computed = computed, userEditedDays = WhoopSleepAndWorkoutStore.userEditedDays(edited)),
                activityFile,
            ))
        } ?: emptyList()
    }

    /**
     * W6.2 F02/P08: Coalesced Flow driven by [revisionFlow] (defaults to [com.noop.core.CoreRuntime.dataRevision])
     * that performs one merged snapshot per unique `(deviceId, revision)` with zero intermediate emissions.
     */
    fun recentDaysMergedCoalescedFlow(
        deviceId: String,
        revisionFlow: Flow<Long> = com.noop.core.CoreRuntime.dataRevision,
    ): Flow<List<DailyMetric>> = revisionFlow
        .distinctUntilChanged()
        .map { recentDaysMergedSnapshot(deviceId) }
        .flowOn(ioDispatcherProvider())

    /** Cached daily metrics for the inclusive day range [from, to] (YYYY-MM-DD), oldest first. */
    suspend fun dailyMetrics(deviceId: String, from: String, to: String): List<DailyMetric> =
        access.storedInput(deviceId) { com.noop.core.CoreStoredInputs.dailyMetrics(deviceId, from, to) }
            ?: dao.dailyMetricsRange(deviceId, from, to)

    // MARK: - Cross-source resolver (PR#196 , freshest-wins charts/metrics)
    //
    // Product surfaces (Compare/Insights/Stress/Explore/Today) historically read rows under the EXACT
    // requested source, hiding freshly-computed and Apple-compatible data sat under another device id.
    // [resolvedSeries] resolves a metric over an explicit precedence , imported WHOOP wins, NOOP-computed
    // fills the days it doesn't cover, and Apple Health only fills declared-compatible vitals on days
    // neither strap source has. Port of macOS Repository.resolvedSeries / sourceCandidates.

    /**
     * Product-facing daily series for [key] across every COMPATIBLE source, freshest-wins. Use this
     * on surfaces where the user expects the best available signal; use [metricSeries] where one source
     * must be honoured verbatim. Precedence per [sourceCandidates]: imported WHOOP > NOOP-computed >
     * declared-compatible Apple Health. [from]/[to] are YYYY-MM-DD bounds.
     *
     * [strapDeviceId] is the registry's ACTIVE strap id (SPINE / #814) , callers should thread it
     * (`vm.activeStrapId`) rather than lean on the legacy default. [sourceCandidates] unions in the
     * canonical "my-whoop" pair regardless, so history banked before a strap re-add still resolves
     * even from a caller that passes the canonical id (#1008).
     */
    suspend fun resolvedSeries(
        key: String,
        preferredSource: String,
        from: String,
        to: String,
        strapDeviceId: String = "my-whoop",
    ): WhoopRepository.MetricSeriesResolution {
        // The core resolves as Apple's `MetricResolver`; the #1705 one-scale rule below stays on this path too.
        val selected = StoreReader(strapDeviceId).sourceIDs(ReadScope.Imported).first()
        access.coreLaneRead { com.noop.core.CoreResolvedSeries.read(key, preferredSource, from, to, selected.value) }?.let { r ->
            return if (key != "skin_temp") r else {
                val keep = com.noop.analytics.SkinTempDisplay.dominantKind(r.points.map { it.value })
                if (keep == null) r else r.copy(points = r.points.filter { com.noop.analytics.SkinTempDisplay.kind(it.value) == keep })
            }
        }
        val candidates = sourceCandidates(key, preferredSource, selected.value)
        // First candidate wins per day; later candidates only fill days no earlier one covered.
        // #993 exception inside [resolveFirstWins]: a day held only by a WEAK sleep-total (the bare
        // Health Connect aggregate under "my-whoop" , on the reporter's Pixel a constant 450-min
        // bedtime-schedule span) yields to a later candidate's REAL scored night, so Compare / Lab
        // Book / any resolver read agrees with the mergeDaily dashboards instead of re-surfacing the
        // schedule target the merge already rejects.
        val perCandidate = candidates.map { it to resolvedRows(it, from, to) }
        val points = resolveFirstWins(perCandidate)
        // #1705: skin_temp is bimodal — a CSV import writes ABSOLUTE °C into skinTempDevC while the
        // computed pipeline writes a baseline DEVIATION, and the candidate list unions the imported and
        // computed identities, so first-wins can resolve older days to one kind and recent days to the
        // other. Every consumer aggregates these points (Compare's min/max and its min-max chart
        // normalisation, Lab Book), and that is arithmetic across two scales. Reduce to the newest
        // entry's kind HERE, at the one place the candidates are resolved, rather than at each screen.
        if (key == "skin_temp") {
            val keep = com.noop.analytics.SkinTempDisplay.dominantKind(points.map { it.value })
            if (keep != null) {
                return WhoopRepository.MetricSeriesResolution(
                    preferredSource,
                    candidates,
                    points.filter { com.noop.analytics.SkinTempDisplay.kind(it.value) == keep },
                )
            }
        }
        return WhoopRepository.MetricSeriesResolution(preferredSource, candidates, points)
    }

    /**
     * Read one candidate's rows for the window: its metricSeries, plus the matching DailyMetric column
     * for any day the metricSeries doesn't carry (a Bluetooth-only WHOOP 5 user has values in the daily
     * columns but not the long-format series). Ascending by day.
     *
     * The DailyMetric read uses a +1-day upper buffer ([bufferDayAfter]). A night is keyed on its LOCAL
     * WAKE day, so the row backing the SELECTED day's Rest can sort on the day AFTER the caller's `to`
     * (a just-after-midnight wake, or a UTC+ user whose wake-day rolls a calendar day ahead of the
     * requested bound). Without the buffer that banked row was excluded and Today fell back to the latest
     * historical Rest (#614). The buffer only WIDENS the daily read; `byDay`'s metricSeries-first
     * precedence is unchanged, so an imported series point still wins its day.
     */
    private suspend fun resolvedRows(
        candidate: WhoopRepository.MetricSourceCandidate,
        from: String,
        to: String,
    ): List<WhoopRepository.CandidateRow> = withContext(ioDispatcherProvider()) {
        val byDay = LinkedHashMap<String, WhoopRepository.CandidateRow>()
        for (row in dao.metricSeries(candidate.source, candidate.key, from, to)) {
            byDay[row.day] = WhoopRepository.CandidateRow(row.day, row.value)
        }
        // #993: a sleep-total read off a BARE daily aggregate (no efficiency, no stage minutes , the
        // Health Connect "my-whoop" backfill shape, where a stage-less bedtime-SCHEDULE record makes
        // the total a target like the reporter's constant 450 min) is flagged WEAK so a later
        // candidate's real scored night can supersede it in [resolveFirstWins]. metricSeries points
        // and every other daily column stay strong , byte-identical precedence.
        val sleepTotalKey = candidate.key == "sleep_total_min" || candidate.key == "asleep_min"
        // AI-35: a Rest rebuilt from the row uses the night's stored traits (under the candidate's own id).
        val traits = if (candidate.key == "sleep_performance") com.noop.analytics.RestTraitLookup(
            dao.metricSeries(candidate.source, com.noop.analytics.RestTraitLookup.NEED_KEY, "0000-01-01", "9999-12-31")
                .associate { it.day to it.value },
            dao.metricSeries(candidate.source, com.noop.analytics.RestTraitLookup.CONSISTENCY_KEY, "0000-01-01", "9999-12-31")
                .associate { it.day to it.value },
        ) else com.noop.analytics.RestTraitLookup.EMPTY
        for (row in dao.dailyMetricsRange(candidate.source, from, bufferDayAfter(to))) {
            if (!byDay.containsKey(row.day)) {
                dailyColumn(candidate.key, row, traits)?.let {
                    byDay[row.day] = WhoopRepository.CandidateRow(row.day, it, sleepTotalKey && bareSleepAggregate(row))
                }
            }
        }
        byDay.values.sortedBy { it.day }
    }

    /** The "yyyy-MM-dd" day one calendar day AFTER [day], or [day] verbatim when it isn't a parseable
     *  ISO date (e.g. the wide-open "9999-99-99" sentinel Today passes , already past every real day, so
     *  no buffer is needed). The +1-day read buffer in [resolvedRows] so a wake-day-keyed night that sorts
     *  just past the requested upper bound still resolves the selected day (#614). */
    private fun bufferDayAfter(day: String): String =
        runCatching { java.time.LocalDate.parse(day).plusDays(1).toString() }.getOrDefault(day)

    /**
     * A compact snapshot of how much history each source holds, for the Data Sources "Freshness
     * Pipeline" card (PR#196). Counts only , no per-day rows. Port of macOS RepositoryFreshness +
     * Repository.computeFreshness. Covers a wide window (the macOS 4000-day default).
     */
    suspend fun freshness(strapDeviceId: String = "my-whoop"): DataFreshness {
        val to = freshnessDayKey(1)
        val from = freshnessDayKey(-4000)
        val reader = StoreReader(strapDeviceId)
        val importedId = reader.sourceIDs(ReadScope.Imported).first()
        val computedId = reader.sourceIDs(ReadScope.Computed).first()
        val imported = dao.dailyMetricsRange(importedId.value, from, to)
        val computed = dao.dailyMetricsRange(computedId.value, from, to)
        val apple = dao.dailyMetricsRange(WhoopRepository.APPLE_HEALTH_SOURCE, from, to)
        val now = System.currentTimeMillis() / 1000L
        val lo = now - 4000L * 86_400L
        val hi = now + 86_400L
        val importedSleeps = dao.sleepSessions(importedId.value, lo, hi, WhoopRepository.DEFAULT_LIMIT)
        val computedSleeps = dao.sleepSessions(computedId.value, lo, hi, WhoopRepository.DEFAULT_LIMIT)
        val days = (imported + computed + apple).map { it.day }
        return DataFreshness(
            importedDays = imported.size,
            computedDays = computed.size,
            appleDays = apple.size,
            importedSleeps = importedSleeps.size,
            computedSleeps = computedSleeps.size,
            earliestDay = days.minOrNull(),
            latestDay = days.maxOrNull(),
        )
    }

    /** "yyyy-MM-dd" for today offset by [deltaDays], fixed UTC (freshness window bounds). */
    private fun freshnessDayKey(deltaDays: Int): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.add(java.util.Calendar.DAY_OF_YEAR, deltaDays)
        return String.format(
            java.util.Locale.US, "%04d-%02d-%02d",
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
        )
    }

    // MARK: - Flows

    /** Reactive daily metrics (oldest first) for a device. */
    fun daysFlow(deviceId: String): Flow<List<DailyMetric>> = dao.daysFlow(deviceId)

    // MARK: - Frontier / convenience

    suspend fun hrDifferingSeconds(deviceId: String, from: Long, to: Long): Int =
        dao.hrDifferingSeconds(deviceId, from, to)

    suspend fun latestHrSampleTs(deviceId: String): Long? = dao.latestHrSampleTs(deviceId)
    suspend fun latestHr(deviceId: String): HrSample? = dao.latestHr(deviceId)
    suspend fun latestBattery(deviceId: String): BatterySample? = dao.latestBattery(deviceId)


    companion object {
        /**
         * The IMPORTED daily-source ids to read for an [activeDeviceId]: the UNION of the active strap id
         * AND the canonical legacy "my-whoop", active FIRST (so a per-day pick takes the active/live row).
         * SPINE / #814 + HIGH-2. A re-added strap writes live data under its fresh id while the WHOOP-export
     * import path ([com.noop.ingest.WhoopCsvImporter]) keeps writing under the canonical "my-whoop"
     * (never drifting), so reading only the active id orphans the import. A single-WHOOP install resolves
     * to "my-whoop" only ⇒ one id, byte-identical reads. Companion form so [com.noop.ui.FusionDayAdapter]
     * (an object) and the instance reads share ONE definition.
         */
        fun importedSourceIdsFor(activeDeviceId: String): List<String> =
            StoreReader(activeDeviceId).sourceIDs(ReadScope.Imported).map { it.value }

        fun computedSourceIdsFor(activeDeviceId: String): List<String> =
            StoreReader(activeDeviceId).sourceIDs(ReadScope.Computed).map { it.value }

        fun rawWhoopSourceIdsFor(activeDeviceId: String, registeredWhoopIds: List<String>): List<String> =
            StoreReader(activeDeviceId, registeredWhoopIds).sourceIDs(ReadScope.Raw).map { it.value }

        fun motionSourceIdsFor(activeDeviceId: String, sessionOwnerId: String): List<String> =
            StoreReader(activeDeviceId).sourceIDs(ReadScope.Computed, owner = sessionOwnerId).map { it.value }

        /** Pick the winner among per-source LATEST rows ([computedSourceIdsFor] order, active-strap
         *  first): the strictly newest day wins; a shared newest day keeps the FIRST seen (the active
         *  strap) — byte-identical to what `mergeComputedSeriesUnion(...).lastOrNull()` yields on the
         *  full series, computed from one LIMIT-1 row per source instead of materializing the whole
         *  history (perf: the Today/Health latest-value tiles). Pure companion for [ResolverUnionTest]. */
        internal fun latestFromPerSourceLatest(perSource: List<MetricSeriesRow?>): MetricSeriesRow? {
            var best: MetricSeriesRow? = null
            for (row in perSource) {
                if (row == null) continue
                if (best == null || row.day > best.day) best = row   // strictly newer wins; ties keep first (active)
            }
            return best
        }

        /** Merge per-source computed ("-noop") metricSeries rows into one series, DEDUPED per day: the
         *  ACTIVE strap's value wins over the canonical import's on a shared day. [perSource] is in
         *  [computedSourceIdsFor] order (active-strap first), so keeping the FIRST row seen per day
         *  preserves the active value — the same active-first idiom as [dedupSleepBlocks]. Result is
         *  day-sorted ascending. Pure companion for [ResolverUnionTest]. Mirrors the computed-union layer
         *  of Swift Repository.exploreSeries. (#349) */
        internal fun mergeComputedSeriesUnion(perSource: List<List<MetricSeriesRow>>): List<MetricSeriesRow> {
            val byDay = LinkedHashMap<String, MetricSeriesRow>()
            for (rows in perSource) {
                for (row in rows) byDay.putIfAbsent(row.day, row)   // active-first: first seen per day wins
            }
            return byDay.values.sortedBy { it.day }
        }

        /**
         * Candidate (source, key) pairs to try for [key], in precedence order, given the user's
         * [preferredSource]. The strap's real id is [strapDeviceId], so the computed sibling is
         * "$strapDeviceId-noop". Port of macOS Repository.sourceCandidates:
         *  • strap-preferred → [imported strap, computed strap, compatible Apple] (Apple only for
         *    vitals with a declared 1:1 mapping);
         *  • Apple-preferred → [Apple] (+ computed strap ONLY for steps/active_kcal, which the strap
         *    estimates and Apple may not carry);
         *  • any other source → itself only (nutrition/mood are single-source by design).
         */
        internal fun sourceCandidates(
            key: String,
            preferredSource: String,
            strapDeviceId: String,
        ): List<WhoopRepository.MetricSourceCandidate> {
            val reader = StoreReader(strapDeviceId)
            val computed = reader.sourceIDs(ReadScope.Computed)
            fun uniqued(cs: List<WhoopRepository.MetricSourceCandidate>): List<WhoopRepository.MetricSourceCandidate> {
                val seen = LinkedHashSet<WhoopRepository.MetricSourceCandidate>()
                for (c in cs) seen.add(c)
                return seen.toList()
            }
            if (preferredSource == WhoopRepository.WHOOP_SOURCE || preferredSource == strapDeviceId) {
                // Active strap first (live/measured wins per day), then the CANONICAL "my-whoop" import,
                // THEN the computed siblings, so history banked under the canonical id before a re-add
                // still resolves (the #814/#1008 union model) AND imports outrank computed estimates — the
                // documented `imported WHOOP > NOOP-computed` order. The computed sibling used to sit ahead
                // of the canonical import, so after a device re-add (active != canonical) the new strap's
                // computed estimates shadowed richer imported my-whoop history. uniqued() collapses these
                // to one pair per source on a single-device install (active == canonical), so that path
                // stays byte-identical. Apple is the final cross-source fallback. Mirrors Swift
                // Repository.sourceCandidates (ryanbr/noop#241).
                val candidates = (reader.sourceIDs(ReadScope.Imported) + computed).mapTo(mutableListOf()) {
                    WhoopRepository.MetricSourceCandidate(it.value, key)
                }
                appleCompatibleKey(key)?.let {
                    candidates.add(WhoopRepository.MetricSourceCandidate(WhoopRepository.APPLE_HEALTH_SOURCE, it))
                }
                return uniqued(candidates)
            }
            if (preferredSource == WhoopRepository.APPLE_HEALTH_SOURCE) {
                val candidates = mutableListOf(WhoopRepository.MetricSourceCandidate(WhoopRepository.APPLE_HEALTH_SOURCE, key))
                // Health Connect is an Apple-equivalent body-metric source on Android , a real Apple
                // EXPORT still wins per day (it's first), HC fills the rest. This is what makes a
                // Health-Connect-only weight history visible in Compare (#443); HC now emits a "weight"
                // metricSeries under this source from HealthConnectImporter.
                // Not for HRV: Apple's is an SDNN and Health Connect's an RMSSD, and one line never holds both.
                if (key != "hrv") candidates.add(WhoopRepository.MetricSourceCandidate(WhoopRepository.HEALTH_CONNECT_SOURCE, key))
                if (noopComputedCanFillAppleMetric(key)) {
                    candidates.add(WhoopRepository.MetricSourceCandidate(computed.first().value, key))
                }
                return uniqued(candidates)
            }
            return listOf(WhoopRepository.MetricSourceCandidate(preferredSource, key))
        }

        /** The Apple-Health series key carrying the SAME quantity as a WHOOP key; null = no fallback. None for HRV: Apple's is a
         *  watch's SDNN (the core's `AppleHealthDay`). */
        internal fun appleCompatibleKey(key: String): String? = when (key) {
            "rhr" -> "resting_hr"
            "spo2", "resp_rate", "avg_hr", "max_hr", "in_bed_min", "active_kcal" -> key
            "sleep_total_min" -> "asleep_min"
            "sleep_deep_min" -> "deep_min"
            "sleep_rem_min" -> "rem_min"
            "sleep_light_min" -> "core_min"
            else -> null
        }

        /** Whether the NOOP-computed strap source may fill an Apple-preferred metric. Only the two
         *  daily totals the strap genuinely estimates (steps, calories) , never a derived score. */
        private fun noopComputedCanFillAppleMetric(key: String): Boolean = when (key) {
            "steps", "active_kcal" -> true
            else -> false
        }

        /**
         * The DailyMetric column backing a resolver key, for days the metricSeries doesn't cover
         * (strap-only WHOOP 5 users). Also handles the Apple-compatible sleep aliases (asleep_min /
         * deep_min / rem_min / core_min) the resolver may request. Keys with no daily column return
         * null. Mirrors macOS Repository.dailyColumn.
         *
         * `sleep_performance` (the Rest composite, 0–100) is NOT a stored column: IntelligenceEngine
         * persists it as a metricSeries point. But a Bluetooth-only WHOOP 5 user , and, crucially, the
         * SELECTED (just-synced) day before the heavy daily pass has projected the series , has the
         * night's totals banked on the DailyMetric row while the metricSeries point is still missing.
         * Without this case the resolver returned no Rest for that day and Today borrowed the latest
         * historical value (#614). Derive it on the fly from the same banked totals via the single
         * source of truth [com.noop.core.CoreMath.restFromDaily] (the SAME composite the series
         * carries), so the day resolves to its own Rest. Consistency is left to the scorer's neutral
         * default here (the daily row carries no regularity term).
         */
        internal fun dailyColumn(
            key: String, d: DailyMetric, traits: com.noop.analytics.RestTraitLookup,
            restScore: (DailyMetric, com.noop.analytics.RestTraitLookup) -> Double? = com.noop.core.CoreMath::restFromDaily,
        ): Double? = when (key) {
            "recovery" -> d.recovery
            "hrv" -> d.avgHrv
            "rhr", "resting_hr" -> d.restingHr?.toDouble()
            "strain" -> d.strain
            "resp_rate" -> d.respRateBpm
            "spo2" -> d.spo2Pct
            "skin_temp" -> d.skinTempDevC
            "sleep_total_min", "asleep_min" -> d.totalSleepMin
            "sleep_efficiency" -> d.efficiency
            "sleep_deep_min", "deep_min" -> d.deepMin
            "sleep_rem_min", "rem_min" -> d.remMin
            "sleep_light_min", "core_min" -> d.lightMin
            "sleep_performance" -> restScore(d, traits)
            "steps" -> d.steps?.toDouble()
            // AI-35: no calorie column; `activeKcalEst` is the retired Keytel whole-day estimate. Calories
            // resolve through the energy model, as the Energy screen shows them.
            else -> null
        }

        /**
         * #993: whether [d]'s sleep block is a BARE aggregate , a totalSleepMin with NO efficiency and
         * NO stage minutes beside it. That is exactly the shape HealthConnectImporter backfills under
         * "my-whoop" (only the aggregates HC carries; sleep detail columns all null), and on a phone
         * whose OS banks a stage-less bedtime-SCHEDULE SleepSessionRecord the total is the SCHEDULE
         * length (the reporter's constant 450 min), a target rather than measured sleep. Session-grade
         * rows (WHOOP CSV / Xiaomi imports, every strap-computed night) always carry efficiency and/or
         * stages, so they never match. Shared by [mergeDaily] and the cross-source resolver so the two
         * read paths apply ONE definition of "not real scored sleep".
         */
        internal fun bareSleepAggregate(d: DailyMetric): Boolean =
            d.totalSleepMin != null && d.efficiency == null &&
                d.deepMin == null && d.remMin == null && d.lightMin == null

        /**
         * The resolver's per-day merge, pure for JVM tests: first candidate wins per day; later
         * candidates only fill days no earlier one covered , byte-identical to the historical loop ,
         * EXCEPT (#993) a day held only by a WEAK sleep-total (a bare imported aggregate, e.g. the
         * Health Connect 450-min schedule span) is REPLACED by a later candidate's real scored value
         * (the strap-computed night). A weak value with no stronger sibling still shows (an HC-only
         * user keeps their sleep, #983) , never fabricate, never blank.
         */
        internal fun resolveFirstWins(
            perCandidate: List<Pair<WhoopRepository.MetricSourceCandidate, List<WhoopRepository.CandidateRow>>>,
        ): List<WhoopRepository.ResolvedMetricPoint> {
            val byDay = LinkedHashMap<String, WhoopRepository.ResolvedMetricPoint>()
            val weakDays = HashSet<String>()
            for ((candidate, rows) in perCandidate) {
                for (row in rows) {
                    val taken = byDay.containsKey(row.day)
                    if (!taken || (row.day in weakDays && !row.weakSleepTotal)) {
                        byDay[row.day] = WhoopRepository.ResolvedMetricPoint(row.day, row.value, candidate.source, candidate.key)
                        if (row.weakSleepTotal) weakDays.add(row.day) else weakDays.remove(row.day)
                    }
                }
            }
            return byDay.values.sortedBy { it.day }
        }

        /**
         * Collapse the per-day rows of one logical bucket that is physically split across MORE THAN ONE
         * source id into a single row per day, EARLIER list wins the day (SPINE / #814 + HIGH-2). Used to
         * fold the active strap id's rows together with the canonical "my-whoop" rows BEFORE [mergeDaily]:
         * [lists] arrives in precedence order (active id first, canonical second), so a day the re-added
         * strap has LIVE/measured data for wins over the same day in the canonical import, while a day only
         * the canonical import covers is still surfaced (no longer orphaned). Pure + order-stable: the
         * de-dupe is keyed on `day`, and the result is re-sorted oldest-first downstream by [mergeDaily], so
         * input order across lists only decides the per-day winner, never the emitted order. A single-source
         * caller (single-WHOOP install) passes one list and gets it back unchanged.
         */
        internal fun unionByDay(lists: List<List<DailyMetric>>): List<DailyMetric> {
            if (lists.size == 1) return lists[0]
            val byDay = LinkedHashMap<String, DailyMetric>()
            // A day two ids in this bucket both cover is coalesced per COLUMN ([coalesceDay]), not taken
            // whole: the earlier (active) list keeps every column it carries and later lists fill only what
            // it left null. Whole-row first-wins let a hollow row (steps and nothing else) discard a
            // complete one. The later merge bridges data tiers, not two straps.
            for (list in lists) for (d in list) {
                val held = byDay[d.day]
                byDay[d.day] = if (held == null) d else coalesceDay(held, d)
            }
            return byDay.values.toList()
        }

        /**
         * One day held by two source ids in the SAME bucket, folded into [winner]'s row: [winner] keeps
         * every column it carries and [filler] supplies only the ones it left null. "Carries" is NON-NULL,
         * so a measured zero (no steps, no strain) is a value and is never overwritten.
         *
         * Columns that only mean something together are taken as a GROUP, whole and from one row, so a
         * sleep total never sits beside another strap's stage minutes: the sleep block, and the raw red/IR
         * PPG pair. A group moves only when [winner] is null across the WHOLE group. [winner]'s deviceId +
         * day stay, so the folded row keeps the identity the union already gave it. Across-bucket precedence
         * ([mergeDaily]) is untouched.
         * Byte-identical twin of Swift Repository.coalesceDay.
         */
        internal fun coalesceDay(winner: DailyMetric, filler: DailyMetric): DailyMetric {
            val sleepFromFiller = winner.totalSleepMin == null && winner.efficiency == null &&
                winner.deepMin == null && winner.remMin == null && winner.lightMin == null &&
                winner.disturbances == null
            val rawSpo2FromFiller = winner.spo2Red == null && winner.spo2Ir == null
            return winner.copy(
                totalSleepMin = if (sleepFromFiller) filler.totalSleepMin else winner.totalSleepMin,
                efficiency = if (sleepFromFiller) filler.efficiency else winner.efficiency,
                deepMin = if (sleepFromFiller) filler.deepMin else winner.deepMin,
                remMin = if (sleepFromFiller) filler.remMin else winner.remMin,
                lightMin = if (sleepFromFiller) filler.lightMin else winner.lightMin,
                disturbances = if (sleepFromFiller) filler.disturbances else winner.disturbances,
                // Part of the SLEEP GROUP (#1801): it describes how the stage figures above were derived,
                // so it moves with them. `copy()` would leave the WINNER's flag in place while the stages
                // came from the filler — captioning one row's hypnogram with another row's staging.
                sleepHrOnly = if (sleepFromFiller) filler.sleepHrOnly else winner.sleepHrOnly,
                spo2Red = if (rawSpo2FromFiller) filler.spo2Red else winner.spo2Red,
                spo2Ir = if (rawSpo2FromFiller) filler.spo2Ir else winner.spo2Ir,
                // Independent columns: each stands alone, so a plain per-column fill is safe.
                restingHr = winner.restingHr ?: filler.restingHr,
                avgHrv = winner.avgHrv ?: filler.avgHrv,
                avgSdnn = winner.avgSdnn ?: filler.avgSdnn,
                // Strap-only, like raw SpO2: an imported winner carries no absolute skin temp, so
                // take the filler's rather than blank a value the strap did record (#1636).
                skinTempC = winner.skinTempC ?: filler.skinTempC,
                recovery = winner.recovery ?: filler.recovery,
                strain = winner.strain ?: filler.strain,
                exerciseCount = winner.exerciseCount ?: filler.exerciseCount,
                spo2Pct = winner.spo2Pct ?: filler.spo2Pct,
                skinTempDevC = winner.skinTempDevC ?: filler.skinTempDevC,
                respRateBpm = winner.respRateBpm ?: filler.respRateBpm,
                steps = winner.steps ?: filler.steps,
                activeKcalEst = winner.activeKcalEst ?: filler.activeKcalEst,
            )
        }

        /**
         * Merge HR sample lists (the active-id ∪ canonical "my-whoop" union) into one time-ordered
         * stream, deduped by ts with the FIRST list (the active strap) winning on a tie. Kotlin twin of
         * the Swift Repository.hrSamples(from:to:) union body. A single-id read (single-WHOOP install)
         * returns that list untouched, so the union is byte-identical there. (#908 / SPINE #814.)
         */
        internal fun mergeHrByTs(lists: List<List<HrSample>>): List<HrSample> {
            if (lists.size == 1) return lists[0]
            val byTs = LinkedHashMap<Long, HrSample>()
            for (list in lists) for (s in list) byTs.putIfAbsent(s.ts, s)
            return byTs.values.sortedBy { it.ts }
        }

        /** Merge R-R lists with source priority matching [mergeHrByTs]. R-R has multiple legitimate
         * beats at one timestamp, so its identity is the storage key excluding deviceId, not timestamp
         * alone. The first (active) list wins only an exact duplicate. */
        internal fun mergeRrByIdentity(lists: List<List<RrInterval>>): List<RrInterval> {
            if (lists.size == 1) return lists[0]
            data class BeatKey(val ts: Long, val rrMs: Int, val seq: Int)
            val byBeat = LinkedHashMap<BeatKey, RrInterval>()
            for (list in lists) for (beat in list) {
                byBeat.putIfAbsent(BeatKey(beat.ts, beat.rrMs, beat.seq), beat)
            }
            if (byBeat.values.any { it.srcChannel in 5..7 || it.srcChannel == 8 }) {
                // Kotlin's stable sort preserves owner precedence and captured within-second order.
                return byBeat.values.sortedBy { it.ts }
            }
            return byBeat.values.sortedWith(
                compareBy<RrInterval> { it.ts }
                    .thenBy { it.seq }
                    .thenBy { it.rrMs }
                    .thenBy { it.ord },
            )
        }

        /**
         * Merge gravity sample lists into one time-ordered stream, deduped by timestamp with the FIRST
         * list (the active strap) winning on a tie. A single-id read is returned unchanged, matching the
         * pre-union path and [mergeHrByTs].
         */
        internal fun mergeGravityByTs(lists: List<List<GravitySample>>): List<GravitySample> {
            if (lists.size == 1) return lists[0]
            val byTs = LinkedHashMap<Long, GravitySample>()
            for (list in lists) for (s in list) byTs.putIfAbsent(s.ts, s)
            return byTs.values.sortedBy { it.ts }
        }

        /**
         * Merge HR bucket lists (the active-id ∪ canonical union) into one time-ordered stream, deduped
         * by bucket start with the FIRST list (the active strap) winning on a tie. Kotlin twin of the
         * Swift Repository.hrBuckets(from:to:) union body. Single-id ⇒ byte-identical. (#908 / SPINE #814.)
         */
        internal fun mergeHrBucketsByStart(lists: List<List<HrBucket>>): List<HrBucket> {
            if (lists.size == 1) return lists[0]
            val byStart = LinkedHashMap<Long, HrBucket>()
            for (list in lists) for (b in list) byStart.putIfAbsent(b.bucket, b)
            return byStart.values.sortedBy { it.bucket }
        }

        /**
         * Pure pick of the latest classed @63 activity across the union's per-id step-sample lists: the
         * non-null [com.noop.data.StepSample.activityClass] on the greatest-ts sample, resolving a ts tie in
         * favour of the FIRST list (the active strap, mirroring the union's active-wins rule). Kotlin twin of
         * the Swift Repository.latestActivityClass. A single non-empty list reduces to "last non-null class in
         * that list"; an empty union returns null (no icon). (#908 family / #316.)
         */
        internal fun latestActivityClass(lists: List<List<StepSample>>): Int? {
            var bestTs = Long.MIN_VALUE
            var bestClass: Int? = null
            for (list in lists) for (s in list) {
                // Strict > keeps the FIRST list's sample on an exact ts tie: earlier lists are scanned first,
                // so a later list's equal-ts sample never overwrites the active strap's.
                if (s.activityClass != null && s.ts > bestTs) {
                    bestTs = s.ts
                    bestClass = s.activityClass
                }
            }
            return bestClass
        }

        /**
         * Imported daily rows win per day; computed rows fill the days the import doesn't
         * cover. Returns oldest→newest by day string (lexicographic = chronological for
         * YYYY-MM-DD). Port of macOS Repository.mergeDaily.
         *
         * H5 (#509): a day in [userEditedDays] is one the user hand-edited the sleep of. For those days
         * the COMPUTED row's SLEEP fields (the edit) take precedence over the import , otherwise a
         * re-imported WHOOP/Apple night would silently mask the correction. Non-sleep fields still follow
         * the imports-win merge, and every NON-edited day is unchanged (the default empty set).
         *
         * #993: an imported row whose sleep block is a BARE aggregate (totalSleepMin with no efficiency
         * and no stage minutes , the Health Connect "my-whoop" backfill shape) never overrides a night
         * the strap actually scored: the computed row's WHOLE sleep block wins for that day. Keeps a
         * bedtime-SCHEDULE span (a constant 450 min target on the reporter's Pixel) out of every sleep
         * surface while a session-grade import (WHOOP CSV / Xiaomi) still wins exactly as before.
         */
        internal fun mergeDaily(
            imported: List<DailyMetric>,
            computed: List<DailyMetric>,
            userEditedDays: Set<String> = emptySet(),
        ): List<DailyMetric> {
            val byDay = LinkedHashMap<String, DailyMetric>()
            // Never let a computed percentage acquire the import's provenance in the merge below.
            for (d in computed) {
                byDay[d.day] = if (d.spo2Pct == null) d else d.copy(spo2Pct = null)
            }
            // Import overwrites, so a real WHOOP import always wins, but coalesce the strap-only
            // on-device metrics (steps / calories / RSA resp) from the computed row, since importers
            // (esp. Health Connect) write a "my-whoop" daily row with those columns null and would
            // otherwise blank them on days the import also covers. (#78)
            for (d in imported) {
                val c = byDay[d.day]
                // Per-FIELD coalesce: the imported row wins for every column it actually has, but any
                // column it leaves null is gap-filled from the computed row. A real WHOOP import has
                // its scores/stages set, so "d.x ?: c.x" is a no-op there. A Health Connect import,
                // though, writes a "my-whoop" row with recovery/strain/sleep-stages NULL , without this
                // it would BLANK a strap-computed day (and a stale one already written stays blanked).
                // Coalescing every nullable field both prevents that and HEALS days already shadowed. (#112)
                val merged = if (c == null) d else d.copy(
                    totalSleepMin = d.totalSleepMin ?: c.totalSleepMin,
                    efficiency = d.efficiency ?: c.efficiency,
                    deepMin = d.deepMin ?: c.deepMin,
                    remMin = d.remMin ?: c.remMin,
                    lightMin = d.lightMin ?: c.lightMin,
                    disturbances = d.disturbances ?: c.disturbances,
                    restingHr = d.restingHr ?: c.restingHr,
                    avgHrv = d.avgHrv ?: c.avgHrv,
                    avgSdnn = d.avgSdnn ?: c.avgSdnn,
                    skinTempC = d.skinTempC ?: c.skinTempC,
                    recovery = d.recovery ?: c.recovery,
                    strain = d.strain ?: c.strain,
                    exerciseCount = d.exerciseCount ?: c.exerciseCount,
                    skinTempDevC = d.skinTempDevC ?: c.skinTempDevC,
                    respRateBpm = d.respRateBpm ?: c.respRateBpm,
                    steps = d.steps ?: c.steps,
                    activeKcalEst = d.activeKcalEst ?: c.activeKcalEst,
                    // Raw SpO2 is on-device only (imports never carry it), so the imported row's null
                    // is backfilled from the computed row — otherwise the nightly means would be lost. (#93)
                    spo2Red = d.spo2Red ?: c.spo2Red,
                    spo2Ir = d.spo2Ir ?: c.spo2Ir,
                )
                // #993: a BARE imported sleep total must never override a night the strap actually
                // scored. HealthConnectImporter backfills a "my-whoop" daily row carrying ONLY
                // totalSleepMin (efficiency / deep / rem / light all null , see its DailyMetric
                // construction), and on a phone whose OS banks a bedtime-SCHEDULE SleepSessionRecord
                // (stage-less, so the importer falls back to the raw session span) that total is the
                // SCHEDULE length , the reporter's Pixel wrote a constant 450 min (= the 23:00-06:30
                // default), a TARGET, not measured sleep. The on-open HC auto-sync races the analyze
                // pass (the fresh day has no computed row yet, so the importer's coveredDays guard
                // misses it), and once the 450 landed, the imports-win coalesce above kept it forever:
                // every surface read 7h30, the SleepScreen need floor (450) then made debt 0 and
                // hours-vs-need 100, while the session rows underneath stayed correct. The per-field
                // coalesce could even emit an internally INCONSISTENT row (import's total beside the
                // computed row's stage minutes). Rule: sleep DURATION figures must come from actually
                // scored sleep , when the import's sleep block is a bare aggregate (no efficiency and
                // no stage minutes beside the total) and the computed row scored a real night, the
                // WHOLE sleep block comes from the computed row. A session-grade import (WHOOP CSV /
                // Xiaomi rows always carry efficiency and stages) still wins unchanged, and an
                // HC-only user (no computed night) keeps their bare total (#983). Healing, not just
                // preventing: this is the read-side rollup, so days already shadowed come back right.
                // No Swift twin needed: only Android's HC importer backfills under the strap source
                // (iOS Apple Health rows live under "apple-health" and never enter this bucket).
                // [bareSleepAggregate] is the ONE shared definition (the resolver applies it too).
                val bareImportedSleepTotal = bareSleepAggregate(d)
                // H5: on an edited day, the computed (edit-derived) SLEEP fields win over the import.
                // #993 vs #547 reconciliation: a bare import is only demoted when the computed row is a
                // REAL scored night (non-bare). A bare-vs-bare day keeps imports-win, that is the #547
                // guarantee (Apple's asleep 414 must correct a stage-less computed 721 in-bed total).
                byDay[d.day] = if (c != null &&
                    (d.day in userEditedDays ||
                        (bareImportedSleepTotal && c.totalSleepMin != null && !bareSleepAggregate(c)))
                ) {
                    merged.copy(
                        totalSleepMin = c.totalSleepMin,
                        efficiency = c.efficiency,
                        deepMin = c.deepMin,
                        remMin = c.remMin,
                        lightMin = c.lightMin,
                        disturbances = c.disturbances,
                    )
                } else {
                    merged
                }
            }
            return byDay.values.sortedBy { it.day }
        }

        internal fun mergeActivityFileSteps(
            base: List<DailyMetric>,
            activityFile: List<DailyMetric>,
        ): List<DailyMetric> {
            if (activityFile.isEmpty()) return base
            val byDay = LinkedHashMap<String, DailyMetric>()
            for (row in base) byDay[row.day] = row
            for (row in activityFile) {
                val steps = row.steps ?: continue
                if (steps <= 0) continue
                val existing = byDay[row.day]
                byDay[row.day] = if (existing == null) row else if (existing.steps == null) {
                    existing.copy(steps = steps)
                } else {
                    existing
                }
            }
            return byDay.values.sortedBy { it.day }
        }

    }
}

private enum class ReadScope { Imported, Raw, Computed }

/** Ordered read namespaces for the Android storage projections. Follows StrandCore StoreReader.
 * Only explicit raw unions include the registry. Write identities never pass through normalization. */
private class StoreReader(private val active: String, private val registered: List<String> = emptyList()) {
    fun sourceIDs(scope: ReadScope, owner: String? = null): List<DeviceId> {
        val canonical = DeviceId(WhoopRepository.WHOOP_SOURCE)
        val ordered = linkedSetOf<DeviceId>()
        if (scope == ReadScope.Computed && owner != null) physical(owner)?.let(ordered::add)
        physical(active)?.let(ordered::add)
        if (scope != ReadScope.Imported) {
            for (raw in registered) physical(raw)?.takeUnless { it == canonical }?.let(ordered::add)
        }
        ordered.add(canonical)
        return if (scope == ReadScope.Computed) ordered.map { DeviceId(it.value + "-noop") } else ordered.toList()
    }

    private fun physical(raw: String): DeviceId? {
        var id = raw.trim()
        while (id.endsWith("-noop") && id.length > 5) id = id.dropLast(5)
        if (id.isBlank() || id != id.trim() || id.any { it.code < 32 || it.code == 127 }) return null
        return DeviceId(id)
    }
}
