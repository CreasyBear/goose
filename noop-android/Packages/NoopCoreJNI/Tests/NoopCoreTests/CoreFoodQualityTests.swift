import Foundation
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

final class CoreFoodQualityTests: XCTestCase {
    private struct Week: Decodable {
        struct Day: Decodable { let day: String }
        let days: [Day]
        let loggedDays: Int
        let score: FoodScore.Result?
        let nutrients: FoodNutrientReport.Report?
        let quality: FoodScore.Quality?
        let weekNeeded: Int?
    }

    private func meal(_ id: String, day: String, at second: Int, protein: Double = 10) -> FoodLogEntry {
        FoodLogEntry(id: id, loggedAt: second, day: day, foodId: nil, name: "Lunch",
                     brand: nil, grams: nil, per100g: nil, totals: ["energy_kcal": 200, "protein_g": protein],
                     origin: .quick, createdAt: second, updatedAt: second)
    }

    private func week(_ store: WhoopStore, _ day: String, cutoff: Int, span: String? = "week") async throws -> Week {
        var args: [String: Any] = ["day": day, "today": "2026-12-22", "score": true,
                                   "sex": "female", "age": 30, "heightCm": 175, "weightKg": 60]
        if let span {
            args["qualitySpan"] = span
            args["cutoffSec"] = cutoff
        }
        let json = await CoreFood.run("food.week", args: args, store: store)
        return try JSONDecoder().decode(Week.self, from: Data(json.utf8))
    }

    func testQualityEndsOnSelectionWhileDayStripKeepsToday() async throws {
        let start = try XCTUnwrap(GooseDay(iso: "2026-12-22")?.span).lowerBound
        let store = try await WhoopStore.inMemory(clockNowMs: { Int64(start + 600) * 1_000 })
        _ = try await store.saveFoodLogEntries([
            meal("at", day: "2026-12-22", at: start + 600),
            meal("later", day: "2026-12-22", at: start + 601, protein: 90)
        ])
        for (end, first, count) in [("2026-12-19", "2026-12-13", 0), ("2026-12-21", "2026-12-15", 0),
                                    ("2026-12-22", "2026-12-16", 1)] {
            let result = try await week(store, end, cutoff: start + 900)
            XCTAssertEqual(result.days.count, 7)
            XCTAssertEqual(result.days.first?.day, first)
            XCTAssertEqual(result.days.last?.day, end)
            XCTAssertEqual(result.loggedDays, count)
            XCTAssertNil(result.score)
            XCTAssertEqual(result.quality?.loggedDays, count)
            XCTAssertNil(result.quality?.figure)
            let report = try XCTUnwrap(result.nutrients)
            XCTAssertEqual(report.from, first)
            XCTAssertEqual(report.to, end)
            XCTAssertEqual(report.loggedDays, count)
            XCTAssertEqual(report.rows.first { $0.nutrient == .proteinG }?.today, count == 1 ? 10 : 0)
        }
        let strip = try await week(store, "2026-12-19", cutoff: start, span: nil)
        XCTAssertEqual(strip.days.last?.day, "2026-12-22")
        XCTAssertEqual(strip.loggedDays, 1)
        XCTAssertNil(strip.nutrients)
        XCTAssertNil(strip.weekNeeded)
        XCTAssertNil(strip.quality)

        let emptyStore = try await WhoopStore.inMemory(clockNowMs: { Int64(start + 600) * 1_000 })
        let empty = try await week(emptyStore, "2026-12-22", cutoff: start + 600)
        XCTAssertEqual(empty.loggedDays, 0)
        XCTAssertEqual(empty.nutrients?.loggedDays, 0)
    }

