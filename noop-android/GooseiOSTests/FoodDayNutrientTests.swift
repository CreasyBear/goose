import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandCore
import SwiftUI
import Testing
import WhoopStore
@testable import GooseiOS
@testable import GooseScreens

@MainActor
@Suite(.serialized)
struct FoodDayNutrientTests {
    @Test func eatenFigureMovesTheWholeUnitBelowOnlyWhenNeeded() {
        func size<V: View>(_ view: V, width: CGFloat, type: DynamicTypeSize) -> CGSize {
            let host = UIHostingController(rootView: view.dynamicTypeSize(type))
            return host.sizeThatFits(in: CGSize(width: width, height: 667))
        }
        let figure = FoodDotMatrixFigure(text: "1,170", unit: "kcal", heightPt: 56, allowsUnitBelow: true)
        let unit = Text("kcal").font(FoodType.figureUnit56).monospacedDigit().fixedSize()
        let unitHeight = size(unit, width: 375, type: .accessibility3).height
        let wide = size(figure, width: 430, type: .large)
        for width: CGFloat in [375, 402] {
            // Journal and Food each keep 20 points either side.
            let available = width - 80
            let regular = size(figure, width: available, type: .large)
            #expect(abs(regular.height - wide.height) <= 1)
            let large = size(figure, width: available, type: .accessibility3)
            #expect(large.width <= available)
            #expect(abs(large.height - (56 * 1.2 + 4 + unitHeight)) <= 1)
        }
    }

