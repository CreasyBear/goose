import Foundation

public struct WearableDayObservationInput: Sendable, Hashable {
    public let dayIso: String
    public let recoveryPct: Double?
    public let restingHrBpm: Double?
    public let hrvMs: Double?
    public let deepSleepMin: Double?
    public let remSleepMin: Double?
    public let totalSleepMin: Double?
    public let stressMean: Double?
    public let hrNadirShiftMin: Double?
    public let confounders: Set<ConfounderType>

    public init(dayIso: String, recoveryPct: Double? = nil, restingHrBpm: Double? = nil, hrvMs: Double? = nil,
                deepSleepMin: Double? = nil, remSleepMin: Double? = nil, totalSleepMin: Double? = nil,
                stressMean: Double? = nil, hrNadirShiftMin: Double? = nil,
                confounders: Set<ConfounderType> = []) {
        self.dayIso = dayIso
        self.recoveryPct = recoveryPct
        self.restingHrBpm = restingHrBpm
        self.hrvMs = hrvMs
        self.deepSleepMin = deepSleepMin
        self.remSleepMin = remSleepMin
        self.totalSleepMin = totalSleepMin
        self.stressMean = stressMean
        self.hrNadirShiftMin = hrNadirShiftMin
        self.confounders = confounders
    }

    public func metricValue(for metric: PrimaryMetric) -> Double? {
        switch metric {
        case .hrvMs: return hrvMs.flatMap { $0.isFinite ? $0 : nil }
        case .rhrBpm: return restingHrBpm.flatMap { $0.isFinite ? $0 : nil }
        case .deepSleepMin: return deepSleepMin.flatMap { $0.isFinite ? $0 : nil }
        case .recoveryPct: return recoveryPct.flatMap { $0.isFinite ? $0 : nil }
        }
    }
}

package struct TrialAutoSyncResult: Sendable, Hashable {
    package let trial: TrialRecord
    package let appendedBaselineDays: Int
    package let appendedActiveDays: Int
    package let appendedWashoutDays: Int
    package let readyToAdvanceTo: ProtocolState?

    package init(trial: TrialRecord, appendedBaselineDays: Int, appendedActiveDays: Int,
                appendedWashoutDays: Int, readyToAdvanceTo: ProtocolState?) {
        self.trial = trial
        self.appendedBaselineDays = appendedBaselineDays
        self.appendedActiveDays = appendedActiveDays
        self.appendedWashoutDays = appendedWashoutDays
        self.readyToAdvanceTo = readyToAdvanceTo
    }
}

