import Foundation
import GooseBiohack
import enum StrandAnalytics.MeanStretch

// The one versioned root snapshot both apps render from (`anchor-10x-expect` Gate 1). Every number in it was computed
// by the Swift Core; iOS and Android only draw it. Its JSON is the cross-platform contract: the fixtures under
// `noop-android/spec/golden-snapshots/` are built by `GoldenSnapshotFixtureTests` and decoded again, strictly, by
// `GoldenSnapshotParityTest` on Android.
//
// Three rules hold everywhere in this file:
//   1. Time is explicit. `capturedAtUtcIso` is a UTC instant, `timeZoneId` the IANA zone it was read in, and
//      `biologicalDay` the `04:00`-to-`03:59` local day it belongs to (`DoseDueSlots.logicalDay`). Nothing here reads a
//      host clock or an ambient zone.
//   2. A number that was not measured is `null`, never `0`. Every optional below encodes as an explicit JSON `null`
//      (`encode(_:forKey:)`, not `encodeIfPresent`), so a missing night is a visible hole on both platforms. The root's
//      `bodyWeightKg` and `bodySex` are the two named exceptions, for the reason given where they are declared: they
//      record which body was modelled rather than a measurement that is missing.
//   3. The encoding is deterministic: sorted keys, no escaped slashes, and sample arrays as `Float32Base64`, so the
//      same inputs give byte-identical JSON on every host.

/// How a metric's window turned out: measured on at least one day, or missing on all of them.
public enum GooseMetricAvailability: String, Codable, Sendable, Hashable, CaseIterable {
    case measured = "MEASURED"
    case missing = "MISSING"
}

/// One metric over one window, with the count of days that actually carried a value. `scoredDays == 0` is the honest
/// empty state: `mean` and `delta` are `null`, never `0`. `mean` is also `null` on fewer days than a mean over `days` needs
/// (`MeanStretch`).
public struct MetricAvailabilitySnapshot: Codable, Equatable, Sendable {
    public var key: String
    public var days: Int
    /// Days inside the window with a finite value. A baseline divides by this, never by `days`.
    public var scoredDays: Int
    public var availability: GooseMetricAvailability
    public var mean: Double?
    public var last7Mean: Double?
    public var prior7Mean: Double?
    public var delta: Double?

    public init(key: String, days: Int, scoredDays: Int, mean: Double?, last7Mean: Double?, prior7Mean: Double?,
                delta: Double?) {
        self.key = key
        self.days = days
        self.scoredDays = scoredDays
        availability = scoredDays > 0 ? .measured : .missing
        self.mean = scoredDays > 0 ? mean : nil
        self.last7Mean = last7Mean
        self.prior7Mean = prior7Mean
        self.delta = delta
    }

    private enum CodingKeys: String, CodingKey {
        case key, days, scoredDays, availability, mean, last7Mean, prior7Mean, delta
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(key, forKey: .key)
        try c.encode(days, forKey: .days)
        try c.encode(scoredDays, forKey: .scoredDays)
        try c.encode(availability, forKey: .availability)
        try c.encode(mean, forKey: .mean)
        try c.encode(last7Mean, forKey: .last7Mean)
        try c.encode(prior7Mean, forKey: .prior7Mean)
        try c.encode(delta, forKey: .delta)
    }

    /// Every lane of a `TrendsSnapshot` window, SpO₂ included, in canvas order.
    public static func lanes(of trends: TrendsSnapshot, days: Int) -> [MetricAvailabilitySnapshot] {
        let summaries = trends.laneSummaries
        return trends.lanes(days: days).map { lane in
            let finite = lane.values.values.filter(\.isFinite)
            let summary = summaries.first { $0.lane == lane.lane }
            return MetricAvailabilitySnapshot(
                key: lane.lane.rawValue, days: lane.days, scoredDays: finite.count,
                mean: finite.count < MeanStretch(days: lane.days).daysNeeded ? nil : Double(finite.reduce(0, +)) / Double(finite.count),
                last7Mean: summary?.last7Mean, prior7Mean: summary?.prior7Mean, delta: summary?.delta)
        }
    }
}

