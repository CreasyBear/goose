import Foundation

/// Where a scheduled dose stands against the clock.
public enum DoseSlotPhase: String, Codable, Sendable, Hashable, CaseIterable {
    /// Its time has not come. It can be taken early, but it is not due.
    case comingUp = "COMING_UP"
    case due = "DUE"
    /// It has waited `DoseDueSlots.overdueAfterSec`.
    case overdue = "OVERDUE"
}

/// How many of the day's open doses are due now and how many are still to come. This is the one count a screen shows: a dose
/// set for 21:30 is not due at 21:00.
public struct DueCounts: Sendable, Hashable, Codable {
    /// Its time has come. The overdue ones are among them, and so is one whose reminder is snoozed.
    public let due: Int
    /// The part of `due` that is overdue.
    public let overdue: Int
    public let comingUp: Int

    public init(_ phases: [DoseSlotPhase]) {
        comingUp = phases.filter { $0 == .comingUp }.count
        overdue = phases.filter { $0 == .overdue }.count
        due = phases.count - comingUp
    }
}

/// What already stands against storing a dose for one slot (`DoseDueSlots.standing`).
public enum SlotStanding: Sendable, Hashable {
    case open
    /// This dose fills it: it was taken from the slot, or logged by hand in the same amount. The id is empty when the evidence
    /// the question was asked over has none.
    case filled(doseId: String)
    /// The wearer said that this dose was not taken.
    case skipped
    /// No active schedule has this slot: it was deleted, paused or changed since, or the day is one with no dose.
    case noSlot
}

/// A vial or pen that can give a dose (`DoseDueSlots.usableLots`): what the dose takes from it, and all that tells it apart from
/// another one of the same compound. No screen can offer it without its strength, because they come together.
public struct DueDoseLot: Sendable, Hashable, Codable {
    public let lotId: String
    public let presetId: String?
    public let label: String
    /// What the dose takes and what is there, both in `unitLabel`.
    public let drawAmount: Double
    public let remainingAmount: Double
    public let unitLabel: String
    /// The same draw on a U-100 syringe, its volume, and the strength both come from. Nil when the vial's strength is not known.
    public let u100Units: Double?
    public let milliliters: Double?
    /// The strength of a vial in mg. Nil for one in IU, whose strength only `strength` can say.
    public let concentrationMgPerMl: Double?
    public let strength: VialStrength?
    /// The day it was mixed, and the last day it can be used. Nil when the vial does not say.
    public let mixedDayIso: String?
    public let useByIso: String?
    /// The day it was closed, for a vial that was open when the dose was taken and is closed now. It stands after the open ones
    /// and is never picked by itself.
    public let closedDayIso: String?
    /// The doses left in it and what stops them. Nil until `LotSupplyEvaluator.counting` has looked, and for a closed vial.
    public internal(set) var dosesLeft: DosesLeft?

    public init(lotId: String, presetId: String?, label: String, drawAmount: Double, remainingAmount: Double, unitLabel: String,
                u100Units: Double?, milliliters: Double? = nil, strength: VialStrength? = nil, mixedDayIso: String? = nil,
                useByIso: String? = nil, closedDayIso: String? = nil, dosesLeft: DosesLeft? = nil) {
        self.lotId = lotId
        self.presetId = presetId
        self.label = label
        self.drawAmount = drawAmount
        self.remainingAmount = remainingAmount
        self.unitLabel = unitLabel
        self.u100Units = u100Units
        self.milliliters = milliliters
        concentrationMgPerMl = strength?.mgPerMl
        self.strength = strength
        self.mixedDayIso = mixedDayIso
        self.useByIso = useByIso
        self.closedDayIso = closedDayIso
        self.dosesLeft = dosesLeft
    }

    /// The draw with the vial and the strength it belongs to. Nil when the vial's strength is not known.
    public var draw: PendingSyringeDraw? {
        guard let u100Units, let milliliters, let strength else { return nil }
        return PendingSyringeDraw(units: u100Units, milliliters: milliliters, strength: strength, lotId: lotId, lotLabel: label)
    }

    /// What a screen that showed this vial passes on when the dose is taken.
    public var decision: IntakeLotDecision { .confirmed(lotId: lotId, presetId: presetId, source: .acceptedSuggestion) }
}

/// A dose that the wearer logged by hand and that fills no slot, beside a due dose of the same compound. Every answer about a due
/// dose lists them (`loggedByHand`), so that no page says only "missed" when some of it was taken. One of them may have been the
/// dose that was due: that is the one the card asks about (`DueDose.nearDose`).
public struct NearDose: Sendable, Hashable, Codable {
    public let doseId: String
    public let takenAtSec: Int64
    /// Nil when the amount was not recorded.
    public let amount: Double?
    public let unit: DoseUnit?
}

/// One scheduled dose due on the logical day, under the slot key the in-app logger confirms it with (Android `DueDose`).
public struct DueDose: Sendable, Hashable {
    public let scheduleId: String
    public let compoundId: String
    /// What a person reads (`BiohackStore.compoundName`), and never the id.
    public let compoundName: String
    public let quantity: DoseQuantity
    public let route: Route
    public let formulation: Formulation
    /// The titration step's label, or its quantity when the label is blank.
    public let stepLabel: String
    public let slotKey: String
    /// Today's scheduled time; the dose waits for it even when the interval has already elapsed.
    public let dueAtSec: Int64
    /// The slot already holds a dose, so another tap could only be deduplicated away.
    public let alreadyLogged: Bool
    public let sameCompoundTakenTodayMg: Double?
    /// The compound resolved to a catalog or custom spec. Unknown compounds are never one-tap takeable.
    public let spec: PkCompoundSpec?
    public let programId: String?
    public let stackRecipeId: String?
    public let stepIndex: Int
    public let recommendedSite: InjectionSite?
    /// The open vials that can give this dose, the one to use first on top. Empty for a dose that is not injected.
    public let usableLots: [DueDoseLot]
    /// A dose of another amount, logged by hand near its time, that may have been this one. The card asks once, "Was this the dose
    /// that was due?", and gives the answer to `IntakeCommit.answerNearDose`. Nil when there is none, and once it was answered.
    public let nearDose: NearDose?
    /// What the wearer has logged of this compound by hand, in the order of time, for the card to say before a Take. The same list
    /// as `DaySlot.loggedByHand`.
    public let loggedByHand: [NearDose]
    /// When the reminder for this dose comes again, while it is put off. It is only a note: a snoozed dose is as due as any other.
    /// Nil for a dose whose time has not come.
    public internal(set) var snoozedUntilSec: Int64?
    /// More than a day lies between this dose and the next, so it can be offered on the two days after its own.
    public let isMultiDay: Bool
    /// The vial to show on the card, with its draw, and to pass to `IntakeCommit.takeDue`. Nil when there is none, and when
    /// there is more than one: then the wearer picks from `usableLots`.
    public var drawLot: DueDoseLot? { DoseDueSlots.drawLot(among: usableLots) }

    public init(scheduleId: String, compoundId: String, compoundName: String, quantity: DoseQuantity, route: Route,
                formulation: Formulation, stepLabel: String, slotKey: String, dueAtSec: Int64, alreadyLogged: Bool,
                sameCompoundTakenTodayMg: Double?, spec: PkCompoundSpec?,
                programId: String? = nil, stackRecipeId: String? = nil, stepIndex: Int = 0,
                recommendedSite: InjectionSite? = nil, usableLots: [DueDoseLot] = [], nearDose: NearDose? = nil,
                loggedByHand: [NearDose] = [], snoozedUntilSec: Int64? = nil, isMultiDay: Bool = false) {
        self.scheduleId = scheduleId
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.quantity = quantity
        self.route = route
        self.formulation = formulation
        self.stepLabel = stepLabel
        self.slotKey = slotKey
        self.dueAtSec = dueAtSec
        self.alreadyLogged = alreadyLogged
        self.sameCompoundTakenTodayMg = sameCompoundTakenTodayMg
        self.spec = spec
        self.programId = programId
        self.stackRecipeId = stackRecipeId
        self.stepIndex = stepIndex
        self.recommendedSite = recommendedSite
        self.usableLots = usableLots
        self.nearDose = nearDose
        self.loggedByHand = loggedByHand
        self.snoozedUntilSec = snoozedUntilSec
        self.isMultiDay = isMultiDay
    }

    public var isTakeable: Bool { spec != nil && !alreadyLogged }

    /// "Overdue" only once the dose has waited `DoseDueSlots.overdueAfterSec`, so a reminder that lands on time says "Due".
    public func isOverdue(nowSec: Int64) -> Bool { phase(nowSec: nowSec) == .overdue }

    public func phase(nowSec: Int64) -> DoseSlotPhase { DoseDueSlots.phase(dueAtSec: dueAtSec, nowSec: nowSec) }
}

/// The due doses that one Take covers: those of a program or a recipe, or one dose by itself (`DoseDueSlots.groupedDueStacks`).
public struct DueStackGroup: Sendable, Hashable {
    public let id: String
    public let title: String
    public let dayIso: String
    public let dueAtSec: Int64
    public let programId: String?
    public let stackRecipeId: String?
    public let doses: [DueDose]
    public let recommendedSitesByScheduleId: [String: InjectionSite]

    public init(id: String, title: String, dayIso: String, dueAtSec: Int64,
                programId: String? = nil, stackRecipeId: String? = nil,
                doses: [DueDose], recommendedSitesByScheduleId: [String: InjectionSite] = [:]) {
        self.id = id
        self.title = title
        self.dayIso = dayIso
        self.dueAtSec = dueAtSec
        self.programId = programId
        self.stackRecipeId = stackRecipeId
        self.doses = doses
        self.recommendedSitesByScheduleId = recommendedSitesByScheduleId
    }