/// Deterministically hydrates `DailyTrialObservation` rows from real wearable metrics, logged doses,
/// and journal confounders without manual double-entry or fabricating missing telemetry days.
package enum TrialAutoObserver {
    /// Records a day of the trial for every night in `metrics`: whether the dose was taken that day, and the night that
    /// answered it (`DoseDueSlots.nightDay`). Monday's dose is paired with the sleep that ended on Tuesday morning, and the
    /// observation is dated Monday. A day whose night has not been measured yet waits.
    package static func sync(
        trial: TrialRecord,
        metrics: [WearableDayObservationInput],
        doses: [DoseEvent],
        zone: PkZone,
        upToDayIso: String
    ) throws -> TrialAutoSyncResult {
        guard !trial.state.isTerminal,
              trial.state == .baselineGate || trial.state == .activeStack || trial.state == .washout else {
            return TrialAutoSyncResult(trial: trial, appendedBaselineDays: 0, appendedActiveDays: 0,
                                       appendedWashoutDays: 0, readyToAdvanceTo: nil)
        }
        guard let cutoffDate = PkLocalDate(iso: upToDayIso) else {
            throw PkInvalidArgument("Invalid upToDayIso '\(upToDayIso)'")
        }

        let targetIds = Set(
            ([trial.protocolSpec.compound] + trial.protocolSpec.compoundIds)
                .map { DoseDueSlots.canonicalCompoundId($0).lowercasedUS }
        )
        let matchingDosesByDay: [String: [DoseEvent]] = {
            var map: [String: [DoseEvent]] = [:]
            for d in doses {
                let cid = DoseDueSlots.canonicalCompoundId(d.compoundId).lowercasedUS
                guard targetIds.contains(cid) else { continue }
                map[DoseDueSlots.logicalDay(nowSec: d.takenAtEpochSec, zone: d.captureZoneOr(zone)).description, default: []].append(d)
            }
            return map
        }()

        let phase: [DailyTrialObservation] = {
            switch trial.state {
            case .baselineGate: return trial.baselineObservations
            case .activeStack: return trial.activeObservations
            case .washout: return trial.washoutObservations
            default: return []
            }
        }()
        let recorded = Dictionary(phase.map { ($0.date, $0) }, uniquingKeysWith: { _, last in last })
        let allDates = Set((trial.baselineObservations + trial.activeObservations + trial.washoutObservations).map(\.date))

        let startDate = PkLocalDate(epochSec: trial.protocolSpec.frozenAtEpochSec, zone: zone)
        let minEligibleDayEpoch: Int64 = {
            if let lastTransition = trial.transitions.last(where: { $0.to == trial.state }) {
                return PkLocalDate(epochSec: lastTransition.timestampSec, zone: zone).epochDay
            }
            return startDate.epochDay
        }()

        var updated = trial
        var bAdded = 0
        var aAdded = 0
        var wAdded = 0

        let nights = Dictionary(metrics.map { ($0.dayIso, $0) }, uniquingKeysWith: { _, last in last })
        for day in minEligibleDayEpoch..<max(minEligibleDayEpoch, cutoffDate.epochDay) {
            let doseDay = PkLocalDate(epochDay: day)
            let iso = doseDay.description
            let matches = matchingDosesByDay[iso]
            let taken = matches?.contains(where: { !$0.doseUnknown }) == true
            // Never reassign a previous phase's night or overwrite the wearer's answer.
            // A subsequently logged intake can resolve a previously unanswered observation.
            if allDates.contains(iso) {
                if var prior = recorded[iso], prior.doseTaken == nil, taken {
                    prior.doseTaken = true
                    updated = try Nof1ProtocolEngine.recordObservation(updated, prior)
                }
                continue
            }
            guard let val = nights[DoseDueSlots.nightDay(afterDoseOn: doseDay).description]?
                .metricValue(for: trial.protocolSpec.primaryMetric) else { continue }
            // What the wearer reported for the day the dose was taken.
            let confounders = nights[iso]?.confounders ?? []
            // Only baseline has an assumed no-dose condition. Leave active and washout
            // unanswered until an actual intake or the wearer's explicit answer arrives.
            let doseTaken: Bool? = taken ? true : (trial.state == .baselineGate && matches == nil ? false : nil)
            let obs = DailyTrialObservation(
                date: iso,
                metricValue: val,
                doseTaken: doseTaken,
                confounders: Array(confounders).sorted { String.kotlinLess($0.rawValue, $1.rawValue) }
            )
            updated = try Nof1ProtocolEngine.recordObservation(updated, obs)
            switch updated.state {
            case .baselineGate: bAdded += 1
            case .activeStack: aAdded += 1
            case .washout: wAdded += 1
            default: break
            }
        }

        let nextState: ProtocolState?
        if updated.canAdvanceFromBaseline {
            nextState = .activeStack
        } else if updated.canAdvanceFromActive {
            nextState = .washout
        } else if updated.canAdvanceFromWashout {
            nextState = .verdictAudit
        } else {
            nextState = nil
        }

        return TrialAutoSyncResult(
            trial: updated,
            appendedBaselineDays: bAdded,
            appendedActiveDays: aAdded,
            appendedWashoutDays: wAdded,
            readyToAdvanceTo: nextState
        )
    }
}
