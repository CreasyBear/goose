import Foundation
import GRDB
import XCTest
@testable import WhoopStore

final class DeviceUndoTests: XCTestCase {
    private static let now: Int64 = 1_797_944_400_000

    private func withReopen(_ prepare: (WhoopStore) async throws -> Void,
                            verify: (WhoopStore) async throws -> Void) async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("synthetic.sqlite").path
        do {
            let store = try await WhoopStore(path: path, clockNowMs: { Self.now })
            defer { try? store.close() }
            try await prepare(store)
        }
        let reopened = try await WhoopStore(path: path, clockNowMs: { Self.now })
        defer { try? reopened.close() }
        try await verify(reopened)
    }

    private func taps(_ store: WhoopStore) async throws -> [UndoTap] {
        try await store.withSleepUndoRead { try $0.undoableTaps(nowMs: Self.now) }
    }

    private func workout(_ store: WhoopStore, _ owner: String) async throws -> [WorkoutRow] {
        try await store.workouts(deviceId: owner, from: 0, to: 99_999, limit: 10)
    }

    private func save(_ store: WhoopStore, owner: String, start: Int = 1000, note: String,
                      replacing: WorkoutKey? = nil, energy: Double? = nil, tap: UndoTap) async throws -> WorkoutKey {
        try await store.saveTypedWorkoutTransaction(
            deviceId: owner, start: start, end: start + 600, sport: "Running", replacing: replacing, tap: tap,
            energyKcal: energy, avgHr: nil, strainScaled: nil, distanceM: nil, notes: note, rating: nil, unrated: false,
            now: Int(Self.now / 1000), namespacesForRegisteredWhoopIds: { $0 + [owner] },
            validateAndResolveDuration: { _, _, _, _ in 600 }
        )
    }

    // Exercise the store's workout Undo transaction, including the same guards used by StrandCore.CoreUndo.
    private func undo(_ store: WhoopStore, _ tap: UndoTap) async throws -> UndoCopies.Answer {
        try await store.withSleepUndoWrite { tx in
            guard let kept = try tx.read.undoKept(id: tap.id) else { return .notFound }
            guard kept.tap.isOpen(at: Self.now) else { return .tooLate }
            if let blocker = try tx.read.undoInTheWay(of: kept, nowMs: Self.now) { return blocker }
            if let later = try tx.read.laterWorkoutTapSameStartAndSport(since: kept) {
                return .changedSince(later, atMs: later.madeAtMs)
            }
            try tx.putBackUndoKept(kept)
            try tx.forgetUndoTap(tap.id)
            return .done(kept.tap)
        }
    }

    func testUnrelatedAndEmptyErasesKeepManualWorkoutUndoAcrossReopen() async throws {
        for forget in [false, true] {
            let added = UndoTap(.workout, .added, nowMs: Self.now)
            try await withReopen { store in
                _ = try await save(store, owner: "B:other", note: "B", tap: added)
                let registry = store.deviceRegistry
                try await store.syncWrite { db in
                    try db.execute(sql: "INSERT INTO hrSample(deviceId, ts, bpm) VALUES ('B', 100, 70)")
                }
                for expected in [true, false] {
                    let before = try await store.sensorWriteSeq()
                    let changed = try await (forget ? registry.forgetDevice("B") : registry.clearRecordings("B"))
                    let after = try await store.analysisInputRevision(deviceId: "B", from: 0, to: 100)
                    XCTAssertEqual(changed, expected)
                    let sequence = try await store.sensorWriteSeq()
                    XCTAssertEqual(sequence, before + (expected ? 1 : 0))
                    XCTAssertEqual(after.deviceRevision, sequence)
                    let visible = try await taps(store)
                    XCTAssertEqual(visible, [added])
                }
            } verify: { store in
                let open = try await taps(store)
                let saved = try await workout(store, "B:other")
                XCTAssertEqual(open, [added])
                XCTAssertEqual(saved.map(\.notes), ["B"])
                let result = try await undo(store, added)
                let left = try await workout(store, "B:other")
                let replay = try await undo(store, added)
                XCTAssertEqual(result, .done(added))
                XCTAssertTrue(left.isEmpty)
                XCTAssertEqual(replay, .notFound)
            }
        }
    }

    func testErasingOnlyDeletedWorkoutCopiesReportsOneChangeAndCannotResurrect() async throws {
        let removed = UndoTap(.workout, .deleted, nowMs: Self.now)
        try await withReopen { store in
            let key = try await save(store, owner: "B-noop", note: "computed", tap: UndoTap(.workout, .added, nowMs: Self.now))
            let deleted = try await store.syncWrite { try WhoopStore.deleteWorkout($0, key, removed) }
            XCTAssertTrue(deleted)
            let before = try await taps(store)
            XCTAssertEqual(before.first, removed)
            let changed = try await store.deviceRegistry.clearRecordings("B")
            let revision = try await store.analysisInputRevision(deviceId: "B", from: 0, to: 100)
            let repeated = try await store.deviceRegistry.clearRecordings("B")
            XCTAssertTrue(changed)
            XCTAssertGreaterThan(revision.deviceRevision, 0)
            XCTAssertFalse(repeated)
        } verify: { store in
            let open = try await taps(store)
            let result = try await undo(store, removed)
            let rows = try await workout(store, "B-noop")
            XCTAssertTrue(open.isEmpty)
            XCTAssertEqual(result, .notFound)
            XCTAssertTrue(rows.isEmpty)
        }
    }

    func testDeviceScopedDeleteRejectsWholeMoveAndKeepsIndependentTap() async throws {
        let store = try await WhoopStore.inMemory()
        let independent = UndoTap(.workout, .added, nowMs: Self.now)
        let moved = UndoTap(.workout, .changed, nowMs: Self.now)
        _ = try await save(store, owner: "A", start: 3000, note: "keep", tap: independent)
        let old = try await save(store, owner: "B", note: "old", tap: UndoTap(.workout, .added, nowMs: Self.now))
        _ = try await save(store, owner: "A", note: "moved", replacing: old, tap: moved)
        let count = try await store.withSleepUndoRead { try $0.undoKept(id: moved.id)?.copies.count }
        XCTAssertEqual(count, 2)
        try await store.deleteAllData(deviceId: "B")
        let open = try await taps(store)
        let refused = try await undo(store, moved)
        let done = try await undo(store, independent)
        let rows = try await workout(store, "A")
        let deleted = try await workout(store, "B")
        XCTAssertEqual(open, [independent])
        XCTAssertEqual(refused, .notFound)
        XCTAssertEqual(done, .done(independent))
        XCTAssertEqual(rows.map(\.notes), ["moved"])
        XCTAssertTrue(deleted.isEmpty)
    }

    func testIndirectOwnersInEitherImageAndScoreFiguresInvalidateTheWholeTap() async throws {
        let store = try await WhoopStore.inMemory()
        let neighbour = UndoTap(.night, .changed, nowMs: Self.now)
        let scope = try XCTUnwrap(SleepOverrideDevice("B-noop"))
        let adjacentKey = "sleep.editBase.v1:B:other:100"
        try await store.syncWrite { db in
            // The owner is not in the primary key, and the tap may have detached the workout.
            for (start, before, after) in [(1, "B", "A"), (2, "A", "B-noop")] {
                try db.execute(sql: """
                    INSERT INTO activitySuggestionAnswer
                        (track, candidateStartTs, candidateEndTs, answer, origin, modelVersion, startWeightVersion,
                         answeredAtTs, workoutDeviceId, workoutStartTs, workoutSport)
                    VALUES ('test', ?, 500, 'yes', 'test', '1', '1', 500, ?, 100, 'Running')
                    """, arguments: [start, before])
                let answer = UndoRows("activitySuggestionAnswer", where: "candidateStartTs = ?", [start])
                try UndoCopies.change(db, UndoTap(.workout, .changed, nowMs: Self.now), [answer]) {
                    try db.execute(sql: "UPDATE activitySuggestionAnswer SET workoutDeviceId = ? WHERE candidateStartTs = ?",
                                   arguments: [after, start])
                }
            }
            try WhoopStore.makeHostState(db)
            for key in [adjacentKey, "sleep.editBase.v1:B:100", scope.prefix(.wakeConfirm) + "2026-12-20",
                        scope.prefix(.restMode) + "2026-12-20"] {
                let tap = key == adjacentKey ? neighbour : UndoTap(.night, .changed, nowMs: Self.now)
                try UndoCopies.change(db, tap, [UndoRows("coreHostState", where: "key = ?", [key])]) {
                    try WhoopStore.set(db: db, key: key, value: "B")
                }
            }
            try db.execute(sql: """
                INSERT INTO scoreInputProvenance(deviceId, day, key, sourceId)
                    VALUES ('A-noop', '2026-12-20', 'recovery', 'B');
                INSERT INTO dailyMetric(deviceId, day, recovery) VALUES ('A-noop', '2026-12-20', 42)
                """)
            for table in ["scoreInputProvenance", "dailyMetric"] {
                let key = "test.figure." + table
                try UndoCopies.change(db, UndoTap(.night, .changed, nowMs: Self.now),
                                      [UndoRows("coreHostState", where: "key = ?", [key])],
                                      figures: [UndoRows(table, where: "deviceId = ?", ["A-noop"])]) {
                    try WhoopStore.set(db: db, key: key, value: "edited")
                }
            }
        }
        let initial = try await taps(store)
        XCTAssertEqual(initial.count, 8)
        let changed = try await store.deviceRegistry.clearRecordings("B")
        let remaining = try await taps(store)
        XCTAssertTrue(changed)
        XCTAssertEqual(remaining, [neighbour])
        XCTAssertEqual(try store.getThrowing(adjacentKey), "B")
        try await store.syncWrite { try UndoCopies.forgetAll($0) }
        let wiped = try await taps(store)
        XCTAssertTrue(wiped.isEmpty)
    }

    func testFailureAfterErasureRollsBackDataTapsAndRevision() async throws {
        let tap = UndoTap(.workout, .added, nowMs: Self.now)
        try await withReopen { store in
            _ = try await save(store, owner: "B", note: "retained", tap: tap)
            try await store.syncWrite { db in
                try db.execute(sql: """
                    INSERT INTO hrSample(deviceId, ts, bpm) VALUES ('B', 100, 70);
                    CREATE TRIGGER refuse_revision BEFORE INSERT ON analysisDeviceRevision
                    WHEN NEW.deviceId = 'B' BEGIN SELECT RAISE(ABORT, 'blocked revision'); END;
                    """)
            }
            do {
                _ = try await store.deviceRegistry.forgetDevice("B")
                XCTFail("Expected revision failure")
            } catch let error as DatabaseError {
                XCTAssertTrue(error.description.contains("blocked revision"))
            }
        } verify: { store in
            let bpm = try await store.syncRead { try Int.fetchOne($0, sql: "SELECT bpm FROM hrSample WHERE deviceId = 'B'") }
            let revision = try await store.analysisInputRevision(deviceId: "B", from: 0, to: 100)
            let visible = try await taps(store)
            let rows = try await workout(store, "B")
            let answer = try await undo(store, tap)
            XCTAssertEqual(bpm, 70)
            XCTAssertEqual(revision.deviceRevision, 0)
            XCTAssertEqual(visible, [tap])
            XCTAssertEqual(rows.map(\.notes), ["retained"])
            XCTAssertEqual(answer, .done(tap))
        }
    }

    private func editThenDelete(_ store: WhoopStore, edit: UndoTap, deletion: UndoTap,
                                interveningWrite: Bool = false) async throws {
        try store.deviceRegistry.add(PairedDevice(id: "provisional", brand: "WHOOP", model: "synthetic",
                                                peripheralId: "test-link", sourceKind: .liveBLE, capabilities: [.hr],
                                                status: .paired, addedAt: 1, lastSeenAt: 1))
        let original = WorkoutRow(startTs: 1000, endTs: 1600, sport: "Running", source: "manual",
                                  durationS: 600, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil,
                                  distanceM: nil, zonesJSON: nil, notes: "original", steps: nil)
        _ = try await store.upsertWorkouts([original], deviceId: "provisional")
        let key = WorkoutKey(deviceId: "provisional", startTs: original.startTs, sport: original.sport)
        _ = try await save(store, owner: key.deviceId, note: "edited", replacing: key, energy: 90, tap: edit)
        let deleted = try await store.syncWrite { db in
            if interveningWrite {
                try db.execute(sql: "UPDATE workout SET notes = 'other writer' WHERE deviceId = 'provisional'")
            }
            return try WhoopStore.deleteWorkout(db, key, deletion)
        }
        XCTAssertTrue(deleted)
        let copies = try await store.withSleepUndoRead { try $0.undoKept(id: edit.id)?.copies.count }
        XCTAssertEqual(copies, 2, "The workout and its entered-energy mark must travel together")
    }

    func testSerialAdoptionRetainsEditBehindDeleteInUndoOrderAfterReopen() async throws {
        let edit = UndoTap(.workout, .changed, nowMs: Self.now)
        let deletion = UndoTap(.workout, .deleted, nowMs: Self.now)
        let other = UndoTap(.workout, .added, nowMs: Self.now)
        try await withReopen { store in
            _ = try await save(store, owner: "other", start: 3000, note: "separate", tap: other)
            try await editThenDelete(store, edit: edit, deletion: deletion)
            let adopted = try await store.deviceRegistry.adoptVerifiedSerial(
                from: "provisional", to: "serial", peripheralId: "test-link")
            XCTAssertTrue(adopted)
        } verify: { store in
            let key = WorkoutKey(deviceId: "serial", startTs: 1000, sport: "Running")
            let open = try await taps(store)
            XCTAssertEqual(open, [deletion, edit, other])
            let blocked = try await undo(store, edit)
            XCTAssertEqual(blocked, .changedSince(deletion, atMs: deletion.madeAtMs))
            let absent = try await workout(store, "serial")
            XCTAssertTrue(absent.isEmpty)
            let first = try await undo(store, deletion)
            let edited = try await store.workoutAndEnergyMark(for: key)
            XCTAssertEqual(first, .done(deletion))
            XCTAssertEqual(edited?.row.notes, "edited")
            XCTAssertEqual(edited?.row.energyKcal, 90)
            XCTAssertEqual(edited?.mark, .entered)
            let second = try await undo(store, edit)
            let original = try await store.workoutAndEnergyMark(for: key)
            let old = try await workout(store, "provisional")
            let left = try await taps(store)
            XCTAssertEqual(second, .done(edit))
            XCTAssertEqual(original?.row.notes, "original")
            XCTAssertNil(original?.row.energyKcal)
            XCTAssertNil(original?.mark)
            XCTAssertTrue(old.isEmpty)
            XCTAssertEqual(left, [other])
            let independent = try await undo(store, other)
            XCTAssertEqual(independent, .done(other))
        }
    }

    func testSerialAdoptionCannotBridgeAnInterveningWriteOrACollision() async throws {
        for collision in [false, true] {
            let store = try await WhoopStore.inMemory()
            let edit = UndoTap(.workout, .changed, nowMs: Self.now)
            let deletion = UndoTap(.workout, .deleted, nowMs: Self.now)
            let target = UndoTap(.workout, .added, nowMs: Self.now)
            try await editThenDelete(store, edit: edit, deletion: deletion, interveningWrite: !collision)
            if collision { _ = try await save(store, owner: "serial", note: "occupied", tap: target) }
            let adopted = try await store.deviceRegistry.adoptVerifiedSerial(
                from: "provisional", to: "serial", peripheralId: "test-link")
            XCTAssertTrue(adopted)
            let open = try await taps(store)
            XCTAssertEqual(open, collision ? [target] : [deletion])
            let undoDelete = try await undo(store, deletion)
            let undoEdit = try await undo(store, edit)
            XCTAssertEqual(undoDelete, collision ? .notFound : .done(deletion))
            XCTAssertEqual(undoEdit, .notFound)
            let held = try await store.workoutAndEnergyMark(for: WorkoutKey(deviceId: "serial", startTs: 1000, sport: "Running"))
            XCTAssertEqual(held?.row.notes, collision ? "occupied" : "other writer")
            XCTAssertEqual(held?.mark, collision ? nil : .entered)
        }
    }
}
