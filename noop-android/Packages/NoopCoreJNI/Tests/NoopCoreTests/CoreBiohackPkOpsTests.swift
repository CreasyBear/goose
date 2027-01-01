import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// The `biohack.*` operations PK parity spec §2 adds for the answers Android still computes in Kotlin. Each is called
/// through `CoreBiohack.run` with a JSON argument string, and its wire keys are read back by name, so a misspelt key
/// fails here rather than becoming a silent zero on an Android screen.
final class CoreBiohackPkOpsTests: XCTestCase {
    // Fixture `05_late_night_0215_log`: Perth (UTC+8), one 100 mg oral coffee at 04:05 local on 2026-03-07.
    private let perth: [String: Any] = ["offsetSec": 28_800]
    private let doseAt: Int64 = 1_772_827_500
    private let fixtureNow: Int64 = 1_772_911_800
    private let fixtureBedtime: Int64 = 1_772_895_600
    private let fixtureMeal: Int64 = 1_772_907_300

    private func jsonDict(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    private func run(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
        let json = String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        let raw = await CoreBiohack.run(op, json)
        return try jsonDict(try XCTUnwrap(raw, "\(op) is not routed"))
    }

    private func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
        let answer = try await run(op, args)
        XCTAssertNil(answer["error"], "\(op) failed: \(answer)")
        return answer
    }

    private func double(_ dict: [String: Any], _ key: String) throws -> Double {
        try XCTUnwrap((dict[key] as? NSNumber)?.doubleValue, "missing \(key)")
    }

    private func int64(_ dict: [String: Any], _ key: String) throws -> Int64 {
        try XCTUnwrap((dict[key] as? NSNumber)?.int64Value, "missing \(key)")
    }

