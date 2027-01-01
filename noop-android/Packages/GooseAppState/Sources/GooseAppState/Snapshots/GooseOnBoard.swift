import Foundation
import GooseBiohack

/// What is on board at one moment: how many compounds, and which. Every page on both phones prints this count and lists these
/// compounds, and none works either out (SHARED-044).
///
/// A compound is on board while its level is at least 1% of the highest level its last dose has made by itself, whatever else is in
/// the body. Its curve never reaches 0, so a list by "above 0" would name everything ever taken.
///
/// What a plot leaves out is another question, and `GooseLevelChoice.notDrawn` answers it. It is no part of this count.
public struct GooseOnBoard: Codable, Sendable, Hashable {
    /// Now, or bedtime for a day that is over.
    public let momentEpochSec: Int64
    /// The highest share of its last dose first.
    public let compoundIds: [String]
    /// Under 1%, and still an amount that a page would write as a number. `GooseFormatter.almostGone` names them in one line.
    public let almostGoneIds: [String]
    /// Logged on the day of the moment, and nobody can give a level: the compound has no model, or no dose of it has an amount that
    /// can be measured. A page says so, and never writes 0.
    public let withoutLevelIds: [String]

    /// By compound, the doses that reach into this moment and are in none of its levels (`PkCompoundSpec.usable`). Only for the
    /// compounds that do have a level, in `compoundIds` or `almostGoneIds`: one whose doses can none of them be used is named
    /// once, in `withoutLevelIds`, and is not here.
    public let dosesLeftOut: [String: DosesLeftOut]

    public var count: Int { compoundIds.count }

    public static let none = GooseOnBoard(momentEpochSec: 0, compoundIds: [], almostGoneIds: [], withoutLevelIds: [],
                                          dosesLeftOut: [:])

    static let leastShare = 0.01

    /// `doses` are everything that was logged, as far back as the longest model reaches. Those after `moment` are left out.
    public static func at(_ moment: Int64, doses: [PkDoseInput], meals: [Int64], zone: PkZone, customCompounds: [PkCompoundSpec] = [],
                          compoundOverrides: [PkCompoundOverride] = [], bodyContext: PkBodyContext = .standard) throws -> GooseOnBoard {
        let taken = doses.filter { $0.takenAtEpochSec <= moment }
        let groups = GoosePkSampling.groupByCompound(taken, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
        let everyDose = GoosePkSampling.allByCompound(taken, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
        var onBoard: [(id: String, share: Double)] = [], almostGone: [(id: String, share: Double)] = []
        var leftOut: [String: DosesLeftOut] = [:]
        for (spec, doses) in groups where GoosePkSampling.isDrawn(spec) {
            guard let last = doses.max(by: { $0.takenAtEpochSec < $1.takenAtEpochSec }) else { continue }
            let lookback = GoosePkSampling.lookbackStart(spec, windowStart: moment)
            func level(_ doses: [PkDoseInput], at epochs: [Int64]) throws -> [Double] {
                try GoosePkSampling.levels(spec, doses, at: epochs, meals: meals, bodyContext: bodyContext).central
            }
            let now = try level(doses.filter { $0.takenAtEpochSec >= lookback }, at: [moment]).first ?? 0
            guard now.isFinite, now > 0 else { continue }
            // Of the doses this level is made of, the ones it could not use. The compound has a level, so it is not in
            // `withoutLevelIds`, and the two never name it twice.
            if let left = spec.usable(everyDose[spec.id, default: []].filter { $0.takenAtEpochSec >= lookback }).leftOut {
                leftOut[spec.id] = left
            }
            // Up to now and no further, so a dose that is still being taken up is on board from its first trace.
            let since = GoosePkSampling.sampleEpochs(start: last.takenAtEpochSec, span: min(moment - last.takenAtEpochSec, longestRise))
            let highest = try level([last], at: since).max() ?? 0
            let share = highest > 0 ? now / highest : 1
            if share >= leastShare {
                onBoard.append((spec.id, share))
            } else if now >= leastShown(spec) {
                almostGone.append((spec.id, share))
            }
        }
        func ids(_ list: [(id: String, share: Double)]) -> [String] {
            list.sorted { $0.share == $1.share ? $0.id < $1.id : $0.share > $1.share }.map(\.id)
        }
        let withLevel = Set(onBoard.map(\.id)), today = DoseDueSlots.logicalDay(nowSec: moment, zone: zone)
        var withoutLevel: [String] = []
        for dose in taken.sorted(by: { $0.takenAtEpochSec > $1.takenAtEpochSec })
        where DoseDueSlots.logicalDay(nowSec: dose.takenAtEpochSec, zone: dose.captureZoneOr(zone)) == today {
            let spec = GoosePkSampling.resolveSpec(dose.compoundId, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
            let id = spec?.id ?? dose.compoundId
            let hasLevel = spec.map { GoosePkSampling.isDrawn($0) && $0.canSolve(dose) } ?? false
            if !hasLevel, !withLevel.contains(id), !withoutLevel.contains(id) { withoutLevel.append(id) }
        }
        let withALevel = Set(onBoard.map(\.id)).union(almostGone.map(\.id))
        return GooseOnBoard(momentEpochSec: moment, compoundIds: ids(onBoard), almostGoneIds: ids(almostGone),
                            withoutLevelIds: withoutLevel, dosesLeftOut: leftOut.filter { withALevel.contains($0.key) })
    }

    /// For the day of `today`: now, or at bedtime when that day is over.
    public static func on(_ today: TodaySnapshot, _ input: TodayInputs) throws -> GooseOnBoard {
        let isOpen = today.nowEpochSec >= today.streamWindowStartEpochSec && today.nowEpochSec < today.streamWindowEndEpochSec
        return try at(isOpen ? today.nowEpochSec : today.bedtimeEpochSec, doses: try input.doses.map { try $0.pkInput() },
                      meals: input.mealEpochsSec, zone: input.zone.pkZone, customCompounds: input.customCompounds,
                      compoundOverrides: try input.compoundOverrides.map {
                          try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
                      }, bodyContext: input.bodyContext)
    }

    /// The slowest model reaches its highest level within this time after a dose.
    private static let longestRise: Int64 = 10 * GoosePkSampling.daySeconds

    /// 0.01 of the smallest unit a level is written in (`GooseFormatter.level`). A page has no number for less.
    private static func leastShown(_ spec: PkCompoundSpec) -> Double {
        switch spec.model {
        case .saturableEthanol: 0.001
        case .phaseEnvelope: 0.01
        default: spec.unitFamily == .mass ? 0.01 * DoseUnit.mcg.toCanonicalFactor : 0.01
        }
    }
}