/// Where the personal baseline stands. Until it is calibrated every baseline-dependent number is `null`: no guessed
/// median, no population stand-in. `requiredNights` is `Baselines.minNightsSeed` through `GooseCalibrationStage`, the
/// count that actually gates Recovery; `trustedNights` is the fully-trusted count the same engine uses.
public struct CalibrationSnapshot: Codable, Equatable, Sendable {
    public var currentNights: Int
    public var requiredNights: Int
    public var trustedNights: Int
    public var isCalibrated: Bool
    public var stage: GooseCalibrationStage
    /// One factual line, for example `Night 2 of 4 · Calibrating HRV & RHR`.
    public var progressDescriptor: String

    public init(_ status: GooseCalibrationStatus) {
        currentNights = status.validNights
        requiredNights = GooseCalibrationStage.seedNights
        trustedNights = GooseCalibrationStage.trustNights
        isCalibrated = status.canShowRecoveryPct
        stage = status.stage
        progressDescriptor = status.progressDescriptor
    }

    public init(validNights: Int, nightsSinceUpdate: Int = 0) {
        self.init(GooseCalibrationStatus(validNights: validNights, nightsSinceUpdate: nightsSinceUpdate))
    }

    /// A baseline-dependent number for display: the scored value once calibrated, `nil` before that.
    public func gated(_ value: Double?) -> Double? {
        guard isCalibrated, let value, value.isFinite else { return nil }
        return value
    }
}

/// One day of the adherence calendar (`AdherenceCalendarEvaluator`), as JSON.
public struct AdherenceDaySnapshot: Codable, Equatable, Sendable {
    public var dayIso: String
    public var stateCode: String
    public var dueCount: Int
    public var takenCount: Int
    public var unscheduledCount: Int
    public var meanTimingDeltaMinutes: Double?
    public var sitesUsed: [InjectionSite]
    public var titrationStepUpLabel: String?

    public init(_ day: AdherenceCalendarDay) {
        dayIso = day.dayIso
        stateCode = day.state.code
        dueCount = day.dueCount
        takenCount = day.takenCount
        unscheduledCount = day.unscheduledCount
        meanTimingDeltaMinutes = day.meanTimingDeltaMinutes
        sitesUsed = day.sitesUsed
        titrationStepUpLabel = day.titrationStepUpLabel
    }

    private enum CodingKeys: String, CodingKey {
        case dayIso, stateCode, dueCount, takenCount, unscheduledCount, meanTimingDeltaMinutes, sitesUsed,
             titrationStepUpLabel
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(dayIso, forKey: .dayIso)
        try c.encode(stateCode, forKey: .stateCode)
        try c.encode(dueCount, forKey: .dueCount)
        try c.encode(takenCount, forKey: .takenCount)
        try c.encode(unscheduledCount, forKey: .unscheduledCount)
        try c.encode(meanTimingDeltaMinutes, forKey: .meanTimingDeltaMinutes)
        try c.encode(sitesUsed, forKey: .sitesUsed)
        try c.encode(titrationStepUpLabel, forKey: .titrationStepUpLabel)
    }
}

/// The adherence calendar over one span. An adherence percentage with nothing due is `null`, not `0 %` and not `100 %`.
public struct AdherenceCalendarSnapshot: Codable, Equatable, Sendable {
    public var fromDayIso: String
    public var toDayIso: String
    public var adherence7dPct: Double?
    public var adherence28dPct: Double?
    public var programAdherencePct: Double?
    public var totalDueItems: Int
    public var totalTakenItems: Int
    public var completeDays: Int
    public var partialDays: Int
    public var missedDays: Int
    public var cycleOffDays: Int
    public var washoutDays: Int
    public var meanAbsTimingDeltaMinutes: Double?
    public var days: [AdherenceDaySnapshot]

