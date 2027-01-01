import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// What became of a due dose has one answer, for the due list, a past day, the calendar and a program's share (K006, K014;
// PROGRAMS-027 to PROGRAMS-030, PROGRAMS-035, PROGRAMS-049, PROGRAMS-051 to PROGRAMS-054).

private let perth = PkZone.timeZone(TimeZone(identifier: "Australia/Perth")!), london = PkZone.timeZone(TimeZone(identifier: "Europe/London")!)
/// Sunday 8 March 2026.
private let sunday = PkLocalDate(iso: "2026-03-08")!

private func at(_ day: PkLocalDate, _ hour: Int64, _ minute: Int64 = 0, _ zone: PkZone = perth) -> Int64 {
    zone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + hour * 3_600 + minute * 60)
}

private func program(_ id: String, _ compound: String = "caffeine", _ amount: Double = 100, every hours: Double = 24, from: Int64) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: from,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(amount, .mg), intervalHours: hours, durationDays: 365)],
                     programId: "prog-\(id)")
}

private func dose(_ id: String, _ compound: String = "caffeine", _ amount: Double = 100, at taken: Int64, slot: String? = nil,
                  offset: Int = 28_800) throws -> DoseEvent {
    try DoseEvent(id, compound, compound, amount, taken, 5, scheduleId: slot == nil ? nil : String(slot!.split(separator: ":")[1]),
                  externalRefId: slot, utcOffsetSeconds: offset)
}

private func results(_ schedules: [DoseSchedule], _ doses: [DoseEvent], skipped: Set<String> = [], from: PkLocalDate, to: PkLocalDate,
                     now: Int64, zone: PkZone = perth) -> [SlotResult] {
    DoseDueSlots.days(from: from, to: to, nowSec: now, zone: zone, schedules: schedules, doses: doses.map(DoseDueSlots.DoseEvidence.init),
                      skippedSlotKeys: skipped).map(\.result)
}

private func calendar(_ schedules: [DoseSchedule], _ doses: [DoseEvent], skipped: Set<String> = [], only: Set<String>? = nil,
                      from: PkLocalDate, to: PkLocalDate, now: Int64, zone: PkZone = perth) throws -> AdherenceCalendarSummary {
    try AdherenceCalendarEvaluator.evaluate(
        schedules: schedules, doses: doses, fromDayIso: from.description, toDayIso: to.description,
        todayIso: DoseDueSlots.logicalDay(nowSec: now, zone: zone).description, nowEpochSec: now, zone: zone, skippedSlotKeys: skipped, only: only)
}

/// One dose of one is no 100%. The two counts are there, and the answer says that they are too few.
@Test func aShareNeedsFourDosesThatWereDue() throws {
    let morning = try program("am", from: at(sunday, 7, 30))
    let doses = try (Int64(0)..<4).map { try dose("d\($0)", at: at(sunday.plusDays($0), 7, 35)) }
    func summary(days: Int64) throws -> AdherenceCalendarSummary {
        try calendar([morning], doses, from: sunday, to: sunday.plusDays(days - 1), now: at(sunday.plusDays(days), 5))
    }
    let three = try summary(days: 3), four = try summary(days: 4), scope = try #require(three.scopeProgram)
    #expect(three.programAdherencePct == nil && three.adherence7dPct == nil && scope.taken == 3 && scope.due == 3 && scope.isTooFew)
    #expect(four.programAdherencePct == 100 && four.scopeProgram?.isTooFew == false)
    #expect(TakenShare.percent(taken: 0, due: 0) == nil && !AdherenceScopeWindow(taken: 0, due: 0, fromDay: "", toDay: "").isTooFew)

    let json = try JSONEncoder().encode(scope)
    #expect(try String(decoding: json, as: UTF8.self).contains("\"tooFew\":true") && (try JSONDecoder().decode(AdherenceScopeWindow.self, from: json)) == scope)
    #expect(try !String(decoding: JSONEncoder().encode(four.scopeProgram), as: UTF8.self).contains("tooFew"))
}

/// Above the button the Log sheet says which due doses the save fills, before it is saved, and which stay due.
@Test func aSaveSaysWhichDueDosesItFills() throws {
    let programs = [try program("am", "caffeine", 150, from: at(sunday, 9)), try program("noon", "caffeine", 150, from: at(sunday, 13)),
                    try program("tea", "l_theanine", 200, from: at(sunday, 8))]
    let taken = at(sunday, 9, 30)
    func filled(_ typed: [(String, Double)], doses: [DoseEvent] = [], skipped: Set<String> = []) -> [String] {
        let evidence = typed.enumerated().map { place, dose in
            DoseDueSlots.DoseEvidence(compoundId: dose.0, takenAtSec: taken, slotKey: nil, quantity: DoseQuantity(dose.1, .mg), id: "typed\(place)")
        }
        return DoseDueSlots.filled(by: evidence, takenAtSec: taken, nowSec: at(sunday, 10), zone: perth, schedules: programs,
                                   doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: skipped)
            .map { "\($0.slot.schedule.id) \($0.typed.map(String.init) ?? "stays due")" }
    }
    // The one of 13:00 is not due yet, and nobody is told about the tea.
    #expect(filled([("caffeine", 150)]) == ["am 0"])
    #expect(filled([("caffeine", 100)]) == ["am stays due"])
    #expect(filled([("caffeine", 150), ("l_theanine", 200)]) == ["tea 1", "am 0"])
    #expect(filled([("caffeine", 150)], doses: [try dose("d", "caffeine", 150, at: at(sunday, 9, 5))]).isEmpty)
    #expect(filled([("caffeine", 150)], skipped: ["sched:am:\(sunday)"]).isEmpty)
    #expect(filled([]).isEmpty)
}

