package com.noop.data

import com.noop.core.Float32Base64
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Kotlin's side of the one versioned root snapshot the Swift Core emits
 * (`Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseGoldenSnapshot.swift`). Every field, every nullable
 * type and every enum case below mirrors that file one for one, and the seven files under `spec/golden-snapshots/`
 * are the frozen evidence: `GoldenSnapshotParityTest` decodes all seven through this reader and mutates every object and
 * array element type to prove the strictness is real.
 *
 * Four rules hold here, and the `Json` instance below is configured so none of them can be relaxed by accident:
 *
 *  1. **Unknown keys are refused, at every depth.** `ignoreUnknownKeys = false` applies inside array elements too,
 *     which the hand-rolled reader this replaced did not: it checked only named objects, so a junk key inside
 *     `today.channels[0]` or `programRollups[0]` was accepted.
 *  2. **Missing required keys are refused.** Swift writes an absent measurement as an explicit JSON null.
 *     Standalone DTO defaults cannot supply a key that the Swift snapshot always writes.
 *     The v3 root's `bodyWeightKg` and `bodySex` are the two named exceptions, for the reason given on them: they
 *     record which body was modelled rather than a measurement that was not taken, and Swift omits them where no body
 *     was named, so the fixtures that predate them keep their bytes.
 *  3. **Enums are enums.** Every enumerated wire name is a Kotlin enum constant, so "NOT_A_STAGE" is a decode error.
 *     `GoldenSnapshotEnumParityTest` pins the constants against `spec/golden-snapshots/enum-contract.json`, which the
 *     Swift test generates from the Swift enums themselves.
 *  4. **No clock and no zone.** Instants arrive as epoch seconds or as the UTC ISO string Swift wrote; nothing here
 *     reads the device's clock or its time zone.
 *
 * Compose and the view models never touch this file: it is the data layer's reader, and [GoldenFixtureLoader] is how
 * a debug build boots from one of the fixtures.
 */
object GoldenSnapshotContract {
    /** Must equal `GooseGoldenSnapshot.currentSchemaVersion`. A payload of any other version is refused. */
    const val SCHEMA_VERSION: Int = 3

    class SchemaMismatch(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

    /**
     * The strict reader. Every setting that could hide drift is off: unknown keys throw, nulls stay explicit, nothing
     * is coerced, and relaxed JSON syntax is refused.
     */
    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        ignoreUnknownKeys = false
        explicitNulls = true
        coerceInputValues = false
        isLenient = false
        allowSpecialFloatingPointValues = false
        allowStructuredMapKeys = false
        encodeDefaults = true
        prettyPrint = false
    }

    /** Decodes one golden snapshot, refusing an unknown key, a missing key, a bad enum or the wrong schema version. */
    fun decode(text: String): GoldenSnapshot {
        val snapshot = try {
            val wire = json.parseToJsonElement(text)
            json.decodeFromJsonElement(GoldenSnapshot.serializer(), wire).also {
                verifyGoldenWire(wire, json.encodeToJsonElement(GoldenSnapshot.serializer(), it), "$")
            }
        } catch (e: Exception) {
            throw SchemaMismatch("golden snapshot does not match the contract: ${e.message}", e)
        }
        if (snapshot.schemaVersion != SCHEMA_VERSION) {
            throw SchemaMismatch("schemaVersion ${snapshot.schemaVersion} != $SCHEMA_VERSION")
        }
        return snapshot
    }

    // These shared DTOs also read older standalone replies. The v3/v4 snapshot writers always
    // include these properties when the containing record exists, even for zero nights or a null
    // exclusion count. Leave standalone-only fields (e.g. measures) and conditional tooFew alone.
    private val requiredSnapshotKeysWithDefaults = setOf(
        "hrvNights", "restingHrNights", "sleepNights", "recoveryNights", "leftOut",
        "peakRhrNights", "troughRhrNights", "peakHrvNights", "troughHrvNights",
        "peakRecoveryNights", "troughRecoveryNights",
        "prior7Count", "daysLeftOut", "meanDailyDoseUnit", "dosesLeftOut",
        "lastDayIso", "adherence", "weightAssumed", "isCooldownSatisfied",
    )

    /** Compare with the typed mirror before a default can hide an omission or a quoted number can pass as numeric. */
    internal fun verifyGoldenWire(wire: JsonElement, mirror: JsonElement, path: String) {
        when (wire) {
            is JsonObject -> {
                val expected = mirror as JsonObject
                for (key in expected.keys) {
                    if (key !in wire && key in requiredSnapshotKeysWithDefaults) {
                        throw SchemaMismatch("$path.$key is missing")
                    }
                }
                for ((key, value) in wire) verifyGoldenWire(value, expected.getValue(key), "$path.$key")
            }
            is JsonArray -> wire.forEachIndexed { i, value ->
                verifyGoldenWire(value, (mirror as JsonArray)[i], "$path[$i]")
            }
            is JsonPrimitive -> if (wire.isString != (mirror as JsonPrimitive).isString) {
                throw SchemaMismatch("$path has the wrong scalar type: $wire")
            }
        }
    }

    /** Re-encodes a decoded snapshot. The parity test round-trips every fixture through this to prove nothing drops. */
    fun encode(snapshot: GoldenSnapshot): String = json.encodeToString(GoldenSnapshot.serializer(), snapshot)

    /** The float samples behind a base64 field, NaN holes preserved exactly as Swift wrote them. */
    fun samples(base64: String): FloatArray = Float32Base64.decode(base64)
}

// ------------------------------------------------------------------ enums
// Pinned against `spec/golden-snapshots/enum-contract.json`, which the Swift suite writes from its own `allCases`.

@Serializable
enum class MetricAvailability { MEASURED, MISSING }

@Serializable
enum class CalibrationStage { DAY0_EMPTY, SEEDING, PROVISIONAL, REFINING, CALIBRATED, STALE }

@Serializable
enum class DataSourceKind { PRIMARY_STRAP, IMPORTED_HISTORY, HEALTH_CONNECT, MODEL_ESTIMATE, USER_EDITED }

@Serializable
enum class MetricSourceKind { PRIMARY_STRAP, WHOOP_ARCHIVE, APPLE_HEALTH, HEALTH_CONNECT, CSV_IMPORT }

@Serializable
enum class MetricUnitCode {
    PERCENT, SCORE, MINUTES, MILLISECONDS, BEATS_PER_MINUTE, BREATHS_PER_MINUTE, DEGREES_CELSIUS,
}

