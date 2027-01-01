import Foundation
import GooseBiohack

/// Everything belongs to the accepted Today read. A cursor is an instant, never a new day or bedtime.
public struct TimelineQuery: Sendable {
    public let day: TodaySnapshot
    public let inputs: TodayInputs
    public let selectedEpochSec: Int64?

    public init(day: TodaySnapshot, inputs: TodayInputs, selectedEpochSec: Int64? = nil) {
        self.day = day
        self.inputs = inputs
        self.selectedEpochSec = selectedEpochSec
    }
}

public struct TimelineRead: Sendable {
    public let day: TodaySnapshot
    public let selectedEpochSec: Int64?
    public let caffeine: CaffeineFacts
}

public struct CaffeineFacts: Sendable, Equatable {
    public let bedtimeEpochSec: Int64
    public let latestEpochSec: Int64?
    public let doseMg: Double?
    public let thresholdMg: Double
    public let halfLifeHours: Double?
    public let atBedMg: Double?
    public let passed: Bool
}

extension GooseAppState {
    public static func timeline(_ request: TimelineQuery) async throws -> TimelineRead {
        let facts = try await latestCaffeine(request)
        return TimelineRead(day: request.day, selectedEpochSec: request.selectedEpochSec, caffeine: facts)
    }

    /// Model one oral dose of the last logged size. The actual at-bed total still comes from Today,
    /// including the other doses and meals. The solver uses the falling crossing, after absorption.
    public static func latestCaffeine(_ request: TimelineQuery) async throws -> CaffeineFacts {
        try Task.checkCancellation()
        let input = request.inputs
        let day = request.day
        let window = try TodaySnapshot.window(input, zone: input.zone.pkZone)
        guard window.day.description == day.dayIso else { throw PkInvalidArgument("Mismatched timeline day") }
        let overrides = try input.compoundOverrides.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        let spec = GoosePkSampling.resolveSpec(PkCompoundCatalog.caffeine.id, customCompounds: input.customCompounds,
                                               compoundOverrides: overrides) ?? PkCompoundCatalog.caffeine
        let threshold = spec.bedtimeCautionCanonicalMg ?? Pharmacokinetics.caffeineCautionBedtimeMg
        let doses = try input.doses.map { try $0.pkInput() }.filter {
            $0.takenAtEpochSec <= min(day.nowEpochSec, window.end - 1) &&
            PkCompoundCatalog.findByIdOrAlias($0.compoundId)?.id == spec.id
        }
        let last = doses.filter { $0.recordedRoute == .oral }.max { $0.takenAtEpochSec < $1.takenAtEpochSec }
        let dose = last.flatMap { $0.doseUnknown ? nil : $0.measured(for: spec) }
        let doseMg = dose.flatMap { $0.quantity.toCanonical() > 0 ? $0.quantity.toCanonical() : nil }
        let bed = day.bedtimeEpochSec
        var latest: Int64?
        if let dose, doseMg != nil {
            let start = dose.takenAtEpochSec
            if case .systemicMass(let curve) = try PkEngine.evaluateCurve(
                compound: spec, doses: [dose], startEpochSec: start, endEpochSec: start + 60,
                stepSec: 60, mealEpochsSec: input.mealEpochsSec, clearBelowThresholdCanonical: .value(threshold)
            ), let clear = curve.clearBelowThresholdEpochSec, clear > start {
                let candidate = bed - (clear - start)
                if candidate >= window.start { latest = candidate }
            }
        }
        let uncertain = doses.contains {
            $0.takenAtEpochSec <= bed && $0.takenAtEpochSec >= bed - GoosePkSampling.caffeineLookbackSec &&
            ($0.doseUnknown || $0.isRouteUnrecorded || $0.measured(for: spec) == nil)
        }
        return CaffeineFacts(bedtimeEpochSec: bed, latestEpochSec: latest, doseMg: doseMg, thresholdMg: threshold,
                             halfLifeHours: dose?.overrideHalfLifeHours ?? spec.halfLifeHours,
                             atBedMg: uncertain ? nil : day.caffeine.atBedtimeMg,
                             passed: latest.map { $0 < day.nowEpochSec } ?? false)
    }
}

public struct RRHourQuery: Sendable {
    public let dayISO: String
    public let startEpochSec: Int64
    public let primary: MicroNightTrace
    public let prior: MicroNightTrace?

    public init(dayISO: String, startEpochSec: Int64, primary: MicroNightTrace, prior: MicroNightTrace?) {
        self.dayISO = dayISO
        self.startEpochSec = startEpochSec
        self.primary = primary
        self.prior = prior
    }
}

public struct RRHourRead: Sendable {
    public let dayISO: String
    public let primary: MicroNightTrace
    public let prior: MicroNightTrace?
}

extension GooseAppState {
    /// Traces are read by the session's admitted store. A prior night has already been aligned to
    /// the primary onset by that reader. A late result from another hour cannot replace the selection.
    public static func rrHour(_ request: RRHourQuery) async throws -> RRHourRead {
        try Task.checkCancellation()
        let primary = request.primary
        guard primary.windowStartSec == request.startEpochSec,
              primary.windowDurationSec == GooseSpacetimeMicroEngine.defaultWindowSec else {
            throw PkInvalidArgument("Mismatched R-R window")
        }
        let prior = request.prior.flatMap {
            $0.windowStartSec == primary.windowStartSec && $0.windowDurationSec == primary.windowDurationSec &&
            !$0.beats.isEmpty && !primary.beats.isEmpty ? $0 : nil
        }
        return RRHourRead(dayISO: request.dayISO, primary: primary, prior: prior)
    }
}

public struct RRCompareQuery: Sendable {
    public let hour: RRHourRead
    public let comparing: Bool

    public init(hour: RRHourRead, comparing: Bool) {
        self.hour = hour
        self.comparing = comparing
    }
}

public struct RRTransportRead: Sendable {
    public let canPlay: Bool
    public let priorAvailable: Bool
    public let comparing: Bool
}

extension GooseAppState {
    public static func rrTransport(_ request: RRCompareQuery) async throws -> RRTransportRead {
        try Task.checkCancellation()
        let available = request.hour.prior != nil
        return RRTransportRead(canPlay: !request.hour.primary.beats.isEmpty, priorAvailable: available,
                               comparing: available && request.comparing)
    }
}
