import Foundation

// MARK: - Source provenance

/// Where a normalized row originated. Mirrors the `dataSource.kind` provenance
/// described in the Strand design spec (§5).
public enum DataSourceKind: String, Sendable, Codable, Equatable, CaseIterable {
    case appleHealth
    case whoopExport
    /// Xiaomi Smart Band (Mi Band) — imported from the Mi Fitness iOS app's
    /// on-device SQLite store (`DataBase/<user_id>/de/<user_id>.db`). Account-free,
    /// fully offline: NOOP reads the file the user already owns.
    case xiaomiBand
    /// Oura Ring — the user's own Account data export (JSON), imported from the file
    /// Oura hands them. Sleep periods + daily readiness/activity → daily metrics + sleep
    /// sessions. Fully offline, no Oura cloud/API.
    case ouraImport
    /// Fitbit — the user's own Google Takeout → Fitbit JSON export (per-day sleep /
    /// resting_heart_rate / steps / heart_rate files). Fully offline, no Fitbit/Google API.
    case fitbitImport
    /// Garmin — the user's own Garmin Connect "Export Your Data" (GDPR) wellness JSON/CSV
    /// (sleep / resting HR / stress / steps). The FIT activity files inside the same ZIP are
    /// handled by the wave-1 FIT parser; this path does the WELLNESS daily + sleep only.
    case garminImport
}

// MARK: - Generic health sample (Apple Health Record sink)

/// A single normalized Apple Health `<Record>` reading.
///
/// Timestamps are normalized to UTC `Date`s while the original UTC offset (in
/// minutes) is preserved in `tzOffsetMin`, matching the `hkSample` table shape
/// in the design spec (§5).
struct HealthSample: Sendable, Equatable, Hashable {
    /// HealthKit type identifier, stripped of the `HKQuantityTypeIdentifier` /
    /// `HKCategoryTypeIdentifier` prefix (e.g. `HeartRate`, `SleepAnalysis`).
    var type: String
    /// Numeric value, when the record is quantitative. `nil` for pure category
    /// records whose meaning lives in `valueString`.
    var value: Double?
    /// Raw string value as it appeared in the export (category enum strings,
    /// or the textual numeric value). Always populated when present.
    var valueString: String?
    /// Unit string from the record (e.g. `count/min`, `%`, `degC`). May be nil.
    var unit: String?
    /// Start of the sample, normalized to UTC.
    var start: Date
    /// End of the sample, normalized to UTC.
    var end: Date
    /// Original UTC offset of the source timestamp, in minutes (e.g. `60` for
    /// `+0100`, `-300` for `-0500`).
    var tzOffsetMin: Int
    /// `sourceName` attribute (the device/app that produced the record).
    var sourceName: String?

    init(
        type: String,
        value: Double?,
        valueString: String?,
        unit: String?,
        start: Date,
        end: Date,
        tzOffsetMin: Int,
        sourceName: String?
    ) {
        self.type = type
        self.value = value
        self.valueString = valueString
        self.unit = unit
        self.start = start
        self.end = end
        self.tzOffsetMin = tzOffsetMin
        self.sourceName = sourceName
    }

    /// Dedupe key per the spec: `type+startDate+endDate+sourceName+value`.
    /// Records nested in a `<Correlation>` also appear at top level; collapsing
    /// on this key removes the duplicates.
    var dedupeKey: String {
        let v = valueString ?? value.map { String($0) } ?? ""
        return "\(type)|\(start.timeIntervalSince1970)|\(end.timeIntervalSince1970)|\(sourceName ?? "")|\(v)"
    }
}

// MARK: - Apple Health workout