    public var takeableDoses: [DueDose] { doses.filter(\.isTakeable) }
    public var isTakeable: Bool { !takeableDoses.isEmpty }
    public func isOverdue(nowSec: Int64) -> Bool { phase(nowSec: nowSec) == .overdue }

    public func phase(nowSec: Int64) -> DoseSlotPhase { DoseDueSlots.phase(dueAtSec: dueAtSec, nowSec: nowSec) }

    /// The same group with only `kept`, due when the first of them is. Nil when none are kept.
    func keeping(_ kept: [DueDose]) -> DueStackGroup? {
        guard let dueAt = kept.map(\.dueAtSec).min() else { return nil }
        let ids = Set(kept.map(\.scheduleId))
        return DueStackGroup(id: id, title: title, dayIso: dayIso, dueAtSec: dueAt, programId: programId, stackRecipeId: stackRecipeId,
                             doses: kept, recommendedSitesByScheduleId: recommendedSitesByScheduleId.filter { ids.contains($0.key) })
    }
}

/// The soonest schedule that is not yet due, for the quiet state.
public struct UpcomingDose: Sendable, Hashable {
    public let scheduleId: String
    public let compoundId: String
    public let compoundName: String
    public let quantity: DoseQuantity
    /// When it comes due, for an absolute "Next 09:00" rather than a countdown that cannot refresh.
    public let atSec: Int64
}

/// What the dose-due surfaces (widgets, intents) show at one instant (Android `DoseDueState`).
public struct DoseDueState: Sendable, Hashable {
    /// The logical day (`yyyy-MM-dd`, 04:00 rollover) the slot keys belong to.
    public let dayIso: String
    /// The day's open slots: not taken and not skipped. Empty means that nothing is due. A snoozed one is among them, with
    /// `DueDose.snoozedUntilSec`. Some are still to come (`DueDose.phase`), so a screen that says "due" reads `split` for the
    /// doses and `counts` for how many.
    public let due: [DueDose]
    /// The dose to be reminded of next: the earliest one that nobody has taken or skipped. While a dose is late and can still be taken, it
    /// is this one, and never a later dose of another schedule. A page that lists `due` leaves it out when it is in that list.
    public let next: UpcomingDose?
    /// The earliest end of a snooze on one of `due`.
    public let snoozedUntilSec: Int64?
    /// When the due set next changes on its own (an interval elapsing, today's time arriving, overdue, a snooze ending, a slot
    /// closing untaken).
    public let wakeAtSec: Int64?
    let confirmedScheduleIds: Set<String>
    public let dueGroups: [DueStackGroup]
    /// The schedules that cannot be read. A dose of theirs may be due and is not in `due`, so a page that shows this list says so,
    /// also when the list is empty.
    public let unreadable: [String]

    public init(dayIso: String, due: [DueDose], next: UpcomingDose?, snoozedUntilSec: Int64?,
                wakeAtSec: Int64?, confirmedScheduleIds: Set<String>, dueGroups: [DueStackGroup] = [], unreadable: [String] = []) {
        self.dayIso = dayIso
        self.due = due
        self.next = next
        self.snoozedUntilSec = snoozedUntilSec
        self.wakeAtSec = wakeAtSec
        self.confirmedScheduleIds = confirmedScheduleIds
        self.dueGroups = dueGroups
        self.unreadable = unreadable
    }

    /// The same list, with the end of each snooze beside its dose. `snoozes` are by slot key, as `DoseSnoozes.holding` gives them.
    /// One counts only for a dose that is due by now.
    func snoozed(by snoozes: [String: Int64], nowSec: Int64) -> DoseDueState {
        func noted(_ dose: DueDose) -> DueDose {
            var noted = dose
            if let until = snoozes[dose.slotKey], until > nowSec, dose.dueAtSec <= nowSec {
                noted.snoozedUntilSec = until
            } else {
                noted.snoozedUntilSec = nil
            }
            return noted
        }
        let all = due.map(noted)
        let ends = all.compactMap(\.snoozedUntilSec)
        return DoseDueState(
            dayIso: dayIso, due: all, next: next, snoozedUntilSec: ends.min(), wakeAtSec: (ends + [wakeAtSec].compactMap { $0 }).min(),
            confirmedScheduleIds: confirmedScheduleIds, dueGroups: dueGroups.map { group in
                DueStackGroup(id: group.id, title: group.title, dayIso: group.dayIso, dueAtSec: group.dueAtSec, programId: group.programId,
                              stackRecipeId: group.stackRecipeId, doses: group.doses.map(noted),
                              recommendedSitesByScheduleId: group.recommendedSitesByScheduleId)
            }, unreadable: unreadable)
    }

    /// The one dose a single tap outside the app may log. Nil when none or several are due, its compound is unknown, or its slot is
    /// already confirmed: the honest floor opens the logger instead of guessing. Nil for one that is injected: its vial is chosen
    /// in the app (`dose-entry.md`, "Outside the app").
    public var takeable: DueDose? {
        guard due.count == 1, let only = due.first, only.isTakeable, !GooseFormatter.isInjected(only.route) else { return nil }
        return only
    }

    public var takeableGroups: [DueStackGroup] {
        dueGroups.filter(\.isTakeable)
    }

    public func counts(nowSec: Int64) -> DueCounts { DueCounts(due.map { $0.phase(nowSec: nowSec) }) }

    /// `dueGroups` as they stand at `nowSec`: what is due now, and what is coming up. A group with both is in each list
    /// with its own doses, so "Take all" at 09:00 does not reach a dose set for 21:00.
    public func split(nowSec: Int64) -> (now: [DueStackGroup], comingUp: [DueStackGroup]) {
        (dueGroups.compactMap { g in g.keeping(g.doses.filter { $0.phase(nowSec: nowSec) != .comingUp }) },
         dueGroups.compactMap { g in g.keeping(g.doses.filter { $0.phase(nowSec: nowSec) == .comingUp }) })
    }
}

/// When one dose of a schedule falls (`DoseDueSlots.times`).
public struct SlotTime: Sendable, Hashable {
    /// The slot's name, by its day: `sched:<schedule>:2026-12-23`.
    public let key: String
    /// The 04:00 day it falls on.
    public let day: PkLocalDate
    public let atSec: Int64
    /// The step it is a dose of.
    public let step: TitrationStep
}

/// What became of a slot. `due` is one that can still be taken: its time has come and its day is not over, or for a dose with
/// days between them, its 48 hours are not.
public enum SlotResult: String, Codable, Sendable { case comingUp, due, taken, takenLate, skipped, missed }

/// One slot of one day, and what became of it (`DoseDueSlots.days`).
public struct DaySlot: Sendable, Hashable, Codable {
    public let slotKey: String, scheduleId: String, programId: String?, compoundId: String
    public let amount: Double, unit: DoseUnit, dueAtSec: Int64
    /// The day it was due. A weekly dose that was taken a day late is still of this day.
    public let dayIso: String
    /// The step it is a dose of (`TitrationStep.stepIndex`), to store with a dose that is logged for it.
    public let stepIndex: Int
    public let result: SlotResult
    /// The dose that fills it.
    public let doseId: String?
    /// The doses of its compound that the wearer logged by hand on its day and that fill no slot, whatever became of this one, in
    /// the order of time. With days between the doses, those of every day on which this one could be taken.
    public let loggedByHand: [NearDose]
}

/// Goes from one dose of a schedule to the next, in order. Every list of a schedule's doses is made with it.
struct SlotWalk {
    private(set) var progress: ScheduleProgress
    private var day: PkLocalDate
    private let from: PkLocalDate
    /// The schedule's last day. Its last dose is this day's, whatever the clock says where the phone is.
    private let end: PkLocalDate?

    /// Starts with the first dose on or after `from`.
    init(_ progress: ScheduleProgress, from: PkLocalDate) {
        self.progress = progress
        self.from = from
        end = PkHorizonEngine.lastDay(of: progress.schedule, zone: progress.zone)
        day = progress.firstDay
        let intervals = Set(progress.steps.map { PkHorizonEngine.intervalDays($0.intervalHours) })
        // Steps that differ are counted from the first day, one dose after another.
        if intervals.count == 1, let interval = intervals.first, from > day {
            day = day.plusDays((from.epochDay - day.epochDay + interval - 1) / interval * interval)
        }
    }

    mutating func next(through last: PkLocalDate) -> SlotTime? {
        let schedule = progress.schedule, until = end.map { min($0, last) } ?? last
        while day <= until {
            let here = day
            guard let step = progress.step(on: here) else { return nil }
            day = here.plusDays(PkHorizonEngine.intervalDays(step.intervalHours))
            guard here >= from, step.stepKind != .washout,
                  PkHorizonEngine.isCycleOnDay(schedule: schedule, day: here, zone: progress.zone) else { continue }
            let at = DoseDueSlots.instant(ofLocalSecond: DoseDueSlots.timeOfDay(schedule, step, zone: progress.zone), onDay: here, zone: progress.zone)
            return SlotTime(key: DoseDueSlots.slotKey(scheduleId: schedule.id, dayIso: here.description), day: here, atSec: at, step: step)
        }
        return nil
    }

    /// Supposes that the dose is taken, so that a titration which waits for its doses moves on.
    mutating func take(_ time: SlotTime) { progress.take(on: time.day) }
}

