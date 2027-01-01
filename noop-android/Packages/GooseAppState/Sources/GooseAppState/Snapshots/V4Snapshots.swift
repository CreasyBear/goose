import Foundation
import GooseBiohack

// Goose v0.3 schemaVersion = 4 snapshots, composite fence tokens, strict explicit-null decoding,
// and lazy typed panel payloads (`Spacetime36hSnapshot`, `RrWindowSnapshot`, `HardwareConsoleSnapshot`,
// `PhaseLockNightCurvesPage`, `VialBenchSnapshot`).
//
// Legacy `schemaVersion = 3` (`GooseGoldenSnapshot`) stays untouched for frozen `00..06` parity.
// Every struct carrying optional fields conforms to `ExplicitNullEncoding` so suppressed or unmeasured
// values serialize as explicit JSON `null` with their key present.

// MARK: - Composite Snapshot Fence Tokens (EX-12 / P1.3 / P1.4)

public enum SnapshotTokenError: Error, Equatable, Sendable, CustomStringConvertible {
    case staleSnapshotToken(expected: String, actual: String)
    case invalidSchemaVersion(found: Int, expected: Int)
    case unknownWireKey(path: String, key: String)
    case missingWireKey(path: String, key: String)
    case sampleBoundViolation(path: String, found: Int, rule: String)

    public var description: String {
        switch self {
        case .staleSnapshotToken(let expected, let actual):
            return "STALE_SNAPSHOT_TOKEN (expected \(expected), got \(actual))"
        case .invalidSchemaVersion(let found, let expected):
            return "Schema version mismatch (found \(found), expected \(expected))"
        case .unknownWireKey(let path, let key):
            return "Unknown key '\(key)' at '\(path)'"
        case .missingWireKey(let path, let key):
            return "Missing required key '\(key)' at '\(path)'"
        case .sampleBoundViolation(let path, let found, let rule):
            return "Sample bound violation at '\(path)' (found \(found), rule: \(rule))"
        }
    }
}

/// Core-only fence token for pure `WhoopStore` telemetry pages and core-only PhaseLock anchors
/// (`CHRONO`, `SLEEP_ONSET`, `HR_NADIR`).
public struct CoreFenceToken: Codable, Equatable, Sendable, Hashable {
    public var storeGeneration: UInt64
    public var coreStoreRevision: UInt64

    public init(storeGeneration: UInt64, coreStoreRevision: UInt64) {
        self.storeGeneration = storeGeneration
        self.coreStoreRevision = coreStoreRevision
    }

    public var opaqueKey: String { "core:\(storeGeneration):\(coreStoreRevision)" }

    public func verify(matches other: CoreFenceToken) throws {
        if self != other {
            throw SnapshotTokenError.staleSnapshotToken(expected: opaqueKey, actual: other.opaqueKey)
        }
    }
}

/// Biohack/journal-only fence token for paged `biohack.doseDetail` (`doseHistory` / `notes`),
/// `listAllDoses`, `doseExportPayloads`, and `channelCurveForBiologicalDay`.
public struct JournalFenceToken: Codable, Equatable, Sendable, Hashable {
    public var storeGeneration: UInt64
    public var journalRevision: UInt64

    public init(storeGeneration: UInt64, journalRevision: UInt64) {
        self.storeGeneration = storeGeneration
        self.journalRevision = journalRevision
    }

    public var opaqueKey: String { "journal:\(storeGeneration):\(journalRevision)" }

    public func verify(matches other: JournalFenceToken) throws {
        if self != other {
            throw SnapshotTokenError.staleSnapshotToken(expected: opaqueKey, actual: other.opaqueKey)
        }
    }
}

/// Full 4-tuple composite fence token for mixed PhaseLock anchors (`LAST_CAF`, `DINNER`) that depend
/// on `WhoopStore`, `GooseBiohack`, and `FoodLogStore`.
public struct CompositeFenceToken: Codable, Equatable, Sendable, Hashable {
    public var storeGeneration: UInt64
    public var coreStoreRevision: UInt64
    public var journalRevision: UInt64
    public var foodRevision: UInt64

    public init(storeGeneration: UInt64, coreStoreRevision: UInt64, journalRevision: UInt64, foodRevision: UInt64) {
        self.storeGeneration = storeGeneration
        self.coreStoreRevision = coreStoreRevision
        self.journalRevision = journalRevision
        self.foodRevision = foodRevision
    }

    public var opaqueKey: String { "comp:\(storeGeneration):\(coreStoreRevision):\(journalRevision):\(foodRevision)" }

    public func verify(matches other: CompositeFenceToken) throws {
        if self != other {
            throw SnapshotTokenError.staleSnapshotToken(expected: opaqueKey, actual: other.opaqueKey)
        }
    }
}

// MARK: - Biomarker v4 Extension (`CAP-34`)

/// Extends `BiomarkerBand` for schema v4 without disturbing v3 exhaustive switches in existing iOS views.
public enum BiomarkerBandV4: String, Codable, Sendable, Hashable, CaseIterable {
    case optimal = "OPTIMAL"
    case standard = "STANDARD"
    case outOfRange = "OUT_OF_RANGE"
    case qualitative = "QUALITATIVE"

    public init(_ legacy: BiomarkerBand) {
        switch legacy {
        case .optimal: self = .optimal
        case .standard: self = .standard
        case .outOfRange: self = .outOfRange
        }
    }
}

