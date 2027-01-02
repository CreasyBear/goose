package com.noop.core

import android.app.Application
import android.content.Context
import com.noop.readmodel.FailureReason
import com.noop.readmodel.MetricId
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.Result as KtResult
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withContext

/**
 * Explicit typed outcome across `:core-bridge` boundaries (`DC-COREDB-2093`).
 * Imports `kotlin.Result` under [KtResult] so exhaustive `Ok` / `Err` matching is unambiguous.
 */
sealed interface Result<out V, out E> {
    data class Ok<out V>(val value: V) : Result<V, Nothing>
    data class Err<out E>(val error: E) : Result<Nothing, E>

    val isOk: Boolean get() = this is Ok
    val isErr: Boolean get() = this is Err

    fun getOrNull(): V? = when (this) {
        is Ok -> value
        is Err -> null
    }

    fun errorOrNull(): E? = when (this) {
        is Ok -> null
        is Err -> error
    }

    fun <R> map(transform: (V) -> R): Result<R, E> = when (this) {
        is Ok -> Ok(transform(value))
        is Err -> this
    }

    fun <F> mapError(transform: (E) -> F): Result<V, F> = when (this) {
        is Ok -> this
        is Err -> Err(transform(error))
    }

    fun <R> fold(onOk: (V) -> R, onErr: (E) -> R): R = when (this) {
        is Ok -> onOk(value)
        is Err -> onErr(error)
    }

    companion object {
        inline fun <V> catchingCancellable(
            mapThrowable: (Throwable) -> CoreStoreError = { CoreStoreError.Storage },
            block: () -> V,
        ): Result<V, CoreStoreError> {
            val captured: KtResult<V> = try {
                KtResult.success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                KtResult.failure(failure)
            }
            return captured.fold(
                onSuccess = { Ok(it) },
                onFailure = { Err(mapThrowable(it)) },
            )
        }
    }
}

/**
 * Exhaustive typed store/bridge failure taxonomy (`DC-COREDB-2093`).
 * Forbids `JSONObject`, raw SQL, or native handles in public signatures.
 */
sealed interface CoreStoreError {
    data object Unavailable : CoreStoreError
    data object Invalid : CoreStoreError
    data object Refused : CoreStoreError
    data object Stale : CoreStoreError
    data object Decode : CoreStoreError
    data object Storage : CoreStoreError
    data object UnknownCommit : CoreStoreError

    fun toFailureReason(): FailureReason = when (this) {
        Unavailable -> FailureReason.Unavailable
        Invalid -> FailureReason.Invalid
        Refused -> FailureReason.Refused
        Stale -> FailureReason.Stale
        Decode -> FailureReason.Decode
        Storage -> FailureReason.Storage
        UnknownCommit -> FailureReason.UnknownCommit
    }

    companion object {
        fun fromWireCode(code: String?): CoreStoreError {
            val normalized = code?.trim()?.substringBefore(':')?.lowercase(Locale.US)
                ?: return Decode
            return when (normalized) {
                "unavailable", "nostore", "nosession", "corenotloaded", "noanswer", "unloaded" -> Unavailable
                "invalid", "invalidargument", "invalidarguments", "invalid day", "invalid day range", "invalidwindow" -> Invalid
                "refused", "busy", "latched", "storereplaced", "blocked" -> Refused
                "stale", "stalegeneration", "fencemismatch" -> Stale
                "decode", "corrupt", "damaged", "malformed" -> Decode
                "unknowncommit", "unknown_commit" -> UnknownCommit
                "storage", "io", "insufficientspace", "snapshotfailed", "migrationfailed",
                "incompatible", "storefailed", "readfailed", "writefailed", "deletefailed",
                -> Storage
                else -> Decode
            }
        }
    }
}

/** One UTC offset transition in an explicit civil zone schedule. */
data class ZoneTransition(
    val epochSec: Long,
    val offsetSec: Int,
)

/**
 * Explicit zone value passed across `:core-bridge` so Swift core baseline calculations never
 * consult ambient host timezone globals (`DC-COREDB-3621`).
 */
data class WeekZone(
    val offsetSec: Int,
    val transitions: List<ZoneTransition> = emptyList(),
) {
    companion object {
        val UTC: WeekZone = WeekZone(offsetSec = 0)

        /**
         * Captures the exact offset and any DST transitions surrounding [anchorDay]
         * (`anchorDay - 14d` through `anchorDay + 2d`) deterministically from [zone].
         */
        fun of(zone: ZoneId, anchorDay: LocalDate): WeekZone {
            val rules = zone.rules
            val windowStart: Instant = anchorDay.minusDays(14).atStartOfDay(ZoneOffset.UTC).toInstant()
            val windowEnd: Instant = anchorDay.plusDays(3).atStartOfDay(ZoneOffset.UTC).toInstant()
            val initialOffsetSec = rules.getOffset(windowStart).totalSeconds
            if (rules.isFixedOffset) {
                return WeekZone(offsetSec = initialOffsetSec)
            }
            val collected = ArrayList<ZoneTransition>(2)
            var cursor = windowStart
            while (true) {
                val next = rules.nextTransition(cursor) ?: break
                val transitionInstant = next.instant
                if (transitionInstant.isAfter(windowEnd)) break
                collected.add(
                    ZoneTransition(
                        epochSec = transitionInstant.epochSecond,
                        offsetSec = next.offsetAfter.totalSeconds,
                    ),
                )
                cursor = transitionInstant
            }
            return WeekZone(offsetSec = initialOffsetSec, transitions = collected)
        }
    }
}

/** Dated daily observation for prior-week baseline evaluation (`DC-COREDB-2113`). */
data class BaselinePoint(
    val day: LocalDate,
    val value: Double,
)

/** Ordered series of daily points for a single [MetricId]. */
data class MetricSeries(
    val id: MetricId,
    val points: List<BaselinePoint>,
) {
    companion object {
        fun fromPairs(id: MetricId, pairs: Iterable<Pair<LocalDate, Double>>): MetricSeries =
            MetricSeries(
                id = id,
                points = pairs.map { (day, value) -> BaselinePoint(day = day, value = value) },
            )
    }
}

/**
 * Read-only, deterministic prior-week baseline request (`DC-COREDB-3621`).
 * Covers `shownDay - 7` through `shownDay - 1` inclusive, strictly excluding [shownDay].
 */
data class WeekBaselinesRequest(
    val shownDay: LocalDate,
    val zone: WeekZone,
    val series: List<MetricSeries>,
) {
    constructor(
        shownDay: LocalDate,
        zone: ZoneId,
        series: List<MetricSeries>,
    ) : this(
        shownDay = shownDay,
        zone = WeekZone.of(zone = zone, anchorDay = shownDay),
        series = series,
    )
}

/** Availability classification for a metric's 7-day baseline in [WeekBaselinesReply]. */
enum class BaselineAvailability {
    Ready,
    TooFewDays,
    NotLoaded,
}

/**
 * Swift-owned 7-day baseline summary for one [MetricId] (`DC-COREDB-2113`, `DC-COREDB-3621`).
 *
 * - [mean] is `null` when [availability] is [BaselineAvailability.TooFewDays] or [BaselineAvailability.NotLoaded].
 * - [count] is the number of eligible finite non-rest/sick days in `[shownDay - 7, shownDay - 1]`.
 * - [needed] is the `MeanStretch` minimum day count for [id].
 * - [points] carries the ordered eligible [BaselinePoint]s in `[shownDay - 7, shownDay - 1]`.
 */
data class MetricBaseline(
    val id: MetricId,
    val mean: Double?,
    val count: Int,
    val needed: Int,
    val availability: BaselineAvailability,
    val points: List<BaselinePoint> = emptyList(),
) {
    val notLoaded: Boolean
        get() = availability == BaselineAvailability.NotLoaded
}

/** Typed reply from `read.weekBaselines` (`DC-COREDB-3621`). */
data class WeekBaselinesReply(
    val shownDay: LocalDate,
    val weekNeeded: Int,
    val baselines: List<MetricBaseline>,
) {
    private val byId: Map<MetricId, MetricBaseline> = baselines.associateBy { it.id }

    fun baseline(id: MetricId): MetricBaseline? = byId[id]

    fun mean(id: MetricId): Double? = byId[id]?.mean
}

data class DeviceId(val value: String)
data class PeripheralId(val value: String)
data class EpochSeconds(val value: Long)
data class EcgReadingId(val value: String)
data class LogicalDay(val value: LocalDate)

enum class WriteClock(val wireTag: String) {
    PHONE_RECEIPT("phone-receipt"),
    STRAP_CLOCK_CORRECTED("strap-clock-corrected"),
    STRAP_CLOCK_RAW("strap-clock-raw"),
    IMPORTED("imported"),
}

data class PromotionReceipt(val promoted: Boolean, val activeDeviceId: DeviceId?)
data class CommitReceipt(val changed: Boolean)
data class AdoptionReceipt(val adopted: Boolean)
data class PinBinding(val bound: Boolean)
data class ClaspBeatRow(val ts: Long, val rrMs: Int, val srcChannel: Int, val tsSource: String)
data class ClaspAnchor(val deviceId: DeviceId, val strapSeconds: Long, val strapSubseconds: Long)

enum class StorageTable {
    hr, rr, events, battery, spo2, skinTemp, resp, gravity, steps, ppgHr, sleepState,
    ppgWaveform, ecgWaveform, v18Aux, coldHourBlock,
}

data class StorageCount(val key: StorageTable, val count: Int)
data class TableFootprint(val key: StorageTable, val bytes: Long?)

data class HrSample(val deviceId: DeviceId, val ts: Long, val bpm: Int, val synced: Int, val recvMs: Long?)

data class RrInterval(
    val deviceId: DeviceId,
    val ts: Long,
    val rrMs: Int,
    val seq: Int,
    val synced: Int,
    val ord: Int?,
    val srcChannel: Int?,
    val tsSuspect: Int?,
)

data class EventRow(val deviceId: DeviceId, val ts: Long, val kind: String, val payloadJSON: String, val synced: Int)