/// A normalized Apple Health `<Workout>` element.
public struct HealthWorkout: Sendable, Equatable {
    /// `workoutActivityType`, stripped of the `HKWorkoutActivityType` prefix
    /// (e.g. `Running`, `FunctionalStrengthTraining`).
    public var activityType: String
    /// Total duration in seconds (from the `duration`/`durationUnit` attrs).
    public var durationS: Double?
    /// Total distance in metres, when present.
    public var distanceM: Double?
    /// Total active energy burned in kilocalories, when present.
    public var energyKcal: Double?
    /// Average heart rate over the workout, when present (iOS 16+ `<WorkoutStatistics>` only).
    public var avgHr: Double?
    /// Peak heart rate over the workout, when present (iOS 16+ `<WorkoutStatistics>` only).
    public var maxHr: Double?
    public var start: Date
    public var end: Date
    var tzOffsetMin: Int
    var sourceName: String?

    init(
        activityType: String,
        durationS: Double?,
        distanceM: Double?,
        energyKcal: Double?,
        avgHr: Double? = nil,
        maxHr: Double? = nil,
        start: Date,
        end: Date,
        tzOffsetMin: Int,
        sourceName: String?
    ) {
        self.activityType = activityType
        self.durationS = durationS
        self.distanceM = distanceM
        self.energyKcal = energyKcal
        self.avgHr = avgHr
        self.maxHr = maxHr
        self.start = start
        self.end = end
        self.tzOffsetMin = tzOffsetMin
        self.sourceName = sourceName
    }
}

// MARK: - Sleep stage interval

/// The canonical sleep stages Strand recognises from Apple Health
/// `HKCategoryValueSleepAnalysis*` values.
enum SleepStage: String, Sendable, Equatable, CaseIterable {
    case inBed
    case asleepUnspecified   // legacy "Asleep"
    case asleepCore
    case asleepDeep
    case asleepREM
    case awake
    case unknown

    /// Map a raw HealthKit `SleepAnalysis` category value string to a stage.
    /// Accepts both the modern `HKCategoryValueSleepAnalysis…` form and the
    /// legacy numeric/short forms.
    static func from(rawValue raw: String) -> SleepStage {
        switch raw {
        case "HKCategoryValueSleepAnalysisInBed", "InBed", "0":
            return .inBed
        case "HKCategoryValueSleepAnalysisAsleep", "HKCategoryValueSleepAnalysisAsleepUnspecified", "Asleep", "1":
            return .asleepUnspecified
        case "HKCategoryValueSleepAnalysisAsleepCore", "AsleepCore", "3":
            return .asleepCore
        case "HKCategoryValueSleepAnalysisAsleepDeep", "AsleepDeep", "4":
            return .asleepDeep
        case "HKCategoryValueSleepAnalysisAsleepREM", "AsleepREM", "5":
            return .asleepREM
        case "HKCategoryValueSleepAnalysisAwake", "Awake", "2":
            return .awake
        default:
            return .unknown
        }
    }
}

/// A single contiguous sleep-stage interval from Apple Health.
struct SleepStageInterval: Sendable, Equatable {
    var stage: SleepStage
    var start: Date
    var end: Date
    var tzOffsetMin: Int
    var sourceName: String?

    init(
        stage: SleepStage,
        start: Date,
        end: Date,
        tzOffsetMin: Int,
        sourceName: String?
    ) {
        self.stage = stage
        self.start = start
        self.end = end
        self.tzOffsetMin = tzOffsetMin
        self.sourceName = sourceName
    }
}

// MARK: - Whoop daily cycle (physiological_cycles.csv)

/// One row of `physiological_cycles.csv` — Whoop's master daily summary.
///
/// All durations are stored in **minutes** as they appear in the CSV. Energy is
/// stored in **kcal** (Whoop's CSV `(cal)` is actually kcal). Timestamps are the
/// raw `YYYY-MM-DD HH:MM:SS` strings parsed against `cycleTimezone` into UTC
/// `Date`s, with the offset preserved in `tzOffsetMin`.
public struct WhoopCycleRow: Sendable, Equatable {
    /// Cycle start (UTC). The primary key for a Whoop day.
    public var cycleStart: Date?
    public var cycleEnd: Date?
    /// Original `Cycle timezone` offset in minutes (e.g. `+01:00` → 60).
    public var tzOffsetMin: Int

