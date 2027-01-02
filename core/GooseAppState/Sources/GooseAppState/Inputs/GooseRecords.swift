import Foundation
import GooseBiohack
import enum StrandAnalytics.MeanStretch
import enum StrandCore.CoreRead

// Plain `Codable` input records the snapshot builders take. On iOS the app fills them from its store; on Android Kotlin
// sends them as the `goose.*` op arguments. Every time is epoch seconds and every zone is explicit: nothing here reads
// the ambient zone or locale (tools/perf/ios_source_guard.py rule 4).

/// A time zone as data: a fixed offset, or a transition table (Kotlin's `core.setTimeZone` table, H9).
public struct GooseZoneRecord: Codable, Sendable, Hashable {
    public struct Transition: Codable, Sendable, Hashable {
        public var epochSec: Int64
        public var offsetSec: Int
        public init(epochSec: Int64, offsetSec: Int) { (self.epochSec, self.offsetSec) = (epochSec, offsetSec) }
    }

    public var offsetSec: Int
    public var transitions: [Transition]?

    public init(offsetSec: Int, transitions: [Transition]? = nil) {
        self.offsetSec = offsetSec
        self.transitions = transitions
    }

    public static let utc = GooseZoneRecord(offsetSec: 0)

    public var pkZone: PkZone {
        guard let transitions, !transitions.isEmpty else { return .fixed(offsetSec: offsetSec) }
        return .transitions(initialOffsetSec: offsetSec, transitions.map { .init(epochSec: $0.epochSec, offsetSec: $0.offsetSec) })
    }
}

/// One logged (or food-derived) dose. `externalRefId` carries a schedule slot key (`sched:<id>:…`) when the dose
/// confirmed one.
public struct GooseDoseRecord: Codable, Sendable, Hashable {
    public var id: String
    public var compoundId: String
    public var amount: Double
    public var unit: DoseUnit
    public var takenAtEpochSec: Int64
    public var route: Route?
    public var formulation: Formulation?
    public var fedState: FedState?
    public var doseUnknown: Bool?
    public var overrideHalfLifeHours: Double?
    public var scheduleId: String?
    public var externalRefId: String?
    public var injectionSite: InjectionSite?
    public var programId: String?
    public var lotId: String?
    public var presetId: String?
    public var stackCaptureId: String?
    public var scheduleStepIndex: Int?
    public var trialId: String?
    /// The phone's offset from UTC where and when the dose was logged. Nil for a dose stored without one.
    public var utcOffsetSeconds: Int?
    /// `DoseEvent.heldMg`: the mass a dose typed in mL held. Without it a dose in mL of a compound measured in mg has no level.
    public var heldMg: Double?
    /// `DoseEvent.unreadable`: the dose's row is there and cannot be read. Nil for every other dose.
    public var unreadable: Bool?
    /// True when the stored dose omitted `"route"` or carried an unrecognized route code. Nil otherwise so JSON wire payloads with recorded routes do not change shape.
    public var routeUnrecorded: Bool?
    /// An amount recorded in the user's own wording (`2 scoops`), kept out of numeric calculations and omitted from JSON when nil.
    public var journalQuantity: JournalQuantity?

    public init(id: String, compoundId: String, amount: Double, unit: DoseUnit, takenAtEpochSec: Int64, route: Route? = nil,
                formulation: Formulation? = nil, fedState: FedState? = nil, doseUnknown: Bool? = nil,
                overrideHalfLifeHours: Double? = nil, scheduleId: String? = nil, externalRefId: String? = nil,
                injectionSite: InjectionSite? = nil, programId: String? = nil, lotId: String? = nil,
                presetId: String? = nil, stackCaptureId: String? = nil, scheduleStepIndex: Int? = nil,
                trialId: String? = nil, utcOffsetSeconds: Int? = nil, heldMg: Double? = nil, unreadable: Bool? = nil,
                routeUnrecorded: Bool? = nil, journalQuantity: JournalQuantity? = nil) {
        self.id = id
        self.compoundId = compoundId
        self.amount = amount
        self.unit = unit
        self.takenAtEpochSec = takenAtEpochSec
        self.route = route
        self.formulation = formulation
        self.fedState = fedState
        self.doseUnknown = doseUnknown
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.scheduleId = scheduleId
        self.externalRefId = externalRefId
        self.injectionSite = injectionSite
        self.programId = programId
        self.lotId = lotId
        self.presetId = presetId
        self.stackCaptureId = stackCaptureId
        self.scheduleStepIndex = scheduleStepIndex
        self.trialId = trialId
        self.utcOffsetSeconds = utcOffsetSeconds
        self.heldMg = heldMg
        self.unreadable = unreadable
        self.routeUnrecorded = routeUnrecorded
        self.journalQuantity = journalQuantity
    }

    /// `DoseEvent.amountText` for a record: the amount as it was typed, or `amount not recorded`.
    public var amountText: String {
        if unreadable == true { return DoseEvent.unreadableText }
        if let journalQuantity { return journalQuantity.description }
        return doseUnknown == true ? DoseEvent.unknownAmountText : DoseQuantity(amount, unit).exactText
    }

    /// The zone the dose's time and day are read in: the one it was logged in, so a dose taken abroad keeps its wall time and
    /// its day at home. `fallback`, the phone's zone, serves a dose stored without an offset.
    public func captureZone(or fallback: PkZone) -> PkZone { utcOffsetSeconds.map(PkZone.fixed(offsetSec:)) ?? fallback }

    /// The biological day (04:00 to 04:00) the dose was taken on, where it was taken.
    public func logicalDay(or fallback: PkZone) -> PkLocalDate {
        DoseDueSlots.logicalDay(nowSec: takenAtEpochSec, zone: captureZone(or: fallback))
    }

    /// The engine input; throws on the engine's own invariants (negative amount, bad half-life override).
    public func pkInput() throws -> PkDoseInput {
        let excludedFromNumericModel = (doseUnknown ?? false) || journalQuantity != nil
        var input = try PkDoseInput(
            id: id, compoundId: compoundId, quantity: DoseQuantity(excludedFromNumericModel ? 0 : amount, unit), takenAtEpochSec: takenAtEpochSec,
            route: route ?? .oral, formulation: formulation ?? .immediateRelease, fedState: fedState ?? .auto,
            doseUnknown: excludedFromNumericModel, overrideHalfLifeHours: overrideHalfLifeHours, scheduleId: scheduleId,
            // An offset that no place has is none, and not a dose that stops the whole answer.
            utcOffsetSeconds: utcOffsetSeconds.flatMap { abs($0) <= 64_800 ? $0 : nil })
        input.scheduleStepIndex = scheduleStepIndex
        input.slotKey = externalRefId
        input.heldMg = excludedFromNumericModel ? nil : heldMg
        input.isUnreadable = unreadable == true
        input.isRouteUnrecorded = routeUnrecorded == true
        input.hasExplicitRoute = route != nil
        return input
    }
}