data class BatterySample(
    val deviceId: DeviceId,
    val ts: Long,
    val soc: Double?,
    val mv: Int?,
    val synced: Int,
    val charging: Boolean?,
    val source: String,
    val normalizedPct: Double?,
)

data class Spo2Sample(val deviceId: DeviceId, val ts: Long, val red: Int, val ir: Int, val synced: Int)

data class SkinTempSample(
    val deviceId: DeviceId,
    val ts: Long,
    val raw: Int,
    val synced: Int,
    val aux1Raw: Int?,
    val aux2Raw: Int?,
)

data class StepSample(val deviceId: DeviceId, val ts: Long, val counter: Int, val activityClass: Int?, val synced: Int)

data class SleepStateSampleEntity(val deviceId: DeviceId, val ts: Long, val state: Int, val rawByte: Int?)

data class RespSample(val deviceId: DeviceId, val ts: Long, val raw: Int, val synced: Int)

data class GravitySample(
    val deviceId: DeviceId,
    val ts: Long,
    val x: Double,
    val y: Double,
    val z: Double,
    val synced: Int,
    val dynAccel: Double?,
)

data class PpgHrSample(val deviceId: DeviceId, val ts: Long, val bpm: Int, val conf: Double, val synced: Int)

data class PpgWaveformSampleEntity(
    val deviceId: DeviceId,
    val ts: Long,
    val samples: ByteArray,
    val burstIndex: Int?,
    val baseCode: Long?,
)

data class EcgWaveformSampleEntity(val deviceId: DeviceId, val ts: Long, val sequence: Long, val record: ByteArray)

data class V18AuxSampleEntity(val deviceId: DeviceId, val ts: Long, val fields: ByteArray)

data class PairedDeviceRow(
    val id: DeviceId,
    val brand: String,
    val model: String,
    val nickname: String?,
    val peripheralId: PeripheralId?,
    val sourceKind: String,
    val capabilities: String,
    val status: String,
    val addedAt: Long,
    val lastSeenAt: Long,
)

data class InsertHrRequest(
    val rows: List<HrSample>,
    val clock: WriteClock,
    val recvMs: List<Long?>?,
    val clockAdjusted: BooleanArray?,
)
data class InsertHrReply(val value: List<Long>)

data class InsertRrRequest(
    val rows: List<RrInterval>,
    val clock: WriteClock,
    val recvMs: List<Long?>?,
    val clockAdjusted: BooleanArray?,
)
data class InsertRrReply(val value: List<Long>)

data class InsertEventsRequest(val rows: List<EventRow>)
data class InsertEventsReply(val value: List<Long>)

data class InsertBatteryRequest(val rows: List<BatterySample>)
data class InsertBatteryReply(val value: List<Long>)

data class InsertSpo2Request(val rows: List<Spo2Sample>)
data class InsertSpo2Reply(val value: List<Long>)

data class InsertSkinTempRequest(val rows: List<SkinTempSample>)
data class InsertSkinTempReply(val value: List<Long>)

data class InsertStepsRequest(val rows: List<StepSample>)
data class InsertStepsReply(val value: List<Long>)

data class InsertSleepStateRequest(val rows: List<SleepStateSampleEntity>)
data class InsertSleepStateReply(val value: List<Long>)

data class UpsertLiveSessionRequest(
    val deviceId: DeviceId,
    val startTs: EpochSeconds,
    val endTs: Long?,
    val chargeAtStart: Double?,
    val floorBpm: Double,
    val ceilingBpm: Double,
    val inBandSec: Double,
    val belowSec: Double,
    val aboveSec: Double,
    val pushCount: Int,
    val easeCount: Int,
    val hrSource: String,
)
data class UpsertLiveSessionReply(val value: CommitReceipt)

data class InsertRespRequest(val rows: List<RespSample>)
data class InsertRespReply(val value: List<Long>)

data class InsertGravityRequest(val rows: List<GravitySample>)
data class InsertGravityReply(val value: List<Long>)

data class InsertPpgHrRequest(val rows: List<PpgHrSample>)
data class InsertPpgHrReply(val value: List<Long>)

data class InsertPpgWaveformRequest(val rows: List<PpgWaveformSampleEntity>)
data class InsertPpgWaveformReply(val value: List<Long>)

data class InsertEcgWaveformRequest(val rows: List<EcgWaveformSampleEntity>)
data class InsertEcgWaveformReply(val value: List<Long>)

data class InsertV18AuxRequest(val rows: List<V18AuxSampleEntity>)
data class InsertV18AuxReply(val value: List<Long>)

data class PrunePpgWaveformRequest(val deviceId: DeviceId, val keep: Int)
data class PrunePpgWaveformReply(val value: CommitReceipt)

data class PruneEcgWaveformRequest(val deviceId: DeviceId, val keep: Int)
data class PruneEcgWaveformReply(val value: CommitReceipt)

data class PruneV18AuxRequest(val deviceId: DeviceId, val keep: Int)
data class PruneV18AuxReply(val value: CommitReceipt)

data class PromoteWhoop5RrSourceRequest(
    val deviceId: DeviceId,
    val ts: EpochSeconds,
    val rrMs: Int,
    val seq: Int,
    val ord: Int,
    val source: Int,
)
data class PromoteWhoop5RrSourceReply(val value: CommitReceipt)

data class PromoteWhoop4HistoricalRrRequest(
    val deviceId: DeviceId,
    val ts: EpochSeconds,
    val rrMs: Int,
    val seq: Int,
    val ord: Int,
)
data class PromoteWhoop4HistoricalRrReply(val value: CommitReceipt)

data class FlagWhoop5RrFillRequest(val deviceId: DeviceId, val fromTs: Long, val toTs: Long)
data class FlagWhoop5RrFillReply(val value: CommitReceipt)

data class FlagWhoop5RrSentinelRequest(val deviceId: DeviceId, val fromTs: Long, val toTs: Long)
data class FlagWhoop5RrSentinelReply(val value: CommitReceipt)

data class PruneHrByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneHrByTsReply(val value: Int)

data class PruneHrAltByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneHrAltByTsReply(val value: Int)

data class PrunePpgHrByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PrunePpgHrByTsReply(val value: Int)

data class PruneRrByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneRrByTsReply(val value: Int)

data class PruneSkinTempByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneSkinTempByTsReply(val value: Int)

data class PruneStepByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneStepByTsReply(val value: Int)

data class PruneRespByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneRespByTsReply(val value: Int)

data class PruneGravityByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneGravityByTsReply(val value: Int)

data class PruneSpo2ByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneSpo2ByTsReply(val value: Int)

data class PruneSleepStateByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneSleepStateByTsReply(val value: Int)

data class PrunePpgWaveformByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PrunePpgWaveformByTsReply(val value: Int)

data class PruneEcgWaveformByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneEcgWaveformByTsReply(val value: Int)

data class PruneV18AuxByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneV18AuxByTsReply(val value: Int)

data class PruneEventByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneEventByTsReply(val value: Int)

data class PruneBatteryByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneBatteryByTsReply(val value: Int)

data class PruneDailyMetricByDayRequest(val today: LogicalDay, val minDay: LogicalDay)
data class PruneDailyMetricByDayReply(val value: Int)

data class PruneSleepSessionByTsRequest(val minTs: EpochSeconds, val maxTs: EpochSeconds)
data class PruneSleepSessionByTsReply(val value: Int)

class PairedDevicesRequest
data class PairedDevicesReply(val value: List<PairedDeviceRow>)

class ActiveDeviceIdRequest
data class ActiveDeviceIdReply(val value: DeviceId?)

data class UpsertPairedDeviceRequest(val row: PairedDeviceRow)
data class UpsertPairedDeviceReply(val value: CommitReceipt)

data class SetActiveRequest(val id: DeviceId, val now: EpochSeconds)
data class SetActiveReply(val value: CommitReceipt)

data class TouchLastSeenRequest(val id: DeviceId, val now: EpochSeconds)
data class TouchLastSeenReply(val value: CommitReceipt)

data class ArchiveDeviceRequest(val id: DeviceId)
data class ArchiveDeviceReply(val value: CommitReceipt)

data class RenameDeviceRequest(val id: DeviceId, val nickname: String?)
data class RenameDeviceReply(val value: CommitReceipt)

data class SetModelRequest(val id: DeviceId, val model: String)
data class SetModelReply(val value: CommitReceipt)

data class SetPeripheralIdRequest(val id: DeviceId, val peripheralId: PeripheralId?)
data class SetPeripheralIdReply(val value: CommitReceipt)

data class DeviceForPeripheralIdRequest(val peripheralId: PeripheralId)
data class DeviceForPeripheralIdReply(val value: PairedDeviceRow?)

data class ClearRecordingsRequest(val id: DeviceId)
data class ClearRecordingsReply(val value: CommitReceipt)

data class AdoptSerialRequest(val from: DeviceId, val to: DeviceId, val peripheral: PeripheralId)
data class AdoptSerialReply(val value: AdoptionReceipt)

data class PairedDeviceRequest(val id: DeviceId)
data class PairedDeviceReply(val value: PairedDeviceRow?)

data class BindActivePinIfEmptyRequest(val id: DeviceId, val pin: PeripheralId)
data class BindActivePinIfEmptyReply(val value: PinBinding)

data class EarlierIdsRequest(val id: DeviceId)
data class EarlierIdsReply(val value: Set<DeviceId>)

data class StorageFootprintRequest(val logicalCounts: List<StorageCount>, val sampleRows: Int)
data class StorageFootprintReply(val value: List<TableFootprint>)