public struct BiomarkerDrawPointV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var markerKey: String
    public var displayName: String
    public var date: String
    public var value: Double?
    public var valueText: String?
    public var unit: String
    public var band: BiomarkerBandV4
    public var referenceText: String?
    public var previousDate: String?
    public var absoluteDelta: Double?
    public var percentDelta: Double?

    public init(markerKey: String, displayName: String, date: String, value: Double?, valueText: String?,
                unit: String, band: BiomarkerBandV4, referenceText: String?, previousDate: String? = nil,
                absoluteDelta: Double? = nil, percentDelta: Double? = nil) {
        self.markerKey = markerKey
        self.displayName = displayName
        self.date = date
        self.value = value
        self.valueText = valueText
        self.unit = unit
        self.band = band
        self.referenceText = referenceText
        self.previousDate = previousDate
        self.absoluteDelta = absoluteDelta
        self.percentDelta = percentDelta
    }
}

// MARK: - Today v4 Pre-Truncation Membership (`CAP-54`)

public struct ChannelMembershipV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public static let maxSampledChannels: Int = 12
    public static let maxRingedChannels: Int = 2

    /// All active drawable compounds ranked BEFORE truncation cap.
    public var eligibleDrawableIds: [String]
    /// The compounds on board, as a fixture file has them. A live page asks `GooseOnBoard`.
    public var onBoardIds: [String]
    /// First `<= 12` ranked drawable channels carrying 512-sample curves.
    public var sampledChannelIds: [String]
    /// `eligibleDrawableIds \ sampledChannelIds` — fetch curves lazily via `biohack.channelCurveForBiologicalDay`.
    public var omittedChannelIds: [String]
    /// Top `<= 2` ranked channels ringed on the horology dial.
    public var ringedIds: [String]
    /// Non-curve intake-only compounds (`TISSUE_SATURATION`, `HOMEOSTATIC_INTAKE`, `TISSUE_STORE`).
    public var intakeOnlyIds: [String]
    /// Pre-truncation headline count string (e.g. `"15 on board · 2 ringed · 3 omitted"`).
    public var headlineSummary: String

    public init(eligibleDrawableIds: [String], onBoardIds: [String], sampledChannelIds: [String],
                omittedChannelIds: [String], ringedIds: [String], intakeOnlyIds: [String]) {
        self.eligibleDrawableIds = eligibleDrawableIds
        self.onBoardIds = onBoardIds
        self.sampledChannelIds = sampledChannelIds
        self.omittedChannelIds = omittedChannelIds
        self.ringedIds = ringedIds
        self.intakeOnlyIds = intakeOnlyIds
        self.headlineSummary = "\(onBoardIds.count) on board · \(ringedIds.count) ringed · \(omittedChannelIds.count) omitted"
    }
}

public struct TodaySnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var dayIso: String
    public var streamWindowStartEpochSec: Int64
    public var streamWindowEndEpochSec: Int64
    public var sampleCount: Int
    public var nowEpochSec: Int64
    public var bedtimeEpochSec: Int64
    public var metrics: GooseDayMetrics
    public var membership: ChannelMembershipV4
    public var channels: [GooseStreamChannel]
    public var milestones: [TodaySnapshot.Milestone]
    public var doseMarks: [TodaySnapshot.DoseMark]
    public var sleepArc: GooseSpan?
    public var caffeine: TodaySnapshot.Caffeine
    public var momentum: TodaySnapshot.Momentum
    public var dueCheckIns: [GooseDueCheckIn]
    public var twin: TodaySnapshot.Twin
    public var dueGroups: [GooseDueGroupSummary]
    public var activeLotAlerts: [LotSupplyAlert]
    public var empiricalResponseCues: [BodyResponseCue]

    /// True while the biological day's sleep night has not closed/scored (`metrics.sleepMinutes == nil`).
    public var isOpenNight: Bool { metrics.sleepMinutes == nil }

    /// Bedtime caffeine estimate when the night is closed/scored, or `nil` while the night is still open so UI
    /// layers never surface an unscored bedtime projection (e.g. `66 mg`) on an open night.
    public var bedtimeCaffeineMgHonest: Double? { isOpenNight ? nil : caffeine.atBedtimeMg }

    /// Computed (never stored JSON key) modelled bedtime caffeine projection regardless of night-open status.
    public var bedtimeCaffeineModelledMg: Double { caffeine.atBedtimeMg }

    /// Canonical honesty-guarded bedtime caffeine readout (`"— mg"` on an open night, formatted mg when scored).
    public var bedtimeCaffeineReadout: String {
        guard let mg = bedtimeCaffeineMgHonest, mg.isFinite else { return "— mg" }
        if mg < 0.5 { return "0 mg" }
        if mg < 10 { return String(format: "%.1f mg", mg) }
        return "\(Int(mg.rounded())) mg"
    }

    /// Canonical status caption accompanying the bedtime caffeine cutoff readout.
    public var bedtimeCaffeineCutoffLabel: String {
        isOpenNight ? "Unscored @ cutoff" : "\(bedtimeCaffeineReadout) @ cutoff"
    }
}

// MARK: - Substances v4

