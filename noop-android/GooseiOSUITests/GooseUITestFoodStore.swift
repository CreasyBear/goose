import Foundation
import GooseFixtureSupport
import SQLite3
import XCTest

/// Synthetic meals written and removed through `GooseFixtureSupport` (`GooseCore.CoreUndo`) on the app's live
/// `whoop.sqlite`, so the derived food-log day totals (`metricSeries`, source `food-log`) are re-banked exactly as the
/// app re-banks them. A raw `DELETE FROM foodLogEntry` leaves those totals stale; nothing here deletes daily metrics directly.
final class GooseUITestFoodStore {
    let path: String
    private let client: SyntheticMealStoreClient

    init(path: String) {
        self.path = path
        self.client = SyntheticMealStoreClient(databasePath: path)
    }

    /// Saves `entries` (the store validates them and re-banks their days).
    func save(_ entries: [SyntheticMealFixture]) throws {
        guard !entries.isEmpty else { return }
        try client.save(entries)
    }

    /// Removes exactly `ids` (the store re-banks the days they were on).
    func delete(_ ids: Set<String>) throws {
        guard !ids.isEmpty else { return }
        try client.delete(ids)
    }

    /// Every meal id in the store (read only).
    func mealIds() throws -> Set<String> {
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT id FROM foodLogEntry", -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        var out = Set<String>()
        while sqlite3_step(statement) == SQLITE_ROW { out.insert(String(cString: sqlite3_column_text(statement, 0))) }
        return out
    }

    /// Every derived food-log total, keyed `day|key` (read only).
    func totals() throws -> [String: Double] {
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        let sql = "SELECT day, key, value FROM metricSeries WHERE deviceId = '\(SyntheticMealStoreClient.foodLogSourceId)'"
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        var out: [String: Double] = [:]
        while sqlite3_step(statement) == SQLITE_ROW {
            out["\(String(cString: sqlite3_column_text(statement, 0)))|\(String(cString: sqlite3_column_text(statement, 1)))"] =
                sqlite3_column_double(statement, 2)
        }
        return out
    }

    /// A quick synthetic meal with kcal and macros.
    static func meal(_ id: String, _ name: String, _ at: Int64, _ day: String, _ kcal: Double, _ p: Double, _ c: Double, _ f: Double) -> SyntheticMealFixture {
        SyntheticMealFixture.quick(
            id: id,
            name: name,
            loggedAtSec: at,
            dayIso: day,
            energyKcal: kcal,
            proteinGrams: p,
            carbsGrams: c,
            fatGrams: f
        )
    }
}

/// The derived food-log totals around one test. Ownership is registered before anything risky: `mealIdsAtStart` is
/// taken when the guard is made (before fixtures and before the app writes), so every meal created after it, whether
/// a fixture, a same-day sentinel or an app write a failed test never got to record, belongs to the test, and nothing
/// that existed before is ever touched. `baseline` is the totals then; `withFixtures` the totals after the fixtures.
final class GooseFoodTotalsGuard {
    let food: GooseUITestFoodStore
    let baseline: [String: Double]
    let mealIdsAtStart: Set<String>
    private(set) var withFixtures: [String: Double]
    private(set) var fixtureIds: Set<String> = []

    init(_ food: GooseUITestFoodStore) throws {
        self.food = food
        baseline = try food.totals()
        mealIdsAtStart = try food.mealIds()
        withFixtures = baseline
    }

    /// Saves the test's fixture meals (including unrelated same-day rows) and records the totals they give.
    func addFixtures(_ entries: [SyntheticMealFixture]) throws {
        fixtureIds.formUnion(entries.map(\.id)) // owned before the write, so a failed save is still cleaned up
        try food.save(entries)
        withFixtures = try food.totals()
    }

    /// Removes, through the store, first the meals the test created that are not fixtures, then the fixtures; every
    /// removal runs before anything is checked, so a failed check never leaves rows behind. Then checks: after the
    /// first step the totals equal `withFixtures` (unrelated same-day rows still counted), after the second `baseline`,
    /// and no meal created by the test remains.
    func restore(file: StaticString = #filePath, line: UInt = #line) {
        var problems: [String] = []
        let created = ((try? food.mealIds()) ?? []).subtracting(mealIdsAtStart)
        do { try food.delete(created.subtracting(fixtureIds)) } catch { problems.append("removing the test's meals failed: \(error)") }
        let afterOwned = try? food.totals()
        do { try food.delete(created.intersection(fixtureIds)) } catch { problems.append("removing the fixtures failed: \(error)") }
        let afterAll = try? food.totals()
        let left = ((try? food.mealIds()) ?? mealIdsAtStart.union(created)).subtracting(mealIdsAtStart)
        for problem in problems { XCTFail(problem, file: file, line: line) }
        XCTAssertEqual(afterOwned, withFixtures,
                       "removing the test's own meals did not restore the day totals with the fixtures still logged", file: file, line: line)
        XCTAssertEqual(afterAll, baseline, "removing the fixtures did not restore the pre-test day totals", file: file, line: line)
        XCTAssertEqual(left, [], "meals created by the test outlived cleanup", file: file, line: line)
    }

    /// The backstop for tests that remove their own fixtures: removes, through the store, every meal created since the
    /// guard was made that is still there, then checks the totals equal `baseline` and no such meal remains.
    func restoreToBaseline(file: StaticString = #filePath, line: UInt = #line) {
        let created = ((try? food.mealIds()) ?? []).subtracting(mealIdsAtStart)
        var problem: String?
        do { try food.delete(created) } catch { problem = "removing the test's meals failed: \(error)" }
        let after = try? food.totals()
        let left = ((try? food.mealIds()) ?? created.union(mealIdsAtStart)).subtracting(mealIdsAtStart)
        if let problem { XCTFail(problem, file: file, line: line) }
        XCTAssertEqual(after, baseline, "the food-log day totals were not restored", file: file, line: line)
        XCTAssertEqual(left, [], "meals created by the test outlived cleanup", file: file, line: line)
    }
}
