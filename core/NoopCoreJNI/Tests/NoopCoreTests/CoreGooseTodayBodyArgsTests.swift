import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// `bodyWeightKg` / `bodySex` on `goose.todayCore`, the keys `biohack.snapshot24h` already had. Absent, null or
/// unusable, every number is the one the op gave before the keys existed; a real body moves Today's ethanol channel and
/// nothing else, so the Doses day's river and Today's channel can finally print one BAC for one drink on one day.
///
/// The expected BACs are derived here from the published model — Widmark distribution `Vd = W·r`,
/// `ΔC₀ = grams / (10·Vd)`, Holford `Vmax_C = 8.5·(W/70) / (10·Vd)`, `Km = 0.009 g/dL`, and the integral
/// `(C₀ − C) + Km·ln(C₀/C) = Vmax_C·Δt` solved by this file's own bisection — never read back off the engine.
final class CoreGooseTodayBodyArgsTests: XCTestCase {
    /// 2026-03-08 22:00 UTC, the bedtime of the spec's worked case.
    private let bedtime: Int64 = 1_773_007_200
    /// Local 04:00 on 2026-03-08 in UTC, and 04:00 the next morning: the biological day the op answers for.
    private let windowStart: Int64 = 1_772_942_400
    private let windowEnd: Int64 = 1_773_028_800
    private var now: Int64 { bedtime - 3_600 }            // 21:00, between the last drink and bed
    private var firstDrink: Int64 { bedtime - 3 * 3_600 } // 19:00
    private var lastDrink: Int64 { bedtime - 90 * 60 }    // 20:30, 1.5 h before bed
    private var coffee: Int64 { bedtime - 8 * 3_600 }     // 14:00

    // MARK: - The case, as Kotlin sends it

    private func dose(_ id: String, _ compoundId: String, _ amount: Double, _ unit: String, _ at: Int64) -> [String: Any] {
        ["id": id, "compoundId": compoundId, "amount": amount, "unit": unit, "takenAtEpochSec": at,
         "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO", "doseUnknown": false]
    }

    /// Two 14 g drinks 1.5 h apart and a 100 mg coffee, in the shape `CoreGooseWire.encode(TodayInputs)` writes.
    private func baseArgs() -> [String: Any] {
        ["zone": ["offsetSec": 0], "nowEpochSec": now, "dayIso": "2026-03-08", "plannedBedtimeEpochSec": bedtime,
         "doses": [dose("c0", "caffeine", 100.0, "MG", coffee),
                   dose("e1", "ethanol", 14.0, "G", firstDrink),
                   dose("e2", "ethanol", 14.0, "G", lastDrink)],
         "mealEpochsSec": [Int64](), "schedules": [Any](), "metrics": ["source": "PRIMARY_STRAP"],
         "momentumDays": [Any](), "archive": [Any](), "activeStackCount": 0, "compoundOverrides": [Any]()]
    }

    private func answer(_ args: [String: Any], file: StaticString = #filePath, line: UInt = #line) throws -> String {
        let json = String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        return try run(json, file: file, line: line)
    }