@Test func eachSlotSaysWhatBecameOfItAndTheCalendarCountsThat() throws {
    // Every day at 07:30. Two hours after its time a dose is late, and not a minute before.
    let morning = try program("am", from: at(sunday, 7, 30)), day = sunday.plusDays
    let doses = [try dose("early", at: at(day(0), 5)), try dose("near", at: at(day(1), 9, 29)), try dose("late", at: at(day(2), 9, 30)),
                 try dose("weak", "caffeine", 80, at: at(day(5), 8))]
    let skipped: Set = ["sched:am:\(day(3))"]
    let now = at(day(6), 14)
    let all: [SlotResult] = [.taken, .taken, .takenLate, .skipped, .missed, .missed, .due, .comingUp]
    #expect(results([morning], doses, skipped: skipped, from: day(0), to: day(7), now: now) == all)

    let summary = try calendar([morning], doses, skipped: skipped, from: day(0), to: day(7), now: now)
    // The dose of 80 mg fills nothing. It is still listed on its day.
    #expect(summary.days.map(\.state) == [.complete, .complete, .complete, .skipped, .missed(due: 1), .missed(due: 1), .futurePlanned, .futurePlanned])
    #expect(summary.days.map(\.unscheduledCount) == [0, 0, 0, 0, 0, 1, 0, 0] && summary.days[2].lateCount == 1 && summary.days[3].skippedCount == 1)
    // The dose of today is overdue, and still counts for nothing. The skipped one was due.
    #expect(summary.totalTakenItems == 3 && summary.totalDueItems == 6 && summary.programAdherencePct == 50)
    #expect(summary.timedDoseCount == 3 && summary.meanAbsTimingDeltaMinutes == Double(150 + 119 + 120) / 3)

    // At 04:00 the day is over.
    let closed = at(day(7), 4)
    #expect(results([morning], doses, skipped: skipped, from: day(6), to: day(6), now: closed - 1) == [.due])
    #expect(results([morning], doses, skipped: skipped, from: day(6), to: day(6), now: closed) == [.missed])
}

@Test func todayIsNeverPartTakenAndASkipIsNeverAMiss() throws {
    let schedules = [try program("am", from: at(sunday, 8)), try program("pm", "l_theanine", 200, from: at(sunday, 21, 30))]
    let taken = [try dose("a", at: at(sunday, 8), slot: "sched:am:\(sunday)")]
    let noon = try #require(try calendar(schedules, taken, from: sunday, to: sunday, now: at(sunday, 12)).days.first)
    #expect(noon.state == .futurePlanned && noon.takenCount == 1 && noon.openCount == 1 && noon.dueCount == 2)
    let monday = at(sunday.plusDays(1), 9)
    #expect(try calendar(schedules, taken, from: sunday, to: sunday, now: monday).days.map(\.state) == [.partial(taken: 1, due: 2)])
    let skipped = try #require(try calendar(schedules, taken, skipped: ["sched:pm:\(sunday)"], from: sunday, to: sunday, now: monday).days.first)
    #expect(skipped.state == .complete && skipped.takenCount == 1 && skipped.skippedCount == 1 && skipped.dueCount == 2)
}

@Test func aWeeklyDoseTakenADayLateFillsTheDayItWasDue() throws {
    let weekly = try program("wk", "tirzepatide_sc", 2.5, every: 168, from: at(sunday.plusDays(-7), 21)), monday = sunday.plusDays(1)
    func days(_ doses: [DoseEvent], now: Int64) throws -> [AdherenceDayState] {
        try calendar([weekly], doses, from: sunday, to: sunday.plusDays(3), now: now).days.map(\.state)
    }
    let late = [try dose("d", "tirzepatide_sc", 2.5, at: at(monday, 20))]
    #expect(results([weekly], late, from: sunday, to: monday, now: at(monday, 21)) == [.takenLate])
    // Monday lists the dose, and gets no mark for it.
    #expect(try days(late, now: at(monday, 21)) == [.complete, .inactive, .inactive, .inactive])
    // It can be taken for 48 hours. Until then it is not missed, and in no share.
    #expect(results([weekly], [], from: sunday, to: monday, now: at(sunday.plusDays(2), 21)) == [.due])
    #expect(try calendar([weekly], [], from: sunday, to: monday, now: at(monday, 12)).totalDueItems == 0)
    let tooLate = [try dose("d", "tirzepatide_sc", 2.5, at: at(sunday.plusDays(2), 21, 1))]
    #expect(try days(tooLate, now: at(sunday.plusDays(3), 9)) == [.missed(due: 1), .inactive, .unscheduledExtra, .inactive])
}

