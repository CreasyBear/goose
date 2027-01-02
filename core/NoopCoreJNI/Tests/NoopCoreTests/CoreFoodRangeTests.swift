import Foundation
import WhoopStore
import XCTest
@testable import NoopCore

final class CoreFoodRangeTests: XCTestCase {
    func testRangeReturnsTheSameMealsAsSingleDayReads() async throws {
        let store = try await WhoopStore.inMemory()
        let days = ["2026-12-01", "2026-12-02", "2026-12-04", "2026-12-05"]
        let entries = days.enumerated().map { index, day in
            let time = 1_798_000_000 + index * 86_400
            return FoodLogEntry(id: day, loggedAt: time, day: day, foodId: nil, name: "Lunch",
                                brand: nil, grams: nil, per100g: nil, totals: [:],
                                origin: .quick, createdAt: time, updatedAt: time)
        }
        _ = try await store.saveFoodLogEntries(entries)
        let json = await CoreFood.run("food.daysInRange", args: ["startDay": days[1], "endDay": days[2]], store: store)
        let response = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        let rows = try XCTUnwrap(response["days"] as? [[String: Any]])
        XCTAssertEqual(rows.compactMap { $0["day"] as? String }, [days[1], days[2]])
        for (index, row) in rows.enumerated() {
            let one = await CoreFood.run("food.day", args: ["day": days[index + 1]], store: store)
            let single = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(one.utf8)) as? [String: Any])
            let expected = try XCTUnwrap(single["meals"] as? [[String: Any]])
            let actual = try XCTUnwrap(row["meals"] as? [[String: Any]])
            XCTAssertEqual(actual.compactMap { $0["kind"] as? String }, expected.compactMap { $0["kind"] as? String })
            XCTAssertEqual(actual.compactMap { $0["start"] as? Int }, expected.compactMap { $0["start"] as? Int })
            XCTAssertFalse(actual.isEmpty)
        }
    }
}
