import Foundation
@testable import GooseBiohack
import Testing

// R6-05a `GooseBiohack/Commit`: the widget's scheduled-dose commit, its 15-minute Undo, and two processes on one file.

private let commitNowSec: Int64 = 1_765_000_000
private let commitNowMs = commitNowSec * 1_000

private func caffeineSchedule(_ id: String = "s1", compound: String = PkCompoundCatalog.caffeine.id) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: commitNowSec - 2 * 86_400,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365)])
}

private func seeded(_ store: some BiohackStore, stock: Double = 1_000) async throws {
    try await store.upsertSchedule(try caffeineSchedule())
    try await store.upsertInventory(try PkInventoryItem(compoundId: PkCompoundCatalog.caffeine.id, unitLabel: "mg", remainingAmount: stock))
}

private func remaining(_ store: some BiohackStore) async throws -> Double? {
    try await store.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount
}

private var today: String { DoseDueSlots.logicalDay(nowSec: commitNowSec, zone: storeZone).description }

@Test func doubleTapTakenLogsOneRowAndDebitsStockOnce() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("goose_biohack.sqlite"), zone: storeZone, clock: fixedClock,
                                           observesSuspensionNotifications: true)
        try await seeded(store)
        let first = try await IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs, zone: storeZone)
        guard case .committed(let receipt) = first else { Issue.record("first tap: \(first)"); return }
        #expect(receipt.slotKey == "sched:s1:\(today)")
        #expect(receipt.creditedStock == 200)
        let second = try await IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs + 300,
                                                            zone: storeZone)
        #expect(second == .alreadyLogged)
        #expect(try await store.listAllDoses().count == 1)
        #expect(try await store.findDoseByExternalRef(receipt.slotKey)?.id == receipt.doseId)
        #expect(try await remaining(store) == 800)
    }
}

@Test func undoInsideTheWindowRestoresStockAndFreesTheSlot() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("goose_biohack.sqlite"), zone: storeZone, clock: fixedClock)
        try await seeded(store)
        guard case .committed(let receipt) = try await IntakeCommit.takeOne(
            scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs, zone: storeZone) else { Issue.record("no commit"); return }
        let lastMoment = receipt.committedAtMs + IntakeCommit.undoWindowMs - 1
        #expect(try await store.takeBack(doses: [receipt.doseId], nowMs: lastMoment) == .done)
        #expect(try await store.listAllDoses().isEmpty)
        #expect(try await remaining(store) == 1_000)
        #expect(try await store.takeBack(doses: [receipt.doseId], nowMs: lastMoment) == .notFound)
        #expect(try await remaining(store) == 1_000)

        // Re-take after Undo is a fresh log, not a replay of the undone one.
        let retake = try await IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: store, nowMs: lastMoment, zone: storeZone)
        guard case .committed(let again) = retake else { Issue.record("re-take: \(retake)"); return }
        #expect(again.doseId != receipt.doseId)
        #expect(try await store.listAllDoses().map(\.id) == [again.doseId])
        #expect(try await remaining(store) == 800)
    }
}

@Test func undoAfterFifteenMinutesIsRefused() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("goose_biohack.sqlite"), zone: storeZone, clock: fixedClock)
        try await seeded(store)
        guard case .committed(let receipt) = try await IntakeCommit.takeOne(
            scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs, zone: storeZone) else { Issue.record("no commit"); return }
        #expect(IntakeCommit.undoWindowMs == 900_000)
        #expect(try await store.takeBack(doses: [receipt.doseId], nowMs: receipt.committedAtMs + IntakeCommit.undoWindowMs) == .tooLate)
        // A clock that went backwards is not "inside" the window either.
        #expect(try await store.takeBack(doses: [receipt.doseId], nowMs: receipt.committedAtMs - 1) == .tooLate)
        #expect(try await store.listAllDoses().map(\.id) == [receipt.doseId])
        #expect(try await remaining(store) == 800)
    }
}

@Test func widgetAndAppStoresOnOneFileSeeEachOtherWithoutBusyFailures() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite")
        let app = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock, observesSuspensionNotifications: true)
        let widget = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock, observesSuspensionNotifications: true)
        try await seeded(app)

        let clock = ContinuousClock()
        let start = clock.now
        guard case .committed(let receipt) = try await IntakeCommit.takeOne(
            scheduleId: "s1", dayIso: today, store: widget, nowMs: commitNowMs, zone: storeZone) else { Issue.record("no commit"); return }
        var seen: DoseEvent?
        while seen == nil, clock.now - start < .seconds(1) {
            seen = try await app.findDoseByExternalRef(receipt.slotKey)
        }
        #expect(seen?.id == receipt.doseId)
        #expect(clock.now - start <= .seconds(1))
        #expect(try await remaining(app) == 800)

        // Both "processes" tap the re-opened slot at once: one commit, one no-op, no SQLITE_BUSY thrown.
        #expect(try await app.takeBack(doses: [receipt.doseId], nowMs: commitNowMs + 1) == .done)
        async let a = IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: app, nowMs: commitNowMs + 2, zone: storeZone)
        async let w = IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: widget, nowMs: commitNowMs + 2, zone: storeZone)
        let results = try await [a, w]
        #expect(results.filter { if case .committed = $0 { true } else { false } }.count == 1)
        #expect(results.contains(.alreadyLogged))
        #expect(try await app.listAllDoses().count == 1)
        #expect(try await widget.listAllDoses().count == 1)
        #expect(try await remaining(widget) == 800)
    }
}