@Serializable
enum class HrvMethodCode { RMSSD, SDNN }

@Serializable
enum class MilestoneKind { NOW, BED, NADIR, WAKE }

@Serializable
enum class TrendMetric { HRV, RESTING_HR, SLEEP, RECOVERY, STRAIN }

@Serializable
enum class TrendLane { RECOVERY, SLEEP, HRV, RESTING_HR, SPO2 }

@Serializable
enum class OverlapKind { GLP1_ORAL_ABSORPTION_TIMING, MULTIPLE_STIMULANTS_PRE_SLEEP, ETHANOL_CNS_ACTIVE_OVERLAP }

@Serializable
enum class InjectionSiteCode {
    ABDOMEN_UL, ABDOMEN_UR, ABDOMEN_LR, ABDOMEN_LL, LEFT_DELT, RIGHT_DELT, LEFT_QUAD, RIGHT_QUAD,
    LEFT_GLUTE, RIGHT_GLUTE, VENTROGLUTE_L, VENTROGLUTE_R, SUBLINGUAL, ORAL,
}

@Serializable
enum class DoseUnitCode { MCG, MG, G, ML, IU }

@Serializable
enum class RouteCode {
    ORAL, SUBCUTANEOUS, BUCCAL, SUBLINGUAL, IV_BOLUS, INSUFFLATED, INHALED, INTRAMUSCULAR, RECTAL, TRANSDERMAL,
}

@Serializable
enum class FormulationCode { IMMEDIATE_RELEASE, EXTENDED_BIMODAL }

@Serializable
enum class PresetMode { VIAL_RECONSTITUTION, CAPSULE_TABLET, CLICK_PEN }

@Serializable
enum class EffectTone { NEUTRAL_SILVER, FAVORABLE_EMERALD, UNFAVORABLE_AMBER }

@Serializable
enum class MetricPolarityCode { HIGHER_IS_FAVORABLE, LOWER_IS_FAVORABLE }

@Serializable
enum class ProgramKindCode { STACK, TITRATION, CYCLE, NOF1_TRIAL }

@Serializable
enum class PondLandmark { MOON_SHRINE, ESPRESSO_SHACK, SAILING_PIER, COZY_CAMPFIRE, CEDAR_TRACK, LAB_GREENHOUSE }

@Serializable
enum class PondSlot { NORTH_RIDGE, NORTHEAST_TERRACE, WEST_BANK, EAST_CLEARING, SOUTHWEST_SPIT, SOUTH_PIER }

@Serializable
enum class TwinProp {
    CAPTAINS_HAT, TACKING_DINGHY_MOUNT, SEA_SPRAY_AURA, CARBON_RUNNING_SHOES, TERRY_SWEATBAND, SPEED_LINES_AURA,
    PIXEL_ROAD_BICYCLE, TRI_AERO_HELMET, DRAFTING_TUCK_CAPE, TINY_KETTLEBELL, CHALK_CLAP_AURA,
    KNITTED_BAYER_BLANKET, CAMPFIRE_CHAIR, SLEEP_CAP, LAB_GOGGLES, MOKA_ESPRESSO_POT, MINING_HEADLAMP_0142,
    TINFOIL_NOOTROPIC_CROWN, COACH_PEEK_BUBBLE, SOURDOUGH_LOAF, OCCAMS_RAZOR_CREST, POLARIZED_YACHT_SHADES,
}

@Serializable
enum class AdherenceState {
    COMPLETE, PARTIAL, MISSED, SKIPPED, CYCLE_OFF, CLEAN_WASHOUT, UNSCHEDULED_EXTRA, FUTURE_PLANNED, INACTIVE,
}

// ------------------------------------------------------------------ shared leaves

@Serializable
data class MetricProvenanceDto(
    val source: MetricSourceKind,
    val deviceId: String?,
    val unit: MetricUnitCode,
    val method: HrvMethodCode?,
    val measuredAtEpochSec: Long,
)

@Serializable
data class DayMetricsDto(
    val recoveryPct: Double?,
    val dayStrain: Double?,
    val sleepMinutes: Double?,
    val sleepNeedMinutes: Double?,
    val hrvMs: Double?,
    val restingHrBpm: Double?,
    val source: DataSourceKind,
    val spo2Pct: Double?,
    val respRateBpm: Double?,
    val skinTempDevC: Double?,
    val provenance: Map<String, MetricProvenanceDto>?,
)

@Serializable
data class SpanDto(val startEpochSec: Long, val endEpochSec: Long)

@Serializable
data class InventoryLotDto(
    val id: String,
    val compoundId: String,
    val label: String,
    val mode: PresetMode,
    val remainingAmount: Double,
    val initialAmount: Double,
    val unitLabel: String,
    val concentrationMgPerMl: Double?,
    val remainingDoses: Int?,
    val u100UnitsPerDose: Double?,
    val expiresAtEpochSec: Long?,
    /**
     * The last usable day from VialRule. Older standalone JNI lots can lack the field. Never infer it from
     * [expiresAtEpochSec] in the phone's zone. Both golden readers require the key, allowing an explicit null.
     */
    val lastDayIso: String? = null,
    val isExpired: Boolean,
    val isLow: Boolean,
    val isEmpty: Boolean,
    val depletionDayIso: String?,
)

@Serializable
data class LotSupplyAlertDto(
    val lotId: String,
    val compoundId: String,
    val label: String,
    val remainingDoses: Int?,
    val u100UnitsPerDose: Double?,
    val isExpired: Boolean,
    val isLow: Boolean,
    val isEmpty: Boolean,
    val depletionDayIso: String?,
)

@Serializable
data class BodyResponseCueDto(
    val compoundId: String,
    val metricKey: String,
    val headline: String,
    val detail: String,
    val isAbstained: Boolean,
)

@Serializable
data class DueCheckInDto(
    val slotKey: String,
    val scheduleId: String,
    val compoundId: String,
    val doseAmount: Double,
    val doseUnit: DoseUnitCode,
    val scheduledEpochSec: Long,
    val stepIndex: Int,
    val isWeeklyOrMultiDay: Boolean,
    val sameCompoundTakenTodayMg: Double?,
)