public struct SubstancesSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var riverStartEpochSec: Int64
    public var riverEndEpochSec: Int64
    public var sampleCount: Int
    public var nowEpochSec: Int64
    public var rivers: [SubstancesSnapshot.River]
    public var onBoard: [SubstancesSnapshot.OnBoard]
    public var onBoardMassTotalMg: Double
    public var intakeOnlyIds: [String]
    public var forecasts: [SubstancesSnapshot.Forecast]
    public var overlaps: [SubstancesSnapshot.Overlap]
    public var dueCheckIns: [GooseDueCheckIn]
    public var stackRecipes: [GooseStackRecipeSummary]
    public var programs: [ProgramSummary]
    public var inventoryLots: [InventoryLotStatus]
    public var siteRings: [VialBenchSnapshot.SiteRotationRing]

    public static func build(_ input: SubstancesInputs, slotReferenceEpochSec: Int64? = nil,
                             siteRings: [VialBenchSnapshot.SiteRotationRing] = []) throws -> SubstancesSnapshotV4 {
        let base = try SubstancesSnapshot.build(input, slotReferenceEpochSec: slotReferenceEpochSec)
        let pkDoses = try input.doses.map { try $0.pkInput() }
        let overrides = try input.compoundOverrides.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        var intakeIds: [String] = []
        var seen = Set<String>()
        for (spec, _) in GoosePkSampling.groupByCompound(pkDoses, customCompounds: input.customCompounds, compoundOverrides: overrides)
        where !GoosePkSampling.isDrawn(spec) {
            if seen.insert(spec.id).inserted { intakeIds.append(spec.id) }
        }
        intakeIds.sort { Array($0.utf16).lexicographicallyPrecedes(Array($1.utf16)) }

        let resolvedRings: [VialBenchSnapshot.SiteRotationRing]
        if !siteRings.isEmpty {
            resolvedRings = siteRings
        } else {
            let siteUses = SiteUse.of(input.doses, zone: input.zone.pkZone)
            let schedByCompound = Dictionary(grouping: input.schedules, by: { $0.compoundId.lowercased() })
            var out: [VialBenchSnapshot.SiteRotationRing] = []
            for (spec, _) in GoosePkSampling.groupByCompound(pkDoses, customCompounds: input.customCompounds, compoundOverrides: overrides) {
                guard InjectionSiteRotationAdvisor.requiresRotation(route: spec.defaultRoute) else { continue }
                let sched = schedByCompound[spec.id.lowercased()]?.first
                let status = InjectionSiteRotationAdvisor.rotationStatus(
                    route: spec.defaultRoute, policy: sched?.sitePolicy, allowedSites: sched?.allowedSites,
                    uses: siteUses, nowEpochSec: input.nowEpochSec)
                out.append(VialBenchSnapshot.SiteRotationRing(
                    compoundId: spec.id, route: spec.defaultRoute, status: status))
            }
            resolvedRings = out.sorted { $0.compoundId < $1.compoundId }
        }

        return SubstancesSnapshotV4(
            riverStartEpochSec: base.riverStartEpochSec, riverEndEpochSec: base.riverEndEpochSec,
            sampleCount: base.sampleCount, nowEpochSec: base.nowEpochSec,
            rivers: base.rivers, onBoard: base.onBoard, onBoardMassTotalMg: base.onBoardMassTotalMg,
            intakeOnlyIds: intakeIds, forecasts: base.forecasts, overlaps: base.overlaps,
            dueCheckIns: base.dueCheckIns, stackRecipes: base.stackRecipes, programs: base.programs,
            inventoryLots: base.inventoryLots, siteRings: resolvedRings)
    }
}

// MARK: - Trends v4 Measured Mask (`CAP-06`, `CAP-56`)

public struct TrendSeriesV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var metric: GooseTrendMetric
    public var days: Int
    public var startDayIso: String
    public var values: Float32Samples
    public var rolling7: Float32Samples
    /// Explicit per-day boolean mask (`true` iff measured finite value) so UI breaks traces across missing nights
    /// without bridging compacted rolling 7d averages.
    public var measuredMask: [Bool]
    public var scoredDays: Int

    public init(_ legacy: TrendsSnapshot.Series) {
        self.metric = legacy.metric
        self.days = legacy.days
        self.startDayIso = legacy.startDayIso
        self.values = legacy.values
        self.rolling7 = legacy.rolling7
        let mask = legacy.values.values.map(\.isFinite)
        self.measuredMask = mask
        self.scoredDays = mask.filter { $0 }.count
    }
}

public struct TrendLaneV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var lane: GooseTrendLane
    public var days: Int
    public var startDayIso: String
    public var values: Float32Samples
    public var rolling7: Float32Samples
    public var measuredMask: [Bool]
    public var scoredDays: Int

    public init(_ legacy: TrendsSnapshot.Lane) {
        self.lane = legacy.lane
        self.days = legacy.days
        self.startDayIso = legacy.startDayIso
        self.values = legacy.values
        self.rolling7 = legacy.rolling7
        let mask = legacy.values.values.map(\.isFinite)
        self.measuredMask = mask
        self.scoredDays = mask.filter { $0 }.count
    }
}

public struct TrendsSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var endDayIso: String
    public var series: [TrendSeriesV4]
    public var summaries: [TrendsSnapshot.Summary]
    public var overlays: [TrendsSnapshot.Overlay]
    public var spo2Lanes: [TrendLaneV4]?
    public var spo2Summary: TrendsSnapshot.LaneSummary?
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var biomarkerDraws: [BiomarkerDrawPointV4]
    public var similarDayMatches: [SimilarDayMatchSummary]
    /// `TrendsSnapshot.daysLeftOut`.
    public var daysLeftOut: [String]?

    public init(_ legacy: TrendsSnapshot, biomarkerDraws: [BiomarkerDrawPointV4] = []) {
        self.endDayIso = legacy.endDayIso
        self.series = legacy.series.map(TrendSeriesV4.init)
        self.summaries = legacy.summaries
        self.overlays = legacy.overlays
        self.spo2Lanes = legacy.spo2Lanes?.map(TrendLaneV4.init)
        self.spo2Summary = legacy.spo2Summary
        self.biomarkerDeltas = legacy.biomarkerDeltas
        self.biomarkerDraws = biomarkerDraws
        self.similarDayMatches = legacy.similarDayMatches
        self.daysLeftOut = legacy.daysLeftOut
    }
}

// MARK: - Program Rollup v4 Completeness (`CAP-48`)

