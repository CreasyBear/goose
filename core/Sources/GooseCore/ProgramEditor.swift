import Foundation
import GooseAppState
import GooseBiohack

public enum ProgramEditorStart: Hashable, Sendable {
    case list
    case new
    case edit(id: String)

    public var modalId: String {
        switch self {
        case .list: "list"
        case .new: "new"
        case .edit(let id): "edit|\(id)"
        }
    }
}

public struct ProgramEditQuery: Sendable {
    public let journal: SqliteBiohackStore
    public let nowEpochSec: Int64
    public let zone: GooseZoneRecord
    public let revision: UInt64
    public let start: ProgramEditorStart

    public init(journal: SqliteBiohackStore, nowEpochSec: Int64, zone: GooseZoneRecord,
                revision: UInt64, start: ProgramEditorStart) {
        self.journal = journal
        self.nowEpochSec = nowEpochSec
        self.zone = zone
        self.revision = revision
        self.start = start
    }
}

public enum ScheduleEditorError: Error, Equatable, Sendable, LocalizedError {
    case notFound
    case staleRevision(expected: UInt64, actual: UInt64)

    public var errorDescription: String? {
        switch self {
        case .notFound: "That schedule is no longer in the store."
        case .staleRevision: "The journal changed. Reopen the form to review the latest values."
        }
    }
}

/// The native bridge encodes the same records the phone edits, including paused schedules and
/// per-step units. New row identities are minted when opening a draft and retained through retries.
public struct ProgramEditorRead: Codable, Equatable, Sendable {
    public let revision: UInt64
    public let nowEpochSec: Int64
    public let zone: GooseZoneRecord
    public let start: String
    public let scheduleId: String?
    public let programs: [ProgramOverview]
    public let schedules: [GooseScheduleRecord]
    public let editableReason: String?
    public let lossQuestion: String

    public var draft: ProgramEditorDraft? {
        guard editableReason == nil else { return nil }
        if start == "new" { return ProgramEditorDraft(kind: .dailyStack, base: .new(now: nowEpochSec, zone: zone.pkZone)) }
        guard start == "edit", let stored = schedules.first(where: { $0.id == scheduleId }) else { return nil }
        return ProgramEditorDraft(stored, zone: zone.pkZone)
    }

    public init(start route: ProgramEditorStart, revision: UInt64, nowEpochSec: Int64, zone: GooseZoneRecord,
                programs: [ProgramOverview], schedules: [GooseScheduleRecord]) throws {
        self.revision = revision
        self.nowEpochSec = nowEpochSec
        self.zone = zone
        self.programs = programs
        self.schedules = schedules
        lossQuestion = "Discard changes to this program?"
        switch route {
        case .list, .new:
            start = route == .list ? "list" : "new"
            scheduleId = nil
            editableReason = nil
        case .edit(let id):
            guard let stored = schedules.first(where: { $0.id == id }) else { throw ScheduleEditorError.notFound }
            start = "edit"
            scheduleId = id
            let overview = programs.first { $0.id == (stored.programId ?? stored.id) }
            if overview?.stands == .ended {
                editableReason = "This program has ended."
            } else if let reason = overview.flatMap(Self.editingLimit) {
                editableReason = reason
            } else {
                editableReason = ProgramEditorDraft(stored, zone: zone.pkZone) == nil
                    ? "The dose pattern cannot be edited in this form." : nil
            }
        }
    }

    public static func editingLimit(_ program: ProgramOverview) -> String? {
        if program.doses.count > 1, program.steps.count > 1 || !program.trialParts.isEmpty || program.formLimit == .interval {
            return "Goose follows this program, but its form cannot edit it: its doses have different steps. To change it, add a new program and end this one"
        }
        switch program.formLimit {
        case .stepTimes: return GooseFormatter.programNotEditable(.stepTimes)
        case .stepIntervals: return GooseFormatter.programNotEditable(.stepIntervals)
        case .stepsInCycle: return GooseFormatter.programNotEditable(.stepsInCycle)
        // The core says this of every trial, and the form has the three parts.
        case .trialParts where program.trialParts.count != 3: return GooseFormatter.programNotEditable(.trialParts)
        case .trialParts, .interval, nil: break
        }
        if program.howOften.cycleOffDays ?? 0 > 0, program.steps.count > 1 { return GooseFormatter.programNotEditable(.stepsInCycle) }
        let hours = program.howOften.intervalHours
        return hours.flatMap(ProgramCadence.init(intervalHours:)) == nil ? GooseFormatter.programNotEditable(.interval(hours: hours)) : nil
    }
}

