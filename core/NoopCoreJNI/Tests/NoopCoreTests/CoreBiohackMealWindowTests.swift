import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// Which meals the fed state sees (PK parity spec §1.2). A `biohack.*` op no longer hands the engine every
/// `lastMealEpochSec` in the store: it hands it the caller's meals plus the logged meals inside the window the op reads
/// its doses from, widened by the fed reach (2 h before a dose, 30 min after it). The dose used throughout is golden
/// fixture `05_late_night_0215_log`'s single 100 mg oral coffee at 04:05 Perth on 2026-03-07, whose pinned levels are
/// 5.308382148559553 mg at 23.42 h (`today.caffeine.activeNowMg`) and 9.359646560694186 mg at the 23:00 bedtime.
final class CoreBiohackMealWindowTests: XCTestCase {
    private let perth: [String: Any] = ["offsetSec": 28_800]
    private let doseAt: Int64 = 1_772_827_500
    private let fixtureNow: Int64 = 1_772_911_800
    private let fixtureBedtime: Int64 = 1_772_895_600
    /// `fixtureBedtime` less `GoosePkSampling.caffeineLookbackSec` (72 h): where `biohack.caffeineAtBedtime` starts
    /// reading carry-over doses, and so where its meal window starts.
    private let carryoverStart: Int64 = 1_772_636_400