data class ClaspBeatsRequest(val device: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class ClaspBeatsReply(val value: List<ClaspBeatRow>)

data class ClaspAnchorRequest(val reading: EcgReadingId)
data class ClaspAnchorReply(val value: ClaspAnchor?)

data class PromotePinnedDeviceRequest(val id: DeviceId, val pin: PeripheralId, val now: EpochSeconds)

data class MetricKey(val value: String)
data class JournalQuestion(val value: String)
data class SleepEpoch(val start: Long, val end: Long)
data class SessionMotion(val value: String)
data class SessionSleepState(val value: String)
data class SportId(val value: String)
data class StoreGeneration(val value: Long)
data class DismissalReceipt(val changed: Boolean, val dismissed: Boolean)

enum class ActivityTrack(val wireName: String) {
    WALK("walk"), ACTIVITY("activity"), DETECTED("detected"), MANUAL("manual"), IMPORTED("imported")
}

data class RowId(val value: Long)
data class AppendLimit(val value: Int)
data class SnapshotLimit(val value: Int)
data class PushCapabilities(val append: Boolean, val mutable: Boolean)
data class PushDeviceSummary(val deviceId: DeviceId, val capabilities: PushCapabilities)
data class AppendPayload(val rowId: RowId, val key: String, val data: String)
data class MutablePayload(val key: String, val data: String)
data class PushWindow(
    val fromDay: String? = null,
    val toDay: String? = null,
    val startTsInclusive: Long? = null,
    val endTsExclusive: Long? = null,
)

enum class PushAppendTable(val wireName: String) {
    HR_SAMPLE("hrSample"), RR_INTERVAL("rrInterval"), EVENT("event"), BATTERY("battery"),
    SPO2_SAMPLE("spo2Sample"), SKIN_TEMP_SAMPLE("skinTempSample"),
    RESP_SAMPLE("respSample"), GRAVITY_SAMPLE("gravitySample")
}

enum class PushMutableTable(val wireName: String) {
    DAILY_METRIC("dailyMetric"), SLEEP_SESSION("sleepSession"), WORKOUT("workout"), JOURNAL("journal")
}

data class NightRef(
    val ownerId: String,
    val startTs: Long,
    val endTs: Long,
    val originKind: String,
    val logicalDay: String,
    val groupStartTs: Long,
    val groupEndTs: Long,
) {
    val valid: Boolean
        get() = ownerId.isNotBlank() && groupStartTs >= 0L && groupStartTs <= startTs && startTs < endTs &&
            endTs <= groupEndTs && groupEndTs < 253402300799L &&
            originKind in origins && runCatching { LocalDate.parse(logicalDay).toString() == logicalDay && logicalDay.length == 10 }
                .getOrDefault(false)

    companion object {
        private val origins = setOf("physicalStrap", "computedFromStrap", "healthImport", "manual")
    }
}

data class AppleDaily(
    val deviceId: DeviceId,
    val day: String,
    val steps: Int?,
    val activeKcal: Double?,
    val basalKcal: Double?,
    val vo2max: Double?,
    val avgHr: Int?,
    val maxHr: Int?,
    val walkingHr: Int?,
    val weightKg: Double?,
)

data class CoachMessageRow(
    val id: String,
    val role: String,
    val text: String,
    val provider: String,
    val createdAt: Long,
    val orderIndex: Int,
)

data class DailyMetric(
    val deviceId: DeviceId,
    val day: String,
    val totalSleepMin: Double?,
    val efficiency: Double?,
    val deepMin: Double?,
    val remMin: Double?,
    val lightMin: Double?,
    val disturbances: Int?,
    val restingHr: Int?,
    val avgHrv: Double?,
    val recovery: Double?,
    val strain: Double?,
    val exerciseCount: Int?,
    val spo2Pct: Double?,
    val skinTempDevC: Double?,
    val respRateBpm: Double?,
    val steps: Int?,
    val activeKcalEst: Double?,
    val spo2Red: Int?,
    val spo2Ir: Int?,
    val avgSdnn: Double?,
    val skinTempC: Double?,
    val sleepHrOnly: Boolean?,
)

data class DayOwnershipRow(val day: String, val deviceId: DeviceId, val locked: Boolean)

data class DeviceRow(
    val id: DeviceId,
    val mac: String?,
    val name: String?,
    val firstSeen: Long?,
    val lastSeen: Long?,
)

data class DismissedSleep(
    val deviceId: DeviceId,
    val startTs: Long,
    val endTs: Long,
    val managementVisible: Boolean,
)

data class DismissedWorkout(val deviceId: DeviceId, val startTs: Long, val endTs: Long)

data class GravityWitness(val c: Int, val m: Long)

data class HrTimedRow(val ts: Long, val bpm: Int, val tsSource: String, val recvMs: Long?, val alt: Boolean)

data class RrTimedRow(val ts: Long, val rrMs: Int, val tsSource: String, val recvMs: Long?)

data class HrWindowStats(val n: Long, val avg: Double?, val max: Int?)

data class JournalEntry(
    val deviceId: DeviceId,
    val day: String,
    val question: String,
    val answeredYes: Boolean,
    val notes: String?,
    val numericValue: Double?,
)

data class LabMarkerRow(
    val id: String,
    val deviceId: DeviceId,
    val markerKey: String,
    val category: String,
    val day: String,
    val takenAt: Long,
    val value: Double?,
    val valueText: String?,
    val unit: String,
    val source: String,
    val note: String?,
    val referenceText: String?,
)

data class LiveSessionRow(
    val deviceId: DeviceId,
    val startTs: Long,
    val endTs: Long?,
    val chargeAtStart: Double?,
    val floorBpm: Double,
    val ceilingBpm: Double,
    val inBandSec: Double,
    val belowSec: Double,
    val aboveSec: Double,
    val pushCount: Int,
    val easeCount: Int,
    val hrSource: String,
)

data class MetricSeriesRow(val deviceId: DeviceId, val day: String, val key: String, val value: Double)

data class SleepSession(
    val deviceId: DeviceId,
    val startTs: Long,
    val endTs: Long,
    val efficiency: Double?,
    val restingHr: Int?,
    val avgHrv: Double?,
    val stagesJSON: String?,
    val userEdited: Boolean,
    val startTsAdjusted: Long?,
    val motionJSON: String?,
    val sleepStateJSON: String?,
    val stagingSparse: Boolean?,
)

data class WorkoutRow(
    val deviceId: DeviceId,
    val startTs: Long,
    val endTs: Long,
    val sport: String,
    val source: String,
    val durationS: Double?,
    val energyKcal: Double?,
    val avgHr: Int?,
    val maxHr: Int?,
    val strain: Double?,
    val distanceM: Double?,
    val zonesJSON: String?,
    val notes: String?,
    val routePolyline: String?,
    val steps: Int?,
)

data class ScoreInputProvenanceRow(val deviceId: DeviceId, val day: String, val key: String, val sourceId: String)

data class HrBucket(val bucket: Long, val avgBpm: Double, val minBpm: Double, val maxBpm: Double)

data class StreamPresence(val hr: Boolean, val rr: Boolean, val gravity: Boolean, val steps: Boolean)

data class DeviceSampleCount(val deviceId: DeviceId, val total: Int)

class AnalysisFingerprintRequest
data class AnalysisFingerprintReply(val value: String)

data class AppleDailyRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class AppleDailyReply(val value: List<AppleDaily>)

data class AppleDailyCountRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class AppleDailyCountReply(val value: Int)

data class BatteryReadingsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class BatteryReadingsReply(val value: List<BatterySample>)

data class BatterySamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class BatterySamplesReply(val value: List<BatterySample>)

class ClearCoachMessagesRequest
data class ClearCoachMessagesReply(val value: CommitReceipt)

data class CommitHealthConnectWakeDayRequest(val metric: DailyMetric, val sessions: List<SleepSession>)
data class CommitHealthConnectWakeDayReply(val value: Boolean)

class CountBatteryRequest
data class CountBatteryReply(val value: Int)

class CountEcgWaveformRequest
data class CountEcgWaveformReply(val value: Int)

class CountEventsRequest
data class CountEventsReply(val value: Int)

class CountGravityRequest
data class CountGravityReply(val value: Int)

class CountHrRequest
data class CountHrReply(val value: Int)

data class CountHrInWindowRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class CountHrInWindowReply(val value: Int)

class CountPpgHrRequest
data class CountPpgHrReply(val value: Int)

class CountPpgWaveformRequest
data class CountPpgWaveformReply(val value: Int)

class CountRespRequest
data class CountRespReply(val value: Int)

class CountRrRequest
data class CountRrReply(val value: Int)

class CountSkinTempRequest
data class CountSkinTempReply(val value: Int)

class CountSleepStateRequest
data class CountSleepStateReply(val value: Int)

class CountSpo2Request
data class CountSpo2Reply(val value: Int)

class CountStepsRequest
data class CountStepsReply(val value: Int)

class CountV18AuxRequest
data class CountV18AuxReply(val value: Int)

data class DailyMetricDaysRequest(val deviceId: DeviceId, val days: List<LogicalDay>)
data class DailyMetricDaysReply(val value: List<LogicalDay>)

class DailyMetricDeviceIdsRequest
data class DailyMetricDeviceIdsReply(val value: List<String>)

data class DailyMetricsRangeRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class DailyMetricsRangeReply(val value: List<DailyMetric>)

data class DailyMetricsRangeFlowRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class DailyMetricsRangeFlowReply(val value: List<DailyMetric>)

data class DayOwnerRequest(val day: LogicalDay)
data class DayOwnerReply(val value: DayOwnershipRow?)

data class DayStreamFingerprintRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class DayStreamFingerprintReply(val value: String)

data class DaysRequest(val deviceId: DeviceId)
data class DaysReply(val value: List<DailyMetric>)

data class DaysCountRequest(val deviceId: DeviceId)
data class DaysCountReply(val value: Int)

data class DaysFlowRequest(val deviceId: DeviceId)
data class DaysFlowReply(val value: List<DailyMetric>)

data class DeleteDailyMetricsInRangeRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class DeleteDailyMetricsInRangeReply(val value: CommitReceipt)

data class DeleteDismissedSleepRequest(val deviceId: DeviceId, val startTs: EpochSeconds)
data class DeleteDismissedSleepReply(val value: CommitReceipt)

data class DeleteLabMarkerRawRequest(val id: String)
data class DeleteLabMarkerRawReply(val value: CommitReceipt)

data class DeleteMetricSeriesRequest(val deviceId: DeviceId, val key: MetricKey)
data class DeleteMetricSeriesReply(val value: CommitReceipt)

data class DeleteMetricSeriesKeyInRangeRequest(
    val deviceId: DeviceId,
    val from: LogicalDay,
    val to: LogicalDay,
    val key: MetricKey,
)
data class DeleteMetricSeriesKeyInRangeReply(val value: CommitReceipt)

data class DeleteMetricSeriesPointRequest(val deviceId: DeviceId, val day: LogicalDay, val key: MetricKey)
data class DeleteMetricSeriesPointReply(val value: CommitReceipt)

data class DeleteScoreInputProvenanceInRangeRequest(
    val deviceId: DeviceId,
    val from: LogicalDay,
    val to: LogicalDay,
)
data class DeleteScoreInputProvenanceInRangeReply(val value: CommitReceipt)

data class DeleteSleepRequest(val night: NightRef)
data class DeleteSleepReply(val value: List<SleepSession>)

data class DeleteSleepSessionRequest(val deviceId: DeviceId, val startTs: EpochSeconds)
data class DeleteSleepSessionReply(val value: CommitReceipt)

data class DeleteWorkoutByKeyRequest(val deviceId: DeviceId, val startTs: EpochSeconds, val sport: String)
data class DeleteWorkoutByKeyReply(val value: CommitReceipt)

data class DeviceRequest(val id: DeviceId)
data class DeviceReply(val value: DeviceRow?)

data class DismissedSleepsRequest(val deviceId: DeviceId)
data class DismissedSleepsReply(val value: List<DismissedSleep>)

data class DismissedWorkoutsRequest(val deviceId: DeviceId)
data class DismissedWorkoutsReply(val value: List<DismissedWorkout>)

data class DistinctQuestionsRequest(val devices: List<DeviceId>)
data class DistinctQuestionsReply(val value: List<JournalQuestion>)

data class EditedSleepSessionsRequest(val deviceId: DeviceId)
data class EditedSleepSessionsReply(val value: List<SleepSession>)

data class EditedSleepSessionsFlowRequest(val deviceId: DeviceId)
data class EditedSleepSessionsFlowReply(val value: List<SleepSession>)

data class EventsRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class EventsReply(val value: List<EventRow>)

data class EventsByKindRequest(
    val deviceId: DeviceId,
    val kind: String,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class EventsByKindReply(val value: List<EventRow>)

data class FirstRecordedRrTsRequest(val deviceId: DeviceId)
data class FirstRecordedRrTsReply(val value: Long?)

data class FirstScorableWhoop5RrTsRequest(val deviceId: DeviceId)
data class FirstScorableWhoop5RrTsReply(val value: Long?)

data class FirstStepTimestampRequest(
    val deviceId: DeviceId,
    val onset: EpochSeconds,
    val endExclusive: EpochSeconds,
)
data class FirstStepTimestampReply(val value: Long?)

data class GravitySamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class GravitySamplesReply(val value: List<GravitySample>)

data class GravityWitnessInWindowRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class GravityWitnessInWindowReply(val value: GravityWitness)

class HasFoodLogsRequest
data class HasFoodLogsReply(val value: Boolean)

data class HasHrInWindowRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class HasHrInWindowReply(val value: Boolean)

data class HasStepActivityClassesRequest(
    val deviceId: DeviceId,
    val onset: EpochSeconds,
    val endExclusive: EpochSeconds,
)
data class HasStepActivityClassesReply(val value: Boolean)

data class HasWhoop4HistoricalRrSourceRequest(val deviceId: DeviceId)
data class HasWhoop4HistoricalRrSourceReply(val value: Boolean)

data class HasWhoop5RrSourceRequest(val deviceId: DeviceId)
data class HasWhoop5RrSourceReply(val value: Boolean)

data class HideDismissedSleepFromManagementRequest(val deviceId: DeviceId, val startTs: EpochSeconds)
data class HideDismissedSleepFromManagementReply(val value: Int)

data class HrBucketsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val bucketSeconds: Long,
)
data class HrBucketsReply(val value: List<HrBucket>)

data class HrDifferingSecondsRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class HrDifferingSecondsReply(val value: Int)

data class HrSamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class HrSamplesReply(val value: List<HrSample>)

data class HrTimedRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class HrTimedReply(val value: List<HrTimedRow>)

data class HrWindowStatsRequest(
    val primaryId: DeviceId,
    val secondaryId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
)
data class HrWindowStatsReply(val value: HrWindowStats)

data class InsertCoachMessagesRawRequest(val rows: List<CoachMessageRow>)
data class InsertCoachMessagesRawReply(val value: CommitReceipt)

data class InsertLabMarkersRawRequest(val rows: List<LabMarkerRow>)
data class InsertLabMarkersRawReply(val value: CommitReceipt)

data class InsertSleepSessionRequest(val row: SleepSession)
data class InsertSleepSessionReply(val value: Long)

data class JournalRequest(val deviceId: DeviceId, val from: LogicalDay, val to: LogicalDay)
data class JournalReply(val value: List<JournalEntry>)

data class LabMarkerByIdRequest(val id: String)
data class LabMarkerByIdReply(val value: LabMarkerRow?)

data class LabMarkersByCategoryRequest(val deviceId: DeviceId, val category: String)
data class LabMarkersByCategoryReply(val value: List<LabMarkerRow>)

data class LabMarkersByKeyRequest(val deviceId: DeviceId, val markerKey: String)
data class LabMarkersByKeyReply(val value: List<LabMarkerRow>)

data class LastStepTimestampRequest(val deviceId: DeviceId, val onset: EpochSeconds, val endExclusive: EpochSeconds)
data class LastStepTimestampReply(val value: Long?)

data class LatestBatteryRequest(val deviceId: DeviceId)
data class LatestBatteryReply(val value: BatterySample?)

data class LatestHrRequest(val deviceId: DeviceId)
data class LatestHrReply(val value: HrSample?)

data class LatestHrSampleTsRequest(val deviceId: DeviceId)
data class LatestHrSampleTsReply(val value: Long?)

data class LatestMetricSeriesRowRequest(val deviceId: DeviceId, val key: MetricKey)
data class LatestMetricSeriesRowReply(val value: MetricSeriesRow?)

data class LatestNumericForCellRequest(val deviceId: DeviceId, val markerKey: String, val day: LogicalDay)
data class LatestNumericForCellReply(val value: Double?)

class LegacyHydrationInputsRequest
data class LegacyHydrationInputsReply(val value: List<MetricSeriesRow>)

class LegacyJournalInputsRequest
data class LegacyJournalInputsReply(val value: List<JournalEntry>)

data class LegacyWhoop5RrWithheldRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class LegacyWhoop5RrWithheldReply(val value: Boolean)

data class MarkerKeysPresentRequest(val deviceId: DeviceId)
data class MarkerKeysPresentReply(val value: List<String>)

class MaxHrTsRequest
data class MaxHrTsReply(val value: Long)

data class MaxHrTsInWindowRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class MaxHrTsInWindowReply(val value: Long)

data class MetricKeysRequest(val deviceId: DeviceId)
data class MetricKeysReply(val value: List<String>)

data class MetricSeriesRequest(val deviceId: DeviceId, val key: MetricKey, val from: LogicalDay, val to: LogicalDay)
data class MetricSeriesReply(val value: List<MetricSeriesRow>)

data class MetricSeriesCountRequest(val deviceId: DeviceId)
data class MetricSeriesCountReply(val value: Int)

data class MetricSeriesFlowRequest(
    val deviceId: DeviceId,
    val key: MetricKey,
    val from: LogicalDay,
    val to: LogicalDay,
)
data class MetricSeriesFlowReply(val value: List<MetricSeriesRow>)

data class MetricSeriesKeyCountRequest(val deviceId: DeviceId, val key: MetricKey)
data class MetricSeriesKeyCountReply(val value: Int)

data class MotionNightEpochsRequest(val owner: DeviceId, val day: LogicalDay, val zone: ZoneId)
data class MotionNightEpochsReply(val value: List<SleepEpoch>)

data class PpgHrSamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class PpgHrSamplesReply(val value: List<PpgHrSample>)

data class PpgWaveformSamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class PpgWaveformSamplesReply(val value: List<PpgWaveformSampleEntity>)

data class PushDevicesRequest(val capabilities: PushCapabilities)
data class PushDevicesReply(val value: List<PushDeviceSummary>)

data class PushPageRequest(
    val table: PushAppendTable,
    val device: DeviceId,
    val after: RowId,
    val limit: AppendLimit,
)
data class PushPageReply(val value: List<AppendPayload>)

data class PushRecordRequest(val table: PushAppendTable, val device: DeviceId, val rowId: RowId)
data class PushRecordReply(val value: AppendPayload?)

data class PushWindowRequest(
    val table: PushMutableTable,
    val device: DeviceId,
    val window: PushWindow,
    val limit: SnapshotLimit,
)
data class PushWindowReply(val value: List<MutablePayload>)

data class RawHrSamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class RawHrSamplesReply(val value: List<HrSample>)

data class RawRrIntervalsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class RawRrIntervalsReply(val value: List<RrInterval>)

data class RawSampleCountsByDeviceRequest(val from: EpochSeconds, val to: EpochSeconds)
data class RawSampleCountsByDeviceReply(val value: List<DeviceSampleCount>)

data class ReassignAppleDailyRequest(val from: DeviceId, val to: DeviceId)
data class ReassignAppleDailyReply(val value: CommitReceipt)

data class ReassignWorkoutsBySourceRequest(val from: DeviceId, val to: DeviceId, val source: String)
data class ReassignWorkoutsBySourceReply(val value: CommitReceipt)

data class RecentDaysFlowRequest(val deviceId: DeviceId, val limit: Int)
data class RecentDaysFlowReply(val value: List<DailyMetric>)

data class RecentLiveSessionsRequest(val deviceId: DeviceId, val limit: Int)
data class RecentLiveSessionsReply(val value: List<LiveSessionRow>)

data class RespSamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class RespSamplesReply(val value: List<RespSample>)

data class RrIntervalsRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class RrIntervalsReply(val value: List<RrInterval>)

data class RrTimedRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class RrTimedReply(val value: List<RrTimedRow>)

data class ScoreInputSourceRequest(val deviceId: DeviceId, val day: LogicalDay, val key: MetricKey)
data class ScoreInputSourceReply(val value: String?)

data class SessionMotionJsonRequest(val deviceId: DeviceId, val sessionStart: EpochSeconds)
data class SessionMotionJsonReply(val value: String?)

data class SessionSleepStateJsonRequest(val deviceId: DeviceId, val sessionStart: EpochSeconds)
data class SessionSleepStateJsonReply(val value: String?)

data class SetDayOwnerRequest(val row: DayOwnershipRow)
data class SetDayOwnerReply(val value: CommitReceipt)

data class SkinTempSamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class SkinTempSamplesReply(val value: List<SkinTempSample>)

data class SleepSessionRequest(val deviceId: DeviceId, val startTs: EpochSeconds)
data class SleepSessionReply(val value: SleepSession?)

data class SleepSessionsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class SleepSessionsReply(val value: List<SleepSession>)

data class SleepStateSamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class SleepStateSamplesReply(val value: List<SleepStateSampleEntity>)

data class Spo2SamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class Spo2SamplesReply(val value: List<Spo2Sample>)

data class StepSampleBeforeRequest(val deviceId: DeviceId, val onset: EpochSeconds)
data class StepSampleBeforeReply(val value: StepSample?)

data class StepSamplesRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class StepSamplesReply(val value: List<StepSample>)

data class StepSamplesPageRequest(
    val deviceId: DeviceId,
    val afterExclusive: EpochSeconds,
    val endExclusive: EpochSeconds,
    val limit: Int,
)
data class StepSamplesPageReply(val value: List<StepSample>)

data class StreamPresenceRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class StreamPresenceReply(val value: StreamPresence)

data class SumWorkoutStepsRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class SumWorkoutStepsReply(val value: Int)

data class UndoDeleteSleepSessionRequest(val session: SleepSession)
data class UndoDeleteSleepSessionReply(val value: CommitReceipt)

data class UpdateSessionMotionRequest(
    val deviceId: DeviceId,
    val sessionStart: EpochSeconds,
    val json: SessionMotion?,
)
data class UpdateSessionMotionReply(val value: Int)

data class UpdateSessionSleepStateRequest(
    val deviceId: DeviceId,
    val sessionStart: EpochSeconds,
    val json: SessionSleepState?,
)
data class UpdateSessionSleepStateReply(val value: Int)

data class UpdateSleepSessionRequest(val row: SleepSession)
data class UpdateSleepSessionReply(val value: Int)

data class UpsertAppleDailyRequest(val rows: List<AppleDaily>)
data class UpsertAppleDailyReply(val value: CommitReceipt)

data class UpsertDailyMetricsRequest(val rows: List<DailyMetric>)
data class UpsertDailyMetricsReply(val value: CommitReceipt)

data class UpsertDeviceRequest(val device: DeviceRow)
data class UpsertDeviceReply(val value: CommitReceipt)

data class UpsertMetricSeriesRequest(val rows: List<MetricSeriesRow>)
data class UpsertMetricSeriesReply(val value: CommitReceipt)

data class UpsertScoreInputProvenanceRequest(val rows: List<ScoreInputProvenanceRow>)
data class UpsertScoreInputProvenanceReply(val value: CommitReceipt)

data class UpsertSleepSessionsRequest(val rows: List<SleepSession>)
data class UpsertSleepSessionsReply(val value: CommitReceipt)

data class UpsertWorkoutsRequest(
    val rows: List<WorkoutRow>,
    val replacingHealthConnectTitles: List<WorkoutRow> = emptyList(),
)
data class UpsertWorkoutsReply(val value: CommitReceipt)

data class V18AuxSamplesRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class V18AuxSamplesReply(val value: List<V18AuxSampleEntity>)

data class Whoop4RrIntervalsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class Whoop4RrIntervalsReply(val value: List<RrInterval>)

data class Whoop5RrIntervalsRequest(
    val deviceId: DeviceId,
    val from: EpochSeconds,
    val to: EpochSeconds,
    val limit: Int,
)
data class Whoop5RrIntervalsReply(val value: List<RrInterval>)

data class WorkoutOccupiedRequest(
    val owner: DeviceId,
    val start: EpochSeconds,
    val sport: SportId,
    val track: ActivityTrack,
    val detectedStart: EpochSeconds,
    val generation: StoreGeneration,
)
data class WorkoutOccupiedReply(val value: Boolean) {
    companion object {
        fun decode(raw: String): Result<WorkoutOccupiedReply, CoreStoreError> = decodeWorkoutOccupiedReply(raw)
    }
}

data class WorkoutsRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds, val limit: Int)
data class WorkoutsReply(val value: List<WorkoutRow>)