/// Read both projections at the requested revision. A write across either suspension invalidates
/// the whole answer, never just one of its component lists.
public func programEditor(_ query: ProgramEditQuery) async throws -> ProgramEditorRead {
    func checkRevision() async throws {
        try Task.checkCancellation()
        let actual = try await query.journal.journalRevision()
        guard actual == query.revision else {
            throw ScheduleEditorError.staleRevision(expected: query.revision, actual: actual)
        }
    }
    try await checkRevision()
    let programs = try await query.journal.programOverview(nowEpochSec: query.nowEpochSec, zone: query.zone.pkZone)
    let schedules = try await query.journal.listSchedules().map(GooseScheduleRecord.init)
    try await checkRevision()
    try Task.checkCancellation()
    return try ProgramEditorRead(start: query.start, revision: query.revision, nowEpochSec: query.nowEpochSec,
                                 zone: query.zone, programs: programs, schedules: schedules)
}

public enum ProgramEditorShape: CaseIterable, Hashable, Sendable {
    case dailyStack, steppedTitration, onOffCycle, nOf1Trial

    public static func kind(of schedule: GooseScheduleRecord) -> Self {
        if schedule.steps.contains(where: { $0.stepKind == .washout }) { return .nOf1Trial }
        if (schedule.cycleOffDays ?? 0) > 0 { return .onOffCycle }
        if schedule.steps.count > 1 { return .steppedTitration }
        return .dailyStack
    }
}

/// How often a schedule comes due. The engine counts hours between doses: up to a day it is a daily time of day,
/// beyond that an interval from the schedule's start.
public enum ProgramCadence: Int, CaseIterable, Identifiable, Sendable {
    case daily = 1, everySecondDay = 2, everyThirdDay = 3, weekly = 7

    public var id: Self { self }
    public var intervalHours: Double { Double(rawValue) * 24 }

    public var label: String {
        switch self {
        case .daily: "Every day"
        case .everySecondDay: "Every 2 days"
        case .everyThirdDay: "Every 3 days"
        case .weekly: "Weekly"
        }
    }

    /// The recurrence a stored interval reads as. An unsupported interval has no editable recurrence.
    public init?(intervalHours: Double) {
        guard let match = Self.allCases.first(where: { abs($0.intervalHours - intervalHours) < 1e-6 }) else { return nil }
        self = match
    }
}

/// What the editor holds: one compound, one dose, a wall-clock time of day in the source's zone, how often, and whether
/// it is running.
public struct ScheduleInput: Equatable, Sendable {
    /// Nil for a schedule that is not stored yet.
    public var id: String?
    public var compoundId: String
    /// The amount as typed, with its unit: one value from the core. A new unit converts it or clears it.
    public var dose: DoseAmountEntry
    public var hour: Int?
    public var minute: Int?
    public var recurrence: ProgramCadence
    public var active = true
    /// How it is taken and how it is released, as every dose of it is stored. Nil is what is usual for the compound; the form shows
    /// that, so the user sees it before the save and can change it.
    public var route: Route?
    public var formulation: Formulation?
    public var extraSteps: [GooseScheduleRecord.Step] = []

    public var amount: Double? { dose.quantity?.amount }
    public var unit: DoseUnit { dose.unit }

    public enum Problem: Equatable, Sendable {
        case amount, time, unit

        public var message: String {
            switch self {
            case .amount: "Enter an amount above zero."
            case .time: "Choose the hour and the minute."
            case .unit: "That unit does not measure this compound."
            }
        }
    }

    /// A new schedule for `compoundId` at its catalogue dose, at `now`'s own wall-clock time on a five-minute mark.
    public static func new(compoundId: String = PkCompoundCatalog.caffeine.id, now: Int64, zone: PkZone) -> ScheduleInput {
        let spec = PkCompoundCatalog.findByIdOrAlias(compoundId)
        let seconds = Self.secondsOfDay(now, zone)
        return ScheduleInput(id: nil, compoundId: spec?.id ?? compoundId,
                                  dose: spec.map { DoseAmountEntry($0.defaultDose) } ?? DoseAmountEntry(unit: .mg), hour: Int(seconds / 3_600),
                                  minute: Int(seconds % 3_600 / 60) / 5 * 5, recurrence: .daily)
    }

