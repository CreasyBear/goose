import Foundation

public enum AdherenceDayState: Sendable, Hashable {
    /// Everything was taken, or what was not was skipped (`AdherenceCalendarDay.skippedCount`).
    case complete
    /// The day is over, and one of its doses was missed.
    case partial(taken: Int, due: Int)
    case missed(due: Int)
    /// Nothing was taken, and all of it was skipped.
    case skipped
    case cycleOff
    case cleanWashout
    case unscheduledExtra
    /// A dose of this day can still be taken. Today is this until its last dose is taken or skipped, however much has been taken.
    case futurePlanned
    case inactive

    public var code: String {
        switch self {
        case .complete: "COMPLETE"
        case .partial: "PARTIAL"
        case .missed: "MISSED"
        case .skipped: "SKIPPED"
        case .cycleOff: "CYCLE_OFF"
        case .cleanWashout: "CLEAN_WASHOUT"
        case .unscheduledExtra: "UNSCHEDULED_EXTRA"
        case .futurePlanned: "FUTURE_PLANNED"
        case .inactive: "INACTIVE"
        }
    }
}

/// One day of the calendar. `dueCount` doses were due. Of these `takenCount` were taken, `lateCount` of them late, `skippedCount`
/// were skipped, and `openCount` can still be taken. The rest were missed.
public struct AdherenceCalendarDay: Sendable, Hashable {
    public let dayIso: String
    public let state: AdherenceDayState
    public let dueCount: Int
    public let takenCount: Int
    public let lateCount: Int
    public let skippedCount: Int
    public let openCount: Int
    /// The doses of the day that were due on no day.
    public let unscheduledCount: Int
    /// What was logged by hand beside its due doses and fills none of them, each once (`DaySlot.loggedByHand`). Empty on a day with
    /// nothing due.
    public let loggedByHand: [NearDose]
    public let meanTimingDeltaMinutes: Double?
    public let sitesUsed: [InjectionSite]
    public let titrationStepUpLabel: String?

    public init(dayIso: String, state: AdherenceDayState, dueCount: Int, takenCount: Int,
                unscheduledCount: Int, meanTimingDeltaMinutes: Double? = nil,
                sitesUsed: [InjectionSite] = [], titrationStepUpLabel: String? = nil,
                lateCount: Int = 0, skippedCount: Int = 0, openCount: Int = 0, loggedByHand: [NearDose] = []) {
        self.dayIso = dayIso
        self.state = state
        self.dueCount = dueCount
        self.takenCount = takenCount
        self.unscheduledCount = unscheduledCount
        self.meanTimingDeltaMinutes = meanTimingDeltaMinutes
        self.sitesUsed = sitesUsed
        self.titrationStepUpLabel = titrationStepUpLabel
        self.lateCount = lateCount
        self.skippedCount = skippedCount
        self.openCount = openCount
        self.loggedByHand = loggedByHand
    }
}

/// The share of doses taken. Of one dose it is 0% or 100%, and of three it moves by a third with each, so a few have no share. Every answer has
/// both counts beside it, and a page with no share prints those: "2 of 3".
enum TakenShare {
    /// The fewest doses due that have a share.
    static let fewestDue = 4

    /// In percent. Nil below `fewestDue`.
    static func percent(taken: Int, due: Int) -> Double? {
        due >= fewestDue ? Double(taken) / Double(due) * 100 : nil
    }
}

public struct AdherenceScopeWindow: Sendable, Hashable, Codable {
    public let taken: Int
    public let due: Int
    public let fromDay: String
    public let toDay: String

    public init(taken: Int, due: Int, fromDay: String, toDay: String) {
        self.taken = taken
        self.due = due
        self.fromDay = fromDay
        self.toDay = toDay
    }

    public var percent: Double? { TakenShare.percent(taken: taken, due: due) }
    /// Doses were due in these days, and too few for a share. Not the same as none.
    public var isTooFew: Bool { due > 0 && percent == nil }

    private enum Written: String, CodingKey { case taken, due, fromDay, toDay, tooFew }

    /// With `"tooFew": true` when it is, so that no page takes a missing share for "no doses due" or puts another share in its place.
    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: Written.self)
        try c.encode(taken, forKey: .taken)
        try c.encode(due, forKey: .due)
        try c.encode(fromDay, forKey: .fromDay)
        try c.encode(toDay, forKey: .toDay)
        if isTooFew { try c.encode(true, forKey: .tooFew) }
    }
}

public struct AdherenceCalendarSummary: Sendable, Hashable {
    public let days: [AdherenceCalendarDay]
    public let adherence7dPct: Double?
    public let adherence28dPct: Double?
    public let adherence90dPct: Double?
    public let programAdherencePct: Double?
    /// The days each share is of, with both counts and whether they are too few (`TakenShare`). Nil when nobody said: the totals of the
    /// whole calendar are not those of its last 7 days.
    public let scope7d: AdherenceScopeWindow?
    public let scope28d: AdherenceScopeWindow?
    public let scope90d: AdherenceScopeWindow?
    public let scopeProgram: AdherenceScopeWindow?
    public let totalDueItems: Int
    public let totalTakenItems: Int
    public let completeDays: Int
    public let partialDays: Int
    public let missedDays: Int
    public let cycleOffDays: Int
    public let washoutDays: Int
    public let meanAbsTimingDeltaMinutes: Double?
    /// How many doses that mean is of.
    public let timedDoseCount: Int