/// The shared slot projection for Today, widgets and notification actions.
public enum DoseDueSlots {
    public static let overdueAfterSec: Int64 = 30 * 60
    /// A dose taken this long after its time, or later, was taken late (PROGRAMS-053). It is set here and nowhere else.
    public static let lateAfterSec: Int64 = 2 * 3_600
    public static let rolloverHour: Int64 = 4
    static let daySeconds: Int64 = 86_400
    /// Hours that pass, and not hours on the clock (`takeable`).
    private static let earlyWindow: Int64 = 12 * 3_600
    private static let lateWindow: Int64 = 48 * 3_600
    /// How far back a dose can still be one of today's slots, or of the slot before it.
    static let evidenceDays: Int64 = 4
    /// How far ahead the next dose is looked for, past the days off of any cycle.
    private static let nextDays: Int64 = 400

    static let slotPrefix = "sched:"

    /// The name of a slot: its schedule and the 04:00 day it falls on, whatever the interval is. So a schedule has one slot a day.
    /// When its dose was taken, another start on the same day makes no second one due, and none of a later day is hidden.
    public static func slotKey(scheduleId: String, dayIso: String) -> String { "\(slotPrefix)\(scheduleId):\(dayIso)" }
    /// How a slot with more than a day between doses was named until 23 December 2026: by a number that started again with every
    /// new start. Nothing makes one any more. The journal still has them, and `slotDay` says which slot each belongs to.
    static let numberPrefix = "slot_"
    static func isNumbered(_ key: String) -> Bool { key.hasPrefix(slotPrefix) && key.contains(":\(numberPrefix)") }

    /// How the journal keeps that a dose logged by hand was not the one that was due: a suppression, as a skip is.
    static func notDueKey(doseId: String, slotKey: String) -> String { "notdue:\(doseId):\(slotKey)" }

    public static func phase(dueAtSec: Int64, nowSec: Int64) -> DoseSlotPhase {
        if nowSec < dueAtSec { return .comingUp }
        return nowSec < dueAtSec + overdueAfterSec ? .due : .overdue
    }

    /// The slots the wearer has skipped, by the names they have now. A skip is stored as a suppression of the slot's own key. The
    /// two apps write different reasons (`slot_skipped` on iOS, `SKIPPED` on Android), so the key decides and not the reason. A
    /// skip under an old number is of the slot whose time it was when it was made.
    public static func skippedSlotKeys(_ suppressions: [PkFoodSuppression], schedules: [DoseSchedule], zone: PkZone) -> Set<String> {
        Set(suppressions.filter { $0.externalRefId.hasPrefix(slotPrefix) }.compactMap {
            dayKey($0.externalRefId, atSec: $0.suppressedAtEpochSec, schedules: schedules, zone: zone)
        })
    }

    /// The same without the schedules, so a skip under an old number is not found. It goes when the iPhone passes them.
    public static func skippedSlotKeys(_ suppressions: [PkFoodSuppression]) -> Set<String> {
        Set(suppressions.map(\.externalRefId).filter { $0.hasPrefix(slotPrefix) })
    }

    /// The one answer to "which vial is this dose drawn from": the compound's only usable vial that is open. With none, or with
    /// more than one, there is none until the wearer picks. A due dose and the Log dose sheet both show this one, already
    /// picked and named, beside "No vial". Asked again a minute later, or after part of a stack was saved, it is worked out
    /// again from the vials as they are then.
    public static func drawLot(compoundId: String, quantity: DoseQuantity, route: Route, lots: [InventoryLot], presets: [PkPreset],
                               atSec: Int64, zone: PkZone = .timeZone(.autoupdatingCurrent)) -> DueDoseLot? {
        drawLot(among: usableLots(compoundId: compoundId, quantity: quantity, route: route, lots: lots, presets: presets, atSec: atSec,
                                  zone: zone))
    }

    /// The same among vials that were worked out already (`usableLots`): the only open one, or none.
    public static func drawLot(among usable: [DueDoseLot]) -> DueDoseLot? {
        let open = usable.filter { $0.closedDayIso == nil }
        return open.count == 1 ? open[0] : nil
    }

    /// The compound's vials and pens that can give an injection of `quantity` at `atSec` (`VialRule`). Empty for a route that is
    /// not injected. Pass every vial, closed ones too: for a dose already taken, one that was open then is listed after those
    /// that are open now. Among the open ones the first to run out of time is on top. `zone` is the clock where the dose is
    /// taken. `LotSupplyEvaluator.counting` adds the doses left.
    public static func usableLots(compoundId: String, quantity: DoseQuantity, route: Route, lots: [InventoryLot],
                                  presets: [PkPreset], atSec: Int64, zone: PkZone = .timeZone(.autoupdatingCurrent)) -> [DueDoseLot] {
        lots.sorted { useFirst($0, before: $1, zone: zone) }.compactMap { lot -> DueDoseLot? in
            guard case .gives(let taken?) = VialRule.answer(lot, compoundId: compoundId, quantity: quantity, route: route, atSec: atSec,
                                                            presets: presets, zone: zone) else { return nil }
            let draw = PendingSyringeDraw(quantity, from: lot)
            return DueDoseLot(
                lotId: lot.id, presetId: lot.presetId, label: lot.label, drawAmount: taken, remainingAmount: lot.remainingAmount,
                unitLabel: lot.unitLabel, u100Units: draw?.units, milliliters: draw?.milliliters,
                strength: lot.strength,
                mixedDayIso: lot.reconstitutedAtEpochSec.map { logicalDay(nowSec: $0, zone: zone).description },
                useByIso: VialRule.lastDay(of: lot, zone: zone)?.description,
                closedDayIso: lot.isActiveDraw ? nil : lot.closedAtEpochSec.map { logicalDay(nowSec: $0, zone: zone).description })
        }
    }

    /// Open vials first. Then the one whose last day comes first, the one mixed first, the one with less in it.
    static func useFirst(_ one: InventoryLot, before other: InventoryLot, zone: PkZone) -> Bool {
        if one.isActiveDraw != other.isActiveDraw { return one.isActiveDraw }
        let days = (VialRule.lastDay(of: one, zone: zone)?.epochDay ?? .max, VialRule.lastDay(of: other, zone: zone)?.epochDay ?? .max)
        if days.0 != days.1 { return days.0 < days.1 }
        let mixed = (one.reconstitutedAtEpochSec ?? .max, other.reconstitutedAtEpochSec ?? .max)
        if mixed.0 != mixed.1 { return mixed.0 < mixed.1 }
        if one.remainingAmount != other.remainingAmount { return one.remainingAmount < other.remainingAmount }
        return one.id.utf16.lexicographicallyPrecedes(other.id.utf16)
    }

    public static func logicalDay(nowSec: Int64, zone: PkZone) -> PkLocalDate { logicalDay(ofClock: zone.localSeconds(atEpoch: nowSec)) }

    /// The 04:00 day that a wall clock is on, by its seconds since 1970 without a zone.
    static func logicalDay(ofClock second: Int64) -> PkLocalDate {
        PkLocalDate(epochDay: PkLocalDate.floorDiv(second - rolloverHour * 3_600, daySeconds))
    }

    /// The night that answers a dose, as the day its sleep is filed under: the first sleep that ends after the dose. A sleep
    /// is filed under the day it ends on (`AnalyticsEngine`), so that is the day after the dose's own 04:00 day. Doses at
    /// 21:00 on 8 March and at 01:00 on 9 March are both answered by the night filed under 9 March.
    public static func nightDay(afterDoseAt takenAtSec: Int64, zone: PkZone) -> PkLocalDate {
        nightDay(afterDoseOn: logicalDay(nowSec: takenAtSec, zone: zone))
    }

    /// The same for a dose already put on its 04:00 day.
    public static func nightDay(afterDoseOn day: PkLocalDate) -> PkLocalDate { day.plusDays(1) }

    /// The instants a biological day opens and closes: local `04:00` on `day` through local `04:00` the next morning.
    /// The span is the true elapsed time, so a spring-forward day really is 23 h and a fall-back day really is 25 h.
    /// This is the one window the Today dial, `slots`, `AdherenceCalendar` and `PkDailyExposureSummary` all share.
    public static func logicalDayWindow(_ day: PkLocalDate, zone: PkZone) -> (start: Int64, end: Int64) {
        (zone.epochSec(ofLocalSeconds: day.epochDay * daySeconds + rolloverHour * 3_600),
         zone.epochSec(ofLocalSeconds: (day.epochDay + 1) * daySeconds + rolloverHour * 3_600))
    }

    /// The instant a wall-clock time falls at on biological day `day`. The day opens at 04:00, so an earlier time is on
    /// the next calendar date: 01:00 on 8 March's day is 01:00 on 9 March, three hours before that day closes.
    public static func instant(ofLocalSecond localSecond: Int64, onDay day: PkLocalDate, zone: PkZone) -> Int64 {
        let date = localSecond < rolloverHour * 3_600 ? day.epochDay + 1 : day.epochDay
        return zone.epochSec(ofLocalSeconds: date * daySeconds + localSecond)
    }

    /// Local `hour` on the biological day that opens at `windowStart`, DST included.
    public static func localHour(_ hour: Int64, ofDayAt windowStart: Int64, zone: PkZone) -> Int64 {
        let day = PkLocalDate(epochSec: windowStart, zone: zone)
        return zone.epochSec(ofLocalSeconds: day.epochDay * daySeconds + hour * 3_600)
    }