@Serializable
data class DueGroupItemDto(
    val scheduleId: String,
    val compoundId: String,
    val compoundName: String,
    val amount: Double,
    val unit: DoseUnitCode,
    val route: RouteCode,
    val formulation: FormulationCode,
    val stepLabel: String,
    val slotKey: String,
    val recommendedSite: InjectionSiteCode?,
)

@Serializable
data class DueGroupDto(
    val id: String,
    val title: String,
    val dayIso: String,
    val dueAtEpochSec: Long,
    val programId: String?,
    val stackRecipeId: String?,
    val items: List<DueGroupItemDto>,
)

/**
 * Swift `DosesLeftOut`: stored doses that are in no level and no sum, because nobody knows how much they were in the unit the
 * compound is measured in. Null when there are none. A page prints [text] as it is.
 */
@Serializable
data class DosesLeftOutDto(
    val count: Int,
    val withoutAmount: Int,
    val withoutStrength: Int,
    val inOtherUnit: Int,
    /** Stored, and the row cannot be read. */
    val unreadable: Int,
    val text: String,
)

@Serializable
data class BiomarkerIntervalDto(
    val markerKey: String,
    val displayName: String,
    val unit: String,
    val latestDate: String,
    val latestValue: Double,
    val latestBand: String,
    val previousDate: String?,
    val previousValue: Double?,
    val absoluteDelta: Double?,
    val percentDelta: Double?,
    val linkedCompoundId: String?,
    /** By day, in [meanDailyDoseUnit]. Null when no dose can be added up, and then [dosesLeftOut] says why. */
    val meanDailyDoseCanonical: Double?,
    val meanDailyDoseUnit: DoseUnitCode? = null,
    val dosesLeftOut: DosesLeftOutDto? = null,
    val cumulativeExposureAuc: Double?,
    val intervalAdherencePct: Double?,
    val activeProgramIds: List<String>,
    val provenanceNote: String,
)

@Serializable
data class SimilarDayMatchDto(
    val dayIso: String,
    val doseCanonical: Double,
    val rhrDeltaBpm: Double?,
    val hrvDeltaMs: Double?,
    val deepDeltaMin: Double?,
    val nadirShiftMin: Double?,
)

@Serializable
data class DailyPkExposureDto(
    val dayIso: String,
    val peakCanonical: Double,
    val troughCanonical: Double,
    val bedtimeCanonical: Double?,
    val auc24CanonicalHours: Double,
)

@Serializable
data class ProgramPhaseBandDto(
    val startDayIdx: Int,
    val endDayIdx: Int,
    val label: String,
    val isCycleOff: Boolean,
)

// ------------------------------------------------------------------ today

@Serializable
data class StreamChannelDto(
    val compoundId: String,
    val slot: Int,
    val weight: Double,
    val peakInHistoryCanonical: Double,
    val displayUnitLabel: String,
    /** The doses of this compound that are in none of this curve. */
    val dosesLeftOut: DosesLeftOutDto? = null,
    /** Base64 little-endian float32; NaN is a missing sample, never 0. Decode with [GoldenSnapshotContract.samples]. */
    val samples: String,
    val rawCanonicalSamples: String,
)

@Serializable
data class MilestoneDto(val kind: MilestoneKind, val epochSec: Long)

@Serializable
data class CaffeineDto(val activeNowMg: Double, val atBedtimeMg: Double)

@Serializable
data class MomentumDto(val dayIso: String, val metToday: Boolean, val streakDays: Int, val metLast7: Int)

@Serializable
data class UnlockedPropDto(val prop: TwinProp, val firstUnlockedDayIso: String)

@Serializable
data class LandmarkTierDto(val id: PondLandmark, val slot: PondSlot, val tier: Int)

@Serializable
data class TwinDto(
    val level: Int,
    val lifetimeXp: Long,
    val wornDays: Int,
    val unlockedGearMask: Long,
    val unlockedProps: List<UnlockedPropDto>,
    val landmarks: List<LandmarkTierDto>,
)

/** One dose taken inside the biological day and not after the capture. */
@Serializable
data class DoseMarkDto(val compoundId: String, val takenAtEpochSec: Long)

@Serializable
data class TodayDto(
    /** The biological day: local 04:00 on this date through 03:59:59 the next morning. */
    val dayIso: String,
    val streamWindowStartEpochSec: Long,
    /** Local 04:00 the next morning. A DST day is 23 h or 25 h wide, so never assume 86,400 s. */
    val streamWindowEndEpochSec: Long,
    val sampleCount: Int,
    val nowEpochSec: Long,
    val bedtimeEpochSec: Long,
    val metrics: DayMetricsDto,
    val channels: List<StreamChannelDto>,
    val milestones: List<MilestoneDto>,
    val doseMarks: List<DoseMarkDto>,
    val sleepArc: SpanDto?,
    val caffeine: CaffeineDto,
    val momentum: MomentumDto,
    val dueCheckIns: List<DueCheckInDto>,
    val twin: TwinDto,
    val dueGroups: List<DueGroupDto>,
    val activeLotAlerts: List<LotSupplyAlertDto>,
    val empiricalResponseCues: List<BodyResponseCueDto>,
)

// ------------------------------------------------------------------ substances

@Serializable
data class RiverDto(
    val compoundId: String,
    val slot: Int,
    val displayUnitLabel: String,
    val peakCanonical: Double,
    val centralSamples: String,
    val totalSamples: String,
)

@Serializable
data class OnBoardDto(
    val compoundId: String,
    val displayUnitLabel: String,
    val activeNowCanonical: Double,
    /** The doses of this compound that are in none of this level. The row prints [DosesLeftOutDto.text] beside it. */
    val dosesLeftOut: DosesLeftOutDto? = null,
    val clearBelowEpochSec: Long?,
    /** The wearer's own half-life, overrides applied; null for a model that has none (an ethanol BAC). */
    val halfLifeHours: Double?,
    /** What the engine says is left an hour from now, as a fraction of the level now; null where it has no curve. */
    val fractionRemainingInOneHour: Double?,
)

@Serializable
data class ForecastDto(
    val scheduleId: String,
    val compoundId: String,
    val startEpochSec: Long,
    val stepSec: Long,
    val plannedDoseEpochsSec: List<Long>,
    val centralSamples: String,
)

@Serializable
data class OverlapDto(
    val kind: OverlapKind,
    val compoundIds: List<String>,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val headline: String,
    val detail: String,
    val citation: String,
)