@Test func twoProgramsOfOneCompoundAreCountedApart() throws {
    let schedules = [try program("am", from: at(sunday, 8)), try program("pm", from: at(sunday, 20))], end = sunday.plusDays(4)
    // The morning one is always taken, by its card or by hand. The evening one never is.
    let doses = try (Int64(0)...4).map { n in
        try dose("d\(n)", at: at(sunday.plusDays(n), 8, 5), slot: n % 2 == 0 ? "sched:am:\(sunday.plusDays(n))" : nil)
    }
    let now = at(end.plusDays(1), 5)
    #expect(try calendar(schedules, doses, only: ["am"], from: sunday, to: end, now: now).programAdherencePct == 100)
    let evening = try calendar(schedules, doses, only: ["pm"], from: sunday, to: end, now: now)
    #expect(evening.programAdherencePct == 0 && evening.missedDays == 5 && evening.days.allSatisfy { $0.unscheduledCount == 0 })
    #expect(try calendar(schedules, doses, from: sunday, to: end, now: now).programAdherencePct == 50)
}

@Test func travelMakesNoDoseLateAndMovesNoneToAnotherDay() throws {
    // 07:30 in Perth is the evening before in London. The phone is in London now.
    let morning = try program("am", from: at(sunday, 7, 30)), zone = london
    var settled = morning
    settled.startDayIso = sunday.description
    settled.steps[0].targetLocalMin = 450
    let doses = try (Int64(0)..<3).map { try dose("d\($0)", at: at(sunday.plusDays($0), 7, 40)) }
    let now = at(sunday.plusDays(3), 6, 0, zone)
    #expect(results([settled], doses, from: sunday, to: sunday.plusDays(3), now: now, zone: zone) == [.taken, .taken, .taken, .comingUp])
    let summary = try calendar([settled], doses, from: sunday, to: sunday.plusDays(2), now: now, zone: zone)
    #expect(summary.days.map(\.state) == [.complete, .complete, .complete] && summary.meanAbsTimingDeltaMinutes == 10)
}

/// The due list and the days read the same doses by the same rule, whatever is among them.
@Test(arguments: [24.0, 48, 168])
func theDueListAndTheDayAgree(hours: Double) async throws {
    let start = at(sunday, 8), store = try SqliteBiohackStore(path: nil, zone: perth, clock: { start })
    let schedules = [try program("one", "tirzepatide_sc", 2.5, every: hours, from: start), try program("two", "caffeine", from: at(sunday, 21))]
    for schedule in schedules { try await store.upsertSchedule(schedule) }
    // By hand: one early, one late for the slot before, one of another amount. One from its card, given another time since.
    try await store.logDose(try dose("early", "tirzepatide_sc", 2.5, at: at(sunday, 6)))
    try await store.logDose(try dose("late", "tirzepatide_sc", 2.5, at: at(sunday.plusDays(3), 22)))
    try await store.logDose(try dose("other", "caffeine", 50, at: at(sunday.plusDays(1), 21)))
    try await store.logDose(try dose("card", at: at(sunday.plusDays(2), 21), slot: "sched:two:\(sunday.plusDays(2))"))
    var moved = try #require(try await store.getDoseById("card"))
    moved.takenAtEpochSec = at(sunday.plusDays(-3), 12)
    try await store.updateDose(moved)
    try await store.suppressExternalRef("sched:two:\(sunday.plusDays(3))", reason: "SKIPPED", suppressedAtEpochSec: at(sunday.plusDays(3), 21))

    for hour in stride(from: Int64(5), to: 9 * 24, by: 5) {
        let now = at(sunday, hour), today = DoseDueSlots.logicalDay(nowSec: now, zone: perth)
        let state = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: perth)
        let active = try await store.activeSchedules(), marks = try await store.listFoodSuppressions()
        let doses = try await store.slotDoses(active, from: today.plusDays(-2), to: today.plusDays(1), nowSec: now, zone: perth)
        let days = DoseDueSlots.days(from: today.plusDays(-2), to: today.plusDays(1), nowSec: now, zone: perth, schedules: active,
                                     doses: doses.map(DoseDueSlots.DoseEvidence.init),
                                     skippedSlotKeys: DoseDueSlots.skippedSlotKeys(marks, schedules: active, zone: perth))
        // Everything that is due is on the list. What else is there is still coming up.
        let due = Set(days.filter { $0.result == .due }.map(\.slotKey))
        let listed = Set(state.due.filter { $0.dueAtSec <= now }.map(\.slotKey))
        #expect(listed == due, "every \(hours) h, \(hour) h on")
        let open = Set(days.filter { $0.result == .comingUp }.map(\.slotKey))
        #expect(Set(state.due.filter { $0.dueAtSec > now }.map(\.slotKey)).isSubset(of: open), "every \(hours) h, \(hour) h on")
    }
}