    /// The stored schedule as the editor shows it: its first step's dose, cadence and time of day, which is the step's own
    /// target time where it has one, as the core reads it.
    public init?(_ record: GooseScheduleRecord, zone: PkZone, allowStepped: Bool = false) {
        guard record.steps.count == 1 || allowStepped,
              let step = record.steps.first,
              let recurrence = ProgramCadence(intervalHours: step.intervalHours) else { return nil }
        let seconds = step.targetLocalMin.map { Int64($0) * 60 } ?? Self.secondsOfDay(record.startEpochSec, zone)
        self.init(id: record.id, compoundId: DoseDueSlots.canonicalCompoundId(record.compoundId),
                  dose: DoseAmountEntry(DoseQuantity(step.amount, step.unit)),
                  hour: Int(seconds / 3_600), minute: Int(seconds % 3_600 / 60), recurrence: recurrence, active: record.active ?? true)
        (route, formulation) = (step.route ?? record.route, step.formulation ?? record.formulation)
        if record.steps.count > 1 {
            self.extraSteps = Array(record.steps.dropFirst())
        }
    }

    public init(id: String?, compoundId: String, dose: DoseAmountEntry, hour: Int?, minute: Int?,
         recurrence: ProgramCadence, active: Bool = true) {
        self.id = id
        self.compoundId = compoundId
        self.dose = dose
        self.hour = hour
        self.minute = minute
        self.recurrence = recurrence
        self.active = active
    }

    static func secondsOfDay(_ epochSec: Int64, _ zone: PkZone) -> Int64 {
        ((zone.localSeconds(atEpoch: epochSec) % 86_400) + 86_400) % 86_400
    }

    /// Why this draft cannot be saved, or nil.
    public var problem: Problem? {
        guard amount != nil else { return .amount }
        guard let hour, let minute, (0...23).contains(hour), (0...59).contains(minute) else { return .time }
        if let spec = PkCompoundCatalog.findByIdOrAlias(compoundId), spec.unitFamily != unit.family { return .unit }
        return nil
    }

    /// `08:00`, or an em dash while the time is unpicked.
    public var clock: String {
        guard let hour, let minute else { return "—" }
        return GooseFormatter.time(minutesAfterMidnight: hour * 60 + minute)
    }

    /// One line for a list row: `100 mg · 08:00 · Every day`, and `Paused` when it is not running.
    public var summary: String {
        var parts = [dose.quantity?.exactText ?? "—", clock, recurrence.label]
        if !active { parts.append("Paused") }
        return parts.joined(separator: " · ")
    }

    /// A time-only edit keeps the start day, including a day that crossed an offset change.
    public func startDay(replacing existing: GooseScheduleRecord?, now: Int64, zone: PkZone) -> PkLocalDate {
        guard let existing, ScheduleInput(existing, zone: zone, allowStepped: true)?.recurrence == recurrence else {
            return DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        }
        return existing.startDayIso.flatMap(PkLocalDate.init(iso:))
            ?? DoseDueSlots.logicalDay(nowSec: existing.startEpochSec, zone: zone)
    }

