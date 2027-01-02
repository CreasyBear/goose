import Foundation

/// A program as its form holds it: every dose it shows, and what the user took out. `BiohackStore.saveProgramBundle` stores it
/// whole, in one write. What is nil here the form does not show, and it stays as it is stored.
public struct ProgramDraft: Sendable, Hashable {
    /// Made once, when the form opens, as is the id of each new dose in `schedules`. Saving the draft again stores nothing new.
    public var programId: String
    /// Nil when the form has no title. The core then names a program by its doses, and leaves alone a title the user gave.
    public var title: String?
    public var active: Bool?
    public var notes: String?
    /// The IANA id of the zone the times were typed in.
    public var zoneId: String
    public var schedules: [DoseSchedule]
    /// By the id of a schedule, what its form could not say (`ScheduleField`).
    public var unsaid: [String: Set<ScheduleField>]
    /// The doses the user took out of the program. One that is neither here nor in `schedules` stays, and the answer names it.
    public var removedScheduleIds: [String]
    public var stackRecipe: StackRecipeRecord?
    public var trial: TrialRecord?

    public init(programId: String, title: String? = nil, active: Bool? = nil, notes: String? = nil, zoneId: String,
                schedules: [DoseSchedule], unsaid: [String: Set<ScheduleField>] = [:], removedScheduleIds: [String] = [],
                stackRecipe: StackRecipeRecord? = nil, trial: TrialRecord? = nil) {
        self.programId = programId
        self.title = title
        self.active = active
        self.notes = notes
        self.zoneId = zoneId
        self.schedules = schedules
        self.unsaid = unsaid
        self.removedScheduleIds = removedScheduleIds
        self.stackRecipe = stackRecipe
        self.trial = trial
    }

    func check() throws {
        try pkRequire(!programId.isKotlinBlank, "A program is saved under the id that its form made when it opened.")
        try pkRequire(!zoneId.isKotlinBlank, "A program needs the time zone its times are in.")
        let ids = schedules.map(\.id)
        try pkRequire(Set(ids).count == ids.count, "Each dose of a program needs its own id.")
        try pkRequire(Set(ids).isDisjoint(with: removedScheduleIds), "A dose cannot be saved and taken out at once.")
    }
}

/// A part of a schedule that a form can have no place for. A write that leaves one out keeps the stored one.
///
/// The days of a cycle and the kind of a step are not here. A form that sends none has made another shape of the program.
public enum ScheduleField: String, Codable, Sendable, CaseIterable {
    case note, programId, stackRecipeId, trialId, endEpochSec, stepAdvanceMode
    case rotateInjectionSites, sitePolicy, allowedSites
    /// These three are on each step.
    case targetLocalMin, stepRoute, stepFormulation
}

/// The days on and off of a program, when it has the same for every dose in it.
enum ProgramCycle: Sendable, Hashable {
    case noCycle
    case days(on: Int, off: Int)
    /// Its doses are on different cycles, or only some are on one. No page prints one cycle for all of them.
    case differs

    /// `doses` are the days on and off of every dose of the program.
    init(of doses: some Sequence<(on: Int?, off: Int?)>) {
        // No day off is no cycle.
        let cycles = Set(doses.map { dose -> [Int] in
            if let on = dose.on, let off = dose.off, on > 0, off > 0 { [on, off] } else { [] }
        })
        if cycles.count > 1 {
            self = .differs
        } else if let days = cycles.first, days.count == 2 {
            self = .days(on: days[0], off: days[1])
        } else {
            self = .noCycle
        }
    }
}

extension ProgramRecord {
    /// The row with the cycle that its doses are on. A row from before keeps that of its first cycling dose for the whole program.
    func with(_ cycle: ProgramCycle) -> ProgramRecord {
        var stated = self
        stated.cyclesDiffer = cycle == .differs
        if case .days(let on, let off) = cycle {
            (stated.cycleOnDays, stated.cycleOffDays) = (on, off)
        } else {
            (stated.cycleOnDays, stated.cycleOffDays) = (nil, nil)
        }
        return stated
    }
}