    private func run(_ argsJSON: String, file: StaticString = #filePath, line: UInt = #line) throws -> String {
        let raw = try XCTUnwrap(CoreGoose.run("goose.todayCore", argsJSON), "goose.todayCore is not routed",
                                file: file, line: line)
        let envelope = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                                     file: file, line: line)
        XCTAssertNil(envelope["error"], "goose.todayCore failed: \(raw)", file: file, line: line)
        return raw
    }

    private func snapshot(_ raw: String) throws -> CoreTodaySnapshot {
        try JSONDecoder().decode(CoreTodaySnapshot.self, from: Data(raw.utf8))
    }

    private func channel(_ snapshot: CoreTodaySnapshot, _ compoundId: String,
                         file: StaticString = #filePath, line: UInt = #line) throws -> CoreTodaySnapshot.Channel {
        try XCTUnwrap(snapshot.channels.first { $0.compoundId == compoundId }, "no \(compoundId) channel",
                      file: file, line: line)
    }

    // MARK: - The expected numbers, derived

    /// `C(t)` from `c0` after `hours`, by bisection on the Holford integral `(C₀ − C) + Km·ln(C₀/C) = Vmax_C·Δt`.
    /// The bracket is `[0, c0]`, which the engine's own solver does not use, so this is a second derivation of the
    /// published equation rather than a copy of the code under test.
    private func michaelisMenten(_ c0: Double, afterHours hours: Double, vmax: Double, km: Double = 0.009) -> Double {
        if c0 <= 0 { return 0 }
        if hours <= 0 { return c0 }
        let target = vmax * hours
        var lo = 0.0
        var hi = c0
        for _ in 0..<200 {
            let mid = 0.5 * (lo + hi)
            if mid <= 0 { break }
            if (c0 - mid) + km * log(c0 / mid) > target { lo = mid } else { hi = mid }
        }
        return 0.5 * (lo + hi)
    }

    /// The BAC the two drinks leave at `epoch` for a body of `weightKg` with Widmark factor `widmark`.
    ///
    /// 75 kg "unspecified" (`r` 0.615): `Vd` 46.125 L, `ΔC₀` 0.030352304 g/dL, `Vmax_C` 0.019744483 g/dL/h.
    /// 92 kg male (`r` 0.68): `Vd` 62.56 L, `ΔC₀` 0.022378517 g/dL, `Vmax_C` 0.017857143 g/dL/h.
    /// The second drink lands on what is left of the first after 1.5 h, giving the day's peak: 0.040739001 g/dL for the
    /// standard body and 0.028970941 for the 92 kg man, which is the spec's 0.0407 → 0.0290.
    private func expectedBac(weightKg: Double, widmark: Double, at epoch: Int64) -> Double {
        if epoch < firstDrink { return 0 }
        let vd = weightKg * widmark
        let deltaC = 14.0 / (10.0 * vd)
        let vmax = 8.5 * (weightKg / 70.0) / (10.0 * vd)
        if epoch < lastDrink {
            return michaelisMenten(deltaC, afterHours: Double(epoch - firstDrink) / 3_600.0, vmax: vmax)
        }
        let atLastDrink = michaelisMenten(deltaC, afterHours: 1.5, vmax: vmax) + deltaC
        return michaelisMenten(atLastDrink, afterHours: Double(epoch - lastDrink) / 3_600.0, vmax: vmax)
    }

    /// The day stream's sample epochs: `windowStart + i·span / 511`, whole seconds (`FIELD_SAMPLE_COUNT` is 512).
    private func sampleEpoch(_ index: Int) -> Int64 { windowStart + Int64(index) * (windowEnd - windowStart) / 511 }

    /// The last sample at or before `epoch`.
    private func sampleIndex(atOrBefore epoch: Int64) -> Int {
        (0..<512).last { sampleEpoch($0) <= epoch } ?? 0
    }

    /// The engine draws the ethanol curve on a 300 s grid and reads a sample off it by straight-line interpolation.
    /// Over 300 s the curve's second derivative (about 1·10⁻³ g/dL/h² at these levels) puts that at most
    /// `(1/8)·f''·h²` ≈ 2·10⁻⁶ g/dL away from the exact value; `Float32` samples add about 3·10⁻⁹. 5·10⁻⁶ covers both
    /// and is still 1 600 times smaller than the 8·10⁻³ g/dL the body moves.
    private let sampleTolerance = 5.0e-6

    // MARK: - Tests

    func testTodayCoreWithNoBodyKeysAnswersExactlyAsBefore() throws {
        let absent = try answer(baseArgs())

        var nulls = baseArgs()
        nulls["bodyWeightKg"] = NSNull()
        nulls["bodySex"] = NSNull()
        var unusable = baseArgs()
        unusable["bodyWeightKg"] = 0.0
        unusable["bodySex"] = "   "
        var standard = baseArgs()
        standard["bodyWeightKg"] = 75.0
        standard["bodySex"] = "unspecified"
        for args in [nulls, unusable] {
            XCTAssertEqual(try answer(args), absent, "a body that resolves to the standard one must move no byte")
        }
        // Only the answer that was given no weight says which one it took.
        let says = #""weightAssumed":"Assumes 75 kg","#
        XCTAssertTrue(absent.contains(says))
        XCTAssertEqual(try answer(standard), absent.replacingOccurrences(of: says, with: ""), "and no number of the answer moves")

        let snap = try snapshot(absent)
        XCTAssertEqual(snap.windowStartEpochSec, windowStart)
        XCTAssertEqual(snap.windowEndEpochSec, windowEnd)
        XCTAssertEqual(snap.bedtimeEpochSec, bedtime)
        let ethanol = try channel(snap, "ethanol")
        XCTAssertEqual(ethanol.rawCanonicalSamples.count, 512)
        XCTAssertEqual(ethanol.peakInHistoryCanonical, 0.040739001, accuracy: 1.0e-8)
    }

    func testTodayCoreWithTheWearersBodyMovesTheEthanolChannelAndNothingElse() throws {
        var heavyArgs = baseArgs()
        heavyArgs["bodyWeightKg"] = 92.0
        heavyArgs["bodySex"] = "male"
        let standard = try snapshot(try answer(baseArgs()))
        let heavy = try snapshot(try answer(heavyArgs))

        let nowIndex = sampleIndex(atOrBefore: now)
        let bedIndex = sampleIndex(atOrBefore: bedtime)
        let standardEthanol = try channel(standard, "ethanol")
        let heavyEthanol = try channel(heavy, "ethanol")

        // The level at `now`: 0.033517 g/dL for the body nobody has, 0.022948 for the wearer's own.
        XCTAssertEqual(Double(standardEthanol.rawCanonicalSamples.values[nowIndex]),
                       expectedBac(weightKg: 75.0, widmark: 0.615, at: sampleEpoch(nowIndex)), accuracy: sampleTolerance)
        XCTAssertEqual(Double(heavyEthanol.rawCanonicalSamples.values[nowIndex]),
                       expectedBac(weightKg: 92.0, widmark: 0.68, at: sampleEpoch(nowIndex)), accuracy: sampleTolerance)
        XCTAssertLessThan(heavyEthanol.rawCanonicalSamples.values[nowIndex],
                          standardEthanol.rawCanonicalSamples.values[nowIndex],
                          "a bigger man spreads one drink through more water")

        // And at bed, the spec's 0.0183 → 0.0110.
        XCTAssertEqual(Double(standardEthanol.rawCanonicalSamples.values[bedIndex]),
                       expectedBac(weightKg: 75.0, widmark: 0.615, at: sampleEpoch(bedIndex)), accuracy: sampleTolerance)
        XCTAssertEqual(Double(heavyEthanol.rawCanonicalSamples.values[bedIndex]),
                       expectedBac(weightKg: 92.0, widmark: 0.68, at: sampleEpoch(bedIndex)), accuracy: sampleTolerance)

        // The day's peak is an exact drink event, so no grid or interpolation stands between it and the arithmetic.
        XCTAssertEqual(standardEthanol.peakInHistoryCanonical, 0.040739001, accuracy: 1.0e-8)
        XCTAssertEqual(heavyEthanol.peakInHistoryCanonical, 0.028970941, accuracy: 1.0e-8)

        // Caffeine's Bateman model never reads the body: the channel and both headline numbers are untouched.
        XCTAssertEqual(try channel(heavy, "caffeine"), try channel(standard, "caffeine"))
        XCTAssertEqual(heavy.caffeineAtBedtimeMg, standard.caffeineAtBedtimeMg)
        XCTAssertEqual(heavy.caffeineActiveNowMg, standard.caffeineActiveNowMg)
        XCTAssertGreaterThan(heavy.caffeineAtBedtimeMg, 0)
    }

    func testTheSharedFixtureCarriesTheWearersBodyAndTheAnswerItProduces() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "pk-todayCore-body-args", withExtension: "json",
                                                  subdirectory: "Fixtures"), "missing fixture")
        let text = try String(contentsOf: url, encoding: .utf8)

        let args = try JSONDecoder().decode(CoreGoose.TodayCoreArgs.self, from: Data(text.utf8))
        XCTAssertEqual(args.bodyWeightKg, 92.0)
        XCTAssertEqual(args.bodySex, "male")
        XCTAssertEqual(args.input.nowEpochSec, now)
        XCTAssertEqual(args.input.dayIso, "2026-03-08")
        XCTAssertEqual(args.input.doses.count, 3)
        XCTAssertEqual(args.input.bodyContext, PkBodyContext.standard, "the inputs' own JSON carries no body")
        XCTAssertEqual(args.resolved().bodyContext.weightKg, 92.0)
        XCTAssertEqual(args.resolved().bodyContext.sex, "male")

        let ethanol = try channel(try snapshot(try run(text)), "ethanol")
        let nowIndex = sampleIndex(atOrBefore: now)
        XCTAssertEqual(Double(ethanol.rawCanonicalSamples.values[nowIndex]),
                       expectedBac(weightKg: 92.0, widmark: 0.68, at: sampleEpoch(nowIndex)), accuracy: sampleTolerance)
        XCTAssertEqual(ethanol.peakInHistoryCanonical, 0.028970941, accuracy: 1.0e-8)
    }
}
