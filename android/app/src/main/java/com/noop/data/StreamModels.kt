package com.noop.data

import android.content.Context
import com.noop.core.CoreRuntime
import com.noop.core.CoreUserInputs
import com.noop.core.PairedDevicesRequest
import com.noop.core.StorePort
import com.noop.core.runCatchingCancellable
import com.noop.protocol.RrSourceChannel
import com.noop.protocol.Whoop5Ecg
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Decoded streams to persist in one transaction. Android mirror of the Swift `Streams`
 * struct (Packages/WhoopProtocol/Sources/WhoopProtocol/Streams.swift) carrying the rows
 * for a single flush/backfill chunk. All `ts` values are wall-clock unix seconds (Long).
 *
 * The protocol/decoder layer builds one of these (deviceId stamped at insert time, not
 * stored on the per-row sample models , it is supplied to [WhoopRepository.insert]).
 */
data class StreamBatch(
    val hr: List<HrRow> = emptyList(),
    val rr: List<RrRow> = emptyList(),
    val events: List<EventEntry> = emptyList(),
    val battery: List<BatteryRow> = emptyList(),
    val spo2: List<Spo2Row> = emptyList(),
    val skinTemp: List<SkinTempRow> = emptyList(),
    val resp: List<RespRow> = emptyList(),
    val gravity: List<GravityRow> = emptyList(),
    val steps: List<StepRow> = emptyList(),
    /**
     * The strap's OWN band sleep_state per record (#175), carried verbatim off @81's high nibble. Optional
     * signal (only 5/MG v18 records emit it; a WHOOP 4.0 leaves it empty), consumed by the H7 re-onset
     * CONFIRM guard and shown as a Deep Timeline track. Never overrides the derived stage.
     */
    val sleepState: List<SleepStateRow> = emptyList(),
    /** HR derived from the WHOOP 5/MG v26 optical PPG waveform (autocorrelation). (#156) */
    val ppgHr: List<PpgHrRow> = emptyList(),
    /**
     * The RAW WHOOP 5/MG v26 optical PPG waveform itself, one record per second (#156 follow-up) — the
     * 24 Hz samples [ppgHr] is derived FROM. Kept separate so a consumer that only wants the HR estimate
     * never pays for the 24x-larger raw stream. Persisted into `ppgWaveformSample` as a packed i16 BLOB.
     */
    val ppgWaveform: List<PpgWaveformRow> = emptyList(),
    /**
     * The flash-banked MG ECG records this batch carried (#2847), one per strap-second of a reading.
     * Empty on a WHOOP 4.0, on a WHOOP 5 without an MG's ECG front end, and on every offload from a strap
     * that has banked no reading. Persisted into `ecgWaveformSample` as the record's bytes verbatim.
     * Nothing scores from it (#752). Swift twin: `Streams.ecgWaveform`.
     */
    val ecgWaveform: List<EcgWaveformRow> = emptyList(),
    /**
     * Every remaining 5/MG v18 per-second field the decoder produces and the extractor used to discard —
     * carried verbatim for a later census. Empty on a WHOOP 4.0 and on the live path. Nothing reads it.
     */
    val v18Aux: List<V18AuxRow> = emptyList(),
) {
    // [v18Aux] counts here, and it is load-bearing rather than cosmetic: `insert` early-returns on
    // `isEmpty`, so a batch carrying ONLY aux rows would silently bank nothing. Swift's `Streams.isEmpty`
    // lists it too — the two must agree or the same offload drops rows on one platform only.
    val isEmpty: Boolean
        get() = hr.isEmpty() && rr.isEmpty() && events.isEmpty() && battery.isEmpty() &&
            spo2.isEmpty() && skinTemp.isEmpty() && resp.isEmpty() && gravity.isEmpty() &&
            steps.isEmpty() && sleepState.isEmpty() && ppgHr.isEmpty() && ppgWaveform.isEmpty() &&
            ecgWaveform.isEmpty() && v18Aux.isEmpty()
}

// Device-agnostic decoded rows (deviceId attached when inserted). Mirror Streams.swift shapes.
data class HrRow(val ts: Long, val bpm: Int, val recvMs: Long? = null, val clockAdjusted: Boolean = false)

/**
 * One decoded R-R beat awaiting insert. [srcChannel] is the sensor channel that measured it (#1071),
 * null for a source that does not distinguish one (every WHOOP row). Swift `RRInterval`.
 */
