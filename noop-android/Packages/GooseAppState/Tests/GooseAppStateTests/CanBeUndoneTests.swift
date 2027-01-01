import Foundation
import GRDB
import GooseBiohack
import StrandCore
import Testing
import WhoopStore
@testable import GooseAppState

// "Can be undone" is one list from two stores: the journal's doses, and what the user did to a workout, a night, a nap, a recording, an
// answer or an own food. What each store puts back is tested where it is stored (`CoreUndoOpsTests`, `UndoLogTests`).

private let sunday = PkLocalDate(iso: "2026-12-20")!.atStartOfDay(.utc)
private let nowMs = (sunday + 21 * 3_600) * 1_000

private func tap(_ thing: UndoTap.Thing, _ act: UndoTap.Act, name: String = "", hour: Int64? = nil, day: String? = nil) -> UndoTap {
    UndoTap(thing, act, id: "strap:\(thing.rawValue)", name: name, moment: hour.map { Int(sunday + $0 * 3_600) }, day: day, nowMs: nowMs)
}

private func named(_ tap: UndoTap) -> String { CanBeUndone.operation(tap, zone: .utc, nowMs: nowMs).name }

@Test func eachThingIsNamedAsItsPageNamesIt() {
    #expect(named(tap(.workout, .deleted, name: "Cycling", hour: 17)) == "Cycling, Sun 20 Dec, 17:00")
    #expect(named(tap(.night, .deleted, hour: -1, day: "2026-12-20")) == "Night, Sun 20 Dec", "a night is of the day it ends on")
    #expect(named(tap(.nap, .added, hour: 14, day: "2026-12-20")) == "Nap, Sun 20 Dec, 14:00")
    #expect(named(tap(.recording, .deleted, hour: 9)) == "ECG recording, Sun 20 Dec, 09:00")
    #expect(named(tap(.answer, .deleted, name: "Late meal?", day: "2026-12-19")) == "Late meal, Sat 19 Dec")
    #expect(named(tap(.food, .deleted, name: "Müsli")) == "Müsli")
}

@Test func theListHasBothStoresNewestFirst() async throws {
    // The dose is logged at 20:59, between the two deletes.
    let strap = try await WhoopStore.inMemory(), journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nowMs / 1_000 - 60 })
    try await journal.logDose(try DoseEvent("d", "caffeine", "Caffeine", 80, sunday + 20 * 3_600, 5.5))
    let dose = try #require(try await journal.undoable(nowMs: nowMs).first).id
    try await strap.upsertJournal([JournalEntry(day: "2026-12-19", question: "Late meal?", answeredYes: true, notes: nil)], deviceId: "noop-journal")
    let answer = try #require(try await strap.deleteJournal(deviceId: "noop-journal", day: "2026-12-19", question: "Late meal?", nowMs: nowMs - 30_000))
    _ = try await strap.saveCustomFood(CustomFood(id: "own:1", name: "Müsli", per100g: ["energy_kcal": 430], origin: .own, createdAt: 1, updatedAt: 1))
    let food = try #require(try await strap.deleteCustomFood(id: "own:1", nowMs: nowMs - 90_000))

    let all = try await CanBeUndone.list(strap: strap, journal: journal, zone: .utc, nowMs: nowMs)
    #expect(all.map(\.id) == [answer.id, dose, food.id])
    #expect(all.map { CanBeUndone.isOfTheStrap($0.id) } == [true, false, true])
    #expect(all.first?.day == "2026-12-19" && all.first?.kind == "answer.deleted")
    // One store that is not open holds back nothing of the other.
    #expect(try await CanBeUndone.list(strap: strap, journal: nil, zone: .utc, nowMs: nowMs).map(\.id) == [answer.id, food.id])
    #expect(try await CanBeUndone.list(strap: nil, journal: journal, zone: .utc, nowMs: nowMs).map(\.id) == [dose])

    let done = try await CanBeUndone.undo(answer.id, strap: strap, zone: .utc, nowMs: nowMs)
    #expect(done.answer == .done && done.day == "2026-12-19")
    let twice = try await CanBeUndone.undo(answer.id, strap: strap, zone: .utc, nowMs: nowMs)
    #expect(twice.answer == .notFound && twice.day == nil)
}