public extension SiteUse {
    /// The injections among `doses`, of every compound, on the clock where each was taken.
    static func of(_ doses: [GooseDoseRecord], zone: PkZone) -> [SiteUse] {
        doses.compactMap { SiteUse(site: $0.injectionSite, route: $0.route, takenAtSec: $0.takenAtEpochSec, zone: $0.captureZone(or: zone)) }
    }
}

public extension ScheduleDose {
    init(_ dose: GooseDoseRecord) {
        let hasNumericQuantity = dose.doseUnknown != true && dose.journalQuantity == nil
        self.init(compoundId: dose.compoundId, takenAtEpochSec: dose.takenAtEpochSec, scheduleId: dose.scheduleId,
                  slotKey: dose.externalRefId, stepIndex: dose.scheduleStepIndex,
                  quantity: hasNumericQuantity ? DoseQuantity(dose.amount, dose.unit) : nil,
                  heldMg: hasNumericQuantity ? dose.heldMg : nil,
                  utcOffsetSec: dose.utcOffsetSeconds)
    }
}

/// A recurring regimen (`DoseSchedule`).
public struct GooseScheduleRecord: Codable, Sendable, Hashable {
    public struct Step: Codable, Sendable, Hashable {
        public var stepIndex: Int
        public var amount: Double
        public var unit: DoseUnit
        public var intervalHours: Double
        public var durationDays: Int
        public var label: String?
        public var route: Route?
        public var formulation: Formulation?
        public var targetLocalMin: Int?
        public var stepKind: ScheduleStepKind?

        public init(stepIndex: Int, amount: Double, unit: DoseUnit, intervalHours: Double, durationDays: Int, label: String? = nil,
                    route: Route? = nil, formulation: Formulation? = nil, targetLocalMin: Int? = nil,
                    stepKind: ScheduleStepKind? = nil) {
            self.stepIndex = stepIndex
            self.amount = amount
            self.unit = unit
            self.intervalHours = intervalHours
            self.durationDays = durationDays
            self.label = label
            self.route = route
            self.formulation = formulation
            self.targetLocalMin = targetLocalMin
            self.stepKind = stepKind
        }
    }

    public var id: String
    public var compoundId: String
    /// A form that sets another one starts the schedule again, on the day of this instant. Then the day it had is not its own.
    public var startEpochSec: Int64 {
        didSet { if startEpochSec != oldValue { startDayIso = nil } }
    }
    public var active: Bool?
    public var steps: [Step]
    public var route: Route?
    public var formulation: Formulation?
    public var note: String?
    public var programId: String?
    public var stackRecipeId: String?
    public var trialId: String?
    public var endEpochSec: Int64?
    public var cycleOnDays: Int?
    public var cycleOffDays: Int?
    public var cycleAnchorDayIso: String?
    public var stepAdvanceMode: StepAdvanceMode?
    public var rotateInjectionSites: Bool?
    public var sitePolicy: InjectionSitePolicy?
    public var allowedSites: [InjectionSite]?
    /// The day of its first dose (`DoseSchedule.startDayIso`). Without it that day is read from `startEpochSec` where the phone is.
    public var startDayIso: String?

    public init(id: String, compoundId: String, startEpochSec: Int64, active: Bool? = nil, steps: [Step], route: Route? = nil,
                formulation: Formulation? = nil, note: String? = nil, programId: String? = nil, stackRecipeId: String? = nil,
                trialId: String? = nil, endEpochSec: Int64? = nil, cycleOnDays: Int? = nil, cycleOffDays: Int? = nil,
                cycleAnchorDayIso: String? = nil, stepAdvanceMode: StepAdvanceMode? = nil,
                rotateInjectionSites: Bool? = nil, sitePolicy: InjectionSitePolicy? = nil,
                allowedSites: [InjectionSite]? = nil, startDayIso: String? = nil) {
        self.id = id
        self.compoundId = compoundId
        self.startEpochSec = startEpochSec
        self.active = active
        self.steps = steps
        self.route = route
        self.formulation = formulation
        self.note = note
        self.programId = programId
        self.stackRecipeId = stackRecipeId
        self.trialId = trialId
        self.endEpochSec = endEpochSec
        self.cycleOnDays = cycleOnDays
        self.cycleOffDays = cycleOffDays
        self.cycleAnchorDayIso = cycleAnchorDayIso
        self.stepAdvanceMode = stepAdvanceMode
        self.rotateInjectionSites = rotateInjectionSites
        self.sitePolicy = sitePolicy
        self.allowedSites = allowedSites
        self.startDayIso = startDayIso
    }

    /// Every field of the stored schedule.
    public init(_ schedule: DoseSchedule) {
        self.init(id: schedule.id, compoundId: schedule.compoundId, startEpochSec: schedule.startEpochSec, active: schedule.active,
                  steps: schedule.steps.map {
                      Step(stepIndex: $0.stepIndex, amount: $0.doseQuantity.amount, unit: $0.doseQuantity.unit,
                           intervalHours: $0.intervalHours, durationDays: $0.durationDays, label: $0.label.isEmpty ? nil : $0.label,
                           route: $0.route, formulation: $0.formulation, targetLocalMin: $0.targetLocalMin, stepKind: $0.stepKind)
                  },
                  route: schedule.route, formulation: schedule.formulation, note: schedule.note.isEmpty ? nil : schedule.note,
                  programId: schedule.programId, stackRecipeId: schedule.stackRecipeId, trialId: schedule.trialId,
                  endEpochSec: schedule.endEpochSec, cycleOnDays: schedule.cycleOnDays, cycleOffDays: schedule.cycleOffDays,
                  cycleAnchorDayIso: schedule.cycleAnchorDayIso, stepAdvanceMode: schedule.stepAdvanceMode,
                  rotateInjectionSites: schedule.rotateInjectionSites, sitePolicy: schedule.sitePolicy,
                  allowedSites: schedule.allowedSites, startDayIso: schedule.startDayIso)
    }