data class RrRow(
    val ts: Long, val rrMs: Int, val srcChannel: RrSourceChannel? = null,
    val recvMs: Long? = null, val clockAdjusted: Boolean = false,
)

/**
 * Attach a tiebreaker `seq` to each R-R interval before insert (Room v18). Multiple beats share one
 * whole-second `ts`; the old PK (deviceId, ts, rrMs) + IGNORE-on-conflict silently dropped the second of
 * two EQUAL successive intervals in the same second, removing a zero-difference pair and biasing RMSSD/HRV
 * high. `seq` counts occurrences of each EQUAL (ts, rrMs) beat (0, 1, …), so both survive.
 *
 * Keying by (ts, rrMs) — not ts alone — is deliberate: DISTINCT intervals keep seq 0 and thus their own
 * (deviceId, ts, rrMs, 0) key, so a distinct beat is NEVER dropped even when same-second beats arrive in
 * SEPARATE insert batches or via the live/historical merge (an earlier ts-only index would have restarted
 * per batch and collided distinct beats — a data-loss regression). Re-syncing identical records reproduces
 * the same (ts, rrMs, seq) → the insert stays idempotent. The residual: two EQUAL beats in one second that
 * straddle a live-flush boundary still collide (batch-local), the same narrow case the old key dropped and
 * strictly no worse; the authoritative historical path delivers a second's beats atomically in one batch.
 * Pure so it is unit-testable.
 *
 * Also stamps `ord` (Room v24, #823): the beat's position among ALL beats sharing this `ts` in this batch —
 * its emission order, which `seq` cannot express because `seq` keys on (ts, rrMs) and so is 0 for every
 * DISTINCT beat in a second. `ord` is NOT in the key and never affects which rows survive; it exists so
 * reads can return beats in the order the heart produced them rather than sorted by value, which biases
 * RMSSD down. Same batch-local caveat as `seq`: a second split across two live flushes restarts `ord` at 0,
 * and ON CONFLICT DO NOTHING keeps whichever row landed first. The historical path delivers a second
 * atomically, so the authoritative copy is correctly ordered.
 *
 * `srcChannel` labels the sensor or transport. WHOOP 5 tags name the transport; WHOOP 4 and legacy
 * rows stay null. Like `ord`, it stays outside the key: two observations may name the same beat.
 * WHOOP 5 transport counters are independent; historical collisions promote source and order.
 * Twin of the Swift StreamStore insert.
 */
internal fun assignRrSeq(deviceId: String, rows: List<RrRow>): List<RrInterval> {
    val seqByBeat = HashMap<Triple<Long, Int, Int>, Int>()
    val ordByTs = HashMap<Pair<Long, Int>, Int>()
    return rows.map { row ->
        val transport = row.srcChannel?.takeIf { it.isWhoop5Transport }?.code ?: 0
        val key = Triple(row.ts, row.rrMs, transport)
        val s = seqByBeat.getOrDefault(key, 0)
        seqByBeat[key] = s + 1
        val second = row.ts to transport
        val o = ordByTs.getOrDefault(second, 0)
        ordByTs[second] = o + 1
        RrInterval(
            deviceId = deviceId, ts = row.ts, rrMs = row.rrMs, seq = s, ord = o,
            srcChannel = row.srcChannel?.code,
        )
    }
}

/** payloadJSON is the deterministic sorted-keys JSON for the remaining parsed fields. */
data class EventEntry(val ts: Long, val kind: String, val payloadJSON: String)
data class BatteryRow(
    val ts: Long,
    val soc: Double?,
    val mv: Int?,
    val charging: Boolean? = null,
    val source: String? = null,
)
data class Spo2Row(val ts: Long, val red: Int, val ir: Int, val synced: Int? = null)
/**
 * A skin-temperature reading at [ts], plus the two AUXILIARY thermal channels that ride the same 5/MG
 * v18 record ([aux1Raw] = `temp_aux_1_raw@69`, [aux2Raw] = `temp_aux_2_raw@71`).
 *
 * [raw] is the primary channel (`skin_temp_raw@73`) and is unchanged. The aux channels are signed i16
 * registers on their OWN scale — °C = value/10, NOT the primary's /100 — decoded since the v18 layout was
 * mapped and dropped at the storage boundary until now. They track the primary closely (corr ~0.92 and
 * ~0.97 over the captured corpus) with the same diurnal curve; nothing here asserts what they measure and
 * no analytic reads them. Null on a WHOOP 4.0, on a byte that failed the decoder's thermal gate, and on
 * every row banked before the channels were persisted. Swift `SkinTempSample`.
 */