    /// A logged dose, as far as the due list and the usual dose need it.
    public struct DoseEvidence: Sendable {
        public let compoundId: String
        public let takenAtSec: Int64
        /// The slot it was taken from, or the meal it was worked out from. Nil when it was logged by hand.
        public let slotKey: String?
        /// Nil when the amount was not recorded.
        public let quantity: DoseQuantity?
        public let scheduleId: String?
        public let stepIndex: Int?
        public let heldMg: Double?
        /// The dose's id. Without it the dose can fill a slot, but the card cannot ask about it.
        public let id: String?
        public let route: Route?
        /// The phone's offset from UTC where it was taken. The dose is on the day, and at the time, of that clock.
        public let utcOffsetSec: Int?

        public init(compoundId: String, takenAtSec: Int64, slotKey: String?, quantity: DoseQuantity?, scheduleId: String? = nil,
                    stepIndex: Int? = nil, heldMg: Double? = nil, id: String? = nil, route: Route? = nil, utcOffsetSec: Int? = nil) {
            self.compoundId = compoundId
            self.takenAtSec = takenAtSec
            self.slotKey = slotKey
            self.quantity = quantity
            self.scheduleId = scheduleId
            self.stepIndex = stepIndex
            self.heldMg = heldMg
            self.id = id
            self.route = route
            self.utcOffsetSec = utcOffsetSec
        }

        public init(_ dose: DoseEvent) {
            self.init(compoundId: dose.compoundId, takenAtSec: dose.takenAtEpochSec, slotKey: dose.externalRefId,
                      quantity: dose.doseUnknown ? nil : DoseQuantity(dose.doseAmount, dose.doseUnit), scheduleId: dose.scheduleId,
                      stepIndex: dose.scheduleStepIndex, heldMg: dose.heldMg, id: dose.id, route: dose.recordedRoute,
                      utcOffsetSec: dose.utcOffsetSeconds)
        }

        /// A dose that is typed and not saved, under the id of its form.
        public init(_ draft: PendingDoseDraft, takenAtSec: Int64) {
            var quantity: DoseQuantity?
            if case .known(let value, let unit) = draft.amount { quantity = DoseQuantity(value, unit) }
            self.init(compoundId: draft.compoundId, takenAtSec: takenAtSec, slotKey: draft.slot?.slotKey, quantity: quantity,
                      scheduleId: draft.slot?.scheduleId, stepIndex: draft.slot?.scheduleStepIndex, id: draft.requestId, route: draft.route)
        }

        public init(_ dose: ScheduleDose) {
            self.init(compoundId: dose.compoundId, takenAtSec: dose.takenAtEpochSec, slotKey: dose.slotKey, quantity: dose.quantity,
                      scheduleId: dose.scheduleId, stepIndex: dose.stepIndex, heldMg: dose.heldMg, utcOffsetSec: dose.utcOffsetSec)
        }

        /// When it was taken, as the clock there showed it: seconds since 1970 without a zone. Slots are compared with it, so
        /// travel makes no dose late, and moves none to another day.
        func clock(_ phone: PkZone) -> Int64 {
            utcOffsetSec.map { takenAtSec + Int64($0) } ?? phone.localSeconds(atEpoch: takenAtSec)
        }

        /// The moment at which the phone's clock shows that time. An old numbered name is read by it, so that travel does not
        /// give the dose to the slot of the week before (`slotDay`).
        func moment(_ phone: PkZone) -> Int64 { phone.epochSec(ofLocalSeconds: clock(phone)) }

        /// Nil when it cannot be said in mg.
        var mg: Double? { quantity.flatMap { $0.family == .mass ? $0.toCanonical() : heldMg } }

        /// The same dose without the schedule it was taken for.
        fileprivate var ofNoSchedule: DoseEvidence {
            DoseEvidence(compoundId: compoundId, takenAtSec: takenAtSec, slotKey: nil, quantity: quantity, heldMg: heldMg, id: id, route: route,
                         utcOffsetSec: utcOffsetSec)
        }

        func isSameAmount(as due: DoseQuantity) -> Bool {
            [quantity, heldMg.map { DoseQuantity($0, .mg) }].contains { $0?.isSameAmount(as: due) == true }
        }
    }

    public struct Slot: Sendable {
        public let schedule: DoseSchedule
        public let step: TitrationStep
        public let key: String
        /// The 04:00 day it falls on. A dose with days between it and the next can still be offered on the two days after.
        public let day: PkLocalDate
        public let atSec: Int64
        /// More than a day lies between this dose and the next.
        public var isMultiDay: Bool { step.intervalHours > 24 }
        /// The dose that fills it: one that was taken from it, or one of the same amount that was logged by hand. Nil while it
        /// is still open or was skipped.
        public fileprivate(set) var filledBy: DoseEvidence?
        public var confirmed: Bool { filledBy != nil }
        /// What was taken of its compound on the day of the list. Nil when nothing was, and when one of the doses has no amount in
        /// mg: a sum without it would be too small.
        public fileprivate(set) var sameCompoundTakenTodayMg: Double?
        /// The schedule's next dose, once this one is behind it. Nil when there is none.
        public fileprivate(set) var next: SlotTime?
        /// The doses of another amount that were logged by hand near this one, the nearest first.
        public fileprivate(set) var nearDoses: [NearDose] = []
        /// The doses of its compound that were logged by hand while it could be taken (`openDays`) and that fill no slot, in the
        /// order of time.
        public fileprivate(set) var loggedByHand: [NearDose] = []
        /// Its time as the clock on the wall shows it, and when on that clock a dose logged by hand can be this one: its 04:00
        /// day, or with days between the doses, while it can be taken (`takeable`).
        fileprivate let clock: Int64
        fileprivate let window: Range<Int64>
        /// On the same clock, `window` with the whole of the 04:00 day it opens on: what was logged that morning counts for a dose
        /// that is first offered in the evening.
        fileprivate let openDays: Range<Int64>

        fileprivate init(_ time: SlotTime, _ step: TitrationStep, of schedule: DoseSchedule, zone: PkZone) {
            self.schedule = schedule
            self.step = step
            key = time.key
            day = time.day
            atSec = time.atSec
            let clock = zone.localSeconds(atEpoch: time.atSec)
            self.clock = clock
            if step.intervalHours > 24 {
                let open = DoseDueSlots.takeable(time, step, of: schedule, zone: zone)
                window = zone.localSeconds(atEpoch: open.lowerBound)..<zone.localSeconds(atEpoch: open.upperBound)
            } else {
                let opens = time.day.epochDay * DoseDueSlots.daySeconds + DoseDueSlots.rolloverHour * 3_600
                window = opens..<(opens + DoseDueSlots.daySeconds)
            }
            let opening = DoseDueSlots.logicalDay(ofClock: window.lowerBound)
            openDays = (opening.epochDay * DoseDueSlots.daySeconds + DoseDueSlots.rolloverHour * 3_600)..<window.upperBound
        }
    }

    public static func canonicalCompoundId(_ id: String) -> String {
        PkCompoundCatalog.findByIdOrAlias(id)?.id ?? id
    }

    /// The slots of biological day `day`. `doses` are the evidence of what was taken: the day's own and those of the days just
    /// before it, those that carry a slot key, and for a titration that waits for its doses everything logged since it started
    /// (`BiohackStore.titrationDoses`). The amount is the step in force on the slot's day, whatever the time is now.
    ///
    /// A dose logged by hand fills the slot of its compound when the amount is the same (DOSES-073). One of another amount fills
    /// nothing: it is one of the slot's `nearDoses`, for the card to ask about. Every reader of the slots gets this one answer
    /// (`fill`).
    public static func slots(day: PkLocalDate, zone: PkZone, schedules: [DoseSchedule], doses: [DoseEvidence],
                             referenceEpochSec: Int64? = nil) -> [Slot] {
        let now = referenceEpochSec.flatMap { logicalDay(nowSec: $0, zone: zone) == day ? $0 : nil }
        let reference = now ?? noon(day, zone: zone)
        let taken = doses.map(ScheduleDose.init)
        var read: [ScheduleProgress] = [], slots: [Slot] = [], offers = Set<String>()
        for schedule in schedules where schedule.active && !schedule.steps.isEmpty {
            let waits = ScheduleProgress.waitsForDoses(schedule)
            let progress = ScheduleProgress(schedule: schedule, doses: waits ? taken : [], zone: zone)
            read.append(progress)
            var last = day
            // Of another day than now, first the dose that falls on it.
            if let time = (now == nil ? times(progress, from: day, to: day).first : nil) ?? offered(progress, on: day, reference: reference) {
                // An early dose of this slot must not move the slot itself on, so a waiting titration reads no later than `day`.
                let step = waits ? progress.step(on: min(day, time.day)) ?? progress.steps[0] : time.step
                if step.stepKind != .washout {
                    slots.append(Slot(time, step, of: schedule, zone: zone))
                    offers.insert(time.key)
                    last = time.day.plusDays(-1)
                }
            }
            // A dose logged by hand can be one of the slots before it.
            slots += times(progress, from: day.plusDays(-evidenceDays), to: last).map { Slot($0, $0.step, of: schedule, zone: zone) }
        }
        fill(&slots, of: read, with: doses, zone: zone)

        let today = Dictionary(grouping: doses.filter { logicalDay(ofClock: $0.clock(zone)) == day }) { canonicalCompoundId($0.compoundId).lowercasedUS }
        return slots.filter { offers.contains($0.key) }.map { slot in
            var slot = slot
            let amounts = today[canonicalCompoundId(slot.schedule.compoundId).lowercasedUS, default: []].map(\.mg)
            if !amounts.isEmpty, !amounts.contains(nil) { slot.sameCompoundTakenTodayMg = amounts.reduce(0) { $0 + ($1 ?? 0) } }
            if let progress = read.first(where: { $0.schedule.id == slot.schedule.id }) {
                var walk = SlotWalk(progress, from: max(day, slot.day).plusDays(1))
                slot.next = walk.next(through: max(day, slot.day).plusDays(nextDays))
            }
            return slot
        }.sorted(by: isBefore)
    }

