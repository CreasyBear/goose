import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import StrandCore
import WhoopStore
import XCTest

final class CoreCaptureTests: XCTestCase {
    private let day = "2026-01-16"
    private let yesterday = "2026-01-15"
    private let owner = "capture-fixture"
    private let habit = ["question": "Alcohol?", "defaultNo": true] as [String: Any]
    private let oats = CaptureMealItem(name: "oats", foodId: "oats", grams: 80, per100g: ["energy_kcal": 400, "protein_g": 10])
    private let eggs = CaptureMealItem(name: "eggs", foodId: "eggs", grams: 100, per100g: ["energy_kcal": 150])
    private let caffeine = CaptureDose(compoundId: "caffeine", amount: .milligrams(Milligrams(200)!))

    private struct Token: Codable {
        var id: UUID
        var timestamp: Int
        var recordRefs: [RecordRef]
    }

    private struct Reply: Decodable {
        let error: String?
        let undoToken: Token?
        let elapsedMs: Double?
        let undone, updated: Bool?
        let deletedCount: Int?
        let recordRef: RecordRef?
        let meals: [String: RecordRef]?
        let recents: [CaptureRanker.Recent]?
        let stacks: [CaptureRanker.RankedStack]?
        let copyYesterday: [CaptureEvent]?
        let journalHabits: [DefaultNoJournalResolver.Resolution]?
    }

    private static func readSQLiteSnapshot<T>(at path: String, _ body: (Database) throws -> T) throws -> T {
        var config = Configuration()
        config.readonly = true
        let queue = try DatabaseQueue(path: path, configuration: config)
        defer { try? queue.close() }
        return try queue.read(body)
    }

    private static func mutateOfflineSQLite(at path: String, _ mutate: (Database) throws -> Void) throws {
        let queue = try DatabaseQueue(path: path)
        defer { try? queue.close() }
        try queue.write(mutate)
        try queue.close()
    }