data class SkinTempRow(val ts: Long, val raw: Int, val aux1Raw: Int? = null, val aux2Raw: Int? = null, val synced: Int? = null)
/**
 * Cumulative u16 step/motion counter at [ts] (WHOOP5 step_motion_counter@57). deviceId attached on insert. (#78)
 * [activityClass] is the per-record activity-class enum from @63 (community finding #316): 0=still, 1=walk,
 * 2=run; null when the byte was 0xFF/invalid or absent. Optional + defaulted so existing call sites and the
 * persisted store (which carries only ts/counter today) are unchanged.
 */
data class StepRow(val ts: Long, val counter: Int, val activityClass: Int? = null)
/**
 * The strap's OWN @81 high-nibble band sleep_state at [ts] (0 wake/1 still/2 asleep/3 up), decoded and
 * streamed but dropped at storage until #175. deviceId attached on insert. Swift `SleepStateSample`.
 */
data class SleepStateRow(val ts: Long, val state: Int, val rawByte: Int? = null)
data class RespRow(val ts: Long, val raw: Int)
/**
 * The 1 Hz gravity vector at [ts], plus the strap's OWN gravity-removed motion magnitude from the same
 * record ([dynAccel] = `dynamic_acceleration@41`, f32 g).
 *
 * The two are different measurements of the same second and belong together. NOOP's motion spine derives
 * its stillness signal from `gravityDeltas` — the L2 distance between CONSECUTIVE 1 Hz gravity vectors —
 * which is a proxy: it sees orientation CHANGE at 1 Hz, not acceleration. [dynAccel] is the strap's
 * absolute gravity-removed magnitude at one instant, computed on-device from the full-rate IMU. It is
 * stored BESIDE the proxy, never instead of it, and read by nothing — before this it was computed and
 * discarded one line after decode, and the strap trims its banked history as soon as an offload is acked,
 * so every second of it was lost permanently. Null on a WHOOP 4.0, outside the decoder's [0, 8] g gate,
 * and on every row banked before the column existed. Swift `GravitySample`.
 */
data class GravityRow(
    val ts: Long,
    val x: Double,
    val y: Double,
    val z: Double,
    val dynAccel: Double? = null,
    val synced: Int? = null,
)
/** HR derived from the v26 PPG waveform: [ts] window-centre sec, [bpm], [conf] in 0…1. (#156) */
data class PpgHrRow(val ts: Long, val bpm: Int, val conf: Double)
/**
 * The RAW v26 optical PPG waveform for one strap-second (#156 follow-up): [ts] the record's wall-clock
 * unix second, [samples] the raw i16 ADC counts (usually 24, fewer on a truncated frame). deviceId is
 * attached on insert; the samples are packed to a little-endian i16 BLOB by [StreamPersistence.packPpgSamples].
 */
data class PpgWaveformRow(
    val ts: Long,
    val samples: List<Int>,
    val burstIndex: Int? = null,
    /** #2019: the absolute optical code [samples] are deltas from; null on a legacy row, whose absolute
     *  level is gone for good because a delta series cannot be inverted without it. */
    val baseCode: Long? = null,
)

/**
 * One flash-banked MG ECG record (#2847): [ts] the record's corrected wall-clock unix second, [sequence]
 * the strap's own record index, [record] the record's INNER bytes verbatim.
 *
 * The wire form rather than a decoded field set, for the reasons on [EcgWaveformSampleEntity]: the samples
 * are signed 18-bit so no integer blob holds them, the lead-off halfwords have no attested byte order, and
 * `Whoop5Ecg.parseR16` is already the pinned reader. deviceId is attached on insert. Swift twin:
 * `EcgWaveformSample`.
 */
data class EcgWaveformRow(
    val ts: Long,
    val sequence: Long,
    val record: ByteArray,
) {
    // ByteArray needs structural equals/hashCode (the generated identity ones break round-trip asserts).
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EcgWaveformRow) return false
        return ts == other.ts && sequence == other.sequence && record.contentEquals(other.record)
    }

    override fun hashCode(): Int {
        var result = ts.hashCode()
        result = 31 * result + sequence.hashCode()
        result = 31 * result + record.contentHashCode()
        return result
    }
}