/// 2.5 mg by hand is not the 5 mg that was due, so the slot stays open, and is missed when its time is over. The user did take the
/// compound, and every answer says so with the same list. A weekly dose is still on the list a day later, with what was logged then.
@Test(arguments: [(24.0, Int64(0)), (168, 1)])
func whatWasLoggedByHandIsNamedBesideTheDoseThatWasDue(hours: Double, after: Int64) async throws {
    let looked = sunday.plusDays(after), now = at(looked, 10), over = at(sunday.plusDays(3), 5)
    let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { over })
    try await store.upsertSchedule(try program("inj", "tirzepatide_sc", 5, every: hours, from: at(sunday, 9)))
    try await store.logDose(try dose("hand", "tirzepatide_sc", 2.5, at: at(looked, 8)))
    // Another compound, and the same one from before the days of this dose.
    try await store.logDose(try dose("coffee", at: at(looked, 8)))
    try await store.logDose(try dose("before", "tirzepatide_sc", 2.5, at: at(sunday.plusDays(-2), 8)))
    let byHand = NearDose(doseId: "hand", takenAtSec: at(looked, 8), amount: 2.5, unit: .mg)

    func answers(at moment: Int64) async throws -> (slot: DaySlot?, day: AdherenceCalendarDay?) {
        let active = try await store.activeSchedules()
        let doses = try await store.slotDoses(active, from: sunday, to: sunday, nowSec: moment, zone: perth)
        let slots = DoseDueSlots.days(from: sunday, to: sunday, nowSec: moment, zone: perth, schedules: active,
                                      doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: [])
        #expect(slots.count == 1)
        return (slots.first, try calendar(active, doses, from: sunday, to: sunday, now: moment).days.first)
    }

    // The due card, before a Take.
    let due = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: perth).due
    #expect(due.map(\.slotKey) == ["sched:inj:\(sunday)"] && due.first?.loggedByHand == [byHand])
    let open = try await answers(at: now)
    #expect(open.slot?.result == .due && open.slot?.loggedByHand == [byHand] && open.day?.loggedByHand == [byHand])
    // The day is over.
    let missed = try await answers(at: over)
    #expect(missed.slot?.result == .missed && missed.slot?.loggedByHand == [byHand])
    #expect(missed.day?.state == .missed(due: 1) && missed.day?.loggedByHand == [byHand])
    // The whole amount by hand fills the slot, so it is not in the list. The other one still is.
    try await store.logDose(try dose("whole", "tirzepatide_sc", 5, at: at(looked, 8, 30)))
    let filled = try await answers(at: over)
    #expect(filled.slot?.doseId == "whole" && filled.slot?.loggedByHand == [byHand] && filled.day?.state == .complete)
}

@Test func twoDosesOfOneCompoundNameWhatWasLoggedByHandOnceForTheDay() throws {
    let schedules = [try program("am", from: at(sunday, 9)), try program("pm", from: at(sunday, 21))]
    let doses = [try dose("late", "caffeine", 40, at: at(sunday, 22)), try dose("early", "caffeine", 80, at: at(sunday, 7))]
    let now = at(sunday.plusDays(1), 5)
    let slots = DoseDueSlots.days(from: sunday, to: sunday, nowSec: now, zone: perth, schedules: schedules,
                                  doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: [])
    #expect(slots.map { $0.loggedByHand.map(\.doseId) } == [["early", "late"], ["early", "late"]])
    let day = try #require(try calendar(schedules, doses, from: sunday, to: sunday, now: now).days.first)
    #expect(day.loggedByHand.map(\.doseId) == ["early", "late"] && day.unscheduledCount == 2 && day.state == .missed(due: 2))
}

@Test func aDoseThatCannotBeAddedLeavesNoSum() throws {
    let evening = try program("pm", from: at(sunday, 21))
    let known = try dose("a", "caffeine", 80, at: at(sunday, 9))
    let unknown = try DoseEvent("b", "caffeine", "Caffeine", 0, at(sunday, 10), 5, doseUnknown: true, utcOffsetSeconds: 28_800)
    func sum(_ doses: [DoseEvent]) -> Double? {
        DoseDueSlots.slots(day: sunday, zone: perth, schedules: [evening], doses: doses.map(DoseDueSlots.DoseEvidence.init),
                           referenceEpochSec: at(sunday, 12)).first?.sameCompoundTakenTodayMg
    }
    #expect(sum([known]) == 80 && sum([known, unknown]) == nil && sum([]) == nil)
}

@Test func aScheduleThatCannotBeReadIsNamed() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { at(sunday, 8) })
    try await store.upsertSchedule(try program("good", from: at(sunday, 8)))
    try await store.upsertSchedule(try program("bad", "l_theanine", from: at(sunday, 8)))
    try await spoil(store)
    let read = try await store.readableSchedules()
    #expect(read.schedules.map(\.id) == ["good"] && read.unreadable == ["bad"])
    // One bad row stops no list of the journal (`leftOutRows`). So what is due, `vialDraft`, and `adherenceCalendar` report it.
    #expect(try await store.listSchedules().map(\.id) == ["good"])
    #expect(try await store.leftOutRows() == 1)
    let draftAnswer = try await store.vialDraft(VialDraft(compoundId: "caffeine", amount: 10, diluentMl: 2),
                                                nowEpochSec: at(sunday, 9), zone: perth)
    #expect(draftAnswer.unreadableScheduleCount == 1 && draftAnswer.leftOutRows == 1)
    let calRead = try await store.adherenceCalendar(fromDayIso: sunday.description, toDayIso: sunday.description,
                                                    nowEpochSec: at(sunday, 9), zone: perth)
    #expect(calRead.unreadableSchedules == ["bad"] && calRead.unreadableScheduleCount == 1 && calRead.leftOutRows == 1)
    var state = try await DoseDueSlots.resolve(store: store, nowSec: at(sunday, 9), zone: perth)
    #expect(state.due.map(\.scheduleId) == ["good"] && state.unreadable == ["bad"])
    _ = try await store.deleteSchedule("good")
    state = try await DoseDueSlots.resolve(store: store, nowSec: at(sunday, 9), zone: perth)
    #expect(state.due.isEmpty && state.unreadable == ["bad"])
}