@Serializable
data class StackRecipeDto(
    val id: String,
    val name: String,
    val signature: String,
    val timingLabel: String,
    val defaultHourMin: Int?,
    val itemCount: Int,
)

@Serializable
data class ProgramSummaryDto(
    val id: String,
    val title: String,
    val kind: ProgramKindCode,
    val startDayIso: String,
    val endDayIso: String?,
    val active: Boolean,
    val cycleOnDays: Int?,
    val cycleOffDays: Int?,
    val adherencePct: Double?,
    /** What [adherencePct] is a share of. With too few doses due there is no share, and the page prints these two counts. */
    val adherence: AdherenceScopeWindowDto? = null,
    val peakCanonical: Double?,
    val troughCanonical: Double?,
    val trialStatusBadge: String?,
)

@Serializable
data class SubstancesDto(
    val riverStartEpochSec: Long,
    val riverEndEpochSec: Long,
    val sampleCount: Int,
    val nowEpochSec: Long,
    val rivers: List<RiverDto>,
    val onBoard: List<OnBoardDto>,
    val onBoardMassTotalMg: Double,
    val forecasts: List<ForecastDto>,
    val overlaps: List<OverlapDto>,
    val dueCheckIns: List<DueCheckInDto>,
    val stackRecipes: List<StackRecipeDto>,
    val programs: List<ProgramSummaryDto>,
    val inventoryLots: List<InventoryLotDto>,
    val siteRecommendations: Map<String, InjectionSiteCode>,
)

// ------------------------------------------------------------------ trends

@Serializable
data class TrendSeriesDto(
    val metric: TrendMetric,
    val days: Int,
    val startDayIso: String,
    val values: String,
    val rolling7: String,
)

@Serializable
data class TrendSummaryDto(
    val metric: TrendMetric,
    val last7Mean: Double?,
    val prior7Mean: Double?,
    val delta: Double?,
    val last7Count: Int,
    /** The days the week before rests on. */
    val prior7Count: Int = 0,
)

@Serializable
data class TrendLaneDto(
    val lane: TrendLane,
    val days: Int,
    val startDayIso: String,
    val values: String,
    val rolling7: String,
)

@Serializable
data class TrendLaneSummaryDto(
    val lane: TrendLane,
    val last7Mean: Double?,
    val prior7Mean: Double?,
    val delta: Double?,
    val last7Count: Int,
    /** The days the week before rests on. */
    val prior7Count: Int = 0,
)

@Serializable
data class TrendOverlayDto(
    val compoundId: String,
    val slot: Int,
    val days: Int,
    val pkMeanCanonical: String,
    val preStartBaselineRhrBpm: Double?,
    val recent14dMeanRhrBpm: Double?,
    val deltaRhrBpm: Double?,
    val preStartBaselineHrvMs: Double?,
    val recent14dMeanHrvMs: Double?,
    val deltaHrvMs: Double?,
    val pkPeakCanonical: String?,
    val pkTroughCanonical: String?,
    val doseDays: List<Int>?,
    val programPhaseBands: List<ProgramPhaseBandDto>?,
)

@Serializable
data class TrendMeasureWindowDto(val days: Int, val startDayIso: String, val values: String, val rolling7: String)

/** A measurement of the Trends list that the canvas does not draw, by the rule and with the fields of [TrendSummaryDto]. */
@Serializable
data class TrendMeasureDto(
    val metric: String,
    val series: List<TrendMeasureWindowDto>,
    val last7Mean: Double?,
    val prior7Mean: Double?,
    val delta: Double?,
    val last7Count: Int,
    val prior7Count: Int,
)

@Serializable
data class TrendsDto(
    val endDayIso: String,
    val series: List<TrendSeriesDto>,
    val summaries: List<TrendSummaryDto>,
    val overlays: List<TrendOverlayDto>,
    /** Null when no input day carried an SpO2 value. The key is always present. */
    val spo2Lanes: List<TrendLaneDto>?,
    val spo2Summary: TrendLaneSummaryDto?,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val similarDayMatches: List<SimilarDayMatchDto>,
    /** The rest and sick days left out of both weeks; null when they could not be read. */
    val daysLeftOut: List<String>? = emptyList(),
    /** Only in an answer to days that carry one of them. */
    val measures: List<TrendMeasureDto> = emptyList(),
)

// ------------------------------------------------------------------ dose detail

@Serializable
data class DoseDetailTabDto(
    val metricKey: String,
    val polarity: MetricPolarityCode,
    val nWith: Int,
    val nWithout: Int,
    val meanWith: Double,
    val meanWithout: Double,
    val meanDiff: Double,
    val lag1Rho: Double,
    val ar1Vif: Double,
    val adjustedCiLow: Double,
    val adjustedCiHigh: Double,
    val rawP: Double?,
    val holmP: Double?,
    val powered: Boolean,
    val tone: EffectTone,
)

@Serializable
data class DoseDetailKdeDto(
    val metricKey: String,
    val bandwidthWith: Double,
    val grid: String,
    val densityWith: String,
    val densityWithout: String,
)

@Serializable
data class DoseDetailImpactDto(
    val canonical: String,
    val displayName: String,
    val outcome: String,
    val nYes: Int,
    val nNo: Int,
    val lagDays: Int,
    val effectDelta: Double?,
    val ciLow: Double?,
    val ciHigh: Double?,
    val pValue: Double?,
    val adjustedP: Double?,
    val byRejected: Boolean,
    val ranked: Boolean,
    /** Answered days left out as a rest or sick day, for the day or for the night it is compared with. */
    val leftOut: Int = 0,
)

@Serializable
data class DoseDetailDto(
    val compoundId: String,
    val startDayIso: String,
    val days: Int,
    val tabs: List<DoseDetailTabDto>,
    val kde: DoseDetailKdeDto?,
    val impact: List<DoseDetailImpactDto>,
    val byAdjustedP: List<Double>,
    val dailyExposure: List<DailyPkExposureDto>,
    val similarDays: List<SimilarDayMatchDto>,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val activeLot: InventoryLotDto?,
    val siteHistory: List<InjectionSiteCode>,
)

// ------------------------------------------------------------------ overlay, calibration, adherence, rollups

@Serializable
data class PkOverlayLaneDto(
    val compoundId: String,
    val slot: Int,
    val percentOfPeak: List<Double>,
    val peakCanonical: Double,
    val displayUnitLabel: String,
)