data class WorkoutsCountRequest(val deviceId: DeviceId, val from: EpochSeconds, val to: EpochSeconds)
data class WorkoutsCountReply(val value: Int)

data class WorkoutsPageRequest(
    val deviceId: DeviceId,
    val afterTs: Long,
    val afterSport: String,
    val to: EpochSeconds,
    val limit: Int,
)
data class WorkoutsPageReply(val value: List<WorkoutRow>)

data class DismissDetectedRequest(
    val deviceId: DeviceId,
    val startTs: EpochSeconds,
    val sport: String,
    val dismissedAt: EpochSeconds,
)

open class StoreFailure(
    val reason: CoreStoreError,
    message: String = "Store operation failed ($reason)",
) : RuntimeException(message)

class StoreUnavailable(message: String = "Store unavailable") : StoreFailure(CoreStoreError.Unavailable, message)

fun <T> Result<T, CoreStoreError>.requireStore(): T = when (this) {
    is Result.Ok -> value
    is Result.Err -> if (error == CoreStoreError.Unavailable) throw StoreUnavailable() else throw StoreFailure(error)
}

/** Only a missing store waits for the next revision. Never catch a downstream collector failure. */
fun <K, T> Flow<K>.mapUnlessNoStore(read: suspend (K) -> T): Flow<T> = transform { key ->
    val value = try {
        read(key)
    } catch (_: StoreUnavailable) {
        return@transform
    }
    emit(value)
}