    public func schedule() throws -> DoseSchedule {
        try DoseSchedule(id: id, compoundId: compoundId, startEpochSec: startEpochSec, active: active ?? true,
                         steps: steps.map { TitrationStep(stepIndex: $0.stepIndex, doseQuantity: DoseQuantity($0.amount, $0.unit),
                                                          intervalHours: $0.intervalHours, durationDays: $0.durationDays,
                                                          label: $0.label ?? "", route: $0.route, formulation: $0.formulation,
                                                          targetLocalMin: $0.targetLocalMin, stepKind: $0.stepKind ?? .active) },
                         route: route ?? .oral, formulation: formulation ?? .immediateRelease, note: note ?? "",
                         programId: programId, stackRecipeId: stackRecipeId, trialId: trialId,
                         endEpochSec: endEpochSec, cycleOnDays: cycleOnDays, cycleOffDays: cycleOffDays,
                         cycleAnchorDayIso: cycleAnchorDayIso, stepAdvanceMode: stepAdvanceMode ?? .calendar,
                         rotateInjectionSites: rotateInjectionSites ?? false,
                         sitePolicy: sitePolicy, allowedSites: allowedSites, startDayIso: startDayIso)
    }
}

/// The statistic an HRV number is. RMSSD (the strap's beat-to-beat measure) and SDNN (Apple Health's) share a unit
/// and nothing else: neither converts to the other, so the method travels with every HRV value.
public enum HrvMethod: String, Codable, Sendable, Hashable, CaseIterable {
    case rmssd = "RMSSD", sdnn = "SDNN"
}

/// The feed a measurement arrived on, declared in merge precedence order (`SourceMergePolicy`).
public enum GooseMetricSourceKind: String, Codable, Sendable, Hashable, CaseIterable {
    case primaryStrap = "PRIMARY_STRAP", whoopArchive = "WHOOP_ARCHIVE", appleHealth = "APPLE_HEALTH",
         healthConnect = "HEALTH_CONNECT", csvImport = "CSV_IMPORT"

    /// Lower wins a day. The live strap outranks the WHOOP archive, which outranks the platform health stores (one
    /// tier: a phone has only one of them), which outrank a generic file import.
    public var precedenceTier: Int {
        switch self {
        case .primaryStrap: 0
        case .whoopArchive: 1
        case .appleHealth, .healthConnect: 2
        case .csvImport: 3
        }
    }

    /// The quiet source label this feed prints under (`GooseDataSourceKind.footerLabel`).
    public var displayKind: GooseDataSourceKind {
        switch self {
        case .primaryStrap: .primaryStrap
        case .whoopArchive, .csvImport: .importedHistory
        case .appleHealth, .healthConnect: .healthConnect
        }
    }
}

/// The unit a daily metric is stored in. A value in any other unit is refused by the merge, never converted.
public enum GooseMetricUnit: String, Codable, Sendable, Hashable, CaseIterable {
    case percent = "PERCENT", score = "SCORE", minutes = "MINUTES", milliseconds = "MILLISECONDS",
         beatsPerMinute = "BEATS_PER_MINUTE", breathsPerMinute = "BREATHS_PER_MINUTE", degreesCelsius = "DEGREES_CELSIUS"
}

/// The daily metrics a source can report, in the order a merged day lists them.
public enum GooseMetricKind: String, Codable, Sendable, Hashable, CaseIterable {
    case recovery = "RECOVERY", strain = "STRAIN", sleep = "SLEEP", hrv = "HRV", restingHr = "RESTING_HR", spo2 = "SPO2",
         respRate = "RESP_RATE", skinTempDev = "SKIN_TEMP_DEV"

    public var unit: GooseMetricUnit {
        switch self {
        case .recovery, .spo2: .percent
        case .strain: .score
        case .sleep: .minutes
        case .hrv: .milliseconds
        case .restingHr: .beatsPerMinute
        case .respRate: .breathsPerMinute
        case .skinTempDev: .degreesCelsius
        }
    }
}

/// Where one metric value came from and how it was measured. `method` is set for HRV and nil for everything else.
public struct MetricProvenance: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var source: GooseMetricSourceKind
    public var deviceId: String?
    public var unit: GooseMetricUnit
    public var method: HrvMethod?
    public var measuredAtEpochSec: Int64

    public init(source: GooseMetricSourceKind, deviceId: String? = nil, unit: GooseMetricUnit, method: HrvMethod? = nil,
                measuredAtEpochSec: Int64) {
        self.source = source
        self.deviceId = deviceId
        self.unit = unit
        self.method = method
        self.measuredAtEpochSec = measuredAtEpochSec
    }
}

/// The day's headline numbers as the host scored them, with where they came from. `source` labels the day as a whole;
/// `provenance` (keyed by `GooseMetricKind.rawValue`) says where each metric came from when the day mixes feeds.
public struct GooseDayMetrics: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var recoveryPct: Double?
    public var dayStrain: Double?
    public var sleepMinutes: Double?
    public var sleepNeedMinutes: Double?
    public var hrvMs: Double?
    public var restingHrBpm: Double?
    public var source: GooseDataSourceKind
    public var spo2Pct: Double?
    public var respRateBpm: Double?
    public var skinTempDevC: Double?
    public var provenance: [String: MetricProvenance]?

    public init(recoveryPct: Double? = nil, dayStrain: Double? = nil, sleepMinutes: Double? = nil, sleepNeedMinutes: Double? = nil,
                hrvMs: Double? = nil, restingHrBpm: Double? = nil, source: GooseDataSourceKind = .primaryStrap,
                spo2Pct: Double? = nil, respRateBpm: Double? = nil, skinTempDevC: Double? = nil,
                provenance: [String: MetricProvenance]? = nil) {
        self.recoveryPct = recoveryPct
        self.dayStrain = dayStrain
        self.sleepMinutes = sleepMinutes
        self.sleepNeedMinutes = sleepNeedMinutes
        self.hrvMs = hrvMs
        self.restingHrBpm = restingHrBpm
        self.source = source
        self.spo2Pct = spo2Pct
        self.respRateBpm = respRateBpm
        self.skinTempDevC = skinTempDevC
        self.provenance = provenance
    }

    public func provenance(of metric: GooseMetricKind) -> MetricProvenance? { provenance?[metric.rawValue] }

    public mutating func setProvenance(_ value: MetricProvenance?, of metric: GooseMetricKind) {
        var map = provenance ?? [:]
        map[metric.rawValue] = value
        provenance = map.isEmpty ? nil : map
    }

    /// The method behind `hrvMs`. A day with no HRV provenance is strap data, which is RMSSD.
    public var hrvMethod: HrvMethod? { hrvMs == nil ? nil : provenance(of: .hrv)?.method ?? .rmssd }

    /// `hrvMs` when it is RMSSD, the only HRV an RMSSD baseline or the twin may read; nil for an SDNN day.
    public var hrvRmssdMs: Double? { hrvMethod == .rmssd ? hrvMs : nil }
}