@Test func dueSlotsKeepTheHonestFloorAndHonourSnooze() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await seeded(store)
    let one = try await DoseDueSlots.resolve(store: store, nowSec: commitNowSec, zone: storeZone)
    #expect(one.dayIso == today)
    #expect(one.due.map(\.slotKey) == ["sched:s1:\(today)"])
    #expect(one.takeable?.scheduleId == "s1")
    #expect(DoseDueSlots.overdueAfterSec == 1_800)
    let dueAt = try #require(one.due.first?.dueAtSec)
    #expect(one.due.first?.isOverdue(nowSec: dueAt + 1_799) == false)
    #expect(one.due.first?.isOverdue(nowSec: dueAt + 1_800) == true)

    // Snoozed: the dose is as due as before and can be taken. Only the time its reminder comes again is beside it.
    let slot = try #require(one.due.first).slotKey, until = commitNowSec + 900
    #expect(try await DoseSnoozes.start(slot, tappedAtSec: commitNowSec, store: store, nowSec: commitNowSec, zone: storeZone) == until)
    let snoozed = try await DoseDueSlots.resolve(store: store, nowSec: commitNowSec, zone: storeZone)
    #expect(snoozed.due.map(\.slotKey) == [slot] && snoozed.takeable?.snoozedUntilSec == until)
    #expect(snoozed.dueGroups.flatMap(\.doses).map(\.snoozedUntilSec) == [until])
    #expect(snoozed.wakeAtSec == until)
    let ended = try await DoseDueSlots.resolve(store: store, nowSec: until, zone: storeZone)
    #expect(ended.takeable?.slotKey == slot && ended.takeable?.snoozedUntilSec == nil)
    // It is not for a dose whose time has not come.
    let early = try await DoseDueSlots.resolve(store: store, nowSec: dueAt - 60, zone: storeZone)
    #expect(early.due.map(\.snoozedUntilSec) == [nil])

    // Two due, or an unknown compound: no card offers one tap for them all.
    try await store.upsertSchedule(try caffeineSchedule("s2", compound: "mystery-tincture"))
    let two = try await DoseDueSlots.resolve(store: store, nowSec: commitNowSec, zone: storeZone)
    #expect(two.due.count == 2 && two.takeable == nil)
    // A dose is stored as its card had it, or not at all. A tap that does not say what its card had stores nothing.
    let planned = try #require(two.due.first { $0.scheduleId == "s1" })
    await #expect(throws: PkInvalidArgument.self) {
        try await IntakeCommit.takeDue(slotKeys: [planned.slotKey], shown: [:], store: store, nowMs: commitNowMs, zone: storeZone)
    }
    let other = ShownDose(compoundId: planned.compoundId, amount: 100, unit: .mg, route: planned.route, formulation: planned.formulation, dueAtSec: planned.dueAtSec)
    await #expect(throws: DoseStackCommitError.self) {
        try await IntakeCommit.takeDue(slotKeys: [planned.slotKey], shown: [planned.slotKey: other], store: store, nowMs: commitNowMs, zone: storeZone)
    }
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await store.deleteSchedule("s1"))
    let unknown = try await DoseDueSlots.resolve(store: store, nowSec: commitNowSec, zone: storeZone)
    #expect(unknown.due.count == 1 && unknown.due.first?.spec == nil && unknown.takeable == nil)

    // Another day's slot is refused even when the schedule is takeable today.
    #expect(try await IntakeCommit.takeOne(scheduleId: "s2", dayIso: "1999-01-01", store: store, nowMs: commitNowMs,
                                                   zone: storeZone) == .notTakeable)
}

@Test func loggedDoseMovesTheScheduleToUpcoming() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await seeded(store)
    _ = try await IntakeCommit.takeOne(scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs, zone: storeZone)
    let after = try await DoseDueSlots.resolve(store: store, nowSec: commitNowSec + 60, zone: storeZone)
    #expect(after.due.isEmpty)
    #expect(after.next?.scheduleId == "s1")
    #expect(after.next?.atSec == commitNowSec + 86_400)
    #expect(after.wakeAtSec == commitNowSec + 86_400)
}

