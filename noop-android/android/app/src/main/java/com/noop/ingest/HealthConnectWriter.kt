package com.noop.ingest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import com.noop.core.CoreRead
import com.noop.core.requireStore
import com.noop.data.SleepSession
import com.noop.data.DailyMetric
import com.noop.data.MetricSeriesRow
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import com.noop.location.RoutePoint
import com.noop.location.RoutePointStore
import com.noop.prefs.NoopPrefs
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.reflect.KClass
import com.noop.core.runCatchingCancellable

/** PII-safe category of a Health Connect writeback failure — a coarse reason, never a raw message. */
enum class WritebackFailure { PERMISSION_DENIED, REMOTE_ERROR }

/**
 * Outcome of a writeback attempt (#660): how many records landed, plus any per-concern failure
 * categories and PII-safe exception/SDK-frame diagnostics (`RC-H4.1a`). Lets callers/UI distinguish
 * "wrote 0 because nothing changed" from "wrote 0 because the write FAILED".
 */
data class WritebackResult(
    val written: Int,
    val failures: List<WritebackFailure>,
    val dailyFullWrite: Boolean = false,
    val corePlanUsed: Boolean = true,
    val failureDetails: List<String> = emptyList(),
    /** Non-zero when nothing was attempted because an earlier quota or transient failure is still backing off. */
    val deferredUntilMs: Long = 0L,
) {
    val ok: Boolean get() = failures.isEmpty()

    /** PII-safe status code persisted for the UI — a permission failure outranks a generic one, since it
     *  needs a distinct "re-grant" action. Pure/testable; must equal the `NoopPrefs.HC_WB_*` constants. */
    val statusCode: String get() = when {
        WritebackFailure.PERMISSION_DENIED in failures -> "PERMISSION_DENIED"
        failures.isNotEmpty() -> "REMOTE_ERROR"
        else -> "OK"
    }

    companion object {
        /** HC unavailable / nothing attempted — benign, not a failure. */
        val UNAVAILABLE = WritebackResult(0, emptyList())
    }
}

/** Map a thrown write error to a PII-safe category; rethrow coroutine cancellation (never a "failure"). */
private fun Throwable.writebackCategory(): WritebackFailure {
    if (this is kotlin.coroutines.cancellation.CancellationException) throw this
    return if (this is SecurityException) WritebackFailure.PERMISSION_DENIED else WritebackFailure.REMOTE_ERROR
}

/**
 * Format a PII-safe diagnostic string naming the concern, exception class, and first Health Connect
 * SDK stack frame — never the raw exception message (matches `HealthConnectImporter.kt:1183-1188`).
 */
internal fun formatWritebackFailureDetail(concern: String, t: Throwable): String {
    val frame = t.stackTrace.firstOrNull {
        it.className.startsWith("androidx.health.connect.") || it.className.startsWith("android.health.connect.")
    }
    val location = frame?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: "unavailable"
    return "$concern: ${t.javaClass.name} sdkFrame=$location"
}

/**
 * OPT-IN writeback: pushes NOOP's on-device computed nightly metrics (resting HR, HRV RMSSD,
 * respiratory rate) INTO Health Connect. The strap does not supply calibrated blood oxygen.
 * Inverse of [HealthConnectImporter]; default OFF (NoopPrefs.hcWriteback), toggled in Data Sources.
 *
 * Two deliberate scope limits:
 *  - **Computed days only** (`repo.days(computedDeviceId)`) — never imported ones. Echoing imported
 *    WHOOP-export or Health-Connect-sourced rows back into HC would duplicate another app's data
 *    (or loop our own import). What NOOP computed from the strap is genuinely ours to contribute.
 *  - **Idempotent by clientRecordId** (`noop-<metric>-<day>`): Health Connect does NOT auto-dedupe
 *    on re-insert the way HealthKit does — without a client id every 15-min recompute would stack
 *    duplicates. With it, HC upserts: same id + higher [Metadata.clientRecordVersion] replaces, so
 *    we stamp the version with the write time and the latest computation always wins.
 */
object HealthConnectWriter {

    /** How far back to write. Recomputation only ever touches recent nights; 60 days is generous. */
    private const val WINDOW_DAYS = 60L

    /** Health Connect SDK (`connect-client`) domain bounds; out-of-range metrics are skipped
     *  individually instead of aborting the whole batch with `IllegalArgumentException` (`RC-H4.1a`). */
    internal const val RHR_MIN_BPM = 1
    internal const val RHR_MAX_BPM = 300
    internal const val HRV_MIN_MS = 1.0
    internal const val HRV_MAX_MS = 200.0
    internal const val RESP_MIN_BPM = 0.0
    internal const val RESP_MAX_BPM = 1000.0
    internal const val VO2MAX_MAX = 100.0

    /** [metric] says which records go in one insert: those of one kind, so one permission decides over it. */
    internal data class PlannedRecord(
        val metric: String,
        val entry: HealthExportLedger.Entry,
        val build: (revision: Long) -> Record,
    )

    private fun permissionsFor(vararg records: KClass<out Record>): Set<String> =
        records.map { HealthPermission.getWritePermission(it) }.toSet()