@Test func aPausedProgramKeepsTheDaysBeforeItsPauseAndLeavesOutThePausedOnes() async throws {
    final class ClockBox: @unchecked Sendable {
        var now: Int64
        init(_ now: Int64) { self.now = now }
    }
    let clock = ClockBox(at(sunday, 7))
    let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { clock.now })
    try await store.saveProgram(try ProgramRecord(id: "prog-am", title: "Morning Caffeine", kind: .stack,
                                                  startDayIso: sunday.description, timezoneId: "Australia/Perth",
                                                  createdAtEpochSec: at(sunday, 7), updatedAtEpochSec: at(sunday, 7)))
    try await store.upsertSchedule(try program("am", from: at(sunday, 8)))
    // Day 0 and Day 1 taken; Day 2 missed.
    try await store.logDose(try dose("d0", at: at(sunday, 8, 5), slot: "sched:am:\(sunday)"))
    try await store.logDose(try dose("d1", at: at(sunday.plusDays(1), 8, 5), slot: "sched:am:\(sunday.plusDays(1))"))

    // Paused on Day 3 before 08:00: Days 0..2 stay visible, Days 3..4 have no due or missed slots.
    clock.now = at(sunday.plusDays(3), 7)
    #expect(try await store.setProgramActive("prog-am", false))
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: at(sunday.plusDays(3), 9), zone: perth).due.isEmpty)

    let lookAtDay5 = at(sunday.plusDays(5), 9)
    let pausedCal = try await store.adherenceCalendar(fromDayIso: sunday.description,
                                                      toDayIso: sunday.plusDays(4).description,
                                                      nowEpochSec: lookAtDay5, zone: perth)
    #expect(pausedCal.summary.days.map(\.state) == [.complete, .complete, .missed(due: 1), .inactive, .inactive])
    #expect(pausedCal.summary.totalTakenItems == 2 && pausedCal.summary.totalDueItems == 3)

    let overview = try #require(try await store.programOverview(nowEpochSec: lookAtDay5, zone: perth).first)
    #expect(overview.stands == .paused && overview.nextAtEpochSec == nil)
    #expect(overview.takenSoFar.taken == 2 && overview.takenSoFar.due == 3 && overview.missedDays == 1)

    // Undo of the pause restores the active slots on Days 3..4.
    let undoPause = try #require(try await store.undoable(nowMs: clock.now * 1_000 + 1).first)
    #expect(try await store.undo(operationId: undoPause.id, nowMs: clock.now * 1_000 + 2) == .done)
    let undoneCal = try await store.adherenceCalendar(fromDayIso: sunday.description,
                                                      toDayIso: sunday.plusDays(4).description,
                                                      nowEpochSec: lookAtDay5, zone: perth)
    #expect(undoneCal.summary.totalDueItems == 5 && undoneCal.summary.missedDays == 3)

    // Pause again on Day 3, then resume on Day 5 and take Day 5's dose: Days 3..4 remain inactive (0 missed), Day 5 is complete.
    #expect(try await store.setProgramActive("prog-am", false))
    clock.now = at(sunday.plusDays(5), 7)
    #expect(try await store.setProgramActive("prog-am", true))
    try await store.logDose(try dose("d5", at: at(sunday.plusDays(5), 8, 5), slot: "sched:am:\(sunday.plusDays(5))"))

    let resumedCal = try await store.adherenceCalendar(fromDayIso: sunday.description,
                                                       toDayIso: sunday.plusDays(5).description,
                                                       nowEpochSec: at(sunday.plusDays(6), 9), zone: perth)
    #expect(resumedCal.summary.days.map(\.state) == [.complete, .complete, .missed(due: 1), .inactive, .inactive, .complete])
    #expect(resumedCal.summary.totalTakenItems == 3 && resumedCal.summary.totalDueItems == 4)
}

private func spoil(_ store: SqliteBiohackStore) async throws {
    try await store.writer.write { db in try db.execute(sql: "UPDATE pk_dose_schedules SET payload = '{}' WHERE id = 'bad'") }
}

// MARK: One owner for what fills a slot