    /// The record to store: the stored one with only what the form changed, so nothing the form does not show is lost. It
    /// gives the day and the time, and the core works out the moment the schedule starts at (`BiohackStoreValidation.dated`).
    /// A new schedule, or one with another cadence, starts on the core's day of `now`. Another time of day keeps the day
    /// it started on, so an edit never restarts its steps or drops its past days (PROGRAMS-019, PROGRAMS-021).
    /// `compounds` gives the usual route and form of a compound of the wearer's own, as the catalogue gives its own. A route or form
    /// that was left alone stays as it is stored, also where a step has its own; another one is of every step.
    public func record(replacing existing: GooseScheduleRecord?, now: Int64, zone: PkZone,
                compounds: GooseCompoundResolver = GooseCompoundResolver(), mintId: () -> String) throws -> GooseScheduleRecord {
        if let problem { throw ScheduleInputFailure.invalid(problem) }
        guard let amount, let hour, let minute else { throw ScheduleInputFailure.invalid(.time) }
        let spec = compounds.spec(compoundId)
        let stored = existing.flatMap { ScheduleInput($0, zone: zone, allowStepped: true) }
        let sameTime = stored?.hour == hour && stored?.minute == minute
        var record = existing ?? GooseScheduleRecord(id: id ?? mintId(), compoundId: compoundId, startEpochSec: now, steps: [])
        record.compoundId = spec?.id ?? compoundId
        record.active = active
        let startsAgain = existing == nil || stored?.recurrence != recurrence

        var first = existing?.steps.first ?? GooseScheduleRecord.Step(stepIndex: 0, amount: amount, unit: unit,
                                                                      intervalHours: recurrence.intervalHours, durationDays: 28)
        // A label that names the old amount would stand beside the new one.
        let old = DoseQuantity(first.amount, first.unit)
        if old != DoseQuantity(amount, unit), first.label?.contains(old.exactAmountText) == true { first.label = nil }
        first.amount = amount
        first.unit = unit
        record.steps = [first] + extraSteps
        let sameCompound = existing.map { DoseDueSlots.canonicalCompoundId($0.compoundId) == compoundId } ?? false
        for i in record.steps.indices {
            if i > 0 { record.steps[i].stepIndex = i }
            record.steps[i].intervalHours = recurrence.intervalHours
            // The time a schedule keeps is each step's own minute.
            if !sameTime || startsAgain { record.steps[i].targetLocalMin = hour * 60 + minute }
        }
        if !sameCompound || route != stored?.route {
            record.route = route ?? spec?.defaultRoute
            for i in record.steps.indices { record.steps[i].route = nil }
        }
        if !sameCompound || formulation != stored?.formulation {
            record.formulation = formulation ?? spec?.defaultFormulation
            for i in record.steps.indices { record.steps[i].formulation = nil }
        }
        if !sameCompound { (record.rotateInjectionSites, record.sitePolicy, record.allowedSites) = (nil, nil, nil) }
        if startsAgain { record.startDayIso = startDay(replacing: existing, now: now, zone: zone).description }
        _ = try BiohackStoreValidation.validateSchedule(try record.schedule())
        return record
    }
}


public enum ScheduleInputFailure: Error, Equatable, Sendable, LocalizedError {
    case invalid(ScheduleInput.Problem)

    public var errorDescription: String? {
        switch self {
        case .invalid(let problem): problem.message
        }
    }
}

/// What Program Studio builds: one of four program shapes around a `ScheduleInput` (compound, dose, time of day,
/// cadence). Every field the wearer sets is stored as typed: a titration's later steps are entered, never generated
/// from the first dose, and a step advances on logged doses (`ACTUAL_DOSE_ALIGNED`), not on the calendar alone.
public struct ProgramEditorDraft: Equatable, Sendable {
    /// How long a step lasts, in the unit its field counts. Whole weeks are weeks; a stored length that is not is shown in
    /// days, as it is. The unit is settled when the form opens, so typing never changes it.
    public struct Length: Equatable, Sendable {
        public var count: Int
        public let inDays: Bool

        public init(weeks: Int) { (count, inDays) = (weeks, false) }
        public init(days: Int) {
            inDays = days < 7 || days % 7 != 0
            count = inDays ? days : days / 7
        }

        public var days: Int {
            guard count > 0, count <= 3_650_000 / (inDays ? 1 : 7) else { return 0 }
            return inDays ? count : count * 7
        }
        public var label: String { inDays ? "Days" : "Weeks" }
        public var unit: String { inDays ? "days" : "wk" }
        /// `4 weeks`, `10 days`.
        public var text: String { "\(count) \(inDays ? "day" : "week")\(count == 1 ? "" : "s")" }
    }

    public struct Step: Equatable, Sendable {
        /// In the step's own unit, never the first step's.
        public var dose: DoseAmountEntry
        public var length: Length
        /// The step as it is stored, for what the form does not show. Nil for one just added.
        public var stored: GooseScheduleRecord.Step?
        public var amount: Double? { dose.quantity?.amount }

        public init(dose: DoseAmountEntry, weeks: Int) { (self.dose, length) = (dose, Length(weeks: weeks)) }

        public init(_ stored: GooseScheduleRecord.Step) {
            dose = DoseAmountEntry(DoseQuantity(stored.amount, stored.unit))
            length = Length(days: stored.durationDays)
            self.stored = stored
        }
    }

    public struct Extra: Equatable, Sendable, Identifiable {
        public let id: String
        public init(id: String, compoundId: String, dose: DoseAmountEntry, route: Route? = nil, formulation: Formulation? = nil) {
            self.id = id
            self.compoundId = compoundId
            self.dose = dose
            self.route = route
            self.formulation = formulation
        }
        public var compoundId: String
        public var dose: DoseAmountEntry
        /// As in `ScheduleInput`.
        public var route: Route?
        public var formulation: Formulation?
        public var amount: Double? { dose.quantity?.amount }
    }