    package var recoveryScore: Double?
    public var restingHeartRate: Double?
    package var hrvMs: Double?
    package var skinTempCelsius: Double?
    package var bloodOxygenPct: Double?
    package var dayStrain: Double?
    package var energyKcal: Double?
    package var avgHeartRate: Double?
    package var maxHeartRate: Double?

    var sleepOnset: Date?
    public var wakeOnset: Date?
    package var sleepPerformancePct: Double?
    package var respiratoryRate: Double?
    package var asleepDurationMin: Double?
    package var inBedDurationMin: Double?
    package var lightSleepDurationMin: Double?
    package var deepSleepDurationMin: Double?
    package var remDurationMin: Double?
    package var awakeDurationMin: Double?
    package var sleepEfficiencyPct: Double?
    package var sleepConsistencyPct: Double?
    package var sleepNeedMin: Double?
    package var sleepDebtMin: Double?

    init() {
        self.cycleStart = nil
        self.cycleEnd = nil
        self.tzOffsetMin = 0
    }
}

// MARK: - Whoop sleep (sleeps.csv)

/// One row of `sleeps.csv` — per sleep or nap. Adds the `Nap` boolean over the
/// daily cycle summary.
public struct WhoopSleepRow: Sendable, Equatable {
    var cycleStart: Date?
    public var sleepOnset: Date?
    public var wakeOnset: Date?
    var tzOffsetMin: Int
    package var isNap: Bool

    var sleepPerformancePct: Double?
    var respiratoryRate: Double?
    var asleepDurationMin: Double?
    var inBedDurationMin: Double?
    package var lightSleepDurationMin: Double?
    package var deepSleepDurationMin: Double?
    package var remDurationMin: Double?
    package var awakeDurationMin: Double?
    package var sleepEfficiencyPct: Double?
    var sleepConsistencyPct: Double?
    var sleepNeedMin: Double?
    var sleepDebtMin: Double?

    init() {
        self.cycleStart = nil
        self.sleepOnset = nil
        self.wakeOnset = nil
        self.tzOffsetMin = 0
        self.isNap = false
    }
}

// MARK: - Whoop workout (workouts.csv)

/// One row of `workouts.csv`. GPS / distance / altitude columns are optional.
public struct WhoopWorkoutRow: Sendable, Equatable {
    var cycleStart: Date?
    public var workoutStart: Date?
    public var workoutEnd: Date?
    package var tzOffsetMin: Int

    public var activityName: String?
    package var activityStrain: Double?
    package var energyKcal: Double?
    public var avgHeartRate: Double?
    public var maxHeartRate: Double?

    package var hrZone1Pct: Double?
    package var hrZone2Pct: Double?
    package var hrZone3Pct: Double?
    package var hrZone4Pct: Double?
    package var hrZone5Pct: Double?

    // Optional GPS / distance / altitude columns (may be absent entirely).
    package var distanceMeters: Double?
    var altitudeGainMeters: Double?
    var altitudeChangeMeters: Double?

    init() {
        self.cycleStart = nil
        self.workoutStart = nil
        self.workoutEnd = nil
        self.tzOffsetMin = 0
    }
}

// MARK: - Whoop journal (journal_entries.csv)

/// One row of `journal_entries.csv` — tall format: a question and its answer
/// (with optional notes) per cycle.
public struct WhoopJournalRow: Sendable, Equatable {
    public var cycleStart: Date?
    package var tzOffsetMin: Int
    public var question: String?
    package var answer: String?
    package var notes: String?

    init() {
        self.cycleStart = nil
        self.tzOffsetMin = 0
    }
}

// MARK: - Xiaomi Smart Band (Mi Fitness export)

/// The canonical sleep stages NOOP recognises from the Mi Fitness `sleep` table's
/// per-segment `state` codes. Verified against a real Mi Band 10 export:
/// `1 = awake, 2 = light, 3 = deep, 4 = REM, 5 = awake-in-bed`.
enum XiaomiSleepStage: String, Sendable, Equatable, CaseIterable {
    case awake
    case light
    case deep
    case rem
    case awakeInBed
    case unknown