fun <T> StorePort.observe(read: suspend () -> T): Flow<T> = observe(CoreRuntime.dataRevision, read)

fun <T> StorePort.observe(revisions: Flow<Long>, read: suspend () -> T): Flow<T> =
    revisions.mapUnlessNoStore { read() }.flowOn(Dispatchers.IO)

/** Only the application can resolve startup identity and choose a store file. */
interface StoreHostProvider {
    fun createStoreHost(): StoreHost
}

/** The application owns startup identity and file selection. No Android object crosses the port. */
interface StoreHost {
    fun snapshot(): StartupSnapshot
    fun open(seed: StoreSeed): Boolean
    suspend fun publishChanges(): Boolean
}

data class StartupSnapshot(val whoopId: DeviceId?)
data class StoreSeed internal constructor(val whoopId: DeviceId?)
class StoreBinding internal constructor(private val source: Lazy<StoreHost?>) {
    internal val host: StoreHost? get() = source.value
    internal fun owns(host: StoreHost): Boolean = source.isInitialized() && source.value === host
}
class OpenRequest
class StoreSession internal constructor(val generation: Long)
data class CommittedChange(val changed: Boolean, val injected: Boolean = false)

internal fun openSeed(snapshot: StartupSnapshot) = StoreSeed(snapshot.whoopId)

internal suspend fun shouldPublish(change: CommittedChange): Boolean =
    change.changed && !change.injected && StorePort.shouldNotifyUiForCurrentContext(true) &&
        StorePort.binding?.host?.publishChanges() != false

/**
 * Public typed boundary into the shared Swift core store and read routes (`DC-COREDB-2085`, `DC-COREDB-2113`).
 *
 * Transport codecs and JNI selectors remain internal to `:core-bridge` (`StoreTransfers`).
 */
interface StorePort {
    suspend fun weekBaselines(
        request: WeekBaselinesRequest,
    ): Result<WeekBaselinesReply, CoreStoreError>