    public init(_ summary: AdherenceCalendarSummary, fromDayIso: String, toDayIso: String) {
        self.fromDayIso = fromDayIso
        self.toDayIso = toDayIso
        adherence7dPct = summary.adherence7dPct
        adherence28dPct = summary.adherence28dPct
        programAdherencePct = summary.programAdherencePct
        totalDueItems = summary.totalDueItems
        totalTakenItems = summary.totalTakenItems
        completeDays = summary.completeDays
        partialDays = summary.partialDays
        missedDays = summary.missedDays
        cycleOffDays = summary.cycleOffDays
        washoutDays = summary.washoutDays
        meanAbsTimingDeltaMinutes = summary.meanAbsTimingDeltaMinutes
        days = summary.days.map(AdherenceDaySnapshot.init)
    }

    /// The empty calendar: nothing scheduled over the span, so nothing is due and no percentage exists.
    public static func empty(fromDayIso: String, toDayIso: String) -> AdherenceCalendarSnapshot {
        AdherenceCalendarSnapshot(
            AdherenceCalendarSummary(days: [], adherence7dPct: nil, adherence28dPct: nil, programAdherencePct: nil,
                                     totalDueItems: 0, totalTakenItems: 0, completeDays: 0, partialDays: 0,
                                     missedDays: 0, cycleOffDays: 0, washoutDays: 0, meanAbsTimingDeltaMinutes: nil),
            fromDayIso: fromDayIso, toDayIso: toDayIso)
    }

    private enum CodingKeys: String, CodingKey {
        case fromDayIso, toDayIso, adherence7dPct, adherence28dPct, programAdherencePct, totalDueItems,
             totalTakenItems, completeDays, partialDays, missedDays, cycleOffDays, washoutDays,
             meanAbsTimingDeltaMinutes, days
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(fromDayIso, forKey: .fromDayIso)
        try c.encode(toDayIso, forKey: .toDayIso)
        try c.encode(adherence7dPct, forKey: .adherence7dPct)
        try c.encode(adherence28dPct, forKey: .adherence28dPct)
        try c.encode(programAdherencePct, forKey: .programAdherencePct)
        try c.encode(totalDueItems, forKey: .totalDueItems)
        try c.encode(totalTakenItems, forKey: .totalTakenItems)
        try c.encode(completeDays, forKey: .completeDays)
        try c.encode(partialDays, forKey: .partialDays)
        try c.encode(missedDays, forKey: .missedDays)
        try c.encode(cycleOffDays, forKey: .cycleOffDays)
        try c.encode(washoutDays, forKey: .washoutDays)
        try c.encode(meanAbsTimingDeltaMinutes, forKey: .meanAbsTimingDeltaMinutes)
        try c.encode(days, forKey: .days)
    }
}

/// A before/after comparison of one metric. A side with fewer readings than it needs (`MeanStretch`) has its count and no
/// number. Then `deltaMean` is `null` and `isAbstained` is true:
/// the program has no measured answer yet, and the snapshot says so instead of printing a zero.
public struct MetricDeltaSnapshot: Codable, Equatable, Sendable {
    public var baselineMean: Double?
    public var baselineMedian: Double?
    public var baselineIqr: Double?
    public var onProgramMean: Double?
    public var onProgramMedian: Double?
    public var onProgramIqr: Double?
    public var deltaMean: Double?
    public var baselineSampleCount: Int
    public var onProgramSampleCount: Int
    public var isAbstained: Bool

    public init(_ m: MetricDeltaSummary) {
        baselineMean = m.baselineMean
        baselineMedian = m.baselineMedian
        baselineIqr = m.baselineIqr
        onProgramMean = m.onProgramMean
        onProgramMedian = m.onProgramMedian
        onProgramIqr = m.onProgramIqr
        deltaMean = m.deltaMean
        baselineSampleCount = m.baselineSampleCount
        onProgramSampleCount = m.onProgramSampleCount
        isAbstained = m.isAbstained
    }

