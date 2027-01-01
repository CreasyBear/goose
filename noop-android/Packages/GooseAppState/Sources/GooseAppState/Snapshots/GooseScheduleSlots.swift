import Foundation
import GooseBiohack

/// A due slot keyed the way confirmations store it.
public struct GooseDueCheckIn: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var slotKey: String
    public var scheduleId: String
    public var compoundId: String
    public var doseAmount: Double
    public var doseUnit: DoseUnit
    public var scheduledEpochSec: Int64
    public var stepIndex: Int
    public var isWeeklyOrMultiDay: Bool
    public private(set) var sameCompoundTakenTodayMg: Double? = nil

    /// Whether the slot is due, overdue or still coming up at `nowEpochSec`.
    public func phase(nowEpochSec: Int64) -> DoseSlotPhase { DoseDueSlots.phase(dueAtSec: scheduledEpochSec, nowSec: nowEpochSec) }
}

extension TodaySnapshot {
    /// What the cards of this page say of each due dose, by slot key, to go back with a Take (`IntakeCommit.takeDue`).
    public var shownDoses: [String: ShownDose] {
        let dueAt = Dictionary(dueCheckIns.map { ($0.slotKey, $0.scheduledEpochSec) }, uniquingKeysWith: { first, _ in first })
        return Dictionary(dueGroups.flatMap(\.items).map { item in
            (item.slotKey, ShownDose(compoundId: item.compoundId, amount: item.amount, unit: item.unit, route: item.route,
                                     formulation: item.formulation, dueAtSec: dueAt[item.slotKey]))
        }, uniquingKeysWith: { first, _ in first })
    }
}

/// What the store says is due (`DoseDueSlots.resolve`): the open slots, and the same slots in groups. A snapshot that is given
/// one takes it as the whole answer, so an empty list means nothing is due. A snoozed dose is in it like any other. A snapshot
/// that is not given one works the list out from the schedules and the doses, and that does not know of a skip it is not told of
/// (DOSES-107).
public struct GooseDueList: Codable, Sendable, Hashable {
    public var checkIns: [GooseDueCheckIn]
    public var groups: [GooseDueGroupSummary]

    public init(checkIns: [GooseDueCheckIn], groups: [GooseDueGroupSummary]) {
        self.checkIns = checkIns
        self.groups = groups
    }

    public init(_ state: DoseDueState) {
        self.init(checkIns: state.due.map(GooseDueCheckIn.init), groups: GooseDueGroupSummary.from(state: state))
    }
}

extension GooseDueCheckIn {
    init(_ dose: DueDose) {
        self.init(slotKey: dose.slotKey, scheduleId: dose.scheduleId, compoundId: dose.compoundId,
                  doseAmount: dose.quantity.amount, doseUnit: dose.quantity.unit, scheduledEpochSec: dose.dueAtSec,
                  stepIndex: dose.stepIndex,
                  isWeeklyOrMultiDay: dose.isMultiDay,
                  sameCompoundTakenTodayMg: dose.sameCompoundTakenTodayMg)
    }
}

public extension TodaySnapshot {
    /// How many doses are due now and how many are coming up, at the snapshot's own time.
    var dueCounts: DueCounts { DueCounts(dueCheckIns.map { $0.phase(nowEpochSec: nowEpochSec) }) }
}

public extension GooseDueGroupSummary {
    /// `groups` as they stand at `nowEpochSec`: what is due now, and what is coming up (`DoseDueState.split`, for a screen
    /// that holds a snapshot). `checkIns` give each item its time by slot key; an item without one has its group's.
    static func split(_ groups: [GooseDueGroupSummary], checkIns: [GooseDueCheckIn], nowEpochSec: Int64)
        -> (now: [GooseDueGroupSummary], comingUp: [GooseDueGroupSummary]) {
        let times = Dictionary(checkIns.map { ($0.slotKey, $0.scheduledEpochSec) }, uniquingKeysWith: { first, _ in first })
        func keeping(_ comingUp: Bool) -> [GooseDueGroupSummary] {
            groups.compactMap { group -> GooseDueGroupSummary? in
                func time(_ item: Item) -> Int64 { times[item.slotKey] ?? group.dueAtEpochSec }
                let kept = group.items.filter { (DoseDueSlots.phase(dueAtSec: time($0), nowSec: nowEpochSec) == .comingUp) == comingUp }
                guard let first = kept.map(time).min() else { return nil }
                var part = group
                part.items = kept
                part.dueAtEpochSec = first
                return part
            }
        }
        return (keeping(false), keeping(true))
    }
}