    static func from(state: Int) -> XiaomiSleepStage {
        switch state {
        case 1: return .awake
        case 2: return .light
        case 3: return .deep
        case 4: return .rem
        case 5: return .awakeInBed
        default: return .unknown
        }
    }
}

/// One contiguous sleep-stage interval (`items[]` entry) from a Mi Fitness `sleep` row.
struct XiaomiSleepStageInterval: Sendable, Equatable {
    var stage: XiaomiSleepStage
    var start: Date
    var end: Date

    init(stage: XiaomiSleepStage, start: Date, end: Date) {
        self.stage = stage
        self.start = start
        self.end = end
    }
}

/// One sleep session reconstructed from a Mi Fitness `sleep` interval row, including
/// its full hypnogram (`stages`). Durations are minutes, as the band reports them.
struct XiaomiSleepSession: Sendable, Equatable {
    var bedtime: Date
    var wakeTime: Date
    var deepMin: Double?
    var lightMin: Double?
    var remMin: Double?
    var awakeMin: Double?
    var avgHr: Int?
    var minHr: Int?
    var maxHr: Int?
    var awakeCount: Int?
    var sleepScore: Int?
    var stages: [XiaomiSleepStageInterval]

    init(
        bedtime: Date,
        wakeTime: Date,
        deepMin: Double? = nil,
        lightMin: Double? = nil,
        remMin: Double? = nil,
        awakeMin: Double? = nil,
        avgHr: Int? = nil,
        minHr: Int? = nil,
        maxHr: Int? = nil,
        awakeCount: Int? = nil,
        sleepScore: Int? = nil,
        stages: [XiaomiSleepStageInterval] = []
    ) {
        self.bedtime = bedtime
        self.wakeTime = wakeTime
        self.deepMin = deepMin
        self.lightMin = lightMin
        self.remMin = remMin
        self.awakeMin = awakeMin
        self.avgHr = avgHr
        self.minHr = minHr
        self.maxHr = maxHr
        self.awakeCount = awakeCount
        self.sleepScore = sleepScore
        self.stages = stages
    }
}

/// One calendar day rolled up from the Mi Fitness `*_day` tables. `day` is the
/// band's local calendar day (`YYYY-MM-DD`, derived from the row's `zone_offset`).
/// All metric fields are optional — a given day only carries what the band recorded.
struct XiaomiDailyRow: Sendable, Equatable {
    var day: String
    var dayStart: Date

    // Activity (steps_day / calories_day / intensity_day / valid_stand_day)
    var steps: Int?
    var distanceM: Double?
    var activeKcal: Double?
    var intensityMin: Double?
    var standCount: Int?

    // Heart rate (heart_rate_day)
    var restingHr: Int?
    var avgHr: Int?
    var minHr: Int?
    var maxHr: Int?

    // Sleep rollup (sleep_day)
    var totalSleepMin: Double?
    var deepMin: Double?
    var lightMin: Double?
    var remMin: Double?
    var awakeMin: Double?
    var sleepScore: Int?

    // Wellbeing (stress_day / spo2_day / vitality)
    var avgStress: Int?
    var avgSpo2: Double?
    var vitality: Int?

    init(day: String, dayStart: Date) {
        self.day = day
        self.dayStart = dayStart
    }
}

/// Normalized output of parsing a Mi Fitness export (the iOS app sandbox folder,
/// a zip of it, or the bare `<user_id>.db`).
struct XiaomiImportResult: Sendable, Equatable {
    var days: [XiaomiDailyRow]
    var sleeps: [XiaomiSleepSession]
    var summary: ImportSummary

    init(days: [XiaomiDailyRow], sleeps: [XiaomiSleepSession], summary: ImportSummary) {
        self.days = days
        self.sleeps = sleeps
        self.summary = summary
    }
}

// MARK: - Wearable file-export import (Oura / Fitbit / Garmin own-data exports)