/// One civil day for the twin's unlock ledger (`ArchiveDayRecord`, the fields the host knows without a workout feed).
public struct GooseArchiveDay: Codable, Sendable, Hashable {
    public var dayIso: String
    public var wristValid: Bool
    public var hrvMs: Double?
    public var restingHrBpm: Int?
    public var sleepMinutes: Double?
    public var sleepHrCoverage: Double?
    public var dayStrain: Double
    public var restModeHonored: Bool
    public var bedtimeCaffeineMg: Double
    public var hasConfirmedPkDose: Bool
    /// The method behind `hrvMs`; nil is strap data, which is RMSSD.
    public var hrvMethod: HrvMethod?

    public init(dayIso: String, wristValid: Bool, hrvMs: Double? = nil, restingHrBpm: Int? = nil, sleepMinutes: Double? = nil,
                sleepHrCoverage: Double? = nil, dayStrain: Double = 0, restModeHonored: Bool = false, bedtimeCaffeineMg: Double = 0,
                hasConfirmedPkDose: Bool = false, hrvMethod: HrvMethod? = nil) {
        self.dayIso = dayIso
        self.wristValid = wristValid
        self.hrvMs = hrvMs
        self.restingHrBpm = restingHrBpm
        self.sleepMinutes = sleepMinutes
        self.sleepHrCoverage = sleepHrCoverage
        self.dayStrain = dayStrain
        self.restModeHonored = restModeHonored
        self.bedtimeCaffeineMg = bedtimeCaffeineMg
        self.hasConfirmedPkDose = hasConfirmedPkDose
        self.hrvMethod = hrvMethod
    }

    /// The ledger reads RMSSD only, so an SDNN day reaches it with no HRV.
    var ledgerRecord: ArchiveDayRecord {
        ArchiveDayRecord(civilDateIso: dayIso, wristValid: wristValid, hrvRmssdMs: hrvMethod == .sdnn ? nil : hrvMs,
                         restingHrBpm: restingHrBpm, sleepMinutes: sleepMinutes, sleepHrCoverage: sleepHrCoverage,
                         dayStrain: dayStrain, restModeHonored: restModeHonored, bedtimeCaffeineMg: bedtimeCaffeineMg,
                         hasConfirmedPkDose: hasConfirmedPkDose)
    }
}

/// An epoch-second span (a night, an energy bucket).
public struct GooseSpan: Codable, Sendable, Hashable {
    public var startEpochSec: Int64
    public var endEpochSec: Int64
    public init(startEpochSec: Int64, endEpochSec: Int64) { (self.startEpochSec, self.endEpochSec) = (startEpochSec, endEpochSec) }
}

/// Non-finite values never reach a JSON payload (`JSONEncoder` refuses them).
@inline(__always) func finiteOrNil(_ value: Double?) -> Double? {
    guard let value, value.isFinite else { return nil }
    return value
}

// MARK: - PK 100x Backwards-Compatible Snapshot DTOs

public struct GooseCompoundOverrideRecord: Codable, Sendable, Hashable {
    public var compoundId: String
    public var overrideHalfLifeHours: Double
    public var note: String

    public init(compoundId: String, overrideHalfLifeHours: Double, note: String = "") {
        self.compoundId = compoundId
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.note = note
    }
}

public struct GooseDueGroupSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public struct Item: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var scheduleId: String
        public var compoundId: String
        public var compoundName: String
        public var amount: Double
        public var unit: DoseUnit
        public var route: Route
        public var formulation: Formulation
        public var stepLabel: String
        public var slotKey: String
        public var recommendedSite: InjectionSite?

        public init(scheduleId: String, compoundId: String, compoundName: String, amount: Double, unit: DoseUnit,
                    route: Route, formulation: Formulation, stepLabel: String, slotKey: String,
                    recommendedSite: InjectionSite? = nil) {
            self.scheduleId = scheduleId
            self.compoundId = compoundId
            self.compoundName = compoundName
            self.amount = amount
            self.unit = unit
            self.route = route
            self.formulation = formulation
            self.stepLabel = stepLabel
            self.slotKey = slotKey
            self.recommendedSite = recommendedSite
        }
    }

    public var id: String
    public var title: String
    public var dayIso: String
    public var dueAtEpochSec: Int64
    public var programId: String?
    public var stackRecipeId: String?
    public var items: [Item]

    public init(id: String, title: String, dayIso: String, dueAtEpochSec: Int64,
                programId: String? = nil, stackRecipeId: String? = nil, items: [Item]) {
        self.id = id
        self.title = title
        self.dayIso = dayIso
        self.dueAtEpochSec = dueAtEpochSec
        self.programId = programId
        self.stackRecipeId = stackRecipeId
        self.items = items
    }
}

public struct LotSupplyAlert: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var lotId: String
    public var compoundId: String
    public var label: String
    public var remainingDoses: Int?
    public var u100UnitsPerDose: Double?
    public var isExpired: Bool
    public var isLow: Bool
    public var isEmpty: Bool
    public var depletionDayIso: String?

    public init(lotId: String, compoundId: String, label: String, remainingDoses: Int? = nil,
                u100UnitsPerDose: Double? = nil, isExpired: Bool, isLow: Bool, isEmpty: Bool,
                depletionDayIso: String? = nil) {
        self.lotId = lotId
        self.compoundId = compoundId
        self.label = label
        self.remainingDoses = remainingDoses
        self.u100UnitsPerDose = u100UnitsPerDose
        self.isExpired = isExpired
        self.isLow = isLow
        self.isEmpty = isEmpty
        self.depletionDayIso = depletionDayIso
    }
}

public struct BodyResponseCue: Codable, Sendable, Hashable {
    public var compoundId: String
    public var metricKey: String
    public var headline: String
    public var detail: String
    public var isAbstained: Bool

    public init(compoundId: String, metricKey: String, headline: String, detail: String, isAbstained: Bool = false) {
        self.compoundId = compoundId
        self.metricKey = metricKey
        self.headline = headline
        self.detail = detail
        self.isAbstained = isAbstained
    }
}

public struct GooseStackRecipeSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var id: String
    public var name: String
    public var signature: String
    public var timingLabel: String
    public var defaultHourMin: Int?
    public var itemCount: Int

    public init(id: String, name: String, signature: String, timingLabel: String = "",
                defaultHourMin: Int? = nil, itemCount: Int) {
        self.id = id
        self.name = name
        self.signature = signature
        self.timingLabel = timingLabel
        self.defaultHourMin = defaultHourMin
        self.itemCount = itemCount
    }
}