    public init(days: [AdherenceCalendarDay], adherence7dPct: Double?, adherence28dPct: Double?,
                programAdherencePct: Double?, totalDueItems: Int, totalTakenItems: Int,
                completeDays: Int, partialDays: Int, missedDays: Int, cycleOffDays: Int,
                washoutDays: Int, meanAbsTimingDeltaMinutes: Double?,
                adherence90dPct: Double? = nil,
                scope7d: AdherenceScopeWindow? = nil,
                scope28d: AdherenceScopeWindow? = nil,
                scope90d: AdherenceScopeWindow? = nil,
                scopeProgram: AdherenceScopeWindow? = nil,
                timedDoseCount: Int = 0) {
        self.days = days
        self.adherence7dPct = adherence7dPct
        self.adherence28dPct = adherence28dPct
        self.adherence90dPct = adherence90dPct
        self.programAdherencePct = programAdherencePct
        self.scope7d = scope7d
        self.scope28d = scope28d
        self.scope90d = scope90d
        self.scopeProgram = scopeProgram
        self.totalDueItems = totalDueItems
        self.totalTakenItems = totalTakenItems
        self.completeDays = completeDays
        self.partialDays = partialDays
        self.missedDays = missedDays
        self.cycleOffDays = cycleOffDays
        self.washoutDays = washoutDays
        self.meanAbsTimingDeltaMinutes = meanAbsTimingDeltaMinutes
        self.timedDoseCount = timedDoseCount
    }
}