    func testLogicalRolloverAndFifthDayUseTheSameSnapshotForScoreAndNutrients() async throws {
        let start = try XCTUnwrap(GooseDay(iso: "2026-12-22")?.span).lowerBound
        let store = try await WhoopStore.inMemory(clockNowMs: { Int64(start + 600) * 1_000 })
        var entries = try (18...21).map { d -> FoodLogEntry in
            let day = "2026-12-\(d)"
            let at = try XCTUnwrap(GooseDay(iso: day)?.span).lowerBound
            return meal(day, day: day, at: at)
        }
        entries.append(meal("boundary", day: "2026-12-22", at: start, protein: 30))
        entries.append(meal("after", day: "2026-12-22", at: start + 1, protein: 80))
        _ = try await store.saveFoodLogEntries(entries)
        let before = try await week(store, "2026-12-23", cutoff: start - 1)
        XCTAssertEqual(before.days.last?.day, "2026-12-21")
        XCTAssertEqual(before.loggedDays, 4)
        XCTAssertNil(before.score)
        XCTAssertNil(before.quality?.figure)
        XCTAssertEqual(before.quality?.loggedDays, 4)
        XCTAssertEqual(before.nutrients?.loggedDays, 4)
        XCTAssertEqual(before.weekNeeded, 4)
        let protein = try XCTUnwrap(before.nutrients?.rows.first { $0.nutrient == .proteinG })
        XCTAssertEqual(protein.average, 10)
        XCTAssertEqual(try XCTUnwrap(protein.reference?.amount), 49.8, accuracy: 0.0001)
        XCTAssertEqual(protein.reference?.source, "EFSA 0.83 g/kg")
        let at = try await week(store, "2026-12-23", cutoff: start)
        XCTAssertEqual(at.days.last?.day, "2026-12-22")
        XCTAssertEqual(at.loggedDays, 5)
        XCTAssertEqual(at.quality?.loggedDays, 5)
        XCTAssertEqual(at.nutrients?.loggedDays, 5)
        XCTAssertEqual(at.nutrients?.rows.first { $0.nutrient == .proteinG }?.average, 14)
        let day = try await week(store, "2026-12-22", cutoff: start, span: "day")
        XCTAssertEqual(day.quality, at.quality)
        XCTAssertEqual(day.loggedDays, 5)
        XCTAssertEqual(day.nutrients?.loggedDays, 1)
        XCTAssertEqual(day.nutrients?.rows.first { $0.nutrient == .proteinG }?.today, 30)
    }

    func testFiveDaysKeepRecordedZeroPartialFibreAndEPAOnlyAcrossWindows() async throws {
        let start = try XCTUnwrap(GooseDay(iso: "2026-12-22")?.span).lowerBound
        let store = try await WhoopStore.inMemory(clockNowMs: { Int64(start + 600) * 1_000 })
        var meals = try (18...22).map { d -> FoodLogEntry in
            let day = "2026-12-\(d)"
            var row = meal(day, day: day, at: try XCTUnwrap(GooseDay(iso: day)?.span).lowerBound)
            row.totals = ["energy_kcal": 400, "sugar_g": 0]
            if d == 22 { row.totals["fiber_g"] = 10 }
            return row
        }
        _ = try await store.saveFoodLogEntries(meals)
        let four = try await week(store, "2026-12-21", cutoff: start)
        XCTAssertNil(four.quality?.figure)
        XCTAssertEqual(four.quality?.loggedDays, 4)
        XCTAssertEqual(four.nutrients?.rows.first { $0.nutrient == .sugarG }?.known, true)
        XCTAssertEqual(four.nutrients?.rows.first { $0.nutrient == .fiberG }?.known, false)
        let five = try await week(store, "2026-12-22", cutoff: start)
        let sugar = try XCTUnwrap(five.nutrients?.rows.first { $0.nutrient == .sugarG })
        XCTAssertTrue(sugar.known)
        XCTAssertFalse(sugar.partial)
        XCTAssertEqual(sugar.average, 0)
        XCTAssertEqual(five.nutrients?.rows.first { $0.nutrient == .sodiumMg }?.known, false)
        let fibre = try XCTUnwrap(five.nutrients?.rows.first { $0.nutrient == .fiberG })
        XCTAssertTrue(fibre.known)
        XCTAssertTrue(fibre.partial)
        XCTAssertEqual(fibre.coverage, 0.2, accuracy: 0.0001)
        XCTAssertEqual(fibre.average, 2)
        let day = try await week(store, "2026-12-22", cutoff: start, span: "day")
        XCTAssertEqual(day.quality, five.quality)
        XCTAssertEqual(day.nutrients?.rows.first { $0.nutrient == .fiberG }?.partial, false)
        XCTAssertEqual(day.nutrients?.rows.first { $0.nutrient == .fiberG }?.today, 10)

        for index in meals.indices {
            meals[index].totals["sodium_mg"] = 2_750
            meals[index].totals["alcohol_g"] = 0
            meals[index].totals["epa_g"] = 0.125
            meals[index].updatedAt += 1
        }
        _ = try await store.saveFoodLogEntries(meals)
        let scored = try await week(store, "2026-12-22", cutoff: start, span: "day")
        let quality = try XCTUnwrap(scored.quality)
        XCTAssertTrue(quality.usesDefaults)
        XCTAssertEqual(quality.figure, FoodScore.week(entries: meals, lastDay: "2026-12-22", male: false)?.score)
        XCTAssertEqual(quality.parts.first { $0.component == .fishOmega3 }?.evidence, .partial)
        XCTAssertEqual(quality.parts.first { $0.component == .redMeat }?.evidence, .missing)
        XCTAssertNil(quality.parts.first { $0.component == .redMeat }?.points)
        XCTAssertEqual(quality.parts.first { $0.component == .fishOmega3 }?.points, 5)
        XCTAssertEqual(quality.parts.first { $0.component == .sodium }?.amountPerDay, 2_750)
        XCTAssertEqual(quality.parts.first { $0.component == .sodium }?.points, 5)
        XCTAssertEqual(quality.parts.first { $0.component == .alcohol }?.points, 10)
        let omega = try XCTUnwrap(scored.nutrients?.rows.first { $0.nutrient == .epaG })
        XCTAssertTrue(omega.known)
        XCTAssertTrue(omega.partial)
        XCTAssertEqual(omega.coverage, 1)
        XCTAssertEqual(omega.today, 0.125)

        var zero = meal("zero", day: "2026-12-22", at: start + 1)
        zero.totals = ["energy_kcal": 0, "salt_g": 0]
        _ = try await store.saveFoodLogEntries([zero])
        let withZero = try await week(store, "2026-12-22", cutoff: start + 1, span: "day")
        let salt = try XCTUnwrap(withZero.nutrients?.rows.first { $0.nutrient == .saltG })
        XCTAssertTrue(salt.known)
        XCTAssertTrue(salt.partial)
        XCTAssertEqual(salt.today, 0)
        XCTAssertEqual(salt.coverage, 0)
    }