    private func mutateStoppedSession(path: String, _ mutate: (Database) throws -> Void) async throws -> WhoopStore {
        let activeStore = ShadowSession.storeAndPath?.store
        _ = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        ShadowSession.stop()
        await MainActor.run {}
        await Task.yield()
        await MainActor.run {}
        #if !os(Android)
        ShadowSession.detachReader()
        #endif
        try activeStore?.close()
        try Self.mutateOfflineSQLite(at: path, mutate)
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: owner), 0)
        return try XCTUnwrap(ShadowSession.storeAndPath?.store)
    }

    private func withStoreAndPath(zone: String = "UTC", _ body: (WhoopStore, String) async throws -> Void) async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        HostTimeZone.configure(tzId: zone)
        defer {
            ShadowSession.stop()
            HostTimeZone.configure()
            try? FileManager.default.removeItem(at: directory)
        }
        let path = directory.appendingPathComponent("capture.sqlite").path
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: owner), 0)
        try await body(XCTUnwrap(ShadowSession.storeAndPath?.store), path)
    }

    private func withStore(zone: String = "UTC", _ body: (WhoopStore) async throws -> Void) async throws {
        try await withStoreAndPath(zone: zone) { store, _ in
            try await body(store)
        }
    }

    private func call(_ op: String, _ args: [String: Any]) async throws -> Reply {
        let json = try String(decoding: JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        let answer = await CoreCall.run("capture." + op, json)
        return try JSONDecoder().decode(Reply.self, from: Data(answer.utf8))
    }

    private func wire(_ value: some Encodable) throws -> Any {
        try JSONSerialization.jsonObject(with: JSONEncoder().encode(value))
    }

    private func at(_ minutes: Int, day: String? = nil, offset: Int = 0) -> CaptureInstant {
        CaptureInstant(utcSeconds: CivilDate(iso: day ?? self.day)!.utcMidnightEpochSeconds + (minutes - offset) * 60,
                       tzOffsetMinutes: offset)!
    }

    private func meal(_ items: [CaptureMealItem], at: CaptureInstant) async throws -> Reply {
        try await call("quickLog", ["kind": "meal", "items": wire(items), "at": wire(at)])
    }

    private func suggestions(_ args: [String: Any] = [:]) async throws -> Reply {
        try await call("suggestions", ["day": day, "hourOfDay": 7.5, "limit": 10].merging(args) { _, value in value })
    }

    private func undo(_ token: Token) async throws -> Reply {
        try await call("undo", ["undoToken": wire(token)])
    }

    private func nudge(_ ref: RecordRef, minutes: Int, grams: Double? = nil) async throws -> Reply {
        var args: [String: Any] = ["recordRef": try wire(ref), "deltaMinutes": minutes]
        args["newAmount"] = grams
        return try await call("nudgeTime", args)
    }

    private func bank(_ store: WhoopStore, day: String, key: String = "calories_in") async throws -> [Double] {
        try await store.metricSeries(deviceId: WhoopStore.foodLogSourceId, key: key, from: day, to: day).map(\.value)
    }

    func testAtomicStackUndoAndRevisionOnRealSQLite() async throws {
        try await withStore { store in
            let loggedAt = at(450)
            let first = try await meal([eggs], at: loggedAt)
            let existing = try XCTUnwrap(first.undoToken?.recordRefs.first)
            let initialSeq = try await store.sensorWriteSeq()
            let stack = CaptureStack(id: "breakfast", name: "Breakfast plate", items: [.meal(oats), .meal(eggs)])
            let quick = try await call("quickLog", ["kind": "stack", "stack": wire(stack), "at": wire(loggedAt)])
            let elapsed = try XCTUnwrap(quick.elapsedMs)
            print("capture.quickLog SQLite plate commit: \(elapsed) ms")
            XCTAssertLessThan(elapsed, 50)
            let token = try XCTUnwrap(quick.undoToken)
            XCTAssertEqual(token.recordRefs.count, 2)
            XCTAssertTrue(token.recordRefs.allSatisfy { $0.timestamp == loggedAt.utcSeconds })
            XCTAssertFalse(token.recordRefs.contains(existing))
            let entries = try await store.foodLogEntries(from: day, to: day)
            XCTAssertEqual(entries.map(\.name).sorted(), ["eggs", "eggs", "oats"])
            let total = try await bank(store, day: day)
            XCTAssertEqual(total, [620])
            let seq = try await store.sensorWriteSeq()
            XCTAssertEqual(seq, initialSeq + 1)
            let revision = try await store.analysisInputRevision(deviceId: owner, from: loggedAt.utcSeconds, to: loggedAt.utcSeconds)
            XCTAssertEqual(revision.inputRevision, seq)

            var tampered = token
            tampered.recordRefs[1] = existing
            let forged = try await undo(tampered)
            XCTAssertEqual(forged.undone, false)
            XCTAssertEqual(forged.deletedCount, 0)
            let forgedSeq = try await store.sensorWriteSeq()
            XCTAssertEqual(forgedSeq, seq)
            let undone = try await undo(token)
            XCTAssertEqual(undone.undone, true)
            XCTAssertEqual(undone.deletedCount, 2)
            let replay = try await undo(token)
            XCTAssertEqual(replay.undone, false)
            XCTAssertEqual(replay.deletedCount, 0)
            let remaining = try await store.foodLogEntries(from: day, to: day)
            XCTAssertEqual(remaining.map(\.name), ["eggs"])
            let survivingTotal = try await bank(store, day: day)
            XCTAssertEqual(survivingTotal, [150])
            let undoSeq = try await store.sensorWriteSeq()
            XCTAssertEqual(undoSeq, seq + 1)
        }
    }

    func testSqlFailureRollsBackEarlierFoodAndDoseBoundaryNeverWrites() async throws {
        try await withStoreAndPath { _, path in
            let store = try await mutateStoppedSession(path: path) { db in
                try db.execute(sql: """
                    CREATE TRIGGER reject_capture_fixture BEFORE INSERT ON foodLogEntry WHEN NEW.name = 'eggs'
                    BEGIN SELECT RAISE(ABORT, 'fixture rejects second entry'); END;
                    """)
            }
            let initialSeq = try await store.sensorWriteSeq()
            let plate = CaptureStack(id: "plate", name: "Plate", items: [.meal(oats), .meal(eggs)])
            let failed = try await call("quickLog", ["kind": "stack", "stack": wire(plate)])
            XCTAssertEqual(failed.error, "storeFailed")
            XCTAssertNil(failed.undoToken)
            let mixed = CaptureStack(id: "mixed", name: "Mixed", items: [.meal(oats), .dose(caffeine)])
            let refusal = try await call("quickLog", ["kind": "stack", "stack": wire(mixed)])
            XCTAssertEqual(refusal.error, "requiresHostDoseStore")
            let dose = try await call("quickLog", ["kind": "dose", "dose": wire(caffeine)])
            XCTAssertEqual(dose.error, "requiresHostDoseStore")
            let doseRef = RecordRef(kind: "dose", ownerId: "dose-fixture", recordId: "external", timestamp: at(450).utcSeconds)
            let shift = try await nudge(doseRef, minutes: -15)
            XCTAssertEqual(shift.error, "requiresHostDoseStore")
            XCTAssertEqual(shift.updated, false)
            let doseUndo = try await undo(Token(id: UUID(), timestamp: Int(Date().timeIntervalSince1970), recordRefs: [doseRef]))
            XCTAssertEqual(doseUndo.error, "requiresHostDoseStore")
            XCTAssertEqual(doseUndo.deletedCount, 0)
            let counts = try Self.readSQLiteSnapshot(at: path) { db in
                try ["foodLogEntry", "metricSeries", "analysisInputRevision"].map {
                    try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \($0)") ?? -1
                }
            }
            XCTAssertEqual(counts, [0, 0, 0])
            let seq = try await store.sensorWriteSeq()
            XCTAssertEqual(seq, initialSeq)
        }
    }

    func testNudgeUpdatesBothDaysAndRefusesStaleAndWrongOwnerRefs() async throws {
        try await withStore { store in
            let start = at(10)
            let quick = try await meal([oats, eggs], at: start)
            let token = try XCTUnwrap(quick.undoToken)
            let oatsRef = token.recordRefs[0]
            let wrong = RecordRef(kind: oatsRef.kind, ownerId: "other", recordId: oatsRef.recordId, timestamp: oatsRef.timestamp)
            let wrongNudge = try await nudge(wrong, minutes: -15)
            XCTAssertEqual(wrongNudge.updated, false)
            let shifted = try await nudge(oatsRef, minutes: -15, grams: 100)
            let shiftedRef = try XCTUnwrap(shifted.recordRef)
            XCTAssertEqual(shiftedRef.timestamp, start.utcSeconds - 900)
            let then = try await bank(store, day: yesterday)
            let today = try await bank(store, day: day)
            XCTAssertEqual(then, [400])
            XCTAssertEqual(today, [150])
            let wrongAmount = try await nudge(shiftedRef, minutes: 0, grams: 0)
            XCTAssertEqual(wrongAmount.error, "invalidArguments")
            let adjusted = try await nudge(shiftedRef, minutes: 0, grams: 50)
            let adjustedRef = try XCTUnwrap(adjusted.recordRef)
            XCTAssertNotEqual(adjustedRef, shiftedRef)
            XCTAssertEqual(adjustedRef.timestamp, shiftedRef.timestamp)
            let afterAmount = try await bank(store, day: yesterday)
            XCTAssertEqual(afterAmount, [200])
            let replay = try await nudge(shiftedRef, minutes: 15)
            XCTAssertEqual(replay.updated, false)
            let staleUndo = try await undo(token)
            XCTAssertEqual(staleUndo.deletedCount, 0)
            let untouched = try await store.foodLogEntries(from: day, to: day)
            XCTAssertEqual(untouched.map(\.name), ["eggs"])
            let restored = try await nudge(adjustedRef, minutes: 15)
            XCTAssertEqual(restored.recordRef?.timestamp, start.utcSeconds)
            let seq = try await store.sensorWriteSeq()
            let previousRev = try await store.analysisInputRevision(deviceId: owner, from: start.utcSeconds - 900, to: start.utcSeconds - 900)
            let currentRev = try await store.analysisInputRevision(deviceId: owner, from: start.utcSeconds, to: start.utcSeconds)
            XCTAssertEqual(previousRev.inputRevision, seq)
            XCTAssertEqual(currentRev.inputRevision, seq)
        }
    }

    func testExistingFoodHandlesEditUndoAndDeleteOnlyTheExactRow() async throws {
        try await withStore { store in
            let epoch = at(450).utcSeconds + 37
            let rice = FoodLogEntry(id: "rice", loggedAt: epoch, day: day, meal: "breakfast", foodId: nil,
                                    name: "rice", grams: 100, portionLabel: "bowl", per100g: nil,
                                    totals: ["energy_kcal": 130], origin: .quick, createdAt: epoch, updatedAt: epoch)
            var sibling = rice
            sibling.id = "another-rice"
            _ = try await store.saveFoodLogEntries([rice, sibling])
            let handles = try await call("dayHandles", ["day": day])
            let ref = try XCTUnwrap(handles.meals?[rice.id])
            let refused = try await nudge(ref, minutes: -15, grams: 50)
            XCTAssertEqual(refused.error, "invalidArguments")
            let afterRefusal = try await store.foodLogEntry(id: rice.id)
            XCTAssertEqual(afterRefusal, rice)
            let moved = try await call("nudgeTime", ["recordRef": wire(ref), "deltaMinutes": 0, "exactEpochSeconds": epoch - 37])
            let movedRef = try XCTUnwrap(moved.recordRef)
            XCTAssertEqual(movedRef.timestamp, epoch - 37)
            let stale = try await nudge(ref, minutes: 15)
            XCTAssertEqual(stale.updated, false)
            let unmove = try await undo(XCTUnwrap(moved.undoToken))
            XCTAssertEqual(unmove.undone, true)
            let restored = try await store.foodLogEntry(id: rice.id)
            XCTAssertEqual(restored?.loggedAt, rice.loggedAt)
            XCTAssertEqual(restored?.portionLabel, rice.portionLabel)
            XCTAssertEqual(restored?.totals, rice.totals)

            let refreshed = try await call("dayHandles", ["day": day])
            let restoredRef = try XCTUnwrap(refreshed.meals?[rice.id])
            XCTAssertNotEqual(ref, restoredRef)
            let deletion = try await call("nudgeTime", ["recordRef": wire(restoredRef), "deltaMinutes": 0, "delete": true])
            XCTAssertEqual(deletion.updated, true)
            let deleted = try await store.foodLogEntry(id: rice.id)
            XCTAssertNil(deleted)
            let undelete = try await undo(XCTUnwrap(deletion.undoToken))
            XCTAssertEqual(undelete.undone, true)
            let storedSibling = try await store.foodLogEntry(id: sibling.id)
            XCTAssertEqual(storedSibling, sibling)
            let allTotals = try await bank(store, day: day)
            XCTAssertEqual(allTotals, [260])
        }
    }

    func testJournalDefaultsReadOnlyAndUndoCannotDeleteReplacementOrImports() async throws {
        try await withStore { store in
            let request = ["kind": "journal", "day": day, "habit": habit] as [String: Any]
            let initialSeq = try await store.sensorWriteSeq()
            let before = try await suggestions(["journalHabits": [habit]])
            XCTAssertEqual(before.journalHabits?.first?.answer, .no)
            XCTAssertEqual(before.journalHabits?.first?.isDefault, true)
            let beforeRows = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: day, to: day)
            XCTAssertTrue(beforeRows.isEmpty)
            let afterRead = try await store.sensorWriteSeq()
            XCTAssertEqual(afterRead, initialSeq)
            let logged = try await call("quickLog", request)
            let token = try XCTUnwrap(logged.undoToken)
            XCTAssertEqual(token.recordRefs.first?.ownerId, JournalRead.nativeSource)
            let after = try await suggestions(["journalHabits": [habit]])
            XCTAssertEqual(after.journalHabits?.first?.answer, .yes)
            XCTAssertEqual(after.journalHabits?.first?.isDefault, false)
            let duplicate = try await call("quickLog", request)
            XCTAssertEqual(duplicate.error, "journalAlreadyAnswered")
            let oneWrite = try await store.sensorWriteSeq()
            XCTAssertEqual(oneWrite, initialSeq + 1)
            let erased = try await undo(token)
            XCTAssertEqual(erased.deletedCount, 1)
            let fallback = try await suggestions(["journalHabits": [habit]])
            XCTAssertEqual(fallback.journalHabits?.first?.isDefault, true)

            let again = try await call("quickLog", request)
            _ = try await store.deleteJournal(deviceId: JournalRead.nativeSource, day: day, question: "Alcohol?")
            _ = try await store.upsertJournal([.init(day: day, question: "Alcohol?", answeredYes: true, notes: nil)], deviceId: JournalRead.nativeSource)
            let stale = try await undo(XCTUnwrap(again.undoToken))
            XCTAssertEqual(stale.undone, false)
            let replacement = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: day, to: day)
            XCTAssertEqual(replacement.map(\.answeredYes), [true])
            _ = try await store.deleteJournal(deviceId: JournalRead.nativeSource, day: day, question: "Alcohol?")
            _ = try await store.upsertJournal([.init(day: day, question: "Alcohol?", answeredYes: false, notes: nil)], deviceId: owner)
            let imported = try await suggestions(["journalHabits": [habit]])
            XCTAssertEqual(imported.journalHabits?.first?.answer, .no)
            XCTAssertEqual(imported.journalHabits?.first?.isDefault, false)
            let preserveImport = try await call("quickLog", request)
            XCTAssertEqual(preserveImport.error, "journalAlreadyAnswered")
        }
    }

    func testUnifiedSuggestionsAndConcurrentCopyRechecksDiff() async throws {
        try await withStore { store in
            _ = try await meal([oats], at: at(449, day: yesterday))
            _ = try await meal([oats], at: at(451))
            _ = try await meal([eggs], at: at(480, day: yesterday))
            let pastDose = CaptureEvent(item: .dose(caffeine), at: at(450, day: yesterday))
            let stack = CaptureStack(id: "morning", name: "Morning stack", items: [.dose(caffeine), .meal(oats)])
            let results = try await suggestions(["doseHistory": wire([pastDose]), "stacks": wire([stack])])
            XCTAssertTrue(results.recents?.contains(where: { $0.item == .dose(caffeine) }) == true)
            XCTAssertEqual(results.stacks?.first?.stack, stack)
            XCTAssertEqual(results.copyYesterday?.map { $0.item.key }, ["dose:caffeine", "meal:eggs"])
            XCTAssertEqual(results.copyYesterday?.map { $0.at.civilDate.iso }, [day, day])
            let refused = try await call("quickLog", ["kind": "copyYesterday", "day": day, "doseHistory": wire([pastDose])])
            XCTAssertEqual(refused.error, "requiresHostDoseStore")
            let args = ["kind": "copyYesterday", "day": day]
            async let first = call("quickLog", args)
            async let second = call("quickLog", args)
            let copies = try await [first, second]
            XCTAssertEqual(copies.compactMap(\.undoToken).flatMap(\.recordRefs).count, 1)
            let rows = try await store.foodLogEntries(from: day, to: day)
            XCTAssertEqual(rows.map(\.name), ["oats", "eggs"])
            XCTAssertEqual(rows.last?.origin, .copy)
        }
    }

    func testSpringForwardCopyDoesNotInventATimeInGap() async throws {
        try await withStore(zone: "America/New_York") { _ in
            _ = try await meal([.init(name: "toast")], at: at(450, day: "2026-03-06", offset: -300))
            _ = try await meal([oats], at: at(150, day: "2026-03-07", offset: -300))
            _ = try await meal([eggs], at: at(450, day: "2026-03-07", offset: -300))
            let target = try await suggestions(["day": "2026-03-08"])
            XCTAssertEqual(target.copyYesterday?.map(\.at.tzOffsetMinutes), [-240])
            // Saturday's logical day extends into Sunday's spring-forward gap.
            let gap = try await suggestions(["day": "2026-03-07"])
            XCTAssertEqual(gap.copyYesterday?.map { $0.item.key }, ["meal:toast"])
        }
    }

    func testSuggestionsOneToEightScaling() async throws {
        try await withStore { store in
            func seed(_ range: Range<Int>) async throws {
                let day = yesterday
                let start = at(420, day: day).utcSeconds
                let entries = range.map { i -> FoodLogEntry in
                    let id = "food-\(i % 40)"
                    return FoodLogEntry(
                        id: "entry-\(i)",
                        loggedAt: start + i,
                        day: day,
                        foodId: id,
                        name: id,
                        grams: 50,
                        per100g: ["protein_g": 20, "energy_kcal": 300],
                        totals: ["energy_kcal": 150, "protein_g": 10],
                        origin: .quick,
                        createdAt: start,
                        updatedAt: start
                    )
                }
                let saved = try await store.saveFoodLogEntries(entries)
                XCTAssertTrue(saved)
            }
            func median() async throws -> Double {
                _ = try await suggestions()
                var samples: [Double] = []
                for _ in 0..<7 {
                    let start = ContinuousClock.now
                    let response = try await suggestions()
                    let elapsed = start.duration(to: .now).components
                    XCTAssertEqual(response.recents?.count, 10)
                    XCTAssertNotNil(response.copyYesterday)
                    samples.append(Double(elapsed.seconds) * 1_000 + Double(elapsed.attoseconds) / 1e15)
                }
                return samples.sorted()[3]
            }
            try await seed(0..<200)
            let small = try await median()
            try await seed(200..<1_600)
            let large = try await median()
            print("capture.suggestions 200→1600 SQLite rows: \(small)→\(large) ms (\(large / small)x)")
            XCTAssertLessThanOrEqual(large / small, 9)
        }
    }
}