public enum AdherenceCalendarEvaluator {
    /// The days from `fromDayIso` to `toDayIso` in `zone`, and the share of doses taken, counted from what became of each slot
    /// (`DoseDueSlots.placed`), when enough were due for one (`TakenShare`). Off days, washouts and days to come are in no share. Neither is a dose that can still be taken: one
    /// of today counts once the day is over at 04:00 (PROGRAMS-030).
    ///
    /// `schedules` are all that run, because a dose of one program must not count for another of the same compound. `only`
    /// names the ones to count, for one program's own share. `doses` are those of `BiohackStore.slotDoses`, and
    /// `skippedSlotKeys` those of `DoseDueSlots.skippedSlotKeys`: a skipped dose was due, and was not taken.
    ///
    /// `nowEpochSec` is the moment it is read at. Leave it out only for a span that is over. A dose stamped later has not been
    /// taken, whoever wrote it.
    public static func evaluate(
        schedules: [DoseSchedule],
        doses allDoses: [DoseEvent],
        recoveries: [String: String] = [:],
        fromDayIso: String,
        toDayIso: String,
        todayIso: String,
        nowEpochSec: Int64? = nil,
        zone: PkZone,
        skippedSlotKeys: Set<String> = [],
        only: Set<String>? = nil
    ) throws -> AdherenceCalendarSummary {
        guard let fromDate = PkLocalDate(iso: fromDayIso),
              let toDate = PkLocalDate(iso: toDayIso),
              let todayDate = PkLocalDate(iso: todayIso),
              fromDate.epochDay <= toDate.epochDay else {
            throw PkInvalidArgument("Invalid AdherenceCalendar date range \(fromDayIso)..\(toDayIso)")
        }
        let doses = nowEpochSec.map { now in allDoses.filter { $0.takenAtEpochSec <= now } } ?? allDoses
        // A span that is over is read when its last dose can no longer be taken.
        let now = nowEpochSec ?? DoseDueSlots.logicalDayWindow(todayDate.plusDays(3), zone: zone).start
        let (placed, progress) = DoseDueSlots.placed(from: fromDate, to: toDate, nowSec: now, zone: zone, schedules: schedules,
                                                     doses: doses.map(DoseDueSlots.DoseEvidence.init))
        let counted = placed.filter { only?.contains($0.schedule.id) ?? true }
        let slotsByDay = Dictionary(grouping: counted, by: \.day)

        // The first dose of another step than the one before it.
        var stepUps: [PkLocalDate: String] = [:]
        for slots in Dictionary(grouping: counted, by: \.schedule.id).values.sorted(by: { $0[0].schedule.id < $1[0].schedule.id }) {
            for (before, slot) in zip(slots, slots.dropFirst()) where before.step.stepIndex != slot.step.stepIndex {
                stepUps[slot.day] = slot.step.shownLabel
            }
        }

        // The doses of each day, by the clock where they were taken. Of one program: its own, and those of its compounds that are
        // of no program.
        let fills = Dictionary(placed.compactMap { slot in slot.filledBy.flatMap { dose in dose.id.map { ($0, slot.schedule.id) } } }, uniquingKeysWith: { one, _ in one })
        let running = schedules.filter { $0.active && only?.contains($0.id) ?? true }
        let compounds = Set(running.map { DoseDueSlots.canonicalCompoundId($0.compoundId).lowercasedUS })
        let ownDoses = only.map { ids in
            doses.filter { dose in
                fills[dose.id].map(ids.contains) ?? compounds.contains(DoseDueSlots.canonicalCompoundId(dose.compoundId).lowercasedUS)
            }
        } ?? doses
        let dosesByDay = Dictionary(grouping: ownDoses) { DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)) }

        var calendarDays: [AdherenceCalendarDay] = []
        var completeDays = 0, partialDays = 0, missedDays = 0, cycleOffDays = 0, washoutDays = 0
        var allDeltas: [Double] = []

        for epochDay in fromDate.epochDay...toDate.epochDay {
            let day = PkLocalDate(epochDay: epochDay)
            let slots = slotsByDay[day] ?? [], logs = dosesByDay[day] ?? []
            var counts: [SlotResult: Int] = [:]
            for slot in slots {
                counts[DoseDueSlots.result(of: slot, nowSec: now, skippedSlotKeys: skippedSlotKeys, zone: zone), default: 0] += 1
            }
            func count(_ results: SlotResult...) -> Int { results.reduce(0) { $0 + counts[$1, default: 0] } }
            let due = slots.count, taken = count(.taken, .takenLate), open = count(.comingUp, .due), missed = count(.missed)
            // A dose that filled the slot of another day changes no mark here.
            let extra = logs.filter { fills[$0.id] == nil }.count
            let deltas = slots.compactMap { DoseDueSlots.minutesOff($0, zone: zone).map(abs) }
            allDeltas += deltas
            // Two slots of one compound name the same dose.
            var named = Set<String>()
            let byHand = slots.flatMap(\.loggedByHand).filter { named.insert($0.doseId).inserted }
                .sorted { ($0.takenAtSec, $0.doseId) < ($1.takenAtSec, $1.doseId) }

            let state: AdherenceDayState
            if due == 0 {
                let kinds = running.compactMap { schedule -> HorizonDayKind? in
                    guard let run = progress[schedule.id], day >= run.firstDay else { return nil }
                    if let last = PkHorizonEngine.lastDay(of: schedule, zone: zone), day > last { return nil }
                    return run.kind(on: day)
                }
                if extra > 0 { state = .unscheduledExtra }
                else if kinds.contains(.washout) { state = .cleanWashout; washoutDays += 1 }
                else if kinds.contains(.cycleOff) { state = .cycleOff; cycleOffDays += 1 }
                else { state = .inactive }
            } else if taken == due {
                state = .complete
                if day <= todayDate { completeDays += 1 }
            } else if open > 0 || day > todayDate {
                state = .futurePlanned
            } else if missed == 0 {
                state = taken > 0 ? .complete : .skipped
            } else if taken > 0 {
                state = .partial(taken: taken, due: due)
                partialDays += 1
            } else {
                state = .missed(due: due)
                missedDays += 1
            }

            calendarDays.append(AdherenceCalendarDay(
                dayIso: day.description, state: state, dueCount: due, takenCount: taken, unscheduledCount: extra,
                meanTimingDeltaMinutes: deltas.isEmpty ? nil : deltas.reduce(0.0, +) / Double(deltas.count),
                sitesUsed: logs.compactMap(\.injectionSite), titrationStepUpLabel: stepUps[day],
                lateCount: count(.takenLate), skippedCount: count(.skipped), openCount: open, loggedByHand: byHand))
        }

        let first = fromDate.epochDay
        /// The share over the last `count` days, or over all of them.
        func scope(last count: Int64?) -> AdherenceScopeWindow {
            let to = min(toDate.epochDay, todayDate.epochDay)
            let from = count.map { max(first, todayDate.epochDay - $0 + 1) } ?? first
            let days = from <= to ? calendarDays[Int(from - first)...Int(to - first)] : []
            let due = days.reduce(0) { $0 + $1.dueCount - $1.openCount }, taken = days.reduce(0) { $0 + $1.takenCount }
            return AdherenceScopeWindow(taken: taken, due: due, fromDay: PkLocalDate(epochDay: min(from, to)).description,
                                        toDay: PkLocalDate(epochDay: to).description)
        }
        let week = scope(last: 7), month = scope(last: 28), quarter = scope(last: 90), all = scope(last: nil)
        return AdherenceCalendarSummary(
            days: calendarDays, adherence7dPct: week.percent, adherence28dPct: month.percent, programAdherencePct: all.percent,
            totalDueItems: all.due, totalTakenItems: all.taken, completeDays: completeDays, partialDays: partialDays,
            missedDays: missedDays, cycleOffDays: cycleOffDays, washoutDays: washoutDays,
            meanAbsTimingDeltaMinutes: allDeltas.isEmpty ? nil : allDeltas.reduce(0.0, +) / Double(allDeltas.count),
            adherence90dPct: quarter.percent, scope7d: week, scope28d: month, scope90d: quarter, scopeProgram: all,
            timedDoseCount: allDeltas.count)
    }
}