/// Which third-party wearable an export came from. Used to pick the right parser and to
/// tag every imported row with an honest per-source label (`oura-import` / `fitbit-import` /
/// `garmin-import`), so the UI never confuses Oura/Fitbit/Garmin data with WHOOP's.
package enum WearableBrand: String, Sendable, Equatable, CaseIterable {
    case oura
    case fitbit
    case garmin

    /// The per-source partition / provenance id written as the Data Source device id (mirrors
    /// `"my-whoop"` / `"apple-health"` / `"xiaomi-band"`). Honest: imported, not live.
    package var sourceId: String {
        switch self {
        case .oura:   return "oura-import"
        case .fitbit: return "fitbit-import"
        case .garmin: return "garmin-import"
        }
    }

    /// Human label for the import summary / Data Source card.
    var displayName: String {
        switch self {
        case .oura:   return "Oura"
        case .fitbit: return "Fitbit"
        case .garmin: return "Garmin"
        }
    }

    package var dataSourceKind: DataSourceKind {
        switch self {
        case .oura:   return .ouraImport
        case .fitbit: return .fitbitImport
        case .garmin: return .garminImport
        }
    }
}

/// One contiguous sleep-stage interval reconstructed from a wearable export's hypnogram, when
/// the export carried per-segment staging (Fitbit `levels.data`, Garmin `sleepLevels`). Oura's
/// account export gives stage DURATIONS but not a per-segment timeline, so its sessions carry the
/// duration breakdown without a stage list — honest: we never synthesize a fake hypnogram.
package struct WearableSleepStageInterval: Sendable, Equatable {
    /// Normalized stage name written into the stage JSON: "deep" / "light" / "rem" / "wake".
    package var stage: String
    package var start: Date
    package var end: Date

    init(stage: String, start: Date, end: Date) {
        self.stage = stage
        self.start = start
        self.end = end
    }
}

/// One sleep session imported from a wearable export. Durations are MINUTES (as NOOP's
/// `DailyMetric` / sleep model use). A field is nil when the export didn't carry it — never
/// fabricated. `stages` is empty when the export gave only a duration breakdown (Oura).
package struct WearableSleepSession: Sendable, Equatable {
    package var start: Date          // bedtime / sleep onset (UTC)
    package var end: Date            // wake (UTC)
    var deepMin: Double?
    var lightMin: Double?
    var remMin: Double?
    var awakeMin: Double?
    var totalSleepMin: Double?
    package var efficiencyPct: Double?
    package var avgHr: Int?
    package var lowestHr: Int?       // Oura/Garmin lowest sleeping HR ≈ resting
    package var avgHrvMs: Double?    // Oura "average_hrv" (rMSSD ms); others nil
    var respRateBpm: Double? // Oura "average_breath"; others nil
    var sleepScore: Int?     // the brand's OWN score — stored as reference only, never Charge
    package var stages: [WearableSleepStageInterval]

    init(
        start: Date,
        end: Date,
        deepMin: Double? = nil,
        lightMin: Double? = nil,
        remMin: Double? = nil,
        awakeMin: Double? = nil,
        totalSleepMin: Double? = nil,
        efficiencyPct: Double? = nil,
        avgHr: Int? = nil,
        lowestHr: Int? = nil,
        avgHrvMs: Double? = nil,
        respRateBpm: Double? = nil,
        sleepScore: Int? = nil,
        stages: [WearableSleepStageInterval] = []
    ) {
        self.start = start
        self.end = end
        self.deepMin = deepMin
        self.lightMin = lightMin
        self.remMin = remMin
        self.awakeMin = awakeMin
        self.totalSleepMin = totalSleepMin
        self.efficiencyPct = efficiencyPct
        self.avgHr = avgHr
        self.lowestHr = lowestHr
        self.avgHrvMs = avgHrvMs
        self.respRateBpm = respRateBpm
        self.sleepScore = sleepScore
        self.stages = stages
    }
}