@Test func undoReceiptRoundTripsAsJson() throws {
    let receipt = IntakeUndoReceipt(doseId: "d", slotKey: "sched:s1:2026-12-10", scheduleId: "s1", compoundId: "caffeine",
                                    compoundName: "Caffeine", creditedStock: 200, committedAtMs: commitNowMs)
    #expect(try JSONDecoder().decode(IntakeUndoReceipt.self, from: JSONEncoder().encode(receipt)) == receipt)
    #expect(receipt.undoClosesAtMs == commitNowMs + 900_000)
}

// The logical day rolls at wall-clock 04:00. Scheduled civil times use the same gap and overlap
// behavior as java.time: a gap shifts forward by its length, and an overlap takes the earlier offset.

private let newYork = PkZone.timeZone(TimeZone(identifier: "America/New_York")!)

/// 2026-03-01T02:30 EST and 2026-10-25T01:30 EDT: start times that fall in the spring gap and the autumn overlap.
private let springStartSec: Int64 = 1_772_350_200
private let fallStartSec: Int64 = 1_792_906_200

private func newYorkSchedule(_ startSec: Int64, intervalHours: Double = 24) throws -> DoseSchedule {
    try DoseSchedule(id: "ny", compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: startSec,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: intervalHours, durationDays: 365)])
}

/// The 04:00 wall-clock rollover on an ordinary day and on both DST transition days.
@Test(arguments: [
    (Int64(1_772_985_600), "2026-03-08"), // 12:00 EDT on the spring-forward day
    (1_772_958_600, "2026-03-08"),        // 04:30 EDT that morning: the new day has started
    (1_773_129_599, "2026-03-09"),        // 03:59:59 EDT: still yesterday
    (1_773_129_600, "2026-03-10"),        // 04:00:00 EDT: rolled over
    (1_793_519_999, "2026-10-31"),        // 02:59:59 EST on the fall-back day: still yesterday
    (1_793_520_000, "2026-10-31"),        // 03:00:00 EST: still yesterday
    (1_793_523_600, "2026-11-01"),        // 04:00:00 EST
])
func logicalDayRollsAtFourAcrossDst(nowSec: Int64, dayIso: String) {
    #expect(DoseDueSlots.logicalDay(nowSec: nowSec, zone: newYork).description == dayIso)
}

@Test func scheduledTimeMatchesJavaTimeInTheDstGapAndOverlap() async throws {
    // (now, start, that logical day's scheduled time) from java.time. A time before 04:00 is on the day's next date, so
    // the 02:30 and 01:30 doses below are the ones still to come that night.
    let cases: [(Int64, Int64, Int64)] = [
        (1_772_902_800, springStartSec, 1_772_955_000), // 03-07 12:00 EST: 02:30 does not exist on 03-08, so 03:30 EDT
        (1_772_955_900, springStartSec, 1_772_955_000), // 03-08 03:45 EDT, still logical 03-07: the same slot
        (1_773_072_000, springStartSec, 1_773_124_200), // 03-09 12:00 EDT: 03-10 02:30 EDT
        (1_793_462_400, fallStartSec, 1_793_511_000),   // 10-31 12:00 EDT: 01:30 happens twice on 11-01, the earlier, EDT
        (1_793_462_400, springStartSec, 1_793_518_200), // 10-31 12:00 EDT: 11-01 02:30 EST
    ]
    for (nowSec, startSec, scheduledSec) in cases {
        let store = try SqliteBiohackStore(path: nil, zone: newYork, clock: { nowSec })
        try await store.upsertSchedule(try newYorkSchedule(startSec))
        let state = try await DoseDueSlots.resolve(store: store, nowSec: nowSec, zone: newYork)
        #expect(state.dayIso == DoseDueSlots.logicalDay(nowSec: nowSec, zone: newYork).description)
        #expect(state.due.map(\.dueAtSec) == [scheduledSec], "now \(nowSec) start \(startSec)")
        #expect(state.due.first?.slotKey == "sched:ny:\(state.dayIso)")
    }
}

@Test func anIntervalIsWholeDays() async throws {
    // Half a second over a week is a week. The slots are named by their days, and each is at the time of the first.
    let week: Int64 = 7 * 86_400
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await store.upsertSchedule(try DoseSchedule(
        id: "s1", compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: commitNowSec - 2 * week,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 604_800.5 / 3_600, durationDays: 365)]))
    guard case .committed(let receipt) = try await IntakeCommit.takeOne(
        scheduleId: "s1", dayIso: today, store: store, nowMs: commitNowMs, zone: storeZone
    ) else { Issue.record("no commit"); return }
    #expect(receipt.slotKey == "sched:s1:\(today)")
    let next = DoseDueSlots.logicalDay(nowSec: commitNowSec + week, zone: storeZone).description
    for now in [commitNowSec + week - 1, commitNowSec + week] {
        let state = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: storeZone)
        #expect(state.due.map(\.slotKey) == ["sched:s1:\(next)"] && state.due.first?.dueAtSec == commitNowSec + week)
    }
}