public struct ProgramSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var id: String
    public var title: String
    public var kind: ProgramKind
    public var startDayIso: String
    public var endDayIso: String?
    public var active: Bool
    public var cycleOnDays: Int?
    public var cycleOffDays: Int?
    public var adherencePct: Double?
    /// What `adherencePct` is a share of: the doses due and taken in its days. With too few due there is no share, and a page prints these
    /// two and no other share in its place (`AdherenceScopeWindow.isTooFew`). Nil when nobody could say.
    public var adherence: AdherenceScopeWindow?
    public var peakCanonical: Double?
    public var troughCanonical: Double?
    public var trialStatusBadge: String?

    public init(id: String, title: String, kind: ProgramKind, startDayIso: String, endDayIso: String? = nil,
                active: Bool = true, cycleOnDays: Int? = nil, cycleOffDays: Int? = nil,
                adherencePct: Double? = nil, adherence: AdherenceScopeWindow? = nil, peakCanonical: Double? = nil, troughCanonical: Double? = nil,
                trialStatusBadge: String? = nil) {
        self.id = id
        self.title = title
        self.kind = kind
        self.startDayIso = startDayIso
        self.endDayIso = endDayIso
        self.active = active
        self.cycleOnDays = cycleOnDays
        self.cycleOffDays = cycleOffDays
        self.adherencePct = adherencePct
        self.adherence = adherence
        self.peakCanonical = peakCanonical
        self.troughCanonical = troughCanonical
        self.trialStatusBadge = trialStatusBadge
    }
}

public struct InventoryLotStatus: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var id: String
    public var compoundId: String
    public var label: String
    public var mode: PkPresetMode
    public var remainingAmount: Double
    public var initialAmount: Double
    public var unitLabel: String
    public var concentrationMgPerMl: Double?
    public var remainingDoses: Int?
    public var u100UnitsPerDose: Double?
    public var expiresAtEpochSec: Int64?
    /// The last day it can be used, a 04:00 day (`VialRule.lastDay`). This is what a page prints: the moment above gives another day where
    /// the phone is in another zone, and an hour that means nothing.
    public var lastDayIso: String?
    public var isExpired: Bool
    public var isLow: Bool
    public var isEmpty: Bool
    public var depletionDayIso: String?

    public init(id: String, compoundId: String, label: String, mode: PkPresetMode, remainingAmount: Double,
                initialAmount: Double, unitLabel: String, concentrationMgPerMl: Double? = nil,
                remainingDoses: Int? = nil, u100UnitsPerDose: Double? = nil, expiresAtEpochSec: Int64? = nil, lastDayIso: String? = nil,
                isExpired: Bool = false, isLow: Bool = false, isEmpty: Bool = false, depletionDayIso: String? = nil) {
        self.id = id
        self.compoundId = compoundId
        self.label = label
        self.mode = mode
        self.remainingAmount = remainingAmount
        self.initialAmount = initialAmount
        self.unitLabel = unitLabel
        self.concentrationMgPerMl = concentrationMgPerMl
        self.remainingDoses = remainingDoses
        self.u100UnitsPerDose = u100UnitsPerDose
        self.expiresAtEpochSec = expiresAtEpochSec
        self.lastDayIso = lastDayIso
        self.isExpired = isExpired
        self.isLow = isLow
        self.isEmpty = isEmpty
        self.depletionDayIso = depletionDayIso
    }
}

public struct DailyPkExposurePoint: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var dayIso: String
    public var peakCanonical: Double
    public var troughCanonical: Double
    public var bedtimeCanonical: Double?
    public var auc24CanonicalHours: Double

    public init(dayIso: String, peakCanonical: Double, troughCanonical: Double,
                bedtimeCanonical: Double? = nil, auc24CanonicalHours: Double) {
        self.dayIso = dayIso
        self.peakCanonical = peakCanonical
        self.troughCanonical = troughCanonical
        self.bedtimeCanonical = bedtimeCanonical
        self.auc24CanonicalHours = auc24CanonicalHours
    }
}

public struct SimilarDayMatchSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var dayIso: String
    public var doseCanonical: Double
    public var rhrDeltaBpm: Double?
    public var hrvDeltaMs: Double?
    public var deepDeltaMin: Double?
    public var nadirShiftMin: Double?

    public init(dayIso: String, doseCanonical: Double, rhrDeltaBpm: Double? = nil,
                hrvDeltaMs: Double? = nil, deepDeltaMin: Double? = nil, nadirShiftMin: Double? = nil) {
        self.dayIso = dayIso
        self.doseCanonical = doseCanonical
        self.rhrDeltaBpm = rhrDeltaBpm
        self.hrvDeltaMs = hrvDeltaMs
        self.deepDeltaMin = deepDeltaMin
        self.nadirShiftMin = nadirShiftMin
    }
}

public struct ProgramPhaseBand: Codable, Sendable, Hashable {
    public var startDayIdx: Int
    public var endDayIdx: Int
    public var label: String
    public var isCycleOff: Bool

    public init(startDayIdx: Int, endDayIdx: Int, label: String, isCycleOff: Bool = false) {
        self.startDayIdx = startDayIdx
        self.endDayIdx = endDayIdx
        self.label = label
        self.isCycleOff = isCycleOff
    }
}

// MARK: - Engine-derived supply

public extension InventoryLotStatus {
    /// The lot as `LotSupplyEvaluator` scores it: remaining doses, the exact U-100 draw for the active schedule's current
    /// step, and the projected depletion day. Every caller — `CoreBiohack`, the `.noopbak` round trip and the golden
    /// fixtures — goes through this one function, so a hand-typed draw can never disagree with the engine (Gate 1 P0-4).
    /// `doses` are what was logged since the schedule started; without them a titration that waits for its doses reads as
    /// still on its first step.
    static func evaluated(lot: InventoryLot, presets: [PkPreset], schedules: [DoseSchedule], doses: [ScheduleDose],
                          nowEpochSec: Int64, zone: PkZone, horizonDays: Int = 180) throws -> InventoryLotStatus {
        let status = try LotSupplyEvaluator.evaluate(lot: lot, presets: presets, schedules: schedules, doses: doses,
                                                     nowEpochSec: nowEpochSec, zone: zone, horizonDays: horizonDays)
        return InventoryLotStatus(
            id: lot.id, compoundId: lot.compoundId, label: lot.label, mode: lot.mode,
            remainingAmount: lot.remainingAmount, initialAmount: lot.initialAmount, unitLabel: lot.unitLabel,
            concentrationMgPerMl: lot.concentrationMgPerMl, remainingDoses: status.remainingDoses,
            u100UnitsPerDose: status.u100UnitsPerDose, expiresAtEpochSec: lot.expiresAtEpochSec,
            lastDayIso: VialRule.lastDay(of: lot, zone: zone)?.description,
            isExpired: status.isExpired, isLow: status.isLow, isEmpty: status.isEmpty,
            depletionDayIso: status.depletionDayIso)
    }
}