@Test func pinnedSampleClockPreservesNightUndoAcrossReopenAndTargetedUndoKeepsUnrelatedOperations() async throws {
    let sampleNowMs: Int64 = 1_797_944_400_000 // Tue 22 Dec 2026, 21:00 AWST
    let perth = PkZone.fixed(offsetSec: 8 * 3_600)
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("can-be-undone-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let strapPath = folder.appendingPathComponent("whoop_store.sqlite").path
    let journalPath = folder.appendingPathComponent("goose_biohack.sqlite").path

    let strap = try await WhoopStore(path: strapPath, clockNowMs: { sampleNowMs })
    let journal = try SqliteBiohackStore(path: journalPath, zone: perth, clock: { sampleNowMs / 1_000 - 120 })
    try await journal.logDose(try DoseEvent("d-sample", "caffeine", "Caffeine", 100, sampleNowMs / 1_000 - 3_600, 5.5))
    let doseOpId = try #require(try await journal.undoable(nowMs: sampleNowMs).first).id

    _ = try await strap.saveCustomFood(CustomFood(
        id: "own:oats", name: "Rolled Oats", per100g: ["energy_kcal": 380], origin: .own, createdAt: 1, updatedAt: 1
    ))
    let foodTap = try #require(try await strap.deleteCustomFood(id: "own:oats", nowMs: sampleNowMs - 60_000))

    // 2026-12-22 06:00..13:40 UTC (14:00..21:40 AWST), using `StoreReader.sleepEndDayKey` so parallel test runners
    // resolve the exact logical day regardless of the host runner's ambient `HostTimeZone`.
    let nightStart = Int(PkLocalDate(iso: "2026-12-22")!.atStartOfDay(.utc)) + 6 * 3_600
    let nightEnd = nightStart + 460 * 60
    let nightDay = StoreReader.sleepEndDayKey(nightEnd)
    _ = try await strap.upsertDailyMetrics([
        DailyMetric(day: nightDay, totalSleepMin: 460.0, efficiency: 0.9073, deepMin: 92.0, remMin: 110.0,
                    lightMin: 258.0, disturbances: 2, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 62.8, exerciseCount: 1),
    ], deviceId: "my-whoop")
    _ = try await strap.upsertSleepSessions([
        CachedSleepSession(startTs: nightStart, endTs: nightEnd, efficiency: 0.9073, restingHr: 50, avgHrv: 91.0,
                           stagesJSON: #"[{"end":\#(nightEnd),"stage":"light","start":\#(nightStart)}]"#, deviceId: "my-whoop"),
    ], deviceId: "my-whoop")
    let nightRef = NightRef(
        ownerId: "my-whoop", startTs: nightStart, endTs: nightEnd, originKind: "healthImport",
        logicalDay: nightDay, groupStartTs: nightStart, groupEndTs: nightEnd
    )
    let nightTap = try await CoreSleepActions.deleteNight(nightRef, store: strap)
    #expect(nightTap.madeAtMs == sampleNowMs && nightTap.endsAtMs == sampleNowMs + UndoTap.windowMs)
    #expect(try await strap.dailyMetrics(deviceId: "my-whoop", from: nightDay, to: nightDay).first?.totalSleepMin == nil)

    try strap.close()
    try await journal.close()

    let reopenedStrap = try await WhoopStore(path: strapPath, clockNowMs: { sampleNowMs })
    let reopenedJournal = try SqliteBiohackStore(path: journalPath, zone: perth, clock: { sampleNowMs / 1_000 })
    defer { try? reopenedJournal.closeAllConnections() }

    let listed = try await CanBeUndone.list(strap: reopenedStrap, journal: reopenedJournal, zone: perth)
    #expect(listed.map(\.id) == [nightTap.id, foodTap.id, doseOpId])
    #expect(listed.first?.kind == "night.deleted" && listed.first?.day == nightDay)

    let undone = try await CanBeUndone.undo(nightTap.id, strap: reopenedStrap, zone: perth)
    #expect(undone.answer == .done && undone.day == nightDay)
    let restoredMetric = try #require(try await reopenedStrap.dailyMetrics(deviceId: "my-whoop", from: nightDay, to: nightDay).first)
    #expect(restoredMetric.totalSleepMin == 460.0 && restoredMetric.efficiency == 0.9073 && restoredMetric.recovery == 82.0)
    #expect(restoredMetric.steps == nil)
    let remaining = try await CanBeUndone.list(strap: reopenedStrap, journal: reopenedJournal, zone: perth)
    #expect(remaining.map(\.id) == [foodTap.id, doseOpId])
}

@Test func journalUndoUsesItsOwnClockWhenTheStrapClockIsAhead() async throws {
    let strap = try await WhoopStore.inMemory(clockNowMs: { nowMs + 2 * UndoTap.windowMs })
    let journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nowMs / 1_000 })
    try await journal.logDose(try DoseEvent("d-clock", "caffeine", "Caffeine", 80, sunday + 20 * 3_600, 5.5))
    let dose = try #require(try await journal.undoable(nowMs: nowMs).first)
    #expect(try await CanBeUndone.list(strap: strap, journal: journal, zone: .utc).map(\.id) == [dose.id])
    #expect(try await CanBeUndone.list(strap: nil, journal: journal, zone: .utc).map(\.id) == [dose.id])
    #expect(try await CanBeUndone.list(strap: strap, journal: journal, zone: .utc, nowMs: dose.endsAtMs + 1).isEmpty)
}