/// A dose with days between it and the next can be taken for 48 hours. Those are hours that pass. On a weekend that the clocks change, the
/// due list, a dose logged by hand and the calendar counted different hours, so the slot was offered and a dose taken for it did not fill it.
@Test(arguments: [("2026-03-06", Int64(22)), ("2026-10-30", Int64(20))])
func whatIsOfferedIsWhatADoseFillsAndWhatIsNotMissed(friday: String, closesOnSunday: Int64) throws {
    let newYork = PkZone.timeZone(TimeZone(identifier: "America/New_York")!), day = PkLocalDate(iso: friday)!, due = at(day, 21, 0, newYork)
    let weekly = try program("inj", "tirzepatide_sc", 2.5, every: 168, from: due), key = "sched:inj:\(friday)"
    for halfHour in Int64(-26)...100 {
        let moment = due + halfHour * 1_800
        let offered = DoseDueSlots.slots(day: DoseDueSlots.logicalDay(nowSec: moment, zone: newYork), zone: newYork, schedules: [weekly], doses: [],
                                         referenceEpochSec: moment).contains { $0.key == key }
        #expect(offered == (halfHour >= -24 && halfHour <= 96), "\(halfHour)")
        let taken = try dose("d", "tirzepatide_sc", 2.5, at: moment, offset: newYork.offsetSec(atEpoch: moment))
        let filled = results([weekly], [taken], from: day, to: day, now: moment, zone: newYork)
        #expect(filled.map { $0 == .taken || $0 == .takenLate } == [offered], "\(halfHour)")
        #expect(results([weekly], [], from: day, to: day, now: moment, zone: newYork).map { $0 == .missed } == [!offered && halfHour > 0], "\(halfHour)")
    }
    // 48 hours later it is an hour more, or less, on the wall.
    #expect(due + 48 * 3_600 == at(day.plusDays(2), closesOnSunday, 0, newYork))
}

/// The start was changed, so the old number fits no slot. The dose was taken inside the 48 hours of its own slot and inside the 12 hours
/// before the next one. It is the first one's, as the due list had it.
@Test func aNumberThatFitsTwoSlotsIsTheEarlier() throws {
    let start = at(sunday, 21), schedule = try program("inj", "tirzepatide_sc", 2.5, every: 48, from: start)
    let progress = ScheduleProgress(schedule: schedule, zone: perth)
    #expect(DoseDueSlots.slotDay(named: "sched:inj:slot_40", atSec: start + 40 * 3_600, progress) == sunday)
    #expect(DoseDueSlots.slotDay(named: "sched:inj:slot_40", atSec: start + 48 * 3_600, progress) == sunday.plusDays(2))
}

/// A user deletes a program and makes it again on the same day. The dose of today keeps the name of the old one, and the new program asked
/// for it a second time.
@Test func aProgramMadeAgainDoesNotAskForTodaysDoseASecondTime() async throws {
    let start = at(sunday, 8), now = start + 7_200, store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now })
    func due() async throws -> [DueDose] { try await DoseDueSlots.resolve(store: store, nowSec: now, zone: perth).due }
    try await store.upsertSchedule(try program("one", "tirzepatide_sc", 2.5, every: 168, from: start))
    try await store.logDose(try dose("d", "tirzepatide_sc", 2.5, at: start, slot: "sched:one:\(sunday)"))
    #expect(try await due().isEmpty)
    // Beside it, one that asks for its own. The dose is the first one's.
    let again = try program("two", "tirzepatide_sc", 2.5, every: 168, from: start)
    try await store.upsertSchedule(again)
    #expect(try await due().map(\.scheduleId) == ["two"])

    #expect(try await store.deleteSchedule("one"))
    #expect(try await due().isEmpty)
    let slot = "sched:two:\(sunday)"
    #expect(try await store.standing(ofSlot: slot, takenAtSec: now, zone: perth) == .filled(doseId: "d"))
    #expect(try await IntakeCommit.takeAsPrinted(slotKeys: [slot], store: store, nowMs: now * 1_000, zone: perth) == .alreadyLogged)
    #expect(try await store.getDoseById("d")?.externalRefId == "sched:one:\(sunday)")

    // Of another amount it fills nothing. It is named, and asked about.
    #expect(try await store.deleteSchedule("two"))
    try await store.upsertSchedule(try program("three", "tirzepatide_sc", 5, every: 168, from: start))
    let asked = try #require(try await due().first)
    #expect(asked.nearDose?.doseId == "d" && asked.loggedByHand.map(\.doseId) == ["d"])
}

/// The plan counted every slot later than now as still to come.
@Test func aDoseTakenEarlyOrSkippedIsNotPlannedAgain() throws {
    let nine = at(sunday, 21), now = at(sunday, 18, 30)
    let evening = try program("evening", from: nine), other = try program("other", from: at(sunday, 20))
    func planned(_ doses: [DoseEvent], skipped: Set<String> = [], running: [DoseSchedule] = []) throws -> [Int64] {
        try PkHorizonEngine.plan(schedule: evening, running: running, doses: doses.map(ScheduleDose.init), skippedSlotKeys: skipped, afterEpochSec: now,
                                 untilEpochSec: nine + 86_400, asOfEpochSec: now, zone: perth).planned.map(\.epochSec)
    }
    let key = "sched:evening:\(sunday)"
    #expect(try planned([]) == [nine, nine + 86_400])
    #expect(try planned([], skipped: [key]) == [nine + 86_400])
    // From its card, by hand, and from its card with another amount since.
    for taken in [try dose("card", at: at(sunday, 18), slot: key), try dose("hand", at: at(sunday, 18)), try dose("card", "caffeine", 50, at: at(sunday, 18), slot: key)] {
        #expect(try planned([taken]) == [nine + 86_400], "\(taken.id) \(taken.doseAmount)")
    }
    // The dose of another program of the same compound is not this one's.
    let others = try dose("others", at: at(sunday, 18), slot: "sched:other:\(sunday)")
    #expect(try planned([others], running: [evening, other]) == [nine, nine + 86_400])

    // The curve and its list of planned doses are of the same plan.
    let horizon = try #require(try PkHorizonEngine.evaluateHorizon(
        compound: PkCompoundCatalog.caffeine, confirmedDoses: [try dose("hand", at: at(sunday, 18)).toPkDoseInput()], schedule: evening,
        startEpochSec: at(sunday, 4), endEpochSec: nine + 3_600, asOfEpochSec: now, zone: perth))
    #expect(horizon.plannedDoses.isEmpty)
}

