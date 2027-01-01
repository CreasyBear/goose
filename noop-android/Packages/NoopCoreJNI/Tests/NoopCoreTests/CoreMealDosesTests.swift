import Foundation
import XCTest
@testable import NoopCore

/// Android's way to the doses that meals give (`MealDoses`): the calls that write a meal make them, and one call before a read.
final class CoreMealDosesTests: XCTestCase {
    func testAMealAndItsDoseGoTogetherThroughTheBridge() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_meal_doses")
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
        let now: Int64 = 1_797_944_400
        let journal: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": now]
        let coffee: [String: Any] = ["name": "Filter coffee", "kcal": 5, "at": now - 7_200]
        func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
            let answer = try await CoreV3TestSupport.call(op, args)
            XCTAssertNil(answer["error"], "\(op): \(answer)")
            return answer
        }
        func ids(_ answer: [String: Any], _ key: String) throws -> [String] {
            try XCTUnwrap(answer[key] as? [[String: Any]], "\(answer)").compactMap { $0["id"] as? String }
        }
        func doseCount() async throws -> Int? { try await call("biohack.listAllDoses", journal)["totalCount"] as? Int }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, journal)

        // A call without the journal's arguments saves the meal and says nothing of doses. The next read makes them.
        let first = try await call("food.quick", coffee)
        XCTAssertNil(first["dosesSettled"])
        var count = try await doseCount()
        XCTAssertEqual(count, 0)
        let read = try await call("biohack.mealDoses", journal.merging(["dayIso": "2026-12-22"]) { $1 })
        XCTAssertEqual(read["changed"] as? Int, 1)
        let again = try await call("biohack.mealDoses", journal)
        XCTAssertEqual(again["changed"] as? Int, 0)

        // With them, the meal and its dose are written together, and go together.
        let second = try await call("food.quick", journal.merging(coffee) { $1 })
        XCTAssertEqual(second["dosesSettled"] as? Bool, true)
        count = try await doseCount()
        XCTAssertEqual(count, 2)
        let edited = try await call("food.edit", journal.merging(["id": try XCTUnwrap(ids(second, "entries").first), "at": now - 86_400]) { $1 })
        XCTAssertEqual(edited["dosesSettled"] as? Bool, true)
        count = try await doseCount()
        XCTAssertEqual(count, 2)
        let both = try ids(first, "entries") + ids(second, "entries")
        let removed = try await call("food.delete", journal.merging(["ids": both]) { $1 })
        XCTAssertEqual(removed["dosesSettled"] as? Bool, true)
        XCTAssertEqual(try ids(removed, "removed").count, 2)
        count = try await doseCount()
        XCTAssertEqual(count, 0)

        // The removal has its sentence and its Undo, also for an app that was closed since.
        let removal = try XCTUnwrap(removed["removal"] as? [String: Any], "\(removed)")
        let atStart = try await call("biohack.mealDoses", journal)
        XCTAssertEqual(try ids(atStart, "removals"), [try XCTUnwrap(removal["id"] as? String)])
        XCTAssertEqual((removal["sentence"] as? String)?.hasSuffix(" 95 mg Caffeine and 95 mg Caffeine went with it"), true, "\(removal)")
        let undone = try await call("biohack.undo", journal.merging(["operationId": try XCTUnwrap(removal["id"] as? String), "nowEpochMs": now * 1_000]) { $1 })
        XCTAssertEqual(undone["answer"] as? String, "done")
        count = try await doseCount()
        XCTAssertEqual(count, 2)

        // The Undo of a log takes the first meal away, and the next start does not offer it. The second was edited since.
        let unsaid = try await CoreV3TestSupport.call("food.takeBack", journal.merging(["ids": both]) { $1 })
        XCTAssertEqual(unsaid["error"] as? String, "invalid", "a phone has to say which doses were typed with the meals")
        let takenBack = try await call("food.takeBack", journal.merging(["ids": try ids(first, "entries"), "doses": [String]()]) { $1 })
        XCTAssertEqual(takenBack["answer"] as? String, "done")
        XCTAssertEqual(try ids(takenBack, "removed").count, 1)
        count = try await doseCount()
        XCTAssertEqual(count, 1)
        let nextStart = try await call("biohack.mealDoses", journal)
        XCTAssertEqual(try ids(nextStart, "removals"), [])
        await CoreV3TestSupport.release(dbPath: dbPath)
    }

    /// A meal that was edited since it was logged keeps its log, whole. The edit has to be undone first. All of it happens within a second
    /// or two here, so it also holds for an edit in the second of the log.
    func testTheLogOfAMealThatWasEditedSinceStays() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_meal_edited")
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
        let now: Int64 = 1_797_944_400
        let journal: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": now]
        func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
            let answer = try await CoreV3TestSupport.call(op, journal.merging(args) { $1 })
            XCTAssertNil(answer["error"], "\(op): \(answer)")
            return answer
        }
        /// The times of the meals that are there, and how many doses.
        func state(_ id: String) async throws -> [Int?] {
            let meals = try await call("food.snapshot", ["ids": [id]])["entries"] as? [[String: Any]] ?? []
            let doses = try await call("biohack.listAllDoses", [:])["totalCount"] as? Int
            return meals.map { $0["loggedAt"] as? Int } + [doses]
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        let logged = try await call("food.quick", ["name": "Filter coffee", "kcal": 5, "at": now - 7_200])
        let id = try XCTUnwrap((logged["entries"] as? [[String: Any]])?.first?["id"] as? String)
        let edit = try await call("food.edit", ["id": id, "at": now - 3_600])

        let refused = try await call("food.takeBack", ["ids": [id], "doses": [String]()])
        XCTAssertEqual(refused["answer"] as? String, "changedSince")
        XCTAssertEqual(refused["kind"] as? String, "meal.changed")
        XCTAssertEqual(refused["name"] as? String, "Filter coffee")
        XCTAssertEqual((refused["removed"] as? [Any])?.count, 0)
        let kept = try await state(id)
        XCTAssertEqual(kept, [Int(now - 3_600), 1])

        _ = try await call("food.revertEdit", ["expected": try XCTUnwrap(edit["updatedVersion"]), "previous": try XCTUnwrap(edit["previousVersion"])])
        let asLogged = try await state(id)
        XCTAssertEqual(asLogged, [Int(now - 7_200), 1])
        let done = try await call("food.takeBack", ["ids": [id], "doses": [String]()])
        XCTAssertEqual(done["answer"] as? String, "done")
        let gone = try await state(id)
        XCTAssertEqual(gone, [0])
        await CoreV3TestSupport.release(dbPath: dbPath)
    }

    /// An export asks this of the copy it is about to pack, and must not take a copy it cannot read for a finished one.
    func testACopyOfTheJournalSaysWhetherAMealIsHalfWritten() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_meal_export")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let journal: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": 1_797_944_400]
        func unfinished(_ copy: String) async throws -> Bool? {
            let path = dir.appendingPathComponent(copy).path
            let made = try await CoreV3TestSupport.call("biohack.backupSnapshot", journal.merging(["destPath": path]) { $1 })
            XCTAssertNil(made["error"], "\(made)")
            let answer = try await CoreV3TestSupport.call("biohack.unfinishedMealWrite", ["path": path])
            return answer["unfinished"] as? Bool
        }
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, journal)
        let row = journal.merging(["id": "food_sync_1", "payload": #"{"kind":"foodSync","days":["2026-12-22"]}"#]) { $1 }

        let before = try await unfinished("before.sqlite")
        XCTAssertEqual(before, false)
        let saved = try await CoreV3TestSupport.call("biohack.recoveryWrite", row.merging(["op": "saveRecovery"]) { $1 })
        XCTAssertEqual(saved["changed"] as? Bool, true, "\(saved)")
        let during = try await unfinished("during.sqlite")
        XCTAssertEqual(during, true)
        _ = try await CoreV3TestSupport.call("biohack.recoveryWrite", row.merging(["op": "deleteRecovery"]) { $1 })
        let after = try await unfinished("after.sqlite")
        XCTAssertEqual(after, false)

        let missing = try await CoreV3TestSupport.call("biohack.unfinishedMealWrite", ["path": dir.appendingPathComponent("none.sqlite").path])
        XCTAssertNotNil(missing["error"])
        XCTAssertNil(missing["unfinished"])
        await CoreV3TestSupport.release(dbPath: dbPath)
    }
}