    private static func isBefore(_ one: Slot, _ other: Slot) -> Bool {
        one.atSec != other.atSec ? one.atSec < other.atSec : one.schedule.id.utf16.lexicographicallyPrecedes(other.schedule.id.utf16)
    }

    // MARK: What became of a slot

    /// Every slot of the days from `from` to `to`, in the order of their times, and what became of it: the one answer for a past
    /// day, the calendar and a program's share, from the same reading of the doses as the due list (`fill`).
    ///
    /// `doses` are those of `BiohackStore.slotDoses`, and `skippedSlotKeys` those of `skippedSlotKeys`. A slot that nobody took or
    /// skipped is missed only once it can no longer be taken: when its day closes at 04:00, or for a dose with days between them
    /// after 48 hours or when the next one is due (PROGRAMS-030, PROGRAMS-054).
    ///
    /// `pauseSpans` supplies any stored pause windows `[fromDay, untilDay)` per schedule id (`PROGRAMS-022`). When nil, schedules
    /// read from `SqliteBiohackStore` consult `SchedulePauseBook`.
    public static func days(from: PkLocalDate, to: PkLocalDate, nowSec: Int64, zone: PkZone, schedules: [DoseSchedule],
                            doses: [DoseEvidence], skippedSlotKeys: Set<String>,
                            pauseSpans: [String: [SchedulePauseSpan]]? = nil) -> [DaySlot] {
        placed(from: from, to: to, nowSec: nowSec, zone: zone, schedules: schedules, doses: doses, pauseSpans: pauseSpans).slots
            .filter { from <= $0.day && $0.day <= to }
            .map { slot in
                DaySlot(slotKey: slot.key, scheduleId: slot.schedule.id, programId: slot.schedule.programId,
                        compoundId: canonicalCompoundId(slot.schedule.compoundId), amount: slot.step.doseQuantity.amount,
                        unit: slot.step.doseQuantity.unit, dueAtSec: slot.atSec, dayIso: slot.day.description,
                        stepIndex: slot.step.stepIndex, result: result(of: slot, nowSec: nowSec, skippedSlotKeys: skippedSlotKeys, zone: zone),
                        doseId: slot.filledBy?.id, loggedByHand: slot.loggedByHand)
            }
    }

    /// The slots of those days with the doses that fill them, and of the few days around them: a dose of the first day can be a
    /// late one of the day before. After `nowSec` every dose is supposed to be taken, which says which step the later ones are of
    /// (`progress`, by schedule). A schedule with recorded pause windows keeps the days before its pause and omits the paused days
    /// (`PROGRAMS-022`).
    static func placed(from: PkLocalDate, to: PkLocalDate, nowSec: Int64, zone: PkZone, schedules: [DoseSchedule],
                       doses: [DoseEvidence],
                       pauseSpans: [String: [SchedulePauseSpan]]? = nil) -> (slots: [Slot], progress: [String: ScheduleProgress]) {
        let doses = doses.filter { $0.takenAtSec <= nowSec }, taken = doses.map(ScheduleDose.init)
        var read: [ScheduleProgress] = [], slots: [Slot] = [], after: [String: ScheduleProgress] = [:]
        for schedule in schedules where !schedule.steps.isEmpty {
            let spans = pauseSpans?[schedule.id] ?? SchedulePauseBook.shared.spans(for: schedule, doses: doses)
            if !schedule.active && spans.isEmpty { continue }
            let progress = ScheduleProgress(schedule: schedule, doses: ScheduleProgress.waitsForDoses(schedule) ? taken : [], zone: zone)
            read.append(progress)
            var walk = SlotWalk(progress, from: from.plusDays(-evidenceDays))
            while let time = walk.next(through: to.plusDays(1)) {
                if spans.contains(where: { $0.contains(time.day) }) { continue }
                slots.append(Slot(time, time.step, of: schedule, zone: zone))
                if time.atSec > nowSec { walk.take(time) }
            }
            after[schedule.id] = walk.progress
        }
        fill(&slots, of: read, with: doses, zone: zone)
        return (slots.sorted(by: isBefore), after)
    }

    /// The slots whose time is still to come and that are behind the user already: taken early, or skipped. A plan leaves them out.
    /// `schedules` are all that run, because a dose of one must not count for another of the same compound.
    static func settledAhead(nowSec: Int64, zone: PkZone, schedules: [DoseSchedule], doses: [DoseEvidence],
                             skippedSlotKeys: Set<String>) -> (taken: Set<String>, skipped: Set<String>) {
        let today = logicalDay(nowSec: nowSec, zone: zone)
        let ahead = placed(from: today, to: today.plusDays(1), nowSec: nowSec, zone: zone, schedules: schedules, doses: doses).slots
            .filter { $0.atSec > nowSec }
        let taken = Set(ahead.filter(\.confirmed).map(\.key))
        return (taken, skippedSlotKeys.subtracting(taken))
    }

    static func result(of slot: Slot, nowSec: Int64, skippedSlotKeys: Set<String>, zone: PkZone) -> SlotResult {
        switch standing(of: slot, skippedSlotKeys: skippedSlotKeys) {
        case .filled: return isLate(slot, zone: zone) ? .takenLate : .taken
        case .skipped: return .skipped
        case .open, .noSlot:
            if nowSec < slot.atSec { return .comingUp }
            return nowSec < closesAtSec(slot, zone: zone) ? .due : .missed
        }
    }

    /// When a dose with days between it and the next can be taken: from 12 hours before its time until 48 hours after it, or until the next
    /// one. These are hours that pass. On a weekend that the clocks change they are not the hours on the wall, and what is offered, what a
    /// dose logged by hand fills and what is missed have to agree to the minute, so all of them ask this.
    private static func takeable(_ time: SlotTime, _ step: TitrationStep, of schedule: DoseSchedule, zone: PkZone) -> Range<Int64> {
        let next = instant(ofLocalSecond: timeOfDay(schedule, step, zone: zone),
                           onDay: time.day.plusDays(PkHorizonEngine.intervalDays(step.intervalHours)), zone: zone)
        return (time.atSec - earlyWindow)..<max(time.atSec + 1, min(time.atSec + lateWindow + 1, next))
    }

    /// When an open slot can no longer be taken: from then on it is missed.
    private static func closesAtSec(_ slot: Slot, zone: PkZone) -> Int64 {
        let time = SlotTime(key: slot.key, day: slot.day, atSec: slot.atSec, step: slot.step)
        return slot.isMultiDay ? takeable(time, slot.step, of: slot.schedule, zone: zone).upperBound : logicalDayWindow(slot.day, zone: zone).end
    }

    /// Both times are read on the clock where the dose was taken.
    private static func isLate(_ slot: Slot, zone: PkZone) -> Bool {
        minutesOff(slot, zone: zone).map { $0 * 60 >= Double(lateAfterSec) } ?? false
    }

    /// How long after its time the dose was taken, or before it when negative. Nil for a slot without a dose.
    static func minutesOff(_ slot: Slot, zone: PkZone) -> Double? {
        slot.filledBy.map { Double($0.clock(zone) - slot.clock) / 60 }
    }