public extension InventoryLotStatus {
    /// The same with no dose history.
    static func evaluated(lot: InventoryLot, presets: [PkPreset], schedules: [DoseSchedule], nowEpochSec: Int64,
                          zone: PkZone, horizonDays: Int = 180) throws -> InventoryLotStatus {
        try evaluated(lot: lot, presets: presets, schedules: schedules, doses: [], nowEpochSec: nowEpochSec, zone: zone,
                      horizonDays: horizonDays)
    }
}

public extension LotSupplyAlert {
    /// The alert a scored lot raises. Its flags and counts are the evaluator's, never typed in beside it: an "alert"
    /// whose every flag is false is not an alert, and `alerts(of:)` leaves it out.
    init(_ status: InventoryLotStatus) {
        self.init(lotId: status.id, compoundId: status.compoundId, label: status.label,
                  remainingDoses: status.remainingDoses, u100UnitsPerDose: status.u100UnitsPerDose,
                  isExpired: status.isExpired, isLow: status.isLow, isEmpty: status.isEmpty,
                  depletionDayIso: status.depletionDayIso)
    }

    /// Only the lots that actually need the wearer's attention, in the order they were scored.
    static func alerts(of lots: [InventoryLotStatus]) -> [LotSupplyAlert] {
        lots.filter { $0.isExpired || $0.isLow || $0.isEmpty }.map(LotSupplyAlert.init)
    }

    static func from(_ lots: [InventoryLotStatus]) -> [LotSupplyAlert] {
        alerts(of: lots)
    }
}

// MARK: - Shared v3 Live Record Producers

public extension GooseDueGroupSummary {
    /// Projects `DoseDueSlots.resolve` groups into `GooseDueGroupSummary` once for both iOS and Android JNI.
    static func from(state: DoseDueState, lots: [InventoryLotStatus] = []) -> [GooseDueGroupSummary] {
        _ = lots // Reserved for Wave 4B drawU100Units/lotId join; keeps v3 schema unchanged.
        return state.dueGroups.map { g in
            GooseDueGroupSummary(
                id: g.id, title: g.title, dayIso: g.dayIso, dueAtEpochSec: g.dueAtSec,
                programId: g.programId, stackRecipeId: g.stackRecipeId,
                items: g.doses.map { d in
                    GooseDueGroupSummary.Item(
                        scheduleId: d.scheduleId, compoundId: d.compoundId, compoundName: d.compoundName,
                        amount: d.quantity.amount, unit: d.quantity.unit, route: d.route,
                        formulation: d.formulation, stepLabel: d.stepLabel, slotKey: d.slotKey,
                        recommendedSite: g.recommendedSitesByScheduleId[d.scheduleId] ?? d.recommendedSite)
                })
        }
    }
}

public extension GooseStackRecipeSummary {
    /// Shared projection from a stored `StackRecipeRecord`.
    init(_ r: StackRecipeRecord) {
        self.init(id: r.id, name: r.name, signature: r.signature, timingLabel: r.timingLabel,
                  defaultHourMin: r.defaultHourMin, itemCount: r.items.count)
    }
}

extension DailyPkExposurePoint {
    /// Shared projection from `PkCompoundDailyExposure`.
    package init(_ e: PkCompoundDailyExposure) {
        self.init(dayIso: e.dayIso, peakCanonical: e.peakCanonical, troughCanonical: e.troughCanonical,
                  bedtimeCanonical: e.bedtimeCanonical, auc24CanonicalHours: e.auc24CanonicalHours)
    }

    /// Evaluates daily PK exposure across `days` via `PkDailyExposureSummary.evaluate` and maps to v3 points.
    public static func evaluate(compound: PkCompoundSpec, doses: [PkDoseInput], days: [PkLocalDate], zone: PkZone,
                                mealEpochsSec: [Int64] = [], bedtimeEpochByDay: [String: Int64] = [:],
                                stepSec: Int64 = 1_800) throws -> [DailyPkExposurePoint] {
        try PkDailyExposureSummary.evaluate(
            compound: compound, doses: doses, days: days, zone: zone,
            mealEpochsSec: mealEpochsSec, bedtimeEpochByDay: bedtimeEpochByDay, stepSec: stepSec
        ).map(DailyPkExposurePoint.init)
    }
}

public extension ProgramPhaseBand {
    /// Builds contiguous day-index bands per canonical compound id from `PkHorizonEngine.dayKind` over `[0, days)`.
    /// Only real cycle-off days set `isCycleOff = true`.
    /// Without the logged doses a titration that waits for them reads as still on its first step.
    static func bands(programs: [ProgramRecord], schedules: [DoseSchedule], windowStart: PkLocalDate,
                      days: Int, zone: PkZone, customCompounds: [PkCompoundSpec] = []) -> [String: [ProgramPhaseBand]] {
        bands(programs: programs, schedules: schedules, doses: [], windowStart: windowStart, days: days, zone: zone,
              customCompounds: customCompounds)
    }

    /// The same, with each day in the step the logged `doses` had reached (`ScheduleProgress`).
    static func bands(programs: [ProgramRecord], schedules: [DoseSchedule], doses: [ScheduleDose], windowStart: PkLocalDate,
                      days: Int, zone: PkZone, customCompounds: [PkCompoundSpec] = []) -> [String: [ProgramPhaseBand]] {
        guard days > 0, !schedules.isEmpty else { return [:] }
        let programsById = Dictionary(uniqueKeysWithValues: programs.map { ($0.id, $0) })
        let relevant = schedules.filter { s in
            s.active || (s.programId.flatMap { programsById[$0]?.active } ?? false)
        }
        var out: [String: [ProgramPhaseBand]] = [:]
        for sched in relevant {
            let compoundId = GoosePkSampling.resolveSpec(sched.compoundId, customCompounds: customCompounds)?.id
                ?? DoseDueSlots.canonicalCompoundId(sched.compoundId)
            guard out[compoundId] == nil else { continue }
            guard !sched.steps.isEmpty else { continue }
            let progress = ScheduleProgress(schedule: sched, doses: doses, zone: zone)
            let programEndDay = sched.programId.flatMap { programsById[$0]?.endDayIso }.flatMap(PkLocalDate.init(iso:))
            let schedEndDay = PkHorizonEngine.lastDay(of: sched, zone: zone)
            let hardEndDay: PkLocalDate? = switch (programEndDay, schedEndDay) {
            case let (a?, b?): min(a, b)
            case let (a?, nil): a
            case let (nil, b?): b
            case (nil, nil): nil
            }
            var spans: [ProgramPhaseBand] = []
            for idx in 0..<days {
                let day = windowStart.plusDays(Int64(idx))
                guard let dayStep = progress.step(on: day) else { continue }
                if let hardEndDay, day > hardEndDay { continue }
                let kind = progress.kind(on: day)
                let isCycleOff = kind == .cycleOff
                let stepLabel = dayStep.label.trimmingCharacters(in: .whitespacesAndNewlines)
                let label: String = switch kind {
                case .cycleOff: "Cycle off"
                case .washout: stepLabel.isEmpty ? "Washout" : stepLabel
                case .onDay: dayStep.shownLabel
                }
                if var last = spans.last, last.endDayIdx + 1 == idx, last.label == label, last.isCycleOff == isCycleOff {
                    last.endDayIdx = idx
                    spans[spans.count - 1] = last
                } else {
                    spans.append(ProgramPhaseBand(startDayIdx: idx, endDayIdx: idx, label: label, isCycleOff: isCycleOff))
                }
            }
            if !spans.isEmpty { out[compoundId] = spans }
        }
        return out
    }
}