    private func freshStore(_ seed: (SqliteBiohackStore) async throws -> Void = { _ in }) async throws
        -> (dbPath: String, cleanup: () -> Void) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-pk-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let clockNow = fixtureNow
        let store = try SqliteBiohackStore(path: dbPath, zone: .fixed(offsetSec: 28_800), clock: { clockNow },
                                           observesSuspensionNotifications: false)
        try await seed(store)
        return (dbPath, { try? FileManager.default.removeItem(at: dir) })
    }

    private func fixtureCoffee(_ store: SqliteBiohackStore) async throws {
        try await store.logDose(try DoseEvent("caf-05", "caffeine", "Caffeine", 100, doseAt,
                                              Pharmacokinetics.caffeineHalfLifeHours, doseAmount: 100, doseUnit: .mg))
    }

    // MARK: biohack.caffeineAtBedtime

    func testCaffeineAtBedtimeReturnsTheFullAssessmentWithTheFixtureResidual() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
            "mealEpochsSec": [fixtureMeal],
        ])
        // The golden fixture pins `today.caffeine.atBedtimeMg` 9.359646560694186 for the same dose and bedtime: the
        // Bateman assessment and `caffeineMg` solve the same superposition.
        XCTAssertEqual(try double(out, "residualMgAtBedtime"), 9.359646560694186, accuracy: 1e-6)
        XCTAssertEqual(try double(out, "totalDailyMg"), 100.0, accuracy: 1e-12)
        XCTAssertEqual(out["riskTier"] as? String, "LOW")
        XCTAssertEqual(try double(out, "hoursSinceLastDose"), Double(fixtureBedtime - doseAt) / 3_600.0, accuracy: 1e-9)
        XCTAssertEqual(out["summary"] as? String, "9 mg residual at bedtime · below sleep-architecture threshold")
        XCTAssertGreaterThanOrEqual(try double(out, "depotMgAtBedtime"), 0.0)
        XCTAssertEqual(try double(out, "totalBodyMgAtBedtime"),
                       try double(out, "residualMgAtBedtime") + double(out, "depotMgAtBedtime"), accuracy: 1e-9)
        // Bateman (ke = ln2 / 5.5, ka = 5.045777 from tmax 0.75 h, F 0.99) falls below the 50 mg caution at 5.621 h.
        XCTAssertEqual(Double(try int64(out, "clearBelowCautionEpochSec") - doseAt), 20_235, accuracy: 120)
        XCTAssertEqual(out["hasUnknownDose"] as? Bool, false)
        XCTAssertEqual(out["provenanceTier"] as? String, PkCompoundCatalog.caffeine.provenance.sourceTier.rawValue)
        XCTAssertEqual(out["todayDoseCount"] as? Int, 1)
    }

    func testCaffeineAtBedtimeCarriesYesterdaysCoffeeWithNoDoseToday() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        // `fixtureBedtime` is 23:00 Perth on 2026-03-07, so 22:00 on the next biological day is `+ 86_400 - 3_600`
        // (1772978400): 41.917 h after the dose, where the Bateman model gives 0.5157 mg (spec §1.3: 0.52 mg).
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow + 86_400,
            "bedtimeEpochSec": fixtureBedtime + 86_400 - 3_600,
        ])
        XCTAssertEqual(out["todayDoseCount"] as? Int, 0)
        XCTAssertEqual(try double(out, "totalDailyMg"), 0.0)
        let residual = try double(out, "residualMgAtBedtime")
        XCTAssertEqual(residual, 0.5157, accuracy: 1e-3)
        XCTAssertEqual(out["summary"] as? String, "1 mg residual at bedtime · below sleep-architecture threshold")
    }

    func testCaffeineAtBedtimeReadsTheDayOfTheBedtimeNotTheDayOfNow() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        // Paged back two days: `now` is in 2026-03-09's biological day, the bedtime closes 2026-03-07. The carry-over
        // window hangs off the bedtime, so the 04:05 dose is in it either way; what the day of `now` would break is
        // the day's total and count, which are the doses of `[window.start, bedtime]` — and 2026-03-09's 04:00 is
        // after this dose, so both would read zero.
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow + 2 * 86_400, "bedtimeEpochSec": fixtureBedtime,
            "mealEpochsSec": [fixtureMeal],
        ])
        XCTAssertEqual(try double(out, "residualMgAtBedtime"), 9.359646560694186, accuracy: 1e-6)
        XCTAssertEqual(try double(out, "totalDailyMg"), 100.0, accuracy: 1e-12)
        XCTAssertEqual(out["todayDoseCount"] as? Int, 1)
    }

    /// The carry-over window is the 72 h before bedtime, the window the printed mg at bed is read over
    /// (`GoosePkSampling.caffeineMg`), so the sentence and the number are computed over one dose set. It used to start
    /// `6 × t½` before the biological day opened — 33 h before 2026-03-07 04:00 Perth, 51.98 h before this bedtime —
    /// so a dose 52 to 72 h back was in the number and out of the assessment, which read a flat zero.
    ///
    /// Hand arithmetic, Bateman with `ke = ln2/5.5 = 0.126026760/h`, `ka = 5.045777/h` (`tmax` 0.75 h, fasted) and
    /// `F = 0.99`: `400 × 0.99 × ka/(ka − ke) × (e^(−ke·60) − e^(−ka·60))` = **0.2112110 mg**. The same expression
    /// gives 9.3596465 mg for the fixture's 100 mg at 18.9167 h, which is the 9.359646560694186 pinned above.
    func testCaffeineAtBedtimeCountsTheDosesOfTheSeventyTwoHoursBeforeBed() async throws {
        let sixtyHoursBack = fixtureBedtime - 60 * 3_600
        let (dbPath, cleanup) = try await freshStore { store in
            try await store.logDose(try DoseEvent("caf-60h", "caffeine", "Caffeine", 400, sixtyHoursBack,
                                                  Pharmacokinetics.caffeineHalfLifeHours, doseAmount: 400, doseUnit: .mg))
        }
        defer { cleanup() }
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
        ])
        XCTAssertEqual(try double(out, "residualMgAtBedtime"), 0.2112110, accuracy: 1e-5)
        XCTAssertEqual(try double(out, "hoursSinceLastDose"), 60.0, accuracy: 1e-9)
        // Carry-over, not today's: the biological day this bedtime closes opened 19 h before it.
        XCTAssertEqual(out["todayDoseCount"] as? Int, 0)
        XCTAssertEqual(try double(out, "totalDailyMg"), 0.0)
    }

    func testCaffeineAtBedtimeWithNoCaffeineIsAZeroAssessment() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
        ])
        XCTAssertEqual(try double(out, "residualMgAtBedtime"), 0.0)
        XCTAssertEqual(try double(out, "totalDailyMg"), 0.0)
        XCTAssertEqual(out["riskTier"] as? String, "LOW")
        XCTAssertNil(out["hoursSinceLastDose"])
        XCTAssertEqual(out["todayDoseCount"] as? Int, 0)
        XCTAssertEqual(out["hasUnknownDose"] as? Bool, false)
    }

    func testCaffeineAtBedtimeRunsAnUnsavedDraftThroughTheSameModel() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let out = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
            "mealEpochsSec": [fixtureMeal],
            "extraDoses": [["id": "draft", "compoundId": "caffeine", "amount": 100, "unit": "MG", "takenAtEpochSec": doseAt]],
        ])
        XCTAssertEqual(try double(out, "residualMgAtBedtime"), 9.359646560694186, accuracy: 1e-6)
        XCTAssertEqual(out["todayDoseCount"] as? Int, 1)
    }

    func testCaffeineAtBedtimeRefusesAMissingBedtime() async throws {
        let out = try await run("biohack.caffeineAtBedtime", ["nowEpochSec": fixtureNow])
        XCTAssertNotNil(out["error"])
    }

    // MARK: biohack.caffeineOnBoard

    func testCaffeineOnBoardMatchesTheFixtureHeadline() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        let out = try await call("biohack.caffeineOnBoard", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "atEpochSec": fixtureNow,
            "mealEpochsSec": [fixtureMeal],
        ])
        // Fixture 05 pins `today.caffeine.activeNowMg` 5.308382148559553.
        XCTAssertEqual(try double(out, "activeMg"), 5.308382148559553, accuracy: 1e-9)
        XCTAssertEqual(out["specId"] as? String, "caffeine")
        XCTAssertEqual(try double(out, "halfLifeHours"), 5.5, accuracy: 1e-12)

        // `atEpochSec` absent reads `nowEpochSec`.
        let defaulted = try await call("biohack.caffeineOnBoard", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "mealEpochsSec": [fixtureMeal],
        ])
        XCTAssertEqual(try double(defaulted, "activeMg"), try double(out, "activeMg"))
    }

    func testCaffeineOnBoardIsZeroBeforeTheDoseAndAfterTheLookback() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        for at in [doseAt - 60, doseAt + GoosePkSampling.caffeineLookbackSec + 60] {
            let out = try await call("biohack.caffeineOnBoard", ["dbPath": dbPath, "zone": perth, "nowEpochSec": at, "atEpochSec": at])
            XCTAssertEqual(try double(out, "activeMg"), 0.0)
        }
    }

    func testCaffeineOnBoardUsesTheWearersHalfLifeOverride() async throws {
        let (dbPath, cleanup) = try await freshStore { store in
            try await self.fixtureCoffee(store)
            try await store.upsertCompoundOverride(try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 8.0))
        }
        defer { cleanup() }
        let out = try await call("biohack.caffeineOnBoard", ["dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow])
        XCTAssertEqual(try double(out, "halfLifeHours"), 8.0, accuracy: 1e-12)
        // The same dose with t½ 8 h (ka re-solved for tmax 0.75 h) leaves 13.219 mg at 23.417 h.
        XCTAssertEqual(try double(out, "activeMg"), 13.2189, accuracy: 1e-3)
    }

    // MARK: biohack.mealTiming

    func testMealTimingReadsTheManualMealAndNadirFromTheMetabolicLog() async throws {
        let bedtime: Int64 = 1_772_895_600
        let (dbPath, cleanup) = try await freshStore { store in
            try await store.saveMetabolicLog(MetabolicDayLog(date: "2026-03-07", lastMealEpochSec: bedtime - 9_000,
                                                             rhrNadirOffsetHours: 5.0))
        }
        defer { cleanup() }
        let out = try await call("biohack.mealTiming", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "2026-03-07",
            "bedtimeEpochSec": bedtime, "foodLogLastMealEpochSec": bedtime - 4 * 3_600,
        ])
        XCTAssertEqual(try int64(out, "lastMealEpochSec"), bedtime - 9_000)
        XCTAssertEqual(out["source"] as? String, "MANUAL_OVERRIDE")
        let a = try XCTUnwrap(out["assessment"] as? [String: Any])
        XCTAssertEqual(try double(a, "lastMealToBedtimeHours"), 2.5, accuracy: 1e-12)
        XCTAssertEqual(a["classification"] as? String, "BORDERLINE")
        XCTAssertEqual(a["countsAsConfounder"] as? Bool, false)
        XCTAssertEqual(try double(a, "rhrNadirOffsetHours"), 5.0, accuracy: 1e-12)
        XCTAssertEqual(a["nadirDelayed"] as? Bool, true)
        XCTAssertEqual(a["summary"] as? String, "2.5h pre-bed (2–3h) · moderate digestion buffer before sleep onset.")
    }

    func testMealTimingUsesTheFoodLogAndTheCallersNadirWhenNothingIsLogged() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let bedtime: Int64 = 1_772_895_600
        let out = try await call("biohack.mealTiming", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "2026-03-07",
            "bedtimeEpochSec": bedtime, "foodLogLastMealEpochSec": bedtime - 3_600, "rhrNadirOffsetHours": 2.0,
        ])
        XCTAssertEqual(out["source"] as? String, "FOOD_LOG")
        let a = try XCTUnwrap(out["assessment"] as? [String: Any])
        XCTAssertEqual(a["classification"] as? String, "LATE_MEAL")
        XCTAssertEqual(a["countsAsConfounder"] as? Bool, true)
        XCTAssertEqual(a["nadirDelayed"] as? Bool, false)
        XCTAssertEqual(a["summary"] as? String, "1.0h pre-bed (<2h) · digestive load elevates early-night RHR (confounder flagged).")
    }

    func testMealTimingWithNoMealIsAllNull() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let out = try await call("biohack.mealTiming", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "2026-03-07",
        ])
        XCTAssertNil(out["lastMealEpochSec"])
        XCTAssertNil(out["source"])
        XCTAssertNil(out["assessment"])
        let bad = try await run("biohack.mealTiming", ["dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "not-a-day"])
        XCTAssertNotNil(bad["error"])
    }

    func testMealTimingFallsBackToTheLoggedBedtimeThenLocalElevenPm() async throws {
        let loggedBedtime: Int64 = 1_772_895_600 + 1_800
        let (dbPath, cleanup) = try await freshStore { store in
            try await store.saveMetabolicLog(MetabolicDayLog(date: "2026-03-07", bedtimeEpochSec: loggedBedtime))
        }
        defer { cleanup() }
        let meal = loggedBedtime - 4 * 3_600
        let logged = try await call("biohack.mealTiming", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "2026-03-07",
            "foodLogLastMealEpochSec": meal,
        ])
        let a = try XCTUnwrap(logged["assessment"] as? [String: Any])
        XCTAssertEqual(try double(a, "lastMealToBedtimeHours"), 4.0, accuracy: 1e-12)
        XCTAssertNil(logged["bedtimeAssumed"])

        // No log for 2026-03-08: local 23:00 that day (Perth) is 1772982000.
        let planned = try await call("biohack.mealTiming", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "dayIso": "2026-03-08",
            "foodLogLastMealEpochSec": 1_772_982_000 - 3 * 3_600,
        ])
        let p = try XCTUnwrap(planned["assessment"] as? [String: Any])
        XCTAssertEqual(try double(p, "lastMealToBedtimeHours"), 3.0, accuracy: 1e-12)
        XCTAssertEqual(p["classification"] as? String, "OPTIMAL_FASTED")
        XCTAssertEqual(planned["bedtimeAssumed"] as? String, "23:00 assumed")
    }

    // MARK: biohack.dosePreview

    /// Nobody gave a bedtime or a weight: the answer says what it took for them. With both given it says nothing.
    func testDosePreviewSaysWhatItAssumed() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        func preview(_ compound: String, _ given: [String: Any] = [:]) async throws -> [String: Any] {
            try await call("biohack.dosePreview", [
                "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow,
                "draft": ["id": "draft", "compoundId": compound, "amount": 14, "unit": "G", "takenAtEpochSec": fixtureNow],
            ].merging(given) { $1 })
        }
        let bare = try await preview("ethanol"), coffee = try await preview("caffeine")
        let given = try await preview("ethanol", ["bedtimeEpochSec": fixtureNow + 8 * 3_600, "bodyWeightKg": 75])
        XCTAssertEqual(bare["bedtimeAssumed"] as? String, "23:00 assumed")
        XCTAssertEqual(bare["weightAssumed"] as? String, "Assumes 75 kg")
        XCTAssertNil(coffee["weightAssumed"], "caffeine is not worked out by weight")
        XCTAssertNil(given["bedtimeAssumed"])
        XCTAssertNil(given["weightAssumed"], "75 kg that the user entered is not assumed")
    }

    func testDosePreviewDrawsTheDraftOverAnEmptyBaseline() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let takenAt = fixtureNow
        let bedtime = takenAt + 8 * 3_600
        let out = try await call("biohack.dosePreview", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": bedtime,
            "draft": ["id": "draft", "compoundId": "caffeine", "amount": 100, "unit": "MG", "takenAtEpochSec": takenAt],
        ])
        XCTAssertEqual(out["compoundId"] as? String, "caffeine")
        XCTAssertEqual(try int64(out, "startEpochSec"), takenAt)
        XCTAssertEqual(try int64(out, "bedtimeEpochSec"), bedtime)
        XCTAssertEqual(try int64(out, "horizonSec"), 12 * 3_600) // bedtime + 4 h, clamped to at least 12 h
        XCTAssertEqual(out["displayUnit"] as? String, "MG")
        XCTAssertEqual(out["isKinetic"] as? Bool, true)
        let baseline = try XCTUnwrap(out["baseline"] as? [Double])
        let projected = try XCTUnwrap(out["projected"] as? [Double])
        XCTAssertEqual(baseline.count, 49)
        XCTAssertEqual(projected.count, 49)
        XCTAssertTrue(baseline.allSatisfy { $0 == 0 })
        XCTAssertEqual(try double(out, "bedtimeFraction"), 8.0 / 12.0, accuracy: 1e-12)
        XCTAssertEqual(try double(out, "bedtimeBaselineDisplay"), 0.0)
        let bedTotal = try double(out, "bedtimeTotalDisplay")
        // Bateman 100 mg at 8 h: 37.047 mg.
        XCTAssertEqual(bedTotal, 37.0475, accuracy: 1e-3)
        XCTAssertEqual(try double(out, "bedtimeDeltaDisplay"), bedTotal, accuracy: 1e-12)
        XCTAssertEqual(try double(out, "bedtimeTotalCanonicalMg"), bedTotal, accuracy: 1e-12)
        let peak = try double(out, "peakCanonical")
        // The 900 s grid lands on tmax (0.75 h = 2_700 s): 90.071 mg. The two series come through different solver entry
        // points, so they are compared to within rounding, not bit for bit.
        XCTAssertEqual(peak, 90.0711, accuracy: 1e-3)
        XCTAssertEqual(peak, projected.max() ?? 0, accuracy: 1e-9)
        XCTAssertEqual(out["displayUnitLabel"] as? String, "mg")
        // Caffeine's clearance threshold is 50 mg (`Tools/compounds.json`): crossed 5.621 h after the dose.
        XCTAssertEqual(Double(try int64(out, "clearBelowEpochSec") - takenAt), 20_235, accuracy: 120)
    }

    func testDosePreviewAddsTheDraftToTheStoredDosesOfTheSameCompound() async throws {
        let (dbPath, cleanup) = try await freshStore(fixtureCoffee)
        defer { cleanup() }
        let takenAt = doseAt + 2 * 3_600
        let out = try await call("biohack.dosePreview", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": takenAt, "bedtimeEpochSec": fixtureBedtime,
            "draft": ["id": "draft", "compoundId": "caffeine", "amount": 100, "unit": "MG", "takenAtEpochSec": takenAt],
        ])
        let baseline = try XCTUnwrap(out["baseline"] as? [Double])
        let projected = try XCTUnwrap(out["projected"] as? [Double])
        // The stored 100 mg dose, 2 h before the draft: 78.910 mg.
        XCTAssertEqual(baseline.first ?? 0, 78.9099, accuracy: 1e-3)
        XCTAssertTrue(zip(projected, baseline).allSatisfy { $0 >= $1 })
        XCTAssertGreaterThan(try double(out, "bedtimeBaselineDisplay"), 0)
    }

    func testDosePreviewForEthanolUsesTheBodyAndHasNoBatemanCurve() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let draft: [String: Any] = ["id": "draft", "compoundId": "ethanol", "amount": 14, "unit": "G",
                                    "takenAtEpochSec": fixtureNow]
        let standard = try await call("biohack.dosePreview", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "draft": draft,
        ])
        let heavy = try await call("biohack.dosePreview", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "draft": draft,
            "bodyWeightKg": 92.0, "bodySex": "male",
        ])
        for out in [standard, heavy] {
            XCTAssertEqual(out["isKinetic"] as? Bool, false)
            XCTAssertEqual((out["projected"] as? [Double])?.isEmpty, true)
            XCTAssertNil(out["bedtimeTotalDisplay"])
            XCTAssertEqual(out["displayUnitLabel"] as? String, "g/dL")
        }
        // One 14 g drink: delta C0 = 14 / (10 * W * r). 75 kg unspecified: 0.030352; 92 kg male: 0.022379 g/dL.
        XCTAssertEqual(try double(standard, "peakCanonical"), 14.0 / (10.0 * 75.0 * 0.615), accuracy: 1e-9)
        XCTAssertEqual(try double(heavy, "peakCanonical"), 14.0 / (10.0 * 92.0 * 0.68), accuracy: 1e-9)
        XCTAssertLessThan(try int64(heavy, "clearBelowEpochSec"), try int64(standard, "clearBelowEpochSec"))
    }

    func testDosePreviewRefusesAnUnknownCompound() async throws {
        let (dbPath, cleanup) = try await freshStore()
        defer { cleanup() }
        let out = try await run("biohack.dosePreview", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow,
            "draft": ["id": "d", "compoundId": "no_such_compound", "amount": 1, "unit": "MG", "takenAtEpochSec": fixtureNow],
        ])
        XCTAssertNotNil(out["error"])
    }

    // MARK: biohack.steadyState

    func testSteadyStateReturnsTheSummaryFieldForField() async throws {
        // Kotlin `PkReferenceVectorsTest` v03 (weekly semaglutide 0.5 mg, `PkReferenceVectorsTest.kt:130-148`).
        let out = try await call("biohack.steadyState", [
            "compoundId": "semaglutide_sc", "doseCanonical": 0.5, "bioavailability": 0.89, "halfLifeHours": 168.0,
            "timeToPeakHours": 48.0, "intervalHours": 168.0,
        ])
        XCTAssertEqual(out["compoundId"] as? String, "semaglutide_sc")
        XCTAssertEqual(try double(out, "intervalHours"), 168.0)
        XCTAssertEqual(try double(out, "accumulationRatio"), 2.0, accuracy: 1e-5)
        XCTAssertEqual(try double(out, "steadyStateTmaxHours"), 35.5605, accuracy: 1e-4)
        XCTAssertEqual(try double(out, "steadyStateTroughCanonical"), 0.477931, accuracy: 1e-4)
        XCTAssertEqual(try double(out, "steadyStatePeakCanonical"), 0.768548, accuracy: 1e-4)
        XCTAssertEqual(try double(out, "hoursTo90Pct") / 24.0, 23.3, accuracy: 0.1)
        XCTAssertEqual(try double(out, "hoursTo95Pct") / 24.0, 30.3, accuracy: 0.1)
        XCTAssertEqual(try double(out, "hoursTo97Pct") / 24.0, 35.4, accuracy: 0.1)
        XCTAssertGreaterThan(try double(out, "exactWashoutHoursTo3Pct"), 0)
        XCTAssertNil(out["currentFractionOfSteadyStatePeak"])

        let withCurrent = try await call("biohack.steadyState", [
            "doseCanonical": 0.5, "bioavailability": 0.89, "halfLifeHours": 168.0, "timeToPeakHours": 48.0,
            "intervalHours": 168.0, "currentCentralCanonical": 0.384274,
        ])
        XCTAssertNil(withCurrent["compoundId"])
        XCTAssertEqual(try double(withCurrent, "currentFractionOfSteadyStatePeak"), 0.5, accuracy: 1e-4)
    }

    func testSteadyStateRefusesAnInvalidDose() async throws {
        let out = try await run("biohack.steadyState", [
            "doseCanonical": 0.0, "bioavailability": 0.89, "halfLifeHours": 168.0, "timeToPeakHours": 48.0,
            "intervalHours": 168.0,
        ])
        XCTAssertNotNil(out["error"])
    }

    // MARK: biohack.trialProtocolAdvice

    func testTrialProtocolAdviceMatchesTheKotlinWashouts() async throws {
        for (id, days) in [("caffeine", 2), ("liraglutide_sc", 4), ("tirzepatide_sc", 26), ("semaglutide_sc", 37)] {
            let out = try await call("biohack.trialProtocolAdvice", ["compoundId": id, "defaultWashoutDays": 7])
            XCTAssertEqual(out["recommendedWashoutDays"] as? Int, days, id)
            XCTAssertEqual(out["isNonKinetic"] as? Bool, false, id)
            XCTAssertNotNil(out["exactWashoutHours"], id)
            XCTAssertFalse((out["rationale"] as? String ?? "").isEmpty, id)
        }
        let creatine = try await call("biohack.trialProtocolAdvice", ["compoundId": "creatine"])
        XCTAssertEqual(creatine["recommendedWashoutDays"] as? Int, 30)
        XCTAssertEqual(creatine["steadyStateRampDays"] as? Int, 28)
        XCTAssertEqual(creatine["isTissueStored"] as? Bool, true)
    }

    func testTrialProtocolAdviceFallsBackForAnUnmappedCompound() async throws {
        let out = try await call("biohack.trialProtocolAdvice", ["compoundId": "no_such_compound", "defaultWashoutDays": 10])
        XCTAssertEqual(out["compoundId"] as? String, "no_such_compound")
        XCTAssertEqual(out["recommendedWashoutDays"] as? Int, 10)
        XCTAssertEqual(out["isNonKinetic"] as? Bool, true)
        XCTAssertEqual(out["isTissueStored"] as? Bool, false)
        XCTAssertNil(out["exactWashoutHours"])
        XCTAssertNil(out["steadyStateRampDays"])
        XCTAssertEqual(out["rationale"] as? String, "Unmapped compound; using default 10-day washout floor.")

        // `defaultWashoutDays` absent is the engine's 7.
        let defaulted = try await call("biohack.trialProtocolAdvice", ["compoundId": "no_such_compound"])
        XCTAssertEqual(defaulted["recommendedWashoutDays"] as? Int, 7)
    }

    // MARK: biohack.regimeShifts

    func testRegimeShiftsFindsTheStepAndKeepsTheDayPositionsOfMissingDays() async throws {
        // 14 days near 50, then 14 near 60, alternating +/-0.5; day 3 is missing.
        var values: [Any] = []
        var k = 0
        for day in 0..<29 {
            if day == 3 { values.append(NSNull()); continue }
            let level = day < 15 ? 50.0 : 60.0
            values.append(level + (k % 2 == 0 ? 0.5 : -0.5))
            k += 1
        }
        let out = try await call("biohack.regimeShifts", ["values": values])
        let segments = try XCTUnwrap(out["segments"] as? [[String: Any]])
        XCTAssertEqual(segments.count, 2)
        XCTAssertEqual(segments.first?["start"] as? Int, 0)
        XCTAssertEqual(segments.first?["end"] as? Int, 14)
        XCTAssertEqual(segments.first?["firstDayIndex"] as? Int, 0)
        XCTAssertEqual(segments.first?["lastDayIndex"] as? Int, 14)
        XCTAssertEqual(segments.last?["firstDayIndex"] as? Int, 15)
        XCTAssertEqual(segments.last?["lastDayIndex"] as? Int, 28)
        let shifts = try XCTUnwrap(out["shifts"] as? [[String: Any]])
        XCTAssertEqual(shifts.count, 1) // 29 values: at most one shift
        let shift = try XCTUnwrap(shifts.first)
        XCTAssertEqual(shift["dayIndex"] as? Int, 15)
        XCTAssertEqual(try double(shift, "preMean"), 50.0, accuracy: 1e-9)
        XCTAssertEqual(try double(shift, "postMean"), 60.0, accuracy: 1e-9)
        XCTAssertEqual(try double(shift, "delta"), 10.0, accuracy: 1e-9)
        XCTAssertEqual(try double(shift, "pooledSd"), 0.5, accuracy: 1e-9)
        XCTAssertEqual(try double(shift, "snr"), 20.0, accuracy: 1e-9)
    }

    func testRegimeShiftsIsEmptyForAShortOrEmptySeries() async throws {
        for values in [[Double](), [50.0, 51.0, 50.0, 60.0, 61.0, 60.0]] {
            let out = try await call("biohack.regimeShifts", ["values": values])
            XCTAssertEqual((out["segments"] as? [Any])?.count, 0)
            XCTAssertEqual((out["shifts"] as? [Any])?.count, 0)
        }
        let none = try await call("biohack.regimeShifts", ["values": [50.0, 60.0], "maxShifts": 0])
        XCTAssertEqual((none["shifts"] as? [Any])?.count, 0)
    }

    // MARK: biohack.spo2Deviation

    func testSpo2DeviationUsesThePersonalMedianFromFiveNights() async throws {
        let out = try await call("biohack.spo2Deviation", ["recentPct": [96.0, 97.0, 95.0, 98.0, 96.0], "valuePct": 94.0])
        XCTAssertEqual(try double(out, "personalMedian"), 96.0)
        XCTAssertEqual(try double(out, "zScore"), 2.0 / 0.75, accuracy: 1e-12)
    }

    func testSpo2DeviationFallsBackToThePopulationBelowFiveNights() async throws {
        let out = try await call("biohack.spo2Deviation", ["recentPct": [96.0, 97.0], "valuePct": 94.0])
        XCTAssertNil(out["personalMedian"])
        XCTAssertEqual(try double(out, "zScore"), 2.0, accuracy: 1e-12)
        let noHistory = try await call("biohack.spo2Deviation", ["valuePct": 96.5])
        XCTAssertNil(noHistory["personalMedian"])
        XCTAssertEqual(try double(noHistory, "zScore"), 0.0, accuracy: 1e-12)
    }
}
