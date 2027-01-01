import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

/// What is left, as Android asks and saves it (K028, SUPPLY-034).
final class CoreSupplyCountTests: XCTestCase {
    func testTwoCapsulesOfATrayAreTwoOffTheCountAndComeBackWithUndo() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_supply_count")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_755_400_000
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowMs / 1_000]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        func left() async throws -> Double? {
            let answer = try await call("biohack.supplyRead", ["op": "getInventory", "compoundId": "caffeine"])
            return try BiohackJsonCodec.decodeInventory(try XCTUnwrap(answer["payloadJson"] as? String)).remainingAmount
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        let preset = try PkPreset(id: "cap", compoundId: "caffeine", label: "2 capsules", mode: .capsuleTablet, unitStrengthMg: 100,
                                  defaultCountOrDose: 2, unit: .mg)
        _ = try await call("biohack.supplyWrite", ["op": "upsertPreset", "payloadJson": try BiohackJsonCodec.encodePreset(preset)])
        let count = try PkInventoryItem(compoundId: "caffeine", unitLabel: "capsules", remainingAmount: 60)
        _ = try await call("biohack.supplyWrite", ["op": "upsertInventory", "payloadJson": try BiohackJsonCodec.encodeInventory(count)])

        let draft: [String: Any] = [
            "requestId": "r1", "compoundId": "caffeine", "compoundName": "Caffeine", "amount": ["known": ["value": 200.0, "unit": "mg"]],
            "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO", "site": ["notRecorded": [:]],
            "lot": ["notRecorded": [:]], "when": ["now": [:]], "note": "", "zoneId": "UTC",
        ]
        let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": draft, "lots": [], "nowMs": nowMs])
        let hash = try XCTUnwrap(preview["draftHash"] as? String)
        let saved = try await call("biohack.commitDoseStack", [
            "requestId": "tray", "tapEpochMs": nowMs, "items": [["draft": draft, "draftHash": hash, "presetId": "cap"]],
        ])
        XCTAssertEqual(saved["status"] as? String, "COMMITTED", "\(saved)")
        let after = try await left()
        XCTAssertEqual(after, 58)
        _ = try await call("biohack.undoStackBatch", ["stackCaptureId": "stackcap:tray", "nowMs": nowMs + 9_000])
        let undone = try await left()
        XCTAssertEqual(undone, 60)
        await CoreV3TestSupport.release(dbPath: dbPath)
    }
}