    private func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
        let json = String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        let routed = await CoreBiohack.run(op, json)
        let raw = try XCTUnwrap(routed, "\(op) is not routed")
        let out = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
        XCTAssertNil(out["error"], "\(op) failed: \(out)")
        return out
    }

    private func double(_ dict: [String: Any], _ key: String) throws -> Double {
        try XCTUnwrap((dict[key] as? NSNumber)?.doubleValue, "missing \(key)")
    }

    private func store(_ seed: (SqliteBiohackStore) async throws -> Void) async throws
        -> (dbPath: String, cleanup: () -> Void) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-meals-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let clockNow = fixtureNow
        let store = try SqliteBiohackStore(path: dbPath, zone: .fixed(offsetSec: 28_800), clock: { clockNow },
                                           observesSuspensionNotifications: false)
        try await seed(store)
        try store.writer.close()
        return (dbPath, { try? FileManager.default.removeItem(at: dir) })
    }

    private func coffee(_ store: SqliteBiohackStore, mg: Double = 100, at: Int64? = nil, id: String = "caf-05") async throws {
        try await store.logDose(try DoseEvent(id, "caffeine", "Caffeine", mg, at ?? doseAt,
                                              Pharmacokinetics.caffeineHalfLifeHours, doseAmount: mg, doseUnit: .mg))
    }

    private func meal(_ store: SqliteBiohackStore, _ epochSec: Int64, day: String = "2026-03-05") async throws {
        try await store.saveMetabolicLog(MetabolicDayLog(date: day, lastMealEpochSec: epochSec))
    }

    /// A logged meal from another day that sits beside no dose of this op's window is not consulted any more, and the
    /// day's levels stay exactly where the golden fixture pins them. (Before the window it was handed to the engine;
    /// 40 days from the only dose it changed nothing, which is why this reads as a regression guard.)
    func testAStaleLoggedMealFarOutsideTheWindowLeavesTheFixtureLevelsAlone() async throws {
        let (dbPath, cleanup) = try await store { store in
            try await coffee(store)
            try await meal(store, doseAt - 40 * 86_400, day: "2026-01-26")
        }
        defer { cleanup() }

        let onBoard = try await call("biohack.caffeineOnBoard", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow,
        ])
        XCTAssertEqual(try double(onBoard, "activeMg"), 5.308382148559553, accuracy: 1e-9)

        let bedtime = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
        ])
        XCTAssertEqual(try double(bedtime, "residualMgAtBedtime"), 9.359646560694186, accuracy: 1e-6)
    }

    /// A logged meal inside the window and inside the dose's own fed reach still marks it fed: the fed state is not
    /// switched off, only bounded. Fed doubles caffeine's `tmax` and adds a 0.25 h lag, which conserves exposure and so
    /// *raises* the late level: spec §1.2 computes 5.710 mg and 10.068 mg for this very placement (a meal at 03:05, in
    /// the dose's `[02:05, 04:35]` window).
    func testALoggedMealInsideTheWindowStillMarksItsDoseFed() async throws {
        let (dbPath, cleanup) = try await store { store in
            try await coffee(store)
            try await meal(store, doseAt - 3_600, day: "2026-03-06")
        }
        defer { cleanup() }

        let onBoard = try await call("biohack.caffeineOnBoard", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow,
        ])
        let activeMg = try double(onBoard, "activeMg")
        XCTAssertGreaterThan(activeMg, 5.308382148559553)
        XCTAssertEqual(activeMg, 5.710, accuracy: 0.01)

        let bedtime = try await call("biohack.caffeineAtBedtime", [
            "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
        ])
        let residual = try double(bedtime, "residualMgAtBedtime")
        XCTAssertGreaterThan(residual, 9.359646560694186)
        XCTAssertEqual(residual, 10.068, accuracy: 0.01)
    }

    /// The one answer a dropped meal changes, and by how much. `doseDetail`'s daily-exposure summary runs over **every**
    /// stored dose of the compound (`pkAll` has no time floor) while the meal list is bounded, so a dose older than the
    /// window keeps its mass on the chart and loses the meal beside it. Here the two stores differ only in which side of
    /// the window's low edge their one logged meal falls on: an hour before the dose (outside, dropped, so the dose reads
    /// fasted) against fifteen minutes after it (inside, kept, so it reads fed) — both inside the dose's own
    /// `[-2 h, +30 min]` reach.
    ///
    /// Hand arithmetic, 100 mg of caffeine with the wearer's 240 h half-life override (which puts the op's lookback at
    /// `6 × 240 h` = 60 d, past `recommendedLookbackSec`'s 45-day floor, so the dose is outside the window with mass
    /// still on board). `ke = ln2/240 = 0.00288811/h`; `ka` solves `tmax = ln(ka/ke)/(ka-ke)` for `tmax` 0.75 h fasted
    /// (`ka` 10.995772) and 1.5 h fed (`ka` 4.969926, the catalog's `tmaxMultiplier` 2); fed also lags 0.25 h. The day's
    /// peak is the first grid point, 04:00 local on the exposure day, `t` = 1446.1667 h after the dose, where
    /// `e^(-ka·t)` is nil:
    ///   fasted `= 100 × 0.99 × ka/(ka-ke) × e^(-ke·t)` = **1.5199682 mg**
    ///   fed    `= 100 × 0.99 × ka/(ka-ke) × e^(-ke·(t-0.25))` = **1.5215508 mg**
    ///   ratio  `= [ka_fed/(ka_fed-ke)] / [ka_fasted/(ka_fasted-ke)] × e^(0.25·ke)` = **1.0010412**, +0.104%.
    /// The same ratio formula reproduces the fixture-05 fed/fasted pair (10.067579912413837 / 9.359646560694188 =
    /// 1.0756368) to fifteen digits, which is what pins the model this derivation uses. The ratio cancels the dose, the
    /// bioavailability and the sampling grid, so it is the assertion that matters; without the filter both stores read
    /// fed and the ratio is exactly 1.
    func testOnlyTheMealsInsideTheWindowReachTheDailyExposure() async throws {
        let exposureDay = "2026-03-07"
        let exposureStart: Int64 = 1_772_812_800          // local midnight, Perth
        let now: Int64 = 1_772_856_000                    // local noon, so the 24 h curve starts at local midnight too
        let lookbackSec: Int64 = 6 * 240 * 3_600          // `recommendedLookbackSec(240)` = 60 d
        let windowLow = exposureStart - lookbackSec - PkSolver.fedLookbackBeforeDoseSec
        let oldDose = windowLow - 600                     // ten minutes outside the window

        func seeded(mealAt mealEpochSec: Int64) async throws -> (dbPath: String, cleanup: () -> Void) {
            try await store { store in
                try await store.upsertCompoundOverride(
                    try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 240.0))
                try await coffee(store, mg: 100, at: oldDose, id: "caf-old")
                try await meal(store, mealEpochSec, day: "2026-01-06")
            }
        }
        let (droppedPath, droppedCleanup) = try await seeded(mealAt: oldDose - 3_600)
        defer { droppedCleanup() }
        let (keptPath, keptCleanup) = try await seeded(mealAt: oldDose + 900)
        defer { keptCleanup() }

        let fasted = try await exposurePeak(droppedPath, now: now, dayIso: exposureDay)
        let fed = try await exposurePeak(keptPath, now: now, dayIso: exposureDay)
        XCTAssertEqual(fasted, 1.5199682, accuracy: 0.016, "the 60-day-old dose must still reach the exposure")
        XCTAssertEqual(fed, 1.5215508, accuracy: 0.016)
        XCTAssertGreaterThan(fed, fasted, "the meal inside the window must still mark its dose fed")
        XCTAssertEqual(fed / fasted, 1.0010412, accuracy: 1e-5, "the dropped meal is worth 0.104% of the day's exposure")
    }

    /// The exposure chart of `biohack.doseDetail` for one day, which is the only place `dailyExposure` reaches the wire.
    private func exposurePeak(_ dbPath: String, now: Int64, dayIso: String) async throws -> Double {
        let out = try await call("biohack.doseDetail", [
            "dbPath": dbPath, "zone": perth, "compoundId": "caffeine", "nowEpochSec": now,
            "startDayIso": dayIso, "endDayIso": dayIso,
            // `analysis` (and with it `dailyExposure`) is built only when the caller asks for an outcome.
            "outcomes": [["key": "resting_hr", "polarity": "LOWER_IS_FAVORABLE",
                          "values": [52.0, 53.0, 52.5, 54.0, 53.5, 52.0, 51.5, 53.0, 54.5, 52.0, 53.0, 52.5]]],
        ])
        let analysis = try XCTUnwrap(out["analysis"] as? [String: Any], "the op built no analysis")
        let exposure = try XCTUnwrap(analysis["dailyExposure"] as? [[String: Any]], "the analysis carries no dailyExposure")
        XCTAssertEqual(exposure.count, 1)
        let day = try XCTUnwrap(exposure.first)
        XCTAssertEqual(day["dayIso"] as? String, dayIso)
        return try double(day, "peakCanonical")
    }

    /// The window carries the fed reach, so a meal eaten up to two hours *before* the first dose of the window is still
    /// consulted. The dose sits one minute inside `biohack.caffeineAtBedtime`'s carry-over start; the meal an hour
    /// before it, which is outside the dose window and inside the meal window. Against it: the same store with its meal
    /// an hour *after* the dose, inside the window but outside the dose's `[-2 h, +30 min]` reach, which leaves the dose
    /// fasted. A window that forgot the 2 h widening would read the same residual twice.
    ///
    /// The dose is 71.98 h old at bedtime, so 500 mg leaves 0.0583 mg of it: the two answers are compared as a ratio,
    /// which cancels the dose, the age and the sampling. Fed doubles caffeine's `tmax` (`ka` 5.045777 → 1.953170) and
    /// adds a 0.25 h lag, so once `e^(-ka·t)` is nil the ratio is
    /// `[ka_fed/(ka_fed - ke)] / [ka_fasted/(ka_fasted - ke)] × e^(0.25·ke)` = **1.0756368** — the same number as the
    /// fixture-05 fed/fasted pair (10.067579912413837 / 9.359646560694188), to fifteen digits. A dropped meal makes it
    /// exactly 1.
    func testAMealEatenJustBeforeTheWindowStartStillFeedsTheFirstCarryOverDose() async throws {
        let doseInWindow = carryoverStart + 60
        let (fedPath, fedCleanup) = try await store { store in
            try await coffee(store, mg: 500, at: doseInWindow, id: "caf-carryover")
            try await meal(store, doseInWindow - 3_600)
        }
        defer { fedCleanup() }
        let (fastedPath, fastedCleanup) = try await store { store in
            try await coffee(store, mg: 500, at: doseInWindow, id: "caf-carryover")
            try await meal(store, doseInWindow + 3_600)
        }
        defer { fastedCleanup() }

        func residual(_ dbPath: String) async throws -> Double {
            let out = try await call("biohack.caffeineAtBedtime", [
                "dbPath": dbPath, "zone": perth, "nowEpochSec": fixtureNow, "bedtimeEpochSec": fixtureBedtime,
            ])
            return try double(out, "residualMgAtBedtime")
        }
        let fed = try await residual(fedPath)
        let fasted = try await residual(fastedPath)
        XCTAssertGreaterThan(fasted, 0.0, "the carry-over dose is inside the window")
        XCTAssertEqual(fed / fasted, 1.0756368, accuracy: 1e-5, "the meal before the window start was not consulted")
    }
}