@Serializable
data class PkOverlayDto(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val epochsSec: List<Long>,
    val lanes: List<PkOverlayLaneDto>,
    /** `Assumes 75 kg`, beside the lane of alcohol. Null when the weight was given, or there is no such lane. */
    val weightAssumed: String? = null,
)

@Serializable
data class CalibrationDto(
    val currentNights: Int,
    /** `Baselines.minNightsSeed`: the count that actually gates Recovery. */
    val requiredNights: Int,
    val trustedNights: Int,
    val isCalibrated: Boolean,
    val stage: CalibrationStage,
    val progressDescriptor: String,
)

/** A dose logged by hand that fills no slot, beside a due dose of its compound (Swift `NearDose`). */
@Serializable
data class LoggedByHandDto(
    val doseId: String,
    val takenAtSec: Long,
    /** Null, with [unit], when the amount was not recorded. */
    val amount: Double? = null,
    val unit: DoseUnitCode? = null,
)

@Serializable
data class AdherenceDayDto(
    val dayIso: String,
    val stateCode: AdherenceState,
    val dueCount: Int,
    val takenCount: Int,
    val unscheduledCount: Int,
    val meanTimingDeltaMinutes: Double?,
    val sitesUsed: List<InjectionSiteCode>,
    val titrationStepUpLabel: String?,
    /** Each once. The golden files have none. */
    val loggedByHand: List<LoggedByHandDto> = emptyList(),
)

@Serializable
data class AdherenceScopeWindowDto(
    val taken: Int,
    val due: Int,
    val fromDay: String,
    val toDay: String,
    /** Under four doses were due, so there is no share. The page prints [taken] and [due], and takes no other share in its place. */
    val tooFew: Boolean = false,
)

@Serializable
data class AdherenceSummaryDto(
    val fromDayIso: String,
    val toDayIso: String,
    val adherence7dPct: Double?,
    val adherence28dPct: Double?,
    val adherence90dPct: Double? = null,
    val programAdherencePct: Double?,
    val scope7d: AdherenceScopeWindowDto? = null,
    val scope28d: AdherenceScopeWindowDto? = null,
    val scope90d: AdherenceScopeWindowDto? = null,
    val scopeProgram: AdherenceScopeWindowDto? = null,
    val totalDueItems: Int,
    val totalTakenItems: Int,
    val completeDays: Int,
    val partialDays: Int,
    val missedDays: Int,
    val cycleOffDays: Int,
    val washoutDays: Int,
    val meanAbsTimingDeltaMinutes: Double?,
    val days: List<AdherenceDayDto>,
)

@Serializable
data class MetricDeltaDto(
    val baselineMean: Double?,
    val baselineMedian: Double?,
    val baselineIqr: Double?,
    val onProgramMean: Double?,
    val onProgramMedian: Double?,
    val onProgramIqr: Double?,
    val deltaMean: Double?,
    val baselineSampleCount: Int,
    val onProgramSampleCount: Int,
    val isAbstained: Boolean,
)

@Serializable
data class ProgramRollupDto(
    val programId: String,
    val title: String,
    val startDayIso: String,
    val endDayIso: String?,
    val preProgramBaselineDays: Int,
    val onProgramMetricDays: Int,
    val progressBanner: String?,
    val dosesTaken: Int,
    val dosesPlanned: Int,
    val adherencePct: Double?,
    val rhrDelta: MetricDeltaDto,
    val hrvDelta: MetricDeltaDto,
    val recoveryDelta: MetricDeltaDto,
    val deepDelta: MetricDeltaDto,
    val remDelta: MetricDeltaDto,
    val bodyWeightDelta: MetricDeltaDto,
    val bodyWeightDeltaKg: Double?,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val trialStatusBadge: String?,
)

@Serializable
data class MetricAvailabilityDto(
    val key: String,
    val days: Int,
    val scoredDays: Int,
    val availability: MetricAvailability,
    val mean: Double?,
    val last7Mean: Double?,
    val prior7Mean: Double?,
    val delta: Double?,
)

@Serializable
data class BaselineStatsDto(
    val count: Int,
    val mean: Double?,
    val sd: Double?,
    val median: Double?,
    val p25: Double?,
    val p75: Double?,
    val min: Double?,
    val max: Double?,
)

@Serializable
data class BaselineComparisonDto(
    val key: String,
    val latest: Double?,
    val baseline: BaselineStatsDto,
    val deltaFromBaseline: Double?,
    val zScore: Double?,
    val bandLow: Double?,
    val bandHigh: Double?,
    val isCalibrated: Boolean,
)

@Serializable
data class AlignedNightDto(
    val offset: Int,
    val scoredEvents: Int,
    val hrvMs: Double?,
    val restingHrBpm: Double?,
    val sleepMinutes: Double?,
    val recoveryPct: Double?,
    /** On how many nights each of the four means rests. */
    val hrvNights: Int = 0,
    val restingHrNights: Int = 0,
    val sleepNights: Int = 0,
    val recoveryNights: Int = 0,
)

@Serializable
data class AlignedNightsDto(
    val compoundId: String,
    val eventCount: Int,
    val requiredEvents: Int,
    val isAbstained: Boolean,
    val nights: List<AlignedNightDto>,
    val hrvDeltaMs: Double?,
    val rhrDeltaBpm: Double?,
    val sleepDeltaMinutes: Double?,
    /** Rest and sick nights near a dose night, left out. Null when those days could not be read. */
    val leftOut: Int? = 0,
)

// ------------------------------------------------------------------ root

