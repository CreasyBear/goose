import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// A snooze belongs to one due dose. It ends when that dose is taken or skipped, 15 minutes after the tap, or at 04:00, and by
// nothing else (TODAY-078, TODAY-079).

private let perth = PkZone.fixed(offsetSec: 28_800)

/// `24T21:15` in December 2026, on the clock in Perth.
private func at(_ text: String) -> Int64 {
    let parts = text.split(separator: "T"), clock = parts[1].split(separator: ":").compactMap { Int64($0) }
    return PkLocalDate(iso: "2026-12-\(parts[0])")!.atStartOfDay(perth) + clock[0] * 3_600 + clock[1] * 60
}

private func schedule(_ id: String, _ compound: String, _ amount: Double, from start: String, every hours: Double = 24, route: Route = .oral) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: at(start),
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(amount, .mg), intervalHours: hours, durationDays: 365)], route: route)
}

private let coffee = "sched:coffee:2026-12-24", rhodiola = "sched:rhodiola:2026-12-24", weekly = "sched:weekly:2026-12-23"

/// Caffeine at 21:00 and rhodiola at 21:20, every day.
private func journal(_ path: String? = nil) async throws -> SqliteBiohackStore {
    let store = try SqliteBiohackStore(path: path, zone: perth, clock: { at("24T21:00") }, observesSuspensionNotifications: false)
    try await store.upsertSchedule(schedule("coffee", "caffeine", 200, from: "21T21:00"))
    try await store.upsertSchedule(schedule("rhodiola", "rhodiola_rosea", 300, from: "21T21:20"))
    return store
}

private func tap(_ store: SqliteBiohackStore, _ slot: String, _ tapped: Int64, now: Int64? = nil) async throws -> Int64? {
    try await DoseSnoozes.start(slot, tappedAtSec: tapped, store: store, nowSec: now ?? tapped, zone: perth)
}

private func state(_ store: SqliteBiohackStore, _ now: Int64, _ zone: PkZone = perth) async throws -> DoseDueState {
    try await DoseDueSlots.resolve(store: store, nowSec: now, zone: zone)
}

/// The slots that are open at `now`, each with the end of its snooze, or 0 when its reminder is not put off.
private func open(_ store: SqliteBiohackStore, _ now: Int64) async throws -> [String: Int64] {
    Dictionary(uniqueKeysWithValues: try await state(store, now).due.map { ($0.slotKey, $0.snoozedUntilSec ?? 0) })
}

private func typed(_ id: String, _ compound: String, _ amount: Double, _ taken: Int64) throws -> DoseEvent {
    try DoseEvent(id, compound, compound, amount, taken, 5, route: .oral, utcOffsetSeconds: 28_800)
}

@Test func aSnoozeIsForTheOneDoseThatIsDueAndEndsAtItsTime() async throws {
    try await withScratch { dir in
        let store = try await journal(dir.path("goose_biohack.sqlite")), until = at("24T21:30")
        #expect(try await tap(store, rhodiola, at("24T21:15")) == nil, "it is only coming up")
        #expect(try await tap(store, "sched:coffee:2026-12-23", at("24T21:15")) == nil, "yesterday's button")
        #expect(try await tap(store, coffee, at("24T21:15")) == until)

        // The widget opens the same journal by itself.
        let widget = try SqliteBiohackStore(path: dir.path("goose_biohack.sqlite"), zone: perth, clock: { at("24T21:20") })
        let both = try await state(widget, at("24T21:20"))
        #expect(both.due.map(\.slotKey) == [coffee, rhodiola] && both.due.map(\.snoozedUntilSec) == [until, nil])
        #expect(both.counts(nowSec: at("24T21:20")).due == 2 && both.wakeAtSec == until)

        let ended = try await open(widget, until)
        #expect(ended == [coffee: 0, rhodiola: 0])
        try await widget.close()
        try await store.close()
    }
}

/// Between the write and the Undo nobody reads the due list.
@Test func theWriteThatTakesOrSkipsADoseEndsItsSnoozeAndUndoBringsNoneBack() async throws {
    let store = try await journal(), tapped = at("24T21:21"), later = at("24T21:23")
    for way in ["take", "skip", "typed by hand"] {
        #expect(try await tap(store, coffee, tapped) == tapped + 900, "\(way)")
        #expect(try await tap(store, rhodiola, tapped) == tapped + 900, "\(way)")
        switch way {
        case "take":
            guard case .committed(let receipt) = try await IntakeCommit.takeOne(
                scheduleId: "coffee", dayIso: "2026-12-24", store: store, nowMs: later * 1_000, zone: perth) else { Issue.record("not taken"); return }
            // A tap on an old notice, on the dose that was just taken.
            #expect(try await tap(store, coffee, later) == nil)
            #expect(try await store.takeBack(doses: [receipt.doseId], nowMs: later * 1_000 + 1_000) == .done)
        case "skip":
            try await store.suppressExternalRef(coffee, reason: BiohackStoreConstants.suppressionReasonSlotSkipped, suppressedAtEpochSec: later)
            #expect(try await store.unsuppressExternalRef(coffee))
        default:
            // Its save names no slot. The journal counts it to one.
            try await store.logDose(typed("hand", "caffeine", 200, later))
            #expect(try await store.deleteDose("hand"))
        }
        let left = try await open(store, later)
        #expect(left == [coffee: 0, rhodiola: tapped + 900], "\(way)")
    }
}