    /** Ordered reads preserve native order. Writes report committed outcomes only.
     * Cancellation propagates. Never retry an unknown commit implicitly. */
    suspend fun insertHr(request: InsertHrRequest): Result<InsertHrReply, CoreStoreError>
    suspend fun insertRr(request: InsertRrRequest): Result<InsertRrReply, CoreStoreError>
    suspend fun insertEvents(request: InsertEventsRequest): Result<InsertEventsReply, CoreStoreError>
    suspend fun insertBattery(request: InsertBatteryRequest): Result<InsertBatteryReply, CoreStoreError>
    suspend fun insertSpo2(request: InsertSpo2Request): Result<InsertSpo2Reply, CoreStoreError>
    suspend fun insertSkinTemp(request: InsertSkinTempRequest): Result<InsertSkinTempReply, CoreStoreError>
    suspend fun insertSteps(request: InsertStepsRequest): Result<InsertStepsReply, CoreStoreError>
    suspend fun insertSleepState(request: InsertSleepStateRequest): Result<InsertSleepStateReply, CoreStoreError>
    suspend fun upsertLiveSession(request: UpsertLiveSessionRequest): Result<UpsertLiveSessionReply, CoreStoreError>
    suspend fun insertResp(request: InsertRespRequest): Result<InsertRespReply, CoreStoreError>
    suspend fun insertGravity(request: InsertGravityRequest): Result<InsertGravityReply, CoreStoreError>
    suspend fun insertPpgHr(request: InsertPpgHrRequest): Result<InsertPpgHrReply, CoreStoreError>
    suspend fun insertPpgWaveform(request: InsertPpgWaveformRequest): Result<InsertPpgWaveformReply, CoreStoreError>
    suspend fun insertEcgWaveform(request: InsertEcgWaveformRequest): Result<InsertEcgWaveformReply, CoreStoreError>
    suspend fun insertV18Aux(request: InsertV18AuxRequest): Result<InsertV18AuxReply, CoreStoreError>
    suspend fun prunePpgWaveform(request: PrunePpgWaveformRequest): Result<PrunePpgWaveformReply, CoreStoreError>
    suspend fun pruneEcgWaveform(request: PruneEcgWaveformRequest): Result<PruneEcgWaveformReply, CoreStoreError>
    suspend fun pruneV18Aux(request: PruneV18AuxRequest): Result<PruneV18AuxReply, CoreStoreError>
    suspend fun promoteWhoop5RrSource(request: PromoteWhoop5RrSourceRequest): Result<PromoteWhoop5RrSourceReply, CoreStoreError>
    suspend fun promoteWhoop4HistoricalRr(request: PromoteWhoop4HistoricalRrRequest): Result<PromoteWhoop4HistoricalRrReply, CoreStoreError>
    suspend fun flagWhoop5RrFill(request: FlagWhoop5RrFillRequest): Result<FlagWhoop5RrFillReply, CoreStoreError>
    suspend fun flagWhoop5RrSentinel(request: FlagWhoop5RrSentinelRequest): Result<FlagWhoop5RrSentinelReply, CoreStoreError>
    suspend fun pruneHrByTs(request: PruneHrByTsRequest): Result<PruneHrByTsReply, CoreStoreError>
    suspend fun pruneHrAltByTs(request: PruneHrAltByTsRequest): Result<PruneHrAltByTsReply, CoreStoreError>
    suspend fun prunePpgHrByTs(request: PrunePpgHrByTsRequest): Result<PrunePpgHrByTsReply, CoreStoreError>
    suspend fun pruneRrByTs(request: PruneRrByTsRequest): Result<PruneRrByTsReply, CoreStoreError>
    suspend fun pruneSkinTempByTs(request: PruneSkinTempByTsRequest): Result<PruneSkinTempByTsReply, CoreStoreError>
    suspend fun pruneStepByTs(request: PruneStepByTsRequest): Result<PruneStepByTsReply, CoreStoreError>
    suspend fun pruneRespByTs(request: PruneRespByTsRequest): Result<PruneRespByTsReply, CoreStoreError>
    suspend fun pruneGravityByTs(request: PruneGravityByTsRequest): Result<PruneGravityByTsReply, CoreStoreError>
    suspend fun pruneSpo2ByTs(request: PruneSpo2ByTsRequest): Result<PruneSpo2ByTsReply, CoreStoreError>
    suspend fun pruneSleepStateByTs(request: PruneSleepStateByTsRequest): Result<PruneSleepStateByTsReply, CoreStoreError>
    suspend fun prunePpgWaveformByTs(request: PrunePpgWaveformByTsRequest): Result<PrunePpgWaveformByTsReply, CoreStoreError>
    suspend fun pruneEcgWaveformByTs(request: PruneEcgWaveformByTsRequest): Result<PruneEcgWaveformByTsReply, CoreStoreError>
    suspend fun pruneV18AuxByTs(request: PruneV18AuxByTsRequest): Result<PruneV18AuxByTsReply, CoreStoreError>
    suspend fun pruneEventByTs(request: PruneEventByTsRequest): Result<PruneEventByTsReply, CoreStoreError>
    suspend fun pruneBatteryByTs(request: PruneBatteryByTsRequest): Result<PruneBatteryByTsReply, CoreStoreError>
    suspend fun pruneDailyMetricByDay(request: PruneDailyMetricByDayRequest): Result<PruneDailyMetricByDayReply, CoreStoreError>
    suspend fun pruneSleepSessionByTs(request: PruneSleepSessionByTsRequest): Result<PruneSleepSessionByTsReply, CoreStoreError>
    suspend fun pairedDevices(request: PairedDevicesRequest): Result<PairedDevicesReply, CoreStoreError>
    suspend fun activeDeviceId(request: ActiveDeviceIdRequest): Result<ActiveDeviceIdReply, CoreStoreError>
    suspend fun upsertPairedDevice(request: UpsertPairedDeviceRequest): Result<UpsertPairedDeviceReply, CoreStoreError>
    suspend fun setActive(request: SetActiveRequest): Result<SetActiveReply, CoreStoreError>
    suspend fun touchLastSeen(request: TouchLastSeenRequest): Result<TouchLastSeenReply, CoreStoreError>
    suspend fun archiveDevice(request: ArchiveDeviceRequest): Result<ArchiveDeviceReply, CoreStoreError>
    suspend fun renameDevice(request: RenameDeviceRequest): Result<RenameDeviceReply, CoreStoreError>
    suspend fun setModel(request: SetModelRequest): Result<SetModelReply, CoreStoreError>
    suspend fun setPeripheralId(request: SetPeripheralIdRequest): Result<SetPeripheralIdReply, CoreStoreError>
    suspend fun deviceForPeripheralId(request: DeviceForPeripheralIdRequest): Result<DeviceForPeripheralIdReply, CoreStoreError>
    suspend fun clearRecordings(request: ClearRecordingsRequest): Result<ClearRecordingsReply, CoreStoreError>
    suspend fun adoptSerial(request: AdoptSerialRequest): Result<AdoptSerialReply, CoreStoreError>
    suspend fun pairedDevice(request: PairedDeviceRequest): Result<PairedDeviceReply, CoreStoreError>
    suspend fun bindActivePinIfEmpty(request: BindActivePinIfEmptyRequest): Result<BindActivePinIfEmptyReply, CoreStoreError>
    suspend fun earlierIds(request: EarlierIdsRequest): Result<EarlierIdsReply, CoreStoreError>
    suspend fun storageFootprint(request: StorageFootprintRequest): Result<StorageFootprintReply, CoreStoreError>
    suspend fun claspBeats(request: ClaspBeatsRequest): Result<ClaspBeatsReply, CoreStoreError>
    suspend fun claspAnchor(request: ClaspAnchorRequest): Result<ClaspAnchorReply, CoreStoreError>
    suspend fun promotePinnedDevice(request: PromotePinnedDeviceRequest): Result<PromotionReceipt, CoreStoreError>