    /// Gives each dose to the slot it fills. The due list, the calendar and a past day all ask this, so they cannot disagree.
    ///
    /// A dose that was taken from a slot is that slot's, whatever became of its time or its amount since. One that was logged by
    /// hand is for one slot at most: of the schedule it names, or else of its compound, and of the same amount. Of one schedule it
    /// is the first that is still open, so a dose taken late for the last slot is not an early one for the next. Of several
    /// schedules it is the nearest in time, but a slot that is still more than two hours away waits while another one is open: at 15:00 a
    /// dose is the late one of 08:00 and not the early one of 20:00. One of another amount fills nothing, and is asked about.
    ///
    /// A dose from a slot of a schedule that does not run any more is like one logged by hand. A user who deletes a program and makes it
    /// again keeps today's dose, and the new program must not ask for it a second time. When it fills nothing it is named like any other.
    ///
    /// A dose logged by hand that fills nothing is named on every slot of its compound that could be taken then (`loggedByHand`).
    private static func fill(_ slots: inout [Slot], of schedules: [ScheduleProgress], with doses: [DoseEvidence], zone: PkZone) {
        guard let first = slots.map(\.day).min(), let last = slots.map(\.day).max() else { return }
        let places = Dictionary(slots.indices.map { (slots[$0].key, $0) }, uniquingKeysWith: { one, _ in one })
        var older: [(dose: DoseEvidence, key: String)] = [], byHand: [DoseEvidence] = []
        let running = Set(schedules.map(\.schedule.id))
        for dose in doses {
            guard let key = dose.slotKey else {
                byHand.append(dose.scheduleId.map(running.contains) ?? true ? dose : dose.ofNoSchedule)
                continue
            }
            guard key.hasPrefix(slotPrefix) else { continue }
            if let place = places[key] {
                if slots[place].filledBy == nil { slots[place].filledBy = dose }
            } else if running.contains(where: { key.hasPrefix(slotKey(scheduleId: $0, dayIso: "")) }) {
                older.append((dose, key))
            } else {
                byHand.append(dose.ofNoSchedule)
            }
        }
        // The names from before the slots had days: a day near these, or a number, whatever time its dose has now.
        for (dose, key) in older {
            let named = PkLocalDate(iso: String(key.suffix(10)))
            guard named.map({ $0 >= first.plusDays(-1) && $0 <= last.plusDays(evidenceDays) }) ?? isNumbered(key),
                  let schedule = schedules.first(where: { key.hasPrefix(slotKey(scheduleId: $0.schedule.id, dayIso: "")) }),
                  let day = slotDay(named: key, atSec: dose.moment(zone), schedule),
                  let place = places[slotKey(scheduleId: schedule.schedule.id, dayIso: day.description)], slots[place].filledBy == nil else { continue }
            slots[place].filledBy = dose
        }

        let ofCompound = Dictionary(grouping: slots.indices) { canonicalCompoundId(slots[$0].schedule.compoundId).lowercasedUS }
        func firstOpen(for dose: DoseEvidence, where fits: (Slot) -> Bool) -> Int? {
            let at = dose.clock(zone)
            var firsts: [String: Int] = [:]
            for place in ofCompound[canonicalCompoundId(dose.compoundId).lowercasedUS] ?? [] {
                let slot = slots[place], id = slot.schedule.id
                guard !slot.confirmed, slot.window.contains(at), dose.scheduleId == nil || dose.scheduleId == id, fits(slot),
                      firsts[id].map({ slot.atSec < slots[$0].atSec }) ?? true else { continue }
                firsts[id] = place
            }
            func rank(_ place: Int) -> (Int, Int64, String) {
                let ahead = slots[place].clock - at
                return (ahead > lateAfterSec ? 1 : 0, abs(ahead), slots[place].key)
            }
            return firsts.values.min { rank($0) < rank($1) }
        }
        var rest: [DoseEvidence] = []
        for dose in byHand.sorted(by: { ($0.takenAtSec, $0.id ?? "") < ($1.takenAtSec, $1.id ?? "") }) {
            if let place = firstOpen(for: dose, where: { dose.isSameAmount(as: $0.step.doseQuantity) }) {
                slots[place].filledBy = dose
            } else {
                rest.append(dose)
            }
        }
        for dose in rest {
            guard let id = dose.id else { continue }
            let near = NearDose(doseId: id, takenAtSec: dose.takenAtSec, amount: dose.quantity?.amount, unit: dose.quantity?.unit)
            let at = dose.clock(zone)
            for place in ofCompound[canonicalCompoundId(dose.compoundId).lowercasedUS] ?? [] where slots[place].openDays.contains(at) {
                slots[place].loggedByHand.append(near)
            }
            guard let place = firstOpen(for: dose, where: { _ in true }) else { continue }
            slots[place].nearDoses.append(near)
        }
        for place in slots.indices where slots[place].nearDoses.count > 1 {
            let at = slots[place].atSec
            slots[place].nearDoses.sort { (abs($0.takenAtSec - at), $0.doseId) < (abs($1.takenAtSec - at), $1.doseId) }
        }
    }

    // MARK: When a dose falls

    /// Every dose of `schedule` from one 04:00 day to another, both included: the one answer to when a dose falls. The due list,
    /// the plan and its curve, the calendar, the doses left in a vial and the next dose all come from it.
    ///
    /// Its days are counted from the schedule's first day, so a late dose moves none of them, and its time is the minute each
    /// step keeps, so it is the same time of day wherever the phone is. `doses` are what a titration that waits for its doses has
    /// had (`BiohackStore.titrationDoses`). They say which step each dose is of. Empty for a paused schedule.
    public static func times(of schedule: DoseSchedule, doses: [ScheduleDose] = [], from: PkLocalDate, to: PkLocalDate,
                             zone: PkZone) -> [SlotTime] {
        guard schedule.active, !schedule.steps.isEmpty else { return [] }
        return times(ScheduleProgress(schedule: schedule, doses: doses, zone: zone), from: from, to: to)
    }

    static func times(_ progress: ScheduleProgress, from: PkLocalDate, to: PkLocalDate) -> [SlotTime] {
        var walk = SlotWalk(progress, from: from), times: [SlotTime] = []
        while let time = walk.next(through: to) { times.append(time) }
        return times
    }

    private static func noon(_ day: PkLocalDate, zone: PkZone) -> Int64 {
        zone.epochSec(ofLocalSeconds: day.epochDay * daySeconds + 12 * 3_600)
    }

    /// The local second of the day a step is taken at: its own minute, else the time the schedule started at, read here.
    static func timeOfDay(_ schedule: DoseSchedule, _ step: TitrationStep, zone: PkZone) -> Int64 {
        step.targetLocalMin.map { Int64($0) * 60 }
            ?? PkLocalDate.floorMod(zone.localSeconds(atEpoch: schedule.startEpochSec), daySeconds)
    }

    /// The dose to offer on `day` at `reference`: the day's own, or for one with days between them the earliest that can be taken then: the
    /// last one while it still counts, and then the next from 12 hours before its time.
    private static func offered(_ progress: ScheduleProgress, on day: PkLocalDate, reference: Int64) -> SlotTime? {
        // Before the first day only a dose with days between them can be offered, early.
        let active = progress.step(on: day) ?? progress.steps[0]
        guard active.stepKind != .washout else { return nil }
        guard active.intervalHours > 24 else { return times(progress, from: day, to: day).first }
        let near = times(progress, from: day.plusDays(-evidenceDays), to: day.plusDays(2)).filter { $0.step.intervalHours > 24 }
        return near.first { takeable($0, $0.step, of: progress.schedule, zone: progress.zone).contains(reference) }
    }

    // MARK: Which slot a name is of

    /// The day of the slot that `key` names, for a dose or a skip of `atSec`. Nil when the schedule has no such slot.
    ///
    /// A slot is named by its day. Two older names are still in the journal and are read here, and nowhere else. A number was
    /// counted from the start, and it began again with every new start. So it is believed while the dose is one of this run, and
    /// a dose whose time was corrected later keeps its slot. When `atSec` fits another slot and not the one the number counts
    /// to, the start was changed since, and the slot it fits is meant. A dose from before the run is of none of its slots. A day
    /// that is no day of the schedule was written by an old widget, which named a weekly dose by the day it was taken.
    static func slotDay(named key: String, atSec: Int64, _ progress: ScheduleProgress) -> PkLocalDate? {
        let prefix = slotKey(scheduleId: progress.schedule.id, dayIso: "")
        guard key.hasPrefix(prefix) else { return nil }
        let name = String(key.dropFirst(prefix.count))
        if let day = PkLocalDate(iso: name) {
            if times(progress, from: day, to: day).first != nil { return day }
            return offered(progress, on: day, reference: noon(day, zone: progress.zone))?.day
        }
        guard name.hasPrefix(numberPrefix) else { return nil }
        let day = logicalDay(nowSec: atSec, zone: progress.zone), first = progress.firstDay
        let intervals = Set(progress.steps.map { PkHorizonEngine.intervalDays($0.intervalHours) }), interval = intervals.max() ?? 1
        func wasOffered(_ time: SlotTime) -> Bool {
            time.step.intervalHours > 24 && takeable(time, time.step, of: progress.schedule, zone: progress.zone).contains(atSec)
        }
        var counted: SlotTime?
        if intervals.count == 1, interval > 1, let number = Int64(name.dropFirst(numberPrefix.count)), (0...100_000).contains(number) {
            let day = first.plusDays(number * interval)
            counted = times(progress, from: day, to: day).first
        }
        if let counted, wasOffered(counted) { return counted.day }
        let near = times(progress, from: day.plusDays(-2 * interval), to: day.plusDays(1))
        // Of two that it fits, the earlier: that is the one that was offered.
        if let other = near.first(where: wasOffered) { return other.day }
        let start = instant(ofLocalSecond: timeOfDay(progress.schedule, progress.steps[0], zone: progress.zone), onDay: first, zone: progress.zone)
        if let counted, atSec >= start - earlyWindow { return counted.day }
        return near.last { $0.step.intervalHours > 24 ? $0.atSec - earlyWindow <= atSec : $0.day <= day }?.day
    }

    /// `key` with the day of its slot in place of an old number. Nil when its schedule has no such slot. Any other key, and one
    /// whose schedule is gone, is unchanged.
    static func dayKey(_ key: String, atSec: Int64, schedules: [DoseSchedule], doses: [ScheduleDose] = [], zone: PkZone) -> String? {
        guard isNumbered(key),
              let schedule = schedules.first(where: { key.hasPrefix(slotKey(scheduleId: $0.id, dayIso: numberPrefix)) }) else { return key }
        let progress = ScheduleProgress(schedule: schedule, doses: ScheduleProgress.waitsForDoses(schedule) ? doses : [], zone: zone)
        return slotDay(named: key, atSec: atSec, progress).map { slotKey(scheduleId: schedule.id, dayIso: $0.description) }
    }

    // MARK: Is this slot taken

    /// The one answer to "does this slot have its dose". The due list asks it of each slot it works out, every write of a dose
    /// with a slot key asks it inside its own transaction (`SqliteBiohackStore`), and the Log dose sheet asks it with the typed
    /// dose among `doses`, to say which due dose that one is.
    ///
    /// `doses` are the evidence, as `slots` takes it: those of `evidenceWindow`, the one that carries the key, and what a
    /// titration waits for. `takenAtSec` is the dose the question is about.
    public static func standing(of slotKey: String, takenAtSec: Int64, zone: PkZone, schedules: [DoseSchedule], doses: [DoseEvidence],
                                skippedSlotKeys: Set<String>) -> SlotStanding {
        // A caller from before the days can still send a number.
        guard let slotKey = dayKey(slotKey, atSec: takenAtSec, schedules: schedules, doses: doses.map(ScheduleDose.init), zone: zone) else { return .noSlot }
        // Whatever became of its schedule since, a dose that was taken from the slot fills it.
        if let own = doses.first(where: { $0.slotKey == slotKey }) { return .filled(doseId: own.id ?? "") }
        let slotDay = Self.day(ofSlot: slotKey, takenAtSec: takenAtSec, zone: zone)
        let slot = slots(day: slotDay, zone: zone, schedules: schedules, doses: doses, referenceEpochSec: takenAtSec).first { $0.key == slotKey }
        return slot.map { standing(of: $0, skippedSlotKeys: skippedSlotKeys) } ?? (skippedSlotKeys.contains(slotKey) ? .skipped : .noSlot)
    }