/// The similar days of a dose, and how many nights could be none.
package struct SimilarDays: Sendable, Hashable {
    package var matches: [SimilarDayMatchSummary]
    /// How many of the nights after an earlier dose are rest or sick days (`CoreRead.daysLeftOut`), so that they are no match.
    /// nil when those days could not be read, and then nothing matches.
    package var leftOut: Int?
}

extension SimilarDayMatchSummary {
    /// `find` without the nights left out.
    public static func build(compoundId: String, doses: [GooseDoseRecord], days: [TrendsInputs.Day], zone: PkZone,
                             customCompounds: [PkCompoundSpec] = [], deepMinByDay: [String: Double] = [:],
                             maxMatches: Int = PkSimilarDayMatcher.defaultMaxMatches,
                             leavingOut: Set<String>? = []) -> [SimilarDayMatchSummary] {
        find(compoundId: compoundId, doses: doses, days: days, zone: zone, customCompounds: customCompounds,
             deepMinByDay: deepMinByDay, maxMatches: maxMatches, leavingOut: leavingOut).matches
    }

    /// Finds up to `maxMatches` similar past dose days for `compoundId` (anchored on its latest dose) and pairs
    /// them with deltas against the window's baseline means. `leavingOut` are the rest and sick days (`CoreRead.daysLeftOut`):
    /// no night of theirs is a match or in a mean. nil when they could not be read, and then nothing matches.
    package static func find(compoundId: String, doses: [GooseDoseRecord], days: [TrendsInputs.Day], zone: PkZone,
                             customCompounds: [PkCompoundSpec] = [], deepMinByDay: [String: Double] = [:],
                             maxMatches: Int = PkSimilarDayMatcher.defaultMaxMatches,
                             leavingOut: Set<String>? = []) -> SimilarDays {
        guard let leavingOut else { return SimilarDays(matches: [], leftOut: nil) }
        let resolvedSpec = GoosePkSampling.resolveSpec(compoundId, customCompounds: customCompounds)
        let canonical = resolvedSpec?.id ?? DoseDueSlots.canonicalCompoundId(compoundId)
        let events: [DoseEvent] = doses.compactMap { d -> DoseEvent? in
            guard d.doseUnknown != true, d.amount > 0 else { return nil }
            let dSpec = GoosePkSampling.resolveSpec(d.compoundId, customCompounds: customCompounds)
            let dCanonical = dSpec?.id ?? DoseDueSlots.canonicalCompoundId(d.compoundId)
            guard dCanonical == canonical else { return nil }
            // Days are like each other by how much was taken, so a dose nobody can measure is like none.
            var input = try? d.pkInput()
            if let dSpec { input = input?.measured(for: dSpec) }
            guard let qty = input?.quantity else { return nil }
            let origin: DoseRouteOrigin = if let r = d.route {
                .recorded(r)
            } else if d.routeUnrecorded == true {
                .omitted
            } else {
                .recorded(dSpec?.defaultRoute ?? .oral)
            }
            return try? DoseEvent(
                d.id.isEmpty ? "\(canonical)@\(d.takenAtEpochSec)" : d.id,
                canonical,
                dSpec?.name ?? CompoundName.unknown,
                qty.family == .mass ? qty.toCanonical() : 0.0,
                d.takenAtEpochSec,
                d.overrideHalfLifeHours ?? dSpec?.halfLifeHours ?? 0.0,
                doseAmount: qty.amount,
                doseUnit: qty.unit,
                route: origin.recordedRoute ?? .oral,
                formulation: d.formulation ?? .immediateRelease,
                fedState: d.fedState ?? .auto,
                scheduleId: d.scheduleId,
                doseUnknown: false,
                overrideHalfLifeHours: d.overrideHalfLifeHours,
                routeOrigin: origin
            )
        }.sorted { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }
        guard let target = events.last else { return SimilarDays(matches: [], leftOut: 0) }
        let candidates = Array(events.dropLast())
        /// The matcher asks what followed the day a dose was taken on. The night that did is filed under the day after.
        func night(after dose: DoseEvent) -> String {
            DoseDueSlots.nightDay(afterDoseAt: dose.takenAtEpochSec, zone: dose.captureZoneOr(zone)).description
        }
        var found = SimilarDays(matches: [], leftOut: Set(candidates.map(night)).intersection(leavingOut).count)

        // A day or a night that is not over is no outcome and is in no mean.
        let days = days.filter { !leavingOut.contains($0.dayIso) }.map(\.finished)
        let rows = Dictionary(days.map { ($0.dayIso, $0) }, uniquingKeysWith: { _, last in last })
        var outcomesByDayIso: [String: PkDayBodyOutcome] = [:]
        for dose in candidates {
            let doseIso = DoseDueSlots.logicalDay(nowSec: dose.takenAtEpochSec, zone: dose.captureZoneOr(zone)).description
            let nightIso = night(after: dose)
            guard let row = rows[nightIso] else { continue }
            if let outcome = try? PkDayBodyOutcome(
                dayIso: doseIso,
                asleepMinutes: finiteOrNil(row.sleepMinutes),
                deepMinutes: finiteOrNil(deepMinByDay[nightIso]),
                restingHrBpm: finiteOrNil(row.restingHrBpm),
                hrvMs: finiteOrNil(row.hrvMs),
                recoveryPct: finiteOrNil(row.recoveryPct),
                dayStrain: finiteOrNil(rows[doseIso]?.dayStrain)
            ) {
                outcomesByDayIso[doseIso] = outcome
            }
        }
        guard !outcomesByDayIso.isEmpty else { return found }

        let specOpt: PkSpecOption = resolvedSpec.map(PkSpecOption.value) ?? .catalogLookup
        let matches = (try? PkSimilarDayMatcher.findSimilarDays(
            targetDose: target, candidateDoses: candidates, outcomesByDayIso: outcomesByDayIso,
            compoundSpec: specOpt, zone: zone, maxMatches: maxMatches)) ?? []
        guard !matches.isEmpty else { return found }

        let dates = days.compactMap { PkLocalDate(iso: $0.dayIso)?.epochDay }
        let needed = MeanStretch(days: Int((dates.max() ?? 0) - (dates.min() ?? 0)) + 1).daysNeeded
        func mean(_ values: [Double?]) -> Double? {
            let stats = GooseBaselineStats.over(values)
            return stats.count >= needed ? stats.mean : nil
        }
        let rhrBase = mean(days.map(\.restingHrBpm)), hrvBase = mean(days.map(\.hrvMs))
        let deepBase = mean(days.map { deepMinByDay[$0.dayIso] })

        found.matches = matches.map { m in
            let doseCanonical = DoseQuantity(m.referenceDose.doseAmount, m.referenceDose.doseUnit).toCanonical()
            let rhrDelta = m.outcome.restingHrBpm.flatMap { v in rhrBase.map { v - $0 } }
            let hrvDelta = m.outcome.hrvMs.flatMap { v in hrvBase.map { v - $0 } }
            let deepDelta = m.outcome.deepMinutes.flatMap { v in deepBase.map { v - $0 } }
            return SimilarDayMatchSummary(
                dayIso: m.outcome.dayIso,
                doseCanonical: doseCanonical,
                rhrDeltaBpm: finiteOrNil(rhrDelta),
                hrvDeltaMs: finiteOrNil(hrvDelta),
                deepDeltaMin: finiteOrNil(deepDelta),
                nadirShiftMin: nil
            )
        }
        return found
    }
}