    private enum CodingKeys: String, CodingKey {
        case baselineMean, baselineMedian, baselineIqr, onProgramMean, onProgramMedian, onProgramIqr, deltaMean,
             baselineSampleCount, onProgramSampleCount, isAbstained
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(baselineMean, forKey: .baselineMean)
        try c.encode(baselineMedian, forKey: .baselineMedian)
        try c.encode(baselineIqr, forKey: .baselineIqr)
        try c.encode(onProgramMean, forKey: .onProgramMean)
        try c.encode(onProgramMedian, forKey: .onProgramMedian)
        try c.encode(onProgramIqr, forKey: .onProgramIqr)
        try c.encode(deltaMean, forKey: .deltaMean)
        try c.encode(baselineSampleCount, forKey: .baselineSampleCount)
        try c.encode(onProgramSampleCount, forKey: .onProgramSampleCount)
        try c.encode(isAbstained, forKey: .isAbstained)
    }
}

/// One program's measured response (`ProgramResponseRollup`), including the honest body-weight delta and the biomarker
/// intervals the program spans. `bodyWeightDeltaKg` is `null` while either side has fewer than two logged weights.
public struct ProgramRollupSnapshot: Codable, Equatable, Sendable {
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
    public var bodyWeightDelta: MetricDeltaSnapshot
    /// The mean change in logged body weight over the program, kg; `null` when either side has fewer than two weights.
    public var bodyWeightDeltaKg: Double?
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
        bodyWeightDelta = MetricDeltaSnapshot(summary.bodyWeightKgDelta)
        bodyWeightDeltaKg = summary.bodyWeightKgDelta.deltaMean
        self.biomarkerDeltas = biomarkerDeltas
        trialStatusBadge = summary.trialStatusBadge
    }

    private enum CodingKeys: String, CodingKey {
        case programId, title, startDayIso, endDayIso, preProgramBaselineDays, onProgramMetricDays, progressBanner,
             dosesTaken, dosesPlanned, adherencePct, rhrDelta, hrvDelta, recoveryDelta, deepDelta, remDelta,
             bodyWeightDelta, bodyWeightDeltaKg, biomarkerDeltas, trialStatusBadge
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(programId, forKey: .programId)
        try c.encode(title, forKey: .title)
        try c.encode(startDayIso, forKey: .startDayIso)
        try c.encode(endDayIso, forKey: .endDayIso)
        try c.encode(preProgramBaselineDays, forKey: .preProgramBaselineDays)
        try c.encode(onProgramMetricDays, forKey: .onProgramMetricDays)
        try c.encode(progressBanner, forKey: .progressBanner)
        try c.encode(dosesTaken, forKey: .dosesTaken)
        try c.encode(dosesPlanned, forKey: .dosesPlanned)
        try c.encode(adherencePct, forKey: .adherencePct)
        try c.encode(rhrDelta, forKey: .rhrDelta)
        try c.encode(hrvDelta, forKey: .hrvDelta)
        try c.encode(recoveryDelta, forKey: .recoveryDelta)
        try c.encode(deepDelta, forKey: .deepDelta)
        try c.encode(remDelta, forKey: .remDelta)
        try c.encode(bodyWeightDelta, forKey: .bodyWeightDelta)
        try c.encode(bodyWeightDeltaKg, forKey: .bodyWeightDeltaKg)
        try c.encode(biomarkerDeltas, forKey: .biomarkerDeltas)
        try c.encode(trialStatusBadge, forKey: .trialStatusBadge)
    }
}

/// One stretch of the snapshot's span in one IANA zone. `startsAtUtcIso` is `null` on the first one: it was already in
/// force when the span began.
public struct ZoneSegmentSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var startsAtUtcIso: String?
    public var timeZoneId: String

    public init(startsAtUtcIso: String?, timeZoneId: String) {
        self.startsAtUtcIso = startsAtUtcIso
        self.timeZoneId = timeZoneId
    }
}

/// Where the wearer is over the span a snapshot covers, travel included. The engines run on the `GooseZoneRecord` this
/// resolves to and the payload carries the same segments, so the two cannot name different zones: a fixture that moved
/// the wearer to Chicago while its JSON said New York is exactly what this type rules out (Gate 1 P1-4).
public struct GooseZoneTimeline: Sendable, Equatable {
    public struct Segment: Sendable, Equatable {
        /// `nil` for the first segment only.
        public var startEpochSec: Int64?
        public var timeZoneId: String