public struct PeakVsTroughSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var compoundId: String
    public var peakDayCount: Int
    public var troughDayCount: Int
    public var peakRhrMean: Double?
    public var troughRhrMean: Double?
    public var peakHrvMean: Double?
    public var troughHrvMean: Double?
    public var peakRecoveryMean: Double?
    public var troughRecoveryMean: Double?
    /// `PeakVsTroughComparison`: the nights that each mean rests on.
    public var peakRhrNights: Int, troughRhrNights: Int
    public var peakHrvNights: Int, troughHrvNights: Int
    public var peakRecoveryNights: Int, troughRecoveryNights: Int

    public init(_ c: PeakVsTroughComparison) {
        compoundId = c.compoundId
        peakDayCount = c.peakDayCount
        troughDayCount = c.troughDayCount
        peakRhrMean = c.peakRhrMean
        troughRhrMean = c.troughRhrMean
        peakHrvMean = c.peakHrvMean
        troughHrvMean = c.troughHrvMean
        peakRecoveryMean = c.peakRecoveryMean
        troughRecoveryMean = c.troughRecoveryMean
        peakRhrNights = c.peakRhrNights
        troughRhrNights = c.troughRhrNights
        peakHrvNights = c.peakHrvNights
        troughHrvNights = c.troughHrvNights
        peakRecoveryNights = c.peakRecoveryNights
        troughRecoveryNights = c.troughRecoveryNights
    }
}

public struct ProgramStepRollupSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var stepIndex: Int
    public var stepLabel: String
    public var daysInPhase: Int
    public var dosesTaken: Int
    public var dosesPlanned: Int
    public var adherencePct: Double?
    public var meanActualDoseCanonical: Double?
    public var meanPeakExposure: Double?
    public var meanTroughExposure: Double?
    public var rhrDelta: MetricDeltaSnapshot
    public var hrvDelta: MetricDeltaSnapshot
    public var recoveryDelta: MetricDeltaSnapshot
    public var deepDelta: MetricDeltaSnapshot
    public var remDelta: MetricDeltaSnapshot
    public var stressDelta: MetricDeltaSnapshot
    public var hrNadirShiftMinDelta: MetricDeltaSnapshot
    public var bodyWeightKgDelta: MetricDeltaSnapshot

    public init(_ s: ProgramStepRollup) {
        stepIndex = s.stepIndex
        stepLabel = s.stepLabel
        daysInPhase = s.daysInPhase
        dosesTaken = s.dosesTaken
        dosesPlanned = s.dosesPlanned
        adherencePct = s.adherencePct
        meanActualDoseCanonical = s.meanActualDoseCanonical
        meanPeakExposure = s.meanPeakExposure
        meanTroughExposure = s.meanTroughExposure
        rhrDelta = MetricDeltaSnapshot(s.rhrDelta)
        hrvDelta = MetricDeltaSnapshot(s.hrvDelta)
        recoveryDelta = MetricDeltaSnapshot(s.recoveryDelta)
        deepDelta = MetricDeltaSnapshot(s.deepDelta)
        remDelta = MetricDeltaSnapshot(s.remDelta)
        stressDelta = MetricDeltaSnapshot(s.stressDelta)
        hrNadirShiftMinDelta = MetricDeltaSnapshot(s.hrNadirShiftMinDelta)
        bodyWeightKgDelta = MetricDeltaSnapshot(s.bodyWeightKgDelta)
    }
}

public struct ProgramRollupSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var programId: String
    public var title: String
    public var startDayIso: String
    public var endDayIso: String?
    public var preProgramBaselineDays: Int
    public var onProgramMetricDays: Int
    public var progressBanner: String?
    public var dosesTaken: Int
    public var dosesPlanned: Int
    public var adherencePct: Double?
    public var rhrDelta: MetricDeltaSnapshot
    public var hrvDelta: MetricDeltaSnapshot
    public var recoveryDelta: MetricDeltaSnapshot
    public var deepDelta: MetricDeltaSnapshot
    public var remDelta: MetricDeltaSnapshot
    public var overallStressDelta: MetricDeltaSnapshot
    public var overallHrNadirShiftMinDelta: MetricDeltaSnapshot
    public var bodyWeightDelta: MetricDeltaSnapshot
    public var bodyWeightDeltaKg: Double?
    public var peakDaysVsTroughDays: PeakVsTroughSnapshotV4?
    public var stepRollups: [ProgramStepRollupSnapshotV4]
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var trialStatusBadge: String?

    public init(_ summary: ProgramResponseSummary, biomarkerDeltas: [BiomarkerIntervalSummary] = []) {
        programId = summary.programId
        title = summary.title
        startDayIso = summary.startDayIso
        endDayIso = summary.endDayIso
        preProgramBaselineDays = summary.preProgramBaselineDays
        onProgramMetricDays = summary.onProgramMetricDays
        progressBanner = summary.progressBanner
        dosesTaken = summary.dosesTaken
        dosesPlanned = summary.dosesPlanned
        adherencePct = summary.adherencePct
        rhrDelta = MetricDeltaSnapshot(summary.overallRhrDelta)
        hrvDelta = MetricDeltaSnapshot(summary.overallHrvDelta)
        recoveryDelta = MetricDeltaSnapshot(summary.overallRecoveryDelta)
        deepDelta = MetricDeltaSnapshot(summary.overallDeepDelta)
        remDelta = MetricDeltaSnapshot(summary.overallRemDelta)
        overallStressDelta = MetricDeltaSnapshot(summary.overallStressDelta)
        overallHrNadirShiftMinDelta = MetricDeltaSnapshot(summary.overallHrNadirShiftMinDelta)
        bodyWeightDelta = MetricDeltaSnapshot(summary.bodyWeightKgDelta)
        bodyWeightDeltaKg = summary.bodyWeightKgDelta.deltaMean
        peakDaysVsTroughDays = summary.peakDaysVsTroughDays.map(PeakVsTroughSnapshotV4.init)
        stepRollups = summary.stepRollups.map(ProgramStepRollupSnapshotV4.init)
        self.biomarkerDeltas = biomarkerDeltas
        trialStatusBadge = summary.trialStatusBadge
    }
}

