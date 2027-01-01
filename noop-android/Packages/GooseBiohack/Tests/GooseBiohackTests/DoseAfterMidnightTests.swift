import Testing
@testable import GooseBiohack

// The day runs 04:00 to 04:00, so a dose at 01:00 is the last one of its day, not the first (TODAY-068, DOSES-017).

private let march8 = PkLocalDate(iso: "2026-03-08")!

private func at(_ day: PkLocalDate, _ hour: Int64, _ minute: Int64 = 0) -> Int64 {
    day.atStartOfDay(.utc) + hour * 3_600 + minute * 60
}

private func nightly(start: Int64, amounts: [Double] = [3], stepDays: Int = 365, cycle: (on: Int, off: Int)? = nil) throws -> DoseSchedule {
    try DoseSchedule(id: "night", compoundId: "melatonin_ir", startEpochSec: start,
                     steps: amounts.enumerated().map {
                         TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: 24,
                                       durationDays: stepDays)
                     },
                     cycleOnDays: cycle?.on, cycleOffDays: cycle?.off)
}

private func slot(_ schedule: DoseSchedule, now: Int64) -> DoseDueSlots.Slot? {
    DoseDueSlots.slots(day: DoseDueSlots.logicalDay(nowSec: now, zone: .utc), zone: .utc, schedules: [schedule], doses: [],
                       referenceEpochSec: now).first
}

@Test(arguments: [(Int64(4), Int64(0)), (23, 0), (25, 30)])
func aOneOClockDoseIsDueThatNightAndNotOverdueAllDay(hour: Int64, minute: Int64) async throws {
    let now = at(march8, hour, minute)
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { now })
    try await store.upsertSchedule(try nightly(start: at(march8.plusDays(-5), 1)))
    let state = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .utc)
    let due = try #require(state.due.first)
    #expect(state.dayIso == "2026-03-08")
    #expect(due.dueAtSec == at(march8.plusDays(1), 1))
    #expect(due.slotKey == "sched:night:2026-03-08")
    #expect(due.isOverdue(nowSec: now) == (hour == 25))  // 01:30 is the first moment it has waited half an hour
}

@Test func takingTheOneOClockDoseClosesItsOwnDayOnly() async throws {
    let taken = at(march8.plusDays(1), 1, 5)
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { taken })
    try await store.upsertSchedule(try nightly(start: at(march8.plusDays(-5), 1)))
    guard case .committed(let receipt) = try await IntakeCommit.takeOne(
        scheduleId: "night", dayIso: "2026-03-08", store: store, nowMs: taken * 1_000, zone: .utc) else {
        Issue.record("the 01:00 dose was not taken"); return
    }
    #expect(receipt.slotKey == "sched:night:2026-03-08")
    let after = try await DoseDueSlots.resolve(store: store, nowSec: taken + 60, zone: .utc)
    #expect(after.due.isEmpty)
    #expect(after.next?.atSec == at(march8.plusDays(2), 1))
    // At 04:00 the next day opens with its own dose, still 21 hours away.
    let nextDay = try await DoseDueSlots.resolve(store: store, nowSec: at(march8.plusDays(1), 4), zone: .utc)
    #expect(nextDay.due.map(\.dueAtSec) == [at(march8.plusDays(2), 1)])
}

@Test func anAfterMidnightDoseIsOfferedAtTheStepInForceWhenItIsTaken() throws {
    // Seven nights at 2.5 mg from 1 March, then 5 mg: the eighth dose is the one at 01:00 on 8 March.
    let schedule = try nightly(start: at(march8.plusDays(-7), 1), amounts: [2.5, 5], stepDays: 7)
    let seventh = try #require(slot(schedule, now: at(march8.plusDays(-2), 20)))
    #expect(seventh.atSec == at(march8.plusDays(-1), 1) && seventh.step.doseQuantity.amount == 2.5)
    let eighth = try #require(slot(schedule, now: at(march8.plusDays(-1), 20)))
    #expect(eighth.atSec == at(march8, 1) && eighth.step.doseQuantity.amount == 5)
    // Nothing is due on the day that closed before the schedule started.
    #expect(slot(schedule, now: at(march8.plusDays(-9), 20))?.key == nil)
}

@Test func theCalendarCountsAnAfterMidnightDoseOnTheDayItWasDue() throws {
    // Two nights on, one off, from 01:00 on 2 March. Every dose is taken five minutes late.
    let start = at(march8.plusDays(-6), 1)
    let schedule = try nightly(start: start, cycle: (on: 2, off: 1))
    let takenDates: [Int64] = [0, 1, 3, 4]
    let doses = try takenDates.map {
        try DoseEvent("n\($0)", "melatonin_ir", "Melatonin", 3, start + $0 * 86_400 + 300, 0.75, scheduleId: "night")
    }
    let calendar = try AdherenceCalendarEvaluator.evaluate(
        schedules: [schedule], doses: doses, fromDayIso: "2026-03-01", toDayIso: "2026-03-05", todayIso: "2026-03-05",
        nowEpochSec: at(march8.plusDays(-2), 2), zone: .utc)
    #expect(calendar.days.map(\.state) == [.complete, .complete, .cycleOff, .complete, .complete])
    #expect(calendar.meanAbsTimingDeltaMinutes == 5)

    // The due list and the calendar agree on which nights are off.
    for offset in Int64(0)..<5 {
        let day = march8.plusDays(-7 + offset)
        let isOff = slot(schedule, now: at(day, 20))?.key == nil
        #expect(isOff == (offset == 2), "\(day)")
    }
}

@Test func aTypedTimeBeforeFourIsThisCalendarMorning() {
    // At 02:00 on 9 March the app still calls it 8 March, and "01:00" is one hour ago.
    let now = at(march8.plusDays(1), 2)
    let day = DoseDueSlots.logicalDay(nowSec: now, zone: .utc)
    #expect(day == march8)
    let typed = DoseDueSlots.instant(ofLocalSecond: 3_600, onDay: day, zone: .utc)
    #expect(typed == now - 3_600)
    #expect(DoseDueSlots.logicalDay(nowSec: typed, zone: .utc) == day)
    #expect(DoseDueSlots.instant(ofLocalSecond: 4 * 3_600, onDay: day, zone: .utc) == at(march8, 4))
    #expect(DoseDueSlots.instant(ofLocalSecond: 23 * 3_600, onDay: day, zone: .utc) == at(march8, 23))
}