        public init(startEpochSec: Int64?, timeZoneId: String) {
            self.startEpochSec = startEpochSec
            self.timeZoneId = timeZoneId
        }
    }

    public let segments: [Segment]

    public init(_ segments: [Segment]) throws {
        guard let first = segments.first, first.startEpochSec == nil else {
            throw PkInvalidArgument("a zone timeline opens with a segment that has no start")
        }
        let starts = segments.dropFirst().map(\.startEpochSec)
        guard !starts.contains(nil), zip(starts, starts.dropFirst()).allSatisfy({ $0! < $1! }) else {
            throw PkInvalidArgument("zone segments must start in order")
        }
        for segment in segments where TimeZone(identifier: segment.timeZoneId) == nil {
            throw PkInvalidArgument("'\(segment.timeZoneId)' is not an IANA time zone")
        }
        self.segments = segments
    }

    /// One zone for the whole span, which is almost every snapshot.
    public static func fixed(_ timeZoneId: String) throws -> GooseZoneTimeline {
        try GooseZoneTimeline([Segment(startEpochSec: nil, timeZoneId: timeZoneId)])
    }

    /// The IANA zone in force at `epochSec`.
    public func timeZoneId(at epochSec: Int64) -> String {
        (segments.last { ($0.startEpochSec ?? .min) <= epochSec } ?? segments[0]).timeZoneId
    }

    public func offsetSec(at epochSec: Int64) -> Int {
        TimeZone(identifier: timeZoneId(at: epochSec))!.secondsFromGMT(for: Date(timeIntervalSince1970: Double(epochSec)))
    }

    /// The explicit offset table the engines take for `[from, to]`: each zone's own DST rules plus every move.
    public func record(from: Int64, to: Int64) -> GooseZoneRecord {
        var transitions: [GooseZoneRecord.Transition] = []
        var offset = offsetSec(at: from)
        func note(_ epochSec: Int64) {
            let next = offsetSec(at: epochSec)
            if next != offset {
                transitions.append(.init(epochSec: epochSec, offsetSec: next))
                offset = next
            }
        }
        for (index, segment) in segments.enumerated() {
            let zone = TimeZone(identifier: segment.timeZoneId)!
            let end = min(to, index + 1 < segments.count ? segments[index + 1].startEpochSec! : to)
            var cursor = max(from, segment.startEpochSec ?? from)
            if cursor > end { continue }
            note(cursor)
            while let next = zone.nextDaylightSavingTimeTransition(after: Date(timeIntervalSince1970: Double(cursor))) {
                cursor = Int64(next.timeIntervalSince1970.rounded())
                if cursor >= end { break }
                note(cursor)
            }
        }
        return GooseZoneRecord(offsetSec: offsetSec(at: from), transitions: transitions.isEmpty ? nil : transitions)
    }

    var snapshot: [ZoneSegmentSnapshot] {
        segments.map { ZoneSegmentSnapshot(startsAtUtcIso: $0.startEpochSec.map { GooseGoldenSnapshot.utcIso(epochSec: $0) },
                                           timeZoneId: $0.timeZoneId) }
    }
}

/// The versioned root both platforms render. Build it with `GooseGoldenSnapshot.build`, never by hand.
public struct GooseGoldenSnapshot: Codable, Equatable, Sendable {
    /// Bumped whenever a field is added, removed or changes meaning. Android refuses a payload it does not know.
    /// `2`: the Today dial became the `04:00` biological day (`streamWindowEndEpochSec`), and `alignedNights` and
    /// `baselineComparisons` joined the root so no screen has to compute a baseline itself.
    /// `3`: `zoneTimeline` names every zone the span crosses, and `today.doseMarks` carries the doses the dial marks.
    public static let currentSchemaVersion = 3