    public var kind: ProgramEditorShape
    public var base: ScheduleInput
    /// What a new dose is stored under. Made once, when the form opens, so a second Save writes the same rows. Each extra
    /// has its own the same way (`Extra.id`).
    public let newId = "sch-\(UUID().uuidString.lowercased())"
    /// What the program is stored under when the dose in the form belongs to none yet. Made with `newId`.
    public let newProgramId = "prog-\(UUID().uuidString.lowercased())"
    /// Whether the form showed the program as running when it opened: only a change of the switch is the user's.
    private let openedActive: Bool
    /// Titration: the first step's length, then each later step's own dose and length.
    public var firstLength = Length(weeks: 4)
    public var steps: [Step] = []
    /// On/off cycle, in `04:00` days.
    public var onDays = 5
    public var offDays = 2
    /// N-of-1 trial phases, in days: no dose, dose, no dose.
    public var baselineDays = 14
    public var activeDays = 28
    public var washoutDays = 14
    /// Daily stack: the other compounds taken at the same time.
    public var extras: [Extra] = []

    public init(kind: ProgramEditorShape, base: ScheduleInput) {
        self.kind = kind
        self.base = base
        openedActive = base.active
    }

    /// A stored schedule as a program: its shape read back from its steps, cycle mask and washouts. Nil for a shape this form
    /// has no fields for: opened here, a save would flatten it.
    public init?(_ record: GooseScheduleRecord, zone: PkZone) {
        guard Self.fits(record) else { return nil }
        guard var base = ScheduleInput(record, zone: zone, allowStepped: true) else { return nil }
        base.extraSteps = []
        self.init(kind: ProgramEditorShape.kind(of: record), base: base)
        let active = record.steps.filter { $0.stepKind != .washout }
        switch kind {
        case .steppedTitration:
            firstLength = Length(days: record.steps.first?.durationDays ?? 28)
            steps = record.steps.dropFirst().map { Step($0) }
        case .onOffCycle:
            onDays = record.cycleOnDays ?? onDays
            offDays = record.cycleOffDays ?? offDays
        case .nOf1Trial:
            let ordered = record.steps.sorted { $0.stepIndex < $1.stepIndex }
            baselineDays = ordered.first { $0.stepKind == .washout }?.durationDays ?? baselineDays
            activeDays = active.first?.durationDays ?? activeDays
            washoutDays = ordered.last { $0.stepKind == .washout }?.durationDays ?? washoutDays
            if let dose = active.first { base.dose = DoseAmountEntry(DoseQuantity(dose.amount, dose.unit)) }
            self.base = base
        case .dailyStack:
            break
        }
    }

    /// Whether the form can hold all of `record`: one cadence and time for every step, no steps inside a cycle, and a trial
    /// of exactly baseline, active and washout.
    private static func fits(_ record: GooseScheduleRecord) -> Bool {
        guard let first = record.steps.first,
              record.steps.allSatisfy({ $0.intervalHours == first.intervalHours && $0.targetLocalMin == first.targetLocalMin }) else { return false }
        let cycles = (record.cycleOffDays ?? 0) > 0
        switch ProgramEditorShape.kind(of: record) {
        case .nOf1Trial: return !cycles && record.steps.map { $0.stepKind ?? .active } == [.washout, .active, .washout]
        case .onOffCycle, .dailyStack: return record.steps.count == 1
        case .steppedTitration: return true
        }
    }

    /// What saving this over `stored` removes that the form no longer shows: another kind has no place for the last one's steps,
    /// days or phases. Nil when nothing goes out of sight.
    public func removes(from stored: GooseScheduleRecord) -> String? {
        let was = ProgramEditorShape.kind(of: stored)
        guard was != kind else { return nil }
        switch was {
        case .steppedTitration: return stored.steps.count == 2 ? "step 2" : "steps 2 to \(stored.steps.count)"
        case .onOffCycle: return "its days on and off"
        case .nOf1Trial: return "its baseline and washout"
        case .dailyStack: return nil
        }
    }

    /// Another compound for this program. The later steps' doses were typed for the last one, so they are typed again.
    public mutating func pickCompound(_ id: String, dose: DoseAmountEntry) {
        guard id != base.compoundId else { return }
        base.compoundId = id
        base.dose = dose
        (base.route, base.formulation) = (nil, nil)
        for i in steps.indices { steps[i].dose = DoseAmountEntry(unit: dose.unit) }
    }