    /// The same for a slot that was worked out already.
    static func standing(of slot: Slot, skippedSlotKeys: Set<String>) -> SlotStanding {
        if let dose = slot.filledBy { return .filled(doseId: dose.id ?? "") }
        return skippedSlotKeys.contains(slot.key) ? .skipped : .open
    }

    /// Which due doses the doses of one save fill, before it is saved: each with the place in `typed` of the dose that fills it, or nil when
    /// it stays due. For the line "Marks the 150 mg Caffeine due 09:00 as taken" above the button.
    ///
    /// They are those of the 04:00 day of `takenAtSec` that are due by now, have no dose in the journal, were not skipped, and are of a
    /// compound that is in the save, in the order of their times. Whether a dose fills one is asked as the save asks it (`standing`).
    public static func filled(by typed: [DoseEvidence], takenAtSec: Int64, nowSec: Int64, zone: PkZone, schedules: [DoseSchedule],
                              doses: [DoseEvidence], skippedSlotKeys: Set<String>) -> [(slot: Slot, typed: Int?)] {
        let compounds = Set(typed.map { canonicalCompoundId($0.compoundId).lowercasedUS })
        return slots(day: logicalDay(nowSec: takenAtSec, zone: zone), zone: zone, schedules: schedules, doses: doses, referenceEpochSec: nowSec)
            .filter { slot in
                slot.atSec <= nowSec && standing(of: slot, skippedSlotKeys: skippedSlotKeys) == .open
                    && compounds.contains(canonicalCompoundId(slot.schedule.compoundId).lowercasedUS)
            }
            .map { slot -> (slot: Slot, typed: Int?) in
                guard case .filled(let id) = standing(of: slot.key, takenAtSec: takenAtSec, zone: zone, schedules: schedules, doses: doses + typed,
                                                      skippedSlotKeys: skippedSlotKeys) else { return (slot, nil) }
                return (slot, typed.firstIndex { $0.id == id })
            }
    }

    /// The same over the journal as it is now.
    public static func filled(by typed: [DoseEvidence], takenAtSec: Int64, store: some BiohackStore, nowSec: Int64,
                              zone: PkZone) async throws -> [(slot: Slot, typed: Int?)] {
        let active = try await store.readableSchedules().schedules.filter(\.active), day = logicalDay(nowSec: takenAtSec, zone: zone)
        // A dose with days between it and the next can be of a day before this one.
        let doses = try await store.slotDoses(active, from: day.plusDays(-evidenceDays), to: day, nowSec: nowSec, zone: zone)
        return filled(by: typed, takenAtSec: takenAtSec, nowSec: nowSec, zone: zone, schedules: active, doses: doses.map(DoseEvidence.init),
                      skippedSlotKeys: skippedSlotKeys(try await store.listFoodSuppressions(), schedules: active, zone: zone))
    }

    /// The day a slot's key names. One that is named by an old number is read as of the day its dose is taken.
    static func day(ofSlot key: String, takenAtSec: Int64, zone: PkZone) -> PkLocalDate {
        key.lastIndex(of: ":").flatMap { PkLocalDate(iso: String(key[key.index(after: $0)...])) } ?? logicalDay(nowSec: takenAtSec, zone: zone)
    }

    /// When a dose can have been taken that has to do with the slots of `day`.
    static func evidenceWindow(_ day: PkLocalDate, zone: PkZone) -> Range<Int64> {
        let window = logicalDayWindow(day, zone: zone)
        return (window.start - evidenceDays * daySeconds)..<(window.end + lateWindow)
    }

    /// Every compound of this journal, with the half-lives that the user set (`PkCompoundCatalog.specs`).
    public static func specs(_ store: some BiohackStore) async throws -> [PkCompoundSpec] {
        PkCompoundCatalog.specs(customCompounds: try await store.listCustomCompounds(), overrides: try await store.listCompoundOverrides())
    }

    /// An outside action cannot ask about a partly readable journal. In particular,
    /// one readable schedule is not necessarily the only dose on the card.
    public static func widgetState(store: some BiohackStore, nowSec: Int64, zone: PkZone) async throws -> DoseDueState {
        if let json = try await store.readTwinStateJson(key: DoseSnoozes.stateKey) {
            _ = try JSONDecoder().decode([String: Int64].self, from: Data(json.utf8))
        }
        let state = try await resolve(store: store, nowSec: nowSec, zone: zone)
        guard state.unreadable.isEmpty else { throw BiohackStoreError.draftHashMismatch }
        return state
    }