/// One calendar day rolled up from a wearable export. `day` is the export's own calendar day
/// string (`YYYY-MM-DD`). Every metric is optional — a day only carries what the export recorded.
///
/// HONEST DATA: `readinessScore` (Oura) is THEIR score, kept for reference only — it is NEVER shown
/// as NOOP's Charge. NOOP recomputes its own scores downstream from the raw inputs (RHR / HRV /
/// sleep) that are present, exactly as it does for any imported source.
package struct WearableDailyRow: Sendable, Equatable {
    package var day: String

    // Activity
    package var steps: Int?
    package var distanceM: Double?
    package var activeKcal: Double?
    package var totalKcal: Double?

    // Heart / recovery inputs
    package var restingHr: Int?
    package var avgHrvMs: Double?
    package var respRateBpm: Double?   // night respiration (breaths/min) folded from the session, so it reaches the day rollup (#17)
    package var skinTempDevC: Double?  // Oura "temperature_deviation" (°C from baseline)
    package var spo2Pct: Double?
    package var avgStress: Int?        // Garmin daily average stress (0..100), reference
    package var vo2max: Double?        // Oura "vo2_max" (mL/kg/min); feeds Fitness Age, same as Apple Health VO2max

    // Sleep rollup (mirrors the night's session, for the daily metric)
    package var totalSleepMin: Double?
    package var deepMin: Double?
    package var lightMin: Double?
    package var remMin: Double?
    package var awakeMin: Double?
    package var efficiencyPct: Double?

    // The brand's OWN reference scores — stored under reference keys, never NOOP Charge/Effort/Rest.
    package var readinessScore: Int?   // Oura daily readiness (reference)
    package var sleepScore: Int?       // brand sleep score (reference)

    init(day: String) {
        self.day = day
    }
}

/// Normalized output of parsing a wearable export (Oura / Fitbit / Garmin own-data export).
public struct WearableImportResult: Sendable, Equatable {
    package var brand: WearableBrand
    package var days: [WearableDailyRow]
    package var sleeps: [WearableSleepSession]
    public var summary: ImportSummary

    init(brand: WearableBrand, days: [WearableDailyRow], sleeps: [WearableSleepSession], summary: ImportSummary) {
        self.brand = brand
        self.days = days
        self.sleeps = sleeps
        self.summary = summary
    }
}

// MARK: - Import results & summary

/// Counts what is in an export and cannot be kept, while its files are read. Whoever passes one over adds to it, and the summary
/// says it (`ImportSummary.leftOut`).
final class ImportCount {
    var files = 0, records = 0
}

/// Lightweight summary of an import: how many normalized rows were produced and
/// the overall date span they cover.
public struct ImportSummary: Sendable, Equatable {
    public var sourceKind: DataSourceKind
    public var recordCount: Int
    public var earliest: Date?
    public var latest: Date?
    /// Per-category counts (e.g. `["HeartRate": 1200, "SleepAnalysis": 88]` for
    /// Apple Health, or `["cycles": 30, "workouts": 12]` for Whoop).
    public var countsByCategory: [String: Int]
    /// Number of XML spans dropped during a tolerant import: either a single
    /// hard parse error after which we kept the partial result (counts as 1), or
    /// the number of illegal-byte runs the pre-parse sanitizer scrubbed. Surfaced
    /// honestly in the UI so a partial import never silently looks complete.
    /// `0` for a fully clean import. Defaulted so other sources (Whoop) and older
    /// call sites stay source-compatible.
    public var skippedSpans: Int
    /// Whole files of the export that could not be read.
    package var leftOutFiles = 0
    /// Records of a kind that is imported whose time or value cannot be read. They are not in the store and not in `recordCount`.
    package var leftOutRecords = 0

