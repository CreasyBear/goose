import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// `bodyWeightKg` / `bodySex` on `biohack.snapshot24h` and `biohack.doseDetail` (PK parity spec §1.1, lane K2). Absent,
/// null or unusable, the answer is the one every call gave before the keys existed; a real body moves the ethanol
/// numbers and nothing else.
final class CoreBiohackBodyArgsTests: XCTestCase {
    private let bedtime: Int64 = 1_773_007_200 // 2026-03-08 22:00 UTC
    private var now: Int64 { bedtime - 3_600 }

    private func jsonDict(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    private func jsonString(_ object: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
        let raw = await CoreBiohack.run(op, try jsonString(args))
        let answer = try XCTUnwrap(raw, "\(op) is not routed")
        let dict = try jsonDict(answer)
        XCTAssertNil(dict["error"], "\(op) failed: \(answer)")
        return dict
    }

    /// Two 14 g drinks at 19:00 and 20:30 and a 100 mg coffee at 14:00, in a fresh store.
    private func seededStore() async throws -> (dbPath: String, cleanup: () -> Void) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-body-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let fixedNow = now
        let store = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { fixedNow },
                                           observesSuspensionNotifications: false)
        try await store.logDose(try DoseEvent("eth-1", "ethanol", "Ethanol", 14_000, bedtime - 3 * 3_600, 0,
                                              doseAmount: 14, doseUnit: .g))
        try await store.logDose(try DoseEvent("eth-2", "ethanol", "Ethanol", 14_000, bedtime - 90 * 60, 0,
                                              doseAmount: 14, doseUnit: .g))
        try await store.logDose(try DoseEvent("caf-1", "caffeine", "Caffeine", 100, bedtime - 8 * 3_600,
                                              Pharmacokinetics.caffeineHalfLifeHours, doseAmount: 100, doseUnit: .mg))
        return (dbPath, { try? FileManager.default.removeItem(at: dir) })
    }

    private func onBoard(_ snapshot: [String: Any], _ compoundId: String) throws -> [String: Any] {
        let rows = try XCTUnwrap(snapshot["onBoard"] as? [[String: Any]])
        return try XCTUnwrap(rows.first { $0["compoundId"] as? String == compoundId })
    }

    func testSnapshot24hWithNoBodyKeysIsTheStandardBody() async throws {
        let (dbPath, cleanup) = try await seededStore()
        defer { cleanup() }
        let base: [String: Any] = ["dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": now, "bedtimeEpochSec": bedtime]

        let absent = try await call("biohack.snapshot24h", base)
        var nulls = base
        nulls["bodyWeightKg"] = NSNull()
        nulls["bodySex"] = NSNull()
        var unusable = base
        unusable["bodyWeightKg"] = 0.0
        unusable["bodySex"] = "   "
        var standard = base
        standard["bodyWeightKg"] = 75.0
        standard["bodySex"] = "unspecified"
        // No number moves. Only the answer that was given no weight says which one it took.
        for (args, says) in [(nulls, "Assumes 75 kg"), (unusable, "Assumes 75 kg"), (standard, nil)] as [([String: Any], String?)] {
            let answer = try await call("biohack.snapshot24h", args)
            XCTAssertEqual(answer["weightAssumed"] as? String, says)
            XCTAssertEqual(NSDictionary(dictionary: answer.filter { $0.key != "weightAssumed" }),
                           NSDictionary(dictionary: absent.filter { $0.key != "weightAssumed" }))
        }
        XCTAssertEqual(absent["weightAssumed"] as? String, "Assumes 75 kg")
        XCTAssertGreaterThan(try XCTUnwrap(try onBoard(absent, "ethanol")["activeNowCanonical"] as? Double), 0)
    }

    func testSnapshot24hWithARealBodyMovesOnlyTheEthanolRows() async throws {
        let (dbPath, cleanup) = try await seededStore()
        defer { cleanup() }
        let base: [String: Any] = ["dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": now, "bedtimeEpochSec": bedtime]
        var heavyArgs = base
        heavyArgs["bodyWeightKg"] = 92.0
        heavyArgs["bodySex"] = "male"

        let standard = try await call("biohack.snapshot24h", base)
        let heavy = try await call("biohack.snapshot24h", heavyArgs)

        let ethStandard = try onBoard(standard, "ethanol")
        let ethHeavy = try onBoard(heavy, "ethanol")
        XCTAssertLessThan(try XCTUnwrap(ethHeavy["activeNowCanonical"] as? Double),
                          try XCTUnwrap(ethStandard["activeNowCanonical"] as? Double))
        XCTAssertLessThan(try XCTUnwrap((ethHeavy["clearBelowEpochSec"] as? NSNumber)?.int64Value),
                          try XCTUnwrap((ethStandard["clearBelowEpochSec"] as? NSNumber)?.int64Value))
        XCTAssertEqual(NSDictionary(dictionary: try onBoard(heavy, "caffeine")),
                       NSDictionary(dictionary: try onBoard(standard, "caffeine")))
    }

    func testDoseDetailBodyKeysMoveTheEthanolCurveAndDefaultToTheStandardBody() async throws {
        let (dbPath, cleanup) = try await seededStore()
        defer { cleanup() }
        let base: [String: Any] = ["dbPath": dbPath, "zone": ["offsetSec": 0], "compoundId": "ethanol", "nowEpochSec": now]
        var nulls = base
        nulls["bodyWeightKg"] = NSNull()
        nulls["bodySex"] = NSNull()
        var heavyArgs = base
        heavyArgs["bodyWeightKg"] = 92.0
        heavyArgs["bodySex"] = "male"

        let absent = try await call("biohack.doseDetail", base)
        let explicitNull = try await call("biohack.doseDetail", nulls)
        XCTAssertEqual(NSDictionary(dictionary: explicitNull), NSDictionary(dictionary: absent))

        let heavy = try await call("biohack.doseDetail", heavyArgs)
        let nowStandard = try XCTUnwrap(absent["activeNowCanonical"] as? Double)
        let nowHeavy = try XCTUnwrap(heavy["activeNowCanonical"] as? Double)
        XCTAssertGreaterThan(nowStandard, 0)
        XCTAssertLessThan(nowHeavy, nowStandard)
        XCTAssertNotEqual(heavy["curveSamples"] as? String, absent["curveSamples"] as? String)
        XCTAssertEqual(heavy["displayUnitLabel"] as? String, "g/dL")
    }
}
