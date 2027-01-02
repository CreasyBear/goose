import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

/// A dose from a vial that was deleted is refused by every call that takes a dose from a vial, with the same reason and by the
/// vial's name, as Android asks them (K067).
final class CoreDeletedVialTests: XCTestCase {
    func testEveryCallThatRefusesADeletedVialNamesIt() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_deleted_vial")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400, nowMs = nowSec * 1_000  // 2026-12-20 08:30 UTC
        let day = "2026-12-20", slot = "sched:inj:\(day)", vial = "lot_gone"
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        func dose(_ id: String, from lot: String?) throws -> String {
            try BiohackJsonCodec.encodeDose(try DoseEvent(
                id, "tirzepatide_sc", "Tirzepatide", 2.5, nowSec, 120, doseAmount: 2.5, doseUnit: .mg, route: .subcutaneous,
                utcOffsetSeconds: 0, lotId: lot))
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        let lot = try InventoryLot(
            id: vial, compoundId: "tirzepatide_sc", label: "Vial A", mode: .vialReconstitution, initialAmount: 10, remainingAmount: 10,
            unitLabel: "mg", vialMg: 10, diluentMl: 2, isActiveDraw: true, updatedAtEpochSec: nowSec)
        _ = try await call("biohack.supplyWrite", ["op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot)])
        // Due today at 08:00, and one dose that was logged from no vial two days ago.
        let sched = try DoseSchedule(
            id: "inj", compoundId: "tirzepatide_sc", startEpochSec: nowSec - 1_800,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 24, durationDays: 90)], route: .subcutaneous)
        _ = try await call("biohack.scheduleWrite", ["op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched)])
        var saved = try DoseEvent("saved", "tirzepatide_sc", "Tirzepatide", 2.5, nowSec - 2 * 86_400, 120, doseAmount: 2.5, doseUnit: .mg,
                                  route: .subcutaneous, utcOffsetSeconds: 0)
        let logged = try await call("biohack.doseWrite", ["op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(saved)])
        XCTAssertEqual(logged["changed"] as? Bool, true, "\(logged)")
        saved.lotId = vial
        let deleted = try await call("biohack.supplyWrite", ["op": "deleteInventoryLot", "id": vial])
        XCTAssertEqual(deleted["changed"] as? Bool, true, "\(deleted)")

        let draft: [String: Any] = [
            "requestId": "r1", "compoundId": "tirzepatide_sc", "compoundName": "Tirzepatide", "amount": ["known": ["value": 2.5, "unit": "mg"]],
            "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO", "site": ["notRecorded": [:]],
            "lot": ["confirmed": ["lotId": vial, "source": "userPicked"]], "when": ["now": [:]], "note": "", "zoneId": "UTC",
        ]
        // The preview reads no journal: the phone passes the vials, and a deleted one is not among them. It refuses for the same
        // reason, and the phone says the name that its form shows.
        let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": draft, "lots": [], "nowMs": nowMs])
        XCTAssertEqual(preview["blockers"] as? [String], ["unknownLot"], "goose.doseCommitPreview")
        let hash = try XCTUnwrap(preview["draftHash"] as? String)

        let picked: [String: Any] = ["inj": ["confirmed": ["lotId": vial, "source": "userPicked"]]]
        let due: [String: Any] = [
            "scheduleId": "inj", "slotKey": slot, "doseId": "due", "compoundId": "tirzepatide_sc", "doseAmount": 2.5, "doseUnit": "MG",
            "route": "SUBCUTANEOUS", "takenAtEpochSec": nowSec, "lotId": vial,
        ]
        let calls: [(name: String, op: String, args: [String: Any])] = [
            ("doseWrite logDose", "biohack.doseWrite", ["op": "logDose", "payloadJson": try dose("new", from: vial)]),
            ("doseWrite updateDose", "biohack.doseWrite", ["op": "updateDose", "payloadJson": try BiohackJsonCodec.encodeDose(saved)]),
            ("doseWrite.stack", "biohack.doseWrite.stack", [
                "recipeName": "Evening", "recipeSignature": "tirzepatide_sc:2.5", "eventsJson": [try dose("stacked", from: vial)],
            ]),
            ("commitDose", "biohack.commitDose", ["draft": draft, "draftHash": hash, "tapEpochMs": nowMs]),
            ("commitDoseStack", "biohack.commitDoseStack", [
                "requestId": "tray", "tapEpochMs": nowMs, "items": [["draft": draft, "draftHash": hash]],
            ]),
            ("stackShortfalls", "biohack.stackShortfalls", ["drafts": [draft], "nowMs": nowMs]),
            ("takeDue", "biohack.takeDue", ["slotKeys": [slot], "shown": [["slotKey": slot, "compoundId": "tirzepatide_sc", "amount": 2.5, "unit": "MG",
                                                                            "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE"]], "nowMs": nowMs,
                                            "lotDecisions": picked]),
            ("confirmScheduledStack", "biohack.confirmScheduledStack", ["items": [due], "commitUtcMs": nowMs, "stackCaptureId": "cap"]),
        ]
        for (name, op, args) in calls {
            let answer = try await call(op, args)
            // The shortfalls answer lists what it would refuse. Every other call refuses, and says why beside its error.
            let listed = (answer["refusals"] as? [[String: Any]])?.first
            XCTAssertTrue(listed != nil || answer["error"] != nil, "\(name) was not refused: \(answer)")
            let refusal = try XCTUnwrap(listed ?? answer["refusal"] as? [String: Any], "\(name): \(answer)")
            XCTAssertEqual(refusal["reason"] as? String, "unknownLot", name)
            XCTAssertEqual(refusal["lotId"] as? String, vial, name)
            XCTAssertEqual(refusal["lotLabel"] as? String, "Vial A", name)
        }

        // Nothing was stored, and nothing was drawn.
        let all = try await call("biohack.listAllDoses", [:])
        XCTAssertEqual(all["totalCount"] as? Int, 1)
        let read = try await call("biohack.supplyRead", ["op": "getInventoryLot", "id": vial])
        XCTAssertEqual(try BiohackJsonCodec.decodeInventoryLot(try XCTUnwrap(read["payloadJson"] as? String)).remainingAmount, 10)
        await CoreV3TestSupport.release(dbPath: dbPath)
    }
}