    public var schemaVersion: Int
    public var fixtureId: String
    /// The instant the snapshot was taken, UTC, with milliseconds: `2026-03-08T16:00:00.000Z`.
    public var capturedAtUtcIso: String
    /// The IANA zone the wearer was in at `capturedAtUtcIso`, e.g. `Australia/Perth`.
    public var timeZoneId: String
    /// Every zone in force over the span, in order. Read a local time anywhere in this payload through the segment that
    /// covers its instant: a wearer who changes zone mid-week has planned doses on the far side of the move.
    public var zoneTimeline: [ZoneSegmentSnapshot]
    /// The `04:00`-to-`03:59` local day `capturedAtUtcIso` belongs to (`DoseDueSlots.logicalDay`).
    public var biologicalDay: String
    public var today: TodaySnapshot
    public var substances: SubstancesSnapshot
    public var trends: TrendsSnapshot
    public var doseDetails: [DoseDetailSnapshot]
    public var pkOverlay: PkOverlaySnapshot
    public var calibration: CalibrationSnapshot
    public var adherenceSummary: AdherenceCalendarSnapshot
    public var programRollups: [ProgramRollupSnapshot]
    /// Every Trends lane over both windows, with the count of days that carried a value.
    public var metricAvailability: [MetricAvailabilitySnapshot]
    /// Each lane against the wearer's own 90-day baseline. Every number is `null` until the baseline is calibrated.
    public var baselineComparisons: [BaselineComparisonSnapshot]
    /// Event-aligned physiology for every compound in the wearer's history, abstaining below the Core threshold.
    public var alignedNights: [AlignedNightsSnapshot]
    /// The body the ethanol rows above were modelled on, recorded beside the numbers rather than computed from them:
    /// `SubstancesInputs.bodyContext` and `TodayInputs.bodyContext` are outside their `CodingKeys`, so a body cannot
    /// travel on the inputs' JSON and a reader could not otherwise tell which wearer a BAC belongs to. No snapshot
    /// builder reads these two: `build` never sets them, and a fixture that was modelled on a named body writes them
    /// itself (today, only `06_alcohol_with_body` does).
    ///
    /// **The one exception to rule 2 above**, and deliberately so: these two are the only optionals in the tree that
    /// are *omitted* when nil instead of encoding as an explicit `null`. This type has no hand-written `encode(to:)`
    /// and does not conform to `ExplicitNullEncoding`, so it uses the compiler-synthesized encoder, which calls
    /// `encodeIfPresent` for every `Optional` stored property (the behaviour `ExplicitNullEncoding.swift` documents and
    /// exists to override elsewhere). Fixtures 00 to 05 are therefore byte-identical to what they were before these
    /// fields existed, and the schema version does not move on either platform. Rule 2 is about a *measurement* that
    /// was not taken — a hole a reader must see. These carry no measurement: a snapshot without them was not modelled
    /// on a named body at all, which is the standard 75 kg "unspecified" body and is the same statement as their
    /// absence. `GoldenSnapshotNullContractTests` names them as the root's two exceptions for exactly this reason.
    public var bodyWeightKg: Double?
    /// The sex of the body above, verbatim as `PkEthanolModel.widmarkFactor` reads it ("male", "female", …).
    public var bodySex: String?

    public init(fixtureId: String, capturedAtUtcIso: String, timeZoneId: String, zoneTimeline: [ZoneSegmentSnapshot],
                biologicalDay: String,
                today: TodaySnapshot, substances: SubstancesSnapshot, trends: TrendsSnapshot,
                doseDetails: [DoseDetailSnapshot], pkOverlay: PkOverlaySnapshot, calibration: CalibrationSnapshot,
                adherenceSummary: AdherenceCalendarSnapshot, programRollups: [ProgramRollupSnapshot],
                metricAvailability: [MetricAvailabilitySnapshot],
                baselineComparisons: [BaselineComparisonSnapshot], alignedNights: [AlignedNightsSnapshot],
                bodyWeightKg: Double? = nil, bodySex: String? = nil) {
        schemaVersion = Self.currentSchemaVersion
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
        self.bodyWeightKg = bodyWeightKg
        self.bodySex = bodySex
    }