@Test func workoutDeletionSurvivesLostResponseWithoutDeletingARestoredWorkout() async throws {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appendingPathComponent("workouts.sqlite").path
    var store = try await WhoopStore(path: path, clockNowMs: { nowMs })
    let start = Int(sunday)
    func row(_ time: Int) -> WorkoutRow {
        WorkoutRow(startTs: time, endTs: time + 900, sport: "Running", source: "manual", durationS: 900,
                   energyKcal: 100, avgHr: 140, maxHr: 152, strain: nil, distanceM: 2500, zonesJSON: nil,
                   notes: "Preserve me", steps: 2400)
    }
    let key = WorkoutKey(deviceId: "watch", startTs: start, sport: "Running")
    let sibling = WorkoutKey(deviceId: "watch", startTs: start + 3600, sport: "Running")
    let original = [row(start), row(sibling.startTs)]
    _ = try await store.upsertWorkouts(original, deviceId: "watch")
    // A failure after row deletion must roll the workout and Undo copy back together.
    try store.close()
    do {
        let fixture: any DatabaseWriter = try DatabaseQueue(path: path)
        defer { try? fixture.close() }
        try await fixture.write { db in
            try WhoopStore.set(db: db, key: "test", value: "sentinel")
            try db.execute(sql: """
                CREATE TRIGGER failReceipt BEFORE INSERT ON coreHostState
                WHEN NEW.key LIKE 'core.workout.delete.action.%' BEGIN SELECT RAISE(ABORT, 'receipt failed'); END
                """)
        }
    }
    store = try await WhoopStore(path: path, clockNowMs: { nowMs }, pruneUndoOnOpen: false)
    await #expect(throws: WorkoutWriteRefusal.self) {
        _ = try await CoreWrite.deleteWorkout(key, store: store, nowMs: nowMs, actionId: "tap", source: .live, expectedRevision: 0)
    }
    #expect(try await store.workouts(deviceId: "watch", from: start, to: sibling.startTs, limit: 10) == original)
    #expect(try await CanBeUndone.list(strap: store, journal: nil, zone: .utc).isEmpty)
    #expect(try CoreWrite.workoutDeleteRevision(store: store) == 0)
    try store.close()
    do {
        let fixture: any DatabaseWriter = try DatabaseQueue(path: path)
        defer { try? fixture.close() }
        try await fixture.write { db in try db.execute(sql: "DROP TRIGGER failReceipt") }
    }
    store = try await WhoopStore(path: path, clockNowMs: { nowMs }, pruneUndoOnOpen: false)
    let saved = try await CoreWrite.deleteWorkout(key, store: store, nowMs: nowMs, actionId: "tap", source: .live, expectedRevision: 0)
    #expect(!saved.replayed && saved.revision == 1 && saved.undoAvailable)
    try store.close()

    let reopened = try await WhoopStore(path: path, clockNowMs: { nowMs + 1000 })
    let replay = try await CoreWrite.deleteWorkout(key, store: reopened, nowMs: nowMs + 1000, actionId: "tap",
                                                   source: .live, expectedRevision: 0)
    #expect(replay.replayed && replay.tap == saved.tap && replay.revision == saved.revision)
    #expect(replay.undoAvailable)
    #expect(try CoreWrite.workoutDeleteRevision(store: reopened, actionId: "tap") == 0)
    #expect(try CoreWrite.workoutDeleteRevision(store: reopened, actionId: "next") == 1)
    #expect(try await reopened.workouts(deviceId: "watch", from: start, to: sibling.startTs, limit: 10) == [original[1]])
    #expect(try await CanBeUndone.list(strap: reopened, journal: nil, zone: .utc).map(\.id) == [saved.tap.id])
    await #expect(throws: CoreWrite.WorkoutDeleteError.conflictingActionId) {
        _ = try await CoreWrite.deleteWorkout(sibling, store: reopened, nowMs: nowMs, actionId: "tap", source: .live, expectedRevision: 0)
    }
    await #expect(throws: CoreWrite.WorkoutDeleteError.conflictingActionId) {
        _ = try await CoreWrite.deleteWorkout(key, store: reopened, nowMs: nowMs, actionId: "tap", source: .sample, expectedRevision: 0)
    }
    await #expect(throws: CoreWrite.WorkoutDeleteError.conflictingActionId) {
        _ = try await CoreWrite.deleteWorkout(key, store: reopened, nowMs: nowMs, actionId: "tap", source: .live, expectedRevision: 1)
    }
    await #expect(throws: CoreWrite.WorkoutDeleteError.staleRevision(expected: 0, actual: 1)) {
        _ = try await CoreWrite.deleteWorkout(sibling, store: reopened, nowMs: nowMs, actionId: "next", source: .live, expectedRevision: 0)
    }
    #expect(try await CanBeUndone.undo(saved.tap.id, strap: reopened, zone: .utc).answer == .done)
    try reopened.close()

    let restored = try await WhoopStore(path: path, clockNowMs: { nowMs + 2000 })
    defer { try? restored.close() }
    let afterUndo = try await CoreWrite.deleteWorkout(key, store: restored, nowMs: nowMs + 2000, actionId: "tap",
                                                      source: .live, expectedRevision: 0)
    #expect(afterUndo.replayed && afterUndo.tap == saved.tap)
    #expect(!afterUndo.undoAvailable && afterUndo.revision == saved.revision)
    #expect(try await restored.workouts(deviceId: "watch", from: start, to: sibling.startTs, limit: 10) == original)
    #expect(try await CanBeUndone.list(strap: restored, journal: nil, zone: .utc).isEmpty)
    #expect(try CoreWrite.workoutDeleteRevision(store: restored) == 1)
}