    suspend fun analysisFingerprint(request: AnalysisFingerprintRequest): Result<AnalysisFingerprintReply, CoreStoreError>
    suspend fun appleDaily(request: AppleDailyRequest): Result<AppleDailyReply, CoreStoreError>
    suspend fun appleDailyCount(request: AppleDailyCountRequest): Result<AppleDailyCountReply, CoreStoreError>
    suspend fun batteryReadings(request: BatteryReadingsRequest): Result<BatteryReadingsReply, CoreStoreError>
    suspend fun batterySamples(request: BatterySamplesRequest): Result<BatterySamplesReply, CoreStoreError>
    suspend fun clearCoachMessages(request: ClearCoachMessagesRequest): Result<ClearCoachMessagesReply, CoreStoreError>
    suspend fun commitHealthConnectWakeDay(request: CommitHealthConnectWakeDayRequest): Result<CommitHealthConnectWakeDayReply, CoreStoreError>
    suspend fun countBattery(request: CountBatteryRequest): Result<CountBatteryReply, CoreStoreError>
    suspend fun countEcgWaveform(request: CountEcgWaveformRequest): Result<CountEcgWaveformReply, CoreStoreError>
    suspend fun countEvents(request: CountEventsRequest): Result<CountEventsReply, CoreStoreError>
    suspend fun countGravity(request: CountGravityRequest): Result<CountGravityReply, CoreStoreError>
    suspend fun countHr(request: CountHrRequest): Result<CountHrReply, CoreStoreError>
    suspend fun countHrInWindow(request: CountHrInWindowRequest): Result<CountHrInWindowReply, CoreStoreError>
    suspend fun countPpgHr(request: CountPpgHrRequest): Result<CountPpgHrReply, CoreStoreError>
    suspend fun countPpgWaveform(request: CountPpgWaveformRequest): Result<CountPpgWaveformReply, CoreStoreError>
    suspend fun countResp(request: CountRespRequest): Result<CountRespReply, CoreStoreError>
    suspend fun countRr(request: CountRrRequest): Result<CountRrReply, CoreStoreError>
    suspend fun countSkinTemp(request: CountSkinTempRequest): Result<CountSkinTempReply, CoreStoreError>
    suspend fun countSleepState(request: CountSleepStateRequest): Result<CountSleepStateReply, CoreStoreError>
    suspend fun countSpo2(request: CountSpo2Request): Result<CountSpo2Reply, CoreStoreError>
    suspend fun countSteps(request: CountStepsRequest): Result<CountStepsReply, CoreStoreError>
    suspend fun countV18Aux(request: CountV18AuxRequest): Result<CountV18AuxReply, CoreStoreError>
    suspend fun dailyMetricDays(request: DailyMetricDaysRequest): Result<DailyMetricDaysReply, CoreStoreError>
    suspend fun dailyMetricDeviceIds(request: DailyMetricDeviceIdsRequest): Result<DailyMetricDeviceIdsReply, CoreStoreError>
    suspend fun dailyMetricsRange(request: DailyMetricsRangeRequest): Result<DailyMetricsRangeReply, CoreStoreError>
    suspend fun dailyMetricsRangeFlow(request: DailyMetricsRangeFlowRequest): Result<DailyMetricsRangeFlowReply, CoreStoreError>
    suspend fun dayOwner(request: DayOwnerRequest): Result<DayOwnerReply, CoreStoreError>
    suspend fun dayStreamFingerprint(request: DayStreamFingerprintRequest): Result<DayStreamFingerprintReply, CoreStoreError>
    suspend fun days(request: DaysRequest): Result<DaysReply, CoreStoreError>
    suspend fun daysCount(request: DaysCountRequest): Result<DaysCountReply, CoreStoreError>
    suspend fun daysFlow(request: DaysFlowRequest): Result<DaysFlowReply, CoreStoreError>
    suspend fun deleteDailyMetricsInRange(request: DeleteDailyMetricsInRangeRequest): Result<DeleteDailyMetricsInRangeReply, CoreStoreError>
    suspend fun deleteDismissedSleep(request: DeleteDismissedSleepRequest): Result<DeleteDismissedSleepReply, CoreStoreError>
    suspend fun deleteLabMarkerRaw(request: DeleteLabMarkerRawRequest): Result<DeleteLabMarkerRawReply, CoreStoreError>
    suspend fun deleteMetricSeries(request: DeleteMetricSeriesRequest): Result<DeleteMetricSeriesReply, CoreStoreError>
    suspend fun deleteMetricSeriesKeyInRange(request: DeleteMetricSeriesKeyInRangeRequest): Result<DeleteMetricSeriesKeyInRangeReply, CoreStoreError>
    suspend fun deleteMetricSeriesPoint(request: DeleteMetricSeriesPointRequest): Result<DeleteMetricSeriesPointReply, CoreStoreError>
    suspend fun deleteScoreInputProvenanceInRange(request: DeleteScoreInputProvenanceInRangeRequest): Result<DeleteScoreInputProvenanceInRangeReply, CoreStoreError>
    suspend fun deleteSleep(request: DeleteSleepRequest): Result<DeleteSleepReply, CoreStoreError>
    suspend fun deleteSleepSession(request: DeleteSleepSessionRequest): Result<DeleteSleepSessionReply, CoreStoreError>
    suspend fun deleteWorkoutByKey(request: DeleteWorkoutByKeyRequest): Result<DeleteWorkoutByKeyReply, CoreStoreError>
    suspend fun device(request: DeviceRequest): Result<DeviceReply, CoreStoreError>
    suspend fun dismissedSleeps(request: DismissedSleepsRequest): Result<DismissedSleepsReply, CoreStoreError>
    suspend fun dismissedWorkouts(request: DismissedWorkoutsRequest): Result<DismissedWorkoutsReply, CoreStoreError>
    suspend fun distinctQuestions(request: DistinctQuestionsRequest): Result<DistinctQuestionsReply, CoreStoreError>
    suspend fun editedSleepSessions(request: EditedSleepSessionsRequest): Result<EditedSleepSessionsReply, CoreStoreError>
    suspend fun editedSleepSessionsFlow(request: EditedSleepSessionsFlowRequest): Result<EditedSleepSessionsFlowReply, CoreStoreError>
    suspend fun events(request: EventsRequest): Result<EventsReply, CoreStoreError>
    suspend fun eventsByKind(request: EventsByKindRequest): Result<EventsByKindReply, CoreStoreError>
    suspend fun firstRecordedRrTs(request: FirstRecordedRrTsRequest): Result<FirstRecordedRrTsReply, CoreStoreError>
    suspend fun firstScorableWhoop5RrTs(request: FirstScorableWhoop5RrTsRequest): Result<FirstScorableWhoop5RrTsReply, CoreStoreError>
    suspend fun firstStepTimestamp(request: FirstStepTimestampRequest): Result<FirstStepTimestampReply, CoreStoreError>
    suspend fun gravitySamples(request: GravitySamplesRequest): Result<GravitySamplesReply, CoreStoreError>
    suspend fun gravityWitnessInWindow(request: GravityWitnessInWindowRequest): Result<GravityWitnessInWindowReply, CoreStoreError>
    suspend fun hasFoodLogs(request: HasFoodLogsRequest): Result<HasFoodLogsReply, CoreStoreError>
    suspend fun hasHrInWindow(request: HasHrInWindowRequest): Result<HasHrInWindowReply, CoreStoreError>
    suspend fun hasStepActivityClasses(request: HasStepActivityClassesRequest): Result<HasStepActivityClassesReply, CoreStoreError>
    suspend fun hasWhoop4HistoricalRrSource(request: HasWhoop4HistoricalRrSourceRequest): Result<HasWhoop4HistoricalRrSourceReply, CoreStoreError>
    suspend fun hasWhoop5RrSource(request: HasWhoop5RrSourceRequest): Result<HasWhoop5RrSourceReply, CoreStoreError>
    suspend fun hideDismissedSleepFromManagement(request: HideDismissedSleepFromManagementRequest): Result<HideDismissedSleepFromManagementReply, CoreStoreError>
    suspend fun hrBuckets(request: HrBucketsRequest): Result<HrBucketsReply, CoreStoreError>
    suspend fun hrDifferingSeconds(request: HrDifferingSecondsRequest): Result<HrDifferingSecondsReply, CoreStoreError>
    suspend fun hrSamples(request: HrSamplesRequest): Result<HrSamplesReply, CoreStoreError>
    suspend fun hrTimed(request: HrTimedRequest): Result<HrTimedReply, CoreStoreError>
    suspend fun hrWindowStats(request: HrWindowStatsRequest): Result<HrWindowStatsReply, CoreStoreError>
    suspend fun insertCoachMessagesRaw(request: InsertCoachMessagesRawRequest): Result<InsertCoachMessagesRawReply, CoreStoreError>
    suspend fun insertLabMarkersRaw(request: InsertLabMarkersRawRequest): Result<InsertLabMarkersRawReply, CoreStoreError>
    suspend fun insertSleepSession(request: InsertSleepSessionRequest): Result<InsertSleepSessionReply, CoreStoreError>
    suspend fun journal(request: JournalRequest): Result<JournalReply, CoreStoreError>
    suspend fun labMarkerById(request: LabMarkerByIdRequest): Result<LabMarkerByIdReply, CoreStoreError>
    suspend fun labMarkersByCategory(request: LabMarkersByCategoryRequest): Result<LabMarkersByCategoryReply, CoreStoreError>
    suspend fun labMarkersByKey(request: LabMarkersByKeyRequest): Result<LabMarkersByKeyReply, CoreStoreError>
    suspend fun lastStepTimestamp(request: LastStepTimestampRequest): Result<LastStepTimestampReply, CoreStoreError>
    suspend fun latestBattery(request: LatestBatteryRequest): Result<LatestBatteryReply, CoreStoreError>
    suspend fun latestHr(request: LatestHrRequest): Result<LatestHrReply, CoreStoreError>
    suspend fun latestHrSampleTs(request: LatestHrSampleTsRequest): Result<LatestHrSampleTsReply, CoreStoreError>
    suspend fun latestMetricSeriesRow(request: LatestMetricSeriesRowRequest): Result<LatestMetricSeriesRowReply, CoreStoreError>
    suspend fun latestNumericForCell(request: LatestNumericForCellRequest): Result<LatestNumericForCellReply, CoreStoreError>
    suspend fun legacyHydrationInputs(request: LegacyHydrationInputsRequest): Result<LegacyHydrationInputsReply, CoreStoreError>
    suspend fun legacyJournalInputs(request: LegacyJournalInputsRequest): Result<LegacyJournalInputsReply, CoreStoreError>
    suspend fun legacyWhoop5RrWithheld(request: LegacyWhoop5RrWithheldRequest): Result<LegacyWhoop5RrWithheldReply, CoreStoreError>
    suspend fun markerKeysPresent(request: MarkerKeysPresentRequest): Result<MarkerKeysPresentReply, CoreStoreError>
    suspend fun maxHrTs(request: MaxHrTsRequest): Result<MaxHrTsReply, CoreStoreError>
    suspend fun maxHrTsInWindow(request: MaxHrTsInWindowRequest): Result<MaxHrTsInWindowReply, CoreStoreError>
    suspend fun metricKeys(request: MetricKeysRequest): Result<MetricKeysReply, CoreStoreError>
    suspend fun metricSeries(request: MetricSeriesRequest): Result<MetricSeriesReply, CoreStoreError>
    suspend fun metricSeriesCount(request: MetricSeriesCountRequest): Result<MetricSeriesCountReply, CoreStoreError>
    suspend fun metricSeriesFlow(request: MetricSeriesFlowRequest): Result<MetricSeriesFlowReply, CoreStoreError>
    suspend fun metricSeriesKeyCount(request: MetricSeriesKeyCountRequest): Result<MetricSeriesKeyCountReply, CoreStoreError>
    suspend fun motionNightEpochs(request: MotionNightEpochsRequest): Result<MotionNightEpochsReply, CoreStoreError>
    suspend fun ppgHrSamples(request: PpgHrSamplesRequest): Result<PpgHrSamplesReply, CoreStoreError>
    suspend fun ppgWaveformSamples(request: PpgWaveformSamplesRequest): Result<PpgWaveformSamplesReply, CoreStoreError>
    suspend fun pushDevices(request: PushDevicesRequest): Result<PushDevicesReply, CoreStoreError>
    suspend fun pushPage(request: PushPageRequest): Result<PushPageReply, CoreStoreError>
    suspend fun pushRecord(request: PushRecordRequest): Result<PushRecordReply, CoreStoreError>
    suspend fun pushWindow(request: PushWindowRequest): Result<PushWindowReply, CoreStoreError>
    suspend fun rawHrSamples(request: RawHrSamplesRequest): Result<RawHrSamplesReply, CoreStoreError>
    suspend fun rawRrIntervals(request: RawRrIntervalsRequest): Result<RawRrIntervalsReply, CoreStoreError>
    suspend fun rawSampleCountsByDevice(request: RawSampleCountsByDeviceRequest): Result<RawSampleCountsByDeviceReply, CoreStoreError>
    suspend fun reassignAppleDaily(request: ReassignAppleDailyRequest): Result<ReassignAppleDailyReply, CoreStoreError>
    suspend fun reassignWorkoutsBySource(request: ReassignWorkoutsBySourceRequest): Result<ReassignWorkoutsBySourceReply, CoreStoreError>
    suspend fun recentDaysFlow(request: RecentDaysFlowRequest): Result<RecentDaysFlowReply, CoreStoreError>
    suspend fun recentLiveSessions(request: RecentLiveSessionsRequest): Result<RecentLiveSessionsReply, CoreStoreError>
    suspend fun respSamples(request: RespSamplesRequest): Result<RespSamplesReply, CoreStoreError>
    suspend fun rrIntervals(request: RrIntervalsRequest): Result<RrIntervalsReply, CoreStoreError>
    suspend fun rrTimed(request: RrTimedRequest): Result<RrTimedReply, CoreStoreError>
    suspend fun scoreInputSource(request: ScoreInputSourceRequest): Result<ScoreInputSourceReply, CoreStoreError>
    suspend fun sessionMotionJson(request: SessionMotionJsonRequest): Result<SessionMotionJsonReply, CoreStoreError>
    suspend fun sessionSleepStateJson(request: SessionSleepStateJsonRequest): Result<SessionSleepStateJsonReply, CoreStoreError>
    suspend fun setDayOwner(request: SetDayOwnerRequest): Result<SetDayOwnerReply, CoreStoreError>
    suspend fun skinTempSamples(request: SkinTempSamplesRequest): Result<SkinTempSamplesReply, CoreStoreError>
    suspend fun sleepSession(request: SleepSessionRequest): Result<SleepSessionReply, CoreStoreError>
    suspend fun sleepSessions(request: SleepSessionsRequest): Result<SleepSessionsReply, CoreStoreError>
    suspend fun sleepStateSamples(request: SleepStateSamplesRequest): Result<SleepStateSamplesReply, CoreStoreError>
    suspend fun spo2Samples(request: Spo2SamplesRequest): Result<Spo2SamplesReply, CoreStoreError>
    suspend fun stepSampleBefore(request: StepSampleBeforeRequest): Result<StepSampleBeforeReply, CoreStoreError>
    suspend fun stepSamples(request: StepSamplesRequest): Result<StepSamplesReply, CoreStoreError>
    suspend fun stepSamplesPage(request: StepSamplesPageRequest): Result<StepSamplesPageReply, CoreStoreError>
    suspend fun streamPresence(request: StreamPresenceRequest): Result<StreamPresenceReply, CoreStoreError>
    suspend fun sumWorkoutSteps(request: SumWorkoutStepsRequest): Result<SumWorkoutStepsReply, CoreStoreError>
    suspend fun undoDeleteSleepSession(request: UndoDeleteSleepSessionRequest): Result<UndoDeleteSleepSessionReply, CoreStoreError>
    suspend fun updateSessionMotion(request: UpdateSessionMotionRequest): Result<UpdateSessionMotionReply, CoreStoreError>
    suspend fun updateSessionSleepState(request: UpdateSessionSleepStateRequest): Result<UpdateSessionSleepStateReply, CoreStoreError>
    suspend fun updateSleepSession(request: UpdateSleepSessionRequest): Result<UpdateSleepSessionReply, CoreStoreError>
    suspend fun upsertAppleDaily(request: UpsertAppleDailyRequest): Result<UpsertAppleDailyReply, CoreStoreError>
    suspend fun upsertDailyMetrics(request: UpsertDailyMetricsRequest): Result<UpsertDailyMetricsReply, CoreStoreError>
    suspend fun upsertDevice(request: UpsertDeviceRequest): Result<UpsertDeviceReply, CoreStoreError>
    suspend fun upsertMetricSeries(request: UpsertMetricSeriesRequest): Result<UpsertMetricSeriesReply, CoreStoreError>
    suspend fun upsertScoreInputProvenance(request: UpsertScoreInputProvenanceRequest): Result<UpsertScoreInputProvenanceReply, CoreStoreError>
    suspend fun upsertSleepSessions(request: UpsertSleepSessionsRequest): Result<UpsertSleepSessionsReply, CoreStoreError>
    suspend fun upsertWorkouts(request: UpsertWorkoutsRequest): Result<UpsertWorkoutsReply, CoreStoreError>
    suspend fun v18AuxSamples(request: V18AuxSamplesRequest): Result<V18AuxSamplesReply, CoreStoreError>
    suspend fun whoop4RrIntervals(request: Whoop4RrIntervalsRequest): Result<Whoop4RrIntervalsReply, CoreStoreError>
    suspend fun whoop5RrIntervals(request: Whoop5RrIntervalsRequest): Result<Whoop5RrIntervalsReply, CoreStoreError>
    suspend fun workoutOccupied(request: WorkoutOccupiedRequest): Result<WorkoutOccupiedReply, CoreStoreError>
    suspend fun workouts(request: WorkoutsRequest): Result<WorkoutsReply, CoreStoreError>
    suspend fun workoutsCount(request: WorkoutsCountRequest): Result<WorkoutsCountReply, CoreStoreError>
    suspend fun workoutsPage(request: WorkoutsPageRequest): Result<WorkoutsPageReply, CoreStoreError>
    suspend fun dismissDetected(request: DismissDetectedRequest): Result<DismissalReceipt, CoreStoreError>

