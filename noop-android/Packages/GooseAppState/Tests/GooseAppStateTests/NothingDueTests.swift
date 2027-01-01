import Testing
@testable import GooseAppState
import GooseBiohack

// Skipping the only dose that is due leaves nothing due. The snapshots used to work the dose out again (DOSES-107). Snoozing it
// leaves it due: a page that is given the store's list never says that nothing is left to take (TODAY-078).

private let midnight = PkLocalDate(iso: "2026-03-08")!.atStartOfDay(.utc)
private let nine = midnight + 9 * 3_600
private let coffee = GooseScheduleRecord(id: "am", compoundId: "caffeine", startEpochSec: nine - 3 * 86_400,
                                         steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 90)])

private func today(_ due: GooseDueList?, skipped: Set<String> = []) throws -> TodaySnapshot {
    try TodaySnapshot.build(TodayInputs(zone: .utc, nowEpochSec: nine, doses: [], schedules: [coffee], due: due, skippedSlotKeys: skipped))
}

private func substances(_ due: GooseDueList?, skipped: Set<String> = []) throws -> SubstancesSnapshot {
    try SubstancesSnapshot.build(SubstancesInputs(
        zone: .utc, riverStartEpochSec: midnight, riverEndEpochSec: midnight + 86_400, nowEpochSec: nine, doses: [],
        schedules: [coffee], due: due, skippedSlotKeys: skipped))
}

@Test func theOnlyDueDoseStaysWhenSnoozedAndLeavesWhenSkipped() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.upsertSchedule(try coffee.schedule())
    let given = GooseDueList(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc))
    let slot = try #require(given.checkIns.first)
    // Given or worked out, the open slot is the same one.
    #expect(given.checkIns == (try today(nil).dueCheckIns))
    #expect(try today(given).dueGroups.flatMap(\.items).map(\.slotKey) == [slot.slotKey])

    #expect(try await DoseSnoozes.start(slot.slotKey, tappedAtSec: nine, store: store, nowSec: nine, zone: .utc) == nine + 900)
    let snoozed = GooseDueList(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc))
    #expect(snoozed == given)
    #expect(try today(snoozed).dueCheckIns == [slot] && substances(snoozed).dueCheckIns == [slot])

    try await store.suppressExternalRef(slot.slotKey, reason: "slot_skipped", suppressedAtEpochSec: nil)
    let skipped = GooseDueList(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc))
    let page = try today(skipped)
    #expect(page.dueGroups.isEmpty && page.dueCheckIns.isEmpty)
    #expect(try substances(skipped).dueCheckIns.isEmpty)

    // The sample has no store, so it names the slots it has skipped.
    let sample = try today(nil, skipped: [slot.slotKey])
    #expect(sample.dueGroups.isEmpty && sample.dueCheckIns.isEmpty)
    #expect(try substances(nil, skipped: [slot.slotKey]).dueCheckIns.isEmpty)
}
