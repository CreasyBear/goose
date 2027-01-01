import Foundation

/// A logged dose as a schedule sees it: enough to tell whose dose it is and which step it was a dose of.
public struct ScheduleDose: Sendable, Hashable {
    public let compoundId: String
    public let takenAtEpochSec: Int64
    public let scheduleId: String?
    public let slotKey: String?
    /// The step it was offered at, when it was taken from a due slot.
    public let stepIndex: Int?
    /// Nil when the amount was not recorded.
    public let quantity: DoseQuantity?
    /// The mass a dose typed in mL held (`DoseEvent.heldMg`), so it can be a dose of a step in mg.
    public let heldMg: Double?
    /// The phone's offset from UTC where it was taken (`DoseDueSlots.DoseEvidence.utcOffsetSec`).
    public let utcOffsetSec: Int?

    public init(compoundId: String, takenAtEpochSec: Int64, scheduleId: String? = nil, slotKey: String? = nil,
                stepIndex: Int? = nil, quantity: DoseQuantity?, heldMg: Double? = nil, utcOffsetSec: Int? = nil) {
        self.compoundId = compoundId
        self.takenAtEpochSec = takenAtEpochSec
        self.scheduleId = scheduleId
        self.slotKey = slotKey
        self.stepIndex = stepIndex
        self.quantity = quantity
        self.heldMg = heldMg
        self.utcOffsetSec = utcOffsetSec
    }

    public init(_ dose: DoseEvent) {
        self.init(compoundId: dose.compoundId, takenAtEpochSec: dose.takenAtEpochSec, scheduleId: dose.scheduleId,
                  slotKey: dose.externalRefId, stepIndex: dose.scheduleStepIndex,
                  quantity: dose.doseUnknown ? nil : DoseQuantity(dose.doseAmount, dose.doseUnit), heldMg: dose.heldMg,
                  utcOffsetSec: dose.utcOffsetSeconds)
    }

    public init(_ dose: PkDoseInput) {
        self.init(compoundId: dose.compoundId, takenAtEpochSec: dose.takenAtEpochSec, scheduleId: dose.scheduleId, slotKey: dose.slotKey,
                  stepIndex: dose.scheduleStepIndex, quantity: dose.doseUnknown ? nil : dose.quantity, heldMg: dose.heldMg,
                  utcOffsetSec: dose.utcOffsetSeconds)
    }

    public init(_ dose: DoseDueSlots.DoseEvidence) {
        self.init(compoundId: dose.compoundId, takenAtEpochSec: dose.takenAtSec, scheduleId: dose.scheduleId, slotKey: dose.slotKey,
                  stepIndex: dose.stepIndex, quantity: dose.quantity, heldMg: dose.heldMg, utcOffsetSec: dose.utcOffsetSec)
    }

    /// The 04:00 day it was taken on, by the clock there.
    func day(_ phone: PkZone) -> PkLocalDate {
        DoseDueSlots.logicalDay(nowSec: takenAtEpochSec, zone: utcOffsetSec.map(PkZone.fixed(offsetSec:)) ?? phone)
    }

    func isLinked(to schedule: DoseSchedule) -> Bool {
        scheduleId == schedule.id || slotKey?.hasPrefix("sched:\(schedule.id):") == true
    }

    /// Logged by hand, for no schedule.
    var isUnlinked: Bool { scheduleId == nil && slotKey?.hasPrefix("sched:") != true }
}

/// Where a schedule stands on one day (`ScheduleProgress.state`), for a screen to name.
public struct ScheduleState: Codable, Sendable, Hashable {
    public let scheduleId: String
    public let dayIso: String
    public let kind: HorizonDayKind
    public let stepIndex: Int
    public let stepLabel: String
    public let amount: Double
    public let unit: DoseUnit
    /// `2` of `3`.
    public let stepNumber: Int
    public let stepCount: Int
    /// The doses of this step logged so far, and how many move it on. Nil for the last step and for one that ends by date.
    public let dosesLogged: Int?
    public let dosesNeeded: Int?
    /// The last day of a step that ends by date. Nil for the last step and for one that waits for its doses.
    public let lastDayIso: String?
    /// Day `3` of `5` on, or of `2` off, for an on/off cycle.
    public let cycleDay: Int?
    public let cycleLength: Int?
}

/// Which titration step, trial phase and cycle day a schedule is in. This is the one answer: the due list, the adherence
/// calendar, the horizon curve, the program bands and the doses left in a vial all read it.
///
/// Days are biological days, 04:00 to 04:00, so a step covers whole days and never changes in the middle of one. What
/// ends a step is the schedule's `stepAdvanceMode`:
/// - `calendar`: its `durationDays`.
/// - `actualDoseAligned`: its doses, one a day at most. A missed dose holds the step. A washout has no dose to wait for,
///   so it still ends by date.
///
/// A dose counts for the step it was offered at, else for the step whose amount it has. A dose of an earlier step never
/// moves a later one on. One of a later step, logged under this schedule, shows that step was reached.
public struct ScheduleProgress: Sendable {
    public let schedule: DoseSchedule
    /// In step order.
    public let steps: [TitrationStep]
    public let zone: PkZone
    /// Before this day the schedule has not started.
    public let firstDay: PkLocalDate
    /// The first day of each step known so far, by position in `steps`.
    private var starts: [PkLocalDate]
    /// Days of the newest step with a dose, when it waits for doses.
    private var dosedDays = 0
    private var lastDosedDay: PkLocalDate?