    /**
     * What [write] and [writeExercise] need, by what it is about. **Every insert has records of one kind, so it needs one permission,
     * and one that is not allowed costs only its own kind.** [HealthConnectSaves] tells from that what goes out.
     */
    internal val RECOVERY_PERMISSIONS: Set<String> = permissionsFor(
        RestingHeartRateRecord::class, HeartRateVariabilityRmssdRecord::class, RespiratoryRateRecord::class, HeartRateRecord::class,
    )
    internal val SLEEP_PERMISSIONS: Set<String> = permissionsFor(SleepSessionRecord::class)

    /** A workout. Its distance goes after it and never without it, see [EXERCISE_PERMISSIONS]. */
    internal val WORKOUT_PERMISSION: String = HealthPermission.getWritePermission(ExerciseSessionRecord::class)

    /** The write-permission strings the UI must request before calling [write]. */
    val PERMISSIONS: Set<String> = RECOVERY_PERMISSIONS + SLEEP_PERMISSIONS

    /**
     * #1677: exports are serialized. Three callers can start one - the post-sync hook in WhoopBleClient
     * and two in AppViewModel - with no uniqueness guard between them, so two could previously overlap on
     * the same external store. That is newly consequential now the writer keeps a ledger: both would read
     * the same `previous`, both would write their own result, and the loser's carried-forward retractions
     * would be forgotten, orphaning exactly the records this change exists to retract. Serializing also
     * stops two exports doing the same insert work twice.
     */
    private val exportMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Write the last [WINDOW_DAYS] of computed metrics. Returns a [WritebackResult] — the record
     * count PLUS any per-concern failure categories, so a revoked permission no longer looks like a
     * benign "wrote 0" (#660). Persists the outcome via [recordStatus] for the Data Sources UI.
     * Assumes [PERMISSIONS] are granted (HC throws SecurityException otherwise — caught + categorized).
     *
     * [deviceId] must be the registry's ACTIVE strap id (SPINE / #814): a wizard-paired strap banks
     * rows under `whoop-<address>`, so a hardcoded legacy "my-whoop" id reads empty tables and
     * exports nothing.
     */
    /** Unconditionally hops off the caller's dispatcher onto `Dispatchers.IO` under [exportMutex]
     *  so synchronous `HealthExportLedger` / `CoreRuntime.call` SQLite writes can never block Main. */
    internal suspend fun <T> runWriteOffMain(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { exportMutex.withLock { block() } }

    suspend fun write(
        context: Context,
        repo: WhoopRepository,
        deviceId: String,
        everything: Boolean = false,
    ): WritebackResult =
        runWriteOffMain { writeLocked(context, repo, deviceId, everything) }

    private suspend fun writeLocked(
        context: Context,
        repo: WhoopRepository,
        deviceId: String,
        everything: Boolean,
    ): WritebackResult {
        val nowMs = System.currentTimeMillis()
        // A6: after a quota or transient failure, routine exports wait out a growing backoff instead of hitting
        // Health Connect on every sync. Not recorded as a new status: the last real outcome stays on screen. An
        // explicit write (`everything`) is the wearer asking now, so it goes through. Checked first: a deferred
        // export touches neither Health Connect nor the database.
        val backoff = HealthExportLedger.loadBackoff(context)
        if (!everything && backoff.deferred(nowMs)) {
            return WritebackResult(0, listOf(WritebackFailure.REMOTE_ERROR), deferredUntilMs = backoff.untilMs)
        }
        if (HealthConnectImporter.sdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) return WritebackResult.UNAVAILABLE

        val dailyFullWrite = !everything && HealthExportLedger.fullWriteDue(NoopPrefs.hcFullWriteAtMs(context), nowMs)
        val forceAll = everything || dailyFullWrite

        // Guard the pre-insert work (client acquisition + the day read) the same way the concern inserts
        // below are guarded, so a provider race or DB error can't throw PAST recordStatus and leave the
        // UI showing a stale "OK" while sharing is actually broken (#660). Cancellation still propagates.
        val (client, days) = runCatchingCancellable {
            val c = HealthConnectImporter.client(context)
            val cutoff = LocalDate.now().minusDays(WINDOW_DAYS).toString()
            c to repo.days(repo.computedDeviceId(deviceId)).filter { it.day >= cutoff }
        }.getOrElse { t ->
            val cat = t.writebackCategory()
            val kind = HealthExportLedger.classify(t)
            val detail = formatWritebackFailureDetail("setup", t) + " kind=${kind.name.lowercase()}"
            Log.w("HealthConnect", "writeback failed ($detail)")
            HealthExportLedger.saveBackoff(context, HealthExportLedger.nextBackoff(backoff, listOf(kind), nowMs))
            val result = WritebackResult(
                written = 0,
                failures = listOf(cat),
                dailyFullWrite = dailyFullWrite,
                failureDetails = listOf(detail),
            )
            recordStatus(context, result)
            return result
        }

        val zone = ZoneId.systemDefault()
        // Seconds-scale version floor matching Health Connect `clientRecordVersion` units (`ed6693fa0`).
        val version = nowMs / 1000L

        // The nightly vitals are stamped inside the night they describe: the midpoint of that day's longest bridged
        // night, from the same plan the sleep write exports. A day without a night keeps local noon. A failed read
        // only costs the in-night stamp.
        val nowSec = nowMs / 1000L
        val sleepPlan = runCatchingCancellable {
            val floor = nowSec - WINDOW_DAYS * 86_400
            val sessions = repo.sleepSessionsMerged(deviceId, from = floor, to = nowSec)
            val nights = if (sessions.any { it.deviceId.endsWith("-noop") }) {
                CoreRead.nightsResult(floor, nowSec).toBridgeResult().requireStore().orEmpty()
            } else emptyList()
            val offset = zone.rules.getOffset(Instant.ofEpochSecond(nowSec)).totalSeconds.toLong()
            HealthExportPlan.sleepSessions(sleepInputs(sessions, nights), nowSec, offset)
        }
        val vitalsAt = HealthExportPlan.vitalsInstantByDay(sleepPlan.getOrDefault(emptyList())) {
            Instant.ofEpochSecond(it).atZone(zone).toLocalDate().toString()
        }

        val vitalCandidates = buildDailyVitalCandidates(days, vitalsAt, zone)

        // NOTE: steps + active-calories are deliberately NOT written back (#528, re-cut in R5 §6.1). NOOP's strap
        // step/kcal figures are estimates, and the phone pedometer / a watch already feed Health Connect the
        // authoritative values; a wake-to-wake step total also isn't a midnight-to-midnight StepsRecord. iOS (#249)
        // excludes them for the same reason. The unique strap signals (vitals, HR, sleep, workouts) are written below.

        // Each export concern inserts independently so a failure in one — e.g. a revoked per-type WRITE
        // permission — can't suppress the others. Failures are CATEGORIZED (PII-safe, never raw messages)
        // and folded into the result instead of collapsing to a silent 0, so the UI can surface them (#660).
        var total = 0
        var corePlanUsed = true
        val failures = mutableListOf<WritebackFailure>()
        val failureDetails = mutableListOf<String>()
        val kinds = mutableListOf<HealthExportLedger.ErrorKind>()

        fun noteFailure(concern: String, t: Throwable) {
            val cat = t.writebackCategory()
            val kind = HealthExportLedger.classify(t)
            val detail = formatWritebackFailureDetail(concern, t) + " kind=${kind.name.lowercase()}"
            Log.w("HealthConnect", "writeback failed ($detail)")
            failures += cat
            failureDetails += detail
            kinds += kind
        }

        // One insert for each vital. Together, one that is not allowed would hold back the others.
        for ((metric, candidates) in vitalCandidates.groupBy { it.metric }) {
            runCatchingCancellable {
                val planned = HealthExportLedger.plan(candidates.map { it.entry }, versionFloorSec = version)
                if (planned == null) corePlanUsed = false
                val byId = candidates.associateBy { it.entry.id }
                val selected = HealthExportLedger.selectForWrite(
                    entries = candidates.map { it.entry },
                    planned = planned,
                    fallbackVersionSec = version,
                    forceAll = forceAll,
                )
                if (selected.isEmpty()) 0 else {
                    val records = selected.mapNotNull { (entry, plan) -> byId[entry.id]?.build?.invoke(plan.revision) }
                    val inserted = insertChunked(client, records)
                    if (planned != null) HealthExportLedger.commit(selected.map { it.second })
                    inserted
                }
            }.fold({ total += it }, { noteFailure("vitals $metric", it) })
        }
        runCatchingCancellable { writeHeartRate(client, context, repo, deviceId, version) }
            .fold({ total += it }, { noteFailure("heartRate", it) })
        runCatchingCancellable {
            writeSleep(client, context, sleepPlan.getOrThrow(), deviceId, nowSec, forceAll = forceAll) { corePlanUsed = false }
        }.fold({ total += it }, { noteFailure("sleep", it) })
        // #1525: separate attempt on purpose, as each vital above: an ungranted VO2 max permission costs only VO2 max.
        runCatchingCancellable {
            writeVo2Max(client, repo, deviceId, version, forceAll = forceAll) { corePlanUsed = false }
        }.fold({ total += it }, { noteFailure("vo2max", it) })

        HealthExportLedger.saveBackoff(context, HealthExportLedger.nextBackoff(backoff, kinds, nowMs))
        if (forceAll && failures.isEmpty()) {
            NoopPrefs.setHcFullWriteAtMs(context, nowMs)
        }
        val result = WritebackResult(
            written = total,
            failures = failures.distinct(),
            dailyFullWrite = dailyFullWrite,
            corePlanUsed = corePlanUsed,
            failureDetails = failureDetails,
        )
        recordStatus(context, result)
        return result
    }

    /**
     * Pure: build in-range daily vital candidates (`rhr`, `hrv`, `resp`) with stable
     * fingerprints. Metrics outside Health Connect SDK bounds are skipped individually so one bad
     * value never aborts valid siblings in the same batch (`RC-H4.1a`).
     */
    internal fun buildDailyVitalCandidates(
        days: List<DailyMetric>,
        vitalsAt: Map<String, Long>,
        zone: ZoneId,
    ): List<PlannedRecord> {
        val out = ArrayList<PlannedRecord>()
        for (d in days) {
            // Noon local on the metric's day when it has no night: an unambiguous, stable instant for a daily
            // summary (midnight would straddle the previous night across DST shifts).
            val date = runCatching { LocalDate.parse(d.day) }.getOrNull() ?: continue
            val noon = date.atTime(LocalTime.NOON).atZone(zone)
            val instant: Instant = vitalsAt[d.day]?.let { Instant.ofEpochSecond(it) } ?: noon.toInstant()
            val instantSec = instant.epochSecond
            val offset = zone.rules.getOffset(instant)

            d.restingHr?.let { bpm ->
                if (bpm in RHR_MIN_BPM..RHR_MAX_BPM) {
                    val id = "noop-rhr-${d.day}"
                    out.add(PlannedRecord(
                        metric = "rhr",
                        entry = HealthExportLedger.Entry(id, HealthExportLedger.rhrFingerprint(d.day, instantSec, bpm)),
                        build = { rev ->
                            RestingHeartRateRecord(
                                time = instant, zoneOffset = offset, beatsPerMinute = bpm.toLong(),
                                metadata = meta("rhr", d.day, rev),
                            )
                        },
                    ))
                }
            }
            d.avgHrv?.let { hrv ->
                if (hrv.isFinite() && hrv in HRV_MIN_MS..HRV_MAX_MS) {
                    val id = "noop-hrv-${d.day}"
                    out.add(PlannedRecord(
                        metric = "hrv",
                        entry = HealthExportLedger.Entry(id, HealthExportLedger.vitalFingerprint("hrv", d.day, instantSec, hrv)),
                        build = { rev ->
                            HeartRateVariabilityRmssdRecord(
                                time = instant, zoneOffset = offset, heartRateVariabilityMillis = hrv,
                                metadata = meta("hrv", d.day, rev),
                            )
                        },
                    ))
                }
            }
            d.respRateBpm?.let { resp ->
                if (resp.isFinite() && resp in RESP_MIN_BPM..RESP_MAX_BPM) {
                    val id = "noop-resp-${d.day}"
                    out.add(PlannedRecord(
                        metric = "resp",
                        entry = HealthExportLedger.Entry(id, HealthExportLedger.vitalFingerprint("resp", d.day, instantSec, resp)),
                        build = { rev ->
                            RespiratoryRateRecord(
                                time = instant, zoneOffset = offset, rate = resp,
                                metadata = meta("resp", d.day, rev),
                            )
                        },
                    ))
                }
            }
        }
        return out
    }

    /** Pure convenience wrapper for tests verifying SDK range guards without a Health Connect client. */
    internal fun buildDailyVitalRecords(
        days: List<DailyMetric>,
        vitalsAt: Map<String, Long>,
        version: Long,
        zone: ZoneId,
    ): List<Record> = buildDailyVitalCandidates(days, vitalsAt, zone).map { it.build(version) }

    /** Persist the last writeback outcome (PII-safe category + count + time) for the Data Sources UI (#660). */
    private fun recordStatus(context: Context, result: WritebackResult) {
        NoopPrefs.setHcWritebackStatus(context, result.statusCode, result.written, System.currentTimeMillis())
    }

    private fun meta(metric: String, day: String, version: Long) = Metadata(
        clientRecordId = "noop-$metric-$day",
        clientRecordVersion = version,
    )

    /** Health Connect caps records per insert call; insert in batches to stay well under it. */
    private suspend fun insertChunked(client: HealthConnectClient, records: List<Record>, batch: Int = 1000): Int {
        var n = 0
        records.chunked(batch).forEach { client.insertRecords(it); n += it.size }
        return n
    }

    /**
     * #528 — export NOOP's heart-rate samples (raw [deviceId], not computed) above the persisted
     * frontier. Inside workout/sleep windows the series is kept at full resolution; elsewhere it is
     * decimated to ~1 sample / 30 s so a continuous day doesn't flood Health Connect. The frontier
     * (a single epoch-second cursor in [NoopPrefs]) advances past every sample seen, so each 15-min
     * writeback only emits NEW samples and decimated-away points are never reconsidered.
     */
    private suspend fun writeHeartRate(client: HealthConnectClient, context: Context, repo: WhoopRepository, deviceId: String, version: Long): Int {
        val now = System.currentTimeMillis() / 1000
        val floor = now - WINDOW_DAYS * 86_400
        val frontier = maxOf(NoopPrefs.hcHrFrontier(context), floor)

        val samples = repo.hrSamplesForDevice(deviceId, from = frontier + 1, to = now, limit = 200_000)
            .map { HealthExportPlan.HrPoint(it.ts, it.bpm) }
        if (samples.isEmpty()) return 0

        // Workout + sleep windows where the full-resolution series matters; everything else decimates.
        val windows = buildList {
            repo.workouts(deviceId, frontier, now).forEach { add(HealthExportPlan.Window(it.startTs, it.endTs)) }
            repo.sleepSessionsForDevice(deviceId, frontier, now).forEach { add(HealthExportPlan.Window(it.startTs, it.endTs)) }
        }

        val plan = HealthExportPlan.heartRate(samples, windows, frontier)
        if (plan.chunks.isEmpty()) {
            if (plan.newFrontierSec > frontier) NoopPrefs.setHcHrFrontier(context, plan.newFrontierSec)
            return 0
        }

        val zone = ZoneId.systemDefault()
        val records = plan.chunks.map { c ->
            val startTs = c.startSec
            val endTs = if (c.endSec > c.startSec) c.endSec else c.startSec + 1 // HC needs end > start
            val start = Instant.ofEpochSecond(startTs)
            val end = Instant.ofEpochSecond(endTs)
            HeartRateRecord(
                startTime = start, startZoneOffset = zone.rules.getOffset(start),
                endTime = end, endZoneOffset = zone.rules.getOffset(end),
                samples = c.points.map {
                    HeartRateRecord.Sample(time = Instant.ofEpochSecond(it.tsSec), beatsPerMinute = it.bpm.toLong())
                },
                metadata = Metadata(clientRecordId = c.clientId, clientRecordVersion = version),
            )
        }
        val n = insertChunked(client, records)
        NoopPrefs.setHcHrFrontier(context, plan.newFrontierSec)
        return n
    }

    /** A computed gap needs positive evidence of wake from the same core night and edited block.
     * An unscored interval, missing projection or different strap must never create a wake stage.
     * Imported sessions have no strap coverage to subtract, as in StoreReader.unreadParts. */
    internal fun sleepInputs(
        sessions: List<SleepSession>,
        nights: List<CoreRead.Night>,
    ): List<HealthExportPlan.SleepInput> = sessions.map { row ->
        val onset = row.effectiveStartTs
        val unread = if (!row.deviceId.endsWith("-noop")) emptyList() else {
            val previous = sessions.asSequence().filter { it.effectiveStartTs < it.endTs && it.endTs <= onset }
                .maxByOrNull { it.endTs }
            fun CoreRead.Night.containsBlock(session: SleepSession) = actionBlocks.any {
                it.detectedStartTs == session.startTs && it.startTs == session.effectiveStartTs && it.endTs == session.endTs
            }
            val night = nights.singleOrNull {
                previous != null && previous.deviceId == row.deviceId && it.nightRef?.ownerId == row.deviceId &&
                    it.containsBlock(previous) && it.containsBlock(row)
            }
            val measuredWake = night?.stages.orEmpty().filter { it.stage == "wake" || it.stage == "awake" }
                .map { it.start until it.end }
            HealthExportPlan.readParts((previous?.endTs ?: onset) until onset, measuredWake)
        }
        HealthExportPlan.SleepInput(row.startTs, onset, row.endTs, row.stagesJSON, unreadBefore = unread)
    }

    /**
     * #528 — export finalized sleep sessions with the detailed stage timeline NOOP computed. Uses the
     * MERGED view (imported wins, on-device-computed gap-fills) so a
     * strap-only user's locally-computed nights (stored under the "-noop" computed id) are included.
     * #364 — fragments are grouped into BRIDGED NIGHTS (the same #561 bridge the daily totals score
     * with), so a night split by a brief mid-night wake exports as ONE record with measured wake
     * between blocks; the clientRecordId keys off the group's earliest fragment's immutable detected startTs,
     * and the absorbed fragments' old per-fragment records are DELETED (HC upserts by id but never
     * removes an id we stop writing).
     */
    private suspend fun writeSleep(
        client: HealthConnectClient,
        context: Context,
        plans: List<HealthExportPlan.SleepPlan>,
        deviceId: String,
        now: Long,
        forceAll: Boolean,
        onCorePlanUnavailable: () -> Unit,
    ): Int {
        val floor = now - WINDOW_DAYS * 86_400
        // Deliberately BEFORE the ledger below. "No plans" is not the same statement as "the user has no
        // sleep": a read that came back empty for any reason would, with retraction enabled, delete every
        // night this window covers. Saying nothing is the recoverable failure; deleting is not.
        if (plans.isEmpty()) return 0

        // Clear absorbed fragments' old records BEFORE the merged upsert, so a night previously
        // exported as two entries never lingers as one merged + one stale fragment. (#364)
        val absorbed = plans.flatMap { it.absorbedClientIds }
        // #1677: and the ids we wrote on a PREVIOUS export that this one no longer produces. `absorbed`
        // cannot cover those: it is derived from sleepSession rows still in the database, and the
        // #1248/#1284 heal deletes a stale row the moment a fuller copy of that night wins. A record
        // exported mid-sync under the partial night's start then had nothing left pointing at it, so no
        // later export could correct or remove it — the permanent wrong duration #1677 describes.
        // Scoped to this export's own window by `staleClientIds`, so a night that merely aged out is
        // never retracted.
        val currentIds = plans.map { it.clientId }.toSet()
        val stale = HealthConnectLedger.staleClientIds(
            previous = HealthConnectLedger.previouslyWritten(
                context, deviceId, HealthConnectLedger.SLEEP_PREFIX),
            current = currentIds,
            prefix = HealthConnectLedger.SLEEP_PREFIX,
            windowStartSec = floor,
            nowSec = now,
        )
        val retract = (absorbed + stale).distinct()
        // Ids whose retraction did NOT land. They stay on the books so the next export tries again -
        // forgetting one would orphan its record permanently, which is the very failure this fixes.
        val unretracted = LinkedHashSet<String>()
        if (retract.isNotEmpty()) {
            // One call for the common case. If it throws, retry per id: the reporter of #1677 had already
            // deleted the bad record by hand, and an id that is no longer there must not take the rest of
            // the batch down with it. `retract` is a handful of entries at most, so the fallback is cheap.
            runCatchingCancellable {
                client.deleteRecords(SleepSessionRecord::class,
                    recordIdsList = emptyList(), clientRecordIdsList = retract)
            }.onFailure {
                for (one in retract) {
                    runCatchingCancellable {
                        client.deleteRecords(SleepSessionRecord::class,
                            recordIdsList = emptyList(), clientRecordIdsList = listOf(one))
                    }.onFailure { unretracted += one }
                }
            }
            val retractedOk = retract.filter { it !in unretracted }
            if (retractedOk.isNotEmpty()) {
                HealthExportLedger.invalidate(retractedOk)
            }
        }

        val entries = plans.map { p ->
            HealthExportLedger.Entry(p.clientId, HealthExportLedger.sleepFingerprint(p))
        }
        val planned = HealthExportLedger.plan(entries, versionFloorSec = now)
        if (planned == null) onCorePlanUnavailable()
        val selected = HealthExportLedger.selectForWrite(
            entries = entries,
            planned = planned,
            fallbackVersionSec = now,
            forceAll = forceAll,
        )
        val written = if (selected.isEmpty()) 0 else {
            val planById = plans.associateBy { it.clientId }
            val zone = ZoneId.systemDefault()
            val records = selected.mapNotNull { (entry, ver) ->
                val p = planById[entry.id] ?: return@mapNotNull null
                val start = Instant.ofEpochSecond(p.startSec)
                val end = Instant.ofEpochSecond(p.endSec)
                SleepSessionRecord(
                    startTime = start, startZoneOffset = zone.rules.getOffset(start),
                    endTime = end, endZoneOffset = zone.rules.getOffset(end),
                    title = null, notes = null,
                    stages = p.stages.map { s ->
                        SleepSessionRecord.Stage(
                            startTime = Instant.ofEpochSecond(s.startSec),
                            endTime = Instant.ofEpochSecond(s.endSec),
                            stage = when (s.kind) {
                                HealthExportPlan.StageKind.AWAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
                                HealthExportPlan.StageKind.SLEEPING -> SleepSessionRecord.STAGE_TYPE_SLEEPING
                                HealthExportPlan.StageKind.LIGHT -> SleepSessionRecord.STAGE_TYPE_LIGHT
                                HealthExportPlan.StageKind.DEEP -> SleepSessionRecord.STAGE_TYPE_DEEP
                                HealthExportPlan.StageKind.REM -> SleepSessionRecord.STAGE_TYPE_REM
                            },
                        )
                    },
                    metadata = Metadata(clientRecordId = p.clientId, clientRecordVersion = ver.revision),
                )
            }
            val count = insertChunked(client, records)
            if (planned != null) HealthExportLedger.commit(selected.map { it.second })
            count
        }
        // Recorded only AFTER the write lands. Remembering ids we failed to write would make the NEXT
        // export retract records that never existed - harmless in itself, but it would also drop the ids
        // that do need retracting from the ledger, quietly restoring the bug this fixes.
        HealthConnectLedger.remember(
            context, deviceId, HealthConnectLedger.SLEEP_PREFIX,
            HealthConnectLedger.ledgerAfterExport(currentIds, unretracted),
        )
        return written
    }

    /**
     * VO2 max writeback (#1525). NOOP computes this weekly and persists it as the `vo2max_est` metric
     * series, keyed to the week's Saturday — nothing exported it before, so a value the app already had
     * never reached Health Connect.
     *
     * Read through [WhoopRepository.metricSeriesComputedUnion], which is what that series' own doc says
     * the weekly computed scores MUST use: it merges the active strap's computed sibling with the
     * canonical "my-whoop-noop", so a re-added strap does not silently export half its history.
     *
     * Declared as MEASUREMENT_METHOD_OTHER rather than HEART_RATE_RATIO. The stored value is whichever
     * estimator ran — the Nes multivariable regression when a waist is set, the Uth HR-ratio formula
     * otherwise (#1493) — and the row does not record which. HEART_RATE_RATIO would be true of only one
     * of them, so the honest label is the general one.
     *
     * Timestamped at local noon on the series' day, matching the daily records above.
     */
    private suspend fun writeVo2Max(
        client: HealthConnectClient,
        repo: WhoopRepository,
        deviceId: String,
        version: Long,
        forceAll: Boolean,
        onCorePlanUnavailable: () -> Unit,
    ): Int {
        val zone = ZoneId.systemDefault()
        val cutoff = LocalDate.now().minusDays(WINDOW_DAYS).toString()
        val today = LocalDate.now().toString()
        val rows = repo.metricSeriesComputedUnion(deviceId, "vo2max_est", cutoff, today)
        val candidates = buildVo2MaxCandidates(rows, zone)
        if (candidates.isEmpty()) return 0
        val planned = HealthExportLedger.plan(candidates.map { it.entry }, versionFloorSec = version)
        if (planned == null) onCorePlanUnavailable()
        val selected = HealthExportLedger.selectForWrite(
            entries = candidates.map { it.entry },
            planned = planned,
            fallbackVersionSec = version,
            forceAll = forceAll,
        )
        if (selected.isEmpty()) return 0
        // #1525: VO2 max is asked for once and may be declined. A declined grant is the wearer's answer, not a
        // failure: without this check every export threw SecurityException here and the status read "Sharing
        // paused, permission revoked" while resting HR, HRV, sleep and workouts were being written.
        val granted = client.permissionController.getGrantedPermissions()
        if (!granted.containsAll(VO2MAX_PERMISSIONS)) return 0
        val byId = candidates.associateBy { it.entry.id }
        val records = selected.mapNotNull { (entry, ver) -> byId[entry.id]?.build?.invoke(ver.revision) }
        val inserted = insertChunked(client, records)
        if (planned != null) HealthExportLedger.commit(selected.map { it.second })
        return inserted
    }

    internal fun buildVo2MaxCandidates(
        rows: List<MetricSeriesRow>,
        zone: ZoneId,
    ): List<PlannedRecord> = rows.mapNotNull { row ->
        val date = runCatching { LocalDate.parse(row.day) }.getOrNull() ?: return@mapNotNull null
        if (!row.value.isFinite() || row.value <= 0.0 || row.value > VO2MAX_MAX) return@mapNotNull null
        val time = date.atTime(LocalTime.NOON).atZone(zone)
        val instant = time.toInstant()
        val id = "noop-vo2max-${row.day}"
        PlannedRecord(
            metric = "vo2max",
            entry = HealthExportLedger.Entry(id, HealthExportLedger.vo2MaxFingerprint(row.day, instant.epochSecond, row.value)),
            build = { rev ->
                Vo2MaxRecord(
                    time = instant,
                    zoneOffset = time.offset,
                    vo2MillilitersPerMinuteKilogram = row.value,
                    measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                    metadata = meta("vo2max", row.day, rev),
                )
            },
        )
    }

    /**
     * Pure: map `vo2max_est` series rows to records, testable without a client — the same split
     * [buildExerciseRecords] uses below.
     *
     * Skips a day whose key will not parse, and any value outside `(0.0, 100.0]`: a stored 0 means the estimator
     * declined that week, and exporting it would publish "VO2 max: 0" as a fitness reading rather than
     * saying nothing. Timestamped at local noon on the series' own day, matching the daily records, and
     * keyed by day in the clientRecordId so a re-export upserts instead of duplicating.
     */
    internal fun buildVo2MaxRecords(
        rows: List<MetricSeriesRow>,
        version: Long,
        zone: ZoneId,
    ): List<Record> = buildVo2MaxCandidates(rows, zone).map { it.build(version) }

    // --- Workout (ExerciseSession) writeback (GPS workouts, v1.71) ---

    /**
     * Write permission for VO2 max (#1525). Deliberately NOT in [PERMISSIONS]: that set feeds the UI's
     * `containsAll` gate, so adding it there would re-prompt every existing user
     * and block ALL writeback until they re-granted. Requested alongside the others, but its records are
     * written in their own attempt, so a decline costs only VO2 max.
     */
    val VO2MAX_PERMISSIONS: Set<String> = setOf(HealthPermission.getWritePermission(Vo2MaxRecord::class))

    /** Write-permission strings for exercise sessions + distance; union into the writeback request. */
    val EXERCISE_PERMISSIONS: Set<String> = setOf(WORKOUT_PERMISSION) + permissionsFor(DistanceRecord::class)

    /**
     * Write permission for a session's GPS route. Kept out of [EXERCISE_PERMISSIONS] for the reason
     * [VO2MAX_PERMISSIONS] is: an install that granted the older set would fail the writeback gate. Asked
     * once beside VO2 max; without it a session is written without its route, never not at all.
     */
    val EXERCISE_ROUTE_PERMISSIONS: Set<String> = setOf(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE)

    /**
     * Pure: the route Health Connect accepts for a session, or null. Health Connect rejects a location
     * outside the session or out of time order, so those are dropped; fewer than two left is no route.
     */
    fun exerciseRoute(row: WorkoutRow, points: List<RoutePoint>): ExerciseRoute? {
        val startMs = row.startTs * 1000
        val endMs = row.endTs * 1000
        var lastMs = Long.MIN_VALUE
        val locations = points.sortedBy { it.tMs }.mapNotNull { p ->
            if (p.tMs < startMs || p.tMs >= endMs || p.tMs <= lastMs) return@mapNotNull null
            lastMs = p.tMs
            ExerciseRoute.Location(
                time = Instant.ofEpochMilli(p.tMs), latitude = p.lat, longitude = p.lon,
                altitude = p.altitudeM?.let { Length.meters(it) },
            )
        }
        return if (locations.size >= 2) ExerciseRoute(locations) else null
    }

    /** Build the session (including [route]) first so a distance retry can skip it. */
    fun buildExerciseRecords(row: WorkoutRow, exerciseType: Int, route: ExerciseRoute? = null): List<Record> {
        val start = Instant.ofEpochSecond(row.startTs)
        val end = Instant.ofEpochSecond(row.endTs)
        // WorkoutRow has no recorded zone or offsets. The session zone is a Health Connect
        // fallback only. Resolve clock changes at each instant. Past travel remains unknown.
        val rules = GooseSessionClocks.current().zone.rules
        val startOffset = rules.getOffset(start)
        val endOffset = rules.getOffset(end)
        val out = ArrayList<Record>()
        out.add(
            ExerciseSessionRecord(
                startTime = start, startZoneOffset = startOffset, endTime = end, endZoneOffset = endOffset,
                exerciseType = exerciseType, title = row.sport,
                metadata = Metadata(clientRecordId = "noop-workout-${row.startTs}", clientRecordVersion = row.endTs),
                exerciseRoute = route,
            ),
        )
        row.distanceM?.let {
            out.add(
                DistanceRecord(
                    startTime = start, startZoneOffset = startOffset, endTime = end, endZoneOffset = endOffset,
                    distance = Length.meters(it),
                    metadata = Metadata(clientRecordId = "noop-workout-dist-${row.startTs}", clientRecordVersion = row.endTs),
                ),
            )
        }
        return out
    }

    /** Insert one workout's records into Health Connect. Opt-in caller. Returns a [WritebackResult] so a
     *  failed exercise share is visible instead of silently swallowed, and records the outcome (#660).
     *  The session goes on its own: a distance that is not allowed costs only the distance. */
    suspend fun writeExercise(
        context: Context,
        row: WorkoutRow,
        exerciseType: Int,
        skipSession: Boolean = false,
    ): WritebackResult {
        val result = runCatchingCancellable {
            if (HealthConnectImporter.sdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) return WritebackResult.UNAVAILABLE
            val client = HealthConnectImporter.client(context)
            // The route is part of the session. A distance retry must leave both intact.
            val route = if (skipSession) null else RoutePointStore.load(context, row.startTs, row.sport)?.let { points ->
                val granted = runCatchingCancellable { client.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
                if (granted.containsAll(EXERCISE_ROUTE_PERMISSIONS)) exerciseRoute(row, points) else null
            }
            val records = buildExerciseRecords(row, exerciseType, route)
            insertInOrder(if (skipSession) records.drop(1) else records) { client.insertRecords(listOf(it)) }
        }.getOrElse { exerciseFailure("exercise", it) }
        recordStatus(context, result)
        return result
    }

    private fun exerciseFailure(operation: String, error: Throwable) = WritebackResult(
        written = 0,
        failures = listOf(error.writebackCategory()),
        failureDetails = listOf(formatWritebackFailureDetail(operation, error)),
    )

    /** Inserts each of [records] on its own. After one that fails the rest stay: a distance says nothing without its workout. */
    internal suspend fun insertInOrder(records: List<Record>, insert: suspend (Record) -> Unit): WritebackResult {
        records.forEachIndexed { written, record ->
            val failure = runCatchingCancellable { insert(record) }.exceptionOrNull() ?: return@forEachIndexed
            val detail = formatWritebackFailureDetail("exercise", failure)
            Log.w("HealthConnect", "writeback failed ($detail)")
            return WritebackResult(written, listOf(failure.writebackCategory()), failureDetails = listOf(detail))
        }
        return WritebackResult(records.size, emptyList())
    }

    /** Retry by the original client IDs. A failed distance delete must not hide a failed session delete. */
    suspend fun deleteExerciseChecked(context: Context, startTs: Long): WritebackResult {
        val result = runCatchingCancellable {
            if (HealthConnectImporter.sdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) return WritebackResult.UNAVAILABLE
            val client = HealthConnectImporter.client(context)
            val failures = mutableListOf<WritebackFailure>()
            val details = mutableListOf<String>()
            suspend fun remove(type: KClass<out Record>, id: String, concern: String) {
                runCatchingCancellable {
                    client.deleteRecords(type, recordIdsList = emptyList(), clientRecordIdsList = listOf(id))
                }.onFailure {
                    failures += it.writebackCategory()
                    details += formatWritebackFailureDetail(concern, it)
                }
            }
            remove(ExerciseSessionRecord::class, "noop-workout-$startTs", "delete exercise")
            remove(DistanceRecord::class, "noop-workout-dist-$startTs", "delete distance")
            WritebackResult(2 - failures.size, failures, failureDetails = details)
        }.getOrElse { exerciseFailure("delete workout", it) }
        recordStatus(context, result)
        return result
    }
}