    @Test func sampleMealsAndDosesAreIndependentOfTheIntakeCurve() async throws {
        let bundle = try await SamplePerson.bundle()
        let day = bundle.foodDay
        #expect(day.dayISO == "2026-12-22")
        #expect(day.mealIds.count == 3)
        #expect(day.energyKcal == 1_170)
        #expect(day.proteinG == 80)
        #expect(day.carbsG == 126)
        #expect(day.fatG == 38)
        #expect(day.caffeineMg == 120)

        var snapshot = bundle.food
        snapshot.intakeKcalPerHour = Float32Samples([Float](repeating: 777, count: snapshot.sampleCount))
        let projection = GooseCore.foodDayProjection(
            from: snapshot, nowEpochSec: bundle.today.nowEpochSec,
            dayISO: day.dayISO, zoneID: day.zoneID, doses: bundle.inputs.today.doses
        )
        let state = presentFoodDay(projection)
        #expect(Array(state.fedState.compactMap { $0 }.prefix(5)) == [777, 777, 777, 777, 777])
        #expect(state.fedState != day.fedState)
        #expect(state.eatenKcal == day.eatenKcal)
        #expect(state.burnedKcal == day.burnedKcal)
        let rows = FoodDayNutrientRows(state) {}
        #expect(rows.protein.valueText == "80")
        #expect(rows.protein.detail == "27% of energy")
        #expect(rows.carbs.valueText == "126")
        #expect(rows.carbs.detail == "43% of energy")
        #expect(rows.fat.valueText == "38")
        #expect(rows.fat.detail == "29% of energy")
        for row in [rows.protein, rows.carbs, rows.fat] { #expect(row.unitText == "g") }
        #expect(rows.caffeine.valueText == "120")
        #expect(rows.caffeine.unitText == "mg")
        #expect(rows.alcohol.valueText == "—")
        #expect(rows.alcohol.unitText == nil)
    }

    @Test func storeReadUsesLoggedKeysAndOnlyIntakeThroughNow() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let day = try #require(PkLocalDate(iso: "2026-12-21"))
        let window = DoseDueSlots.logicalDayWindow(day, zone: .timeZone(perth))
        let now = window.start + 8 * 3_600
        let store = try await WhoopStore.inMemory()
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(perth), clock: { now })
        func meal(_ id: String, _ time: Int64, _ totals: FoodNutrientValues) -> FoodLogEntry {
            FoodLogEntry(id: id, loggedAt: Int(time), day: day.description, foodId: nil, name: id,
                         grams: nil, per100g: nil, totals: totals, origin: .quick,
                         createdAt: Int(time), updatedAt: Int(time))
        }
        let saved = try await store.saveFoodLogEntries([
            meal("Breakfast", window.start, ["energy_kcal": 300, "carbs_g": 0, "fiber_g": 2, "fat_g": 5]),
            meal("Lunch", now, ["energy_kcal": 200, "fiber_g": 4, "alcohol_g": 2.5]),
            meal("Dinner", now + 1, ["energy_kcal": 600, "protein_g": 10, "carbs_g": 30, "fiber_g": 11])
        ])
        try #require(saved)
        // At 11:00 Perth this dose's own clock still reads 03:00, on the prior logical day.
        try await journal.logDose(try DoseEvent("abroad", "caffeine", "Caffeine", 40, now - 3_600, 5.5,
                                                utcOffsetSeconds: 0))
        try await journal.logDose(try DoseEvent("unknown", "caffeine", "Caffeine", 0, now - 900, 5.5,
                                                doseUnknown: true))
        try await journal.logDose(try DoseEvent("typed", "caffeine", "Caffeine", 75, now, 5.5,
                                                doseAmount: 0.075, doseUnit: .g))
        try await journal.logDose(try DoseEvent("later", "caffeine", "Caffeine", 90, now + 1, 5.5))
        let request = FoodDayRequest(generation: 1, sessionId: UUID().uuidString, sourceRevision: 0,
                                     nowSec: now, dayISO: day.description, zoneID: perth.identifier,
                                     fromSec: window.start, throughSec: window.end)
        let projection = try await GooseCore.foodDay(request, strap: store, journal: journal, defaults: GoalPreferenceImage())
        let state = presentFoodDay(projection)
        #expect(state.energyKcal == 500)
        #expect(state.proteinG == nil)
        #expect(state.carbsG == 0)
        #expect(state.fiberG == 6)
        #expect(state.alcoholG == 2.5)
        #expect(state.caffeineMg == 75)
        let rows = FoodDayNutrientRows(state) {}
        #expect(rows.protein.valueText == "—")
        #expect(rows.protein.unitText == nil)
        #expect(rows.protein.barFraction == nil)
        #expect(rows.carbs.valueText == "0")
        #expect(rows.carbs.unitText == "g")
        #expect(rows.carbs.detail == "0% of energy")
        #expect(rows.carbs.barFraction == 0)
        #expect(rows.fat.detail == "9% of energy")
        #expect(rows.fibre.valueText == "6")
        #expect(rows.fibre.unitText == "g")
        #expect(rows.fibre.detail == "12 g per 1,000 kcal")
        #expect(rows.alcohol.valueText == "2.5")
        #expect(rows.alcohol.unitText == "g")
        #expect(rows.caffeine.valueText == "75")
        #expect(rows.caffeine.unitText == "mg")
        #expect(state.missingReasons.contains { $0.hasPrefix("caffeine_excluded:") })
        #expect(rows.caffeine.detail != "From doses")
    }

    @Test func zeroAmountsKeepTheirUnitsAndNeedPositiveEnergyForRatios() throws {
        let start = Int64(SamplePerson.at(4).timeIntervalSince1970)
        let meal = GooseFoodEntry(id: "zero", loggedAtEpochSec: start, name: "Zero", kcal: 0,
                                  proteinG: 0, carbsG: 0, fatG: 0, fiberG: 0, alcoholG: 0)
        let snapshot = try FoodDaySnapshot.build(FoodDayInputs(dayIso: SamplePerson.day.description,
                                                               dayStartEpochSec: start, entries: [meal]))
        let dose = GooseDoseRecord(id: "zero", compoundId: "caffeine", amount: 0, unit: .mg, takenAtEpochSec: start)
        func rows(at time: Int64) -> FoodDayNutrientRows {
            let day = GooseCore.foodDayProjection(from: snapshot, nowEpochSec: time, dayISO: snapshot.dayIso,
                                                  zoneID: TimeZone.current.identifier, doses: [dose])
            return FoodDayNutrientRows(presentFoodDay(day)) {}
        }
        let before = rows(at: start - 1)
        let after = rows(at: start)
        for row in [before.protein, before.carbs, before.fat, before.fibre, before.caffeine, before.alcohol] {
            #expect(row.valueText == "—")
            #expect(row.unitText == nil)
        }
        for row in [after.protein, after.carbs, after.fat, after.fibre, after.alcohol] {
            #expect(row.valueText == "0")
            #expect(row.unitText == "g")
            #expect(row.detail == "Logged")
            #expect(row.barFraction == nil)
        }
        #expect(after.caffeine.valueText == "0")
        #expect(after.caffeine.unitText == "mg")
    }
}