    /// What the form's unit picker sets: every dose of the program is converted to the new unit or cleared, together.
    public var pickedUnit: DoseUnit {
        get { base.unit }
        set {
            base.dose.pickedUnit = newValue
            for i in steps.indices { steps[i].dose.pickedUnit = newValue }
        }
    }

    public enum Problem: Equatable, Sendable {
        case base(ScheduleInput.Problem), stepAmount(Int), stepLength(Int), cycle, trial, extra(Int)

        public var message: String {
            switch self {
            case .base(let problem): problem.message
            case .stepAmount(let index): "Enter a dose above zero for step \(index + 2)."
            case .stepLength(let index): "Step \(index + 2) needs a length."
            case .cycle: "A cycle needs at least one day on and one day off."
            case .trial: "Each trial phase needs at least one day."
            case .extra(let index): "Enter a dose above zero for stack item \(index + 2)."
            }
        }
    }

    public var problem: Problem? {
        if let problem = base.problem { return .base(problem) }
        switch kind {
        case .steppedTitration:
            if firstLength.days < 1 { return .stepLength(-1) }
            guard !steps.isEmpty else { return .stepAmount(0) }
            for (index, step) in steps.enumerated() {
                guard step.amount != nil else { return .stepAmount(index) }
                if step.length.days < 1 { return .stepLength(index) }
            }
        case .onOffCycle:
            if ![onDays, offDays].allSatisfy({ (1...3_650_000).contains($0) }) { return .cycle }
        case .nOf1Trial:
            if ![baselineDays, activeDays, washoutDays].allSatisfy({ (1...3_650_000).contains($0) }) { return .trial }
        case .dailyStack:
            for (index, extra) in extras.enumerated() {
                guard extra.amount != nil else { return .extra(index) }
            }
        }
        return nil
    }

    /// The records to store: the program's own schedule, shaped by kind, then one schedule per extra stack item at
    /// the same time. Each is validated by the store's own rules before anything is written.
    public func records(replacing existing: GooseScheduleRecord?, now: Int64, zone: PkZone,
                 compounds: GooseCompoundResolver = GooseCompoundResolver()) throws -> [GooseScheduleRecord] {
        if let problem { throw ProgramInputFailure.invalid(problem) }
        var record = try base.record(replacing: existing, now: now, zone: zone, compounds: compounds) { newId }
        guard var first = record.steps.first else { return [record] }
        let wasTrial = existing.map { ProgramEditorShape.kind(of: $0) == .nOf1Trial } ?? false
        let sameCompound = existing.map { DoseDueSlots.canonicalCompoundId($0.compoundId) == base.compoundId } ?? false
        let before = existing.flatMap { ScheduleInput($0, zone: zone, allowStepped: true) }
        let sameRoute = sameCompound && base.route == before?.route, sameRelease = sameCompound && base.formulation == before?.formulation
        // Logged doses name the step they were taken at, so the numbering keeps its start.
        let origin = existing?.steps.first?.stepIndex ?? 0
        /// `stored` with this form's own fields on it, or a new step like the first.
        func step(_ index: Int, _ dose: DoseQuantity, days: Int, kind: ScheduleStepKind, label: String,
                  stored: GooseScheduleRecord.Step?) -> GooseScheduleRecord.Step {
            var step = stored ?? first
            let sameDose = stored.map { DoseQuantity($0.amount, $0.unit) == dose } ?? false
            (step.stepIndex, step.amount, step.unit, step.durationDays, step.stepKind) = (origin + index, dose.amount, dose.unit, days, kind)
            (step.intervalHours, step.targetLocalMin) = (first.intervalHours, first.targetLocalMin)
            if !sameRoute { step.route = first.route }
            if !sameRelease { step.formulation = first.formulation }
            if stored == nil || (kind == .active && !sameDose) { step.label = label }
            return step
        }
        let firstDose = DoseQuantity(first.amount, first.unit), storedSteps = existing?.steps ?? []
        if kind != .onOffCycle { (record.cycleOnDays, record.cycleOffDays, record.cycleAnchorDayIso) = (nil, nil, nil) }
        switch kind {
        case .dailyStack:
            first.stepKind = .active
            record.steps = [first]
            record.stepAdvanceMode = nil
        case .steppedTitration:
            let later = steps.enumerated().compactMap { index, s in
                s.dose.quantity.map {
                    step(index + 1, $0, days: s.length.days, kind: .active,
                         label: "Step \(index + 2) · \($0.exactText)", stored: s.stored)
                }
            }
            record.steps = [step(0, firstDose, days: firstLength.days, kind: .active,
                                 label: "Step 1 · \(firstDose.exactText)", stored: wasTrial ? nil : storedSteps.first)] + later
            record.stepAdvanceMode = .actualDoseAligned
        case .onOffCycle:
            first.stepKind = .active
            record.steps = [first]
            record.stepAdvanceMode = nil
            record.cycleOnDays = onDays
            record.cycleOffDays = offDays
            // Day one of a running cycle stays where it is.
            record.cycleAnchorDayIso = record.cycleAnchorDayIso ?? record.startDayIso
        case .nOf1Trial:
            let phases = wasTrial ? storedSteps : []
            record.steps = [
                step(0, firstDose, days: baselineDays, kind: .washout, label: "Baseline", stored: phases.first),
                step(1, firstDose, days: activeDays, kind: .active, label: "Active", stored: phases.dropFirst().first),
                step(2, firstDose, days: washoutDays, kind: .washout, label: "Washout", stored: phases.dropFirst(2).first),
            ]
            if !wasTrial { record.stepAdvanceMode = nil }
        }
        _ = try BiohackStoreValidation.validateSchedule(try record.schedule())
        guard kind == .dailyStack else { return [record] }
        let companions = try extras.map { extra in
            var companion = ScheduleInput(id: nil, compoundId: extra.compoundId, dose: extra.dose,
                                               hour: base.hour, minute: base.minute, recurrence: base.recurrence, active: base.active)
            (companion.route, companion.formulation) = (extra.route, extra.formulation)
            return try companion.record(replacing: nil, now: now, zone: zone, compounds: compounds) { "sch-\(extra.id)" }
        }
        return [record] + companions
    }