/// Its program was deleted, or changed so that today has no dose, and came back. Other doses are written meanwhile.
@Test func aSlotThatIsMissingIsNeitherTakenNorSkipped() async throws {
    let store = try await journal(), tapped = at("24T21:01")
    #expect(try await tap(store, coffee, tapped) == tapped + 900)
    #expect(try await store.deleteSchedule("coffee"))
    try await store.logDose(typed("one", "magnesium_glycinate", 200, at("24T21:03")))
    try await store.upsertSchedule(schedule("coffee", "caffeine", 200, from: "21T21:00"))
    #expect(try await open(store, at("24T21:04"))[coffee] == tapped + 900)

    try await store.upsertSchedule(schedule("coffee", "caffeine", 200, from: "21T21:00", every: 168))
    try await store.logDose(typed("two", "magnesium_glycinate", 200, at("24T21:05")))
    #expect(try await open(store, at("24T21:05"))[coffee] == nil)
    try await store.upsertSchedule(schedule("coffee", "caffeine", 200, from: "21T21:00"))
    #expect(try await open(store, at("24T21:06"))[coffee] == tapped + 900)
}

/// A weekly dose can be taken for 48 hours, so it is still due when the day of the tap ends.
@Test func theDayOfTheTapEndsASnoozeAndNoOtherZoneBringsItBack() async throws {
    let store = try await journal()
    try await store.upsertSchedule(schedule("weekly", "tirzepatide_sc", 2.5, from: "23T21:00", every: 168, route: .subcutaneous))
    let four = at("25T04:00")
    #expect(try await tap(store, weekly, at("25T03:55")) == four)
    #expect(try await open(store, four - 1)[weekly] == four)
    #expect(try await open(store, four)[weekly] == 0, "it is still due")
    let east = try await state(store, four + 60, .fixed(offsetSec: 32_400))
    #expect(east.due.allSatisfy { $0.snoozedUntilSec == nil })
    // Tapped a second before 04:00, and asked two seconds later.
    #expect(try await tap(store, weekly, four - 1, now: four + 1) == nil)
    #expect(try await open(store, four + 1)[weekly] == 0)
}

/// Tapped while the clock was two hours ahead. It would last until it was that late.
@Test func aSnoozeFromAWrongClockDoesNotHoldTheReminderBack() async throws {
    let store = try await journal()
    #expect(try await tap(store, coffee, at("24T23:15")) == at("24T23:30"))
    #expect(try await open(store, at("24T21:16"))[coffee] == 0)
    #expect(try await tap(store, coffee, at("24T21:16")) == at("24T21:31"))
    #expect(try await open(store, at("24T21:17"))[coffee] == at("24T21:31"))
}

/// What a phone kept before the update: the tap and 15 minutes, by slot key.
/// The first tap waited while the journal was busy, and the second went ahead. The first must not take the other dose's snooze with it.
@Test func aTapThatWaitedDropsNoSnoozeThatCameAfterIt() async throws {
    let store = try await journal()
    #expect(try await tap(store, rhodiola, at("24T21:25")) == at("24T21:40"))
    #expect(try await tap(store, coffee, at("24T21:15"), now: at("24T21:16")) == at("24T21:30"))
    #expect(try await open(store, at("24T21:26")) == [coffee: at("24T21:30"), rhodiola: at("24T21:40")])

    // One of tomorrow, from a clock that ran ahead, holds nothing, so it does not win from a tap of today either.
    _ = try await store.putOff([coffee: at("25T21:15")], nowSec: at("25T21:00"))
    #expect(try await tap(store, coffee, at("24T21:35")) == at("24T21:50"))
    #expect(try await open(store, at("24T21:36"))[coffee] == at("24T21:50"))
}

@Test func thePhonesOwnSnoozesAreHandedOverAndNoneOutlastsItsLimits() async throws {
    let store = try await journal()
    try await store.upsertSchedule(schedule("weekly", "tirzepatide_sc", 2.5, from: "23T21:00", every: 168, route: .subcutaneous))
    try await store.logDose(typed("hand", "rhodiola_rosea", 300, at("24T21:21")))
    let now = at("24T21:22")
    let kept = [coffee: at("24T21:33"), rhodiola: at("24T21:35"), weekly: at("24T21:20"), "dose-0123": at("24T21:35")]
    for _ in 1...2 { #expect(try await DoseSnoozes.takeOver(kept, store: store, nowSec: now, zone: perth) == 1) }
    #expect(try await open(store, now) == [coffee: at("24T21:33"), weekly: 0])
    // Kept at 03:55 by a build that did not stop at 04:00.
    #expect(try await DoseSnoozes.takeOver([weekly: at("25T04:10")], store: store, nowSec: at("25T03:57"), zone: perth) == 1)
    #expect(try await open(store, at("25T03:58"))[weekly] == at("25T04:00"))
    #expect(try await DoseSnoozes.takeOver([weekly: at("25T04:10")], store: store, nowSec: at("25T04:01"), zone: perth) == 0)
}

@Test func aSnoozeIsInNoBackupAndHasNoUndo() async throws {
    try await withScratch { dir in
        let store = try await journal(dir.path("goose_biohack.sqlite")), now = at("24T21:10")
        let undos = try await store.undoable(nowMs: now * 1_000).count
        #expect(try await tap(store, coffee, now) == now + 900)
        #expect(try await store.readTwinStateJson(key: DoseSnoozes.stateKey) != nil)
        #expect(try await store.undoable(nowMs: now * 1_000).count == undos)

        #expect(try await store.exportBackupJson(nowMs: now * 1_000).contains(DoseSnoozes.stateKey) == false)
        #expect(try await store.snapshotTo(dir.path("backup.sqlite")))
        let backup = try DatabaseQueue(path: dir.path("backup.sqlite"))
        let rows = try await backup.read { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM goose_twin_state WHERE state_key = ?", arguments: [DoseSnoozes.stateKey])
        }
        #expect(rows == 0)
        #expect(try await open(store, now)[coffee] == now + 900, "a backup changes nothing in the journal")
        try backup.close()
        try await store.close()
    }
}