    /// `doses` are what was logged up to now, back to the schedule's start (`BiohackStore.titrationDoses`). They matter only
    /// to a titration that waits for them.
    public init(schedule: DoseSchedule, doses: [ScheduleDose] = [], zone: PkZone) {
        self.schedule = schedule
        self.zone = zone
        steps = BiohackJsonCodec.sortedSteps(schedule.steps)
        firstDay = PkHorizonEngine.firstDay(of: schedule, zone: zone)
        starts = [firstDay]
        guard Self.waitsForDoses(schedule) else {
            for step in steps.dropLast() { starts.append(starts[starts.count - 1].plusDays(Self.length(of: step))) }
            return
        }
        let compoundId = DoseDueSlots.canonicalCompoundId(schedule.compoundId)
        let firstDose = DoseDueSlots.instant(ofLocalSecond: DoseDueSlots.timeOfDay(schedule, steps[0], zone: zone), onDay: firstDay, zone: zone)
        let own = doses.filter { dose in
            if dose.isLinked(to: schedule) { return true }
            return dose.isUnlinked && dose.takenAtEpochSec >= firstDose - 43_200
                && DoseDueSlots.canonicalCompoundId(dose.compoundId).equalsIgnoreCase(compoundId)
        }.sorted { $0.takenAtEpochSec < $1.takenAtEpochSec }
        // An edit can move the start past doses that were already logged. They still count.
        if let first = own.first { starts = [min(firstDay, first.day(zone))] }
        passWashouts()
        for dose in own { count(dose) }
    }

    /// Whether logged doses, and not the date, move this schedule to its next step.
    package static func waitsForDoses(_ schedule: DoseSchedule) -> Bool {
        schedule.stepAdvanceMode == .actualDoseAligned && schedule.steps.count > 1
    }

    /// How many days with a dose end a step: every day of it, or one for each interval that fits.
    static func dosesNeeded(_ step: TitrationStep) -> Int {
        let days = length(of: step)
        guard step.intervalHours > 24 else { return Int(days) }
        return max(1, Int((Double(days) * 24 / step.intervalHours).rounded(.down)))
    }

    /// `durationDays`, at least one. An unvalidated length saturates at about 10,000 years.
    private static func length(of step: TitrationStep) -> Int64 { Int64(max(1, min(step.durationDays, 3_650_000))) }

    // MARK: - Reading

    /// The step in force on `day`. Nil before the schedule starts.
    public func step(on day: PkLocalDate) -> TitrationStep? {
        day < firstDay || steps.isEmpty ? nil : steps[position(on: day)]
    }

    /// The step whose dose is taken on `day`, or next after it: a trial's baseline names the dose that follows.
    func dosingStep(on day: PkLocalDate) -> TitrationStep? {
        guard !steps.isEmpty else { return nil }
        let here = position(on: day)
        return steps[here...].first { $0.stepKind != .washout } ?? steps[..<here].last { $0.stepKind != .washout }
    }

    public func kind(on day: PkLocalDate) -> HorizonDayKind {
        PkHorizonEngine.dayKind(schedule: schedule, step: step(on: day), day: day, zone: zone)
    }

    /// The days step `position` covers. `last` is nil while nothing has ended it. Nil for a step not reached.
    public func days(ofStepAt position: Int) -> (first: PkLocalDate, last: PkLocalDate?)? {
        guard starts.indices.contains(position), steps.indices.contains(position) else { return nil }
        return (starts[position], position + 1 < starts.count ? starts[position + 1].plusDays(-1) : nil)
    }

    /// Day `day` of `of` dosing days, or of days off, for an on/off cycle.
    public func cycleDay(on day: PkLocalDate) -> (day: Int, of: Int)? {
        guard let on = schedule.cycleOnDays, on > 0, let off = schedule.cycleOffDays, off > 0 else { return nil }
        let delta = day.epochDay - PkHorizonEngine.cycleAnchor(of: schedule, zone: zone).epochDay
        guard delta >= 0 else { return nil }
        let place = Int(PkLocalDate.floorMod(delta, Int64(on) + Int64(off)))
        return place < on ? (place + 1, on) : (place - on + 1, off)
    }