    /// The one sentence for what is not in the store, on both phones: `2 files and 5 records could not be read, so they are not in it`. Nil
    /// when all of the export is. Whoever says how much came in says this beside it.
    public var leftOut: String? {
        let counts = [(leftOutFiles, "file"), (leftOutRecords, "record"), (skippedSpans, "damaged part")].filter { $0.0 > 0 }
        guard !counts.isEmpty else { return nil }
        let named = counts.map { "\($0.0) \($0.1)\($0.0 == 1 ? "" : "s")" }
        let isOne = counts.map(\.0).reduce(0, +) == 1
        return named.dropLast().joined(separator: ", ") + (named.count > 1 ? " and " : "") + (named.last ?? "")
            + " could not be read, so \(isOne ? "it is" : "they are") not in it"
    }

    public init(
        sourceKind: DataSourceKind,
        recordCount: Int,
        earliest: Date?,
        latest: Date?,
        countsByCategory: [String: Int],
        skippedSpans: Int = 0
    ) {
        self.sourceKind = sourceKind
        self.recordCount = recordCount
        self.earliest = earliest
        self.latest = latest
        self.countsByCategory = countsByCategory
        self.skippedSpans = skippedSpans
    }
}

/// Normalized output of parsing an Apple Health export.
public struct AppleHealthImportResult: Sendable, Equatable {
    var samples: [HealthSample]
    public var workouts: [HealthWorkout]
    var sleepIntervals: [SleepStageInterval]
    public var summary: ImportSummary
    /// Pre-aggregated per-day sample rows, folded incrementally by the importer
    /// so a multi-year export never has to retain the raw `samples` array in RAM
    /// (issue #355). When the importer kept raw samples (`retainRawSamples:true`,
    /// the default) this is empty and `AppleHealthAggregator.aggregate` re-folds
    /// `samples`; when it dropped them (the app path) this carries the folded
    /// result and `samples` is empty. Defaulted to `[]` for source-compatibility
    /// with existing call sites that build a result from raw `samples`.
    var sampleDailies: [AppleDailyAggregate]

    init(
        samples: [HealthSample],
        workouts: [HealthWorkout],
        sleepIntervals: [SleepStageInterval],
        summary: ImportSummary,
        sampleDailies: [AppleDailyAggregate] = []
    ) {
        self.samples = samples
        self.workouts = workouts
        self.sleepIntervals = sleepIntervals
        self.summary = summary
        self.sampleDailies = sampleDailies
    }
}

/// Normalized output of parsing a Whoop CSV export bundle.
public struct WhoopImportResult: Sendable, Equatable {
    public var cycles: [WhoopCycleRow]
    public var sleeps: [WhoopSleepRow]
    public var workouts: [WhoopWorkoutRow]
    public var journal: [WhoopJournalRow]
    public var summary: ImportSummary

    init(
        cycles: [WhoopCycleRow],
        sleeps: [WhoopSleepRow],
        workouts: [WhoopWorkoutRow],
        journal: [WhoopJournalRow],
        summary: ImportSummary
    ) {
        self.cycles = cycles
        self.sleeps = sleeps
        self.workouts = workouts
        self.journal = journal
        self.summary = summary
    }
}

// MARK: - Errors

public enum ImportError: Error, Equatable, Sendable, CustomStringConvertible, LocalizedError {
    case fileNotFound(String)
    case notAZipOrFolder(String)
    case missingEntry(String)
    case xmlParseFailed(String)
    case emptyExport(String)

    public var description: String {
        switch self {
        case .fileNotFound(let p):    return "File not found: \(p)"
        case .notAZipOrFolder(let p): return "Expected a folder or .zip: \(p)"
        case .missingEntry(let e):    return "Required entry not found: \(e)"
        case .xmlParseFailed(let m):  return "XML parse failed: \(m)"
        case .emptyExport(let m):     return "Export contained no usable data: \(m)"
        }
    }

    /// Honest, human-readable failure text surfaced in the import UI. Without this the enum bridges to
    /// NSError positionally and the user sees an opaque "…ImportError erreur 4" with no clue what went
    /// wrong (#857). `LocalizedError.errorDescription` is what `Error.localizedDescription` returns, so
    /// the Data Sources screen now shows the same plain sentence `description` carries.
    public var errorDescription: String? { description }
}