// MARK: - Dose Detail v4 Honest Gating (`CAP-51`, `CAP-57`)

public struct DoseDetailTabV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var metricKey: String
    public var polarity: MetricPolarity
    public var nWith: Int
    public var nWithout: Int
    public var status: String
    public var progressLabel: String
    public var isCalibrated: Bool
    public var meanWith: Float?
    public var meanWithout: Float?
    public var meanDiff: Float?
    public var lag1Rho: Float?
    public var ar1Vif: Float?
    public var adjustedCiLow: Float?
    public var adjustedCiHigh: Float?
    public var rawP: Double?
    public var holmP: Double?
    public var tone: EffectSignalTone
    public var withPoints: [Float]
    public var withoutPoints: [Float]
    public var withSummary: DistributionSummary?
    public var withoutSummary: DistributionSummary?
}

public struct DoseDetailSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var compoundId: String
    public var startDayIso: String
    public var days: Int
    public var tabs: [DoseDetailTabV4]
    public var kde: DoseDetailSnapshot.Kde?
    public var impact: [DoseDetailSnapshot.ImpactRow]
    /// Hard-gated to `null` when no tab is calibrated (`nWith >= 14 && nWithout >= 2`).
    public var byAdjustedP: [Double]?
    public var dailyExposure: [DailyPkExposurePoint]
    public var similarDays: [SimilarDayMatchSummary]
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var activeLot: InventoryLotStatus?
    public var siteHistory: [InjectionSite]
    public var fenceToken: JournalFenceToken?
    public var nextCursor: String?

    public static func build(_ input: DoseDetailInputs, fenceToken: JournalFenceToken? = nil,
                             nextCursor: String? = nil) throws -> DoseDetailSnapshotV4 {
        guard let start = PkLocalDate(iso: input.startDayIso) else { throw GooseSnapshotError.invalid("startDayIso") }
        let n = input.doseTaken.count
        let tabSeries = input.series
        let honest = CausalInterferometerMath.computeHonestInterferometerEffects(tabSeries)
        let tabRows: [DoseDetailTabV4] = tabSeries.compactMap { t in
            honest[t.metricKey].map { e in
                DoseDetailTabV4(
                    metricKey: t.metricKey, polarity: t.polarity, nWith: e.nWith, nWithout: e.nWithout,
                    status: e.status, progressLabel: e.progressLabel, isCalibrated: e.isCalibrated,
                    meanWith: e.meanWith, meanWithout: e.meanWithout, meanDiff: e.meanDiff,
                    lag1Rho: e.lag1Rho, ar1Vif: e.ar1Vif, adjustedCiLow: e.adjustedCiLow,
                    adjustedCiHigh: e.adjustedCiHigh, rawP: e.rawTwoSidedP, holmP: e.holmAdjustedP,
                    tone: e.tone, withPoints: e.withPoints, withoutPoints: e.withoutPoints,
                    withSummary: e.withSummary, withoutSummary: e.withoutSummary)
            }
        }

        // No KDE until there are enough nights on both sides (`ComparedNights`).
        var kde: DoseDetailSnapshot.Kde?
        if let first = tabSeries.first, input.kdePoints >= 2 {
            let all = first.withSamples + first.withoutSamples
            let bw = CausalInterferometerMath.silvermanBandwidth(first.withSamples)
            let pad = bw.isFinite && bw > 0 ? 3 * bw : 1
            let lo = (all.min() ?? 0) - pad, hi = (all.max() ?? 0) + pad
            let step = (hi - lo) / Float(input.kdePoints - 1)
            let grid = (0..<input.kdePoints).map { lo + Float($0) * step }
            if let evaluated = CausalInterferometerMath.evaluateSilvermanKdeIfCalibrated(
                withSamples: first.withSamples, withoutSamples: first.withoutSamples, grid: grid) {
                kde = DoseDetailSnapshot.Kde(
                    metricKey: first.metricKey, bandwidthWith: evaluated.bandwidthWith,
                    grid: Float32Samples(grid),
                    densityWith: Float32Samples(evaluated.densityWith),
                    densityWithout: Float32Samples(evaluated.densityWithout))
            }
        }

        let legacy = try DoseDetailSnapshot.build(input)
        let anyCalibrated = tabRows.contains(where: \.isCalibrated)
        let calibratedPValues: [Double]?
        if anyCalibrated {
            let pVals = legacy.impact.compactMap(\.pValue) + tabRows.compactMap(\.rawP)
            calibratedPValues = pVals.isEmpty ? nil : FalseDiscoveryRate.benjaminiYekutieli(pVals, q: input.fdrQ).adjusted.compactMap { finiteOrNil($0) }
        } else {
            calibratedPValues = nil
        }

        return DoseDetailSnapshotV4(
            compoundId: legacy.compoundId, startDayIso: start.description, days: n,
            tabs: tabRows, kde: kde, impact: legacy.impact, byAdjustedP: calibratedPValues,
            dailyExposure: input.dailyExposure, similarDays: input.similarDays,
            biomarkerDeltas: input.biomarkerDeltas, activeLot: input.activeLot,
            siteHistory: input.siteHistory, fenceToken: fenceToken, nextCursor: nextCursor)
    }
}

// MARK: - New Lazy Typed Snapshots (Section 1.1)