    public func state(on day: PkLocalDate) -> ScheduleState? {
        guard day >= firstDay, !steps.isEmpty else { return nil }
        let here = position(on: day)
        let step = steps[here]
        let isLast = here == steps.count - 1
        let waits = Self.waitsForDoses(schedule) && step.stepKind != .washout && !isLast
        let needed = Self.dosesNeeded(step)
        let cycle = cycleDay(on: day)
        return ScheduleState(
            scheduleId: schedule.id, dayIso: day.description, kind: kind(on: day), stepIndex: step.stepIndex,
            stepLabel: step.shownLabel,
            amount: step.doseQuantity.amount, unit: step.doseQuantity.unit, stepNumber: here + 1, stepCount: steps.count,
            dosesLogged: waits ? (here == starts.count - 1 ? dosedDays : needed) : nil,
            dosesNeeded: waits ? needed : nil,
            lastDayIso: waits || isLast ? nil : days(ofStepAt: here)?.last?.description,
            cycleDay: cycle?.day, cycleLength: cycle?.of)
    }

    private func position(on day: PkLocalDate) -> Int { starts.lastIndex { $0 <= day } ?? 0 }

    // MARK: - Counting

    /// Counts a dose of the step in force on `day`, for a plan that supposes it will be taken. Days come in order, and a
    /// second dose on the same day counts once. Nothing happens on a schedule that goes by date.
    mutating func take(on day: PkLocalDate) {
        let here = position(on: day)
        guard Self.waitsForDoses(schedule), here == starts.count - 1, here < steps.count - 1, lastDosedDay != day else { return }
        lastDosedDay = day
        dosedDays += 1
        guard dosedDays >= Self.dosesNeeded(steps[here]) else { return }
        // The step keeps the rest of the day it was finished on.
        start(steps: 1, on: day.plusDays(1))
        passWashouts()
    }

    private mutating func count(_ dose: ScheduleDose) {
        let day = dose.day(zone)
        let here = position(on: day)
        guard here == starts.count - 1, let target = position(of: dose, from: here), target >= here else { return }
        if target > here { start(steps: target - here, on: day) }
        take(on: day)
    }

    /// The step `dose` is a dose of, seen from step `here`.
    private func position(of dose: ScheduleDose, from here: Int) -> Int? {
        let linked = dose.isLinked(to: schedule)
        if linked, let recorded = dose.stepIndex, let offered = steps.firstIndex(where: { $0.stepIndex == recorded }) {
            return offered
        }
        let amounts = [dose.quantity, dose.heldMg.map { DoseQuantity($0, .mg) }].compactMap { $0 }
        func isDose(of position: Int) -> Bool {
            steps[position].stepKind != .washout && amounts.contains { steps[position].doseQuantity.isSameAmount(as: $0) }
        }
        if isDose(of: here) { return here }
        return linked ? ((here + 1)..<steps.count).first(where: isDose) : nil
    }

    private mutating func start(steps count: Int, on day: PkLocalDate) {
        starts.append(contentsOf: repeatElement(day, count: count))
        dosedDays = 0
        lastDosedDay = nil
    }

    private mutating func passWashouts() {
        while starts.count < steps.count, steps[starts.count - 1].stepKind == .washout {
            start(steps: 1, on: starts[starts.count - 1].plusDays(Self.length(of: steps[starts.count - 1])))
        }
    }
}

extension ScheduleProgress {
    /// The logged doses `ScheduleProgress` counts for those of `schedules` that wait for their doses: every dose taken from
    /// one of their slots, and every dose of their compound since they started. Empty when none of them waits. `withPrefix` reads
    /// the doses whose ref starts with a text, and `taken` those between two moments, both included.
    static func titrationDoses(_ schedules: [DoseSchedule], withPrefix: (String) throws -> [DoseEvent],
                               taken: (Int64, Int64) throws -> [DoseEvent]) rethrows -> [DoseEvent] {
        let waiting = schedules.filter { $0.active && waitsForDoses($0) }
        // Early enough for every zone: `ScheduleProgress` leaves out what is from before the first dose.
        let starts = waiting.map { schedule in
            schedule.startDayIso.flatMap(PkLocalDate.init(iso:)).map { ($0.epochDay - 1) * PkHorizonEngine.daySeconds } ?? schedule.startEpochSec
        }
        guard let start = starts.min() else { return [] }
        let earliest = start.subtractingReportingOverflow(43_200)
        let compounds = Set(waiting.map { DoseDueSlots.canonicalCompoundId($0.compoundId).lowercasedUS })
        var found: [String: DoseEvent] = [:]
        for schedule in waiting {
            for dose in try withPrefix("sched:\(schedule.id):") { found[dose.id] = dose }
        }
        for dose in try taken(earliest.overflow ? .min : earliest.partialValue, .max)
        where compounds.contains(DoseDueSlots.canonicalCompoundId(dose.compoundId).lowercasedUS) {
            found[dose.id] = dose
        }
        return found.values.sorted { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }
    }
}

extension BiohackStore {
    /// `ScheduleProgress.titrationDoses` over the store.
    public func titrationDoses(_ schedules: [DoseSchedule]) throws -> [DoseEvent] {
        try ScheduleProgress.titrationDoses(schedules, withPrefix: { try dosesWithExternalRefPrefix($0) },
                                            taken: { try dosesForWindow(startEpochSec: $0, endEpochSec: $1) })
    }
}