    /// Everything one fixture or one live read is built from. `nowEpochSec` and `zone` are the only clock and zone:
    /// no step below reads a host's.
    public struct Inputs: Sendable {
        public var fixtureId: String
        public var nowEpochSec: Int64
        public var capturedMillisecond: Int
        public var zones: GooseZoneTimeline
        public var today: TodayInputs
        public var substances: SubstancesInputs
        public var trends: TrendsInputs
        public var doseDetails: [DoseDetailInputs]
        public var calibration: GooseCalibrationStatus
        public var adherence: AdherenceCalendarSummary?
        public var adherenceFromDayIso: String
        public var adherenceToDayIso: String
        public var programRollups: [ProgramRollupSnapshot]

        public init(fixtureId: String, nowEpochSec: Int64, capturedMillisecond: Int = 0, zones: GooseZoneTimeline,
                    today: TodayInputs, substances: SubstancesInputs, trends: TrendsInputs,
                    doseDetails: [DoseDetailInputs] = [], calibration: GooseCalibrationStatus,
                    adherence: AdherenceCalendarSummary? = nil, adherenceFromDayIso: String,
                    adherenceToDayIso: String, programRollups: [ProgramRollupSnapshot] = []) {
            self.fixtureId = fixtureId
            self.nowEpochSec = nowEpochSec
            self.capturedMillisecond = capturedMillisecond
            self.zones = zones
            self.today = today
            self.substances = substances
            self.trends = trends
            self.doseDetails = doseDetails
            self.calibration = calibration
            self.adherence = adherence
            self.adherenceFromDayIso = adherenceFromDayIso
            self.adherenceToDayIso = adherenceToDayIso
            self.programRollups = programRollups
        }
    }

    /// Runs the real engines over `input`: the same `TodaySnapshot.build`, `SubstancesSnapshot.build`,
    /// `TrendsSnapshot.build`, `DoseDetailSnapshot.build` and `PkOverlaySnapshot.build` the apps call.
    public static func build(_ input: Inputs) throws -> GooseGoldenSnapshot {
        let zone = input.today.zone.pkZone
        try validate(input, zone: zone)
        let today = try TodaySnapshot.build(input.today)
        let substances = try SubstancesSnapshot.build(input.substances)
        let trends = try TrendsSnapshot.build(input.trends)
        let doseDetails = try input.doseDetails.map { try DoseDetailSnapshot.build($0) }
        let overlay = try PkOverlaySnapshot.build(input.substances,
                                                  startEpochSec: input.substances.riverStartEpochSec,
                                                  endEpochSec: input.substances.riverEndEpochSec,
                                                  compoundIds: PkOverlaySnapshot.compoundIds(input.substances))
        let availability = TrendsSnapshot.windows.flatMap { days in
            MetricAvailabilitySnapshot.lanes(of: trends, days: days)
        }
        let calibration = CalibrationSnapshot(input.calibration)
        let baselines = BaselineComparisonSnapshot.lanes(of: trends, days: 90, calibration: calibration)
        // Every compound the wearer has logged is alignable, with no whitelist; the engine abstains where `n` is small.
        let alignable = input.trends.doses
            .map { DoseDueSlots.canonicalCompoundId($0.compoundId) }
            .reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
            .sorted()
        let aligned = alignable.map {
            AlignedNightsSnapshot.build(compoundId: $0, doses: input.trends.doses, days: input.trends.days, zone: zone,
                                        leavingOut: input.trends.leavingOut)
        }
        let adherence = input.adherence.map {
            AdherenceCalendarSnapshot($0, fromDayIso: input.adherenceFromDayIso, toDayIso: input.adherenceToDayIso)
        } ?? .empty(fromDayIso: input.adherenceFromDayIso, toDayIso: input.adherenceToDayIso)
        return GooseGoldenSnapshot(
            fixtureId: input.fixtureId,
            capturedAtUtcIso: utcIso(epochSec: input.nowEpochSec, millisecond: input.capturedMillisecond),
            timeZoneId: input.zones.timeZoneId(at: input.nowEpochSec),
            zoneTimeline: input.zones.snapshot,
            biologicalDay: DoseDueSlots.logicalDay(nowSec: input.nowEpochSec, zone: zone).description,
            today: today, substances: substances, trends: trends, doseDetails: doseDetails, pkOverlay: overlay,
            calibration: calibration, adherenceSummary: adherence,
            programRollups: input.programRollups, metricAvailability: availability,
            baselineComparisons: baselines, alignedNights: aligned)
    }