public struct Spacetime36hSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public struct SleepStageSpan: Codable, Equatable, Sendable {
        public var startEpochSec: Int64
        public var endEpochSec: Int64
        public var stage: String
        public init(startEpochSec: Int64, endEpochSec: Int64, stage: String) {
            self.startEpochSec = startEpochSec
            self.endEpochSec = endEpochSec
            self.stage = stage
        }
    }

    public struct EventMark: Codable, Equatable, Sendable, ExplicitNullEncoding {
        public var epochSec: Int64
        public var kind: String
        public var compoundId: String?
        public var slot: Int?
        public var label: String
        public init(epochSec: Int64, kind: String, compoundId: String? = nil, slot: Int? = nil, label: String) {
            self.epochSec = epochSec
            self.kind = kind
            self.compoundId = compoundId
            self.slot = slot
            self.label = label
        }
    }

    public struct GapSpan: Codable, Equatable, Sendable {
        public var startEpochSec: Int64
        public var endEpochSec: Int64
        public var durationSec: Double
        public init(startEpochSec: Int64, endEpochSec: Int64, durationSec: Double) {
            self.startEpochSec = startEpochSec
            self.endEpochSec = endEpochSec
            self.durationSec = durationSec
        }
    }

    public static let maxHrBins: Int = 2_160

    public var windowStartEpochSec: Int64
    public var windowEndEpochSec: Int64
    public var hrStepSec: Int
    /// Binned 60s HR (`<= 2,160` pts, `NaN` for gaps). Never carries raw 1 Hz R-R beats!
    public var hrBinned60s: Float32Samples
    public var sleepStages30s: [SleepStageSpan]
    public var pkTrackIds: [String]
    public var events: [EventMark]
    public var gaps: [GapSpan]
    public var unmeasuredTailMinutes: Int

    public init(windowStartEpochSec: Int64, windowEndEpochSec: Int64, hrStepSec: Int = 60,
                hrBinned60s: Float32Samples, sleepStages30s: [SleepStageSpan], pkTrackIds: [String],
                events: [EventMark], gaps: [GapSpan], unmeasuredTailMinutes: Int = 0) {
        self.windowStartEpochSec = windowStartEpochSec
        self.windowEndEpochSec = windowEndEpochSec
        self.hrStepSec = hrStepSec
        self.hrBinned60s = hrBinned60s
        self.sleepStages30s = sleepStages30s
        self.pkTrackIds = pkTrackIds
        self.events = events
        self.gaps = gaps
        self.unmeasuredTailMinutes = unmeasuredTailMinutes
    }
}

public struct RrWindowSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var windowStartEpochSec: Int64
    public var windowDurationSec: Double
    public var beatOffsetsMs: [Int32]
    public var rrIntervalsMs: Float32Samples
    public var sourceProvenance: [String]
    public var gaps: [Spacetime36hSnapshot.GapSpan]

    public init(windowStartEpochSec: Int64, windowDurationSec: Double,
                beatOffsetsMs: [Int32], rrIntervalsMs: Float32Samples,
                sourceProvenance: [String], gaps: [Spacetime36hSnapshot.GapSpan]) {
        self.windowStartEpochSec = windowStartEpochSec
        self.windowDurationSec = windowDurationSec
        self.beatOffsetsMs = beatOffsetsMs
        self.rrIntervalsMs = rrIntervalsMs
        self.sourceProvenance = sourceProvenance
        self.gaps = gaps
    }
}

package struct HardwareConsoleSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    package struct BatteryDrainPoint: Codable, Equatable, Sendable, ExplicitNullEncoding {
        package var epochSec: Int64
        package var socPct: Double
        package var voltageMv: Int?
        package var charging: Bool?
        package init(epochSec: Int64, socPct: Double, voltageMv: Int? = nil, charging: Bool? = nil) {
            self.epochSec = epochSec
            self.socPct = socPct
            self.voltageMv = voltageMv
            self.charging = charging
        }
    }

    package var batteryPct: Double?
    package var batteryVoltageMv: Int?
    package var batteryRemainingHours: Double?
    package var drainSlopePctPerHour: Double?
    /// `"MEASURED"`, `"RATED"`, or `"NONE"`.
    package var drainSource: String
    package var batterySeries14d: [BatteryDrainPoint]
    package var bondState: String
    package var pendingRawBatches: Int
    package var coldBytes: Int64
    package var hotBytes: Int64
    package var alarmVerdict: String?
    package var ecgReady: Bool
    package var imuReady: Bool
    package var storeLatched: Bool
    package var schemaVersion: Int
    package var availabilityStatus: String

    package init(batteryPct: Double?, batteryVoltageMv: Int?, batteryRemainingHours: Double?,
                drainSlopePctPerHour: Double?, drainSource: String, batterySeries14d: [BatteryDrainPoint],
                bondState: String, pendingRawBatches: Int, coldBytes: Int64, hotBytes: Int64,
                alarmVerdict: String?, ecgReady: Bool, imuReady: Bool, storeLatched: Bool,
                schemaVersion: Int, availabilityStatus: String) {
        self.batteryPct = batteryPct
        self.batteryVoltageMv = batteryVoltageMv
        self.batteryRemainingHours = batteryRemainingHours
        self.drainSlopePctPerHour = drainSlopePctPerHour
        self.drainSource = drainSource
        self.batterySeries14d = batterySeries14d
        self.bondState = bondState
        self.pendingRawBatches = pendingRawBatches
        self.coldBytes = coldBytes
        self.hotBytes = hotBytes
        self.alarmVerdict = alarmVerdict
        self.ecgReady = ecgReady
        self.imuReady = imuReady
        self.storeLatched = storeLatched
        self.schemaVersion = schemaVersion
        self.availabilityStatus = availabilityStatus
    }
}