/// A program's page gave it the doses of another program of the same compound, so its share was not the calendar's.
@Test func aProgramsPageHasTheShareOfTheCalendar() throws {
    let start = at(sunday, 8), now = at(sunday.plusDays(3), 23), last = sunday.plusDays(3)
    let schedules = [try program("am", from: start), try program("pm", from: at(sunday, 20))]
    // By hand, each evening. Only the evening program had its doses.
    let doses = try (0...3).map { try dose("d\($0)", at: at(sunday.plusDays($0), 20, 5)) }, skipped: Set<String> = ["sched:am:\(last)"]
    for (id, share) in [("am", (0, 3)), ("pm", (4, 4))] {
        let page = try ProgramResponseRollup.evaluate(
            program: try ProgramRecord(id: "prog-\(id)", title: id, kind: .stack, startDayIso: sunday.description), schedules: schedules, doses: doses,
            compoundSpecs: [], metrics: [], todayIso: last.description, nowEpochSec: now, zone: perth, skippedSlotKeys: id == "pm" ? skipped : [])
        let own = try calendar(schedules, doses, skipped: id == "pm" ? skipped : [], only: [id], from: sunday, to: last, now: now)
        #expect(page.dosesTaken == own.totalTakenItems && page.dosesPlanned == own.totalDueItems && page.adherencePct == own.programAdherencePct)
        #expect(page.dosesTaken == share.0 && page.dosesPlanned == share.1, "\(id): \(page.dosesTaken) of \(page.dosesPlanned)")
        #expect(page.stepRollups.map(\.dosesPlanned) == [share.1])
    }
}

/// "Next" named the dose of tomorrow while one of this morning was late and still open.
@Test func theNextDoseIsTheOneThatIsStillOpen() async throws {
    let now = at(sunday, 10), store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now })
    try await store.upsertSchedule(try program("late", from: at(sunday, 8)))
    try await store.upsertSchedule(try program("done", "l_theanine", 200, from: at(sunday, 7)))
    try await store.upsertSchedule(try program("tonight", "melatonin_ir", 3, from: at(sunday, 22)))
    try await store.logDose(try dose("d", "l_theanine", 200, at: at(sunday, 7), slot: "sched:done:\(sunday)"))
    let state = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: perth)
    #expect(state.next?.scheduleId == "late" && state.next?.atSec == at(sunday, 8))
    try await store.logDose(try dose("e", at: now - 60, slot: "sched:late:\(sunday)"))
    // Then the one of tonight, and not that of tomorrow morning.
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: now, zone: perth).next?.scheduleId == "tonight")
}

/// 08:00 and 20:00, of one compound and one amount. A dose logged by hand at 15:00 is five hours before the evening one and seven after the
/// morning one. It was called the evening one, which then was not offered any more. From 18:00 on it can be the evening one.
@Test func aLateDoseIsNotAnEarlyOneOfAnotherProgram() async throws {
    func filled(_ hour: Int64, _ minute: Int64 = 0, morningTaken: Bool = false) async throws -> [String] {
        let now = at(sunday, hour, minute), store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now })
        try await store.upsertSchedule(try program("am", from: at(sunday, 8)))
        try await store.upsertSchedule(try program("pm", from: at(sunday, 20)))
        if morningTaken { try await store.logDose(try dose("first", at: at(sunday, 8), slot: "sched:am:\(sunday)")) }
        try await store.logDose(try dose("hand", at: now))
        var slots: [String] = []
        for id in ["am", "pm"] {
            let standing = try await store.standing(ofSlot: "sched:\(id):\(sunday)", takenAtSec: now, zone: perth)
            if standing == .filled(doseId: "hand") { slots.append(id) }
        }
        return slots
    }
    #expect(try await filled(15) == ["am"])
    #expect(try await filled(17, 59) == ["am"])
    #expect(try await filled(18) == ["pm"])
    #expect(try await filled(19, 30) == ["pm"])
    #expect(try await filled(7) == ["am"])
    // With the morning one taken there is only one it can be.
    #expect(try await filled(15, morningTaken: true) == ["pm"])
}