    /// What is due at `nowSec`, each dose with the end of its snooze when its reminder is put off (`DoseSnoozes`). A snooze is only a
    /// note: the list is the same with and without it.
    public static func resolve(store: some BiohackStore, nowSec: Int64, zone: PkZone) async throws -> DoseDueState {
        let day = logicalDay(nowSec: nowSec, zone: zone)
        let (readable, unreadable) = try await store.readableSchedules()
        let schedules = readable.filter(\.active)
        guard !schedules.isEmpty else {
            return DoseDueState(dayIso: day.description, due: [], next: nil, snoozedUntilSec: nil,
                                wakeAtSec: nil, confirmedScheduleIds: [], dueGroups: [], unreadable: unreadable)
        }
        // Before the doses. When one is taken while this reads, its snooze is still here, and no reminder comes for it.
        let snoozes = DoseSnoozes.holding(DoseSnoozes.decode(try await store.readTwinStateJson(key: DoseSnoozes.stateKey)), nowSec: nowSec)
        // Without the user's half-lives: a dose that is taken from here is stored with its compound's own, as every other save does.
        let specs = PkCompoundCatalog.specs(customCompounds: try await store.listCustomCompounds())
        let recent = try await store.dosesForWindow(startEpochSec: evidenceWindow(day, zone: zone).lowerBound, endEpochSec: nowSec)
        let recentIds = Set(recent.map(\.id))
        let earlier = try await store.titrationDoses(schedules).filter { $0.takenAtEpochSec <= nowSec && !recentIds.contains($0.id) }
        var evidence = (earlier + recent).map(DoseEvidence.init)
        let suppressions = try await store.listFoodSuppressions()
        let skipped = skippedSlotKeys(suppressions, schedules: schedules, zone: zone)
        let answered = Set(suppressions.map(\.externalRefId))
        /// The user has said that this dose was not the one that was due. The answer can name the slot by its old number.
        func isAnswered(_ near: NearDose, for slot: Slot) -> Bool {
            answered.contains(notDueKey(doseId: near.doseId, slotKey: slot.key)) || answered.contains {
                $0.hasPrefix(notDueKey(doseId: near.doseId, slotKey: slotKey(scheduleId: slot.schedule.id, dayIso: numberPrefix)))
            }
        }
        let history = SupplyHistory(doses: (earlier + recent).map(ScheduleDose.init), skippedSlotKeys: skipped)
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: true)
        let presets = try await store.listPresets(compoundId: nil)
        var due: [DueDose] = [], open: [UpcomingDose] = [], upcoming: [UpcomingDose] = []
        var confirmed = Set<String>()
        var siteUses: [SiteUse]?
        var today = slots(day: day, zone: zone, schedules: schedules, doses: evidence, referenceEpochSec: nowSec)
        // A dose keeps its slot when it is given another time, also one outside the days read above, and under an old number.
        var moved: [DoseEvidence] = []
        let known = Set(evidence.compactMap(\.id))
        for slot in today where !slot.confirmed {
            if let dose = try await store.findDoseByExternalRef(slot.key) {
                moved.append(DoseEvidence(dose))
            } else if slot.isMultiDay {
                let numbered = try await store.dosesWithExternalRefPrefix(slotKey(scheduleId: slot.schedule.id, dayIso: numberPrefix))
                moved += numbered.filter { $0.takenAtEpochSec <= nowSec && !known.contains($0.id) }.map(DoseEvidence.init)
            }
        }
        if !moved.isEmpty {
            evidence += moved
            today = slots(day: day, zone: zone, schedules: schedules, doses: evidence, referenceEpochSec: nowSec)
        }
        for slot in today {
            let schedule = slot.schedule
            let step = slot.step
            let compoundId = canonicalCompoundId(schedule.compoundId)
            let spec = specs.first { $0.id.lowercasedUS == compoundId.lowercasedUS }
            let name = if let spec { spec.name } else { try await store.compoundName(compoundId) }
            let answer = standing(of: slot, skippedSlotKeys: skipped)
            guard answer == .open else {
                if case .filled = answer { confirmed.insert(schedule.id) }
                if let next = slot.next {
                    upcoming.append(UpcomingDose(scheduleId: schedule.id, compoundId: compoundId, compoundName: name,
                                                 quantity: next.step.doseQuantity, atSec: next.atSec))
                }
                continue
            }
            let effectiveRoute = step.route ?? schedule.route
            let effectiveForm = step.formulation ?? schedule.formulation
            let needsSiteRotation = schedule.rotateInjectionSites || InjectionSiteRotationAdvisor.requiresRotation(route: effectiveRoute)
            let siteRec: InjectionSite?
            if needsSiteRotation {
                let uses: [SiteUse]
                if let siteUses { uses = siteUses } else { uses = try await store.siteUses(nowEpochSec: nowSec) }
                siteUses = uses
                siteRec = InjectionSiteRotationAdvisor.recommendNextSite(
                    route: effectiveRoute, policy: schedule.sitePolicy, allowedSites: schedule.allowedSites,
                    uses: uses, nowEpochSec: nowSec)?.recommendedSite
            } else {
                siteRec = nil
            }
            // Only open vials: this dose is still to be taken.
            let usable = try LotSupplyEvaluator.counting(
                usableLots(compoundId: spec?.id ?? compoundId, quantity: step.doseQuantity, route: effectiveRoute, lots: lots, presets: presets,
                           atSec: nowSec, zone: zone),
                lots: lots, presets: presets, schedules: schedules, history: history, nowEpochSec: nowSec, zone: zone)
            let near = slot.nearDoses.first { !isAnswered($0, for: slot) }
            open.append(UpcomingDose(scheduleId: schedule.id, compoundId: compoundId, compoundName: name, quantity: step.doseQuantity, atSec: slot.atSec))
            due.append(DueDose(scheduleId: schedule.id, compoundId: compoundId, compoundName: name, quantity: step.doseQuantity,
                               route: effectiveRoute, formulation: effectiveForm,
                               // Stored as the dose's note when it is taken, so never rounded.
                               stepLabel: step.shownLabel,
                               slotKey: slot.key, dueAtSec: slot.atSec, alreadyLogged: false,
                               sameCompoundTakenTodayMg: slot.sameCompoundTakenTodayMg, spec: spec,
                               programId: schedule.programId, stackRecipeId: schedule.stackRecipeId,
                               stepIndex: step.stepIndex, recommendedSite: siteRec,
                               usableLots: usable, nearDose: near, loggedByHand: slot.loggedByHand, isMultiDay: slot.isMultiDay))
        }
        // One that offers nothing now, as a weekly dose between two of its times, still has a next one. The list changes when that can be
        // taken, which is before its time.
        var opening: [Int64] = []
        let offered = Set(today.map(\.schedule.id)), taken = evidence.map(ScheduleDose.init)
        for schedule in schedules where !offered.contains(schedule.id) && !schedule.steps.isEmpty {
            let progress = ScheduleProgress(schedule: schedule, doses: ScheduleProgress.waitsForDoses(schedule) ? taken : [], zone: zone)
            var walk = SlotWalk(progress, from: day)
            while let time = walk.next(through: day.plusDays(nextDays)) {
                guard time.atSec > nowSec else { continue }
                let compoundId = canonicalCompoundId(schedule.compoundId)
                let spec = specs.first { $0.id.lowercasedUS == compoundId.lowercasedUS }
                let name = if let spec { spec.name } else { try await store.compoundName(compoundId) }
                upcoming.append(UpcomingDose(scheduleId: schedule.id, compoundId: compoundId, compoundName: name,
                                             quantity: time.step.doseQuantity, atSec: time.atSec))
                if time.step.intervalHours > 24 { opening.append(takeable(time, time.step, of: schedule, zone: zone).lowerBound) }
                break
            }
        }
        let closing = today.filter { standing(of: $0, skippedSlotKeys: skipped) == .open }.map { closesAtSec($0, zone: zone) }
        let wakes = upcoming.map(\.atSec) + opening + due.flatMap { [$0.dueAtSec, $0.dueAtSec + overdueAfterSec] } + closing
        let groups: [DueStackGroup]
        if due.isEmpty {
            groups = []
        } else {
            let programs = try await store.listPrograms(activeOnly: false)
            let recipes = try await store.listStackRecipes(activeOnly: false)
            groups = groupedDueStacks(due: due, dayIso: day.description, programs: programs, recipes: recipes)
        }
        return DoseDueState(dayIso: day.description, due: due, next: (open + upcoming).min { ($0.atSec, $0.scheduleId) < ($1.atSec, $1.scheduleId) },
                            snoozedUntilSec: nil, wakeAtSec: wakes.filter { $0 > nowSec }.min(),
                            confirmedScheduleIds: confirmed, dueGroups: groups, unreadable: unreadable).snoozed(by: snoozes, nowSec: nowSec)
    }

    /// What one Take covers (PROGRAMS-037, PROGRAMS-050): the due doses of one program or of one recipe, and any other dose by
    /// itself under its own name. That two doses are due at the same time says nothing of whether they belong together. A page may
    /// still offer several at once: `IntakeCommit.takeDue` takes any slots.
    static func groupedDueStacks(due: [DueDose], dayIso: String, programs: [ProgramRecord] = [],
                                        recipes: [StackRecipeRecord] = []) -> [DueStackGroup] {
        func id(_ dose: DueDose) -> String {
            if let program = dose.programId, !program.isKotlinBlank { return "prog:\(program)" }
            if let recipe = dose.stackRecipeId, !recipe.isKotlinBlank { return "recipe:\(recipe)" }
            return dose.slotKey
        }
        let grouped = Dictionary(grouping: due, by: id)
        var seen = Set<String>()
        return due.map(id).filter { seen.insert($0).inserted }.compactMap { key in
            guard let doses = grouped[key], let first = doses.first, let dueAt = doses.map(\.dueAtSec).min() else { return nil }
            var names: [String] = []
            for dose in doses where !names.contains(dose.compoundName) { names.append(dose.compoundName) }
            let given = programs.first { $0.id == first.programId }?.title
                ?? (key.hasPrefix("recipe:") ? recipes.first { $0.id == first.stackRecipeId }?.name : nil)
            return DueStackGroup(
                id: key, title: given ?? names.joined(separator: ", "), dayIso: dayIso, dueAtSec: dueAt, programId: first.programId,
                stackRecipeId: first.stackRecipeId, doses: doses,
                recommendedSitesByScheduleId: Dictionary(doses.compactMap { dose in dose.recommendedSite.map { (dose.scheduleId, $0) } },
                                                         uniquingKeysWith: { one, _ in one }))
        }
    }
}

extension BiohackStore {
    /// The logged doses that can have to do with a slot of `schedules` from one day to another (`DoseDueSlots.days`): those of the
    /// days around them, those a waiting titration counts, and every one that was taken from a slot, whatever time it has now.
    public func slotDoses(_ schedules: [DoseSchedule], from: PkLocalDate, to: PkLocalDate, nowSec: Int64, zone: PkZone) throws -> [DoseEvent] {
        var found: [String: DoseEvent] = [:]
        let near = try dosesForWindow(startEpochSec: DoseDueSlots.evidenceWindow(from, zone: zone).lowerBound,
                                      endEpochSec: min(nowSec, DoseDueSlots.evidenceWindow(to, zone: zone).upperBound))
        for dose in try near + titrationDoses(schedules) + schedules.flatMap({ try dosesWithExternalRefPrefix(DoseDueSlots.slotKey(scheduleId: $0.id, dayIso: "")) })
        where dose.takenAtEpochSec <= nowSec { found[dose.id] = dose }
        return found.values.sorted { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }
    }
}

/// Thread-safe per-store pause-window registry so schedules read from `SqliteBiohackStore` carry their historical pause spans
/// into `DoseDueSlots.placed` and `AdherenceCalendarEvaluator` without mutating `DoseSchedule` wire/equatable fields (`PROGRAMS-022`).
final class SchedulePauseBook: @unchecked Sendable {
    static let shared = SchedulePauseBook()

    struct Key: Hashable, Sendable {
        let id: String
        let compoundId: String
        let startEpochSec: Int64
        let startDayIso: String?
        let active: Bool
        let programId: String?

        init(_ schedule: DoseSchedule) {
            self.id = schedule.id
            self.compoundId = schedule.compoundId
            self.startEpochSec = schedule.startEpochSec
            self.startDayIso = schedule.startDayIso
            self.active = schedule.active
            self.programId = schedule.programId
        }
    }

    struct Entry: Sendable {
        let spans: [SchedulePauseSpan]
        let doseIds: Set<String>
    }

    private let lock = NSLock()
    private var byStore: [UUID: [Key: Entry]] = [:]

    func setStore(_ storeId: UUID, entries: [Key: Entry]) {
        lock.withLock {
            if entries.isEmpty {
                byStore.removeValue(forKey: storeId)
            } else {
                byStore[storeId] = entries
            }
        }
    }

    func removeStore(_ storeId: UUID) {
        lock.withLock {
            byStore.removeValue(forKey: storeId)
        }
    }

    func spans(for schedule: DoseSchedule, doses: [DoseDueSlots.DoseEvidence]) -> [SchedulePauseSpan] {
        let key = Key(schedule)
        let matches: [Entry] = lock.withLock {
            byStore.values.compactMap { $0[key] }
        }
        guard !matches.isEmpty else { return [] }
        if matches.count == 1 { return matches[0].spans }
        let evidenceIds = Set(doses.compactMap(\.id))
        if let best = matches.max(by: {
            let lhs = $0.doseIds.intersection(evidenceIds).count
            let rhs = $1.doseIds.intersection(evidenceIds).count
            return lhs != rhs ? lhs < rhs : $0.doseIds.count > $1.doseIds.count
        }), !evidenceIds.isEmpty || matches.allSatisfy({ $0.spans == matches[0].spans }) {
            return best.spans
        }
        return matches.last?.spans ?? []
    }
}
