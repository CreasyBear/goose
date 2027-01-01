import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import StrandCore
import Testing
import WhoopStore
@testable import GooseiOS
@testable import GooseScreens

@MainActor
@Suite(.serialized)
struct FoodEnergyElapsedTests {
    @Test func dietQualityUsesSampleProfileAndWithholdsSparseAverages() async throws {
        let zone = try #require(TimeZone(identifier: "Australia/Perth"))
        let now = GooseThreePatientBoot.Patient.sample.nowEpochSec
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(zone), clock: { now })
        _ = try await GooseSampleSession.fill(journal: journal, strap: store, clock: .file, variant: .area5)
        let session = "sample:" + UUID().uuidString
        @MainActor func read(_ span: Int32, day: String = "2026-12-22", through: Int64) async throws -> DietQualityProjection {
            try await GooseCore.dietQuality(
                DietQualityRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: through,
                                   dayISO: day, zoneID: zone.identifier, sexCode: "F", scoreKey: "ahei2010", nutrientDays: span),
                strap: store, journal: journal, defaults: GoalPreferenceImage())
        }
        let week = try await read(7, through: now)
        let day = try await read(1, through: now)
        #expect(week.daysMeasured == 1)
        #expect(day.daysMeasured == week.daysMeasured)
        #expect(week.ahei == nil)
        #expect(week.components == [Double?](repeating: nil, count: 10))
        #expect(week.averages.allSatisfy { $0 == nil })
        let protein = try #require(day.nutrientIds.firstIndex(of: "protein_g"))
        let reference = try #require(day.references[protein])
        #expect(abs(reference - 49.8) < 0.001)
        #expect(!day.missingReasons.contains("sex_unspecified"))
        for (id, expected) in ["protein_g": 80.0, "carbs_g": 126.0, "fat_g": 38.0] {
            let index = try #require(day.nutrientIds.firstIndex(of: id))
            #expect(day.averages[index] == expected)
        }
        for id in ["fiber_g", "sugar_g", "sodium_mg"] {
            let index = try #require(day.nutrientIds.firstIndex(of: id))
            #expect(day.averages[index] == nil)
        }
        let beforeLast = try await read(1, through: 1_797_927_599)
        #expect(beforeLast.averages[protein] == 66)
        let yesterday = try await read(1, day: "2026-12-21", through: now)
        #expect(yesterday.daysMeasured == 0)
        #expect(yesterday.averages.allSatisfy { $0 == nil })
    }

    @Test func dietQualityKeepsZeroPartialAndMissingDistinctAcrossWindows() async throws {
        let now = GooseThreePatientBoot.Patient.sample.nowEpochSec
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let session = UUID().uuidString
        let meals = (0...4).map { offset -> FoodLogEntry in
            let timestamp = Int(now) - (4 - offset) * 86_400
            var values = ["energy_kcal": 400.0, "sugar_g": 0.0]
            if offset == 4 { values["fiber_g"] = 10 }
            return FoodLogEntry(id: "meal-\(offset)", loggedAt: timestamp, day: "2026-12-\(18 + offset)",
                                foodId: nil, name: "Test meal", grams: nil, per100g: nil, totals: values,
                                origin: .quick, createdAt: timestamp, updatedAt: timestamp)
        }
        let saved = try await store.saveFoodLogEntries(meals)
        try #require(saved)
        @MainActor func read(_ span: Int32, day: String = "2026-12-22") async throws -> DietQualityProjection {
            try await GooseCore.dietQuality(
                DietQualityRequest(generation: 2, sessionId: session, sourceRevision: 0, nowSec: now,
                                   dayISO: day, zoneID: "Australia/Perth", sexCode: nil, scoreKey: "ahei2010", nutrientDays: span),
                strap: store, defaults: GoalPreferenceImage())
        }
        let week = try await read(7)
        let day = try await read(1)
        let four = try await read(7, day: "2026-12-21")
        let sugar = try #require(week.nutrientIds.firstIndex(of: "sugar_g"))
        let fibre = try #require(week.nutrientIds.firstIndex(of: "fiber_g"))
        let sodium = try #require(week.nutrientIds.firstIndex(of: "sodium_mg"))
        let protein = try #require(week.nutrientIds.firstIndex(of: "protein_g"))
        #expect(four.daysMeasured == 4)
        #expect(four.ahei == nil)
        #expect(four.averages[sugar] == 0)
        #expect(four.averages[fibre] == nil)
        #expect(week.averages[sugar] == 0)
        #expect(week.averages[fibre] == 2)
        #expect(day.averages[fibre] == 10)
        #expect(week.averages[sodium] == nil)
        #expect(week.references[protein] == nil)
        let state = presentDietQuality(week)
        let partial = try #require(state.nutrients.first { $0.id == "fiber_g" })
        #expect(partial.partial)
        #expect(!partial.comparable)
        #expect(partial.coverage == 0.2)
        #expect(state.parts.map(\.id) == FoodScore.Component.allCases.map(\.rawValue))
        #expect(state.parts.allSatisfy { $0.points == nil && $0.amount == nil })
        #expect(week.ahei == nil)
        #expect(day.daysMeasured == 5)
        #expect(day.ahei == week.ahei)
        #expect(day.components == week.components)

        var measured = meals
        for index in measured.indices {
            measured[index].totals["sodium_mg"] = 2_750
            measured[index].totals["alcohol_g"] = 0
            measured[index].totals["epa_g"] = 0.125
            measured[index].updatedAt += 1
        }
        let updated = try await store.saveFoodLogEntries(measured)
        try #require(updated)
        let scored = try await read(1)
        let parts = presentDietQuality(scored).parts
        let salt = try #require(parts.first { $0.id == "sodium" })
        #expect(salt.amount == 2_750)
        #expect(salt.points == 5)
        #expect(parts.first { $0.id == "alcohol" }?.points == 10)
        #expect(parts.first { $0.id == "fishOmega3" }?.points == 5)
        #expect(parts.first { $0.id == "redMeat" }?.points == nil)
        #expect(scored.ahei != nil)
        #expect(presentDietQuality(scored).usesDefaults)
        #expect(parts.first { $0.id == "fishOmega3" }?.partial == true)
        #expect(!salt.partial)
        #expect(presentDietQuality(scored).nutrients.first { $0.id == "epa_g" }?.partial == true)

        for index in measured.indices {
            measured[index].foodId = "bls:N000000"
            measured[index].grams = 250
            measured[index].per100g = ["energy_kcal": 160]
            measured[index].updatedAt += 1
        }
        let savedDrinks = try await store.saveFoodLogEntries(measured)
        try #require(savedDrinks)
        let drinks = try await read(7)
        let drinkPart = try #require(presentDietQuality(drinks).parts.first { $0.id == "sugaryDrinks" })
        #expect(drinkPart.amount == nil)
        #expect(drinkPart.points == nil)
    }

    @Test func energyHistoryEndsOnTheSelectedLogicalDateAcrossTheDenverFold() async throws {
        let zone = try #require(TimeZone(identifier: "America/Denver"))
        let last = try #require(PkLocalDate(iso: "2026-10-31"))
        let span = DoseDueSlots.logicalDayWindow(last, zone: .timeZone(zone))
        #expect(span.end - span.start == 25 * 3_600)
        let now = span.end - 60
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let prefs = GoalPreferenceImage()
        let session = UUID().uuidString
        func meal(_ id: String, at second: Int64, kcal: Double) -> FoodLogEntry {
            let timestamp = Int(second)
            return FoodLogEntry(id: id, loggedAt: timestamp, day: last.description, foodId: nil,
                                name: id, grams: nil, per100g: nil, totals: ["energy_kcal": kcal],
                                origin: .quick, createdAt: timestamp, updatedAt: timestamp)
        }
        let saved = try await store.saveFoodLogEntries([
            meal("first", at: now - 10, kcal: 120), meal("later", at: now + 10, kcal: 30)
        ])
        try #require(saved)
        func read(_ day: String, _ count: Int, at instant: Int64) async throws -> FoodWeekProjection {
            let request = FoodEnergyRequest(generation: 4, sessionId: session, sourceRevision: 0,
                                            nowSec: instant, dayISO: day, zoneID: zone.identifier,
                                            profileId: "default", comparisonDayISO: nil)
            return try await GooseCore.foodEnergyHistory(request, days: count, strap: store, defaults: prefs)
        }
        let open = try await read("2026-10-31", 30, at: now)
        #expect(open.days == (2...31).map { String(format: "2026-10-%02d", $0) })
        #expect(open.openDayISO == last.description)
        #expect(open.cutoffSec == now)
        #expect(open.kcal.compactMap { $0 } == [120])
        #expect(open.measuredDays == 1)
        let closed = try await read("2026-10-31", 7, at: span.end)
        #expect(closed.days == Array(open.days.suffix(7)))
        #expect(closed.kcal.compactMap { $0 } == [150])
        #expect(closed.openDayISO == nil)
        #expect(closed.cutoffSec == nil)
        let next = try await read("2026-11-01", 7, at: span.end)
        #expect(next.days.last == "2026-11-01")
        #expect(next.openDayISO == "2026-11-01")
        #expect(next.kcal[5] == 150)
        #expect(next.kcal[6] == nil)
        let prior = try await read("2026-10-30", 30, at: span.end)
        #expect(prior.days.first == "2026-10-01")
        #expect(prior.days.last == "2026-10-30")
        #expect(prior.measuredDays == 0)
        #expect(prior.kcal.allSatisfy { $0 == nil })
    }

    @Test func coldArea5WeekAndRepeatedReadsAgreeWithoutOpeningAnyOtherPage() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let now = GooseThreePatientBoot.Patient.sample.nowEpochSec
        HostTimeZone.configure(tzId: perth.identifier, tzOffsetSec: 28_800)
        defer { HostTimeZone.reset() }
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(perth), clock: { now })
        _ = try await GooseSampleSession.fill(journal: journal, strap: store, clock: .file, variant: .area5)
        let session = "sample:" + UUID().uuidString
        let prefs = try #require(UserDefaults(suiteName: session))
        GooseCore.attachFoodSession(sessionId: session, strap: store, journal: journal, defaults: prefs)
        defer {
            GooseCore.detachFoodSession(sessionId: session)
            prefs.removePersistentDomain(forName: session)
        }

        @MainActor func week() async throws -> FoodWeekState {
            let request = FoodWeekRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now,
                                          dayISO: "2026-12-22", zoneID: perth.identifier, calendarWeek: false)
            return presentFoodWeek(try await GooseCore.foodWeek(request))
        }
        @MainActor func day(_ iso: String) async throws -> FoodDayState {
            let span = try #require(GooseDay(iso: iso)?.span)
            let request = FoodDayRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now, dayISO: iso,
                                         zoneID: perth.identifier, fromSec: Int64(span.lowerBound), throughSec: Int64(span.upperBound))
            return presentFoodDay(try await GooseCore.foodDay(request))
        }

        let first = try await week()
        #expect(first.days == (16...22).map { "2026-12-\($0)" })
        let expected: [Double?] = [nil, 1_665.135, nil, 1_692.542, nil, 1_382.750, 979.448]
        try #require(first.burnKcal.count == expected.count)
        for i in expected.indices {
            if let value = expected[i] {
                let burn = try #require(first.burnKcal[i])
                #expect(abs(burn - value) < 0.001)
            } else {
                #expect(first.burnKcal[i] == nil)
            }
        }
        for (date, count) in [("2026-12-19", 193), ("2026-12-21", 84), ("2026-12-22", 154)] {
            let buckets = try await store.whoopEnergyBuckets(deviceId: "my-whoop", day: date)
            #expect(buckets.count == count)
        }
        let paired = FoodWeekComparison(intake: first.kcal, burn: first.burnKcal)
        #expect(paired.count == 1)
        #expect(first.kcal[6] == 1_170)
        #expect(paired.burn?.rounded() == 979)
        #expect(paired.net?.rounded() == 191)
        #expect(first.targetsKcal == [Double?](repeating: nil, count: 7))
        let second = try await week()
        #expect(second.burnKcal == first.burnKcal)
        for iso in ["2026-12-22", "2026-12-21", "2026-12-19"] {
            let state = try await day(iso)
            #expect(state.goalKcal == nil)
            #expect(state.burnedThroughNowKcal != nil)
        }
        let afterDay = try await week()
        #expect(afterDay.burnKcal == first.burnKcal)
        #expect(afterDay.targetsKcal == first.targetsKcal)

        // The same value becomes a goal only when explicitly saved, even when it matches the formula.
        let energy = try await GooseCore.foodEnergy(FoodEnergyRequest(generation: 1, sessionId: session,
            sourceRevision: 0, nowSec: now, dayISO: "2026-12-22", zoneID: perth.identifier,
            profileId: "default", comparisonDayISO: nil))
        let formula = try #require(energy.formulaTdeeKcal?.rounded())
        #expect(formula == 1_901)
        prefs.set(formula, forKey: FoodTargets.Keys.calories)
        let fixed = try await week()
        #expect(fixed.targetsKcal == [Double?](repeating: formula, count: 7))
        #expect(try await day("2026-12-21").goalKcal == formula)
        #expect(try await day("2026-12-22").goalKcal == formula)
        var plan = DietPlan(goal: .maintain, mode: .simple, pacePercent: 0, form: .balanced,
                            startDay: "2026-12-01", startWeightKg: 60)
        try #require(CoreDietPlan.savePlan(plan, burnKcal: 2_400, to: prefs))
        let planned = try await week()
        #expect(planned.targetsKcal[5] == 1_383)
        #expect(planned.targetsKcal[6] == 2_400)
        #expect(try await day("2026-12-21").goalKcal == planned.targetsKcal[5])
        #expect(try await day("2026-12-22").goalKcal == planned.targetsKcal[6])
        #expect(planned.burnKcal == first.burnKcal)

        // A hidden plan must not fall through to the still-saved fixed goal.
        plan.hideNumbers = true
        try #require(CoreDietPlan.savePlan(plan, burnKcal: 2_400, to: prefs))
        let hidden = try await week()
        #expect(hidden.targetsKcal == first.targetsKcal)
        #expect(hidden.burnKcal == first.burnKcal)
        for iso in ["2026-12-21", "2026-12-22"] {
            let state = try await day(iso)
            #expect(state.goalKcal == nil)
            #expect(state.missingReasons.contains("numbers_hidden"))
        }
    }

    @Test func area5WeekEndsAtTheJournalDateAndCalendarSkipsFutureObservations() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let now = GooseThreePatientBoot.Patient.sample.nowEpochSec
        HostTimeZone.configure(tzId: perth.identifier, tzOffsetSec: 28_800)
        defer { HostTimeZone.reset() }
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(perth), clock: { now })
        _ = try await GooseSampleSession.fill(journal: journal, strap: store, clock: .file, variant: .area5)
        let session = UUID().uuidString
        let prefs = GoalPreferenceImage()
        @MainActor func read(_ day: String, calendar: Bool = false) async throws -> FoodWeekProjection {
            let request = FoodWeekRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now,
                                          dayISO: day, zoneID: perth.identifier, calendarWeek: calendar)
            return try await GooseCore.foodWeek(request, strap: store, journal: journal, defaults: prefs)
        }

        let closed = try await read("2026-12-21")
        #expect(closed.days == (15...21).map { "2026-12-\($0)" })
        #expect(closed.measuredDays == 0)
        #expect(closed.kcal.allSatisfy { $0 == nil })
        #expect(closed.meanKcal == nil)
        #expect(closed.burnKcal.compactMap { $0?.rounded() } == [1_754, 1_665, 1_693, 1_383])
        #expect(closed.openDayISO == nil)
        #expect(closed.cutoffSec == nil)
        let unpaired = FoodWeekComparison(intake: closed.kcal, burn: closed.burnKcal)
        #expect(unpaired.count == 0)
        #expect(unpaired.net == nil)

        let previous = try await read("2026-12-15")
        #expect(previous.days == ["2026-12-09"] + (10...15).map { "2026-12-\($0)" })
        #expect(previous.burnKcal.compactMap { $0?.rounded() } == [1_795, 1_754])
        #expect(previous.measuredDays == 0)
        let current = try await read("2026-12-22")
        #expect(current.days == (16...22).map { "2026-12-\($0)" })
        #expect(current.cutoffSec == now)
        #expect(current.meanKcal == 1_170)
        let paired = FoodWeekComparison(intake: current.kcal, burn: current.burnKcal)
        #expect(paired.count == 1)
        #expect(paired.burn?.rounded() == 979)
        #expect(paired.net?.rounded() == 191)
        let capped = try await read("2026-12-31")
        #expect(capped.dayISO == current.dayISO)
        #expect(capped.days == current.days)

        // Even an existing completion flag on a future calendar date cannot count as an observation.
        try await store.setFoodDayComplete("2026-12-23", true, at: Int(now))
        let calendar = try await read("2026-12-21", calendar: true)
        #expect(calendar.days == (21...27).map { "2026-12-\($0)" })
        #expect(calendar.cutoffSec == now)
        #expect(calendar.openDayISO == "2026-12-22")
        #expect(calendar.kcal.dropFirst(2).allSatisfy { $0 == nil })
        #expect(calendar.burnKcal.dropFirst(2).allSatisfy { $0 == nil })
        #expect(calendar.complete.dropFirst(2).allSatisfy { !$0 })
        #expect(calendar.targetsKcal.allSatisfy { $0 == nil })
    }

    @Test func coldHistoricalWeekPreparesOnlyItsOwnDates() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let sample = GooseThreePatientBoot.Patient.sample.nowEpochSec
        HostTimeZone.configure(tzId: perth.identifier, tzOffsetSec: 28_800)
        defer { HostTimeZone.reset() }
        let store = try await WhoopStore.inMemory(clockNowMs: { sample * 1_000 })
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(perth), clock: { sample })
        _ = try await GooseSampleSession.fill(journal: journal, strap: store, clock: .file, variant: .area5)
        // The host has moved to UTC. The admitted request still belongs to Perth and is
        // outside the default 30-day Energy history.
        HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0)
        let request = FoodWeekRequest(generation: 1, sessionId: UUID().uuidString, sourceRevision: 0,
                                      nowSec: sample + 60 * 86_400, dayISO: "2026-12-21",
                                      zoneID: perth.identifier, calendarWeek: false)
        let prefs = GoalPreferenceImage()
        let week = try await GooseCore.foodWeek(request, strap: store, journal: journal, defaults: prefs)
        #expect(week.days == (15...21).map { "2026-12-\($0)" })
        #expect(week.openDayISO == nil)
        #expect(week.cutoffSec == nil)
        #expect(week.targetsKcal.allSatisfy { $0 == nil })
        // The rolling week also contains the Dec 15 run. Compare the six dates shared
        // with the Dec 22 strip, including the gaps on the 16th, 18th and 20th.
        let shared: [Double?] = [nil, 1_665, nil, 1_693, nil, 1_383]
        #expect(week.burnKcal.dropFirst().map { $0?.rounded() } == shared)
        let monday = try await store.whoopEnergyBuckets(deviceId: "my-whoop", day: "2026-12-21")
        #expect(monday.count == 84)
        let outside = try await store.whoopEnergyBuckets(deviceId: "my-whoop", day: "2026-12-22")
        #expect(outside.isEmpty)
        #expect(HostTimeZone.currentIdentifier == "UTC")
        let again = try await GooseCore.foodWeek(request, strap: store, journal: journal, defaults: prefs)
        #expect(again.burnKcal == week.burnKcal)
        let start: Int64 = 1_797_883_200 - 86_400
        let dated = try await GooseCore.foodDay(FoodDayRequest(generation: 1, sessionId: request.sessionId,
            sourceRevision: 0, nowSec: request.nowSec, dayISO: request.dayISO, zoneID: request.zoneID,
            fromSec: start, throughSec: start + 86_400), strap: store, journal: journal, defaults: prefs)
        #expect(dated.burnedThroughNowKcal == week.burnKcal[6])
        #expect(dated.goalKcal == nil)
    }

    @Test func area5MealsEnergyAndWeekAgreeAtThePerthCutoff() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let now = GooseThreePatientBoot.Patient.sample.nowEpochSec
        HostTimeZone.configure(tzId: perth.identifier, tzOffsetSec: 28_800)
        defer { HostTimeZone.reset() }
        let store = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let journal = try SqliteBiohackStore(path: nil, zone: .timeZone(perth), clock: { now })
        _ = try await GooseSampleSession.fill(journal: journal, strap: store, clock: .file, variant: .area5)
        let day = "2026-12-22"
        let start: Int64 = 1_797_883_200
        let session = UUID().uuidString
        let prefs = GoalPreferenceImage()
        // A later meal is already stored. None of the three through-now comparisons can include it.
        let later = Int(now + 600)
        let saved = try await store.saveFoodLogEntries([
            FoodLogEntry(id: "late", loggedAt: later, day: day, foodId: nil, name: "Late snack", grams: nil,
                         per100g: nil, totals: ["energy_kcal": 125], origin: .quick, createdAt: later, updatedAt: later)
        ])
        try #require(saved)
        let food = try await GooseCore.foodDay(
            FoodDayRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now, dayISO: day,
                           zoneID: perth.identifier, fromSec: start, throughSec: start + 86_400),
            strap: store, journal: journal, defaults: prefs)
        let energy = try await GooseCore.foodEnergy(
            FoodEnergyRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now, dayISO: day,
                              zoneID: perth.identifier, profileId: "default", comparisonDayISO: nil),
            strap: store, journal: journal, defaults: prefs)
        let week = try await GooseCore.foodWeek(
            FoodWeekRequest(generation: 1, sessionId: session, sourceRevision: 0, nowSec: now, dayISO: day,
                            zoneID: perth.identifier, calendarWeek: false),
            strap: store, journal: journal, defaults: prefs)
        let state = presentFoodDay(food)
        let detail = presentFoodEnergy(energy, bedtimeSec: now + 7_200)
        let weekly = presentFoodWeek(week)
        let burn = try #require(detail.expendedKcal)
        #expect(abs(burn - 979.448) < 0.001)
        #expect(state.burnedThroughNowKcal == burn)
        #expect(state.energyKcal == 1_170)
        #expect(detail.consumedKcal == state.energyKcal)
        let net = try #require(detail.balanceKcal)
        #expect(abs(net - 190.552) < 0.001)
        #expect(detail.source == "strapWornTime")
        #expect(detail.confidenceLabel != nil)
        #expect(detail.predictedKcal == nil)
        let formula = try #require(detail.formulaTdeeKcal)
        #expect(abs(formula - 1_382.75 * 1.375) < 0.001)
        let covered = try #require(detail.measuredKcal)
        let gap = try #require(detail.uncoveredBasalKcal)
        let coverage = try #require(detail.coverage)
        let rate = try #require(detail.rate)
        #expect(abs(covered - 739.387) < 0.001)
        #expect(abs(gap - 240.061) < 0.001)
        #expect(abs(coverage - 46_200.0 / 61_200.0) < 1e-8)
        #expect(abs(rate - 57.615) < 0.001)
        let window = try #require(detail.window)
        #expect(window.startSec == start)
        #expect(window.cutoffSec == now)
        #expect(window.fraction(at: now) == 17.0 / 24)
        #expect(window.fraction(at: now + 7_200) == 19.0 / 24)
        #expect(state.window?.bedtimeSec == nil)
        #expect(window.bedtimeSec == now + 7_200)
        #expect(detail.traceEpochSec == state.traceEpochSec)
        #expect(detail.eatenKcal == state.eatenKcal)
        #expect(detail.burnedKcal == state.burnedKcal)
        #expect(state.traceEpochSec.last == now)
        #expect(state.burnedKcal.compactMap { $0 }.last == burn)
        #expect(window.estimatedGap.last == true)
        let steps = state.eatenKcal.indices.filter { $0 > 0 && state.eatenKcal[$0] != state.eatenKcal[$0 - 1] }
        #expect(steps.map { state.traceEpochSec[$0] } == [start + 15_000, start + 32_400, start + 44_400])
        #expect(steps.compactMap { state.eatenKcal[$0] } == [380, 1_000, 1_170])
        let index = try #require(weekly.days.firstIndex(of: day))
        #expect(weekly.kcal[index] == 1_170)
        #expect(weekly.burnKcal.compactMap { $0?.rounded() } == [1_665, 1_693, 1_383, 979])
        #expect(weekly.targetsKcal.allSatisfy { $0 == nil })
        #expect(weekly.burnKcal[index] == burn)
        #expect(weekly.openDayISO == day)
        #expect(weekly.cutoffSec == now)
        let paired = FoodWeekComparison(intake: weekly.kcal, burn: weekly.burnKcal)
        #expect(paired.count == 1)
        #expect(paired.burn == burn)
        #expect(paired.net == net)
    }

    @Test func exactCutoffAndMealUseTheirOwnRateIntervals() throws {
        let start: Int64 = 1_797_883_200
        let cutoff = start + 61_200
        let meal = GooseFoodEntry(id: "first", loggedAtEpochSec: start + 15_000, name: "Breakfast",
                                  kcal: 380, proteinG: 14, carbsG: 58, fatG: 10)
        var snapshot = try FoodDaySnapshot.build(FoodDayInputs(dayIso: "2026-12-22", dayStartEpochSec: start,
                                                               entries: [meal], restingKcalPerDay: 1_382.75))
        let closed = foodDayProjection(from: snapshot, nowEpochSec: start + 86_400,
                                       dayISO: "2026-12-22", zoneID: "Australia/Perth")
        #expect(closed.goalKcal == nil)
        #expect(closed.burnedThroughNowKcal != nil)
        let eval = snapshot.evaluateIntraday(nowEpochSec: cutoff)
        let burn = try #require(eval.burnedThroughNowKcal)
        #expect(abs(burn - 979.448) < 0.001)
        #expect(eval.traceEpochSec.last == cutoff)
        #expect(eval.burnedKcal.compactMap { $0 }.last == burn)
        // A ramp makes proportional scaling of the day's final burn at breakfast observably wrong.
        snapshot.burnKcalPerHour = Float32Samples([0, 120, 240] as [Double])
        snapshot.intakeKcalPerHour = Float32Samples([0, 0, 0] as [Double])
        let ramp = snapshot.evaluateIntraday(nowEpochSec: cutoff)
        let breakfast = try #require(ramp.traceEpochSec.firstIndex(of: meal.loggedAtEpochSec))
        let burnedAtMeal = try #require(ramp.burnedKcal[breakfast])
        let hours = 15_000.0 / 3_600
        #expect(abs(burnedAtMeal - 5 * hours * hours) < 0.0001)
        #expect(ramp.burnedThroughNowKcal == 1_445)
    }

    @Test func energyLinkFollowsTheHighlightInOneLoadedWeek() {
        let days = (16...22).map { "2026-12-\($0)" }
        let week = FoodWeekProjection(
            generation: 1, sourceRevision: 2, dayISO: days[6], zoneID: "Australia/Perth",
            source: "rolling", missingReasons: [], days: days,
            kcal: [nil, 1_500, nil, nil, nil, nil, 1_000], measuredDays: 2, meanKcal: 1_250,
            burnKcal: [nil, 1_600, nil, 0, nil, 1_425.75, 800],
            targetsKcal: Array(repeating: nil, count: 7), complete: Array(repeating: false, count: 7)
        )
        let initial = presentFoodWeek(week)
        #expect(initial.energyLinkValue == "800 kcal est. burned")
        let highlighted = presentFoodWeek(week, highlightedDay: days[5])
        #expect(highlighted.energyLinkValue == "1,426 kcal est. burned")
        #expect(FoodWeekComparison(intake: highlighted.kcal, burn: highlighted.burnKcal).burn == 1_200)
        #expect(presentFoodWeek(week, highlightedDay: days[4]).energyLinkValue == "Open")
        #expect(presentFoodWeek(week, highlightedDay: days[3]).energyLinkValue == "0 kcal est. burned")
        #expect(presentFoodWeek(week, highlightedDay: "2026-12-15").energyLinkValue == "Open")
    }

    @Test func barsAndEndpointsShareTicksAndCompareOnlyMatchingDates() {
        let pair = FoodWeekComparison(intake: [nil, 1_170, nil, 0, 400], burn: [1_820, 979, 1_560, 300, nil])
        #expect(pair.count == 2)
        #expect(pair.intake == 585)
        #expect(pair.burn == 639.5)
        #expect(pair.net == -54.5)
        let missing = FoodWeekComparison(intake: [nil, 100], burn: [1_900, nil])
        #expect(missing.count == 0)
        #expect(missing.intake == nil)
        #expect(missing.burn == nil)
        #expect(missing.net == nil)
        let scale = FoodKcalScale(peak: 1_170)
        #expect(scale.ticks == [1_200, 600])
        for height: CGFloat in [138, 172, 226] {
            #expect(scale.y(1_170, in: height) < scale.y(979, in: height))
            #expect(abs(scale.y(1_170, in: height) - height * 0.22) < 0.001)
            #expect(abs(scale.height(979, in: height) + scale.y(979, in: height) - height) < 0.001)
            #expect(scale.height(0, in: height) == 0)
        }
    }
}
