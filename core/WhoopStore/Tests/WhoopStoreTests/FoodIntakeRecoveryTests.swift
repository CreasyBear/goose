import XCTest
import WhoopStore

final class FoodIntakeRecoveryTests: XCTestCase {
    private func entry(_ id: String) -> FoodLogEntry {
        FoodLogEntry(id: id, loggedAt: 1_000, day: "2026-12-19", foodId: nil, name: "Oats",
                     grams: nil, per100g: nil, totals: ["energy_kcal": 275], origin: .quick, createdAt: 1_000, updatedAt: 1_000)
    }

    func testReopenRetryAndUndoOnlyTheExactSavedCart() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("food.sqlite").path
        let key = WhoopStore.FoodIntakeKey(scope: "journal-a", operation: "save")
        do {
            let store = try await WhoopStore(path: path)
            _ = try await store.saveFoodLogEntries([entry("other")])
            _ = try await store.saveFoodIntake([entry("a"), entry("b")], key: key, part: 0)
        }
        do {
            let store = try await WhoopStore(path: path)
            let receipts = try await store.activeFoodIntakes(scope: key.scope)
            XCTAssertEqual(receipts, ["save": ["a", "b"]])
            let other = try await store.activeFoodIntakes(scope: "journal-b")
            XCTAssertTrue(other.isEmpty)
            let repeatSave = try await store.saveFoodIntake([entry("new")], key: key, part: 0)
            XCTAssertFalse(repeatSave)
            for ids in [["a"], ["a", "other"]] {
                let refused = try await store.deleteFoodLogEntries(ids: ids, intake: key)
                XCTAssertTrue(refused.isEmpty)
            }
            let gone = try await store.deleteFoodLogEntries(ids: ["a", "b"], intake: key)
            XCTAssertEqual(Set(gone.map(\.id)), ["a", "b"])
        }
        let store = try await WhoopStore(path: path)
        let active = try await store.activeFoodIntakes(scope: key.scope)
        XCTAssertTrue(active.isEmpty)
        let replay = try await store.saveFoodIntake([entry("new")], key: key, part: 0)
        XCTAssertFalse(replay)
        let remaining = try await store.foodLogEntries(from: "2026-12-19", to: "2026-12-19")
        XCTAssertEqual(remaining, [entry("other")])
    }

    func testSameSecondEditProtectsEveryPartAndExpiryDoesNotPermitReplay() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("food.sqlite").path
        let edited = WhoopStore.FoodIntakeKey(scope: "day", operation: "edited")
        let expires = WhoopStore.FoodIntakeKey(scope: "day", operation: "expires")
        do {
            let store = try await WhoopStore(path: path, clockNowMs: { 10_000_000 })
            _ = try await store.saveFoodIntake([entry("a")], key: edited, part: 0)
            _ = try await store.saveFoodIntake([entry("b")], key: edited, part: 1)
            _ = try await store.saveFoodIntake([entry("c")], key: expires, part: 0)
            var changed = entry("b")
            changed.name = "Updated"
            _ = try await store.saveFoodLogEntries([changed])
            let refused = try await store.deleteFoodLogEntries(ids: ["a", "b"], intake: edited)
            XCTAssertTrue(refused.isEmpty)
            let active = try await store.activeFoodIntakes(scope: "day")
            XCTAssertEqual(active, ["expires": ["c"]])
        }
        let reopened = try await WhoopStore(path: path, clockNowMs: { 10_000_000 + UndoTap.windowMs })
        let active = try await reopened.activeFoodIntakes(scope: "day")
        XCTAssertTrue(active.isEmpty)
        let refused = try await reopened.deleteFoodLogEntries(ids: ["c"], intake: expires)
        XCTAssertTrue(refused.isEmpty)
        let replay = try await reopened.saveFoodIntake([entry("d")], key: expires, part: 0)
        XCTAssertFalse(replay)
        let remaining = try await reopened.foodLogEntries(from: "2026-12-19", to: "2026-12-19")
        XCTAssertEqual(Set(remaining.map(\.id)), ["a", "b", "c"])
        XCTAssertEqual(remaining.first(where: { $0.id == "b" })?.name, "Updated")
    }
}