/// The due dose was changed to 80 mg, deleted, and logged again by hand at 80 mg. The plan says 100 mg, so it fills no slot, and the Undo put
/// the first one back beside it.
@Test func undoOfADeleteSeesTheSameDoseAlsoWhenThePlanHasAnotherAmount() async throws {
    let now = at(sunday, 9), store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now }), later = now * 1_000 + 60_000
    try await store.upsertSchedule(try program("am", from: at(sunday, 8)))
    try await store.logDose(try dose("due", "caffeine", 80, at: at(sunday, 8), slot: "sched:am:\(sunday)"))
    #expect(try await store.deleteDoseForUndo("due", operationId: "gone"))
    try await store.logDose(try dose("hand", "caffeine", 80, at: at(sunday, 8, 10)))
    guard case .changedSince = try await store.undo(operationId: "gone", nowMs: later) else { Issue.record("the dose is there twice"); return }
    #expect(try await store.listAllDoses().map(\.id) == ["hand"])
    // Another amount is another dose.
    #expect(try await store.deleteDose("hand"))
    try await store.logDose(try dose("other", "caffeine", 40, at: at(sunday, 8, 10)))
    #expect(try await store.undo(operationId: "gone", nowMs: later) == .done)
}

/// The delete is at 09:00. Which of the doses that were typed is the deleted one once more.
@Test func undoOfADeleteKnowsTheDoseThatWasTypedAgain() async throws {
    let now = at(sunday, 9), later = now * 1_000 + 60_000
    /// The answer of the Undo, and what is in the journal after it.
    func undo(_ deleted: DoseEvent, before: [DoseEvent] = [], since: [DoseEvent]) async throws -> (isDone: Bool, doses: [String]) {
        let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now })
        try await store.upsertSchedule(try program("am", from: at(sunday, 8)))
        for dose in before + [deleted] { try await store.logDose(dose) }
        #expect(try await store.deleteDoseForUndo(deleted.id, operationId: "gone"))
        for dose in since { try await store.logDose(dose) }
        let answer = try await store.undo(operationId: "gone", nowMs: later)
        return (answer == .done, try await store.listAllDoses().map(\.id).sorted())
    }
    let due = try dose("due", "caffeine", 80, at: at(sunday, 8), slot: "sched:am:\(sunday)")
    // One was there before, a minute from it. The one that was typed since is ten minutes from it.
    let own = try await undo(due, before: [try dose("own", "caffeine", 80, at: at(sunday, 8, 1))], since: [try dose("again", "caffeine", 80, at: at(sunday, 8, 10))])
    #expect(!own.isDone && own.doses == ["again", "own"])
    // Typed again with its right time, an hour and a half before.
    let corrected = try await undo(due, since: [try dose("again", "caffeine", 80, at: at(sunday, 6, 30))])
    #expect(!corrected.isDone && corrected.doses == ["again"])
    // A new dose, taken after the delete.
    let second = try await undo(due, since: [try dose("next", "caffeine", 80, at: at(sunday, 9, 5))])
    #expect(second.isDone && second.doses == ["due", "next"])
    // Another way of taking it is another dose.
    var under = try dose("under", "caffeine", 80, at: at(sunday, 8, 10))
    under.route = .sublingual
    let other = try await undo(due, since: [under])
    #expect(other.isDone && other.doses == ["due", "under"])
    // A dose that was never due is typed again as well.
    let byHand = try await undo(try dose("hand", "l_theanine", 200, at: at(sunday, 8)), since: [try dose("again", "l_theanine", 200, at: at(sunday, 8, 5))])
    #expect(!byHand.isDone && byHand.doses == ["again"])
}

/// A due dose is deleted, the same dose is logged by hand, and then the delete is undone. It stood in the journal twice.
@Test func undoOfADeleteAsksWhetherTheSlotHasItsDose() async throws {
    let now = at(sunday, 9), later = now * 1_000 + 60_000, slot = "sched:am:\(sunday)"
    func journal(_ first: [DoseEvent]) async throws -> SqliteBiohackStore {
        let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { now })
        try await store.upsertSchedule(try program("am", from: at(sunday, 8)))
        for dose in first { try await store.logDose(dose) }
        #expect(try await store.deleteDoseForUndo("due", operationId: "gone"))
        return store
    }
    let due = try dose("due", at: at(sunday, 8), slot: slot), byHand = try dose("hand", at: at(sunday, 8, 30))
    let store = try await journal([due])
    try await store.logDose(byHand)
    guard case .changedSince(let kind, let name, _) = try await store.undo(operationId: "gone", nowMs: later) else {
        Issue.record("the dose is there twice"); return
    }
    #expect(kind == "dose.logged" && name.contains("100 mg"))
    #expect(try await store.listAllDoses().map(\.id) == ["hand"])
    // Once that one is gone, the first can come back.
    #expect(try await store.deleteDose("hand"))
    #expect(try await store.undo(operationId: "gone", nowMs: later) == .done)
    #expect(try await store.standing(ofSlot: slot, takenAtSec: now, zone: perth) == .filled(doseId: "due"))

    // One that was logged before the delete was a second dose on purpose. It takes nobody's place.
    let both = try await journal([due, byHand])
    #expect(try await both.undo(operationId: "gone", nowMs: later) == .done)
    #expect(try await both.listAllDoses().map(\.id) == ["due", "hand"])
}
