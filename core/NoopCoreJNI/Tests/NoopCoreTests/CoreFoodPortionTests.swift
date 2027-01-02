import Foundation
import WhoopStore
import XCTest
@testable import NoopCore

final class CoreFoodPortionTests: XCTestCase {
    func testMakeRecipeLookupCartFirstWeightAndUndo() async throws {
        let store = try await WhoopStore.inMemory()
        let time = 1_798_000_000
        let totals = ["energy_kcal": 500.0, "fiber_g": 7, "alcohol_g": 3]
        let quick = FoodLogEntry(id: "plate", loggedAt: time, day: "2026-12-01", foodId: nil, name: "Plate",
                                 grams: nil, per100g: nil, totals: totals, origin: .quick, createdAt: time, updatedAt: time)
        let measured = FoodLogEntry(id: "rice", loggedAt: time, day: quick.day, foodId: "own:rice", name: "Rice",
                                    grams: 200, per100g: ["energy_kcal": 130], totals: ["energy_kcal": 260],
                                    origin: .search, createdAt: time, updatedAt: time)
        let saved = try await store.saveFoodLogEntries([quick, measured])
        XCTAssertTrue(saved)

        func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
            let json = await CoreFood.run(op, args: args, store: store)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        }
        let mixed = try await call("food.makeRecipe", ["name": "Mix", "ids": ["plate", "rice"], "servings": 2])
        XCTAssertEqual(mixed["portionTotals"] as? FoodNutrientValues, ["energy_kcal": 380, "fiber_g": 3.5, "alcohol_g": 1.5])
        XCTAssertNil(mixed["servingG"])
        let missing = try await call("food.makeRecipe", ["name": "Partial", "ids": ["plate", "missing"]])
        XCTAssertEqual(missing["error"] as? String, "invalid")
        let made = try await call("food.makeRecipe", ["name": "Plate", "ids": ["plate"], "recipeId": "test"])
        XCTAssertEqual(made["id"] as? String, "recipe:test")
        let selected = try await call("food.item", ["id": "recipe:test"])
        XCTAssertEqual(selected["portionTotals"] as? FoodNutrientValues, totals)
        let lines: [[String: Any]] = [["item": selected], ["item": selected, "grams": 350],
                                      ["item": selected, "portions": 2], ["item": selected, "portions": 2, "grams": 700]]
        let logged = try await call("food.logCart", ["at": time, "items": lines])
        let rows = try XCTUnwrap(logged["entries"] as? [[String: Any]])
        guard rows.count == 4 else { return XCTFail("The cart must save all four lines") }
        let weights: [Double?] = [nil, 350, nil, 700]
        for (index, row) in rows.enumerated() {
            let id = try XCTUnwrap(row["id"] as? String)
            let loaded = try await store.foodLogEntry(id: id)
            let entry = try XCTUnwrap(loaded)
            XCTAssertEqual(entry.grams, weights[index])
            XCTAssertEqual(entry.totals, index < 2 ? totals : totals.mapValues { $0 * 2 })
            XCTAssertEqual(entry.per100g == nil, entry.grams == nil)
            XCTAssertEqual(entry.loggedAt, time)
            XCTAssertEqual(entry.recipeId, "test")
        }
        let id = try XCTUnwrap(rows.first?["id"] as? String)
        let edit = try await call("food.edit", ["id": id, "grams": 350])
        let weighed = try await store.foodLogEntry(id: id)
        XCTAssertEqual(weighed?.grams, 350)
        XCTAssertEqual(weighed?.totals, totals)
        let undo = try await call("food.revertEdit", [
            "expected": try XCTUnwrap(edit["updatedVersion"] as? String),
            "previous": try XCTUnwrap(edit["previousVersion"] as? String)
        ])
        XCTAssertEqual(undo["changed"] as? Bool, true)
        let restored = try await store.foodLogEntry(id: id)
        XCTAssertNil(restored?.grams)
        XCTAssertNil(restored?.per100g)
        XCTAssertEqual(restored?.totals, totals)
        let recent = try await call("food.recents", [:])
        let recents = try XCTUnwrap(recent["items"] as? [[String: Any]])
        let found = recents.compactMap { $0["item"] as? [String: Any] }.first { $0["id"] as? String == "recipe:test" }
        XCTAssertEqual(found?["portionTotals"] as? FoodNutrientValues, totals)
    }
}