    func testQualityEvidenceUsesTheSameWeekForBothTabsAndDistinguishesMeasuredZeros() async throws {
        let start = try XCTUnwrap(GooseDay(iso: "2026-12-22")?.span).lowerBound
        let store = try await WhoopStore.inMemory(clockNowMs: { Int64(start + 600) * 1_000 })
        let entries = try (18...22).map { d -> FoodLogEntry in
            let day = "2026-12-\(d)"
            var row = meal(day, day: day, at: try XCTUnwrap(GooseDay(iso: day)?.span).lowerBound)
            row.totals = ["energy_kcal": 200]
            return row
        }
        _ = try await store.saveFoodLogEntries(entries)
        let empty = try await week(store, "2026-12-22", cutoff: start)
        let strip = try await week(store, "2026-12-22", cutoff: start, span: nil)
        XCTAssertEqual(strip.score?.score, 40) // The legacy week strip is unchanged.
        XCTAssertNil(strip.quality)
        let quality = try XCTUnwrap(empty.quality)
        XCTAssertNil(quality.figure)
        XCTAssertEqual(quality.parts.map(\.component), FoodScore.Component.allCases)
        XCTAssertTrue(quality.parts.allSatisfy { $0.evidence == .missing && $0.points == nil && $0.amountPerDay == nil })

        var measured = meal("measured", day: "2026-12-22", at: start + 1)
        measured.foodId = "bls:G000000"
        measured.grams = 80
        measured.per100g = ["sugar_g": 0]
        measured.totals = ["energy_kcal": 200, "sodium_mg": 0, "alcohol_g": 0, "fiber_g": 10]
        _ = try await store.saveFoodLogEntries([measured])
        for span in ["day", "week"] {
            let report = try await week(store, "2026-12-22", cutoff: start + 1, span: span)
            let coverage = try XCTUnwrap(report.quality)
            XCTAssertNotNil(coverage.figure)
            XCTAssertTrue(coverage.usesDefaults)
            for id in [FoodScore.Component.vegetables, .sugaryDrinks, .sodium, .alcohol] {
                XCTAssertEqual(coverage.parts.first { $0.component == id }?.evidence, .partial)
            }
            XCTAssertEqual(coverage.parts.first { $0.component == .fishOmega3 }?.evidence, .missing)
            let sodium = try XCTUnwrap(report.nutrients?.rows.first { $0.nutrient == .sodiumMg })
            XCTAssertTrue(sodium.known)
            XCTAssertTrue(sodium.partial)
            XCTAssertEqual(sodium.average, 0)
            XCTAssertEqual(sodium.coverage, span == "day" ? 0.5 : 1.0 / 6.0, accuracy: 0.0001)
        }
    }
}