extension ProgramKind {
    /// What the doses of a program make it.
    init(of schedules: [DoseSchedule]) {
        self = if schedules.contains(where: { $0.cycleOnDays != nil }) {
            .cycle
        } else if schedules.contains(where: { $0.steps.contains { $0.stepKind == .washout } }) {
            .nof1Trial
        } else if schedules.contains(where: { $0.steps.count > 1 }) {
            .titration
        } else {
            .stack
        }
    }

    /// As it stands in a title that the core made. Android has made the same ones since version 6.
    var titleWords: String {
        switch self {
        case .cycle: "On/off cycle"
        case .nof1Trial: "N-of-1 trial"
        case .titration: "Titration"
        case .stack: "Daily stack"
        }
    }
}

extension ProgramRecord {
    /// The program's own row, worked out from all of its doses. `stored` and `before` are the program and its doses until now.
    /// `names` gives the name of a compound by its id.
    init(_ draft: ProgramDraft, of doses: [DoseSchedule], stored: ProgramRecord?, before: [DoseSchedule], zone: PkZone, nowSec: Int64,
         names: (String) throws -> String) throws {
        func madeTitle(_ doses: [DoseSchedule]) throws -> String {
            var compounds: [String] = []
            for dose in doses {
                let name = try names(dose.compoundId).components(separatedBy: " (")[0].kotlinTrimmed
                if !compounds.contains(name) { compounds.append(name) }
            }
            return compounds.joined(separator: ", ") + " · " + ProgramKind(of: doses).titleWords
        }
        func words(_ title: String) -> Set<String> { Set(title.components(separatedBy: " · ").flatMap { $0.components(separatedBy: ", ") }) }
        func title() throws -> String {
            if let given = draft.title, !given.isKotlinBlank { return given.kotlinTrimmed }
            let made = try madeTitle(doses)
            guard let stored else { return made }
            // Android put the compound's id in the title when it had no name for it.
            let wasMade = try !before.isEmpty
                && (words(stored.title) == words(madeTitle(before)) || before.contains { stored.title.hasPrefix($0.compoundId + " · ") })
            // The same compounds in another order are no change.
            return wasMade && words(stored.title) != words(made) ? made : stored.title
        }
        // An edit made somewhere else, of an amount only, must not move the first day or the zone.
        func firstDay(_ dose: DoseSchedule) -> PkLocalDate { PkHorizonEngine.firstDay(of: dose, zone: zone) }
        func timing(_ doses: [DoseSchedule]) -> Set<[Int64?]> {
            Set(doses.map { dose in
                [firstDay(dose).epochDay, BiohackJsonCodec.sortedSteps(dose.steps).first.map { DoseDueSlots.timeOfDay(dose, $0, zone: zone) }, dose.endEpochSec]
            })
        }
        let isMoved = stored == nil || timing(doses) != timing(before)
        let ends = doses.compactMap { PkHorizonEngine.lastDay(of: $0, zone: zone) }
        let first = doses.map(firstDay).min()
        let last = ends.count == doses.count ? ends.max() : nil
        try self.init(
            id: draft.programId, title: title(), kind: ProgramKind(of: doses),
            stackRecipeId: draft.stackRecipe?.id ?? stored?.stackRecipeId ?? doses.lazy.compactMap(\.stackRecipeId).first,
            trialId: draft.trial?.protocolSpec.trialId ?? stored?.trialId ?? doses.lazy.compactMap(\.trialId).first,
            startDayIso: isMoved ? first?.description ?? "" : stored?.startDayIso ?? "",
            endDayIso: isMoved ? last?.description : stored?.endDayIso,
            timezoneId: isMoved ? draft.zoneId : stored?.timezoneId ?? draft.zoneId,
            active: draft.active ?? stored?.active ?? true, notes: draft.notes ?? stored?.notes ?? "",
            stepAdvanceMode: doses.contains { $0.stepAdvanceMode == .actualDoseAligned } ? .actualDoseAligned : .calendar,
            rotateInjectionSites: doses.contains(where: \.rotateInjectionSites),
            createdAtEpochSec: stored?.createdAtEpochSec ?? nowSec, updatedAtEpochSec: stored?.updatedAtEpochSec ?? nowSec)
        self = with(ProgramCycle(of: doses.map { (on: $0.cycleOnDays, off: $0.cycleOffDays) }))
        // The same draft again changes nothing, not even this.
        if self != stored { updatedAtEpochSec = nowSec }
    }
}