public extension DoseDueSlots.DoseEvidence {
    /// For `CompoundHabit`, `UsualDose` and the due slots, from the doses a page holds.
    init(_ dose: GooseDoseRecord) {
        let hasNumericQuantity = dose.doseUnknown != true && dose.journalQuantity == nil
        self.init(compoundId: dose.compoundId, takenAtSec: dose.takenAtEpochSec, slotKey: dose.externalRefId,
                  quantity: hasNumericQuantity ? DoseQuantity(dose.amount, dose.unit) : nil, scheduleId: dose.scheduleId,
                  stepIndex: dose.scheduleStepIndex, heldMg: hasNumericQuantity ? dose.heldMg : nil, id: dose.id, route: dose.route,
                  utcOffsetSec: dose.utcOffsetSeconds)
    }
}

public enum GooseScheduleSlots {
    static func floorMod(_ a: Int64, _ b: Int64) -> Int64 { ((a % b) + b) % b }

    static func dailySlotKey(_ scheduleId: String, _ dayIso: String) -> String {
        DoseDueSlots.slotKey(scheduleId: scheduleId, dayIso: dayIso)
    }

    /// The ids of the records that are no schedule. `pending` has none of their doses, so a page names them and does not say that
    /// nothing is due.
    public static func unreadable(_ schedules: [GooseScheduleRecord]) -> [String] {
        schedules.filter { (try? $0.schedule()) == nil }.map(\.id)
    }

    /// What is still open on `day`. Without the schedules that `unreadable` names.
    public static func pending(day: PkLocalDate, zone: PkZone, schedules: [GooseScheduleRecord], doses: [GooseDoseRecord],
                               referenceEpochSec: Int64? = nil) -> [GooseDueCheckIn] {
        guard !schedules.isEmpty else { return [] }
        let parsed = schedules.compactMap { try? $0.schedule() }.filter { $0.active && !$0.steps.isEmpty }
        guard !parsed.isEmpty else { return [] }
        let dayWindow = DoseDueSlots.logicalDayWindow(day, zone: zone)
        // A titration that waits for its doses counts all of them, not only the day's.
        let waits = parsed.contains(where: ScheduleProgress.waitsForDoses)
        let evidence: [DoseDueSlots.DoseEvidence] = doses.compactMap { d in
            // A weekly dose can have been logged by hand a day or two after its time.
            let isNear = d.takenAtEpochSec >= dayWindow.start - 4 * 86_400 && d.takenAtEpochSec < dayWindow.end
            guard isNear || waits || d.externalRefId != nil else { return nil }
            return DoseDueSlots.DoseEvidence(d)
        }
        return DoseDueSlots.slots(day: day, zone: zone, schedules: parsed,
                                  doses: evidence, referenceEpochSec: referenceEpochSec)
            .filter { !$0.confirmed }
            .map { slot in
                GooseDueCheckIn(slotKey: slot.key, scheduleId: slot.schedule.id,
                               compoundId: DoseDueSlots.canonicalCompoundId(slot.schedule.compoundId),
                               doseAmount: slot.step.doseQuantity.amount, doseUnit: slot.step.doseQuantity.unit,
                               scheduledEpochSec: slot.atSec, stepIndex: slot.step.stepIndex,
                               isWeeklyOrMultiDay: slot.isMultiDay,
                               sameCompoundTakenTodayMg: slot.sameCompoundTakenTodayMg)
            }
    }
}