public struct PhaseLockNightCurvesPage: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public static let maxLimit: Int = 7
    public static let binCount: Int = 45

    public struct NightCurve: Codable, Equatable, Sendable {
        public var dayIso: String
        public var anchorEpochSec: Int64
        /// Exactly 45 bins (`[-3h, +8h]` at 15-min steps).
        public var curveBpm: Float32Samples
        public init(dayIso: String, anchorEpochSec: Int64, curveBpm: Float32Samples) {
            self.dayIso = dayIso
            self.anchorEpochSec = anchorEpochSec
            self.curveBpm = curveBpm
        }
    }

    public var trigger: PhaseLockTrigger
    /// `"CORE_ONLY"` (`CHRONO`/`SLEEP_ONSET`/`HR_NADIR`) or `"COMPOSITE_4TUPLE"` (`LAST_CAF`/`DINNER`).
    public var anchorDependencyKind: String
    public var coreFence: CoreFenceToken?
    public var compositeFence: CompositeFenceToken?
    public var cursor: String?
    public var nextCursor: String?
    public var limit: Int
    public var nights: [NightCurve]

    public init(trigger: PhaseLockTrigger, coreFence: CoreFenceToken? = nil,
                compositeFence: CompositeFenceToken? = nil, cursor: String? = nil,
                nextCursor: String? = nil, limit: Int, nights: [NightCurve]) {
        self.trigger = trigger
        let isMixed = trigger == .lastCaffeine || trigger == .dinner
        self.anchorDependencyKind = isMixed ? "COMPOSITE_4TUPLE" : "CORE_ONLY"
        self.coreFence = coreFence
        self.compositeFence = compositeFence
        self.cursor = cursor
        self.nextCursor = nextCursor
        self.limit = min(max(1, limit), Self.maxLimit)
        self.nights = nights
    }
}

public struct VialBenchSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public struct LotCard: Codable, Equatable, Sendable, ExplicitNullEncoding {
        public var id: String
        public var compoundId: String
        public var presetId: String?
        public var label: String
        public var mode: PkPresetMode
        public var isActiveDraw: Bool
        public var vialMg: Double?
        public var diluentMl: Double?
        public var concentrationMgPerMl: Double?
        public var targetDoseAmount: Double?
        public var targetDoseUnit: DoseUnit?
        public var drawMl: Double?
        public var u100UnitsPerDose: Double?
        public var initialAmount: Double
        public var remainingAmount: Double
        public var unitLabel: String
        public var remainingDoses: Int?
        public var lowThreshold: Double
        public var isLow: Bool
        public var expiresAtEpochSec: Int64?
        public var expiresAtUtcMs: Int64?
        public var isExpired: Bool

        public init(id: String, compoundId: String, presetId: String?, label: String, mode: PkPresetMode,
                    isActiveDraw: Bool, vialMg: Double?, diluentMl: Double?, concentrationMgPerMl: Double?,
                    targetDoseAmount: Double?, targetDoseUnit: DoseUnit?, drawMl: Double?,
                    u100UnitsPerDose: Double?, initialAmount: Double, remainingAmount: Double,
                    unitLabel: String, remainingDoses: Int?, lowThreshold: Double, isLow: Bool,
                    expiresAtEpochSec: Int64?, expiresAtUtcMs: Int64?, isExpired: Bool) {
            self.id = id
            self.compoundId = compoundId
            self.presetId = presetId
            self.label = label
            self.mode = mode
            self.isActiveDraw = isActiveDraw
            self.vialMg = vialMg
            self.diluentMl = diluentMl
            self.concentrationMgPerMl = concentrationMgPerMl
            self.targetDoseAmount = targetDoseAmount
            self.targetDoseUnit = targetDoseUnit
            self.drawMl = drawMl
            self.u100UnitsPerDose = u100UnitsPerDose
            self.initialAmount = initialAmount
            self.remainingAmount = remainingAmount
            self.unitLabel = unitLabel
            self.remainingDoses = remainingDoses
            self.lowThreshold = lowThreshold
            self.isLow = isLow
            self.expiresAtEpochSec = expiresAtEpochSec
            self.expiresAtUtcMs = expiresAtUtcMs
            self.isExpired = isExpired
        }
    }

    public struct SiteRotationRing: Codable, Equatable, Sendable, ExplicitNullEncoding {
        public var compoundId: String
        public var route: Route
        public var recommendedSite: InjectionSite?
        public var lastUsedSite: InjectionSite?
        public var daysSinceBySite: [String: Int?]
        public var cooldownDays: Int
        public var isCooldownSatisfied: Bool?
        public var candidateOrder: [InjectionSite]
        public var reason: String

        public init(compoundId: String, route: Route, status: SiteRotationStatus) {
            self.compoundId = compoundId
            self.route = route
            self.recommendedSite = status.recommendedSite
            self.lastUsedSite = status.lastUsedSite
            self.daysSinceBySite = status.daysSinceBySite
            self.cooldownDays = status.cooldownDays
            self.isCooldownSatisfied = status.isCooldownSatisfied
            self.candidateOrder = status.candidateOrder
            self.reason = status.reason
        }
    }

    public var asOfUtcIso: String
    public var lots: [LotCard]
    public var siteRings: [SiteRotationRing]

    public init(asOfUtcIso: String, lots: [LotCard], siteRings: [SiteRotationRing]) {
        self.asOfUtcIso = asOfUtcIso
        self.lots = lots
        self.siteRings = siteRings
    }
}

// MARK: - Root schemaVersion = 4 Envelope