/** One stretch of the snapshot's span in one IANA zone; `startsAtUtcIso` is null on the first. */
@Serializable
data class ZoneSegmentDto(val startsAtUtcIso: String?, val timeZoneId: String)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GoldenSnapshot(
    val schemaVersion: Int,
    val fixtureId: String,
    /** UTC, with milliseconds: 2026-03-08T16:00:00.000Z. */
    val capturedAtUtcIso: String,
    val timeZoneId: String,
    /** Every zone the span crosses, in order: a local time is read through the segment that covers its instant. */
    val zoneTimeline: List<ZoneSegmentDto>,
    /** The 04:00-to-03:59 local day `capturedAtUtcIso` belongs to. */
    val biologicalDay: String,
    val today: TodayDto,
    val substances: SubstancesDto,
    val trends: TrendsDto,
    val doseDetails: List<DoseDetailDto>,
    val pkOverlay: PkOverlayDto,
    val calibration: CalibrationDto,
    val adherenceSummary: AdherenceSummaryDto,
    val programRollups: List<ProgramRollupDto>,
    val metricAvailability: List<MetricAvailabilityDto>,
    val baselineComparisons: List<BaselineComparisonDto>,
    val alignedNights: List<AlignedNightsDto>,
    /**
     * The body the fixture's ethanol rows were modelled on, recorded beside the numbers: Widmark's volume is
     * `weight × r` and `r` is 0.68 male / 0.55 female / 0.615 otherwise, so a BAC means nothing without them. Today
     * only `06_alcohol_with_body` carries a body; `GooseGoldenSnapshot` writes the pair or neither.
     *
     * These two are the only root properties Swift omits instead of writing
     * as an explicit `null` (rule 2 above has them as its two named exceptions, for the reason its Swift side gives:
     * they record which body was modelled, not a measurement that is missing). The default is what lets fixtures 00 to
     * 05 keep the exact bytes they had before the fields existed, with no schema version moving on either side, and
     * `@EncodeDefault(NEVER)` keeps [encode] byte-exact for those files by omitting the pair again when it is absent.
     * Strictness is untouched: `ignoreUnknownKeys` is still false, so an unknown key anywhere is still a decode error.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bodyWeightKg: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bodySex: String? = null,
)

// ================================================================== schemaVersion = 4 (dual-lane; v3 above untouched)

/** Current v4 schema version matching Swift `GooseGoldenSnapshotV4.currentSchemaVersion`. */
const val GOLDEN_SCHEMA_VERSION_V4: Int = 4

/** Strict decoder for `schemaVersion = 4` fixtures (`spec/golden-snapshots/v4/`). */
fun GoldenSnapshotContract.decodeV4(text: String): GoldenSnapshotV4Dto {
    val snapshot = try {
        val wire = json.parseToJsonElement(text)
        json.decodeFromJsonElement(GoldenSnapshotV4Dto.serializer(), wire).also {
            verifyGoldenWire(wire, json.encodeToJsonElement(GoldenSnapshotV4Dto.serializer(), it), "$")
        }
    } catch (e: Exception) {
        throw GoldenSnapshotContract.SchemaMismatch("golden snapshot v4 does not match the contract: ${e.message}", e)
    }
    if (snapshot.schemaVersion != GOLDEN_SCHEMA_VERSION_V4) {
        throw GoldenSnapshotContract.SchemaMismatch("schemaVersion ${snapshot.schemaVersion} != $GOLDEN_SCHEMA_VERSION_V4")
    }
    if (snapshot.today.membership.sampledChannelIds.size > 12) {
        throw GoldenSnapshotContract.SchemaMismatch("today.membership.sampledChannelIds exceeds 12")
    }
    if (snapshot.today.membership.ringedIds.size > 2) {
        throw GoldenSnapshotContract.SchemaMismatch("today.membership.ringedIds exceeds 2")
    }
    return snapshot
}

/** Re-encodes a v4 golden snapshot with strict explicit-null formatting. */
fun GoldenSnapshotContract.encodeV4(snapshot: GoldenSnapshotV4Dto): String =
    json.encodeToString(GoldenSnapshotV4Dto.serializer(), snapshot)

// ---- v4 Enums (`spec/golden-snapshots/v4/enum-contract.json`) ----

@Serializable
enum class BiomarkerBandV4 { OPTIMAL, STANDARD, OUT_OF_RANGE, QUALITATIVE }

@Serializable
enum class InjectionSitePolicyCode { ROTATE_ALL, ABDOMEN_4QUAD, DELT_LR, QUAD_LR, GLUTE_LR, NONE }

@Serializable
enum class ScheduleStepKindCode { ACTIVE, WASHOUT, TAPER }

@Serializable
enum class StepAdvanceModeCode { CALENDAR, ACTUAL_DOSE_ALIGNED }

@Serializable
enum class StackUndoStatusCode {
    UNDONE, EXPIRED, ALREADY_UNDONE, OWNERSHIP_MISMATCH, STALE_GENERATION, CORRUPT_OR_MISSING_RECEIPT, CHANGED_SINCE,
}

@Serializable
enum class PhaseLockTriggerCode { CHRONO, SLEEP_ONSET, DINNER, LAST_CAF, HR_NADIR }

// ---- v4 Fence Tokens (`V4Snapshots.swift`) ----

@Serializable
data class CoreFenceTokenDto(
    val storeGeneration: Long,
    val coreStoreRevision: Long,
)

@Serializable
data class JournalFenceTokenDto(
    val storeGeneration: Long,
    val journalRevision: Long,
)

@Serializable
data class CompositeFenceTokenDto(
    val storeGeneration: Long,
    val coreStoreRevision: Long,
    val journalRevision: Long,
    val foodRevision: Long,
)

// ---- v4 Biomarkers ----

@Serializable
data class BiomarkerDrawPointV4Dto(
    val markerKey: String,
    val displayName: String,
    val date: String,
    val value: Double?,
    val valueText: String?,
    val unit: String,
    val band: BiomarkerBandV4,
    val referenceText: String?,
    val previousDate: String?,
    val absoluteDelta: Double?,
    val percentDelta: Double?,
)

// ---- v4 Today & Substances ----

@Serializable
data class ChannelMembershipV4Dto(
    val eligibleDrawableIds: List<String>,
    val onBoardIds: List<String>,
    val sampledChannelIds: List<String>,
    val omittedChannelIds: List<String>,
    val ringedIds: List<String>,
    val intakeOnlyIds: List<String>,
    val headlineSummary: String,
)

@Serializable
data class TodaySnapshotV4Dto(
    val dayIso: String,
    val streamWindowStartEpochSec: Long,
    val streamWindowEndEpochSec: Long,
    val sampleCount: Int,
    val nowEpochSec: Long,
    val bedtimeEpochSec: Long,
    val metrics: DayMetricsDto,
    val membership: ChannelMembershipV4Dto,
    val channels: List<StreamChannelDto>,
    val milestones: List<MilestoneDto>,
    val doseMarks: List<DoseMarkDto>,
    val sleepArc: SpanDto?,
    val caffeine: CaffeineDto,
    val momentum: MomentumDto,
    val dueCheckIns: List<DueCheckInDto>,
    val twin: TwinDto,
    val dueGroups: List<DueGroupDto>,
    val activeLotAlerts: List<LotSupplyAlertDto>,
    val empiricalResponseCues: List<BodyResponseCueDto>,
)

@Serializable
data class VialBenchLotCardDto(
    val id: String,
    val compoundId: String,
    val presetId: String?,
    val label: String,
    val mode: PresetMode,
    val isActiveDraw: Boolean,
    val vialMg: Double?,
    val diluentMl: Double?,
    val concentrationMgPerMl: Double?,
    val targetDoseAmount: Double?,
    val targetDoseUnit: DoseUnitCode?,
    val drawMl: Double?,
    val u100UnitsPerDose: Double?,
    val initialAmount: Double,
    val remainingAmount: Double,
    val unitLabel: String,
    val remainingDoses: Int?,
    val lowThreshold: Double,
    val isLow: Boolean,
    val expiresAtEpochSec: Long?,
    val expiresAtUtcMs: Long?,
    val isExpired: Boolean,
)

@Serializable
data class SiteRotationRingDto(
    val compoundId: String,
    val route: RouteCode,
    val recommendedSite: InjectionSiteCode?,
    val lastUsedSite: InjectionSiteCode?,
    val daysSinceBySite: Map<String, Int?>,
    val cooldownDays: Int,
    val isCooldownSatisfied: Boolean? = null,
    val candidateOrder: List<InjectionSiteCode>,
    val reason: String,
)

@Serializable
data class SiteRotationStatusDto(
    val recommendedSite: InjectionSiteCode?,
    val lastUsedSite: InjectionSiteCode?,
    val daysSinceBySite: Map<String, Int?>,
    val cooldownDays: Int,
    val isCooldownSatisfied: Boolean? = null,
    val historyState: kotlinx.serialization.json.JsonElement? = null,
    val candidateOrder: List<InjectionSiteCode>,
    val reason: String,
)

@Serializable
data class VialBenchSnapshotDto(
    val asOfUtcIso: String,
    val lots: List<VialBenchLotCardDto>,
    val siteRings: List<SiteRotationRingDto>,
)

@Serializable
data class SubstancesSnapshotV4Dto(
    val riverStartEpochSec: Long,
    val riverEndEpochSec: Long,
    val sampleCount: Int,
    val nowEpochSec: Long,
    val rivers: List<RiverDto>,
    val onBoard: List<OnBoardDto>,
    val onBoardMassTotalMg: Double,
    val intakeOnlyIds: List<String>,
    val forecasts: List<ForecastDto>,
    val overlaps: List<OverlapDto>,
    val dueCheckIns: List<DueCheckInDto>,
    val stackRecipes: List<StackRecipeDto>,
    val programs: List<ProgramSummaryDto>,
    val inventoryLots: List<InventoryLotDto>,
    val siteRings: List<SiteRotationRingDto>,
)

// ---- v4 Trends ----

@Serializable
data class TrendSeriesV4Dto(
    val metric: TrendMetric,
    val days: Int,
    val startDayIso: String,
    val values: String,
    val rolling7: String,
    val measuredMask: List<Boolean>,
    val scoredDays: Int,
)

@Serializable
data class TrendLaneV4Dto(
    val lane: TrendLane,
    val days: Int,
    val startDayIso: String,
    val values: String,
    val rolling7: String,
    val measuredMask: List<Boolean>,
    val scoredDays: Int,
)

@Serializable
data class TrendsSnapshotV4Dto(
    val endDayIso: String,
    val series: List<TrendSeriesV4Dto>,
    val summaries: List<TrendSummaryDto>,
    val overlays: List<TrendOverlayDto>,
    val spo2Lanes: List<TrendLaneV4Dto>?,
    val spo2Summary: TrendLaneSummaryDto?,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val biomarkerDraws: List<BiomarkerDrawPointV4Dto>,
    val similarDayMatches: List<SimilarDayMatchDto>,
    /** The rest and sick days left out of both weeks; null when they could not be read. */
    val daysLeftOut: List<String>? = emptyList(),
)

// ---- v4 Program Rollups ----

@Serializable
data class PeakVsTroughSnapshotV4Dto(
    val compoundId: String,
    val peakDayCount: Int,
    val troughDayCount: Int,
    val peakRhrMean: Double?,
    val troughRhrMean: Double?,
    val peakHrvMean: Double?,
    val troughHrvMean: Double?,
    val peakRecoveryMean: Double?,
    val troughRecoveryMean: Double?,
    /** On how many nights each mean rests. */
    val peakRhrNights: Int = 0,
    val troughRhrNights: Int = 0,
    val peakHrvNights: Int = 0,
    val troughHrvNights: Int = 0,
    val peakRecoveryNights: Int = 0,
    val troughRecoveryNights: Int = 0,
)

@Serializable
data class ProgramStepRollupSnapshotV4Dto(
    val stepIndex: Int,
    val stepLabel: String,
    val daysInPhase: Int,
    val dosesTaken: Int,
    val dosesPlanned: Int,
    val adherencePct: Double?,
    val meanActualDoseCanonical: Double?,
    val meanPeakExposure: Double?,
    val meanTroughExposure: Double?,
    val rhrDelta: MetricDeltaDto,
    val hrvDelta: MetricDeltaDto,
    val recoveryDelta: MetricDeltaDto,
    val deepDelta: MetricDeltaDto,
    val remDelta: MetricDeltaDto,
    val stressDelta: MetricDeltaDto,
    val hrNadirShiftMinDelta: MetricDeltaDto,
    val bodyWeightKgDelta: MetricDeltaDto,
)

@Serializable
data class ProgramRollupSnapshotV4Dto(
    val programId: String,
    val title: String,
    val startDayIso: String,
    val endDayIso: String?,
    val preProgramBaselineDays: Int,
    val onProgramMetricDays: Int,
    val progressBanner: String?,
    val dosesTaken: Int,
    val dosesPlanned: Int,
    val adherencePct: Double?,
    val rhrDelta: MetricDeltaDto,
    val hrvDelta: MetricDeltaDto,
    val recoveryDelta: MetricDeltaDto,
    val deepDelta: MetricDeltaDto,
    val remDelta: MetricDeltaDto,
    val overallStressDelta: MetricDeltaDto,
    val overallHrNadirShiftMinDelta: MetricDeltaDto,
    val bodyWeightDelta: MetricDeltaDto,
    val bodyWeightDeltaKg: Double?,
    val peakDaysVsTroughDays: PeakVsTroughSnapshotV4Dto?,
    val stepRollups: List<ProgramStepRollupSnapshotV4Dto>,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val trialStatusBadge: String?,
)

// ---- v4 Dose Detail (Honest Gating) ----

@Serializable
data class DistributionSummaryDto(
    val median: Double,
    val q1: Double,
    val q3: Double,
    val iqr: Double,
)

@Serializable
data class DoseDetailTabV4Dto(
    val metricKey: String,
    val polarity: MetricPolarityCode,
    val nWith: Int,
    val nWithout: Int,
    val status: String,
    val progressLabel: String,
    val isCalibrated: Boolean,
    val meanWith: Double?,
    val meanWithout: Double?,
    val meanDiff: Double?,
    val lag1Rho: Double?,
    val ar1Vif: Double?,
    val adjustedCiLow: Double?,
    val adjustedCiHigh: Double?,
    val rawP: Double?,
    val holmP: Double?,
    val tone: EffectTone,
    val withPoints: List<Double>,
    val withoutPoints: List<Double>,
    val withSummary: DistributionSummaryDto?,
    val withoutSummary: DistributionSummaryDto?,
)

@Serializable
data class DoseDetailSnapshotV4Dto(
    val compoundId: String,
    val startDayIso: String,
    val days: Int,
    val tabs: List<DoseDetailTabV4Dto>,
    val kde: DoseDetailKdeDto?,
    val impact: List<DoseDetailImpactDto>,
    val byAdjustedP: List<Double>?,
    val dailyExposure: List<DailyPkExposureDto>,
    val similarDays: List<SimilarDayMatchDto>,
    val biomarkerDeltas: List<BiomarkerIntervalDto>,
    val activeLot: InventoryLotDto?,
    val siteHistory: List<InjectionSiteCode>,
    val fenceToken: JournalFenceTokenDto?,
    val nextCursor: String?,
)

// ---- v4 Lazy Typed RPC Snapshots ----

@Serializable
data class Spacetime36hSnapshotDto(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val hrStepSec: Int,
    val hrBinned60s: String,
    val sleepStages30s: List<SleepStageSpanDto>,
    val pkTrackIds: List<String>,
    val events: List<EventMarkDto>,
    val gaps: List<GapSpanDto>,
    val unmeasuredTailMinutes: Int,
) {
    @Serializable
    data class SleepStageSpanDto(val startEpochSec: Long, val endEpochSec: Long, val stage: String)

    @Serializable
    data class EventMarkDto(val epochSec: Long, val kind: String, val compoundId: String?, val slot: Int?, val label: String)

    @Serializable
    data class GapSpanDto(val startEpochSec: Long, val endEpochSec: Long, val durationSec: Double)
}

@Serializable
data class RrWindowSnapshotDto(
    val windowStartEpochSec: Long,
    val windowDurationSec: Double,
    val beatOffsetsMs: List<Int>,
    val rrIntervalsMs: String,
    val sourceProvenance: List<String>,
    val gaps: List<Spacetime36hSnapshotDto.GapSpanDto>,
)

@Serializable
data class HardwareConsoleSnapshotDto(
    val batteryPct: Double?,
    val batteryVoltageMv: Int?,
    val batteryRemainingHours: Double?,
    val drainSlopePctPerHour: Double?,
    val drainSource: String,
    val batterySeries14d: List<BatteryDrainPointDto>,
    val bondState: String,
    val pendingRawBatches: Int,
    val coldBytes: Long,
    val hotBytes: Long,
    val alarmVerdict: String?,
    val ecgReady: Boolean,
    val imuReady: Boolean,
    val storeLatched: Boolean,
    val schemaVersion: Int,
    val availabilityStatus: String,
) {
    @Serializable
    data class BatteryDrainPointDto(val epochSec: Long, val socPct: Double, val voltageMv: Int?, val charging: Boolean?)
}

@Serializable
data class PhaseLockNightCurvesPageDto(
    val trigger: PhaseLockTriggerCode,
    val anchorDependencyKind: String,
    val coreFence: CoreFenceTokenDto?,
    val compositeFence: CompositeFenceTokenDto?,
    val cursor: String?,
    val nextCursor: String?,
    val limit: Int,
    val nights: List<NightCurveDto>,
) {
    @Serializable
    data class NightCurveDto(val dayIso: String, val anchorEpochSec: Long, val curveBpm: String)
}

// ---- v4 Root Envelope ----

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GoldenSnapshotV4Dto(
    val schemaVersion: Int,
    val fixtureId: String,
    val capturedAtUtcIso: String,
    val timeZoneId: String,
    val zoneTimeline: List<ZoneSegmentDto>,
    val biologicalDay: String,
    val today: TodaySnapshotV4Dto,
    val substances: SubstancesSnapshotV4Dto,
    val trends: TrendsSnapshotV4Dto,
    val doseDetails: List<DoseDetailSnapshotV4Dto>,
    val pkOverlay: PkOverlayDto,
    val calibration: CalibrationDto,
    val adherenceSummary: AdherenceSummaryDto,
    val programRollups: List<ProgramRollupSnapshotV4Dto>,
    val metricAvailability: List<MetricAvailabilityDto>,
    val baselineComparisons: List<BaselineComparisonDto>,
    val alignedNights: List<AlignedNightsDto>,
    val vialBench: VialBenchSnapshotDto?,
    val bodyWeightKg: Double?,
    val bodySex: String?,
)

// Type alias matching spec naming (`GooseGoldenSnapshotV4`)
typealias GooseGoldenSnapshotV4 = GoldenSnapshotV4Dto
typealias TodaySnapshotV4 = TodaySnapshotV4Dto
typealias SubstancesSnapshotV4 = SubstancesSnapshotV4Dto
typealias TrendsSnapshotV4 = TrendsSnapshotV4Dto
typealias DoseDetailSnapshotV4 = DoseDetailSnapshotV4Dto
typealias Spacetime36hSnapshot = Spacetime36hSnapshotDto
typealias RrWindowSnapshot = RrWindowSnapshotDto
typealias HardwareConsoleSnapshot = HardwareConsoleSnapshotDto
typealias PhaseLockNightCurvesPage = PhaseLockNightCurvesPageDto
typealias VialBenchSnapshot = VialBenchSnapshotDto
typealias ChannelMembershipV4 = ChannelMembershipV4Dto
typealias BiomarkerBandV4Dto = BiomarkerBandV4