/** Count of rows ACTUALLY inserted per stream (mirrors WhoopStore.insert return tuple). */
data class InsertCounts(
    val hr: Int = 0,
    val rr: Int = 0,
    val events: Int = 0,
    val battery: Int = 0,
    val spo2: Int = 0,
    val skinTemp: Int = 0,
    val steps: Int = 0,
    val resp: Int = 0,
    val gravity: Int = 0,
)

/** What this batch holds. How much of it a store already had is another question. */
internal fun StreamBatch.offered(): InsertCounts = InsertCounts(
    hr = hr.size, rr = rr.size, events = events.size, battery = battery.size, spo2 = spo2.size,
    skinTemp = skinTemp.size, steps = steps.size, resp = resp.size, gravity = gravity.size,
)

data class StepTimestampCoverage(val firstTs: Long?, val lastTs: Long?)

internal fun newlyInsertedStepTimestamps(timestamps: List<Long>, rowIds: List<Long>): List<Long> =
    timestamps.zip(rowIds).mapNotNull { (ts, id) -> ts.takeIf { id != -1L } }

/** Monotonic event revisions for Test Centre repository-backed readouts. Counts move only after Room
 * reports at least one newly inserted relevant row; duplicate/no-op inserts leave them unchanged. */
internal data class ReadoutDataRevisions(
    val sleepSamples: Long = 0,
    val battery: Long = 0,
    val steps: Long = 0,
)

internal fun advanceReadoutDataRevisions(
    current: ReadoutDataRevisions,
    inserted: InsertCounts,
): ReadoutDataRevisions = current.copy(
    sleepSamples = current.sleepSamples + if (inserted.hr > 0 || inserted.gravity > 0) 1 else 0,
    battery = current.battery + if (inserted.battery > 0) 1 else 0,
    steps = current.steps + if (inserted.steps > 0) 1 else 0,
)

/** Process-local because the cycle cache is process-local too; keyed by device and UTC day. */
internal class StepDataRevisionIndex {
    private val utcDaySeconds = 86_400L
    private var nextRevision = 0L
    private val byOwnerDay = HashMap<Pair<String, Long>, Long>()

    @Synchronized
    fun record(deviceId: String, stepTimestamps: List<Long>, insertedRows: Int) {
        if (insertedRows <= 0) return
        nextRevision++
        for (ts in stepTimestamps) {
            byOwnerDay[deviceId to Math.floorDiv(ts, utcDaySeconds)] = nextRevision
        }
    }

    @Synchronized
    fun signature(deviceId: String, onset: Long, endExclusive: Long): String {
        if (endExclusive <= onset) return ""
        val first = Math.floorDiv(onset, utcDaySeconds)
        val last = Math.floorDiv(endExclusive - 1L, utcDaySeconds)
        return (first..last).joinToString(",") { day ->
            "$day:${byOwnerDay[deviceId to day] ?: 0L}"
        }
    }
}

/**
 * A compact snapshot of how much history each source holds, for the Data Sources "Freshness
 * Pipeline" card (PR#196). Counts only , no per-day rows leave the read. Port of macOS
 * RepositoryFreshness.
 */
data class DataFreshness(
    val importedDays: Int = 0,
    val computedDays: Int = 0,
    val appleDays: Int = 0,
    val importedSleeps: Int = 0,
    val computedSleeps: Int = 0,
    val earliestDay: String? = null,
    val latestDay: String? = null,
) {
    companion object {
        val EMPTY = DataFreshness()
    }
}

/** Persisted namespaces stay at the storage boundary. A computed sibling is never a raw input. */
@JvmInline
internal value class StoredSource(val id: String) {
    val isComputed: Boolean get() = id.endsWith(COMPUTED_SUFFIX)
    val rawId: String get() = id.removeSuffix(COMPUTED_SUFFIX)
    val computedId: String get() = if (isComputed) id else WhoopSampleQueryStore.computedSourceIdsFor(id).first()

    private companion object {
        const val COMPUTED_SUFFIX = "-noop"
    }
}