public struct GooseGoldenSnapshotV4: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public static let currentSchemaVersion = 4

    public var schemaVersion: Int
    public var fixtureId: String
    public var capturedAtUtcIso: String
    public var timeZoneId: String
    public var zoneTimeline: [ZoneSegmentSnapshot]
    public var biologicalDay: String
    public var today: TodaySnapshotV4
    public var substances: SubstancesSnapshotV4
    public var trends: TrendsSnapshotV4
    public var doseDetails: [DoseDetailSnapshotV4]
    public var pkOverlay: PkOverlaySnapshot
    public var calibration: CalibrationSnapshot
    public var adherenceSummary: AdherenceCalendarSnapshot
    public var programRollups: [ProgramRollupSnapshotV4]
    public var metricAvailability: [MetricAvailabilitySnapshot]
    public var baselineComparisons: [BaselineComparisonSnapshot]
    public var alignedNights: [AlignedNightsSnapshot]
    public var vialBench: VialBenchSnapshot?
    public var bodyWeightKg: Double?
    public var bodySex: String?

    public init(fixtureId: String, capturedAtUtcIso: String, timeZoneId: String,
                zoneTimeline: [ZoneSegmentSnapshot], biologicalDay: String,
                today: TodaySnapshotV4, substances: SubstancesSnapshotV4, trends: TrendsSnapshotV4,
                doseDetails: [DoseDetailSnapshotV4], pkOverlay: PkOverlaySnapshot,
                calibration: CalibrationSnapshot, adherenceSummary: AdherenceCalendarSnapshot,
                programRollups: [ProgramRollupSnapshotV4], metricAvailability: [MetricAvailabilitySnapshot],
                baselineComparisons: [BaselineComparisonSnapshot], alignedNights: [AlignedNightsSnapshot],
                vialBench: VialBenchSnapshot? = nil, bodyWeightKg: Double? = nil, bodySex: String? = nil) {
        self.schemaVersion = Self.currentSchemaVersion
        self.fixtureId = fixtureId
        self.capturedAtUtcIso = capturedAtUtcIso
        self.timeZoneId = timeZoneId
        self.zoneTimeline = zoneTimeline
        self.biologicalDay = biologicalDay
        self.today = today
        self.substances = substances
        self.trends = trends
        self.doseDetails = doseDetails
        self.pkOverlay = pkOverlay
        self.calibration = calibration
        self.adherenceSummary = adherenceSummary
        self.programRollups = programRollups
        self.metricAvailability = metricAvailability
        self.baselineComparisons = baselineComparisons
        self.alignedNights = alignedNights
        self.vialBench = vialBench
        self.bodyWeightKg = bodyWeightKg
        self.bodySex = bodySex
    }

    public func json() throws -> String {
        String(decoding: try GooseGoldenSnapshot.encoder().encode(self), as: UTF8.self)
    }

    /// Unified strict decoder: verifies `schemaVersion == 4`, rejects unknown keys and missing keys
    /// recursively via `Mirror` schema check, and validates `sampledChannelIds.count <= 12`.
    public static func decodeStrict(_ json: String) throws -> GooseGoldenSnapshotV4 {
        let data = Data(json.utf8)
        let decoded = try JSONDecoder().decode(GooseGoldenSnapshotV4.self, from: data)
        guard decoded.schemaVersion == currentSchemaVersion else {
            throw SnapshotTokenError.invalidSchemaVersion(found: decoded.schemaVersion, expected: currentSchemaVersion)
        }
        guard decoded.today.membership.sampledChannelIds.count <= ChannelMembershipV4.maxSampledChannels else {
            throw SnapshotTokenError.sampleBoundViolation(
                path: "today.membership.sampledChannelIds",
                found: decoded.today.membership.sampledChannelIds.count,
                rule: "<= 12")
        }
        guard decoded.today.membership.ringedIds.count <= ChannelMembershipV4.maxRingedChannels else {
            throw SnapshotTokenError.sampleBoundViolation(
                path: "today.membership.ringedIds",
                found: decoded.today.membership.ringedIds.count,
                rule: "<= 2")
        }
        let rawObject = try JSONSerialization.jsonObject(with: data)
        try StrictSnapshotSchemaCheck.verifyNoUnknownOrMissingKeys(value: decoded, json: rawObject, path: "")
        return decoded
    }
}

enum StrictSnapshotSchemaCheck {
    /// Recursively verifies that every JSON object matches the exact stored-property key set of the decoded
    /// Swift value — rejecting both unknown keys and omitted `nil` optional keys.
    static func verifyNoUnknownOrMissingKeys(value: Any, json: Any, path: String) throws {
        let mirror = Mirror(reflecting: value)
        switch mirror.displayStyle {
        case .optional:
            if let wrapped = mirror.children.first?.value {
                try verifyNoUnknownOrMissingKeys(value: wrapped, json: json, path: path)
            } else if !(json is NSNull) {
                throw SnapshotTokenError.missingWireKey(path: path, key: "<expected explicit null>")
            }
        case .collection:
            guard let array = json as? [Any] else { return }
            for (index, child) in mirror.children.enumerated() where index < array.count {
                try verifyNoUnknownOrMissingKeys(value: child.value, json: array[index], path: "\(path)[\(index)]")
            }
        case .struct, .class:
            guard let object = json as? [String: Any] else { return }
            var expectedKeys = Set<String>()
            for child in mirror.children {
                guard let label = child.label else { continue }
                expectedKeys.insert(label)
                let childPath = path.isEmpty ? label : "\(path).\(label)"
                guard let slot = object[label] else {
                    throw SnapshotTokenError.missingWireKey(path: path, key: label)
                }
                try verifyNoUnknownOrMissingKeys(value: child.value, json: slot, path: childPath)
            }
            for key in object.keys.sorted() where !expectedKeys.contains(key) {
                throw SnapshotTokenError.unknownWireKey(path: path, key: key)
            }
        default:
            return
        }
    }
}