    companion object : StorePort by StoreTransfers {
        private var applicationOwner: Context? = null

        // A terminating application must identify itself even if its base context points at a successor.
        private fun Context.storeOwner(): Context = if (this is Application) this else applicationContext

        @Synchronized
        fun attach(context: Context): StoreBinding {
            val owner = context.storeOwner()
            if (applicationOwner === owner) return checkNotNull(binding)
            check(binding == null) { "A store host is already registered" }
            // A context without an application host can only use an already-open native session.
            val registered = StoreBinding(lazy { (owner as? StoreHostProvider)?.createStoreHost() })
            applicationOwner = owner
            binding = registered
            return registered
        }

        @Synchronized
        fun detach(context: Context) {
            if (applicationOwner === context.storeOwner()) binding?.let { detach(it) }
        }

        fun ensureStoreOpen(): Boolean = ensureOpenBlocking(OpenRequest()).isOk

        private object SuppressUiNotification : AbstractCoroutineContextElement(Key) {
            object Key : CoroutineContext.Key<SuppressUiNotification>
        }

        suspend fun <T> withoutUiNotification(block: suspend () -> T): T =
            withContext(SuppressUiNotification) { block() }

        suspend fun shouldNotifyUiForCurrentContext(notifyUi: Boolean): Boolean =
            notifyUi && coroutineContext[SuppressUiNotification.Key] == null

        @Volatile
        internal var binding: StoreBinding? = null
            private set

        /** A second host cannot redirect an existing registration. */
        @Synchronized
        fun attach(host: StoreHost): Result<StoreBinding, CoreStoreError> {
            val current = binding
            if (current != null) {
                return if (current.owns(host)) Result.Ok(current) else Result.Err(CoreStoreError.Refused)
            }
            return Result.Ok(StoreBinding(lazyOf(host)).also { binding = it })
        }

        /** Register the application without resolving startup identity or opening its store. */
        @Synchronized
        fun attachLazy(createHost: () -> StoreHost): StoreBinding {
            check(binding == null) { "A store host is already registered" }
            return StoreBinding(lazy(createHost)).also { binding = it }
        }

        /** Detaching an unused registration must not create its host. */
        @Synchronized
        fun detach(owner: StoreBinding) {
            if (binding === owner) {
                binding = null
                applicationOwner = null
            }
        }

        /** Use the caller's suppression scope for every bridge and legacy writer. */
        suspend fun publish(change: CommittedChange) {
            if (shouldPublish(change)) CoreRuntime.noteDataChanged()
        }

        suspend fun ensureOpen(request: OpenRequest): Result<StoreSession, CoreStoreError> =
            withContext(Dispatchers.IO) { ensureOpenBlocking(request) }

        /** For existing blocking, off-main JNI clients sharing this same open lifecycle. */
        fun ensureOpenBlocking(@Suppress("UNUSED_PARAMETER") request: OpenRequest): Result<StoreSession, CoreStoreError> =
            Result.catchingCancellable({ CoreStoreError.Unavailable }) {
                check(CoreRuntime.available)
                if (!CoreRuntime.running) {
                    val host = checkNotNull(binding?.host)
                    check(host.open(openSeed(host.snapshot())) && CoreRuntime.running)
                }
                StoreSession(CoreRuntime.readerScopeSnapshot().generation)
            }
    }
}

internal object NativeStorePort {
    suspend fun weekBaselines(
        request: WeekBaselinesRequest,
    ): Result<WeekBaselinesReply, CoreStoreError> = withContext(Dispatchers.IO) {
        if (!CoreRuntime.available) {
            return@withContext Result.Err(CoreStoreError.Unavailable)
        }
        val exclusions = readDaysLeftOutIfStoreOpen(request.shownDay)
        val payload = try {
            StoreTransfers.encodeWeekBaselinesRequest(
                request = request,
                daysLeftOut = exclusions.days,
                daysLeftOutUnread = exclusions.unread,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return@withContext Result.Err(CoreStoreError.Invalid)
        }

        val raw = try {
            CoreRuntime.call(StoreTransfers.WEEK_BASELINES_OP, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsatisfiedLinkError) {
            return@withContext Result.Err(CoreStoreError.Unavailable)
        } catch (_: IllegalStateException) {
            return@withContext Result.Err(CoreStoreError.Refused)
        } catch (_: Throwable) {
            return@withContext Result.Err(CoreStoreError.Storage)
        }

        if (raw == null) {
            val err = if (CoreRuntime.refusedByStoreLatch(StoreTransfers.WEEK_BASELINES_OP)) {
                CoreStoreError.Refused
            } else {
                CoreStoreError.Unavailable
            }
            return@withContext Result.Err(err)
        }

        StoreTransfers.decodeWeekBaselinesReply(raw)
    }

    private data class Exclusions(
        val days: List<String>,
        val unread: Boolean,
    )

    private fun readDaysLeftOutIfStoreOpen(shownDay: LocalDate): Exclusions {
        if (!CoreRuntime.running) {
            return Exclusions(days = emptyList(), unread = false)
        }
        val from = shownDay.minusDays(7).toString()
        val to = shownDay.minusDays(1).toString()
        val raw = try {
            CoreRuntime.call(StoreTransfers.DAYS_LEFT_OUT_OP, StoreTransfers.encodeDayRange(from = from, to = to))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return Exclusions(days = emptyList(), unread = true)
        }
        val decoded = StoreTransfers.decodeDaysLeftOutOrNull(raw)
            ?: return Exclusions(days = emptyList(), unread = true)
        return Exclusions(days = decoded, unread = false)
    }
}
