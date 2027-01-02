import Foundation

/// How one program stands: the one answer behind the Programs page, a program's own page and the program form, on both phones
/// (`BiohackStore.programOverview`). A schedule that belongs to no program is one of these too, with `isProgram` false.
///
/// Nothing here is worked out twice: the days and the doses are `DoseDueSlots`, the steps `ScheduleProgress`, the share taken
/// `AdherenceCalendarEvaluator`, the last day `PkHorizonEngine`.
public struct ProgramOverview: Codable, Sendable, Hashable {
    /// Where the program is in its life. A program is `ended` once its last day is past, and from the moment it was ended by hand
    /// (`BiohackStore.endProgram`), which writes the day on the program's row. A schedule that belongs to no program has no row to
    /// write it on, so one that is ended before its first dose reads `paused` until that day is past.
    public enum Stands: String, Codable, Sendable, CaseIterable { case running, startsLater, paused, ended }

    /// Why the step it is on has not moved on, as far as the journal can say.
    public enum StepState: String, Codable, Sendable, CaseIterable {
        /// Its doses were taken on their days.
        case onTime
        /// A dose of it was missed; `stepStateDayIso` is that day.
        case missed
        /// A dose of it was skipped; `stepStateDayIso` is that day.
        case skipped
        /// A dose was taken on another day than the plan had it, so the step moved with it.
        case moved
        /// It is the last step: nothing moves after it.
        case last
    }

    /// What the form may not change about this program, because the doses it holds are not all of one shape.
    public enum FormLimit: String, Codable, Sendable, CaseIterable {
        case interval, stepTimes, stepIntervals, stepsInCycle, trialParts
    }

    /// One dose of the program: the step it is on now.
    public struct Dose: Codable, Sendable, Hashable {
        public let scheduleId: String
        public let compoundId: String
        public let compoundName: String
        public let amount: Double
        public let unit: DoseUnit
        public let route: Route
    }

    /// How often its doses fall: by hours, by the days of the week they land on, or by a cycle of days on and off.
    public struct HowOften: Codable, Sendable, Hashable {
        public let intervalHours: Double?
        /// 1 is Monday. Only for a program whose doses fall on the same weekdays every week.
        public let weekdays: [Int]?
        public let cycleOnDays: Int?
        public let cycleOffDays: Int?
        /// Which day of the cycle today is, from 1. Nil outside a cycle.
        public let cycleDay: Int?
    }

    /// One step of a titration.
    public struct Step: Codable, Sendable, Hashable {
        /// From 1, as the form counts them.
        public let number: Int
        public let amount: Double
        public let unit: DoseUnit
        /// The days with a dose the step asks for before it is over (`ScheduleProgress.dosesNeeded`).
        public let doses: Int
        /// How many of those days the journal has a dose of this step on.
        public let logged: Int
        public let isNow: Bool
    }

    /// One part of a trial: its name and the days it runs.
    public struct TrialPart: Codable, Sendable, Hashable {
        public let name: String
        public let days: Int
        public let fromDayIso: String
        public let toDayIso: String
    }

    public let id: String
    public let title: String
    /// False for a schedule that belongs to no program. `id` is then the schedule's own.
    public let isProgram: Bool
    public let stands: Stands
    /// Its first dose, taken or not.
    public let firstDoseAtEpochSec: Int64?
    public let startedDayIso: String
    /// The last day it has doses on. Nil while it has no end.
    public let lastDayIso: String?
    public let doses: [Dose]
    public let howOften: HowOften
    /// The minutes after midnight its doses fall at, in order, without repeats.
    public let timesMinutes: [Int]
    public let nextAtEpochSec: Int64?
    public let thenAtEpochSec: Int64?
    /// What was taken of what was due in the last 28 days, and since it started. `due` is 0 when nothing was due in them.
    public let taken28: AdherenceScopeWindow
    public let takenSoFar: AdherenceScopeWindow
    /// The days since it started on which a dose was due and none was taken.
    public let missedDays: Int
    public let steps: [Step]
    public let stepState: StepState
    public let stepStateDayIso: String?
    /// First scheduled dose of the following step if the remaining doses are taken as planned.
    public let nextStepDayIso: String?
    public let formLimit: FormLimit?
    public let trialParts: [TrialPart]
}