@Test(arguments: ["B", "A"])
func workoutDeleteReplayAfterDeviceEraseMatchesTheReopenedUndoList(erased: String) async throws {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appendingPathComponent("delete.sqlite").path
    let start = Int(sunday)
    let key = WorkoutKey(deviceId: "A", startTs: start, sport: "Running")
    let original = WorkoutRow(startTs: start, endTs: start + 900, sport: key.sport, source: "manual", durationS: 880,
                              energyKcal: 100, avgHr: 140, maxHr: 152, strain: 2, distanceM: 2500, zonesJSON: nil,
                              notes: "manual on A", steps: 2400)
    let saved: CoreWrite.WorkoutDeletion
    do {
        let store = try await WhoopStore(path: path, clockNowMs: { nowMs })
        defer { try? store.close() }
        _ = try await store.upsertWorkouts([original], deviceId: key.deviceId)
        let sensor = WorkoutRow(startTs: start, endTs: start + 600, sport: "Cycling", source: "whoop", durationS: 600,
                                energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil,
                                notes: nil, steps: nil)
        _ = try await store.upsertWorkouts([sensor], deviceId: "B")
        saved = try await CoreWrite.deleteWorkout(key, store: store, nowMs: nowMs, actionId: "delete-A",
                                                  source: .live, expectedRevision: 0)
        try #require(saved.undoAvailable && !saved.replayed && saved.revision == 1)
        let changed = try await store.deviceRegistry.clearRecordings(erased)
        #expect(changed)
    }
    let store = try await WhoopStore(path: path, clockNowMs: { nowMs + 1000 })
    defer { try? store.close() }
    let replay = try await CoreWrite.deleteWorkout(key, store: store, nowMs: store.clockNowMs(), actionId: "delete-A",
                                                   source: .live, expectedRevision: 0)
    let listed = try await CanBeUndone.list(strap: store, journal: nil, zone: .utc)
    #expect(replay.replayed && replay.revision == saved.revision && replay.tap == saved.tap)
    #expect(replay.undoAvailable == (erased == "B"))
    #expect(listed.map(\.id) == (erased == "B" ? [saved.tap.id] : []))
    let beforeUndo = try await store.workouts(deviceId: "A", from: start, to: start + 900, limit: 2)
    let other = try await store.workouts(deviceId: "B", from: start, to: start + 900, limit: 2)
    #expect(beforeUndo.isEmpty)
    #expect(other.map(\.sport) == (erased == "B" ? [] : ["Cycling"]))
    let first = try await CanBeUndone.undo(replay.tap.id, strap: store, zone: .utc)
    let again = try await CanBeUndone.undo(replay.tap.id, strap: store, zone: .utc)
    #expect(first.answer == (erased == "B" ? .done : .notFound))
    #expect(again.answer == .notFound)
    let final = try await CoreWrite.deleteWorkout(key, store: store, nowMs: store.clockNowMs(), actionId: "delete-A",
                                                  source: .live, expectedRevision: 0)
    #expect(final.replayed && final.tap == saved.tap && final.revision == 1 && !final.undoAvailable)
    let rows = try await store.workouts(deviceId: "A", from: start, to: start + 900, limit: 2)
    #expect(rows == (erased == "B" ? [original] : []))
    #expect(try CoreWrite.workoutDeleteRevision(store: store) == 1)
}