    /// A choice from history is explicit. It keeps the recorded unit, route and release together.
    public mutating func chooseUsual(_ dose: GooseDoseRecord) {
        guard dose.doseUnknown != true, dose.amount.isFinite, dose.amount > 0 else { return }
        let amount = DoseAmountEntry(DoseQuantity(dose.amount, dose.unit))
        pickCompound(DoseDueSlots.canonicalCompoundId(dose.compoundId), dose: amount)
        base.dose = amount
        base.route = dose.route
        base.formulation = dose.formulation
    }

    public var reviewParts: [String] {
        guard problem == nil else { return [] }
        switch kind {
        case .dailyStack: return []
        case .steppedTitration:
            return ["Step 1 · " + firstLength.text]
                + steps.enumerated().map { index, step in
                    let amount = step.dose.quantity?.exactText ?? GooseFormatter.noValue
                    return "Step \(index + 2) · \(amount) · \(step.length.text)"
                }
        case .onOffCycle:
            return [GooseFormatter.counted(onDays, "day") + " on, " + GooseFormatter.counted(offDays, "day") + " off"]
        case .nOf1Trial:
            return ["Before · " + GooseFormatter.counted(baselineDays, "day"),
                    "During · " + GooseFormatter.counted(activeDays, "day"),
                    "After · " + GooseFormatter.counted(washoutDays, "day")]
        }
    }

    /// Each compound with the route and form that the save stores with every dose of it: `Caffeine 100 mg · Oral · Immediate Release`.
    public func takenAs(_ compounds: GooseCompoundResolver) -> [String] {
        let all = [Extra(id: "", compoundId: base.compoundId, dose: base.dose, route: base.route, formulation: base.formulation)]
            + (kind == .dailyStack ? extras : [])
        return all.map { one in
            let spec = compounds.spec(one.compoundId)
            let name = [spec?.name ?? one.compoundId, one.dose.quantity?.exactText].compactMap { $0 }.joined(separator: " ")
            let route = one.route ?? spec?.defaultRoute, form = one.formulation ?? spec?.defaultFormulation
            return [name, route?.label, form?.label].compactMap { $0 }.joined(separator: " · ")
        }
    }