public extension BiohackStore {
    /// How every program stands at `nowEpochSec`, and every schedule that belongs to none, in the order the pages list them: running
    /// first, then the ones that start later, the paused and the ended, each by its first day.
    ///
    /// A program that was paused does not say since when: nothing in the journal stores that day, and `updatedAt` is the moment of any
    /// change, not of the pause.
    func programOverview(nowEpochSec: Int64, zone: PkZone) throws -> [ProgramOverview] {
        let today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        let schedules = try readableSchedules().schedules
        let programs = try listPrograms(activeOnly: false)
        let skipped = DoseDueSlots.skippedSlotKeys(try listFoodSuppressions(), schedules: schedules, zone: zone)
        // The doses a step counts by, and those of the days the share is of.
        let logged = try slotDoses(schedules, from: today.plusDays(-400), to: today, nowSec: nowEpochSec, zone: zone)
            + titrationDoses(schedules).filter { $0.takenAtEpochSec <= nowEpochSec }
        var seen = Set<String>()
        let doses = logged.filter { seen.insert($0.id).inserted }
        // The same doses in the two shapes the engines read them in.
        let evidence = doses.map(DoseDueSlots.DoseEvidence.init)
        let stepDoses = doses.map(ScheduleDose.init)

        var out: [ProgramOverview] = []
        var grouped: [String: [DoseSchedule]] = [:]
        for schedule in schedules { grouped[schedule.programId ?? schedule.id, default: []].append(schedule) }
        for (key, group) in grouped {
            let program = programs.first { $0.id == key }
            let sorted = group.sorted { $0.id < $1.id }
            guard let first = sorted.first else { continue }
            let runs = sorted.map { ScheduleProgress(schedule: $0, doses: stepDoses, zone: zone) }
            let started = runs.map(\.firstDay).min() ?? today
            let lastDay = sorted.compactMap { PkHorizonEngine.lastDay(of: $0, zone: zone) }.max()
            let allEnd = sorted.allSatisfy { PkHorizonEngine.lastDay(of: $0, zone: zone) != nil }

            // Its doses, by the step each is on today, and when the next two fall.
            var times: [Int] = [], nexts: [Int64] = []
            var byStep: [ProgramOverview.Dose] = []
            for (schedule, run) in zip(sorted, runs) {
                let step = run.dosingStep(on: max(today, run.firstDay)) ?? run.steps[0]
                byStep.append(ProgramOverview.Dose(
                    scheduleId: schedule.id, compoundId: DoseDueSlots.canonicalCompoundId(schedule.compoundId),
                    compoundName: try compoundName(schedule.compoundId), amount: step.doseQuantity.amount,
                    unit: step.doseQuantity.unit, route: step.route ?? schedule.route))
                for one in run.steps {
                    let minute = Int(DoseDueSlots.timeOfDay(schedule, one, zone: zone) / 60)
                    if !times.contains(minute) { times.append(minute) }
                }
                nexts += DoseDueSlots.times(of: schedule, doses: stepDoses, from: today, to: today.plusDays(400), zone: zone)
                    .map(\.atSec).filter { $0 > nowEpochSec }.prefix(2)
            }
            nexts.sort()

            // Where it is in its life. A program that was ended says the day it ended on (`BiohackStore.endProgram`); one that
            // simply ran out is over once its last day is past. Paused comes after both: a program that is over is not waiting.
            let endedDay = program?.endDayIso.flatMap { PkLocalDate(iso: $0) }
            let stands: ProgramOverview.Stands
            if allEnd, let lastDay, lastDay < today { stands = .ended }
            else if let endedDay, endedDay <= max(today, started), nexts.isEmpty { stands = .ended }
            else if sorted.allSatisfy({ !$0.active }) { stands = .paused }
            else if started > today { stands = .startsLater }
            else { stands = .running }

            let firstDose = DoseDueSlots.times(of: first, doses: stepDoses, from: started, to: started.plusDays(400), zone: zone).first?.atSec

            // What was taken of what was due: the one counter, over this program's own schedules.
            let only = Set(sorted.map(\.id))
            // A program that starts later is counted over today alone: there are no days of it to count yet.
            func share(from: PkLocalDate) throws -> AdherenceCalendarSummary {
                try AdherenceCalendarEvaluator.evaluate(
                    schedules: schedules, doses: doses, fromDayIso: min(max(from, started), today).description,
                    toDayIso: today.description,
                    todayIso: today.description, nowEpochSec: nowEpochSec, zone: zone, skippedSlotKeys: skipped, only: only)
            }
            /// The share the counter gives for the days it was asked about, by its own totals when it names no window.
            func window(_ summary: AdherenceCalendarSummary, from: PkLocalDate) -> AdherenceScopeWindow {
                summary.scopeProgram ?? AdherenceScopeWindow(taken: summary.totalTakenItems, due: summary.totalDueItems,
                                                             fromDay: min(max(from, started), today).description,
                                                             toDay: today.description)
            }
            let last28 = try share(from: today.plusDays(-27)), whole = try share(from: started)

            // The steps of the first schedule: a program whose doses step together steps with it.
            let run = runs[0]
            let position = run.steps.firstIndex { $0.stepIndex == (run.dosingStep(on: today)?.stepIndex ?? -1) } ?? 0
            // A step is counted in days with a dose, as `ScheduleProgress` counts them, so what was logged is counted in days too.
            var daysOfStep: [Int: Set<Int64>] = [:]
            for dose in evidence where dose.scheduleId == first.id {
                daysOfStep[dose.stepIndex ?? -1, default: []]
                    .insert(DoseDueSlots.logicalDay(nowSec: dose.takenAtSec, zone: zone).epochDay)
            }
            let progress = run.state(on: today)
            let steps = run.steps.enumerated().map { index, step in
                ProgramOverview.Step(
                    number: index + 1, amount: step.doseQuantity.amount, unit: step.doseQuantity.unit,
                    doses: ScheduleProgress.dosesNeeded(step),
                    logged: (index == position ? progress?.dosesLogged : nil) ?? daysOfStep[step.stepIndex]?.count ?? 0,
                    isNow: index == position)
            }

            // Why the step has not moved: what became of its own days, by the one answer for a slot.
            let ofStep = DoseDueSlots.days(from: min(run.days(ofStepAt: position)?.first ?? started, today), to: today,
                                           nowSec: nowEpochSec, zone: zone, schedules: schedules, doses: evidence,
                                           skippedSlotKeys: skipped).filter { only.contains($0.scheduleId) }
            var state = ProgramOverview.StepState.onTime
            var stateDay: String?
            if position == run.steps.count - 1 { state = .last }
            if let missed = ofStep.last(where: { $0.result == .missed }) { (state, stateDay) = (.missed, missed.dayIso) }
            else if let skippedDay = ofStep.last(where: { $0.result == .skipped }) { (state, stateDay) = (.skipped, skippedDay.dayIso) }
            else if ofStep.contains(where: { $0.result == .takenLate }), first.stepAdvanceMode == .actualDoseAligned {
                (state, stateDay) = (.moved, ofStep.last { $0.result == .takenLate }?.dayIso)
            }

            // A waiting step has no end date yet. Walk its actual slots (including cycle breaks
            // and the source zone), advancing a copy only on days with a planned dose.
            func nextStepDay() -> String? {
                guard state == .onTime, stands == .running, sorted.count == 1,
                      position + 1 < steps.count, steps[position].logged < steps[position].doses else { return nil }
                let next = run.steps[position + 1]
                var walk = SlotWalk(run, from: today)
                let through = today.plusDays(400)
                while let slot = walk.next(through: through) {
                    if skipped.contains(slot.key) { continue }
                    if slot.step.stepIndex == next.stepIndex { return slot.day.description }
                    if slot.day == today, ofStep.contains(where: {
                        $0.dayIso == today.description && ($0.result == .taken || $0.result == .takenLate)
                    }) { continue }
                    walk.take(slot)
                }
                return nil
            }

            // What the form may not change: the doses do not share one shape.
            var limit: ProgramOverview.FormLimit?
            if Set(sorted.flatMap { $0.steps.map(\.intervalHours) }).count > 1 { limit = .stepIntervals }
            else if times.count > 1 { limit = .stepTimes }
            else if Set(sorted.map { "\($0.cycleOnDays ?? -1):\($0.cycleOffDays ?? -1)" }).count > 1 { limit = .stepsInCycle }
            else if sorted.contains(where: { $0.steps.contains { $0.stepKind == .washout } }) { limit = .trialParts }
            else if Set(sorted.map(\.steps.count)).count > 1 { limit = .interval }

            // A trial's parts: each run of days of one kind, in order.
            var parts: [ProgramOverview.TrialPart] = []
            if first.trialId != nil || first.steps.contains(where: { $0.stepKind == .washout }) {
                for (index, step) in run.steps.enumerated() {
                    guard let span = run.days(ofStepAt: index) else { continue }
                    let ends = span.last ?? span.first.plusDays(Int64(max(1, step.durationDays)) - 1)
                    parts.append(ProgramOverview.TrialPart(
                        name: step.stepKind == .washout ? "Washout" : step.shownLabel, days: step.durationDays,
                        fromDayIso: span.first.description, toDayIso: ends.description))
                }
            }

            out.append(ProgramOverview(
                id: key, title: try program?.title ?? compoundName(first.compoundId), isProgram: program != nil, stands: stands,
                firstDoseAtEpochSec: firstDose, startedDayIso: started.description, lastDayIso: lastDay?.description,
                doses: byStep,
                howOften: ProgramOverview.HowOften(
                    intervalHours: Set(sorted.flatMap { $0.steps.map(\.intervalHours) }).count == 1 ? first.steps[0].intervalHours : nil,
                    weekdays: nil, cycleOnDays: first.cycleOnDays, cycleOffDays: first.cycleOffDays,
                    cycleDay: first.cycleOnDays.flatMap { on in
                        let off = first.cycleOffDays ?? 0
                        let anchor = first.cycleAnchorDayIso.flatMap(PkLocalDate.init(iso:)) ?? started
                        guard on + off > 0, today >= anchor else { return nil }
                        return Int(PkLocalDate.floorMod(today.epochDay - anchor.epochDay, Int64(on + off))) + 1
                    }),
                timesMinutes: times.sorted(), nextAtEpochSec: nexts.first, thenAtEpochSec: nexts.dropFirst().first,
                taken28: window(last28, from: today.plusDays(-27)), takenSoFar: window(whole, from: started),
                missedDays: whole.missedDays,
                steps: steps, stepState: state, stepStateDayIso: stateDay, nextStepDayIso: nextStepDay(), formLimit: limit, trialParts: parts))
        }
        return out.sorted {
            let order: [ProgramOverview.Stands: Int] = [.running: 0, .startsLater: 1, .paused: 2, .ended: 3]
            return (order[$0.stands] ?? 4, $0.startedDayIso, $0.id) < (order[$1.stands] ?? 4, $1.startedDayIso, $1.id)
        }
    }
}