/** Shared core-lane, mirror, and union-id seam across [WhoopStreamWriter], [WhoopSleepAndWorkoutStore], and [WhoopSampleQueryStore]. */
internal class WhoopCoreLaneAccess(
    private val dao: WhoopDao,
    private val transactor: WhoopRepository.Transactor,
    val coreInputs: CoreUserInputs?,
    val inputLanes: com.noop.core.CoreInputLanes?,
    val coreReads: () -> Boolean,
    private val registry: StorePort?,
) {
    suspend fun ensureSharedJournalHydration() {
        coreInputs?.ensure {
            transactor.run { dao.legacyJournalInputs() to dao.legacyHydrationInputs() }
        }
        inputLanes?.ensure()
    }

    suspend fun mirror(table: String, keys: List<List<Any?>>) {
        inputLanes?.mirror(table, keys)
    }

    suspend fun <T> storedInput(deviceId: String, read: () -> T?): T? =
        if (inputLanes != null && coreReads() && com.noop.core.CoreStoredInputs.owns(deviceId)) coreLaneRead(read)
        else null

    suspend fun <T> coreLaneRead(read: () -> T?): T? {
        val lanes = inputLanes ?: return null
        if (!coreReads()) return null
        if (!com.noop.core.CoreInputLanes.ready) {
            runCatchingCancellable { lanes.ensure() }
            if (!com.noop.core.CoreInputLanes.ready) return null
        }
        return withContext(Dispatchers.IO) { read() }
    }

    /** Preserve registry order, including archived straps. Refusal cannot become a partial union. */
    suspend fun rawWhoopSourceIds(activeDeviceId: String): List<String> {
        val ids = if (registry == null) {
            // A standalone repository must stay inside its injected store.
            dao.pairedDevices().filter { it.brand.equals("WHOOP", ignoreCase = true) }.map { it.id }
        } else {
            when (val reply = registry.pairedDevices(PairedDevicesRequest())) {
                is com.noop.core.Result.Ok -> reply.value.value.filter { it.brand.equals("WHOOP", ignoreCase = true) }.map { it.id.value }
                is com.noop.core.Result.Err -> throw com.noop.core.CoreRecord.Refused(reply.error.toFailureReason().name)
            }
        }
        return WhoopSampleQueryStore.rawWhoopSourceIdsFor(activeDeviceId, ids)
    }

    suspend fun computedWhoopSourceIds(activeDeviceId: String): List<String> =
        rawWhoopSourceIds(activeDeviceId).map(::computedDeviceId)

    fun editedSleepSessionsFlow(deviceId: String): Flow<List<SleepSession>> {
        val flows = WhoopSampleQueryStore.computedSourceIdsFor(deviceId).map { dao.editedSleepSessionsFlow(it) }
        return if (flows.size == 1) flows[0]
        else combine(flows) { arrays -> arrays.flatMap { it } }
    }

    fun computedDeviceId(deviceId: String): String = StoredSource(deviceId).computedId
}

internal fun List<Long>.countInserted(): Int = count { it != -1L }

// MARK: - Compact per-epoch JSON (v18 motionJSON / sleepStateJSON), byte-equivalent with Swift's
// JSONEncoder/JSONDecoder on [Double] / [Int]: a bare `[..]` array, whole doubles emitted WITHOUT a
// trailing `.0` (Swift encodes 3.0 as `3`, 1.5 as `1.5`). Hand-built rather than org.json so the
// string round-trips identically across platforms; decode tolerates either form.

/** A single double in Swift JSONEncoder's form: an integral value as a bare integer (`3`, `0`),
 *  otherwise its shortest decimal (`1.5`, `12.25`). */
internal fun encodeDouble(x: Double): String =
    if (x.isFinite() && x == kotlin.math.floor(x) && !x.isInfinite()) x.toLong().toString() else x.toString()


internal fun encodeDoubleArray(xs: List<Double>): String =
    xs.joinToString(separator = ",", prefix = "[", postfix = "]") { encodeDouble(it) }


internal fun encodeIntArray(xs: List<Int>): String =
    xs.joinToString(separator = ",", prefix = "[", postfix = "]") { it.toString() }

/** Parse a bare JSON number array to doubles, or null when unparseable (absent stays absent). */

/** Parse a bare JSON number array to doubles, or null when unparseable (absent stays absent). */
internal fun decodeDoubleArray(json: String): List<Double>? = runCatching {
    val arr = org.json.JSONArray(json)
    List(arr.length()) { arr.getDouble(it) }
}.getOrNull()

/** Parse a bare JSON number array to ints, or null when unparseable. */

/** Parse a bare JSON number array to ints, or null when unparseable. */
internal fun decodeIntArray(json: String): List<Int>? = runCatching {
    val arr = org.json.JSONArray(json)
    List(arr.length()) { arr.getInt(it) }
}.getOrNull()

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
