import Testing
@testable import GooseBiohack

@Test func anUnlinkedDoseCannotCompleteAWeeklySlot() async throws {
    let now: Int64 = 1_800_014_400
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { now })
    let schedule = try DoseSchedule(id: "coffee", compoundId: "caffeine", startEpochSec: now - 7 * 86_400,
                                    steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(50, .mg),
                                                          intervalHours: 168, durationDays: 365)])
    try await store.upsertSchedule(schedule)
    try await store.logDose(DoseEvent("usual", "caffeine", "Caffeine", 100, now, 5, sourceKind: .manual))
    let due = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .utc)
    let slot = try #require(due.takeable)
    #expect(slot.slotKey == "sched:coffee:2027-01-15")
    #expect(slot.quantity == DoseQuantity(50, .mg))
    #expect(slot.sameCompoundTakenTodayMg == 100)
    let result = try await IntakeCommit.takeOne(scheduleId: schedule.id, dayIso: due.dayIso, store: store,
                                                            nowMs: now * 1_000, zone: .utc)
    guard case .committed(let receipt) = result else { Issue.record("Slot was not committed"); return }
    #expect(receipt.slotKey == slot.slotKey)
    let after = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .utc)
    #expect(after.due.isEmpty)
}

@Test func aDayNameConfirmsOnlyItsOwnWeek() async throws {
    let now: Int64 = 1_800_014_400
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { now })
    let week: Int64 = 7 * 86_400
    let schedule = try DoseSchedule(id: "coffee", compoundId: "caffeine", startEpochSec: now - week,
                                    steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(50, .mg),
                                                          intervalHours: 168, durationDays: 365)])
    try await store.upsertSchedule(schedule)
    let day = DoseDueSlots.logicalDay(nowSec: now, zone: .utc).description
    let key = DoseDueSlots.slotKey(scheduleId: schedule.id, dayIso: day)
    try await store.logDose(DoseEvent("widget", "caffeine", "Caffeine", 50, now, 5,
                                     scheduleId: schedule.id, sourceKind: .schedule, externalRefId: key))
    #expect(try await IntakeCommit.takeOne(scheduleId: schedule.id, dayIso: day, store: store,
                                                   nowMs: now * 1_000, zone: .utc) == .alreadyLogged)
    let next = try await DoseDueSlots.resolve(store: store, nowSec: now + week, zone: .utc)
    #expect(next.takeable?.slotKey == "sched:coffee:2027-01-22")
}


private let weeklyWindowCases: [(Int, Bool)] = [
    (4 * 3_600, false), (8 * 3_600 - 1, false), (8 * 3_600, true),
    (2 * 86_400 + 20 * 3_600, true), (2 * 86_400 + 20 * 3_600 + 1, false),
]

@Test(arguments: weeklyWindowCases)
func widgetUsesTheActualWeeklyWindow(offset: Int, due: Bool) async throws {
    let day = try #require(PkLocalDate(iso: "2026-12-08"))
    let midnight = day.atStartOfDay(.utc)
    let tick = midnight + 20 * 3_600
    let now = midnight + Int64(offset)
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { now })
    let schedule = try DoseSchedule(id: "coffee", compoundId: "caffeine", startEpochSec: tick - 7 * 86_400,
                                    steps: [.init(stepIndex: 0, doseQuantity: DoseQuantity(50, .mg),
                                                  intervalHours: 168, durationDays: 365)])
    try await store.upsertSchedule(schedule)
    let state = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .utc)
    #expect(state.takeable?.slotKey == (due ? "sched:coffee:2026-12-08" : nil))
    #expect(state.takeable?.dueAtSec == (due ? tick : nil))
}