public extension ProgramSummary {
    /// Core v3 builder populating `adherencePct`, `peakCanonical`, and `troughCanonical` without Kotlin aggregation.
    ///
    /// `schedules` are those of every program, and `adherencePct` is this program's part of them, so a dose of another program of
    /// the same compound does not count for it (PROGRAMS-027, PROGRAMS-049). `skippedSlotKeys`: `DoseDueSlots.skippedSlotKeys`.
    static func build(program: ProgramRecord, schedules: [DoseSchedule], doses: [DoseEvent],
                      specs: [PkCompoundSpec], customCompounds: [PkCompoundSpec] = [],
                      compoundOverrides: [String: Double] = [:], recoveries: [String: String] = [:],
                      mealEpochsSec: [Int64] = [], todayIso: String, nowEpochSec: Int64,
                      zone: PkZone, trialStatusBadge: String? = nil, skippedSlotKeys: Set<String> = []) -> ProgramSummary {
        let programSchedules = schedules.filter { $0.programId == program.id }
        var adherencePct: Double?, adherence: AdherenceScopeWindow?
        var peakCanonical: Double?
        var troughCanonical: Double?

        if let todayDate = PkLocalDate(iso: todayIso), !programSchedules.isEmpty {
            let startCandidate = PkLocalDate(iso: program.startDayIso).map { max($0, todayDate.plusDays(-27)) }
                ?? todayDate.plusDays(-27)
            let fromDate = min(startCandidate, todayDate)
            let fromIso = fromDate.description
            if let cal = try? AdherenceCalendarEvaluator.evaluate(
                schedules: schedules, doses: doses, recoveries: recoveries,
                fromDayIso: fromIso, toDayIso: todayIso, todayIso: todayIso,
                nowEpochSec: nowEpochSec, zone: zone, skippedSlotKeys: skippedSlotKeys, only: Set(programSchedules.map(\.id))) {
                adherencePct = finiteOrNil(cal.programAdherencePct)
                adherence = cal.scopeProgram
            }
            let fromEpoch = DoseDueSlots.logicalDayWindow(fromDate, zone: zone).start
            let toEpoch = DoseDueSlots.logicalDayWindow(todayDate, zone: zone).end - 1
            var peaks: [Double] = []
            var troughs: [Double] = []
            for sched in programSchedules where sched.active {
                guard let spec = specs.first(where: { $0.id.caseInsensitiveCompare(sched.compoundId) == .orderedSame })
                    ?? GoosePkSampling.resolveSpec(sched.compoundId, customCompounds: customCompounds) else { continue }
                let confirmed = doses.compactMap { d -> PkDoseInput? in
                    let resolvedId = GoosePkSampling.resolveSpec(d.compoundId, customCompounds: customCompounds)?.id ?? d.compoundId
                    guard resolvedId == spec.id else { return nil }
                    let ov = d.overrideHalfLifeHours ?? compoundOverrides[resolvedId]
                    var input = try? PkDoseInput(
                        id: d.id, compoundId: resolvedId, quantity: DoseQuantity(d.doseAmount, d.doseUnit),
                        takenAtEpochSec: d.takenAtEpochSec, route: d.route, formulation: d.formulation,
                        fedState: d.fedState, doseUnknown: d.doseUnknown,
                        overrideHalfLifeHours: ov, scheduleId: d.scheduleId, utcOffsetSeconds: d.utcOffsetSeconds)
                    input?.scheduleStepIndex = d.scheduleStepIndex
                    input?.slotKey = d.externalRefId
                    input?.heldMg = d.heldMg
                    input?.isUnreadable = d.unreadable != nil
                    input?.isRouteUnrecorded = d.recordedRoute == nil
                    return input
                }
                if let eval = try? PkHorizonEngine.evaluateHorizon(
                    compound: spec, confirmedDoses: confirmed, schedule: sched, running: schedules, skippedSlotKeys: skippedSlotKeys,
                    startEpochSec: fromEpoch, endEpochSec: toEpoch, asOfEpochSec: nowEpochSec,
                    stepSec: 86_400, mealEpochsSec: mealEpochsSec, zone: zone), !eval.points.isEmpty {
                    if eval.overallPeakCanonical.isFinite { peaks.append(eval.overallPeakCanonical) }
                    if eval.overallTroughCanonical.isFinite { troughs.append(eval.overallTroughCanonical) }
                }
            }
            peakCanonical = finiteOrNil(peaks.max())
            troughCanonical = finiteOrNil(troughs.min())
        }

        return ProgramSummary(
            id: program.id, title: program.title, kind: program.kind,
            startDayIso: program.startDayIso, endDayIso: program.endDayIso,
            active: program.active, cycleOnDays: program.cycleOnDays,
            cycleOffDays: program.cycleOffDays, adherencePct: adherencePct, adherence: adherence,
            peakCanonical: peakCanonical, troughCanonical: troughCanonical,
            trialStatusBadge: trialStatusBadge)
    }
}