    /// What a snapshot may never claim, checked before any engine runs: a zone label the offsets disagree with, and a
    /// dose that had not been taken when the snapshot was.
    private static func validate(_ input: Inputs, zone: PkZone) throws {
        let future = (input.today.doses + input.substances.doses + input.trends.doses)
            .first { $0.takenAtEpochSec > input.nowEpochSec }
        if let future {
            throw PkInvalidArgument("dose '\(future.id)' is stamped after the capture, so it has not been taken")
        }
        guard input.today.zone == input.substances.zone, input.today.zone == input.trends.zone else {
            throw PkInvalidArgument("every section of one snapshot is computed in one zone")
        }
        // Hourly over the span the payload describes, which is finer than any zone rule can change twice.
        let end = max(input.substances.riverEndEpochSec, input.nowEpochSec + Int64(input.substances.forecastDays + 1) * 86_400)
        for epoch in stride(from: min(input.substances.riverStartEpochSec, input.nowEpochSec), through: end, by: 3_600)
        where zone.offsetSec(atEpoch: epoch) != input.zones.offsetSec(at: epoch) {
            throw PkInvalidArgument("the zone timeline says \(input.zones.timeZoneId(at: epoch)) at \(utcIso(epochSec: epoch)), "
                + "but the engines ran on an offset of \(zone.offsetSec(atEpoch: epoch)) s")
        }
    }

    // MARK: - Wire format

    /// Sorted keys, two-space indent, unescaped slashes: the same bytes on every host.
    public static func encoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        // Every instant in the payload is an explicit epoch second or an ISO string built by `utcIso`; this only pins
        // what a `Date` would become if one ever reached the payload.
        encoder.dateEncodingStrategy = .custom { date, encoder in
            var c = encoder.singleValueContainer()
            try c.encode(utcIso(epochSec: Int64(date.timeIntervalSince1970.rounded(.down)),
                                millisecond: Int((date.timeIntervalSince1970.truncatingRemainder(dividingBy: 1) * 1_000).rounded())))
        }
        // A non-finite number can never reach JSON: a missing value is `null`, and sample arrays carry their NaNs
        // bit-exactly inside `Float32Base64`.
        encoder.nonConformingFloatEncodingStrategy = .throw
        return encoder
    }

    public static func decoder() -> JSONDecoder { JSONDecoder() }

    public func json() throws -> String {
        String(decoding: try Self.encoder().encode(self), as: UTF8.self)
    }

    public static func decode(_ json: String) throws -> GooseGoldenSnapshot {
        try decoder().decode(GooseGoldenSnapshot.self, from: Data(json.utf8))
    }

    // MARK: - UTC instants

    /// `yyyy-MM-dd'T'HH:mm:ss.SSS'Z'` for an epoch second, computed from the civil calendar rather than a
    /// `DateFormatter` (whose zone and locale would be the host's).
    static func utcIso(epochSec: Int64, millisecond: Int = 0) -> String {
        let date = PkLocalDate(epochSec: epochSec, zone: .utc)
        // `floorMod`, written out: a negative epoch still lands inside its own day rather than before it.
        let secondOfDay = epochSec - (epochSec >= 0 ? epochSec / 86_400 : (epochSec - 86_399) / 86_400) * 86_400
        let millis = min(max(millisecond, 0), 999)
        func pad(_ value: Int64, _ width: Int) -> String {
            let text = String(value)
            return text.count >= width ? text : String(repeating: "0", count: width - text.count) + text
        }
        return "\(date.description)T\(pad(secondOfDay / 3_600, 2)):\(pad(secondOfDay % 3_600 / 60, 2)):"
            + "\(pad(secondOfDay % 60, 2)).\(pad(Int64(millis), 3))Z"
    }
}