    /// The save of this form, which the core stores whole and once (`saveProgramBundle`). `stored` is the dose being edited,
    /// whose program it stays in. A program's other doses stay as they are. The Active switch is of the whole program, and is
    /// sent only when the user moved it.
    public func programDraft(of records: [GooseScheduleRecord], replacing stored: GooseScheduleRecord?, zoneId: String) throws -> ProgramDraft {
        ProgramDraft(programId: stored?.programId ?? newProgramId, active: base.active == openedActive ? nil : base.active,
                     zoneId: zoneId, schedules: try records.map { try $0.schedule() })
    }

    /// The Core horizon the program implies from now, with nothing yet logged: the sawtooth the studio previews.
    public func preview(compounds: GooseCompoundResolver, zone: PkZone, now: Int64,
                        replacing stored: GooseScheduleRecord? = nil) -> PkHorizonEvaluation? {
        guard let record = try? records(replacing: stored, now: now, zone: zone, compounds: compounds).first,
              let schedule = try? record.schedule(),
              let spec = compounds.spec(record.compoundId) ?? PkCompoundCatalog.findByIdOrAlias(record.compoundId)
        else { return nil }
        let days: Int = switch kind {
        case .steppedTitration: min(112, firstLength.days + steps.reduce(0) { $0 + $1.length.days })
        case .onOffCycle: min(56, (onDays + offDays) * 3)
        case .nOf1Trial: min(112, baselineDays + activeDays + washoutDays)
        case .dailyStack: base.recurrence == .weekly ? 42 : 14
        }
        return try? PkHorizonEngine.evaluateHorizon(
            compound: spec, confirmedDoses: [], schedule: schedule, startEpochSec: now,
            endEpochSec: now + Int64(max(days, 7)) * 86_400, asOfEpochSec: now, stepSec: days > 30 ? 3 * 3_600 : 3_600,
            zone: zone)
    }
}
public enum ProgramInputFailure: Error, Equatable, Sendable, LocalizedError {
    case invalid(ProgramEditorDraft.Problem)

    public var errorDescription: String? {
        switch self {
        case .invalid(let problem): problem.message
        }
    }
}

// MARK: Dose projections shared by the program and capture surfaces

public extension GooseScheduleSlots {
    /// A postponed reminder is still open. A skipped, future or already recorded dose is not.
    static func missed(day: PkLocalDate, zone: PkZone, schedules: [GooseScheduleRecord], doses: [GooseDoseRecord],
                       through now: Int64, skipped: Set<String>, requireSingle: Bool) -> [GooseDueCheckIn] {
        let open = pending(day: day, zone: zone, schedules: schedules, doses: doses, referenceEpochSec: now)
            .filter { $0.scheduledEpochSec <= now && !skipped.contains($0.slotKey) }
        return requireSingle && open.count != 1 ? [] : open
    }
}

public extension GooseDosePreviewEngine {
    /// Preserve the full uncertainty ribbon, alcohol model and body context on both sides of the comparison.
    struct Comparison: Sendable {
        public let before: PkCurveResult
        public let after: PkCurveResult
        public let start: Int64
        public let end: Int64
        public let byDay: Bool
        public let bed: Int64?
    }

    static func comparison(spec: PkCompoundSpec, existing: [PkDoseInput], proposed: PkDoseInput, meals: [Int64],
                           bed: Int64, body: PkBodyContext) throws -> Comparison {
        let slow = (spec.halfLifeHours ?? 0) >= 48
        let taken = proposed.takenAtEpochSec, hour: Int64 = 3_600, day: Int64 = 86_400
        let first = slow ? taken - 7 * day : taken - 6 * hour
        let last = slow ? taken + 14 * day : taken + horizonSec(startEpochSec: taken, bedtimeEpochSec: bed)
        func curve(_ doses: [PkDoseInput]) throws -> PkCurveResult {
            try PkEngine.evaluateCurve(compound: spec, doses: doses, startEpochSec: first, endEpochSec: last,
                                       stepSec: slow ? 4 * hour : 600, bodyContext: body, mealEpochsSec: meals)
        }
        return try Comparison(before: curve(existing), after: curve(existing + [proposed]), start: first, end: last,
                              byDay: slow, bed: !slow && (taken...last).contains(bed) ? bed : nil)
    }
}

public extension GooseFormatter {
    /// The five-night table needs elapsed hours and minutes without wrapping at midnight.
    static func compactSleep(minutes: Double) -> String {
        guard minutes >= 0, let whole = Int(exactly: minutes.rounded()) else { return noValue }
        let rest = whole % 60
        return "\(whole / 60):\(rest / 10)\(rest % 10)"
    }
}
